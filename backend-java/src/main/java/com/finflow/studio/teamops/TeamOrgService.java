package com.finflow.studio.teamops;

import com.finflow.studio.auth.FixedAccountService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDirectory.*;

@Service
@Transactional
public class TeamOrgService {
    public record CreateTenant(String name, String requestId, boolean confirmed) {}
    public record EditUnit(String id, String name, String parentId, String kind,
                           Integer version, String requestId, boolean confirmed) {
        public EditUnit { if (version == null) version = 0; }
    }
    public record EditMember(String username, String displayName, String role, String unitId, String position,
                             List<String> skills, String manager, Boolean enabled, List<String> teamIds,
                             Integer version, String requestId, Boolean confirmed) {
        public EditMember {
            if (version == null) version = 0;
            if (confirmed == null) confirmed = false;
        }
    }
    public record EditProfile(String displayName, List<String> skills, int version, String requestId, boolean confirmed) {}
    public record Enroll(List<EditMember> members, String requestId, boolean confirmed) {}
    public record EditProject(String id, String name, String unitId, String owner, String goal, String status,
                              List<String> memberIds, Instant startAt, Instant dueAt, List<Milestone> milestones,
                              Integer plannedProgress, Integer version, String requestId, boolean confirmed,
                              @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                              ProjectPlan plan) {
        public EditProject(String id, String name, String unitId, String owner, String goal, String status,
                           List<String> memberIds, Instant startAt, Instant dueAt, List<Milestone> milestones,
                           Integer plannedProgress, Integer version, String requestId, boolean confirmed) {
            this(id,name,unitId,owner,goal,status,memberIds,startAt,dueAt,milestones,plannedProgress,version,requestId,confirmed,null);
        }
        public EditProject {
            if (version == null) version = 0;
            if (plannedProgress == null) plannedProgress = 0;
        }
    }

    private final JdbcClient jdbc;
    private final JdbcTemplate batch;
    private final JsonMapper json;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final FixedAccountService accounts;

    public TeamOrgService(JdbcClient jdbc, JdbcTemplate batch, JsonMapper json, TeamDirectory directory, TeamEvents events,
                          FixedAccountService accounts) {
        this.jdbc = jdbc;
        this.batch = batch;
        this.json = json;
        this.directory = directory;
        this.events = events;
        this.accounts = accounts;
    }

    public Tenant create(CreateTenant request) {
        confirm(request.confirmed());
        var actor = directory.actor();
        accounts.requireAdmin();
        var name = required(request.name(), 100, "组织名称");
        required(request.requestId(), 128, "请求编号");
        // Serialize retries on an existing row before there is a tenant to lock.
        jdbc.sql("select username from user_account where username=? and enabled=true for update")
                .param(actor).query(String.class).optional().orElseThrow(TeamDirectory::denied);
        var previous = jdbc.sql("select id from team_tenant where created_by=? and bootstrap_request=?")
                .params(actor, request.requestId()).query(String.class).optional();
        if (previous.isPresent()) {
            var id = previous.get();
            directory.scope(id);
            events.begin(id, request.requestId(), request);
            return directory.tenants().stream().filter(t -> t.id().equals(id)).findFirst().orElseThrow(TeamDirectory::denied);
        }
        var id = UUID.randomUUID().toString();
        jdbc.sql("insert into team_tenant(id,name,created_by,created_at,bootstrap_request) values(?,?,?,?,?)")
                .params(id, name, actor, timestamp(Instant.now()), request.requestId()).update();
        var admin = new Member(actor, actor, "ADMIN", "", "", List.of(), "", true, List.of(), true, 1);
        saveMember(id, admin);
        var tenant = new Tenant(id, name, "ADMIN");
        history(id, "tenant", id, 1, tenant);
        events.begin(id, request.requestId(), request);
        events.emit(id, request.requestId(), "tenant", id, "CREATE", Map.of("version", 1), List.of());
        return tenant;
    }

