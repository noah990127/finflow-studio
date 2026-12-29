package com.finflow.studio.teamops;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.finflow.studio.teamops.EnterpriseDispatch.Plan;

/** Durable pull queue for confirmed previews and authorized workspace assignments. */
@Service
public class EnterpriseDelivery {
    public record Approval(String requestId, long version, String fingerprint, boolean confirmed) {}
    public record Preview(String state, boolean canSend, String reason, long version, String fingerprint,
                          List<String> recipients, String subject, String body, String projectKey, Instant updatedAt,
                          @JsonInclude(JsonInclude.Include.NON_NULL) EnterpriseDispatch.Attachment attachment) {}
    public record Receipt(String id, String lease, String outcome, String externalId,
                          @JsonInclude(JsonInclude.Include.NON_NULL) String attachmentSha256) {
        public Receipt(String id, String lease, String outcome, String externalId) {
            this(id, lease, outcome, externalId, null);
        }
    }
    public record Result(String state) {}
    public record Job(String id, String lease, Instant leaseUntil, String idempotencyKey, String objectId,
                      long version, Object payload,
                      @JsonInclude(JsonInclude.Include.NON_NULL) String actorEmployeeId) {}
    public record Uncertain(String id, String lease, String idempotencyKey, String objectId, long version) {}
    public record Page(List<Uncertain> items, String nextAfter) {}
    private record ApprovalOf(String provider, String objectId, Approval approval) {}
    private record Entry(String id, String objectId, long version, int attempt, String fingerprint, String actor,
                         String employee, String project, String state, String lease, Instant until,
                         String externalId, Instant updated, String identity, String attachmentSha256) {
        boolean automatic() { return identity != null; }
        boolean expired() { return "LEASED".equals(state) && !until.isAfter(Instant.now()); }
        String effective() { return expired() ? "UNCERTAIN" : state; }
    }
    private static final RowMapper<Entry> ENTRY = (r,n) -> new Entry(r.getString("id"),r.getString("object_id"),
            r.getLong("object_version"),r.getInt("attempt"),r.getString("fingerprint"),r.getString("actor"),
            r.getString("employee_id"),r.getString("project_key"),r.getString("state"),r.getString("lease_id"),
            TaskQuery.instant(r,"lease_until"),r.getString("external_id"),r.getTimestamp("updated_at").toInstant(),
            r.getString("workspace_identity"),r.getString("attachment_sha256"));
    private static final String SELECT = "select * from team_connector_job where tenant_id=? and provider=? ";
    private final JdbcTemplate db;
    private final EnterpriseDispatch dispatch;
    private final TeamDirectory directory;
    private final TeamEvents events;

    private final WeTaskQueue workspace;

    EnterpriseDelivery(JdbcTemplate db, EnterpriseDispatch dispatch, TeamDirectory directory, TeamEvents events, WeTaskQueue workspace) {
        this.workspace=workspace;
        this.db = db;
        this.dispatch = dispatch;
        this.directory = directory;
        this.events = events;
    }

    private Entry latest(String tenant, String provider, String object) {
        return db.query(SELECT + "and object_id=? order by attempt desc limit 1", ENTRY,tenant,provider,object)
                .stream().findFirst().orElse(null);
    }

    // For authorized task readers, without granting access to a manager's preview or bridge lease.
    record Creation(String id,String state,long version) {}
    Creation creation(String tenant,String task) {
        var job = latest(tenant,"wetask",task);
        if (job == null || !job.automatic() || "SENT".equals(job.state())) return null;
        return new Creation(job.id(),job.effective(),job.version());
    }

