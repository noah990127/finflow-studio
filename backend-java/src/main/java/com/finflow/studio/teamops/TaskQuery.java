package com.finflow.studio.teamops;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TaskRules.*;

/** All dimensions, counts, detail reads and inbox authorization start from the same SQL predicate. */
@Component
class TaskQuery {
    private final NamedParameterJdbcTemplate db;
    private final TeamDirectory directory;
    private final TeamNoticePolicy policy;

    TaskQuery(NamedParameterJdbcTemplate db, TeamDirectory directory, TeamNoticePolicy policy) {
        this.db = db;
        this.directory = directory;
        this.policy = policy;
    }

    private static final String OPEN = "t.status not in ('DRAFT','PENDING_CONFIRMATION','ACCEPTED','CANCELLED')";
    private static final String OVERDUE = "(" + OPEN + " and t.due_at<:now)";
    // Completion dates come from the reviewer's action, independently of deadlines and updates.
    private static final String ACCEPTED_DURING = """
            (t.status='ACCEPTED' and exists(select 1 from team_activity a
              where a.tenant_id=t.tenant_id and a.task_id=t.id and a.action='ACCEPT'
                and a.created_at<=:now and %s))
            """;
    private static final String DEPENDENCY = """
            exists(select 1 from team_dependency d join team_task prior_task
               on prior_task.tenant_id=d.tenant_id and prior_task.id=d.depends_on
             where d.tenant_id=t.tenant_id and d.task_id=t.id and prior_task.status<>'ACCEPTED')
            """;
    private static final String COLLAB = """
            exists(select 1 from team_collaborator c
                    where c.tenant_id=t.tenant_id and c.task_id=t.id and c.username=:actor)
            """;
    private static final String STAGE_REVIEW = """
            (t.reviewer=:actor and t.status in ('IN_PROGRESS','RETURNED_FOR_REVISION','BLOCKED','EXTENSION_REQUESTED','SUBMITTED')
              and exists(select 1 from team_stage s where s.tenant_id=t.tenant_id and s.task_id=t.id
                   and s.status='SUBMITTED' and s.submitted_by=t.owner))
            """;
    private static final String MINE = "(t.owner=:actor or " + COLLAB + " or (t.reviewer=:actor and t.status='SUBMITTED') or " + STAGE_REVIEW + ")";
    private static final List<String> RISKS = List.of("BLOCKED","OVERDUE","DUE","STALE","DEPENDENCY",
            "EXTENSION_REQUESTED","REJECTED_CLAIM");

    private static String in(String column, String param, Collection<String> values, Map<String,Object> args) {
        if (values.isEmpty()) return "1=0";
        args.put(param, values);
        return column + " in (:" + param + ")";
    }

    private record Selection(String where, Map<String,Object> args, String manage, Map<String,String> parents) {}

    private Selection authorized(TeamDirectory.Scope scope) {
        var args = new HashMap<String,Object>();
        args.put("actor",scope.actor());
        args.put("tenant",scope.tenant());
        var parents = TeamDirectory.parents(directory.units(scope.tenant()));
        String manage = scope.leader() ? "1=1" : "(" +
                in("t.unit_id","managed",scope.managedUnits(),args) + " or " +
                in("t.project_id","projects",scope.managedProjects(),args) + ")";
        String where = " where t.tenant_id=:tenant";
        if (!scope.leader()) {
            var units = new HashSet<>(TeamDirectory.ancestors(parents,scope.primaryUnit()));
            units.add("");
            db.queryForList("select unit_id from team_affiliation where tenant_id=:tenant and username=:actor",args,String.class)
                    .forEach(id -> units.addAll(TeamDirectory.ancestors(parents,id)));
            var member = "((t.project_id='' and " + in("t.unit_id","units",units,args) + ") or " +
                    in("t.project_id","visible",scope.visibleProjects(),args) + ")";
            where += " and (" + manage + " or (" + member +
                    " and t.status not in ('DRAFT','PENDING_CONFIRMATION')" +
                    " and (t.status<>'CANCELLED' or exists(select 1 from team_activity a where a.tenant_id=t.tenant_id" +
                    " and a.task_id=t.id and a.action='CONFIRM')) and (t.owner=:actor or t.reviewer=:actor or " + COLLAB + ")))";
        }
        return new Selection(where,args,manage,parents);
    }

