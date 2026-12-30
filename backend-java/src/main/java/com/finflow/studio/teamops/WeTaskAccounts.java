package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static com.finflow.studio.teamops.TeamDevices.*;

/** The primary route is per employee. Older desktops retain their scoped verification protocol. */
@RestController
public class WeTaskAccounts {
    static final String WEB="/api/teamops/{tenant}/devices/{device}/wetask-account";
    static final String BRIDGE="/internal/teamops/{tenant}/wetask/account";
    final TeamDevices devices;
    final EnterprisePolicy policy;
    final JdbcTemplate db;
    private final WeTaskIdentity identity;

    WeTaskAccounts(TeamDevices devices, EnterprisePolicy policy, JdbcTemplate db) {
        this.devices=devices;
        this.policy=policy;
        this.db=db;
        this.identity=new WeTaskIdentity(db,policy);
    }
    record Status(String state) {}
    record Claim(String leaseId,String employeeId) {}
    record Receipt(String leaseId,String state,String verifiedEmployeeId) {}

    @ModelAttribute
    void protect(HttpServletRequest req,HttpServletResponse res) {
        res.setHeader("Cache-Control","no-store");
        if ("cross-site".equalsIgnoreCase(req.getHeader("Sec-Fetch-Site")) ||
                (req.getRequestURI().startsWith("/internal/") &&
                 (req.getHeader("Origin")!=null || req.getHeader("Cookie")!=null))) throw TeamDirectory.denied();
    }

    private String employee(Device d) {
        if (d==null || !d.active() || d.grants()==null || !devices.valid(d.owner()) ||
                "default".equalsIgnoreCase(d.owner().actor())) return null;
        try { return policy.weTaskEmployee(d.owner().tenant(),d.owner().actor()); }
        catch (AccessDeniedException denied) { return null; }
    }

    @Transactional
    @PostMapping(value="/api/teamops/my-wetask-account",consumes="application/json")
    public Status myAccount(@RequestBody Map<String,Boolean> request) {
        return identity.request(request,null);
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000)
    public void purgeObservations() {
        db.update("delete from team_wetask_identity_check where expires_at<=?",time(Instant.now()));
    }

    @Transactional
    @PostMapping(value=WEB,consumes="application/json")
    public Status checkAccount(@PathVariable String tenant,@PathVariable String device,
                               @RequestBody Map<String,Boolean> request) {
        var owner=devices.panelOwner(tenant);
        boolean accountScope=personal(tenant) || policy.sharesWeTask(tenant);
        if (accountScope) db.queryForList("select username from user_account where username=? for update",owner.actor());
        var d=devices.owned(owner,device);
        if (!d.active() || d.grants()==null) throw TeamDirectory.denied();
        if (!personal(tenant) && !policy.enabled(tenant,"wetask")) return new Status("DISABLED");
        if (accountScope) return identity.request(request,personal(tenant)?null:tenant);
        var id=employee(d);
        if (id==null) return new Status("UNMAPPED");
        var now=Instant.now();
        var cached=db.query("""
                select state,requested_at from team_wetask_device_account
                where tenant_id=? and device_id=? and member_version=? and employee_hash=? and expires_at>?
                """,(r,i)->{
            var state=r.getString(1);
            boolean refresh=Boolean.TRUE.equals(request.get("refresh")) && !"CHECKING".equals(state)
                    && r.getTimestamp(2).toInstant().isBefore(now.minusSeconds(5));
            return refresh ? "" : state;
        },tenant,device,d.owner().member(),hash(id),time(now));
        if (!cached.isEmpty() && !cached.getFirst().isEmpty()) return new Status(cached.getFirst());
        // The device row is locked, including for the first insert across Studio instances.
        db.update("delete from team_wetask_device_account where tenant_id=? and device_id=?",tenant,device);
        db.update("""
                insert into team_wetask_device_account(device_id,tenant_id,member_version,employee_hash,state,requested_at,expires_at)
                values(?,?,?,?,'CHECKING',?,?)
                """,device,tenant,d.owner().member(),hash(id),time(now),time(now.plusSeconds(45)));
        return new Status("CHECKING");
    }

