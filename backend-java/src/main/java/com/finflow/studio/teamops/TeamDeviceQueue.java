package com.finflow.studio.teamops;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.RateLimitException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.*;
import java.util.*;

import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamDirectory.blank;

/** A user command or a versioned series grant can enqueue. Only its own device can claim typed inputs. */
@Service
class TeamDeviceQueue {
    record Command(String requestId,@JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed,
                   String kind,String date,String listJobId,String meetingId,
                   String projectId,String unitId,
                   @JsonDeserialize(using=TeamDecisions.Confirmation.class) Boolean consent,
                   @JsonDeserialize(using=TeamDecisions.Confirmation.class) Boolean allowModel,String target,String text,
                   @JsonInclude(JsonInclude.Include.NON_NULL) String bindingId) {
        Command { consent=Boolean.TRUE.equals(consent); allowModel=Boolean.TRUE.equals(allowModel); }
    }
    record Order(String deviceId,Command command) {}
    record Item(String id,String title,Instant heldAt,@JsonInclude(JsonInclude.Include.NON_NULL) String seriesId,
                @JsonInclude(JsonInclude.Include.NON_NULL) String joinHash) {
        Item(String id,String title,Instant heldAt,String seriesId) { this(id,title,heldAt,seriesId,null); }
    }
    record Info(String date,Item source,boolean allowModel,String text,String bindingId) {}
    record Job(String id,String deviceId,String kind,String state,Instant createdAt,Instant expiresAt,
               String date,String projectId,String meetingId,String title,String target,
               List<TeamDeviceBindings.Listed> meetings,String receipt) {}
    record Panel(List<Summary> devices,List<Job> jobs,
                 @JsonInclude(JsonInclude.Include.NON_EMPTY) List<TeamDeviceBindings.Binding> bindings) {}
    record Lease(String id,String kind,String lease,Map<String,String> input) {}
    record Claim(String state,Lease job,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            Grants grants, @JsonInclude(JsonInclude.Include.NON_NULL) String updateCheck) {
        Claim(String state,Lease job,Grants grants) { this(state,job,grants,null); }
    }
    record Work(String id,String kind,String state,String lease,Instant leaseUntil,Instant expiresAt,String project,
                String unit,int projectVersion,String payload,String target,String resultHash,String ruleId,int ruleVersion,
                String scope,int member) {
        boolean automatic() { return ruleId!=null; }
    }
    private final TeamDevices devices;
    private final TeamDeviceBindings bindings;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    TeamDeviceQueue(TeamDevices devices,TeamDeviceBindings bindings,TeamDirectory directory,TeamEvents events,
                    JdbcTemplate db,ObjectMapper json) {
        this.devices=devices;
        this.bindings=bindings;
        this.directory=directory;
        this.events=events;
        this.db=db;
        this.json=json;
    }
    private static Instant instant(ResultSet row,String name) throws SQLException {
        var value=row.getTimestamp(name);
        return value==null ? null : value.toInstant();
    }
    static Work work(ResultSet r) throws SQLException {
        return new Work(r.getString("id"),r.getString("kind"),r.getString("state"),r.getString("lease"),
                instant(r,"lease_until"),instant(r,"expires_at"),r.getString("project_id"),r.getString("unit_id"),
                r.getInt("project_version"),r.getString("payload"),r.getString("send_target"),r.getString("result_hash"),
                r.getString("series_binding"),r.getInt("series_version"),r.getString("work_scope"),r.getInt("member_version"));
    }
    record MeetingTime(String title,Instant start) {}
    record Listing(String state,List<MeetingTime> items) {}
    // Poll exactly one list request. Do not return other jobs, external IDs, payloads or device credentials.
    @Transactional(readOnly=true)
    public Listing listing(String tenant,String deviceId,String jobId) {
        var user=devices.panelOwner(tenant);
        var now=time(Instant.now());
        return db.query("""
                select j.state,j.listing from team_device_job j join team_device d on j.device_id=d.id
                where j.id=? and j.device_id=? and j.kind='LIST' and j.expires_at>?
                  and j.work_scope=? and d.username=? and j.member_version=? and d.session_version=?
                  and d.state='ACTIVE' and d.expires_at>? and (d.browser_hash is null or d.meeting_enabled=true)
                """,(r,n)->{
            var state=r.getString("state");
            return new Listing(state,"SUCCEEDED".equals(state) ?
                    Arrays.stream(json.readValue(r.getString("listing"),Item[].class))
                            .map(row -> new MeetingTime(row.title(),row.heldAt())).toList() : List.of());
        },jobId,deviceId,now,tenant,user.actor(),user.member(),user.session(),now)
                .stream().findFirst().orElseThrow(TeamDirectory::denied);
    }

