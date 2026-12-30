package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.RateLimitException;
import com.finflow.studio.storage.BlobStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

import static com.finflow.studio.teamops.TeamDirectory.blank;
import static com.finflow.studio.teamops.TeamIntake.*;
import static com.finflow.studio.teamops.TeamMeetingTranscript.Segment;

/** TeamOps is the sole publisher. Model output and original transcripts are immutable inputs. */
@Service
public class TeamMeetings {
    public record Request(String requestId, String unitId, String projectId, String text, Boolean allowModel,
                          String timeZone, String title, String agenda, List<String> participants,
                          Boolean consent, Instant heldAt) {
        public Request {
            consent = Boolean.TRUE.equals(consent);
            allowModel = Boolean.TRUE.equals(allowModel);
        }
    }
    public record Confirmation(String requestId, int version, Minutes minutes, boolean confirmed) { }
    private record Command(String kind, Request request, TeamMeetingFiles.Input input) { }
    private record Publish(String meetingId, Confirmation request) { }
    public record Page(List<Meeting> items, long total) { }
    public record Recording(Path path, String type) { }
    public record Revision(int version, Minutes minutes, String actor, Instant createdAt,
                           Map<String,List<String>> minuteSources) { }
    public static final class Meeting {
        public String id, title, unitId, projectId, agenda, host, status, mode, warning;
        public int version, accessVersion;
        public String deputy;
        public boolean canTakeOver, matchesLimited;
        public List<String> deputies = List.of(), inactiveParticipants = List.of();
        public Map<String,List<TeamMeetingMatches.Match>> matches = Map.of();
        public Map<String,String> reviewReasons = Map.of();
        public Map<String,String> referenceIds = Map.of();
        public boolean canEdit, recordingAvailable;
        public Instant createdAt, heldAt, recordingExpiresAt;
        public List<String> participants = List.of();
        public List<Segment> segments = List.of();
        public List<Suggestion> items = List.of();
        public Map<String,String> linkedTasks = Map.of();
        public Minutes minutes;
        public Map<String,List<String>> minuteSources = Map.of();
    }

    private final TeamDirectory directory;
    private final TeamEvents events;
    private final TeamIntake intake;
    private final TeamMeetingMatches matches;
    private final TeamMeetingFiles files;
    private final BlobStore blobs;
    private final JdbcTemplate db;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Semaphore capacity = new Semaphore(4);
    private final Set<String> running = ConcurrentHashMap.newKeySet();

    public TeamMeetings(TeamDirectory directory, TeamEvents events, TeamIntake intake, TeamMeetingFiles files,
                        BlobStore blobs, JdbcTemplate db, JdbcClient jdbc, ObjectMapper json, TransactionTemplate tx,
                        TeamMeetingMatches matches) {
        this.directory = directory;
        this.events = events;
        this.intake = intake;
        this.files = files;
        this.blobs = blobs;
        this.db = db;
        this.jdbc = jdbc;
        this.json = json;
        this.tx = tx;
        this.matches = matches;
    }

    public Draft suggest(String tenant, Request request) {
        return loadDraft(tenant, prepare(tenant, request, null, false));
    }

    public Meeting create(String tenant, Request request, MultipartFile file) {
        return detail(tenant, prepare(tenant, request, file, true));
    }

    record Context(TeamDirectory.Scope scope, Set<String> eligible, List<String> participants, ZonedDateTime base) { }

    Context validate(String tenant, Request request, boolean meeting) {
        var scope = directory.scope(tenant);
        String unit = blank(request.unitId()), project = blank(request.projectId());
        scope.requireManage(unit, project);
        if (blank(request.requestId()).isEmpty() || request.requestId().length() > 128)
            throw new IllegalArgumentException("缺少有效的请求编号");
        if (meeting && (blank(request.title()).isEmpty() || request.title().length() > 200 || blank(request.agenda()).length() > 4000))
            throw new IllegalArgumentException("请填写会议标题（最多 200 字）和可选议程（最多 4000 字）");
        var participants = request.participants() == null ? List.<String>of() : request.participants();
        if (participants.size() > 1000 || participants.stream().anyMatch(p -> blank(p).isBlank()) ||
                new HashSet<>(participants).size() != participants.size())
            throw new IllegalArgumentException("参会人须有效、不重复，最多 1000 人");
        var eligible = directory.eligibleMembers(tenant, unit, project);
        if (!eligible.containsAll(participants)) throw denied();

        ZonedDateTime base;
        try {
            base = (meeting && request.heldAt() != null ? request.heldAt() : Instant.now())
                    .atZone(ZoneId.of(blank(request.timeZone()).isEmpty() ? "UTC" : request.timeZone()));
        } catch (DateTimeException ex) { throw new IllegalArgumentException("时间或时区无效"); }
        return new Context(scope, eligible, participants, base);
    }

