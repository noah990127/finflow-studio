package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/** Idempotent, resumable time-based supervision. Never changes task state. */
@Service
public class TeamNoticeScanner {
    private static final Logger log = LoggerFactory.getLogger(TeamNoticeScanner.class);
    private static final String SYSTEM = "@teamops";
    private static final int BATCH = 250;
    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final TeamNoticePolicy policy;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final TaskService tasks;
    private final TeamDecisions decisions;
    private final TeamSubscriptionScanner subscriptions;
    private final AtomicBoolean running = new AtomicBoolean();

    public TeamNoticeScanner(JdbcClient db, TransactionTemplate tx, TeamNoticePolicy policy,
                             TeamDirectory directory, TeamEvents events, TaskService tasks, TeamDecisions decisions,
                             TeamSubscriptionScanner subscriptions) {
        this.subscriptions = subscriptions;
        this.decisions = decisions;
        this.db = db;
        this.tx = tx;
        this.policy = policy;
        this.directory = directory;
        this.events = events;
        this.tasks = tasks;
    }

    @Async
    @Scheduled(initialDelayString = "${finflow.teamops.scan-start-ms:60000}",
               fixedDelayString = "${finflow.teamops.scan-ms:300000}")
    public void run() {
        if (!running.compareAndSet(false, true)) return;
        try {
            String cursor = "";
            for (;;) {
                var tenants = db.sql("select id from team_tenant where id>? order by id limit ?")
                        .params(cursor, BATCH).query(String.class).list();
                for (String tenant : tenants) {
                    try {
                        scan(tenant, Instant.now());
                    } catch (RuntimeException failure) {
                        log.error("TeamOps scan failed for tenant {} ({})", tenant, failure.getClass().getSimpleName());
                    }
                }
                if (tenants.size() < BATCH) break;
                cursor = tenants.getLast();
            }
        } finally {
            running.set(false);
        }
    }

    private record Due(String id, String status, String owner, String creator, String reviewer, String unit,
                       String project, String priority, Instant due, Instant updated, long version, boolean stalled) {}

    private static final String STALLED = """
            exists (select 1 from team_dependency d join team_task prior_task
              on d.tenant_id=prior_task.tenant_id and d.depends_on=prior_task.id
              where d.tenant_id=t.tenant_id and d.task_id=t.id and prior_task.status<>'ACCEPTED'
              and (prior_task.status='BLOCKED' or prior_task.due_at<?))
            """;

