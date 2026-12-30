package com.finflow.studio.assistant;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.teamops.TeamCrewTasks;
import com.finflow.studio.teamops.WeTaskAutomationGuard;
import com.finflow.studio.teamops.WeTaskInbox;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A private conversation is bound to one employee's external item, never to a team task.
 * The employee chooses any source versions explicitly. Only a submitted run's immutable
 * office output may leave this service, never model context, private files or prompts.
 */
@Service
public class WeTaskCrewSessions {
    public record Latest(String id,String name,String title,String status,int completed,int total,Instant createdAt,
                         boolean hasArtifact,long taskVersion) {}
    public record Session(String sessionId,String projectName,Latest latest) {}
    public record Artifact(byte[] bytes,String name,String mediaType,int version,String checksum) {}
    public record Reviewed(String resourceId,int version,String checksum) {}
    private record Binding(String tenant,String key,String external,String project) {}
    private static final int MAX_BYTES=20*1024*1024;
    public static final int MAX_TOTAL=40*1024*1024;

    private final JdbcTemplate db;
    private final JsonMapper json;
    private final WeTaskInbox inbox;
    private final WeTaskAutomationGuard guard;
    private final AssistantService assistant;
    private final ProjectService projects;
    private final TeamCrewTasks tasks;
    private final DeliverableService files;
    private final com.finflow.studio.teamops.CrewSystems systems;

    public WeTaskCrewSessions(JdbcTemplate db,JsonMapper json,WeTaskInbox inbox,AssistantService assistant,
                              ProjectService projects,TeamCrewTasks tasks,DeliverableService files,
                              WeTaskAutomationGuard guard,com.finflow.studio.teamops.CrewSystems systems) {
        this.systems=systems;
        this.guard=guard;
        this.db=db;
        this.json=json;
        this.inbox=inbox;
        this.assistant=assistant;
        this.projects=projects;
        this.tasks=tasks;
        this.files=files;
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("请从本人的 WeTask 待办重新打开委派");
    }

    private static String actor() {
        if (!ActorContext.isBound()) throw denied();
        return ActorContext.current();
    }

    private String employeeHash(String tenant) {
        return db.queryForList("select employee_hash from team_wetask_todo_read where tenant_id=? and username=?",
                String.class,tenant,actor()).stream().findFirst().orElseThrow(WeTaskCrewSessions::denied);
    }

    @Transactional(readOnly=true)
    public Session lookup(String tenant,String projectKey,String external,long version) {
        inbox.requireCurrent(tenant,projectKey,external,version);
        return existing(tenant,projectKey,external,employeeHash(tenant));
    }

    private Session existing(String tenant,String projectKey,String external,String employee) {
        String session=db.queryForList("""
                select c.session_id from assistant_crew_wetask_session c
                join assistant_session s on s.id=c.session_id and s.default_user_id=c.owner_id and s.project_id=c.project_id
                join project p on p.id=c.project_id and p.owner_id=c.owner_id
                where c.owner_id=? and c.employee_hash=? and c.tenant_id=? and c.project_key=? and c.external_id=?
                and s.status='ACTIVE' and not p.deleted
                """,String.class,actor(),employee,tenant,projectKey,external).stream().findFirst().orElse("");
        if (session.isEmpty()) return new Session("","",null);
        Latest latest=db.query("""
                select id,name,title,status,completed,total,created_at,work_json from assistant_crew_run
                where session_id=? and owner_id=? and work_json is not null order by created_at desc,id desc limit 1
                """,(r,n)->{
            var work=json.readValue(r.getString("work_json"),CrewJobs.Work.class);
            return new Latest(r.getString("id"),r.getString("name"),r.getString("title"),r.getString("status"),
                    r.getInt("completed"),r.getInt("total"),r.getTimestamp("created_at").toInstant(),
                    work.output()!=null && "SUCCEEDED".equals(r.getString("status")),work.wetaskVersion());
        },session,actor()).stream().findFirst().orElse(null);
        return new Session(session,projects.get(assistant.getSession(session).projectId()).name(),latest);
    }

    @Transactional
    public Session open(String tenant,String projectKey,String external,long version,String projectId) {
        // Serialize only this employee's tabs. Double clicks and reloads reuse the private history.
        if (db.queryForList("select username from user_account where username=? and enabled=true for update",
                String.class,actor()).isEmpty()) throw denied();
        inbox.requireCurrent(tenant,projectKey,external,version);
        String employee=employeeHash(tenant);
        var current=existing(tenant,projectKey,external,employee);
        if (!current.sessionId().isEmpty()) return current;
        var project=projectId!=null && !projectId.isBlank() ? projects.get(projectId)
                : projects.list().stream().filter(p->"我的 WeTask 工作".equals(p.name())).findFirst()
                        .orElseGet(()->projects.create("我的 WeTask 工作","个人资料与交付物"));
        String session=assistant.createSession(project.id(),"WeTask 个人委派").id();
        db.update("""
                insert into assistant_crew_wetask_session(session_id,project_id,owner_id,tenant_id,employee_hash,project_key,external_id)
                values(?,?,?,?,?,?,?)
                """,session,project.id(),actor(),tenant,employee,projectKey,external);
        return new Session(session,project.name(),null);
    }

