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
import tools.jackson.databind.ObjectMapper;

/** One human interaction in the normal fixed run. No second business execution on enrolment. */
@Service
public class GuidedBrowserService {
    private final JdbcClient jdbc;
    private final FixedInteractionService interactions;
    private final ManualBrowserComponentService archive;
    private final BrowserAuthorizationService grants;
    private final TransactionTemplate tx;
    private final KnowledgeService knowledge;
    private final ObjectMapper json;
    GuidedBrowserService(JdbcClient jdbc,FixedInteractionService interactions,@Lazy ManualBrowserComponentService archive,
                         BrowserAuthorizationService grants,TransactionTemplate tx,KnowledgeService knowledge,ObjectMapper json) {
        this.json=json;
        this.jdbc=jdbc;this.interactions=interactions;this.archive=archive;this.grants=grants;this.tx=tx;this.knowledge=knowledge;
    }
    record Prompt(String taskId,String runId,String sessionId,String stageId,String title,String goal,String url,
                  List<FixedWorkService.Bound> files, FixedWorkService.Bound body, Map<String,String> formValues, ManualBrowserComponentService.Detail saved, boolean dynamicEntry) {}
    record Attempt(String id,String programHash,String status,String submission,Boolean attachmentUncertain,
                   Boolean attachmentSelected,Boolean actionStarted,Integer completed,String error) {
        boolean beforeAction(){
            return Set.of("FAILED","CANCELLED_BEFORE_ACTION").contains(Objects.toString(status,""))
                    && "NOT_STARTED".equals(submission) && Boolean.FALSE.equals(actionStarted)
                    && Boolean.FALSE.equals(attachmentUncertain) && Boolean.FALSE.equals(attachmentSelected);
        }
    }
    record Decision(boolean accepted,String feedback,ManualBrowserComponentService.Save recording,String replayHash,Attempt attempt) {
        Decision(boolean accepted,String feedback,ManualBrowserComponentService.Save recording,String replayHash) {
            this(accepted,feedback,recording,replayHash,null);
        }
    }
    record Pending(String owner,String project,String slot,Prompt prompt,String download,String outputName) {}
    record Result(FixedWorkService.Bound output,String error,Attempt attempt) {}
    static final class Suspended extends RuntimeException {
        Suspended(){super(null,null,false,false);}
    }

