package com.finflow.studio.assistant;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/** Employee authorizes the exact current private member revisions for one active team project. */
@Service
public class TeamDraftPolicy {
    public record Project(String tenantId,String tenantName,String projectId,String projectName,
                          boolean enabled,boolean changed,String revision) {}
    public record Activity(String tenantId,String projectId,String taskId,String title,String status,String reason) {}
    public record View(List<Project> projects,List<String> members,List<Activity> activity) {}
    public static class Flag extends ValueDeserializer<Boolean> {
        @Override public Boolean deserialize(JsonParser parser,DeserializationContext context) {
            return parser.getBooleanValue();
        }
    }
    public record Save(String tenantId,String projectId,@JsonDeserialize(using=Flag.class) Boolean enabled,
                       String revision,@JsonDeserialize(using=Flag.class) Boolean confirmed) {}
    record Scope(String tenant,String tenantName,String project,String name,String hash,long revision,
                 boolean enabled,String saved) {
        boolean active() { return enabled && hash.equals(saved); }
        String token() { return HashSupport.sha256(hash+"/"+revision+"/"+enabled); }
        Project view() { return new Project(tenant,tenantName,project,name,active(),enabled && !active(),token()); }
    }

    private final JdbcTemplate db;
    private final AgentCrewCatalog catalog;

    public TeamDraftPolicy(JdbcTemplate db,AgentCrewCatalog catalog) {
        this.db=db;
        this.catalog=catalog;
    }

    private static AccessDeniedException denied() { return new AccessDeniedException("请核对本人项目和 AI 成员授权"); }
    private static String actor() {
        if (!ActorContext.isBound() || "default".equalsIgnoreCase(ActorContext.current())) throw denied();
        return ActorContext.current();
    }

    private List<Scope> scopes(List<AgentCrewCatalog.Crew> members,String tenant,String project) {
        String actor=actor();
        String signature=members.stream().map(m->m.id()+"/"+m.version()).sorted().collect(Collectors.joining(","));
        String query="""
                select p.tenant_id,t.name,p.id,p.name,u.session_version,m.version,p.version,
                       g.revision,g.enabled,g.scope_hash
                from team_member m join user_account u on u.username=m.username
                join team_tenant t on m.tenant_id=t.id join team_project p on p.tenant_id=t.id
                left join team_draft_policy g on g.actor=m.username and g.tenant_id=t.id and g.project_id=p.id
                where m.username=? and m.enabled and u.enabled and p.status='ACTIVE'
                  and (p.owner=m.username or exists(select 1 from team_project_member v where v.tenant_id=t.id
                        and v.project_id=p.id and v.username=m.username))
                """;
        if (tenant!=null) query+=" and t.id=? and p.id=?";
        return db.query(query+" order by t.name,p.name,t.id,p.id",(r,n)-> {
            String stamp=HashSupport.sha256(String.join("\n",actor,r.getString(1),r.getString(3),
                    r.getString(5),r.getString(6),r.getString(7),signature));
            return new Scope(r.getString(1),r.getString(2),r.getString(3),r.getString(4),stamp,
                    r.getLong(8),r.getBoolean(9),r.getString(10));
        },tenant==null ? new Object[]{actor} : new Object[]{actor,tenant,project});
    }
    private Scope scope(String tenant,String project,List<AgentCrewCatalog.Crew> members) {
        if (tenant==null || project==null) throw denied();
        return scopes(members,tenant,project).stream().findFirst().orElseThrow(TeamDraftPolicy::denied);
    }

    @Transactional(readOnly=true)
    public View view() {
        String actor=actor();
        var members=catalog.list();
        var projects=scopes(members,null,null).stream().map(Scope::view)
                .sorted(Comparator.comparing(Project::enabled).reversed()).toList();
        var progress=db.query("""
                select j.tenant_id,j.project_id,j.task_id,t.title,
                       case when j.task_version<>t.version then 'STALE'
                            when j.state='STARTED' then coalesce(r.status,'REMOVED') else j.state end,j.reason
                from team_draft_job j join team_task t on t.tenant_id=j.tenant_id and t.id=j.task_id
                  and t.project_id=j.project_id and t.owner=j.actor
                join team_member m on m.tenant_id=j.tenant_id and m.username=j.actor and m.enabled
                left join assistant_crew_run r on r.id=j.run_id and r.owner_id=j.actor
                where j.actor=? and t.status='IN_PROGRESS' and not t.transfer_pending
                order by j.created_at desc,j.id limit 15
                """,(r,n)->new Activity(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                        r.getString(5),r.getString(6)),actor);
        return new View(projects,members.stream().map(AgentCrewCatalog.Crew::name).toList(),
                progress.stream().filter(row->projects.stream().anyMatch(p->p.tenantId().equals(row.tenantId())
                        && p.projectId().equals(row.projectId()))).toList());
    }

    void lockOwner() {
        if (db.queryForList("select username from user_account where username=? and enabled=true for update",
                actor()).isEmpty()) throw denied();
    }

    @Transactional
    public View save(Save request) {
        if (request==null || !Boolean.TRUE.equals(request.confirmed()) || request.enabled()==null)
            throw new IllegalArgumentException("请先确认授权范围");
        lockOwner();
        String actor=actor(),tenant=request.tenantId(),project=request.projectId();
        var members=catalog.list();
        var row=scope(tenant,project,members);
        if (!row.token().equals(request.revision())) throw new IllegalStateException("授权或成员已变化，请刷新后重新核对");
        if (request.enabled() && members.isEmpty()) throw new IllegalArgumentException("请先创建私人 AI 成员");
        if (request.enabled()==row.active() && row.enabled()==row.active()) return view();
        if (row.revision()==0) db.update("""
                insert into team_draft_policy(tenant_id,actor,project_id,revision,enabled,scope_hash)
                    values(?,?,?,1,?,?)
                """,tenant,actor,project,request.enabled(),row.hash());
        else db.update("""
                update team_draft_policy set enabled=?,scope_hash=?,revision=revision+1
                where tenant_id=? and actor=? and project_id=?
                """,request.enabled(),row.hash(),tenant,actor,project);
        db.update("""
                update team_draft_job set state='CANCELED',reason='原授权已停止',lease_id=null
                where tenant_id=? and actor=? and project_id=? and state in ('QUEUED','ROUTING')
                """,tenant,actor,project);
        db.update("""
                update assistant_crew_run set status='CANCELED',lease_owner=null,lease_until=null
                where owner_id=? and status='RUNNING' and id in
                    (select run_id from team_draft_job where tenant_id=? and actor=? and project_id=?)
                """,actor,tenant,actor,project);
        return view();
    }

    List<AgentCrewCatalog.Crew> require(String tenant,String project,long revision) {
        var members=catalog.list();
        var row=scope(tenant,project,members);
        if (!row.active() || row.revision()!=revision || members.isEmpty()) throw denied();
        return members;
    }

    // Only while producing drafts. Completed files can still be reviewed or delivered manually after pausing.
    boolean checkRun(String run) {
        var rows=db.query("""
                select tenant_id,project_id,revision,actor from team_draft_job where run_id=?
                """,(r,n)->new Grant(r.getString(1),r.getString(2),r.getLong(3),r.getString(4)),run);
        for (var row:rows) {
            if (!Objects.equals(row.actor,actor())) throw denied();
            require(row.tenant,row.project,row.revision);
        }
        return !rows.isEmpty();
    }
    private record Grant(String tenant,String project,long revision,String actor) {}
}
