package com.finflow.studio.assistant;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.deliverable.DeliverableService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.context.event.EventListener;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Private conversation gateway to the existing fixed executor, not another execution engine. */
@Service
public class WorkConversationService {
    private final WorkSharingService shares;
    private final WorkConversationRouter router;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final KnowledgeService files;
    private final DeliverableService deliverables;
    private final ObjectMapper json;
    public WorkConversationService(WorkSharingService shares, WorkConversationRouter router, JdbcClient jdbc,
            TransactionTemplate tx, KnowledgeService files, DeliverableService deliverables, ObjectMapper json) {
        this.shares=shares; this.router=router; this.jdbc=jdbc; this.tx=tx; this.files=files; this.deliverables=deliverables; this.json=json;
    }
    public record Turn(String id,String text,String reply,String intent,String status,String runId,Instant createdAt) { }
    public List<Turn> history(String share) {
        shares.authorizeAccess(share);
        var turns = new ArrayList<>(jdbc.sql("select * from work_conversation_turn where share_id=:share and actor_id=:actor order by created_at desc,id desc limit 100")
                .param("share",share).param("actor",ActorContext.current()).query(this::map).list());
        Collections.reverse(turns); return turns;
    }
    private Turn map(java.sql.ResultSet r,int row) throws java.sql.SQLException {
        return new Turn(r.getString("id"),r.getString("input_text"),r.getString("reply"),r.getString("intent"),r.getString("status"),r.getString("run_id"),r.getTimestamp("created_at").toInstant());
    }
    private Turn get(String id) { return jdbc.sql("select * from work_conversation_turn where id=:id").param("id",id).query(this::map).single(); }
    public Turn send(String share,WorkSharingService.Submission input) {
        if (input==null || input.requestId()==null || !input.requestId().matches("[a-zA-Z0-9-]{8,64}")
                || input.text()==null || input.text().isBlank() || input.text().length()>60000) throw new IllegalArgumentException("请输入1至60000字的需求和有效提交编号");
        var state=shares.state(share);
        String actor=ActorContext.current();
        String id=UUID.nameUUIDFromBytes(json.writeValueAsString(List.of(share,actor,input.requestId())).getBytes(StandardCharsets.UTF_8)).toString();
        boolean reserved=Boolean.TRUE.equals(tx.execute(status->{
            jdbc.sql("select id from work_share where id=:id for update").param("id",share).query(String.class).single();
            shares.state(share);
            var existing=jdbc.sql("select input_text from work_conversation_turn where id=:id").param("id",id).query(String.class).optional();
            if(existing.isPresent()) {
                if(!existing.get().equals(input.text())) throw new IllegalArgumentException("提交编号对应的内容不一致");
                return false;
            }
            if(jdbc.sql("select count(*) from work_conversation_turn where share_id=:share and actor_id=:actor and status='PENDING'")
                    .param("share",share).param("actor",actor).query(Integer.class).single()>0) throw new IllegalStateException("上一条消息仍在处理，请稍后继续");
            jdbc.sql("insert into work_conversation_turn(id,share_id,actor_id,request_id,input_text,reply,intent,status,run_id,created_at) values(:id,:share,:actor,:request,:text,'','','PENDING','',:now)")
                    .param("id",id).param("share",share).param("actor",actor).param("request",input.requestId()).param("text",input.text()).param("now",Instant.now()).update();
            return true;
        }));
        if(!reserved) return get(id);
        try {
            var context=new LinkedHashMap<String,String>();
            context.put("message",input.text()); context.put("permission",state.permission());
            var definition=state.fixed().definition().implementation();
            context.put("work",json.writeValueAsString(Map.of("title",definition.title(),"stages",definition.businessStages(),"results",definition.results(),
                    "inputs",definition.steps().stream().flatMap(s->s.inputs().stream()).toList())));
            context.put("history",json.writeValueAsString(history(share).stream().filter(t->!t.id().equals(id) && "DONE".equals(t.status())).toList().reversed().stream().limit(6).toList().reversed().stream()
                    .map(t->Map.of("text",t.text().substring(0,Math.min(8000,t.text().length())),"reply",t.reply().substring(0,Math.min(2000,t.reply().length())),"truncated",t.text().length()>8000 || t.reply().length()>2000,"intent",t.intent(),"runId",t.runId())).toList()));
            context.put("results",readResults(share,state));
            var decision=shares.inAuthorizedWork(share,session->router.decide(session,context));
            return tx.execute(status->{
                // Re-check access and definition after inference. Submission itself uses the native locks and snapshots.
                var latest=shares.state(share);
                String intent=decision.intent(), reply=decision.reply(), run="";
                if("RUN".equals(intent)) {
                    if("VIEW".equals(latest.permission())) reply="你可以查看成果或向我提问；当前分享没有执行和修改权限。";
                    else if(latest.outdated() || !latest.fixed().definition().id().equals(state.fixed().definition().id())) reply="工序版本已变化，请创建者更新分享后再执行。";
                    else {
                        run=shares.submit(share,new WorkSharingService.Submission(input.requestId(),decision.input())).id();
                        reply="已接收本轮输入，将按提交顺序处理，完成后会更新成果。";
                    }
                    if(run.isEmpty()) intent="CLARIFY";
                } else if("CHANGE_PROCESS".equals(intent)) reply="这会改变工序的处理规则，需要创建者在原工作对话中修改并更新分享。当前工序未改变。";
                jdbc.sql("update work_conversation_turn set reply=:reply,intent=:intent,status='DONE',run_id=:run where id=:id")
                        .param("reply",reply).param("intent",intent).param("run",run).param("id",id).update();
                return get(id);
            });
        } catch(RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Work conversation failed: {}",id,e);
            jdbc.sql("update work_conversation_turn set status='FAILED',reply=:reply where id=:id and status='PENDING'")
                    .param("id",id).param("reply",failureReply(e)).update();
            shares.state(share); return get(id);
        }
    }
    private static String failureReply(RuntimeException error) {
        var message=Objects.toString(error.getMessage(),"");
        if(message.contains("429") || message.contains("请求受限")) return "模型服务请求受限（429），本轮未启动。请稍后重试；不会自动重复提交。";
        if(message.contains("未能可靠理解")) return "模型未返回有效的需求格式，本轮未启动。请重新说明需求；未修改工序或数据。";
        if(message.contains("连接失败") || message.contains("连接中断")) return "模型服务连接失败，本轮未启动，请检查连接后重试。";
        return "本轮未能完成处理，未自动重新执行。请稍后重试或重新说明需求。";
    }
    private String readResults(String share,WorkSharingService.State state) {
        var ids=new LinkedHashSet<String>();
        var definition=state.fixed().definition().implementation();
        var steps=new LinkedHashSet<String>();
        definition.results().forEach(r->steps.add(r.stepId()));
        if(steps.isEmpty()) definition.businessStages().forEach(s->s.outcomes().stream().filter(o->!"INTERNAL".equals(o.role())).forEach(o->steps.add(o.stepId())));
        state.fixed().runs().stream().filter(r->"SUCCEEDED".equals(r.status())).findFirst().ifPresent(r->r.stages().stream().filter(s->s.output()!=null && (steps.isEmpty() || steps.contains(s.id()))).forEach(s->ids.add(s.output().resourceId())));
        var values=new ArrayList<Map<String,Object>>();
        int remaining=60000;
        for(var resource:state.resources()) {
            if(!ids.contains(resource.id()) || values.size()>=10 || remaining<=0) continue;
            var value=new LinkedHashMap<String,Object>();
            value.put("name",resource.name()); value.put("version",resource.currentVersion()); value.put("resourceId",resource.id());
            try {
                String content=shares.resource(share,resource.id(),()->{
                    try {
                        var path="DELIVERABLE".equals(resource.resourceType())?deliverables.path(resource.id(),resource.currentVersion()):files.filePath(resource.id(),resource.currentVersion());
                        if(Files.size(path)>2_000_000) return null;
                        String name=resource.name().toLowerCase(Locale.ROOT);
                        if(name.endsWith(".xlsx")) return WorkbookTool.readJson(path,json);
                        if(name.matches(".*\\.(md|markdown|txt|csv|json|html|xml)$")) return Files.readString(path,StandardCharsets.UTF_8);
                        return null;
                    } catch(java.io.IOException e) { return null; }
                });
                value.put("readable",content!=null);
                if(content!=null) { int length=Math.min(content.length(),Math.min(20000,remaining)); value.put("content",content.substring(0,length)); value.put("truncated",length<content.length()); remaining-=length; }
            } catch(RuntimeException e) { value.put("readable",false); }
            values.add(value);
        }
        return json.writeValueAsString(values);
    }
    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        jdbc.sql("update work_conversation_turn set status='FAILED',reply='服务重启中断了本轮对话，未自动重新提交。' where status='PENDING'").update();
    }
}
