package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

/** Opt-in integration with a running Python Worker and Whisper. See docs/teamops-meetings.md. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:team-recording;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.auth.default-username=default", "finflow.storage.provider=local",
        "finflow.storage.root=./target/team-recording-storage", "finflow.teamops.scan-start-ms=3600000"
})
class TeamMeetingRecordingIT {
    @Autowired TeamMeetings meetings;
    @Autowired TeamMeetingFiles files;
    @Autowired TeamOrgService org;
    @Autowired JdbcClient jdbc;

    @Test void realSpeechToTimedSegmentsAndRetentionDeletion() throws Exception {
        var path = Path.of(System.getenv("TEAMOPS_TEST_WAV"));
        var audio = new MockMultipartFile("file", "speech.wav", "audio/wav", Files.readAllBytes(path));
        try (var admin = ActorContext.bind("default")) {
            var tenant = org.create(new TeamOrgService.CreateTenant("音频转写验收", UUID.randomUUID().toString(), true));
            var request = new TeamMeetings.Request(UUID.randomUUID().toString(), "", "", "", false,
                    "UTC", "录音转写", "", List.of(), true, null);
            var meeting = meetings.create(tenant.id(), request, audio);
            assertThat(meeting.recordingAvailable).isTrue();
            assertThat(meeting.status).isEqualTo("DRAFT");
            assertThat(meeting.segments).isNotEmpty();
            assertThat(meeting.segments.getFirst().at()).matches("\\d\\d:\\d\\d:\\d\\d");
            assertThat(meeting.segments.getFirst().text()).isNotBlank();
            assertThat(meetings.create(tenant.id(), request, audio).id).isEqualTo(meeting.id);
            var recording = meetings.recording(tenant.id(), meeting.id);
            assertThat(Files.mismatch(recording.path(), path)).isEqualTo(-1L);
            jdbc.sql("""
                    update team_meeting set retention_until=created_at where tenant_id=? and id=?
                    """).params(tenant.id(), meeting.id).update();
            assertThatThrownBy(() -> meetings.recording(tenant.id(), meeting.id)).isInstanceOf(AccessDeniedException.class);
            files.expire();
            assertThat(recording.path()).doesNotExist();
            assertThat(jdbc.sql("select file_location from team_meeting where tenant_id=? and id=?")
                    .params(tenant.id(), meeting.id).query(String.class).single()).isEmpty();
            files.expire();
            assertThat(jdbc.sql("""
                    select count(*) from team_event where tenant_id=? and aggregate_id=? and action='RECORDING_EXPIRED'
                    """).params(tenant.id(), meeting.id).query(Long.class).single()).isEqualTo(1L);
            assertThat(meetings.detail(tenant.id(), meeting.id).recordingAvailable).isFalse();
        }
    }
}
