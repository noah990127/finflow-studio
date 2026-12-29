package com.finflow.studio.teamops;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TaskRules.required;
import static com.finflow.studio.teamops.TaskRules.text;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** A decision has its own history and never changes assignment, progress or acceptance of its task. */
@RestController
@RequestMapping("/api/teamops/{tenant}/decisions")
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class TeamDecisions {
    public record Option(String title, String impact) {}
    public record Create(String taskId, String decider, String question, List<Option> options,
                         String recommendation, Instant dueAt, String requestId,
                         @JsonDeserialize(using = Confirmation.class) boolean confirmed) {}
    public record Command(String action, @JsonDeserialize(using = WholeNumber.class) int version, String requestId,
                          @JsonDeserialize(using = Confirmation.class) boolean confirmed, String note,
                          @JsonDeserialize(using = WholeNumber.class) Integer choice, String requester, String decider) {}
    public record Item(String id, String taskId, String taskTitle, String taskStatus, String unitId, String projectId,
                       String requester, String decider, String question, List<Option> options, String recommendation,
                       Instant dueAt, String status, Integer choice, String reason, String result, int version,
                       Instant createdAt, Instant updatedAt, List<String> actions, boolean needsHandover) {}
    public record Entry(int version, String actor, String action, String note, Integer choice,
                        String requester, String decider, String status, Instant createdAt) {}
    public record Detail(Item decision, List<Entry> history) {}
    public record Page(List<Item> items, Map<String, Long> counts, long total) {}
    public record Person(String username, String displayName) {}
    public record Candidates(boolean canCreate, List<Person> deciders, List<Person> requesters) {}

    // Do not silently coerce a fraction to a different choice/version, or a number into consent.
    static class WholeNumber extends ValueDeserializer<Integer> {
        @Override public Integer deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT) throw new IllegalArgumentException("版本和选项编号必须是整数");
            return parser.getIntValue();
        }
    }

    static class Confirmation extends ValueDeserializer<Boolean> {
        @Override public Boolean deserialize(JsonParser parser, DeserializationContext context) {
            return parser.getBooleanValue();
        }
    }

    private static final Set<String> ASSIGNED = Set.of("PENDING_CLAIM", "IN_PROGRESS", "BLOCKED",
            "RETURNED_FOR_REVISION", "EXTENSION_REQUESTED", "SUBMITTED");
    private static final Set<String> FINAL = Set.of("CLOSED", "CANCELLED");
    private static final List<String> FILTERS = List.of("TODO", "MINE", "HISTORY", "ALL");
    private final TeamDirectory directory;
    private final TaskQuery tasks;
    private final TeamEvents events;
    private final JdbcClient db;
    private final ObjectMapper json;

    TeamDecisions(TeamDirectory directory, TaskQuery tasks, TeamEvents events, JdbcClient db, ObjectMapper json) {
        this.directory = directory;
        this.tasks = tasks;
        this.events = events;
        this.db = db;
        this.json = json;
    }

    private record Area(String unit, String project) {}
    private record Audience(Set<String> managers, Set<String> members) {
        boolean requester(String username, String owner) {
            return managers.contains(username) || username.equals(owner) && members.contains(username);
        }
    }

    private Audience audience(String tenant, Area area) {
        return new Audience(directory.recipients(tenant, area.unit(), area.project()),
                directory.eligibleMembers(tenant, area.unit(), area.project()));
    }

    private static boolean active(TaskModels.Task task) {
        return !task.owner.isBlank() && ASSIGNED.contains(task.status);
    }

    @GetMapping("/candidates")
    public Candidates candidates(@PathVariable String tenant, @RequestParam String taskId) {
        var scope = directory.scope(tenant);
        var task = tasks.get(scope, required(taskId, 64, "任务"));
        var audience = audience(tenant, new Area(task.unitId, task.projectId));
        if (!audience.requester(scope.actor(), task.owner)) return new Candidates(false, List.of(), List.of());
        var people = new HashSet<>(audience.managers());
        if (audience.members().contains(task.owner)) people.add(task.owner);
        var requesters = db.sql("""
                select username,display_name from team_member where tenant_id=:tenant and username in (:people)
                order by display_name,username
                """).param("tenant", tenant).param("people", people)
                .query((r, i) -> new Person(r.getString(1), r.getString(2))).list();
        var deciders = requesters.stream().filter(person -> audience.managers().contains(person.username())).toList();
        boolean allowed = active(task) && deciders.stream().anyMatch(person -> !person.username().equals(scope.actor()));
        return new Candidates(allowed, deciders, requesters);
    }

    private record Ref(String id, String requester, String decider, String status, String owner,
                       String taskStatus, Area area) {}
    private record Access(Ref ref, List<String> actions, boolean handover, boolean todo) {
        boolean matches(String filter, String actor) {
            return switch (filter) {
                case "TODO" -> todo;
                case "MINE" -> actor.equals(ref.requester());
                case "HISTORY" -> FINAL.contains(ref.status());
                case "ALL" -> true;
                default -> throw new IllegalArgumentException("未知决策筛选条件");
            };
        }
    }

    // Only current managers and a still-authorized requester can read the case. Neither an old
    // notification nor being a task collaborator/reviewer grants access to the decision.
    private static Access access(TeamDirectory.Scope scope, Ref ref, Audience audience) {
        boolean manager = scope.manages(ref.area.unit, ref.area.project);
        boolean requester = scope.actor().equals(ref.requester);
        boolean validRequester = audience.requester(ref.requester, ref.owner);
        if (!manager && !(requester && validRequester)) return null;
        if (FINAL.contains(ref.status)) return new Access(ref, List.of(), false, false);
        if ("CANCELLED".equals(ref.taskStatus)) return new Access(ref, List.of("CANCEL"), false, true);
        if (!validRequester || !audience.managers.contains(ref.decider)) {
            return new Access(ref, manager ? List.of("HANDOVER", "CANCEL") : List.of(), true, manager);
        }
        boolean decider = scope.actor().equals(ref.decider) && manager;
        var actions = new ArrayList<String>();
        switch (ref.status) {
            case "PENDING" -> { if (decider) actions.addAll(List.of("DECIDE", "REQUEST_INFO")); }
            case "NEEDS_INFO" -> { if (requester) actions.add("SUPPLEMENT"); }
            case "DECIDED" -> { if (requester) actions.add("REPORT"); }
            case "IN_REVIEW" -> { if (decider) actions.addAll(List.of("CLOSE", "RETURN")); }
        }
        boolean todo = !actions.isEmpty();
        if (requester && Set.of("PENDING", "NEEDS_INFO").contains(ref.status)) actions.add("CANCEL");
        return new Access(ref, List.copyOf(actions), false, todo);
    }

    private static final String FROM = """
            from team_decision d join team_task t on t.tenant_id=d.tenant_id and t.id=d.task_id
            where d.tenant_id=:tenant
            """;

    // Scan only compact routing metadata for counts and access checks. Load option text and
    // execution reports for the selected page only. Reuse one audience per task scope.
    private List<Access> visible(TeamDirectory.Scope scope, Collection<String> ids, String taskId,
                                 String projectId, String query) {
        return visible(scope,ids,taskId,projectId,query,false);
    }

    // The dashboard is refreshed frequently. Do not materialize closed cases or their audiences.
    private List<Access> visible(TeamDirectory.Scope scope, Collection<String> ids, String taskId,
                                 String projectId, String query, boolean openOnly) {
        var args = new HashMap<String, Object>();
        args.put("tenant", scope.tenant());
        var sql = new StringBuilder("""
                select d.id,d.requester,d.decider,d.status,t.owner,t.status,t.unit_id,t.project_id
                """).append(FROM);
        if (openOnly) sql.append(" and d.status not in ('CLOSED','CANCELLED')");
        if (!scope.leader()) {
            sql.append(" and (d.requester=:actor");
            args.put("actor", scope.actor());
            if (!scope.managedUnits().isEmpty()) {
                sql.append(" or t.unit_id in (:units)");
                args.put("units", scope.managedUnits());
            }
            if (!scope.managedProjects().isEmpty()) {
                sql.append(" or t.project_id in (:projects)");
                args.put("projects", scope.managedProjects());
            }
            sql.append(")");
        }
        if (ids != null) {
            sql.append(" and d.id in (:ids)");
            args.put("ids", ids);
        }
        if (!taskId.isEmpty()) {
            sql.append(" and d.task_id=:task");
            args.put("task", taskId);
        }
        if (!projectId.isEmpty()) {
            sql.append(" and t.project_id=:project");
            args.put("project", projectId);
        }
        if (!query.isEmpty()) {
            sql.append("""
                     and (lower(d.question) like :q escape '!' or lower(t.title) like :q escape '!'
                       or lower(d.recommendation) like :q escape '!' or lower(d.options_json) like :q escape '!'
                       or lower(d.requester) like :q escape '!' or lower(d.decider) like :q escape '!'
                       or exists (select 1 from team_decision_history h where h.tenant_id=d.tenant_id
                                  and h.decision_id=d.id and lower(h.note) like :q escape '!'))
                    """);
            args.put("q", "%" + query.toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%")
                    .replace("_", "!_") + "%");
        }
        sql.append("""
                 order by case when d.status in ('CLOSED','CANCELLED') then 1 else 0 end,
                          case when d.status not in ('CLOSED','CANCELLED') then d.due_at end,
                          d.updated_at desc,d.id
                """);
        var rows = db.sql(sql.toString()).params(args).query((r, i) -> new Ref(r.getString(1), r.getString(2),
                r.getString(3), r.getString(4), r.getString(5), r.getString(6), new Area(r.getString(7), r.getString(8)))).list();
        var audiences = new HashMap<Area, Audience>();
        return rows.stream().map(row -> access(scope, row,
                audiences.computeIfAbsent(row.area, area -> audience(scope.tenant(), area))))
                .filter(Objects::nonNull).toList();
    }

    Page pending(TeamDirectory.Scope scope) {
        var actionable = visible(scope,null,"","","",true).stream().filter(Access::todo).toList();
        return new Page(items(scope.tenant(),actionable.stream().limit(5).toList()),Map.of(),actionable.size());
    }

    public record PersonalItem(String tenantId, String tenantName, String id, String question, Instant dueAt,
                               String status, String taskStatus, boolean needsHandover) {}
    public record PersonalPage(long total, List<PersonalItem> items, long allTotal) {}
    private record Route(String tenant, String tenantName, Instant due, Ref ref, boolean matches) {}

    // Direct responsibilities only. A manager's wider intervention queue stays in the team view.
    // The closed drawer requests a count. Load question text only for the visible five rows.
    PersonalPage personal(String actor, List<String> tenants, int page, String keyword) {
        if (page < 0) throw new IllegalArgumentException("决策页码无效");
        if (tenants.isEmpty()) return new PersonalPage(0,List.of(),0);
        String match = keyword.isEmpty() ? "true" : """
                (position(:term in lower(d.question))>0 or position(:term in lower(o.name))>0
                    or position(:term in lower(t.title))>0 or exists(select 1 from team_project p
                    where p.tenant_id=t.tenant_id and p.id=t.project_id and position(:term in lower(p.name))>0))
                """;
        var query = db.sql("""
                select d.tenant_id,o.name,d.due_at,d.id,d.requester,d.decider,d.status,
                       t.owner,t.status,t.unit_id,t.project_id,%s
                from team_decision d join team_tenant o on o.id=d.tenant_id
                join team_task t on t.tenant_id=d.tenant_id and t.id=d.task_id
                where d.tenant_id in (:tenants) and (d.decider=:actor or d.requester=:actor)
                  and d.status not in ('CLOSED','CANCELLED')
                order by d.due_at,d.updated_at desc,d.tenant_id,d.id
                """.formatted(match)).param("actor",actor).param("tenants",tenants);
        if (!keyword.isEmpty()) query.param("term",keyword);
        var rows = query.query((r,i) -> new Route(r.getString(1),r.getString(2),r.getTimestamp(3).toInstant(),
                        new Ref(r.getString(4),r.getString(5),r.getString(6),r.getString(7),
                                r.getString(8),r.getString(9),new Area(r.getString(10),r.getString(11))),r.getBoolean(12))).list();
        var scopes = new HashMap<String,TeamDirectory.Scope>();
        var audiences = new HashMap<String,Map<Area,Audience>>();
        long total = 0, allTotal = 0, offset = (page - 1L) * 5;
        var result = new ArrayList<PersonalItem>();
        for (var row : rows) {
            var scope = scopes.computeIfAbsent(row.tenant,directory::scope);
            var people = audiences.computeIfAbsent(row.tenant,k -> new HashMap<>())
                    .computeIfAbsent(row.ref.area,a -> audience(row.tenant,a));
            var grant = access(scope,row.ref,people);
            if (grant == null || !grant.todo) continue;
            allTotal++;
            if (!row.matches) continue;
            total++;
            if (page == 0 || total <= offset || result.size() == 5) continue;
            var question = db.sql("select question from team_decision where tenant_id=? and id=?")
                    .params(row.tenant,row.ref.id).query(String.class).single();
            result.add(new PersonalItem(row.tenant,row.tenantName,row.ref.id,question,row.due,
                    row.ref.status,row.ref.taskStatus,grant.handover));
        }
        return new PersonalPage(total,List.copyOf(result),allTotal);
    }

    boolean canRemind(String tenant, String id, String recipient, int version, String action) {
        try (var ignored = com.finflow.studio.auth.ActorContext.bind(recipient)) {
            var current = find(tenant,id);
            return current.version()==version && current.actions().contains(action);
        } catch (com.finflow.studio.auth.AccessDeniedException denied) {
            return false;
        }
    }

    public Set<String> visibleIds(String tenant, Collection<String> ids) {
        if (ids.isEmpty()) return Set.of();
        var result = new HashSet<String>();
        for (var entry : visible(directory.scope(tenant), ids, "", "", "")) result.add(entry.ref.id);
        return result;
    }

    private List<Item> items(String tenant, List<Access> page) {
        if (page.isEmpty()) return List.of();
        var byId = new HashMap<String, Access>();
        page.forEach(a -> byId.put(a.ref.id, a));
        var rows = db.sql("""
                select d.*,t.title,t.status as task_status,t.unit_id,t.project_id
                """ + FROM + " and d.id in (:ids)").param("tenant", tenant).param("ids", byId.keySet())
                .query((r, i) -> {
                    var grant = byId.get(r.getString("id"));
                    return new Item(grant.ref.id, r.getString("task_id"), r.getString("title"), r.getString("task_status"),
                            r.getString("unit_id"), r.getString("project_id"), r.getString("requester"), r.getString("decider"),
                            r.getString("question"), List.of(json.readValue(r.getString("options_json"), Option[].class)),
                            r.getString("recommendation"), r.getTimestamp("due_at").toInstant(), r.getString("status"),
                            r.getObject("choice", Integer.class), r.getString("reason"), r.getString("result_note"),
                            r.getInt("version"), r.getTimestamp("created_at").toInstant(),
                            r.getTimestamp("updated_at").toInstant(), grant.actions, grant.handover);
                }).list();
        var ordered = new HashMap<String, Item>();
        rows.forEach(row -> ordered.put(row.id, row));
        return page.stream().map(a -> ordered.get(a.ref.id)).toList();
    }

    public Page list(String tenant, String filter, String q, String taskId, int page, int size) {
        return list(tenant, filter, q, taskId, "", page, size);
    }

    @GetMapping
    public Page list(@PathVariable String tenant, @RequestParam(defaultValue = "ALL") String filter,
                     @RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "") String taskId,
                     @RequestParam(defaultValue = "") String projectId,
                     @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "30") int size) {
        if (!FILTERS.contains(filter) || page < 1 || size < 1 || size > 100)
            throw new IllegalArgumentException("请检查决策筛选和分页参数");
        var scope = directory.scope(tenant);
        var counts = new LinkedHashMap<String, Long>();
        FILTERS.forEach(name -> counts.put(name, 0L));
        var selected = new ArrayList<Access>();
        long skip = ((long) page - 1) * size;
        for (var row : visible(scope, null, text(taskId, 64, "任务"), text(projectId, 64, "项目"), text(q, 120, "关键词"))) {
            for (String name : FILTERS) if (row.matches(name, scope.actor())) counts.merge(name, 1L, Long::sum);
            if (row.matches(filter, scope.actor()) && skip-- <= 0 && selected.size() < size) selected.add(row);
        }
        return new Page(items(tenant, selected), counts, counts.get(filter));
    }

    private Item find(String tenant, String id) {
        var allowed = visible(directory.scope(tenant), List.of(required(id, 64, "决策编号")), "", "", "");
        if (allowed.isEmpty()) throw denied();
        return items(tenant, allowed).getFirst();
    }

    @GetMapping("/{id}")
    public Detail detail(@PathVariable String tenant, @PathVariable String id) {
        var item = find(tenant, id);
        var history = db.sql("""
                select version,actor,action,note,choice,requester,decider,status,created_at from team_decision_history
                where tenant_id=? and decision_id=? order by version
                """).params(tenant, item.id).query((r, i) -> new Entry(r.getInt(1), r.getString(2), r.getString(3),
                r.getString(4), r.getObject(5, Integer.class), r.getString(6), r.getString(7), r.getString(8),
                r.getTimestamp(9).toInstant())).list();
        return new Detail(item, history);
    }

    private static List<Option> validate(List<Option> input) {
        if (input == null || input.size() < 2 || input.size() > 6)
            throw new IllegalArgumentException("请提供 2 至 6 个方案及其影响");
        var titles = new HashSet<String>();
        var options = new ArrayList<Option>();
        for (var option : input) {
            if (option == null) throw new IllegalArgumentException("请填写方案");
            var title = required(option.title, 120, "方案名称");
            if (!titles.add(title.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException("请勿重复填写相同方案");
            options.add(new Option(title, required(option.impact, 1000, "方案影响")));
        }
        return options;
    }

    @PostMapping
    @Transactional
    public Detail create(@PathVariable String tenant, @RequestBody Create input) {
        if (!input.confirmed) throw new IllegalArgumentException("请确认提请决策");
        var replay = events.begin(tenant, input.requestId, input);
        if (replay != null) return detail(tenant, replay);
        var scope = directory.scope(tenant);
        var task = tasks.get(scope, required(input.taskId, 64, "关联任务"));
        var permitted = audience(tenant, new Area(task.unitId, task.projectId));
        if (!permitted.requester(scope.actor(), task.owner)) throw denied();
        if (!active(task)) throw new IllegalStateException("请选择已派发且尚未结束的任务");
        var decider = required(input.decider, 64, "决策者");
        if (!permitted.managers.contains(decider)) throw denied();
        if (scope.actor().equals(decider)) throw new IllegalArgumentException("请指定其他有管理权的决策者");
        var question = required(input.question, 500, "需要决策的问题");
        var options = validate(input.options);
        var recommendation = required(input.recommendation, 1000, "建议");
        var now = Instant.now();
        if (input.dueAt == null || !input.dueAt.isAfter(now) || input.dueAt.isAfter(Instant.parse("9999-12-31T23:59:59Z")))
            throw new IllegalArgumentException("请填写未来的期望决策时间");
        var id = UUID.randomUUID().toString();
        var timestamp = Timestamp.from(now);
        db.sql("""
                insert into team_decision(tenant_id,id,task_id,requester,decider,question,options_json,recommendation,
                    due_at,status,reason,result_note,version,created_at,updated_at)
                values(?,?,?,?,?,?,?,?,?,'PENDING','','',1,?,?)
                """).params(tenant, id, task.id, scope.actor(), decider, question, json.writeValueAsString(options),
                recommendation, Timestamp.from(input.dueAt), timestamp, timestamp).update();
        var entry = new Entry(1, scope.actor(), "CREATE", "", null, scope.actor(), decider, "PENDING", now);
        return record(tenant, id, task.id, input.requestId, entry);
    }

    private record Update(String id, Command command) {}

    @PostMapping("/{id}/actions")
    @Transactional
    public Detail act(@PathVariable String tenant, @PathVariable String id, @RequestBody Command input) {
        if (!input.confirmed) throw new IllegalArgumentException("请确认本次决策操作");
        var replay = events.begin(tenant, input.requestId, new Update(id, input));
        if (replay != null) return detail(tenant, replay);
        var item = find(tenant, id);
        if (item.version != input.version) throw new IllegalStateException("决策已更新，请刷新后核对");
        if (input.action == null || !item.actions.contains(input.action)) throw denied();
        var note = required(input.note, 2000, "处理说明");
        if (!"DECIDE".equals(input.action) && input.choice != null)
            throw new IllegalArgumentException("仅作出决策时可选择方案");
        if (!"HANDOVER".equals(input.action) && (input.requester != null || input.decider != null))
            throw new IllegalArgumentException("仅交接时可以修改处理人");

        String requester = item.requester, decider = item.decider;
        String reason = item.reason, result = item.result;
        Integer choice = item.choice;
        String status = switch (input.action) {
            case "REQUEST_INFO" -> {
                reason = note;
                yield "NEEDS_INFO";
            }
            case "SUPPLEMENT" -> {
                reason = "";
                yield "PENDING";
            }
            case "DECIDE" -> {
                if (input.choice == null || input.choice < 0 || input.choice >= item.options.size())
                    throw new IllegalArgumentException("请从已有方案中选择一项");
                choice = input.choice;
                reason = note;
                yield "DECIDED";
            }
            case "REPORT" -> {
                result = note;
                yield "IN_REVIEW";
            }
            case "RETURN" -> "DECIDED";
            case "CLOSE" -> "CLOSED";
            case "CANCEL" -> "CANCELLED";
            case "HANDOVER" -> {
                requester = required(input.requester, 64, "接手提请人");
                decider = required(input.decider, 64, "接手决策者");
                if (requester.equals(decider)) throw new IllegalArgumentException("提请人和决策者必须不同");
                var task = tasks.get(directory.scope(tenant), item.taskId);
                var eligible = audience(tenant, new Area(task.unitId, task.projectId));
                if (!eligible.requester(requester, task.owner) || !eligible.managers.contains(decider)) throw denied();
                // The former requester could now be the decider. Do not allow them to approve
                // their own proposal or report without a fresh submission by the new requester.
                if (!requester.equals(item.requester)) {
                    if ("PENDING".equals(item.status)) {
                        reason = "请接手人核对原提请内容，补充确认后再交决策。";
                        yield "NEEDS_INFO";
                    }
                    if ("IN_REVIEW".equals(item.status)) {
                        result = "";
                        yield "DECIDED";
                    }
                }
                yield item.status;
            }
            default -> throw denied();
        };
        var now = Instant.now();
        int changed = db.sql("""
                update team_decision set requester=?,decider=?,status=?,choice=?,reason=?,result_note=?,
                    version=version+1,updated_at=? where tenant_id=? and id=? and version=?
                """).params(requester, decider, status, choice, reason, result, Timestamp.from(now),
                tenant, item.id, item.version).update();
        if (changed != 1) throw new IllegalStateException("决策已更新，请刷新后核对");
        var entry = new Entry(item.version + 1, directory.actor(), input.action, note, input.choice,
                requester, decider, status, now);
        return record(tenant, item.id, item.taskId, input.requestId, entry);
    }

    private Detail record(String tenant, String id, String task, String requestId, Entry entry) {
        db.sql("""
                insert into team_decision_history(tenant_id,decision_id,version,actor,action,note,choice,
                    requester,decider,status,created_at) values(?,?,?,?,?,?,?,?,?,?,?)
                """).params(tenant, id, entry.version, entry.actor, entry.action, entry.note, entry.choice,
                entry.requester, entry.decider, entry.status, Timestamp.from(entry.createdAt)).update();
        events.emit(tenant, requestId, "decision", id, entry.action,
                Map.of("taskId", task, "version", entry.version, "status", entry.status),
                List.of(entry.requester, entry.decider));
        return detail(tenant, id);
    }
}
