package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.Map;

import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.WeTaskAccounts.*;

/**
 * Employee-scoped verification of the corporate delegation. Called inside
 * WeTaskAccounts transactions. A successful observation is informational only:
 * neither a project right nor authorization for any subsequent connector call.
 */
final class WeTaskIdentity {
    private final JdbcTemplate db;
    private final EnterprisePolicy policy;
    WeTaskIdentity(JdbcTemplate db,EnterprisePolicy policy) {
        this.db=db;
        this.policy=policy;
    }
    private record Route(String name,int member,String employee) {}
    private record Check(String actor,String route,int member,int session,String employeeHash) {}
    private String employee(String route,String actor) {
        try { return policy.weTaskEmployee(route,actor); }
        catch (AccessDeniedException denied) { return null; }
    }

    Status request(Map<String,Boolean> input,String team) {
        if (!ActorContext.isBound() || "default".equalsIgnoreCase(ActorContext.current())) throw TeamDirectory.denied();
        if (!input.isEmpty() && (!input.keySet().equals(java.util.Set.of("refresh")) || input.get("refresh")==null))
            throw new IllegalArgumentException("请仅提交是否刷新账号状态");
        String actor=ActorContext.current();
        var session=db.queryForList("select session_version from user_account where username=? and enabled=true for update",
                Integer.class,actor).stream().findFirst().orElseThrow(TeamDirectory::denied);
        Route route=null;
        if (policy.workspace(PERSONAL)) {
            String id=employee(PERSONAL,actor);
            if (id==null) return new Status("UNMAPPED");
            if (team!=null) {
                var mapped=employee(team,actor);
                if (mapped==null) return new Status("UNMAPPED");
                if (!mapped.equals(id)) return new Status("MISMATCH");
            }
            route=new Route(PERSONAL,0,id);
        } else {
            // Existing deployments can check once through an authorized bridge.
            // Never infer that two different upstream IDs are the same person.
            boolean enabled=false;
            for (var member:db.query("""
                    select tenant_id,version from team_member where username=? and enabled=true order by tenant_id
                    """,(r,i)->new Route(r.getString(1),r.getInt(2),null),actor)) {
                if (personal(member.name()) || !policy.enabled(member.name(),"wetask")) continue;
                enabled=true;
                var id=employee(member.name(),actor);
                if (id==null) continue;
                if (route!=null && !route.employee().equals(id)) return new Status("MISMATCH");
                if (route==null) route=new Route(member.name(),member.member(),id);
            }
            if (route==null) return new Status(enabled?"UNMAPPED":"DISABLED");
        }
        String digest=hash(route.employee());
        var now=Instant.now();
        var cached=db.query("""
                select state,requested_at from team_wetask_identity_check
                where username=? and route=? and member_version=? and session_version=? and employee_hash=? and expires_at>?
                """,(r,i)->{
            String state=r.getString(1);
            boolean refresh=Boolean.TRUE.equals(input.get("refresh")) && !"CHECKING".equals(state)
                    && r.getTimestamp(2).toInstant().isBefore(now.minusSeconds(5));
            return refresh ? "" : state;
        },actor,route.name(),route.member(),session,digest,time(now));
        if (!cached.isEmpty() && !cached.getFirst().isEmpty()) return new Status(cached.getFirst());
        db.update("delete from team_wetask_identity_check where username=?",actor);
        db.update("""
                insert into team_wetask_identity_check(username,route,member_version,session_version,employee_hash,
                    state,requested_at,expires_at) values(?,?,?,?,?,'CHECKING',?,?)
                """,actor,route.name(),route.member(),session,digest,time(now),time(now.plusSeconds(45)));
        return new Status("CHECKING");
    }

    private static Check row(java.sql.ResultSet r,int index) throws java.sql.SQLException {
        return new Check(r.getString("username"),r.getString("route"),r.getInt("member_version"),
                r.getInt("session_version"),r.getString("employee_hash"));
    }

    private String validated(Check check) {
        if (personal(check.route())!=policy.workspace(PERSONAL)) return null;
        if (db.queryForList("select 1 from user_account where username=? and enabled=true and session_version=?",
                check.actor(),check.session()).isEmpty()) return null;
        if (!personal(check.route()) && db.queryForList("""
                select 1 from team_member where username=? and tenant_id=? and enabled=true and version=?
                """,check.actor(),check.route(),check.member()).isEmpty()) return null;
        String id=employee(check.route(),check.actor());
        return id!=null && hash(id).equals(check.employeeHash()) ? id : null;
    }

    Claim claim(String route) {
        var now=Instant.now();
        var rows=db.query("""
                select * from team_wetask_identity_check where route=? and state='CHECKING' and expires_at>?
                    and (lease_until is null or lease_until<=?) order by requested_at,username limit 1 for update skip locked
                """,WeTaskIdentity::row,route,time(now),time(now));
        if (rows.isEmpty()) return null;
        var check=rows.getFirst();
        var id=validated(check);
        if (id==null) {
            db.update("delete from team_wetask_identity_check where username=?",check.actor());
            return null;
        }
        String lease=uuid();
        db.update("update team_wetask_identity_check set lease_id=?,lease_until=? where username=?",
                lease,time(now.plusSeconds(20)),check.actor());
        return new Claim(lease,id);
    }

    boolean receipt(String route,Receipt receipt) {
        var now=Instant.now();
        var checks=db.query("""
                select * from team_wetask_identity_check where route=? and state='CHECKING'
                    and lease_id=? and lease_until>? and expires_at>? for update
                """,WeTaskIdentity::row,route,receipt.leaseId(),time(now),time(now));
        if (checks.isEmpty()) return false;
        var check=checks.getFirst();
        var id=validated(check);
        if (id==null) throw TeamDirectory.denied();
        var state=receipt.state();
        if ("CONNECTED".equals(state) && !id.equals(receipt.verifiedEmployeeId())) state="MISMATCH";
        db.update("""
                update team_wetask_identity_check set state=?,expires_at=?,lease_id=null,lease_until=null where username=?
                """,state,time(now.plusSeconds("CONNECTED".equals(state)?120:30)),check.actor());
        return true;
    }
}
