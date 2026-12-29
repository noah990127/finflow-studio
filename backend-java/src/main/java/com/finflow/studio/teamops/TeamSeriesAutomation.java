package com.finflow.studio.teamops;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.RateLimitException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.*;
import java.util.*;

import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamDeviceQueue.*;
import static com.finflow.studio.teamops.TeamDirectory.blank;

/** Standing consent is scoped to one owner, one device, one series and one project.
 * The workstation discovers occurrences. Only the server can turn one into an IMPORT lease. */
@Service
class TeamSeriesAutomation {
    record Edit(String requestId,
                @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed, int version,
                @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean enabled,
                @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean allowModel,
                @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean autoAssign, int days, String criteria,
                @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean recover) {
        Edit(String requestId,boolean confirmed,int version,boolean enabled,boolean allowModel,
             boolean autoAssign,int days,String criteria) {
            this(requestId,confirmed,version,enabled,allowModel,autoAssign,days,criteria,false);
        }
    }
    record Status(boolean enabled,int version,boolean allowModel,boolean autoAssign,int days,String criteria,
                  Instant since,Instant lastCheckAt,Instant lastAt,String lastState,String meetingId,
                  int assigned,boolean assignmentAvailable,boolean recover,
                  Instant checkedAt,Instant checkFailedAt,LocalDate historyThrough,boolean reporting,
                  Instant heldAt,String review,Integer pending) {}
    record Result(Instant heldAt,Instant lastAt,String lastState,String meetingId,int assigned,
                  String review,Integer pending,int attempts) {}
    record History(List<Result> items,boolean more) {}
    record Rule(String id,int version,String seriesHash,Instant since) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Plan(List<Rule> rules,List<String> dates,String scanId,List<String> historyBindings) {}
    record Checked(String scanId,@JsonDeserialize(using=TeamDecisions.Confirmation.class) Boolean success) {}
    private record Schedule(Rule rule,LocalDate extra) {}
    record Ready(String bindingId,int version,String meetingId,String seriesId,String title,Instant heldAt,Instant endedAt) {}
    private record Change(String device,String binding,Edit edit) {}
    private record Queued(String device,String binding,int version,String source) {}
    private record Attempt(String state,Instant created) {}
    private final TeamDevices devices;
    private final TeamDeviceBindings bindings;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final TeamSeriesProof proof;
    private final TeamMeetings meetings;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ZoneId zone;

    TeamSeriesAutomation(TeamDevices devices,TeamDeviceBindings bindings,TeamDirectory directory,TeamEvents events,
                         TeamSeriesProof proof,TeamMeetings meetings,JdbcTemplate db,ObjectMapper json,
                         @Value("${finflow.teamops.zone:Asia/Shanghai}") String zone) {
        this.devices=devices;
        this.bindings=bindings;
        this.directory=directory;
        this.events=events;
        this.proof=proof;
        this.meetings=meetings;
        this.db=db;
        this.json=json;
        this.zone=ZoneId.of(zone);
    }

    private static Instant stamp(ResultSet row,String field) throws SQLException {
        var value=row.getTimestamp(field);
        return value==null ? null : value.toInstant();
    }
    static Status status(ResultSet row,boolean canAssign) throws SQLException {
        if (!"CLI".equals(row.getString("meeting_source")) || !"SERIES".equals(row.getString("binding_scope"))) return null;
        String state=blank(row.getString("last_state"));
        return new Status(row.getBoolean("auto_enabled"),row.getInt("auto_version"),
                row.getBoolean("auto_model"),row.getBoolean("auto_assign"),row.getInt("auto_days"),
                row.getString("auto_criteria"),stamp(row,"auto_since"),stamp(row,"last_check"),stamp(row,"job_at"),
                "SUCCEEDED".equals(state) ? blank(row.getString("auto_result")) : state,
                blank(row.getString("meeting_id")),row.getInt("assigned"),canAssign,row.getBoolean("auto_recover"),
                stamp(row,"scan_ok"),stamp(row,"scan_failed"),row.getObject("history_done",LocalDate.class),
                row.getString("scan_id")!=null || row.getTimestamp("scan_ok")!=null || row.getTimestamp("scan_failed")!=null,
                stamp(row,"auto_held_at"),row.getString("auto_review"),row.getObject("auto_pending",Integer.class));
    }

    private TeamDeviceBindings.Binding readable(String tenant,String deviceId,String bindingId) {
        var owner=devices.owner(tenant);
        var device=devices.project(devices.lookup(deviceId,false),owner);
        cli(device);
        var b=bindings.index(owner,directory.scope(tenant),deviceId,null).binding(bindingId);
        if (b==null || !b.deviceId().equals(deviceId) || b.automation()==null) throw TeamDirectory.denied();
        return b;
    }

