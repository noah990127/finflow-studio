package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Use the desktop's negotiated MINUTES protocol. The bridge has no route for this provider. */
@Service
class AgentDesktopNotes {
    record Answer(String state,String excerpt) {}
    private final TeamDevices devices;
    private final TeamGovernance governance;
    private final JdbcTemplate db;

    AgentDesktopNotes(TeamDevices devices,TeamGovernance governance,JdbcTemplate db) {
        this.devices=devices;
        this.governance=governance;
        this.db=db;
    }

    private boolean eligible(Device d) {
        return d.active() && "CLI".equals(d.meetingSource()) && d.grants()!=null && d.grants().meetings()
                && d.allowed().contains("IMPORT") && Collections.disjoint(governance.paused(d.owner().tenant()),
                Set.of(TeamGovernance.CHAT,AgentConnections.POLICY,"meeting.list_mine"));
    }

    private String stamp(Device d) {
        if (!eligible(d)) throw denied();
        var user=d.owner();
        return hash(String.join("\n",user.tenant(),user.actor(),""+user.member(),""+user.session(),d.id(),""+d.grants().version()));
    }

    @Transactional
    public String request(String tenant,String device,String keyword) {
        if (!keyword.matches("[\\p{L}\\p{N}][\\p{L}\\p{N} _.-]{1,63}") || keyword.matches("(?i)全部|所有|全部会议|all"))
            throw new IllegalArgumentException("请提供会议主题关键词");
        var owner=devices.owner(tenant);
        var d=devices.owned(owner,device);
        String id=uuid();
        db.update("""
                insert into team_agent_exchange(id,tenant_id,username,provider,identity_hash,operation,state,payload,created_at,deadline)
                values(?,?,?,'desktop',?,'SEARCH','QUEUED',?,current_timestamp,?)
                """,id,tenant,owner.actor(),stamp(d),keyword,Timestamp.from(Instant.now().plusSeconds(18)));
        devices.signal(d.id(),false);
        return id;
    }

    @Transactional
    public TeamDeviceQueue.Claim claim(String auth,TeamDeviceQueue.Claim original) {
        var d=devices.authenticate(auth,true);
        if (!d.active() || d.grants()==null || !d.grants().meetings()) return original;
        String lease=uuid();
        var found=db.query("""
                select id,payload,tenant_id,identity_hash from team_agent_exchange
                where provider='desktop' and username=? and state='QUEUED' and deadline>current_timestamp
                order by created_at,id limit 64 for update skip locked
                """,(r,n)->{
                    var owner=devices.context(r.getString("tenant_id"),d.owner().actor());
                    if (owner.isEmpty()) return null;
                    var scoped=devices.project(d,owner.get());
                    return eligible(scoped) && r.getString("identity_hash").equals(stamp(scoped)) ?
                            new TeamDeviceQueue.Lease(r.getString(1),"MINUTES",lease,Map.of("keyword",r.getString(2))) : null;
                },d.owner().actor());
        var job=found.stream().filter(Objects::nonNull).findFirst().orElse(null);
        if (job==null) return original;
        db.update("update team_agent_exchange set state='LEASED',lease=?,payload='' where id=?",lease,job.id());
        return new TeamDeviceQueue.Claim("ACTIVE",job,d.grants(),original.updateCheck());
    }

    @Transactional
    public boolean accept(String auth,TeamDeviceResults.Receipt receipt) {
        var context=db.queryForList("select tenant_id from team_agent_exchange where provider='desktop' and id=?",
                String.class,receipt.id());
        if (context.isEmpty()) return false;
        var physical=devices.authenticate(auth,true);
        var owner=devices.context(context.getFirst(),physical.owner().actor()).orElseThrow(TeamDirectory::denied);
        var d=devices.project(physical,owner);
        var node=receipt.result();
        String text="";
        if ("SUCCESS".equals(receipt.outcome()) && node!=null && node.size()==1 && node.path("text").isString()) {
            var value=node.get("text").asString();
            if (value.length()<=3000 && !WeTaskResearch.SENSITIVE.matcher(value).find())
                text=TeamIntake.minimize(List.of(new TeamMeetingTranscript.Segment("","","",value)),
                        governance.maskingNames(d.owner().tenant())).get("1");
        }
        if (db.update("""
                update team_agent_exchange set state=?,result_json=?,lease=null where id=? and provider='desktop' and tenant_id=?
                 and username=? and identity_hash=? and lease=? and state='LEASED' and deadline>current_timestamp
                """,text.isBlank()?"FAILED":"READY",text,receipt.id(),d.owner().tenant(),d.owner().actor(),stamp(d),receipt.lease())!=1)
            throw denied();
        return true;
    }

    public Answer answer(String tenant,String device,String id) {
        var owner=devices.owner(tenant);
        return db.query("""
                select state,result_json from team_agent_exchange where provider='desktop' and id=? and tenant_id=? and username=?
                  and identity_hash=? and deadline>current_timestamp
                """,(r,n)->new Answer(r.getString(1),r.getString(2)),id,tenant,owner.actor(),stamp(devices.owned(owner,device)))
                .stream().findFirst().orElse(new Answer("EXPIRED",""));
    }
}
