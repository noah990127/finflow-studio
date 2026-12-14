package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/** A fresh authorization snapshot per operation. No role or tenant is read from request JSON. */
@Service
public class TeamDirectory {
    public record Tenant(String id, String name, String role) {}
    public record Unit(String id, String name, String parentId, String kind, int version) {}
    public record Member(String username, String displayName, String role, String unitId, String position,
                         List<String> skills, String manager, boolean enabled, List<String> teamIds,
                         boolean accountEnabled, int version) {}
    public record Milestone(String name, Instant dueAt, boolean completed) {}
    public record ProjectPlan(String description, String projectType, String priority, String riskNotes,
                              String acceptance, List<String> unitIds) {}
    public record Project(String id, String name, String unitId, String owner, String goal, String status,
                          List<String> memberIds, Instant startAt, Instant dueAt, List<Milestone> milestones,
                          int plannedProgress, int version, ProjectPlan plan) {
        public Project(String id, String name, String unitId, String owner, String goal, String status,
                       List<String> memberIds, Instant startAt, Instant dueAt, List<Milestone> milestones,
                       int plannedProgress, int version) {
            this(id,name,unitId,owner,goal,status,memberIds,startAt,dueAt,milestones,plannedProgress,version,
                    new ProjectPlan("","","P2","","",List.of()));
        }

        Project forScope(Scope scope) {
            if (scope.leader() || plan.unitIds().isEmpty()) return this;
            var participating = plan.unitIds().stream().filter(scope.managedUnits()::contains).toList();
            return new Project(id,name,unitId,owner,goal,status,memberIds,startAt,dueAt,milestones,plannedProgress,version,
                    new ProjectPlan(plan.description(),plan.projectType(),plan.priority(),plan.riskNotes(),plan.acceptance(),participating));
        }
    }
    public record Directory(Tenant tenant, List<Unit> units, List<Member> members, List<Project> projects,
                            Set<String> managedUnits, Set<String> managedProjects) {}
    public record Scope(String tenant, String actor, boolean admin, boolean leader, Set<String> managedUnits,
                        Set<String> managedProjects, Set<String> visibleProjects, Set<String> knownUnits,
                        Map<String,String> projectUnits, String role, String primaryUnit) {
        public boolean manages(String unitId, String projectId) {
            String unit = blank(unitId), project = blank(projectId);
            if (!knownUnits.contains(unit)) return false;
            if (project.isEmpty()) return managedUnits.contains(unit);
            return unit.equals(projectUnits.get(project)) && managedProjects.contains(project);
        }

        public boolean inProject(String projectId) {
            return visibleProjects.contains(blank(projectId));
        }

        public void requireManage(String unitId, String projectId) {
            if (!manages(unitId, projectId)) throw denied();
        }
    }

    private final JdbcClient jdbc;
    private final FixedAccountService accounts;

    public TeamDirectory(JdbcClient jdbc, FixedAccountService accounts) {
        this.jdbc = jdbc;
        this.accounts = accounts;
    }

    public String actor() {
        // Personal mode falls back to a default user. Team data always requires a bound identity.
        if (!ActorContext.isBound() || !accounts.exists(ActorContext.current())) throw denied();
        return ActorContext.current();
    }

    public List<Tenant> tenants() {
        return jdbc.sql("""
                select t.id,t.name,m.role from team_tenant t join team_member m on t.id=m.tenant_id
                where m.username=:user and m.enabled=true order by t.created_at,t.id
                """).param("user", actor()).query((r,i) -> new Tenant(r.getString(1), r.getString(2), r.getString(3))).list();
    }

    public Scope scope(String tenant) {
        var actor = actor();
        var access = jdbc.sql("select role,unit_id from team_member where tenant_id=? and username=? and enabled=true")
                .params(tenant, actor).query((r,i) -> List.of(r.getString(1), blank(r.getString(2))))
                .optional().orElseThrow(TeamDirectory::denied);
        String role = access.getFirst(), unit = access.getLast();
        boolean admin = role.equals("ADMIN"), leader = admin || role.equals("LEADER");
        var units = units(tenant);
        var known = descendants(units, "");
        var managed = leader ? known : role.equals("MANAGER") ? descendants(units, unit) : Set.<String>of();
        var managedProjects = new HashSet<String>();
        var visibleProjects = new HashSet<String>();
        var projectUnits = new HashMap<String,String>();
        jdbc.sql("""
                select p.id,p.unit_id,p.owner,m.username from team_project p
                left join team_project_member m on p.tenant_id=m.tenant_id and p.id=m.project_id and m.username=?
                where p.tenant_id=?
                """).params(actor, tenant).query((r,i) -> {
                    String id = r.getString(1), projectUnit = blank(r.getString(2));
                    if (managed.contains(projectUnit) || actor.equals(r.getString(3))) managedProjects.add(id);
                    if (managedProjects.contains(id) || r.getString(4) != null) {
                        visibleProjects.add(id);
                        projectUnits.put(id, projectUnit);
                    }
                    return id;
                }).list();
        return new Scope(tenant, actor, admin, leader, Set.copyOf(managed), Set.copyOf(managedProjects),
                Set.copyOf(visibleProjects), Set.copyOf(known), Map.copyOf(projectUnits), role, unit);
    }