    record Recap(String meetingId,Instant heldAt,int pending,List<TeamMeetings.ActionItem> items,boolean more) {}

    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Recap recap(String tenant,String deviceId,String bindingId,Instant before) {
        var binding=readable(tenant,deviceId,bindingId);
        var now=Instant.now();
        var latest=db.queryForList("""
                select j.meeting_id from team_device_job j join team_meeting m on m.tenant_id=? and m.id=j.meeting_id
                where j.series_binding=? and j.device_id=? and j.kind='IMPORT' and j.state='SUCCEEDED'
                  and j.project_id=? and j.unit_id=? and m.project_id=j.project_id and m.unit_id=j.unit_id
                  and m.host=? and j.auto_held_at<?
                order by j.auto_held_at desc,j.id desc limit 1
                """,String.class,tenant,bindingId,deviceId,binding.projectId(),binding.unitId(),directory.actor(),
                time(before==null || before.isAfter(now) ? now : before));
        if (latest.isEmpty()) return new Recap("",null,0,List.of(),false);
        var meeting=meetings.detail(tenant,latest.getFirst());
        var tasks=meetings.actionItems(tenant,meeting,false);
        int pending=(int)meeting.items.stream().filter(item->!meeting.linkedTasks.containsKey(item.segmentId())).count();
        return new Recap(meeting.id,meeting.heldAt,pending,tasks.stream().limit(100).toList(),tasks.size()>100);
    }

    // Backfill can enqueue an older occurrence after a newer one. Show by actual meeting time,
    // collapse retries of a given occurrence and never expose an external ID, transcript or proof.
    @Transactional(readOnly=true)
    public History history(String tenant,String deviceId,String bindingId,int page) {
        check(page>=1 && page<=10000,"页码无效");
        var b=readable(tenant,deviceId,bindingId);
        var rows=db.query("""
                select * from (
                    select id,created_at,auto_held_at,state,auto_result,meeting_id,assigned,auto_review,auto_pending,
                           row_number() over(partition by auto_source order by created_at desc,id desc) as attempt_rank,
                           count(*) over(partition by auto_source) as attempt_count
                    from team_device_job
                    where series_binding=? and device_id=? and project_id=? and unit_id=? and kind='IMPORT'
                      and auto_source is not null and created_at>=?
                ) recent where attempt_rank=1
                order by coalesce(auto_held_at,created_at) desc,id desc limit 11 offset ?
                """,(r,i)->new Result(stamp(r,"auto_held_at"),stamp(r,"created_at"),
                        "SUCCEEDED".equals(r.getString("state"))?r.getString("auto_result"):r.getString("state"),
                        r.getString("meeting_id"),r.getInt("assigned"),r.getString("auto_review"),
                        r.getObject("auto_pending",Integer.class),r.getInt("attempt_count")),
                bindingId,deviceId,b.projectId(),b.unitId(),time(Instant.now().minus(Duration.ofDays(30))),(page-1)*10);
        return new History(rows.stream().limit(10).toList(),rows.size()>10);
    }

    static void cancel(JdbcTemplate db,String binding) {
        db.update("""
                update team_device_job set state='CANCELLED',payload='{}',source_hash=null,lease_until=null
                where series_binding=? and state in ('QUEUED','RUNNING')
                """,binding);
    }

    private static void cli(Device d) {
        if (!d.active() || !"CLI".equals(d.meetingSource()) || !d.allowed().contains("LIST")
                || !d.capabilities().contains("IMPORT"))
            throw TeamDirectory.denied();
    }

