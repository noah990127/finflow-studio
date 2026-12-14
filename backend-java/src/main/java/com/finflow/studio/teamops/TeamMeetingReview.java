package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDirectory.blank;
import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.TeamMeetings.Meeting;

/** Human-only actions. Neither references nor delegation change the original host or task source. */
@RestController
@RequestMapping("/api/teamops/{tenant}/meetings/{id}")
public class TeamMeetingReview {
    public record Reference(String requestId, int version, String segmentId, String taskId, long taskVersion,
                            String releaseId, boolean confirmed) {}
    public record Access(String requestId, int version, int accessVersion, String action,
                         String deputy, List<String> inactiveParticipants, boolean confirmed) {}
    private record Command(String meeting, Object request) {}

    private final TeamMeetings meetings;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final JdbcTemplate db;

    public TeamMeetingReview(TeamMeetings meetings, TeamDirectory directory, TeamEvents events, JdbcTemplate db) {
        this.meetings = meetings;
        this.directory = directory;
        this.events = events;
        this.db = db;
    }

    @PostMapping("/reference")
    @Transactional
    public Meeting reference(@PathVariable String tenant, @PathVariable String id, @RequestBody Reference input) {
        if (!input.confirmed() || blank(input.segmentId()).isEmpty() || blank(input.taskId()).isEmpty())
            throw new IllegalArgumentException("请核对会议片段和任务");
        var replay = events.begin(tenant,input.requestId(),new Command(id,input));
        var current = meetings.detail(tenant,id);
        if (!current.canEdit) throw denied();
        if (replay != null) return current;
        if (current.version != input.version() || !"CONFIRMED".equals(current.status))
            throw new IllegalStateException("请查看最新已发布纪要后再操作");
        String segment = input.segmentId(), task = input.taskId();
        boolean release = !blank(input.releaseId()).isEmpty();
        if (release) {
            // A delayed retry cannot release a later reference, even if it points to the same task.
            if (!task.equals(current.linkedTasks.get(segment)) || !input.releaseId().equals(current.referenceIds.get(segment)))
                throw new IllegalStateException("关联已变化，请刷新");
            db.update("""
                    delete from team_meeting_reference where tenant_id=? and meeting_id=? and segment_id=? and link_id=?
                    """,tenant,id,segment,input.releaseId());
        } else {
            if (current.linkedTasks.containsKey(segment)) throw new IllegalStateException("该片段已有任务");
            var candidates = current.matches.getOrDefault(segment,List.of());
            var match = candidates.stream().filter(m -> m.id().equals(task)).findFirst().orElseThrow(TeamDirectory::denied);
            if (match.version() != input.taskVersion()) throw new IllegalStateException("任务已更新，请重新核对");
            db.update("""
                    insert into team_meeting_reference(tenant_id,meeting_id,segment_id,task_id,link_id,actor,linked_at)
                    values (?,?,?,?,?,?,?)
                    """,tenant,id,segment,task,UUID.randomUUID().toString(),directory.actor(),Timestamp.from(Instant.now()));
        }
        events.emit(tenant,input.requestId(),"meeting",id,release ? "UNLINK" : "LINK",
                Map.of("segmentId",segment,"taskId",task), List.of());
        return meetings.detail(tenant,id);
    }

    @PostMapping("/access")
    @Transactional
    public Meeting access(@PathVariable String tenant, @PathVariable String id, @RequestBody Access input) {
        if (!input.confirmed()) throw new IllegalArgumentException("请确认会议协管和参会范围");
        var replay = events.begin(tenant,input.requestId(),new Command(id,input));
        var current = meetings.detail(tenant,id);
        var actor = directory.actor();
        if (replay != null) return current;
        if (input.version() != current.version || input.accessVersion() != current.accessVersion)
            throw new IllegalStateException("纪要或协管权限已更新，请刷新后核对");
        var deputy = current.deputy;
        var notify = List.<String>of();
        var removed = List.<String>of();
        switch (blank(input.action())) {
            case "DEPUTY" -> {
                if (!current.canEdit || !actor.equals(current.host)) throw denied();
                deputy = blank(input.deputy());
                if (!deputy.isEmpty()) {
                    if (!current.deputies.contains(deputy)) throw denied();
                    notify = List.of(deputy);
                }
            }
            case "TAKE_OVER" -> {
                // Only a manager who already received published minutes may step in.
                if (!current.canTakeOver || !directory.scope(tenant).manages(current.unitId,current.projectId)) throw denied();
                deputy = actor;
            }
            case "PRUNE" -> {
                // Never add recipients. Do not remove anyone whose access was restored during review.
                if (!current.canEdit) throw denied();
                if (current.inactiveParticipants.isEmpty() || !current.inactiveParticipants.equals(input.inactiveParticipants()))
                    throw new IllegalStateException("参会权限已变化，请重新核对");
                removed = current.inactiveParticipants;
                if (removed.contains(deputy)) deputy = "";
                db.batchUpdate("""
                        delete from team_meeting_participant where tenant_id=? and meeting_id=? and username=?
                        """, removed, 100, (ps,user) -> {
                    ps.setString(1,tenant); ps.setString(2,id); ps.setString(3,user);
                });
            }
            default -> throw new IllegalArgumentException("不支持的会议权限操作");
        }
        // A revoked or reassigned member cannot regain an old appointment merely by returning.
        int personVersion = deputy.isEmpty() ? 0 : db.queryForObject("""
                select version from team_member where tenant_id=? and username=? and enabled=true
                """,Integer.class,tenant,deputy);
        if (current.accessVersion == 0) {
            db.update("""
                    insert into team_meeting_steward(tenant_id,meeting_id,deputy,deputy_version,version)
                    values (?,?,?,?,1)
                    """,tenant,id,deputy,personVersion);
        } else {
            db.update("""
                    update team_meeting_steward set deputy=?,deputy_version=?,version=version+1
                    where tenant_id=? and meeting_id=?
                    """,deputy,personVersion,tenant,id);
        }
        events.emit(tenant,input.requestId(),"meeting",id,input.action().strip(),
                Map.of("previous",current.deputy,"deputy",deputy,"removed",removed), notify);
        return meetings.detail(tenant,id);
    }
}
