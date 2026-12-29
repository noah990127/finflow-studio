package com.finflow.studio.teamops;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.finflow.studio.teamops.EnterpriseAgenda.*;
import static com.finflow.studio.teamops.TeamDirectory.*;

/** Local organizer preferences. Never write to the source calendar or move an existing meeting. */
@RestController
public class EnterpriseCalendarBindings {
    public record Edit(String externalId, @JsonDeserialize(using = Version.class) Long calendarVersion,
                       String kind, String projectId, @JsonDeserialize(using = Version.class) Long version,
                       String requestId, @JsonDeserialize(using = Flag.class) Boolean confirmed) { }

    // An instance exception shadows a series even if its target is no longer accessible.
    private static final String SELECT = """
            select e.external_id,e.title,e.starts_at,e.ends_at,e.time_zone,e.version,coalesce(e.series_id,'') as series,
                   coalesce(i.project_id,s.project_id,'') as project_id,
                   case when i.project_id is not null then 'INSTANCE'
                        when s.project_id is not null then 'SERIES' else '' end as binding,
                   coalesce(i.version,0) as instance_version,coalesce(s.version,0) as series_version,
                   i.project_id as instance_project, s.project_id as series_project
            from team_outlook_event e
            left join team_calendar_binding i on i.tenant_id=e.tenant_id and i.organizer=e.organizer
                and i.employee_hash=e.employee_hash and i.kind='INSTANCE' and i.target_id=e.external_id
            left join team_calendar_binding s on s.tenant_id=e.tenant_id and s.organizer=e.organizer
                and s.employee_hash=e.employee_hash and s.kind='SERIES' and s.target_id=e.series_id
            where e.tenant_id=? and e.organizer=? and e.employee_hash=? and e.cancelled=false
            """;

    private final JdbcClient jdbc;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final EnterprisePolicy policy;

    public EnterpriseCalendarBindings(JdbcClient jdbc, TeamDirectory directory, TeamEvents events, EnterprisePolicy policy) {
        this.jdbc = jdbc;
        this.directory = directory;
        this.events = events;
        this.policy = policy;
    }

    private static Upcoming row(ResultSet r, Scope scope) throws SQLException {
        String project = r.getString("project_id");
        // Keep the kind and version so the organizer can clear a stale binding without seeing its project.
        if (!scope.managedProjects().contains(project)) project = "";
        return new Upcoming(r.getString("external_id"), r.getString("title"), r.getTimestamp("starts_at").toInstant(),
                r.getTimestamp("ends_at").toInstant(), r.getString("time_zone"), r.getLong("version"),
                r.getString("series"), project, r.getString("binding"), r.getLong("instance_version"),
                r.getLong("series_version"));
    }

    List<Upcoming> inWindow(Scope scope, String employee, java.time.Instant start, java.time.Instant end,
                            String project, String unit, String topic) {
        // Never broaden a scoped question to the organizer's entire private calendar.
        String narrowed = "";
        var params = new ArrayList<Object>(List.of(scope.tenant(),scope.actor(),employee,Timestamp.from(start),Timestamp.from(end)));
        if (!project.isEmpty() || !unit.isEmpty()) {
            var ids = scope.managedProjects().stream().filter(id -> (project.isEmpty() || project.equals(id))
                    && (unit.isEmpty() || unit.equals(scope.projectUnits().get(id)))).toList();
            if (ids.isEmpty()) return List.of();
            narrowed = " and coalesce(i.project_id,s.project_id) in (" + "?,".repeat(ids.size()-1) + "?)";
            params.addAll(ids);
        }
        params.add(CrewNativeSources.containsLiteral(topic));
        return jdbc.sql(SELECT + " and e.ends_at>? and e.starts_at<?" + narrowed + " and lower(e.title) like ? escape '!'" +
                        " order by e.starts_at,e.external_id limit 51")
                .params(params.toArray()).query((r,n) -> row(r,scope)).list();
    }

    List<Upcoming> upcoming(Scope scope, String employee) {
        return jdbc.sql(SELECT + " and e.ends_at>? order by e.starts_at,e.external_id limit 50")
                .params(scope.tenant(), scope.actor(), employee, Timestamp.from(Instant.now()))
                .query((r,n) -> row(r, scope)).list();
    }

