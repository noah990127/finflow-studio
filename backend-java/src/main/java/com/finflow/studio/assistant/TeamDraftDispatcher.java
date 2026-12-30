package com.finflow.studio.assistant;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.teamops.TeamCrewTasks;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/** No lock spans model I/O. Unknown routing outcomes require manual handling, never a paid replay. */
@Service
class TeamDraftDispatcher {
    record Job(String id,String actor,String tenant,String project,long revision,String task,long version,String lease) {
        TeamCrewTasks.Target target() { return new TeamCrewTasks.Target(tenant,task,version,"REVIEW"); }
    }
    private final Semaphore slots=new Semaphore(4);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final TeamDraftPolicy policy;
    private final TeamCrewTasks tasks;
    private final WeTaskCrewRouter router;
    private final CrewJobs sessions;
    private final AgentCrewRuns runs;

    TeamDraftDispatcher(JdbcTemplate db,TransactionTemplate tx,TeamDraftPolicy policy,TeamCrewTasks tasks,
                        WeTaskCrewRouter router,CrewJobs sessions,AgentCrewRuns runs) {
        this.db=db; this.tx=tx; this.policy=policy; this.tasks=tasks; this.router=router;
        this.sessions=sessions; this.runs=runs;
    }

    @Scheduled(initialDelayString="${finflow.teamops.scan-start-ms:5000}",fixedDelay=2000)
    void scan() {
        for (var job:take(slots.availablePermits())) {
            slots.acquireUninterruptibly();
            Thread.ofVirtual().name("team-draft").start(()->{
                try { process(job); }
                catch (RuntimeException e) {
                    LoggerFactory.getLogger(TeamDraftDispatcher.class).warn("Team draft deferred ({})",e.getClass().getSimpleName());
                } finally { slots.release(); }
            });
        }
    }

    List<Job> take(int free) {
        if (free<=0) return List.of();
        return tx.execute(s->{
            db.update("""
                    update team_draft_job set state='MANUAL',reason='匹配中断，请手动委派',lease_id=null
                    where state='ROUTING' and due_at<=current_timestamp
                    """);
            var jobs=db.query("""
                    select * from team_draft_job where state='QUEUED' and due_at<=current_timestamp
                    order by due_at,id limit ? for update skip locked
                    """,(r,n)->new Job(r.getString("id"),r.getString("actor"),r.getString("tenant_id"),
                    r.getString("project_id"),r.getLong("revision"),r.getString("task_id"),r.getLong("task_version"),
                    UUID.randomUUID().toString()),free);
            for (var job:jobs) db.update("""
                    update team_draft_job set due_at=current_timestamp + interval '120' second,
                        state='ROUTING',lease_id=?,reason='匹配 AI 成员' where id=?
                    """,job.lease,job.id);
            return jobs;
        });
    }

    private void manual(Job job,String reason) {
        db.update("""
                update team_draft_job set state='MANUAL',reason=?,lease_id=null
                where id=? and state='ROUTING' and lease_id=?
                """,reason,job.id,job.lease);
    }

    private void verify(Job job,boolean lock) {
        if (!job.actor.equals(ActorContext.current()) || db.queryForList("""
                select j.id from team_draft_job j
                where j.id=? and j.lease_id=? and j.state='ROUTING' and j.due_at>current_timestamp
                  and j.actor=? and j.tenant_id=? and j.task_id=? and j.task_version=? and j.revision=? and j.project_id=?
                  and exists(select 1 from team_task t where t.id=j.task_id and t.tenant_id=j.tenant_id
                    and t.owner=j.actor and t.project_id=j.project_id and t.status='IN_PROGRESS'
                    and t.version=j.task_version and not t.transfer_pending)
                  and not exists(select 1 from assistant_crew_task_session c where c.tenant_id=j.tenant_id
                    and c.task_id=j.task_id and c.owner_id=j.actor)
                """+(lock?" for update":""),job.id,job.lease,job.actor,job.tenant,job.task,job.version,
                job.revision,job.project).isEmpty()) throw new AccessDeniedException("任务、委派或授权已变化");
        policy.require(job.tenant,job.project,job.revision);
        tasks.checkExecution(job.target());
    }

    private boolean reserve(Job job) {
        return Boolean.TRUE.equals(tx.execute(s->{
            policy.lockOwner();
            verify(job,true);
            // No member matching, quota use or model call for placeholder-only assignments.
            if (tasks.brief(job.target())!=CrewBrief.READY) {
                manual(job,CrewBrief.NEED);
                return false;
            }
            if (!db.queryForList("select 1 from team_draft_job where id=? and started_at is not null",job.id).isEmpty())
                return false;
            if (db.queryForObject("""
                    select count(*) from team_draft_job where actor=? and started_at>current_timestamp - interval '1' day
                    """,Integer.class,job.actor)>=20) {
                manual(job,"已到 24 小时内 20 次匹配上限，请手动委派");
                return false;
            }
            if (db.queryForObject("""
                    select count(*) from team_draft_job j left join assistant_crew_run r on r.id=j.run_id
                    where j.actor=? and (r.status='RUNNING' or (j.state='ROUTING' and j.started_at is not null))
                    """,Integer.class,job.actor)>=2) {
                db.update("""
                        update team_draft_job set state='QUEUED',lease_id=null,reason='等待空闲时段',
                          due_at=current_timestamp + interval '30' second where id=?
                        """,job.id);
                return false;
            }
            db.update("update team_draft_job set started_at=current_timestamp where id=?",job.id);
            return true;
        }));
    }

    void process(Job job) {
        try (var ignored=ActorContext.bind(job.actor)) {
            if (!reserve(job)) return;
            String task=db.queryForObject("""
                    select title,description,criteria from team_task
                    where tenant_id=? and id=? and owner=? and version=?
                    """,(r,n)->String.join("\n",r.getString(1),r.getString(2),r.getString(3)),
                    job.tenant,job.task,job.actor,job.version);
            var decision=router.chooseDraft(job.tenant,task,policy.require(job.tenant,job.project,job.revision),
                    ()->verify(job,false));
            if (decision.member()==null) {
                manual(job,decision.reason());
                return;
            }
            runs.submitDraft(new AgentCrewRuns.TeamDraft(job.id,()->{
                // The caller holds the same employee lock as manual delegation, pause and member edits.
                verify(job,true);
                return sessions.open(job.tenant,job.task,job.version,null).sessionId();
            }),job.target(),decision.member());
        } catch (AccessDeniedException stale) {
            manual(job,"任务、委派或权限已变化，请检查后手动处理");
        } catch (RuntimeException failure) {
            manual(job,"未能自动准备，请核对模型、成员和任务后手动处理");
        }
    }
}
