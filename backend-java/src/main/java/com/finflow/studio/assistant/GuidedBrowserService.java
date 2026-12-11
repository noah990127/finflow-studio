package com.finflow.studio.assistant;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.knowledge.KnowledgeModels.FileResourceResponse;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;

/** One human interaction in the normal fixed run. No second business execution on enrolment. */
@Service
public class GuidedBrowserService {
    private final JdbcClient jdbc;
    private final FixedInteractionService interactions;
    private final ManualBrowserComponentService archive;
    private final BrowserAuthorizationService grants;
    private final TransactionTemplate tx;
    private final KnowledgeService knowledge;
    private final Map<String,Pending> pending=new ConcurrentHashMap<>();
    GuidedBrowserService(JdbcClient jdbc,FixedInteractionService interactions,@Lazy ManualBrowserComponentService archive,
                         BrowserAuthorizationService grants,TransactionTemplate tx,KnowledgeService knowledge) {
        this.jdbc=jdbc;this.interactions=interactions;this.archive=archive;this.grants=grants;this.tx=tx;this.knowledge=knowledge;
    }
    record Prompt(String taskId,String runId,String sessionId,String stageId,String title,String goal,String url,
                  List<FixedWorkService.Bound> files, FixedWorkService.Bound body, Map<String,String> formValues, ManualBrowserComponentService.Detail saved) {}
    record Decision(boolean accepted,String feedback,ManualBrowserComponentService.Save recording,String replayHash) {}
    private record Pending(String owner,String project,String slot,Prompt prompt,CompletableFuture<String> result) {}

