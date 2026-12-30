package com.finflow.studio.teamops;

import com.finflow.studio.assistant.AgentCrewCatalog;
import com.finflow.studio.assistant.AgentCrewRuns;
import com.finflow.studio.assistant.WeTaskCrewRouter;
import com.finflow.studio.assistant.CrewPlan;
import com.finflow.studio.assistant.CrewWebSteps;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import java.util.function.IntFunction;

import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Durable discovery, matching and monitoring. Model calls never hold database locks.
 * Scheduling is independent of the browser. Each lane is bounded per instance. */
@Service
public class WeTaskAutoDispatcher {
    private static final Logger log=LoggerFactory.getLogger(WeTaskAutoDispatcher.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final WeTaskInbox inbox;
    private final WeTaskAutomation settings;
    private final WeTaskAutomationGuard guard;
    private final AgentCrewCatalog members;
    private final WeTaskCrewRouter router;
    private final AgentCrewRuns runs;
    private final WeTaskPersonalActions actions;
    private final WeTaskResearch research;
    private final Semaphore reading=new Semaphore(32), matching=new Semaphore(4), checking=new Semaphore(32);

    WeTaskAutoDispatcher(JdbcTemplate db,TransactionTemplate tx,WeTaskInbox inbox,WeTaskAutomation settings,
                         WeTaskAutomationGuard guard,AgentCrewCatalog members,WeTaskCrewRouter router,
                         AgentCrewRuns runs,WeTaskPersonalActions actions,WeTaskResearch research) {
        this.research=research;
        this.db=db;
        this.tx=tx;
        this.inbox=inbox;
        this.settings=settings;
        this.guard=guard;
        this.members=members;
        this.router=router;
        this.runs=runs;
        this.actions=actions;
    }

    record Grant(String tenant,String actor,String identity) {}
    record Job(String id,Grant grant,String project,String ticket,long version,String requirements,
               String phase,String member,int memberVersion,String run,int attempts,String lease) {}
    private record Write(String state,long version) {}

    @Scheduled(initialDelayString="${finflow.teamops.scan-start-ms:5000}",fixedDelay=1000)
    void scan() {
        dispatch(reading,this::grants,this::discover);
        dispatch(checking,n->jobs(n,true),this::process);
        dispatch(matching,n->jobs(n,false),this::process);
    }

    private <T> void dispatch(Semaphore permits,IntFunction<List<T>> acquire,Consumer<T> process) {
        int free=permits.availablePermits();
        if (free==0) return;
        for (T entry:acquire.apply(free)) {
            permits.acquireUninterruptibly();
            Thread.ofVirtual().name("wetask-auto").start(()->{
                try { process.accept(entry); }
                catch (RuntimeException ex) {
                    // Never log source text, employee IDs, credentials or raw model responses.
                    log.warn("WeTask background check deferred ({})",ex.getClass().getSimpleName());
                } finally { permits.release(); }
            });
        }
    }

    List<Grant> grants(int limit) {
        return tx.execute(s->{
            Instant now=Instant.now();
            var list=db.query("""
                    select tenant_id,actor,identity_hash from team_wetask_auto_policy
                    where enabled=true and due_at<=? order by due_at,tenant_id,actor limit ? for update skip locked
                    """,(r,n)->new Grant(r.getString(1),r.getString(2),r.getString(3)),time(now),limit);
            for (var row:list) db.update("""
                    update team_wetask_auto_policy set due_at=? where tenant_id=? and actor=?
                    """,time(now.plusSeconds(55)),row.tenant(),row.actor());
            return list;
        });
    }

    private void authorized(Grant grant) {
        if (!grant.identity().equals(guard.identity(grant.tenant())) ||
                !guard.enabled(grant.tenant(),grant.actor(),grant.identity())) throw denied();
    }

    void discover(Grant grant) {
        String actor=grant.actor(),tenant=grant.tenant();
        try (var ignored=ActorContext.bind(actor)) {
            authorized(grant);
            // Queue a fresh attributed read even with no open web session. A completed snapshot wakes us.
            var page=inbox.inbox(Map.of("tenantId",tenant,"size",1));
            if (page.sources().isEmpty() || !"READY".equals(page.sources().getFirst().state())
                    || page.sources().getFirst().memberCount()==0) return;
            tx.executeWithoutResult(s->{
                settings.lockOwner(actor);
                authorized(grant);
                int open=db.queryForObject("""
                        select count(*) from team_wetask_auto_job where actor=? and tenant_id=?
                        and state in ('ROUTING','GATHERING','QUEUED','RUNNING')
                        """,Integer.class,actor,tenant);
                Instant now=Instant.now();
                int daily=db.queryForObject("""
                        select count(*) from team_wetask_auto_job where actor=? and tenant_id=? and created_at>?
                        """,Integer.class,actor,tenant,time(now.minusSeconds(86400)));
                int limit=Math.min(2-open,20-daily);
                if (limit<=0) return;
                String employee=guard.employeeHash(tenant);
                for (var item:inbox.candidates(tenant,limit)) {
                    db.update("""
                            insert into team_wetask_auto_job(id,tenant_id,actor,employee_hash,identity_hash,
                              project_key,external_id,source_version,requirements_hash,state,reason,due_at,created_at,updated_at)
                            values(?,?,?,?,?,?,?,?,?,'ROUTING','正在匹配合适的 AI 成员',?,?,?)
                            """,uuid(),tenant,actor,employee,grant.identity(),item.projectKey(),item.externalId(),
                            item.version(),guard.requirements(item),time(now),time(now),time(now));
                }
            });
        } catch (AccessDeniedException revoked) {
            tx.executeWithoutResult(s->{
                settings.lockOwner(actor);
                settings.pause(tenant,actor,grant.identity());
            });
        }
    }

    List<Job> jobs(int limit,boolean monitor) {
        return tx.execute(s->{
            var now=Instant.now();
            String phases=monitor?"state='RUNNING'":"state in ('ROUTING','GATHERING','QUEUED')";
            var list=db.query("select * from team_wetask_auto_job where "+phases+"""
                     and due_at<=? order by due_at,id limit ? for update skip locked
                    """,(r,n)->new Job(r.getString("id"),new Grant(r.getString("tenant_id"),r.getString("actor"),
                    r.getString("identity_hash")),r.getString("project_key"),r.getString("external_id"),
                    r.getLong("source_version"),r.getString("requirements_hash"),r.getString("state"),
                    r.getString("member_id"),r.getInt("member_version"),r.getString("run_id"),r.getInt("attempts"),
                    uuid()),time(now),limit);
            for (var row:list) db.update("update team_wetask_auto_job set due_at=?,lease_id=? where id=?",
                    time(now.plusSeconds(monitor?20:120)),row.lease(),row.id());
            return list;
        });
    }

    private boolean lock(Job job) {
        settings.lockOwner(job.grant().actor());
        return !db.queryForList("""
                select id from team_wetask_auto_job where id=? and state=? and lease_id=? and due_at>? for update
                """,job.id(),job.phase(),job.lease(),time(Instant.now())).isEmpty();
    }

    private WeTaskInbox.Item current(Job job) {
        authorized(job.grant());
        var item=inbox.requireCurrent(job.grant().tenant(),job.project(),job.ticket());
        if (!WeTaskAutomationGuard.eligible(item) || !guard.requirements(item).equals(job.requirements())) throw denied();
        if ("RUNNING".equals(job.phase())) guard.requireRunning(job.id(),item,job.version());
        else if (item.version()!=job.version()) throw denied();
        return item;
    }

    void process(Job job) {
        try (var ignored=ActorContext.bind(job.grant().actor())) {
            switch (job.phase()) {
                case "ROUTING" -> route(job);
                case "GATHERING" -> {
                    if (!Boolean.TRUE.equals(tx.execute(s->lock(job)))) return;
                    current(job);
                    boolean ready=research.gather(job.id(),job.lease());
                    tx.executeWithoutResult(s->{
                        if (!lock(job)) return;
                        current(job);
                        db.update("""
                                update team_wetask_auto_job set state=?,reason=?,due_at=?,lease_id=null,updated_at=?
                                where id=?
                                """,ready?"QUEUED":"GATHERING",ready?"已核对授权资料":"等待所需资料返回",
                                time(Instant.now().plusSeconds(ready?0:3)),time(Instant.now()),job.id());
                    });
                }
                case "QUEUED" -> {
                    if (!Boolean.TRUE.equals(tx.execute(s->lock(job)))) return;
                    runs.submitAutomatic(job.id(),current(job),members.require(job.member(),job.memberVersion()),job.lease());
                    // Only this lease may advance the monitor. An instance dying here cannot restart inference.
                    db.update("""
                            update team_wetask_auto_job set due_at=?,attempts=0,lease_id=null
                            where id=? and lease_id=? and state='RUNNING'
                            """,time(Instant.now()),job.id(),job.lease());
                }
                case "RUNNING" -> tx.executeWithoutResult(s->{ if (lock(job)) monitor(job); });
                default -> throw denied();
            }
        } catch (WeTaskResearch.Incomplete missing) {
            tx.executeWithoutResult(s->{
                if (!lock(job)) return;
                settings.halt(job.id(),"MANUAL",missing.getMessage());
                db.update("update team_wetask_auto_job set retryable=true where id=? and run_id is null and browser_dispatched=false",job.id());
            });
        } catch (AccessDeniedException revoked) {
            finish(job,"工单、权限或成员已变化，请人工核对。");
        } catch (RuntimeException failure) {
            if (job.attempts()<2) {
                db.update("""
                        update team_wetask_auto_job set lease_id=null,attempts=attempts+1,due_at=?
                        where id=? and lease_id=? and state=? and due_at>?
                        """,time(Instant.now().plusSeconds(job.attempts()==0?10:40)),job.id(),job.lease(),job.phase(),
                        time(Instant.now()));
            } else finish(job,"自动处理未能完成，请检查成员和模型服务后手动处理。");
        }
    }

    private void finish(Job job,String reason) {
        tx.executeWithoutResult(s->{ if (lock(job)) settings.halt(job.id(),"MANUAL",reason); });
    }

    private void route(Job job) {
        if (!Boolean.TRUE.equals(tx.execute(s->lock(job)))) return;
        var grant=job.grant();
        var granted=guard.permissions(grant.tenant(),grant.actor(),grant.identity());
        if (!granted.enabled()) throw denied();
        var choice=router.choose(current(job),members.list(),granted.names());
        tx.executeWithoutResult(s->{
            if (!lock(job)) return;
            var item=current(job);
            var member=choice.member();
            if (member==null) {
                settings.halt(job.id(),"MANUAL",choice.reason());
                return;
            }
            members.require(member.id(),member.version());
            research.plan(job.id(),item,choice);
            var now=time(Instant.now());
            boolean gather=!choice.sources().isEmpty();
            String ticket=item.title()+"\n"+Objects.toString(item.description(),"");
            String business=com.finflow.studio.assistant.WebObjective.planned(choice.sources())?ticket:
                    CrewWebSteps.from(ticket).map(CrewWebSteps.Plan::business).orElse(ticket);
            var formats=CrewPlan.formats(business,choice.format());
            db.update("""
                    update team_wetask_auto_job set state=?,member_id=?,member_version=?,member_name=?,
                      reason=?,planned_tools=?,output_format=?,output_formats=?,lease_id=null,attempts=0,due_at=?,updated_at=? where id=?
                    """,gather?"GATHERING":"QUEUED",member.id(),member.version(),member.name(),
                    gather?"正在收集本次授权的资料":choice.reason(),CrewPlan.encodeTools(choice.sources()),
                    formats.getFirst(),String.join(",",formats),now,now,job.id());
        });
    }

    private void monitor(Job job) {
        var item=current(job);
        var execution=db.queryForList("select status from assistant_crew_run where id=? and owner_id=?",
                String.class,job.run(),job.grant().actor()).stream().findFirst().orElseThrow(TeamDirectory::denied);
        boolean success="SUCCEEDED".equals(execution);
        if (!success && !"RUNNING".equals(execution)) {
            settings.halt(job.id(),"MANUAL","AI 成员未完成工作，请查看执行记录。");
            return;
        }
        if (success) db.update("delete from team_wetask_material where job_id=?",job.id());
        if (success && guard.pauseUnverified(job.id(),job.grant().actor())) return;
        var writes=db.query("""
                select state,remote_version from team_wetask_personal_action where automation_id=?
                order by source_version desc
                """,(r,n)->new Write(r.getString(1),r.getLong(2)),job.id());
        String reason;
        boolean review=false;
        if (writes.isEmpty()) {
            actions.progress(job.id(),job.version(),item,false);
            reason="已开始处理，正在同步进度。";
        } else {
            var latest=writes.getFirst();
            switch (latest.state()) {
                case "SENT" -> {
                    if (item.version()!=latest.version()) {
                        reason="正在核对 WeTask 最新版本。";
                    } else if (writes.size()==2 && success) {
                        review=true;
                        reason="成果已生成，请审核后提交。";
                    } else if (success) {
                        actions.progress(job.id(),job.version(),item,true);
                        reason="成果已生成，正在同步进度。";
                    } else {
                        reason="正在处理，开工进度已同步。";
                    }
                }
                case "QUEUED","LEASED" -> reason="正在向 WeTask 同步进度。";
                case "UNCERTAIN","VERIFYING" -> reason="正在核对 WeTask 回执，不会重复写入。";
                default -> {
                    settings.halt(job.id(),"MANUAL","进度未同步，请核对工单和权限后手动处理。");
                    return;
                }
            }
        }
        var now=Instant.now();
        db.update("""
                update team_wetask_auto_job set state=?,reason=?,lease_id=null,attempts=0,due_at=?,updated_at=? where id=?
                """,review?"REVIEW":"RUNNING",reason,time(now.plusSeconds(3)),time(now),job.id());
    }
}