    public Unit unit(String tenant, EditUnit request) {
        confirm(request.confirmed());
        var prior = events.begin(tenant, request.requestId(), request);
        var scope = admin(tenant);
        var units = directory.units(tenant);
        if (prior != null) return findUnit(units, prior);
        var creating = blank(request.id()).isEmpty();
        var id = creating ? UUID.randomUUID().toString() : blank(request.id());
        int version = creating ? 0 : findUnit(units, id).version();
        current(request.version(), version);
        var parent = blank(request.parentId());
        if (!scope.knownUnits().contains(parent)) throw denied();
        if (ancestors(parents(units), parent).contains(id)) throw new IllegalArgumentException("组织层级不能形成循环");
        var name = required(request.name(), 100, "部门或团队名称");
        if (units.stream().anyMatch(u -> u.parentId().equals(parent) && u.name().equals(name) && !u.id().equals(id)))
            throw new IllegalArgumentException("同级部门或团队已存在");
        String kind = blank(request.kind());
        if (!Set.of("DEPARTMENT", "TEAM").contains(kind)) throw new IllegalArgumentException("请选择部门或团队类型");
        var unit = new Unit(id, name, parent, kind, version + 1);
        if (creating) {
            jdbc.sql("insert into team_unit(tenant_id,id,name,parent_id,kind,version) values(?,?,?,nullif(?,''),?,1)")
                    .params(tenant, id, name, parent, kind).update();
        } else {
            jdbc.sql("update team_unit set name=?,parent_id=nullif(?,''),kind=?,version=? where tenant_id=? and id=?")
                    .params(name, parent, kind, unit.version(), tenant, id).update();
        }
        history(tenant, "unit", id, unit.version(), unit);
        events.emit(tenant, request.requestId(), "unit", id, creating ? "CREATE" : "UPDATE",
                Map.of("version", unit.version(), "parentId", parent), List.of());
        return unit;
    }

    public Member member(String tenant, EditMember request) {
        confirm(request.confirmed());
        var prior = events.begin(tenant, request.requestId(), request);
        var scope = admin(tenant);
        var existing = members(tenant);
        if (prior != null) return existing.get(prior);
        var member = validate(scope, request, existing);
        saveMember(tenant, member);
        events.emit(tenant, request.requestId(), "member", member.username(), member.version() == 1 ? "ADD" : "UPDATE",
                Map.of("role", member.role(), "version", member.version(), "enabled", member.enabled()),
                member.enabled() ? List.of(member.username()) : List.of());
        return member;
    }

    public List<Member> enroll(String tenant, Enroll request) {
        confirm(request.confirmed());
        var rows = request.members();
        if (rows == null || rows.isEmpty() || rows.size() > 100 || rows.stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("每批需提供 1 至 100 名成员");
        var prior = events.begin(tenant, request.requestId(), request);
        var scope = admin(tenant);
        var existing = members(tenant);
        if (prior != null) return rows.stream().map(r -> existing.get(blank(r.username()))).toList();
        // Insert managers first, even if the input listed their reports before them.
        var pending = new LinkedHashMap<String,EditMember>();
        for (var row : rows) {
            var username = required(row.username(), 64, "账号");
            if (existing.containsKey(username) || pending.put(username, row) != null)
                throw new IllegalArgumentException("批量新增存在重复成员 " + username);
        }
        while (!pending.isEmpty()) {
            var next = pending.values().stream().filter(r -> !pending.containsKey(blank(r.manager()))).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("汇报关系不能形成循环"));
            var member = validate(scope, next, existing);
            saveMember(tenant, member);
            existing.put(member.username(), member);
            pending.remove(member.username());
        }
        events.emit(tenant, request.requestId(), "tenant", tenant, "ENROLL", Map.of("count", rows.size()), List.of());
        return rows.stream().map(r -> existing.get(blank(r.username()))).toList();
    }

    public Member profile(String tenant, EditProfile request) {
        confirm(request.confirmed());
        var prior = events.begin(tenant, request.requestId(), request);
        var scope = directory.scope(tenant);
        var self = directory.members(tenant, Set.of(), Set.of(scope.actor())).stream()
                .filter(m -> m.username().equals(scope.actor())).findFirst().orElseThrow(TeamDirectory::denied);
        if (prior != null) return self;
        current(request.version(), self.version());
        var updated = new Member(self.username(), required(request.displayName(), 80, "姓名"), self.role(),
                self.unitId(), self.position(), values(request.skills(), 30, 40, "技能"), self.manager(), true,
                self.teamIds(), true, self.version() + 1);
        saveMember(tenant, updated);
        events.emit(tenant, request.requestId(), "member", updated.username(), "PROFILE",
                Map.of("version", updated.version()), List.of());
        return updated;
    }

    private Member validate(Scope scope, EditMember request, Map<String,Member> existing) {
        return validate(scope, request, existing, null);
    }

