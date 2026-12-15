package com.finflow.studio.teamops;

import com.finflow.studio.teamops.TaskModels.Command;
import com.finflow.studio.teamops.TaskModels.OutputSelection;
import com.finflow.studio.teamops.TaskModels.Task;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

import static com.finflow.studio.teamops.TaskRules.required;

/**
 * Narrow delegation by a task owner. The caller binds the authenticated account and holds the reviewed
 * delegation in a private run. No model response is deserialized into a target, a task command or a grant.
 */
@Service
public class TeamCrewTasks {
    public record Target(String tenantId, String taskId, long version, String mode) {
        public Target {
            tenantId = required(tenantId, 64, "组织");
            taskId = required(taskId, 64, "任务");
            if (version < 1 || !("REVIEW".equals(mode) || "SUBMIT".equals(mode)))
                throw new IllegalArgumentException("请核对任务版本与交付方式");
        }

        private Target at(long latest) { return new Target(tenantId, taskId, latest, mode); }
    }

    private final TaskService tasks;
    private final TaskQuery query;
    private final TeamDirectory directory;
    private final TeamGovernance governance;
    private final JdbcTemplate db;

    public TeamCrewTasks(TaskService tasks, TaskQuery query, TeamDirectory directory, TeamGovernance governance,
                         JdbcTemplate db) {
        this.tasks = tasks;
        this.query = query;
        this.directory = directory;
        this.governance = governance;
        this.db = db;
    }

    private static IllegalStateException stale() {
        return new IllegalStateException("任务已更新，请核对最新状态后再委派");
    }

    public boolean owned(String tenantId, String taskId) {
        try {
            var scope = directory.scope(tenantId);
            return scope.actor().equals(query.get(scope, taskId).owner);
        } catch (com.finflow.studio.auth.AccessDeniedException unavailable) {
            return false;
        }
    }

    private Task owned(Target target) {
        if (target == null) throw new IllegalArgumentException("请先选择要委派的任务");
        var scope = directory.scope(target.tenantId());
        var task = query.get(scope, target.taskId());
        if (!scope.actor().equals(task.owner)) throw TeamDirectory.denied();
        var eligible = directory.eligibleMembers(scope.tenant(), task.unitId, task.projectId);
        if (!eligible.contains(task.owner) || !eligible.contains(task.reviewer)) throw TeamDirectory.denied();
        return task;
    }

    private static void executionAllowed(Task task, boolean claiming) {
        if (task.transferPending) throw new IllegalStateException("任务正在转派，请等待转派结果");
        if (claiming && task.actions.contains("CLAIM")) return;
        if (!task.actions.contains("PROGRESS") || !task.actions.contains("SUBMIT"))
            throw new IllegalStateException("仅可委派本人待认领、进行中或已退回的任务");
    }

