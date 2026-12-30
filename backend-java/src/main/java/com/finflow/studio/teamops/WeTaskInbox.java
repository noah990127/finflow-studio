package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import tools.jackson.databind.annotation.JsonDeserialize;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TaskQuery.instant;

/** A private, per-account view of the employee's open WeTask work across authorized organizations.
 * Reading the inbox never creates a team record or grants a model access to the results.
 */
@RestController
public class WeTaskInbox {
    static final String UI="/api/teamops/my-wetask-inbox";
    static final String API="/internal/teamops/{tenant}/wetask/todos";
    private final EnterprisePolicy policy;
    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate pages;

    private final TeamInbox team;
    private final WeTaskAutomationGuard guard;

    WeTaskInbox(EnterprisePolicy policy,JdbcTemplate db,TeamInbox team,WeTaskAutomationGuard guard) {
        this.guard=guard;
        this.team=team;
        this.policy=policy;
        this.db=db;
        this.pages=new NamedParameterJdbcTemplate(db);
    }

    public record Item(String tenantId,String tenantName,String externalId,String projectKey,String projectName,
                       String title,String status,String priority,Integer progress,Instant dueAt,String url,
                       long version,String description,List<String> actions,Automation automation) {}
    public record Automation(String state,String memberName,String reason,String sessionId,String runId,
                             String format,List<String> sources,boolean retryable,List<String> formats) {
        public Automation(String state,String member,String reason,String session,String run) {
            this(state,member,reason,session,run,"docx",List.of(),false,List.of("docx"));
        }
    }
    public record Source(String tenantId,String tenantName,String state,Instant asOf,boolean automatic,int memberCount,List<String> tools,String browserUrl,String grantRevision) {}
    public record Page(boolean enabled,long total,List<Item> items,List<Source> sources,long reviews,long allTotal,
                       long matching,long allReviews) {}
    public record Claim(String leaseId,String employeeId) {}
    public record Todo(String externalId,String projectKey,String employeeId,String projectName,String title,
                       String status,String priority,Integer progress,Instant dueAt,
                       @JsonDeserialize(using=EnterpriseAgenda.Version.class) Long version,
                       String description,List<String> actions) {}
    static final long MAX_VERSION=9007199254740991L;
    static final Set<String> ACTIONS=Set.of("CLAIM","PROGRESS","BLOCK","RESUME","SUBMIT");
    public record Receipt(String leaseId,String state,String verifiedEmployeeId,Integer page,List<Todo> items) {}
    private record Member(String tenant,String name,int version,long session) {}
    private record Job(String id,String actor,int version,long session,String employeeHash,String state,
                       Instant requested,Instant expires,Instant synced,String visible,String lease,int page) {}

