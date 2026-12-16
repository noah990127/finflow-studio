package com.finflow.studio.teamops;

import com.finflow.studio.teamops.TeamCrewTasks.Target;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TaskRules.required;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Only explicit, version-bound, numeric projections may enter a model prompt. No model-supplied arguments. */
@Service
public class TeamCrewReports {
    public record Project(String tenantId, String tenantName, String projectId, String projectName,
                          int version, String access) {}
    public record Tool(String name, String label) {}
    public record Options(List<Project> projects, List<Tool> tools) {}
    public record Grant(String tenantId, String projectId, int version, String access, String tool) {
        public Grant {
            tenantId = required(tenantId,64,"组织");
            projectId = required(projectId,64,"项目");
            if (projectId.equals("~") || version<1 || !("MANAGE".equals(access) || "MEMBER".equals(access)))
                throw new IllegalArgumentException("请重新选择项目");
            definition(tool);
        }
    }
    public record Receipt(String projectName, String label, String summary, String traceId) {}

    // These use the corresponding TeamTools policies and limits, never an arbitrary dispatcher.
    private static final List<Tool> TOOLS = List.of(
            new Tool("team.get_overview","交付与风险"),
            new Tool("team.get_weekly_report","本周任务变化"),
            new Tool("project.get_objective_risks","量化目标"));
    private static Tool definition(String key) {
        return TOOLS.stream().filter(t -> t.name().equals(key)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("请选择支持的项目统计工具"));
    }

    private final TeamDirectory directory;
    private final TaskQuery tasks;
    private final TeamGovernance governance;
    private final TeamObjectives objectives;
    private final TeamNoticePolicy policy;
    private final JdbcClient db;

    public TeamCrewReports(TeamDirectory directory, TaskQuery tasks, TeamGovernance governance,
                           TeamObjectives objectives, TeamNoticePolicy policy, JdbcClient db) {
        this.directory=directory;
        this.tasks=tasks;
        this.governance=governance;
        this.objectives=objectives;
        this.policy=policy;
        this.db=db;
    }

    private static String access(TeamDirectory.Scope scope, String project) {
        return scope.managedProjects().contains(project) ? "MANAGE" : "MEMBER";
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Options options(String tenantId, String taskId) {
        var projects = new ArrayList<Project>();
        for (var tenant : directory.tenants()) {
            if (tenantId!=null && !tenantId.equals(tenant.id())) continue;
            var scope = directory.scope(tenant.id());
            var ids = scope.visibleProjects();
            if (taskId!=null) {
                var task = tasks.get(scope,taskId);
                if (!scope.actor().equals(task.owner) || !ids.contains(task.projectId)) continue;
                ids = Set.of(task.projectId);
            }
            if (!ids.isEmpty()) projects.addAll(db.sql("""
                    select id,name,version from team_project
                    where tenant_id=:tenant and id in (:ids) and status='ACTIVE' order by name,id
                    """).param("tenant",tenant.id()).param("ids",ids).query((r,n) ->
                    new Project(tenant.id(),tenant.name(),r.getString(1),r.getString(2),
                            r.getInt(3),access(scope,r.getString(1)))).list());
        }
        return new Options(List.copyOf(projects),TOOLS);
    }

    private record Context(TeamDirectory.Scope scope, String name) {}
    private Context context(Grant grant,Target target) {
        var scope = directory.scope(grant.tenantId());
        String id = grant.projectId();
        if (!scope.inProject(id) || !access(scope,id).equals(grant.access())) throw denied();
        if (target!=null) {
            if (!target.tenantId().equals(grant.tenantId()) || !"REVIEW".equals(target.mode())) throw denied();
            var task = tasks.get(scope,target.taskId());
            if (!id.equals(task.projectId) || !scope.actor().equals(task.owner) || target.version()!=task.version)
                throw denied();
        }
        var name = db.sql("""
                select name from team_project where tenant_id=? and id=? and version=? and status='ACTIVE'
                """).params(scope.tenant(),id,grant.version()).query(String.class).optional()
                .orElseThrow(() -> new IllegalStateException("项目已变化，请重新选择授权范围"));
        return new Context(scope,name);
    }

    public void check(Grant grant, Target target) {
        context(grant,target);
        governance.requireEnabled(grant.tenantId(),grant.tool());
    }

    /** Only the fixed label, timestamp and counts leave Studio. The private receipt retains a human-readable source. */
    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Receipt read(Grant grant, Target target) {
        var context = context(grant,target);
        var tool = definition(grant.tool());
        try (var call = governance.start(grant.tenantId(),tool.name(),"crew_project_counts")) {
            String summary = switch (tool.name()) {
                case "team.get_overview" -> delivery(context.scope(),grant.projectId());
                case "team.get_weekly_report" -> week(context.scope(),grant.projectId());
                case "project.get_objective_risks" -> goals(grant);
                default -> throw denied();
            };
            call.success();
            return new Receipt(context.name(),tool.label(),summary,call.id());
        }
    }

    private String moment(Instant asOf) {
        return asOf.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).atZone(policy.zone()).toOffsetDateTime().toString();
    }

    private String delivery(TeamDirectory.Scope scope, String project) {
        var page = tasks.list(scope,"",project,"","ALL","",false,1,1);
        var c = page.counts();
        return "截至 " + moment(page.asOf()) + "，本项目可见正式任务 " + (c.get("OPEN")+c.get("ACCEPTED")) +
                " 项，已验收 " + c.get("ACCEPTED") + " 项，待验收 " + c.get("SUBMITTED") +
                " 项，阻塞 " + c.get("BLOCKED") + " 项，逾期 " + c.get("OVERDUE") + " 项。阻塞和逾期可能重叠。";
    }

    private String week(TeamDirectory.Scope scope, String project) {
        var now = Instant.now();
        var from = TaskQuery.reportStart("THIS_WEEK",now.atZone(policy.zone())).toInstant();
        var c = tasks.activity(scope,"",project,"",false,from,now);
        return moment(from) + " 到 " + moment(now) + "，本项目可见正式任务中新增 " + c.getOrDefault("CONFIRM",0L)
                + " 项，更新进展 " + c.getOrDefault("PROGRESS",0L) + " 项，提交 " + c.getOrDefault("SUBMIT",0L)
                + " 项，验收通过 " + c.getOrDefault("ACCEPT",0L) + " 项，退回 " + c.getOrDefault("RETURN",0L)
                + " 项。按事件类别分别去重。";
    }

    private String goals(Grant grant) {
        var page = objectives.list(grant.tenantId(),grant.projectId());
        var counts = new HashMap<String,Integer>();
        for (var goal : page.items()) {
            if (!"ARCHIVED".equals(goal.state())) counts.merge(goal.state(),1,Integer::sum);
        }
        return "截至 " + moment(page.asOf()) + "，本项目可见的" + (page.canManage()?"":"手工") +
                "目标中，已达标 " + counts.getOrDefault("MET",0) + " 项，按计划 " + counts.getOrDefault("ON_TRACK",0)
                + " 项，落后 " + counts.getOrDefault("BEHIND",0) + " 项，到期未达标 " + counts.getOrDefault("OVERDUE",0)
                + " 项，待填报 " + counts.getOrDefault("UNREPORTED",0) + " 项。未填报的目标无法判断是否达标。";
    }
}
