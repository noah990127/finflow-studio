package com.finflow.studio.teamops;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.List;
import java.util.Map;

/** Only the authenticated project manager can opt themselves in or out. */
@RestController
@RequestMapping("/api/teamops/{tenant}/projects/{projectId}/subscriptions")
public class TeamProjectSubscriptions {
    public record State(boolean brief, boolean progress, boolean risk, long version) {}
    public record Edit(@JsonDeserialize(using = EnterpriseAgenda.Flag.class) Boolean brief,
                       @JsonDeserialize(using = EnterpriseAgenda.Flag.class) Boolean progress,
                       @JsonDeserialize(using = EnterpriseAgenda.Flag.class) Boolean risk,
                       @JsonDeserialize(using = EnterpriseAgenda.Version.class) Long version,
                       String requestId, @JsonDeserialize(using = EnterpriseAgenda.Flag.class) Boolean confirmed) {}
    private record Command(String projectId, Edit edit) {}

    private final JdbcClient db;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final EnterprisePolicy policy;

    public TeamProjectSubscriptions(JdbcClient db, TeamDirectory directory, TeamEvents events, EnterprisePolicy policy) {
        this.policy = policy;
        this.db = db;
        this.directory = directory;
        this.events = events;
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public State state(@PathVariable String tenant, @PathVariable String projectId) {
        var scope = directory.scope(tenant);
        if (!scope.managedProjects().contains(projectId)) throw TeamDirectory.denied();
        return db.sql("""
                select brief,progress,risk,version from team_project_subscription
                where tenant_id=? and project_id=? and username=?
                """).params(tenant, projectId, scope.actor()).query((r,i) ->
                new State(r.getBoolean(1), r.getBoolean(2), r.getBoolean(3), r.getLong(4)))
                .optional().orElse(new State(false, false, false, 0));
    }

    @PostMapping
    @Transactional
    public State save(@PathVariable String tenant, @PathVariable String projectId, @RequestBody Edit edit) {
        if (!Boolean.TRUE.equals(edit.confirmed()) || edit.brief() == null || edit.progress() == null
                || edit.risk() == null || edit.version() == null || edit.version() < 0)
            throw new IllegalArgumentException("请确认三项个人提醒设置和版本");
        String prior = events.begin(tenant, edit.requestId(), new Command(projectId, edit));
        State current = state(tenant, projectId);
        if (prior != null) return current;
        if (current.version() != edit.version()) throw new IllegalStateException("提醒设置已变化，请刷新后重试");

        String actor = directory.actor();
        // A disconnected organizer can still switch this off or edit other preferences.
        if (edit.brief() && !current.brief()) {
            if (!policy.enabled(tenant, "outlook")) throw TeamDirectory.denied();
            policy.employeeId(tenant, actor);
        }
        long revision = db.sql("select revision from team_tenant where id=?").param(tenant).query(Long.class).single();
        if (current.version() == 0) {
            db.sql("""
                    insert into team_project_subscription(tenant_id,project_id,username,brief,progress,risk,version,progress_since)
                    values(?,?,?,?,?,?,1,?)
                    """).params(tenant, projectId, actor, edit.brief(), edit.progress(), edit.risk(), revision).update();
        } else {
            // Never include progress from before opt-in. Changes to another switch preserve pending work.
            db.sql("""
                    update team_project_subscription set brief=?,progress=?,risk=?,version=version+1,
                        progress_since=case when progress then progress_since else ? end
                    where tenant_id=? and project_id=? and username=?
                    """).params(edit.brief(), edit.progress(), edit.risk(), revision, tenant, projectId, actor).update();
        }
        var next = new State(edit.brief(), edit.progress(), edit.risk(), current.version() + 1);
        events.emit(tenant, edit.requestId(), "notice", projectId, "SUBSCRIPTIONS", Map.of("version", next.version()), List.of());
        return next;
    }
}
