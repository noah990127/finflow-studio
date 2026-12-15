package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.finflow.studio.teamops.EnterpriseAgenda.digest;

/** Independent of mandatory task reminders. Only aggregate counts enter a project digest. */
@Service
class TeamSubscriptionScanner {
    private static final Logger log = LoggerFactory.getLogger(TeamSubscriptionScanner.class);
    private static final int BATCH = 200;
    static final String BRIEF = "PROJECT_BRIEF", PROGRESS = "PROJECT_PROGRESS", RISK = "PROJECT_RISK";
    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final TeamEvents events;
    private final TeamDirectory directory;
    private final EnterprisePolicy policy;

    TeamSubscriptionScanner(JdbcClient db, TransactionTemplate tx, TeamEvents events,
                            TeamDirectory directory, EnterprisePolicy policy) {
        this.db = db;
        this.tx = tx;
        this.events = events;
        this.directory = directory;
        this.policy = policy;
    }

    void scan(String tenant, Instant now) {
        record Enabled(boolean brief, boolean progress, boolean risk) {}
        var enabled = db.sql("""
                select max(case when brief then 1 else 0 end),max(case when progress then 1 else 0 end),
                       max(case when risk then 1 else 0 end)
                from team_project_subscription where tenant_id=?
                """).param(tenant).query((r,i) -> new Enabled(r.getBoolean(1), r.getBoolean(2), r.getBoolean(3))).single();
        if (enabled.brief() && policy.enabled(tenant, "outlook")) briefs(tenant, now);
        if (enabled.progress()) summaries(tenant, now, PROGRESS);
        if (enabled.risk()) summaries(tenant, now, RISK);
    }

    private record Subscriber(String project, String user, long version, long revision) {
        Subscriber(ResultSet r) throws SQLException {
            this(r.getString("project_id"), r.getString("username"), r.getLong("version"), r.getLong("revision"));
        }
    }

    private static final String BASE = """
            from team_project_subscription s join team_tenant org on org.id=s.tenant_id
            join team_member m on m.tenant_id=s.tenant_id and m.username=s.username and m.enabled=true
            join user_account a on a.username=m.username and a.enabled=true
            """;

    // Use the task event sequence, not updated_at or the number of unread notices.
    // The tenant lock orders edits and task changes, even when their timestamps coincide.
    private static final String CHANGES = """
            s.progress=true and s.progress_since<org.revision and t.status<>'CANCELLED'
            and (s.next_progress_at is null or s.next_progress_at<=:now)
            and exists (select 1 from team_event e where e.tenant_id=t.tenant_id and e.kind='task'
              and e.aggregate_id=t.id and e.change_revision>s.progress_since
              and e.actor<>s.username and e.actor<>'@teamops'
              and e.action in ('CLAIM','PROGRESS','RESUME','SUBMIT','RETURN','ACCEPT',
                'STAGE_SUBMIT','STAGE_VERIFY','STAGE_RETURN'))
            """;

    // A blocked task starts a new cycle only on a fresh BLOCK. Deadlines also
    // advance without a write. Include newly confirmed work already past due.
    private static final String RISKS = """
            s.risk=true and t.status not in ('ACCEPTED','CANCELLED') and (
              (t.status='BLOCKED' and (s.risk_since is null or exists (
                select 1 from team_event e where e.tenant_id=t.tenant_id and e.kind='task' and e.aggregate_id=t.id
                  and e.change_revision>s.risk_since and e.action='BLOCK')))
              or (t.due_at<:now and (s.risk_checked_at is null or t.due_at>=s.risk_checked_at or exists (
                select 1 from team_event e where e.tenant_id=t.tenant_id and e.kind='task' and e.aggregate_id=t.id
                  and e.change_revision>s.risk_since and e.action in ('CONFIRM','ASSIGN','APPROVE_EXTENSION')))))
            """;

    private void summaries(String tenant, Instant now, String action) {
        record Summary(Subscriber target, long count, long accepted, Timestamp lastRisk) {}
        String sql = """
                select s.project_id,s.username,s.version,org.revision,s.risk_checked_at,count(*) as task_count,
                       sum(case when t.status='ACCEPTED' then 1 else 0 end) as accepted
                """ + BASE + """
                join team_task t on t.tenant_id=s.tenant_id and t.project_id=s.project_id
                where s.tenant_id=:tenant and (s.project_id>:project or (s.project_id=:project and s.username>:user))
                  and t.status not in ('DRAFT','PENDING_CONFIRMATION') and
                """ + (action.equals(PROGRESS) ? CHANGES : RISKS) + """
                group by s.project_id,s.username,s.version,org.revision,s.risk_checked_at
                order by s.project_id,s.username limit :batch
                """;
        String project = "", user = "";
        for (;;) {
            var rows = db.sql(sql).param("tenant",tenant).param("project",project).param("user",user)
                    .param("now",Timestamp.from(now)).param("batch",BATCH).query((r,i) ->
                            new Summary(new Subscriber(r),r.getLong("task_count"),r.getLong("accepted"),
                                    r.getTimestamp("risk_checked_at"))).list();
            for (var row : rows) {
                var target = row.target();
                String cycle = String.valueOf(target.revision());
                if (action.equals(RISK) && row.lastRisk() != null) cycle += "/" + row.lastRisk().toInstant();
                emit(tenant, now, target, action, key(target,action,cycle),
                        Map.of("count",row.count(),"accepted",row.accepted()));
            }
            if (rows.size() < BATCH) return;
            var last = rows.getLast().target();
            project = last.project();
            user = last.user();
        }
    }

