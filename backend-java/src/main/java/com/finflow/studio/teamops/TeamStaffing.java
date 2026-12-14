package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TaskRules.clean;
import static com.finflow.studio.teamops.TaskQuery.instant;

@Service
public class TeamStaffing {
    public record Window(String state, Instant startsAt, Instant endsAt, String deputy, String unitId,
                         String projectId, long version, boolean delegationValid) {}
    public record Capacity(boolean unavailable, long open) {}
    public record Change(String state, Instant startsAt, Instant endsAt, String deputy, String unitId,
                         String projectId, long version, boolean confirmed, String requestId) {}

    private final JdbcTemplate db;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final TaskQuery tasks;

    public TeamStaffing(JdbcTemplate db, TeamDirectory directory, TeamEvents events, TaskQuery tasks) {
        this.db = db;
        this.directory = directory;
        this.events = events;
        this.tasks = tasks;
    }

    /** Internal only. Callers intersect with their eligible candidates before presenting a recommendation. */
    Set<String> unavailable(String tenant, Instant at) {
        return new HashSet<>(db.queryForList("""
                select username from team_availability where tenant_id=? and state<>'AVAILABLE'
                  and starts_at<=? and ends_at>?
                """,String.class,tenant,Timestamp.from(at),Timestamp.from(at)));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Capacity capacity(String tenant, String unit, String project, String username) {
        var scope = directory.scope(tenant);
        scope.requireManage(unit,project);
        directory.requireMember(tenant,username,unit,project);
        if (directory.directory(scope).members().stream().noneMatch(m -> m.username().equals(username)))
            throw TeamDirectory.denied();
        return new Capacity(unavailable(tenant,Instant.now()).contains(username),
                tasks.loads(scope).getOrDefault(username,0L));
    }

    // The caller must additionally require management of this task by the deputy.
    // The deputy cannot approve their own work even after a change of owner or collaborators.
    static final String DEPUTY_REVIEW = """
            (t.status='SUBMITTED' and t.owner<>:actor and t.reviewer<>:actor
              and exists (select 1 from team_availability w
                join team_member r on r.tenant_id=w.tenant_id and r.username=w.username and r.enabled=true
                join user_account ra on ra.username=r.username and ra.enabled=true
                join team_member d on d.tenant_id=w.tenant_id and d.username=w.deputy and d.enabled=true
                join user_account da on da.username=d.username and da.enabled=true
                where w.tenant_id=t.tenant_id and w.username=t.reviewer and w.deputy=:actor
                  and r.version=w.member_version and d.version=w.deputy_version
                  and ra.session_version=w.grantor_session and da.session_version=w.deputy_session
                  and w.starts_at<=:now and w.ends_at>:now and w.state<>'AVAILABLE'
                  and w.unit_id=t.unit_id and w.project_id=t.project_id
                  and (w.project_id='' or exists(select 1 from team_project pj
                    where pj.tenant_id=w.tenant_id and pj.id=w.project_id and pj.version=w.project_version)))
              and not exists(select 1 from team_collaborator tc where tc.tenant_id=t.tenant_id
                    and tc.task_id=t.id and tc.username=:actor)
              and not exists(select 1 from team_activity ta where ta.tenant_id=t.tenant_id and ta.task_id=t.id
                    and (ta.owner=:actor or (ta.actor=:actor and ta.action in ('PROGRESS','SUBMIT')))))
            """;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Window current(String tenant) {
        var scope = directory.scope(tenant);
        return db.query("""
                select w.*, (r.enabled=true and r.version=w.member_version and d.enabled=true
                    and d.version=w.deputy_version and da.enabled=true
                    and ra.session_version=w.grantor_session and da.session_version=w.deputy_session
                    and (w.project_id='' or p.version=w.project_version)) as valid
                from team_availability w
                join team_member r on r.tenant_id=w.tenant_id and r.username=w.username
                join user_account ra on ra.username=r.username and ra.enabled=true
                left join team_member d on d.tenant_id=w.tenant_id and d.username=w.deputy
                left join user_account da on da.username=d.username
                left join team_project p on p.tenant_id=w.tenant_id and p.id=w.project_id
                where w.tenant_id=? and w.username=?
                """,(rs,i) -> new Window(rs.getString("state"),instant(rs,"starts_at"),instant(rs,"ends_at"),
                rs.getString("deputy"),rs.getString("unit_id"),rs.getString("project_id"),rs.getLong("version"),
                rs.getBoolean("valid")),tenant,scope.actor()).stream().findFirst()
                .orElse(new Window("AVAILABLE",null,null,"","","",0,false));
    }

    @Transactional
    public Window change(String tenant, Change change) {
        directory.scope(tenant);
        if (!change.confirmed()) throw new IllegalArgumentException("请确认忙闲与代理安排");
        if (events.begin(tenant,change.requestId(),change)!=null) return current(tenant);
        var scope = directory.scope(tenant);
        var old = current(tenant);
        if (old.version()!=change.version()) throw new IllegalStateException("安排已更新，请重新打开后确认");
        var state = clean(change.state());
        boolean clear = state.equals("AVAILABLE");
        if (!Set.of("AVAILABLE","LEAVE","BUSY").contains(state)) throw new IllegalArgumentException("请选择忙闲状态");
        Timestamp start = null, end = null;
        if (!clear) {
            var from = change.startsAt();
            var to = change.endsAt();
            var now = Instant.now();
            if (from == null || to == null || !to.isAfter(now) || !to.isAfter(from)
                    || from.isBefore(now.minus(Duration.ofDays(31))) || from.isAfter(now.plus(Duration.ofDays(365)))
                    || to.isAfter(from.plus(Duration.ofDays(31))))
                throw new IllegalArgumentException("请选择有效时段，最多 31 天，可提前一年设置");
            start = Timestamp.from(from);
            end = Timestamp.from(to);
        }
        String deputy = clear ? "" : clean(change.deputy());
        String unit = deputy.isEmpty() ? "" : clean(change.unitId());
        String project = deputy.isEmpty() ? "" : clean(change.projectId());
        int deputyVersion = 0, projectVersion = 0;
        if (!deputy.isEmpty()) {
            if (scope.actor().equals(deputy) || !directory.eligible(tenant,scope.actor(),unit,project)
                    || !directory.recipients(tenant,unit,project).contains(deputy)
                    || directory.directory(scope).members().stream().noneMatch(m -> m.username().equals(deputy)))
                throw TeamDirectory.denied();
            deputyVersion = memberVersion(tenant,deputy);
            if (!project.isEmpty())
                projectVersion = db.queryForObject("select version from team_project where tenant_id=? and id=?",
                        Integer.class,tenant,project);
        }
        long version = old.version()+1;
        db.update("delete from team_availability where tenant_id=? and username=?",tenant,scope.actor());
        db.update("""
                insert into team_availability(tenant_id,username,version,state,starts_at,ends_at,deputy,unit_id,
                    project_id,member_version,deputy_version,project_version,grantor_session,deputy_session)
                    values(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,tenant,scope.actor(),version,state,start,end,deputy,unit,project,
                memberVersion(tenant,scope.actor()),deputyVersion,projectVersion,
                sessionVersion(scope.actor()),deputy.isEmpty() ? -1 : sessionVersion(deputy));
        var info = new LinkedHashMap<String,Object>();
        info.put("version",version);
        info.put("deputy",deputy);
        info.put("unitId",unit);
        info.put("projectId",project);
        info.put("startsAt",start == null ? null : start.toInstant());
        info.put("endsAt",end == null ? null : end.toInstant());
        events.emit(tenant,change.requestId(),"availability",scope.actor(),
                clear ? "CLEAR_AVAILABILITY" : "SET_AVAILABILITY",info,List.of());
        return current(tenant);
    }

    private int sessionVersion(String username) {
        return db.query("select session_version from user_account where username=? and enabled=true",
                (rs,n) -> rs.getInt(1),username).stream().findFirst().orElseThrow(TeamDirectory::denied);
    }

    private int memberVersion(String tenant, String username) {
        return db.queryForObject("select version from team_member where tenant_id=? and username=? and enabled=true",
                Integer.class,tenant,username);
    }
}
