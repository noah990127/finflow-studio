package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.RateLimitException;
import com.finflow.studio.storage.BlobStore;
import com.finflow.studio.worker.WorkerClient;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.finflow.studio.teamops.TeamDirectory.blank;

/** Durable private inbox. The database, not the uploading browser, owns the recording. */
@Service
class TeamTranscriptions {
    record Payload(TeamMeetings.Request request, TeamMeetingFiles.Input input) {}
    record Action(String id, String operation) {}
    record Status(String id, String title, String state, long seconds, int attempt,
                  Instant nextAttempt, Instant expiresAt) {}
    private record Job(String id, String tenant, String actor, String location, Instant expires,
                       Payload payload, String lease, int attempt, long cursor, boolean done,
                       List<WorkerClient.Speech> speech) {}
    private static final int RATE = 16000;
    private static final int LEASE_SECONDS = 17 * 60; // Worker times out after 15 min without a block.
    private static final int LIMIT = 4;
    private static final String RUNNABLE = """
            state in ('QUEUED','RETRY','RUNNING','UPLOADING') and available_at<=current_timestamp
            and expires_at>current_timestamp
            """;
    private final TeamMeetings meetings;
    private final TeamMeetingFiles files;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final BlobStore blobs;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final AtomicBoolean active = new AtomicBoolean();
    private final AtomicBoolean cleaning = new AtomicBoolean();
    private final java.util.concurrent.ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

    TeamTranscriptions(TeamMeetings meetings, TeamMeetingFiles files, TeamDirectory directory, TeamEvents events,
                       BlobStore blobs, JdbcTemplate db, TransactionTemplate tx, ObjectMapper json) {
        this.meetings = meetings;
        this.files = files;
        this.directory = directory;
        this.events = events;
        this.blobs = blobs;
        this.db = db;
        this.tx = tx;
        this.json = json;
    }

    private static Timestamp after(long seconds) { return Timestamp.from(Instant.now().plusSeconds(seconds)); }
    private static String key() { return UUID.randomUUID().toString(); }

    String submit(String tenant, TeamMeetings.Request request, MultipartFile file) {
        var context = meetings.validate(tenant, request, true);
        var input = TeamMeetingFiles.inspect(request.text(), file, request.consent());
        TeamMeetingFiles.mediaType(input);
        var id = key();
        var object = "teamops/" + tenant + "/recordings/" + id + input.suffix();
        String actor = context.scope().actor();
        String prior = tx.execute(status -> {
            var seen = events.begin(tenant, request.requestId(), new Payload(request, input));
            meetings.validate(tenant, request, true);
            if (seen != null) return seen;
            if (db.queryForObject("""
                    select count(*) from team_transcription where tenant_id=? and owner=?
                    and state not in ('DONE','PURGE')
                    """, Integer.class, tenant, actor) >= 6)
                throw new RateLimitException("最多保留六个待转写录音，请先处理已有录音");
            // Freeze relative dates at submission. A separate command will atomically publish the private draft.
            var frozen = new TeamMeetings.Request("asr:" + id, request.unitId(), request.projectId(), "",
                    request.allowModel(), request.timeZone(), request.title(), request.agenda(),
                    context.participants(), true, context.base().toInstant());
            db.update("""
                    insert into team_transcription(id,tenant_id,owner,unit_id,project_id,state,payload,file_location,
                        created_at,expires_at,available_at,lease_id,attempt,cursor_samples,final_block,fragments)
                    values(?,?,?,?,?,'UPLOADING',?,?,?,?,?,'',0,0,false,'[]')
                    """, id, tenant, actor, blank(request.unitId()), blank(request.projectId()),
                    json.writeValueAsString(new Payload(frozen, input)), blobs.locationForKey(object),
                    after(0), Timestamp.from(files.expiresAt()), after(LEASE_SECONDS));
            events.emit(tenant, request.requestId(), "transcription", id, "ENQUEUE",
                    Map.of("bytes", input.size(), "consent", true), List.of());
            return null;
        });
        if (prior != null) {
            var existing = db.queryForList("""
                    select state from team_transcription where tenant_id=? and owner=? and id=?
                    """, String.class, tenant, actor, prior);
            if (existing.isEmpty() || existing.contains("PURGE"))
                throw new IllegalStateException("原录音已取消或过期，请重新选择文件");
            return prior;
        }
        // Register the exact destination *before* external I/O. If the process dies after the atomic
        // object write the next lease holder verifies SHA-256 and continues without a second upload.
        try {
            files.upload(object, input, file);
        } catch (RuntimeException error) {
            purge(id, "UPLOADING", "");
            throw new IllegalStateException("录音未保存，请重新选择文件上传");
        }
        if (db.update("""
                update team_transcription set state='QUEUED',available_at=current_timestamp
                where id=? and state='UPLOADING' and expires_at>current_timestamp
                """, id) == 0) {
            if (db.queryForList("select id from team_transcription where id=? and state<>'PURGE'", String.class, id).isEmpty())
                files.discard(blobs.locationForKey(object));
            throw new IllegalStateException("录音状态已变化，请检查转写队列");
        }
        return id;
    }

