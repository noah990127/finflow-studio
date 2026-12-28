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
import java.util.List;
import java.util.HashSet;
import com.finflow.studio.assistant.CrewPlan;
import com.finflow.studio.assistant.WebObjective;

import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.TeamDevices.time;
import static com.finflow.studio.teamops.WeTaskAutomationGuard.actor;

@RestController
@RequestMapping(WeTaskInbox.UI+"/automation")
public class WeTaskAutomation {
    private final JdbcTemplate db;
    private final WeTaskAutomationGuard guard;
    private final WeTaskInbox inbox;

    private final CrewMemory memory;

    WeTaskAutomation(JdbcTemplate db,WeTaskAutomationGuard guard,WeTaskInbox inbox,CrewMemory memory) {
        this.memory=memory;
        this.db=db;
        this.guard=guard;
        this.inbox=inbox;
    }

    public record Settings(String tenantId,
                           @JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean enabled,
                           @JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean confirmed,List<String> tools,String browserUrl,String grantRevision) {
        public Settings(String tenantId,Boolean enabled,Boolean confirmed) {
            this(tenantId,enabled,confirmed,List.of(),"",null);
        }
    }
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
        var allowed=input.tools()==null?List.<String>of():input.tools();
        if (!CrewPlan.TOOLS.containsAll(allowed) || new HashSet<>(allowed).size()!=allowed.size())
            throw new IllegalArgumentException("请核对已授权来源");
        if (allowed.contains(WebObjective.GOAL) && allowed.contains("BROWSER_INTERACT"))
            throw new IllegalArgumentException("自主目标与指定步骤请选择一种");
        if (allowed.contains("BROWSER_UPLOAD") && !WebObjective.usesTab(allowed))
            throw new IllegalArgumentException("上传还需授权本机动态网页操作");
        if (allowed.contains("BROWSER_SUBMIT") && !allowed.contains("BROWSER_FORM"))
            throw new IllegalArgumentException("请求提交还需授权本机填写表单");
        String tools=CrewPlan.encodeTools(CrewPlan.TOOLS.stream().filter(allowed::contains).toList());
        boolean page=allowed.stream().anyMatch(CrewPlan::browser);
        String url;
        if (allowed.contains(WebObjective.MEMORY)) {
            if (allowed.stream().filter(CrewPlan::browser).count()!=1)
                throw new IllegalArgumentException("常用系统与单次指定网页不能同时授权。");
            url=memory.require(tenant,input.browserUrl(),null,null).revision();
        } else url=page?WeTaskBrowserReader.validate(input.browserUrl(),WebObjective.usesTab(allowed)):"";
        if (page && (url.isBlank() || url.length()>1024))
            throw new IllegalArgumentException("请指定可访问的本人网页");
        var grants=guard.permissions(tenant,actor,auth);
        // lockOwner serializes the compare and write across tabs and Studio instances. Legacy clients
        // can still opt into ticket-only work, but cannot change a policy containing any extra tools.
        boolean legacy=input.grantRevision()==null && allowed.isEmpty() && grants.tools().isEmpty();
        if (!legacy && !grants.revision().equals(input.grantRevision()))
            throw new IllegalStateException("资料授权或账号已变化，请刷新待办，核对后再保存。");
        if (grants.enabled() && grants.tools().equals(tools) && url.equals(grants.url())) return Map.of("ok",true);
        // Changing employee, membership or login generation must never adopt unfinished work.
        pause(tenant,actor,null);
        Instant now=Instant.now();
        if (db.update("""
                update team_wetask_auto_policy set enabled=true,tools=?,browser_url=?,identity_hash=?,due_at=?,updated_at=?
                where tenant_id=? and actor=?
                """,tools,url,auth,time(now),time(now),tenant,actor)==0) {
            db.update("""
                    insert into team_wetask_auto_policy(tenant_id,actor,identity_hash,enabled,due_at,updated_at,tools,browser_url)
                    values(?,?,?,true,?,?,?,?)
                    """,tenant,actor,auth,time(now),time(now),tools,url);
        }
        return Map.of("ok",true);
    }

    // Caller owns the user lock. A delayed revocation must not disable a subsequent grant.
    void pause(String tenant,String actor,String previousIdentity) {
        if (previousIdentity!=null && !guard.enabled(tenant,actor,previousIdentity)) return;
        db.update("update team_wetask_auto_policy set enabled=false,tools='',browser_url='',grant_version=grant_version+1,updated_at=? where tenant_id=? and actor=?",
                time(Instant.now()),tenant,actor);
        var active=db.queryForList("""
                select id from team_wetask_auto_job where tenant_id=? and actor=?
                and state in ('ROUTING','GATHERING','QUEUED','RUNNING') for update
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
                    and project_key=? and external_id=? and state in ('ROUTING','GATHERING','QUEUED','RUNNING','REVIEW','STOPPED')
                    for update
                """,String.class,input.tenantId(),actor(),guard.employeeHash(input.tenantId()),input.projectKey(),
                input.externalId()).stream().findFirst().orElseThrow(TeamDirectory::denied);
        halt(id,"STOPPED","已改为手动处理。");
        return Map.of("ok",true);
    }

    @Transactional
    @PostMapping(value="/retry",consumes="application/json")
    public Map<String,Boolean> retry(@RequestBody Stop input) {
        if (!Boolean.TRUE.equals(input.confirmed()) || input.version()==null) throw denied();
        String owner=actor(),tenant=input.tenantId();
        lockOwner(owner);
        String identity=guard.identity(tenant);
        var item=inbox.requireCurrent(tenant,input.projectKey(),input.externalId(),input.version());
        if (!guard.enabled(tenant,owner,identity) || !WeTaskAutomationGuard.eligible(item)) throw denied();
        var now=time(Instant.now());
        if (db.queryForObject("""
                select count(*) from team_wetask_auto_job where tenant_id=? and actor=?
                and state in ('ROUTING','GATHERING','QUEUED','RUNNING')
                """,Integer.class,tenant,owner)>=2) throw new IllegalStateException("已有两项工作正在进行，请稍后重试");
        if (db.update("""
                update team_wetask_auto_job set state='ROUTING',reason='正在重新匹配',attempts=0,member_name=null,
                    member_id=null,member_version=null,retryable=false,planned_tools='',source_version=?,requirements_hash=?,
                    due_at=?,updated_at=?,lease_id=null where tenant_id=? and actor=? and employee_hash=?
                    and project_key=? and external_id=? and state='MANUAL' and retryable=true
                    and identity_hash=? and run_id is null and browser_dispatched=false
                """,item.version(),guard.requirements(item),now,now,tenant,owner,guard.employeeHash(tenant),
                item.projectKey(),item.externalId(),identity)!=1) throw new IllegalStateException("请刷新工单，核对当前分配状态");
        return Map.of("ok",true);
    }

    // Never re-send or erase a leased command. Its upstream outcome must still be reconciled.
    void halt(String id,String state,String reason) {
        if (!Set.of("STOPPED","MANUAL").contains(state)) throw denied();
        if (db.update("""
                update team_wetask_auto_job set state=?,reason=?,lease_id=null,updated_at=?
                where id=? and state in ('ROUTING','GATHERING','QUEUED','RUNNING','REVIEW')
                """,state,reason,time(Instant.now()),id)!=1) return;
        db.update("delete from team_wetask_material where job_id=?",id);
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