    public Directory directory(String tenant) {
        return directory(scope(tenant));
    }

    Directory directory(Scope scope) {
        var tenant = scope.tenant();
        var name = jdbc.sql("select name from team_tenant where id=?").param(tenant).query(String.class).single();
        var units = units(tenant);
        var projects = projects(tenant, scope.visibleProjects()).stream().map(p -> p.forScope(scope)).toList();
        var visibleUnits = new HashSet<>(scope.managedUnits());
        visibleUnits.add(scope.primaryUnit());
        projects.forEach(p -> visibleUnits.add(p.unitId()));
        var visibleUsers = new HashSet<String>();
        visibleUsers.add(scope.actor());
        projects.forEach(p -> visibleUsers.addAll(p.memberIds()));
        var members = members(tenant, scope.leader() ? null : scope.managedUnits(), visibleUsers);
        members.stream().filter(m -> m.username().equals(scope.actor())).forEach(m -> visibleUnits.addAll(m.teamIds()));
        var parents = parents(units);
        for (var unit : Set.copyOf(visibleUnits)) visibleUnits.addAll(ancestors(parents, unit));
        if (!scope.leader()) {
            // Project colleagues can identify each other, but not discover unrelated reporting lines.
            members.forEach(m -> visibleUsers.add(m.username()));
            members = members.stream().map(m -> new Member(m.username(), m.displayName(), m.role(),
                    visibleUnits.contains(m.unitId()) ? m.unitId() : "", m.position(), m.skills(),
                    visibleUsers.contains(m.manager()) ? m.manager() : "", m.enabled(),
                    m.teamIds().stream().filter(visibleUnits::contains).toList(),
                    m.accountEnabled(), m.version())).toList();
        }
        return new Directory(new Tenant(tenant, name, scope.role()),
                units.stream().filter(u -> visibleUnits.contains(u.id())).toList(),
                members, projects, scope.managedUnits(), scope.managedProjects());
    }

    public void requireMember(String tenant, String username, String unitId, String projectId) {
        if (!eligible(tenant, username, unitId, projectId)) throw denied();
    }

    public boolean eligible(String tenant, String username, String unitId, String projectId) {
        return username != null && eligibleMembers(tenant, unitId, projectId).contains(username);
    }

    public Set<String> eligibleMembers(String tenant, String unitId, String projectId) {
        return audience(tenant, blank(unitId), blank(projectId), false);
    }

    /** Scheduler-safe: no caller identity assumed. Never expose this helper as a public endpoint. */
    public Set<String> recipients(String tenant, String unitId, String projectId) {
        return audience(tenant, blank(unitId), blank(projectId), true);
    }

    private Set<String> audience(String tenant, String unit, String project, boolean managersOnly) {
        var tree = units(tenant);
        var parents = parents(tree);
        if (!unit.isEmpty() && !parents.containsKey(unit)) return Set.of();
        var managers = ancestors(parents, unit);
        String owner = "";
        if (!project.isEmpty()) {
            owner = jdbc.sql("select owner from team_project where tenant_id=? and id=? and coalesce(unit_id,'')=?")
                    .params(tenant, project, unit).query(String.class).optional().orElse("");
            if (owner.isEmpty()) return Set.of();
        }
        var clauses = new StringJoiner(" or ", "(", ")");
        var args = new HashMap<String,Object>();
        args.put("tenant", tenant);
        clauses.add("m.role in ('ADMIN','LEADER')");
        if (!managers.isEmpty()) {
            clauses.add("(m.role='MANAGER' and m.unit_id in (:managers))");
            args.put("managers", managers);
        }
        if (!owner.isEmpty()) {
            clauses.add("m.username=:owner");
            args.put("owner", owner);
        }
        if (!managersOnly) {
            if (!project.isEmpty()) {
                clauses.add("""
                        exists (select 1 from team_project_member p where p.tenant_id=m.tenant_id
                            and p.username=m.username and p.project_id=:project)
                        """);
                args.put("project", project);
            } else if (unit.isEmpty()) {
                clauses.add("1=1");
            } else {
                clauses.add("m.unit_id in (:units)");
                clauses.add("""
                        exists (select 1 from team_affiliation f where f.tenant_id=m.tenant_id
                            and f.username=m.username and f.unit_id in (:units))
                        """);
                args.put("units", descendants(tree, unit));
            }
        }
        return jdbc.sql("""
                select m.username from team_member m join user_account a on a.username=m.username
                where m.tenant_id=:tenant and m.enabled=true and a.enabled=true and
                """ + clauses).params(args).query(String.class).set();
    }

    List<Unit> units(String tenant) {
        return jdbc.sql("select * from team_unit where tenant_id=? order by name,id").param(tenant)
                .query((r,i) -> new Unit(r.getString("id"), r.getString("name"), blank(r.getString("parent_id")),
                        r.getString("kind"), r.getInt("version"))).list();
    }