    // Spreadsheet review reads only the submitted account names in one query.
    @Transactional(noRollbackFor = IllegalArgumentException.class)
    Member validate(Scope scope, EditMember request, Map<String,Member> existing, Set<String> enabledAccounts) {
        var username = required(request.username(), 64, "账号");
        var previous = existing.get(username);
        current(request.version(), previous == null ? 0 : previous.version());
        boolean enabled = request.enabled() == null || request.enabled();
        if (enabledAccounts == null ? !accounts.exists(username) : !enabledAccounts.contains(username))
            throw new IllegalArgumentException("请先邀请并启用平台账号 " + username);
        var role = blank(request.role()).isEmpty() ? "MEMBER" : blank(request.role());
        if (!Set.of("ADMIN", "LEADER", "MANAGER", "MEMBER").contains(role)) throw new IllegalArgumentException("成员角色无效");
        if (username.equals(scope.actor()) && (!enabled || !role.equals("ADMIN")))
            throw new IllegalArgumentException("不能停用或降级自己的管理账号");
        var unit = blank(request.unitId());
        if (role.equals("MANAGER") && unit.isEmpty()) throw new IllegalArgumentException("负责人必须指定主部门或团队");
        var teams = values(request.teamIds(), 30, 64, "兼任部门").stream().filter(id -> !id.equals(unit)).toList();
        if (!scope.knownUnits().contains(unit) || !scope.knownUnits().containsAll(teams)) throw denied();
        var manager = blank(request.manager());
        if (manager.equals(username)) throw new IllegalArgumentException("不能向自己汇报");
        if (!manager.isEmpty() && (!existing.containsKey(manager) || !existing.get(manager).enabled()))
            throw new IllegalArgumentException("请选择已启用的直属上级");
        var chain = new HashSet<>(Set.of(username));
        for (var next = manager; !next.isEmpty() && existing.containsKey(next); next = existing.get(next).manager()) {
            if (!chain.add(next)) throw new IllegalArgumentException("汇报关系不能形成循环");
        }
        if (!enabled && previous != null && jdbc.sql("select count(*) from team_project where tenant_id=? and owner=?")
                .params(scope.tenant(), username).query(Integer.class).single() > 0)
            throw new IllegalStateException("请先移交此成员负责的项目");
        var display = text(request.displayName(), 80, "姓名");
        return new Member(username, display.isBlank() ? username : display, role, unit,
                text(request.position(), 100, "岗位"), values(request.skills(), 30, 40, "技能"),
                manager, enabled, teams, true, request.version() + 1);
    }

    void addReviewedMembers(String tenant, String requestId, List<Member> members) {
        for (var member : members) {
            if (member.version() != 1 || !"MEMBER".equals(member.role()) || !member.enabled()) throw denied();
            saveMember(tenant, member);
        }
        events.emit(tenant, requestId, "tenant", tenant, "ENROLL", Map.of("count", members.size()), List.of());
    }

    void addEmployeeMembers(String tenant,String requestId,List<Member> members,String team) {
        for (var member:members) {
            if (member.version()==1) {
                if (!"MEMBER".equals(member.role()) || !member.enabled()) throw denied();
                saveMember(tenant,member);
            } else {
                // Only append this affiliation. Never replace the primary assignment, role, skills or reporting line.
                if (team.isEmpty() || !member.teamIds().contains(team)) throw denied();
                int updated=jdbc.sql("update team_member set version=version+1 where tenant_id=? and username=? and version=? and enabled=true")
                        .params(tenant,member.username(),member.version()-1).update();
                if (updated!=1) throw new IllegalStateException("成员已变更，请重新核对");
                jdbc.sql("insert into team_affiliation(tenant_id,username,unit_id) values(?,?,?)")
                        .params(tenant,member.username(),team).update();
                history(tenant,"member",member.username(),member.version(),member);
            }
        }
        events.emit(tenant,requestId,"tenant",tenant,"ENROLL",Map.of("count",members.size()),List.of());
    }

