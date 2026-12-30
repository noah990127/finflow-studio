package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Set;

/** A private bookmark, never a capability to read the original task. */
@RestController
@RequestMapping("/api/teamops/inbox/draft-link")
public class TeamTaskDraftLinks {
    public record Bind(String projectId, String sessionId, String tenantId, String id, long version) {}
    public record Target(String tenantId, String id) {}

    private static final String PERSONAL_SESSION = """
            from assistant_session s join project p on p.id=s.project_id
            where s.id=? and s.project_id=? and s.default_user_id=? and p.owner_id=?
              and s.status='ACTIVE' and p.deleted=false
              and not exists(select 1 from assistant_crew_task_session c where c.session_id=s.id)
              and not exists(select 1 from assistant_crew_wetask_session w where w.session_id=s.id)
            """;

    private final JdbcTemplate db;
    private final TeamDirectory directory;
    private final TaskQuery tasks;

    public TeamTaskDraftLinks(JdbcTemplate db, TeamDirectory directory, TaskQuery tasks) {
        this.db = db;
        this.directory = directory;
        this.tasks = tasks;
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<Target> read(@RequestParam String projectId, @RequestParam String sessionId) {
        var actor = directory.actor();
        // Never distinguish a missing link from a different employee's draft or a revoked membership.
        var target = existing(projectId, sessionId, actor);
        if (target != null) {
            try {
                var scope = directory.scope(target.tenantId());
                if (tasks.visibleIds(scope, List.of(target.id())).contains(target.id())) return ok(target);
            } catch (AccessDeniedException revoked) {
                // A user can keep working privately after leaving a team.
            }
        }
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    public record PersonalWork(String projectId, String sessionId) {}

    // The reverse lookup can only reopen the caller's own work. A team permission never
    // grants access to a colleague's conversation or reveals whether one exists.
    @GetMapping("/latest")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<PersonalWork> latest(@RequestParam String tenantId, @RequestParam String id) {
        String actor = directory.actor();
        var rows = db.query("""
                select s.project_id,s.id from team_task_draft_link l
                join assistant_session s on s.id=l.session_id and s.project_id=l.project_id
                join project p on p.id=s.project_id
                where l.actor=? and l.tenant_id=? and l.task_id=? and s.default_user_id=? and p.owner_id=?
                  and s.status='ACTIVE' and p.deleted=false
                  and not exists(select 1 from assistant_crew_task_session c where c.session_id=s.id)
                  and not exists(select 1 from assistant_crew_wetask_session w where w.session_id=s.id)
                order by s.updated_at desc,s.created_at desc,s.id limit 1
                """,(rs,n) -> new PersonalWork(rs.getString(1),rs.getString(2)),actor,tenantId,id,actor,actor);
        if (!rows.isEmpty()) {
            try {
                var scope = directory.scope(tenantId);
                if (tasks.visibleIds(scope,List.of(id)).contains(id)) {
                    var task = tasks.get(scope,id);
                    if (actor.equals(task.owner) || task.collaborators.contains(actor))
                        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(rows.getFirst());
                }
            } catch (AccessDeniedException revoked) {
                // A private project may outlive a team membership.
            }
        }
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping
    @Transactional
    public ResponseEntity<Target> bind(@RequestBody Bind request) {
        var actor = directory.actor();
        // Serialize attempts across instances, including retries after a lost response.
        if (db.queryForList("select s.id " + PERSONAL_SESSION + " for update", String.class,
                request.sessionId(), request.projectId(), actor, actor).isEmpty()) throw TeamDirectory.denied();
        var target = new Target(request.tenantId(), request.id());
        var scope = directory.scope(request.tenantId());
        var task = tasks.get(scope, request.id());
        var previous = existing(request.projectId(), request.sessionId(), actor);
        if (previous != null) {
            if (!previous.equals(target)) throw new IllegalArgumentException("此对话已有来源任务，请新建个人草稿");
            return ok(previous);
        }
        if (!(actor.equals(task.owner) || task.collaborators.contains(actor))) throw TeamDirectory.denied();
        if (task.version != request.version() || !Set.of("IN_PROGRESS","BLOCKED","RETURNED_FOR_REVISION").contains(task.status))
            throw new IllegalArgumentException("任务已变化，请重新核对");
        db.update("insert into team_task_draft_link(session_id,actor,project_id,tenant_id,task_id) values(?,?,?,?,?)",
                request.sessionId(),actor,request.projectId(),target.tenantId(),target.id());
        return ok(target);
    }

    private Target existing(String project, String session, String actor) {
        return db.query("""
                select l.tenant_id,l.task_id from team_task_draft_link l
                where l.session_id=? and l.project_id=? and l.actor=? and exists(select 1
                """ + PERSONAL_SESSION + ")", (rs,n) -> new Target(rs.getString(1),rs.getString(2)),
                session, project, actor, session, project, actor, actor).stream().findFirst().orElse(null);
    }

    private static ResponseEntity<Target> ok(Target target) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(target);
    }
}
