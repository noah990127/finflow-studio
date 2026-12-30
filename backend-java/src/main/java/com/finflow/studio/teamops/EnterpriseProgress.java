package com.finflow.studio.teamops;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TaskModels.*;

/** WeTask adapter traffic is authorized separately from the two session-bound task routes. */
@RestController
public class EnterpriseProgress {
    private static final String UI = "/api/teamops/{tenant}/tasks/{id}/external-progress";
    private static final String INTERNAL = "/internal/teamops/{tenant}/wetask";
    private static final String ID = "[a-zA-Z0-9_:.@/-]{1,160}";
    private static final Set<String> ACTIONS = Set.of("CLAIM","PROGRESS","BLOCK","RESUME","SUBMIT");
    private static final Set<String> LINKABLE = Set.of("PENDING_CLAIM","IN_PROGRESS","BLOCKED","RETURNED_FOR_REVISION");
    private final JdbcTemplate db;
    private final EnterprisePolicy policy;
    private final EnterpriseProjectBindings bindings;
    private final TeamDirectory directory;
    private final TaskService tasks;
    private final TeamEvents events;
    private final WeTaskQueue workspace;
    private final ObjectMapper json;

    public EnterpriseProgress(JdbcTemplate db, EnterprisePolicy policy, TeamDirectory directory,
                              TaskService tasks, TeamEvents events, ObjectMapper json, EnterpriseProjectBindings bindings,
                              WeTaskQueue workspace) {
        this.workspace = workspace;
        this.db = db;
        this.policy = policy;
        this.bindings = bindings;
        this.directory = directory;
        this.tasks = tasks;
        this.events = events;
        this.json = json;
    }

    public record State(boolean linked, boolean canLink, String externalId, String projectKey, Instant linkedAt,
                        Instant syncedAt, Long sourceVersion, String lastAction, boolean needsReconciliation,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Long taskVersion,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String source) {}
    public record Attach(String externalId, long version, String requestId, boolean confirmed,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String projectKey) {
        public Attach(String externalId, long version, String requestId, boolean confirmed) {
            this(externalId, version, requestId, confirmed, null);
        }
    }
    private record Binding(String taskId, Attach request) {}
    public record Link(String taskId, String externalId, String employeeId, String projectKey, Instant linkedAt,
                       long version, String status, Long sourceVersion, boolean needsReconciliation,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Integer progress,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Instant updatedAt,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String source) {}
    public record Page(List<Link> items, String nextAfter) {}
    public record Change(String eventId, String externalId, String employeeId, String projectKey, long sourceVersion,
                         long version, String action, String reason, Integer progress, String note, String nextStep,
                         Instant eta, String evidenceUrl, String noEvidenceReason) {}
    public record Receipt(String outcome, String taskId, long version, String status, long sourceVersion) {}

    private record Current(String taskId, String externalId, String employeeId, String projectKey, Instant linkedAt,
                           String unitId, String projectId, String owner, long version, String status,
                           Long sourceVersion, Instant syncedAt, String action, int progress, Instant updatedAt,
                           Long appliedVersion) {
        // The last inbound receipt is historical. Only a matching task revision originated in WeTask.
        String source() { return Objects.equals(appliedVersion,version) ? "WETASK" : "LOCAL"; }
    }
    private static final String LINKS = """
            select l.*,t.unit_id,t.project_id,t.owner,t.version,t.status,t.progress,t.updated_at,
                   nullif(greatest(coalesce(e.source_version,0),coalesce((
                       select max(w.remote_version) from team_wetask_work w where w.tenant_id=l.tenant_id
                         and w.target=l.task_id and w.operation='PROGRESS' and w.state='SENT'),0)),0) as source_version,
                   e.received_at,e.action,e.task_version
              from team_connector_link l join team_task t on t.tenant_id=l.tenant_id and t.id=l.task_id
              left join team_wetask_event e on e.tenant_id=l.tenant_id and e.task_id=l.task_id and e.applied=true
                and e.source_version=(select max(h.source_version) from team_wetask_event h
                     where h.tenant_id=l.tenant_id and h.task_id=l.task_id and h.applied=true)
             where l.tenant_id=?
            """;
    private static final RowMapper<Current> ROW = (rs,i) -> new Current(rs.getString("task_id"),
            rs.getString("external_id"),rs.getString("employee_id"),rs.getString("project_key"),
            TaskQuery.instant(rs,"linked_at"),rs.getString("unit_id"),rs.getString("project_id"),
            rs.getString("owner"),rs.getLong("version"),rs.getString("status"),
            rs.getObject("source_version",Long.class),TaskQuery.instant(rs,"received_at"),TaskRules.clean(rs.getString("action")),
            rs.getInt("progress"),TaskQuery.instant(rs,"updated_at"),rs.getObject("task_version",Long.class));

