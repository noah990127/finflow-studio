package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.*;
import static com.finflow.studio.teamops.TeamOrgService.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:team-inbox;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.storage.root=${java.io.tmpdir}/team-inbox",
        "finflow.teamops.scan-start-ms=3600000", "finflow.teamops.mail-policy="
})
class TeamNoticeIntegrationTest extends TeamDatabaseTest {
    @Autowired TeamNoticeScanner scanner;
    @Autowired TeamNotices notices;
    @Autowired FixedAccountService accounts;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    @Autowired JdbcClient db;
    @Autowired JsonMapper json;

    private static String id() { return UUID.randomUUID().toString(); }
    private final String recipient = "user-" + id();
    private final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    private String tenant;
    private TaskModels.Task task;
    private String notice;

    @BeforeEach void assignment() {
        try (var ignored = ActorContext.bind("default")) {
            accounts.accept(accounts.invite(recipient, false).token(), id());
            tenant = org.create(new CreateTenant("交付部门", id(), true)).id();
            org.member(tenant, new EditMember(recipient, "项目成员", "MEMBER", "", "", List.of(),
                    "default", true, List.of(), 0, id(), true));
            try (var user = ActorContext.bind(recipient)) {
                notices.read(tenant, new TeamNotices.Read(null, id()));
            }
            var input = new TaskModels.Input("年度预算调整", "", "", "", "", List.of(), recipient,
                    "default", List.of(), "P2", now.plus(Duration.ofDays(3)), "交付预算表", "", "", id(), true);
            task = tasks.create(tenant, input).task();
            assertThat(tasks.create(tenant, input).task().id).isEqualTo(task.id);
        }
        try (var ignored = ActorContext.bind(recipient)) {
            var inbox = notices.inbox(tenant, 1, 20, false);
            assertThat(inbox.unread()).isEqualTo(1);
            notice = inbox.items().stream().filter(r -> r.aggregateId().equals(task.id)).findFirst().orElseThrow().id();
        }
    }

    @Test void catchesUpWithoutDuplicatingAlertsAndChecksFreshAccess() {
        scanner.scan(tenant, now);
        scanner.scan(tenant, now);
        scanner.scan(tenant, now.plus(Duration.ofDays(10)));
        scanner.scan(tenant, now.plus(Duration.ofDays(10)));
        assertThat(ActorContext.isBound()).isFalse();
        try (var ignored = ActorContext.bind(recipient)) {
            var inbox = notices.inbox(tenant, 1, 30, false);
            assertThat(inbox.unread()).isEqualTo(3);
            assertThat(inbox.items()).extracting(TeamNotices.Item::action)
                    .containsOnlyOnce("ASSIGN", "DUE_3", "OVERDUE_CRITICAL").doesNotContain("OVERDUE_PROJECT");
            assertThat(notices.inbox(tenant, 2, 1, false).items()).hasSize(1);
            assertThat(notices.inbox(tenant, 1, 1, true).total()).isEqualTo(3);
            var read = new TeamNotices.Read(notice, id());
            notices.read(tenant, read);
            notices.read(tenant, read);
            assertThat(notices.inbox(tenant, 1, 10, false).unread()).isEqualTo(2);
            assertThat(notices.canDeliver(tenant, notice)).isFalse();
            assertThatThrownBy(() -> notices.inbox(id(), 1, 10, false)).isInstanceOf(AccessDeniedException.class);
        }
        try (var ignored = ActorContext.bind("default")) {
            assertThat(notices.inbox(tenant, 1, 10, false).items()).extracting(TeamNotices.Item::action)
                    .contains("OVERDUE_CRITICAL").doesNotContain("DUE_3");
            assertThatThrownBy(() -> notices.read(tenant, new TeamNotices.Read(notice, id())))
                    .isInstanceOf(AccessDeniedException.class);
            String next = "user-" + id();
            accounts.accept(accounts.invite(next, false).token(), id());
            org.member(tenant, new EditMember(next, "接手成员", "MEMBER", "", "", List.of(),
                    "default", true, List.of(), 0, id(), true));
            tasks.act(tenant, task.id, new TaskModels.Command("ASSIGN", task.version, id(), true,
                    "分工调整", null, "", "", null, "", "", null, next, null, null, null));
        }
        try (var ignored = ActorContext.bind(recipient)) {
            var inbox = notices.inbox(tenant, 1, 30, false);
            assertThat(inbox.items()).noneMatch(item -> item.aggregateId().equals(task.id));
            assertThat(inbox.unread()).isZero();
        }
    }

