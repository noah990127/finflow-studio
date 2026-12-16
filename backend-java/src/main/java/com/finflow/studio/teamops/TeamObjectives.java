package com.finflow.studio.teamops;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.finflow.studio.teamops.TaskRules.clean;
import static com.finflow.studio.teamops.TaskRules.required;
import static com.finflow.studio.teamops.TeamDirectory.Scope;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Project outcomes and their source evidence are independent of task execution percentages. */
@RestController
@RequestMapping("/api/teamops/{tenant}")
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class TeamObjectives {
    private static final String ROOT = "/projects/{projectId}/objectives";
    private static final String AUTO = "ACCEPTED_TASKS";
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal LIMIT = BigDecimal.valueOf(1_000_000_000);
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final JdbcClient db;

    public TeamObjectives(TeamDirectory directory, TeamEvents events, JdbcClient db) {
        this.directory = directory;
        this.events = events;
        this.db = db;
    }

    public record Create(String name, String source, String unit, BigDecimal baseline, BigDecimal target,
                         Instant dueAt, String reporter, String requestId, boolean confirmed) {}
    public record Edit(String name, BigDecimal target, Instant dueAt, String reporter, int version,
                       String requestId, boolean confirmed) {}
    public record Report(BigDecimal actual, String evidence, Instant observedAt, int version,
                         String requestId, boolean confirmed) {}
    public record Archive(Boolean archived, int version, String requestId, boolean confirmed) {}
    private record Mutation(String project, String id, String action, Object body) {}

    public record Objective(String id, String projectId, String name, String unit, String source,
                            BigDecimal baseline, BigDecimal target, BigDecimal actual, BigDecimal progress,
                            BigDecimal expected, BigDecimal deviation, BigDecimal gap, Instant dueAt, String state,
                            String reporter, String evidence, Instant observedAt, Instant createdAt, int version,
                            boolean hasReport, boolean canReport) {}
    public record ProjectObjectives(List<Objective> items, boolean canManage, Instant asOf, Long acceptedCount) {}
    public record Risk(String id, String projectId, String projectName, String name, String unit, String source,
                       BigDecimal baseline, BigDecimal target, BigDecimal actual, BigDecimal progress,
                       BigDecimal expected, BigDecimal deviation, BigDecimal gap, Instant dueAt, String state) {}
    public record Unreported(String id, String projectId, String projectName, String name, Instant dueAt,
                             String reporter, boolean canReport) {}
    public record Summary(Instant asOf, int activeCount, int metCount, int behindCount, int overdueCount,
                          int projectCount, int riskProjectCount, List<Risk> items,
                          int unreportedCount, List<Unreported> unreported) {}
    public record Revision(String action, String actor, Instant createdAt, Instant observedAt, String name,
                           BigDecimal baseline, BigDecimal target, BigDecimal actual, String unit,
                           String evidence, Instant dueAt, String reporter, int version, String taskId, boolean hasReport) {}
    public record Deadline(BigDecimal actual, BigDecimal target, BigDecimal gap, Instant dueAt) {}
    public record History(List<Revision> items, long total, Deadline deadline) {}

    private static final String HEAD = """
            select o.id,o.project_id,o.source,o.unit,o.baseline,o.created_at,p.name as project_name,r.*
            from team_objective o
            join team_project p on p.tenant_id=o.tenant_id and p.id=o.project_id
            join team_objective_revision r on r.tenant_id=o.tenant_id and r.objective_id=o.id and r.version=o.version
            where o.tenant_id=:tenant
            """;

    private record Accepted(long count, Instant latest) {
        static final Accepted NONE = new Accepted(0, null);
    }

    // Request-local snapshot. Never bind an incoming JSON body to this type.
    private static class Goal {
        String id, project, projectName, source, unit, name, reporter, evidence;
        BigDecimal baseline, target, actual;
        Instant created, observed, due;
        boolean archived, hasReport;
        int version;

        Goal() {}

        Goal(ResultSet r, int index) throws SQLException {
            id = r.getString("id");
            project = r.getString("project_id");
            projectName = r.getString("project_name");
            source = r.getString("source");
            unit = r.getString("unit");
            name = r.getString("name");
            reporter = clean(r.getString("reporter"));
            evidence = r.getString("evidence");
            baseline = r.getBigDecimal("baseline");
            target = r.getBigDecimal("target");
            actual = r.getBigDecimal("actual");
            created = r.getTimestamp("created_at").toInstant();
            observed = r.getTimestamp("observed_at").toInstant();
            due = r.getTimestamp("due_at").toInstant();
            archived = "ARCHIVE".equals(r.getString("action"));
            hasReport = r.getBoolean("has_report");
            version = r.getInt("version");
        }

        boolean automatic() { return AUTO.equals(source); }

        boolean canReport(Scope scope) {
            return !automatic() && !archived && (scope.managedProjects().contains(project) || scope.actor().equals(reporter));
        }

        void sync(Accepted accepted) {
            if (!automatic() || archived) return;
            actual = BigDecimal.valueOf(accepted.count());
            observed = accepted.latest() == null || accepted.latest().isBefore(created) ? created : accepted.latest();
            evidence = "按项目已验收任务自动统计";
        }

        BigDecimal gap(BigDecimal value) {
            return target.subtract(value).multiply(BigDecimal.valueOf(target.compareTo(baseline)));
        }

        Objective view(Scope scope, Instant now) {
            BigDecimal span = target.subtract(baseline);
            BigDecimal gap = gap(actual);
            var progress = percent(actual.subtract(baseline), span);
            var expected = !due.isAfter(now) ? HUNDRED : !created.isBefore(now) ? BigDecimal.ZERO :
                    percent(BigDecimal.valueOf(ChronoUnit.MICROS.between(created, now)),
                            BigDecimal.valueOf(ChronoUnit.MICROS.between(created, due)));
            var deviation = progress.subtract(expected);
            // Legacy numeric fields carry the baseline before the first report. They are not an observation.
            String state = archived ? "ARCHIVED" : !automatic() && !hasReport ? "UNREPORTED"
                    : gap.signum() <= 0 ? "MET" : !due.isAfter(now) ? "OVERDUE"
                    : deviation.compareTo(BigDecimal.TEN.negate()) <= 0 ? "BEHIND" : "ON_TRACK";
            return new Objective(id, project, name, unit, source, baseline, target, actual, progress, expected, deviation,
                    gap, due, state, reporter, evidence, observed, created, version, hasReport, canReport(scope));
        }
    }

    private static BigDecimal percent(BigDecimal value, BigDecimal total) {
        return value.multiply(HUNDRED).divide(total, 2, RoundingMode.HALF_UP);
    }

    private static Instant now() { return Instant.now().truncatedTo(ChronoUnit.MICROS); }

    private static BigDecimal quantity(BigDecimal value) {
        if (value == null || value.abs().compareTo(LIMIT) >= 0 || value.stripTrailingZeros().scale() > 4)
            throw new IllegalArgumentException("请输入整数部分不超过 9 位、小数部分不超过 4 位的数值");
        return value.setScale(4, RoundingMode.UNNECESSARY);
    }

    private static Instant time(Instant value) {
        if (value == null || value.isBefore(Instant.parse("0001-01-01T00:00:00Z"))
                || value.isAfter(Instant.parse("9999-12-31T23:59:59Z")))
            throw new IllegalArgumentException("请检查目标日期或数据时间");
        return value.truncatedTo(ChronoUnit.MICROS);
    }

    private Scope project(String tenant, String project) {
        var scope = directory.scope(tenant);
        if (!scope.inProject(project)) throw denied();
        return scope;
    }

    private Goal get(Scope scope, String project, String id) {
        var goal = db.sql(HEAD + " and o.project_id=:project and o.id=:id")
                .param("tenant", scope.tenant()).param("project", project).param("id", id)
                .query(Goal::new).optional().orElseThrow(TeamDirectory::denied);
        // Ordinary project membership grants access to shared manual metrics, not all task totals.
        if (goal.automatic() && !scope.managedProjects().contains(project)) throw denied();
        return goal;
    }

    private Map<String,Accepted> accepted(String tenant, Set<String> projects) {
        if (projects.isEmpty()) return Map.of();
        var counts = new HashMap<String,Accepted>();
        db.sql("""
                select project_id,count(*),max(updated_at) from team_task
                where tenant_id=:tenant and project_id in (:projects) and status='ACCEPTED' group by project_id
                """).param("tenant", tenant).param("projects", projects).query((r,n) ->
                counts.put(r.getString(1), new Accepted(r.getLong(2), r.getTimestamp(3).toInstant()))).list();
        return counts;
    }

    private Accepted accepted(String tenant, String project) {
        return accepted(tenant, Set.of(project)).getOrDefault(project, Accepted.NONE);
    }

    @GetMapping(ROOT)
    public ProjectObjectives list(@PathVariable String tenant, @PathVariable String projectId) {
        var scope = project(tenant, projectId);
        boolean manage = scope.managedProjects().contains(projectId);
        var now = now();
        var counts = manage ? accepted(tenant, projectId) : Accepted.NONE;
        var rows = db.sql(HEAD + " and o.project_id=:project" + (manage ? "" : " and o.source='MANUAL'")
                        + " order by case when r.action='ARCHIVE' then 1 else 0 end,r.due_at,o.id")
                .param("tenant", tenant).param("project", projectId).query(Goal::new).list();
        var items = rows.stream().map(g -> {
            g.sync(counts);
            return g.view(scope, now);
        }).toList();
        return new ProjectObjectives(items, manage, now, manage ? counts.count() : null);
    }

    @GetMapping("/objective-risks")
    public Summary risks(@PathVariable String tenant) {
        var scope = directory.scope(tenant);
        var now = now();
        if (scope.visibleProjects().isEmpty()) return new Summary(now,0,0,0,0,0,0,List.of(),0,List.of());
        var managed = scope.managedProjects();
        String sources = managed.isEmpty() ? " and o.source='MANUAL'" : " and (o.source='MANUAL' or o.project_id in (:managed))";
        var query = db.sql(HEAD + " and o.project_id in (:visible) and r.action<>'ARCHIVE'" + sources)
                .param("tenant", tenant).param("visible", scope.visibleProjects());
        if (!managed.isEmpty()) query.param("managed", managed);
        var goals = query.query(Goal::new).list();
        var projects = new HashSet<String>();
        var automated = new HashSet<String>();
        for (var g : goals) {
            projects.add(g.project);
            if (g.automatic()) automated.add(g.project);
        }
        var accepted = accepted(tenant, automated);
        var riskProjects = new HashSet<String>();
        var risks = new ArrayList<Risk>();
        var unreported = new ArrayList<Unreported>();
        int met = 0, overdue = 0;
        for (var g : goals) {
            g.sync(accepted.getOrDefault(g.project, Accepted.NONE));
            var result = g.view(scope, now);
            if (result.state().equals("UNREPORTED")) {
                unreported.add(new Unreported(g.id,g.project,g.projectName,g.name,g.due,g.reporter,result.canReport()));
                continue;
            }
            if (result.state().equals("MET")) { met++; continue; }
            if (result.state().equals("ON_TRACK")) continue;
            if (result.state().equals("OVERDUE")) overdue++;
            riskProjects.add(g.project);
            risks.add(new Risk(g.id,g.project,g.projectName,g.name,g.unit,g.source,g.baseline,g.target,g.actual,
                    result.progress(),result.expected(),result.deviation(),result.gap(),g.due,result.state()));
        }
        risks.sort(Comparator.comparing((Risk r) -> !r.state().equals("OVERDUE"))
                .thenComparing(Risk::deviation).thenComparing(Risk::dueAt).thenComparing(Risk::id));
        unreported.sort(Comparator.comparing(Unreported::canReport).reversed()
                .thenComparing(Unreported::dueAt).thenComparing(Unreported::id));
        return new Summary(now,goals.size(),met,risks.size()-overdue,overdue,projects.size(),riskProjects.size(),
                risks.stream().limit(100).toList(),unreported.size(),unreported.stream().limit(5).toList());
    }

    private void define(Scope scope, Goal g, String name, BigDecimal target, Instant dueAt, String reporter) {
        g.name = required(name, 100, "目标名称");
        g.target = quantity(target);
        g.due = time(dueAt);
        if (!g.due.isAfter(g.created)) throw new IllegalArgumentException("目标日期须晚于建档时间");
        if (g.target.compareTo(g.baseline) == 0) throw new IllegalArgumentException("目标值不可等于基线");
        g.reporter = clean(reporter);
        if (g.automatic()) {
            if (g.target.stripTrailingZeros().scale() > 0 || g.target.compareTo(g.baseline) <= 0 || !g.reporter.isEmpty())
                throw new IllegalArgumentException("自动指标的累计目标须为大于基线的整数，无需填报人");
        } else if (!g.reporter.isEmpty() && db.sql("""
                select 1 from team_project_member p
                join team_member m on p.tenant_id=m.tenant_id and p.username=m.username
                join user_account a on a.username=p.username
                where p.tenant_id=? and p.project_id=? and p.username=? and m.enabled=true and a.enabled=true
                """).params(scope.tenant(), g.project, g.reporter).query(Integer.class).optional().isEmpty()) throw denied();
    }

    private Objective save(Scope scope, Goal g, String request, String action, Instant now) {
        if (g.version == 0) {
            db.sql("""
                    insert into team_objective(tenant_id,project_id,id,source,unit,baseline,created_at,version)
                    values(?,?,?,?,?,?,?,1)
                    """).params(scope.tenant(),g.project,g.id,g.source,g.unit,g.baseline,Timestamp.from(g.created)).update();
        } else if (db.sql("""
                update team_objective set version=version+1 where tenant_id=? and id=? and version=?
                """).params(scope.tenant(),g.id,g.version).update() != 1)
            throw new IllegalStateException("目标已更新，请刷新后核对");
        g.version++;
        db.sql("""
                insert into team_objective_revision(tenant_id,objective_id,version,actor,action,recorded_at,
                    name,target,due_at,reporter,actual,observed_at,evidence,has_report)
                values(?,?,?,?,?,?,?,?,?,nullif(?,''),?,?,?,?)
                """).params(scope.tenant(),g.id,g.version,scope.actor(),action,Timestamp.from(now),
                g.name,g.target,Timestamp.from(g.due),g.reporter,g.actual,Timestamp.from(g.observed),g.evidence,g.hasReport).update();
        events.emit(scope.tenant(),request,"objective",g.id,action,Map.of("projectId",g.project,"version",g.version),List.of());
        return g.view(scope,now);
    }

    @PostMapping(ROOT)
    @Transactional
    public Objective create(@PathVariable String tenant, @PathVariable String projectId, @RequestBody Create input) {
        if (!input.confirmed()) throw new IllegalArgumentException("请确认新建目标");
        String prior = events.begin(tenant, input.requestId(), new Mutation(projectId,"","CREATE",input));
        var scope = project(tenant, projectId);
        if (!scope.managedProjects().contains(projectId)) throw denied();
        var now = now();
        if (prior != null) {
            var original = get(scope, projectId, prior);
            if (original.automatic()) original.sync(accepted(tenant,projectId));
            return original.view(scope, now);
        }
        var g = new Goal();
        g.id = UUID.randomUUID().toString();
        g.project = projectId;
        g.created = now;
        g.source = input.source();
        if (g.automatic()) {
            var count = accepted(tenant, projectId);
            if (input.baseline() != null && quantity(input.baseline()).compareTo(BigDecimal.valueOf(count.count())) != 0)
                throw new IllegalStateException("已验收任务数已变化，请刷新后核对基线");
            g.baseline = BigDecimal.valueOf(count.count());
            g.unit = "项";
            g.sync(count);
        } else if ("MANUAL".equals(g.source)) {
            g.baseline = g.actual = quantity(input.baseline());
            g.unit = required(input.unit(),20,"计量单位");
            g.observed = now;
            g.evidence = "建档基线";
        } else throw new IllegalArgumentException("请选择目标数据来源");
        define(scope,g,input.name(),input.target(),input.dueAt(),input.reporter());
        return save(scope,g,input.requestId(),"CREATE",now);
    }

    @PostMapping(ROOT + "/{id}")
    @Transactional
    public Objective edit(@PathVariable String tenant, @PathVariable String projectId, @PathVariable String id,
                          @RequestBody Edit input) {
        return change(tenant, projectId, id, "EDIT", input.version(), input.requestId(), input.confirmed(), input);
    }

    @PostMapping(ROOT + "/{id}/reports")
    @Transactional
    public Objective report(@PathVariable String tenant, @PathVariable String projectId, @PathVariable String id,
                            @RequestBody Report input) {
        return change(tenant, projectId, id, "REPORT", input.version(), input.requestId(), input.confirmed(), input);
    }

    @PostMapping(ROOT + "/{id}/archive")
    @Transactional
    public Objective archive(@PathVariable String tenant, @PathVariable String projectId, @PathVariable String id,
                             @RequestBody Archive input) {
        if (input.archived() == null) throw new IllegalArgumentException("请选择归档或恢复目标");
        return change(tenant, projectId, id, input.archived() ? "ARCHIVE" : "RESTORE", input.version(),
                input.requestId(), input.confirmed(), input);
    }

    private Objective change(String tenant, String projectId, String id, String action, int version,
                             String requestId, boolean confirmed, Object body) {
        if (!confirmed) throw new IllegalArgumentException("请确认本次操作");
        String prior = events.begin(tenant, requestId, new Mutation(projectId,id,action,body));
        var scope = project(tenant, projectId);
        var g = get(scope, projectId, id);
        if (body instanceof Report ? !g.canReport(scope) : !scope.managedProjects().contains(projectId)) throw denied();
        var now = now();
        if (g.automatic()) g.sync(accepted(tenant, projectId));
        if (prior != null) return g.view(scope, now);
        if (version != g.version || g.archived != "RESTORE".equals(action))
            throw new IllegalStateException("目标已更新，请刷新后核对");
        if (body instanceof Edit edit) {
            define(scope,g,edit.name(),edit.target(),edit.dueAt(),edit.reporter());
        } else if (body instanceof Report report) {
            Instant observed = time(report.observedAt());
            if (observed.isAfter(now) || (g.hasReport && observed.isBefore(g.observed)))
                throw new IllegalArgumentException("数据时间不可晚于当前时间或早于上次填报的数据时间");
            g.actual = quantity(report.actual());
            g.evidence = required(report.evidence(),1000,"数据依据");
            g.observed = observed;
            g.hasReport = true;
        } else if (body instanceof Archive archive) {
            g.archived = archive.archived();
            if (g.automatic() && !g.archived) g.sync(accepted(tenant, projectId));
        }
        return save(scope,g,requestId,action,now);
    }

    // Accepted tasks are terminal. Their final activity gives an immutable timestamp and reviewer.
    // Number all accepted tasks first, then show the changes during each active objective version.
    private static final String REVISIONS = """
            select action,actor,recorded_at,observed_at,name,target,actual,evidence,due_at,reporter,version,'' as task_id,has_report
            from team_objective_revision where tenant_id=:tenant and objective_id=:id
            """;
    private static final String ACCEPTANCES = """
            union all
            select 'ACCEPT',a.actor,a.accepted_at,a.accepted_at,r.name,r.target,a.total,
                concat('已验收 · ',a.title),r.due_at,r.reporter,r.version,a.task_id,false
            from (
                select t.id as task_id,t.title,t.updated_at as accepted_at,e.actor,
                       row_number() over(order by t.updated_at,t.id) as total
                from team_task t join team_activity e on e.tenant_id=t.tenant_id and e.task_id=t.id and e.version=t.version
                where t.tenant_id=:tenant and t.project_id=:project and t.status='ACCEPTED' and e.action='ACCEPT'
            ) a
            join team_objective_revision r on r.tenant_id=:tenant and r.objective_id=:id and r.recorded_at<=a.accepted_at
            left join team_objective_revision n on n.tenant_id=r.tenant_id and n.objective_id=r.objective_id and n.version=r.version+1
            where r.action<>'ARCHIVE' and (n.recorded_at is null or a.accepted_at<n.recorded_at)
            """;

    // Reconstruct the current definition's deadline separately from today's gap. A later
    // report may supply an earlier observation, but a missing observation is never zero.
    private Deadline deadline(String tenant, Goal g) {
        if (g.archived || g.due.isAfter(now())) return null;
        var cutoff = Timestamp.from(g.due);
        BigDecimal measured = g.automatic() ? db.sql("""
                select count(*) from team_task
                where tenant_id=? and project_id=? and status='ACCEPTED' and updated_at<=?
                """).params(tenant,g.project,cutoff).query(BigDecimal.class).single()
                : db.sql("""
                select actual from team_objective_revision
                where tenant_id=? and objective_id=? and action='REPORT' and observed_at<=?
                order by version desc limit 1
                """).params(tenant,g.id,cutoff).query(BigDecimal.class).optional().orElse(null);
        return new Deadline(measured,g.target,measured == null ? null : g.gap(measured),g.due);
    }

    @GetMapping(ROOT + "/{id}/history")
    public History history(@PathVariable String tenant, @PathVariable String projectId, @PathVariable String id,
                           @RequestParam(defaultValue = "1") int page) {
        if (page < 1 || page > 1_000_000) throw new IllegalArgumentException("页码无效");
        var g = get(project(tenant, projectId), projectId, id);
        String timeline = "(" + REVISIONS + (g.automatic() ? ACCEPTANCES : "") + ") entries";
        var params = new HashMap<String,Object>();
        params.put("tenant",tenant);
        params.put("id",id);
        if (g.automatic()) params.put("project",projectId);
        var total = db.sql("select count(*) from " + timeline).params(params).query(Long.class).single();
        var items = db.sql("select * from " + timeline +
                        " order by recorded_at desc,version desc,task_id desc limit 50 offset :offset")
                .params(params).param("offset", (page-1)*50).query((r,n) -> new Revision(r.getString("action"),
                        r.getString("actor"),r.getTimestamp("recorded_at").toInstant(),
                        r.getTimestamp("observed_at").toInstant(),r.getString("name"),g.baseline,
                        r.getBigDecimal("target"),r.getBigDecimal("actual"),g.unit,r.getString("evidence"),
                        r.getTimestamp("due_at").toInstant(),clean(r.getString("reporter")),r.getInt("version"),
                        r.getString("task_id"),r.getBoolean("has_report"))).list();
        return new History(items,total,deadline(tenant,g));
    }
}
