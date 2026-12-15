package com.finflow.studio.teamops;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

import static com.finflow.studio.teamops.TeamDirectory.*;
import static com.finflow.studio.teamops.TeamOrgService.EditMember;

/** A read-only dry run followed by an explicit, insert-only, ordinary-member enrollment. */
@RestController
@RequestMapping("/api/teamops/{tenant}/members/batch")
public class TeamRosterController {
    public record Row(String username, String displayName, String position, String unitId,
                      List<String> skills, String manager) {
        EditMember asMember() {
            return new EditMember(username,displayName,"MEMBER",unitId,position,skills,manager,
                    true,List.of(),0,null,false);
        }
    }
    public record Draft(List<Row> members) {}
    public record Approval(List<Row> members, String fingerprint, String requestId,
                           @JsonDeserialize(using = TeamDecisions.Confirmation.class) Boolean confirmed) {}
    public record Issue(int index, String message) {}
    public record Preview(List<Issue> issues, String fingerprint, Map<String,String> departments) {}
    public record Receipt(int count) {}
    private record Review(Preview preview, List<Member> ordered) {}

    private final TeamDirectory directory;
    private final TeamOrgService service;
    private final TeamEvents events;
    private final JdbcClient db;
    private final JsonMapper json;

    public TeamRosterController(TeamDirectory directory, TeamOrgService service, TeamEvents events,
                                JdbcClient db, JsonMapper json) {
        this.directory = directory;
        this.service = service;
        this.events = events;
        this.db = db;
        this.json = json;
    }

    @PostMapping("/preview")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Preview preview(@PathVariable String tenant, @RequestBody Draft draft) {
        return review(admin(tenant), draft.members(), false).preview();
    }

    @PostMapping("/confirm")
    @Transactional
    public Receipt confirm(@PathVariable String tenant, @RequestBody Approval approval) {
        if (!Boolean.TRUE.equals(approval.confirmed()) || blank(approval.fingerprint()).isEmpty())
            throw new IllegalArgumentException("请先核对并确认名单");
        checkSize(approval.members());
        String prior = events.begin(tenant, approval.requestId(), approval);
        var scope = admin(tenant);
        if (prior == null) {
            var review = review(scope, approval.members(), true);
            if (!review.preview().issues().isEmpty() || !review.preview().fingerprint().equals(approval.fingerprint()))
                throw new IllegalStateException("名单、部门或账号状态已变化，请重新核对");
            service.addReviewedMembers(tenant, approval.requestId(), review.ordered());
        }
        return new Receipt(approval.members().size());
    }

    private Scope admin(String tenant) {
        var scope = directory.scope(tenant);
        if (!scope.admin()) throw denied();
        return scope;
    }

    private static void checkSize(List<Row> rows) {
        if (rows == null || rows.isEmpty() || rows.size() > 100 || rows.stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("每批需提供 1 至 100 名成员");
    }

    private Review review(Scope scope, List<Row> rows, boolean lock) {
        checkSize(rows);
        var tenant = scope.tenant();
        var existing = new HashMap<String,Member>();
        directory.members(tenant, null, Set.of()).forEach(m -> existing.put(m.username(),m));

        var issues = new ArrayList<Issue>();
        var pending = new LinkedHashMap<String,Integer>();
        var accounts = new HashSet<String>();
        for (int i=0; i<rows.size(); i++) {
            var row = rows.get(i);
            var username = blank(row.username());
            if (!username.matches("[A-Za-z0-9][A-Za-z0-9_.-]{2,63}"))
                issues.add(new Issue(i,"请填写有效的平台账号"));
            else if (existing.containsKey(username))
                issues.add(new Issue(i,"已在组织中，请重新核对名单"));
            else if (!scope.knownUnits().contains(blank(row.unitId())))
                issues.add(new Issue(i,"部门不可用，请重新选择"));
            else if (pending.putIfAbsent(username,i) != null)
                issues.add(new Issue(i,"账号重复"));
            else {
                accounts.add(username);
                if (existing.containsKey(blank(row.manager()))) accounts.add(blank(row.manager()));
            }
        }

        // Never list the account directory. Protect against concurrent account deactivation
        // at commit, locking in a stable order even when different tenants enroll the same users.
        accounts.add(scope.actor());
        Set<String> active = db.sql("""
                select username from user_account where username in (:names) and enabled=true order by username
                """ + (lock ? " for update" : "")).param("names",accounts).query(String.class).set();
        if (!active.contains(scope.actor())) throw denied();
        var ordered = new ArrayList<Member>();
        while (!pending.isEmpty()) {
            int before = pending.size();
            var iterator = pending.entrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                int i = entry.getValue();
                var row = rows.get(i);
                var boss = blank(row.manager());
                if (!entry.getKey().equals(boss) && pending.containsKey(boss)) continue;
                try {
                    if (!boss.isEmpty() && existing.containsKey(boss) && !active.contains(boss))
                        throw new IllegalArgumentException("请核对直属上级账号");
                    var member = service.validate(scope, row.asMember(), existing, active);
                    ordered.add(member);
                    existing.put(member.username(), member);
                } catch (IllegalArgumentException ex) {
                    issues.add(new Issue(i,ex.getMessage()));
                }
                iterator.remove();
            }
            if (before == pending.size()) {
                pending.values().forEach(i -> issues.add(new Issue(i,"汇报关系存在循环，请检查上级账号")));
                break;
            }
        }
        issues.sort(Comparator.comparingInt(Issue::index));
        if (!issues.isEmpty()) return new Review(new Preview(issues, "", Map.of()), List.of());

        var revision = db.sql("select directory_revision from team_tenant where id=?")
                .param(tenant).query(Long.class).single();
        String fingerprint = EnterpriseAgenda.digest(json.writeValueAsString(List.of(tenant,scope.actor(),revision,rows)));
        var units = new HashMap<String,Unit>();
        directory.units(tenant).forEach(unit -> units.put(unit.id(),unit));
        var paths = new HashMap<String,String>();
        for (var member : ordered) {
            var id = member.unitId();
            if (id.isEmpty() || paths.containsKey(id)) continue;
            var names = new ArrayDeque<String>();
            for (var unit = units.get(id); unit != null; unit = units.get(unit.parentId()))
                names.addFirst(unit.name());
            paths.put(id, String.join(" / ", names));
        }
        return new Review(new Preview(List.of(),fingerprint,paths), ordered);
    }
}