    @ModelAttribute
    void protect(HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site")) ||
                (request.getRequestURI().startsWith("/internal/") &&
                 (request.getHeader("Cookie")!=null || request.getHeader("Origin")!=null))) throw denied();
    }

    private static Job job(ResultSet r,int i) throws SQLException {
        return new Job(r.getString("id"),r.getString("username"),r.getInt("member_version"),
                r.getLong("session_version"),r.getString("employee_hash"),r.getString("state"),
                instant(r,"requested_at"),instant(r,"expires_at"),instant(r,"synced_at"),
                r.getString("visible_id"),r.getString("lease_id"),r.getInt("next_page"));
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("请核对 WeTask 待办内容、归属和分页");
    }

    private String employee(String tenant,String actor) {
        if (!policy.workspace(tenant) || "default".equalsIgnoreCase(actor)) return null;
        try { return policy.weTaskEmployee(tenant,actor); }
        catch (AccessDeniedException denied) { return null; }
    }

    String desktopEmployeeHash(String tenant,String actor) {
        var worker=employee(tenant,actor);
        return worker==null?"":hash(worker);
    }

    private static int number(Object value,int max) {
        if (value instanceof Integer n && n>0 && n<=max) return n;
        throw new IllegalArgumentException("待办页码和数量无效");
    }

    @PostMapping(value=UI, consumes="application/json")
    @Transactional
    public Page inbox(@RequestBody Map<String,Object> body) {
        require(Set.of("page","size","refresh","tenantId","reviewOnly","keyword").containsAll(body.keySet()) &&
                body.getOrDefault("reviewOnly",false) instanceof Boolean &&
                body.getOrDefault("refresh",false) instanceof Boolean);
        String keyword=body.containsKey("keyword") ? TeamInbox.keyword(body.get("keyword")) : "";
        String selected=null;
        if (body.containsKey("tenantId")) {
            require(body.get("tenantId") instanceof String);
            selected=text((String)body.get("tenantId"),64,false);
            if (personal(selected)) throw denied(); // Only the authenticated, unfiltered inbox may read the site channel.
        }
        int page=number(body.getOrDefault("page",1),10_000_000);
        int size=number(body.getOrDefault("size",20),100);
        boolean refresh=Boolean.TRUE.equals(body.get("refresh"));
        if (!ActorContext.isBound()) throw denied();
        String actor=ActorContext.current();
        if ("default".equalsIgnoreCase(actor)) return new Page(false,0,List.of(),List.of(),0,0,0,0);
        // Serialize only this employee's tabs. Do not queue work for inactive users or lock an entire tenant.
        var session=db.queryForList("select session_version from user_account where username=? and enabled=true for update",
                Long.class,actor).stream().findFirst().orElseThrow(TeamDirectory::denied);
        var members=db.query("""
                select m.tenant_id,t.name,m.version,u.session_version from team_member m
                join team_tenant t on t.id=m.tenant_id join user_account u on u.username=m.username
                where m.username=? and m.enabled=true and u.enabled=true and m.tenant_id<>'personal' order by m.tenant_id
                """,(r,i)->new Member(r.getString(1),r.getString(2),r.getInt(3),r.getLong(4)),actor);
        if (selected==null && policy.workspace(PERSONAL))
            members.addFirst(new Member(PERSONAL,"个人 WeTask",0,session));
        if (selected!=null) {
            String filter=selected;
            members=members.stream().filter(m->filter.equals(m.tenant())).toList();
            if (members.isEmpty()) throw denied();
        }
        List<Source> sources=new ArrayList<>();
        List<String> visible=new ArrayList<>();
        Set<String> activeTenants=new HashSet<>();
        Set<String> shared=new HashSet<>();
        String siteEmployee=null;
        Instant now=Instant.now();
        int memberCount=db.queryForObject("select count(*) from assistant_crew where owner_id=?",Integer.class,actor);
        for (var member:members) {
            String tenant=member.tenant();
            if (!policy.workspace(tenant)) continue;
            String employee=employee(tenant,actor);
            boolean site=personal(tenant);
            // The optional site channel comes first. Never collapse two distinct upstream identities.
            if (site) siteEmployee=employee;
            else if (policy.sharesWeTask(tenant) && employee!=null && employee.equals(siteEmployee)) shared.add(tenant);
            Job previous=db.query("select * from team_wetask_todo_read where tenant_id is not distinct from ? and username=? for update",
                    WeTaskInbox::job,storageTenant(tenant),actor).stream().findFirst().orElse(null);
            if (previous!=null && (employee==null || !hash(employee).equals(previous.employeeHash())
                    || member.version()!=previous.version() || member.session()!=previous.session() || !previous.expires().isAfter(now))) {
                db.update("delete from team_wetask_todo_read where id=?",previous.id());
                previous=null;
            }
            if (employee==null) {
                sources.add(new Source(tenant,member.name(),"UNMAPPED",null,false,memberCount,List.of(),"",""));
                continue;
            }
            String state="CHECKING";
            Instant synced=null;
            if (previous==null) {
                db.update("""
                        insert into team_wetask_todo_read(id,tenant_id,username,member_version,session_version,
                            employee_hash,state,requested_at,expires_at,personal_owner) values(?,?,?,?,?,?,'CHECKING',?,?,?)
                        """,uuid(),storageTenant(tenant),actor,member.version(),member.session(),hash(employee),
                        time(now),time(now.plusSeconds(180)),site?actor:null);
            } else {
                state=previous.state();
                synced=previous.synced();
                if (state.equals("CHECKING") && previous.requested().isBefore(now.minusSeconds(90))) {
                    fail(previous,"UNAVAILABLE",now);
                    state="UNAVAILABLE";
                    synced=null;
                } else {
                    if (previous.visible()!=null) {
                        visible.add(previous.id());
                        if (!site) activeTenants.add(tenant);
                    }
                    Instant last=synced!=null ? synced : previous.requested();
                    if (!state.equals("CHECKING") && last.isBefore(now.minusSeconds(refresh ? 5 : 50))) {
                        db.update("""
                                update team_wetask_todo_read set state='CHECKING',requested_at=?,expires_at=?,
                                  next_page=1,lease_id=null,lease_until=null where id=?
                                """,time(now),time(now.plusSeconds(180)),previous.id());
                        state="CHECKING";
                    }
                }
            }
            if (site) {
                sources.add(new Source(PERSONAL,member.name(),state,synced,false,0,List.of(),"",""));
                continue;
            }
            String auth=hash(employee+"\n"+member.version()+"\n"+member.session());
            var grants=guard.permissions(tenant,actor,auth);
            sources.add(new Source(tenant,member.name(),state,synced,grants.enabled(),memberCount,grants.names(),grants.url(),grants.revision()));
        }
        if (visible.isEmpty()) return new Page(!sources.isEmpty(),0,List.of(),sources,0,0,0,0);
        var args=new HashMap<String,Object>(Map.of("actor",actor,"ids",visible,"size",size,"start",(page-1)*size));
        var filter=inboxRows(args,activeTenants,shared,siteEmployee);
        String condition="";
        if (!keyword.isEmpty()) {
            args.put("term",keyword);
            condition="""
                    (position(:term in lower(i.title))>0 or position(:term in lower(i.project_key))>0
                        or position(:term in lower(i.external_id))>0 or position(:term in lower(i.project_name))>0
                        or position(:term in lower(i.tenant_name))>0)
                    """;
        }
        String matching=condition.isEmpty()?"":",count(case when "+condition+" then 1 end),count(case when "+
                condition+" and "+REVIEW+" then 1 end)";
        var counts=pages.queryForObject("select count(*),count(case when "+REVIEW+" then 1 end) "+matching+filter,args,
                (r,n)->new long[]{r.getLong(1),r.getLong(2),r.getLong(keyword.isEmpty()?1:3),r.getLong(keyword.isEmpty()?2:4)});
        if (!condition.isEmpty()) filter+=" and "+condition;
        boolean only=Boolean.TRUE.equals(body.get("reviewOnly"));
        if (only) filter+=" and "+REVIEW;
        var items=pages.query("select i.* "+filter+" order by case when "+REVIEW+" then 0 else 1 end, "+
                "i.due_at asc nulls last,i.tenant_id,i.project_key,i.external_id limit :size offset :start",args,this::item);
        return new Page(true,only?counts[3]:counts[2],items,sources,counts[3],counts[0],counts[2],counts[1]);
    }

    private static final String REVIEW="(i.auto_state='REVIEW' and i.original_requirements=i.requirements_hash "+
            "and i.permitted_actions like '%SUBMIT%')";
    private static final String COLUMNS="""
            select coalesce(t.name,'个人 WeTask') as tenant_name,coalesce(r.tenant_id,'personal') as tenant_id,
                   i.*,j.state as auto_state,j.member_name,j.reason,
                   j.session_id,j.run_id,j.output_format,j.output_formats,j.planned_tools,j.retryable,j.requirements_hash as original_requirements
            """;

    // Scan the whole verified snapshot, including items several pages below the employee's viewport.
    List<Item> candidates(String tenant,int limit) {
        if (personal(tenant)) throw denied();
        var actor=ActorContext.current();
        var args=new HashMap<String,Object>();
        var ids=db.queryForList("""
                select id from team_wetask_todo_read where tenant_id=? and username=? and employee_hash=?
                and state='READY' and visible_id is not null and expires_at>? and synced_at>?
                """,String.class,tenant,actor,guard.employeeHash(tenant),time(Instant.now()),time(Instant.now().minusSeconds(180)));
        if (ids.isEmpty()) return List.of();
        args.put("ids",ids);
        args.put("maxCount",limit);
        var filter=VISIBLE.formatted(team.visibleTaskKeys(args,Set.of(tenant)));
        return pages.query(COLUMNS+filter+"""
                and j.id is null and i.source_version>0 and coalesce(i.progress,0)<100
                and i.permitted_actions like '%SUBMIT%' and i.permitted_actions like '%PROGRESS%'
                and not exists (select 1 from assistant_crew_wetask_session s
                     join assistant_crew_run x on x.session_id=s.session_id and x.owner_id=s.owner_id
                     where s.owner_id=r.username and s.employee_hash=r.employee_hash and s.tenant_id=r.tenant_id
                     and s.project_key=i.project_key and s.external_id=i.external_id)
                and not exists (select 1 from team_wetask_personal_action a where a.tenant_id=r.tenant_id
                     and a.actor=r.username and a.project_key=i.project_key and a.external_id=i.external_id
                     and (a.state in ('QUEUED','LEASED','UNCERTAIN','VERIFYING','FILES_QUEUED','FILES_LEASED','FILES_UNCERTAIN','FILES_VERIFYING')
                         or (a.state='SENT' and a.operation='SUBMIT')))
                order by i.due_at asc nulls last, i.project_key,i.external_id limit :maxCount
                """,args,this::item);
    }

    private Item item(ResultSet r,int index) throws SQLException {
        String tenant=r.getString("tenant_id");
        String external=r.getString("external_id");
        String allowed=r.getString("permitted_actions");
        String state=r.getString("auto_state");
        String reason=r.getString("reason");
        if ("REVIEW".equals(state) && (!Objects.equals(r.getString("original_requirements"),r.getString("requirements_hash"))
                || !allowed.contains("SUBMIT"))) {
            state="MANUAL";
            reason="工单要求或提交权限已改变，请人工核对。";
        }
        var automation=state==null ? null : new Automation(state,Objects.toString(r.getString("member_name"),""),
                reason,r.getString("session_id"),r.getString("run_id"),r.getString("output_format"),
                com.finflow.studio.assistant.CrewPlan.decodeTools(r.getString("planned_tools")),
                r.getBoolean("retryable"),r.getString("output_formats").isBlank()?List.of(r.getString("output_format")):
                    List.of(r.getString("output_formats").split(",")));
        return new Item(tenant,r.getString("tenant_name"),external,r.getString("project_key"),r.getString("project_name"),
                r.getString("title"),r.getString("status"),r.getString("priority"),r.getObject("progress",Integer.class),
                instant(r,"due_at"),policy.taskUrl(tenant,external),r.getLong("source_version"),r.getString("description"),
                allowed.isEmpty()?List.of():List.of(allowed.split(",")),automation);
    }

    /** Resolve from a verified complete snapshot, never from the client's title, permissions or owner. */
    @Transactional(readOnly=true,noRollbackFor=AccessDeniedException.class)
    public Item requireCurrent(String tenant,String project,String external) {
        if (project==null || external==null) throw denied();
        var args=currentSnapshot(tenant);
        args.put("key",project);
        args.put("external",external);
        var filter=VISIBLE.formatted(team.visibleTaskKeys(args,Set.of(tenant)));
        return pages.query(COLUMNS+filter+
                " and i.project_key=:key and i.external_id=:external",args,this::item)
                .stream().findFirst().orElseThrow(TeamDirectory::denied);
    }

    private Map<String,Object> currentSnapshot(String tenant) {
        if (!ActorContext.isBound() || tenant==null || personal(tenant)) throw denied();
        String actor=ActorContext.current();
        String employee=employee(tenant,actor);
        if (employee==null) throw denied();
        Instant now=Instant.now();
        var job=db.query("""
                select * from team_wetask_todo_read where tenant_id=? and username=?
                  and state in ('READY','CHECKING') and visible_id is not null and expires_at>? and synced_at>?
                """,WeTaskInbox::job,tenant,actor,time(now),time(now.minusSeconds(180)))
                .stream().findFirst().orElseThrow(TeamDirectory::denied);
        if (!hash(employee).equals(job.employeeHash())) throw denied();
        var args=new HashMap<String,Object>();
        args.put("actor",actor);
        args.put("ids",List.of(job.id()));
        return args;
    }

    // Filter the complete, verified employee snapshot before limiting. Share the same visibility
    // and deduplication rules as the inbox, without queuing a refresh during proof validation.
    @Transactional(readOnly=true)
    List<Item> currentForCrew(String tenant,String keyword) {
        return currentForCrew(tenant,keyword,null);
    }

    @Transactional(readOnly=true)
    List<Item> currentForCrew(String tenant,String keyword,Item self) {
        var args=currentSnapshot(tenant);
        args.put("term",keyword.toLowerCase(Locale.ROOT));
        args.put("contains",CrewNativeSources.containsLiteral(keyword));
        var filter=VISIBLE.formatted(team.visibleTaskKeys(args,Set.of(tenant)));
        if (self!=null) {
            if (!tenant.equals(self.tenantId()) || self.projectKey()==null || self.externalId()==null) throw denied();
            args.put("selfProject",self.projectKey());
            args.put("selfTicket",self.externalId());
            filter+=" and not (i.project_key=:selfProject and i.external_id=:selfTicket) ";
        }
        return pages.query(COLUMNS+filter+"""
                and (lower(i.external_id)=:term or lower(i.project_key)=:term
                     or lower(i.project_name) like :contains escape '!' or lower(i.title) like :contains escape '!')
                order by i.due_at asc nulls last,i.project_key,i.external_id limit 8
                """,args,this::item);
    }

    @Transactional(readOnly=true)
    public Item requireCurrent(String tenant,String project,String external,long version) {
        var item=requireCurrent(tenant,project,external);
        if (item.version()!=version || version<=0)
            throw new IllegalStateException("工单已变更或缺少可核对的版本，请刷新 WeTask 待办");
        return item;
    }

    // Keep an external item unless the exact same, still-open assignment is already in TeamInbox.
    // An identical title or an external ID in another project is never sufficient.
    private static final String SNAPSHOT="""
             from team_wetask_todo_item i join team_wetask_todo_read r on i.read_id=r.id and i.batch_id=r.visible_id
             left join team_tenant t on r.tenant_id=t.id
             left join team_member m on m.tenant_id=r.tenant_id and m.username=r.username and m.version=r.member_version and m.enabled=true
             join user_account u on u.username=r.username and u.session_version=r.session_version and u.enabled=true
             left join team_wetask_auto_job j on j.tenant_id=r.tenant_id and j.actor=r.username
               and j.employee_hash=r.employee_hash and j.project_key=i.project_key and j.external_id=i.external_id
             where r.username=:actor and r.id in (:ids)
            """;
    private static final String TEAM_ROW="(t.id is not null and m.username is not null)";
    private static final String UNLINKED="""
               and not exists (select 1 from team_connector_link l join (%s) a
                    on a.tenant_id=l.tenant_id and a.id=l.task_id
                    where (%s) and l.project_key=i.project_key and l.external_id=i.external_id)
            """;
    private static final String VISIBLE=SNAPSHOT+" and "+TEAM_ROW+UNLINKED.formatted("%s","l.tenant_id=r.tenant_id");

    // Only the employee's own list includes the read-only site snapshot. Resolve duplicates before
    // counting, searching or paging. An authorized team route retains its version, actions and review.
    private String inboxRows(Map<String,Object> args,Set<String> active,Set<String> shared,String employee) {
        if (employee==null)
            return " from ("+COLUMNS+VISIBLE.formatted(team.visibleTaskKeys(args,active))+") i where 1=1 ";
        args.put("siteHash",hash(employee));
        String eligible=" and ("+TEAM_ROW+" or (r.tenant_id is null and r.personal_owner=:actor and r.employee_hash=:siteHash))";
        // Only the explicitly configured same-upstream group shares project and ticket identifiers.
        // Identical employee IDs alone are not proof that two installations share a namespace.
        if (shared.isEmpty())
            return " from ("+COLUMNS+SNAPSHOT+eligible+UNLINKED.formatted(
                    team.visibleTaskKeys(args,active),"l.tenant_id=r.tenant_id")+") i where 1=1 ";
        args.put("shared",shared);
        active.addAll(shared); // A linked team assignment may already exist before this tenant's first sync.
        String same="l.tenant_id=r.tenant_id or ((r.tenant_id is null or r.tenant_id in (:shared)) and l.tenant_id in (:shared))";
        String ranking="""
                ,row_number() over(partition by case when r.tenant_id in (:shared) then null else r.tenant_id end,
                   i.project_key,i.external_id order by
                     case when r.tenant_id is null then 4
                          when j.state='REVIEW' and j.requirements_hash=i.requirements_hash
                               and i.permitted_actions like '%SUBMIT%' then 0
                          when j.id is not null then 1 when i.permitted_actions<>'' then 2 else 3 end,
                     i.source_version desc,r.tenant_id) as position_in_group
                """;
        return " from ("+COLUMNS+ranking+SNAPSHOT+eligible+
                UNLINKED.formatted(team.visibleTaskKeys(args,active),same)+") i where i.position_in_group=1 ";
    }

    private void authorize(String tenant,String auth) {
        policy.authorizeWeTaskRead(tenant,auth);
        if (!policy.workspace(tenant)) throw denied();
    }

    private String verified(String tenant,Job job) {
        String employee=employee(tenant,job.actor());
        if (employee==null || !hash(employee).equals(job.employeeHash())) return null;
        if (personal(tenant)) return job.version()==0 && !db.queryForList("""
                select 1 from user_account where username=? and session_version=? and enabled=true
                """,job.actor(),job.session()).isEmpty() ? employee : null;
        return db.queryForList("""
                select 1 from team_member m join user_account u on u.username=m.username
                where m.tenant_id=? and m.username=? and m.version=? and u.session_version=?
                and m.enabled=true and u.enabled=true
                """,tenant,job.actor(),job.version(),job.session()).isEmpty() ? null : employee;
    }

    @PostMapping(API+"/claim")
    @Transactional
    public Object claim(@PathVariable String tenant,@RequestHeader(value="Authorization",required=false) String auth) {
        authorize(tenant,auth);
        Instant now=Instant.now();
        var work=db.query("""
                select * from team_wetask_todo_read where tenant_id is not distinct from ? and state='CHECKING'
                and expires_at>? and requested_at>? and (lease_until is null or lease_until<=?)
                order by requested_at,id limit 1 for update skip locked
                """,WeTaskInbox::job,storageTenant(tenant),time(now),time(now.minusSeconds(90)),time(now));
        if (work.isEmpty()) return Map.of();
        var job=work.getFirst();
        String employee=verified(tenant,job);
        if (employee==null) {
            db.update("delete from team_wetask_todo_read where id=?",job.id());
            return Map.of();
        }
        // Reads can be retried from page one. Never mix pages from two attempts.
        if (job.lease()!=null) db.update("delete from team_wetask_todo_item where read_id=? and batch_id=?",job.id(),job.lease());
        String lease=uuid();
        db.update("""
                update team_wetask_todo_read set lease_id=?,lease_until=?,requested_at=?,expires_at=?,next_page=1 where id=?
                """,lease,time(now.plusSeconds(45)),time(now),time(now.plusSeconds(180)),job.id());
        return new Claim(lease,employee);
    }

    private void fail(Job job,String state,Instant now) {
        db.update("delete from team_wetask_todo_item where read_id=?",job.id());
        db.update("""
                update team_wetask_todo_read set state=?,requested_at=?,expires_at=?,lease_id=null,lease_until=null,
                  synced_at=null,visible_id=null,next_page=1 where id=?
                """,state,time(now),time(now.plusSeconds(120)),job.id());
    }

    private static String text(String value,int max,boolean optional) {
        if (optional && value==null) return "";
        require(value!=null && (optional || !value.isBlank()) && value.length()<=max
                && value.codePoints().noneMatch(c->Character.isISOControl(c)||Character.getType(c)==Character.FORMAT));
        return value;
    }

    static String detail(String value) {
        if (value==null) return "";
        require(value.length()<=4000 && value.codePoints().noneMatch(c ->
                (Character.isISOControl(c) && c!='\n' && c!='\t' && c!='\r')
                        || Character.getType(c)==Character.FORMAT || Character.getType(c)==Character.SURROGATE));
        return value;
    }

    @PostMapping(API+"/receipt")
    @Transactional
    public Map<String,Boolean> receipt(@PathVariable String tenant,
            @RequestHeader(value="Authorization",required=false) String auth,@RequestBody Receipt receipt) {
        authorize(tenant,auth);
        var now=Instant.now();
        var job=db.query("""
                select * from team_wetask_todo_read where tenant_id is not distinct from ? and state='CHECKING'
                and lease_id=? and lease_until>? and expires_at>? for update
                """,WeTaskInbox::job,storageTenant(tenant),receipt.leaseId(),time(now),time(now)).stream()
                .findFirst().orElseThrow(TeamDirectory::denied);
        String actor=verified(tenant,job);
        if (actor==null) {
            db.update("delete from team_wetask_todo_read where id=?",job.id());
            return Map.of("accepted",false);
        }
        require(receipt.page()!=null && receipt.page()==job.page() && receipt.items()!=null &&
                receipt.items().size()<=100 && receipt.state()!=null);
        var ack=Map.of("accepted",true);
        String state=receipt.state();
        if (Set.of("UNAVAILABLE","LOGIN_REQUIRED","MISMATCH").contains(state)) {
            require(receipt.items().isEmpty());
            fail(job,state,now);
            return ack;
        }
        require("READY".equals(state) || "PAGE".equals(state) && !receipt.items().isEmpty());
        if (!actor.equals(receipt.verifiedEmployeeId()) ||
                receipt.items().stream().anyMatch(t->t==null || !actor.equals(t.employeeId()))) {
            fail(job,"MISMATCH",now);
            return ack;
        }
        var entries=new ArrayList<Object[]>();
        for (var item:receipt.items()) {
            require(item.externalId()!=null && item.externalId().matches("[A-Za-z0-9_:.@/-]{1,160}"));
            require(text(item.projectKey(),256,false).codePoints().noneMatch(c->Character.isWhitespace(c)||Character.isSpaceChar(c)));
            require(item.progress()==null || item.progress()>=0 && item.progress()<=100);
            var actions=item.actions()==null ? List.<String>of() : item.actions();
            require(actions.size()<=ACTIONS.size() && actions.stream().allMatch(a->a!=null && ACTIONS.contains(a))
                    && new HashSet<>(actions).size()==actions.size());
            require(item.version()==null ? actions.isEmpty() : item.version()>0 && item.version()<=MAX_VERSION
                    && (item.version()<MAX_VERSION || actions.isEmpty()));
            entries.add(new Object[]{job.id(),job.lease(),item.externalId(),item.projectKey(),text(item.projectName(),160,true),
                    text(item.title(),240,false),text(item.status(),64,false),text(item.priority(),32,true),
                    item.progress(),item.dueAt()==null?null:time(item.dueAt()),item.version()==null?0L:item.version(),
                    detail(item.description()),personal(tenant)?"":String.join(",",actions),
                    WeTaskAutomationGuard.requirements(item.title(),item.description())});
        }
        if (!entries.isEmpty()) db.batchUpdate("""
                insert into team_wetask_todo_item(read_id,batch_id,external_id,project_key,project_name,
                    title,status,priority,progress,due_at,source_version,description,permitted_actions,requirements_hash) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,entries);
        if ("PAGE".equals(state)) {
            db.update("""
                    update team_wetask_todo_read set next_page=next_page+1,lease_until=?,requested_at=?,expires_at=? where id=?
                    """,time(now.plusSeconds(45)),time(now),time(now.plusSeconds(180)),job.id());
        } else {
            db.update("""
                    update team_wetask_todo_read set visible_id=?,state='READY',synced_at=?,expires_at=?,
                    lease_id=null,lease_until=null,next_page=1 where id=?
                    """,job.lease(),time(now),time(now.plusSeconds(180)),job.id());
            db.update("delete from team_wetask_todo_item where read_id=? and batch_id<>?",job.id(),job.lease());
            if (personal(tenant)) return ack;
            db.update("update team_wetask_auto_policy set due_at=? where tenant_id=? and actor=? and enabled=true",
                    time(now),tenant,job.actor());
            // A completed, authoritative read can retire a review. A temporary read failure cannot.
            // Reassigning the item back must not resurrect a withdrawn review automatically.
            db.update("""
                    update team_wetask_auto_job set state='MANUAL',updated_at=?,reason='工单归属、要求或权限已变化，请本人核对。'
                    where tenant_id=? and actor=? and employee_hash=? and state='REVIEW' and not exists (
                        select 1 from team_wetask_todo_item i where i.read_id=? and i.batch_id=?
                        and i.project_key=team_wetask_auto_job.project_key and i.external_id=team_wetask_auto_job.external_id
                        and i.requirements_hash=team_wetask_auto_job.requirements_hash and i.permitted_actions like '%SUBMIT%')
                    """,time(now),tenant,job.actor(),job.employeeHash(),job.id(),job.lease());
        }
        return ack;
    }

    @Scheduled(fixedDelay=60000)
    public void expire() {
        db.update("delete from team_wetask_todo_read where expires_at<=?",time(Instant.now()));
    }
}
