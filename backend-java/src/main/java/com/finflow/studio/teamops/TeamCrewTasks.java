package com.finflow.studio.teamops;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.finflow.studio.assistant.CrewBrief;
import com.finflow.studio.assistant.WebObjective;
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
    public record Target(String tenantId, String taskId, long version, String mode,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String handoff) {
        public Target(String tenantId,String taskId,long version,String mode) {
            this(tenantId,taskId,version,mode,null);
        }
        public Target {
            tenantId = required(tenantId, 64, "组织");
            taskId = required(taskId, 64, "任务");
            if (handoff!=null && (!"REVIEW".equals(mode) || !handoff.matches("[a-f0-9]{64}")))
                throw new IllegalArgumentException("请核对项目依据。本次成果需本人审核");
            if (version < 1 || !("REVIEW".equals(mode) || "SUBMIT".equals(mode)))
                throw new IllegalArgumentException("请核对任务版本与交付方式");
        }

        private Target at(long latest) { return new Target(tenantId, taskId, latest, mode, handoff); }
    }

    private final TaskService tasks;
    private final TaskQuery query;
    private final TeamDirectory directory;
    private final TeamGovernance governance;
    private final JdbcTemplate db;
    private final TeamCrewHandoff briefs;

    public TeamCrewTasks(TaskService tasks, TaskQuery query, TeamDirectory directory, TeamGovernance governance,
                         JdbcTemplate db, TeamCrewHandoff briefs) {
        this.briefs=briefs;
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

    private static CrewBrief brief(Task task) {
        return CrewBrief.team(task.title,task.description,task.criteria);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CrewBrief brief(Target target) {
        return brief(current(target,true));
    }

    private Task current(Target target, boolean mayClaim) {
        var task = owned(target);
        if (task.version != target.version()) throw stale();
        executionAllowed(task, mayClaim);
        return task;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public void check(Target target) {
        var task=current(target, true);
        if (target.handoff()!=null) briefs.load(target,task,false);
    }

    /** Preview sends no data to the model. A role can consume only an explicitly pinned preview. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TeamCrewHandoff.Bundle handoff(Target target) {
        return briefs.load(target,current(target,true),target.handoff()!=null);
    }

    /** A model step is private execution state, not a report of progress toward acceptance. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public void checkExecution(Target target) {
        var task=current(target,false);
        if (target.handoff()!=null) briefs.load(target,task,false);
    }

    /** Never pass meeting sources, identity mappings, comment history, links or older submissions. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String context(Target target) {
        return context(target,java.util.function.UnaryOperator.identity());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String context(Target target,java.util.function.UnaryOperator<String> bindLinks) {
        var task = current(target, true);
        String text = bindLinks.apply("任务名称　" + task.title + "\n说明　" + task.description) +
                "\n截止时间　" + task.dueAt + "\n验收标准　" + task.criteria;
        // A resumed blocker, extension or handover may change status without
        // resolving a review. Read only the outstanding review of this version.
        var feedback = db.queryForList("""
                select case when action='RETURN' then reason else '' end
                from team_activity where tenant_id=? and task_id=? and version<=?
                  and action in ('RETURN','SUBMIT','ACCEPT')
                order by version desc limit 1
                """, String.class, target.tenantId(), target.taskId(), task.version);
        if (!feedback.isEmpty() && !feedback.getFirst().isBlank())
            text += "\n最近一次退回意见　" + feedback.getFirst();
        return minimized(target.tenantId(),text);
    }

    public String minimized(String tenant,String text) {
        var segment = new TeamMeetingTranscript.Segment("", "", "", text);
        return TeamIntake.minimize(List.of(segment), governance.maskingNames(tenant)).get("1");
    }

    /** Reserve one call for each role. TeamGovernance uses an independent transaction, not an inference lock. */
    public Permit authorize(Target target, Map<String, Object> snapshot) {
        return authorize(target,null,snapshot);
    }

    /** Personal project reports incur the same organization model limits as a delegated task. */
    public Permit authorize(Target target, TeamCrewReports.Grant report, Map<String, Object> snapshot) {
        if (target==null && report==null) return null;
        if (target!=null) current(target, true);
        String tenant = target!=null ? target.tenantId() : report.tenantId();
        if (report!=null && !tenant.equals(report.tenantId())) throw TeamDirectory.denied();
        return authorize(tenant,target,snapshot,target==null ? "crew_report" : "owner_delegation");
    }

    /** Saved system evidence can contain organizational data even in a private project. */
    public Permit authorizeSystems(String tenant,Map<String,Object> snapshot) {
        return authorize(tenant,null,snapshot,"private_systems");
    }

    /** Only the pinned, browser-only personal catalog can skip organization policy. */
    public Permit authorizeBrowserSystems(CrewDesktop.Consent consent,Map<String,Object> snapshot) {
        if (!TeamDevices.personal(consent.tenantId())) return authorizeSystems(consent.tenantId(),snapshot);
        if (!consent.tools().contains(WebObjective.MEMORY)) throw TeamDirectory.denied();
        return authorize(consent.tenantId(),null,snapshot,"browser_systems");
    }

    /** The WeTask inbox verifies the employee grant. Charge the same policy without exposing the item. */
    public Permit authorizeWeTask(String tenant, Map<String,Object> snapshot) {
        return authorize(tenant,null,snapshot,"private_wetask");
    }

    private Permit authorize(String tenant,Target target,Map<String,Object> snapshot,String category) {
        if (!com.finflow.studio.assistant.WorkspaceAgentRuntime.workspaceSnapshot(snapshot)
                && (snapshot == null || !"direct-api-v2".equals(snapshot.get("executor"))
                || !(snapshot.get("tools") instanceof List<?> tools) || !tools.isEmpty()))
            throw new IllegalStateException("AI 成员推理配置无效");
        var run = "browser_systems".equals(category)
                ? governance.startBrowser(tenant,TeamGovernance.PROGRESS,category)
                : governance.start(tenant, TeamGovernance.PROGRESS, category);
        try {
            run.model(snapshot);
            if (target!=null) current(target, true);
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

    private Target write(Target target, String request, String action, String note,
                         String next, OutputSelection output) {
        var cmd = new Command(action, target.version(), request, true, "", null, note, next, null,
                "", "", null, "", null, null, null, output);
        var result = tasks.actForMember(target.tenantId(), target.taskId(), cmd, target.mode()).task();
        if (result.version != target.version() + 1) throw stale();
        return target.at(result.version);
    }

    @Transactional
    public Target claim(Target target, String runId, String names) {
        return claim(target,runId,names,null);
    }

    @Transactional
    public Target claim(Target target, String runId, String names, String input) {
        var task = owned(target);
        var request = request(runId, "claim");
        if (!replay(target, task, request)) {
            executionAllowed(task, true);
            brief(task).require(input,"SUBMIT".equals(target.mode()));
            if (target.handoff()!=null) briefs.load(target,task,false);
            if (!task.actions.contains("CLAIM")) return target;
        }
        return write(target, request, "CLAIM", label(names) + "已代为认领任务。", "按验收标准准备成果", null);
    }

    @Transactional
    public Target submitBundle(Target target,String runId,String names,List<OutputSelection> files) {
        if (!"REVIEW".equals(target.mode()) || files.size()<2 || files.size()>4)
            throw TeamDirectory.denied();
        var task=owned(target);
        var key=request(runId,"submit");
        if (!replay(target,task,key)) {
            executionAllowed(task,false);
            if (target.handoff()!=null) briefs.load(target,task,false);
        }
        var note=label(names)+"经负责人确认后提交 "+files.size()+" 份成果，请按验收标准核对。";
        var command=new Command("SUBMIT",target.version(),key,true,"",null,note,"",null,
                "","",null,"",null,null,null,files.getFirst());
        var result=tasks.submitBundle(target.tenantId(),target.taskId(),command,files.subList(1,files.size())).task();
        if (result.version!=target.version()+1) throw stale();
        return target.at(result.version);
    }

    @Transactional
    public Target submit(Target target, String runId, String names,
                         String projectId, String resourceId, int version, String checksum) {
        return submit(target,runId,names,projectId,resourceId,version,checksum,null);
    }

    @Transactional
    public Target submit(Target target,String runId,String names,String projectId,String resourceId,int version,
                         String checksum,String destination) {
        var task = owned(target);
        var request = request(runId, "submit");
        if (!replay(target,task,request)) {
            executionAllowed(task,false);
            // Also fence pre-upgrade automatic runs that had already claimed the task.
            if ("SUBMIT".equals(target.mode())) brief(task).require(null,true);
            if (target.handoff()!=null) briefs.load(target,task,false);
        }
        var selected = new OutputSelection(projectId, resourceId, version, checksum, true,destination);
        String note = label(names) + ("REVIEW".equals(target.mode()) ? "经负责人确认后" : "按预先授权")
                + "提交本次成果，请按验收标准核对。";
        return write(target, request, "SUBMIT", note, "", selected);
    }
}
