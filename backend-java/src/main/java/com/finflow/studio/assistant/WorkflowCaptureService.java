package com.finflow.studio.assistant;

import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;

/**
 * Durable business contract, distinct from the validated executable definition.
 * This service only reads execution receipts and writes snapshots; it never invokes tools.
 */
@Service
public class WorkflowCaptureService {
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(WorkflowCaptureService.class);
    public WorkflowCaptureService(JdbcClient jdbc,ObjectMapper json,TransactionTemplate tx) {
        this.jdbc=jdbc;this.json=json;this.tx=tx;
    }
    public record Stage(String id,String title,String goal,String sourceRunId,String businessStatus,
                        List<AgentWorkService.ResourceRef> inputs,List<AgentWorkService.ResourceRef> outputs,
                        String state,String definitionId,List<String> stepIds,String generationId,
                        String sourceTaskId,String sourceStepId,String taskState) {}
    public record Capture(int revision,String state,int totalStages,int readyStages,List<Stage> stages,Instant updatedAt) {}
    private record Plan(String run,String project,String goal,String effects,String stages) {}
    private record Browser(String task,String step,String run,List<String> stages,Map<?,?> result,String reconciliationError) {}
    private record Implementation(String id,FixedWorkDefinition definition) {}
    private record Previous(String hash,Capture capture) {}
    private record Generation(String id,String status) {}
    private static final Set<String> NON_BUSINESS=Set.of("SCHEDULE_ONLY","IMPLEMENTATION_ONLY","VERIFICATION_ONLY","REVIEW_ONLY","FINALIZING");
    private static final Set<String> TERMINAL_BROWSER=Set.of("failed","canceled","rejected");