    Set<String> visibleIds(TeamDirectory.Scope scope, Collection<String> ids) {
        if (ids.isEmpty()) return Set.of();
        var sel = authorized(scope);
        sel.args.put("ids", ids);
        return new HashSet<>(db.queryForList("select t.id from team_task t" + sel.where + " and t.id in (:ids)",sel.args,String.class));
    }

    private Map<String,String> filters(Selection sel, Instant now) {
        var f = new LinkedHashMap<String,String>();
        var args = sel.args();
        var today = now.atZone(policy.zone()).toLocalDate().atStartOfDay(policy.zone());
        args.put("now", Timestamp.from(now));
        args.put("startDay", Timestamp.from(today.toInstant()));
        args.put("yesterday", Timestamp.from(today.minusDays(1).toInstant()));
        args.put("monday", Timestamp.from(today.with(java.time.DayOfWeek.MONDAY).toInstant()));
        args.put("endDay", Timestamp.from(today.plusDays(1).toInstant()));
        args.put("startWeek", Timestamp.from(today.minusDays(6).toInstant()));
        args.put("dueLimit", Timestamp.from(today.plusDays(1L + policy.dueDays()).toInstant()));
        f.put("ALL","1=1");
        f.put("MINE",MINE);
        f.put("OPEN",OPEN);
        for (String status : List.of("PENDING_CONFIRMATION","UNASSIGNED","PENDING_CLAIM","REJECTED_CLAIM",
                "IN_PROGRESS","BLOCKED","EXTENSION_REQUESTED","SUBMITTED","RETURNED_FOR_REVISION","ACCEPTED","CANCELLED"))
            f.put(status,"t.status='" + status + "'");
        f.put("DRAFT","t.status in ('DRAFT','PENDING_CONFIRMATION')");
        f.put("TODAY","(" + OPEN + " and t.due_at>=:startDay and t.due_at<:endDay)");
        f.put("ACCEPTED_TODAY",ACCEPTED_DURING.formatted("a.created_at>=:startDay"));
        f.put("ACCEPTED_YESTERDAY",ACCEPTED_DURING.formatted("a.created_at>=:yesterday and a.created_at<:startDay"));
        f.put("ACCEPTED_THIS_WEEK",ACCEPTED_DURING.formatted("a.created_at>=:monday"));
        f.put("DAILY","(t.updated_at>=:startDay and (" + OPEN + " or t.status='ACCEPTED'))");
        f.put("WEEK","(t.updated_at>=:startWeek and (" + OPEN + " or t.status='ACCEPTED'))");
        f.put("DUE","(" + OPEN + " and t.due_at>=:now and t.due_at<:dueLimit)");
        f.put("OVERDUE",OVERDUE);
        f.put("DEPENDENCY","(" + OPEN + " and " + DEPENDENCY + ")");
        var stale = new StringJoiner(" or ");
        for (int n = 0; n < 4; n++) {
            args.put("age"+n, Timestamp.from(policy.staleBefore("P"+n,now)));
            stale.add("(t.priority='P"+n+"' and t.updated_at<=:age"+n+")");
        }
        f.put("STALE","(t.status in ('PENDING_CLAIM','IN_PROGRESS','BLOCKED','RETURNED_FOR_REVISION') and (" + stale + "))");
        f.put("RISK", RISKS.stream().map(f::get).collect(Collectors.joining(" or ","(",")")));
        // Only instructions after the current blocking event count. A re-opened blocker needs fresh help.
        String guided = """
                exists(select 1 from team_activity g where g.tenant_id=t.tenant_id and g.task_id=t.id
                  and g.action='GUIDANCE' and g.owner=t.owner and g.version > (
                    select max(b.version) from team_activity b where b.tenant_id=t.tenant_id
                    and b.task_id=t.id and b.action in ('BLOCK','ASSIGN')))
                """;
        String support = "(" + sel.manage + " and t.status='BLOCKED' and t.owner<>:actor";
        f.put("NEEDS_HELP",support + " and not " + guided + ")");
        f.put("WAITING_REPLY",support + " and " + guided + ")");
        f.put("MY_RESPONSE","(t.owner=:actor and t.status='BLOCKED' and " + guided + ")");
        f.put("MY_REVIEW","(t.reviewer=:actor and t.status='SUBMITTED')");
        f.put("MY_APPROVAL","(" + sel.manage + " and t.status='EXTENSION_REQUESTED' and t.owner<>:actor)");
        f.put("REASSIGN","(" + sel.manage + " and t.status in ('UNASSIGNED','REJECTED_CLAIM'))");
        f.put("STAGE_REVIEW", STAGE_REVIEW);
        f.put("DELEGATED", "(" + OPEN + " and t.creator=:actor and t.owner<>'' and t.owner<>:actor)");
        f.put("DELEGATED_RISK","(" + f.get("DELEGATED") + " and " + f.get("RISK") + ")");
        f.put("MY_NEXT","(t.owner=:actor and (t.status='PENDING_CLAIM' or (t.status in ('IN_PROGRESS','RETURNED_FOR_REVISION') and not "
                + DEPENDENCY + ")))");
        f.put("PRIORITY", "(" + String.join(" or ", f.get("NEEDS_HELP"), f.get("MY_APPROVAL"),
                f.get("MY_REVIEW"), f.get("REASSIGN"), STAGE_REVIEW) + ")");
        f.put("DECISION","((t.reviewer=:actor and t.status='SUBMITTED') or (" + sel.manage +
                " and (t.status in ('BLOCKED','REJECTED_CLAIM','EXTENSION_REQUESTED','UNASSIGNED') or " + OVERDUE + ")))");
        f.put("DECISION_ELIGIBLE","(t.owner<>'' and (t.owner=:actor or " + sel.manage + ") and t.status in "
                + "('PENDING_CLAIM','IN_PROGRESS','BLOCKED','RETURNED_FOR_REVISION','EXTENSION_REQUESTED','SUBMITTED'))");
        return f;
    }