    private record Access(Set<String> owners, String projectKey) {}

    private Access access(String tenant, Current c) {
        return new Access(directory.eligibleMembers(tenant,c.unitId,c.projectId), bindings.projectKey(tenant,c.projectId));
    }

    private boolean matches(String tenant, Current c, Access access) {
        try {
            return !access.projectKey.isEmpty() && access.projectKey.equals(c.projectKey)
                    && access.owners.contains(c.owner) && policy.weTaskEmployee(tenant,c.owner).equals(c.employeeId);
        } catch (AccessDeniedException unmapped) {
            return false;
        }
    }

    private String linkTarget(String tenant, Task task) {
        if (!policy.enabled(tenant,"wetask") || task.projectId.isEmpty() || !LINKABLE.contains(task.status)
                || !directory.scope(tenant).manages(task.unitId,task.projectId)) return "";
        try {
            policy.weTaskEmployee(tenant,task.owner);
            directory.requireMember(tenant,task.owner,task.unitId,task.projectId);
        } catch (AccessDeniedException unmapped) {
            return "";
        }
        return db.queryForList("""
                select 1 from team_connector_job where tenant_id=? and provider='wetask' and object_id=?
                  and state in ('QUEUED','LEASED','UNCERTAIN','SENT')
                """,tenant,task.id).isEmpty() ? bindings.projectKey(tenant,task.projectId) : "";
    }

    @GetMapping(UI)
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public State state(@PathVariable String tenant, @PathVariable String id) {
        var task = tasks.detail(tenant,id).task();
        var links = db.query(LINKS + " and l.task_id=?",ROW,tenant,id);
        if (links.isEmpty()) {
            String key = linkTarget(tenant,task);
            return new State(false,!key.isEmpty(),"",key,
                    null,null,null,"",false,null,null);
        }
        var c = links.getFirst();
        boolean authorized = matches(tenant,c,access(tenant,c));
        return new State(true,false,c.externalId,c.projectKey,c.linkedAt,c.syncedAt,c.sourceVersion,c.action,
                !authorized,authorized ? c.version : null,authorized ? c.source() : null);
    }

    @PostMapping(UI)
    @Transactional
    public State attach(@PathVariable String tenant, @PathVariable String id, @RequestBody Attach request) {
        if (!request.confirmed || request.externalId == null || !request.externalId.matches(ID))
            throw new IllegalArgumentException("请核对并确认 WeTask 任务编号");
        String replay = events.begin(tenant,request.requestId,new Binding(id,request));
        var task = tasks.detail(tenant,id).task();
        directory.scope(tenant).requireManage(task.unitId,task.projectId);
        if (replay != null) return state(tenant,id);
        String key = linkTarget(tenant,task);
        // A change to the project binding does not increment the task version. Legacy requests with
        // no displayed key remain valid only for deployment-owned (fixed) destinations.
        if (task.version != request.version || key.isEmpty()
                || !(request.projectKey == null ? policy.fixedProject(tenant,task.projectId) : key.equals(request.projectKey))
                || !db.queryForList("""
                select 1 from team_connector_link where tenant_id=? and (task_id=? or external_id=?)
                """,tenant,id,request.externalId).isEmpty())
            throw new IllegalStateException("请核对任务版本、派单状态、项目绑定及已有 WeTask 关联");
        db.update("""
                insert into team_connector_link(tenant_id,task_id,external_id,employee_id,project_key,linked_at)
                values(?,?,?,?,?,?)
                """,tenant,id,request.externalId,policy.weTaskEmployee(tenant,task.owner),
                key,Timestamp.from(Instant.now()));
        // This is an existing work item. Never apply progress intended for a failed creation to it.
        workspace.discardWaiting(tenant,id);
        events.emit(tenant,request.requestId,"connector",id,"LINK_WETASK",Map.of("version",task.version),List.of());
        return state(tenant,id);
    }

