package com.finflow.studio.teamops;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDeviceQueue.Item;
import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamDirectory.blank;

/** Private project choices for a single grant. Only a verified LIST can supply a source key. */
@Service
class TeamDeviceBindings {
    record Bind(String requestId,@JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed,
                String listJobId,String meetingId,String scope,String projectId,String unitId) {}
    record Remove(String requestId,@JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed) {}
    record Binding(String id,String deviceId,String projectId,String unitId,String scope,
                   String title,Instant heldAt,Instant createdAt,
                   @JsonInclude(JsonInclude.Include.NON_NULL) TeamSeriesAutomation.Status automation) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Listed(String id,String title,Instant heldAt,String seriesId,String bindingId,
                  String seriesBindingId,Boolean bindingUnavailable,
                  @com.fasterxml.jackson.annotation.JsonIgnore String joinHash) {}

    private record Key(String deviceId,String hash) {}
    private record Link(Binding binding,boolean available) {}
    private record Create(String deviceId,Bind request) {}
    private record Delete(String deviceId,String bindingId) {}
    private static String occurrence(Item item) {
        return hash("OCCURRENCE\n"+item.id()+"\n"+item.heldAt());
    }
    static String series(Item item) {
        return item.seriesId()==null ? "" : hash("SERIES\n"+item.seriesId());
    }

    // An inaccessible exception still overrides the series. Otherwise removing management
    // rights could silently reroute private meeting material to a different project.
    record Index(Map<Key,Link> entries) {
        List<Binding> visible() {
            return entries.values().stream().filter(Link::available).map(Link::binding).toList();
        }
        Binding binding(String id) {
            return entries.values().stream().filter(Link::available).map(Link::binding)
                    .filter(b->b.id().equals(id)).findFirst().orElse(null);
        }
        private static String visibleId(Link link) {
            return link!=null && link.available() ? link.binding().id() : null;
        }
        private Link effective(String device,Item item) {
            return entries.getOrDefault(new Key(device,occurrence(item)),entries.get(new Key(device,series(item))));
        }
        Listed describe(String device,Item item) {
            var link=effective(device,item);
            return new Listed(item.id(),item.title(),item.heldAt(),item.seriesId(),visibleId(link),
                    visibleId(entries.get(new Key(device,series(item)))),link!=null && !link.available() ? true : null,item.joinHash());
        }
        boolean permits(String device,Item item,String expectedId,String project,String unit) {
            var link=effective(device,item);
            if (link==null) return blank(expectedId).isEmpty();
            var binding=link.binding();
            return link.available() && binding.id().equals(expectedId)
                    && binding.projectId().equals(project) && binding.unitId().equals(unit);
        }
    }

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TeamDevices devices;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final TeamSeriesProof proof;

    TeamDeviceBindings(JdbcTemplate db,ObjectMapper json,TeamDevices devices,TeamDirectory directory,TeamEvents events,TeamSeriesProof proof) {
        this.proof=proof;
        this.db=db;
        this.json=json;
        this.devices=devices;
        this.directory=directory;
        this.events=events;
    }
    Item selected(Device device,String listJobId,String meetingId) {
        var list=db.query("""
                select listing,member_version from team_device_job where id=? and device_id=? and kind='LIST'
                and state='SUCCEEDED' and expires_at>? and work_scope=?
                """,(row,i)->{
                    if (row.getInt("member_version")!=device.owner().member()) throw TeamDirectory.denied();
                    return row.getString("listing");
                },blank(listJobId),device.id(),time(Instant.now()),device.owner().tenant());
        if (list.isEmpty()) throw new IllegalStateException("会议列表已失效，请重新查询");
        return Arrays.stream(json.readValue(list.getFirst(),Item[].class))
                .filter(m->m.id().equals(meetingId)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("只能选择本台设备刚刚列出的会议"));
    }

