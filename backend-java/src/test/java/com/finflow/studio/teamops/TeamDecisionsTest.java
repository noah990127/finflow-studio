package com.finflow.studio.teamops;

import com.finflow.studio.auth.*;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static com.finflow.studio.teamops.TeamDecisions.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:decisions;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.auth.default-username=admin",
        "finflow.storage.root=./target/decision-storage", "finflow.teamops.scan-start-ms=3600000",
        "finflow.teamops.mail-policy="
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TeamDecisionsTest extends TeamDatabaseTest {
    @Autowired TeamDecisions decisions;
    @Autowired TeamInbox inbox;
    @Autowired TeamToday today;
    @Autowired TeamNotices notices;
    @Autowired TeamNoticeScanner scanner;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    @Autowired FixedAccountService accounts;
    @Autowired SessionTokenService tokens;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    private static final List<Option> OPTIONS = List.of(new Option("先试点", "降低上线风险"), new Option("一次上线", "节省一周"));
    private String tenant, dept, project;
    private TaskModels.Task task;
    private ActorContext.Scope admin;

    private static String key() { return UUID.randomUUID().toString(); }

    @BeforeAll void accounts() {
        try (var ignored = ActorContext.bind("admin")) {
            for (var user : List.of("owner", "manager", "peer", "outside"))
                accounts.accept(accounts.invite(user, false).token(), key());
        }
    }

    @BeforeEach void prepare() {
        admin = ActorContext.bind("admin");
        tenant = org.create(new CreateTenant("交付中心", key(), true)).id();
        dept = org.unit(tenant, new EditUnit("", "工程部", "", "DEPARTMENT", 0, key(), true)).id();
        var other = org.unit(tenant, new EditUnit("", "业务部", "", "DEPARTMENT", 0, key(), true)).id();
        member("owner", "MEMBER", dept, 0);
        member("peer", "MEMBER", dept, 0);
        member("manager", "MANAGER", dept, 0);
        member("outside", "MANAGER", other, 0);
        project = org.project(tenant, new EditProject("", "数据平台", dept, "admin", "", "ACTIVE",
                List.of("owner", "peer"), null, null, List.of(), 0, 0, key(), true)).id();
        task = tasks.create(tenant, input(true, "owner")).task();
    }

    @AfterEach void close() { admin.close(); }

    private void member(String user, String role, String unit, int version) {
        org.member(tenant, new EditMember(user, user, role, unit, "", List.of(), "", true, List.of(), version, key(), true));
    }

    private TaskModels.Input input(boolean confirmed, String owner) {
        return new TaskModels.Input("平台上线", "", dept, project, "", List.of(), owner, "admin",
                List.of("peer"), "P2", Instant.now().plusSeconds(86400), "核验日志", "", "", key(), confirmed);
    }

    private Create request(String taskId, String decider) {
        return new Create(taskId, decider, "确定上线节奏", OPTIONS, "先试点验证容量", Instant.now().plusSeconds(3600), key(), true);
    }

    private Item open() {
        try (var ignored = ActorContext.bind("owner")) {
            return decisions.create(tenant, request(task.id, "manager")).decision();
        }
    }

    private Page list(String filter) {
        return decisions.list(tenant, filter, "", "", 1, 10);
    }

    private static Command command(int version, String action, String note) {
        return new Command(action, version, key(), true, note, action.equals("DECIDE") ? 0 : null, null, null);
    }

    private Item act(String id, String actor, int version, String action, String note) {
        try (var ignored = ActorContext.bind(actor)) {
            return decisions.act(tenant, id, command(version, action, note)).decision();
        }
    }

    private List<String> personalIds(String actor) {
        try (var ignored = ActorContext.bind(actor)) {
            var count = inbox.list("ALL",1,1).decisions();
            assertThat(count.items()).isEmpty();
            var ids = new ArrayList<String>();
            for (int page=1;page<=(count.total()+4)/5;page++) {
                var visible = inbox.list("ALL",1,1,page).decisions();
                assertThat(visible.total()).isEqualTo(count.total());
                assertThat(visible.items()).hasSizeLessThanOrEqualTo(5);
                for (var item : visible.items()) {
                    assertThat(item.tenantName()).isEqualTo("交付中心");
                    assertThat(item.question()).isEqualTo("确定上线节奏");
                    ids.add(item.id());
                }
            }
            assertThat(ids).hasSize((int)count.total()).doesNotHaveDuplicates();
            return ids;
        }
    }

    @Test void personalInboxFollowsOnlyCurrentResponsibilitiesAcrossTaskFilters() {
        var id = open().id();
        assertThat(personalIds("manager")).contains(id);
        for (var actor : List.of("admin","owner","outside","peer"))
            assertThat(personalIds(actor)).doesNotContain(id);
        act(id,"manager",1,"REQUEST_INFO","核实影响");
        assertThat(personalIds("manager")).doesNotContain(id);
        assertThat(personalIds("owner")).contains(id);
        act(id,"owner",2,"SUPPLEMENT","十个部门");
        act(id,"manager",3,"DECIDE","同意试点");
        assertThat(personalIds("owner")).contains(id);
        act(id,"owner",4,"REPORT","已执行");
        assertThat(personalIds("manager")).contains(id);
        member("manager","MEMBER",dept,1);
        assertThat(personalIds("manager")).doesNotContain(id);
        assertThat(personalIds("owner")).doesNotContain(id);
        assertThat(list("TODO").items().getFirst().needsHandover()).isTrue();
        assertThatThrownBy(() -> inbox.list("ALL",1,1,-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void decisionPagesNeverDisplaceTasksOrExposeDecisionNotes() {
        var ids = new ArrayList<String>();
        for (int i=0; i<6; i++) ids.add(open().id());
        assertThat(personalIds("manager")).containsAll(ids);
        try (var ignored = ActorContext.bind("manager")) {
            var snapshot = inbox.list("ALL",1,1,1);
            assertThat(snapshot.decisions().items()).hasSize(5);
            assertThat(json.writeValueAsString(snapshot.decisions())).doesNotContain("一次上线","先试点验证容量");
            assertThat(snapshot.total()).isEqualTo(inbox.list("ALL",1,1,2).total());
            var filtered=inbox.search("ALL",1,1,2,"","上线节奏").orElseThrow().decisions();
            assertThat(filtered.total()).isGreaterThanOrEqualTo(6);
            assertThat(filtered.items()).isNotEmpty();
            var hidden=inbox.search("ALL",1,1,1,"","先试点验证容量").orElseThrow().decisions();
            assertThat(hidden.total()).isZero();
            assertThat(hidden.allTotal()).isEqualTo(snapshot.decisions().total());
        }
    }

    @Test void overdueOnlyNudgesTheCurrentActorOnceAndDoesNotMakeADecision() {
        var item = open();
        var later = item.dueAt().plusSeconds(120);
        scanner.scan(tenant, item.dueAt().minusSeconds(1));
        for (int i=0; i<2; i++) scanner.scan(tenant,later);
        try (var ignored = ActorContext.bind("manager")) {
            var late = notices.inbox(tenant,1,50,true).items().stream().filter(n -> n.action().equals("DECISION_LATE")).toList();
            assertThat(late).hasSize(1);
            assertThat(notices.canDeliver(tenant,late.getFirst().id())).isFalse();
        }
        assertThat(decisions.detail(tenant,item.id()).decision().version()).isOne();
        act(item.id(),"manager",1,"REQUEST_INFO","缺少风险评估");
        scanner.scan(tenant,later);
        try (var ignored = ActorContext.bind("owner")) {
            assertThat(notices.inbox(tenant,1,50,true).items()).filteredOn(n -> n.action().equals("MATERIAL_LATE")).hasSize(1);
        }
        act(item.id(),"owner",2,"SUPPLEMENT","可以分阶段恢复");
        act(item.id(),"manager",3,"DECIDE","先处理第一阶段");
        scanner.scan(tenant,later);
        assertThat(db.queryForObject("select count(*) from team_event where tenant_id=? and kind='decision' and actor='@teamops'",
                Integer.class,tenant)).isEqualTo(2);
    }

    @Test void completesWithSupplementReworkAndIndependentReviewWithoutChangingTheTask() {
        var item = open();
        var id = item.id();
        assertThat(item.actions()).containsExactly("CANCEL");
        assertThat(list("TODO").total()).isZero();
        try (var ignored = ActorContext.bind("manager")) {
            assertThat(list("TODO").items()).extracting(Item::id).containsExactly(id);
            var notice = notices.inbox(tenant, 1, 50, true).items().stream()
                    .filter(n -> n.kind().equals("decision")).findFirst().orElseThrow();
            assertThat(notice.aggregateId()).isEqualTo(id);
            assertThat(notice.title()).contains(item.question());
            assertThat(notices.canDeliver(tenant, notice.id())).isFalse();
        }
        var info = act(id, "manager", 1, "REQUEST_INFO", "请补充容量数据");
        assertThat(info.status()).isEqualTo("NEEDS_INFO");
        assertThat(info.reason()).isEqualTo("请补充容量数据");
        try (var ignored = ActorContext.bind("owner")) {
            assertThat(list("TODO").counts()).containsEntry("MINE", 1L).containsEntry("TODO", 1L);
        }
        assertThat(act(id, "owner", 2, "SUPPLEMENT", "已达峰值 95%").reason()).isEmpty();
        var decided = act(id, "manager", 3, "DECIDE", "先验证容量风险");
        assertThat(decided.choice()).isZero();
        assertThat(decided.reason()).isEqualTo("先验证容量风险");
        act(id, "owner", 4, "REPORT", "已完成首轮验证");
        assertThatThrownBy(() -> act(id, "owner", 5, "CLOSE", "自己确认")).isInstanceOf(AccessDeniedException.class);
        act(id, "manager", 5, "RETURN", "请附复测结果");
        act(id, "owner", 6, "REPORT", "复测达标");
        var closed = act(id, "manager", 7, "CLOSE", "核对通过");
        assertThat(closed.status()).isEqualTo("CLOSED");
        assertThat(closed.result()).isEqualTo("复测达标");
        assertThat(closed.actions()).isEmpty();
        assertThat(decisions.detail(tenant, id).history()).extracting(Entry::action).containsExactly(
                "CREATE", "REQUEST_INFO", "SUPPLEMENT", "DECIDE", "REPORT", "RETURN", "REPORT", "CLOSE");
        assertThat(decisions.list(tenant, "HISTORY", "95%", task.id, 1, 1).total()).isOne();
        assertThat(list("HISTORY").counts()).containsEntry("TODO", 0L);
        assertThat(tasks.detail(tenant, task.id).task().version).isEqualTo(task.version);
        assertThat(db.queryForList("select details from team_event where tenant_id=? and aggregate_id=?",
                String.class, tenant, id)).hasSize(8).allSatisfy(raw -> assertThat(raw).doesNotContain("容量", "复测", "上线"));
    }

    @Test void onlyCurrentManagersAndRequesterCanReadAndOnlyAssignedTasksCanStart() {
        var item = open();
        var other = org.create(new CreateTenant("隔离组织", key(), true)).id();
        assertThatThrownBy(() -> decisions.detail(other, item.id())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> decisions.create(other, request(task.id, "manager"))).isInstanceOf(AccessDeniedException.class);
        for (var actor : List.of("outside", "peer")) {
            try (var ignored = ActorContext.bind(actor)) {
                assertThat(list("ALL").total()).isZero();
                assertThatThrownBy(() -> decisions.detail(tenant, item.id())).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> decisions.create(tenant, request(task.id, "manager"))).isInstanceOf(AccessDeniedException.class);
            }
        }
        assertThatThrownBy(() -> decisions.create(tenant, request(task.id, "outside"))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> decisions.create(tenant, request(task.id, "admin"))).isInstanceOf(IllegalArgumentException.class);
        for (var in : List.of(input(false, "owner"), input(true, ""))) {
            var unavailable = tasks.create(tenant, in).task();
            assertThat(decisions.candidates(tenant, unavailable.id).canCreate()).isFalse();
            assertThatThrownBy(() -> decisions.create(tenant, request(unavailable.id, "manager")))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThat(decisions.create(tenant, request(task.id, "manager")).decision().requester()).isEqualTo("admin");
        assertThat(decisions.list(tenant, "ALL", "降低上线风险", task.id, 2, 1).items()).hasSize(1);
        assertThat(decisions.list(tenant, "ALL", "先试点", task.id, project, 1, 1).total()).isEqualTo(2);
        assertThat(decisions.list(tenant, "ALL", "", task.id, key(), 1, 1).total()).isZero();
        assertThat(decisions.list(tenant, "ALL", "%", task.id, 1, 1).total()).isZero();
        assertThat(list("ALL").counts()).containsEntry("MINE", 1L).containsEntry("ALL", 2L);
    }

    @Test void lostManagementRightsHideBothNoticesAndDetailsAndPermitAnAuditedHandover() {
        var id = open().id();
        member("manager", "MEMBER", dept, 1);
        try (var ignored = ActorContext.bind("manager")) {
            assertThat(notices.inbox(tenant, 1, 100, false).items()).noneMatch(n -> n.aggregateId().equals(id));
            assertThatThrownBy(() -> decisions.detail(tenant, id)).isInstanceOf(AccessDeniedException.class);
        }
        assertThatThrownBy(() -> act(id, "manager", 1, "DECIDE", "同意")).isInstanceOf(AccessDeniedException.class);
        var pending = list("TODO").items().getFirst();
        assertThat(pending.needsHandover()).isTrue();
        assertThat(pending.actions()).contains("HANDOVER");
        var invalid = new Command("HANDOVER", 1, key(), true, "无范围", null, "owner", "outside");
        assertThatThrownBy(() -> decisions.act(tenant, id, invalid)).isInstanceOf(AccessDeniedException.class);
        var valid = new Command("HANDOVER", 1, key(), true, "管理员接手", null, "owner", "admin");
        var transferred = decisions.act(tenant, id, valid);
        assertThat(transferred.decision().needsHandover()).isFalse();
        assertThat(transferred.history()).extracting(Entry::decider).containsExactly("manager", "admin");
        assertThat(act(id, "admin", 2, "DECIDE", "试点优先").status()).isEqualTo("DECIDED");
    }

    @Test void reassignmentRevokesTheOriginalRequesterAndNewOwnerNeedsExplicitTransfer() {
        var id = open().id();
        var reassign = json.convertValue(Map.of("action", "ASSIGN", "version", task.version, "owner", "peer",
                "confirmed", true, "requestId", key(), "reason", "轮班"), TaskModels.Command.class);
        tasks.act(tenant, task.id, reassign);
        for (String user : List.of("owner", "peer")) {
            try (var ignored = ActorContext.bind(user)) {
                assertThatThrownBy(() -> decisions.detail(tenant, id)).isInstanceOf(AccessDeniedException.class);
            }
        }
        var transfer = new Command("HANDOVER", 1, key(), true, "轮班交接", null, "peer", "manager");
        assertThat(decisions.act(tenant, id, transfer).decision().status()).isEqualTo("NEEDS_INFO");
        assertThatThrownBy(() -> act(id, "manager", 2, "DECIDE", "批准")).isInstanceOf(AccessDeniedException.class);
        assertThat(act(id, "peer", 2, "CANCEL", "问题已解决").status()).isEqualTo("CANCELLED");
    }

    @Test void formerRequesterCannotReviewTheirOwnReportAfterTakingOverAsDecider() {
        var id = decisions.create(tenant, request(task.id, "manager")).decision().id();
        act(id, "manager", 1, "DECIDE", "降低风险");
        act(id, "admin", 2, "REPORT", "第一轮已完成");
        member("manager", "MEMBER", dept, 1);
        var transfer = new Command("HANDOVER", 3, key(), true, "交由任务负责人反馈", null, "owner", "admin");
        var updated = decisions.act(tenant, id, transfer);
        assertThat(updated.decision().status()).isEqualTo("DECIDED");
        assertThat(updated.decision().result()).isEmpty();
        assertThat(updated.decision().reason()).isEqualTo("降低风险");
        assertThat(updated.history()).extracting(Entry::note).contains("第一轮已完成");
        assertThatThrownBy(() -> act(id, "admin", 4, "CLOSE", "同意")).isInstanceOf(AccessDeniedException.class);
        act(id, "owner", 4, "REPORT", "复查完成");
        assertThat(act(id, "admin", 5, "CLOSE", "同意").status()).isEqualTo("CLOSED");
    }

    @Test void requiresDistinctOptionsWithImpactsRecommendationAndFutureDueTime() {
        var due = Instant.now().plusSeconds(3600);
        for (var input : List.of(
                new Create(task.id, "manager", "问题", OPTIONS.subList(0, 1), "建议", due, key(), true),
                new Create(task.id, "manager", "问题", List.of(OPTIONS.getFirst(), new Option(" 先试点 ", "影响")), "建议", due, key(), true),
                new Create(task.id, "manager", "问题", List.of(OPTIONS.getFirst(), new Option("同时上线", " ")), "建议", due, key(), true),
                new Create(task.id, "manager", "问题", OPTIONS, "", due, key(), true),
                new Create(task.id, "manager", "问题", OPTIONS, "建议", Instant.EPOCH, key(), true))) {
            assertThatThrownBy(() -> decisions.create(tenant, input)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(list("ALL").total()).isZero();
    }

    @Test void cancelledTaskOnlyAllowsEndingOutstandingRequests() {
        var id = open().id();
        act(id, "manager", 1, "DECIDE", "降低风险");
        var cancel = json.convertValue(Map.of("action", "CANCEL", "version", task.version,
                "confirmed", true, "requestId", key(), "reason", "项目停止"), TaskModels.Command.class);
        tasks.act(tenant, task.id, cancel);
        assertThat(list("TODO").items().getFirst().actions()).containsExactly("CANCEL");
        assertThat(today.today(tenant).decisions().getFirst().taskStatus()).isEqualTo("CANCELLED");
        assertThat(personalIds("owner")).contains(id);
        assertThatThrownBy(() -> act(id, "owner", 2, "REPORT", "已完成")).isInstanceOf(AccessDeniedException.class);
        assertThat(act(id, "admin", 2, "CANCEL", "原任务已取消").status()).isEqualTo("CANCELLED");
        assertThat(list("HISTORY").total()).isOne();
        assertThat(list("TODO").total()).isZero();
    }

    @Test void concurrentCreateRetriesAndCompetingChoicesCommitExactlyOnce() throws Exception {
        var input = request(task.id, "manager");
        Callable<String> submit = () -> {
            try (var ignored = ActorContext.bind("owner")) {
                return decisions.create(tenant, input).decision().id();
            }
        };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(submit);
            var second = pool.submit(submit);
            var id = first.get(20, TimeUnit.SECONDS);
            assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(id);
            var a = new Command("DECIDE", 1, key(), true, "先试点", 0, null, null);
            var b = new Command("DECIDE", 1, key(), true, "一次上线", 1, null, null);
            var results = new ArrayList<Command>();
            for (var reply : pool.invokeAll(List.<Callable<Command>>of(() -> compete(id, a), () -> compete(id, b)))) {
                if (reply.get() != null) results.add(reply.get());
            }
            assertThat(results).hasSize(1);
            var winner = results.getFirst();
            try (var ignored = ActorContext.bind("manager")) {
                assertThat(decisions.act(tenant, id, winner).history()).hasSize(2);
                var altered = new Command("DECIDE", 1, winner.requestId(), true, "更改原因", winner.choice(), null, null);
                assertThatThrownBy(() -> decisions.act(tenant, id, altered)).isInstanceOf(IllegalStateException.class);
            }
            assertThat(list("ALL").total()).isOne();
            assertThat(decisions.detail(tenant, id).decision().choice()).isEqualTo(winner.choice());
        }
    }

    private Command compete(String id, Command command) {
        try (var ignored = ActorContext.bind("manager")) {
            decisions.act(tenant, id, command);
            return command;
        } catch (IllegalStateException conflict) {
            return null;
        }
    }

    @Test void httpRequiresLoginAndRejectsInvalidChoicesAndUnconfirmedActions() throws Exception {
        var path = "/api/teamops/" + tenant + "/decisions";
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        var owner = new Cookie(AuthController.COOKIE_NAME, tokens.issue("owner"));
        mvc.perform(get(path + "/candidates").cookie(owner).param("taskId", task.id)).andExpect(status().isOk());
        var create = mvc.perform(post(path).cookie(owner).contentType("application/json")
                .content(json.writeValueAsString(request(task.id, "manager")))).andExpect(status().isOk()).andReturn();
        var id = json.readTree(create.getResponse().getContentAsByteArray()).path("decision").path("id").asString();
        var manager = new Cookie(AuthController.COOKIE_NAME, tokens.issue("manager"));
        var found = mvc.perform(get(path).cookie(manager).param("filter", "TODO").param("projectId", project))
                .andExpect(status().isOk()).andReturn();
        assertThat(json.readTree(found.getResponse().getContentAsByteArray()).path("items").path(0).path("id").asString())
                .isEqualTo(id);
        for (var choice : List.of("-1", "2", "0.5", "null", "\"0\"")) {
            var body = """
                    {"action":"DECIDE","version":1,"requestId":"invalid","confirmed":true,"note":"审批","choice":%s}
                    """.formatted(choice);
            mvc.perform(post(path + "/" + id + "/actions").cookie(manager).contentType("application/json")
                    .content(body)).andExpect(status().isBadRequest());
        }
        for (var fields : List.of("\"version\":1.5,\"confirmed\":true", "\"version\":1,\"confirmed\":1",
                "\"version\":1,\"confirmed\":\"true\"")) {
            var body = """
                    {"action":"DECIDE","requestId":"invalid","note":"审批","choice":0,%s}
                    """.formatted(fields);
            mvc.perform(post(path + "/" + id + "/actions").cookie(manager).contentType("application/json")
                    .content(body)).andExpect(status().isBadRequest());
        }
        var unconfirmed = new Command("DECIDE", 1, key(), false, "未确认", 0, null, null);
        assertThatThrownBy(() -> decisions.act(tenant, id, unconfirmed)).isInstanceOf(IllegalArgumentException.class);
        assertThat(decisions.detail(tenant, id).decision().version()).isOne();
    }
}