    private String prepare(String tenant, Request request, MultipartFile file, boolean meeting) {
        return prepare(tenant,request,file,meeting,id -> {});
    }

    // The personal-device grant and lease must still be valid when the draft is written.
    void fromDevice(String tenant, Request request, java.util.function.Consumer<String> complete) {
        prepare(tenant,request,null,true,complete);
    }

    private String prepare(String tenant, Request request, MultipartFile file, boolean meeting,
                           java.util.function.Consumer<String> complete) {
        var context = validate(tenant, request, meeting);
        var scope = context.scope();
        String actor = scope.actor();
        var input = TeamMeetingFiles.inspect(request.text(), file, request.consent());
        var command = new Command(meeting ? "MEETING" : "INTAKE", request, input);
        // Already completed requests must not call the transcription or model service again.
        boolean seen = jdbc.sql("select count(*) from team_event where tenant_id=? and actor=? and request_id=?")
                .params(tenant, actor, request.requestId()).query(Long.class).single() > 0;
        if (seen) return tx.execute(status -> events.begin(tenant, request.requestId(), command));
        if (!running.add(actor)) throw new RateLimitException("已有整理任务进行中，请稍后重试");
        if (!capacity.tryAcquire()) {
            running.remove(actor);
            throw new RateLimitException("转写和整理任务繁忙，请稍后重试");
        }
        try {
            var id = UUID.randomUUID().toString();
            var capture = files.capture(tenant, id, input, request.text(), file);
            boolean committed = false;
            try {
                var result = save(tenant, request, meeting, id, input, context, capture, command, () -> complete.accept(id));
                committed = id.equals(result);
                return result;
            } finally {
                if (!committed) files.discard(capture.location());
            }
        } finally {
            capacity.release();
            running.remove(actor);
        }
    }

    void saveRecording(String tenant, Request request, String id, TeamMeetingFiles.Input input, Instant held,
                       TeamMeetingFiles.Capture capture, Runnable complete) {
        var current = validate(tenant, request, true);
        var context = new Context(current.scope(), current.eligible(), current.participants(),
                held.atZone(current.base().getZone()));
        save(tenant, request, true, id, input, context, capture, new Command("RECORDING", request, input), complete);
    }