    // Keep the private result and the pending review stable across every tab. Reads and
    // cancellation are still available. The caller holds the same employee lock as enrollment.
    void requireManual(String session) {
        var link=binding(session);
        if (link==null) return;
        var current=inbox.requireCurrent(link.tenant(),link.key(),link.external()).automation();
        if (current!=null && Set.of("ROUTING","GATHERING","QUEUED","RUNNING","REVIEW","SUBMITTING").contains(current.state()))
            throw new IllegalStateException("工单正在自动处理或等待审核，请先切换为手动处理");
    }

    // Called by AgentCrewRuns inside the employee's locked submission transaction. Include
    // inactive sessions: deleting a private project must not silently authorize a paid rerun.
    String beginAutomatic(String id,WeTaskInbox.Item item,AgentCrewCatalog.Crew member,String lease) {
        var current=inbox.requireCurrent(item.tenantId(),item.projectKey(),item.externalId(),item.version());
        guard.requireStart(id,current,member);
        // requireStart holds the job row. A timed-out dispatcher must not beat its successor.
        if (db.queryForList("select 1 from team_wetask_auto_job where id=? and lease_id=? and due_at>?",
                id,lease,java.sql.Timestamp.from(Instant.now())).isEmpty()) throw denied();
        if (Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from assistant_crew_wetask_session c
                    join assistant_crew_run r on r.session_id=c.session_id and r.owner_id=c.owner_id
                    where c.owner_id=? and c.employee_hash=? and c.tenant_id=? and c.project_key=? and c.external_id=?)
                """,Boolean.class,actor(),employeeHash(item.tenantId()),item.tenantId(),item.projectKey(),item.externalId())))
            throw new AccessDeniedException("这张工单已有 AI 协作记录，请本人决定是否继续");
        return open(item.tenantId(),item.projectKey(),item.externalId(),item.version(),null).sessionId();
    }

    void linkAutomatic(String id,String session,String run) {
        if (db.update("""
                update team_wetask_auto_job set state='RUNNING',session_id=?,run_id=?,updated_at=current_timestamp
                where id=? and actor=? and state='QUEUED'
                """,session,run,id,actor())!=1) throw denied();
    }

    private Binding binding(String session) {
        return db.query("""
                select c.tenant_id,c.project_key,c.external_id,c.project_id,
                    c.employee_hash=r.employee_hash and c.owner_id=? and c.owner_id=s.default_user_id
                        and s.project_id=c.project_id and s.status='ACTIVE' and p.owner_id=c.owner_id and not p.deleted as valid
                from assistant_crew_wetask_session c
                join assistant_session s on s.id=c.session_id
                join project p on p.id=c.project_id
                left join team_wetask_todo_read r on r.username=c.owner_id and r.tenant_id=c.tenant_id
                where c.session_id=?
                """,(r,n)->{
            if (!r.getBoolean("valid")) throw denied();
            return new Binding(r.getString(1),r.getString(2),r.getString(3),r.getString(4));
        },actor(),session).stream().findFirst().orElse(null);
    }

    boolean isBound(String session) { return binding(session)!=null; }

    void access(String session) {
        var link=binding(session);
        if (link!=null && inbox.requireCurrent(link.tenant(),link.key(),link.external()).version()<=0) throw denied();
    }

    // A later progress-only update should not prevent a human from submitting a reviewed artifact.
    // If the task itself changed, a fresh run is required. Only an automation job's own
    // acknowledged progress may advance its execution revision.
    private String requirements(WeTaskInbox.Item item) {
        return HashSupport.sha256(json.writeValueAsString(List.of(item.title(),Objects.toString(item.description(),""))));
    }

    private WeTaskInbox.Item current(Binding link,CrewJobs.Work work) {
        if (link==null || work==null || work.wetaskVersion()==null || work.target()!=null || work.report()!=null)
            throw denied();
        if (work.automationId()==null)
            return inbox.requireCurrent(link.tenant(),link.key(),link.external(),work.wetaskVersion());
        var item=inbox.requireCurrent(link.tenant(),link.key(),link.external());
        guard.requireRunning(work.automationId(),item,work.wetaskVersion());
        return item;
    }

    CrewJobs.Work prepare(String session,CrewJobs.Work work,String input) {
        var link=binding(session);
        if (link==null) {
            if (work!=null && work.wetaskVersion()!=null) throw denied();
            return work;
        }
        var item=current(link,work);
        CrewBrief.ticket(item.title(),item.description()).require(input,false);
        if (work.wetaskRequirements()!=null) return work; // retry, verified before execution
        if (work.browser()!=null && work.browser().tools().contains(WebObjective.GOAL)) {
            // Verify the original destinations before the privacy layer strips every link.
            work.browser().checkUrls(item.title()+"\n"+Objects.toString(item.description(),""));
        }
        String instruction="工单名称　" + item.title() + "\n说明　" + Objects.toString(item.description(),"");
        if (work.browser()!=null && work.browser().tools().contains(WebObjective.MEMORY)) {
            var c=work.browser();
            if (!link.tenant().equals(c.tenantId())) throw denied();
            instruction=systems.checkLinks(link.tenant(),c,instruction);
        }
        var text=instruction
                + "\n状态　" + item.status() + "\n优先级　" + Objects.toString(item.priority(),"")
                + "\n进度　" + (item.progress()==null ? "未提供" : item.progress()+"%")
                + "\n截止时间　" + Objects.toString(item.dueAt(),"未提供");
        return work.withWeTask(tasks.minimized(link.tenant(),CrewPlan.withoutLinks(text)),requirements(item));
    }

    String verify(String session,CrewJobs.Work work) {
        var link=binding(session);
        var item=current(link,work);
        if (!requirements(item).equals(work.wetaskRequirements())) throw denied();
        return link.tenant();
    }

    void checkForReview(String session,CrewJobs.Work work) {
        var link=binding(session);
        if (link==null || work.target()!=null || work.wetaskVersion()==null) throw denied();
        var item=inbox.requireCurrent(link.tenant(),link.key(),link.external());
        if (work.wetaskVersion()>item.version() || !requirements(item).equals(work.wetaskRequirements()))
            throw new IllegalStateException("工单要求已改变，请按最新要求重新委派");
    }

    /** This method never sends data. The caller must require an explicit, versioned submit action. */
    public Artifact artifact(String tenantId,String projectKey,String externalId,long version,String sessionId,String runId) {
        return artifacts(tenantId,projectKey,externalId,version,sessionId,runId,null).getFirst();
    }

    /** Legacy clients can only submit a run with one output. A multi-file review binds the exact ordered list. */
    public List<Artifact> artifacts(String tenantId,String projectKey,String externalId,long version,
                                    String sessionId,String runId,List<Reviewed> reviewed) {
        var link=binding(sessionId);
        if (link==null || !link.tenant().equals(tenantId) || !link.key().equals(projectKey)
                || !link.external().equals(externalId)) throw denied();
        var item=inbox.requireCurrent(tenantId,projectKey,externalId,version);
        var work=db.query("""
                select work_json from assistant_crew_run where session_id=? and owner_id=? and id=?
                and status='SUCCEEDED' and work_json is not null
                """,(r,n)->json.readValue(r.getString(1),CrewJobs.Work.class),sessionId,actor(),runId)
                .stream().findFirst().orElseThrow(WeTaskCrewSessions::denied);
        var outputs=work.artifacts();
        if (work.output()==null || outputs.isEmpty() || outputs.size()>4 || !work.output().equals(outputs.getFirst())
                || work.wetaskVersion()==null || work.wetaskVersion()>version
                || work.target()!=null || work.report()!=null) throw denied();
        var formats=new HashSet<String>();
        var ids=new HashSet<String>();
        for (var file:outputs) {
            if (file==null || !link.project().equals(file.projectId()) || !formats.add(file.format())
                    || !ids.add(file.resourceId()) || file.version()<1) throw denied();
        }
        if ((outputs.size()>1 || reviewed!=null) && !outputs.stream()
                .map(f->new Reviewed(f.resourceId(),f.version(),f.checksum())).toList().equals(reviewed))
            throw new IllegalStateException("请核对本次生成的全部成果及版本，确认后一起提交");
        if (!requirements(item).equals(work.wetaskRequirements()))
            throw new IllegalStateException("工单要求已改变，请按最新要求重新委派");
        CrewDeliveryCheck.requireReady(work,false);
        var result=new ArrayList<Artifact>();
        int remaining=MAX_TOTAL;
        for (var file:outputs) {
            var part=read(link,file,remaining);
            remaining-=part.bytes().length;
            result.add(part);
        }
        return List.copyOf(result);
    }

    private Artifact read(Binding link,CrewArtifacts.Output file,int remaining) {
        var resource=files.get(file.resourceId());
        if (!resource.projectId().equals(link.project()) || !file.format().equalsIgnoreCase(resource.format())) throw denied();
        try (var stream=Files.newInputStream(files.path(file.resourceId(),file.version()))) {
            var bytes=stream.readNBytes(Math.min(MAX_BYTES,remaining)+1);
            if (bytes.length>remaining) throw new IllegalStateException("成果合计超过 40 MiB，请精简后重新生成");
            if (bytes.length==0 || bytes.length>MAX_BYTES) throw new IllegalStateException("成果为空或超过 20 MiB");
            var sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (!("sha256:"+sha).equals(file.checksum())) throw new IllegalStateException("成果校验失败，请重新生成");
            return new Artifact(bytes,file.name()+"."+file.format(),
                    com.finflow.studio.deliverable.DeliverableModels.OFFICE_TYPES.get(file.format()),file.version(),sha);
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("暂时不能读取该版本的成果，请重新打开核对");
        }
    }
}
