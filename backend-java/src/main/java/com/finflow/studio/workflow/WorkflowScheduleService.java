package com.finflow.studio.workflow;

import com.finflow.studio.auth.ActorContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;

@Service
public class WorkflowScheduleService {
    private static final Logger log = LoggerFactory.getLogger(WorkflowScheduleService.class);
    private final JdbcClient jdbc;
    private final WorkflowDefinitionService definitions;
    private final WorkflowRunService runs;
    private final TransactionTemplate tx;

    public WorkflowScheduleService(JdbcClient jdbc, WorkflowDefinitionService definitions, WorkflowRunService runs, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.definitions = definitions;
        this.runs = runs;
        this.tx = tx;
    }

    @Scheduled(fixedDelayString = "${finflow.workflow.scheduler-poll-ms:30000}")
    public void runDueWorkflows() {
        var now = jdbc.sql("select current_timestamp").query(java.time.OffsetDateTime.class).single().toInstant();
        var due = jdbc.sql("""
                select d.id, d.next_run_at, d.current_version, p.owner_id from workflow_definition d
                join project p on p.id = d.project_id
                where d.next_run_at is not null and d.next_run_at <= :now and p.deleted = false
                  and d.status='READY'
                  and not exists(select 1 from workflow_run r where r.workflow_id=d.id
                      and r.status in ('QUEUED','RUNNING','CANCEL_REQUESTED','WAITING_REVIEW'))
                  and not exists(select 1 from user_account a where a.username=p.owner_id and a.enabled=false)
                order by d.schedule_checked_at nulls first,d.next_run_at,d.id limit 20
                """).param("now", now).query(this::mapDue).list();
        for (var item : due) {
            try (var ignored = ActorContext.bind(item.ownerId())) {
                tx.executeWithoutResult(status -> fire(item,now));
            } catch (Exception exception) {
                // Rotate only the scan order. A failed transaction must leave the occurrence due.
                log.warn("Workflow {} dispatch deferred ({})", item.id(), exception.getClass().getSimpleName());
                jdbc.sql("""
                        update workflow_definition set schedule_checked_at=:now where id=:id
                            and next_run_at=:due and current_version=:version
                        """).param("now",now).param("id",item.id()).param("due",item.due()).param("version",item.version()).update();
            }
        }
    }

    private void fire(DueWorkflow item,Instant now) {
        if (jdbc.sql("""
                select id from workflow_definition where id=:id and current_version=:version
                    and status='READY' and next_run_at=:due for update
                """).param("id",item.id()).param("version",item.version()).param("due",item.due())
                .query(String.class).optional().isEmpty()) return;
        var workflow=definitions.get(item.id());
        if (!item.due().equals(workflow.nextRunAt()) || workflow.currentVersion()!=item.version()) return;
        var next=WorkflowScheduleSupport.nextRun(workflow.executionMode(),workflow.schedule(),now);
        if (next==null || !next.isAfter(now)) throw new IllegalStateException("工作流下次执行时间无效");
        runs.startScheduled(item.id(),item.due());
        // The captured version, all node records and this cursor commit before any executor is notified.
        int updated=jdbc.sql("""
                update workflow_definition set next_run_at=:next,schedule_checked_at=:now
                where id=:id and next_run_at=:due and current_version=:version
                """).param("next",next).param("now",now).param("id",item.id()).param("due",item.due())
                .param("version",item.version()).update();
        if (updated!=1) throw new IllegalStateException("调度计划已变更");
    }

    private DueWorkflow mapDue(ResultSet rs, int rowNum) throws SQLException {
        return new DueWorkflow(rs.getString("id"), rs.getTimestamp("next_run_at").toInstant(),
                rs.getString("owner_id"),rs.getInt("current_version"));
    }

    private record DueWorkflow(String id, Instant due, String ownerId,int version) { }
}
