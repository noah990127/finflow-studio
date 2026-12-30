package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDevices.*;

/** A private MCP read. No desktop dependency, user-supplied identity, tool name or project selection. */
@RestController
public class WeTaskProjects {
    static final String WEB="/api/teamops/{tenant}/my-wetask-projects";
    static final String BRIDGE="/internal/teamops/{tenant}/wetask/projects";
    public record Project(String key,String name) {}
    public record Result(String id,String state,List<Project> items) {}
    public record Claim(String leaseId,String employeeId) {}
    public record Receipt(String leaseId,String state,String verifiedEmployeeId,List<Project> items) {}
    private record Job(String id,String actor,String digest) {}
    private final TeamDirectory directory;
    private final EnterprisePolicy policy;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    WeTaskProjects(TeamDirectory directory,EnterprisePolicy policy,JdbcTemplate db,ObjectMapper json) {
        this.directory=directory;
        this.policy=policy;
        this.db=db;
        this.json=json;
    }

    @ModelAttribute
    void protect(HttpServletRequest req,HttpServletResponse res) {
        res.setHeader("Cache-Control","no-store");
        if ("cross-site".equalsIgnoreCase(req.getHeader("Sec-Fetch-Site")) ||
                (req.getRequestURI().startsWith("/internal/") &&
                (req.getHeader("Origin")!=null || req.getHeader("Cookie")!=null))) throw TeamDirectory.denied();
    }

    private String employee(String tenant,String actor) {
        if (!policy.enabled(tenant,"wetask") || "default".equalsIgnoreCase(actor)) return null;
        try { return policy.weTaskEmployee(tenant,actor); }
        catch (AccessDeniedException denied) { return null; }
    }

    private static final String LIVE="""
             from team_wetask_project_read j
            join team_member m on m.tenant_id=j.tenant_id and m.username=j.username and m.enabled=true and m.version=j.member_version
            join user_account u on u.username=j.username and u.enabled=true and u.session_version=j.session_version
            where j.tenant_id=? and j.expires_at>?
            """;

    private Result result(String tenant,String actor,String employee,String id) {
        return db.query("select j.state,j.items "+LIVE+" and j.id=? and j.username=? and j.employee_hash=?",
                (r,i)->new Result(id,r.getString("state"),List.of(json.readValue(r.getString("items"),Project[].class))),
                tenant,time(Instant.now()),id,actor,hash(employee)).stream().findFirst().orElseThrow(TeamDirectory::denied);
    }

    @Transactional
    @PostMapping(value=WEB,consumes="application/json")
    public Result begin(@PathVariable String tenant,@RequestBody Map<String,Object> fields) {
        check(fields.isEmpty(),"仅支持查询本人项目");
        var actor=directory.scope(tenant).actor();
        var employee=employee(tenant,actor);
        if (employee==null) return new Result("","UNMAPPED",List.of());
        // Coalesce concurrent tabs on the member row, not a tenant-wide lock.
        var member=db.queryForObject("select version from team_member where tenant_id=? and username=? and enabled=true for update",
                Integer.class,tenant,actor);
        var session=db.queryForObject("select session_version from user_account where username=? and enabled=true",Integer.class,actor);
        var now=Instant.now();
        var existing=db.queryForList("select j.id "+LIVE+"""
                 and j.username=? and j.employee_hash=? and (j.state='CHECKING' or j.requested_at>?)
                """,String.class,tenant,time(now),actor,hash(employee),time(now.minusSeconds(4)));
        if (!existing.isEmpty()) return result(tenant,actor,employee,existing.getFirst());
        db.update("delete from team_wetask_project_read where tenant_id=? and username=?",tenant,actor);
        String id=uuid();
        db.update("""
                insert into team_wetask_project_read(id,tenant_id,username,member_version,session_version,employee_hash,
                state,requested_at,expires_at,items) values(?,?,?,?,?,?,'CHECKING',?,?,'[]')
                """,id,tenant,actor,member,session,hash(employee),time(now),time(now.plusSeconds(40)));
        return new Result(id,"CHECKING",List.of());
    }