    FixedWorkService.Bound request(String project,String session,String run,FixedWorkDefinition.Step step,Map<String,Object> args,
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
        var url=args.get("url").toString();
        boolean dynamic=false;
        if(args.containsKey("download")) {
            var replacement=jdbc.sql("""
                select r.input_text,d.definition_json from fixed_work_run r join fixed_work_definition d on d.id=r.definition_id
                where r.id=:id and r.session_id=:session and r.input_text<>''
                """).param("id",run).param("session",session).query((rs,n)->{
                    var usage=json.readValue(rs.getString(2),FixedWorkDefinition.class).usage();
                    return usage!=null && "LINK".equals(usage.mode()) ? rs.getString(1) : "";
                }).optional().orElse("");
            if(!replacement.isBlank()){
                url=WorkflowUsage.sameSite(url,replacement);
                dynamic=true;
            }
        }
        var prompt=new Prompt(task,run,session,stage,step.title(),args.get("goal").toString(),url,files,body,defaults,saved,dynamic);
        var current=new Pending(owner,project,slot,prompt,Objects.toString(args.get("download"),""),step.outputName());
        tx.executeWithoutResult(t->{
            lockRun(run);
            check.run();
            jdbc.sql("insert into guided_attempt_observation(task_id,run_id,stage,mode,outcome,started_at) values(:task,:run,:stage,:mode,'WAITING',:now)")
                .param("task",task).param("run",run).param("stage",stage).param("mode",saved==null?"RECORD":"REPLAY").param("now",java.time.Instant.now()).update();
            jdbc.sql("insert into guided_checkpoint(task_id,run_id,step_id,owner_id,state,pending_json) values(:task,:run,:step,:owner,'WAITING',:data)")
                .param("task",task).param("run",run).param("step",step.id()).param("owner",owner).param("data",json.writeValueAsString(current)).update();
            interactions.record(run,new FixedInteractionService.Interaction(step.id(),"guided-browser",task,1,"WAITING_INPUT",
                    saved==null?"请在网页上办理一次，完成后在右侧 Agent 中验收。":"请核对本次内容并继续办理。",false,"GUIDED_BROWSER"));
        });
        throw new Suspended();
    }
    private void lockRun(String run){
        if(!"RUNNING".equals(jdbc.sql("select status from fixed_work_run where id=:id for update")
                .param("id",run).query(String.class).single())) throw new IllegalStateException("这次网页操作已结束，请刷新进度");
    }
    private Pending active(String task) {
        return jdbc.sql("""
            select c.pending_json from guided_checkpoint c join fixed_work_run r on r.id=c.run_id
            where c.task_id=:task and c.owner_id=:owner and c.state='WAITING' and r.status='RUNNING'
            """).param("task",task).param("owner",ActorContext.current()).query(String.class).optional()
            .map(data->json.readValue(data,Pending.class)).orElseThrow(()->new IllegalStateException("这次网页操作已结束，请刷新进度"));
    }
    private Pending locked(String task) {
        lockRun(active(task).prompt().runId());
        return active(task);
    }
    FileResourceResponse saveDownload(String task, UUID download, MultipartFile file) {
        return tx.execute(t->{
            var item=locked(task);
            var previous=jdbc.sql("select resource_id from guided_browser_download where task_id=:task and download_id=:id")
                    .param("task",task).param("id",download.toString()).query(String.class).optional();
            if(previous.isPresent())return knowledge.get(previous.get());
            var saved=knowledge.upload(item.project(),null,file);
            jdbc.sql("insert into guided_browser_download(task_id,download_id,resource_id) values(:task,:id,:resource)")
                    .param("task",task).param("id",download.toString()).param("resource",saved.id()).update();
            return saved;
        });
    }
    Prompt describe(String task){return active(task).prompt();}
    private static void checkSite(String url,Map<String,Object> program){
        var a=URI.create(BrowserAuthorizationService.normalizedUrl(url));
        var b=URI.create(BrowserAuthorizationService.normalizedUrl(Objects.toString(program.get("entry"),"")));
        if(!a.resolve("/").equals(b.resolve("/")))throw new IllegalArgumentException("示范页面与授权网站不一致");
    }
    private void finishObservation(String task,String outcome) {
        jdbc.sql("update guided_attempt_observation set outcome=:outcome,finished_at=:now where task_id=:task and outcome='WAITING'")
            .param("task",task).param("outcome",outcome).param("now",java.time.Instant.now()).update();
    }
    private void complete(Pending item,String outcome,Result result){
        var p=item.prompt();
        finishObservation(p.taskId(),outcome);
        if(jdbc.sql("update guided_checkpoint set state='READY',result_json=:data,pending_json='{}' where task_id=:task and state='WAITING'")
                .param("task",p.taskId()).param("data",json.writeValueAsString(result)).update()!=1)
            throw new IllegalStateException("这次网页操作已处理");
        var step=interactions.get(p.runId()).stepId();
        interactions.record(p.runId(),new FixedInteractionService.Interaction(step,"guided-browser",p.taskId(),1,"FINISHED","",false,"GUIDED_BROWSER"));
    }
    void decide(String task,Decision answer){
        tx.executeWithoutResult(transaction->{
            var item=locked(task);
            var p=item.prompt();
            var attempt=answer.attempt();
            if(attempt!=null && (p.saved()==null || !task.equals(attempt.id()) || !p.saved().version().programHash().equals(attempt.programHash())))
                throw new IllegalArgumentException("执行记录与本次操作不一致");
            if(!answer.accepted()){
                boolean technical=attempt!=null && Set.of("FAILED","CANCELLED_BEFORE_ACTION","STOPPED").contains(Objects.toString(attempt.status(),""));
                String reason=Objects.toString(technical?attempt.error():answer.feedback(),"").strip();
                String outcome=technical?(attempt.beforeAction()?"BEFORE_ACTION":"UNCERTAIN"):"REJECTED";
                complete(item,outcome,new Result(null,(technical?"网页操作未完成。":"网页办理未通过验收，未重复提交。")+reason.substring(0,Math.min(500,reason.length())),attempt));
                return;
            }
            var files=jdbc.sql("select resource_id from guided_browser_download where task_id=:task order by download_id")
                    .param("task",task).query(String.class).list().stream().map(knowledge::get).toList();
            var matches=files.stream().filter(f->"*".equals(item.download()) || f.name().equals(item.download())).toList();
            if(!item.download().isEmpty() && matches.size()!=1)
                throw new IllegalStateException("下一步需要一个下载文件，请检查本次保存到项目的文件数量和名称");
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
            var links=files.stream().map(r->r.name()+" · /api/files/"+r.id()+"/download?version=1").toList();
            var summary=p.title()+"\n\n"+(p.saved()==null?"首次示范":"按已保存的操作执行")+"，业务结果已由用户确认。"+(links.isEmpty()?"":"\n下载到项目资料：\n"+String.join("\n",links));
            var file=item.download().isEmpty()
                    ? knowledge.importBytes(item.project(),item.outputName(),"text/markdown",summary.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                    : matches.getFirst();
            complete(item,"ACCEPTED",new Result(new FixedWorkService.Bound(file.id(),item.download().isEmpty()?file.currentVersion():1,file.name(),"FILE"),"",attempt));
        });
    }
}