    @Transactional(readOnly=true)
    public Panel panel(String tenant) {
        var user=devices.panelOwner(tenant);
        var scope=personal(tenant)?null:directory.scope(tenant);
        var list=devices.list(user);
        var now=Instant.now();
        var index=scope==null?new TeamDeviceBindings.Index(Map.of()):bindings.index(user,scope,null,null);
        var jobs=db.query("""
                select j.id,j.kind,j.device_id,j.state,j.created_at,j.expires_at,j.project_id,j.unit_id,j.meeting_id,
                  j.listing,j.send_target,j.receipt,j.payload,d.state as device_state,d.expires_at as device_expiry,
                  (d.browser_hash is null or d.meeting_enabled=true) as list_allowed,p.status as project_status
                  from team_device_job j
                join team_device d on j.device_id=d.id
                left join team_project p on p.tenant_id=j.work_scope and p.id=j.project_id
                where j.work_scope=? and d.username=?
                and j.member_version=? and d.session_version=? order by j.created_at desc limit 40
                """,(r,i)->{
            var expires=instant(r,"expires_at");
            var kind=r.getString("kind");
            var device=r.getString("device_id");
            var project=r.getString("project_id");
            boolean active="ACTIVE".equals(r.getString("device_state")) && instant(r,"device_expiry").isAfter(now);
            boolean managed=scope!=null && active && "ACTIVE".equals(r.getString("project_status")) && scope.manages(r.getString("unit_id"),project);
            var info="{}".equals(r.getString("payload")) ? new Info("",null,false,"",null) :
                    json.readValue(r.getString("payload"),Info.class);
            var items=active && r.getBoolean("list_allowed") && "LIST".equals(kind) && expires.isAfter(now)
                    ? Arrays.stream(json.readValue(r.getString("listing"),Item[].class))
                        .map(item->index.describe(device,item)).toList() : List.<TeamDeviceBindings.Listed>of();
            return new Job(r.getString("id"),device,kind,r.getString("state"),
                    instant(r,"created_at"),expires,blank(info.date()),managed ? project : "",managed ? r.getString("meeting_id") : "",
                    !managed || info.source()==null ? "" : info.source().title(),r.getString("send_target"),items,r.getString("receipt"));
        },tenant,user.actor(),user.member(),user.session());
        return new Panel(list,jobs,index.visible());
    }

