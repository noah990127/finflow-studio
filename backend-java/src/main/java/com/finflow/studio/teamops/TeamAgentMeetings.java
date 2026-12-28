package com.finflow.studio.teamops;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamDirectory.blank;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** A conversation can offer an action. Only a signed-in user can review or consume the
 * short-lived snapshot through this controller. No confirmation endpoint exists on MCP. */
@RestController
@RequestMapping("/api/teamops/{tenant}/assistant/meetings")
class TeamAgentMeetings {
    static final String TOOL="meeting.prepare_management";
    static final List<String> ACTIONS=List.of("BIND","BIND_ENABLE","ENABLE","PAUSE","UNBIND");
    record Prepare(String question,String projectId,String unitId,String owner,Boolean mine,
                   String deviceId,LocalDate date,String chosenProjectId,String choiceId,String scope,
                   @JsonDeserialize(using=TeamDecisions.Confirmation.class) Boolean allowModel,
                   @JsonDeserialize(using=TeamDecisions.Confirmation.class) Boolean autoAssign,
                   @JsonDeserialize(using=TeamDecisions.Confirmation.class) Boolean load,String requestId) {
        static Prepare from(TeamAgent.Request r) {
            return new Prepare(r.question(),r.projectId(),r.unitId(),r.owner(),r.mine(),
                    null,null,null,null,null,null,null,null,null);
        }
    }
    record Option(String id,String name) {}
    record Candidate(String id,String name,boolean series) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Card(String state,String message,String kind,String title,String scope,LocalDate date,String deviceId,
                String chosenProjectId,String choiceId,List<Option> devices,List<Option> projects,List<Candidate> choices,
                boolean allowModel,boolean autoAssign,boolean assignmentAvailable,String previewId,Instant expiresAt,
                List<String> summary,String requestId) {}
    record Done(String message,String bindingId) {}
    private record Turn(String key,String identity,String context,String kind,String preview,String snapshot,String state,
                        String binding,Instant expires) {}
    private final TeamDevices devices;
    private final TeamDirectory directory;
    private final TeamGovernance governance;
    private final TeamAgentMeetingPlan plans;
    private final TeamAgentBinding actions;
    private final TeamNoticePolicy clock;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    TeamAgentMeetings(TeamDevices devices,TeamDirectory directory,TeamGovernance governance,TeamAgentMeetingPlan plans,
                      TeamAgentBinding actions,TeamNoticePolicy clock,JdbcTemplate db,ObjectMapper json,PlatformTransactionManager manager) {
        this.devices=devices;
        this.directory=directory;
        this.governance=governance;
        this.plans=plans;
        this.actions=actions;
        this.clock=clock;
        this.db=db;
        this.json=json;
        tx=new TransactionTemplate(manager);
    }