    private String save(String tenant, Request request, boolean meeting, String id, TeamMeetingFiles.Input input,
                        Context context, TeamMeetingFiles.Capture capture, Command command, Runnable complete) {
        // Identity and project participants may have changed while reading a file or transcribing.
        var latest = request.allowModel() ? validate(tenant, request, meeting) : context;
        var scope = latest.scope();
        var actor = scope.actor();
        var participants = latest.participants();
        String unit = blank(request.unitId()), project = blank(request.projectId());
        var eligible = latest.eligible();
        var base = context.base();
        var people = new HashMap<String, String>();
        for (var member : directory.directory(scope).members())
            if (eligible.contains(member.username())) people.put(member.username(), member.displayName());
        var segments = meeting ? capture.transcript().splitDirectives(people, null).segments()
                : capture.transcript().segments();
        var run = intake.generate(segments, meeting, request.allowModel(), people, base, tenant);
        String prompt=meeting ? MeetingMinutesSkill.VERSION : PROMPT_VERSION;
        // Hold the tenant lock only while saving. Recheck authorization after external I/O.
        return tx.execute(status -> {
            var prior = events.begin(tenant, request.requestId(), command);
            directory.scope(tenant).requireManage(unit, project);
            if (prior != null) return prior;
            if (!directory.eligibleMembers(tenant, unit, project).containsAll(participants)) throw denied();
            var now = Timestamp.from(Instant.now());
            db.update("""
                    insert into team_intake_run(id,tenant_id,actor,request_id,mode,model_name,model_hash,
                    prompt_version,input_hash,result_json,elapsed_ms,created_at) values(?,?,?,?,?,?,?,?,?,?,?,?)
                    """, id, tenant, actor, request.requestId(), run.draft().mode(), run.model(), run.hash(),
                    prompt, input.hash(), json.writeValueAsString(run.draft()), run.elapsedMs(), now);
            if (meeting) {
                db.update("""
                        insert into team_meeting(id,tenant_id,host,title,agenda,unit_id,project_id,held_at,created_at,
                            status,version,transcript,transcript_version,consent,file_location,file_hash,file_bytes,media_type,retention_until)
                        values(?,?,?,?,?,?,?,?,?,'DRAFT',1,?,1,?,?,?,?,?,?)
                        """, id, tenant, actor, blank(request.title()), blank(request.agenda()), unit, project,
                        Timestamp.from(base.toInstant()), now, capture.transcript().raw(), request.consent(), capture.location(),
                        input.hash(), input.size(), capture.mediaType(), capture.expiresAt() == null ? null : Timestamp.from(capture.expiresAt()));
                saveTranscript(tenant, id, participants, segments);
                saveMinutes(tenant, id, 1, run.draft().minutes(), actor);
            }
            events.emit(tenant, request.requestId(), meeting ? "meeting" : "intake", id,
                    meeting ? "DRAFT" : "SUGGEST", Map.of("mode", run.draft().mode(), "prompt", prompt,
                    "items", run.draft().items().size(), "elapsedMs", run.elapsedMs(), "consent", request.consent()), List.of());
            complete.run();
            return id;
        });
    }

    private void saveTranscript(String tenant, String id, List<String> participants, List<Segment> segments) {
        if (!participants.isEmpty()) db.batchUpdate("""
                insert into team_meeting_participant(tenant_id,meeting_id,username) values(?,?,?)
                """, participants, 200, (ps, user) -> {
            ps.setString(1, tenant); ps.setString(2, id); ps.setString(3, user);
        });
        var indices = java.util.stream.IntStream.range(0, segments.size()).boxed().toList();
        db.batchUpdate("""
                insert into team_meeting_segment(id,tenant_id,meeting_id,ordinal_no,speaker,at_label,transcript)
                values(?,?,?,?,?,?,?)
                """, indices, 200, (ps, n) -> {
            var s = segments.get(n);
            ps.setString(1, s.id()); ps.setString(2, tenant); ps.setString(3, id);
            ps.setInt(4, n); ps.setString(5, s.speaker()); ps.setString(6, s.at()); ps.setString(7, s.text());
        });
    }

    private void saveMinutes(String tenant, String id, int version, Minutes minutes, String actor) {
        db.update("""
                insert into team_meeting_minutes(tenant_id,meeting_id,version,minutes_json,actor,created_at)
                values(?,?,?,?,?,?)
                """, tenant, id, version, json.writeValueAsString(minutes), actor, Timestamp.from(Instant.now()));
    }

    @Transactional
    public Meeting confirm(String tenant, String id, Confirmation request) {
        if (!request.confirmed() || request.minutes() == null) throw new IllegalArgumentException("须确认纪要内容及发布范围");
        request.minutes().validate();
        var prior = events.begin(tenant, request.requestId(), new Publish(id, request));
        var current = authorized(tenant, id);
        if (!current.canEdit) throw denied();
        if (prior != null) return detail(tenant, id);
        if (current.version != request.version()) throw new IllegalStateException("会议纪要已更新，请刷新后核对");
        var recipients = participants(tenant, id);
        if (!directory.eligibleMembers(tenant, current.unitId, current.projectId).containsAll(recipients))
            throw new IllegalStateException("参会人授权范围已变化，已停止发布");
        db.update("update team_meeting set version=version+1,status='CONFIRMED' where tenant_id=? and id=?", tenant, id);
        saveMinutes(tenant, id, current.version + 1, request.minutes(), directory.actor());
        events.emit(tenant, request.requestId(), "meeting", id, current.version == 1 ? "CONFIRM" : "CORRECT",
                Map.of("version", current.version + 1), recipients);
        return detail(tenant, id);
    }