    @Transactional
    public void edit(String tenant,String deviceId,String bindingId,Edit edit) {
        confirmed(edit.confirmed());
        var prior=events.begin(tenant,edit.requestId(),new Change(deviceId,bindingId,edit));
        var user=devices.owner(tenant);
        cli(devices.owned(user,deviceId));
        var b=bindings.index(user,directory.scope(tenant),deviceId,null).binding(bindingId);
        if (b==null || !b.deviceId().equals(deviceId) || b.automation()==null) throw TeamDirectory.denied();
        if (prior!=null) return;
        var rule=b.automation();
        if (edit.version()!=rule.version()) throw new IllegalStateException("周期授权已变更，请刷新后重试");
        boolean on=edit.enabled();
        boolean assign=on && edit.autoAssign();
        check(!assign || proof.enabled(),"管理员尚未配置企业会议签名公钥，可先开启自动纪要");
        int days=on ? edit.days() : rule.days();
        String criteria=on ? blank(edit.criteria()) : rule.criteria();
        if (!assign && criteria.isEmpty()) criteria=rule.criteria();
        if (!assign && days==0) days=rule.days();
        check(days>=1 && days<=30 && !criteria.isEmpty() && criteria.length()<=240 && criteria.indexOf(0)<0,
                "请核对默认期限（1 至 30 天）与验收标准（最多 240 字）");
        if (on && !rule.enabled() && db.queryForObject("""
                select count(*) from team_device_binding b join team_member m
                    on m.tenant_id=b.tenant_id and m.username=? and m.enabled=true and m.version=b.member_version
                where b.device_id=? and b.auto_enabled=true
                """,Integer.class,user.actor(),deviceId)>=100) throw new RateLimitException("每台电脑最多启用 100 个周期");
        cancel(db,bindingId);
        db.update("""
                update team_device_binding set auto_enabled=?,auto_version=auto_version+1,auto_model=?,auto_assign=?,
                  auto_days=?,auto_criteria=?,auto_since=?,last_check=null,auto_recover=?,
                  scan_id=null,scan_day=null,scan_ok=null,scan_failed=null,history_done=null,history_round=null
                where id=? and device_id=? and tenant_id=?
                """,on,on && edit.allowModel(),assign,days,criteria,time(Instant.now()),on && edit.recover(),bindingId,deviceId,tenant);
        events.emit(tenant,edit.requestId(),"device",bindingId,on?"SERIES_ENABLED":"SERIES_PAUSED",
                Map.of("device",deviceId,"version",rule.version()+1,"allowModel",on && edit.allowModel(),
                        "autoAssign",assign,"days",days,"recover",on && edit.recover()),List.of());
        devices.signal(deviceId,false);
    }

    // No titles, attendees, usernames, project names or other unbound meetings are needed to discover a match.
    @Transactional
    public Plan plan(String auth) { return plan(auth,false); }

    // New clients acknowledge a complete pass. The three recent days keep priority, with at
    // most one earlier date per pass. Sweep again the following day for late transcripts.
    private LocalDate nextDay(ResultSet row, Instant since, LocalDate today) throws SQLException {
        if (!row.getBoolean("auto_recover")) return null;
        var complete=row.getObject("history_round", LocalDate.class);
        if (today.equals(complete)) return null;
        var done=row.getObject("history_done", LocalDate.class);
        var first=since.atZone(zone).toLocalDate();
        var date=first.isAfter(today.minusDays(29)) ? first : today.minusDays(29);
        if (complete==null && done!=null && !date.isAfter(done)) date=done.plusDays(1);
        return date.isBefore(today.minusDays(2)) ? date : null;
    }

    @Transactional
    public Plan plan(String auth,boolean reporting) {
        var device=devices.authenticate(auth,true);
        var owner=device.owner();
        cli(device);
        try (var actor=ActorContext.bind(owner.actor())) {
            var scopes=new HashMap<String,TeamDirectory.Scope>();
            var scheduled=new HashSet<String>();
            var now=Instant.now();
            var today=now.atZone(zone).toLocalDate();
            var schedules=db.query("""
                    select b.id,b.auto_version,b.match_hash,b.auto_since,b.unit_id,b.project_id,b.tenant_id,
                           b.auto_recover,b.history_done,b.history_round
                    from team_device_binding b join team_project p on p.tenant_id=b.tenant_id and p.id=b.project_id
                    join team_member m on m.tenant_id=b.tenant_id and m.username=? and m.enabled=true
                        and m.version=b.member_version
                    where b.device_id=? and b.binding_scope='SERIES' and b.auto_enabled=true
                      and p.status='ACTIVE' order by b.last_check asc nulls first,b.id
                    """,(r,i)->{
                        var tenant=r.getString("tenant_id");
                        if (!personal(owner.tenant()) && !owner.tenant().equals(tenant)) return null;
                        var scope=scopes.computeIfAbsent(tenant,directory::scope);
                        // Installed clients take one rule per digest. Rotate identical series
                        // across authorized organizations by oldest scan, never fan out receipts.
                        if (!scope.manages(r.getString(5),r.getString(6)) || !scheduled.add(r.getString(3))) return null;
                        var rule=new Rule(r.getString(1),r.getInt(2),r.getString(3),r.getTimestamp(4).toInstant());
                        return new Schedule(rule,reporting ? nextDay(r,rule.since(),today) : null);
                    },owner.actor(),device.id()).stream().filter(Objects::nonNull).limit(100).toList();
            var rules=schedules.stream().map(Schedule::rule).toList();
            if (rules.isEmpty()) return new Plan(List.of(),List.of(),null,null);
            var earliest=rules.stream().map(Rule::since).min(Instant::compareTo).orElseThrow().atZone(zone).toLocalDate();
            var dates=new ArrayList<String>();
            for (int i=0;i<3 && !today.minusDays(i).isBefore(earliest);i++) dates.add(today.minusDays(i).toString());
            var extra=schedules.stream().map(Schedule::extra).filter(Objects::nonNull).min(LocalDate::compareTo).orElse(null);
            var history=new ArrayList<String>();
            if (extra!=null) dates.add(extra.toString());
            String scan=reporting ? uuid() : null;
            db.batchUpdate("""
                    update team_device_binding set last_check=?,scan_id=?,scan_day=?
                    where id=? and auto_version=? and auto_enabled=true
                    """,schedules,100,(ps,s)->{
                boolean recover=extra!=null && extra.equals(s.extra());
                if (recover) history.add(s.rule().id());
                ps.setTimestamp(1,time(now));
                ps.setString(2,scan);
                ps.setObject(3,recover ? extra : null, java.sql.Types.DATE);
                ps.setString(4,s.rule().id());
                ps.setInt(5,s.rule().version());
            });
            return new Plan(rules,dates,scan,history.isEmpty()?null:history);
        }
    }

