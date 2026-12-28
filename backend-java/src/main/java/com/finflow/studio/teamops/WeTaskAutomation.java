package com.finflow.studio.teamops;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.TeamDevices.time;
import static com.finflow.studio.teamops.WeTaskAutomationGuard.actor;

@RestController
@RequestMapping(WeTaskInbox.UI+"/automation")
public class WeTaskAutomation {
    private final JdbcTemplate db;
    private final WeTaskAutomationGuard guard;
    private final WeTaskInbox inbox;

    WeTaskAutomation(JdbcTemplate db,WeTaskAutomationGuard guard,WeTaskInbox inbox) {
        this.db=db;
        this.guard=guard;
        this.inbox=inbox;
    }

    public record Settings(String tenantId,
                           @JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean enabled,
                           @JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean confirmed) {}
    public record Stop(String tenantId,String projectKey,String externalId,
                       @JsonDeserialize(using=EnterpriseAgenda.Version.class) Long version,
                       @JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean confirmed) {}

    @ModelAttribute
    void secure(HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) throw denied();
    }

    void lockOwner(String actor) {
        if (db.queryForList("select username from user_account where username=? for update",actor).isEmpty()) throw denied();
    }

    @Transactional
    @PostMapping(consumes="application/json")
    public Map<String,Boolean> settings(@RequestBody Settings input) {
        if (!Boolean.TRUE.equals(input.confirmed()) || input.enabled()==null || input.tenantId()==null) throw denied();
        String actor=actor(),tenant=input.tenantId();
        lockOwner(actor);
        if (!input.enabled()) {
            pause(tenant,actor,null);
            return Map.of("ok",true);
        }
        String auth=guard.identity(tenant);
        if (db.queryForList("select 1 from assistant_crew where owner_id=? limit 1",actor).isEmpty())
            throw new IllegalStateException("请先创建个人 AI 成员");
        if (guard.enabled(tenant,actor,auth)) return Map.of("ok",true);
        // Changing employee, membership or login generation must never adopt unfinished work.
        pause(tenant,actor,null);
        Instant now=Instant.now();
        if (db.update("""
                update team_wetask_auto_policy set enabled=true,identity_hash=?,due_at=?,updated_at=?
                where tenant_id=? and actor=?
                """,auth,time(now),time(now),tenant,actor)==0) {
            db.update("""
                    insert into team_wetask_auto_policy(tenant_id,actor,identity_hash,enabled,due_at,updated_at)
                    values(?,?,?,true,?,?)
                    """,tenant,actor,auth,time(now),time(now));
        }
        return Map.of("ok",true);
    }

    // Caller owns the user lock. A delayed revocation must not disable a subsequent grant.
    void pause(String tenant,String actor,String previousIdentity) {
        if (previousIdentity!=null && !guard.enabled(tenant,actor,previousIdentity)) return;
        db.update("update team_wetask_auto_policy set enabled=false,updated_at=? where tenant_id=? and actor=?",
                time(Instant.now()),tenant,actor);
        var active=db.queryForList("""
                select id from team_wetask_auto_job where tenant_id=? and actor=?
                and state in ('ROUTING','QUEUED','RUNNING') for update
                """,String.class,tenant,actor);
        active.forEach(id->halt(id,"STOPPED","自动分配已暂停，请手动处理。"));
    }

    @Transactional
    @PostMapping(value="/stop",consumes="application/json")
    public Map<String,Boolean> stop(@RequestBody Stop input) {
        if (!Boolean.TRUE.equals(input.confirmed()) || input.version()==null) throw denied();
        lockOwner(actor());
        inbox.requireCurrent(input.tenantId(),input.projectKey(),input.externalId(),input.version());
        String id=db.queryForList("""
                select id from team_wetask_auto_job where tenant_id=? and actor=? and employee_hash=?
                    and project_key=? and external_id=? and state in ('ROUTING','QUEUED','RUNNING','REVIEW','STOPPED')
                    for update
                """,String.class,input.tenantId(),actor(),guard.employeeHash(input.tenantId()),input.projectKey(),
                input.externalId()).stream().findFirst().orElseThrow(TeamDirectory::denied);
        halt(id,"STOPPED","已改为手动处理。");
        return Map.of("ok",true);
    }

    // Never re-send or erase a leased command. Its upstream outcome must still be reconciled.
    void halt(String id,String state,String reason) {
        if (!Set.of("STOPPED","MANUAL").contains(state)) throw denied();
        if (db.update("""
                update team_wetask_auto_job set state=?,reason=?,lease_id=null,updated_at=?
                where id=? and state in ('ROUTING','QUEUED','RUNNING','REVIEW')
                """,state,reason,time(Instant.now()),id)!=1) return;
        db.update("""
                update assistant_crew_run set status='CANCELED',lease_owner=null,lease_until=null where status='RUNNING'
                and exists(select 1 from team_wetask_auto_job j where j.id=? and j.run_id=assistant_crew_run.id
                    and j.session_id=assistant_crew_run.session_id and j.actor=assistant_crew_run.owner_id)
                """,id);
        db.update("""
                update team_wetask_personal_action set state='FAILED',note=null,updated_at=?
                where automation_id=? and state='QUEUED' and operation='PROGRESS'
                """,time(Instant.now()),id);
    }
}