    private void saveMember(String tenant, Member member) {
        var user = member.username();
        if (member.version() == 1) {
            jdbc.sql("""
                    insert into team_member(tenant_id,username,display_name,role,unit_id,position_name,manager,enabled,version)
                    values(?,?,?,?,nullif(?,''),?,nullif(?,''),?,1)
                    """).params(tenant, user, member.displayName(), member.role(), member.unitId(), member.position(),
                    member.manager(), member.enabled()).update();
        } else {
            jdbc.sql("""
                    update team_member set display_name=?,role=?,unit_id=nullif(?,''),position_name=?,manager=nullif(?,''),enabled=?,version=?
                    where tenant_id=? and username=?
                    """).params(member.displayName(), member.role(), member.unitId(), member.position(), member.manager(),
                    member.enabled(), member.version(), tenant, user).update();
            jdbc.sql("delete from team_affiliation where tenant_id=? and username=?").params(tenant, user).update();
            jdbc.sql("delete from team_skill where tenant_id=? and username=?").params(tenant, user).update();
        }
        for (String id : member.teamIds())
            jdbc.sql("insert into team_affiliation(tenant_id,username,unit_id) values(?,?,?)").params(tenant, user, id).update();
        for (String skill : member.skills())
            jdbc.sql("insert into team_skill(tenant_id,username,skill) values(?,?,?)").params(tenant, user, skill).update();
        history(tenant, "member", user, member.version(), member);
    }

    boolean managed(String tenant,String id) {
        return !blank(id).isEmpty() && jdbc.sql("""
                select count(*) from team_wetask_binding where tenant_id=? and project_id=? and remote_version is not null
                """).param(tenant).param(id).query(Integer.class).single()>0;
    }

    public Project project(String tenant, EditProject request) {
        confirm(request.confirmed());
        var prior = events.begin(tenant, request.requestId(), request);
        var scope = directory.scope(tenant);
        if (prior != null) return findProject(scope, prior).forScope(scope);
        return prepareProject(tenant,request,true);
    }

    // Validate exactly the same ownership, roster, dates and version at staging, claim and receipt.
    @Transactional(noRollbackFor={IllegalArgumentException.class, IllegalStateException.class, com.finflow.studio.auth.AccessDeniedException.class})
    Project prepareProject(String tenant, EditProject request, boolean commit) {
        confirm(request.confirmed());
        var scope = directory.scope(tenant);
        String unit = blank(request.unitId()), id = blank(request.id());
        scope.requireManage(unit, id);
        var previous = id.isEmpty() ? null : findProject(scope, id);
        current(request.version(), previous == null ? 0 : previous.version());
        var owner = required(request.owner(), 64, "项目负责人");
        var members = new LinkedHashSet<>(values(request.memberIds(), 1000, 64, "项目成员"));
        members.add(owner);
        var oldMembers = previous == null ? Set.<String>of() : Set.copyOf(previous.memberIds());
        var added = new LinkedHashSet<>(members);
        added.removeAll(oldMembers);
        if (!scope.managedUnits().contains(unit)) {
            if (previous == null || !owner.equals(previous.owner()) || !members.equals(oldMembers)) throw denied();
        } else {
            if (previous == null || !owner.equals(previous.owner())) directory.requireMember(tenant, owner, unit, "");
            if (!scope.leader() && !directory.eligibleMembers(tenant, unit, "").containsAll(added)) throw denied();
        }
        var active = jdbc.sql("""
                select m.username from team_member m join user_account a on a.username=m.username
                where m.tenant_id=? and m.enabled=true and a.enabled=true
                """).param(tenant).query(String.class).set();
        if (!active.containsAll(added) || !active.contains(owner)) throw new IllegalArgumentException("请选择已启用的项目成员和负责人");
        var status = blank(request.status()).isEmpty() ? "ACTIVE" : blank(request.status());
        if (!Set.of("PLANNED", "ACTIVE", "PAUSED", "COMPLETED", "ARCHIVED").contains(status))
            throw new IllegalArgumentException("项目状态无效");
        if (request.plannedProgress() < 0 || request.plannedProgress() > 100) throw new IllegalArgumentException("计划进度应为 0 到 100");
        var start = request.startAt();
        var due = request.dueAt();
        if (start != null && due != null && start.isAfter(due)) throw new IllegalArgumentException("项目开始日期不能晚于截止日期");
        var milestones = new ArrayList<Milestone>();
        if (request.milestones() != null) {
            if (request.milestones().size() > 60) throw new IllegalArgumentException("里程碑最多 60 个");
            for (var milestone : request.milestones()) {
                if (milestone == null || milestone.dueAt() == null) throw new IllegalArgumentException("请填写里程碑日期");
                var time = milestone.dueAt();
                if ((start != null && time.isBefore(start)) || (due != null && time.isAfter(due)))
                    throw new IllegalArgumentException("里程碑日期须在项目计划范围内");
                milestones.add(new Milestone(required(milestone.name(), 120, "里程碑名称"), time, milestone.completed()));
            }
        }
        if (id.isEmpty()) id = UUID.randomUUID().toString();
        var project = new Project(id, required(request.name(), 150, "项目名称"), unit, owner,
                text(request.goal(), 2000, "项目目标"), status, List.copyOf(members), start, due, milestones,
                request.plannedProgress(), request.version() + 1, plan(scope,unit,previous,request.plan()));
        if (!commit) return project;
        saveProject(tenant, project);
        if (previous != null && !previous.owner().equals(owner)) added.add(owner);
        events.emit(tenant, request.requestId(), "project", id, previous == null ? "CREATE" : "UPDATE",
                Map.of("version", project.version(), "status", status, "owner", owner), added);
        return directory.projects(tenant, Set.of(id)).getFirst().forScope(scope);
    }