    @Transactional
    public void checked(String auth, Checked check) {
        var device=devices.authenticate(auth,true);
        cli(device);
        check(check.scanId()!=null && check.scanId().length()==36 && check.success()!=null,"检查回执格式不正确");
        var now=Instant.now();
        var today=now.atZone(zone).toLocalDate();
        // Never mark discovery as complete on lease issue, queue pressure, failed CLI or a late receipt.
        int updated=db.update("""
                update team_device_binding set
                  scan_ok=case when ? then cast(? as timestamp with time zone) else scan_ok end,
                  scan_failed=?,
                  history_done=case when ? and scan_day is not null then scan_day else history_done end,
                  history_round=case when ? and scan_day is not null then
                    (case when scan_day=? then cast(? as date) else null end) else history_round end,
                  scan_id=null,scan_day=null
                where device_id=? and scan_id=? and auto_enabled=true and last_check>=?
                  and exists(select 1 from team_member m where m.username=? and m.tenant_id=team_device_binding.tenant_id
                      and m.enabled=true and m.version=team_device_binding.member_version)
                """,check.success(),time(now),check.success()?null:time(now),check.success(),check.success(),
                today.minusDays(3),today,device.id(),check.scanId(),time(now.minusSeconds(900)),device.owner().actor());
        if (updated==0) throw new IllegalStateException("本次检查已失效");
    }

    boolean recent(Instant held,Instant now) {
        return !held.atZone(zone).toLocalDate().isBefore(now.atZone(zone).toLocalDate().minusDays(2));
    }

    private static boolean identifier(String id) {
        return id!=null && id.matches("[A-Za-z0-9_.:@-]{1,128}") && !id.equals(".") && !id.equals("..");
    }