    private static final String HEAD = """
            select id,title,unit_id,project_id,agenda,host,status,version,created_at,held_at,retention_until,
                (select s.deputy from team_meeting_steward s
                    join team_member u on u.tenant_id=s.tenant_id and u.username=s.deputy
                    join user_account a on a.username=u.username
                    where s.tenant_id=m.tenant_id and s.meeting_id=m.id and u.enabled=true
                    and a.enabled=true and s.deputy_version=u.version) deputy,
                (select s.version from team_meeting_steward s where s.tenant_id=m.tenant_id and s.meeting_id=m.id) access_version
            from team_meeting m
            """;

    private static Meeting row(ResultSet r, TeamDirectory.Scope scope) throws SQLException {
        var m = new Meeting();
        m.id = r.getString("id");
        m.title = r.getString("title");
        m.unitId = r.getString("unit_id");
        m.projectId = r.getString("project_id");
        m.agenda = r.getString("agenda");
        m.host = r.getString("host");
        m.status = r.getString("status");
        m.version = r.getInt("version");
        m.createdAt = r.getTimestamp("created_at").toInstant();
        m.heldAt = r.getTimestamp("held_at").toInstant();
        m.deputy = blank(r.getString("deputy"));
        m.accessVersion = r.getInt("access_version");
        m.canEdit = (m.host.equals(scope.actor()) || m.deputy.equals(scope.actor()))
                && scope.manages(m.unitId, m.projectId);
        var retention = r.getTimestamp("retention_until");
        if (m.canEdit && m.host.equals(scope.actor()) && retention != null) {
            m.recordingExpiresAt = retention.toInstant();
            m.recordingAvailable = m.recordingExpiresAt.isAfter(Instant.now());
        }
        return m;
    }

    private Meeting authorized(String tenant, String id) {
        var scope = directory.scope(tenant);
        var meeting = jdbc.sql(HEAD + " where tenant_id=? and id=?").params(tenant, id)
                .query((rs,n) -> row(rs, scope)).optional().orElseThrow(TeamMeetings::denied);
        if (!meeting.canEdit && (!"CONFIRMED".equals(meeting.status)
                || !participants(tenant, id).contains(scope.actor())
                || !directory.eligible(tenant, scope.actor(), meeting.unitId, meeting.projectId))) throw denied();
        return meeting;
    }

    private List<String> participants(String tenant, String id) {
        return jdbc.sql("""
                select username from team_meeting_participant where tenant_id=? and meeting_id=? order by username
                """).params(tenant,id).query(String.class).list();
    }

    private record Visibility(String where, Map<String,Object> params) { }

    private Visibility visibility(TeamDirectory.Scope scope) {
        var tenant = scope.tenant();
        var parents = TeamDirectory.parents(directory.units(tenant));
        var eligible = new HashSet<>(scope.managedUnits());
        eligible.add("");
        eligible.addAll(TeamDirectory.ancestors(parents, scope.primaryUnit()));
        jdbc.sql("select unit_id from team_affiliation where tenant_id=? and username=?")
                .params(tenant, scope.actor()).query(String.class).list()
                .forEach(id -> eligible.addAll(TeamDirectory.ancestors(parents, id)));
        // Empty sets use an impossible ID so SQL IN never expands to an invalid IN ().
        Map<String,Object> params = Map.of("tenant", tenant, "actor", scope.actor(), "managed", ids(scope.managedUnits()),
                "projects", ids(scope.managedProjects()), "eligible", eligible, "visible", ids(scope.visibleProjects()));
        var where = """
                where m.tenant_id=:tenant and (
                    ((m.host=:actor or exists (select 1 from team_meeting_steward s
                        join team_member u on u.tenant_id=s.tenant_id and u.username=s.deputy
                        where s.tenant_id=m.tenant_id and s.meeting_id=m.id and s.deputy=:actor
                        and s.deputy_version=u.version)) and (
                        (m.project_id='' and m.unit_id in (:managed)) or m.project_id in (:projects)
                    ))
                    or (m.status='CONFIRMED' and exists (
                        select 1 from team_meeting_participant p where p.tenant_id=m.tenant_id and
                        p.meeting_id=m.id and p.username=:actor
                    ) and ((m.project_id='' and m.unit_id in (:eligible)) or m.project_id in (:visible)))
                ) and (m.project_id='' or exists (
                    select 1 from team_project t where t.tenant_id=m.tenant_id and t.id=m.project_id
                    and coalesce(t.unit_id,'')=m.unit_id
                ))
                """;
        return new Visibility(where, params);
    }

