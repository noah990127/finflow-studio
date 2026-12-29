package com.finflow.studio.teamops;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Report work outcomes, never a member's private crew history or their prompts. */
@RestController
@RequestMapping("/api/teamops/{tenant}/impact")
public class TeamImpact {
    public record Deliveries(String source,long submitted,long assisted,long approved,long returned) {}
    public record Reuse(String category,String name,String project,int version,long uses,long forks) {}
    public record Comparison(String workflow,long samples,long modified,long rewritten,long manual,long assisted) {}
    public record Incident(String label,long attempts,long failures) {}
    public record Overview(Instant since,Instant asOf,List<Deliveries> deliveries,List<Reuse> methods,
                           List<Reuse> templates,List<Comparison> comparisons,List<Incident> incidents,boolean admin) {}
    public record Sample(int version,String workflow,Integer manual,Integer assisted,String changes) {}
    public record Update(@JsonDeserialize(using=TeamDecisions.WholeNumber.class) Integer version,
                         String workflow,
                         @JsonDeserialize(using=TeamDecisions.WholeNumber.class) Integer manual,
                         @JsonDeserialize(using=TeamDecisions.WholeNumber.class) Integer assisted,
                         String changes,
                         @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean remove,
                         @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed) {}

    private static final Set<String> WORKFLOWS=Set.of("REPORT","ANALYSIS","MEETING","REVIEW","PLAN","OTHER");
    private static final Set<String> CHANGES=Set.of("NONE","MINOR","MAJOR","REDONE");
    private final TeamDirectory directory;
    private final TaskQuery tasks;
    private final JdbcClient db;

    TeamImpact(TeamDirectory directory,TaskQuery tasks,JdbcClient db) {
        this.directory=directory;
        this.tasks=tasks;
        this.db=db;
    }

    private static <T> ResponseEntity<T> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    // Match Scope.manages. A unit assignment alone must not grant access to another project's work.
    private static final String MANAGED="""
            ((t.project_id='' and t.unit_id in (:units)) or
             (t.project_id in (:projects) and exists (
               select 1 from team_project p where p.tenant_id=t.tenant_id and p.id=t.project_id
                 and coalesce(p.unit_id,'')=t.unit_id)))
            """;

    private static Set<String> ids(Set<String> values) {
        return values.isEmpty()?Set.of("-"):values;
    }

    @GetMapping
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public ResponseEntity<Overview> overview(@PathVariable String tenant) {
        var scope=directory.scope(tenant);
        if (scope.managedProjects().isEmpty() && scope.managedUnits().isEmpty()) throw denied();
        Instant now=Instant.now(), since=now.minus(30,ChronoUnit.DAYS);
        var params=Map.<String,Object>of("tenant",tenant,"projects",ids(scope.managedProjects()),
                "units",ids(scope.managedUnits()),"since",Timestamp.from(since),"until",Timestamp.from(now));
        // The marker is a server-owned key on a successful task event. A user-provided note,
        // a spoofed request id or a private model step must never count as a team submission.
        // Revision ordering links a review to exactly one submission, even after rework.
        var deliveries=db.sql("""
                select origin,count(*) as submissions,sum(delegated) as assisted,
                  sum(case when delegated=1 and verdict='ACCEPT' then 1 else 0 end) as accepted,
                  sum(case when delegated=1 and verdict='RETURN' then 1 else 0 end) as rework
                from (
                  select e.action,case when e.details like '%"aiMemberDelegation":%' then 1 else 0 end as delegated,
                    case when t.source_type in ('welink_auto','meeting') then 'MEETING'
                         when t.source_type='playbook' then 'METHOD'
                         when t.source_type='agent' then 'AGENT'
                         when i.plan_id is not null then 'PLAN'
                         when t.source_type in ('email','integration') then 'EXTERNAL' else 'DIRECT' end as origin,
                    lead(e.action) over(partition by e.aggregate_id order by e.change_revision,e.created_at,e.id) as verdict
                  from team_event e join team_task t on e.tenant_id=t.tenant_id and t.id=e.aggregate_id
                  left join team_execution_item i on i.tenant_id=t.tenant_id and i.task_id=t.id
                  where e.tenant_id=:tenant and e.kind='task' and e.action in ('SUBMIT','RETURN','ACCEPT')
                    and e.created_at between :since and :until and e.change_revision is not null and
                """+MANAGED+"""
                ) attempts where action='SUBMIT' group by origin order by rework desc, submissions desc, origin
                """).params(params).query((r,i)->new Deliveries(r.getString(1),r.getLong(2),r.getLong(3),
                        r.getLong(4),r.getLong(5))).list();

        // No personal breakdown, no query filters and no small-cell totals from which to infer them.
        var comparisons=db.sql("""
                select s.workflow,count(*) as n,sum(case when s.changes='NONE' then 0 else 1 end),
                  sum(case when s.changes='REDONE' then 1 else 0 end),sum(s.manual_minutes),sum(s.assisted_minutes)
                from team_impact_sample s join team_task t on s.tenant_id=t.tenant_id and t.id=s.task_id
                where s.tenant_id=:tenant and t.owner=s.owner_id and t.status='ACCEPTED' and s.workflow is not null
                  and s.sampled_at between :since and :until and
                """+MANAGED+"""
                group by s.workflow having count(distinct s.owner_id)>=3 order by n desc,s.workflow
                """).params(params).query((r,i)->new Comparison(r.getString(1),r.getLong(2),r.getLong(3),
                        r.getLong(4),r.getLong(5),r.getLong(6))).list();

        var methods=db.sql("""
                select b.title,p.name,b.version,b.uses
                from team_playbook b join team_project p on p.tenant_id=b.tenant_id and p.id=b.project_id
                join team_task t on b.tenant_id=t.tenant_id and b.task_id=t.id and b.task_version=t.version
                  and b.project_id=t.project_id and t.status='ACCEPTED'
                where b.tenant_id=:tenant and b.project_id in (:projects) and b.state='PUBLISHED'
                  and b.expires_at>:until and b.uses>0 order by b.uses desc,b.title,b.id limit 5
                """).params(params).query((r,i)->new Reuse("PLAYBOOK",r.getString(1),r.getString(2),
                        r.getInt(3),r.getLong(4),0)).list();
        var templates=db.sql("""
                select b.title,p.name,b.version,b.uses,b.forks
                from team_flow_edition b join team_project p on p.tenant_id=b.tenant_id and p.id=b.project_id
                where b.tenant_id=:tenant and b.project_id in (:projects) and b.state='PUBLISHED'
                  and (b.uses>0 or b.forks>0) order by b.uses desc,b.forks desc,b.title,b.id limit 5
                """).params(params).query((r,i)->new Reuse("FLOW",r.getString(1),r.getString(2),
                        r.getInt(3),r.getLong(4),r.getLong(5))).list();

        // Governance calls have organization-level granularity. Do not project them onto a department.
        List<Incident> incidents=scope.admin()?db.sql("""
                select tool_name,count(*) as attempts,sum(case when outcome='FAILED' then 1 else 0 end) as failed
                from team_tool_call where tenant_id=:tenant and created_at between :since and :until
                  and outcome in ('OK','FAILED') and tool_name in (:names)
                group by tool_name having count(distinct actor)>=3 and sum(case when outcome='FAILED' then 1 else 0 end)>0
                order by failed desc,tool_name
                """).params(params).param("names",List.of(TeamGovernance.PROGRESS,TeamGovernance.MEETING,
                        TeamGovernance.INTAKE,TeamGovernance.DECISION,TeamGovernance.EXECUTION))
                .query((r,i)->new Incident(TeamGovernance.agent(r.getString(1)).label(),r.getLong(2),r.getLong(3))).list():List.of();
        return response(new Overview(since,now,deliveries,methods,templates,comparisons,incidents,scope.admin()));
    }