    List<Status> list(String tenant) {
        var scope = directory.scope(tenant);
        return db.query("""
                select id,unit_id,project_id,payload,state,cursor_samples,attempt,available_at,expires_at
                from team_transcription where tenant_id=? and owner=? and state not in ('DONE','PURGE')
                and expires_at>current_timestamp order by created_at
                """, (rs,n) -> {
            if (!scope.manages(rs.getString("unit_id"), rs.getString("project_id"))) return null;
            var request = json.readValue(rs.getString("payload"), Payload.class).request();
            var state = rs.getString("state");
            return new Status(rs.getString("id"), request.title(), state, rs.getLong("cursor_samples") / RATE,
                    rs.getInt("attempt"), state.equals("RETRY") ? rs.getTimestamp("available_at").toInstant() : null,
                    rs.getTimestamp("expires_at").toInstant());
        }, tenant, scope.actor()).stream().filter(Objects::nonNull).toList();
    }

    void change(String tenant, String id, String requestId, boolean cancel) {
        tx.executeWithoutResult(status -> {
            var action = cancel ? "CANCEL" : "RESUME";
            var prior = events.begin(tenant, requestId, new Action(id, action));
            var scope = directory.scope(tenant);
            if (prior != null) return;
            var row = db.query("""
                    select state,unit_id,project_id,lease_id from team_transcription
                    where id=? and tenant_id=? and owner=? and expires_at>current_timestamp for update
                    """, (r,n) -> List.of(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),
                    id, tenant, scope.actor()).stream().findFirst().orElseThrow(TeamDirectory::denied);
            scope.requireManage(row.get(1), row.get(2));
            if (cancel && Set.of("PAUSED","RETRY","QUEUED","RUNNING").contains(row.getFirst())) {
                purge(id, row.getFirst(), row.getLast());
            } else if (!cancel && Set.of("PAUSED","RETRY").contains(row.getFirst())) {
                db.update("""
                        update team_transcription set state='QUEUED',attempt=0,available_at=current_timestamp
                        where id=?
                        """, id);
            } else throw new IllegalStateException("录音状态已变化，请刷新后重试");
            events.emit(tenant, requestId, "transcription", id, action, Map.of(), List.of());
        });
    }

    @PreDestroy void stop() { pool.shutdownNow(); }

    // Do not occupy the shared Spring scheduler during inference or storage operations.
    @Scheduled(fixedDelayString = "${finflow.teamops.transcription-scan-ms:3000}",
               initialDelayString = "${finflow.teamops.transcription-start-ms:3000}")
    void scan() {
        if (cleaning.compareAndSet(false, true)) pool.submit(() -> {
            try { clean(); }
            catch (RuntimeException ignored) { logFailure("cleanup"); }
            finally { cleaning.set(false); }
        });
        if (active.compareAndSet(false, true)) pool.submit(() -> {
            try { runNext(); }
            catch (RuntimeException ignored) { logFailure("claim"); }
            finally { active.set(false); }
        });
    }