    @Transactional(readOnly = true)
    public List<TeamMeetingLookup.Entry> scheduled(TeamDirectory.Scope scope, Instant start, Instant end,
                                                    String project, String unit, String topic) {
        var filter = visibility(scope);
        return jdbc.sql("select m.title,m.held_at,m.id,m.status from team_meeting m " + filter.where() + """
                and m.held_at>=:start and m.held_at<:end
                and lower(m.title) like :keyword escape '!'
                and (:project='' or m.project_id=:project) and (:unit='' or m.unit_id=:unit)
                order by m.held_at,m.id limit 51
                """).params(filter.params()).param("start",Timestamp.from(start)).param("end",Timestamp.from(end))
                .param("keyword",CrewNativeSources.containsLiteral(topic))
                .param("project",project).param("unit",unit).query((r,n) -> new TeamMeetingLookup.Entry(
                        r.getString(1),r.getTimestamp(2).toInstant(),null,r.getString(3),
                        "CONFIRMED".equals(r.getString(4)) ? "会议记录" : "我的草稿")).list();
    }

    // Use exactly the same host/steward and project checks as the meeting detail.
    // A future draft is a plan, not minutes awaiting confirmation.
    List<TeamMorning.Item> pendingMinutes(TeamDirectory.Scope scope, String tenantName, Instant now) {
        var filter = visibility(scope);
        return jdbc.sql("select m.id,m.title,m.version,m.held_at from team_meeting m " + filter.where() + """
                and m.status='DRAFT' and m.held_at<=:now
                order by m.held_at desc,m.id limit 6
                """).params(filter.params()).param("now",Timestamp.from(now))
                .query((r,n)->new TeamMorning.Item("MINUTES",scope.tenant(),tenantName,r.getString(1),r.getString(2),
                        "DRAFT",r.getTimestamp(4).toInstant(),r.getLong(3),"")).list();
    }

    Optional<String> latestPublished(TeamDirectory.Scope scope,Instant now,String project,String unit,String title) {
        var filter=visibility(scope);
        return jdbc.sql("""
                select m.title,m.held_at,m.version,d.minutes_json from team_meeting m
                join team_meeting_minutes d on d.tenant_id=m.tenant_id and d.meeting_id=m.id and d.version=m.version
                """+filter.where()+"""
                and m.status='CONFIRMED' and m.held_at<=:now and lower(m.title) like :keyword escape '!'
                and (:project='' or m.project_id=:project) and (:unit='' or m.unit_id=:unit)
                order by m.held_at desc,m.id limit 1
                """).params(filter.params()).param("keyword",CrewNativeSources.containsLiteral(title))
                .param("now",Timestamp.from(now)).param("project",project).param("unit",unit).query((r,n)->{
                    var notes=json.readValue(r.getString(4),Minutes.class);
                    var summary=new StringBuilder(r.getString(1)).append(" · ").append(r.getTimestamp(2).toInstant())
                            .append(" · 已发布纪要 v").append(r.getInt(3));
                    for (var section : List.of(Map.entry("议题",notes.topics()), Map.entry("事实",notes.facts()),
                            Map.entry("观点",notes.opinions()), Map.entry("决策",notes.decisions()),
                            Map.entry("风险",notes.risks()), Map.entry("待澄清",notes.questions())))
                        if (!section.getValue().isEmpty()) summary.append("\n").append(section.getKey()).append(" ")
                                .append(String.join("，",section.getValue()));
                    return summary.toString();
                }).optional();
    }

