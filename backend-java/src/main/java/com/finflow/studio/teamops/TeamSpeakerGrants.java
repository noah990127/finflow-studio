package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** A grant never changes project membership, host permissions or access to a transcript. */
@RestController
@RequestMapping("/api/teamops/{tenant}/projects/{project}/meeting-speakers")
public class TeamSpeakerGrants {
    public record Edit(String host, String speaker, String action,
                       @JsonDeserialize(using=TeamDecisions.WholeNumber.class) int days,
                       @JsonDeserialize(using=TeamDecisions.WholeNumber.class) int version, String requestId,
                       @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed) {}
    public record Entry(String host, String speaker, String issuer, String state, Instant since,
                        Instant expiresAt, int version) {}
    public record Panel(boolean admin, List<String> hosts, List<String> speakers, List<Entry> grants) {}
    private record Mutation(String project, Edit input) {}
    private record Row(String host,String speaker,String issuer,String binding,String state,
                       Instant since,Instant expiresAt,int version) {}
    private record Snapshot(String unit, Set<String> managers, Set<String> eligible,
                            Map<String,Integer> versions, Set<String> admins, List<Row> grants) {}

    private final JdbcTemplate db;
    private final TeamDirectory directory;
    private final EnterprisePolicy policy;
    private final TeamEvents events;

    public TeamSpeakerGrants(JdbcTemplate db, TeamDirectory directory, EnterprisePolicy policy, TeamEvents events) {
        this.db=db;
        this.directory=directory;
        this.policy=policy;
        this.events=events;
    }

