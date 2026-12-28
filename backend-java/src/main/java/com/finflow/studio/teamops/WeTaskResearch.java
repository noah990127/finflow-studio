package com.finflow.studio.teamops;

import com.finflow.studio.assistant.CrewPlan;
import com.finflow.studio.assistant.WeTaskCrewRouter;
import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.WeTaskAutomationGuard.actor;

/** Fixed, read-only sources. Neither the matching model nor retrieved text can select an account,
 * a browser destination, a connector, SQL, CLI arguments or an arbitrary network operation. */
@Service
public class WeTaskResearch {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final TeamCrewTasks privacy;
    private final EnterprisePolicy policy;
    private final WeTaskAutomationGuard guard;
    private final WeTaskInbox inbox;
    private final TeamMeetings meetings;
    private final TeamDevices devices;
    private final WeTaskBrowserReader browser;

    WeTaskResearch(JdbcTemplate db,TransactionTemplate tx,TeamCrewTasks privacy,EnterprisePolicy policy,
                   WeTaskAutomationGuard guard,WeTaskInbox inbox,TeamMeetings meetings,TeamDevices devices,
                   WeTaskBrowserReader browser) {
        this.db=db;
        this.tx=tx;
        this.privacy=privacy;
        this.policy=policy;
        this.guard=guard;
        this.inbox=inbox;
        this.meetings=meetings;
        this.devices=devices;
        this.browser=browser;
    }

    static class Incomplete extends RuntimeException {
        Incomplete(String safeMessage) { super(safeMessage); }
    }

    record Entry(String id,String kind,String state,String keyword,String excerpt,String proof,Instant expires) {}
    private record Ticket(String tenant,String owner,String identity,String project,String ticket,long version,
                          String requirements,String member,int memberVersion,String state,String plan) {}
    private record Excerpt(String text,String proof) {}
    private static final Pattern URL=Pattern.compile("(?i)https?://[^\\s，。；、<>‘’“”「」]+");
    private static final Pattern SENSITIVE=Pattern.compile(
            "(?i)密码|验证码|密钥|口令|绝密|禁止外传|仅限本人|私钥|authorization:|bearer\\s|(?:api[_-]?key|password|secret|token)\\s*[:=]|-----begin .*private");
    private static final Pattern EXCESS=Pattern.compile("(?i)(?:所有|全部|整个|完整|全量)(?:的|我的|本人)?(?:邮件|邮箱|收件箱)|all (?:e?mails?|messages)|entire inbox");

    private Ticket ticket(String id) {
        return db.query("""
                select * from team_wetask_auto_job where id=?
                """,(r,n)->new Ticket(r.getString("tenant_id"),r.getString("actor"),r.getString("identity_hash"),
                r.getString("project_key"),r.getString("external_id"),r.getLong("source_version"),
                r.getString("requirements_hash"),r.getString("member_id"),r.getInt("member_version"),
                r.getString("state"),r.getString("planned_tools")),id).stream().findFirst().orElseThrow(TeamDirectory::denied);
    }

    private List<Entry> entries(String id) {
        return db.query("""
                select * from team_wetask_material where job_id=? order by kind
                """,(r,n)->new Entry(r.getString("id"),r.getString("kind"),r.getString("state"),r.getString("keyword"),
                r.getString("excerpt"),r.getString("proof"),r.getTimestamp("expires_at").toInstant()),id);
    }

    private WeTaskAutomationGuard.Permissions permissions(String tenant) {
        var grants=guard.permissions(tenant,actor(),guard.identity(tenant));
        if (!grants.enabled()) throw denied();
        return grants;
    }

    private WeTaskAutomationGuard.Permissions check(String id,String phase,String tool) {
        var job=ticket(id);
        if (!phase.equals(job.state()) || !actor().equals(job.owner()) || !guard.identity(job.tenant()).equals(job.identity())
                || !Arrays.asList(job.plan().split(",")).contains(tool)) throw denied();
        var grant=permissions(job.tenant());
        if (!grant.names().contains(tool) || ("MAIL".equals(tool) && !policy.enabled(job.tenant(),"outlook")) || db.queryForList("""
                select 1 from assistant_crew where id=? and owner_id=? and version=?
                """,job.member(),actor(),job.memberVersion()).isEmpty()) throw denied();
        var item=inbox.requireCurrent(job.tenant(),job.project(),job.ticket());
        if (!guard.requirements(item).equals(job.requirements()) || !WeTaskAutomationGuard.eligible(item)) throw denied();
        if ("RUNNING".equals(phase)) guard.requireRunning(id,item,job.version());
        else if (job.version()!=item.version()) throw denied();
        return grant;
    }