    private String project(Plan p) {
        var effects=json.readValue(p.effects(),Map.class);
        return Objects.toString(effects.get("currentProjectId"),Objects.toString(effects.get("createdProjectId"),p.project()));
    }
    private boolean business(Plan p) {
        return !NON_BUSINESS.contains(Objects.toString(json.readValue(p.effects(),Map.class).get("workStatus"),""));
    }
    private List<Plan> plans(String session) {
        return jdbc.sql("""
                select r.id,c.project_id,p.goal,r.effects_json,w.stages_json from agent_work w
                join assistant_run r on r.id=w.run_id join assistant_plan p on p.id=r.plan_id
                join assistant_context_snapshot c on c.id=p.context_snapshot_id
                where r.session_id=:session order by r.created_at desc,r.id desc
                """).param("session",session).query((rs,n)->new Plan(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5))).list();
    }
    private Optional<Previous> previous(String project,String session) {
        return jdbc.sql("select content_hash,capture_json from workflow_capture where project_id=:project and session_id=:session")
                .param("project",project).param("session",session)
                .query((rs,n)->new Previous(rs.getString(1),json.readValue(rs.getString(2),Capture.class))).optional();
    }
    public Capture refresh(String project,String session) {
        // Never invert the assistant run/session lock order in another transaction.
        if(TransactionSynchronizationManager.isActualTransactionActive())return previous(project,session).map(Previous::capture).orElse(null);
        try {
            return tx.execute(status->{
                var owner=jdbc.sql("select default_user_id from assistant_session where id=:session for update")
                        .param("session",session).query(String.class).optional();
                if(owner.isEmpty()||!owner.get().equals(ActorContext.current()))return null;
                return refreshLocked(project,session);
            });
        } catch(RuntimeException failure) {
            LOG.warn("Workflow snapshot pending for session {}",session,failure);return null;
        }
    }
    private Capture refreshLocked(String project,String session) {
        var prior=previous(project,session).orElse(null);
        var all=plans(session).stream().filter(p->project.equals(project(p))&&business(p)).toList();
        var current=all.stream().filter(p->json.readValue(p.stages(),AgentWorkService.Stage[].class).length>0).findFirst().orElse(null);
        if(current==null)return prior==null?null:prior.capture();
        var stages=new LinkedHashMap<String,Stage>();
        var actual=Arrays.asList(json.readValue(current.stages(),AgentWorkService.Stage[].class));
        var priorStages=prior==null?List.<Stage>of():prior.capture().stages();
        // A continuation may update only a subset of the original plan. Keep
        // the other business contracts, but allow a wholly new plan to supersede it.
        if(priorStages.stream().anyMatch(s->actual.stream().anyMatch(a->a.id().equals(s.id())))) {
            priorStages.forEach(s->stages.put(s.id(),s));
        }
        for(var stage:actual) {
            var old=priorStages.stream().filter(s->s.id().equals(stage.id())).findFirst().orElse(null);
            var goal=old!=null&&!old.goal().isBlank()?old.goal():stage.summary()==null||stage.summary().isBlank()?stage.title():stage.summary();
            stages.put(stage.id(),new Stage(stage.id(),stage.title(),goal,current.run(),stage.status(),stage.inputs(),stage.outputs(),
                    "CAPTURED","",List.of(),"","","",""));
        }
        var impl=jdbc.sql("select id,definition_json from fixed_work_definition where project_id=:project and session_id=:session order by version desc limit 1")
                .param("project",project).param("session",session)
                .query((rs,n)->new Implementation(rs.getString(1),json.readValue(rs.getString(2),FixedWorkDefinition.class))).optional().orElse(null);
        var browser=jdbc.sql("""
                select b.task_id,b.step_id,r.id,b.bound_stage_ids,b.last_result,b.reconciliation_error from browser_agent_task b
                join assistant_plan_step s on s.id=b.step_id join assistant_run r on r.plan_id=s.plan_id and r.session_id=b.session_id
                where b.session_id=:session and b.owner_id=:owner and s.tool_name='browser.delegate'
                order by b.created_at desc,b.task_id desc
                """).param("session",session).param("owner",ActorContext.current()).query((rs,n)->new Browser(rs.getString(1),rs.getString(2),rs.getString(3),
                Arrays.asList(json.readValue(rs.getString(4),String[].class)),json.readValue(rs.getString(5),Map.class),rs.getString(6))).list();
        var projected=new ArrayList<Stage>();
        for(var s:stages.values()) {
            var group=impl==null?null:impl.definition().businessStages().stream().filter(g->g.id().equals(s.id())).findFirst().orElse(null);
            var steps=group!=null?group.stepIds():impl==null?List.<String>of():impl.definition().steps().stream().filter(x->x.id().equals(s.id())).map(FixedWorkDefinition.Step::id).toList();
            var gen=jdbc.sql("""
                    select id,status from document_generation_job where session_id=:session and project_id=:project and actor_id=:owner
                    and stage_id=:stage and (original_run_id=:run or last_run_id=:run) order by updated_at desc limit 1
                    """).param("session",session).param("project",project).param("owner",ActorContext.current()).param("stage",s.id()).param("run",s.sourceRunId())
                    .query((rs,n)->new Generation(rs.getString(1),rs.getString(2))).optional().orElse(null);
            var task=browser.stream().filter(b->b.run().equals(s.sourceRunId())&&b.stages().contains(s.id())).findFirst().orElse(null);
            // Following turns may reference the same stage, but its original
            // browser receipt must not disappear merely because the run changed.
            if(task==null) {
                var original=priorStages.stream().filter(p->p.id().equals(s.id())).map(Stage::sourceTaskId).findFirst().orElse("");
                task=browser.stream().filter(b->b.task().equals(original)&&b.stages().contains(s.id())).findFirst().orElse(null);
            }
            String state=steps.isEmpty()?"CAPTURED":"READY", taskState="";
            if(task!=null) {
                var status=task.result().get("status") instanceof Map<?,?> m?m:Map.of();
                var meta=task.result().get("metadata") instanceof Map<?,?> m?m:Map.of();
                taskState=Objects.toString(status.get("state"),"");
                String exactTask=task.task();
                boolean bound=impl!=null&&impl.definition().steps().stream().filter(x->steps.contains(x.id()))
                        .anyMatch(x->"TOOL".equals(x.kind())&&"browser.replay".equals(FixedToolCall.parse(json,x).tool())&&exactTask.equals(FixedToolCall.parse(json,x).arguments().get("sourceTask")));
                if(TERMINAL_BROWSER.contains(taskState)) state="NOT_STARTED".equals(meta.get("sourceSubmissionState"))?"CONTINUE_REQUIRED":"VERIFY_REQUIRED";
                else if("completed".equals(taskState)) state=bound?"READY":task.reconciliationError()!=null&&task.reconciliationError().startsWith("STATIC_VALIDATION:")?"CONTINUE_REQUIRED":"ARCHIVING";
                else state="IN_PROGRESS";
            } else if("STALE".equals(s.businessStatus())) state="CONTINUE_REQUIRED";
            else if(steps.isEmpty()) {
                if("RUNNING".equals(s.businessStatus())&&gen!=null&&"RUNNING".equals(gen.status()))state="IN_PROGRESS";
                else if("SUCCEEDED".equals(s.businessStatus()))state="ARCHIVING";
                else if("FAILED".equals(s.businessStatus())||gen!=null)state="CONTINUE_REQUIRED";
            }
            // A complete definition can run interactively before its first demonstration.
            // Keep script readiness separate from the success of a business run.
            if(impl!=null && "READY".equals(state) && task==null){
                for(var member:impl.definition().steps()){
                    if(!steps.contains(member.id()) || !"TOOL".equals(member.kind()))continue;
                    var call=FixedToolCall.parse(json,member);
                    if(!"browser.guided".equals(call.tool()))continue;
                    var binding=jdbc.sql("""
                        select m.status from guided_browser_binding b join manual_browser_component m on m.id=b.component_id
                        where b.slot_id=:slot and b.session_id=:session and b.project_id=:project and b.owner_id=:owner and b.stage_id=:stage
                        """).param("slot",call.arguments().get("slot")).param("stage",call.arguments().get("stage"))
                        .param("session",session).param("project",project).param("owner",ActorContext.current())
                        .query(String.class).optional();
                    if(binding.isEmpty()){taskState="GUIDED_DEMO";break;}
                    if(!"VERIFIED".equals(binding.get()))taskState="GUIDED_REPLAY";
                    else if(taskState.isEmpty())taskState="GUIDED_VERIFIED";
                }
            }
            projected.add(new Stage(s.id(),s.title(),s.goal(),s.sourceRunId(),s.businessStatus(),s.inputs(),s.outputs(),state,
                    steps.isEmpty()?"":impl.id(),steps,gen==null?"":gen.id(),task==null?"":task.task(),task==null?"":task.step(),taskState));
        }
        int ready=(int)projected.stream().filter(s->"READY".equals(s.state())).count();
        String state=ready==projected.size()?"READY":projected.stream().anyMatch(s->"VERIFY_REQUIRED".equals(s.state()))?"VERIFY_REQUIRED":
                projected.stream().anyMatch(s->"IN_PROGRESS".equals(s.state()))?"IN_PROGRESS":
                projected.stream().anyMatch(s->"ARCHIVING".equals(s.state()))?"ARCHIVING":ready>0?"PARTIAL_READY":"CAPTURED";
        var hash=HashSupport.sha256(json.writeValueAsString(projected));
        if(prior!=null&&hash.equals(prior.hash()))return prior.capture();
        var now=Instant.now();
        var capture=new Capture(prior==null?1:prior.capture().revision()+1,state,projected.size(),ready,List.copyOf(projected),now);
        var encoded=json.writeValueAsString(capture);
        if(prior==null)jdbc.sql("insert into workflow_capture(project_id,session_id,revision,content_hash,capture_json,updated_at) values(:p,:s,:v,:h,:j,:at)")
                .param("p",project).param("s",session).param("v",capture.revision()).param("h",hash).param("j",encoded).param("at",now).update();
        else jdbc.sql("update workflow_capture set revision=:v,content_hash=:h,capture_json=:j,updated_at=:at where project_id=:p and session_id=:s")
                .param("p",project).param("s",session).param("v",capture.revision()).param("h",hash).param("j",encoded).param("at",now).update();
        jdbc.sql("insert into workflow_capture_revision(project_id,session_id,revision,content_hash,capture_json,created_at) values(:p,:s,:v,:h,:j,:at)")
                .param("p",project).param("s",session).param("v",capture.revision()).param("h",hash).param("j",encoded).param("at",now).update();
        return capture;
    }
    void refreshRun(String run) {
        try {
            var scope=jdbc.sql("""
                    select r.session_id,c.project_id,r.effects_json from assistant_run r join assistant_plan p on p.id=r.plan_id
                    join assistant_context_snapshot c on c.id=p.context_snapshot_id where r.id=:run
                    """).param("run",run).query((rs,n)->new String[]{rs.getString(1),rs.getString(2),rs.getString(3)}).optional();
            scope.ifPresent(row->{var effects=json.readValue(row[2],Map.class);refresh(Objects.toString(effects.get("currentProjectId"),Objects.toString(effects.get("createdProjectId"),row[1])),row[0]);});
        } catch(RuntimeException failure){LOG.warn("Workflow capture pending for run {}",run,failure);}
    }
    void refreshBrowser(String task) {
        try { jdbc.sql("""
                select r.id from browser_agent_task b join assistant_plan_step s on s.id=b.step_id
                join assistant_run r on r.plan_id=s.plan_id and r.session_id=b.session_id
                where b.task_id=:task and b.owner_id=:owner and s.tool_name='browser.delegate' order by r.created_at desc limit 1
                """).param("task",task).param("owner",ActorContext.current()).query(String.class).optional().ifPresent(this::refreshRun);
        } catch(RuntimeException failure){LOG.warn("Workflow capture pending for browser receipt {}",task,failure);}
    }
    void reconcileMissing() {
        jdbc.sql("""
                select s.id,s.project_id,s.default_user_id from assistant_session s
                where exists(select 1 from assistant_run r join agent_work w on w.run_id=r.id where r.session_id=s.id)
                and not exists(select 1 from workflow_capture c where c.session_id=s.id and c.project_id=s.project_id)
                order by s.updated_at desc limit 20
                """).query((rs,n)->new String[]{rs.getString(1),rs.getString(2),rs.getString(3)}).list()
                .forEach(row->ActorContext.runAs(row[2],()->refresh(row[1],row[0])));
    }
}
