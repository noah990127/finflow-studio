package com.finflow.studio.teamops;

import com.finflow.studio.assistant.AgentCrewCatalog;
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

    WeTaskAutomationGuard(JdbcTemplate db,WeTaskQueue queue,EnterprisePolicy policy) {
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
        return hash(policy.employeeId(tenant,actor()));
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

    record Permissions(boolean enabled,String tools,String url) {
        List<String> names() { return tools.isEmpty()?List.of():List.of(tools.split(",")); }
    }

    Permissions permissions(String tenant,String actor,String auth) {
        return db.query("""
                select tools,browser_url from team_wetask_auto_policy where tenant_id=? and actor=? and identity_hash=?
                    and enabled=true
                """,(r,i)->new Permissions(true,r.getString(1),r.getString(2)),tenant,actor,auth)
                .stream().findFirst().orElse(new Permissions(false,"",""));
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

    // Connector requests have no bound employee. The outbox and the server-owned job are the authority.
    boolean canDeliver(String jobId,String identity,String actor,String tenant,String project,String ticket) {
        return !db.queryForList("""
                select 1 from team_wetask_auto_job j
                join team_wetask_auto_policy p on p.tenant_id=j.tenant_id and p.actor=j.actor
                    and p.enabled=true and p.identity_hash=j.identity_hash
                join assistant_crew c on c.id=j.member_id and c.version=j.member_version and c.owner_id=j.actor
                join assistant_crew_run x on x.id=j.run_id and x.session_id=j.session_id and x.owner_id=j.actor
                join team_wetask_todo_read r on r.tenant_id=j.tenant_id and r.username=j.actor and r.employee_hash=j.employee_hash
                join team_wetask_todo_item i on i.read_id=r.id and i.batch_id=r.visible_id
                    and i.project_key=j.project_key and i.external_id=j.external_id and i.requirements_hash=j.requirements_hash
                where j.id=? and j.identity_hash=? and j.actor=? and j.tenant_id=? and j.project_key=? and j.external_id=?
                    and j.state='RUNNING' and x.status in ('RUNNING','SUCCEEDED') and i.permitted_actions like '%SUBMIT%'
                """,jobId,identity,actor,tenant,project,ticket).isEmpty();
    }
}
