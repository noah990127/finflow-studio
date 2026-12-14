package com.finflow.studio.teamops;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.storage.BlobStore;
import com.finflow.studio.worker.WorkerClient;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
class TeamMeetingFiles {
    private static final long MEDIA_MAX = 100L * 1024 * 1024;
    private static final Map<String, String> MEDIA = Map.of(".wav", "audio/wav", ".mp3", "audio/mpeg",
            ".m4a", "audio/mp4", ".mp4", "video/mp4", ".mov", "video/quicktime", ".mkv", "video/x-matroska");
    private static final Set<String> TEXT = Set.of(".txt", ".md", ".srt", ".vtt");
    private final BlobStore blobs;
    private final WorkerClient worker;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final TeamEvents events;
    private final int retention;

    TeamMeetingFiles(BlobStore blobs, WorkerClient worker, JdbcClient jdbc, TransactionTemplate tx, TeamEvents events,
                     @Value("${finflow.teamops.recording-retention-days:30}") int retention) {
        this.blobs = blobs;
        this.worker = worker;
        this.jdbc = jdbc;
        this.tx = tx;
        this.events = events;
        this.retention = retention;
        if (retention < 1 || retention > 3650) throw new IllegalArgumentException("录音保留天数须为 1 到 3650");
    }

    record Input(String suffix, String hash, long size) { }
    record Capture(TeamMeetingTranscript transcript, String location, String mediaType, Instant expiresAt) { }

    static Input inspect(String text, MultipartFile file, boolean consent) {
        if (file == null) {
            if (text == null || text.isBlank() || text.length() > 100_000) throw new IllegalArgumentException("请输入不超过十万字的文本");
            var bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            return new Input("", digest(new java.io.ByteArrayInputStream(bytes)), bytes.length);
        }
        if (text != null && !text.isBlank()) throw new IllegalArgumentException("请选择上传文件或粘贴文本其中一种方式");
        String name = Objects.toString(file.getOriginalFilename(), "").toLowerCase(Locale.ROOT);
        var suffix = name.lastIndexOf('.') < 0 ? "" : name.substring(name.lastIndexOf('.'));
        if (!TEXT.contains(suffix) && !MEDIA.containsKey(suffix)) throw new IllegalArgumentException("不支持此会议文件格式");
        if (MEDIA.containsKey(suffix) && !consent) throw new IllegalArgumentException("上传录音前请确认已取得参会人同意");
        long limit = MEDIA.containsKey(suffix) ? MEDIA_MAX : 1024 * 1024;
        if (file.isEmpty() || file.getSize() > limit) throw new IllegalArgumentException("文件为空或超过大小上限");
        return new Input(suffix, digest(stream(file)), file.getSize());
    }

    private static InputStream stream(MultipartFile file) {
        try { return file.getInputStream(); }
        catch (IOException ex) { throw new IllegalArgumentException("文件读取失败"); }
    }

    private static String digest(InputStream input) {
        try (input) {
            var hash = MessageDigest.getInstance("SHA-256");
            var buffer = new byte[65536];
            int read;
            while ((read = input.read(buffer)) >= 0) hash.update(buffer, 0, read);
            return "sha256:" + HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        } catch (IOException ex) {
            throw new IllegalArgumentException("文件校验失败");
        }
    }

    static String mediaType(Input input) {
        if (!MEDIA.containsKey(input.suffix())) throw new IllegalArgumentException("请选择录音文件");
        return MEDIA.get(input.suffix());
    }

    Instant expiresAt() {
        return Instant.now().plus(retention, ChronoUnit.DAYS);
    }

    void upload(String key, Input input, MultipartFile file) {
        var object = blobs.put(key, stream(file), MEDIA_MAX);
        if (!object.checksum().equals(input.hash()) || object.size() != input.size())
            throw new IllegalStateException("上传文件已变化");
    }

    void transcribe(Input input, String location, long offset, java.util.function.Consumer<WorkerClient.AudioBlock> save) {
        var path = blobs.materialize(location);
        try {
            if (!input.hash().equals(digest(java.nio.file.Files.newInputStream(path))))
                throw new IllegalArgumentException("录音校验失败");
        } catch (IOException ex) {
            throw new IllegalStateException("录音读取失败");
        }
        worker.transcribe(path, input.suffix(), offset, save);
    }

    Capture capture(String tenant, String id, Input input, String text, MultipartFile file) {
        if (file == null)
            return new Capture(TeamMeetingTranscript.parse(text, false), "", "text/plain", null);
        if (TEXT.contains(input.suffix())) {
            try {
                var result = TeamMeetingTranscript.decode(file.getBytes(), Set.of(".srt", ".vtt").contains(input.suffix()));
                return new Capture(result, "", "text/plain", null);
            } catch (IOException ex) {
                throw new IllegalArgumentException("转写文件读取失败");
            }
        }
        var object = blobs.put("teamops/" + tenant + "/recordings/" + id + input.suffix(), stream(file), MEDIA_MAX);
        try {
            if (!object.checksum().equals(input.hash())) throw new IllegalStateException("上传文件已变化");
            var transcript = worker.parse(blobs.materialize(object.location()), "recording" + input.suffix());
            return new Capture(TeamMeetingTranscript.media(transcript), object.location(), MEDIA.get(input.suffix()),
                    Instant.now().plus(retention, ChronoUnit.DAYS));
        } catch (RuntimeException ex) {
            discard(object.location());
            throw new IllegalStateException("录音转写失败，请检查文件、转写服务及 Whisper 模型，或直接上传转写文本");
        }
    }

    void discard(String location) {
        if (location.isEmpty()) return;
        try { blobs.delete(location); }
        catch (RuntimeException ex) {
            LoggerFactory.getLogger(getClass()).error("Meeting recording cleanup failed, reconcile orphaned storage objects");
        }
    }

    // Reads check the deadline independently. Only mark the object removed once deletion succeeds.
    @Scheduled(fixedDelayString = "${finflow.teamops.recording-cleanup-ms:3600000}")
    void expire() {
        record Expired(String tenant, String id, String key) { }
        var expired = jdbc.sql("""
                select tenant_id,id,file_location from team_meeting
                where retention_until<=? and file_location<>'' order by retention_until limit 100
                """).param(java.sql.Timestamp.from(Instant.now())).query((rs,n) -> new Expired(rs.getString(1), rs.getString(2), rs.getString(3))).list();
        for (var row : expired) {
            try (var ignored = ActorContext.bind("@teamops")) {
                blobs.delete(row.key());
                tx.executeWithoutResult(status -> {
                    String requestId = "retention:" + row.id();
                    if (events.begin(row.tenant(), requestId, Map.of("meetingId", row.id())) != null) return;
                    jdbc.sql("update team_meeting set file_location='' where tenant_id=? and id=?")
                            .params(row.tenant(), row.id()).update();
                    events.emit(row.tenant(), requestId, "meeting", row.id(), "RECORDING_EXPIRED", Map.of(), List.of());
                });
            } catch (RuntimeException ex) {
                LoggerFactory.getLogger(getClass()).warn("Meeting recording retention retry required for {}", row.id());
            }
        }
    }
}