    static Instant instant(ResultSet rs, String field) throws SQLException {
        var time = rs.getTimestamp(field);
        return time == null ? null : time.toInstant();
    }

    private List<Task> read(TeamDirectory.Scope scope, String where, Map<String,Object> args, Map<String,String> filters) {
        var risks = RISKS.stream().map(k -> ", (" + filters.get(k) + ") as risk_" + k).collect(Collectors.joining());
        var tasks = db.query("select t.*" + risks + " from team_task t" + where, args, (rs,n) -> {
            var t = new Task();
            t.id = rs.getString("id");
            t.title = rs.getString("title");
            t.description = rs.getString("description");
            t.unitId = rs.getString("unit_id");
            t.projectId = rs.getString("project_id");
            t.creator = rs.getString("creator");
            t.owner = rs.getString("owner");
            t.reviewer = rs.getString("reviewer");
            t.parentId = clean(rs.getString("parent_id"));
            t.meetingId = clean(rs.getString("meeting_id"));
            t.segmentId = clean(rs.getString("segment_id"));
            t.sourceType = rs.getString("source_type");
            t.criteria = rs.getString("criteria");
            t.priority = rs.getString("priority");
            t.dueAt = instant(rs,"due_at");
            t.requestedDueAt = instant(rs,"requested_due_at");
            t.updatedAt = instant(rs,"updated_at");
            t.createdAt = instant(rs,"created_at");
            t.status = rs.getString("status");
            t.version = rs.getLong("version");
            t.progress = rs.getInt("progress");
            t.lastNote = rs.getString("last_note");
            for (var risk : RISKS) if (rs.getBoolean("risk_" + risk)) t.risks.add(risk);
            return t;
        });
        if (tasks.isEmpty()) return tasks;
        var index = tasks.stream().collect(Collectors.toMap(t -> t.id, t -> t));
        args.put("batch", index.keySet());
        db.query("select task_id,username from team_collaborator where tenant_id=:tenant and task_id in (:batch)",args,
                rs -> { index.get(rs.getString(1)).collaborators.add(rs.getString(2)); });
        db.query("select task_id,depends_on from team_dependency where tenant_id=:tenant and task_id in (:batch)",args,
                rs -> { index.get(rs.getString(1)).dependencyIds.add(rs.getString(2)); });
        // A dependency or parent is not a grant. Preserve the generic risk flag, never expose an inaccessible id.
        if (!scope.leader()) {
            Set<String> links = new HashSet<>();
            for (var task : tasks) {
                if (!task.parentId.isEmpty()) links.add(task.parentId);
                links.addAll(task.dependencyIds);
            }
            var allowed = visibleIds(scope,links);
            for (var task : tasks) {
                if (!allowed.contains(task.parentId)) task.parentId = "";
                task.dependencyIds.retainAll(allowed);
            }
        }
        tasks.forEach(t -> t.actions = actions(t,scope.actor(),scope.manages(t.unitId,t.projectId)));
        return tasks;
    }

