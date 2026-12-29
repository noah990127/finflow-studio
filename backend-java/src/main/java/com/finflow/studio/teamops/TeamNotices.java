package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static com.finflow.studio.teamops.TeamSubscriptionScanner.*;

/** A receipt is a pointer, not a grant. Reapply the current resource policy on every read and delivery. */
@Service
public class TeamNotices {
    private static final Set<String> SUBSCRIPTIONS = Set.of(BRIEF, PROGRESS, RISK);
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final TaskService tasks;
    private final TeamMeetings meetings;
    private final TeamDecisions decisions;
    private final JdbcClient db;
    private final TeamSubscriptionScanner subscriptions;
    private final ObjectMapper json;

    public TeamNotices(TeamDirectory directory, TeamEvents events, TaskService tasks,
                       TeamMeetings meetings, TeamDecisions decisions, JdbcClient db,
                       TeamSubscriptionScanner subscriptions, ObjectMapper json) {
        this.subscriptions = subscriptions;
        this.json = json;
        this.directory = directory;
        this.events = events;
        this.tasks = tasks;
        this.meetings = meetings;
        this.decisions = decisions;
        this.db = db;
    }

    public record Item(String id, String kind, String aggregateId, String action, String actor,
                       Instant createdAt, boolean read, String title) {}
    public record Inbox(List<Item> items, int unread, int total) {}
    public record Read(String id, String requestId) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Inbox inbox(String tenant, int page, int size, boolean unreadOnly) {
        if (page < 1 || size < 1 || size > 100) throw new IllegalArgumentException("请检查通知页码和每页数量");
        var prefix = ((long)page - 1) * size;
        class Result {
            final List<Item> items = new ArrayList<>();
            int unread = 0, total = 0;
            void add(List<Item> batch) {
                for (var item : batch) {
                    if (!item.read()) unread++;
                    if (total++ >= prefix && items.size() < size) items.add(item);
                }
            }
        }
        var result = new Result();
        scan(directory.scope(tenant), null, unreadOnly, result::add);
        return new Inbox(result.items, result.unread, result.total);
    }

    @Transactional
    public void read(String tenant, Read request) {
        if (request.id() != null && (request.id().isBlank() || request.id().length() > 64)) {
            throw new IllegalArgumentException("通知编号无效");
        }
        directory.scope(tenant);
        if (events.begin(tenant, request.requestId(), request) != null) return;
        var scope = directory.scope(tenant);
        var now = Instant.now();
        scan(scope, request.id(), request.id() == null, items -> {
            if (items.isEmpty()) return;
            db.sql("""
                    update team_notice set read_at=:now
                    where tenant_id=:tenant and recipient=:recipient and id in (:ids) and read_at is null
                    """).param("tenant", tenant).param("recipient", scope.actor()).param("now", now)
                    .param("ids", items.stream().map(Item::id).toList()).update();
        });
        events.emit(tenant, request.requestId(), "notice", Objects.requireNonNullElse(request.id(), "all"),
                "READ", Map.of(), List.of());
    }

    /** Called by the delivery worker with the original receipt's recipient bound. */
    boolean canDeliver(String tenant, String noticeId) {
        try {
            var visible = new ArrayList<Item>(1);
            scan(directory.scope(tenant), noticeId, true, visible::addAll);
            // Decisions, workflow reviews, coordination replies and private meeting appointments stay in-app.
            return visible.size() == 1 && !Set.of("decision","workflow").contains(visible.getFirst().kind())
                    && !SUBSCRIPTIONS.contains(visible.getFirst().action())
                    && !Set.of("GUIDANCE","DEPUTY").contains(visible.getFirst().action());
        } catch (AccessDeniedException denied) {
            return false;
        }
    }

    // Keyset pagination keeps memory bounded for full, ACL-correct unread counts and mark-all.
    private void scan(TeamDirectory.Scope scope, String id, boolean unreadOnly, Consumer<List<Item>> consumer) {
        scan(scope,id,unreadOnly,null,consumer);
    }

    // Desktop gets only a generic hint. Recheck exact Web visibility and unread flags in bulk.
    boolean needsDesktop(String tenant,List<String> candidates) {
        if (candidates.isEmpty()) return false;
        var visible = new ArrayList<Item>();
        scan(directory.scope(tenant),null,true,candidates,visible::addAll);
        return !visible.isEmpty();
    }