    @Transactional
    public String submit(String tenant,String deviceId,Command c) {
        confirmed(c.confirmed());
        check(c.kind()!=null && Set.of("LIST","IMPORT","SEND").contains(c.kind()),"不支持此设备操作");
        String prior, digest="";
        if (personal(tenant)) {
            check(c.requestId()!=null && !c.requestId().isBlank() && c.requestId().length()<=128,"缺少有效的请求编号");
            devices.lock(tenant);
            digest=hash(json.writeValueAsString(new Order(deviceId,c)));
            var receipts=db.query("""
                    select request_hash,aggregate_id from personal_device_event where username=? and request_id=?
                    """,(r,i)->Map.entry(r.getString(1),r.getString(2)),directory.actor(),c.requestId());
            if (!receipts.isEmpty() && !digest.equals(receipts.getFirst().getKey()))
                throw new IllegalStateException("请求编号已使用，请重新核对");
            prior=receipts.isEmpty()?null:receipts.getFirst().getValue();
        } else prior=events.begin(tenant,c.requestId(),new Order(deviceId,c));
        var user=devices.panelOwner(tenant);
        var device=devices.owned(user,deviceId);
        if (!device.active() || !device.allowed().contains(c.kind())) throw TeamDirectory.denied();
        if (prior!=null) return prior;
        if (db.queryForObject("""
                select count(*) from team_device_job where device_id=? and state in ('QUEUED','RUNNING')
                """,Long.class,deviceId)>=12) throw new RateLimitException("已有较多待处理操作，请等待设备上线或取消旧请求");
        var now=Instant.now();
        var id=uuid();
        String project="",unit="",target="",date="",message="",sourceKey=null;
        int version=0;
        Item source=null;
        int ttl;
        switch (c.kind()) {
            case "LIST" -> {
                date=blank(c.date());
                try {
                    check(date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && LocalDate.parse(date).getYear()>=1970,"请核对日期");
                } catch(DateTimeException ex) { throw new IllegalArgumentException("请核对日期"); }
                ttl=1200;
            }
            case "IMPORT" -> {
                check(c.consent(),"请先取得会议资料使用授权");
                project=blank(c.projectId());
                unit=blank(c.unitId());
                check(!project.isEmpty(),"请选择项目");
                var scope=directory.scope(tenant);
                scope.requireManage(unit,project);
                version=bindings.projectVersion(tenant,project);
                if (version<1) throw new IllegalStateException("项目未启用，请核对归属");
                source=bindings.selected(device,c.listJobId(),c.meetingId());
                if (!bindings.index(user,scope,deviceId,source).permits(deviceId,source,c.bindingId(),project,unit))
                    throw new IllegalStateException("会议绑定与所选项目不一致或已失效，请刷新后重试");
                // Scope deduplication to the web identity. Another owner must not be able to probe
                // whether someone else has already prepared a private draft.
                sourceKey=hash(tenant+"\n"+user.actor()+"\n"+source.id()+"\n"+source.heldAt());
                if (!db.queryForList("select 1 from team_device_job where source_hash=?",sourceKey).isEmpty())
                    throw new IllegalStateException("此场会议正在处理或已导入，请检查最近操作和会议列表");
                ttl=1800;
            }
            case "SEND" -> {
                target=blank(c.target());
                message=blank(c.text());
                if (!device.targets().contains(target)) throw TeamDirectory.denied();
                check(!message.isEmpty() && message.length()<=2000 && message.indexOf(0)<0,"请输入不超过 2000 字的消息");
                if (!db.queryForList("""
                        select 1 from team_device_job where device_id=? and kind='SEND' and send_target=?
                          and state in ('QUEUED','RUNNING','UNCERTAIN') and created_at>?
                        """,deviceId,target,time(now.minusSeconds(600))).isEmpty())
                    throw new IllegalStateException("该目标已有待确认的发送，请先在 WeLink 核实，十分钟内不可重复提交");
                ttl=600;
            }
            default -> throw new IllegalArgumentException("未知操作");
        }
        var payload=json.writeValueAsString(new Info(date,source,c.allowModel() && source!=null,message,
                source==null ? null : c.bindingId()));
        db.update("""
                insert into team_device_job(id,device_id,kind,state,payload,source_hash,project_id,unit_id,project_version,
                  send_target,created_at,expires_at,work_scope,member_version) values(?,?,?,'QUEUED',?,?,?,?,?,?,?,?,?,?)
                """,id,deviceId,c.kind(),payload,sourceKey,project,unit,version,target,time(now),time(now.plusSeconds(ttl)),tenant,user.member());
        if (personal(tenant)) devices.personalEvent(c.requestId(),digest,"QUEUE_"+c.kind(),deviceId,id);
        else events.emit(tenant,c.requestId(),"device",id,"QUEUE_"+c.kind(),
                Map.of("device",deviceId,"consent",c.consent(),"allowModel",c.allowModel()),List.of());
        devices.signal(deviceId,false);
        return id;
    }