    List<Related> related(TeamDirectory.Scope scope, Task t) {
        var sel = authorized(scope);
        sel.args.put("task",t.id);
        var ids = new HashSet<>(t.dependencyIds);
        ids.add(t.parentId);
        sel.args.put("related",ids);
        return db.query("select t.id,t.title,t.status from team_task t" + sel.where +
                " and (t.parent_id=:task or t.id in (:related)) order by case when t.parent_id=:task then 1 else 0 end, t.created_at desc limit 131",
                sel.args, (rs,n) -> new Related(rs.getString(1),rs.getString(2),rs.getString(3)));
    }

    Task get(TeamDirectory.Scope scope, String id) {
        var sel = authorized(scope);
        sel.args.put("task",id);
        return read(scope,sel.where+" and t.id=:task",sel.args,filters(sel,Instant.now())).stream().findFirst()
                .orElseThrow(TeamDirectory::denied);
    }

    private static String condition(String name, String key, String value, Map<String,Object> args) {
        if (clean(value).isEmpty()) return "";
        args.put(key,value.equals("~") ? "" : value);
        return " and t." + name + "=:" + key;
    }

    private String within(TeamDirectory.Scope scope, Selection sel, String unitId, String projectId, String owner, boolean mine) {
        var args = sel.args;
        String where = sel.where + condition("project_id","project",projectId,args) + condition("owner","owner",owner,args);
        if (!clean(unitId).isEmpty()) {
            var units = "~".equals(unitId) ? Set.of("") : TeamDirectory.descendants(directory.units(scope.tenant()), unitId);
            where += " and " + in("t.unit_id","selectedUnits",units,args);
        }
        if (mine) where += " and " + MINE;
        return where;
    }

    Map<String,Long> activity(TeamDirectory.Scope scope, String unitId, String projectId, String owner,
                              boolean mine, Instant from, Instant to) {
        var sel = authorized(scope);
        var where = within(scope,sel,unitId,projectId,owner,mine);
        sel.args.put("first",Timestamp.from(from));
        sel.args.put("last",Timestamp.from(to));
        var counts = new HashMap<String,Long>();
        db.query("select a.action,count(distinct a.task_id) from team_activity a join team_task t " +
                "on t.tenant_id=a.tenant_id and t.id=a.task_id " + where +
                " and (" + OPEN + " or t.status='ACCEPTED') and a.created_at between :first and :last group by a.action",
                sel.args,rs -> { counts.put(rs.getString(1),rs.getLong(2)); });
        return counts;
    }