    private static final String PROJECT_PATH = "/api/teamops/{tenant}/projects/{projectId}/calendar-bindings";
    private static final int PAGE_SIZE = 20;
    public record Connection(String kind, String targetId, long version, String title, Instant nextAt) {}
    public record Candidate(Upcoming event, boolean instanceBound, boolean seriesBound) {}
    public record Page<T>(List<T> items, boolean more) {}
    public record Clear(String targetId, String kind, @JsonDeserialize(using = Version.class) Long version,
                        String requestId, @JsonDeserialize(using = Flag.class) Boolean confirmed) {}

    private Scope manager(String tenant, String projectId) {
        if (!policy.enabled(tenant, "outlook")) throw denied();
        var scope = directory.scope(tenant);
        if (!scope.managedProjects().contains(projectId)) throw denied();
        return scope;
    }

    private static long offset(int page) {
        if (page < 1) throw new IllegalArgumentException("日程页码无效");
        return (page - 1L) * PAGE_SIZE;
    }

    // Only expose the signed-in organizer's appointments. Never restrict the selection to
    // the first 50 items shown on the general agenda, or lose a hidden series exception.
    @GetMapping(PROJECT_PATH + "/options")
    @Transactional(readOnly = true)
    public Page<Candidate> options(@PathVariable String tenant, @PathVariable String projectId,
                                   @RequestParam(defaultValue = "1") int page,
                                   @RequestParam(defaultValue = "") String search) {
        var scope = manager(tenant, projectId);
        String employee = digest(policy.employeeId(tenant, scope.actor()));
        if (search.length() > 200 || search.indexOf(0) >= 0) throw new IllegalArgumentException("日程搜索内容无效");
        String pattern = "%" + search.strip().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        var rows = jdbc.sql(SELECT + """
                and e.ends_at>? and lower(e.title) like lower(?) escape '!'
                order by e.starts_at,e.external_id limit ? offset ?
                """).params(tenant, scope.actor(), employee, Timestamp.from(Instant.now()), pattern, PAGE_SIZE + 1, offset(page))
                .query((r,n) -> new Candidate(row(r, scope), r.getString("instance_project") != null,
                        r.getString("series_project") != null)).list();
        return new Page<>(rows.stream().limit(PAGE_SIZE).toList(), rows.size() > PAGE_SIZE);
    }

    // Query bindings themselves. With no upcoming appointment (or all meetings overridden),
    // a series is still live and the organizer must be able to withdraw it.
    @GetMapping(PROJECT_PATH)
    @Transactional(readOnly = true)
    public Page<Connection> connections(@PathVariable String tenant, @PathVariable String projectId,
                                        @RequestParam(defaultValue = "1") int page) {
        var scope = manager(tenant, projectId);
        String employee = digest(policy.employeeId(tenant, scope.actor()));
        var rows = jdbc.sql("""
                select kind,target_id,version,title,next_at from (
                  select b.kind,b.target_id,b.version,e.title,
                    case when e.ends_at>current_timestamp and i.project_id is null then e.starts_at end as next_at,
                    row_number() over (partition by b.kind,b.target_id order by
                      case when e.ends_at>current_timestamp and i.project_id is null then e.starts_at end nulls last,
                      e.starts_at desc,e.external_id) as position_in_series
                  from team_calendar_binding b
                  left join team_outlook_event e on e.tenant_id=b.tenant_id and e.organizer=b.organizer
                    and e.employee_hash=b.employee_hash and e.cancelled=false
                    and ((b.kind='INSTANCE' and e.external_id=b.target_id) or (b.kind='SERIES' and e.series_id=b.target_id))
                  left join team_calendar_binding i on b.kind='SERIES' and i.kind='INSTANCE' and i.tenant_id=b.tenant_id
                    and i.organizer=b.organizer and i.employee_hash=b.employee_hash and i.target_id=e.external_id
                  where b.tenant_id=? and b.organizer=? and b.employee_hash=? and b.project_id=?
                ) ranked where position_in_series=1 order by next_at nulls last,kind,target_id limit ? offset ?
                """).params(tenant, scope.actor(), employee, projectId, PAGE_SIZE + 1, offset(page))
                .query((r,n) -> {
                    var at = r.getTimestamp("next_at");
                    return new Connection(r.getString("kind"),r.getString("target_id"),r.getLong("version"),
                            r.getString("title"),at == null ? null : at.toInstant());
                }).list();
        return new Page<>(rows.stream().limit(PAGE_SIZE).toList(), rows.size() > PAGE_SIZE);
    }

