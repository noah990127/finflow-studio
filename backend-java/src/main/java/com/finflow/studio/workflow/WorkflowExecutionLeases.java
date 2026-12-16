package com.finflow.studio.workflow;

import com.finflow.studio.assistant.ExecutionCapacity;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** A generation belongs to one execution attempt, including after a review. No running attempt
 * is ever taken over. Only a committed, not-yet-claimed queue entry can move to another node. */
@Service
public class WorkflowExecutionLeases {
    record Ticket(String id,String actor,String token) {}
    private record Row(String actor,String parent) {}
    private static final String INTERRUPTED = "执行已中断或超时，外部操作可能已完成。请先核对实际结果，再决定是否继续";
    private final JdbcClient jdbc;
    private final WorkflowRunEventService events;
    private final ExecutionCapacity capacity;
    private final long timeout;
    final TransactionTemplate tx;
    private final ConcurrentHashMap<String,Ticket> running = new ConcurrentHashMap<>();
    private volatile boolean closing;

    public WorkflowExecutionLeases(JdbcClient jdbc, WorkflowRunEventService events, ExecutionCapacity capacity,
            TransactionTemplate tx, @Value("${finflow.workflow.execution-timeout-seconds:7200}") long timeout) {
        this.jdbc=jdbc;
        this.events=events;
        this.capacity=capacity;
        this.tx=tx;
        this.timeout=Math.max(30,timeout);
    }

    private Instant now() {
        return jdbc.sql("select current_timestamp").query(OffsetDateTime.class).single().toInstant();
    }

    private boolean hasRoom(String actor, Instant now) {
        return jdbc.sql("""
                select count(*), count(case when execution_actor=:actor then 1 end) from workflow_run
                where status in ('RUNNING','CANCEL_REQUESTED') and lease_until>:now and parent_run_id=''
                """).param("actor",actor).param("now",now).query((r,n)->
                r.getLong(1)<capacity.getGlobal() && r.getLong(2)<capacity.getPerUser()).single();
    }

    Ticket claim(String id) {
        if (closing) return null;
        var ticket=tx.execute(status -> {
            if (capacity.getGlobal()!=Integer.MAX_VALUE || capacity.getPerUser()!=Integer.MAX_VALUE)
                jdbc.sql("select id from assistant_crew_capacity where id=1 for update").query(Integer.class).single();
            var row=jdbc.sql("""
                    select execution_actor,parent_run_id from workflow_run
                    where id=:id and status='QUEUED' and execution_actor<>'' for update
                    """).param("id",id).query((r,n)->new Row(r.getString(1),r.getString(2))).optional().orElse(null);
            if (row==null || closing) return null;
            var now=now();
            if (row.parent.isEmpty() && !hasRoom(row.actor,now)) return null;
            // Sub-workflows share their waiting parent's admission, or a per-user cap of one deadlocks.
            if (!row.parent.isEmpty() && jdbc.sql("""
                    select 1 from workflow_run where id=:parent and execution_actor=:actor
                    and status='RUNNING' and lease_until>:now and execution_deadline>:now
                    """).param("parent",row.parent).param("actor",row.actor).param("now",now)
                    .query(Integer.class).optional().isEmpty()) return null;
            var t=new Ticket(id,row.actor,UUID.randomUUID().toString());
            int changed=jdbc.sql("""
                    update workflow_run set status='RUNNING', started_at=coalesce(started_at,:now),
                      lease_token=:token,lease_until=:until,execution_deadline=:deadline
                    where id=:id and status='QUEUED' and execution_actor=:actor
                    and exists(select 1 from project p where p.id=workflow_run.project_id and p.deleted=false
                      and p.owner_id=:actor)
                    and not exists(select 1 from user_account a where a.username=:actor and a.enabled=false)
                    """).param("now",now).param("token",t.token).param("until",now.plusSeconds(90))
                    .param("deadline",now.plusSeconds(timeout)).param("id",id).param("actor",row.actor).update();
            if (changed!=1) {
                finish(id,"FAILED","项目或执行账号不可用，请先核对授权","{}");
                return null;
            }
            events.publish(id,"RUN_STATUS","","","RUNNING",2,"工作流开始执行","");
            return t;
        });
        if (ticket!=null) {
            running.put(ticket.token,ticket);
            if (closing) { stop(ticket); return null; }
        }
        return ticket;
    }

    void release(Ticket ticket) { running.remove(ticket.token,ticket); }