    // The helper supplies a device bearer, never a tenant. Recover the scope
    // from the locked job and compare the original membership on every lease and receipt.
    Device authorized(Device physical,Work work) {
        var pinned=new Owner(work.scope(),physical.owner().actor(),work.member(),physical.owner().session());
        try {
            var scoped=devices.project(physical,pinned);
            return permitted(scoped,work) ? scoped : null;
        } catch (com.finflow.studio.auth.AccessDeniedException denied) { return null; }
    }
    private boolean permitted(Device device,Work work) {
        if (!device.active() || !device.allowed().contains(work.kind())) return false;
        if (!"IMPORT".equals(work.kind())) return true;
        var tenant=device.owner().tenant();
        var scope=directory.scope(tenant);
        var info=json.readValue(work.payload(),Info.class);
        var index=bindings.index(device.owner(),scope,device.id(),info.source());
        if (bindings.projectVersion(tenant,work.project())!=work.projectVersion()
                || !scope.manages(work.unit(),work.project())
                || !index.permits(device.id(),info.source(),info.bindingId(),work.project(),work.unit())) return false;
        if (!work.automatic()) return true;
        var binding=index.binding(work.ruleId());
        var rule=binding==null ? null : binding.automation();
        return rule!=null && rule.enabled() && rule.version()==work.ruleVersion()
                && work.ruleId().equals(info.bindingId()) && rule.allowModel()==info.allowModel()
                && !info.source().heldAt().isBefore(rule.since());
    }

    @Transactional
    public void cancel(String tenant,String jobId) {
        var key=uuid();
        if (personal(tenant)) devices.lock(tenant);
        else events.begin(tenant,key,Map.of("cancel",jobId));
        var user=devices.panelOwner(tenant);
        var device=db.queryForList("select device_id from team_device_job where id=? and work_scope=? and member_version=?",
                String.class,jobId,tenant,user.member())
                .stream().findFirst().orElseThrow(TeamDirectory::denied);
        devices.owned(user,device);
        if (db.update("""
                 update team_device_job set state='CANCELLED',source_hash=null,payload='{}'
                 where id=? and device_id=? and state='QUEUED'
                 """,jobId,device)!=1) throw new IllegalStateException("设备已领取或处理完毕，无法取消");
        if (personal(tenant)) devices.personalEvent(key,"","DEVICE_CANCELLED",device,jobId);
        else events.emit(tenant,key,"device",jobId,"DEVICE_CANCELLED",Map.of("device",device),List.of());
    }

