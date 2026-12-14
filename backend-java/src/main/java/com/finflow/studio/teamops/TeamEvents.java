package com.finflow.studio.teamops;

import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;

/** A short transaction serializes writes within one tenant. Never hold it while calling a worker. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class TeamEvents {
    private final JdbcTemplate db;
    private final JsonMapper json;

    public TeamEvents(JdbcTemplate db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    public String begin(String tenant, String requestId, Object request) {
        if (!ActorContext.isBound()) throw new SecurityException("请先登录");
        if (requestId == null || requestId.isBlank() || requestId.length() > 128) {
            throw new IllegalArgumentException("缺少有效的请求编号");
        }
        String actor = ActorContext.current();
        if (!"@teamops".equals(actor) && db.queryForList("""
                select 1 from team_member where tenant_id=? and username=? and enabled=true
                """,tenant,actor).isEmpty()) throw TeamDirectory.denied();
        String hash = digest(request.getClass().getName() + "\n" + json.writeValueAsString(request));
        if (db.queryForList("select revision from team_tenant where id=? for update", tenant).isEmpty()) {
            throw new com.finflow.studio.auth.AccessDeniedException("组织不可用");
        }
        var previous = db.query("""
                select aggregate_id,request_hash from team_event where tenant_id=? and actor=? and request_id=?
                """, (rs, n) -> {
            if (!rs.getString(2).equals(hash)) throw new IllegalStateException("同一请求编号不能用于不同操作");
            return rs.getString(1);
        }, tenant, actor, requestId);
        if (!previous.isEmpty()) return previous.getFirst();
        var event = UUID.randomUUID().toString();
        db.update("""
                insert into team_event(id,tenant_id,actor,kind,aggregate_id,action,details,request_id,request_hash,created_at)
                values (?,?,?,'','','','{}',?,?,?)
                """, event, tenant, actor, requestId, hash, java.sql.Timestamp.from(Instant.now()));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void beforeCommit(boolean readOnly) {
                if (db.queryForObject("select kind from team_event where tenant_id=? and id=?", String.class, tenant, event).isBlank())
                    throw new IllegalStateException("未记录业务事件，已撤销更改");
            }
        });
        return null;
    }

    public void emit(String tenant, String requestId, String kind, String aggregateId, String action,
                     Object details, Collection<String> recipients) {
        if (!ActorContext.isBound()) throw new SecurityException("请先登录");
        String actor = ActorContext.current();
        String event = db.queryForObject("""
                select id from team_event where tenant_id=? and actor=? and request_id=? and kind=''
                """, String.class, tenant, actor, requestId);
        db.update("""
                update team_event set kind=?,aggregate_id=?,action=?,details=?,
                change_revision=case when ?='task' then (select revision+1 from team_tenant where id=?) end
                where tenant_id=? and id=?
                """, kind, aggregateId, action, json.writeValueAsString(details), kind, tenant, tenant, event);
        Instant now = Instant.now();
        var receivers = recipients.stream().filter(s -> s != null && !s.isBlank() && !s.equals(actor)).distinct().toList();
        if (!receivers.isEmpty()) {
            db.batchUpdate("""
                    insert into team_notice(id,tenant_id,event_id,recipient,created_at) values(?,?,?,?,?)
                    """, receivers, 100, (ps, user) -> {
                ps.setString(1, UUID.randomUUID().toString());
                ps.setString(2, tenant);
                ps.setString(3, event);
                ps.setString(4, user);
                ps.setTimestamp(5, java.sql.Timestamp.from(now));
            });
        }
        // A receipt is private. It must not invalidate every dashboard in a large organization.
        if (!"notice".equals(kind) && !"intake".equals(kind)) {
            int changed = Set.of("tenant","project","unit","member").contains(kind) ? 1 : 0;
            db.update("update team_tenant set revision=revision+1,directory_revision=directory_revision+? where id=?",changed,tenant);
        }
    }

    // Under the ACCEPT lock. One batch shares the acceptance revision. The event
    // references only the downstream task, never its (possibly private) prerequisite.
    void dependenciesReady(String tenant, String accepted, java.util.function.Supplier<Set<String>> eligible) {
        record Receipt(String task, String owner, String event) {}
        var receipts = db.query("""
                select t.id,t.owner from team_dependency link join team_task t
                  on t.tenant_id=link.tenant_id and t.id=link.task_id
                where link.tenant_id=? and link.depends_on=? and t.owner<>''
                  and t.status in ('PENDING_CLAIM','IN_PROGRESS','BLOCKED','RETURNED_FOR_REVISION','EXTENSION_REQUESTED')
                  and not exists (select 1 from team_dependency dep join team_task p
                      on p.tenant_id=dep.tenant_id and p.id=dep.depends_on
                      where dep.tenant_id=t.tenant_id and dep.task_id=t.id and p.status<>'ACCEPTED')
                """, (rs,i) -> new Receipt(rs.getString(1),rs.getString(2),UUID.randomUUID().toString()),tenant,accepted);
        if (receipts.isEmpty()) return;
        var members = eligible.get();
        receipts.removeIf(r -> !members.contains(r.owner()));
        if (receipts.isEmpty()) return;
        var now = java.sql.Timestamp.from(Instant.now());
        db.batchUpdate("""
                insert into team_event(id,tenant_id,actor,kind,aggregate_id,action,details,request_id,request_hash,created_at,change_revision)
                values(?,?,'@teamops','task',?,'DEPENDENCY_READY','{}',?,?,?,(select revision from team_tenant where id=?))
                """, receipts,100,(ps,r) -> {
            ps.setString(1,r.event());
            ps.setString(2,tenant);
            ps.setString(3,r.task());
            ps.setString(4,"dependency-ready:"+r.task());
            ps.setString(5,digest(r.task()));
            ps.setTimestamp(6,now);
            ps.setString(7,tenant);
        });
        db.batchUpdate("insert into team_notice(id,tenant_id,event_id,recipient,created_at) values(?,?,?,?,?)",
                receipts,100,(ps,r) -> {
            ps.setString(1,UUID.randomUUID().toString());
            ps.setString(2,tenant);
            ps.setString(3,r.event());
            ps.setString(4,r.owner());
            ps.setTimestamp(5,now);
        });
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
