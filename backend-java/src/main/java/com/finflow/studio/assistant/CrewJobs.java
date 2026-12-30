package com.finflow.studio.assistant;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.finflow.studio.assistant.CrewArtifacts.Batch;
import com.finflow.studio.assistant.CrewArtifacts.Output;
import com.finflow.studio.assistant.CrewArtifacts.Source;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.teamops.CrewDesktop;
import com.finflow.studio.teamops.CrewGoalSources;
import com.finflow.studio.teamops.TeamCrewTasks;
import com.finflow.studio.teamops.TeamCrewTasks.Target;
import com.finflow.studio.teamops.TeamCrewReports;
import com.finflow.studio.teamops.TeamCrewReports.Grant;
import com.finflow.studio.teamops.TeamCrewReports.Receipt;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A delegation is a capability for one account, one conversation and one reviewed task revision. */
@Service
public class CrewJobs {
    public record Request(Source source, Target target, @JsonInclude(JsonInclude.Include.NON_NULL) Grant report,
                          @JsonInclude(JsonInclude.Include.NON_NULL) List<Source> sources,
                          @JsonInclude(JsonInclude.Include.NON_NULL)
                          @JsonDeserialize(using=WeTaskCrewSessionController.Version.class) Long wetaskVersion,
                          @JsonInclude(JsonInclude.Include.NON_NULL) CrewDesktop.Consent browser,
                          @JsonInclude(JsonInclude.Include.NON_NULL) CrewGoalSources.Grant connections) {
        public Request(Source source,Target target,Grant report,List<Source> sources,Long wetaskVersion,CrewDesktop.Consent browser) {
            this(source,target,report,sources,wetaskVersion,browser,null);
        }
        public Request(Source source,Target target,Grant report,List<Source> sources,Long wetaskVersion) {
            this(source,target,report,sources,wetaskVersion,null);
        }
        public Request(Source source, Target target, Grant report, List<Source> sources) {
            this(source,target,report,sources,null);
        }
        public Request(Source source, Target target) { this(source,target,null,null); }
        public Request(Source source, Target target, Grant report) { this(source,target,report,null); }
        public Request {
            if (target!=null && target.handoff()!=null && (browser!=null || connections!=null || report!=null || wetaskVersion!=null))
                throw new IllegalArgumentException("项目依据仅用于当前任务。查询其他系统或统计请单独委派");
            if (connections!=null && (browser!=null || target!=null && (!"REVIEW".equals(target.mode())
                    || !connections.tenantId().equals(target.tenantId()))
                    || report!=null && !connections.tenantId().equals(report.tenantId())))
                throw new IllegalArgumentException("请在本次任务所属组织核对查询授权，成果需本人审核。");
            if (browser!=null && ((target!=null && (!"REVIEW".equals(target.mode())
                    || !target.tenantId().equals(browser.tenantId())))
                    || (report!=null && !report.tenantId().equals(browser.tenantId()))))
                throw new IllegalArgumentException("请在任务所属组织授权本机浏览器，使用后须由本人核对成果");
            if (sources!=null) {
                if (source!=null) throw new IllegalArgumentException("请只提供一组资料");
                if (target!=null && !"REVIEW".equals(target.mode()))
                    throw new IllegalArgumentException("多份资料需要先核对成果，再提交验收");
                Batch.validate(sources);
                sources=List.copyOf(sources);
            }
        }
    }
    public record Work(Source source, Target target, String phase, List<String> log, Output output, boolean submitted,
                       String sourceText, String context, Grant report, Receipt receipt, Batch batch,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Long wetaskVersion,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String wetaskRequirements,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String automationId,
                       @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Output> artifacts,
                       @JsonInclude(JsonInclude.Include.NON_NULL) CrewDesktop.Consent browser,
                       @JsonInclude(JsonInclude.Include.NON_NULL) CrewGoalSources.Grant connections,
                       @JsonInclude(JsonInclude.Include.NON_NULL) CrewDeliveryCheck deliveryCheck) {
        public Work(Source source,Target target,String phase,List<String> log,Output output,boolean submitted,
                    String sourceText,String context,Grant report,Receipt receipt,Batch batch,Long wetaskVersion,
                    String wetaskRequirements,String automationId,List<Output> artifacts,CrewDesktop.Consent browser,
                    CrewGoalSources.Grant connections) {
            this(source,target,phase,log,output,submitted,sourceText,context,report,receipt,batch,wetaskVersion,
                    wetaskRequirements,automationId,artifacts,browser,connections,null);
        }
        public Work(Source source,Target target,String phase,List<String> log,Output output,boolean submitted,
                    String sourceText,String context,Grant report,Receipt receipt,Batch batch,Long wetaskVersion,
                    String wetaskRequirements,String automationId,List<Output> artifacts,CrewDesktop.Consent browser) {
            this(source,target,phase,log,output,submitted,sourceText,context,report,receipt,batch,wetaskVersion,
                    wetaskRequirements,automationId,artifacts,browser,null);
        }
        public Work {
            // Before multi-file delivery the first output was the complete manifest.
            artifacts = artifacts == null ? (output == null ? List.of() : List.of(output)) : List.copyOf(artifacts);
            // Multi-file rows deliberately omit the legacy slot in storage. Only a reader
            // that understands all artifacts may expose an output or send a reviewed set.
            if (deliveryCheck!=null && !deliveryCheck.files().equals(CrewDeliveryCheck.manifest(artifacts)))
                throw new IllegalStateException("核验记录与成果版本不一致");
            if (output==null && (artifacts.size()>1 || deliveryCheck!=null)) output=artifacts.getFirst();
            if (artifacts.size()>4 || !java.util.Objects.equals(output,artifacts.isEmpty()?null:artifacts.getFirst())
                    || artifacts.stream().map(Output::resourceId).distinct().count()!=artifacts.size()
                    || artifacts.stream().map(Output::format).distinct().count()!=artifacts.size())
                throw new IllegalArgumentException("成果清单与文件版本不一致");
        }
        public Work(Source source,Target target,String phase,List<String> log,Output output,boolean submitted,
                    String sourceText,String context,Grant report,Receipt receipt,Batch batch,Long wetaskVersion,
                    String wetaskRequirements,String automationId) {
            this(source,target,phase,log,output,submitted,sourceText,context,report,receipt,batch,wetaskVersion,
                    wetaskRequirements,automationId,null,null);
        }
        public Work(Source source, Target target, String phase, List<String> log, Output output, boolean submitted,
                    String sourceText, String context) {
            this(source,target,phase,log,output,submitted,sourceText,context,null,null,null,null,null,null);
        }
        Work withBrowser(CrewDesktop.Consent consent) {
            return new Work(source,target,phase,log,output,submitted,sourceText,context,report,receipt,batch,
                    wetaskVersion,wetaskRequirements,automationId,artifacts,consent,connections,deliveryCheck);
        }
        // No Request field for this identifier. Only the scheduler can bind a running job.
        Work withAutomation(String id) {
            return new Work(source,target,phase,log,output,submitted,sourceText,context,report,receipt,batch,
                    wetaskVersion,wetaskRequirements,id,artifacts,browser,connections,deliveryCheck);
        }
        Work withBatch(Batch saved) {
            if (batch==null || !batch.sources().equals(saved.sources())) throw new IllegalStateException("授权资料已改变");
            return new Work(source,target,phase,log,output,submitted,sourceText,context,report,receipt,saved,wetaskVersion,wetaskRequirements,automationId,artifacts,browser,connections,deliveryCheck)
                    .step("已核对资料","已读取 " + saved.inputs().size() + " 份授权资料" +
                            (saved.comparison().isBlank() ? "" : "并核对同名数值列"));
        }
        Work withReceipt(Receipt result) {
            return new Work(source,target,phase,log,output,submitted,sourceText,context,report,result,batch,wetaskVersion,wetaskRequirements,automationId,artifacts,browser,connections,deliveryCheck)
                    .step("已核对项目统计","已读取" + result.label() + "，请在项目统计中核对");
        }
        static Work requested(Request request) {
            return new Work(request.source(),request.target(),"正在核对授权",List.of(),null,false,"","",request.report(),null,
                    request.sources()==null ? null : new Batch(request.sources(),List.of(),""),request.wetaskVersion(),null,null,null,request.browser(),request.connections());
        }
        Work withWeTask(String text,String digest) {
            return new Work(source,null,phase,log,null,false,sourceText,text,null,null,batch,wetaskVersion,digest,automationId,null,browser,connections)
                    .step("已核对 WeTask 权限","已核对本人工单要求，生成成果后由本人确认提交");
        }
        Work step(String label, String entry) {
            var history = new ArrayList<>(log);
            if (entry != null && !entry.isBlank()) history.add(entry);
            // Long-running retries should not grow a single response without bound.
            if (history.size() > 40) history.removeFirst();
            return new Work(source,target,label,List.copyOf(history),output,submitted,sourceText,context,report,receipt,batch,wetaskVersion,wetaskRequirements,automationId,artifacts,browser,connections,deliveryCheck);
        }
        Work prepared(Target next, String text, String material) {
            return new Work(source,next,phase,log,output,submitted,material,text,report,receipt,batch,wetaskVersion,wetaskRequirements,automationId,artifacts,browser,connections,deliveryCheck);
        }
        Work inspected(CrewDeliveryCheck check) {
            return new Work(source,target,phase,log,output,submitted,sourceText,context,report,receipt,batch,wetaskVersion,
                    wetaskRequirements,automationId,artifacts,browser,connections,check);
        }
        Work published(List<Output> saved) {
            return new Work(source,target,phase,log,saved.getFirst(),false,sourceText,context,report,receipt,batch,wetaskVersion,wetaskRequirements,automationId,saved,browser,connections);
        }
        Long targetVersion() { return target == null ? null : target.version(); }
        String handoff() {
            if (target == null) return null;
            if (submitted) return "SUBMITTED";
            if (output == null) return null;
            return "SUBMIT".equals(target.mode()) ? "SUBMIT_FAILED" : "REVIEW";
        }
        Work forReview(String warning) {
            var manual = new Target(target.tenantId(),target.taskId(),target.version(),"REVIEW");
            return new Work(source,manual,phase,log,output,false,sourceText,context,report,receipt,batch,wetaskVersion,wetaskRequirements,automationId,artifacts,browser,connections,deliveryCheck)
                    .step(artifacts.size()>1?"成果已保存，等待核对全部文件":"成果已保存，需本人核对",warning);
        }
        Work delivered(Target next) {
            return new Work(source,next,phase,log,output,true,sourceText,context,report,receipt,batch,wetaskVersion,wetaskRequirements,automationId,artifacts,browser,connections,deliveryCheck)
                    .step("已提交，等待人工验收","已提交成果副本，等待验收人核对");
        }
    }
    public record Latest(String id,String name,String title,String status,int completed,int total,Instant createdAt,
                         boolean submitted,boolean hasArtifact,long taskVersion,
                         boolean submitFailed,boolean attentionDismissed) {}
    public record DraftNotice(long version,boolean pending,String reason) {}
    public record TaskSession(String sessionId,String projectName,Latest latest,
                              @JsonInclude(JsonInclude.Include.NON_NULL) DraftNotice automatic) {
        public TaskSession(String sessionId,String projectName,Latest latest) {
            this(sessionId,projectName,latest,null);
        }
    }

