package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static com.finflow.studio.teamops.EnterpriseDelivery.*;
import static org.assertj.core.api.Assertions.*;

/** Keep real commit boundaries so separate bridge threads see the same durable queue. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:enterprise-delivery;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.default-username=host", "finflow.auth.default-password=delivery-test-password",
        "finflow.storage.root=./target/delivery-test-storage", "finflow.teamops.scan-start-ms=3600000",
        "finflow.teamops.mail-policy=", "finflow.teamops.meeting-model-enabled=false"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EnterpriseDeliveryTest extends TeamDatabaseTest {
    private static final String TENANT = "delivery";
    private static final String MAIL = "outlook";
    private static final String TOKEN = HexFormat.of().formatHex(new SecureRandom().generateSeed(32));
    private static final String TITLE = "周一例会";
    private static final String TRANSCRIPT = "原始发言仅供内部核对";
    private static final String DECISION = "周五复盘新项目";

    @DynamicPropertySource
    static void connectors(DynamicPropertyRegistry registry) throws IOException {
        var file = Files.createTempFile("delivery", ".json");
        file.toFile().deleteOnExit();
        Files.writeString(file, """
                {"tenants":{"delivery":{"outlookToken":"%s","people":{
                  "host":{"employeeId":"001","email":"host@corp.example"},
                  "peer":{"employeeId":"002","email":"peer@corp.example"},
                  "former":{"employeeId":"003","email":"former@corp.example"}
                }}}}
                """.formatted(TOKEN));
        registry.add("finflow.teamops.connectors", file::toString);
    }

    @Autowired JdbcClient jdbc;
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired TeamMeetings meetings;
    @Autowired EnterpriseAgenda agenda;
    @Autowired EnterpriseDelivery delivery;
    @Autowired TaskService tasks;
    @Autowired ObjectMapper json;
    private ActorContext.Scope host;

    @BeforeAll void seed() {
        try (var ignored = ActorContext.bind("host")) {
            jdbc.sql("""
                    insert into team_tenant(id,name,created_by,created_at,bootstrap_request)
                    values('delivery','邮件验收','host',current_timestamp,'delivery')
                    """).update();
            jdbc.sql("""
                    insert into team_member(tenant_id,username,display_name,role,position_name,enabled,version)
                    values('delivery','host','主持人','ADMIN','',true,1)
                    """).update();
            for (String user : List.of("peer", "former")) {
                accounts.accept(accounts.invite(user, false).token(), "delivery-test-password");
                member(user, true, 0);
            }
        }
    }

    @BeforeEach void signIn() { host = ActorContext.bind("host"); }
    @AfterEach void signOut() { host.close(); }

    private static String key() { return UUID.randomUUID().toString(); }

    private void member(String user, boolean enabled, int version) {
        org.member(TENANT, new TeamOrgService.EditMember(user, user, "MEMBER", "", "", List.of(), "",
                enabled, List.of(), version, key(), true));
    }

    private String published(String... users) {
        var request = new TeamMeetings.Request(key(), "", "", TRANSCRIPT, false, "UTC", TITLE,
                "", List.of(users), true, Instant.now());
        var draft = meetings.create(TENANT, request, null);
        assertThat(preview(draft.id).canSend()).isFalse();
        publish(draft.id, draft.version, DECISION);
        return draft.id;
    }

    private void publish(String id, int version, String decision) {
        var minutes = new TeamIntake.Minutes(List.of(), List.of(), List.of(), List.of(decision), List.of(), List.of());
        meetings.confirm(TENANT, id, new TeamMeetings.Confirmation(key(), version, minutes, true));
    }

    private Preview preview(String id) { return delivery.preview(TENANT, MAIL, id); }

    private static Approval approval(Preview plan) {
        return new Approval(key(), plan.version(), plan.fingerprint(), true);
    }

    private Approval enqueue(String id) {
        var approval = approval(preview(id));
        assertThat(delivery.approve(TENANT, MAIL, id, approval).state()).isEqualTo("QUEUED");
        return approval;
    }

    private void assertQueueContainsMetadataOnly(String id, String state) {
        var rows = jdbc.sql("""
                select j.*,h.action,h.outcome from team_connector_job j join team_connector_history h
                  on h.tenant_id=j.tenant_id and h.job_id=j.id where j.tenant_id=? and j.object_id=?
                """).params(TENANT, id).query().listOfRows();
        assertThat(rows).isNotEmpty();
        assertThat(rows.toString()).contains(state).doesNotContain(TRANSCRIPT, TITLE, DECISION, "@corp.example", TOKEN);
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void onlySharedTasksAreReviewedAndAChangedTaskInvalidatesBothMailAndFile(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp,
            @Autowired TeamDirectory directory, @Autowired TaskQuery query, @Autowired EnterpriseProjectBindings bindings,
            @Autowired WeTaskQueue workspace, @Autowired org.springframework.jdbc.core.JdbcTemplate db,
            @Autowired TeamEvents events, @Autowired TeamNoticePolicy calendar) throws Exception {
        var file=Files.writeString(tmp.resolve("outlook.json"), """
                {"tenants":{"delivery":{"outlookToken":"%s","outlookMinutesAttachment":true,"people":{
                  "host":{"employeeId":"001","email":"host@corp.example"},
                  "peer":{"employeeId":"002","email":"peer@corp.example"}
                }}}}
                """.formatted(TOKEN));
        var dispatch=new EnterpriseDispatch(directory,meetings,query,new EnterprisePolicy(file.toString(),json),
                bindings,json,workspace,calendar);
        var outbound=new EnterpriseDelivery(db,dispatch,directory,events,workspace);
        String id=published("peer");
        var segment=meetings.detail(TENANT,id).segments.getFirst().id();
        var task=tasks.create(TENANT,new TaskModels.Input("复核合同","私有说明","","",null,List.of(),
                "peer","host",List.of(),"P2",Instant.now().plusSeconds(86400),"验收条件",id,segment,key(),true)).task();
        assertThat(preview(id).attachment()).isNull();
        var plan=outbound.preview(TENANT,MAIL,id);
        assertThat(plan.body()).contains("行动项","复核合同","peer","0%").doesNotContain(TRANSCRIPT,"私有说明","验收条件");
        assertThat(plan.attachment().sha256()).isEqualTo(TeamDevices.hash(plan.body()));
        assertThat(plan.attachment().size()).isEqualTo(plan.body().getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        outbound.approve(TENANT,MAIL,id,approval(plan));
        try (var ignored=ActorContext.bind("peer")) {
            tasks.act(TENANT,task.id,new TaskModels.Command("CLAIM",task.version,key(),true,
                    null,null,null,null,null,null,null,null,null,null,null,null));
        }
        assertThat(outbound.claim(TENANT,MAIL)).isNull();
        var refreshed=outbound.preview(TENANT,MAIL,id);
        assertThat(refreshed.attachment().sha256()).isNotEqualTo(plan.attachment().sha256());
        outbound.approve(TENANT,MAIL,id,approval(refreshed));
        var job=outbound.claim(TENANT,MAIL);
        var ack=new Receipt(job.id(),job.lease(),"SENT","message");
        assertThatThrownBy(()->outbound.complete(TENANT,MAIL,ack,false)).isInstanceOf(IllegalStateException.class);
        var verified=new Receipt(job.id(),job.lease(),"SENT","message",refreshed.attachment().sha256());
        assertThat(outbound.complete(TENANT,MAIL,verified,false).state()).isEqualTo("SENT");
        assertQueueContainsMetadataOnly(id,"SENT");
    }

    @Test void mailChecksAreHostOnlyAndDismissOnlyThisVersionWithoutSending() {
        String id=published("peer");
        var list=agenda.agenda(TENANT).mailChecks();
        var item=list.stream().filter(m->id.equals(m.meetingId())).findFirst().orElseThrow();
        assertThat(item.state()).isEqualTo("REVIEW");
        assertThat(list.toString()).doesNotContain(TRANSCRIPT,DECISION,"@corp.example");
        var skip=new EnterpriseAgenda.DismissMail(item.version());
        try (var other=ActorContext.bind("peer")){
            assertThat(agenda.agenda(TENANT).mailChecks()).extracting(EnterpriseAgenda.MailCheck::meetingId).doesNotContain(id);
            assertThatThrownBy(()->agenda.skipMail(TENANT,id,skip)).isInstanceOf(AccessDeniedException.class);
        }
        agenda.skipMail(TENANT,id,skip);
        assertThat(agenda.agenda(TENANT).mailChecks()).extracting(EnterpriseAgenda.MailCheck::meetingId).doesNotContain(id);
        publish(id,item.version(),"更正后的纪要");
        assertThatThrownBy(()->agenda.skipMail(TENANT,id,skip)).isInstanceOf(IllegalStateException.class);
        assertThat(agenda.agenda(TENANT).mailChecks()).extracting(EnterpriseAgenda.MailCheck::meetingId).contains(id);
        assertThat(delivery.claim(TENANT,MAIL)).isNull();
    }

    @Test void onlyOneConcurrentClaimGetsTheApprovedPayload() throws Exception {
        String id = published("peer");
        var plan = preview(id);
        assertThat(plan.fingerprint()).matches("[a-f0-9]{64}");
        assertThat(plan.recipients()).containsExactly("peer@corp.example");
        assertThat(plan.body()).contains(DECISION).doesNotContain(TRANSCRIPT);
        var wrongDigest = new Approval(key(), plan.version(), "invalid", true);
        assertThatThrownBy(() -> delivery.approve(TENANT, MAIL, id, wrongDigest)).isInstanceOf(IllegalStateException.class);
        try (var ignored = ActorContext.bind("peer")) {
            assertThat(preview(id).recipients()).isEmpty();
            assertThatThrownBy(() -> delivery.approve(TENANT, MAIL, id, approval(plan)))
                    .isInstanceOf(AccessDeniedException.class);
        }
        assertThat(delivery.claim(TENANT, MAIL)).isNull();
        var approval = enqueue(id);
        assertThat(delivery.approve(TENANT, MAIL, id, approval).state()).isEqualTo("QUEUED");
        assertQueueContainsMetadataOnly(id, "QUEUED");

        var barrier = new CyclicBarrier(2);
        Callable<Job> claim = () -> {
            barrier.await(10, TimeUnit.SECONDS);
            var job = delivery.claim(TENANT, MAIL);
            assertThat(ActorContext.isBound()).isFalse();
            return job;
        };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(claim);
            var second = pool.submit(claim);
            var leased = Stream.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS))
                    .filter(Objects::nonNull).toList();
            assertThat(leased).hasSize(1);
            var job = leased.getFirst();
            assertThat(job.objectId()).isEqualTo(id);
            assertThat(job.idempotencyKey()).isEqualTo(plan.fingerprint());
            assertThat(job.payload()).isEqualTo(new EnterpriseDispatch.Mail(
                    "host@corp.example", plan.recipients(), plan.subject(), plan.body()));
            assertThat(json.writeValueAsString(job)).doesNotContain(TRANSCRIPT, TOKEN, "actorEmployeeId");
            assertQueueContainsMetadataOnly(id, "LEASED");
            var sent = new Receipt(job.id(), job.lease(), "SENT", "message-1");
            assertThat(delivery.complete(TENANT, MAIL, sent, false).state()).isEqualTo("SENT");
            assertThat(delivery.complete(TENANT, MAIL, sent, false).state()).isEqualTo("SENT");
            assertQueueContainsMetadataOnly(id, "SENT");
        }
        assertThat(delivery.claim(TENANT, MAIL)).isNull();
    }

    @Test void aCorrectionCancelsTheOldApprovalAndNeedsTheNewDigest() {
        String id = published("peer");
        var approved = enqueue(id);
        publish(id, Math.toIntExact(approved.version()), "改为周四复盘");
        assertThat(delivery.claim(TENANT, MAIL)).isNull();
        var corrected = preview(id);
        assertThat(corrected.state()).isEqualTo("CANCELLED");
        assertThat(corrected.canSend()).isTrue();
        assertThat(corrected.body()).contains("改为周四复盘").doesNotContain(DECISION);
        assertThat(corrected.fingerprint()).isNotEqualTo(approved.fingerprint());
        var stale = new Approval(key(), corrected.version(), approved.fingerprint(), true);
        assertThatThrownBy(() -> delivery.approve(TENANT, MAIL, id, stale)).isInstanceOf(IllegalStateException.class);
        assertThat(delivery.claim(TENANT, MAIL)).isNull();
    }

    @Test void removingOneParticipantSuppressesTheEntireMail() {
        String id = published("peer", "former");
        tasks.create(TENANT,new TaskModels.Input("仅 peer 参与的任务","","","",null,List.of(),"peer","host",
                List.of(),"P2",Instant.now().plusSeconds(86400),"提交结果",id,
                meetings.detail(TENANT,id).segments.getFirst().id(),key(),true));
        assertThat(preview(id).body()).doesNotContain("仅 peer 参与的任务");
        assertThat(preview(id).recipients()).hasSize(2);
        enqueue(id);
        member("former", false, 1);
        assertThat(delivery.claim(TENANT, MAIL)).isNull();
        var cancelled = preview(id);
        assertThat(cancelled.state()).isEqualTo("CANCELLED");
        assertThat(cancelled.canSend()).isFalse();
        assertThat(cancelled.recipients()).isEmpty();
        assertQueueContainsMetadataOnly(id, "CANCELLED");
    }

    @Test void aSecondWindowCannotApproveAStalePreviewAfterAnyFailedAttempt() {
        String id = published("peer");
        var original = preview(id);
        for (int attempt = 1; attempt <= 2; attempt++) {
            var firstWindow = preview(id);
            var secondWindow = approval(preview(id));
            assertThat(delivery.approve(TENANT, MAIL, id, approval(firstWindow)).state()).isEqualTo("QUEUED");
            var job = delivery.claim(TENANT, MAIL);
            assertThat(job.idempotencyKey()).isEqualTo(original.fingerprint());
            delivery.complete(TENANT, MAIL, new Receipt(job.id(), job.lease(), "FAILED", null), false);

            var refreshed = preview(id);
            assertThat(refreshed.version()).isEqualTo(original.version());
            assertThat(refreshed.fingerprint()).isNotEqualTo(secondWindow.fingerprint());
            assertThatThrownBy(() -> delivery.approve(TENANT, MAIL, id, secondWindow))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(delivery.claim(TENANT, MAIL)).isNull();
        }
    }

    @Test void explicitFailureRequiresFreshConfirmationAndReusesTheExternalKey() {
        String id = published("peer");
        var prior = enqueue(id);
        var first = delivery.claim(TENANT, MAIL);
        var failed = new Receipt(first.id(), first.lease(), "FAILED", null);
        assertThat(delivery.complete(TENANT, MAIL, failed, false).state()).isEqualTo("FAILED");
        var retry = delivery.approve(TENANT, MAIL, id, prior);
        assertThat(retry.state()).isEqualTo("FAILED");
        var unconfirmed = new Approval(key(), retry.version(), retry.fingerprint(), false);
        assertThatThrownBy(() -> delivery.approve(TENANT, MAIL, id, unconfirmed))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(delivery.claim(TENANT, MAIL)).isNull();
        enqueue(id);
        var second = delivery.claim(TENANT, MAIL);
        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(second.lease()).isNotEqualTo(first.lease());
        assertThat(second.idempotencyKey()).isEqualTo(first.idempotencyKey());
        var success = new Receipt(second.id(), second.lease(), "SENT", "message-2");
        assertThat(delivery.complete(TENANT, MAIL, success, false).state()).isEqualTo("SENT");
        assertThat(preview(id).canSend()).isFalse();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void uncertainAndExpiredLeasesRequireReconciliation(boolean expired) {
        String id = published("peer");
        var plan = preview(id);
        enqueue(id);
        var job = delivery.claim(TENANT, MAIL);
        if (expired) {
            assertThat(jdbc.sql("update team_connector_job set lease_until=? where tenant_id=? and id=?")
                    .params(Timestamp.from(Instant.now().minusSeconds(1)), TENANT, job.id()).update()).isOne();
        } else {
            var unknown = new Receipt(job.id(), job.lease(), "UNCERTAIN", null);
            assertThat(delivery.complete(TENANT, MAIL, unknown, false).state()).isEqualTo("UNCERTAIN");
        }
        assertThat(preview(id).state()).isEqualTo("UNCERTAIN");
        assertThat(agenda.agenda(TENANT).mailChecks()).anyMatch(m->m.meetingId().equals(id) && m.state().equals("UNCERTAIN"));
        assertThat(preview(id).canSend()).isFalse();
        assertThatThrownBy(() -> delivery.approve(TENANT, MAIL, id, approval(plan))).isInstanceOf(IllegalStateException.class);
        assertThat(delivery.claim(TENANT, MAIL)).isNull();
        var pending = delivery.uncertain(TENANT, MAIL, "", 10);
        assertThat(pending.items()).containsExactly(new Uncertain(job.id(), job.lease(), job.idempotencyKey(),
                id, job.version()));
        assertThat(json.writeValueAsString(pending)).doesNotContain(TRANSCRIPT, TITLE, DECISION, "@corp.example", TOKEN);
        var sent = new Receipt(job.id(), job.lease(), "SENT", key());
        assertThatThrownBy(() -> delivery.complete(TENANT, MAIL, sent, false)).isInstanceOf(IllegalStateException.class);
        assertThat(delivery.complete(TENANT, MAIL, sent, true).state()).isEqualTo("SENT");
        assertThat(delivery.uncertain(TENANT, MAIL, "", 10).items()).isEmpty();
        assertThat(agenda.agenda(TENANT).mailChecks()).noneMatch(m->m.meetingId().equals(id));
        assertThat(delivery.claim(TENANT, MAIL)).isNull();
    }
}