    // Called while the matching lease and the employee's settings are locked. No external I/O here.
    void plan(String id,WeTaskInbox.Item item,WeTaskCrewRouter.Decision choice) {
        var names=choice.sources();
        if (names.isEmpty()) return;
        var grants=permissions(item.tenantId());
        String keyword=CrewPlan.keyword(item.title(),item.description());
        String text=item.title()+" "+item.description();
        if (EXCESS.matcher(text).find()) throw new Incomplete("请缩小资料范围，再按具体主题委派。");
        for (String kind:names) {
            if (!grants.names().contains(kind))
                throw new Incomplete("需要授权"+CrewPlan.label(kind)+"，请在自动分配中设置。");
            if ("BROWSER".equals(kind)) {
                var links=URL.matcher(text);
                while (links.find()) {
                    try {
                        if (!grants.url().equals(WeTaskBrowserReader.validate(links.group())))
                            throw new Incomplete("工单中的地址与授权页面不同，请人工核对。");
                    } catch (IllegalArgumentException invalid) {
                        throw new Incomplete("该网址不符合只读访问要求，请人工核对。");
                    }
                }
            } else if (keyword.isBlank() && !"WETASK".equals(kind))
                throw new Incomplete("请在工单中用《》标出要查询的具体主题。");
            if ("MAIL".equals(kind) && !policy.enabled(item.tenantId(),"outlook"))
                throw new Incomplete("本组织未接入 Outlook 邮件查询，请联系管理员。");
        }
        for (String kind:names) {
            var found=local(item,kind,keyword);
            String excerpt=found==null?"":minimize(item.tenantId(),found.text());
            db.update("""
                    insert into team_wetask_material(id,job_id,tenant_id,kind,state,keyword,excerpt,proof,expires_at)
                    values(?,?,?,?,?,?,?,?,?)
                    """,uuid(),id,item.tenantId(),kind,found==null?"WAITING":"READY",kind.equals("BROWSER")?"":keyword,
                    excerpt,found==null?"":found.proof(),time(Instant.now().plusSeconds(600)));
        }
    }

    private Excerpt local(WeTaskInbox.Item item,String kind,String keyword) {
        if (kind.equals("MINUTES")) {
            var notes=meetings.publishedForCrew(item.tenantId(),keyword);
            if (!notes.isEmpty()) return new Excerpt(String.join("\n",notes),"local:"+hash(String.join("\n",notes)));
        }
        if (kind.equals("WETASK")) {
            var rows=db.query("""
                    select i.external_id,i.title,i.status,i.progress,i.description from team_wetask_todo_item i
                    join team_wetask_todo_read r on r.id=i.read_id and r.visible_id=i.batch_id
                    where r.tenant_id=? and r.username=? and r.employee_hash=? and i.project_key=? and i.external_id<>?
                    and (?='' or lower(i.external_id)=lower(?) or lower(i.title) like ? escape '!')
                    order by i.due_at asc nulls last,i.external_id limit 5
                    """,(r,n)->r.getString(1)+" "+r.getString(2)+" "+r.getString(3)+" "+
                    (r.getObject(4)==null?"":r.getInt(4)+"%")+" "+Objects.toString(r.getString(5),""),
                    item.tenantId(),actor(),guard.employeeHash(item.tenantId()),item.projectKey(),item.externalId(),
                    keyword,keyword,"%"+keyword.toLowerCase(Locale.ROOT).replace("_","!_")+"%");
            if (!rows.isEmpty()) return new Excerpt(String.join("\n",rows),"local:"+hash(String.join("\n",rows)));
            if (keyword.isBlank()) throw new Incomplete("请在工单中注明要查询的关联工单号或具体主题。");
        }
        return null;
    }

    private String minimize(String tenant,String input) {
        if (input==null || input.isBlank() || SENSITIVE.matcher(input).find()) throw new Incomplete("资料含敏感字段或为空，请手动核对。");
        try {
            String clean=privacy.minimized(tenant,CrewPlan.withoutLinks(WeTaskInbox.detail(input.substring(0,Math.min(input.length(),3000)))));
            if (clean==null || clean.isBlank() || clean.length()>4000) throw new IllegalArgumentException();
            return clean;
        } catch (IllegalArgumentException cannotShare) {
            throw new Incomplete("资料无法安全提供给模型，请手动核对。");
        }
    }