    @Transactional(readOnly = true)
    List<String> publishedForCrew(String tenant,String keyword) {
        if (keyword==null || keyword.isBlank()) return List.of();
        return confirmedForCrew(tenant,keyword,false).stream().map(CrewNotes::text).toList();
    }

    record CrewNotes(String id,int version,String text) {}

    @Transactional(readOnly = true)
    List<CrewNotes> confirmedForCrew(String tenant,String keyword,boolean includeProject) {
        var filter=visibility(directory.scope(tenant));
        return jdbc.sql("""
                select m.title,m.held_at,d.minutes_json,m.id,m.version from team_meeting m
                join team_meeting_minutes d on d.tenant_id=m.tenant_id and d.meeting_id=m.id and d.version=m.version
                """+filter.where()+"""
                and m.status='CONFIRMED' and (lower(m.title) like :keyword escape '!'
                    or (:includeProject and exists (select 1 from team_project p where p.tenant_id=m.tenant_id
                        and p.id=m.project_id and lower(p.name) like :keyword escape '!')))
                order by m.held_at desc,m.id limit 3
                """).params(filter.params()).param("keyword",CrewNativeSources.containsLiteral(keyword))
                .param("includeProject",includeProject)
                .query((r,n)->{
                    var notes=json.readValue(r.getString(3),Minutes.class);
                    String text=r.getString(1)+" · "+r.getTimestamp(2).toInstant()+"\n决策 "+String.join("，",notes.decisions())+
                            "\n事实 "+String.join("，",notes.facts())+"\n风险 "+String.join("，",notes.risks())+
                            "\n待确认 "+String.join("，",notes.questions());
                    return new CrewNotes(r.getString(4),r.getInt(5),text);
                }).list();
    }

    @Transactional(readOnly=true)
    public Set<String> visibleIds(String tenant, Collection<String> ids) {
        if (ids.isEmpty()) return Set.of();
        var filter = visibility(directory.scope(tenant));
        return jdbc.sql("select id from team_meeting m " + filter.where() + " and m.id in (:ids)")
                .params(filter.params()).param("ids", ids).query(String.class).set();
    }

    @Transactional(readOnly = true)
    public Page list(String tenant, int page) {
        if (page < 1 || page > 1_000_000) throw new IllegalArgumentException("页码无效");
        var scope = directory.scope(tenant);
        var filter = visibility(scope);
        String where = filter.where();
        var params = filter.params();
        var total = jdbc.sql("select count(*) from team_meeting m " + where).params(params).query(Long.class).single();
        var items = jdbc.sql(HEAD + where + " order by m.created_at desc,m.id limit 20 offset :offset")
                .params(params).param("offset", (page - 1) * 20).query((rs,n) -> row(rs, scope)).list();
        if (!items.isEmpty()) {
            var people = new HashMap<String, List<String>>();
            jdbc.sql("""
                    select meeting_id,username from team_meeting_participant
                    where tenant_id=:tenant and meeting_id in (:meetings) order by username
                    """).param("tenant", tenant).param("meetings", items.stream().map(m -> m.id).toList())
                    .query((rs,n) -> people.computeIfAbsent(rs.getString(1), key -> new ArrayList<>()).add(rs.getString(2))).list();
            items.forEach(m -> m.participants = people.getOrDefault(m.id, List.of()));
        }
        return new Page(items, total);
    }

    private static Set<String> ids(Set<String> ids) { return ids.isEmpty() ? Set.of("-") : ids; }

    // Only the importing host can count these suggestions. Avoid a full task-matching
    // pass for every automatic draft that did not request assignment.
    List<Suggestion> deviceSuggestions(String tenant,String id) {
        return jdbc.sql("select result_json from team_intake_run where tenant_id=? and id=? and actor=?")
                .params(tenant,id,directory.actor()).query((rs,n)->json.readValue(rs.getString(1),Draft.class).items()).single();
    }

    private Draft loadDraft(String tenant, String id) {
        return jdbc.sql("select result_json from team_intake_run where tenant_id=? and id=?")
                .params(tenant, id).query((rs,n) -> json.readValue(rs.getString(1), Draft.class)).single();
    }

