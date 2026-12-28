package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TaskRules.*;

/** Optional execution plan. The task owner proposes, only the task's independent reviewer verifies. */
@Service
public class TeamStages {
    private static final Set<String> ACTIVE = Set.of("IN_PROGRESS","RETURNED_FOR_REVISION","BLOCKED",
            "EXTENSION_REQUESTED","SUBMITTED");
    private final JdbcTemplate db;
    private final TaskService tasks;
    private final TeamDirectory directory;
    private final TeamEvents events;

    public TeamStages(JdbcTemplate db, TaskService tasks, TeamDirectory directory, TeamEvents events) {
        this.db = db;
        this.tasks = tasks;
        this.directory = directory;
        this.events = events;
    }

    public record Step(String title, int weight) {}
    public record Evidence(String id, String type, String label, String taskId, long version, String actor,
                           Instant createdAt, String note, String evidenceUrl, Attachment attachment,List<Attachment> attachments) {}
    public record Stage(int position, String title, int weight, String status, String evidenceId, String reason,
                        boolean canSubmit, boolean canReview, boolean canVerify) {}
    public record History(long version, long taskVersion, Integer position, String action, String actor,
                          Instant createdAt, String evidenceId, String reason, int verifiedProgress) {}
    public record Plan(long taskVersion, long version, int verifiedProgress, boolean canPlan,
                       List<Stage> stages, List<Step> draft, List<Evidence> evidence, List<History> history) {}
    public record Command(String action, long taskVersion, long version, boolean confirmed, String requestId,
                          List<Step> stages, Integer position, String evidenceId, String reason) {}
    private record Target(String id, Command command) {}
    private record Snapshot(Task task, Plan plan, Map<String,Evidence> choices) {}

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Plan read(String tenant, String id) {
        return snapshot(tenant,id).plan;
    }

    private Snapshot snapshot(String tenant, String id) {
        var detail = tasks.detail(tenant,id);
        var t = detail.task();
        var actor = directory.actor();
        boolean owner = t.owner.equals(actor) && !actor.equals(t.reviewer);
        boolean executing = ACTIVE.contains(t.status);
        boolean reviewer = executing && t.reviewer.equals(actor) && !t.owner.equals(actor)
                && !t.collaborators.contains(actor);
        var version = db.queryForList("select version from team_stage_plan where tenant_id=? and task_id=?",
                Long.class,tenant,id).stream().findFirst().orElse(0L);
        boolean canPlan = version == 0 && owner && (executing || t.status.equals("PENDING_CLAIM"));
        var choices = version == 0 ? Map.<String,Evidence>of() : evidence(tenant,detail);
        var stages = db.query("""
                select * from team_stage where tenant_id=? and task_id=? order by position_no
                """,(r,i) -> {
            String state = r.getString("status"), submitter = r.getString("submitted_by");
            String key = visibleEvidence(choices,r.getString("evidence_task_id"),r.getLong("evidence_version"));
            boolean pending = state.equals("SUBMITTED");
            // After reassignment the new owner can submit a new reference. Never endorse a former owner's claim.
            boolean submit = owner && executing && !state.equals("VERIFIED") && (!pending || !actor.equals(submitter));
            boolean review = reviewer && pending && t.owner.equals(submitter);
            boolean verify = review && !key.isEmpty() && !actor.equals(choices.get(key).actor);
            return new Stage(r.getInt("position_no"),r.getString("title"),r.getInt("weight"),state,
                    key,r.getString("reason"),submit,review,verify);
        },tenant,id);
        var history = db.query("""
                select * from team_stage_event where tenant_id=? and task_id=? order by version desc
                """,(r,i) -> new History(r.getLong("version"),r.getLong("task_version"),
                r.getObject("position_no",Integer.class),r.getString("action"),r.getString("actor"),
                TaskQuery.instant(r,"created_at"),visibleEvidence(choices,r.getString("evidence_task_id"),
                r.getLong("evidence_version")),r.getString("reason"),r.getInt("verified_progress")),tenant,id);
        int progress = stages.stream().filter(s -> s.status.equals("VERIFIED")).mapToInt(Stage::weight).sum();
        return new Snapshot(t,new Plan(t.version,version,progress,canPlan,stages,canPlan ? draft(detail) : List.of(),
                List.copyOf(choices.values()),history),choices);
    }