    @ModelAttribute
    void secure(HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","private, no-store");
        if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) throw denied();
    }

    private void policy(String tenant) {
        for (String name:List.of(TeamGovernance.CHAT,TOOL,"meeting.list_mine","project.list_mine"))
            governance.requireEnabled(tenant,name);
    }

    @Scheduled(fixedDelay=60000)
    void expire() { db.update("delete from team_agent_meeting_turn where expires_at<=current_timestamp"); }

    private String identity(Owner owner) {
        return hash(json.writeValueAsString(owner));
    }

    private Turn find(String column,String id,Owner owner,boolean lock) {
        var row=db.query("""
                select turn_key,owner_hash,context_hash,intent,preview_id,snapshot_json,state,binding_id,expires_at
                from team_agent_meeting_turn where tenant_id=? and username=? and """+" "+column+"=?"+
                (lock?" for update":""),(r,n)->new Turn(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getTimestamp(9).toInstant()),
                owner.tenant(),owner.actor(),id).stream().findFirst().orElse(null);
        if (row!=null && (!row.identity().equals(identity(owner)) || !row.expires().isAfter(Instant.now()))) throw denied();
        return row;
    }

    private static Instant until() { return Instant.now().plusSeconds(600).truncatedTo(java.time.temporal.ChronoUnit.MILLIS); }
    private static Card empty(String state,String message) {
        return new Card(state,message,"","","",null,"","","",List.of(),List.of(),List.of(),false,false,false,"",null,List.of(),"");
    }

    @PostMapping(value="/prepare",consumes="application/json")
    Card prepare(@PathVariable String tenant,@RequestBody Prepare p) { return propose(tenant,p,null); }

    // A model can suggest the operation family only. Such a suggestion starts with no
    // desktop query, no meeting selection, no automation permissions and no confirmable token.
    Card propose(String tenant,Prepare p,String suggestion) {
        String question=TaskRules.required(p.question(),2000,"问题");
        var intent=TeamAgentMeetingIntent.parse(question,ZonedDateTime.now(clock.zone()));
        if (intent==null && suggestion==null && blank(p.requestId()).isEmpty()) {
            directory.scope(tenant);
            return empty("NONE","");
        }
        if (suggestion!=null && (!ACTIONS.contains(suggestion) || !TeamAgentMeetingIntent.maySuggest(question))) throw denied();
        policy(tenant);
        var owner=devices.owner(tenant);
        String id=blank(p.requestId());
        if (id.isEmpty()) id=uuid();
        if (!id.matches("[a-zA-Z0-9_-]{8,64}")) throw denied();
        String request=id;
        String key=hash(json.writeValueAsString(List.of(tenant,owner.actor(),id)));
        String context=hash(json.writeValueAsString(List.of(question,blank(p.projectId()),blank(p.unitId()),
                blank(p.owner()),Boolean.TRUE.equals(p.mine()))));
        return tx.execute(status->{
            var turn=find("turn_key",key,owner,true);
            if (turn!=null && (!turn.context().equals(context) || !Set.of("READY","OPEN").contains(turn.state()))) throw denied();
            String kind=intent!=null?intent.kind():turn!=null?turn.kind():suggestion;
            if (kind==null) return empty("NONE","");
            if (turn!=null && !turn.kind().equals(kind)) throw denied();
            var effective=intent!=null ? intent : new TeamAgentMeetingIntent(kind,
                    kind.equals("BIND") || kind.equals("UNBIND")?"":"SERIES","","",null,false,false);
            var expires=turn==null?until():turn.expires();
            if (turn==null) {
                db.update("""
                        insert into team_agent_meeting_turn(turn_key,tenant_id,username,owner_hash,context_hash,intent,state,expires_at)
                        values(?,?,?,?,?,?,'OPEN',?)
                        """,key,tenant,owner.actor(),identity(owner),context,kind,time(expires));
            }
            var plan=plans.resolve(tenant,owner,p,effective,suggestion!=null);
            if (plan.choice()!=null) {
                // Rebuild under the same lock used by rename, permission and automation edits.
                // Polls waiting for a desktop result do not serialize unrelated tenant work.
                if (db.queryForList("select id from team_tenant where id=? for update",tenant).isEmpty()
                        || !devices.owner(tenant).equals(owner)) throw denied();
                policy(tenant);
                plan=plans.resolve(tenant,owner,p,effective,suggestion!=null);
            }
            var preview="";
            if (plan.choice()!=null) {
                String stored=json.writeValueAsString(actions.snapshot(tenant,plan.choice()));
                preview=turn!=null && stored.equals(turn.snapshot()) ? turn.preview() : uuid();
                db.update("update team_agent_meeting_turn set preview_id=?,snapshot_json=?,state='READY' where turn_key=?",
                        preview,stored,key);
            } else if (turn!=null && turn.preview()!=null) {
                db.update("update team_agent_meeting_turn set preview_id=null,snapshot_json='',state='OPEN' where turn_key=?",key);
            }
            return plan.card(request,preview,expires);
        });
    }

    private Turn pending(String tenant,Map<String,Object> body,boolean lock) {
        if (!body.keySet().equals(Set.of("previewId","confirmed")) || !Boolean.TRUE.equals(body.get("confirmed"))
                || !(body.get("previewId") instanceof String id) || !id.matches("[a-f0-9-]{36}")) throw denied();
        var row=find("preview_id",id,devices.owner(tenant),lock);
        if (row==null) throw new IllegalStateException("预览已变化或失效，请重新核对。");
        return row;
    }

    private static Done receipt(Turn row,String binding) {
        return new Done(switch(row.kind()) {
            case "BIND" -> "会议已绑定到项目。";
            case "BIND_ENABLE" -> "已核对项目绑定并开启会后自动处理。";
            case "ENABLE" -> "已开启会后自动处理。";
            case "PAUSE" -> "已暂停会后自动处理。";
            case "UNBIND" -> "已解除会议绑定。";
            default -> throw denied();
        },binding);
    }

    @PostMapping(value="/confirm",consumes="application/json")
    Done confirm(@PathVariable String tenant,@RequestBody Map<String,Object> body) {
        policy(tenant);
        var initial=pending(tenant,body,false);
        if ("DONE".equals(initial.state())) return receipt(initial,initial.binding());
        if (!"READY".equals(initial.state())) throw denied();
        // Admission uses its own transaction. Never perform it while holding a domain lock.
        try (var audit=governance.start(tenant,TOOL,"action="+initial.kind())) {
            var result=tx.execute(status->{
                var turn=pending(tenant,body,true);
                if ("DONE".equals(turn.state())) return receipt(turn,turn.binding());
                if (!"READY".equals(turn.state())) throw denied();
                var snapshot=json.readValue(turn.snapshot(),TeamAgentBinding.Snapshot.class);
                String id=actions.execute(tenant,snapshot);
                // The services above now hold the same tenant lock used by policy edits.
                policy(tenant);
                if (!turn.expires().isAfter(Instant.now())) throw denied();
                db.update("""
                        update team_agent_meeting_turn set state='DONE',snapshot_json='',binding_id=?,expires_at=?
                        where turn_key=?
                        """,id,time(until()),turn.key());
                return receipt(turn,id);
            });
            audit.success();
            return result;
        }
    }

    @PostMapping(value="/cancel",consumes="application/json")
    Done cancel(@PathVariable String tenant,@RequestBody Map<String,Object> body) {
        return tx.execute(status->{
            var turn=pending(tenant,body,true);
            if ("DONE".equals(turn.state())) throw new IllegalStateException("操作已经完成，无法取消。");
            db.update("update team_agent_meeting_turn set state='CANCELLED',snapshot_json='' where turn_key=?",turn.key());
            return new Done("已取消，没有修改会议绑定或自动化。","");
        });
    }
}
