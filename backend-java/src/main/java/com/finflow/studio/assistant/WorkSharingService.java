package com.finflow.studio.assistant;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.project.*;
import com.finflow.studio.workspace.*;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.deliverable.DeliverableService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/** Access gateway only. Definitions, runs, snapshots and artifacts remain native fixed work. */
@Service
public class WorkSharingService {
    private final JdbcClient jdbc; private final FixedWorkService fixed; private final ProjectService projects;
    private final WorkspaceResourceService workspace; private final KnowledgeService files; private final DeliverableService deliverables;
    private final FixedAccountService accounts; private final TransactionTemplate tx; private final ObjectMapper json;
    public WorkSharingService(JdbcClient jdbc,FixedWorkService fixed,ProjectService projects,WorkspaceResourceService workspace,KnowledgeService files,DeliverableService deliverables,FixedAccountService accounts,TransactionTemplate tx,ObjectMapper json){
        this.jdbc=jdbc;this.fixed=fixed;this.projects=projects;this.workspace=workspace;this.files=files;this.deliverables=deliverables;this.accounts=accounts;this.tx=tx;this.json=json;
    }
    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.FORBIDDEN)
    public static class Denied extends RuntimeException { public Denied(){super("没有这项工作流的访问或执行权限");} }
    public record Grant(String username,String permission){}
    public record Publish(String definitionId,String inputResourceId,List<Grant> grants){}
    public record Submission(String requestId,String text){}
    public record Link(String id,String projectId,String projectName,String sessionId,String title,String permission,String sharedBy){}
    public record State(String id,Project project,AgentWorkService.Work work,FixedWorkService.State fixed,List<WorkspaceModels.Resource> resources,String permission,List<Grant> grants,boolean outdated,String inputResourceId,String viewer){}
    private record Share(String id,String project,String session,String definition,String owner,String input){}
    private Share load(String id){return jdbc.sql("select w.* from work_share w join project p on p.id=w.project_id where w.id=:id and p.deleted=false").param("id",id)
            .query((r,n)->new Share(r.getString("id"),r.getString("project_id"),r.getString("session_id"),r.getString("definition_id"),r.getString("owner_id"),r.getString("input_resource_id"))).optional().orElseThrow(Denied::new);}
    private String permission(Share s){if(s.owner.equals(ActorContext.current()))return "OWNER";
        return jdbc.sql("select permission from work_share_grant where share_id=:id and username=:actor").param("id",s.id).param("actor",ActorContext.current()).query(String.class).optional().orElseThrow(Denied::new);}
    private <T>T asOwner(Share s,Supplier<T> operation){try(var ignored=ActorContext.bind(s.owner)){return operation.get();}}
    public List<Link> list(){
        return jdbc.sql("select w.id from work_share w join project p on p.id=w.project_id where p.deleted=false and (w.owner_id=:actor or exists(select 1 from work_share_grant g where g.share_id=w.id and g.username=:actor)) order by w.created_at desc")
                .param("actor",ActorContext.current()).query(String.class).list().stream().map(id->{var s=load(id);var role=permission(s);return asOwner(s,()->new Link(id,s.project,projects.get(s.project).name(),s.session,fixed.definition(s.project,s.session,s.definition).implementation().title(),role,s.owner));}).toList();
    }
    public State application(String project,String session) {
        projects.get(project);
        var definition = fixed.state(project,session).definition();
        if (definition == null) throw new IllegalStateException("请先搭建工作流");
        var existing = jdbc.sql("select id from work_share where project_id=:project and session_id=:session and owner_id=:owner")
                .param("project",project).param("session",session).param("owner",ActorContext.current()).query(String.class).optional();
        if (existing.isPresent()) return state(existing.get());
        var inputs = definition.implementation().steps().stream().flatMap(s -> s.inputs().stream())
                .filter(i -> i.resourceId()!=null && (i.previousOutput()==null || i.previousOutput().isBlank()))
                .filter(i -> Set.of("request","user_input","requirements").contains(i.alias())).map(i -> i.resourceId()).distinct().toList();
        if (inputs.size()!=1) throw new IllegalStateException("这项旧工作尚未连接自然语言输入，请在搭建对话中为工序绑定request输入后使用");
        return publish(project,session,new Publish(definition.id(),inputs.getFirst(),List.of()));
    }
    public State publish(String project,String session,Publish request){
        projects.get(project);
        if(request==null || request.grants()==null || request.grants().size()>100)throw new IllegalArgumentException("分享成员无效");
        var actor=ActorContext.current();
        for(var g:request.grants())if(g==null || !accounts.exists(g.username()) || !Set.of("RUN","VIEW").contains(g.permission()) || actor.equals(g.username()))throw new IllegalArgumentException("分享账号或权限不合法");
        if(request.grants().stream().map(Grant::username).distinct().count()!=request.grants().size())throw new IllegalArgumentException("分享账号重复");
        var id=tx.execute(status->{
            jdbc.sql("select id from assistant_session where id=:id for update").param("id",session).query(String.class).single();
            var d=fixed.state(project,session).definition();
            if(d==null || !d.id().equals(request.definitionId()))throw new IllegalStateException("请先固化工序，或刷新最新版本后分享");
            if(d.implementation().steps().stream().flatMap(step->step.inputs().stream()).anyMatch(i->"_execution".equalsIgnoreCase(i.alias())))throw new IllegalArgumentException("_execution为系统保留输入别名");
            if(d.implementation().steps().stream().flatMap(s->s.inputs().stream()).noneMatch(i->Objects.equals(i.resourceId(),request.inputResourceId()) && (i.previousOutput()==null || i.previousOutput().isBlank())))throw new IllegalArgumentException("请选择可替换的输入资源");
            if(!files.get(request.inputResourceId()).name().toLowerCase(Locale.ROOT).matches(".*\\.(md|txt)$"))throw new IllegalArgumentException("共享自然语言输入必须绑定文本资料");
            for(var step:d.implementation().steps())if("TOOL".equals(step.kind()) && !Set.of("table.update","presentation.render","document.render").contains(FixedToolCall.parse(json,step).tool()))throw new IllegalArgumentException("当前分享支持固定提示词、只读SQL、台账和成果渲染工具；其他工具须先接入独立授权");
            var existing=jdbc.sql("select id from work_share where session_id=:session").param("session",session).query(String.class).optional();
            var key=existing.orElseGet(()->UUID.randomUUID().toString());
            if(existing.isEmpty())jdbc.sql("insert into work_share(id,project_id,session_id,definition_id,owner_id,input_resource_id,created_at) values(:id,:project,:session,:definition,:owner,:input,:now)")
                    .param("id",key).param("project",project).param("session",session).param("definition",d.id()).param("owner",actor).param("input",request.inputResourceId()).param("now",Instant.now()).update();
            else jdbc.sql("update work_share set definition_id=:definition,input_resource_id=:input where id=:id").param("definition",d.id()).param("input",request.inputResourceId()).param("id",key).update();
            jdbc.sql("delete from work_share_grant where share_id=:id").param("id",key).update();
            for(var g:request.grants())jdbc.sql("insert into work_share_grant(share_id,username,permission) values(:id,:user,:permission)").param("id",key).param("user",g.username()).param("permission",g.permission()).update();
            audit(key,"PUBLISH",json.writeValueAsString(request.grants()));return key;
        });return state(id);
    }
    private void audit(String id,String action,String target){jdbc.sql("insert into work_share_audit(id,share_id,actor_id,action,target,created_at) values(:key,:id,:actor,:action,:target,:now)")
            .param("key",UUID.randomUUID().toString()).param("id",id).param("actor",ActorContext.current()).param("action",action).param("target",target).param("now",Instant.now()).update();}
    public State state(String id){var s=load(id);var role=permission(s);var viewer=ActorContext.current();return asOwner(s,()->{
        var current=fixed.state(s.project,s.session);var d=fixed.definition(s.project,s.session,s.definition);
        var runs=current.runs().stream().filter(r->r.definitionId().equals(s.definition)).toList();
        var fixedState=new FixedWorkService.State(d,runs,current.definition().id().equals(d.id())?current.artifacts():List.of(),null,null,current.submissionBlocked());
        var projectResources=workspace.get(s.project).resources();
        var initial=d.implementation().steps().stream().map(step->new FixedWorkService.StageResult(step.id(),step.title(),"PENDING",step.inputs().stream().flatMap(i->projectResources.stream().filter(r->r.id().equals(i.resourceId())).map(r->new FixedWorkService.Bound(r.id(),r.currentVersion(),r.name(),"FILE"))).toList(),null,"")).toList();
        var stages=runs.isEmpty()?BusinessWorkProjection.project(d.implementation(),initial):runs.getFirst().businessStages();
        var description = jdbc.sql("""
                select w.description, tp.plan_json from fixed_work_definition d
                left join agent_work w on w.run_id=d.source_run_id
                left join technical_workflow_plan tp on tp.run_id=d.source_run_id and w.description is null
                where d.id=:id
                """).param("id",d.id()).query((row,n) -> AgentWorkService.displayDescription(
                        row.getString("description"), row.getString("plan_json"), json)).optional().orElse(null);
        var work=new AgentWorkService.Work(d.id(),s.session,d.implementation().title(),runs.isEmpty()?"PENDING":runs.getFirst().status(),runs.isEmpty()?"":runs.getFirst().error(),d.implementation().title(),d.createdAt(),stages,Map.of(),description);
        var ids=new HashSet<String>();d.implementation().steps().forEach(step->step.inputs().forEach(i->{if(i.resourceId()!=null)ids.add(i.resourceId());}));
        runs.forEach(r->{r.snapshot().values().forEach(b->ids.add(b.resourceId()));r.stages().forEach(step->{if(step.output()!=null){ids.add(step.output().resourceId());step.output().visibleOutputs().forEach(file->ids.add(file.resourceId()));if(step.output().executionRecord()!=null)ids.add(step.output().executionRecord().resourceId());}});});
        fixedState.artifacts().forEach(a->ids.add(a.resourceId()));
        var resources=projectResources.stream().filter(r->ids.contains(r.id())).toList();
        var grants=role.equals("OWNER")?jdbc.sql("select username,permission from work_share_grant where share_id=:id order by username").param("id",id).query((r,n)->new Grant(r.getString(1),r.getString(2))).list():List.<Grant>of();
        return new State(id,projects.get(s.project),work,fixedState,resources,role,grants,!current.definition().id().equals(s.definition),s.input,viewer);
    });}
    public FixedWorkService.Run repeat(String id,Submission request){return submit(id,request,true);}
    public FixedWorkService.Run submit(String id,Submission request){return submit(id,request,false);}
    private FixedWorkService.Run submit(String id,Submission request,boolean repeat){var s=load(id);var role=permission(s);if(!Set.of("OWNER","RUN").contains(role))throw new Denied();
        if(request==null || request.requestId()==null || !request.requestId().matches("[a-zA-Z0-9-]{8,64}"))throw new IllegalArgumentException("提交编号无效");
        String actor=ActorContext.current();String key=UUID.nameUUIDFromBytes(json.writeValueAsString(List.of(id,actor,request.requestId())).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        return tx.execute(status->{
            // Publish and submit acquire the native session lock before the share lock.
            jdbc.sql("select id from assistant_session where id=:id for update").param("id",s.session).query(String.class).single();
            jdbc.sql("select id from work_share where id=:id for update").param("id",id).query(String.class).single();
            var latest=load(id);
            if(!Set.of("OWNER","RUN").contains(permission(latest)))throw new Denied();
            var result=asOwner(latest,()->repeat ? fixed.repeat(latest.project,latest.session,new FixedWorkService.Start(latest.definition,key),actor,id) : fixed.submitInput(latest.project,latest.session,new FixedWorkService.Start(latest.definition,key),latest.input,request.text(),actor,id));
            audit(id,"SUBMIT",result.id());return result;
        });
    }
    public FixedWorkService.Run resume(String id,String run,FixedWorkService.Resume request) {
        var s=load(id); var role=permission(s); var state=state(id);
        var previous=state.fixed().runs().stream().filter(r->r.id().equals(run)).findFirst().orElseThrow(Denied::new);
        if(!"OWNER".equals(role) && !("RUN".equals(role) && previous.actor().equals(ActorContext.current()))) throw new Denied();
        if(request==null || request.requestId()==null || !request.requestId().matches("[A-Za-z0-9-]{8,64}")) throw new IllegalArgumentException("恢复请求编号无效");
        var key=UUID.nameUUIDFromBytes((id+":"+ActorContext.current()+":"+request.requestId()).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        var result=asOwner(s,()->fixed.resume(s.project,s.session,run,new FixedWorkService.Resume(key)));
        audit(id,"RESUME",result.id()); return result;
    }
    public void cancel(String id,String run){var s=load(id);var role=permission(s);var state=state(id);var r=state.fixed.runs().stream().filter(v->v.id().equals(run)).findFirst().orElseThrow(Denied::new);
        if(!"OWNER".equals(role) && !("RUN".equals(role) && r.actor().equals(ActorContext.current())))throw new Denied();
        asOwner(s,()->{fixed.cancel(s.project,s.session,run);return null;});audit(id,"CANCEL",run);
    }
    public <T>T resource(String id,String resource,Supplier<T> operation){var s=load(id);permission(s);
        if(state(id).resources().stream().noneMatch(r->r.id().equals(resource)))throw new Denied();return asOwner(s,operation);
    }
    public Map<String,Object> details(String id,String run){var s=load(id);permission(s);if(state(id).fixed.runs().stream().noneMatch(r->r.id().equals(run)))throw new Denied();return asOwner(s,()->fixed.executionDetails(s.project,s.session,run));}
    <T> T inAuthorizedWork(String id, java.util.function.Function<String,T> operation) {
        var s=load(id); permission(s); return asOwner(s,()->operation.apply(s.session));
    }
    void authorizeAccess(String id) { permission(load(id)); }
}