    private static ProjectPlan plan(Scope scope, String unit, Project previous, ProjectPlan input) {
        var prior = previous == null ? new ProjectPlan("","","P2","","",List.of()) : previous.plan();
        if (input == null) return prior;
        String priority = blank(input.priority()).isEmpty() ? "P2" : blank(input.priority());
        if (!priority.matches("P[0-3]")) throw new IllegalArgumentException("项目优先级应为 P0 至 P3");
        List<String> units = prior.unitIds();
        if (input.unitIds() != null) {
            var requested = new TreeSet<>(values(input.unitIds(),100,64,"参与部门"));
            requested.remove(unit);
            if (!scope.managedUnits().containsAll(requested)) throw denied();
            // Managers can only change their slice. Retain other departments, even after an ownership change.
            var editable = prior.unitIds().stream().filter(scope.managedUnits()::contains).toList();
            if (!scope.managedUnits().contains(unit) && !requested.equals(Set.copyOf(editable))) throw denied();
            prior.unitIds().stream().filter(id -> !scope.managedUnits().contains(id)).forEach(requested::add);
            if (requested.size() > 100) throw new IllegalArgumentException("参与部门最多 100 个，请联系组织管理员核对");
            units = List.copyOf(requested);
        }
        return new ProjectPlan(text(input.description(),4000,"项目描述"), text(input.projectType(),60,"项目类型"),
                priority,text(input.riskNotes(),2000,"项目风险"),text(input.acceptance(),2000,"项目验收说明"),units);
    }

    private void saveProject(String tenant, Project project) {
        var id = project.id();
        if (project.version() == 1) {
            jdbc.sql("""
                    insert into team_project(tenant_id,id,name,unit_id,owner,goal,status,start_at,due_at,planned_progress,version)
                    values(?,?,?,nullif(?,''),?,?,?,?,?,?,1)
                    """).params(tenant, id, project.name(), project.unitId(), project.owner(), project.goal(), project.status(),
                    timestamp(project.startAt()), timestamp(project.dueAt()), project.plannedProgress()).update();
        } else {
            jdbc.sql("""
                    update team_project set name=?,owner=?,goal=?,status=?,start_at=?,due_at=?,planned_progress=?,version=?
                    where tenant_id=? and id=?
                    """).params(project.name(), project.owner(), project.goal(), project.status(), timestamp(project.startAt()),
                    timestamp(project.dueAt()), project.plannedProgress(), project.version(), tenant, id).update();
            jdbc.sql("delete from team_milestone where tenant_id=? and project_id=?").params(tenant, id).update();
            jdbc.sql("delete from team_project_member where tenant_id=? and project_id=?").params(tenant, id).update();
        }
        var plan = project.plan();
        jdbc.sql("update team_project set description=?,project_type=?,priority=?,risk_notes=?,acceptance=? where tenant_id=? and id=?")
                .params(plan.description(), plan.projectType(), plan.priority(), plan.riskNotes(), plan.acceptance(), tenant, id).update();
        if (project.version() > 1)
            jdbc.sql("delete from team_project_participant where tenant_id=? and project_id=?").params(tenant, id).update();
        if (!plan.unitIds().isEmpty()) batch.batchUpdate(
                "insert into team_project_participant(tenant_id,project_id,unit_id) values(?,?,?)",
                plan.unitIds(),100,(ps, unit) -> {
                    ps.setString(1, tenant);
                    ps.setString(2, id);
                    ps.setString(3, unit);
                });
        batch.batchUpdate("insert into team_project_member(tenant_id,project_id,username) values(?,?,?)",
                project.memberIds(), 100, (ps, username) -> {
                    ps.setString(1, tenant);
                    ps.setString(2, id);
                    ps.setString(3, username);
                });
        int ordinal = 0;
        for (var milestone : project.milestones())
            jdbc.sql("insert into team_milestone(tenant_id,project_id,ordinal,name,due_at,completed) values(?,?,?,?,?,?)")
                    .params(tenant, id, ordinal++, milestone.name(), timestamp(milestone.dueAt()), milestone.completed()).update();
        history(tenant, "project", id, project.version(), project);
    }