    private static void logFailure(String phase) {
        LoggerFactory.getLogger(TeamTranscriptions.class).warn("Transcription {} failed, will retry", phase);
    }

    private Job job(ResultSet r, int n) throws SQLException {
        return new Job(r.getString("id"), r.getString("tenant_id"), r.getString("owner"),
                r.getString("file_location"), r.getTimestamp("expires_at").toInstant(),
                json.readValue(r.getString("payload"), Payload.class), r.getString("lease_id"), r.getInt("attempt"),
                r.getLong("cursor_samples"), r.getBoolean("final_block"),
                new ArrayList<>(Arrays.asList(json.readValue(r.getString("fragments"), WorkerClient.Speech[].class))));
    }

    void runNext() {
        var candidates = db.queryForList("select id from team_transcription where " + RUNNABLE +
                " order by available_at,id limit 5", String.class);
        for (var id : candidates) {
            var lease = key();
            if (db.update("""
                    update team_transcription set state='RUNNING',lease_id=?,attempt=attempt+1,available_at=?
                    where id=? and
                    """ + RUNNABLE, lease, after(LEASE_SECONDS), id) == 0) continue;
            var rows = db.query("select * from team_transcription where id=? and lease_id=?", this::job, id, lease);
            if (rows.isEmpty()) continue;
            var current = rows.getFirst();
            if (current.attempt() > LIMIT) {
                db.update("""
                        update team_transcription set state='PAUSED',lease_id='',attempt=?,available_at=current_timestamp
                        where id=? and state='RUNNING' and lease_id=?
                        """, LIMIT, id, lease);
                return;
            }
            try (var ignored = ActorContext.bind(current.actor())) {
                process(current);
            } catch (AccessDeniedException denied) {
                purge(id, "RUNNING", lease);
            } catch (RuntimeException interrupted) {
                int attempts = current.attempt();
                int delay = switch (attempts) { case 1 -> 30; case 2 -> 120; default -> 600; };
                db.update("""
                        update team_transcription set state=?,available_at=?,lease_id=''
                        where id=? and lease_id=? and state='RUNNING'
                        """, attempts >= LIMIT ? "PAUSED" : "RETRY", after(attempts >= LIMIT ? 0 : delay), id, lease);
            }
            return;
        }
    }

    private void process(Job job) {
        var request = job.payload().request();
        var input = job.payload().input();
        meetings.validate(job.tenant(), request, true);
        var progress = new Progress(job);
        if (!progress.done) files.transcribe(input, job.location(), progress.cursor, progress::checkpoint);
        if (!progress.done) throw new IllegalStateException("转写中断");
        // Recheck lease and consent before any optional model call. A lost lease must not publish.
        requireCurrent(job);
        var chunks = job.speech().stream().map(s -> new WorkerClient.ParsedChunk(
                0, s.text(), Map.<String,Object>of("start_seconds", s.sample() / (double) RATE), "")).toList();
        var transcript = TeamMeetingTranscript.media(new WorkerClient.ParsedDocument(
                "recording", TeamMeetingFiles.mediaType(input), "", 0, chunks, List.of()));
        var capture = new TeamMeetingFiles.Capture(transcript, job.location(),
                TeamMeetingFiles.mediaType(input), job.expires());
        meetings.saveRecording(job.tenant(), request, job.id(), input, request.heldAt(), capture, () -> {
            // The meeting and the file become visible together or neither commits.
            check(db.update("""
                    update team_transcription set state='DONE',lease_id='',file_location='',fragments='[]',payload=''
                    where id=? and state='RUNNING' and lease_id=? and expires_at>current_timestamp
                    """, job.id(), job.lease()));
        });
    }

    private static void check(int changed) {
        if (changed != 1) throw new IllegalStateException("转写已停止");
    }

    private void requireCurrent(Job job) {
        check(db.update("""
                update team_transcription set available_at=?
                where id=? and lease_id=? and state='RUNNING' and expires_at>current_timestamp
                """, after(LEASE_SECONDS), job.id(), job.lease()));
    }

