package com.finflow.studio.teamops;

import com.finflow.studio.assistant.CanvasReviews;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.RateLimitException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDevices.*;

/**
 * Device-local generic signals only. The normal Web inbox remains the sole source of details and read state.
 * The existing pairing row serializes activation, revocation, claim and acknowledgment across replicas.
 */
@Service
class DesktopNotifications {
    record Settings(boolean enabled,boolean supported,int version,Instant lastPollAt,
                    String lastOutcome,Instant lastReceiptAt,String lastKind) {}
    record Notice(String id,String lease,String kind) {}
    record Poll(boolean enabled,Notice notice) {}
    private record Grant(Settings settings,Instant since,Instant testAt) {}
    private record Delivery(String id,String kind,String lease,String state,Instant due,int attempts) {}
    private record Batch(String kind,List<String> ids,Instant earliest) {}

    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate named;
    private final TeamDevices devices;
    private final TeamNotices notices;
    private final WeTaskInbox wetask;

    DesktopNotifications(JdbcTemplate db,TeamDevices devices,TeamNotices notices,WeTaskInbox wetask) {
        this.db=db;
        this.named=new NamedParameterJdbcTemplate(db);
        this.devices=devices;
        this.notices=notices;
        this.wetask=wetask;
    }

    private static Instant instant(Timestamp ts) { return ts==null?null:ts.toInstant(); }

    private Grant grant(String id) {
        return db.query("select * from team_desktop_notice where device_id=?",(r,i)->{
            var since=instant(r.getTimestamp("enabled_since"));
            return new Grant(new Settings(since!=null,true,r.getInt("revision"),
                    instant(r.getTimestamp("last_poll_at")),r.getString("last_outcome"),
                    instant(r.getTimestamp("last_receipt_at")),r.getString("last_kind")),since,instant(r.getTimestamp("last_test_at")));
        },id).stream().findFirst().orElse(new Grant(new Settings(false,false,0,null,null,null,null),null,null));
    }

    private Device owned(String tenant,String id) {
        var d=devices.owned(devices.panelOwner(tenant),id);
        if (!d.active() || d.grants()==null) throw TeamDirectory.denied();
        return d;
    }

    @Transactional
    public Settings settings(String tenant,String id) { return grant(owned(tenant,id).id()).settings(); }

    private Grant confirm(String tenant,String id,Map<String,Object> body,boolean test) {
        // Match tenant -> device order used by the other grant changes and their audit writes.
        devices.lock(tenant);
        var d=owned(tenant,id);
        var grant=grant(id);
        var fields=test ? Set.of("confirmed","version","fingerprint") : Set.of("confirmed","version","fingerprint","enabled");
        confirmed(Boolean.TRUE.equals(body.get("confirmed")));
        check(body.keySet().equals(fields) && d.fingerprint().equals(body.get("fingerprint"))
                        && Integer.valueOf(grant.settings.version).equals(body.get("version"))
                        && (test || body.get("enabled") instanceof Boolean),
                "授权或助手信息已变化，请刷新后再核对。");
        check(grant.settings.supported,"请更新桌面助手，保持联网运行后重试。");
        return grant;
    }

    @Transactional
    public Settings configure(String tenant,String id,Map<String,Object> body) {
        var grant=confirm(tenant,id,body,false);
        boolean enable=Boolean.TRUE.equals(body.get("enabled"));
        if (grant.settings.enabled==enable) return grant.settings;
        db.update("delete from team_desktop_delivery where device_id=?",id);
        db.update("""
                update team_desktop_notice set enabled_since=case when ? then current_timestamp else null end,
                    revision=revision+1,last_outcome=null,last_receipt_at=null,last_kind=null where device_id=?
                """,enable,id);
        devices.audit(tenant,id,enable?"DESKTOP_NOTICE_ON":"DESKTOP_NOTICE_OFF");
        devices.signal(id,false);
        return grant(id).settings;
    }