    // Network failure after dispatch can never make a SEND safe to repeat.
    private void recover(Instant now,String id) {
        String filter=id==null ? "" : " and device_id=?";
        var args=new ArrayList<Object>(List.of(time(now),time(now),time(now)));
        if (id!=null) args.add(id);
        db.update("""
                update team_device_job set state=case
                    when kind='SEND' and state='RUNNING' then 'UNCERTAIN'
                    when expires_at<=? or attempts>=3 then 'EXPIRED' else 'QUEUED' end,
                    lease='',lease_until=null,result_hash=''
                where ((state='QUEUED' and expires_at<=?) or (state='RUNNING' and lease_until<=?))
                """+filter,args.toArray());
        var keys=id==null ? new Object[0] : new Object[] {id};
        db.update("""
                update team_device_job set source_hash=null,payload='{}'
                where state in ('UNCERTAIN','EXPIRED') and payload<>'{}'
                """+filter,keys);
    }
    @Scheduled(fixedDelay=30000)
    @Transactional
    public void cleanup() {
        var now=Instant.now();
        recover(now,null);
        // An offline computer must not keep unexecutable work indefinitely or
        // exhaust the shared queue after its owner has left an organization.
        db.update("""
                update team_device_job set state=case when kind='SEND' and state='RUNNING'
                    then 'UNCERTAIN' else 'CANCELLED' end,source_hash=null,payload='{}',lease_until=null
                where state in ('QUEUED','RUNNING') and work_scope<>'personal' and not exists (
                    select 1 from team_device d join team_member m on m.username=d.username
                    where d.id=team_device_job.device_id and m.tenant_id=team_device_job.work_scope
                    and m.enabled=true and m.version=team_device_job.member_version)
                """);
        db.update("""
                update team_device_job set listing='[]',payload='{}'
                where expires_at<=? and state='SUCCEEDED' and (payload<>'{}' or listing<>'[]')
                """,time(now));
        db.update("""
                delete from team_device_job where created_at<? and source_hash is null
                and state not in ('QUEUED','RUNNING')
                """,time(now.minusSeconds(30L*86400)));
    }

    @Transactional
    public Claim claim(String authorization) {
        return claim(authorization,false);
    }

    @Transactional
    public Claim claim(String authorization,boolean login) {
        return claim(authorization,login,false);
    }

    @Transactional
    public Claim claim(String authorization,boolean login,boolean checkSupported) {
        var d=devices.authenticate(authorization,true);
        var now=Instant.now();
        boolean enabled=login && checkSupported && d.active() && d.grants()!=null;
        String update=enabled?d.updateCheck().pending(now):null;
        db.update("""
                update team_device set last_seen=?,runtime_mode=?,update_check_supported=?,
                    update_check_id=case when ? then update_check_id else null end where id=?
                """,time(now),login?"LOGIN":"MANUAL",enabled,enabled,d.id());
        if (!d.active()) return new Claim("PENDING",null,null);
        recover(now,d.id());
        var idle=new Claim("ACTIVE",null,d.grants(),update);
        var rows=db.query("""
                select * from team_device_job where device_id=? and state in ('QUEUED','RUNNING')
                order by case when state='RUNNING' then 0 else 1 end,created_at,id limit 12 for update
                """,(r,i)->work(r),d.id());
        if (rows.isEmpty()) return idle;
        try (var ignored=ActorContext.bind(d.owner().actor())) {
            for (var w:rows) {
                if (authorized(d,w)==null) {
                    db.update("""
                            update team_device_job set state=case when kind='SEND' and state='RUNNING'
                               then 'UNCERTAIN' else 'CANCELLED' end,source_hash=null,payload='{}',lease_until=null where id=?
                            """,w.id());
                    continue;
                }
                if ("RUNNING".equals(w.state())) return idle;
                var info=json.readValue(w.payload(),Info.class);
                var input=switch(w.kind()) {
                    case "LIST" -> Map.of("date",info.date());
                    // Only request a host assertion when this version explicitly allows assignment.
                    case "IMPORT" -> w.automatic() && Boolean.TRUE.equals(db.queryForObject(
                            "select auto_assign from team_device_binding where id=? and auto_version=?",
                            Boolean.class,w.ruleId(),w.ruleVersion())) ? Map.of("meetingId",info.source().id(),"automatic","1")
                            : Map.of("meetingId",info.source().id());
                    case "SEND" -> Map.of("target",w.target(),"text",info.text());
                    default -> throw new IllegalStateException("设备操作不受支持");
                };
                var lease=uuid();
                db.update("""
                        update team_device_job set state='RUNNING',attempts=attempts+1,lease=?,lease_until=?,
                          payload=case when kind='SEND' then '{}' else payload end where id=?
                        """,lease,time(now.plusSeconds(180)),w.id());
                return new Claim("ACTIVE",new Lease(w.id(),w.kind(),lease,input),d.grants(),update);
            }
        }
        return idle;
    }
}