    private static String visibleEvidence(Map<String,Evidence> choices, String taskId, long version) {
        if (taskId == null) return "";
        String key = taskId + "/" + version;
        return choices.containsKey(key) ? key : "";
    }

    private Map<String,Evidence> evidence(String tenant, Detail detail) {
        String id = detail.task().id;
        var result = new LinkedHashMap<String,Evidence>();
        for (var activity : detail.history()) {
            if (!Set.of("PROGRESS","SUBMIT").contains(activity.action())) continue;
            var file = activity.attachment();
            String type = file != null ? "OUTPUT" : !activity.evidenceUrl().isBlank() ? "LINK" : activity.action();
            String label = switch (type) {
                case "OUTPUT" -> activity.attachments().size()>1 ? "共享成果 · "+activity.attachments().size()+" 份文件" :
                        "共享成果 · " + file.name() + " · 第 " + file.version() + " 版";
                case "LINK" -> "成果链接 · " + activity.note();
                case "PROGRESS" -> "进展 " + activity.progress() + "% · " + activity.note();
                default -> "提交记录 · " + activity.note();
            };
            String key = id + "/" + activity.version();
            result.put(key,new Evidence(key,type,clip(label,100),id,activity.version(),activity.actor(),
                    activity.createdAt(),activity.note(),activity.evidenceUrl(),file,activity.attachments()));
        }
        // Related tasks retain their own ACL. Re-resolve visibility for current and historical references.
        var children = db.query("""
                select c.id,c.version,c.title,c.owner,a.created_at from team_task c
                join team_activity a on a.tenant_id=c.tenant_id and a.task_id=c.id and a.version=c.version
                where c.tenant_id=? and c.parent_id=? and c.status='ACCEPTED' and a.action='ACCEPT'
                order by a.created_at desc,c.id
                """,(r,i) -> new Evidence(r.getString(1)+"/"+r.getLong(2),"CHILD",
                "已验收子任务 · "+r.getString(3),r.getString(1),r.getLong(2),r.getString(4),
                r.getTimestamp(5).toInstant(),"","",null,List.of()),tenant,id);
        if (!children.isEmpty()) {
            var visible = tasks.visibleIds(tenant,children.stream().map(Evidence::taskId).toList());
            for (var child : children) if (visible.contains(child.taskId)) result.put(child.id,child);
        }
        return result;
    }

    private static String clip(String value, int limit) {
        if (value.length() <= limit) return value;
        int end = Character.isHighSurrogate(value.charAt(limit-2)) ? limit-2 : limit-1;
        return value.substring(0,end) + "…";
    }

    /** Only real criteria and links already visible to this owner form the editable proposal. */
    private static List<Step> draft(Detail detail) {
        var titles = new LinkedHashSet<String>();
        detail.dependencies().stream().filter(r -> !r.status().equals("CANCELLED")).limit(2)
                .forEach(r -> titles.add(clip("核对前置任务「"+r.title()+"」",240)));
        detail.children().stream().filter(r -> !Set.of("DRAFT","PENDING_CONFIRMATION","CANCELLED").contains(r.status()))
                .limit(5).forEach(r -> titles.add(clip("完成子任务「"+r.title()+"」",240)));
        for (String line : detail.task().criteria.split("[。；;\\r\\n]+")) {
            if (!line.isBlank()) titles.add(clip(line.strip(),240));
            if (titles.size() == 10) break;
        }
        if (titles.isEmpty()) titles.add(detail.task().title);
        var steps = new ArrayList<Step>();
        for (var title : titles)
            steps.add(new Step(title,100/titles.size() + (steps.size() < 100%titles.size() ? 1 : 0)));
        return steps;
    }

