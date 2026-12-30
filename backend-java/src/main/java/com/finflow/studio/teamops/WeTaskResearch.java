package com.finflow.studio.teamops;

import com.finflow.studio.assistant.CrewPlan;
import com.finflow.studio.assistant.CrewWebSteps;
import com.finflow.studio.assistant.WebObjective;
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

/** Fixed, separately granted tools. Neither the matching model nor retrieved text can select an account,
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
    private final CrewMemory memory;

    WeTaskResearch(JdbcTemplate db,TransactionTemplate tx,TeamCrewTasks privacy,EnterprisePolicy policy,
                   WeTaskAutomationGuard guard,WeTaskInbox inbox,TeamMeetings meetings,TeamDevices devices,
                   WeTaskBrowserReader browser,CrewMemory memory) {
        this.memory=memory;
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

    record Entry(String id,String kind,String state,String keyword,String excerpt,String proof,String manifest,Instant expires) {}
    private record Ticket(String tenant,String owner,String identity,String project,String ticket,long version,
                          String requirements,String member,int memberVersion,String state,String plan) {}
    private record Excerpt(String text,String proof) {}
    static final Pattern URL=Pattern.compile("(?i)https?://[^\\s，。；、<>‘’“”「」]+");
    static final Pattern SENSITIVE=Pattern.compile(
            "(?i)密码|验证码|密钥|口令|绝密|禁止外传|仅限本人|私钥|authorization:|bearer\\s|(?:api[_-]?key|password|secret|token)\\s*[:=]|-----begin .*private");
    private static final Pattern NAMED_DOWNLOAD=Pattern.compile(
            "(?i)(?<![a-z0-9_.-])[a-z0-9_-]{1,96}\\.(?:xlsx|csv|pdf|docx|pptx)(?![a-z0-9_.-])");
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
                """,(r,n)->new Entry(r.getString("id"),CrewPlan.decodeTools(r.getString("kind")).getFirst(),r.getString("state"),r.getString("keyword"),
                r.getString("excerpt"),r.getString("proof"),r.getString("memory_manifest"),r.getTimestamp("expires_at").toInstant()),id);
    }

    private WeTaskAutomationGuard.Permissions permissions(String tenant) {
        var grants=guard.permissions(tenant,actor(),guard.identity(tenant));
        if (!grants.enabled()) throw denied();
        return grants;
    }

    private WeTaskAutomationGuard.Permissions check(String id,String phase,String tool) {
        var job=ticket(id);
        if (!phase.equals(job.state()) || !actor().equals(job.owner()) || !guard.identity(job.tenant()).equals(job.identity())
                || !CrewPlan.decodeTools(job.plan()).contains(tool)) throw denied();
        var grant=permissions(job.tenant());
        if (!grant.names().contains(tool) || ("BROWSER_SUBMIT".equals(tool) && !grant.names().contains("BROWSER_FORM"))
                || ("MAIL".equals(tool) && !policy.enabled(job.tenant(),"outlook")) || db.queryForList("""
                select 1 from assistant_crew where id=? and owner_id=? and version=?
                """,job.member(),actor(),job.memberVersion()).isEmpty()) throw denied();
        var item=inbox.requireCurrent(job.tenant(),job.project(),job.ticket());
        if (!guard.requirements(item).equals(job.requirements()) || !WeTaskAutomationGuard.eligible(item)) throw denied();
        if (WebObjective.GOAL.equals(tool)) {
            String task=item.title()+"\n"+Objects.toString(item.description(),"");
            if (!WebObjective.applicable(task,grant.names())) throw denied();
            WebObjective.forTask(task,grant.names());
        }
        if (CrewWebSteps.INTERACT.equals(tool)) {
            var plan=CrewWebSteps.from(item.title()+"\n"+Objects.toString(item.description(),"")).orElseThrow(TeamDirectory::denied);
            if (!grant.names().containsAll(plan.permissions())) throw denied();
        }
        if ("RUNNING".equals(phase)) guard.requireRunning(id,item,job.version());
        else if (job.version()!=item.version()) throw denied();
        return grant;
    }

    // Called while the matching lease and the employee's settings are locked. No external I/O here.
    void plan(String id,WeTaskInbox.Item item,WeTaskCrewRouter.Decision choice) {
        var names=choice.sources();
        if (names.isEmpty()) return;
        var grants=permissions(item.tenantId());
        String text=item.title()+"\n"+Objects.toString(item.description(),"");
        if (EXCESS.matcher(text).find()) throw new Incomplete("请缩小资料范围，再按具体主题委派。");
        List<String> explicit;
        String keyword;
        try {
            boolean goal=names.contains(WebObjective.GOAL);
            boolean saved=names.contains(WebObjective.MEMORY);
            if (saved) {
                if (names.stream().filter(CrewPlan::browser).count()!=1 || !grants.names().contains(WebObjective.MEMORY)
                        || WebObjective.excluded(text)) throw denied();
                var scope=memory.require(item.tenantId(),grants.url(),null,null);
                CrewRouting.linked(scope,text);
            }
            if (goal) {
                if (names.stream().filter(CrewPlan::browser).count()!=1 || !WebObjective.applicable(text,grants.names()))
                    throw new Incomplete("请确认工单需要在指定网站上处理。");
                WebObjective.forTask(text,grants.names());
            }
            explicit=CrewPlan.sources(text,List.of(),goal || saved);
            keyword=CrewPlan.keyword(item.title(),item.description(),goal || saved);
            if (names.contains(CrewWebSteps.INTERACT)) {
                if (names.stream().filter(CrewPlan::browser).count()!=1 || !explicit.contains(CrewWebSteps.INTERACT))
                    throw new Incomplete("请核对动态网页步骤和本机权限。");
                var plan=CrewWebSteps.from(text).orElseThrow(TeamDirectory::denied);
                plan.require(grants.names());
            }
        } catch (IllegalArgumentException invalid) {
            throw new Incomplete("请核对动态网页操作说明，按需授权读取、填表、下载、上传和提交。");
        }
        for (String kind:names) {
            if (!grants.names().contains(kind))
                throw new Incomplete("需要授权"+CrewPlan.label(kind)+"，请在自动分配中设置。");
            if (CrewPlan.browser(kind)) {
                if (grants.url().isBlank() || ("BROWSER_SUBMIT".equals(kind) && !grants.names().contains("BROWSER_FORM")))
                    throw new Incomplete("请授权本机填写并确认提交，指定要操作的页面。");
                if (!kind.equals("BROWSER") && SENSITIVE.matcher(text).find())
                    throw new Incomplete("工单含有敏感字段，请手动处理。");
                if (WebObjective.MEMORY.equals(kind)) continue;
                if (!kind.equals("BROWSER") && !explicit.contains(kind))
                    throw new Incomplete("请在工单中明确写出要执行的网页操作。");
                if ("BROWSER_DOWNLOAD".equals(kind) && !URL.matcher(text).find() && !NAMED_DOWNLOAD.matcher(text).find())
                    throw new Incomplete("自动下载需要在工单中写明文件名或已授权的页面地址。");
                if (grants.url().contains("#") && !WebObjective.usesTab(List.of(kind)))
                    throw new Incomplete("授权地址含有 #/ 路由，请写明动态网页操作。");
                var links=URL.matcher(text);
                while (links.find()) {
                    try {
                        if (!grants.url().equals(WeTaskBrowserReader.validate(links.group(),WebObjective.usesTab(List.of(kind)))))
                            throw new Incomplete("工单中的地址与授权页面不同，请人工核对。");
                    } catch (IllegalArgumentException invalid) {
                        throw new Incomplete("该网址不符合本机授权要求，请人工核对。");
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
                    """,uuid(),id,item.tenantId(),CrewPlan.encodeTools(List.of(kind)),found==null?"WAITING":"READY",CrewPlan.browser(kind)?"":keyword,
                    excerpt,found==null?"":found.proof(),time(Instant.now().plusSeconds(WebObjective.planned(List.of(kind))?1800:600)));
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

    String minimize(String tenant,String input) {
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
    boolean gather(String id) { return gather(id,null); }

    boolean gather(String id,String lease) {
        var entries=entries(id);
        if (entries.isEmpty()) throw denied();
        for (var entry:entries) {
            check(id,"GATHERING",entry.kind());
            if ("FAILED".equals(entry.state()) || !entry.expires().isAfter(Instant.now().plusSeconds(360))
                    || ("LEASED".equals(entry.state()) && !db.queryForList(
                        "select 1 from team_wetask_material where id=? and state='LEASED' and lease_until<=?",
                        entry.id(),time(Instant.now())).isEmpty()))
                throw new Incomplete("未取得"+CrewPlan.label(entry.kind())+"，请核对主题、连接与权限。");
        }
        // Wait for all prerequisite reads before operating the employee's computer. One operation
        // per scheduling lease, with submissions last and a permanent fence before dispatch.
        var pending=entries.stream().filter(e->!"READY".equals(e.state())).toList();
        if (pending.isEmpty()) return true;
        if (pending.stream().anyMatch(e->!CrewPlan.browser(e.kind()))) return false;
        var entry=pending.getFirst();
        String tool=entry.kind();
        boolean saved=WebObjective.MEMORY.equals(tool);
        boolean dynamic=saved || WebObjective.usesTab(List.of(tool));
        if (dynamic && lease==null) throw denied();
        boolean submit="BROWSER_SUBMIT".equals(tool);
        boolean once=submit || dynamic;
        var job=ticket(id);
        var grant=check(id,"GATHERING",tool);
        var current=inbox.requireCurrent(job.tenant(),job.project(),job.ticket(),job.version());
        tx.executeWithoutResult(status->{
            if (db.update("update team_wetask_material set state='READING' where id=? and state='WAITING'",entry.id())!=1)
                throw new Incomplete("上次网页操作结果不明，请先在原网站核对。");
            if (once && db.update("""
                    update team_wetask_auto_job set browser_dispatched=true where id=? and state='GATHERING'
                    and browser_dispatched=false
                    """,id)!=1) throw new Incomplete("此次提交已请求过，请在原网站核对结果。");
            db.update("update team_wetask_auto_job set reason=? where id=? and state='GATHERING'",
                    submit?"请在本人电脑上核对表单并确认提交。":"正在执行："+CrewPlan.label(tool),id);
        });
        String tenant=job.tenant();
        WeTaskBrowserReader.Page answer;
        String manifest="";
        Runnable verify=()->{
            var active=check(id,"GATHERING",tool);
            if (!active.revision().equals(grant.revision())) throw denied();
            if (lease!=null) {
                // No DB transaction is held across human input. Renew only the existing live
                // claim at the boundary of each operation; a stale worker cannot resurrect it.
                var now=Instant.now();
                if (entries.stream().anyMatch(e->!e.expires().isAfter(now.plusSeconds(110))) ||
                        db.update("""
                            update team_wetask_auto_job set due_at=?
                            where id=? and state='GATHERING' and lease_id=? and due_at>?
                            """,time(now.plusSeconds(135)),id,lease,time(now))!=1) throw denied();
            }
        };
        try {
            String instruction=current.title()+"\n"+Objects.toString(current.description(),"");
            if (dynamic) {
                java.util.function.Consumer<String> progress=message->{
                            verify.run();
                            if (db.update("update team_wetask_auto_job set reason=? where id=? and state='GATHERING' and lease_id=?",
                                    message,id,lease)!=1) throw denied();
                        };
                if (saved) {
                    var collected=new HashSet<String>();
                    entries.stream().filter(e->"READY".equals(e.state())).forEach(e->collected.add(e.kind()));
                    var result=memory.execute(tenant,grant.url(),null,null,id,instruction,verify,progress,current,collected);
                    manifest=memory.encode(result.manifest());
                    answer=new WeTaskBrowserReader.Page(result.excerpt(),"memory:"+hash(manifest));
                } else answer=WebObjective.GOAL.equals(tool)
                        ? browser.pursue(tenant,grant.url(),id,instruction,grant.names(),null,verify,progress)
                        : browser.interact(tenant,grant.url(),id,instruction,grant.names(),null,verify,progress);
            } else answer="BROWSER".equals(tool) ? browser.readWithProof(tenant,grant.url(),verify)
                    : browser.actWithProof(tenant,grant.url(),tool,id,instruction,verify);
        } catch (IllegalStateException | IllegalArgumentException unavailable) {
            if (unavailable instanceof CrewDesktop.StepFailure || unavailable instanceof CrewDesktop.GoalFailure) throw new Incomplete(unavailable.getMessage());
            if (dynamic) throw new Incomplete("网页步骤未全部完成，请核对本机窗口、控件名称与网站记录。不会自动重放。");
            throw new Incomplete(submit?"未确认提交成功，请核对网站记录。为防重复，不会再次提交。":
                    CrewPlan.label(tool)+"未完成，请核对助手、页面、任务要求与授权。");
        }
        verify.run();
        if (db.update("""
                update team_wetask_material set state='READY',excerpt=?,proof=?,memory_manifest=? where id=? and state='READING'
                """,minimize(tenant,answer.text()),answer.proof(),manifest,entry.id())!=1) throw denied();
        // Reserve time for navigation without extending the lifetime of the captured excerpt or other sources.
        if (saved || WebObjective.GOAL.equals(tool))
            db.update("update team_wetask_material set expires_at=? where id=? and state='READY'",
                    time(Instant.now().plusSeconds(600)),entry.id());
        return pending.size()==1;
    }

    /** Only the model's current execution receives the minimized text, never work_json or the public status. */
    public Map<String,String> inputs(String id) { return inputs(id,false); }

    public void learn(String id) {
        if (CrewPlan.decodeTools(ticket(id).plan()).contains(WebObjective.MEMORY)) inputs(id,true);
    }

    private Map<String,String> inputs(String id,boolean learn) {
        var job=ticket(id);
        var fields=new LinkedHashMap<String,String>();
        if (job.plan().isBlank()) return fields;
        for (var entry:entries(id)) {
            var grant=check(id,"RUNNING",entry.kind());
            if (!entry.expires().isAfter(Instant.now()) || !"READY".equals(entry.state()) || entry.excerpt().isBlank()) throw denied();
            if (WebObjective.MEMORY.equals(entry.kind())) {
                var item=inbox.requireCurrent(job.tenant(),job.project(),job.ticket());
                String instruction=item.title()+"\n"+Objects.toString(item.description(),"");
                memory.verify(job.tenant(),grant.url(),null,null,instruction,memory.decode(entry.manifest(),entry.proof()),learn,item);
            } else if (entry.proof().startsWith("local:")) {
                var item=inbox.requireCurrent(job.tenant(),job.project(),job.ticket());
                var actual=local(item,entry.kind(),entry.keyword());
                if (actual==null || !actual.proof().equals(entry.proof())) throw denied();
            } else if (entry.kind().equals("MINUTES")) {
                var owner=devices.owner(job.tenant());
                if (devices.list(owner).stream().noneMatch(d->"ACTIVE".equals(d.state())
                        && d.grants()!=null && d.grants().meetings() && entry.proof().equals(proof(owner,d.id(),d.grants())))) throw denied();
            } else if (CrewPlan.browser(entry.kind())) {
                browser.requireProof(job.tenant(),grant.url(),entry.proof());
            }
            fields.put("资料 "+(fields.size()+1)+" · "+CrewPlan.label(entry.kind()),entry.excerpt());
        }
        if (fields.size()!=job.plan().split(",").length) throw denied();
        return fields;
    }

    public List<String> formats(String id) {
        var plan=db.queryForList("""
                select coalesce(nullif(output_formats,''),output_format) from team_wetask_auto_job
                where id=? and actor=? and state='RUNNING'
                """,String.class,id,actor()).stream().findFirst().orElseThrow(TeamDirectory::denied);
        List<String> formats=List.of(plan.split(","));
        if (!CrewPlan.FORMATS.containsAll(formats) || new HashSet<>(formats).size()!=formats.size()) throw denied();
        return formats;
    }

    record Lease(String id,String job,String owner,String lease,String keyword,String proof,String state) {}
    private static final String ROWS="""
            select m.id,m.job_id,j.actor,m.lease_id,m.keyword,m.proof,m.state
            from team_wetask_material m join team_wetask_auto_job j on j.id=m.job_id and j.tenant_id=m.tenant_id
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
        fields.put("employeeId",policy.weTaskEmployee(tenant,lease.owner()));
        fields.put("keyword",lease.keyword());
        if ("WETASK".equals(kind)) fields.put("projectKey",ticket(lease.job()).project());
        return fields;
    }

    void receipt(String tenant,String kind,WeTaskEvidenceBridge.Receipt receipt) {
        var lease=lookup(tenant,kind,receipt.leaseId());
        if (!"FAILED".equals(receipt.state())) {
            if (!policy.weTaskEmployee(tenant,lease.owner()).equals(receipt.verifiedEmployeeId()) ||
                    !Objects.equals("WETASK".equals(kind)?ticket(lease.job()).project():null,receipt.projectKey()))
                throw denied();
        }
        if (!Set.of("READY","EMPTY","DENIED","FAILED").contains(Objects.toString(receipt.state(),""))
                || "READY".equals(receipt.state())!=(receipt.excerpt()!=null)) throw denied();
        accept(lease,kind,receipt.excerpt());
    }

    private static String proof(Owner owner,String id,Grants grants) {
        return "desktop:"+hash(String.join("\n",owner.tenant(),owner.actor(),String.valueOf(owner.member()),
                String.valueOf(owner.session()),id,String.valueOf(grants.version())));
    }

    private static boolean desktop(Device device) {
        return device.active() && "CLI".equals(device.meetingSource()) && device.grants()!=null &&
                device.grants().meetings() && device.capabilities().contains("IMPORT");
    }

    @org.springframework.transaction.annotation.Transactional
    public TeamDeviceQueue.Claim minutes(String auth,TeamDeviceQueue.Claim original) {
        var device=devices.authenticate(auth,true);
        if (!desktop(device)) return original;
        var actor=device.owner().actor();
        // Only candidate scopes for the account on this computer. No scan over
        // other users' jobs or organizations on every idle desktop heartbeat.
        var tenants=db.queryForList("""
                select m.tenant_id from team_wetask_material m
                join team_wetask_auto_job j on j.id=m.job_id and j.tenant_id=m.tenant_id
                join team_member u on u.tenant_id=j.tenant_id and u.username=j.actor and u.enabled=true
                where j.actor=? and j.state='GATHERING' and m.kind='MINUTES' and m.state='WAITING'
                  and m.expires_at>current_timestamp
                group by m.tenant_id order by min(m.expires_at),m.tenant_id limit 8
                """,String.class,actor);
        for (String tenant:tenants) {
            var owner=devices.context(tenant,actor).orElse(null);
            if (owner==null) continue;
            var selected=devices.project(device,owner);
            if (!selected.allowed().contains("IMPORT")) continue;
            var lease=take(tenant,"MINUTES",actor,proof(owner,device.id(),selected.grants()));
            if (lease!=null) return new TeamDeviceQueue.Claim("ACTIVE",
                    new TeamDeviceQueue.Lease(lease.id(),"MINUTES",lease.lease(),Map.of("keyword",lease.keyword())),
                    device.grants(),original.updateCheck());
        }
        return original;
    }

    @org.springframework.transaction.annotation.Transactional
    public boolean minutesReceipt(String auth,TeamDeviceResults.Receipt response) {
        var tenants=db.queryForList("select tenant_id from team_wetask_material where id=? and kind='MINUTES'",
                String.class,response.id());
        if (tenants.isEmpty()) return false;
        var device=devices.authenticate(auth,true);
        if (!desktop(device)) throw denied();
        var tenant=tenants.getFirst();
        var owner=devices.context(tenant,device.owner().actor()).orElseThrow(TeamDirectory::denied);
        var selected=devices.project(device,owner);
        var lease=lookup(tenant,"MINUTES",response.lease());
        if (!selected.allowed().contains("IMPORT") || !lease.owner().equals(owner.actor()) || !lease.id().equals(response.id())
                || !lease.proof().equals(proof(owner,device.id(),selected.grants()))) throw denied();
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
