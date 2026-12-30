package com.finflow.studio.teamops;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TaskQuery.instant;
import static com.finflow.studio.teamops.TaskRules.text;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Current assigned work, never an estimate of hours, individual output or spare time.
 * Every count and click-through uses the task service's filters and a fresh management scope.
 * No personal inbox, model trace, private draft or assistant session is a reporting source. */
@RestController
@RequestMapping("/api/teamops/{tenant}/workload")
public class TeamWorkload {
    private final TeamDirectory directory;
    private final TaskQuery tasks;
    private final NamedParameterJdbcTemplate db;
    private final TeamNoticePolicy policy;
    private final TeamStaffing staffing;
    private final ObjectMapper json;

    public TeamWorkload(TeamDirectory directory, TaskQuery tasks, NamedParameterJdbcTemplate db,
                        TeamNoticePolicy policy, TeamStaffing staffing, ObjectMapper json) {
        this.directory = directory;
        this.tasks = tasks;
        this.db = db;
        this.policy = policy;
        this.staffing = staffing;
        this.json = json;
    }

    @ModelAttribute
    void protect(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) throw denied();
    }

    public static class Counts {
        public long open, overdue, blocked, due, submitted, stale, unassigned, ai, aiReview, feedback, risk;

        void add(Facts facts, boolean delegated) {
            open++;
            if (facts.overdue) overdue++;
            if (facts.blocked) blocked++;
            if (facts.due) due++;
            if (facts.submitted) submitted++;
            if (facts.stale) stale++;
            if (facts.unassigned) unassigned++;
            if (delegated) ai++;
            if (delegated && facts.submitted) aiReview++;
            if (facts.feedback) feedback++;
            if (facts.risk) risk++;
        }
    }

    public static final class MemberLoad extends Counts {
        public final String username, displayName;
        public final boolean unavailable, inactive;
        public Instant lastProgressAt;

        MemberLoad(String username, String displayName, boolean unavailable, boolean inactive) {
            this.username = username;
            this.displayName = displayName;
            this.unavailable = unavailable;
            this.inactive = inactive;
        }
    }

    public static final class AgentLoad extends Counts {
        public final String username, name;
        public Instant lastProgressAt;
        AgentLoad(String username, String name) { this.username = username; this.name = name; }
    }

    public record Board(Instant asOf, int dueDays, Counts summary, List<MemberLoad> members, List<AgentLoad> agents) {}
    // Only the current page receives public delegation labels, never other task IDs or private crew state.
    public record Page(Instant asOf, long total, List<TaskModels.Task> items, Map<String,String> participants) {}

    private record Range(TeamDirectory.Scope scope, String unit, String project, Instant now) {}
    private record Agent(String username, String name) {}
    private record Attribution(Agent agent, long version, Instant at) {}
    private record Facts(boolean overdue, boolean blocked, boolean due, boolean submitted,
                         boolean stale, boolean unassigned, boolean feedback, boolean risk) {
        Facts(ResultSet row) throws SQLException {
            this(row.getBoolean("overdue"),row.getBoolean("blocked"),row.getBoolean("is_due"),
                    row.getBoolean("submitted"),row.getBoolean("stale"),row.getBoolean("unassigned"),
                    row.getBoolean("feedback"),row.getBoolean("at_risk"));
        }
    }

    private Range range(String tenant, String unitId, String projectId) {
        var scope = directory.scope(tenant);
        var unit = text(unitId,64,"部门");
        var project = text(projectId,64,"项目");
        if (scope.managedUnits().isEmpty() && scope.managedProjects().isEmpty()) throw denied();
        if (!unit.isEmpty() && !scope.managedUnits().contains("~".equals(unit) ? "" : unit)) throw denied();
        if ("~".equals(project)) {
            if (scope.managedUnits().isEmpty()) throw denied();
        } else if (!project.isEmpty()) {
            if (!scope.managedProjects().contains(project)) throw denied();
            if (!unit.isEmpty() && !units(scope,unit).contains(scope.projectUnits().get(project))) throw denied();
        }
        return new Range(scope,unit,project,Instant.now());
    }

    private Set<String> units(TeamDirectory.Scope scope, String unit) {
        if (unit.isEmpty()) return scope.managedUnits();
        if ("~".equals(unit)) return Set.of("");
        return TeamDirectory.descendants(directory.units(scope.tenant()),unit);
    }

    // Membership alone is not management. Include zero-task staff only in managed
    // units (including team affiliations) or explicitly managed project rosters.
    private Map<String,MemberLoad> roster(Range range, Set<String> unavailable) {
        var scope = range.scope;
        var units = units(scope,range.unit);
        var projects = new HashSet<String>();
        for (String id : scope.managedProjects()) {
            if (!range.project.isEmpty() && !id.equals(range.project)) continue;
            if (range.unit.isEmpty() || units.contains(scope.projectUnits().get(id))) projects.add(id);
        }
        var clauses = new StringJoiner(" or ","(",")");
        var args = new HashMap<String,Object>();
        args.put("tenant",scope.tenant());
        if (scope.leader() && range.unit.isEmpty() && range.project.isEmpty()) {
            clauses.add("1=1");
        } else {
            if ((range.project.isEmpty() || "~".equals(range.project)) && !units.isEmpty()) {
                args.put("units",units);
                clauses.add("coalesce(m.unit_id,'') in (:units)");
                clauses.add("""
                        exists(select 1 from team_affiliation w where w.tenant_id=m.tenant_id and w.username=m.username
                               and w.unit_id in (:units))
                        """);
            }
            if (!projects.isEmpty()) {
                args.put("projects",projects);
                clauses.add("""
                        exists(select 1 from team_project_member p where p.tenant_id=m.tenant_id
                               and p.username=m.username and p.project_id in (:projects))
                        """);
                clauses.add("""
                        exists(select 1 from team_project p where p.tenant_id=m.tenant_id
                               and p.owner=m.username and p.id in (:projects))
                        """);
            }
        }
        var result = new LinkedHashMap<String,MemberLoad>();
        db.query("""
                select m.username,m.display_name from team_member m join user_account u on u.username=m.username
                where m.tenant_id=:tenant and m.enabled=true and u.enabled=true and
                """ + clauses + " order by m.username",args,rs -> {
            String username = rs.getString(1);
            result.put(username,new MemberLoad(username,rs.getString(2),unavailable.contains(username),false));
        });
        return result;
    }

    private static final String CURRENT_ASSIGNMENT = """
            not exists(select 1 from team_activity r where r.tenant_id=t.tenant_id and r.task_id=t.id
                        and r.action in ('ASSIGN','APPROVE_TRANSFER') and r.version>a.version)
            """;

    // A free-form note or client-supplied request id cannot prove delegation. Match the server's
    // event envelope to the exact published activity revision; exclude every previous assignee.
    // The verified label may describe an entire chain and is never split into inferred people.
    private Map<String,Attribution> publicAgents(TaskQuery.Managed work) {
        // Two bounded joins instead of pairing every submission with every historical
        // activity of the same task. No SQL string matching on JSON field order or revisions.
        record Proof(String task, long version, String action) {}
        var proofs = new HashSet<Proof>();
        db.query("""
                select t.id,e.action,e.details from team_task t
                join team_event e on e.tenant_id=t.tenant_id and e.kind='task' and e.aggregate_id=t.id
                   and e.actor=t.owner and e.action in ('CLAIM','SUBMIT') and e.request_id like 'crew:%'
                   and e.details like '%"aiMemberDelegation"%'
                """ + work.where(),work.args(),row -> {
            var event = json.readTree(row.getString("details"));
            var mode = event.path("aiMemberDelegation").asString("");
            if ("REVIEW".equals(mode) || "SUBMIT".equals(mode))
                proofs.add(new Proof(row.getString("id"),event.path("version").asLong(-1),row.getString("action")));
        });
        if (proofs.isEmpty()) return Map.of();
        var result = new HashMap<String,Attribution>();
        db.query("""
                select t.id,t.owner,a.note,a.version,a.action,a.created_at from team_task t
                join team_activity a on a.tenant_id=t.tenant_id and a.task_id=t.id
                    and a.actor=t.owner and a.owner=t.owner and a.action in ('CLAIM','SUBMIT') and a.note like 'AI 成员「%'
                """ + work.where() + " and " + CURRENT_ASSIGNMENT,work.args(),row -> {
            String id = row.getString("id");
            long revision = row.getLong("version");
            if (!proofs.contains(new Proof(id,revision,row.getString("action")))) return;
            String note = row.getString("note");
            int end = note.lastIndexOf("」受负责人委托，");
            if (end <= "AI 成员「".length()) return;
            String label = note.substring("AI 成员「".length(),end);
            var previous = result.get(id);
            if (previous == null || revision > previous.version)
                result.put(id,new Attribution(new Agent(row.getString("owner"),label),revision,instant(row,"created_at")));
        });
        return result;
    }

    private static Instant latest(Instant old, Instant next) {
        return old == null || (next != null && next.isAfter(old)) ? next : old;
    }

    @GetMapping
    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Board board(@PathVariable String tenant, @RequestParam(defaultValue="") String unitId,
                       @RequestParam(defaultValue="") String projectId) {
        var range = range(tenant,unitId,projectId);
        var work = tasks.managedWork(range.scope,range.unit,range.project,"",range.now);
        var unavailable = staffing.unavailable(tenant,range.now);
        var people = roster(range,unavailable);
        var crew = publicAgents(work);
        var agents = new LinkedHashMap<Agent,AgentLoad>();
        var summary = new Counts();
        var f = work.filters();
        // Only compact signals cross the database boundary. In particular a reminder,
        // reassignment or manager instruction never counts as progress by the owner.
        String sql = """
                select t.id,t.owner,(%s) as overdue,(%s) as blocked,(%s) as is_due,(%s) as submitted,
                       (%s) as stale,(%s) as unassigned,(%s) as feedback,(%s) as at_risk,(%s) as inactive,
                       (select max(a.created_at) from team_activity a where a.tenant_id=t.tenant_id
                         and a.task_id=t.id and a.actor=t.owner and a.owner=t.owner
                         and a.action in ('CLAIM','PROGRESS','BLOCK','RESUME','EXTEND','SUBMIT') and %s) as last_progress
                from team_task t
                """.formatted(f.get("OVERDUE"),f.get("BLOCKED"),f.get("DUE"),f.get("SUBMITTED"),f.get("STALE"),
                f.get("UNASSIGNED"),f.get("NEEDS_HELP"),f.get("RISK"),f.get("OWNER_INACTIVE"),CURRENT_ASSIGNMENT);
        db.query(sql + work.where(),work.args(),row -> {
            var facts = new Facts(row);
            String owner = row.getString("owner");
            var delegated = crew.get(row.getString("id"));
            summary.add(facts,delegated != null);
            if (owner.isEmpty()) return;
            var member = people.get(owner);
            if (member == null) {
                // A reassignment may be needed after removal. The task already reveals
                // this login, but it does not grant access to the user's directory entry.
                member = new MemberLoad(owner,owner,false,row.getBoolean("inactive"));
                people.put(owner,member);
            }
            member.add(facts,delegated != null);
            member.lastProgressAt = latest(member.lastProgressAt,instant(row,"last_progress"));
            if (delegated != null) {
                var agent = agents.computeIfAbsent(delegated.agent,key -> new AgentLoad(key.username,key.name));
                agent.add(facts,true);
                agent.lastProgressAt = latest(agent.lastProgressAt,delegated.at);
            }
        });
        return new Board(range.now,policy.dueDays(),summary,List.copyOf(people.values()),List.copyOf(agents.values()));
    }

    private static final Set<String> FILTERS = Set.of("OPEN","OVERDUE","BLOCKED","DUE","SUBMITTED",
            "STALE","UNASSIGNED","NEEDS_HELP","RISK","AI","AI_REVIEW");

    @GetMapping("/tasks")
    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Page tasks(@PathVariable String tenant, @RequestParam(defaultValue="") String unitId,
                      @RequestParam(defaultValue="") String projectId, @RequestParam(defaultValue="") String owner,
                      @RequestParam(defaultValue="") String agent, @RequestParam(defaultValue="OPEN") String filter,
                      @RequestParam(defaultValue="1") int page, @RequestParam(defaultValue="20") int size) {
        var range = range(tenant,unitId,projectId);
        var person = text(owner,64,"负责人");
        var label = text(agent,200,"AI 成员");
        if (page < 1 || size < 1 || size > 100 || !FILTERS.contains(filter)
                || !label.isEmpty() && person.isEmpty()) throw new IllegalArgumentException("请核对任务筛选范围与页码");
        var work = tasks.managedWork(range.scope,range.unit,range.project,person,range.now);
        var f = work.filters();
        boolean byAgent = !label.isEmpty() || filter.equals("AI") || filter.equals("AI_REVIEW");
        String status = filter.equals("AI_REVIEW") ? "SUBMITTED" : filter;
        var where = work.where() + (status.equals("AI") || status.equals("OPEN") ? "" : " and (" + f.get(status) + ")");
        Map<String,Attribution> crew = Map.of();
        if (byAgent) {
            // Intersect before ranking and pagination. An AI-assisted task may still be submitted by its owner.
            crew = publicAgents(new TaskQuery.Managed(where,work.args(),f));
            var selected = crew.entrySet().stream()
                    .filter(item -> label.isEmpty() || item.getValue().agent.name.equals(label))
                    .map(Map.Entry::getKey).toArray();
            if (selected.length == 0) return new Page(range.now,0,List.of(),Map.of());
            // One array parameter even if an organization has tens of thousands of open tasks.
            work.args().put("delegatedIds",new SqlArrayValue("varchar",selected));
            where += " and t.id=any(:delegatedIds)";
        }
        var ids = new ArrayList<String>();
        work.args().put("size",size);
        work.args().put("offset",(page - 1L) * size);
        long[] count = {0};
        db.query("select t.id,count(*) over() from team_task t" + where + " order by case when " + f.get("NEEDS_HELP")
                + " then 0 when " + f.get("OVERDUE") + " then 1 when " + f.get("RISK")
                + " then 2 else 3 end,t.priority,t.due_at nulls last,t.id limit :size offset :offset",work.args(),rs -> {
            ids.add(rs.getString(1));
            count[0] = rs.getLong(2);
        });
        if (ids.isEmpty() && page > 1)
            count[0] = db.queryForObject("select count(*) from team_task t" + where,work.args(),Long.class);
        if (!byAgent && !ids.isEmpty()) {
            var args = new HashMap<>(work.args());
            args.put("shownIds",ids);
            crew = publicAgents(new TaskQuery.Managed(work.where() + " and t.id in (:shownIds)",args,f));
        }
        var participants = new LinkedHashMap<String,String>();
        for (String id : ids) {
            var evidence = crew.get(id);
            if (evidence != null) participants.put(id,evidence.agent.name);
        }
        return new Page(range.now,count[0],tasks.workloadPage(range.scope,work,ids),participants);
    }
}
