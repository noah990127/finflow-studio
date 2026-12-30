package com.finflow.studio.teamops;

import com.finflow.studio.assistant.AgentCrewCatalog;
import com.finflow.studio.assistant.CrewDeliveryCheck;
import com.finflow.studio.assistant.CrewJobs;
import tools.jackson.databind.json.JsonMapper;
import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.List;

import static com.finflow.studio.teamops.TeamDevices.hash;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** The assignment is an execution capability. It can never approve a deliverable. */
@Service
public class WeTaskAutomationGuard {
    private final JdbcTemplate db;
    private final WeTaskQueue queue;
    private final EnterprisePolicy policy;

    private final JsonMapper json;

    WeTaskAutomationGuard(JdbcTemplate db,WeTaskQueue queue,EnterprisePolicy policy,JsonMapper json) {
        this.json=json;
        this.db=db;
        this.queue=queue;
        this.policy=policy;
    }

    static String actor() {
        if (!ActorContext.isBound() || "default".equalsIgnoreCase(ActorContext.current())) throw denied();
        return ActorContext.current();
    }

    public String identity(String tenant) {
        if (tenant==null || !policy.workspace(tenant)) throw denied();
        return queue.identity(tenant,actor());
    }

    public String employeeHash(String tenant) {
        return hash(policy.weTaskEmployee(tenant,actor()));
    }

    static String requirements(String title,String description) {
        return hash(title.length()+"/"+title+Objects.toString(description,""));
    }

    public String requirements(WeTaskInbox.Item item) {
        return requirements(item.title(),item.description());
    }

    static boolean eligible(WeTaskInbox.Item item) {
        return item.version()>0 && item.actions().contains("PROGRESS") && item.actions().contains("SUBMIT")
                && (item.progress()==null || item.progress()<100);
    }

    record Permissions(boolean enabled,String tools,String url,String revision) {
        List<String> names() { return com.finflow.studio.assistant.CrewPlan.decodeTools(tools); }
    }

    Permissions permissions(String tenant,String actor,String auth) {
        // A revision is scoped to this employee, membership and login, including before the first grant.
        // Keep a paused policy's generation so an older tab cannot restore a revoked permission.
        String scope=String.join("\n","wetask-grant-v1",tenant,actor,auth);
        return db.query("""
                select enabled,identity_hash,grant_version,tools,browser_url from team_wetask_auto_policy
                where tenant_id=? and actor=?
                """,(r,i)->{
            boolean active=r.getBoolean("enabled") && auth.equals(r.getString("identity_hash"));
            String tools=active?r.getString("tools"):"";
            String url=active?r.getString("browser_url"):"";
            String revision=hash(String.join("\n",scope,r.getString("grant_version"),Boolean.toString(active),tools,url));
            return new Permissions(active,tools,url,revision);
        },tenant,actor).stream().findFirst().orElseGet(()->new Permissions(false,"","",hash(scope+"\ninitial")));
    }

    boolean enabled(String tenant,String actor,String identity) {
        return !db.queryForList("""
                select 1 from team_wetask_auto_policy where tenant_id=? and actor=? and identity_hash=? and enabled=true
                """,tenant,actor,identity).isEmpty();
    }

    // Resolve authorization afresh at every checkpoint. Never trust the request, a prompt or the UI.
    private void require(String id,WeTaskInbox.Item item,long version,String state) {
        if (!eligible(item)) throw denied();
        String auth=identity(item.tenantId());
        if (db.queryForList("""
                select 1 from team_wetask_auto_job j
                join team_wetask_auto_policy p on p.actor=j.actor and p.tenant_id=j.tenant_id
                    and p.enabled=true and p.identity_hash=j.identity_hash
                join assistant_crew c on c.id=j.member_id and c.version=j.member_version and c.owner_id=j.actor
                where j.id=? and j.actor=? and j.identity_hash=? and j.employee_hash=? and j.tenant_id=?
                and j.project_key=? and j.external_id=? and j.state=? and j.source_version=? and j.requirements_hash=?
                """,id,actor(),auth,employeeHash(item.tenantId()),item.tenantId(),item.projectKey(),item.externalId(),
                state,version,requirements(item)).isEmpty()) throw denied();
    }