    private Snapshot snapshot(TeamDirectory.Scope scope, String project) {
        String tenant=scope.tenant();
        if (!scope.managedProjects().contains(project)) throw TeamDirectory.denied();
        String unit=scope.projectUnits().get(project);
        var versions=new HashMap<String,Integer>();
        var admins=new HashSet<String>();
        db.query("""
                select m.username,m.version,m.role from team_member m join user_account a on a.username=m.username
                where m.tenant_id=? and m.enabled=true and a.enabled=true
                """,r->{
            versions.put(r.getString(1),r.getInt(2));
            if ("ADMIN".equals(r.getString(3))) admins.add(r.getString(1));
        },tenant);
        var grants=db.query("""
                select host,speaker,issuer,binding_hash,state,valid_from,expires_at,version from team_speaker_grant
                where tenant_id=? and project_id=? and (?=true or host=?) order by expires_at desc,host,speaker
                """,(r,n)->new Row(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),
                r.getTimestamp(6).toInstant(),r.getTimestamp(7).toInstant(),r.getInt(8)),tenant,project,scope.admin(),scope.actor());
        boolean active=Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from team_project where tenant_id=? and id=? and status='ACTIVE')
                """,Boolean.class,tenant,project));
        return new Snapshot(unit, active ? directory.recipients(tenant,unit,project) : Set.of(),
                active ? directory.eligibleMembers(tenant,unit,project) : Set.of(),versions,admins,grants);
    }

    private String employee(String tenant,String username) {
        try { return policy.employeeId(tenant,username); }
        catch (AccessDeniedException unavailable) { return ""; }
    }

    boolean mapped(String tenant,String username) {
        return !employee(tenant,username).isBlank();
    }

    // Invalidate even after re-enabling a member, moving a project or remapping a login.
    private String binding(Snapshot s,String tenant,String host,String speaker,String issuer) {
        if (!s.admins.contains(issuer) || !s.managers.contains(host) || !s.eligible.contains(speaker)
                || speaker.equals(host) || speaker.equals(issuer)) return "";
        String hostId=employee(tenant,host), speakerId=employee(tenant,speaker);
        if (hostId.isEmpty() || speakerId.isEmpty()) return "";
        return EnterpriseAgenda.digest(String.join("\n",s.unit,hostId,speakerId,
                String.valueOf(s.versions.get(host)),String.valueOf(s.versions.get(speaker)),String.valueOf(s.versions.get(issuer))));
    }

    private String state(Snapshot s,String tenant,Row row,Instant now) {
        if (row.state.equals("REVOKED")) return row.state;
        if (!row.expiresAt.isAfter(now)) return "EXPIRED";
        return row.binding.equals(binding(s,tenant,row.host,row.speaker,row.issuer)) ? row.state : "INVALID";
    }

    @GetMapping
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Panel read(@PathVariable String tenant,@PathVariable String project) {
        var scope=directory.scope(tenant);
        var s=snapshot(scope,project);
        var now=Instant.now();
        var hosts=scope.admin()? s.managers.stream().filter(u->mapped(tenant,u)).sorted().toList() : List.<String>of();
        var speakers=scope.admin()? s.eligible.stream().filter(u->!scope.actor().equals(u) && mapped(tenant,u))
                .sorted().toList() : List.<String>of();
        var items=s.grants.stream().map(row->new Entry(row.host,row.speaker,row.issuer,state(s,tenant,row,now),
                row.since,row.expiresAt,row.version)).toList();
        return new Panel(scope.admin(),hosts,speakers,items);
    }

    @PostMapping
    @Transactional
    public void edit(@PathVariable String tenant,@PathVariable String project,@RequestBody Edit input) {
        if (!input.confirmed || input.host==null || input.speaker==null || input.action==null
                || !Set.of("NOMINATE","ACCEPT","REVOKE").contains(input.action))
            throw new IllegalArgumentException("请确认主持人、指令人和授权操作");
        var prior=events.begin(tenant,input.requestId,new Mutation(project,input));
        var scope=directory.scope(tenant);
        var s=snapshot(scope,project);
        String actor=scope.actor();
        boolean nominate="NOMINATE".equals(input.action), accept="ACCEPT".equals(input.action);
        if (nominate ? !scope.admin() : !actor.equals(input.host) && (accept || !scope.admin()))
            throw TeamDirectory.denied();
        if (prior!=null) return;
        var old=s.grants.stream().filter(g->g.host.equals(input.host) && g.speaker.equals(input.speaker)).findFirst().orElse(null);
        var now=Instant.now();
        if (input.version!=(old==null ? 0 : old.version) || (!nominate && old==null))
            throw new IllegalStateException("授权已变化，请刷新后核对");
        if (nominate && (input.days<1 || input.days>90)) throw new IllegalArgumentException("授权期限为 1 至 90 天");
        if (nominate && old!=null && Set.of("ACTIVE","PENDING").contains(state(s,tenant,old,now)))
            throw new IllegalStateException("请先撤销旧授权");
        if (accept && !state(s,tenant,old,now).equals("PENDING")) throw new IllegalStateException("该授权已失效，请重新提名");
        String issuer=nominate ? actor : old.issuer;
        String binding=nominate ? binding(s,tenant,input.host,input.speaker,actor) : old.binding;
        if (binding.isEmpty()) throw TeamDirectory.denied();
        String state=nominate ? "PENDING" : accept ? "ACTIVE" : "REVOKED";
        var expires=nominate ? now.plus(input.days,ChronoUnit.DAYS) : old.expiresAt;
        var since=state.equals("REVOKED") ? old.since : now;
        if (old==null) {
            db.update("""
                    insert into team_speaker_grant(tenant_id,project_id,unit_id,host,speaker,issuer,binding_hash,state,
                    valid_from,expires_at,version) values (?,?,?,?,?,?,?,?,?,?,1)
                    """,tenant,project,s.unit,input.host,input.speaker,issuer,binding,state,Timestamp.from(since),Timestamp.from(expires));
        } else {
            db.update("""
                    update team_speaker_grant set issuer=?,unit_id=?,binding_hash=?,state=?,valid_from=?,expires_at=?,version=version+1
                    where tenant_id=? and project_id=? and host=? and speaker=?
                    """,issuer,s.unit,binding,state,Timestamp.from(since),Timestamp.from(expires),tenant,project,input.host,input.speaker);
        }
        events.emit(tenant,input.requestId,"meeting_rule",project,"SPEAKER_"+input.action,
                Map.of("host",input.host,"speaker",input.speaker,"issuer",issuer,"expiresAt",expires,
                        "version",input.version+1),List.of());
    }

    // Called under the same tenant lock as task creation. The host still has to authorize automation separately.
    Map<String,Integer> active(String tenant,TeamMeetings.Meeting meeting) {
        var scope=directory.scope(tenant);
        if (!scope.actor().equals(meeting.host) || !scope.manages(meeting.unitId,meeting.projectId)
                || meeting.projectId.isBlank()) return Map.of();
        var s=snapshot(scope,meeting.projectId);
        var allowed=new HashMap<String,Integer>();
        var now=Instant.now();
        // One host can have only one occurrence at a given start instant. A second channel, changed
        // external ID or edited transcript must never dispatch a second set of commands for that slot.
        if (meeting.heldAt.isBefore(now.minus(3,ChronoUnit.DAYS)) || Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from team_meeting m join team_meeting current_meeting
                    on m.tenant_id=current_meeting.tenant_id and m.host=current_meeting.host
                    and m.held_at=current_meeting.held_at and m.id<>current_meeting.id
                    where current_meeting.tenant_id=? and current_meeting.id=?)
                """,Boolean.class,tenant,meeting.id))) return Map.of();
        for (var row:s.grants) {
            if (row.host.equals(meeting.host) && !meeting.heldAt.isBefore(row.since) && meeting.participants.contains(row.speaker)
                    && state(s,tenant,row,now).equals("ACTIVE")) allowed.put(row.speaker,row.version);
        }
        return allowed;
    }
}
