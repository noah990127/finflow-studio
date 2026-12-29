package com.finflow.studio.teamops;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Tenant-scoped handoff from trusted intranet adapters. No vendor credentials or network I/O. */
@RestController
public class EnterpriseAgenda {
    public record Transcript(String externalId, String hostEmployeeId, List<String> participantEmployeeIds,
                             String unitId, String projectId, String title, String agenda, String transcript,
                             Instant heldAt, String timeZone, @JsonDeserialize(using = Flag.class) Boolean consent,
                             String calendarId, @JsonDeserialize(contentUsing = HostLine.class) List<Integer> verifiedHostLines,
                             @JsonInclude(JsonInclude.Include.NON_NULL) tools.jackson.databind.JsonNode verifiedSpeakerLines) { }
    public record Appointment(String externalId, String organizerEmployeeId,
                              @JsonDeserialize(using = Version.class) long version,
                              @JsonDeserialize(using = Flag.class) Boolean cancelled,
                              String title, Instant startsAt, Instant endsAt, String timeZone,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String seriesId) { }
    public record Receipt(String meetingId, String status, boolean replayed, int assignedCount) { }
    public record Change(long version, boolean cancelled, boolean replayed) { }

    public record Upcoming(String externalId, String title, Instant startsAt, Instant endsAt, String timeZone,
                           long version, String seriesId, String projectId, String binding,
                           long instanceVersion, long seriesVersion) { }
    public record Imported(String externalId, String title, Instant heldAt, String timeZone, String calendarId,
                           String meetingId, String status, int assignedCount) { }
    public record Draft(String meetingId,String title,Instant heldAt,String status,int assignedCount) {}
    public record MailCheck(String meetingId,String title,Instant heldAt,int version,String state) {}
    public record Agenda(List<Upcoming> upcoming, List<Imported> imports, List<Draft> desktopDrafts, List<MailCheck> mailChecks) { }