    String await(String project,String session,String run,FixedWorkDefinition.Step step,Map<String,Object> args,
                 Map<String,FixedWorkService.Bound> inputs,Runnable check) {
        grants.requireDomains(args);
        var stage=args.get("stage").toString();
        var slot=args.get("slot").toString();
        var owner=ActorContext.current();
        var saved=jdbc.sql("select component_id from guided_browser_binding where slot_id=:slot and project_id=:p and session_id=:s and stage_id=:g and owner_id=:o")
                .param("slot",slot).param("p",project).param("s",session).param("g",stage).param("o",owner)
                .query(String.class).optional().map(id->archive.detail(project,session,stage,id)).orElse(null);
        if(saved!=null) checkSite(args.get("url").toString(),saved.program());
        var bodyAlias=FixedToolCall.attachmentBindings(args).get("message_body");
        var body=bodyAlias==null?null:Objects.requireNonNull(inputs.get(bodyAlias));
        if(body!=null && !body.name().toLowerCase(Locale.ROOT).matches(".*[.](md|txt|markdown)$"))
            throw new IllegalArgumentException("正文只能绑定文本成果");
        var files=step.inputs().stream().filter(i->!i.alias().equals(bodyAlias)).map(i->inputs.get(i.alias())).toList();
        var defaults=new LinkedHashMap<String,String>();
        if(args.get("form_values") instanceof Map<?,?> fields)
            for(var key:List.of("recipient","subject"))
                if(fields.get(key) instanceof String value && !value.isBlank())defaults.put(key,value);
        var task=UUID.randomUUID().toString();
        var prompt=new Prompt(task,run,session,stage,step.title(),args.get("goal").toString(),args.get("url").toString(),files,body,defaults,saved);
        var current=new Pending(owner,project,slot,prompt,new CompletableFuture<>());
        pending.put(task,current);
        try {
            interactions.record(run,new FixedInteractionService.Interaction(step.id(),"guided-browser",task,1,"WAITING_INPUT",
                    saved==null?"请在网页上办理一次，完成后回来确认。":"请核对本次内容并继续办理。",false,"GUIDED_BROWSER"));
            while(true) {
                check.run();
                try {return current.result().get(500,TimeUnit.MILLISECONDS);}
                catch(TimeoutException polling) { /* cancellation and the workflow deadline remain authoritative */ }
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new CancellationException("网页办理已停止");}
                catch(ExecutionException rejected){throw new IllegalStateException(rejected.getCause().getMessage());}
            }
        } finally {
            pending.remove(task);
            interactions.record(run,new FixedInteractionService.Interaction(step.id(),"guided-browser",task,1,"FINISHED","",false,"GUIDED_BROWSER"));
        }
    }

    private Pending active(String task) {
        var item=pending.get(task);
        if(item==null || !item.owner().equals(ActorContext.current()) || item.result().isDone()
                || jdbc.sql("select count(*) from fixed_work_run where id=:r and status='RUNNING' and session_id=:s")
                   .param("r",item.prompt().runId()).param("s",item.prompt().sessionId()).query(Integer.class).single()!=1)
            throw new IllegalStateException("这次网页操作已结束，请刷新进度");
        return item;
    }
    FileResourceResponse saveDownload(String task, UUID download, MultipartFile file) {
        var item=active(task);
        synchronized(item) {
            active(task);
            return tx.execute(t->{
                var previous=jdbc.sql("select resource_id from guided_browser_download where task_id=:task and download_id=:id")
                        .param("task",task).param("id",download.toString()).query(String.class).optional();
                if(previous.isPresent())return knowledge.get(previous.get());
                var saved=knowledge.upload(item.project(),null,file);
                jdbc.sql("insert into guided_browser_download(task_id,download_id,resource_id) values(:task,:id,:resource)")
                        .param("task",task).param("id",download.toString()).param("resource",saved.id()).update();
                return saved;
            });
        }
    }
    Prompt describe(String task){return active(task).prompt();}
    private static void checkSite(String url,Map<String,Object> program){
        var a=URI.create(BrowserAuthorizationService.normalizedUrl(url));
        var b=URI.create(BrowserAuthorizationService.normalizedUrl(Objects.toString(program.get("entry"),"")));
        if(!a.resolve("/").equals(b.resolve("/")))throw new IllegalArgumentException("示范页面与授权网站不一致");
    }
    void decide(String task,Decision answer){
        var item=active(task);
        synchronized(item) {
            var p=active(task).prompt();
            if(!answer.accepted()){
                var reason=Objects.toString(answer.feedback(),"").strip();
                item.result().completeExceptionally(new IllegalStateException("网页办理未通过验收，未重复提交。"+reason.substring(0,Math.min(500,reason.length()))));
                return;
            }
            if(p.saved()==null){
                var demo=Objects.requireNonNull(answer.recording(),"缺少示范记录");
                checkSite(p.url(),demo.program());
                tx.executeWithoutResult(t->{
                    var version=archive.save(item.project(),p.sessionId(),p.stageId(),
                            new ManualBrowserComponentService.Save(demo.recordId(),demo.program(),demo.script(),false));
                    jdbc.sql("insert into guided_browser_binding(slot_id,project_id,session_id,stage_id,owner_id,component_id,accepted_run_id) values(:slot,:p,:s,:g,:o,:v,:r)")
                            .param("slot",item.slot()).param("p",item.project()).param("s",p.sessionId()).param("g",p.stageId())
                            .param("o",item.owner()).param("v",version.id()).param("r",p.runId()).update();
                });
            } else if(!p.saved().version().programHash().equals(answer.replayHash()) || answer.recording()!=null)
                throw new IllegalArgumentException("本次执行版本与已保存的操作不一致");
            if (p.saved()!=null) {
                int updated=jdbc.sql("""
                        update manual_browser_component set status='VERIFIED',updated_at=:now
                        where id=:id and project_id=:p and session_id=:s and stage_id=:g and owner_id=:owner and program_hash=:hash
                        """).param("now",java.time.Instant.now()).param("id",p.saved().version().id())
                        .param("p",item.project()).param("s",p.sessionId()).param("g",p.stageId())
                        .param("owner",item.owner()).param("hash",answer.replayHash()).update();
                if (updated!=1) throw new IllegalStateException("本次操作关联的示范已变更，请核对");
            }
            var links=jdbc.sql("select resource_id from guided_browser_download where task_id=:task order by download_id")
                    .param("task",task).query(String.class).list().stream().map(knowledge::get)
                    .map(r->r.name()+" · /api/files/"+r.id()+"/download?version=1").toList();
            item.result().complete(p.title()+"\n\n"+(p.saved()==null?"首次示范":"按已保存的操作执行")+"，业务结果已由用户确认。"+(links.isEmpty()?"":"\n下载到项目资料：\n"+String.join("\n",links)));
        }
    }
}