    // An open confirmation must expire after each attempted delivery, even if the payload is unchanged.
    // The provider's deduplication key remains independent of internal attempts.
    private static String approvalFingerprint(Plan plan, Entry last) {
        if (last == null) return plan.fingerprint();
        var input = (plan.fingerprint() + "\n" + last.id()).getBytes(StandardCharsets.US_ASCII);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Transactional(readOnly = true)
    public Preview preview(String tenant, String provider, String object) {
        directory.scope(tenant);
        var last = latest(tenant,provider,object);
        Plan plan = dispatch.prepare(tenant,provider,object,last != null && last.automatic());
        if (!plan.available() && plan.reason().isEmpty())
            return new Preview("UNAVAILABLE",false,"",0,"",List.of(),"","","",null,null);
        String state = last == null ? "READY" : last.effective();
        String project = plan.project();
        if ("wetask".equals(provider)) {
            var linked = db.queryForList("select project_key from team_connector_link where tenant_id=? and task_id=?",
                    String.class,tenant,object);
            if (!linked.isEmpty()) {
                state = "LINKED";
                project = linked.getFirst(); // Historical deliveries retain their exact destination.
            }
        } else if ("outlook".equals(provider) && "SENT".equals(state) && plan.version() > last.version()) {
            state = "READY"; // A correction is an independent, versioned approval.
        }
        boolean canSend = plan.available() && Set.of("READY","FAILED","CANCELLED").contains(state);
        if (!plan.available() && state.equals("READY")) state = "UNAVAILABLE";
        return new Preview(state,canSend,plan.reason(),plan.version(),canSend ? approvalFingerprint(plan,last) : "",
                canSend ? plan.recipients() : List.of(),canSend ? plan.subject() : "",canSend ? plan.body() : "",
                project,last == null || "READY".equals(state) ? null : last.updated(),canSend ? plan.attachment() : null);
    }

    @Transactional
    public Preview approve(String tenant, String provider, String object, Approval approval) {
        if (!approval.confirmed()) throw new IllegalArgumentException("请核对发送内容和接收范围后确认");
        directory.scope(tenant);
        var replay = events.begin(tenant,approval.requestId(),new ApprovalOf(provider,object,approval));
        if (replay != null) return preview(tenant,provider,object);
        var current = preview(tenant,provider,object);
        if ("UNAVAILABLE".equals(current.state()) && current.reason().isEmpty()) throw TeamDirectory.denied();
        if (!current.canSend() || current.version() != approval.version()
                || !current.fingerprint().equals(approval.fingerprint()))
            throw new IllegalStateException("状态、收件人或内容已变更，请刷新后重新核对");
        var last = latest(tenant,provider,object);
        var plan = dispatch.prepare(tenant,provider,object,last != null && last.automatic());
        if (!plan.available() || !current.fingerprint().equals(approvalFingerprint(plan,last)))
            throw new IllegalStateException("发送内容已更新");
        String id = enqueue(tenant,provider,object,plan,last,"APPROVE");
        events.emit(tenant,approval.requestId(),"connector",id,"APPROVE",
                Map.of("provider",provider,"objectId",object,"version",plan.version(),"recipientCount",plan.recipients().size()),List.of());
        return preview(tenant,provider,object);
    }

    // Called once inside the original task transaction, after validation and replay checks.
    // A lease, including an expired lease, may already have created an external item.
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    void taskChanged(TeamDirectory.Scope scope, TaskModels.Task task, String action) {
        String tenant = scope.tenant();
        if (!dispatch.automatic(tenant) || task.projectId.isEmpty() || task.owner.isEmpty()) return;
        var last = latest(tenant,"wetask",task.id);
        if (last != null && "SENT".equals(last.state())) return;
        if (!db.queryForList("select 1 from team_connector_link where tenant_id=? and task_id=?",tenant,task.id).isEmpty())
            return;
        boolean extension = action.equals("APPROVE_EXTENSION");
        if (extension && (last == null || !last.automatic() || !"QUEUED".equals(last.state()))) return;
        // A transfer or cancellation retires the previous assignee's buffered progress, even if
        // the original creation must still be reconciled. Never dispatch a second in-flight job.
        if (last != null && !extension) workspace.discardWaiting(tenant,task.id);
        if (last != null && Set.of("LEASED","UNCERTAIN").contains(last.state())) return;
        if (last != null && "QUEUED".equals(last.state())) cancel(tenant,last,"SUPERSEDE");
        if (!extension && !"PENDING_CLAIM".equals(task.status)) return;
        var plan = dispatch.assignment(scope,task,true);
        // Missing employee mappings on a bound project remain visible and retryable after correction.
        if (!plan.project().isEmpty()) enqueue(tenant,"wetask",task.id,plan,last,"AUTO_ASSIGN");
        else if (extension) workspace.discardWaiting(tenant,task.id);
    }

    private String enqueue(String tenant,String provider,String object,Plan plan,Entry last,String action) {
        String id = UUID.randomUUID().toString();
        String state = plan.available() ? "QUEUED" : "FAILED";
        var now = Timestamp.from(Instant.now());
        db.update("""
                insert into team_connector_job(tenant_id,id,provider,object_id,object_version,attempt,
                    fingerprint,actor,employee_id,project_key,state,created_at,updated_at,workspace_identity,attachment_sha256)
                values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,tenant,id,provider,object,plan.version(),last == null ? 1 : last.attempt()+1,plan.fingerprint(),
                directory.actor(),plan.employee(),plan.project(),state,now,now,plan.identity(),
                plan.attachment()==null ? null : plan.attachment().sha256());
        history(tenant,id,action,state);
        return id;
    }

    private void cancel(String tenant,Entry entry,String action) {
        db.update("update team_connector_job set state='CANCELLED',updated_at=? where tenant_id=? and id=?",
                Timestamp.from(Instant.now()),tenant,entry.id());
        history(tenant,entry.id(),action,"CANCELLED");
    }

    private void history(String tenant, String jobId, String action, String state) {
        db.update("insert into team_connector_history(id,tenant_id,job_id,action,outcome,created_at) values(?,?,?,?,?,?)",
                UUID.randomUUID().toString(),tenant,jobId,action,state,Timestamp.from(Instant.now()));
        if (!Set.of("APPROVE","AUTO_ASSIGN","SUPERSEDE").contains(action))
            db.update("update team_tenant set revision=revision+1 where id=?",tenant);
    }

    private void lock(String tenant) {
        if (db.queryForList("select id from team_tenant where id=? for update",tenant).isEmpty())
            throw TeamDirectory.denied();
    }

    @Transactional
    public Job claim(String tenant, String provider) {
        // Disabling workspace mode pauses automatic jobs without converting them to legacy deliveries.
        String ready = SELECT + "and state='QUEUED' "
                + (dispatch.automatic(tenant) ? "" : "and workspace_identity is null ");
        if (db.queryForList(ready + "limit 1",tenant,provider).isEmpty()) return null;
        lock(tenant);
        var batch = db.query(ready + "order by created_at,id limit 8",ENTRY,tenant,provider);
        for (var entry : batch) {
            try (var ignored = ActorContext.bind(entry.actor())) {
                var plan = dispatch.prepare(tenant,provider,entry.objectId(),entry.automatic());
                if (!plan.available() || !entry.fingerprint().equals(plan.fingerprint())
                        || !Objects.equals(entry.identity(),plan.identity())) {
                    cancel(tenant,entry,"RECHECK");
                    if (entry.automatic()) workspace.discardWaiting(tenant,entry.objectId());
                    continue;
                }
                var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
                var until = now.plusSeconds(120);
                var lease = UUID.randomUUID().toString();
                db.update("""
                        update team_connector_job set state='LEASED',lease_id=?,lease_until=?,updated_at=?
                        where tenant_id=? and id=?
                        """,lease,Timestamp.from(until),Timestamp.from(now),tenant,entry.id());
                history(tenant,entry.id(),"CLAIM","LEASED");
                return new Job(entry.id(),lease,until,entry.fingerprint(),entry.objectId(),entry.version(),
                        plan.payload(),plan.actorEmployeeId());
            }
        }
        return null;
    }

    @Transactional
    public Result complete(String tenant, String provider, Receipt receipt, boolean reconcile) {
        if (receipt.id()==null || receipt.lease()==null || receipt.outcome()==null
                || !Set.of("SENT","UNCERTAIN","FAILED").contains(receipt.outcome())
                || (reconcile && "UNCERTAIN".equals(receipt.outcome())))
            throw new IllegalArgumentException("请提供有效回执");
        boolean sent = "SENT".equals(receipt.outcome());
        String external = receipt.externalId();
        if (sent ? external == null || !external.matches("[a-zA-Z0-9_:.@/-]{1,160}") : external != null && !external.isEmpty())
            throw new IllegalArgumentException("仅成功回执必须提供有效的外部编号");
        lock(tenant);
        var entry = db.query(SELECT + "and id=?",ENTRY,tenant,provider,receipt.id())
                .stream().findFirst().orElseThrow(TeamDirectory::denied);
        if (!receipt.lease().equals(entry.lease())) throw TeamDirectory.denied();
        if (!Objects.equals(sent ? entry.attachmentSha256() : null,receipt.attachmentSha256()))
            throw new IllegalStateException("附件回执与已确认内容不符，请核实外部记录");
        if (entry.state().equals(receipt.outcome()) && (!sent || Objects.equals(entry.externalId(),external)))
            return new Result(entry.state());
        if (!(reconcile ? "UNCERTAIN" : "LEASED").equals(entry.effective()))
            throw new IllegalStateException("回执状态冲突或租约已过期，请核对外部记录");
        if (sent && "wetask".equals(provider)) {
            // Use the exact project and owner that were sent, never a later reassignment.
            if (!db.queryForList("""
                    select 1 from team_connector_link where tenant_id=? and (external_id=? or task_id=?)
                    """,tenant,external,entry.objectId()).isEmpty())
                throw new IllegalStateException("任务已关联，请核对外部编号");
            db.update("""
                    insert into team_connector_link(tenant_id,task_id,external_id,employee_id,project_key,linked_at)
                    values(?,?,?,?,?,?)
                    """,tenant,entry.objectId(),external,entry.employee(),entry.project(),Timestamp.from(Instant.now()));
        }
        db.update("""
                update team_connector_job set state=?,external_id=?,updated_at=? where tenant_id=? and id=?
                """,receipt.outcome(),sent ? external : null,Timestamp.from(Instant.now()),tenant,entry.id());
        if ("wetask".equals(provider)) {
            if (sent) workspace.dispatched(tenant,entry.objectId(),entry.project(),entry.employee(),external);
            else if ("FAILED".equals(receipt.outcome()) && !entry.automatic())
                workspace.discardWaiting(tenant,entry.objectId());
        }
        history(tenant,entry.id(),reconcile ? "RECONCILE" : "RECEIPT",receipt.outcome());
        return new Result(receipt.outcome());
    }

    @Transactional(readOnly = true)
    public Page uncertain(String tenant, String provider, String after, int size) {
        if (size < 1 || size > 200 || after.length() > 64) throw new IllegalArgumentException("分页参数无效");
        var rows = db.query(SELECT + """
                 and id>? and (state='UNCERTAIN' or (state='LEASED' and lease_until<=?))
                 order by id limit ?
                """,ENTRY,tenant,provider,after,Timestamp.from(Instant.now()),size+1);
        var items = rows.stream().limit(size).map(j ->
                new Uncertain(j.id(),j.lease(),j.fingerprint(),j.objectId(),j.version())).toList();
        return new Page(items,rows.size() > size ? items.getLast().id() : "");
    }
}