    // Reuse the same authorization and published version, without loading the private transcript.
    Meeting minutesForDelivery(String tenant, String id) {
        var meeting = readMinutes(tenant, id);
        // A deputy can publish internally, but cannot act as the host in their mailbox.
        meeting.canEdit &= directory.actor().equals(meeting.host);
        return meeting;
    }

    record ActionItem(String id, String title, String owner, String status, int progress, Instant dueAt,
                      Instant updatedAt, long version) {}

    // The importing host still needs management rights to this exact scope. For a group email
    // additionally require a direct task relationship for every current, eligible recipient.
    List<ActionItem> actionItems(String tenant, Meeting meeting, boolean mail) {
        var scope=directory.scope(tenant);
        if (!meeting.canEdit || !scope.actor().equals(meeting.host)) throw denied();
        scope.requireManage(meeting.unitId,meeting.projectId);
        String visibility=mail ? """
                and t.status not in ('DRAFT','PENDING_CONFIRMATION','CANCELLED')
                and not exists (
                    select 1 from team_meeting_participant p
                    where p.tenant_id=t.tenant_id and p.meeting_id=? and p.username<>?
                      and p.username<>t.owner and p.username<>t.reviewer
                      and not exists(select 1 from team_collaborator c where c.tenant_id=t.tenant_id
                          and c.task_id=t.id and c.username=p.username))
                """ : " and t.status not in ('ACCEPTED','CANCELLED') ";
        var args=new ArrayList<Object>(List.of(tenant,meeting.unitId,meeting.projectId,meeting.id,meeting.id));
        if (mail) args.addAll(List.of(meeting.id,meeting.host));
        return db.query("""
                select t.id,t.title,coalesce(nullif(u.display_name,''),t.owner),t.status,t.progress,t.due_at,
                       t.updated_at,t.version
                from team_task t left join team_member u on u.tenant_id=t.tenant_id and u.username=t.owner
                where t.tenant_id=? and t.unit_id=? and t.project_id=?
                  and (t.meeting_id=? or exists(select 1 from team_meeting_reference r where r.tenant_id=t.tenant_id
                       and r.meeting_id=? and r.task_id=t.id))
                """+visibility+" order by t.due_at nulls last,t.id limit 101",
                (r,n)->new ActionItem(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getInt(5),
                        TaskQuery.instant(r,"due_at"),TaskQuery.instant(r,"updated_at"),r.getLong(8)),args.toArray());
    }

    private Meeting readMinutes(String tenant, String id) {
        var meeting = authorized(tenant, id);
        meeting.participants = participants(tenant, id);
        meeting.minutes = jdbc.sql("""
                select minutes_json from team_meeting_minutes where tenant_id=? and meeting_id=? and version=?
                """).params(tenant, id, meeting.version)
                .query((rs,n) -> json.readValue(rs.getString(1), Minutes.class)).single();
        return meeting;
    }