    public record Revision(int version, String actor, Instant effectiveAt, Instant until, Object snapshot) {}
    public record Timeline(List<Revision> items, boolean more) {}

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Timeline timeline(String tenant, String kind, String key, Instant at, int before) {
        admin(tenant);
        if (!Set.of("member","unit","project").contains(kind) || before < 0)
            throw new IllegalArgumentException("请选择查询对象及有效版本");
        String id = required(key,64,"记录编号");
        // Window before date filtering so a past snapshot shows its actual end time.
        var result = batch.query("""
                select * from (
                  select version,actor,effective_at,snapshot,
                         lead(effective_at) over(order by version) as ended_at
                  from team_org_history where tenant_id=? and kind=? and aggregate_id=?
                ) revisions where version<? and effective_at<=?
                order by version desc limit 21
                """, (rs,n) -> {
                    var end = rs.getTimestamp("ended_at");
                    return new Revision(rs.getInt("version"),rs.getString("actor"),rs.getTimestamp("effective_at").toInstant(),
                            end == null ? null : end.toInstant(),json.readTree(rs.getString("snapshot")));
                }, tenant,kind,id,before == 0 ? Integer.MAX_VALUE : before,timestamp(at == null ? Instant.now() : at));
        return new Timeline(result.stream().limit(20).toList(), result.size() > 20);
    }

    private void history(String tenant, String kind, String id, int version, Object snapshot) {
        jdbc.sql("""
                insert into team_org_history(tenant_id,kind,aggregate_id,version,actor,effective_at,snapshot)
                values(?,?,?,?,?,?,?)
                """).params(tenant, kind, id, version, directory.actor(), timestamp(Instant.now()), json.writeValueAsString(snapshot)).update();
    }

    private Scope admin(String tenant) {
        var scope = directory.scope(tenant);
        if (!scope.admin()) throw denied();
        return scope;
    }

    private Map<String,Member> members(String tenant) {
        var all = new HashMap<String,Member>();
        directory.members(tenant, null, Set.of()).forEach(m -> all.put(m.username(), m));
        return all;
    }

    private Project findProject(Scope scope, String id) {
        if (!scope.managedProjects().contains(id)) throw denied();
        return directory.projects(scope.tenant(), Set.of(id)).getFirst();
    }

    private static Unit findUnit(List<Unit> units, String id) {
        return units.stream().filter(u -> u.id().equals(id)).findFirst().orElseThrow(TeamDirectory::denied);
    }

    private static Timestamp timestamp(Instant value) { return value == null ? null : Timestamp.from(value); }

    private static void confirm(boolean confirmed) {
        if (!confirmed) throw new IllegalArgumentException("请核对并确认本次变更");
    }

    private static void current(int provided, int version) {
        if (provided != version) throw new IllegalStateException("资料已更新，请刷新核对后重试");
    }

    private static String required(String value, int max, String name) {
        String text = text(value, max, name);
        if (text.isBlank()) throw new IllegalArgumentException("请填写" + name);
        return text;
    }

    private static String text(String value, int max, String name) {
        String text = blank(value);
        if (text.length() > max || text.indexOf(0) >= 0) throw new IllegalArgumentException(name + "内容无效或超过 " + max + " 字符");
        return text;
    }

    private static List<String> values(List<String> input, int max, int length, String name) {
        if (input == null) return List.of();
        if (input.size() > max) throw new IllegalArgumentException(name + "数量不能超过 " + max);
        return input.stream().map(v -> required(v, length, name)).distinct().sorted().toList();
    }
}