    Page list(TeamDirectory.Scope scope, String unitId, String projectId, String owner, String filter,
              String q, boolean mine, int page, int size) {
        if (page < 1 || size < 1 || size > 100) throw new IllegalArgumentException("每页应为 1 至 100 条，页码从 1 开始");
        var sel = authorized(scope);
        var args = sel.args;
        Instant now = Instant.now();
        var f = filters(sel,now);
        if (clean(filter).isEmpty()) filter = "ALL";
        if (!f.containsKey(filter)) throw new IllegalArgumentException("未知任务筛选条件");
        String where = within(scope,sel,unitId,projectId,owner,mine);
        if (!clean(q).isEmpty()) {
            args.put("search",text(q,200,"搜索内容").toLowerCase(Locale.ROOT));
            where += " and (position(:search in lower(t.title))>0 or position(:search in lower(t.description))>0)";
        }
        var counts = new LinkedHashMap<String,Long>();
        var aggregates = f.values().stream().map(x -> "count(case when " + x + " then 1 end)").collect(Collectors.joining(","));
        db.query("select " + aggregates + " from team_task t" + where, args, rs -> {
            int i = 1;
            for (var k : f.keySet()) counts.put(k,rs.getLong(i++));
        });
        var groups = new LinkedHashMap<String,Group>();
        // Carry the unrounded sum through every rollup. Submission completes execution,
        // but never changes the last reported percentage or counts as acceptance.
        db.query("select t.unit_id,t.project_id,t.owner,count(*),count(case when t.status='ACCEPTED' then 1 end),"
                + "count(case when " + f.get("RISK") + " then 1 end),"
                + "count(case when " + OPEN + " or t.status='ACCEPTED' then 1 end),"
                + "sum(case when t.status in ('SUBMITTED','ACCEPTED') then 100 when " + OPEN + " then t.progress else 0 end)"
                + " from team_task t" + where + " group by t.unit_id,t.project_id,t.owner",
                args, rs -> {
            String unit = rs.getString(1);
            if (unit.isEmpty()) merge(groups,"unit","",rs);
            else for (var parent : TeamDirectory.ancestors(sel.parents,unit)) merge(groups,"unit",parent,rs);
            merge(groups,"project",rs.getString(2),rs);
            merge(groups,"owner",rs.getString(3),rs);
        });
        args.put("size",size);
        args.put("offset",(page - 1L) * size);
        var tasks = read(scope,where + " and (" + f.get(filter) + ") order by case when " + f.get("PRIORITY")
                + " then 0 when " + f.get("DECISION") + " then 1 when " + OPEN + " then 2 else 3 end, t.priority,t.due_at nulls last,t.updated_at desc,t.id limit :size offset :offset",args,f);
        return new Page(tasks,counts.get(filter),counts,now,List.copyOf(groups.values()));
    }

    private static void merge(Map<String,Group> groups, String dimension, String key, ResultSet rs) throws SQLException {
        String id = dimension + "/" + key;
        Group old = groups.get(id);
        groups.put(id,new Group(dimension,dimension.equals("unit") ? key : "",dimension.equals("project") ? key : "",
                dimension.equals("owner") ? key : "",rs.getLong(4) + (old == null ? 0 : old.total()),
                rs.getLong(5) + (old == null ? 0 : old.accepted()),rs.getLong(6) + (old == null ? 0 : old.risk()),
                rs.getLong(7) + (old == null ? 0 : old.formal()),rs.getLong(8) + (old == null ? 0 : old.progressSum())));
    }