    // One indexed read for the whole panel, or at most two rows when a job is authorized.
    Index index(Owner user,TeamDirectory.Scope scope,String device,Item item) {
        var args=new ArrayList<Object>(List.of(user.tenant(),user.actor(),user.session(),time(Instant.now())));
        String filter="";
        if (item!=null) {
            filter=" and b.device_id=? and b.match_hash in (?,?)";
            args.addAll(List.of(device,occurrence(item),series(item)));
        }
        var entries=new LinkedHashMap<Key,Link>();
        db.query("""
                select b.*,p.status,d.meeting_source,j.state as last_state,j.meeting_id,j.assigned,
                       j.created_at as job_at,j.auto_result,j.auto_review,j.auto_pending,j.auto_held_at from team_device_binding b
                join team_device d on d.id=b.device_id and (d.tenant_id is null or d.tenant_id=b.tenant_id)
                join team_project p on p.tenant_id=b.tenant_id and p.id=b.project_id
                left join team_device_job j on j.id=b.last_job and j.device_id=b.device_id and j.series_binding=b.id and j.work_scope=b.tenant_id
                where b.tenant_id=? and d.username=? and d.session_version=?
                and d.state='ACTIVE' and d.expires_at>?
                """+filter+" order by b.created_at desc,b.id",r->{
            var b=new Binding(r.getString("id"),r.getString("device_id"),r.getString("project_id"),
                    r.getString("unit_id"),r.getString("binding_scope"),r.getString("title"),
                    r.getTimestamp("held_at").toInstant(),r.getTimestamp("created_at").toInstant(),
                    TeamSeriesAutomation.status(r,proof.enabled()));
            boolean available=user.member()==r.getInt("member_version") && "ACTIVE".equals(r.getString("status")) && scope.manages(b.unitId(),b.projectId());
            entries.put(new Key(b.deviceId(),r.getString("match_hash")),new Link(b,available));
        },args.toArray());
        return new Index(entries);
    }
    int projectVersion(String tenant,String project) {
        return db.queryForList("select version from team_project where tenant_id=? and id=? and status='ACTIVE'",
                Integer.class,tenant,project).stream().findFirst().orElse(-1);
    }

    @Transactional
    public String bind(String tenant,String deviceId,Bind request) {
        confirmed(request.confirmed());
        boolean forSeries="SERIES".equals(request.scope());
        check(forSeries || "OCCURRENCE".equals(request.scope()),"请选择本场或整个周期");
        String prior=events.begin(tenant,request.requestId(),new Create(deviceId,request));
        var owner=devices.owner(tenant);
        var device=devices.owned(owner,deviceId);
        if (!device.active() || !device.allowed().contains("LIST")) throw TeamDirectory.denied();
        var scope=directory.scope(tenant);
        String project=blank(request.projectId()),unit=blank(request.unitId());
        check(!project.isEmpty(),"请选择项目");
        scope.requireManage(unit,project);
        if (projectVersion(tenant,project)<1) throw new IllegalStateException("项目未启用，请核对归属");
        if (prior!=null) return prior;
        var item=selected(device,request.listJobId(),request.meetingId());
        check(!forSeries || item.seriesId()!=null,"该会议没有周期编号，仅能绑定本场");
        var key=new Key(deviceId,forSeries ? series(item) : occurrence(item));
        var previous=index(owner,scope,deviceId,item).entries().get(key);
        if (previous!=null) {
            if (previous.available()) throw new IllegalStateException("已有项目绑定，请先解除原绑定");
            TeamSeriesAutomation.cancel(db,previous.binding().id());
            db.update("delete from team_device_binding where device_id=? and id=?",deviceId,previous.binding().id());
        }
        var id=uuid();
        db.update("""
                insert into team_device_binding(id,tenant_id,device_id,binding_scope,source_hash,
                  project_id,unit_id,title,held_at,created_at,match_hash,member_version) values (?,?,?,?,?,?,?,?,?,?,?,?)
                """,id,tenant,deviceId,request.scope(),hash(tenant+"\n"+key.hash()),project,unit,
                item.title(),time(item.heldAt()),time(Instant.now()),key.hash(),owner.member());
        events.emit(tenant,request.requestId(),"device",id,"MEETING_BOUND",
                Map.of("device",deviceId,"scope",request.scope()),List.of());
        return id;
    }

    @Transactional
    public void remove(String tenant,String deviceId,String id,Remove request) {
        confirmed(request.confirmed());
        var prior=events.begin(tenant,request.requestId(),new Delete(deviceId,id));
        if (!devices.owned(devices.owner(tenant),deviceId).active()) throw TeamDirectory.denied();
        if (prior!=null) return;
        if (index(devices.owner(tenant),directory.scope(tenant),deviceId,null).binding(id)==null) throw TeamDirectory.denied();
        if (db.update("delete from team_device_binding where tenant_id=? and device_id=? and id=?",tenant,deviceId,id)!=1)
            throw TeamDirectory.denied();
        TeamSeriesAutomation.cancel(db,id);
        events.emit(tenant,request.requestId(),"device",id,"MEETING_UNBOUND",Map.of("device",deviceId),List.of());
    }
}