    @Transactional
    public void test(String tenant,String id,Map<String,Object> body) {
        var grant=confirm(tenant,id,body,true);
        check(grant.settings.enabled,"请先开启桌面提醒");
        var now=now();
        if (grant.testAt!=null && grant.testAt.plusSeconds(60).isAfter(now))
            throw new RateLimitException("测试已发送，请一分钟后再试");
        db.update("update team_desktop_notice set last_test_at=? where device_id=?",time(now),id);
        // Coalesce repeated tests while disconnected. Do not invalidate an in-flight lease.
        if (db.update("""
                update team_desktop_delivery set due_at=?,expires_at=?,state='READY',attempts=0,lease_id=null
                where device_id=? and kind='TEST' and state in ('READY','FAILED') and expires_at>?
                """,time(now),time(now.plusSeconds(300)),id,time(now))==0) {
            check(db.queryForList("""
                    select id from team_desktop_delivery where device_id=? and kind='TEST'
                    and state='LEASED' and expires_at>?
                    """,id,time(now)).isEmpty(),"上次测试正在处理中，请稍后再试。");
            create(id,"TEST",now);
        }
        devices.signal(id,false);
    }

    private Instant now() {
        return db.queryForObject("select current_timestamp",(r,i)->r.getTimestamp(1).toInstant());
    }

    private Device active(String auth) {
        var d=devices.authenticate(auth,true);
        if (!d.active() || d.grants()==null) throw invalid();
        return d;
    }

    @Transactional
    public Poll poll(String auth) {
        var d=active(auth);
        var id=d.id();
        if (db.update("update team_desktop_notice set last_poll_at=current_timestamp where device_id=?",id)==0)
            db.update("insert into team_desktop_notice(device_id,last_poll_at) values(?,current_timestamp)",id);
        var grant=grant(id);
        if (!grant.settings.enabled) return new Poll(false,null);
        try (var ignored=ActorContext.bind(d.owner().actor())) {
            var now=now();
            var since=grant.since.isBefore(now.minusSeconds(7*86400))?now.minusSeconds(7*86400):grant.since;
            // Pairing and the notification toggle belong to the computer. Rebuild
            // organization visibility from live memberships, including on delivery retries.
            var tenants=db.queryForList("select tenant_id from team_member where username=? and enabled=true order by tenant_id",
                    String.class,d.owner().actor());
            // One outstanding lease per device. A second process cannot steal it or drain the queue.
            var open=db.query("""
                    select * from team_desktop_delivery where device_id=? and expires_at>?
                      and (state='LEASED' or (state in ('READY','FAILED') and due_at<=?))
                    order by case when state='LEASED' then 0 when kind='TEST' then 1 else 2 end,due_at,id limit 8
                    """,DesktopNotifications::delivery,id,time(now),time(now));
            for (var slot:open) {
                if (slot.due.isAfter(now)) return new Poll(true,null);
                if (slot.kind.equals("TEST") || visible(d,batch(d,tenants,slot.kind,slot.id,since))) return lease(slot,now);
                db.update("update team_desktop_delivery set state='STALE',lease_id=null where id=?",slot.id);
            }

            // Prefer the oldest eligible category, grouping bursts without skipping late commits.
            var batches=KINDS.stream().map(kind->batch(d,tenants,kind,null,since)).filter(b->!b.ids.isEmpty())
                    .sorted(Comparator.comparing(Batch::earliest)).toList();
            for (var batch:batches) {
                var slot=create(id,batch.kind,now);
                db.batchUpdate("""
                        insert into team_desktop_notice_item(device_id,kind,source_id,delivery_id) values(?,?,?,?)
                        """,batch.ids,200,(ps,key)->{
                    ps.setString(1,id);
                    ps.setString(2,batch.kind);
                    ps.setString(3,key);
                    ps.setString(4,slot.id);
                });
                if (visible(d,batch)) return lease(slot,now);
                // An old pointer to an inaccessible task must never block a later valid notification.
                db.update("update team_desktop_delivery set state='STALE' where id=?",slot.id);
            }
            return new Poll(true,null);
        }
    }