    @Transactional
    public void ready(String auth,Ready ready) {
        var credential=devices.authenticate(auth,false);
        // Resolve the tenant from the server-side binding, not from the helper.
        var user=db.query("""
                select tenant_id,member_version from team_device_binding where id=? and device_id=?
                """,(r,n)->new Owner(r.getString(1),credential.owner().actor(),r.getInt(2),credential.owner().session()),
                ready.bindingId(),credential.id()).stream().findFirst().orElseThrow(TeamDirectory::denied);
        devices.project(credential,user);
        String tenant=user.tenant();
        var now=Instant.now();
        check(identifier(ready.meetingId()) && identifier(ready.seriesId())
                && !blank(ready.title()).isEmpty() && ready.title().length()<=200
                && ready.title().chars().noneMatch(Character::isISOControl),"无效的周期会议");
        check(ready.heldAt()!=null && ready.endedAt()!=null && ready.endedAt().isAfter(ready.heldAt())
                && !ready.endedAt().isAfter(now)
                && !ready.heldAt().atZone(zone).toLocalDate().isBefore(now.atZone(zone).toLocalDate().minusDays(29)),
                "仅处理允许补查范围内已结束的会议");
        var item=new Item(ready.meetingId(),ready.title(),ready.heldAt(),ready.seriesId());
        String key=hash(tenant+"\n"+user.actor()+"\n"+item.id()+"\n"+item.heldAt());
        // Match the lock order used by manual imports, rule changes and revocation.
        try (var actor=ActorContext.bind(user.actor())) {
            db.queryForObject("select revision from team_tenant where id=? for update",Long.class,tenant);
            var d=devices.project(devices.authenticate(auth,true),user);
            cli(d);
            var index=bindings.index(user,directory.scope(tenant),d.id(),item);
            var b=index.binding(ready.bindingId());
            if (b==null || b.automation()==null) throw TeamDirectory.denied();
            var rule=b.automation();
            if (!rule.enabled() || rule.version()!=ready.version() || item.heldAt().isBefore(rule.since()))
                throw new IllegalStateException("周期授权已变化或尚未生效");
            if (!recent(item.heldAt(),now)) {
                check(rule.recover() && Boolean.TRUE.equals(db.queryForObject("""
                        select exists(select 1 from team_device_binding where id=? and device_id=? and auto_version=?
                            and scan_day=? and scan_id is not null and last_check>=?)
                        """,Boolean.class,b.id(),d.id(),rule.version(),item.heldAt().atZone(zone).toLocalDate(),
                        time(now.minusSeconds(900)))),"请仅补查已授权的日期");
            }
            // An occurrence exception, including one that became inaccessible, always wins.
            if (!index.permits(d.id(),item,b.id(),b.projectId(),b.unitId())) return;
            if (!db.queryForList("select 1 from team_device_job where source_hash=?",key).isEmpty()) return;
            var attempts=db.query("""
                    select state,created_at from team_device_job where auto_source=? order by created_at desc limit 3
                    """,(r,i)->new Attempt(r.getString(1),r.getTimestamp(2).toInstant()),key);
            if (!attempts.isEmpty()) {
                // Explicit cancellation is final for automation. Manual import remains available.
                if (attempts.size()>=3 || attempts.stream().anyMatch(a->"CANCELLED".equals(a.state()))
                        || attempts.getFirst().created().plusSeconds(180).isAfter(now)) return;
            }
            if (db.queryForObject("""
                    select count(*) from team_device_job where device_id=? and state in ('QUEUED','RUNNING')
                    """,Integer.class,d.id())>=12) throw new RateLimitException("本机导入队列已满，稍后自动重试");
            int version=bindings.projectVersion(tenant,b.projectId());
            if (version<1) throw TeamDirectory.denied();
            var id=uuid();
            var request="series:"+id;
            events.begin(tenant,request,new Queued(d.id(),b.id(),rule.version(),key));
            var payload=json.writeValueAsString(new Info("",item,rule.allowModel(),"",b.id()));
            db.update("""
                    insert into team_device_job(id,device_id,kind,state,payload,source_hash,project_id,unit_id,project_version,
                      send_target,created_at,expires_at,series_binding,series_version,auto_source,auto_held_at,work_scope,member_version)
                    values(?,?,'IMPORT','QUEUED',?,?,?,?,?,'',?,?,?,?,?,?,?,?)
                    """,id,d.id(),payload,key,b.projectId(),b.unitId(),version,time(now),time(now.plusSeconds(1800)),
                    b.id(),rule.version(),key,time(item.heldAt()),tenant,user.member());
            db.update("update team_device_binding set last_job=? where id=?",id,b.id());
            events.emit(tenant,request,"device",id,"SERIES_IMPORT",
                    Map.of("device",d.id(),"binding",b.id(),"version",rule.version(),"allowModel",rule.allowModel(),
                            "autoAssign",rule.autoAssign()),List.of());
            devices.signal(d.id(),false);
        }
    }

    // Verify the complete source, not speaker labels in plain text. Never store the relay assertion.
    TeamSeriesProof.Proof evidence(Device device,Work work,Item item,String text,String attestation) {
        String tenant=device.owner().tenant();
        // Never dispatch stale instructions from an older recording discovered after a long absence.
        if (!recent(item.heldAt(),Instant.now())) return null;
        if (!work.automatic() || attestation==null || !Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from team_device_binding where id=? and device_id=? and auto_enabled=true
                    and auto_version=? and auto_assign=true)
                """,Boolean.class,work.ruleId(),device.id(),work.ruleVersion()))) return null;
        var verified=proof.verify(attestation,tenant,device.owner().actor(),work.id(),item.id(),item.seriesId(),
                item.heldAt(),item.title(),text,work.project());
        if (verified==null || !directory.eligibleMembers(tenant,work.unit(),work.project()).containsAll(verified.participants()))
            return null;
        return verified;
    }

    Status current(Device device,Work work) {
        var b=bindings.index(device.owner(),directory.scope(device.owner().tenant()),device.id(),null).binding(work.ruleId());
        if (b==null || b.automation()==null || !b.automation().enabled()
                || b.automation().version()!=work.ruleVersion()) throw TeamDirectory.denied();
        return b.automation();
    }
}