    /** Called inside the submission transaction after locking user_account. */
    public void requireStart(String id,WeTaskInbox.Item item,AgentCrewCatalog.Crew member) {
        if (member==null || db.queryForList("""
                select id from team_wetask_auto_job where id=? and actor=? and member_id=? and member_version=?
                and state='QUEUED' for update
                """,id,actor(),member.id(),member.version()).isEmpty()) throw denied();
        require(id,item,item.version(),"QUEUED");
    }

    public void requireRunning(String id,WeTaskInbox.Item item,long originalVersion) {
        require(id,item,originalVersion,"RUNNING");
        if (originalVersion==item.version()) return;
        if (item.version()<originalVersion || db.queryForList("""
                select 1 from team_wetask_personal_action where automation_id=? and operation='PROGRESS'
                and state='SENT' and remote_version=? and actor=? and tenant_id=? and project_key=? and external_id=?
                """,id,item.version(),actor(),item.tenantId(),item.projectKey(),item.externalId()).isEmpty())
            throw denied();
    }

    // READINESS is an unattended external claim about the work. A private success alone
    // is insufficient, and a later personal verification does not restore that permission.
    boolean readyForProgress(String jobId,String actor) {
        var payload=db.queryForList("""
                select x.work_json from team_wetask_auto_job j
                join assistant_crew_run x on x.id=j.run_id and x.owner_id=j.actor and x.session_id=j.session_id
                where j.id=? and j.actor=? and j.state='RUNNING'
                and x.status='SUCCEEDED' and x.work_json is not null
                """,String.class,jobId,actor);
        if (payload.size()!=1) return false;
        CrewJobs.Work work;
        try {
            work=json.readValue(payload.getFirst(),CrewJobs.Work.class);
        } catch (tools.jackson.core.JacksonException malformed) {
            return false;
        }
        return work!=null && jobId.equals(work.automationId()) && work.wetaskVersion()!=null && work.target()==null
                && !work.submitted() && work.deliveryCheck()!=null && work.deliveryCheck().state()==CrewDeliveryCheck.State.CLEAR;
    }

    // Called only by the dispatcher after successful generation, under the active owner's
    // job lock. Withdraw unsent writes. A leased/uncertain action retains its receipt key.
    boolean pauseUnverified(String jobId,String actor) {
        if (readyForProgress(jobId,actor)) return false;
        if (db.update("""
                update team_wetask_auto_job set state='REVIEW',reason='本版仍需本人处理，已暂停自动同步成果进度。',
                    lease_id=null,attempts=0,updated_at=current_timestamp where id=? and actor=? and state='RUNNING'
                """,jobId,actor)!=1) throw denied();
        db.update("""
                update team_wetask_personal_action set state='REVOKED',note=null,updated_at=current_timestamp
                where automation_id=? and actor=? and operation='PROGRESS' and state='QUEUED'
                """,jobId,actor);
        return true;
    }

    // Connector requests have no bound employee. The outbox and the server-owned job are the authority.
    boolean canDeliver(String jobId,String identity,String actor,String tenant,String project,String ticket) {
        var states=db.queryForList("""
                select x.status from team_wetask_auto_job j
                join team_wetask_auto_policy p on p.tenant_id=j.tenant_id and p.actor=j.actor
                    and p.enabled=true and p.identity_hash=j.identity_hash
                join assistant_crew c on c.id=j.member_id and c.version=j.member_version and c.owner_id=j.actor
                join assistant_crew_run x on x.id=j.run_id and x.session_id=j.session_id and x.owner_id=j.actor
                join team_wetask_todo_read r on r.tenant_id=j.tenant_id and r.username=j.actor and r.employee_hash=j.employee_hash
                join team_wetask_todo_item i on i.read_id=r.id and i.batch_id=r.visible_id
                    and i.project_key=j.project_key and i.external_id=j.external_id and i.requirements_hash=j.requirements_hash
                where j.id=? and j.identity_hash=? and j.actor=? and j.tenant_id=? and j.project_key=? and j.external_id=?
                    and j.state='RUNNING' and x.status in ('RUNNING','SUCCEEDED') and i.permitted_actions like '%SUBMIT%'
                """,String.class,jobId,identity,actor,tenant,project,ticket);
        return states.size()==1 && ("RUNNING".equals(states.getFirst()) || readyForProgress(jobId,actor));
    }
}