    TeamToday.Queue focus(TeamDirectory.Scope scope, Instant asOf) {
        var sel = authorized(scope);
        var f = filters(sel,asOf);
        var ranked = new StringBuilder("case ");
        var order = List.of("NEEDS_HELP","MY_APPROVAL","MY_REVIEW","STAGE_REVIEW","REASSIGN",
                "MY_RESPONSE","MY_NEXT","WAITING_REPLY","DELEGATED_RISK","OVERDUE");
        for (int i = 0; i < order.size(); i++) {
            String reason = order.get(i);
            ranked.append("when ");
            if (reason.equals("OVERDUE")) ranked.append(f.get("DECISION")).append(" and ");
            ranked.append(f.get(reason)).append(" then ").append(i).append(" ");
        }
        ranked.append("else 99 end");
        var counts = new HashMap<String,Long>();
        var items = db.query("""
                select ranked.*,sum(case when category<99 then 1 else 0 end) over() as total,
                    sum(delegated) over() as assigned,sum(at_risk) over() as risks from (
                select t.id,t.title,t.owner,t.priority,t.status,t.due_at,t.version,
                """ + ranked + " as category,case when " + f.get("DELEGATED") + " then 1 else 0 end as delegated,"
                + "case when " + f.get("DELEGATED_RISK") + " then 1 else 0 end as at_risk"
                + " from team_task t" + sel.where + " and " + OPEN + """
                ) ranked where category<99 or delegated=1
                order by case when category<5 then 0 when category=99 then 2 else 1 end,
                    priority,due_at nulls last,category,id limit 10
                """,sel.args,(rs,i) -> {
            if (i == 0) for (String key : List.of("total","assigned","risks")) counts.put(key,rs.getLong(key));
            int rank = rs.getInt("category");
            return new TeamToday.Focus(rs.getString("id"),rs.getString("title"),rs.getString("owner"),
                    rs.getString("priority"),rs.getString("status"),instant(rs,"due_at"),
                    rs.getLong("version"),rank == 99 ? "DELEGATED" : order.get(rank));
        });
        return new TeamToday.Queue(items.stream().filter(t -> !t.reason().equals("DELEGATED")).toList(),
                counts.getOrDefault("total",0L),counts.getOrDefault("assigned",0L),
                counts.getOrDefault("risks",0L));
    }

    // Only the latest meaningful change per currently readable task. No notes, quoted
    // messages or people from private upstream tasks enter this projection.
    TeamToday.Changes changes(TeamDirectory.Scope scope, long since, long until, int page) {
        var sel = authorized(scope);
        sel.args.put("since",since);
        sel.args.put("until",until);
        sel.args.put("offset",(page-1L)*20);
        var total = new long[]{0};
        var items = db.query("""
                select newest.*,count(*) over() as total from (
                  select t.id,t.title,t.status,e.actor,e.action,e.created_at,e.change_revision,
                    row_number() over(partition by t.id order by e.change_revision desc,e.id) as rn
                  from team_task t join team_event e on e.tenant_id=t.tenant_id and e.aggregate_id=t.id
                """ + sel.where + """
                  and e.kind='task' and e.change_revision>:since and e.change_revision<=:until and e.actor<>:actor
                  and e.action in ('CONFIRM','ASSIGN','REJECT','CLAIM','PROGRESS','BLOCK','RESUME','EXTEND',
                    'APPROVE_EXTENSION','DENY_EXTENSION','SUBMIT','ACCEPT','RETURN','CANCEL','HANDOVER',
                    'GUIDANCE','STAGE_PLAN','STAGE_SUBMIT','STAGE_VERIFY','STAGE_RETURN','DEPENDENCY_READY')
                ) newest where rn=1 order by change_revision desc,id limit 20 offset :offset
                """,sel.args,(rs,i) -> {
            total[0] = rs.getLong("total");
            return new TeamToday.Change(rs.getString("id"),rs.getString("title"),rs.getString("status"),
                    rs.getString("actor"),rs.getString("action"),instant(rs,"created_at"));
        });
        return new TeamToday.Changes(items,total[0]);
    }

    Map<String,Long> loads(TeamDirectory.Scope scope) {
        var sel = authorized(scope);
        Map<String,Long> result = new HashMap<>();
        db.query("select t.owner,count(*) from team_task t" + sel.where + " and " + OPEN + " group by t.owner",
                sel.args,rs -> { result.put(rs.getString(1),rs.getLong(2)); });
        return result;
    }
}
