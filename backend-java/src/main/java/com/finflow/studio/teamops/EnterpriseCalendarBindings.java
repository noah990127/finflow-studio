package com.finflow.studio.teamops;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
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
                   coalesce(i.version,0) as instance_version,coalesce(s.version,0) as series_version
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

    List<Upcoming> upcoming(Scope scope, String employee) {
        return jdbc.sql(SELECT + " and e.ends_at>? order by e.starts_at,e.external_id limit 50")
                .params(scope.tenant(), scope.actor(), employee, Timestamp.from(Instant.now()))
                .query((r,n) -> row(r, scope)).list();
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
