package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** A personal review inside the active tenant. No chat, transcript, calendar or private workspace content. */
@RestController
@RequestMapping("/api/teamops/{tenant}/today")
public class TeamToday {
    public record Focus(String id, String title, String owner, String priority, String status,
                        Instant dueAt, long version, String reason) {}
    public record Queue(List<Focus> items, long total, long assigned, long risks) {}
    public record Change(String id, String title, String status, String actor, String action, Instant at) {}
    public record Changes(List<Change> items, long total) {}
    public record Decision(String id, String question, Instant dueAt, String status, String taskStatus, boolean needsHandover) {}
    public record Digest(Instant asOf, long revision, Instant lastReview, long since, Changes changes,
                         Queue queue, long decisionCount, List<Decision> decisions, TeamObjectives.Summary objectives,
                         List<TeamFollowThrough.Signal> signals,int signalCount,boolean signalsTruncated,
                         FollowUp<Blocker> blockers) {}
    public record Blocker(String id, String title, String owner, String reviewer, String status, long version,
                          Instant dueAt, boolean activeOwner, long waiting, String firstId, String firstTitle,
                          Instant firstDue, String reason) {}
    public record Mark(long revision, String requestId,
                       @tools.jackson.databind.annotation.JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed) {}
    public record FollowUp<T>(List<T> items, long total) {}
    private record Checkpoint(long revision, Instant marked) {}

    private final TeamDirectory directory;
    private final TaskQuery tasks;
    private final TeamDecisions decisions;
    private final TeamObjectives objectives;
    private final TeamEvents events;
    private final JdbcTemplate db;

    public TeamToday(TeamDirectory directory, TaskQuery tasks, TeamDecisions decisions,
                     TeamObjectives objectives, TeamEvents events, JdbcTemplate db) {
        this.directory = directory;
        this.tasks = tasks;
        this.decisions = decisions;
        this.objectives = objectives;
        this.events = events;
        this.db = db;
    }

    private long revision(String tenant) {
        return db.queryForObject("select revision from team_tenant where id=?",Long.class,tenant);
    }

    private Checkpoint checkpoint(TeamDirectory.Scope scope) {
        return db.query("select revision,marked_at from team_checkpoint where tenant_id=? and username=?",
                (rs,i) -> new Checkpoint(rs.getLong(1),rs.getTimestamp(2).toInstant()),scope.tenant(),scope.actor())
                .stream().findFirst().orElse(new Checkpoint(-1,null));
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Digest today(@PathVariable String tenant) {
        var scope = directory.scope(tenant);
        var now = Instant.now();
        var point = checkpoint(scope);
        var current = revision(tenant);
        var updates = point.marked == null ? new Changes(List.of(),0) : tasks.changes(scope,point.revision,current,1);
        var pending = decisions.pending(scope);
        var actions = pending.items().stream().map(d -> new Decision(d.id(),d.question(),d.dueAt(),
                d.status(),d.taskStatus(),d.needsHandover())).toList();
        var signals = tasks.signals(scope,now,1);
        return new Digest(now,current,point.marked,point.revision,updates,tasks.focus(scope,now,1),
                pending.total(),actions,objectives.risks(tenant),signals.items(),Math.toIntExact(signals.total()),false,
                tasks.blockers(scope,now,1));
    }

    // A fresh, authorized page. No client-supplied owner, project list or previous result IDs.
    @GetMapping("/follow-up")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public FollowUp<?> followUp(@PathVariable String tenant, @RequestParam String kind, @RequestParam int page) {
        if (page < 1 || page > 100000) throw new IllegalArgumentException("跟进页码无效");
        var scope = directory.scope(tenant);
        var now = Instant.now();
        return switch (kind) {
            case "SIGNALS" -> tasks.signals(scope, now, page);
            case "BLOCKERS" -> tasks.blockers(scope, now, page);
            case "TASKS" -> {
                var queue = tasks.focus(scope, now, page);
                yield new FollowUp<>(queue.items(),queue.total());
            }
            default -> throw new IllegalArgumentException("未知的跟进范围");
        };
    }

    @GetMapping("/changes")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Changes changes(@PathVariable String tenant, @RequestParam long since, @RequestParam long until,
                           @RequestParam int page) {
        var scope = directory.scope(tenant);
        if (page < 1 || since < 0 || until < since || until > revision(tenant))
            throw new IllegalArgumentException("回顾范围无效");
        if (since != checkpoint(scope).revision) throw new IllegalStateException("回顾起点已更新，请刷新");
        return tasks.changes(scope,since,until,page);
    }

    @PostMapping("/checkpoint")
    @Transactional
    public void mark(@PathVariable String tenant, @RequestBody Mark mark) {
        if (!mark.confirmed || mark.revision < 0) throw new IllegalArgumentException("请确认更新回顾起点");
        directory.scope(tenant);
        if (events.begin(tenant,mark.requestId,mark)!=null) return;
        var scope = directory.scope(tenant);
        if (mark.revision > revision(tenant)) throw new IllegalArgumentException("回顾版本无效");
        var old = checkpoint(scope);
        var now = Timestamp.from(Instant.now());
        // Only advance to the revision actually reviewed. An event arriving between
        // GET and POST is intentionally included next time. Never move back on retry.
        if (old.marked == null)
            db.update("insert into team_checkpoint(tenant_id,username,revision,marked_at) values(?,?,?,?)",
                    tenant,scope.actor(),mark.revision,now);
        else if (old.revision < mark.revision)
            db.update("update team_checkpoint set revision=?,marked_at=? where tenant_id=? and username=?",
                    mark.revision,now,tenant,scope.actor());
        events.emit(tenant,mark.requestId,"notice","checkpoint","REVIEW",Map.of("revision",mark.revision),List.of());
    }
}