    List<Member> members(String tenant, Set<String> managed, Set<String> explicit) {
        String sql = """
                select m.*,a.enabled as account_enabled from team_member m
                join user_account a on a.username=m.username where m.tenant_id=:tenant
                """;
        if (managed != null) {
            sql += " and m.enabled=true and a.enabled=true and (m.role in ('ADMIN','LEADER') or m.username in (:explicit)";
            if (!managed.isEmpty()) sql += """
                    or m.unit_id in (:units)
                    or exists (select 1 from team_affiliation f where f.tenant_id=m.tenant_id and f.username=m.username
                        and f.unit_id in (:units))
                    """;
            sql += ")";
        }
        var query = jdbc.sql(sql + " order by m.username").param("tenant", tenant);
        if (managed != null) {
            query.param("explicit", explicit);
            if (!managed.isEmpty()) query.param("units", managed);
        }
        var rows = query.query().listOfRows();
        if (rows.isEmpty()) return List.of();
        var users = rows.stream().map(row -> (String) row.get("username")).toList();
        var skills = grouped("select username,skill from team_skill where tenant_id=:tenant and username in (:ids) order by skill", tenant, users);
        var teams = grouped("select username,unit_id from team_affiliation where tenant_id=:tenant and username in (:ids) order by unit_id", tenant, users);
        return rows.stream().map(row -> {
            String username = (String) row.get("username");
            boolean active = Boolean.TRUE.equals(row.get("account_enabled"));
            return new Member(username, (String) row.get("display_name"), (String) row.get("role"),
                    blank((String) row.get("unit_id")), (String) row.get("position_name"),
                    skills.getOrDefault(username, List.of()), blank((String) row.get("manager")),
                    active && Boolean.TRUE.equals(row.get("enabled")), teams.getOrDefault(username, List.of()),
                    active, (Integer) row.get("version"));
        }).toList();
    }

    List<Project> projects(String tenant, Set<String> ids) {
        if (ids.isEmpty()) return List.of();
        var members = grouped("select project_id,username from team_project_member where tenant_id=:tenant and project_id in (:ids) order by username", tenant, ids);
        var participating = grouped("select project_id,unit_id from team_project_participant where tenant_id=:tenant and project_id in (:ids) order by unit_id", tenant, ids);
        var milestones = new HashMap<String,List<Milestone>>();
        jdbc.sql("select * from team_milestone where tenant_id=:tenant and project_id in (:ids) order by ordinal")
                .param("tenant", tenant).param("ids", ids).query((r,i) -> {
                    var id = r.getString("project_id");
                    milestones.computeIfAbsent(id, k -> new ArrayList<>()).add(new Milestone(r.getString("name"),
                            instant(r.getTimestamp("due_at")), r.getBoolean("completed")));
                    return id;
                }).list();
        return jdbc.sql("select * from team_project where tenant_id=:tenant and id in (:ids) order by name,id")
                .param("tenant", tenant).param("ids", ids).query((r,i) -> {
                    var id = r.getString("id");
                    return new Project(id, r.getString("name"), blank(r.getString("unit_id")), r.getString("owner"),
                            r.getString("goal"), r.getString("status"), members.getOrDefault(id, List.of()),
                            instant(r.getTimestamp("start_at")), instant(r.getTimestamp("due_at")),
                            milestones.getOrDefault(id, List.of()), r.getInt("planned_progress"), r.getInt("version"),
                            new ProjectPlan(r.getString("description"),r.getString("project_type"),r.getString("priority"),
                                    r.getString("risk_notes"),r.getString("acceptance"),participating.getOrDefault(id,List.of())));
                }).list();
    }

    private Map<String,List<String>> grouped(String sql, String tenant, Collection<String> ids) {
        var result = new HashMap<String,List<String>>();
        jdbc.sql(sql).param("tenant", tenant).param("ids", ids).query((r,i) -> {
            var key = r.getString(1);
            result.computeIfAbsent(key, k -> new ArrayList<>()).add(r.getString(2));
            return key;
        }).list();
        return result;
    }

    static Set<String> descendants(List<Unit> units, String root) {
        var children = new HashMap<String,List<String>>();
        for (var unit : units) children.computeIfAbsent(unit.parentId(), k -> new ArrayList<>()).add(unit.id());
        var result = new LinkedHashSet<String>();
        var queue = new ArrayDeque<>(List.of(root));
        while (!queue.isEmpty()) {
            var next = queue.remove();
            if (result.add(next)) queue.addAll(children.getOrDefault(next, List.of()));
        }
        return result;
    }

    static Map<String,String> parents(List<Unit> units) {
        var parents = new HashMap<String,String>();
        for (var unit : units) parents.put(unit.id(), unit.parentId());
        return parents;
    }

    static Set<String> ancestors(Map<String,String> parents, String root) {
        var result = new LinkedHashSet<String>();
        for (String id = root; id != null && !id.isEmpty() && result.add(id); id = parents.get(id)) { }
        return result;
    }

    private static Instant instant(Timestamp time) { return time == null ? null : time.toInstant(); }
    static String blank(String text) { return text == null ? "" : text.trim(); }
    static AccessDeniedException denied() { return new AccessDeniedException("无权访问该组织、项目或成员"); }
}
