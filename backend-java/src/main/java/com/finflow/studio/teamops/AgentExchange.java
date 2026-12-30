package com.finflow.studio.teamops;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.TeamDevices.uuid;

/** The provider must use the employee's delegated identity. No bearer credentials or device
 * instructions travel on this channel. Unknown delivery is never retried automatically. */
@RestController
@RequestMapping(value="/internal/teamops/{tenant}/{provider:outlook|wetask}/agent",consumes="application/json")
public class AgentExchange {
    public record Payload(String keyword,String project,String key,long version,String recipient,String subject,
                          String text,Integer progress) {}
    public record Match(String project,String key,long version,String title,String excerpt,List<String> actions) {}
    public record Receipt(String lease,String state,String verifiedEmployeeId,List<Match> items,String externalId) {}
    private record Job(String id,String actor,String auth,String op,String payload,String ack) {}
    record Result(String state,List<Match> matches) {}
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final EnterprisePolicy policy;
    private final WeTaskQueue identities;
    private final TeamGovernance governance;

    AgentExchange(JdbcTemplate db,ObjectMapper json,EnterprisePolicy policy,WeTaskQueue identities,TeamGovernance governance) {
        this.db=db;
        this.json=json;
        this.policy=policy;
        this.identities=identities;
        this.governance=governance;
    }