    private void scan(TeamDirectory.Scope scope,String id,boolean unreadOnly,List<String> candidates,Consumer<List<Item>> consumer) {
        final int chunk = 250;
        Item last = null;
        for (;;) {
            var sql = """
                    select n.id,n.created_at,n.read_at,e.actor,e.kind,e.aggregate_id,e.action,e.request_id,
                           case when e.kind='notice' then e.details end as summary,
                           f.project_id as flow_project, f.author as flow_author, f.state as flow_state,
                           coalesce(t.title,m.title,p.name,d.question,f.title,'') as resource_title
                    from team_notice n
                    join team_event e on e.tenant_id=n.tenant_id and e.id=n.event_id
                    left join team_task t on e.kind='task' and e.tenant_id=t.tenant_id and e.aggregate_id=t.id
                    left join team_meeting m on e.kind='meeting' and e.tenant_id=m.tenant_id and e.aggregate_id=m.id
                    left join team_project p on e.kind in ('project','notice') and e.tenant_id=p.tenant_id and e.aggregate_id=p.id
                    left join team_decision d on e.kind='decision' and e.tenant_id=d.tenant_id and e.aggregate_id=d.id
                    left join team_flow_edition f on e.kind='workflow' and e.tenant_id=f.tenant_id and e.aggregate_id=f.id
                    where n.tenant_id=:tenant and n.recipient=:actor
                    """ + (id != null ? " and n.id=:id" : "") + (unreadOnly ? " and n.read_at is null" : "")
                    + (candidates == null ? "" : " and n.id in (:candidates)")
                    + (last == null ? "" : " and (n.created_at<:time or (n.created_at=:time and n.id<:last))")
                    + " order by n.created_at desc,n.id desc limit :chunk";
            var query = db.sql(sql).param("tenant", scope.tenant()).param("actor", scope.actor()).param("chunk", chunk);
            if (id != null) query.param("id", id);
            if (candidates != null) query.param("candidates",candidates);
            if (last != null) query.param("time", last.createdAt()).param("last", last.id());
            var rows = query.query((r, i) -> {
                String kind = r.getString("kind"), action = r.getString("action"), resource = r.getString("resource_title");
                // Stale requests disappear as soon as any reviewer resolves them. The
                // approval outcome remains private to its author while still in the project.
                if ("workflow".equals(kind)) {
                    var project=r.getString("flow_project");
                    boolean visible=project!=null && ("SUBMIT".equals(action)
                            ? "PENDING".equals(r.getString("flow_state")) && scope.managedProjects().contains(project)
                            : scope.actor().equals(r.getString("flow_author")) && scope.inProject(project));
                    if (!visible) kind="hidden";
                }
                String label = title(kind,action,resource);
                if ("notice".equals(kind) && SUBSCRIPTIONS.contains(action)) {
                    var summary = json.readTree(r.getString("summary"));
                    boolean visible = !BRIEF.equals(action)
                            || subscriptions.mapped(scope,r.getString("request_id"),summary.path("grant").asString());
                    if (visible) kind = "project";
                    label = switch (action) {
                        case BRIEF -> "会前简报可查看";
                        case PROGRESS -> summary.path("count").asLong() + " 项任务有进展，其中 "
                                + summary.path("accepted").asLong() + " 项已验收";
                        default -> "新发现 " + summary.path("count").asLong() + " 项任务阻塞或逾期";
                    } + " · " + resource;
                }
                return new Item(r.getString("id"),kind,r.getString("aggregate_id"),action,r.getString("actor"),
                        r.getTimestamp("created_at").toInstant(),r.getTimestamp("read_at") != null,label);
            }).list();
            var taskIds = rows.stream().filter(row -> row.kind().equals("task"))
                    .map(Item::aggregateId).collect(Collectors.toSet());
            var allowed = taskIds.isEmpty() ? Set.<String>of() : tasks.visibleIds(scope.tenant(), taskIds);
            var meetingIds = rows.stream().filter(row -> row.kind().equals("meeting"))
                    .map(Item::aggregateId).collect(Collectors.toSet());
            var meetingAccess = meetingIds.isEmpty() ? Set.<String>of() : meetings.visibleIds(scope.tenant(), meetingIds);
            var decisionIds = rows.stream().filter(row -> row.kind().equals("decision"))
                    .map(Item::aggregateId).collect(Collectors.toSet());
            var decisionAccess = decisionIds.isEmpty() ? Set.<String>of() : decisions.visibleIds(scope.tenant(), decisionIds);
            var visible = rows.stream().filter(row -> switch (row.kind()) {
                case "task" -> allowed.contains(row.aggregateId());
                case "meeting" -> meetingAccess.contains(row.aggregateId());
                case "decision" -> decisionAccess.contains(row.aggregateId());
                case "project" -> SUBSCRIPTIONS.contains(row.action())
                        ? scope.managedProjects().contains(row.aggregateId()) : scope.inProject(row.aggregateId());
                case "workflow" -> true;
                case "member" -> scope.actor().equals(row.aggregateId());
                default -> false;
            }).toList();
            if (id != null && visible.isEmpty()) throw new AccessDeniedException("通知不可访问");
            consumer.accept(visible);
            if (rows.size() < chunk) break;
            last = rows.getLast();
        }
    }