    // Never turn a fractional line number into a different speaker's authorization.
    static class HostLine extends ValueDeserializer<Integer> {
        @Override public Integer deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT) throw new IllegalArgumentException("发言行号须为整数");
            return parser.getIntValue();
        }
    }
    static class Version extends ValueDeserializer<Long> {
        @Override public Long deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT) throw new IllegalArgumentException("日程版本须为整数");
            return parser.getLongValue();
        }
    }
    static class Flag extends ValueDeserializer<Boolean> {
        @Override public Boolean deserialize(JsonParser parser, DeserializationContext context) {
            return parser.getBooleanValue();
        }
    }

    private final EnterprisePolicy policy;
    private final TeamDirectory directory;
    private final TeamMeetings meetings;
    private final TeamEvents events;
    private final JdbcClient jdbc;
    private final EnterpriseAutoAssign autoAssign;
    private final EnterpriseCalendarBindings bindings;
    private final tools.jackson.databind.ObjectReader transcripts;

    public EnterpriseAgenda(EnterprisePolicy policy, TeamDirectory directory, TeamMeetings meetings,
                            TeamEvents events, JdbcClient jdbc, EnterpriseAutoAssign autoAssign,
                            EnterpriseCalendarBindings bindings, tools.jackson.databind.ObjectMapper json) {
        this.policy = policy;
        this.directory = directory;
        this.meetings = meetings;
        this.events = events;
        this.jdbc = jdbc;
        this.autoAssign = autoAssign;
        this.bindings = bindings;
        transcripts = json.readerFor(Transcript.class).with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostMapping(value="/internal/teamops/{tenant}/welink/meetings",consumes={"application/json","application/*+json"})
    @Transactional
    public Receipt importMeeting(@PathVariable String tenant,
                                 @RequestHeader(value = "Authorization", required = false) String authorization,
                                 @RequestBody byte[] body) {
        policy.authorize(tenant, "welink", authorization);
        // Duplicate keys must not silently reattribute a line to another employee.
        Transcript source;
        try {
            source = transcripts.readValue(body);
        } catch (RuntimeException malformed) {
            throw new IllegalArgumentException("请核对会议输入格式，发言身份和行号不可重复");
        }
        if (source==null) throw new IllegalArgumentException("缺少会议内容");
        checkId(source.externalId());
        if (!Boolean.TRUE.equals(source.consent())) throw new IllegalArgumentException("请先确认已获转写处理授权");
        if (source.participantEmployeeIds() == null || source.participantEmployeeIds().size() > 1000)
            throw new IllegalArgumentException("须提供参会人工号列表，最多 1000 人");
        checkTime(source.heldAt(), source.timeZone());
        checkTitle(source.title());
        if (source.agenda() != null && (source.agenda().length() > 4000 || source.agenda().contains("\0")))
            throw new IllegalArgumentException("议程无效");
        if (source.transcript() == null || source.transcript().isBlank() || source.transcript().length() > 100_000
                || source.transcript().contains("\0")) throw new IllegalArgumentException("请输入不超过十万字的转写文本");
        if (source.verifiedHostLines() != null) {
            String[] lines = source.transcript().split("\\R", -1);
            var seen = new HashSet<Integer>();
            if (source.verifiedHostLines().size() > 5000 || source.verifiedHostLines().stream().anyMatch(line ->
                    line == null || line < 1 || line > lines.length || lines[line - 1].isBlank() || !seen.add(line)))
                throw new IllegalArgumentException("请核对主持人发言行号，须对应非空原文且不可重复");
        }

        String host = policy.username(tenant, source.hostEmployeeId());
        var people = source.participantEmployeeIds().stream().map(id -> policy.username(tenant, id)).toList();
        String owner = digest(source.hostEmployeeId());
        String key = "welink:" + digest(source.externalId());
        try (var ignored = ActorContext.bind(host)) {
            // TeamEvents serializes all writes for this tenant and hashes the complete source.
            // The source and the draft commit together, including on concurrent retries.
            String prior = events.begin(tenant, key, source);
            if (prior != null) {
                // The first import fixes the project. A retry rechecks access to that original scope.
                var original = meetings.detail(tenant, prior);
                if (!original.canEdit || !new HashSet<>(original.participants).equals(new HashSet<>(people))
                        || !directory.eligibleMembers(tenant, original.unitId, original.projectId).containsAll(people))
                    throw denied();
                return receipt(tenant, original, true);
            }
            String unit = source.unitId(), project = source.projectId();
            if (source.calendarId() != null) {
                checkId(source.calendarId());
                var scope = directory.scope(tenant);
                String mapped = bindings.projectForImport(scope, owner, source.calendarId());
                if (!mapped.isEmpty()) {
                    String mappedUnit = scope.projectUnits().get(mapped);
                    if ((!TeamDirectory.blank(project).isEmpty() && !mapped.equals(project))
                            || (!TeamDirectory.blank(unit).isEmpty() && !mappedUnit.equals(unit)))
                        throw new IllegalStateException("转写的项目或部门与日程关联不一致");
                    project = mapped;
                    unit = mappedUnit;
                }
            }
            // Event keys are actor-scoped, but a meeting instance may never move to another host.
            if (!jdbc.sql("""
                    select 1 from team_welink_import where tenant_id=? and (external_id=? or calendar_id=?)
                    """).params(tenant, source.externalId(), source.calendarId()).query(Integer.class).list().isEmpty())
                throw new IllegalStateException("会议实例或日程已关联");
            var request = new TeamMeetings.Request(key + ":draft", unit, project,
                    source.transcript(), false, source.timeZone(), source.title(), source.agenda(), people,
                    true, source.heldAt());
            var meeting = meetings.create(tenant, request, null);
            jdbc.sql("""
                    insert into team_welink_import(tenant_id,external_id,meeting_id,employee_hash,calendar_id,time_zone)
                    values(?,?,?,?,?,?)
                    """).params(tenant, source.externalId(), meeting.id, owner, source.calendarId(), source.timeZone()).update();
            var speakers = verifiedSpeakers(tenant, source, meeting);
            if (speakers != null)
                autoAssign.route(tenant, meeting, source.transcript(), source.verifiedHostLines(), speakers, source.timeZone());
            events.emit(tenant, key, "welink", meeting.id, "IMPORT", Map.of("linked", source.calendarId() != null), List.of());
            return receipt(tenant, meeting, false);
        }
    }

    private Map<Integer,String> verifiedSpeakers(String tenant, Transcript source, TeamMeetings.Meeting meeting) {
        if (source.verifiedSpeakerLines()==null) return Map.of();
        if (meeting.projectId.isBlank() || !meeting.projectId.equals(source.projectId())) return null;
        var lines=TeamSeriesProof.speakerLines(source.verifiedSpeakerLines(),source.transcript(),source.verifiedHostLines(),
                source.hostEmployeeId(),source.participantEmployeeIds());
        if (lines==null) return null;
        var speakers=new java.util.HashMap<Integer,String>();
        lines.forEach((line,id)->speakers.put(line,policy.username(tenant,id)));
        return speakers;
    }

    private Receipt receipt(String tenant, TeamMeetings.Meeting meeting, boolean replayed) {
        int assigned = jdbc.sql("""
                select count(*) from team_task where tenant_id=? and meeting_id=? and source_type='welink_auto'
                """).params(tenant, meeting.id).query(Integer.class).single();
        return new Receipt(meeting.id, meeting.status, replayed, assigned);
    }

    @PostMapping("/internal/teamops/{tenant}/outlook/calendar")
    @Transactional
    public Change calendar(@PathVariable String tenant,
                           @RequestHeader(value = "Authorization", required = false) String authorization,
                           @RequestBody Appointment source) {
        policy.authorize(tenant, "outlook", authorization);
        checkId(source.externalId());
        if (source.seriesId() != null) checkId(source.seriesId());
        if (source.version() < 1 || source.cancelled() == null)
            throw new IllegalArgumentException("请提供正整数版本和取消标志");
        if (source.cancelled()) {
            if (source.title() != null || source.startsAt() != null || source.endsAt() != null || source.timeZone() != null)
                throw new IllegalArgumentException("取消日程时请省略标题与时间");
        } else {
            checkTitle(source.title());
            checkTime(source.startsAt(), source.timeZone());
            checkTime(source.endsAt(), source.timeZone());
            if (!source.endsAt().isAfter(source.startsAt())) throw new IllegalArgumentException("请检查日程起止时间");
        }
        var organizer = policy.username(tenant, source.organizerEmployeeId());
        var owner = digest(source.organizerEmployeeId());
        var id = digest(source.externalId());
        var key = "outlook:" + id + ":" + source.version();
        try (var ignored = ActorContext.bind(organizer)) {
            var prior = events.begin(tenant, key, source);
            directory.scope(tenant);
            var current = jdbc.sql("""
                    select organizer,employee_hash,version,series_id from team_outlook_event where tenant_id=? and external_id=?
                    """).params(tenant, source.externalId()).query((r,n) -> {
                if (!organizer.equals(r.getString(1)) || !owner.equals(r.getString(2))) throw denied();
                if (source.seriesId() != null && r.getString(4) != null && !source.seriesId().equals(r.getString(4)))
                    throw new IllegalStateException("日程所属的周期系列不能变更");
                return r.getLong(3);
            }).optional().orElse(0L);
            if (source.version() < current) throw new IllegalStateException("日程版本已过期");
            if (prior != null) return new Change(current, source.cancelled(), true);
            var startsAt = source.cancelled() ? null : Timestamp.from(source.startsAt());
            var endsAt = source.cancelled() ? null : Timestamp.from(source.endsAt());
            if (current == 0) {
                jdbc.sql("""
                        insert into team_outlook_event(tenant_id,external_id,organizer,employee_hash,version,cancelled,
                        title,starts_at,ends_at,time_zone,series_id) values(?,?,?,?,?,?,?,?,?,?,?)
                        """).params(tenant, source.externalId(), organizer, owner, source.version(), source.cancelled(),
                        source.title(), startsAt, endsAt, source.timeZone(), source.seriesId()).update();
            } else {
                jdbc.sql("""
                        update team_outlook_event set version=?,cancelled=?,title=?,starts_at=?,ends_at=?,time_zone=?,
                            series_id=coalesce(?,series_id)
                        where tenant_id=? and external_id=?
                        """).params(source.version(), source.cancelled(), source.title(), startsAt, endsAt,
                        source.timeZone(), source.seriesId(), tenant, source.externalId()).update();
            }
            events.emit(tenant, key, "outlook", id, source.cancelled() ? "CANCEL" : "UPSERT",
                    Map.of("version", source.version()), List.of());
            return new Change(source.version(), source.cancelled(), false);
        }
    }

    // Locally imported minutes already belong to the workbench. They do not depend on
    // having a separate server-side WeLink transcript adapter or an Outlook employee map.
    private List<Draft> desktopDrafts(TeamDirectory.Scope scope) {
        record Candidate(String unit,String project,Draft draft) {}
        return jdbc.sql("""
                select m.unit_id,m.project_id,m.id,m.title,m.held_at,j.assigned
                from team_meeting m join team_device_job j on j.meeting_id=m.id
                join team_device d on d.id=j.device_id and j.work_scope=m.tenant_id and d.username=m.host
                where m.tenant_id=? and m.host=? and m.status='DRAFT'
                and j.kind='IMPORT' and j.state='SUCCEEDED' and j.unit_id=m.unit_id and j.project_id=m.project_id
                order by m.created_at desc,m.id limit 50
                """).params(scope.tenant(),scope.actor()).query((r,n)->new Candidate(r.getString(1),r.getString(2),
                new Draft(r.getString(3),r.getString(4),r.getTimestamp(5).toInstant(),"DRAFT",r.getInt(6))))
                .list().stream().filter(c->scope.manages(c.unit(),c.project())).map(Candidate::draft).distinct().toList();
    }

    // Only suggest a review. No addresses or content in this feed. Opening the meeting
    // re-evaluates the real delivery plan, including a new fingerprint after corrections.
    private List<MailCheck> mailChecks(TeamDirectory.Scope scope) {
        record Candidate(String unit,String project,MailCheck check) {}
        return jdbc.sql("""
                select m.unit_id,m.project_id,m.id,m.title,m.held_at,m.version,
                    case when j.state='UNCERTAIN' or (j.state='LEASED' and j.lease_until<=current_timestamp)
                              then 'UNCERTAIN'
                         when j.state='FAILED' then 'FAILED'
                         when j.id is not null then 'UPDATED' else 'REVIEW' end as delivery_state
                from team_meeting m left join team_connector_job j
                  on j.tenant_id=m.tenant_id and j.object_id=m.id and j.provider='outlook'
                  and j.attempt=(select max(c.attempt) from team_connector_job c
                    where c.tenant_id=m.tenant_id and c.object_id=m.id and c.provider='outlook')
                where m.tenant_id=? and m.host=? and m.status='CONFIRMED'
                  and (j.state='UNCERTAIN' or (j.state='LEASED' and j.lease_until<=current_timestamp)
                    or (m.created_at>=current_timestamp-interval '30' day and m.mail_skipped_version<>m.version
                      and (j.id is null or j.state='FAILED' or (j.state in ('SENT','CANCELLED') and j.object_version<m.version))
                      and exists(select 1 from team_meeting_participant p where p.tenant_id=m.tenant_id
                        and p.meeting_id=m.id and p.username<>m.host)))
                order by case when j.state in ('LEASED','UNCERTAIN') then 0 when j.state='FAILED' then 1 else 2 end,
                    m.created_at desc,m.id limit 50
                """).params(scope.tenant(),scope.actor()).query((r,n)->new Candidate(r.getString(1),r.getString(2),
                    new MailCheck(r.getString(3),r.getString(4),r.getTimestamp(5).toInstant(),r.getInt(6),r.getString(7))))
                .list().stream().filter(c->scope.manages(c.unit(),c.project())).map(Candidate::check).toList();
    }

    public record DismissMail(int version) {}
    @PostMapping("/api/teamops/{tenant}/agenda/{id}/skip-mail")
    @Transactional
    public void skipMail(@PathVariable String tenant,@PathVariable String id,@RequestBody DismissMail input) {
        var scope=directory.scope(tenant);
        var m=meetings.detail(tenant,id);
        if (!scope.actor().equals(m.host) || !scope.manages(m.unitId,m.projectId)) throw denied();
        if (jdbc.sql("""
                update team_meeting set mail_skipped_version=version
                where tenant_id=? and id=? and host=? and version=? and status='CONFIRMED'
                """).params(tenant,id,scope.actor(),input.version()).update()!=1)
            throw new IllegalStateException("纪要版本已变化，请刷新后核对");
    }

    @GetMapping("/api/teamops/{tenant}/agenda")
    @Transactional(readOnly = true)
    public Agenda agenda(@PathVariable String tenant) {
        var scope = directory.scope(tenant);
        var drafts=desktopDrafts(scope);
        String employee;
        try {
            employee = digest(policy.employeeId(tenant, scope.actor()));
        } catch (AccessDeniedException unmapped) {
            return new Agenda(List.of(), List.of(), drafts, List.of());
        }
        boolean calendar = policy.enabled(tenant, "outlook");
        List<Upcoming> upcoming = calendar ? bindings.upcoming(scope, employee) : List.of();
        List<MailCheck> checks=calendar?mailChecks(scope):List.of();
        if (!policy.enabled(tenant, "welink")) return new Agenda(upcoming, List.of(),drafts,checks);

        record Candidate(String unit, String project, Imported item) { }
        var imports = jdbc.sql("""
                select m.unit_id,m.project_id,w.external_id,m.title,m.held_at,w.time_zone,w.calendar_id,m.id,m.status,
                    (select count(*) from team_task t where t.tenant_id=m.tenant_id and t.meeting_id=m.id
                        and t.source_type='welink_auto') as assigned_count
                from team_welink_import w join team_meeting m on w.tenant_id=m.tenant_id and w.meeting_id=m.id
                where m.tenant_id=? and m.host=? and w.employee_hash=?
                order by m.created_at desc,m.id limit 50
                """).params(tenant, scope.actor(), employee).query((r,n) -> new Candidate(r.getString(1), r.getString(2),
                        new Imported(r.getString(3), r.getString(4), r.getTimestamp(5).toInstant(), r.getString(6),
                                calendar ? r.getString(7) : null, r.getString(8), r.getString(9), r.getInt(10)))).list();
        return new Agenda(upcoming, imports.stream().filter(row -> scope.manages(row.unit(), row.project()))
                .map(Candidate::item).toList(),drafts,checks);
    }

    static void checkId(String id) {
        if (id == null || id.isBlank() || id.length() > 512 || !id.equals(id.strip()) || id.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("会议实例编号无效");
    }

    private static void checkTitle(String title) {
        if (title == null || title.isBlank() || title.length() > 200 || title.contains("\0"))
            throw new IllegalArgumentException("会议标题须为 1 至 200 字");
    }

    private static void checkTime(Instant instant, String zone) {
        if (instant == null || zone == null || zone.length() > 64)
            throw new IllegalArgumentException("请提供会议时间和时区");
        try {
            int year = instant.atZone(ZoneId.of(zone)).getYear();
            if (year >= 1 && year <= 9999) return;
        } catch (DateTimeException invalid) { /* Report a generic input error. */ }
        throw new IllegalArgumentException("会议时间或时区无效");
    }

    static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