    private static Delivery delivery(java.sql.ResultSet r,int i) throws java.sql.SQLException {
        return new Delivery(r.getString("id"),r.getString("kind"),r.getString("lease_id"),
                r.getString("state"),r.getTimestamp("due_at").toInstant(),r.getInt("attempts"));
    }

    private Delivery create(String device,String kind,Instant now) {
        var id=uuid();
        db.update("""
                insert into team_desktop_delivery(id,device_id,kind,due_at,state,expires_at) values(?,?,?,?,'READY',?)
                """,id,device,kind,time(now),time(now.plusSeconds(kind.equals("TEST")?300:7*86400)));
        return new Delivery(id,kind,null,"READY",now,0);
    }

    private Poll lease(Delivery slot,Instant now) {
        var token=uuid();
        db.update("""
                update team_desktop_delivery set lease_id=?,state='LEASED',attempts=attempts+1,due_at=? where id=?
                """,token,time(now.plusSeconds(120)),slot.id);
        return new Poll(true,new Notice(slot.id,token,slot.kind.equals("OFFICE")?"TEAM":slot.kind));
    }

    @Transactional
    public void receipt(String auth,Map<?,?> body) {
        var d=active(auth);
        if (!body.keySet().equals(Set.of("id","lease","outcome"))
                || !(body.get("id") instanceof String id) || !(body.get("lease") instanceof String lease)
                || !(body.get("outcome") instanceof String result) || !Set.of("SHOWN","FAILED").contains(result)
                || !grant(d.id()).settings.enabled) throw invalid();
        var now=now();
        var slot=db.query("""
                select * from team_desktop_delivery where id=? and device_id=? and lease_id=? and expires_at>?
                """,DesktopNotifications::delivery,id,d.id(),lease,time(now)).stream().findFirst().orElseThrow(TeamDevices::invalid);
        if (slot.state.equals(result)) return;
        if (!slot.state.equals("LEASED") || !slot.due.isAfter(now)) throw invalid();
        int delay=switch(slot.attempts) { case 1 -> 60; case 2 -> 300; default -> 1800; };
        db.update("update team_desktop_delivery set state=?,due_at=? where id=?",result,time(now.plusSeconds(delay)),id);
        db.update("""
                update team_desktop_notice set last_outcome=?,last_receipt_at=?,last_kind=? where device_id=?
                """,result,time(now),slot.kind.equals("TEST")?"TEST":"WORK",d.id());
    }

    @Scheduled(fixedDelay=600000,initialDelay=60000)
    void purge() {
        db.update("delete from team_desktop_delivery where expires_at<=current_timestamp");
    }

    private boolean visible(Device d,Batch batch) {
        if (batch.ids.isEmpty()) return false;
        if (!batch.kind.equals("TEAM")) return true;
        var tenants=named.queryForList("""
                select distinct n.tenant_id from team_notice n
                join team_member m on m.tenant_id=n.tenant_id and m.username=n.recipient and m.enabled=true
                where n.id in (:ids) and n.recipient=:actor and n.read_at is null
                """,Map.of("ids",batch.ids,"actor",d.owner().actor()),String.class);
        for (String tenant:tenants) {
            try {
                if (notices.needsDesktop(tenant,batch.ids)) return true;
            } catch (com.finflow.studio.auth.AccessDeniedException removed) {
                // Losing one membership must not suppress other visible organizations.
            }
        }
        return false;
    }

    private static final List<String> KINDS=List.of("DRAFT","REVIEW","TEAM","AI","OFFICE");

    private static final String RUN="""
        select r.id as source_id,r.notice_ready_at as occurred
        from assistant_crew_run r
        join assistant_session s on s.id=r.session_id and s.default_user_id=r.owner_id and s.status='ACTIVE'
        join project p on p.id=s.project_id and p.owner_id=r.owner_id and not p.deleted and p.status='ACTIVE'
        where r.owner_id=:actor and r.status in ('SUCCEEDED','FAILED') and r.continued_as is null
        """;