    private static String title(String kind, String action, String resource) {
        var label = switch (kind) {
            case "project" -> action.equals("MILESTONE_OVERDUE") ? "项目里程碑已逾期" : "项目成员或计划已更新";
            case "member" -> "你的组织信息已更新";
            case "workflow" -> switch (action) {
                case "SUBMIT" -> "流程待审核";
                case "APPROVE" -> "流程已发布";
                case "RETURN" -> "流程已退回";
                default -> "流程已撤回";
            };
            case "meeting" -> switch (action) {
                case "DEPUTY" -> "已受托协管会议";
                case "CORRECT" -> "会议纪要已更正";
                default -> "会议纪要已发布";
            };
            case "decision" -> switch (action) {
                case "CREATE" -> "收到决策请求";
                case "DECISION_LATE" -> "已过决策期限，请决策或要求补充";
                case "MATERIAL_LATE" -> "已过决策期限，请补充材料";
                case "REQUEST_INFO" -> "请补充决策材料";
                case "SUPPLEMENT" -> "决策材料已补充";
                case "DECIDE" -> "决策已作出，请反馈执行结果";
                case "REPORT" -> "执行结果待复核";
                case "RETURN" -> "请补充执行结果";
                case "CLOSE" -> "决策已复核完成";
                case "CANCEL" -> "决策请求已撤销";
                case "HANDOVER" -> "决策请求已交接";
                default -> "决策有更新";
            };
            default -> switch (action) {
                case "CREATE", "ASSIGN", "CONFIRM" -> "收到任务安排";
                case "CLAIM" -> "任务已认领";
                case "REJECT" -> "负责人拒绝认领";
                case "PROGRESS" -> "任务有新进展";
                case "BLOCK" -> "任务受阻";
                case "GUIDANCE" -> "收到阻塞协调意见";
                case "STAGE_PLAN" -> "执行计划已确认";
                case "STAGE_SUBMIT" -> "阶段待核验";
                case "STAGE_VERIFY" -> "阶段已核验";
                case "STAGE_RETURN" -> "阶段已退回";
                case "RESUME" -> "任务恢复执行";
                case "EXTEND" -> "申请延期";
                case "REQUEST_TRANSFER" -> "申请转派，请审核";
                case "APPROVE_TRANSFER" -> "工作已转派";
                case "DENY_TRANSFER" -> "转派申请未通过";
                case "WITHDRAW_TRANSFER" -> "已撤回转派申请";
                case "APPROVE_EXTENSION" -> "已批准延期";
                case "DENY_EXTENSION" -> "延期申请未通过";
                case "SUBMIT" -> "已提交验收";
                case "RETURN" -> "请按验收意见修改";
                case "ACCEPT" -> "已通过验收";
                case "CANCEL" -> "任务已取消";
                case "REMIND" -> "请更新任务进展";
                case "DUE_TODAY" -> "任务今天到期";
                case "DUE_1" -> "任务明天到期";
                case "OVERDUE" -> "任务已逾期";
                case "OVERDUE_PROJECT" -> "逾期需项目协调";
                case "OVERDUE_DEPARTMENT" -> "逾期需部门协调";
                case "OVERDUE_CRITICAL" -> "严重逾期，需重点跟进";
                case "STALE" -> "任务较长时间没有更新";
                case "REVIEW_DUE" -> "请及时验收";
                case "BLOCKED_ESCALATION" -> "阻塞待协调";
                case "DEPENDENCY_BLOCKED" -> "前置任务受阻或逾期";
                case "DEPENDENCY_READY" -> "依赖已全部通过验收";
                default -> action.startsWith("DUE_") ? "任务即将到期" : "任务已更新";
            };
        };
        return resource.isBlank() ? label : label + " · " + resource;
    }
}