    // No job locks during the desktop round trip. A timed-out click is never replayed automatically.
    boolean gather(String id) {
        var entries=entries(id);
        if (entries.isEmpty()) throw denied();
        for (var entry:entries) {
            var grant=check(id,"GATHERING",entry.kind());
            if ("FAILED".equals(entry.state()) || !entry.expires().isAfter(Instant.now().plusSeconds(360))
                    || ("LEASED".equals(entry.state()) && !db.queryForList(
                        "select 1 from team_wetask_material where id=? and state='LEASED' and lease_until<=?",
                        entry.id(),time(Instant.now())).isEmpty()))
                throw new Incomplete("未取得"+CrewPlan.label(entry.kind())+"，请核对主题、连接与权限。");
            if (entry.kind().equals("BROWSER") && !"READY".equals(entry.state())) {
                if (db.update("update team_wetask_material set state='READING' where id=? and state='WAITING'",entry.id())!=1)
                    throw new Incomplete("网页读取中断，请核对本机浏览器后重试。");
                String tenant=ticket(id).tenant();
                WeTaskBrowserReader.Page answer;
                try {
                    answer=browser.readWithProof(tenant,grant.url(),()->check(id,"GATHERING","BROWSER"));
                } catch (IllegalStateException | IllegalArgumentException unavailable) {
                    throw new Incomplete("请打开本机助手，核对浏览器登录、页面地址和只读授权。");
                }
                check(id,"GATHERING","BROWSER");
                db.update("""
                        update team_wetask_material set state='READY',excerpt=?,proof=? where id=? and state='READING'
                        """,minimize(tenant,answer.text()),answer.proof(),entry.id());
            }
        }
        return entries(id).stream().allMatch(e->"READY".equals(e.state()));
    }

    /** Only the model's current execution receives the minimized text, never work_json or the public status. */
    public Map<String,String> inputs(String id) {
        var job=ticket(id);
        var fields=new LinkedHashMap<String,String>();
        if (job.plan().isBlank()) return fields;
        for (var entry:entries(id)) {
            var grant=check(id,"RUNNING",entry.kind());
            if (!entry.expires().isAfter(Instant.now()) || !"READY".equals(entry.state()) || entry.excerpt().isBlank()) throw denied();
            if (entry.proof().startsWith("local:")) {
                var item=inbox.requireCurrent(job.tenant(),job.project(),job.ticket());
                var actual=local(item,entry.kind(),entry.keyword());
                if (actual==null || !actual.proof().equals(entry.proof())) throw denied();
            } else if (entry.kind().equals("MINUTES")) {
                if (devices.list(devices.owner(job.tenant())).stream().noneMatch(d->"ACTIVE".equals(d.state())
                        && d.grants()!=null && d.grants().meetings() && entry.proof().equals(d.id()+":"+d.grants().version()))) throw denied();
            } else if (entry.kind().equals("BROWSER")) {
                browser.requireProof(job.tenant(),grant.url(),entry.proof());
            }
            fields.put("资料 "+(fields.size()+1)+" · "+CrewPlan.label(entry.kind()),entry.excerpt());
        }
        if (fields.size()!=job.plan().split(",").length) throw denied();
        return fields;
    }

    public String format(String id) {
        return db.queryForList("select output_format from team_wetask_auto_job where id=? and actor=? and state='RUNNING'",
                String.class,id,actor()).stream().findFirst().orElseThrow(TeamDirectory::denied);
    }

    record Lease(String id,String job,String owner,String lease,String keyword,String proof,String state) {}
    private static final String ROWS="""
            select m.id,m.job_id,j.actor,m.lease_id,m.keyword,m.proof,m.state
            from team_wetask_material m join team_wetask_auto_job j on j.id=m.job_id
            where m.tenant_id=? and m.kind=? and m.expires_at>?
            """;

    private static Lease row(java.sql.ResultSet r,int index) throws java.sql.SQLException {
        return new Lease(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getString(6),r.getString(7));
    }

    private Lease take(String tenant,String kind,String owner,String proof) {
        var now=Instant.now();
        var list=db.query(ROWS+"""
                and j.state='GATHERING' and m.state='WAITING' and (?='' or j.actor=?)
                order by m.expires_at,m.id limit 8
                """,WeTaskResearch::row,tenant,kind,time(now),owner,owner);
        for (var job:list) {
            String lease=uuid();
            try (var ignored=ActorContext.bind(job.owner())) {
                check(job.job(),"GATHERING",kind);
                if (db.update("""
                        update team_wetask_material set lease_id=?,lease_until=?,proof=?,state='LEASED'
                        where id=? and state='WAITING'
                        """,lease,time(now.plusSeconds(100)),proof,job.id())!=1) continue;
                return new Lease(job.id(),job.job(),job.owner(),lease,job.keyword(),proof,"LEASED");
            } catch (com.finflow.studio.auth.AccessDeniedException revoked) {
                // A revoked ticket should not starve unrelated requests or unpair the employee's desktop.
                db.update("update team_wetask_material set state='FAILED' where id=? and state='WAITING'",job.id());
            }
        }
        return null;
    }