    private static final String AI=RUN+"""
         and r.daily_seen is null and not r.attention_dismissed and coalesce(r.handoff,'')<>'SUBMITTED'
         and not exists(select 1 from assistant_crew_task_session c
              where c.session_id=s.id and (c.owner_id<>:actor or c.tenant_id not in (:tenant)
                  or not exists(select 1 from team_task t where t.tenant_id=c.tenant_id and t.id=c.task_id
                    and t.owner=:actor and t.status in ('PENDING_CLAIM','IN_PROGRESS','RETURNED_FOR_REVISION')
                    and not t.transfer_pending)))
         and not exists(select 1 from assistant_crew_wetask_session w
              where w.session_id=s.id and (w.owner_id<>:actor or w.project_id<>p.id or %s
                   or exists(select 1 from team_wetask_personal_action a where a.tenant_id=w.tenant_id
                      and a.actor=w.owner_id and a.project_key=w.project_key and a.external_id=w.external_id
                      and a.operation='SUBMIT' and a.state='SENT')))
         and not exists(select 1 from assistant_crew_run newer where newer.session_id=s.id
              and newer.owner_id=r.owner_id and (newer.created_at>r.created_at
                  or (newer.created_at=r.created_at and newer.id>r.id)))
        """;

    private String aiFilter(List<String> tenants,String actor,Map<String,Object> args) {
        // A WeTask mapping only authorizes the matching tenant and employee together.
        // No cross-product of organizations and hashes. Never interpolate user data.
        var authorized=new ArrayList<String>();
        for (var tenant:tenants) {
            var employee=wetask.desktopEmployeeHash(tenant,actor);
            if (employee.isEmpty()) continue;
            int i=authorized.size();
            args.put("source"+i,tenant);
            args.put("employee"+i,employee);
            authorized.add("(w.tenant_id=:source"+i+" and w.employee_hash=:employee"+i+")");
        }
        return AI.formatted(authorized.isEmpty()?"1=1":"not ("+String.join(" or ",authorized)+")");
    }

    private Batch batch(Device d,List<String> tenants,String kind,String deliveryId,Instant since) {
        if (tenants.isEmpty() && !kind.equals("DRAFT") && !kind.equals("AI"))
            return new Batch(kind,List.of(),Instant.MAX);
        var args=new HashMap<String,Object>();
        String sql=switch(kind) {
            case "DRAFT" -> RUN+"""
                 and r.daily_seen=false
                 and not exists(select 1 from assistant_crew_task_session c where c.session_id=s.id)
                 and not exists(select 1 from assistant_crew_wetask_session w where w.session_id=s.id)
                 """;
            case "TEAM" -> """
                 select n.id as source_id,n.created_at as occurred from team_notice n
                 where n.recipient=:actor and n.tenant_id in (:tenant) and n.read_at is null
                 """;
            case "REVIEW" -> CanvasReviews.desktopCandidates();
            case "AI" -> aiFilter(tenants,d.owner().actor(),args);
            case "OFFICE" -> com.finflow.studio.office.OfficeCollaboration.desktopCandidates();
            default -> throw invalid();
        };
        String filter=deliveryId==null ? """
                not exists (select 1 from team_desktop_notice_item i
                            where i.device_id=:device and i.kind=:kind and i.source_id=e.source_id)
                """ : """
                exists (select 1 from team_desktop_notice_item i
                        where i.delivery_id=:batch and i.source_id=e.source_id)
                """;
        args.put("device",d.id());
        args.put("kind",kind);
        args.put("batch",deliveryId);
        args.put("tenant",tenants.isEmpty()?List.of(""):tenants);
        args.put("actor",d.owner().actor());
        args.put("since",time(since));
        var results=named.query("select e.source_id,e.occurred from ("+sql+") e where e.occurred>=:since and "
                +filter+" order by e.occurred,e.source_id limit 200",args,
                (r,n)->Map.entry(r.getString(1),r.getTimestamp(2).toInstant()));
        return new Batch(kind,results.stream().map(Map.Entry::getKey).toList(),
                results.isEmpty()?Instant.MAX:results.getFirst().getValue());
    }
}