    @PostMapping(PROJECT_PATH + "/clear")
    @Transactional
    public Map<String,Boolean> clear(@PathVariable String tenant, @PathVariable String projectId, @RequestBody Clear edit) {
        checkId(edit.targetId());
        if (!Boolean.TRUE.equals(edit.confirmed()) || (!"INSTANCE".equals(edit.kind()) && !"SERIES".equals(edit.kind()))
                || edit.version() == null || edit.version() < 1) throw new IllegalArgumentException("请确认要解除的日程关联");
        String prior = events.begin(tenant,edit.requestId(),Map.of("projectId",projectId,"calendarClear",edit));
        var scope = manager(tenant,projectId);
        String employee = digest(policy.employeeId(tenant,scope.actor()));
        if (prior == null) {
            int updated = jdbc.sql("""
                    update team_calendar_binding set project_id=null,version=version+1
                    where tenant_id=? and organizer=? and employee_hash=? and kind=? and target_id=? and project_id=? and version=?
                    """).params(tenant, scope.actor(), employee, edit.kind(), edit.targetId(), projectId, edit.version()).update();
            if (updated != 1) throw new IllegalStateException("日程关联已变化，请刷新后重试");
            events.emit(tenant, edit.requestId(), "calendar_binding", digest(edit.targetId()), "CLEAR",
                    Map.of("kind",edit.kind(),"version",edit.version()+1,"projectId",projectId),List.of());
        }
        return Map.of("ok",true);
    }

    private Upcoming current(Scope scope, String employee, String externalId) {
        return jdbc.sql(SELECT + " and e.external_id=?").params(scope.tenant(), scope.actor(), employee, externalId)
                .query((r,n) -> row(r, scope)).optional().orElseThrow(TeamDirectory::denied);
    }

    String projectForImport(Scope scope, String employee, String externalId) {
        if (!policy.enabled(scope.tenant(), "outlook")) throw denied();
        var slot = current(scope, employee, externalId);
        if (!slot.binding().isEmpty() && slot.projectId().isEmpty()) throw denied();
        return slot.projectId();
    }

    @PostMapping("/api/teamops/{tenant}/calendar-binding")
    @Transactional
    public Upcoming bind(@PathVariable String tenant, @RequestBody Edit edit) {
        if (!policy.enabled(tenant, "outlook")) throw denied();
        checkId(edit.externalId());
        boolean series = "SERIES".equals(edit.kind());
        if (!Boolean.TRUE.equals(edit.confirmed()) || (!series && !"INSTANCE".equals(edit.kind()))
                || edit.projectId() == null || !edit.projectId().equals(edit.projectId().strip())
                || edit.calendarVersion() == null || edit.calendarVersion() < 1 || edit.version() == null || edit.version() < 0)
            throw new IllegalArgumentException("请确认日程、关联范围、项目和版本");
        // Serialize against calendar changes and first-time WeLink imports under the same tenant lock.
        String prior = events.begin(tenant, edit.requestId(), edit);
        Scope scope = directory.scope(tenant);
        String employee = digest(policy.employeeId(tenant, scope.actor()));
        var slot = current(scope, employee, edit.externalId());
        String target = series ? slot.seriesId() : slot.externalId();
        if (target.isEmpty()) throw new IllegalArgumentException("该日程没有周期系列编号");
        String project = edit.projectId().isEmpty() ? null : edit.projectId();
        if (project != null) scope.requireManage(scope.projectUnits().get(project), project);
        if (prior != null) return slot;
        long version = series ? slot.seriesVersion() : slot.instanceVersion();
        if (edit.calendarVersion() != slot.version() || edit.version() != version)
            throw new IllegalStateException("日程或项目关联已变化，请刷新后重试");
        if (version == 0) {
            jdbc.sql("""
                    insert into team_calendar_binding(tenant_id,organizer,employee_hash,kind,target_id,project_id,version)
                    values(?,?,?,?,?,?,1)
                    """).params(tenant, scope.actor(), employee, edit.kind(), target, project).update();
        } else {
            jdbc.sql("""
                    update team_calendar_binding set project_id=?,version=version+1
                    where tenant_id=? and organizer=? and employee_hash=? and kind=? and target_id=?
                    """).params(project, tenant, scope.actor(), employee, edit.kind(), target).update();
        }
        events.emit(tenant, edit.requestId(), "calendar_binding", digest(target), project == null ? "CLEAR" : "BIND",
                Map.of("kind", edit.kind(), "version", version + 1, "projectId", edit.projectId()), List.of());
        return current(scope, employee, edit.externalId());
    }
}