    @Scheduled(scheduler="leaseScheduler", fixedDelay=15000)
    public void heartbeat() {
        if (closing || running.isEmpty()) return;
        var now=now();
        for (var t:running.values()) {
            int changed=jdbc.sql("""
                    update workflow_run set lease_until=:until where id=:id and lease_token=:token
                      and lease_until>current_timestamp and execution_deadline>current_timestamp and status='RUNNING'
                    """).param("until",now.plusSeconds(90)).param("id",t.id).param("token",t.token).update();
            if (changed==0) release(t);
        }
    }

    void lock(String id) {
        jdbc.sql("select id from workflow_run where id=:id for update").param("id",id).query(String.class).single();
    }

    private String status(Ticket t) {
        return jdbc.sql("""
                select status from workflow_run where id=:id and lease_token=:token
                and lease_until>current_timestamp and execution_deadline>current_timestamp
                """).param("id",t.id).param("token",t.token).query(String.class).optional().orElse("");
    }

    void guarded(Ticket t,Runnable change) {
        tx.executeWithoutResult(s -> {
            lock(t.id);
            if (!status(t).equals("RUNNING")) throw new CancellationException("执行已停止");
            change.run();
        });
    }

    void complete(Ticket t,String result,String error,String output) {
        tx.executeWithoutResult(s -> {
            lock(t.id);
            switch(status(t)) {
                case "RUNNING" -> finish(t.id,result,error,output);
                case "CANCEL_REQUESTED" -> finish(t.id,"CANCELED","运行已停止，请核对已经发出的操作",output);
                default -> { /* lost lease or another generation, leave recovery to the current owner */ }
            }
        });
    }

    // Called with the run locked. Keep the last successful snapshots for an explicit human retry.
    void finish(String id,String result,String error,String output) {
        var now=now();
        String message=error==null ? "" : error.substring(0,Math.min(error.length(),1800));
        if (!"SUCCEEDED".equals(result)) {
            int paused=jdbc.sql("""
                    update workflow_definition set next_run_at=null where next_run_at is not null and exists(
                       select 1 from workflow_run r where r.id=:id and r.trigger_type='SCHEDULED'
                       and r.workflow_id=workflow_definition.id and r.workflow_version=workflow_definition.current_version)
                    """).param("id",id).update();
            if (paused>0) message+="。该版本的定时执行已暂停，核对后重新保存计划";
            for (String table:List.of("workflow_activity_run","workflow_node_run"))
                jdbc.sql("update "+table+" set status=:status,error_message=:error,finished_at=:now "+
                         "where run_id=:id and status in ('RUNNING','WAITING_REVIEW')")
                        .param("status",result).param("error",message).param("now",now).param("id",id).update();
        }
        jdbc.sql("""
                update workflow_run set status=:result,current_node_id=null,output_json=coalesce(:output,output_json),
                  error_message=:error,finished_at=:now,lease_token='',lease_until=null,execution_deadline=null where id=:id
                """).param("result",result).param("output",output).param("error",message).param("now",now).param("id",id).update();
        events.publish(id,"RUN_COMPLETED","","",result,100,
                "SUCCEEDED".equals(result) ? "工作流运行完成，成果已加入项目" : message,"");
    }

    private static final String EXPIRED = """
            (r.status in ('RUNNING','CANCEL_REQUESTED') and
                (r.lease_until is null or r.lease_until<=current_timestamp or r.execution_deadline is null
                    or r.execution_deadline<=current_timestamp))
            or (r.status='QUEUED' and r.execution_actor='')
            or (r.parent_run_id<>'' and r.status in ('QUEUED','RUNNING','CANCEL_REQUESTED','WAITING_REVIEW')
                and not exists(select 1 from workflow_run parent where parent.id=r.parent_run_id
                    and parent.status='RUNNING' and parent.lease_until>current_timestamp and parent.execution_deadline>current_timestamp))
            """;

    void recover() {
        var ids=jdbc.sql("select r.id from workflow_run r where "+EXPIRED+" order by r.created_at limit 100")
                .query(String.class).list();
        for (var id:ids) tx.executeWithoutResult(s -> {
            var stale=jdbc.sql("select r.status from workflow_run r where r.id=:id and ("+EXPIRED+") for update")
                    .param("id",id).query(String.class).optional();
            stale.ifPresent(value -> finish(id,value.equals("CANCEL_REQUESTED")?"CANCELED":"FAILED",INTERRUPTED,null));
        });
    }

    private void stop(Ticket t) {
        complete(t,"FAILED",INTERRUPTED,null);
        release(t);
    }

    @PreDestroy
    public void shutdown() {
        closing=true;
        running.values().forEach(this::stop);
    }
}
