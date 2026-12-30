package com.finflow.studio.teamops;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZonedDateTime;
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
    private static final String INACTIVE = """
            not exists (select 1 from team_member tm join user_account ua on ua.username=tm.username
                where tm.tenant_id=t.tenant_id and tm.username=%s and tm.enabled=true and ua.enabled=true)
            """;
    private static final List<String> RISKS = List.of("BLOCKED","OVERDUE","DUE","STALE","DEPENDENCY",
            "EXTENSION_REQUESTED","REJECTED_CLAIM","TRANSFER","OWNER_INACTIVE","TEAM_INACTIVE");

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

    // Drill-down, the accepted-task filter and the brief's event summary must share local-day boundaries.
    static ZonedDateTime reportStart(String filter, ZonedDateTime asOf) {
        var today = asOf.toLocalDate();
        return (switch (filter) {
            case "DAILY" -> today;
            case "WEEK" -> today.minusDays(6);
            case "THIS_WEEK" -> today.with(DayOfWeek.MONDAY);
            default -> throw new IllegalArgumentException("未知简报时间范围");
        }).atStartOfDay(asOf.getZone());
    }

    private Map<String,String> filters(Selection sel, Instant now) {
        return filters(sel,now,null);
    }

    // Expressions used in many filters are evaluated once per authorized task in the
    // PostgreSQL dashboard. Detail reads and H2 use the very same predicates inline.
    private static String fact(Map<String,String> facts, String name, String sql) {
        if (facts == null) return sql;
        facts.put(name,sql);
        return "t.flag_" + name;
    }

    private Map<String,String> filters(Selection sel, Instant now, Map<String,String> facts) {
        var f = new LinkedHashMap<String,String>();
        var args = sel.args();
        var today = reportStart("DAILY",now.atZone(policy.zone()));
        args.put("now", Timestamp.from(now));
        args.put("startDay", Timestamp.from(today.toInstant()));
        args.put("yesterday", Timestamp.from(today.minusDays(1).toInstant()));
        args.put("monday", Timestamp.from(reportStart("THIS_WEEK",today).toInstant()));
        args.put("endDay", Timestamp.from(today.plusDays(1).toInstant()));
        args.put("startWeek", Timestamp.from(reportStart("WEEK",today).toInstant()));
        args.put("dueLimit", Timestamp.from(today.plusDays(1L + policy.dueDays()).toInstant()));
        f.put("ALL","1=1");
        // Skip expanding a repeated predicate in every dashboard count when there is no deputy duty.
        boolean deputy = !db.queryForList("""
                select 1 from team_availability where tenant_id=:tenant and deputy=:actor
                  and starts_at<=:now and ends_at>:now limit 1
                """,args,Integer.class).isEmpty();
        String delegated = deputy ? fact(facts,"deputy","(" + sel.manage + " and " + TeamStaffing.DEPUTY_REVIEW + ")") : "1=0";
        String stage = fact(facts,"stage",STAGE_REVIEW);
        String dependency = fact(facts,"dependency",DEPENDENCY);
        f.put("DEPUTY_REVIEW",delegated);
        f.put("MY_REVIEW","((t.reviewer=:actor and t.status='SUBMITTED') or " + delegated + ")");
        f.put("MINE","(t.owner=:actor or " + COLLAB + " or " + f.get("MY_REVIEW") + " or " + stage + ")");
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
        f.put("THIS_WEEK","(t.updated_at between :monday and :now and (" + OPEN + " or t.status='ACCEPTED'))");
        f.put("WEEK","(t.updated_at>=:startWeek and (" + OPEN + " or t.status='ACCEPTED'))");
        f.put("DUE","(" + OPEN + " and t.due_at>=:now and t.due_at<:dueLimit)");
        f.put("OVERDUE",OVERDUE);
        f.put("DEPENDENCY","(" + OPEN + " and " + dependency + ")");
        var stale = new StringJoiner(" or ");
        for (int n = 0; n < 4; n++) {
            args.put("age"+n, Timestamp.from(policy.staleBefore("P"+n,now)));
            stale.add("(t.priority='P"+n+"' and t.updated_at<=:age"+n+")");
        }
        f.put("STALE","(t.status in ('PENDING_CLAIM','IN_PROGRESS','BLOCKED','RETURNED_FOR_REVISION') and (" + stale + "))");
        f.put("TRANSFER","t.transfer_pending=true");
        f.put("OWNER_INACTIVE",fact(facts,"owner_inactive","(" + sel.manage + " and " + OPEN + " and t.owner<>'' and "
                + INACTIVE.formatted("t.owner") + ")"));
        f.put("TEAM_INACTIVE",fact(facts,"team_inactive","(" + sel.manage + " and " + OPEN + " and (" + INACTIVE.formatted("t.reviewer")
                + " or exists(select 1 from team_collaborator c where c.tenant_id=t.tenant_id and c.task_id=t.id and "
                + INACTIVE.formatted("c.username") + ")))"));
        f.put("RISK", RISKS.stream().map(f::get).collect(Collectors.joining(" or ","(",")")));
        // Only instructions after the current blocking event count. A re-opened blocker needs fresh help.
        String guided = fact(facts,"guided","""
                exists(select 1 from team_activity g where g.tenant_id=t.tenant_id and g.task_id=t.id
                  and g.action='GUIDANCE' and g.owner=t.owner and g.version > (
                    select max(b.version) from team_activity b where b.tenant_id=t.tenant_id
                    and b.task_id=t.id and b.action in ('BLOCK','ASSIGN','APPROVE_TRANSFER')))
                """);
        String support = "(" + sel.manage + " and t.status='BLOCKED' and t.owner<>:actor";
        f.put("NEEDS_HELP",support + " and not " + guided + ")");
        f.put("WAITING_REPLY",support + " and " + guided + ")");
        f.put("MY_RESPONSE","(t.owner=:actor and t.status='BLOCKED' and " + guided + ")");
        f.put("MY_APPROVAL","(" + sel.manage + " and (t.status='EXTENSION_REQUESTED' or t.transfer_pending=true) and t.owner<>:actor)");
        f.put("REASSIGN","((" + sel.manage + " and t.status in ('UNASSIGNED','REJECTED_CLAIM')) or "
                + f.get("OWNER_INACTIVE") + " or " + f.get("TEAM_INACTIVE") + ")");
        f.put("STAGE_REVIEW",stage);
        f.put("DELEGATED", "(" + OPEN + " and t.creator=:actor and t.owner<>'' and t.owner<>:actor)");
        f.put("DELEGATED_RISK","(" + f.get("DELEGATED") + " and " + f.get("RISK") + ")");
        f.put("MY_NEXT","(t.owner=:actor and (t.status='PENDING_CLAIM' or (t.status in ('IN_PROGRESS','RETURNED_FOR_REVISION') and not "
                + dependency + ")))");
        f.put("PRIORITY", "(" + String.join(" or ", f.get("NEEDS_HELP"), f.get("MY_APPROVAL"),
                f.get("MY_REVIEW"), f.get("REASSIGN"), stage) + ")");
        f.put("DECISION","(" + f.get("MY_REVIEW") + " or " + f.get("REASSIGN") + " or " + f.get("MY_APPROVAL") + " or (" + sel.manage +
                " and (t.status in ('BLOCKED','REJECTED_CLAIM','EXTENSION_REQUESTED','UNASSIGNED') or " + OVERDUE + ")))");
        f.put("DECISION_ELIGIBLE","(t.owner<>'' and (t.owner=:actor or " + sel.manage + ") and t.status in "
                + "('PENDING_CLAIM','IN_PROGRESS','BLOCKED','RETURNED_FOR_REVISION','EXTENSION_REQUESTED','SUBMITTED'))");
        return f;
    }

    static Instant instant(ResultSet rs, String field) throws SQLException {
        var time = rs.getTimestamp(field);
        return time == null ? null : time.toInstant();
    }

    // Before this release a RESUME without a note left the old BLOCK reason in last_note.
    // Project the repair for existing tasks too. A later reminder is not an execution update.
    private static final String CURRENT_NOTE = """
            case when t.status in ('IN_PROGRESS','PENDING_CLAIM') and t.last_note<>'' then
              coalesce((select case when prev.action='RESUME' and prev.note='' and prev.reason='' then '%1$s'
                                    when prev.action='APPROVE_TRANSFER' then ''
                                    when prev.action='ASSIGN' and prev.note='' and prev.reason='' then '' end
                        from team_activity prev where prev.tenant_id=t.tenant_id and prev.task_id=t.id
                          and prev.version<=t.version and prev.action not in ('REMIND','GUIDANCE','CLAIM',
                              'REQUEST_TRANSFER','WITHDRAW_TRANSFER','DENY_TRANSFER','DEPENDENCY_READY')
                        order by prev.version desc limit 1),t.last_note)
              else t.last_note end as current_note
            """.formatted(TaskRules.RESUMED);

    private List<Task> read(TeamDirectory.Scope scope, String where, Map<String,Object> args, Map<String,String> filters) {
        var risks = RISKS.stream().map(k -> ", (" + filters.get(k) + ") as risk_" + k).collect(Collectors.joining());
        var tasks = db.query("select t.*, " + CURRENT_NOTE + ", (" + filters.get("DEPUTY_REVIEW") + ") as proxy_review" + risks + " from team_task t" + where, args, (rs,n) -> {
            var t = new Task();
            t.id = rs.getString("id");
            t.transferPending = rs.getBoolean("transfer_pending");
            t.delegatedReview = rs.getBoolean("proxy_review");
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
            t.sourceId = rs.getString("source_id");
            if (t.sourceId.isEmpty()) t.sourceId = t.segmentId.isEmpty() ? t.id : t.segmentId;
            t.plannedStartAt = instant(rs,"planned_start_at");
            t.criteria = rs.getString("criteria");
            t.priority = rs.getString("priority");
            t.dueAt = instant(rs,"due_at");
            t.requestedDueAt = instant(rs,"requested_due_at");
            t.updatedAt = instant(rs,"updated_at");
            t.createdAt = instant(rs,"created_at");
            t.status = rs.getString("status");
            t.version = rs.getLong("version");
            t.progress = rs.getInt("progress");
            t.lastNote = rs.getString("current_note");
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

    // A previously returned task number is not a permanent grant. Recheck the
    // same list filters before returning it to an agent or preparing a change.
    Task agentTask(TeamDirectory.Scope scope,String id,String unit,String project,String owner,boolean mine) {
        var sel=authorized(scope);
        var f=filters(sel,Instant.now());
        sel.args.put("task",id);
        String where=within(scope,sel,unit,project,owner,mine?f.get("MINE"):null);
        return read(scope,where+" and t.id=:task",sel.args,f).stream().findFirst().orElseThrow(TeamDirectory::denied);
    }

    private static String condition(String name, String key, String value, Map<String,Object> args) {
        if (clean(value).isEmpty()) return "";
        args.put(key,value.equals("~") ? "" : value);
        return " and t." + name + "=:" + key;
    }

    private String within(TeamDirectory.Scope scope, Selection sel, String unitId, String projectId, String owner, String personal) {
        var args = sel.args;
        String where = sel.where + condition("project_id","project",projectId,args) + condition("owner","owner",owner,args);
        if (!clean(unitId).isEmpty()) {
            var units = "~".equals(unitId) ? Set.of("") : TeamDirectory.descendants(directory.units(scope.tenant()), unitId);
            where += " and " + in("t.unit_id","selectedUnits",units,args);
        }
        if (personal != null) where += " and " + personal;
        return where;
    }

    // Partition in SQL before taking examples. A stale blocker, or a task accepted
    // yesterday, must not disappear when the first page fills up with new work.
    List<TeamWorkReport.Section> reportSections(TeamDirectory.Scope scope, String unit,String project,String owner,
                                               String filter,boolean mine,Instant asOf,Instant from,Instant until,
                                               TeamDirectory.Directory data) {
        var sel=authorized(scope);
        var f=filters(sel,asOf);
        String where=within(scope,sel,unit,project,owner,mine?f.get("MINE"):null);
        var args=sel.args;
        args.put("first",Timestamp.from(from));
        args.put("horizon",Timestamp.from(until));
        args.put("examples",TeamWorkReport.LIMIT);
        // Reason priority is independent of RECENT activity. Keep missing or
        // inaccessible prerequisite IDs, file paths and user profiles out.
        String reason="case when "+f.get("BLOCKED")+" then '阻塞' when "+f.get("OVERDUE")+" then '已逾期' "+
                "when "+f.get("EXTENSION_REQUESTED")+" then '申请延期' when "+f.get("REJECTED_CLAIM")+" then '拒绝认领' "+
                "when "+f.get("UNASSIGNED")+" then '待分派' when "+f.get("TRANSFER")+" then '申请转派' "+
                "when "+f.get("OWNER_INACTIVE")+" then '负责人已停用' when "+f.get("TEAM_INACTIVE")+" then '协作成员已停用' "+
                "when "+f.get("DEPENDENCY")+" then '依赖未完成' when "+f.get("STALE")+" then '长期未更新' else '' end";
        String accepted=ACCEPTED_DURING.formatted("a.created_at>=:first");
        var members=data.members().stream().collect(Collectors.toMap(TeamDirectory.Member::username,TeamDirectory.Member::displayName));
        var projects=data.projects().stream().collect(Collectors.toMap(TeamDirectory.Project::id,TeamDirectory.Project::name));
        var fmt=java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(policy.zone());
        var groups=new LinkedHashMap<String,TeamWorkReport.Section>();
        // Select only small ranking fields from the whole scope. Fetch text for the chosen examples only.
        db.query("select r.*, " + CURRENT_NOTE + """
                       ,t.title,t.progress,t.owner,t.project_id,a.next_step,a.reason as activity_reason,
                       (select d.note from team_activity d where d.tenant_id=t.tenant_id and d.task_id=t.id
                         and d.action='SUBMIT' and d.version<=t.version order by d.version desc limit 1) as submission
                from (
                  select b.*,count(*) over(partition by bucket) as bucket_count,
                         row_number() over(partition by bucket order by
                           case when bucket in ('HELP','DUE','REVIEW') then priority end,
                           case when bucket in ('HELP','DUE','REVIEW') then due_at end nulls last,
                           updated_at desc,id) as pos
                  from (
                    select c.*,case when finished then 'DONE' when status='ACCEPTED' then ''
                             when status='SUBMITTED' then 'REVIEW' when issue<>'' then 'HELP'
                             when due_at>=:now and due_at<:horizon then 'DUE' when changed then 'ADVANCED'
                             else '' end as bucket
                    from (
                      select t.id,t.priority,t.due_at,t.updated_at,t.status,
                """+" ("+accepted+") as finished, ("+f.get(filter)+") as changed, "+reason+" as issue from team_task t"+
                where+" and ("+OPEN+" or t.status='ACCEPTED')"+"""
                    ) c
                  ) b where bucket<>''
                ) r join team_task t on t.tenant_id=:tenant and t.id=r.id
                left join team_activity a on a.tenant_id=t.tenant_id and a.task_id=t.id and a.version=t.version
                where r.pos<=:examples
                order by case bucket when 'DONE' then 0 when 'HELP' then 1 when 'REVIEW' then 2 when 'DUE' then 3 else 4 end,r.pos
                """,args,rs->{
            String key=rs.getString("bucket");
            var section=groups.get(key);
            if (section==null) {
                var title=switch (key) {
                    case "DONE" -> "本期验收成果";
                    case "HELP" -> "当前风险与协调";
                    case "REVIEW" -> "当前待验收";
                    case "DUE" -> "近期交付安排";
                    default -> "其他本期进展";
                };
                section=new TeamWorkReport.Section(key,title,rs.getLong("bucket_count"),new ArrayList<>());
                groups.put(key,section);
            }
            String who=rs.getString("owner"), pid=rs.getString("project_id");
            String note=rs.getString("current_note");
            if (key.equals("DONE") && !clean(rs.getString("submission")).isEmpty()) note=rs.getString("submission");
            if (clean(note).isEmpty()) note=rs.getString("activity_reason");
            Instant due=instant(rs,"due_at");
            var flag=switch (key) {
                case "HELP" -> rs.getString("issue");
                case "REVIEW" -> due!=null && due.isBefore(asOf)?"已逾期待验收":"待验收";
                case "DUE" -> "即将到期";
                default -> "";
            };
            section.items().add(new TeamWorkReport.Item(rs.getString("id"),rs.getString("title"),
                    who.isEmpty()?"待分派":members.getOrDefault(who,who),pid.isEmpty()?"":projects.getOrDefault(pid,"其他项目"),
                    rs.getString("status"),rs.getString("priority"),rs.getInt("progress"),due==null?"":fmt.format(due),
                    fmt.format(instant(rs,"updated_at")),TeamWorkReport.excerpt(note,180),
                    TeamWorkReport.excerpt(rs.getString("next_step"),120),flag));
        });
        return List.copyOf(groups.values());
    }

    Map<String,Long> activity(TeamDirectory.Scope scope, String unitId, String projectId, String owner,
                              boolean mine, Instant from, Instant to) {
        var sel = authorized(scope);
        var where = within(scope,sel,unitId,projectId,owner,mine ? filters(sel,to).get("MINE") : null);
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
        // Restrict the underlying set as well as its counts and rollups. This is a local association,
        // not a request to enumerate the employee's private upstream directory.
        boolean linked = filter.equals("WETASK");
        if (linked) filter="ALL";
        if (!f.containsKey(filter)) throw new IllegalArgumentException("未知任务筛选条件");
        String where = within(scope,sel,unitId,projectId,owner,mine ? f.get("MINE") : null);
        if (linked) where+=" and exists(select 1 from team_connector_link wl where wl.tenant_id=t.tenant_id and wl.task_id=t.id)";
        if (!clean(q).isEmpty()) {
            args.put("search",text(q,200,"搜索内容").toLowerCase(Locale.ROOT));
            where += " and (position(:search in lower(t.title))>0 or position(:search in lower(t.description))>0)";
        }
        if (Boolean.TRUE.equals(db.getJdbcTemplate().execute((ConnectionCallback<Boolean>) connection ->
                "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())
                        && connection.getMetaData().getDatabaseMajorVersion() >= 12))) {
            return dashboard(scope,sel,where,f,filter,now,page,size);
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
            rollup(groups,sel,rs);
        });
        args.put("size",size);
        args.put("offset",(page - 1L) * size);
        var tasks = read(scope,where + " and (" + f.get(filter) + ") order by case when " + f.get("PRIORITY")
                + " then 0 when " + f.get("DECISION") + " then 1 when " + OPEN + " then 2 else 3 end, t.priority,t.due_at nulls last,t.updated_at desc,t.id limit :size offset :offset",args,f);
        return new Page(tasks,counts.get(filter),counts,now,List.copyOf(groups.values()));
    }

    // Only compact fields enter the shared snapshot. No descriptions, model results or
    // attachments are duplicated while computing counts, rollups and the requested page.
    private Page dashboard(TeamDirectory.Scope scope, Selection sel, String where, Map<String,String> raw,
                           String filter, Instant now, int page, int size) {
        var facts = new LinkedHashMap<String,String>();
        var f = filters(sel,now,facts);
        var columns = facts.entrySet().stream().map(e -> ", (" + e.getValue() + ") as flag_" + e.getKey())
                .collect(Collectors.joining());
        var totals = f.values().stream().map(x -> "count(*) filter (where " + x + ")")
                .collect(Collectors.joining(","));
        var sql = """
                with snapshot as materialized (
                    select t.id,t.tenant_id,t.unit_id,t.project_id,t.owner,t.reviewer,t.creator,t.progress,
                           t.priority,t.due_at,t.status,t.updated_at,t.transfer_pending %s
                    from team_task t %s
                )
                select null,null,null,0,0,0,0,0,array[%s],
                       array(select t.id from snapshot t where %s
                             order by case when %s then 0 when %s then 1 when %s then 2 else 3 end,
                                      t.priority,t.due_at nulls last,t.updated_at desc,t.id limit :size offset :offset)
                from snapshot t
                union all
                select t.unit_id,t.project_id,t.owner,count(*),count(*) filter (where t.status='ACCEPTED'),
                       count(*) filter (where %s),count(*) filter (where %s or t.status='ACCEPTED'),
                       sum(case when t.status in ('SUBMITTED','ACCEPTED') then 100 when %s then t.progress else 0 end),
                       null,null
                from snapshot t group by t.unit_id,t.project_id,t.owner
                """.formatted(columns,where,totals,f.get(filter),f.get("PRIORITY"),f.get("DECISION"),OPEN,
                                f.get("RISK"),OPEN,OPEN);
        var args = sel.args;
        args.put("size",size);
        args.put("offset",(page - 1L) * size);
        var groups = new LinkedHashMap<String,Group>();
        var counts = new LinkedHashMap<String,Long>();
        var ids = new ArrayList<String>();
        db.query(sql,args,rs -> {
            if (rs.getString(1) != null) {
                rollup(groups,sel,rs);
                return;
            }
            var values = (Long[]) rs.getArray(9).getArray();
            int i = 0;
            for (var key : f.keySet()) counts.put(key,values[i++]);
            ids.addAll(Arrays.asList((String[]) rs.getArray(10).getArray()));
        });
        List<Task> tasks = List.of();
        if (!ids.isEmpty()) {
            args.put("pageIds",ids);
            tasks = read(scope,where + " and t.id in (:pageIds)",args,raw);
            var order = new HashMap<String,Integer>();
            for (int i=0; i<ids.size(); i++) order.put(ids.get(i),i);
            tasks.sort(Comparator.comparingInt(t -> order.get(t.id)));
        }
        return new Page(tasks,counts.get(filter),counts,now,List.copyOf(groups.values()));
    }

    private static void rollup(Map<String,Group> groups, Selection sel, ResultSet rs) throws SQLException {
        String unit = rs.getString(1);
        if (unit.isEmpty()) merge(groups,"unit","",rs);
        else for (var parent : TeamDirectory.ancestors(sel.parents,unit)) merge(groups,"unit",parent,rs);
        merge(groups,"project",rs.getString(2),rs);
        merge(groups,"owner",rs.getString(3),rs);
    }

    private static void merge(Map<String,Group> groups, String dimension, String key, ResultSet rs) throws SQLException {
        String id = dimension + "/" + key;
        Group old = groups.get(id);
        groups.put(id,new Group(dimension,dimension.equals("unit") ? key : "",dimension.equals("project") ? key : "",
                dimension.equals("owner") ? key : "",rs.getLong(4) + (old == null ? 0 : old.total()),
                rs.getLong(5) + (old == null ? 0 : old.accepted()),rs.getLong(6) + (old == null ? 0 : old.risk()),
                rs.getLong(7) + (old == null ? 0 : old.formal()),rs.getLong(8) + (old == null ? 0 : old.progressSum())));
    }

    TeamToday.Queue focus(TeamDirectory.Scope scope, Instant asOf, int page) {
        var sel = authorized(scope);
        var f = filters(sel,asOf);
        sel.args.put("offset",(page-1L)*10);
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
                    priority,due_at nulls last,category,id limit 10 offset :offset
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
                    'REQUEST_TRANSFER','APPROVE_TRANSFER','DENY_TRANSFER','WITHDRAW_TRANSFER',
                    'GUIDANCE','STAGE_PLAN','STAGE_SUBMIT','STAGE_VERIFY','STAGE_RETURN','DEPENDENCY_READY')
                ) newest where rn=1 order by change_revision desc,id limit 20 offset :offset
                """,sel.args,(rs,i) -> {
            total[0] = rs.getLong("total");
            return new TeamToday.Change(rs.getString("id"),rs.getString("title"),rs.getString("status"),
                    rs.getString("actor"),rs.getString("action"),instant(rs,"created_at"));
        });
        return new TeamToday.Changes(items,total[0]);
    }

    // Restrict diagnostics to work the caller can coordinate. Do not reveal a private prerequisite.
    TeamToday.FollowUp<TeamFollowThrough.Signal> signals(TeamDirectory.Scope scope, Instant now, int page) {
        if (!scope.leader() && scope.managedProjects().isEmpty() && scope.managedUnits().isEmpty())
            return new TeamToday.FollowUp<>(List.of(),0);
        var s=authorized(scope);
        s.args.put("clock",Timestamp.from(now));
        s.args.put("horizon",Timestamp.from(now.plus(java.time.Duration.ofDays(14))));
        // Rank in the database before paging. A disabled owner in row 2001 must
        // surface ahead of a crowded delivery day in row 1. Count only managed work.
        s.args.put("offset",(page-1L)*10);
        var zone=policy.zone();
        String localDay="cast(t.due_at at time zone :zone as date)";
        if (zone.normalized() instanceof java.time.ZoneOffset offset) {
            // PostgreSQL and Java use opposite signs for textual fixed offsets.
            localDay="cast((t.due_at at time zone 'UTC') + :seconds * interval '1' second as date)";
            s.args.put("seconds",offset.getTotalSeconds());
        } else s.args.put("zone",zone.getId());
        var total=new long[1];
        var rows=db.query("""
                select candidates.*,count(*) over() as signal_count from (
                  select ranked.*,count(*) over(partition by owner,due_day) as deliveries,
                         row_number() over(partition by owner,due_day,urgency order by due_at,id) as sequence_no
                  from (
                    select facts.*,case when not active then 0 when stalled then 1 when absent then 2
                                   when progress-verified>=30 then 3 else 4 end as urgency
                    from (
                select t.id,t.title,t.owner,t.due_at,t.progress,%s as due_day,
                  exists(select 1 from team_availability w where w.tenant_id=t.tenant_id and w.username=t.owner
                    and w.state<>'AVAILABLE' and w.starts_at<=t.due_at and w.ends_at>:clock
                    and (w.starts_at<=:clock or w.ends_at>t.due_at)) as absent,
                  exists(select 1 from team_dependency d join team_task p on p.tenant_id=d.tenant_id and p.id=d.depends_on
                    where d.tenant_id=t.tenant_id and d.task_id=t.id and p.status<>'ACCEPTED'
                    and (p.due_at>=t.due_at or p.status in ('BLOCKED','CANCELLED') or p.due_at<:clock)) as stalled,
                  (select cast(sum(case when v.status='VERIFIED' then v.weight else 0 end) as integer) from team_stage v
                    where v.tenant_id=t.tenant_id and v.task_id=t.id) as verified,
                  exists(select 1 from team_member m join user_account a on a.username=m.username
                    where m.tenant_id=t.tenant_id and m.username=t.owner and m.enabled=true and a.enabled=true) as active
                from team_task t
                """.formatted(localDay)+s.where+" and ("+s.manage+") and "+OPEN+"""
                and t.status<>'SUBMITTED' and t.owner<>'' and t.due_at<=:horizon
                    ) facts
                  ) ranked
                ) candidates
                where urgency<4 or (deliveries>=3 and sequence_no=1)
                order by urgency,due_at,id limit 10 offset :offset
                """,s.args,(r,i)->{
            total[0]=r.getLong("signal_count");
            int priority=r.getInt("urgency");
            String reason=switch (priority) {
                case 0 -> "负责人已停用，需重新指派";
                case 1 -> "前置阻塞或期限冲突，需协调顺序";
                case 2 -> "负责人忙闲安排冲突，需检查接手人";
                case 3 -> "自报 "+r.getInt("progress")+"%，阶段已核验 "+r.getInt("verified")+"%，请核对依据";
                default -> "同日有 "+r.getLong("deliveries")+" 项交付，需核对资源";
            };
            return new TeamFollowThrough.Signal(r.getString("id"),r.getString("title"),r.getString("owner"),reason,priority);
        });
        return new TeamToday.FollowUp<>(rows,total[0]);
    }

    // Report a prerequisite only once, together with the earliest affected task.
    // Apply permission checks on BOTH ends before counting. Otherwise the badge
    // itself could reveal a hidden workstream. No private notes are read.
    TeamToday.FollowUp<TeamToday.Blocker> blockers(TeamDirectory.Scope scope, Instant now, int page) {
        if (!scope.leader() && scope.managedProjects().isEmpty() && scope.managedUnits().isEmpty())
            return new TeamToday.FollowUp<>(List.of(),0);
        var s=authorized(scope);
        s.args.put("clock",Timestamp.from(now));
        s.args.put("horizon",Timestamp.from(now.plus(java.time.Duration.ofDays(14))));
        s.args.put("near",Timestamp.from(now.plus(java.time.Duration.ofDays(2))));
        s.args.put("offset",(page-1L)*5);
        String managed=" from team_task t"+s.where+" and ("+s.manage+")";
        var total=new long[1];
        var rows=db.query("""
                select ranked.*,count(*) over() as groups_found from (
                  select p.*,n.id as first_id,n.title as first_title,n.due_at as first_due,
                    count(*) over(partition by p.id) as waiting,
                    row_number() over(partition by p.id order by n.due_at,n.priority,n.id) as position_no
                  from team_dependency edge
                  join (select t.id,t.title,t.owner,t.reviewer,t.status,t.version,t.due_at,
                          not (%s) as active_owner
                        %s and t.status not in ('ACCEPTED','DRAFT','PENDING_CONFIRMATION')) p on p.id=edge.depends_on
                  join (select t.id,t.title,t.due_at,t.priority
                        %s and %s and t.status<>'SUBMITTED' and t.due_at<=:horizon) n on n.id=edge.task_id
                  where edge.tenant_id=:tenant and
                    (p.status in ('BLOCKED','CANCELLED','REJECTED_CLAIM') or not p.active_owner
                     or p.due_at<:clock or p.due_at>=n.due_at or n.due_at<=:near)
                ) ranked where position_no=1
                order by case when first_due<=:near then 0 else 1 end,waiting desc,first_due,id
                limit 5 offset :offset
                """.formatted(INACTIVE.formatted("t.owner"),managed,managed,OPEN),s.args,(r,i)->{
            total[0]=r.getLong("groups_found");
            var due=instant(r,"due_at");
            var first=instant(r,"first_due");
            String status=r.getString("status");
            boolean active=r.getBoolean("active_owner");
            String reason=switch (status) {
                case "CANCELLED" -> "前置任务已取消，需重新安排依赖";
                case "SUBMITTED" -> "前置成果已提交，等验收";
                case "REJECTED_CLAIM" -> "负责人已拒领，需重新分派";
                default -> !active ? "负责人缺失或不可用，需重新分派" :
                        status.equals("BLOCKED") ? "前置任务遇阻，需协调" :
                        status.equals("EXTENSION_REQUESTED") ? "前置任务申请延期，需核对排期" :
                        due!=null && due.isBefore(now) ? "前置任务已逾期" :
                        due!=null && !due.isBefore(first) ? "前置截止不早于后续截止" :
                        first.isBefore(now) ? "后续任务已逾期，前置仍未验收" : "后续任务两天内到期，前置仍未验收";
            };
            return new TeamToday.Blocker(r.getString("id"),r.getString("title"),r.getString("owner"),
                    r.getString("reviewer"),status,r.getLong("version"),due,active,r.getLong("waiting"),
                    r.getString("first_id"),r.getString("first_title"),first,reason);
        });
        return new TeamToday.FollowUp<>(rows,total[0]);
    }

    Map<String,List<Instant>> bookings(TeamDirectory.Scope scope, Instant from, Instant to) {
        var sel = authorized(scope);
        sel.args.put("since",Timestamp.from(from));
        sel.args.put("untilAt",Timestamp.from(to));
        var result = new HashMap<String,List<Instant>>();
        db.query("select t.owner,t.due_at from team_task t" + sel.where + " and " + OPEN +
                " and t.due_at>=:since and t.due_at<:untilAt",sel.args,rs -> {
            result.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getTimestamp(2).toInstant());
        });
        return result;
    }

    // Only previously accepted work in exactly the selected management scope.
    Map<String,List<String>> experience(TeamDirectory.Scope scope, String unit, String project) {
        scope.requireManage(unit,project);
        var sel = authorized(scope);
        sel.args.put("historyUnit",clean(unit));
        sel.args.put("historyProject",clean(project));
        var result = new HashMap<String,List<String>>();
        db.query("select t.owner,t.title from team_task t" + sel.where +
                " and t.status='ACCEPTED' and t.unit_id=:historyUnit and t.project_id=:historyProject" +
                " order by t.updated_at desc,t.id limit 500",sel.args,rs -> {
            result.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
        });
        return result;
    }

    /** Shared selectors for the manager's roster and drill-down. A personal assignment
     * outside the actor's management scope does not grant access to its team's load. */
    record Managed(String where, Map<String,Object> args, Map<String,String> filters) {}

    Managed managedWork(TeamDirectory.Scope scope, String unit, String project, String owner, Instant now) {
        var sel = authorized(scope);
        var f = filters(sel,now);
        String where = within(scope,sel,unit,project,owner,sel.manage) + " and " + OPEN
                + " and (t.project_id='' or exists(select 1 from team_project wp where wp.tenant_id=t.tenant_id"
                + " and wp.id=t.project_id and coalesce(wp.unit_id,'')=t.unit_id))";
        return new Managed(where,sel.args,f);
    }

    List<Task> workloadPage(TeamDirectory.Scope scope, Managed work, List<String> ids) {
        if (ids.isEmpty()) return List.of();
        work.args.put("workloadPage",ids);
        var tasks = read(scope,work.where + " and t.id in (:workloadPage)",work.args,work.filters);
        var order = new HashMap<String,Integer>();
        for (int i=0;i<ids.size();i++) order.put(ids.get(i),i);
        tasks.sort(Comparator.comparingInt(task -> order.get(task.id)));
        return tasks;
    }

    Map<String,Long> loads(TeamDirectory.Scope scope) {
        var sel = authorized(scope);
        Map<String,Long> result = new HashMap<>();
        db.query("select t.owner,count(*) from team_task t" + sel.where + " and " + OPEN + " group by t.owner",
                sel.args,rs -> { result.put(rs.getString(1),rs.getLong(2)); });
        return result;
    }
}