    private record Check(String device,String employeeHash,int member) {}
    private static Check checkRow(java.sql.ResultSet r,int index) throws java.sql.SQLException {
        return new Check(r.getString(1),r.getString(2),r.getInt(3));
    }
    // Revalidate the exact membership at claim and receipt. The physical device
    // remains paired after a departure, so its session alone is insufficient.
    private String verified(String tenant,Check row) {
        var physical=devices.lookup(row.device(),false);
        if (physical==null || !physical.active() || !devices.valid(physical.owner())) return null;
        var owner=devices.context(tenant,physical.owner().actor()).orElse(null);
        if (owner==null || owner.member()!=row.member() || personal(tenant)) return null;
        try {
            var id=employee(devices.project(physical,owner));
            return id!=null && hash(id).equals(row.employeeHash())?id:null;
        } catch (AccessDeniedException missing) { return null; }
    }

    @Transactional
    @PostMapping(BRIDGE+"/claim")
    public Claim claim(@PathVariable String tenant,@RequestHeader(value="Authorization",required=false) String auth) {
        policy.authorizeWeTaskRead(tenant,auth);
        var next=identity.claim(tenant);
        if (next!=null) return next;
        if (personal(tenant) || policy.sharesWeTask(tenant)) return new Claim(null,null);
        var now=Instant.now();
        var rows=db.query("""
                select device_id,employee_hash,member_version from team_wetask_device_account where tenant_id=? and state='CHECKING'
                and expires_at>? and (lease_until is null or lease_until<=?)
                order by requested_at,device_id limit 1 for update skip locked
                """,WeTaskAccounts::checkRow,tenant,time(now),time(now));
        if (rows.isEmpty()) return new Claim(null,null);
        var row=rows.getFirst();
        var id=verified(tenant,row);
        if (id==null) {
            db.update("delete from team_wetask_device_account where tenant_id=? and device_id=?",tenant,row.device());
            return new Claim(null,null);
        }
        var lease=uuid();
        db.update("update team_wetask_device_account set lease_id=?,lease_until=? where tenant_id=? and device_id=?",
                lease,time(now.plusSeconds(20)),tenant,row.device());
        return new Claim(lease,id);
    }

    @Transactional
    @PostMapping(BRIDGE+"/receipt")
    public Map<String,Boolean> receipt(@PathVariable String tenant,
            @RequestHeader(value="Authorization",required=false) String auth,@RequestBody Receipt body) {
        policy.authorizeWeTaskRead(tenant,auth);
        var state=body.state();
        check(state!=null && Set.of("CONNECTED","LOGIN_REQUIRED","MISMATCH","UNAVAILABLE").contains(state)
                && ("CONNECTED".equals(state)==(body.verifiedEmployeeId()!=null)), "WeTask 账号核对结果无效");
        if (identity.receipt(tenant,body)) return Map.of("accepted",true);
        if (personal(tenant) || policy.sharesWeTask(tenant)) throw TeamDirectory.denied();
        var now=Instant.now();
        var rows=db.query("""
                select device_id,employee_hash,member_version from team_wetask_device_account where tenant_id=? and lease_id=?
                and state='CHECKING' and expires_at>? and lease_until>? for update
                """,WeTaskAccounts::checkRow,tenant,body.leaseId(),time(now),time(now));
        if (rows.isEmpty()) throw TeamDirectory.denied();
        var row=rows.getFirst();
        var id=verified(tenant,row);
        if (id==null) throw TeamDirectory.denied();
        if ("CONNECTED".equals(state) && !id.equals(body.verifiedEmployeeId())) state="MISMATCH";
        db.update("""
                update team_wetask_device_account set state=?,expires_at=?,lease_id=null,lease_until=null where tenant_id=? and device_id=?
                """,state,time(now.plusSeconds("CONNECTED".equals(state)?120:30)),tenant,row.device());
        return Map.of("accepted",true);
    }
}
