package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TaskRules.*;
import static com.finflow.studio.teamops.TaskQuery.instant;

@Service
public class TaskService {
    private final JdbcTemplate db;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final TeamMeetings meetings;
    private final TaskQuery query;
    private final TeamEvidence evidence;
    private final WeTaskQueue outbox;
    private final EnterpriseDelivery delivery;
    private final ObjectMapper json;

    public TaskService(JdbcTemplate db, TeamDirectory directory, TeamEvents events, TeamMeetings meetings,
                       TaskQuery query, ObjectMapper json, TeamEvidence evidence, WeTaskQueue outbox,
                       EnterpriseDelivery delivery) {
        this.delivery=delivery;
        this.outbox=outbox;
        this.db = db;
        this.directory = directory;
        this.events = events;
        this.meetings = meetings;
        this.query = query;
        this.evidence = evidence;
        this.json = json;
    }

    private static java.sql.Timestamp stamp(Instant time) { return time == null ? null : java.sql.Timestamp.from(time); }

    public boolean visible(String tenant, String id) {
        return !visibleIds(tenant,List.of(id)).isEmpty();
    }

    public Set<String> visibleIds(String tenant, Collection<String> ids) {
        return query.visibleIds(directory.scope(tenant),ids);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(String tenant, String unitId, String projectId, String owner, String filter,
                     String q, boolean mine, int page, int size) {
        return query.list(directory.scope(tenant),unitId,projectId,owner,filter,q,mine,page,size);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail detail(String tenant, String id) {
        return detail(directory.scope(tenant),id);
    }

    private Detail detail(TeamDirectory.Scope scope, String id) {
        var tenant = scope.tenant();
        var task = query.get(scope,id);
        var extra = evidence.additional(tenant,id);
        var activity = db.query("""
                select a.*,d.evidence_url,d.no_evidence_reason,
                    e.file_name,e.file_format,e.output_version,e.size_bytes,e.checksum from team_activity a
                left join team_delivery d on d.tenant_id=a.tenant_id and d.task_id=a.task_id and d.version=a.version
                left join team_output_evidence e on e.tenant_id=a.tenant_id and e.task_id=a.task_id and e.version=a.version
                where a.tenant_id=? and a.task_id=? and (? or a.action not in ('DRAFT','SAVE_DRAFT','REVIEW'))
                order by a.version desc
                """, (rs,n) -> new Activity(rs.getLong("version"), rs.getString("action"), rs.getString("actor"),
                instant(rs,"created_at"),rs.getString("from_status"),rs.getString("to_status"),
                rs.getString("reason"),rs.getString("note"),rs.getObject("progress", Integer.class),
                rs.getString("next_step"),instant(rs,"eta"),clean(rs.getString("evidence_url")),
                clean(rs.getString("no_evidence_reason")),rs.getString("owner"),instant(rs,"due_at"),
                instant(rs,"requested_due_at"),TeamEvidence.attachment(rs),instant(rs,"planned_start_at"),
                rs.getString("criteria"), Activity.files(TeamEvidence.attachment(rs),extra.get(rs.getLong("version")))),
                tenant,id,scope.manages(task.unitId,task.projectId));
        Map<String,Object> source = null;
        if (!task.meetingId.isEmpty()) {
            var snapshot = db.queryForObject("select source_json from team_task where tenant_id=? and id=?", String.class, tenant,id);
            source = json.readValue(snapshot, new TypeReference<>() {});
        }
        var links = query.related(scope,task);
        var parent = links.stream().filter(r -> r.id().equals(task.parentId)).findFirst().orElse(null);
        var dependencies = links.stream().filter(r -> task.dependencyIds.contains(r.id())).toList();
        var children = links.stream().filter(r -> r != parent && !dependencies.contains(r)).limit(100).toList();
        return new Detail(task,activity,source,parent,dependencies,children);
    }

    @Transactional
    public Detail create(String tenant, Input input) {
        return create(tenant,input,false);
    }

    @Transactional
    public Detail agentDraft(String tenant, Input input) {
        if (input.confirmed()) throw TeamDirectory.denied();
        return create(tenant,input,true);
    }

    private record Creation(Input input, boolean agent) {}

    private Detail create(String tenant, Input input, boolean agent) {
        return create(tenant, input, agent, null);
    }

    // Only the in-process, authorized WeLink import can supply a verified directive.
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    Detail assignDirective(String tenant, Input input, EnterpriseAutoAssign.Directive directive) {
        if (!input.confirmed() || directive == null || !directive.segment().id().equals(input.segmentId())
                || !directory.actor().equals(input.reviewer()) || !input.owner().equals(directive.owner()))
            throw TeamDirectory.denied();
        return create(tenant, input, false, directive);
    }

    private Detail create(String tenant, Input input, boolean agent, EnterpriseAutoAssign.Directive directive) {
        directory.actor();
        String replay = events.begin(tenant,input.requestId(),new Creation(input,agent));
        if (replay != null) return detail(tenant,replay);
        var scope = directory.scope(tenant);
        var t = new Task();
        t.id = UUID.randomUUID().toString();
        t.creator = scope.actor();
        t.createdAt = t.updatedAt = Instant.now();
        t.lastNote = "";
        t.status = "DRAFT";
        populate(scope,t,input);
        Map<String,Object> source = Map.of();
        if (!t.meetingId.isEmpty()) {
            source = directive == null ? meetings.source(tenant,t.meetingId,t.segmentId,t.unitId,t.projectId)
                    : directive.evidence(t.meetingId);
            if (db.queryForObject("select count(*) from team_task where tenant_id=? and meeting_id=? and segment_id=?",
                    Integer.class,tenant,t.meetingId,t.segmentId) > 0)
                throw new IllegalStateException("该会议片段已关联任务，请打开原任务");
        }
        // Provenance is fixed once, independently of the editable task fields.
        origin(tenant,t,input,agent,directive != null);
        db.update("""
                insert into team_task(id,tenant_id,unit_id,project_id,parent_id,meeting_id,segment_id,source_json,source_type,title,
                  description,creator,owner,reviewer,priority,due_at,criteria,status,progress,last_note,version,created_at,updated_at,source_id)
                values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,'',0,?,?,?)
                """,t.id,tenant,t.unitId,t.projectId,nullable(t.parentId),nullable(t.meetingId),nullable(t.segmentId),
                json.writeValueAsString(source),t.sourceType,t.title,t.description,t.creator,t.owner,t.reviewer,t.priority,stamp(t.dueAt),
                t.criteria,t.status,stamp(t.createdAt),stamp(t.updatedAt),t.sourceId);
        links(tenant,t);
        record(scope,t,"","DRAFT",null);
        if (input.confirmed()) confirm(scope,t);
        else if (t.dueAt == null || t.criteria.isEmpty()) transition(scope,t,"PENDING_CONFIRMATION","REVIEW");
        return save(scope,t,input.requestId(), input.confirmed() ? (t.owner.isEmpty() ? "CONFIRM" : "ASSIGN") : "DRAFT");
    }

    private void origin(String tenant, Task t, Input input, boolean agent, boolean directive) {
        String type = clean(input.referenceType());
        String id = clean(input.referenceId());
        if (!t.meetingId.isEmpty() || agent) {
            if (!type.isEmpty() || !id.isEmpty()) throw new IllegalArgumentException("不可覆盖会议或 Agent 来源");
            t.sourceType = directive ? "welink_auto" : agent ? "agent" : "meeting";
            t.sourceId = t.segmentId.isEmpty() ? t.id : t.segmentId;
            return;
        }
        t.sourceType = type.isEmpty() ? "manual" : type;
        if ("playbook".equals(type)) {
            String[] receipt = id.split(":",-1);
            if (receipt.length != 2 || !receipt[0].matches("[a-f0-9-]{36}") || !receipt[1].matches("[1-9][0-9]{0,9}"))
                throw new IllegalArgumentException("请从项目方法重新预填任务");
            t.sourceId = receipt[0];
            verifyPlaybook(tenant,t,receipt[1]);
            // events.begin serializes tenant writes. Retries with the original request id returned above.
            if (!db.queryForList("""
                    select 1 from team_task where tenant_id=? and source_type='playbook' and source_id=?
                    """,tenant,t.sourceId).isEmpty())
                throw new IllegalStateException("本次预填已创建任务，请打开原任务或重新预填");
            return;
        }
        if (!id.isEmpty() && !Set.of("email","integration").contains(type))
            throw new IllegalArgumentException("仅手工登记外部来源时可填写编号");
        t.sourceId = switch (t.sourceType) {
            case "manual" -> t.id;
            case "manager" -> t.creator;
            case "project" -> required(t.projectId,64,"来源项目");
            case "email","integration" -> {
                // User-entered identifiers only. Never resolve URLs, fetch mail or infer permissions.
                if (!id.matches("[\\p{L}\\p{N}._:@+/-]{1,128}") || id.contains("://"))
                    throw new IllegalArgumentException("请填写有效来源编号，勿填写链接或原文");
                yield id;
            }
            default -> throw new IllegalArgumentException("来源类型无效");
        };
    }

    private void populate(TeamDirectory.Scope scope, Task t, Input input) {
        t.unitId = clean(input.unitId());
        t.projectId = clean(input.projectId());
        scope.requireManage(t.unitId,t.projectId);
        if (!t.projectId.isEmpty() && !db.queryForList("""
                select 1 from team_wetask_binding b where b.tenant_id=? and b.project_id=? and
                (b.removed=true or exists(select 1 from team_wetask_work w where w.tenant_id=b.tenant_id
                    and w.target=b.project_id and w.operation='DELETE' and w.finished_at is null))
                """,scope.tenant(),t.projectId).isEmpty())
            throw new IllegalStateException("该 WeTask 项目正在删除或已删除，不能新增任务");
        t.title = required(input.title(),240,"任务名称");
        t.description = text(input.description(),8000,"任务说明");
        t.criteria = text(input.criteria(),2000,"验收标准");
        t.priority = clean(input.priority()).isEmpty() ? "P2" : input.priority();
        if (!t.priority.matches("P[0-3]")) throw new IllegalArgumentException("优先级应为 P0 至 P3");
        t.dueAt = input.dueAt();
        t.plannedStartAt = input.plannedStartAt();
        if (t.plannedStartAt != null && t.dueAt != null && t.plannedStartAt.isAfter(t.dueAt))
            throw new IllegalArgumentException("计划开始时间不能晚于截止时间");
        t.owner = clean(input.owner());
        t.reviewer = clean(input.reviewer()).isEmpty() ? scope.actor() : clean(input.reviewer());
        t.collaborators = ids(input.collaborators());
        verifyPeople(scope.tenant(),t);
        t.meetingId = text(input.meetingId(),64,"会议");
        t.segmentId = text(input.segmentId(),64,"会议片段");
        if (t.meetingId.isEmpty() != t.segmentId.isEmpty()) throw new IllegalArgumentException("请指定原始会议及片段");
        t.parentId = text(input.parentId(),64,"父任务");
        t.dependencyIds = ids(input.dependencyIds());
        var links = new LinkedHashSet<>(t.dependencyIds);
        if (!t.parentId.isEmpty() && !links.add(t.parentId)) throw new IllegalArgumentException("不能同时依赖父任务");
        for (var id : links) {
            if (id.equals(t.id)) throw new IllegalArgumentException("不能关联自身");
            Task other = query.get(scope,id);
            if (!other.unitId.equals(t.unitId) || !other.projectId.equals(t.projectId)) throw TeamDirectory.denied();
            if (Set.of("DRAFT","PENDING_CONFIRMATION","CANCELLED").contains(other.status)
                    || id.equals(t.parentId) && Set.of("SUBMITTED","ACCEPTED").contains(other.status))
                throw new IllegalStateException("关联任务当前不可用");
        }
        if (!t.parentId.isEmpty() && !t.dependencyIds.isEmpty())
            ensureAcyclic(scope.tenant(),t.parentId,t.dependencyIds);
    }

    // Parent completion waits for its children. A prerequisite must not itself wait on the parent.
    // Re-evaluate the graph under the tenant lock, including dependencies of existing sub-tasks.
    private void ensureAcyclic(String tenant, String parent, List<String> dependencies) {
        var pending = new ArrayDeque<>(dependencies);
        var seen = new HashSet<String>();
        while (!pending.isEmpty()) {
            var keys = new ArrayList<String>();
            while (!pending.isEmpty() && keys.size() < 100) {
                String id = pending.remove();
                if (id.equals(parent)) throw new IllegalArgumentException("前置任务与父子任务形成循环");
                if (seen.add(id)) keys.add(id);
            }
            if (keys.isEmpty()) continue;
            var marks = String.join(",",Collections.nCopies(keys.size(),"?"));
            var params = new ArrayList<String>();
            params.add(tenant);
            params.addAll(keys);
            pending.addAll(db.queryForList("select depends_on from team_dependency where tenant_id=? and task_id in (" +
                    marks + ")",String.class,params.toArray()));
            pending.addAll(db.queryForList("select id from team_task where tenant_id=? and status<>'CANCELLED' and parent_id in (" +
                    marks + ")",String.class,params.toArray()));
        }
    }

    private void verifyPeople(String tenant, Task t) {
        verifyPeople(tenant,t,true);
    }

    private void verifyPeople(String tenant, Task t, boolean requireOwner) {
        if (t.owner.equals(t.reviewer) || t.collaborators.contains(t.reviewer))
            throw new IllegalArgumentException("请指定独立的验收人");
        if (t.collaborators.contains(t.owner)) throw new IllegalArgumentException("请勿将负责人重复列为协作人");
        var eligible = directory.eligibleMembers(tenant,t.unitId,t.projectId);
        if (!eligible.contains(t.reviewer) || requireOwner && !t.owner.isEmpty() && !eligible.contains(t.owner)
                || !eligible.containsAll(t.collaborators)) throw TeamDirectory.denied();
    }

    private static String nullable(String value) { return value.isEmpty() ? null : value; }

    private void links(String tenant, Task t) {
        db.update("delete from team_collaborator where tenant_id=? and task_id=?",tenant,t.id);
        db.update("delete from team_dependency where tenant_id=? and task_id=?",tenant,t.id);
        for (String person : t.collaborators)
            db.update("insert into team_collaborator(tenant_id,task_id,username) values(?,?,?)",tenant,t.id,person);
        for (String id : t.dependencyIds)
            db.update("insert into team_dependency(tenant_id,task_id,depends_on) values(?,?,?)",tenant,t.id,id);
    }

    // The server-issued TASK event fixes the actor and immutable edition. Neither an AGENT
    // copy nor an arbitrary method id is proof of a prefill. Recheck publication on draft release.
    private void verifyPlaybook(String tenant, Task t, String expectedVersion) {
        var versions = db.queryForList("""
                select b.version from team_event e
                join team_playbook b on b.tenant_id=e.tenant_id and b.id=e.aggregate_id
                join team_project p on p.tenant_id=b.tenant_id and p.id=b.project_id and p.status='ACTIVE'
                join team_task s on s.tenant_id=b.tenant_id and s.id=b.task_id and s.version=b.task_version
                     and s.status='ACCEPTED' and s.project_id=b.project_id
                where e.tenant_id=? and e.id=? and e.actor=? and e.kind='playbook' and e.action='TASK'
                  and b.project_id=? and b.state='PUBLISHED' and b.expires_at>?
                """,Integer.class,tenant,t.sourceId,t.creator,t.projectId,stamp(Instant.now()));
        if (versions.size()!=1 || (expectedVersion!=null && !expectedVersion.equals(versions.getFirst().toString())))
            throw new IllegalStateException("预填来源或方法版本已失效，请从当前项目重新预填");
    }

    private void confirm(TeamDirectory.Scope scope, Task t) {
        if (t.dueAt == null || t.criteria.isEmpty()) throw new IllegalArgumentException("正式任务需要明确期限及验收标准");
        if (t.status.equals("DRAFT")) transition(scope,t,"PENDING_CONFIRMATION","REVIEW");
        String person = t.owner;
        t.owner = "";
        transition(scope,t,"UNASSIGNED","CONFIRM");
        if (!person.isEmpty()) {
            t.owner = person;
            transition(scope,t,"PENDING_CLAIM","ASSIGN");
        }
    }

    private void transition(TeamDirectory.Scope scope, Task t, String status, String action) {
        var old = t.status;
        t.status = status;
        record(scope,t,old,action,null);
    }

    private record Targeted(String id, Command command) {}
    // A client-supplied note or request id cannot impersonate a trusted member delegation.
    private record Delegated(String id, Command command, String mode) {}

    @Transactional
    public Detail act(String tenant, String id, Command c) {
        return act(tenant,id,c,null,false);
    }

    @Transactional
    Detail fromWeTask(String tenant,String id,Command c) {
        return act(tenant,id,c,null,true);
    }

    @Transactional
    Detail actForMember(String tenant, String id, Command c, String mode) {
        if (!Set.of("REVIEW","SUBMIT").contains(mode)
                || !Set.of("CLAIM","SUBMIT").contains(c.action())) throw TeamDirectory.denied();
        return act(tenant,id,c,mode,false);
    }

    record Bundle(String id, Command command, String mode, List<OutputSelection> additional) {}

    @Transactional
    Detail submitBundle(String tenant,String id,Command c,List<OutputSelection> additional) {
        if (!"SUBMIT".equals(c.action()) || c.output()==null || additional.isEmpty() || additional.size()>3)
            throw TeamDirectory.denied();
        var distinct=new HashSet<String>();
        distinct.add(c.output().resourceId());
        for (var next:additional) {
            if (!Objects.equals(c.output().projectId(),next.projectId()) || !distinct.add(next.resourceId())
                    || !Boolean.TRUE.equals(next.consent())) throw TeamDirectory.denied();
        }
        return act(tenant,id,c,"REVIEW",false,List.copyOf(additional));
    }

    // Neither terminal transitions (dependents / parent) nor ownership, membership or evidence
    // changes may overlap. This allowlist is deliberately narrower than TaskRules.actions().
    private static final Set<String> SINGLE_TASK = Set.of("CLAIM","PROGRESS","BLOCK","RESUME","SUBMIT",
            "REJECT","EXTEND","REQUEST_TRANSFER","WITHDRAW_TRANSFER","GUIDANCE","REMIND");

    static boolean independentAction(Command command) {
        return command.output()==null && command.action()!=null && SINGLE_TASK.contains(command.action());
    }

    private Detail act(String tenant, String id, Command c, String mode, boolean inbound) {
        return act(tenant,id,c,mode,inbound,List.of());
    }

    private Detail act(String tenant, String id, Command c, String mode, boolean inbound,List<OutputSelection> additional) {
        // Check the account first. Resolve immutable bytes before acquiring any locks. The full
        // scope is loaded after the lock, including on replay, never cached across transactions.
        if (c.output()==null) directory.actor();
        var snapshot = c.output()==null ? null : evidence.prepare(directory.scope(tenant),id,c,mode!=null);
        var extra=new ArrayList<TeamEvidence.Snapshot>();
        if (snapshot!=null && !additional.isEmpty()) {
            var owner=directory.scope(tenant);
            for (var file:additional) extra.add(evidence.snapshot(owner,file,mode!=null));
        }
        Object operation = !additional.isEmpty()?new Bundle(id,c,mode,additional):
                mode==null ? new Targeted(id,c) : new Delegated(id,c,mode);
        boolean independent = mode==null && independentAction(c)
                && TransactionAspectSupport.currentTransactionStatus().isNewTransaction();
        String replay = independent ? events.beginTask(tenant,c.requestId(),operation,id)
                : events.begin(tenant,c.requestId(),operation);
        if (replay != null) return detail(tenant,replay);
        var scope = directory.scope(tenant);
        var t = query.get(scope,id);
        if (t.version != c.version()) throw new IllegalStateException("任务已更新，请核对最新进展后重试");
        if (mode != null) {
            // Membership changes need not bump task.version. Re-check inside the tenant lock.
            var eligible = directory.eligibleMembers(tenant,t.unitId,t.projectId);
            if (!scope.actor().equals(t.owner) || t.transferPending || !eligible.contains(t.owner)
                    || !eligible.contains(t.reviewer)) throw TeamDirectory.denied();
        }
        String previous = t.status;
        int priorProgress = t.progress;
        TaskRules.apply(t,c);
        if ("PROGRESS".equals(c.action()) && t.progress < priorProgress && !scope.actor().equals(t.owner))
            throw new com.finflow.studio.auth.AccessDeniedException("只有负责人可下调任务进度，请在进展说明中反馈差异");
        if (ownerMessage(c.action())) {
            if (!directory.eligible(tenant,t.owner,t.unitId,t.projectId))
                throw new IllegalStateException("负责人已不在任务范围内，请先改派");
            preventDuplicateMessage(tenant,t,c);
        }
        if (t.delegatedReview && Set.of("ACCEPT","RETURN").contains(c.action())) {
            directory.requireMember(tenant,t.reviewer,t.unitId,t.projectId);
        }
        if (!ownerMessage(c.action())) t.updatedAt = Instant.now();
        if (Set.of("CONFIRM","SAVE_DRAFT").contains(c.action())) {
            if (c.draft() != null) {
                if (!clean(c.draft().meetingId()).equals(t.meetingId) || !clean(c.draft().segmentId()).equals(t.segmentId)
                        || !clean(c.draft().unitId()).equals(t.unitId) || !clean(c.draft().projectId()).equals(t.projectId)
                        || !clean(c.draft().parentId()).equals(t.parentId)
                        || !clean(c.draft().referenceType()).isEmpty() || !clean(c.draft().referenceId()).isEmpty())
                    throw new IllegalArgumentException("不可更改草稿范围及来源");
                populate(scope,t,c.draft());
                links(tenant,t);
            } else verifyPeople(tenant,t);
            if (!t.meetingId.isEmpty()) meetings.source(tenant,t.meetingId,t.segmentId,t.unitId,t.projectId);
            if ("SAVE_DRAFT".equals(c.action())) {
                if (t.dueAt == null || t.criteria.isEmpty()) t.status = "PENDING_CONFIRMATION";
                record(scope,t,previous,c.action(),null);
            } else {
                if ("playbook".equals(t.sourceType)) verifyPlaybook(tenant,t,null);
                confirm(scope,t);
            }
        } else {
            if (c.action().equals("HANDOVER")) {
                // A reassignment must not let a contributor become the reviewer of their own work.
                if (db.queryForObject("""
                        select count(*) from team_activity where tenant_id=? and task_id=? and actor=?
                        and action in ('CLAIM','PROGRESS','SUBMIT')
                        """,Integer.class,tenant,id,t.reviewer)>0)
                    throw new IllegalArgumentException("请指定未参与本任务执行的独立验收人");
                // Permit recovery if both owner and reviewer left the organization.
                verifyPeople(tenant,t,false);
                links(tenant,t);
            }
            if (Set.of("ASSIGN","APPROVE_TRANSFER").contains(c.action())) {
                t.collaborators.remove(t.owner);
                verifyPeople(tenant,t);
                links(tenant,t);
            }
            if (Set.of("SUBMIT","ACCEPT").contains(c.action())) {
                if (t.risks.contains("DEPENDENCY")) throw new IllegalStateException("请先验收前置任务");
                if (db.queryForObject("""
                        select count(*) from team_task where tenant_id=? and parent_id=? and status not in ('ACCEPTED','CANCELLED')
                        """, Integer.class,tenant,id) > 0) throw new IllegalStateException("还有子任务尚未验收或取消");
            }
            if (c.action().equals("CANCEL") && db.queryForObject("""
                    select count(*) from team_task where tenant_id=? and parent_id=? and status not in ('ACCEPTED','CANCELLED')
                    """, Integer.class, tenant,id) > 0) throw new IllegalStateException("请先处理尚未结束的子任务");
            if (c.action().equals("CANCEL") && db.queryForObject("""
                    select count(*) from team_dependency d join team_task t on t.tenant_id=d.tenant_id and t.id=d.task_id
                    where d.tenant_id=? and d.depends_on=? and t.status not in ('CANCELLED','ACCEPTED')
                    """, Integer.class, tenant,id) > 0) throw new IllegalStateException("该任务仍有下游依赖");
            record(scope,t,previous,c.action(),c);
            if (c.output() != null) evidence.attach(scope,t,snapshot);
            for (int i=0;i<extra.size();i++) evidence.attach(scope,t,extra.get(i),i+1);
        }
        var saved=save(scope,t,c.requestId(),c.action(),mode);
        if (!inbound && mode==null && "CLAIM".equals(c.action()) && !t.projectId.isEmpty()
                && scope.actor().equals(t.owner)) {
            // Reserve only new personal claims. The grant is revalidated before routing and execution.
            db.update("""
                    insert into team_draft_job(id,tenant_id,actor,project_id,task_id,task_version,
                        revision,state,reason,created_at,due_at)
                    select ?,tenant_id,actor,project_id,?,?,revision,'QUEUED','等待匹配',current_timestamp,current_timestamp
                    from team_draft_policy where tenant_id=? and actor=? and project_id=? and enabled=true
                      and not exists (select 1 from team_draft_job where tenant_id=? and actor=? and task_id=?)
                    """,UUID.randomUUID().toString(),t.id,t.version,tenant,t.owner,t.projectId,tenant,t.owner,t.id);
        }
        if (!inbound) {
            if (c.output()!=null && c.output().weTaskDestination()!=null) {
                if (!"SUBMIT".equals(c.action())) throw TeamDirectory.denied();
                outbox.files(scope,t,c.output().weTaskDestination(),1+extra.size());
            } else outbox.progress(scope,t,c.action());
        }
        return saved;
    }

    // Called with the task locked, after normal request replay. Multiple managers can
    // have different request ids for the same reminder. An owner response, handoff or
    // different message must still go through. Never mark a suppressed message as sent.
    private void preventDuplicateMessage(String tenant, Task task, Command c) {
        var recent = db.queryForList("""
                select m.note from team_activity m
                where m.tenant_id=? and m.task_id=? and m.action=? and m.owner=? and m.created_at>?
                  and not exists (select 1 from team_activity a
                    where a.tenant_id=m.tenant_id and a.task_id=m.task_id and a.version>m.version
                      and (a.actor=m.owner or a.action in ('ASSIGN','APPROVE_TRANSFER')))
                """,String.class,tenant,task.id,c.action(),task.owner,stamp(Instant.now().minusSeconds(600)));
        String text = compactMessage(c.note());
        if (recent.stream().anyMatch(s -> compactMessage(s).equals(text))) {
            String label = "REMIND".equals(c.action()) ? "催办" : "协调意见";
            throw new IllegalStateException("10 分钟内已有相同"+label+"，负责人还未更新。本次未重复通知，可在活动记录查看。");
        }
    }

    private static String compactMessage(String value) {
        return clean(value).replaceAll("(?U)\\s+", " ").replaceAll("(?<=\\p{IsHan}) (?=\\p{IsHan})","");
    }

    private void record(TeamDirectory.Scope scope, Task t, String previous, String action, Command c) {
        t.version++;
        db.update("""
                insert into team_activity(tenant_id,task_id,version,actor,action,created_at,from_status,to_status,reason,
                note,progress,next_step,eta,owner,due_at,requested_due_at,planned_start_at,criteria)
                values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, scope.tenant(),t.id,t.version,scope.actor(),action,stamp(Instant.now()),previous,t.status,
                c == null ? "" : clean(c.reason()),c == null ? "" : clean(c.note()),
                action.equals("PROGRESS") ? t.progress : null,c == null ? "" : clean(c.nextStep()),
                c == null ? null : stamp(c.eta()),t.owner,stamp(t.dueAt),stamp(t.requestedDueAt),stamp(t.plannedStartAt),
                Set.of("DRAFT","SAVE_DRAFT","CONFIRM").contains(action) ? t.criteria : null);
        if (c != null && (action.equals("SUBMIT") || c.output() != null || !clean(c.evidenceUrl()).isEmpty())) {
            db.update("""
                    insert into team_delivery(tenant_id,task_id,version,evidence_url,no_evidence_reason) values(?,?,?,?,?)
                    """,scope.tenant(),t.id,t.version,clean(c.evidenceUrl()),clean(c.noEvidenceReason()));
        }
    }

    private Detail save(TeamDirectory.Scope scope, Task t, String request, String action) {
        return save(scope,t,request,action,null);
    }

    private Detail save(TeamDirectory.Scope scope, Task t, String request, String action, String mode) {
        db.update("""
                update team_task set title=?,description=?,owner=?,reviewer=?,priority=?,criteria=?,planned_start_at=?,due_at=?,
                    requested_due_at=?,progress=?,status=?,last_note=?,version=?,updated_at=?,transfer_pending=? where tenant_id=? and id=?
                """, t.title,t.description,t.owner,t.reviewer,t.priority,t.criteria,stamp(t.plannedStartAt),stamp(t.dueAt),stamp(t.requestedDueAt),t.progress,
                t.status,t.lastNote,t.version,stamp(t.updatedAt),t.transferPending,scope.tenant(),t.id);
        var recipients = new HashSet<String>();
        boolean closedDraft = action.equals("CANCEL") && db.queryForObject("""
                select count(*) from team_activity where tenant_id=? and task_id=? and action='CONFIRM'
                """,Integer.class,scope.tenant(),t.id) == 0;
        if (!Set.of("DRAFT","SAVE_DRAFT").contains(action) && !closedDraft) {
            recipients.add(t.owner);
            if (!ownerMessage(action)) {
                recipients.add(t.reviewer);
                recipients.add(t.creator);
                recipients.addAll(t.collaborators);
            }
            if (Set.of("BLOCK","EXTEND","REJECT","REQUEST_TRANSFER").contains(action))
                recipients.addAll(directory.recipients(scope.tenant(),t.unitId,t.projectId));
        }
        var details = new LinkedHashMap<String,Object>(Map.of("version",t.version,"status",t.status,"reviewer",t.reviewer,
                "owner",t.owner,"collaborators",t.collaborators,
                "onBehalfOf",t.delegatedReview && Set.of("ACCEPT","RETURN").contains(action) ? t.reviewer : ""));
        if (mode != null) details.put("aiMemberDelegation", mode);
        // The tenant guard protects this command's scope. Still recheck the account and task
        // visibility, and materialize the response before taking the short revision write lock.
        if (!scope.actor().equals(directory.actor())) throw TeamDirectory.denied();
        var response = detail(scope,t.id);
        // Use the persisted due date (including database precision) for the outbound digest.
        if (Set.of("CONFIRM","ASSIGN","APPROVE_TRANSFER","APPROVE_EXTENSION","CANCEL","REJECT").contains(action))
            delivery.taskChanged(scope,response.task(),action);
        events.emit(scope.tenant(),request,"task",t.id,action,details,recipients);
        if ("ACCEPT".equals(action)) events.dependenciesReady(scope.tenant(), t.id,
                () -> directory.eligibleMembers(scope.tenant(),t.unitId,t.projectId));
        return response;
    }
}