    @GetMapping(INTERNAL + "/links")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page links(@PathVariable String tenant, @RequestHeader(value="Authorization",required=false) String header,
                      @RequestParam(defaultValue="") String after, @RequestParam(defaultValue="100") int size) {
        policy.authorize(tenant,"wetask",header);
        if (size < 1 || size > 200 || after.length() > 64 || after.indexOf(0) >= 0)
            throw new IllegalArgumentException("分页参数不正确");
        var rows = db.query(LINKS + " and l.task_id>? order by l.task_id limit ?",ROW,tenant,after,size+1);
        record Scope(String unit, String project) {}
        var eligible = new HashMap<Scope,Access>();
        var items = rows.stream().limit(size).map(c -> {
            var access = eligible.computeIfAbsent(new Scope(c.unitId,c.projectId), s -> access(tenant,c));
            boolean authorized = matches(tenant,c,access);
            return new Link(c.taskId,c.externalId,c.employeeId,c.projectKey,c.linkedAt,c.version,c.status,c.sourceVersion,
                    !authorized,authorized ? c.progress : null,authorized ? c.updatedAt : null,authorized ? c.source() : null);
        }).toList();
        return new Page(items,rows.size() > size ? items.getLast().taskId : "");
    }

    @PostMapping(INTERNAL + "/progress")
    @Transactional
    public Receipt progress(@PathVariable String tenant, @RequestHeader(value="Authorization",required=false) String header,
                            @RequestBody Change change) {
        policy.authorize(tenant,"wetask",header);
        if (change.eventId == null || !change.eventId.matches(ID) || change.externalId == null
                || !change.externalId.matches(ID) || change.sourceVersion <= 0 || change.version <= 0
                || change.action == null || !ACTIONS.contains(change.action))
            throw new IllegalArgumentException("请检查 WeTask 事件编号、任务编号、版本与操作");

        // Same lock and order as TeamEvents.begin. Recheck the binding before acknowledging even a replay.
        if (db.queryForList("select id from team_tenant where id=? for update",tenant).isEmpty())
            throw TeamDirectory.denied();
        var c = db.query(LINKS + " and l.external_id=?",ROW,tenant,change.externalId).stream()
                .findFirst().orElseThrow(TeamDirectory::denied);
        if (!c.employeeId.equals(change.employeeId) || !c.projectKey.equals(change.projectKey)
                || !matches(tenant,c,access(tenant,c)))
            throw TeamDirectory.denied();

        long known=c.sourceVersion==null ? 0 : c.sourceVersion;
        String hash = digest(change);
        var previous = db.queryForList("""
                select payload_hash from team_wetask_event where tenant_id=? and event_id=?
                """,String.class,tenant,change.eventId);
        if (!previous.isEmpty()) {
            if (!previous.getFirst().equals(hash)) throw new IllegalStateException("同一 WeTask 事件编号对应不同内容");
            return new Receipt("DUPLICATE",c.taskId,c.version,c.status,known);
        }

        Receipt receipt;
        if (change.sourceVersion <= known) {
            receipt = new Receipt("STALE",c.taskId,c.version,c.status,known);
        } else {
            if (policy.workspace(tenant) && WeTaskQueue.pending(db,tenant,c.taskId))
                throw new IllegalStateException("本地进展待 WeTask 核对，请先处理回执");
            if (change.version != c.version) throw new IllegalStateException("任务已更新，请先对账");
            try (var ignored = ActorContext.bind(c.owner)) {
                var command = new Command(change.action,change.version,"wetask:"+UUID.randomUUID(),true,change.reason,
                        change.progress,change.note,change.nextStep,change.eta,change.evidenceUrl,change.noEvidenceReason,
                        null,null,null,null,null);
                var task = tasks.fromWeTask(tenant,c.taskId,command).task();
                receipt = new Receipt("APPLIED",task.id,task.version,task.status,change.sourceVersion);
            }
        }
        db.update("""
                insert into team_wetask_event(tenant_id,event_id,task_id,payload_hash,source_version,task_version,
                    action,applied,received_at) values(?,?,?,?,?,?,?,?,?)
                """,tenant,change.eventId,c.taskId,hash,change.sourceVersion,receipt.version,change.action,
                receipt.outcome.equals("APPLIED"),Timestamp.from(Instant.now()));
        return receipt;
    }

    private String digest(Change change) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(change)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