    @Transactional(readOnly = true)
    public Meeting detail(String tenant, String id) {
        var meeting = readMinutes(tenant, id);
        var actor = directory.actor();
        if (meeting.canEdit || "CONFIRMED".equals(meeting.status)) {
            var managers = directory.recipients(tenant, meeting.unitId, meeting.projectId);
            meeting.canTakeOver = !meeting.canEdit && managers.contains(actor) && meeting.participants.contains(actor)
                    && !managers.contains(meeting.host) && !managers.contains(meeting.deputy);
            if (meeting.canEdit) {
                var enabled = directory.eligibleMembers(tenant, meeting.unitId, meeting.projectId);
                meeting.inactiveParticipants = meeting.participants.stream().filter(p -> !enabled.contains(p)).toList();
                if (meeting.host.equals(actor)) meeting.deputies = meeting.participants.stream()
                        .filter(p -> !p.equals(actor) && managers.contains(p)).toList();
            }
        }
        meeting.segments = jdbc.sql("""
                select id,speaker,at_label,transcript from team_meeting_segment
                where tenant_id=? and meeting_id=? order by ordinal_no
                """).params(tenant, id).query((rs,n) ->
                new Segment(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4))).list();
        var draft = loadDraft(tenant, id);
        meeting.mode = draft.mode();
        meeting.minuteSources = MeetingMinutesSkill.publishedSources(draft,meeting.minutes);
        meeting.warning = meeting.canEdit ? draft.warning() : "";
        if (meeting.canEdit) {
            var links = new HashMap<String,String>();
            jdbc.sql("""
                    select segment_id,id from team_task where tenant_id=? and meeting_id=? and unit_id=? and project_id=?
                    """).params(tenant, id, meeting.unitId, meeting.projectId)
                    .query((rs,n) -> links.put(rs.getString(1), rs.getString(2))).list();
            var references = new HashMap<String,String>();
            jdbc.sql("""
                    select r.segment_id,r.task_id,r.link_id from team_meeting_reference r
                    join team_task t on t.tenant_id=r.tenant_id and t.id=r.task_id
                    where r.tenant_id=? and r.meeting_id=? and t.unit_id=? and t.project_id=?
                    """).params(tenant,id,meeting.unitId,meeting.projectId)
                    .query((rs,n) -> {
                        links.put(rs.getString(1),rs.getString(2));
                        return references.put(rs.getString(1),rs.getString(3));
                    }).list();
            meeting.referenceIds = references;
            meeting.reviewReasons = EnterpriseAutoAssign.reviewReasons(meeting.segments);
            meeting.linkedTasks = links;
            meeting.items = draft.items().stream().map(s -> s.linked(links.get(s.segmentId()))).toList();
            matches.annotate(tenant, meeting);
        }
        return meeting;
    }

    public Revision revision(String tenant, String id, int version) {
        var meeting = authorized(tenant, id);
        if (((!meeting.canEdit || !meeting.host.equals(directory.actor())) && version == 1 && meeting.version > 1) || version < 1 || version > meeting.version) throw denied();
        var draft=loadDraft(tenant,id);
        return jdbc.sql("""
                select minutes_json,actor,created_at from team_meeting_minutes
                where tenant_id=? and meeting_id=? and version=?
                """).params(tenant, id, version)
                .query((rs,n) -> {
                    var notes=json.readValue(rs.getString(1), Minutes.class);
                    return new Revision(version, notes, rs.getString(2), rs.getTimestamp(3).toInstant(),
                            MeetingMinutesSkill.publishedSources(draft,notes));
                }).single();
    }

    public boolean visible(String tenant, String meetingId) {
        try {
            authorized(tenant, meetingId);
            return true;
        } catch (AccessDeniedException ex) {
            return false;
        }
    }

    public Map<String, Object> source(String tenant, String meetingId, String segmentId, String unitId, String projectId) {
        var m = authorized(tenant, meetingId);
        if (!m.canEdit || !m.unitId.equals(blank(unitId)) || !m.projectId.equals(blank(projectId))) throw denied();
        if (!"CONFIRMED".equals(m.status)) throw new IllegalStateException("请先确认会议纪要");
        if (!jdbc.sql("select 1 from team_meeting_reference where tenant_id=? and meeting_id=? and segment_id=?")
                .params(tenant,meetingId,blank(segmentId)).query(Integer.class).list().isEmpty())
            throw new IllegalStateException("此段已关联原任务。若需另建，请先取消关联");
        return jdbc.sql("""
                select speaker,at_label,transcript from team_meeting_segment
                where tenant_id=? and meeting_id=? and id=?
                """).params(tenant,meetingId,blank(segmentId)).query((rs,n) -> Map.<String,Object>of(
                "speaker",rs.getString(1), "at",rs.getString(2), "text",rs.getString(3),
                "segmentId",segmentId, "meetingId",meetingId)).optional().orElseThrow(TeamMeetings::denied);
    }

    public Recording recording(String tenant, String id) {
        var meeting = authorized(tenant, id);
        if (!meeting.canEdit || !meeting.recordingAvailable) throw denied();
        var file = jdbc.sql("""
                select file_location,media_type from team_meeting
                where tenant_id=? and id=? and retention_until>? and file_location<>''
                """).params(tenant, id, Timestamp.from(Instant.now())).query((rs,n) -> List.of(rs.getString(1),rs.getString(2)))
                .optional().orElseThrow(TeamMeetings::denied);
        return new Recording(blobs.materialize(file.getFirst()),file.getLast());
    }

    private static AccessDeniedException denied() { return new AccessDeniedException("无权访问会议或片段"); }
}
