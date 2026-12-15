package com.finflow.studio.teamops;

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

/** Persistent outbox. Only the web principal can enqueue. A device can claim only its own typed inputs. */
@Service
class TeamDeviceQueue {
    record Command(String requestId,@JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed,
                   String kind,String date,String listJobId,String meetingId,
                   String projectId,String unitId,
                   @JsonDeserialize(using=TeamDecisions.Confirmation.class) Boolean consent,
                   @JsonDeserialize(using=TeamDecisions.Confirmation.class) Boolean allowModel,String target,String text) {
        Command { consent=Boolean.TRUE.equals(consent); allowModel=Boolean.TRUE.equals(allowModel); }
    }
    record Order(String deviceId,Command command) {}
    record Item(String id,String title,Instant heldAt) {}
    record Info(String date,Item source,boolean allowModel,String text) {}
    record Job(String id,String deviceId,String kind,String state,Instant createdAt,Instant expiresAt,
               String date,String projectId,String meetingId,String title,String target,List<Item> meetings,String receipt) {}
    record Panel(List<Summary> devices,List<Job> jobs) {}
    record Lease(String id,String kind,String lease,Map<String,String> input) {}
    record Claim(String state,Lease job) {}
    record Work(String id,String kind,String state,String lease,Instant leaseUntil,Instant expiresAt,String project,
                String unit,int projectVersion,String payload,String target,String resultHash) {}
    private final TeamDevices devices;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    TeamDeviceQueue(TeamDevices devices,TeamDirectory directory,TeamEvents events,JdbcTemplate db,ObjectMapper json) {
        this.devices=devices;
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
                r.getInt("project_version"),r.getString("payload"),r.getString("send_target"),r.getString("result_hash"));
    }
    Panel panel(String tenant) {
        var user=devices.owner(tenant);
        var list=devices.list(user);
        var now=Instant.now();
        var jobs=db.query("""
                select j.id,j.kind,j.device_id,j.state,j.created_at,j.expires_at,j.project_id,j.meeting_id,
                  j.listing,j.send_target,j.receipt,j.payload from team_device_job j
                join team_device d on j.device_id=d.id where d.tenant_id=? and d.username=?
                and d.member_version=? and d.session_version=? order by j.created_at desc limit 40
                """,(r,i)->{
            var expires=instant(r,"expires_at");
            var kind=r.getString("kind");
            var info="{}".equals(r.getString("payload")) ? new Info("",null,false,"") :
                    json.readValue(r.getString("payload"),Info.class);
            var items="LIST".equals(kind) && expires.isAfter(now)
                    ? List.of(json.readValue(r.getString("listing"),Item[].class)) : List.<Item>of();
            return new Job(r.getString("id"),r.getString("device_id"),kind,r.getString("state"),
                    instant(r,"created_at"),expires,blank(info.date()),r.getString("project_id"),r.getString("meeting_id"),
                    info.source()==null ? "" : info.source().title(),r.getString("send_target"),items,r.getString("receipt"));
        },tenant,user.actor(),user.member(),user.session());
        return new Panel(list,jobs);
    }

    @Transactional
    public String submit(String tenant,String deviceId,Command c) {
        confirmed(c.confirmed());
        check(c.kind()!=null && Set.of("LIST","IMPORT","SEND").contains(c.kind()),"不支持此设备操作");
        String prior=events.begin(tenant,c.requestId(),new Order(deviceId,c));
        var user=devices.owner(tenant);
        var device=devices.owned(user,deviceId);
        if (!device.active() || !device.capabilities().contains(c.kind())) throw TeamDirectory.denied();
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
                directory.scope(tenant).requireManage(unit,project);
                version=projectVersion(tenant,project);
                if (version<1) throw new IllegalStateException("项目未启用，请核对归属");
                var list=db.queryForList("""
                        select listing from team_device_job where id=? and device_id=? and kind='LIST'
                        and state='SUCCEEDED' and expires_at>?
                        """,String.class,blank(c.listJobId()),deviceId,time(now));
                if (list.isEmpty()) throw new IllegalStateException("会议列表已失效，请重新查询");
                source=Arrays.stream(json.readValue(list.getFirst(),Item[].class))
                        .filter(m->m.id().equals(c.meetingId())).findFirst()
                        .orElseThrow(()->new IllegalArgumentException("只能导入选定设备刚刚列出的会议"));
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
        var payload=json.writeValueAsString(new Info(date,source,c.allowModel() && source!=null,message));
        db.update("""
                insert into team_device_job(id,device_id,kind,state,payload,source_hash,project_id,unit_id,project_version,
                  send_target,created_at,expires_at) values(?,?,?,'QUEUED',?,?,?,?,?,?,?,?)
                """,id,deviceId,c.kind(),payload,sourceKey,project,unit,version,target,time(now),time(now.plusSeconds(ttl)));
        events.emit(tenant,c.requestId(),"device",id,"QUEUE_"+c.kind(),
                Map.of("device",deviceId,"consent",c.consent(),"allowModel",c.allowModel()),List.of());
        devices.signal(deviceId,false);
        return id;
    }

    private int projectVersion(String tenant,String id) {
        return db.queryForList("select version from team_project where tenant_id=? and id=? and status='ACTIVE'",
                Integer.class,tenant,id).stream().findFirst().orElse(-1);
    }
    boolean permitted(Device device,Work work) {
        if (!device.active()) return false;
        if (!"IMPORT".equals(work.kind())) return true;
        var tenant=device.owner().tenant();
        return projectVersion(tenant,work.project())==work.projectVersion()
                && directory.scope(tenant).manages(work.unit(),work.project());
    }

    @Transactional
    public void cancel(String tenant,String jobId) {
        var key=uuid();
        events.begin(tenant,key,Map.of("cancel",jobId));
        var user=devices.owner(tenant);
        var device=db.queryForList("select device_id from team_device_job where id=?",String.class,jobId)
                .stream().findFirst().orElseThrow(TeamDirectory::denied);
        devices.owned(user,device);
        if (db.update("""
                 update team_device_job set state='CANCELLED',source_hash=null,payload='{}'
                 where id=? and device_id=? and state='QUEUED'
                 """,jobId,device)!=1) throw new IllegalStateException("设备已领取或处理完毕，无法取消");
        events.emit(tenant,key,"device",jobId,"DEVICE_CANCELLED",Map.of("device",device),List.of());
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
        var d=devices.authenticate(authorization,true);
        var now=Instant.now();
        db.update("update team_device set last_seen=?,runtime_mode=? where id=?",time(now),login?"LOGIN":"MANUAL",d.id());
        if (!d.active()) return new Claim("PENDING",null);
        recover(now,d.id());
        var idle=new Claim("ACTIVE",null);
        var rows=db.query("""
                select * from team_device_job where device_id=? and state in ('QUEUED','RUNNING')
                order by case when state='RUNNING' then 0 else 1 end,created_at,id limit 12 for update
                """,(r,i)->work(r),d.id());
        if (rows.isEmpty() || rows.getFirst().state().equals("RUNNING")) return idle;
        try (var ignored=ActorContext.bind(d.owner().actor())) {
            for (var w:rows) {
                if (!permitted(d,w)) {
                    db.update("update team_device_job set state='CANCELLED',source_hash=null,payload='{}' where id=?",w.id());
                    continue;
                }
                var info=json.readValue(w.payload(),Info.class);
                var input=switch(w.kind()) {
                    case "LIST" -> Map.of("date",info.date());
                    case "IMPORT" -> Map.of("meetingId",info.source().id());
                    case "SEND" -> Map.of("target",w.target(),"text",info.text());
                    default -> throw new IllegalStateException("设备操作不受支持");
                };
                var lease=uuid();
                db.update("""
                        update team_device_job set state='RUNNING',attempts=attempts+1,lease=?,lease_until=?,
                          payload=case when kind='SEND' then '{}' else payload end where id=?
                        """,lease,time(now.plusSeconds(180)),w.id());
                return new Claim("ACTIVE",new Lease(w.id(),w.kind(),lease,input));
            }
        }
        return idle;
    }
}