    @Test void paginatesAcrossScanBatchesAndNeverReplaysMarkAllAgainstNewReceipts() {
        try (var ignored = ActorContext.bind("default")) {
            for (int i = 0; i < 250; i++) {
                tasks.create(tenant, new TaskModels.Input("核验记录 " + i, "", "", "", "", List.of(),
                        recipient, "default", List.of(), "P2", task.dueAt, "附核验结果", "", "", id(), true));
            }
        }
        scanner.scan(tenant, now);
        scanner.scan(tenant, now);
        var markAll = new TeamNotices.Read(null, id());
        try (var ignored = ActorContext.bind(recipient)) {
            var last = notices.inbox(tenant, 6, 100, true);
            assertThat(last.items()).hasSize(2);
            assertThat(last.unread()).isEqualTo(502);
            notices.read(tenant, markAll);
            assertThat(notices.inbox(tenant, 1, 1, true).total()).isZero();
        }
        try (var ignored = ActorContext.bind("default")) {
            tasks.act(tenant, task.id, new TaskModels.Command("REMIND", task.version, id(), false,
                    "", null, "", "", null, "", "", null, "", null, null, null));
        }
        try (var ignored = ActorContext.bind(recipient)) {
            notices.read(tenant, markAll);
            assertThat(notices.inbox(tenant, 1, 1, true).unread()).isEqualTo(1);
        }
    }

    @Test void signalsOnlyActualDependencyAndMilestoneDelays() {
        try (var ignored = ActorContext.bind("default")) {
            tasks.create(tenant, new TaskModels.Input("实施计划", "", "", "", "", List.of(task.id),
                    recipient, "default", List.of(), "P2", now.plus(Duration.ofDays(20)), "交付计划", "", "", id(), true));
            org.project(tenant, new EditProject("", "年度计划", "", recipient, "", "ACTIVE",
                    List.of(recipient), null, null, List.of(
                    new TeamDirectory.Milestone("已完成", now.minusSeconds(1), true),
                    new TeamDirectory.Milestone("阶段一", now.plusSeconds(3600), false),
                    new TeamDirectory.Milestone("阶段二", now.plusSeconds(7200), false)),
                    30, 0, id(), true));
        }
        scanner.scan(tenant, now);
        try (var ignored = ActorContext.bind(recipient)) {
            assertThat(notices.inbox(tenant, 1, 30, false).items()).extracting(TeamNotices.Item::action)
                    .doesNotContain("MILESTONE_OVERDUE", "DEPENDENCY_BLOCKED");
        }
        scanner.scan(tenant, now.plus(Duration.ofDays(4)));
        scanner.scan(tenant, now.plus(Duration.ofDays(4)));
        try (var ignored = ActorContext.bind(recipient)) {
            assertThat(notices.inbox(tenant, 1, 30, false).items()).extracting(TeamNotices.Item::action)
                    .containsOnlyOnce("MILESTONE_OVERDUE", "DEPENDENCY_BLOCKED");
        }
    }