    @Transactional
    public Plan act(String tenant,String id,Command command) {
        if (!command.confirmed) throw new IllegalArgumentException("请核对并确认阶段操作");
        String replay = events.begin(tenant,command.requestId,new Target(id,command));
        var snapshot = snapshot(tenant,id);
        var t = snapshot.task;
        var plan = snapshot.plan;
        if (replay != null) return plan;
        if (command.taskVersion != t.version || command.version != plan.version)
            throw new IllegalStateException("任务或阶段计划已更新，请刷新后重新核对");
        String actor = directory.actor();
        String action = clean(command.action);
        String reason = "";
        String recipient;
        Evidence ref = null;
        long next = plan.version+1;
        int progress = plan.verifiedProgress;
        if (action.equals("PLAN")) {
            if (!plan.canPlan) throw TeamDirectory.denied();
            if (command.position != null || command.evidenceId != null || command.reason != null)
                throw new IllegalArgumentException("请只提交计划中的阶段和权重");
            directory.requireMember(tenant,t.reviewer,t.unitId,t.projectId);
            create(tenant,id,command.stages);
            recipient = t.reviewer;
        } else {
            if (command.stages != null || command.position == null || command.position < 1 || command.position > plan.stages.size())
                throw new IllegalArgumentException("请指定计划内的阶段");
            var stage = plan.stages.get(command.position-1);
            String status;
            if (action.equals("SUBMIT")) {
                if (!stage.canSubmit) throw TeamDirectory.denied();
                directory.requireMember(tenant,t.reviewer,t.unitId,t.projectId);
                ref = snapshot.choices.get(clean(command.evidenceId));
                if (ref == null || command.reason != null)
                    throw new IllegalArgumentException("请从当前任务的进展、共享成果或已验收子任务中选择证据");
                status = "SUBMITTED";
                recipient = t.reviewer;
            } else {
                if (!Set.of("VERIFY","RETURN").contains(action) || command.evidenceId != null)
                    throw new IllegalArgumentException("阶段操作无效");
                if (!stage.canReview) throw TeamDirectory.denied();
                if (action.equals("VERIFY")) {
                    if (!stage.canVerify) throw TeamDirectory.denied();
                    if (command.reason != null) throw new IllegalArgumentException("核验通过无需填写退回原因");
                    progress += stage.weight;
                    status = "VERIFIED";
                } else {
                    reason = required(command.reason,2000,"退回原因");
                    status = "RETURNED";
                }
                recipient = t.owner;
            }
            // A reviewer may return an unreadable reference, but may never approve it or see the hidden pointer.
            if (ref != null) {
                db.update("""
                        update team_stage set status=?,submitted_by=?,evidence_task_id=?,evidence_version=?,reason=''
                        where tenant_id=? and task_id=? and position_no=?
                        """,status,actor,ref.taskId,ref.version,tenant,id,stage.position);
            } else {
                db.update("update team_stage set status=?,reason=? where tenant_id=? and task_id=? and position_no=?",
                        status,reason,tenant,id,stage.position);
            }
            db.update("update team_stage_plan set version=? where tenant_id=? and task_id=?",next,tenant,id);
        }
        db.update("""
                insert into team_stage_event(tenant_id,task_id,version,task_version,position_no,action,actor,created_at,
                    evidence_task_id,evidence_version,reason,verified_progress)
                select p.tenant_id,p.task_id,p.version,?,?,?, ?,?,s.evidence_task_id,s.evidence_version,?,?
                from team_stage_plan p left join team_stage s
                on s.tenant_id=p.tenant_id and s.task_id=p.task_id and s.position_no=?
                where p.tenant_id=? and p.task_id=?
                """,t.version,command.position,action,actor,Timestamp.from(Instant.now()),reason,progress,command.position,tenant,id);
        events.emit(tenant,command.requestId,"task",id,"STAGE_"+action,Map.of("taskVersion",t.version,
                "stageVersion",next,"verifiedProgress",progress),List.of(recipient));
        return read(tenant,id);
    }

    private void create(String tenant, String id, List<Step> steps) {
        if (steps == null || steps.isEmpty() || steps.size()>10) throw new IllegalArgumentException("计划需要 1 至 10 个阶段");
        var titles = new HashSet<String>();
        int sum = 0;
        for (var step : steps) {
            if (step == null || step.weight < 1 || step.weight > 100) throw new IllegalArgumentException("权重须为 1 至 100 的整数");
            if (!titles.add(required(step.title,240,"阶段名称"))) throw new IllegalArgumentException("阶段名称不能重复");
            sum += step.weight;
        }
        if (sum != 100) throw new IllegalArgumentException("各阶段权重之和须为 100");
        db.update("insert into team_stage_plan(tenant_id,task_id,version) values(?,?,1)",tenant,id);
        int i = 0;
        for (var step : steps) {
            db.update("""
                    insert into team_stage(tenant_id,task_id,position_no,title,weight,status)
                    values(?,?,?,?,?,'OPEN')
                    """,tenant,id,++i,step.title.strip(),step.weight);
        }
    }
}