    private final JdbcTemplate db;
    private final JsonMapper json;
    private final AssistantService assistant;
    private final ProjectService projects;
    private final TeamCrewTasks tasks;
    private final CrewArtifacts files;
    private final TeamCrewReports reports;
    private final WeTaskCrewSessions wetask;
    private final CrewDesktop desktop;
    private final CrewGoalSources connected;

    public CrewJobs(JdbcTemplate db, JsonMapper json, AssistantService assistant, ProjectService projects,
                    TeamCrewTasks tasks, CrewArtifacts files, TeamCrewReports reports, WeTaskCrewSessions wetask,
                    CrewDesktop desktop) {
        this(db,json,assistant,projects,tasks,files,reports,wetask,desktop,null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CrewJobs(JdbcTemplate db, JsonMapper json, AssistantService assistant, ProjectService projects,
                    TeamCrewTasks tasks, CrewArtifacts files, TeamCrewReports reports, WeTaskCrewSessions wetask,
                    CrewDesktop desktop,CrewGoalSources connected) {
        this.connected=connected;
        this.desktop=desktop;
        this.wetask=wetask;
        this.db=db;
        this.json=json;
        this.assistant=assistant;
        this.projects=projects;
        this.tasks=tasks;
        this.files=files;
        this.reports=reports;
    }

    // Upgrade only legacy task delegations. Bound the batch and leave unrelated personal jobs untouched.
    void indexExistingDelegations() {
        String after = "";
        while (true) {
            var rows = db.query("""
                    select r.id, r.work_json from assistant_crew_run r
                    join assistant_crew_task_session c on c.session_id=r.session_id and c.owner_id=r.owner_id
                    where r.id>? and r.target_version is null and r.work_json is not null
                    order by r.id limit 32
                    """, (rs,i) -> new String[]{rs.getString(1),rs.getString(2)}, after);
            if (rows.isEmpty()) return;
            for (var row : rows) {
                after = row[0];
                Work work;
                try { work = decode(row[1]); }
                catch (tools.jackson.core.JacksonException invalid) { continue; }
                if (work != null && work.target()!=null)
                    db.update("update assistant_crew_run set target_version=?,handoff=? where id=? and target_version is null",
                            work.targetVersion(),work.handoff(),after);
            }
        }
    }

    private String actor(String tenant, String task) {
        if (!ActorContext.isBound() || !tasks.owned(tenant,task))
            throw new AccessDeniedException("只有当前任务负责人可查看自己的委派记录");
        return ActorContext.current();
    }

    @Transactional(readOnly = true)
    public TaskSession lookup(String tenant, String task) {
        String actor=actor(tenant,task);
        String session=db.queryForList("""
                select c.session_id from assistant_crew_task_session c
                  join assistant_session s on s.id=c.session_id and s.default_user_id=c.owner_id
                  join project p on p.id=s.project_id and p.owner_id=c.owner_id
                  join user_account u on u.username=c.owner_id
                where c.owner_id=? and c.tenant_id=? and c.task_id=? and s.status='ACTIVE' and not p.deleted and u.enabled
                """,String.class,actor,tenant,task).stream().findFirst().orElse("");
        if (session.isEmpty()) {
            var notice=db.query("""
                    select j.task_version,j.state,j.reason from team_draft_job j
                      join team_task t on t.id=j.task_id and t.tenant_id=j.tenant_id and t.owner=j.actor
                    where j.actor=? and j.tenant_id=? and j.task_id=? and j.task_version=t.version
                      and t.status='IN_PROGRESS' and not t.transfer_pending and j.state in ('QUEUED','ROUTING','MANUAL')
                    """,(r,n)->new DraftNotice(r.getLong(1),!"MANUAL".equals(r.getString(2)),r.getString(3)),
                    actor,tenant,task).stream().findFirst().orElse(null);
            return new TaskSession("","",null,notice);
        }
        var latest=db.query("""
                select id,name,title,status,completed,total,created_at,work_json,attention_dismissed from assistant_crew_run
                where session_id=? and owner_id=? and work_json is not null order by created_at desc,id desc limit 1
                """,(r,n)->{
            Work work=decode(r.getString(8));
            return new Latest(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getInt(5),r.getInt(6),
                    r.getTimestamp(7).toInstant(),work.submitted(),work.output()!=null,work.target().version(),
                    "SUCCEEDED".equals(r.getString(4)) && "SUBMIT_FAILED".equals(work.handoff()),r.getBoolean(9));
        },session,actor);
        return new TaskSession(session,projects.get(project(session)).name(),latest.isEmpty()?null:latest.getFirst());
    }

    @Transactional
    public TaskSession dismiss(String tenant,String task,long version,String runId) {
        tasks.check(new Target(tenant,task,version,"REVIEW"));
        var current = lookup(tenant,task);
        var latest = current.latest();
        if (latest == null || !latest.id().equals(runId) || latest.submitted()
                || !List.of("SUCCEEDED","FAILED").contains(latest.status()))
            throw new IllegalStateException("委派记录已变化，请重新查看");
        // A concurrent retry has a new id and can never be silenced by this request.
        if (db.update("""
                update assistant_crew_run set attention_dismissed=true
                where owner_id=? and session_id=? and id=? and status in ('SUCCEEDED','FAILED')
                  and (handoff is null or handoff<>'SUBMITTED')
                """,ActorContext.current(),current.sessionId(),runId) != 1)
            throw new IllegalStateException("委派记录已变化，请重新查看");
        return lookup(tenant,task);
    }

    @Transactional
    public TaskSession open(String tenant, String task, long version, String projectId) {
        String actor=actor(tenant,task);
        if (db.queryForList("select username from user_account where username=? and enabled=true for update",
                String.class,actor).isEmpty()) throw new AccessDeniedException("账号不可用");
        tasks.check(new Target(tenant,task,version,"REVIEW"));
        var current=lookup(tenant,task);
        if (!current.sessionId().isEmpty()) return current;
        // Keep private projects and sessions owned by the human. Opening this window never claims a team task.
        var personal=projects.list();
        var project=projectId!=null && !projectId.isBlank() ? projects.get(projectId) : personal.isEmpty() ? projects.create("我的团队工作","个人资料与交付物") : personal.getFirst();
        var session=assistant.createSession(project.id(),"AI 成员委派").id();
        db.update("delete from assistant_crew_task_session where owner_id=? and tenant_id=? and task_id=?",actor,tenant,task);
        db.update("insert into assistant_crew_task_session(owner_id,tenant_id,task_id,session_id) values(?,?,?,?)",
                actor,tenant,task,session);
        return new TaskSession(session,project.name(),null);
    }

    String project(String session) {
        return assistant.getSession(session).projectId();
    }

    Work decode(String value) {
        return value==null ? null : json.readValue(value,Work.class);
    }

    record Preparation(Work work,boolean pending) {}
    Preparation prepareDaily(String session, Work work) {
        if (wetask.isBound(session) || Boolean.TRUE.equals(db.queryForObject(
                "select exists(select 1 from assistant_crew_task_session where session_id=?)",Boolean.class,session)))
            throw new AccessDeniedException("日常起草请使用个人对话");
        if (work.source()!=null || work.batch()!=null) {
            var sources=work.source()!=null ? List.of(work.source()) : work.batch().sources();
            int pending=files.pendingDaily(project(session),sources);
            if (pending>0) return new Preparation(work.step("后台解析资料 · 已就绪 "+(sources.size()-pending)+" / "+sources.size(),null),true);
        }
        return new Preparation(prepare(session,work,null),false);
    }

    Work prepare(String session, Work work, String input) {
        if (work!=null && work.browser()!=null) work=work.withBrowser(desktop.pin(work.browser()));
        var prepared=wetask.prepare(session,work,input);
        if (prepared!=null) verify(session,prepared);
        if (prepared!=null && prepared.target()!=null) {
            var target=prepared.target();
            tasks.brief(target).require(input,"SUBMIT".equals(target.mode()));
        } else if (input!=null && (prepared==null || prepared.wetaskVersion()==null)) {
            CrewBrief.personal(input);
        }
        return prepared;
    }

    CrewGoalSources.Materials collect(Work work,Runnable verify,java.util.function.Consumer<String> report) {
        return connected.collect(work.connections(),verify,report);
    }

    TeamCrewTasks.Permit authorize(String session, Work work, Map<String,Object> snapshot) {
        if (work.connections()!=null && work.wetaskVersion()==null && work.target()==null && work.report()==null)
            return tasks.authorizeSystems(work.connections().tenantId(),snapshot);
        if (work.wetaskVersion()==null && work.target()==null && work.report()==null && work.browser()!=null
                && work.browser().tools().contains(WebObjective.MEMORY)) {
            desktop.requireCurrent(work.browser());
            return tasks.authorizeBrowserSystems(work.browser(),snapshot);
        }
        if (work.wetaskVersion()==null) return tasks.authorize(work.target(),work.report(),snapshot);
        return tasks.authorizeWeTask(wetask.verify(session,work),snapshot);
    }

    void verify(String session, Work work) {
        if (work.connections()!=null) {
            if (work.automationId()!=null || work.browser()!=null) throw new AccessDeniedException("请重新委派");
            connected.check(work.connections());
        }
        if (work.wetaskVersion()!=null) {
            String tenant=wetask.verify(session,work);
            if (work.connections()!=null && !work.connections().tenantId().equals(tenant))
                throw new AccessDeniedException("查询授权与工单组织不一致");
            if (work.browser()!=null && !work.browser().tenantId().equals(tenant))
                throw new AccessDeniedException("浏览器授权与工单组织不一致");
        }
        var target=work.target();
        if (target!=null) {
            if (!Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select 1 from assistant_crew_task_session
                    where session_id=? and owner_id=? and tenant_id=? and task_id=?)
                    """, Boolean.class,session,ActorContext.current(),target.tenantId(),target.taskId())))
                throw new AccessDeniedException("任务委派与当前个人对话不匹配");
            tasks.check(target);
        } else if (Boolean.TRUE.equals(db.queryForObject(
                "select exists(select 1 from assistant_crew_task_session where session_id=?)",Boolean.class,session))) {
            throw new IllegalArgumentException("请从任务详情委派，独立工作请新建个人对话");
        }
        if (work.report()!=null) reports.check(work.report(),target);
        if (work.batch()!=null) {
            if (work.source()!=null || target!=null && !"REVIEW".equals(target.mode()))
                throw new IllegalStateException("多份资料需单独授权并核对成果");
            files.verifyBatch(project(session),work.batch());
        }
        if (work.source()!=null) files.verify(project(session),work.source());
    }

    TeamCrewReports.Options projectTools(String session,String actor) {
        if (wetask.isBound(session)) return new TeamCrewReports.Options(List.of(),List.of());
        var bindings=db.query("select tenant_id,task_id from assistant_crew_task_session where session_id=? and owner_id=?",
                (r,n)->List.of(r.getString(1),r.getString(2)),session,actor);
        return bindings.isEmpty() ? reports.options(null,null) :
                reports.options(bindings.getFirst().getFirst(),bindings.getFirst().getLast());
    }

    Receipt readReport(Work work) {
        return reports.read(work.report(),work.target());
    }

    void access(String session,String actor) {
        wetask.access(session);
        var binding=db.query("select tenant_id,task_id from assistant_crew_task_session where session_id=? and owner_id=?",
                (r,n)->List.of(r.getString(1),r.getString(2)),session,actor);
        if (!binding.isEmpty()) actor(binding.getFirst().getFirst(),binding.getFirst().getLast());
    }
}