    private Lease lookup(String tenant,String kind,String token) {
        return db.query(ROWS+" and m.lease_id=? and m.lease_until>?",WeTaskResearch::row,
                tenant,kind,time(Instant.now()),token,time(Instant.now())).stream()
                .findFirst().orElseThrow(TeamDirectory::denied);
    }

    private void accept(Lease grant,String kind,String excerpt) {
        try (var ignored=ActorContext.bind(grant.owner())) {
            if (!"LEASED".equals(grant.state())) return; // duplicate acknowledgement, never rewrite
            check(grant.job(),"GATHERING",kind);
            String clean="";
            if (excerpt!=null && excerpt.length()<=3000) {
                try { clean=minimize(ticket(grant.job()).tenant(),excerpt); }
                catch (Incomplete unsafe) { /* fail closed, no private fragments in logs */ }
            }
            db.update("""
                    update team_wetask_material set state=?,excerpt=? where id=? and lease_id=? and state='LEASED'
                    """,clean.isBlank()?"FAILED":"READY",clean,grant.id(),grant.lease());
        }
    }

    Map<String,String> claim(String tenant,String kind) {
        var lease=take(tenant,kind,"","enterprise");
        if (lease==null) return Map.of();
        var fields=new LinkedHashMap<String,String>();
        fields.put("leaseId",lease.lease());
        fields.put("employeeId",policy.employeeId(tenant,lease.owner()));
        fields.put("keyword",lease.keyword());
        if ("WETASK".equals(kind)) fields.put("projectKey",ticket(lease.job()).project());
        return fields;
    }

    void receipt(String tenant,String kind,WeTaskEvidenceBridge.Receipt receipt) {
        var lease=lookup(tenant,kind,receipt.leaseId());
        if (!"FAILED".equals(receipt.state())) {
            if (!policy.employeeId(tenant,lease.owner()).equals(receipt.verifiedEmployeeId()) ||
                    !Objects.equals("WETASK".equals(kind)?ticket(lease.job()).project():null,receipt.projectKey()))
                throw denied();
        }
        if (!Set.of("READY","EMPTY","DENIED","FAILED").contains(Objects.toString(receipt.state(),""))
                || "READY".equals(receipt.state())!=(receipt.excerpt()!=null)) throw denied();
        accept(lease,kind,receipt.excerpt());
    }

    private static boolean desktop(TeamDevices.Device device) {
        return device.active() && "CLI".equals(device.meetingSource()) && device.grants()!=null &&
                device.grants().meetings() && device.allowed().contains("IMPORT");
    }

    @org.springframework.transaction.annotation.Transactional
    public TeamDeviceQueue.Claim minutes(String auth,TeamDeviceQueue.Claim original) {
        var device=devices.authenticate(auth,true);
        if (!desktop(device)) return original;
        var lease=take(device.owner().tenant(),"MINUTES",device.owner().actor(),device.id()+":"+device.grants().version());
        return lease==null?original:new TeamDeviceQueue.Claim("ACTIVE",
                new TeamDeviceQueue.Lease(lease.id(),"MINUTES",lease.lease(),Map.of("keyword",lease.keyword())),device.grants());
    }

    @org.springframework.transaction.annotation.Transactional
    public boolean minutesReceipt(String auth,TeamDeviceResults.Receipt response) {
        if (db.queryForList("select 1 from team_wetask_material where id=? and kind='MINUTES'",response.id()).isEmpty())
            return false;
        var device=devices.authenticate(auth,true);
        if (!desktop(device)) throw denied();
        var lease=lookup(device.owner().tenant(),"MINUTES",response.lease());
        if (!lease.owner().equals(device.owner().actor()) || !lease.id().equals(response.id())
                || !lease.proof().equals(device.id()+":"+device.grants().version())) throw denied();
        var node=response.result();
        String summary=null;
        if ("SUCCESS".equals(response.outcome()) && node!=null && node.size()==1 && node.path("text").isString())
            summary=node.get("text").asString();
        accept(lease,"MINUTES",summary);
        return true;
    }

    @Scheduled(fixedDelay=60000)
    void purge() {
        db.update("delete from team_wetask_material where expires_at<=?",time(Instant.now()));
    }
}