    private String owner(String tenant,String id) {
        var scope=directory.scope(tenant);
        var task=tasks.get(scope,id);
        if (!"ACCEPTED".equals(task.status) || !scope.actor().equals(task.owner)) throw denied();
        return scope.actor();
    }

    private Sample current(String tenant,String id,String owner) {
        return db.sql("""
                select version,workflow,manual_minutes,assisted_minutes,changes from team_impact_sample
                where tenant_id=? and task_id=? and owner_id=?
                """).params(tenant,id,owner).query((r,i)->new Sample(r.getInt(1),r.getString(2),
                        r.getObject(3,Integer.class),r.getObject(4,Integer.class),r.getString(5))).optional()
                .orElse(new Sample(0,null,null,null,null));
    }

    @GetMapping("/tasks/{id}")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public ResponseEntity<Sample> read(@PathVariable String tenant,@PathVariable String id) {
        return response(current(tenant,id,owner(tenant,id)));
    }

    @PostMapping(value="/tasks/{id}",consumes="application/json")
    @Transactional
    public ResponseEntity<Sample> save(@PathVariable String tenant,@PathVariable String id,@RequestBody Update update) {
        if (!update.confirmed() || update.version()==null || update.version()<0) throw denied();
        boolean remove=update.remove();
        if (!remove && (update.workflow()==null || !WORKFLOWS.contains(update.workflow())
                || update.changes()==null || !CHANGES.contains(update.changes())
                || update.manual()==null || update.manual()<1 || update.manual()>10080
                || update.assisted()==null || update.assisted()<0 || update.assisted()>10080))
            throw new IllegalArgumentException("请核对流程、修改程度和实际人工分钟数");
        String actor=directory.actor();
        if (db.sql("select id from team_task where tenant_id=? and id=? and owner=? and status='ACCEPTED' for update")
                .params(tenant,id,actor).query(String.class).optional().isEmpty()) throw denied();
        owner(tenant,id);
        var prior=current(tenant,id,actor);
        var wanted=new Sample(update.version()+1,remove?null:update.workflow(),remove?null:update.manual(),
                remove?null:update.assisted(),remove?null:update.changes());
        if (wanted.equals(prior)) return response(prior);
        if (prior.version()!=update.version() || (remove && prior.workflow()==null))
            throw new IllegalStateException("记录已变更，请重新打开后核对");
        if (prior.version()==0)
            db.sql("""
                    insert into team_impact_sample(workflow,manual_minutes,assisted_minutes,changes,version,
                      sampled_at,tenant_id,task_id,owner_id) values(?,?,?,?,?,current_timestamp,?,?,?)
                    """).params(wanted.workflow(),wanted.manual(),wanted.assisted(),wanted.changes(),
                         wanted.version(),tenant,id,actor).update();
        else
            db.sql("""
                    update team_impact_sample set workflow=?,manual_minutes=?,assisted_minutes=?,changes=?,
                      version=?,sampled_at=current_timestamp where tenant_id=? and task_id=? and owner_id=?
                    """).params(wanted.workflow(),wanted.manual(),wanted.assisted(),wanted.changes(),
                         wanted.version(),tenant,id,actor).update();
        return response(wanted);
    }
}