    @Test void localHttpDeliveryRetriesWithStableKeyAfterRestartWithoutSendingTaskData(@TempDir Path temp) throws Exception {
        // Test the actual HTTPS adapter's request handling against an isolated loopback listener.
        var calls = new CopyOnWriteArrayList<String>();
        var bodies = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/emails", exchange -> {
            calls.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            var bytes = "{\"id\":\"transport-id\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(calls.size() == 1 ? 503 : 200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try {
            var providers = new StaticListableBeanFactory();
            providers.addBean("local", new TeamNoticeMailProvider.Resend(id(), json,
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/emails")));
            var mailbox = new TeamNoticeMailer.Mailbox(now.minusSeconds(60), Map.of(recipient, "staff@example.org"));
            var config = new TeamNoticeMailer.Policy(id(), "notice@example.org", "https://example.org/#/team", Map.of(tenant, mailbox));
            var path = Files.writeString(temp.resolve("policy.json"), json.writeValueAsString(config)).toString();
            var services = providers.getBeanProvider(TeamNoticeMailProvider.class);
            var worker = new TeamNoticeMailer(db, notices, json, path, services);
            worker.enqueue(tenant, mailbox, now);
            worker.enqueue(tenant, mailbox, now);
            var batch = worker.due(tenant, now);
            assertThat(batch).hasSize(1);
            worker.deliver(tenant, mailbox, batch.getFirst(), now);
            worker.deliver(tenant, mailbox, batch.getFirst(), now);
            assertThat(worker.due(tenant, now)).isEmpty();
            var retryAt = now.plusSeconds(61);
            // Simulate an interrupted process after claiming the delivery and before finishing the attempt.
            assertThat(worker.claim(tenant, worker.due(tenant, retryAt).getFirst(), retryAt)).isTrue();
            var restarted = new TeamNoticeMailer(db, notices, json, path, services);
            assertThat(restarted.due(tenant, retryAt.plusSeconds(119))).isEmpty();
            var after = retryAt.plusSeconds(121);
            restarted.deliver(tenant, mailbox, restarted.due(tenant, after).getFirst(), after);
            assertThat(restarted.due(tenant, after.plusSeconds(180))).isEmpty();
            assertThat(calls).containsExactly("teamops/" + notice, "teamops/" + notice);
            assertThat(bodies.getFirst()).isEqualTo(bodies.getLast()).doesNotContain(task.title, tenant, task.id, recipient);
            assertThat(state(notice)).isEqualTo("ACCEPTED");

            scanner.scan(tenant, now);
            worker.enqueue(tenant, mailbox, after);
            var pending = worker.due(tenant, after).getFirst();
            try (var ignored = ActorContext.bind("default")) { accounts.setEnabled(recipient, false); }
            worker.deliver(tenant, mailbox, pending, after);
            assertThat(state(pending.id())).isEqualTo("SUPPRESSED");
            assertThat(calls).hasSize(2);
        } finally {
            server.stop(0);
        }
    }

    @Test void aProviderChangeCannotReplayAnOldNoticeOnTheNewRoute(@TempDir Path temp) throws Exception {
        var mailbox = new TeamNoticeMailer.Mailbox(now.minusSeconds(60), Map.of(recipient, "staff@example.org"));
        var root = new LinkedHashMap<String, Object>();
        root.put("apiKey", id());
        root.put("from", "notice@example.org");
        root.put("workspaceUrl", "https://example.org/#/team");
        root.put("tenants", Map.of(tenant, mailbox));
        var path = temp.resolve("policy.json");
        Files.writeString(path, json.writeValueAsString(root));
        var providers = new StaticListableBeanFactory();
        providers.addBean("site", (TeamNoticeMailProvider) (key, message) -> {
            throw new AssertionError("Old provider may not receive this delivery");
        });
        var services = providers.getBeanProvider(TeamNoticeMailProvider.class);
        var original = new TeamNoticeMailer(db, notices, json, path.toString(), services);
        original.enqueue(tenant, mailbox, now);
        root.put("version", 1);
        root.put("provider", "internal-https");
        root.put("endpoint", "https://127.0.0.1:9443/v1/notifications");
        Files.writeString(path, json.writeValueAsString(root));
        var current = new TeamNoticeMailer(db, notices, json, path.toString(), services);
        var old = current.due(tenant, now).getFirst();
        current.deliver(tenant, mailbox, old, now);
        assertThat(state(notice)).isEqualTo("SUPPRESSED");
        assertThat(db.sql("select result_code from team_mail_delivery where tenant_id=? and notice_id=?")
                .params(tenant, notice).query(String.class).single()).isEqualTo("POLICY_CHANGED");
    }

    private String state(String noticeId) {
        return db.sql("select state from team_mail_delivery where tenant_id=? and notice_id=?")
                .params(tenant, noticeId).query(String.class).single();
    }
}