    private class Progress {
        final Job job;
        long cursor;
        boolean done;
        int characters;
        Progress(Job job) {
            this.job = job;
            cursor = job.cursor();
            done = job.done();
            characters = job.speech().stream().mapToInt(s -> s.text().length() + 12).sum();
        }

        void checkpoint(WorkerClient.AudioBlock block) {
            if (done || block.start() != cursor || block.end() <= cursor || block.end() - cursor > 120L * RATE
                    || block.end() > 12L * 3600 * RATE || block.segments() == null)
                throw new IllegalStateException("无效的录音片段");
            meetings.validate(job.tenant(), job.payload().request(), true);
            for (var speech : block.segments()) {
                if (speech.sample() < cursor || speech.sample() >= block.end() || speech.text().isBlank()
                        || (characters += speech.text().length() + 12) > 100000 || job.speech().size() >= 5000)
                    throw new IllegalStateException("转写片段无效或过长");
                job.speech().add(speech);
            }
            check(db.update("""
                    update team_transcription set cursor_samples=?,fragments=?,final_block=?,available_at=?
                    where id=? and lease_id=? and state='RUNNING' and cursor_samples=? and expires_at>current_timestamp
                    """, block.end(), json.writeValueAsString(job.speech()), block.done(), after(LEASE_SECONDS),
                    job.id(), job.lease(), cursor));
            cursor = block.end();
            done = block.done();
        }
    }

    private void purge(String id, String state, String lease) {
        db.update("""
                update team_transcription set state='PURGE',lease_id='',fragments='[]',payload='',available_at=current_timestamp
                where id=? and state=? and lease_id=?
                """, id, state, lease);
    }

    void clean() {
        db.update("delete from team_transcription where state='DONE' and expires_at<=current_timestamp");
        db.update("""
                update team_transcription set state='PURGE',lease_id='',fragments='[]',payload='',available_at=current_timestamp
                where state not in ('DONE','PURGE') and expires_at<=current_timestamp
                """);
        var revoked = db.queryForList("""
                select id from team_transcription j where state not in ('DONE','PURGE','UPLOADING')
                and not exists (select 1 from team_member m where m.tenant_id=j.tenant_id and m.username=j.owner and m.enabled=true)
                limit 100
                """, String.class);
        for (var id : revoked) {
            db.update("""
                    update team_transcription set state='PURGE',lease_id='',fragments='[]',payload='',available_at=current_timestamp
                    where id=? and state not in ('DONE','PURGE')
                    """, id);
        }
        // Paused jobs have no runner to enforce role, project or participant revocations.
        var paused = db.query("""
                select id,tenant_id,owner,payload from team_transcription
                where state='PAUSED' and available_at<=current_timestamp order by available_at limit 20
                """, (r,n) -> List.of(r.getString(1),r.getString(2),r.getString(3),r.getString(4)));
        for (var row : paused) {
            if (db.update("""
                    update team_transcription set available_at=? where id=? and state='PAUSED'
                    and available_at<=current_timestamp
                    """, after(60), row.getFirst()) == 0) continue;
            try (var ignored = ActorContext.bind(row.get(2))) {
                meetings.validate(row.get(1), json.readValue(row.get(3), Payload.class).request(), true);
            } catch (AccessDeniedException denied) {
                purge(row.getFirst(), "PAUSED", "");
            }
        }
        var removals = db.query("""
                select id,file_location from team_transcription where state='PURGE' and available_at<=current_timestamp
                order by available_at limit 30
                """, (r,n) -> List.of(r.getString(1), r.getString(2)));
        for (var removal : removals) {
            try {
                blobs.delete(removal.getLast());
                db.update("delete from team_transcription where id=? and state='PURGE'", removal.getFirst());
            } catch (RuntimeException failed) {
                db.update("update team_transcription set available_at=? where id=? and state='PURGE'", after(60), removal.getFirst());
                logFailure("storage cleanup");
            }
        }
    }
}