    // Apply the same instance-over-series rule as EnterpriseCalendarBindings.
    // The index on organizer and starts_at bounds this query to the reminder window.
    private void briefs(String tenant, Instant now) {
        record Slot(Subscriber target, String external, String employee, Instant start) {}
        String cursor = "";
        for (;;) {
            var rows = db.sql("""
                    select s.project_id,s.username,s.version,org.revision,e.external_id,e.employee_hash,e.starts_at
                    """ + BASE + """
                    join team_outlook_event e on e.tenant_id=s.tenant_id and e.organizer=s.username and e.cancelled=false
                    left join team_calendar_binding i on i.tenant_id=e.tenant_id and i.organizer=e.organizer
                      and i.employee_hash=e.employee_hash and i.kind='INSTANCE' and i.target_id=e.external_id
                    left join team_calendar_binding b on b.tenant_id=e.tenant_id and b.organizer=e.organizer
                      and b.employee_hash=e.employee_hash and b.kind='SERIES' and b.target_id=e.series_id
                    where s.tenant_id=? and s.brief=true and e.starts_at>? and e.starts_at<=?
                      and s.project_id=coalesce(i.project_id,b.project_id)
                      and e.external_id>? order by e.external_id limit ?
                    """).params(tenant,Timestamp.from(now),Timestamp.from(now.plusSeconds(1800)),cursor,BATCH)
                    .query((r,i) -> new Slot(new Subscriber(r),r.getString("external_id"),
                            r.getString("employee_hash"),r.getTimestamp("starts_at").toInstant())).list();
            var pending = new LinkedHashMap<String,Slot>();
            for (var row : rows) {
                if (!row.employee().equals(employeeHash(tenant,row.target().user()))) continue;
                // Renames do not re-arm a reminder. A reschedule creates a new window.
                pending.put(key(row.target(),BRIEF,row.external() + "/" + row.start()),row);
            }
            // Do not acquire the tenant lock again on every tick of the same half-hour window.
            if (!pending.isEmpty()) {
                db.sql("select request_id from team_event where tenant_id=:tenant and actor='@teamops' and request_id in (:keys)")
                        .param("tenant",tenant).param("keys",pending.keySet()).query(String.class).list().forEach(pending::remove);
                pending.forEach((key,row) -> emit(tenant,now,row.target(),BRIEF,key,
                        Map.of("grant",digest(key + row.employee()))));
            }
            if (rows.size() < BATCH) return;
            cursor = rows.getLast().external();
        }
    }

    private String employeeHash(String tenant, String user) {
        try {
            if (policy.enabled(tenant,"outlook")) return digest(policy.employeeId(tenant,user));
        } catch (AccessDeniedException unmapped) {
            // The administrator can remove an organizer without removing the tenant.
        }
        return "";
    }

    // The receipt contains neither an employee identifier nor a reusable employee hash.
    boolean mapped(TeamDirectory.Scope scope, String key, String grant) {
        String employee = employeeHash(scope.tenant(),scope.actor());
        return !employee.isEmpty() && digest(key + employee).equals(grant);
    }

    private static String key(Subscriber target, String action, String cycle) {
        return digest(String.join("\n",action,target.user(),target.project(),cycle));
    }

    private void emit(String tenant, Instant now, Subscriber target, String action, String key, Map<String,?> details) {
        try (var system = ActorContext.bind("@teamops")) {
            tx.executeWithoutResult(status -> {
                if (events.begin(tenant,key,key) != null) return;
                // Recheck both optimistic snapshots under the same lock as edits, calendar sync and task writes.
                if (db.sql("""
                        select count(*) from team_project_subscription s join team_tenant org on org.id=s.tenant_id
                        where s.tenant_id=? and s.project_id=? and s.username=? and s.version=? and org.revision=?
                        """).params(tenant,target.project(),target.user(),target.version(),target.revision())
                        .query(Integer.class).single() != 1) {
                    status.setRollbackOnly();
                    return;
                }
                try (var recipient = ActorContext.bind(target.user())) {
                    if (!directory.scope(tenant).managedProjects().contains(target.project())) throw TeamDirectory.denied();
                }
                if (!action.equals(BRIEF)) {
                    String update = action.equals(PROGRESS) ? "progress_since=?,next_progress_at=?" : "risk_since=?,risk_checked_at=?";
                    var time = action.equals(PROGRESS) ? now.plusSeconds(3600) : now;
                    db.sql("update team_project_subscription set " + update + " where tenant_id=? and project_id=? and username=?")
                            .params(target.revision(),Timestamp.from(time),tenant,target.project(),target.user()).update();
                }
                // A personal receipt must not advance the tenant's task or directory revision.
                events.emit(tenant,key,"notice",target.project(),action,details,List.of(target.user()));
            });
        } catch (AccessDeniedException revoked) {
            // The project can remain visible to a former manager as an ordinary member.
        } catch (RuntimeException failure) {
            log.error("TeamOps subscription failed for tenant {} ({})",tenant,failure.getClass().getSimpleName());
        }
    }
}