    @ModelAttribute
    void protect(@PathVariable String tenant,@PathVariable String provider,
                 @RequestHeader(value="Authorization",required=false) String auth,
                 HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if (request.getHeader("Cookie")!=null || request.getHeader("Origin")!=null || request.getQueryString()!=null
                || "cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) throw denied();
        policy.authorize(tenant,provider,auth);
    }

    String identity(String tenant,String actor,String provider) {
        if (!policy.enabled(tenant,provider)) throw denied();
        return identities.identity(tenant,actor);
    }

    String enqueue(String tenant,String actor,String provider,String op,Payload payload) {
        String id=uuid();
        var now=Instant.now();
        db.update("""
                insert into team_agent_exchange(id,tenant_id,username,provider,identity_hash,operation,state,payload,created_at,deadline)
                values(?,?,?,?,?,?,'QUEUED',?,?,?)
                """,id,tenant,actor,provider,identity(tenant,actor,provider),op,json.writeValueAsString(payload),
                Timestamp.from(now),Timestamp.from(now.plusSeconds("SEARCH".equals(op)?18:180)));
        return id;
    }

    Result result(String tenant,String actor,String provider,String id) {
        return db.query("""
                select state,result_json,operation,deadline from team_agent_exchange
                 where tenant_id=? and username=? and provider=? and id=? and identity_hash=?
                """,(r,n)->{
            String state=r.getString(1);
            boolean read="SEARCH".equals(r.getString(3));
            if (!r.getTimestamp(4).toInstant().isAfter(Instant.now())) {
                if (read || state.equals("QUEUED")) state="EXPIRED";
                else if (state.equals("LEASED")) state="UNCERTAIN";
            }
            return new Result(state,read && state.equals("READY")?
                    List.of(json.readValue(r.getString(2),Match[].class)):List.of());
        },tenant,actor,provider,id,identity(tenant,actor,provider)).stream().findFirst().orElseThrow(TeamDirectory::denied);
    }

    private List<Job> jobs(String tenant,String provider,String filter,String value) {
        return db.query("select * from team_agent_exchange where tenant_id=? and provider=? and deadline>current_timestamp and "
                +filter+" order by created_at,id limit 1 for update skip locked",(r,n)->new Job(r.getString("id"),
                r.getString("username"),r.getString("identity_hash"),r.getString("operation"),r.getString("payload"),null),
                tenant,provider,value);
    }

    private String verify(String tenant,String provider,Job job) {
        governance.requireEnabled(tenant,TeamGovernance.CHAT);
        governance.requireEnabled(tenant,AgentConnections.POLICY);
        if (!job.auth().equals(identity(tenant,job.actor(),provider))) throw denied();
        return "wetask".equals(provider)?policy.weTaskEmployee(tenant,job.actor()):policy.employeeId(tenant,job.actor());
    }

    @Transactional
    @PostMapping("/claim")
    public Map<String,Object> claim(@PathVariable String tenant,@PathVariable String provider,@RequestBody Map<String,Object> body) {
        if (!body.isEmpty()) throw denied();
        for (var job:jobs(tenant,provider,"state=?","QUEUED")) {
            String employee;
            try { employee=verify(tenant,provider,job); }
            catch (com.finflow.studio.auth.AccessDeniedException | TeamGovernance.Blocked unavailable) {
                db.update("update team_agent_exchange set state='REVOKED',payload='' where id=?",job.id());
                return Map.of();
            }
            String lease=uuid();
            db.update("update team_agent_exchange set state='LEASED',lease=?,payload='' where id=?",lease,job.id());
            return Map.of("lease",lease,"employeeId",employee,"operation",job.op(),"requestId",job.id(),
                    "payload",json.readValue(job.payload(),Payload.class));
        }
        return Map.of();
    }

    @Transactional
    @PostMapping("/receipt")
    public Map<String,Boolean> receipt(@PathVariable String tenant,@PathVariable String provider,@RequestBody Receipt r) {
        if (r.lease()==null || r.lease().length()!=36) throw denied();
        // Retrying an ACK must never call the provider again. A write can finish
        // after the claim deadline. Only its original lease can resolve ambiguity.
        String ack=TeamDevices.hash(json.writeValueAsString(r));
        var job=db.query("""
                select id,username,identity_hash,operation,payload,ack_hash from team_agent_exchange
                where tenant_id=? and provider=? and created_at>?
                  and ((lease=? and ((state='LEASED' and deadline>current_timestamp)
                       or (operation<>'SEARCH' and state in ('LEASED','UNCERTAIN'))))
                    or (operation<>'SEARCH' and ack_hash=?)) for update
                """,(row,n)->new Job(row.getString("id"),row.getString("username"),row.getString("identity_hash"),
                        row.getString("operation"),null,row.getString("ack_hash")),
                tenant,provider,Timestamp.from(Instant.now().minusSeconds(30L*86400)),r.lease(),ack)
                .stream().findFirst().orElseThrow(TeamDirectory::denied);
        boolean read="SEARCH".equals(job.op());
        if (!(read?Set.of("READY","FAILED","REVOKED"):Set.of("SENT","FAILED","REVOKED","CONFLICT","UNCERTAIN")).contains(r.state()))
            throw denied();
        String employee=verify(tenant,provider,job);
        if (!employee.equals(r.verifiedEmployeeId()) && !Set.of("FAILED","UNCERTAIN","REVOKED").contains(r.state())) throw denied();
        String result="";
        if ("READY".equals(r.state())) {
            if (r.items()==null || r.items().size()>8) throw denied();
            var seen=new HashSet<List<String>>();
            for (var m:r.items()) {
                if (m==null || !valid(m.title(),256) || m.excerpt()==null || m.excerpt().length()>900 ||
                        m.actions()==null || m.actions().size()>5 || !WeTaskInbox.ACTIONS.containsAll(m.actions())) throw denied();
                if (provider.equals("wetask")) {
                    if (!valid(m.project(),256) || !valid(m.key(),160) || m.version()<=0 || m.version()>WeTaskInbox.MAX_VERSION
                            || !seen.add(List.of(m.project(),m.key()))) throw denied();
                } else if (!m.actions().isEmpty() || m.project()!=null || m.key()!=null || m.version()!=0) throw denied();
            }
            result=json.writeValueAsString(r.items());
        } else if (r.items()!=null) throw denied();
        if ("SENT".equals(r.state())) {
            if (!valid(r.externalId(),256)) throw denied();
            result=TeamDevices.hash(r.externalId());
        }
        if (!ack.equals(job.ack()))
            db.update("update team_agent_exchange set state=?,result_json=?,lease=?,ack_hash=? where id=?",
                    r.state(),result,"UNCERTAIN".equals(r.state())?r.lease():null,read?null:ack,job.id());
        return Map.of("accepted",true);
    }

    private static boolean valid(String value,int size) {
        return value!=null && !value.isBlank() && value.length()<=size && value.chars().noneMatch(Character::isISOControl);
    }

    @Scheduled(fixedDelay=60000)
    void expire() {
        db.update("delete from team_agent_exchange where operation='SEARCH' and deadline<current_timestamp");
        db.update("update team_agent_exchange set payload='',state='EXPIRED' where state='QUEUED' and deadline<current_timestamp");
        var now=Instant.now();
        db.update("""
                delete from team_agent_exchange where created_at<=?
                   or (deadline<? and state not in ('LEASED','UNCERTAIN'))
                """,Timestamp.from(now.minusSeconds(30L*86400)),Timestamp.from(now.minusSeconds(86400)));
    }
}
