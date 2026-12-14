package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.finflow.studio.teamops.TeamOrgService.*;
import static java.net.http.HttpRequest.BodyPublishers.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:team-asr;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.teamops.meeting-model-enabled=false",
        "finflow.auth.default-username=default", "finflow.auth.default-password=team-asr-test-pass",
        "finflow.storage.root=./target/team-asr-storage", "finflow.teamops.scan-start-ms=3600000",
        "finflow.teamops.transcription-start-ms=3600000","finflow.worker.base-url=http://127.0.0.1:1"
})
class TeamTranscriptionTest extends TeamDatabaseTest {
    @Autowired TeamMeetings meetings;
    @Autowired TeamTranscriptions queue;
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Value("${local.server.port}") int port;

    private static String key() { return UUID.randomUUID().toString(); }
    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port + "/api/" + path); }

    private HttpResponse<String> upload(String tenant, String id, boolean consent, String title) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var token = client.send(HttpRequest.newBuilder(uri("auth/login")).header("Content-Type", "application/json")
                    .POST(ofString("{\"username\":\"default\",\"password\":\"team-asr-test-pass\"}")).build(),
                    HttpResponse.BodyHandlers.ofString()).headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
            String boundary = "test-" + key();
            var wav = ByteBuffer.allocate(32044).order(ByteOrder.LITTLE_ENDIAN)
                    .put("RIFF".getBytes()).putInt(32036).put("WAVEfmt ".getBytes()).putInt(16)
                    .putShort((short)1).putShort((short)1).putInt(16000).putInt(32000)
                    .putShort((short)2).putShort((short)16).put("data".getBytes()).putInt(32000).array();
            var request = new TeamMeetings.Request(id, "", "", "", false, "Asia/Shanghai", title,
                    "", List.of(), consent, Instant.parse("2026-12-14T02:00:00Z"));
            var body = concat(ofString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"meeting.wav\"\r\n"
                    + "Content-Type: audio/wav\r\n\r\n"), ofByteArray(wav),
                    ofString("\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"request\"\r\n\r\n"
                    + json.writeValueAsString(request) + "\r\n--" + boundary + "--\r\n"));
            return client.send(HttpRequest.newBuilder(uri("teamops/" + tenant + "/transcriptions"))
                    .header("Content-Type","multipart/form-data; boundary=" + boundary)
                    .header("Cookie",token).POST(body).build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private String submit(String tenant, String request) throws Exception {
        var response = upload(tenant, request, true, "录音");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        return json.readTree(response.body()).path("id").asString();
    }

    private Path file(String id) {
        return Path.of(db.queryForObject("select file_location from team_transcription where id=?", String.class, id));
    }

    @Test void uploadIsPrivateIdempotentAndRecoverableAcrossOutage() throws Exception {
        try (var ignored = ActorContext.bind("default")) {
            String tenant = org.create(new CreateTenant("可恢复录音", key(), true)).id();
            String request = key();
            assertThat(upload(tenant, request, false, "录音").statusCode()).isBetween(400,499);
            String id = submit(tenant, request);
            assertThat(submit(tenant, request)).isEqualTo(id);
            assertThat(upload(tenant, request, true, "改名").statusCode()).isBetween(400,499);
            assertThat(queue.list(tenant)).hasSize(1);
            var recording = file(id);
            assertThat(recording).isRegularFile();
            var actor = accounts.accept(accounts.invite("u" + key(), false).token(), "A-secure-password");
            org.member(tenant, new EditMember(actor, "同级领导", "LEADER", "", "", List.of(), "",
                    true, List.of(), 0, key(), true));
            try (var next = ActorContext.bind(actor)) {
                assertThat(queue.list(tenant)).isEmpty();
                assertThatThrownBy(() -> queue.change(tenant, id, key(), true)).isInstanceOf(AccessDeniedException.class);
            }
            for (int attempt = 1; attempt <= 4; attempt++) {
                db.update("update team_transcription set available_at=? where id=?", Timestamp.from(Instant.EPOCH), id);
                queue.runNext(); // Real worker transport, unreachable port.
                var pending = queue.list(tenant).getFirst();
                assertThat(pending.state()).isEqualTo(attempt < 4 ? "RETRY" : "PAUSED");
                assertThat(pending.attempt()).isEqualTo(attempt);
            }
            queue.change(tenant, id, key(), false);
            assertThat(queue.list(tenant).getFirst().state()).isEqualTo("QUEUED");
            String cancel = key();
            queue.change(tenant, id, cancel, true);
            queue.change(tenant, id, cancel, true);
            assertThat(queue.list(tenant)).isEmpty();
            assertThat(db.queryForObject("select payload from team_transcription where id=?", String.class,id)).isEmpty();
            queue.clean();
            assertThat(recording).doesNotExist();
            assertThat(meetings.list(tenant,1).total()).isZero();
        }
    }

    @Test void staleLeaseFinishesFromLastCheckpointExactlyOnceAndTransfersTheBlob() throws Exception {
        try (var ignored = ActorContext.bind("default")) {
            String tenant = org.create(new CreateTenant("续转", key(), true)).id();
            String request = key();
            var id = submit(tenant, request);
            var recording = file(id);
            // Simulate process loss after writing the final checkpoint, before saving the draft.
            db.update("""
                    update team_transcription set state='RUNNING',lease_id='old',attempt=1,cursor_samples=16000,
                        final_block=true,fragments=?,available_at=? where id=?
                    """, "[{\"sample\":0,\"text\":\"行动项：明天核对客户材料\"}]", Timestamp.from(Instant.EPOCH),id);
            queue.runNext();
            queue.runNext();
            assertThat(queue.list(tenant)).isEmpty();
            assertThat(submit(tenant, request)).isEqualTo(id);
            assertThat(meetings.list(tenant,1).total()).isOne();
            var draft = meetings.detail(tenant, id);
            assertThat(draft.status).isEqualTo("DRAFT");
            assertThat(draft.segments.getFirst().text()).contains("明天核对客户材料");
            assertThat(draft.segments.getFirst().at()).isEqualTo("00:00:00");
            assertThat(meetings.recording(tenant, id).path()).isEqualTo(recording);
            assertThat(db.queryForObject("select fragments from team_transcription where id=?", String.class,id)).isEqualTo("[]");
            assertThatThrownBy(() -> queue.change(tenant, id,key(),true)).isInstanceOf(IllegalStateException.class);
            queue.clean();
            assertThat(recording).isRegularFile();
        }
    }

    @Test void expiredAndRevokedWorkIsNeverPublished() throws Exception {
        try (var ignored = ActorContext.bind("default")) {
            String tenant = org.create(new CreateTenant("失权录音", key(), true)).id();
            String id = submit(tenant, key());
            var expired = file(id);
            db.update("update team_transcription set expires_at=? where id=?", Timestamp.from(Instant.EPOCH), id);
            assertThat(queue.list(tenant)).isEmpty();
            queue.clean();
            assertThat(expired).doesNotExist();

            String other = submit(tenant, key());
            var revoked = file(other);
            db.update("update team_member set role='MEMBER' where tenant_id=? and username='default'", tenant);
            assertThat(queue.list(tenant)).isEmpty();
            queue.runNext();
            queue.clean();
            assertThat(revoked).doesNotExist();
            assertThat(meetings.list(tenant,1).total()).isZero();
        }
    }
}
