package com.finflow.studio.assistant;

import jakarta.annotation.PreDestroy;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** One new token for each execution interval. Waiting for a human never consumes a slot. */
@Service
class ExecutionLeases {
    static final String LIVE = " and lease_token=:lease and lease_until>current_timestamp";
    static final String DEADLINE = "current_timestamp + interval '90' second";
    static final String RELEASE = "lease_token=null,lease_until=null";
    static final String INTERRUPTED = "执行连接已中断，未自动重试。请核验已保存成果、模型计费和外部提交结果。";

    private final String node = UUID.randomUUID() + ".";
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ExecutionCapacity capacity;
    private final ConcurrentHashMap<String, Thread> workers = new ConcurrentHashMap<>();
    private record Attempt(String id,String token,boolean fixed) {}
    private final ThreadLocal<Attempt> current = new ThreadLocal<>();
    private final AtomicBoolean stopping = new AtomicBoolean();

    ExecutionLeases(JdbcTemplate db, TransactionTemplate tx, ExecutionCapacity capacity) {
        this.db=db;
        this.tx=tx;
        this.capacity=capacity;
    }

    String next() { return node + UUID.randomUUID(); }

    String token() {
        var token=current.get();
        if (token==null) throw new CancellationException("当前操作没有执行授权");
        return token.token();
    }

    /** Standalone editor operations have no queue attempt. Background publication always has one. */
    <T> T persist(java.util.function.Supplier<T> publication) {
        var attempt=current.get();
        if (attempt==null) return publication.get();
        return tx.execute(status->{
            if (db.queryForList("select id from "+table(attempt.fixed())+
                    " where id=? and status='RUNNING' and lease_token=? and lease_until>current_timestamp for update",
                    String.class,attempt.id(),attempt.token()).isEmpty()) throw new CancellationException();
            return publication.get();
        });
    }

    boolean claimAssistant(String id, String actor, String lease) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (stopping.get() || !capacity.available(false,actor)) return false;
            // A stale worker callback cannot borrow the credential after a confirmation.
            return db.update("""
                    update assistant_run set status='RUNNING',started_at=coalesce(started_at,current_timestamp),
                        gateway_token=?,active_tool=null,lease_token=?,lease_until=
                    """ + DEADLINE + """
                     where id=? and status='QUEUED' and exists (
                       select 1 from assistant_session s where s.id=assistant_run.session_id and s.default_user_id=?)
                    """,UUID.randomUUID()+"."+UUID.randomUUID(),lease,id,actor)==1;
        }));
    }

    /** Called at the end of the fixed session/project claim transaction, also for a guided continuation. */
    boolean claimFixed(String id, String actor, String lease, boolean continuation, String snapshot) {
        if (stopping.get() || !capacity.available(true,actor)) return false;
        if (continuation) {
            return db.update("update fixed_work_run set lease_token=?,lease_until="+DEADLINE+
                    " where id=? and status='RUNNING' and lease_token is null"+
                    " and exists (select 1 from guided_checkpoint where run_id=? and state='READY')",lease,id,id)==1;
        }
        return db.update("update fixed_work_run set status='RUNNING',started_at=current_timestamp,snapshot_json=?,"+
                "lease_token=?,lease_until="+DEADLINE+" where id=? and status='QUEUED'",snapshot,lease,id)==1;
    }

    boolean active(String id, String lease, boolean fixed) {
        return !db.queryForList("select id from "+table(fixed)+
                " where id=? and status='RUNNING' and lease_token=? and lease_until>current_timestamp",String.class,id,lease).isEmpty();
    }

    /** Serialize actual writes, never the model/tool operation. */
    void lockFixed(String id,String lease) {
        if (db.queryForList("""
                select id from fixed_work_run where id=? and status='RUNNING'
                  and lease_token=? and lease_until>current_timestamp for update
                """,String.class,id,lease).isEmpty()) throw new CancellationException();
    }

    interface Scope extends AutoCloseable { @Override void close(); }

    /** A worker can reach the callback endpoint on a different backend. Only accept this attempt's token. */
    Scope callback(String id, String gateway, boolean write) {
        if (gateway==null || gateway.isBlank()) throw new SecurityException("Agent 工具网关凭证无效");
        var token=db.queryForList("""
                select lease_token from assistant_run where id=? and gateway_token=? and status='RUNNING'
                  and lease_token is not null and lease_until>current_timestamp
                """,String.class,id,gateway).stream().findFirst()
                .orElseThrow(()->new SecurityException("Agent 工具网关凭证无效或已过期"));
        var invocation=UUID.randomUUID().toString();
        if (write && db.update("""
                update assistant_run set active_tool=? where id=? and status='RUNNING'
                and lease_token=? and lease_until>current_timestamp and active_tool is null
                """,invocation,id,token)!=1) throw new IllegalStateException("上次写入工具尚未返回，请先核对执行记录");
        var previous=current.get();
        current.set(new Attempt(id,token,false));
        return () -> {
            restore(previous);
            if (write) db.update("update assistant_run set active_tool=null where id=? and lease_token=? and active_tool=?",
                    id,token,invocation);
        };
    }

    Scope watch(String id, String lease, boolean fixed) {
        var thread=Thread.currentThread();
        workers.put(lease,thread);
        var previous=current.get();
        current.set(new Attempt(id,lease,fixed));
        var pulse=Thread.ofVirtual().name("execution-pulse-"+id).start(()->{
            try {
                while (!stopping.get()) {
                    Thread.sleep(15000);
                    if (!renew(id,lease,fixed)) break;
                }
            } catch (InterruptedException done) {
                return;
            } catch (DataAccessException disconnected) {
                // Never continue an ambiguous operation on a new backend.
            }
            if (workers.get(lease)==thread) thread.interrupt();
        });
        return () -> {
            workers.remove(lease,thread);
            pulse.interrupt();
            restore(previous);
        };
    }

    private void restore(Attempt previous) {
        if (previous==null) current.remove(); else current.set(previous);
    }

    boolean renew(String id,String lease,boolean fixed) {
        if (!lease.startsWith(node)) return false;
        return db.update("update "+table(fixed)+" set lease_until="+DEADLINE+
                " where id=? and status='RUNNING' and lease_token=? and lease_until>current_timestamp",id,lease)==1;
    }

    private static String table(boolean fixed) { return fixed ? "fixed_work_run" : "assistant_run"; }

    @PreDestroy
    void stop() {
        stopping.set(true);
        try {
            for (boolean fixed : new boolean[]{false,true}) {
                db.update("update "+table(fixed)+" set lease_until=current_timestamp"+
                        " where status in ('RUNNING','CANCEL_REQUESTED') and lease_token like ?",node+"%");
            }
        } finally { workers.values().forEach(Thread::interrupt); }
    }
}