    @GetMapping(WEB+"/{id}")
    public Result read(@PathVariable String tenant,@PathVariable String id) {
        var actor=directory.scope(tenant).actor();
        var employee=employee(tenant,actor);
        if (employee==null) throw TeamDirectory.denied();
        return result(tenant,actor,employee,id);
    }

    private List<Job> jobs(String tenant,String predicate,Object value) {
        // Lock only the request. Membership and session are checked again before returning any data.
        return db.query("select * from team_wetask_project_read where tenant_id=? and expires_at>? and state='CHECKING' and "
                +predicate+" order by requested_at,id limit 1 for update skip locked",
                (r,i)->new Job(r.getString("id"),r.getString("username"),r.getString("employee_hash")),tenant,time(Instant.now()),value);
    }

    private String verify(String tenant,Job job) {
        String employee=employee(tenant,job.actor());
        if (employee==null || !job.digest().equals(hash(employee)) || db.queryForList("select j.id "+LIVE+" and j.id=?",
                tenant,time(Instant.now()),job.id()).isEmpty()) return null;
        return employee;
    }

    @Transactional
    @PostMapping(BRIDGE+"/claim")
    public Claim claim(@PathVariable String tenant,@RequestHeader(value="Authorization",required=false) String auth) {
        policy.authorize(tenant,"wetask",auth);
        var rows=jobs(tenant,"(lease_until is null or lease_until<=?)",time(Instant.now()));
        if (rows.isEmpty()) return new Claim(null,null);
        var row=rows.getFirst();
        String employee=verify(tenant,row);
        if (employee==null) {
            db.update("delete from team_wetask_project_read where id=?",row.id());
            return new Claim(null,null);
        }
        String lease=uuid();
        db.update("update team_wetask_project_read set lease_id=?,lease_until=? where id=?",
                lease,time(Instant.now().plusSeconds(18)),row.id());
        return new Claim(lease,employee);
    }

    @Transactional
    @PostMapping(BRIDGE+"/receipt")
    public Map<String,Boolean> finish(@PathVariable String tenant,
            @RequestHeader(value="Authorization",required=false) String auth,@RequestBody Receipt receipt) {
        policy.authorize(tenant,"wetask",auth);
        var rows=jobs(tenant,"lease_id=? and lease_until>current_timestamp",receipt.leaseId());
        if (rows.isEmpty()) throw TeamDirectory.denied();
        var row=rows.getFirst();
        String employee=verify(tenant,row);
        if (employee==null) throw TeamDirectory.denied();
        String state=receipt.state();
        boolean ok="READY".equals(state) || "PARTIAL".equals(state);
        check(ok || "LOGIN_REQUIRED".equals(state) || "MISMATCH".equals(state) || "UNAVAILABLE".equals(state),"项目核验状态错误");
        var items=receipt.items();
        check(items!=null && items.size()<=500 && (ok || items.isEmpty()),"项目清单无效");
        if (ok && !employee.equals(receipt.verifiedEmployeeId())) {
            state="MISMATCH";
            items=List.of();
        }
        var seen=new HashSet<String>();
        for (var item:items) {
            check(item!=null && valid(item.key(),256) && valid(item.name(),160) && seen.add(item.key()),"项目字段无效或重复");
        }
        db.update("""
                update team_wetask_project_read set state=?,items=?,lease_id=null,lease_until=null,expires_at=? where id=?
                """,state,json.writeValueAsString(items),time(Instant.now().plusSeconds(45)),row.id());
        return Map.of("accepted",true);
    }

    private static boolean valid(String value,int size) {
        return value!=null && !value.isBlank() && value.length()<=size && value.codePoints().noneMatch(c ->
                Character.isISOControl(c) || Character.getType(c)==Character.FORMAT);
    }

    @Scheduled(fixedDelay=60000)
    public void expire() {
        db.update("delete from team_wetask_project_read where expires_at<=?",time(Instant.now()));
    }
}