    private Task current(Target target) {
        var task = owned(target);
        if (task.version != target.version()) throw stale();
        executionAllowed(task, true);
        return task;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public void check(Target target) {
        current(target);
    }

    /** Never pass meeting sources, identity mappings, comment history, links or older submissions. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String context(Target target) {
        var task = current(target);
        String text = "任务名称　" + task.title + "\n说明　" + task.description +
                "\n截止时间　" + task.dueAt + "\n验收标准　" + task.criteria;
        if ("RETURNED_FOR_REVISION".equals(task.status)) {
            var feedback = db.queryForList("""
                    select reason from team_activity where tenant_id=? and task_id=? and action='RETURN'
                    order by version desc limit 1
                    """, String.class, target.tenantId(), target.taskId());
            if (!feedback.isEmpty()) text += "\n最近一次退回意见　" + feedback.getFirst();
        }
        var segment = new TeamMeetingTranscript.Segment("", "", "", text);
        return TeamIntake.minimize(List.of(segment), governance.maskingNames(target.tenantId())).get("1");
    }

    /** Reserve one call for each role. TeamGovernance uses an independent transaction, not an inference lock. */
    public Permit authorize(Target target, Map<String, Object> snapshot) {
        current(target);
        if (snapshot == null || !"direct-api-v2".equals(snapshot.get("executor"))
                || !(snapshot.get("tools") instanceof List<?> tools) || !tools.isEmpty())
            throw new IllegalStateException("AI 成员推理配置无效");
        var run = governance.start(target.tenantId(), TeamGovernance.PROGRESS, "owner_delegation");
        try {
            run.model(snapshot);
            current(target);
            return new Permit(run);
        } catch (RuntimeException e) {
            run.close();
            throw e;
        }
    }

    public static final class Permit implements AutoCloseable {
        private final TeamGovernance.Run run;
        private Permit(TeamGovernance.Run run) { this.run = run; }
        public void receipt(Map<String, Object> response) { run.receipt(response); }
        public void success() { run.success(); }
        @Override public void close() { run.close(); }
    }

    private static String label(String names) {
        String value = required(names, 200, "AI 成员名称");
        if (value.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("AI 成员名称无效");
        return "AI 成员「" + value + "」受负责人委托，";
    }

    private static String request(String runId, String step) {
        if (runId == null || !runId.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("请提供有效的协作编号");
        return "crew:" + runId + ":" + step;
    }

    /**
     * Only the immediately preceding, identical delegation can be retried. The task service checks the
     * full command hash under the tenant lock. Never adopt a version written later by a human.
     */
    private boolean replay(Target target, Task task, String request) {
        if (task.version == target.version()) return false;
        if (task.version == target.version() + 1 && Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from team_event where tenant_id=? and actor=? and request_id=?
                              and kind='task' and aggregate_id=?)
                """, Boolean.class, target.tenantId(), task.owner, request, target.taskId()))) return true;
        throw stale();
    }

    private Target write(Target target, String request, String action, Integer percent, String note,
                         String next, OutputSelection output) {
        var cmd = new Command(action, target.version(), request, true, "", percent, note, next, null,
                "", "", null, "", null, null, null, output);
        var result = tasks.actForMember(target.tenantId(), target.taskId(), cmd, target.mode()).task();
        if (result.version != target.version() + 1) throw stale();
        return target.at(result.version);
    }

    @Transactional
    public Target claim(Target target, String runId, String names) {
        var task = owned(target);
        var request = request(runId, "claim");
        if (!replay(target, task, request)) {
            executionAllowed(task, true);
            if (!task.actions.contains("CLAIM")) return target;
        }
        return write(target, request, "CLAIM", null, label(names) + "已代为认领任务。", "按验收标准准备成果", null);
    }

    @Transactional
    public Target progress(Target target, String runId, String names, int completed, int total) {
        if (total < 1 || total > 1000 || completed < 0 || completed > total)
            throw new IllegalArgumentException("执行步骤数无效");
        var task = owned(target);
        var request = request(runId, "progress-" + completed);
        if (!replay(target, task, request)) executionAllowed(task, false);
        // Reserve a step for delivery. An existing manual estimate, including 100%, never moves backwards.
        int percent = Math.max(task.progress, 100 * completed / (total + 1));
        String note = label(names) + "已完成 " + completed + " / " + total + " 个执行步骤。";
        String next = completed < total ? "继续执行剩余步骤" :
                ("SUBMIT".equals(target.mode()) ? "整理成果并提交验收" : "整理成果，交由负责人核对");
        return write(target, request, "PROGRESS", percent, note, next, null);
    }

    @Transactional
    public Target submit(Target target, String runId, String names,
                         String projectId, String resourceId, int version, String checksum) {
        var task = owned(target);
        var request = request(runId, "submit");
        if (!replay(target, task, request)) executionAllowed(task, false);
        var selected = new OutputSelection(projectId, resourceId, version, checksum, true);
        String note = label(names) + ("REVIEW".equals(target.mode()) ? "经负责人确认后" : "按预先授权")
                + "提交本次成果，请按验收标准核对。";
        return write(target, request, "SUBMIT", null, note, "", selected);
    }
}
