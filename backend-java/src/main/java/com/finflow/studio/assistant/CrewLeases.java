package com.finflow.studio.assistant;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.CancellationException;

/**
 * A run id is never reassigned. A fresh process id plus the run id fences writes even if an old
 * model call returns after a crash, pause or partition. All deadline comparisons use the database.
 */
@Service
class CrewLeases {
    static final String DEADLINE = "current_timestamp + interval '90' second";
    static final String LIVE = " and lease_owner=? and lease_until>current_timestamp";
    private static final String INTERRUPTED =
            "执行连接中断，已保存的步骤会保留。未保存的调用可能已计费，请核对后再继续。";
    private final String node = UUID.randomUUID().toString();
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ExecutionCapacity capacity;

    CrewLeases(JdbcTemplate db, TransactionTemplate tx, ExecutionCapacity capacity) {
        this.db = db;
        this.tx = tx;
        this.capacity = capacity;
    }

    String node() { return node; }

    void startup() {
        if (db.queryForList("select id from assistant_crew_capacity where id=1").isEmpty()) {
            try { db.update("insert into assistant_crew_capacity(id) values(1)"); }
            catch (DuplicateKeyException concurrentStartup) { /* Another instance initialized the row. */ }
        }
        // Pre-lease versions must be drained before the first upgrade.
        db.update("""
                update assistant_crew_run set status='FAILED',notice_ready_at=current_timestamp,error=?
                where status='RUNNING' and lease_until is null
                """, INTERRUPTED);
        expire();
    }

    @Scheduled(initialDelay = 15000, fixedDelay = 15000)
    void expire() {
        db.update("""
                update assistant_crew_run set status='FAILED',notice_ready_at=current_timestamp,error=?,lease_owner=null,lease_until=null
                where status='RUNNING' and lease_until<=current_timestamp
                """, INTERRUPTED);
    }

    void reserve(String actor) { capacity.reserveCrew(actor); }

    void admit(String id, String actor) {
        // Same lock order as submission. A revoked or expired job must roll back the quota update.
        tx.executeWithoutResult(status -> {
            capacity.admit(actor);
            if (db.queryForList("""
                    select id from assistant_crew_run where id=? and owner_id=? and status='RUNNING'
                    """ + LIVE + " for update",String.class,id,actor,node).isEmpty()) throw new CancellationException();
        });
    }

    boolean renew(String id) {
        // Expired owners cannot revive a lease between expiry and the next sweep.
        return db.update("update assistant_crew_run set lease_until=" + DEADLINE +
                " where id=? and status='RUNNING'" + LIVE, id,node)==1;
    }

    void fail(String id, String message) {
        db.update("""
                update assistant_crew_run set status='FAILED',notice_ready_at=current_timestamp,error=?,lease_owner=null,lease_until=null
                where id=? and status='RUNNING'
                """ + LIVE, message,id,node);
    }

    void stop() {
        db.update("""
                update assistant_crew_run set status='FAILED',notice_ready_at=current_timestamp,error=?,lease_owner=null,lease_until=null
                where lease_owner=? and status='RUNNING'
                """, INTERRUPTED,node);
    }
}