    void scan(String tenant, Instant now) {
        String cursor = "";
        for (;;) {
            var rows = db.sql("""
                    select id,status,owner,creator,reviewer,unit_id,project_id,priority,due_at,updated_at,version,
                    """ + STALLED + """
                    from team_task t where tenant_id=? and id>? and status not in
                    ('DRAFT','PENDING_CONFIRMATION','ACCEPTED','CANCELLED') order by id limit ?
                    """).params(Timestamp.from(now), tenant, cursor, BATCH).query((r, i) -> new Due(r.getString(1), r.getString(2),
                    r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7), r.getString(8),
                    r.getTimestamp(9) == null ? null : r.getTimestamp(9).toInstant(),
                    r.getTimestamp(10).toInstant(), r.getLong(11), r.getBoolean(12))).list();
            var candidates = new LinkedHashMap<String, Due>();
            for (var row : rows) {
                String action = action(row, now);
                if (action == null) continue;
                // New deadline or assignee starts a new cycle. Ordinary progress must not replay a due alert.
                boolean deadline = action.startsWith("DUE_") || action.startsWith("OVERDUE") || action.equals("DEPENDENCY_BLOCKED");
                String key = String.join("/", row.id(), action, target(row),
                        String.valueOf(deadline ? row.due() : row.updated()));
                candidates.put(UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString(), row);
            }
            pending(tenant, candidates, (key, row) -> dispatch(tenant, key, row, action(row, now), now));
            if (rows.size() < BATCH) break;
            cursor = rows.getLast().id();
        }
        milestones(tenant, now);
        decisionDeadlines(tenant, now);
        subscriptions.scan(tenant, now);
    }

    private <T> void pending(String tenant, Map<String,T> candidates, BiConsumer<String,T> work) {
        if (candidates.isEmpty()) return;
        db.sql("select request_id from team_event where tenant_id=:t and actor=:actor and request_id in (:keys)")
                .param("t", tenant).param("actor", SYSTEM).param("keys", candidates.keySet())
                .query(String.class).list().forEach(candidates::remove);
        candidates.forEach((key, row) -> {
            try (var ignored = ActorContext.bind(SYSTEM)) {
                work.accept(key, row);
            } catch (RuntimeException failure) {
                log.error("TeamOps reminder failed for tenant {} request {} ({})", tenant, key,
                        failure.getClass().getSimpleName());
            }
        });
    }

    private record Deadline(String id, String recipient, String requiredAction, int version) {}

    // The deadline governs the choice, not execution or review. At most one nudge per
    // person and responsibility. A handoff never notifies the previous decision maker.
    private void decisionDeadlines(String tenant, Instant now) {
        String cursor = "";
        for (;;) {
            var rows = db.sql("""
                    select d.id,d.status,d.requester,d.decider,d.version from team_decision d
                    join team_task t on t.tenant_id=d.tenant_id and t.id=d.task_id
                    where d.tenant_id=? and d.id>? and d.status in ('PENDING','NEEDS_INFO')
                      and t.status<>'CANCELLED' and d.due_at<? order by d.id limit ?
                    """).params(tenant,cursor,Timestamp.from(now),BATCH).query((rs,i) -> {
                boolean pending = rs.getString(2).equals("PENDING");
                return new Deadline(rs.getString(1),rs.getString(pending ? 4 : 3),
                        pending ? "DECIDE" : "SUPPLEMENT",rs.getInt(5));
            }).list();
            var candidates = new LinkedHashMap<String,Deadline>();
            for (var row : rows) {
                String token = "decision-late/" + row.id() + "/" + row.requiredAction() + "/" + row.recipient();
                candidates.put(UUID.nameUUIDFromBytes(token.getBytes(StandardCharsets.UTF_8)).toString(),row);
            }
            pending(tenant,candidates,(key,row) -> tx.executeWithoutResult(status -> {
                var metadata = Map.of("decision",row.id(),"action",row.requiredAction());
                if (events.begin(tenant,key,metadata)!=null) return;
                if (!decisions.canRemind(tenant,row.id(),row.recipient(),row.version(),row.requiredAction())) {
                    status.setRollbackOnly();
                    return;
                }
                events.emit(tenant,key,"decision",row.id(),row.requiredAction().equals("DECIDE")
                        ? "DECISION_LATE" : "MATERIAL_LATE",metadata,List.of(row.recipient()));
            }));
            if (rows.size()<BATCH) break;
            cursor = rows.getLast().id();
        }
    }

    private record LateMilestone(String project, String owner, long version, Instant earliest) {}

    // A single notice for the earliest missing milestone prevents a cascade after a long outage.
    private void milestones(String tenant, Instant now) {
        String cursor = "";
        for (;;) {
            var rows = db.sql("""
                    select p.id,p.owner,p.version,min(m.due_at)
                    from team_project p join team_milestone m on m.tenant_id=p.tenant_id and m.project_id=p.id
                    where p.tenant_id=? and p.id>? and p.status in ('PLANNED','ACTIVE')
                      and m.completed=false and m.due_at<?
                    group by p.id,p.owner,p.version order by p.id limit ?
                    """).params(tenant, cursor, Timestamp.from(now), BATCH).query((r,i) ->
                    new LateMilestone(r.getString(1),r.getString(2),r.getLong(3),r.getTimestamp(4).toInstant())).list();
            var candidates = new LinkedHashMap<String,LateMilestone>();
            for (var row : rows) {
                String key = "milestone/" + row.project() + "/" + row.owner() + "/" + row.earliest();
                candidates.put(UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString(), row);
            }
            pending(tenant, candidates, (key, row) -> tx.executeWithoutResult(status -> {
                var details = Map.of("project", row.project(), "deadline", row.earliest().toString());
                if (events.begin(tenant, key, details) != null) return;
                // Project version covers its roster, owner and milestone set, including completion.
                int active = db.sql("""
                        select count(*) from team_project p
                        join team_member m on m.tenant_id=p.tenant_id and m.username=p.owner and m.enabled=true
                        join user_account a on a.username=m.username and a.enabled=true
                        where p.tenant_id=? and p.id=? and p.version=? and p.owner=?
                        """).params(tenant, row.project(), row.version(), row.owner()).query(Integer.class).single();
                if (active != 1) {
                    status.setRollbackOnly();
                    return;
                }
                events.emit(tenant, key, "project", row.project(), "MILESTONE_OVERDUE", details, List.of(row.owner()));
            }));
            if (rows.size() < BATCH) return;
            cursor = rows.getLast().project();
        }
    }

    private String action(Due row, Instant now) {
        var reminder = policy.reminder(row.status(), row.priority(), row.updated(), row.due(), now);
        if (row.stalled() && (reminder == null || reminder.equals("STALE"))
                && Set.of("PENDING_CLAIM", "IN_PROGRESS", "RETURNED_FOR_REVISION").contains(row.status())) {
            return "DEPENDENCY_BLOCKED";
        }
        return reminder;
    }

    private static String target(Due row) {
        return switch (row.status()) {
            case "SUBMITTED" -> row.reviewer();
            case "UNASSIGNED", "REJECTED_CLAIM", "EXTENSION_REQUESTED" -> row.creator();
            default -> row.owner();
        };
    }

    private void dispatch(String tenant, String key, Due row, String action, Instant now) {
        tx.executeWithoutResult(status -> {
            var details = Map.of("task", row.id(), "rule", action);
            if (events.begin(tenant, key, details) != null) return;
            // Recheck the current task and any blocking dependency under the same tenant lock.
            boolean dependency = action.equals("DEPENDENCY_BLOCKED");
            var current = db.sql("select count(*) from team_task t where tenant_id=? and id=? and version=?"
                    + (dependency ? " and " + STALLED : "")).params(tenant, row.id(), row.version());
            if (dependency) current.param(Timestamp.from(now));
            if (current.query(Integer.class).single() != 1) {
                status.setRollbackOnly();
                return;
            }
            var recipients = recipients(tenant, row, action);
            recipients.removeIf(user -> !visible(tenant, row.id(), user));
            if (recipients.isEmpty()) {
                status.setRollbackOnly();
                return;
            }
            events.emit(tenant, key, "task", row.id(), action, details, recipients);
        });
    }

    private Set<String> recipients(String tenant, Due row, String action) {
        var users = new LinkedHashSet<String>();
        users.add(target(row));
        if (Set.of("OVERDUE_PROJECT","OVERDUE_DEPARTMENT","OVERDUE_CRITICAL","BLOCKED_ESCALATION","DEPENDENCY_BLOCKED").contains(action)) {
            users.add(row.creator());
            if (!row.project().isEmpty()) {
                db.sql("select owner from team_project where tenant_id=? and id=?")
                        .params(tenant, row.project()).query(String.class).optional().ifPresent(users::add);
            }
            if (!action.equals("OVERDUE_PROJECT") || row.project().isEmpty()) {
                var managers = directory.recipients(tenant, row.unit(), row.project());
                if (action.equals("OVERDUE_CRITICAL")) users.addAll(managers);
                else if (!managers.isEmpty()) {
                    users.addAll(db.sql("""
                            select username from team_member
                            where tenant_id=:t and username in (:users) and role='MANAGER' and enabled=true
                            """).param("t", tenant).param("users", managers).query(String.class).list());
                }
            }
        }
        return users;
    }

    private boolean visible(String tenant, String task, String user) {
        if (user.isBlank()) return false;
        try (var ignored = ActorContext.bind(user)) {
            return tasks.visible(tenant, task);
        } catch (AccessDeniedException denied) {
            return false;
        }
    }
}
