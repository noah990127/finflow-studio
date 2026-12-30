package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;

import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.TeamDevices.*;

/** Session-owner tools. Web consent chooses the connections. The model can choose only
 * operations and result ordinals, never the principal, device, external IDs or recipient. */
@RestController
@RequestMapping("/api/teamops/{tenant}/assistant/connections")
public class AgentConnections {
    static final String POLICY="assistant.connections";
    static final String READ="workspace.search", PROPOSE="workspace.prepare";
    static final Set<String> TOOLS=Set.of(READ,PROPOSE);
    record Option(String id,String label,List<String> sources) {}
    record Scope(List<String> selected,List<String> sources,String identity,String revision) {
        static final Scope NONE=new Scope(List.of(),List.of(),"",null);
        String device() { return selected.stream().filter(x->x.startsWith("device/")).findFirst().orElseThrow(TeamDirectory::denied).split("/")[1]; }
    }
    record Ref(String source,String project,String key,long version,String label,List<String> actions) {}
    record Plan(Ref ref,String action,String subject,String text,Integer progress,boolean resume) {}
    record State(Scope scope,List<Ref> refs,List<Plan> plans,String pending) {
        static final State EMPTY=new State(Scope.NONE,List.of(),List.of(),"");
        State reserve(String id) {
            if (!pending.isEmpty()) throw denied();
            return new State(scope,refs,plans,id);
        }
    }
    record Outcome(State state,String summary,String readState,String minutesProof) {
        Outcome(State state,String summary) { this(state,summary,"",""); }
    }
    private record Reading(String summary,String state,String minutesProof) {
        Reading(String summary,String state) { this(summary,state,""); }
        Reading(String summary) { this(summary,"UNAVAILABLE"); }
    }
    record Card(String id,String label,String action,String subject,String text,Integer progress,List<String> targets,boolean resume) {}
    record Saved(Scope scope,Plan plan,String receipt) {}
    record Approval(@JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed,String target,
                    String subject,String text,@JsonDeserialize(using=EnterpriseAgenda.HostLine.class) Integer progress) {}
    record Status(String state) {}
    private final AgentPermissions permissions;
    private final WeTaskInbox inbox;
    private final WeTaskProjects projects;
    private final WeTaskPersonalActions personal;
    private final TeamMeetings meetings;
    private final TeamDeviceQueue queue;
    private final TeamDevices devices;
    private final TeamGovernance governance;
    private final TeamDirectory directory;
    private final EnterprisePolicy policy;
    private final AgentDesktopNotes desktopNotes;
    private final AgentExchange exchange;
    private final AgentDeliveries deliveries;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    AgentConnections(WeTaskInbox inbox,WeTaskProjects projects,WeTaskPersonalActions personal,TeamMeetings meetings,
                     TeamDeviceQueue queue,TeamDevices devices,TeamGovernance governance,TeamDirectory directory,
                     EnterprisePolicy policy,AgentExchange exchange,JdbcTemplate db,ObjectMapper json,AgentDesktopNotes desktopNotes,AgentPermissions permissions,AgentDeliveries deliveries) {
        this.deliveries=deliveries;
        this.permissions=permissions;
        this.desktopNotes=desktopNotes;
        this.inbox=inbox; this.projects=projects; this.personal=personal; this.meetings=meetings;
        this.queue=queue; this.devices=devices; this.governance=governance; this.directory=directory;
        this.policy=policy; this.exchange=exchange; this.db=db; this.json=json;
    }

    @GetMapping
    public List<Option> options(@PathVariable String tenant) {
        String actor=directory.scope(tenant).actor();
        var paused=governance.paused(tenant);
        if (paused.contains(POLICY) || paused.contains(TeamGovernance.CHAT)) return List.of();
        List<Option> out=new ArrayList<>();
        if (!paused.contains("meeting.list_mine"))
            out.add(new Option("notes","已发布会议纪要",List.of("MINUTES")));
        if (mapped(tenant,actor,"wetask")) {
            var sources=new ArrayList<>(List.of("ISSUES"));
            if (policy.workspace(tenant)) sources.add("TODOS");
            if (!paused.contains("project.list_mine")) sources.add("PROJECTS");
            out.add(new Option("wetask","WeTask 项目与工单",sources));
        }
        if (mapped(tenant,actor,"outlook"))
            out.add(new Option("outlook","Outlook 邮件摘要",List.of("MAIL")));
        try {
            for (var d:devices.list(devices.owner(tenant))) {
                if (!d.online() || !"ACTIVE".equals(d.state()) || !"CLI".equals(d.meetingSource()) || d.grants()==null) continue;
                var sources=new ArrayList<String>();
                if (d.capabilities().contains("LIST") && !paused.contains("meeting.list_mine")) sources.add("WELINK");
                if (d.capabilities().contains("IMPORT") && !paused.contains("meeting.list_mine")) sources.add("DESKTOP_NOTES");
                if (d.capabilities().contains("SEND") && !d.targets().isEmpty()) sources.add("MESSAGE");
                if (!sources.isEmpty()) out.add(new Option("device/"+d.id()+"/"+d.grants().version(),"WeLink · "+d.name(),sources));
            }
        } catch (AccessDeniedException disabled) { /* No eligible desktop. */ }
        return out;
    }

    private boolean mapped(String tenant,String actor,String provider) {
        try { exchange.identity(tenant,actor,provider); return true; }
        catch (AccessDeniedException missing) { return false; }
    }

    private AgentPermissions.Current current(String tenant) {
        return permissions.current(tenant,identity(tenant,ActorContext.current(),List.of()));
    }

    private List<AgentPermissions.Grant> grants(String tenant,AgentPermissions.Current current,List<Option> options) {
        return options.stream().map(o->new AgentPermissions.Grant(o.id(),o.sources(),
                connectorIdentity(tenant,ActorContext.current(),current.principal(),List.of(o.id())))).toList();
    }

    @GetMapping("/permissions")
    public AgentPermissions.View permissions(@PathVariable String tenant) {
        var current=current(tenant);
        var options=options(tenant);
        return permissions.view(current,options,grants(tenant,current,options));
    }

    @PostMapping(value="/permissions",consumes="application/json")
    @Transactional
    public AgentPermissions.View change(@PathVariable String tenant,@RequestBody AgentPermissions.Change change) {
        permissions.lock(tenant);
        var current=current(tenant);
        if (!"REVOKE".equals(change.mode())) governance.requireEnabled(tenant,TeamGovernance.CHAT);
        var options=options(tenant);
        var live=grants(tenant,current,options);
        return permissions.view(permissions.change(tenant,change,current,live),options,live);
    }

    @PostMapping(value="/permissions/release",consumes="application/json")
    @Transactional
    public Status release(@PathVariable String tenant,@RequestBody Map<String,String> body) {
        permissions.lock(tenant);
        permissions.release(tenant,body.get("revision"));
        return new Status("RELEASED");
    }

    void requireChatConsent(String tenant,String revision) {
        if (revision==null || !permissions.resolve(tenant,current(tenant),revision).remembered()) throw denied();
    }

    Scope scope(String tenant,List<String> selected) {
        return scope(tenant,selected,null);
    }

    Scope scope(String tenant,List<String> selected,String revision) {
        var current=permissions.resolve(tenant,current(tenant),revision);
        if (selected==null || selected.isEmpty())
            return new Scope(List.of(),List.of(),current.principal(),current.revision());
        if (selected.size()>4 || selected.stream().anyMatch(Objects::isNull) ||
                selected.stream().filter(s->s.startsWith("device/")).count()>1) throw denied();
        var options=options(tenant).stream().filter(o->selected.contains(o.id())).toList();
        if (options.size()!=selected.size() || !grants(tenant,current,options).stream().allMatch(current::permits)) throw denied();
        return new Scope(selected,options.stream().flatMap(o->o.sources().stream()).sorted().toList(),
                connectorIdentity(tenant,ActorContext.current(),current.principal(),selected),current.revision());
    }

    private String identity(String tenant,String actor,List<String> selected) {
        String identity=db.query("""
                select m.version,u.session_version from team_member m join user_account u on m.username=u.username
                 where m.tenant_id=? and m.username=? and m.enabled=true and u.enabled=true
                """,(r,n)->hash(tenant+"\n"+actor+"\n"+r.getLong(1)+"\n"+r.getLong(2)),tenant,actor)
                .stream().findFirst().orElseThrow(TeamDirectory::denied);
        return connectorIdentity(tenant,actor,identity,selected);
    }

    private String connectorIdentity(String tenant,String actor,String identity,List<String> selected) {
        if (selected.contains("wetask")) {
            String employee=policy.weTaskEmployee(tenant,actor);
            if (selected.contains("outlook") && !employee.equals(policy.employeeId(tenant,actor))) throw TeamDirectory.denied();
            identity=hash(identity+"\n"+employee);
        } else if (selected.contains("outlook")) identity=hash(identity+"\n"+policy.employeeId(tenant,actor));
        return identity;
    }

    void verifyRevision(String tenant,Scope grant) {
        permissions.resolve(tenant,current(tenant),grant.revision());
    }

    private <T> T dispatch(String tenant,Scope grant,Supplier<T> submit) {
        return permissions.dispatch(tenant,()->{
            verifyRevision(tenant,grant);
            return submit.get();
        });
    }

    void verify(String tenant,Scope grant) {
        if (grant.selected().isEmpty()) verifyRevision(tenant,grant);
        else if (!grant.equals(scope(tenant,grant.selected(),grant.revision()))) throw denied();
    }

    private static Map<String,Object> tool(String name,String hint,Map<String,Object> properties,String required) {
        boolean read=name.equals(READ);
        return Map.of("id",name,"title",read?"查询我的连接":"拟定跨系统操作","description",hint,
                "mode",read?"READ":"PROPOSE","risk",read?"READ_ONLY":"CONFIRM_REQUIRED",
                "inputSchema",Map.of("type","object","additionalProperties",false,"required",List.of(required),"properties",properties));
    }

    static List<String> actions(Scope grant) {
        var names=new TreeSet<String>();
        for (var source:grant.sources()) switch(source) {
            case "TODOS","ISSUES" -> names.addAll(WeTaskInbox.ACTIONS);
            case "PROJECTS" -> names.add("CREATE");
            case "MESSAGE" -> names.add("SEND_WELINK");
            case "MAIL" -> names.add("SEND_MAIL");
        }
        return List.copyOf(names);
    }

    private static List<String> readable(Scope grant) {
        var sources=new ArrayList<>(grant.sources().stream().filter(s->!"MESSAGE".equals(s)).toList());
        if (!actions(grant).isEmpty()) sources.add("RECEIPTS");
        return sources;
    }

    static List<Map<String,Object>> catalog(Scope grant) {
        var out=new ArrayList<Map<String,Object>>();
        var sources=readable(grant);
        if (!sources.isEmpty()) out.add(tool(READ,
                "按目标组合本人授权来源。RECEIPTS 核对本人近24小时工作台对话操作状态，input 留空或填 MAIL、WETASK、WELINK。TODOS 本人未关联待办，PROJECTS 本人项目，ISSUES 搜索有权限的工单，MINUTES 已发布纪要，MAIL 本人邮件，WELINK 本机会议，DESKTOP_NOTES 检索本人电脑 WeLink 已发布会议纪要，需提供 2 至 64 字的主题。input 为主题关键词，MAIL/ISSUES 必填，WELINK 必填 YYYY-MM-DD。只用简短主题，不得传递其他来源的私密正文。",
                Map.of("source",Map.of("type","string","enum",sources),"input",Map.of("type","string","maxLength",100)),"source"));
        var actions=actions(grant);
        if (!actions.isEmpty()) out.add(tool(PROPOSE,
                "仅准备待本人确认的操作。input 为本轮连接记录序号字符串。CREATE 需项目序号及 subject 标题，更新需工单序号。SEND_MAIL 需 subject 和 text，SEND_WELINK 需 text，收件人由本人核对，不传序号。progress 仅用于更新进度。如果目标还有步骤必须等本次回执才能继续，设 after=CONTINUE，不要预先拟定依赖步骤。",
                Map.of("action",Map.of("type","string","enum",actions),"input",Map.of("type","string","pattern","^[1-9][0-9]?$"),
                        "text",Map.of("type","string","maxLength",2000),"subject",Map.of("type","string","maxLength",160),
                        "progress",Map.of("type","integer","minimum",0,"maximum",100),"after",Map.of("type","string","enum",List.of("CONTINUE"))),"action"));
        return out;
    }

    static String field(Map<?,?> args,String name,int limit) {
        if (!args.containsKey(name)) return "";
        if (!(args.get(name) instanceof String value) || value.length()>limit || value.indexOf(0)>=0 ||
                WeTaskResearch.SENSITIVE.matcher(value).find()) throw denied();
        return value.strip();
    }

    Outcome invoke(String tenant,State state,String tool,Map<?,?> args) {
        verify(tenant,state.scope());
        var refs=new ArrayList<>(state.refs());
        var plans=new ArrayList<>(state.plans());
        String summary,readState="",proof="";
        try (var run=governance.start(tenant,POLICY,"tool="+tool)) {
            if (READ.equals(tool)) {
                if (!Set.of("source","input").containsAll(args.keySet())) throw denied();
                String source=field(args,"source",16),query=field(args,"input",100);
                if (!readable(state.scope()).contains(source) || query.matches("(?s).*[@:/\\\\\\p{Cntrl}].*")) throw denied();
                var reading=read(tenant,state.scope(),source,query,refs);
                summary=reading.summary();
                readState=reading.state();
                proof=reading.minutesProof();
            } else if (PROPOSE.equals(tool)) {
                var plan=proposal(state.scope(),refs,args);
                if (plans.size()>=8 || plans.stream().anyMatch(p->sameTarget(p,plan))) throw denied();
                plans.add(plan);
                summary="已准备 "+plan.action()+" 供本人核对。尚未执行，目标 "+plan.ref().label();
            } else throw denied();
            verify(tenant,state.scope());
            run.success();
        }
        return new Outcome(new State(state.scope(),refs,plans,""),summary,readState,proof);
    }

    private static boolean sameTarget(Plan a,Plan b) {
        if ("CREATE".equals(a.action()) && "CREATE".equals(b.action()))
            return a.ref().project().equals(b.ref().project()) && a.subject().equals(b.subject());
        if (a.action().startsWith("SEND_") || b.action().startsWith("SEND_")) return a.action().equals(b.action());
        return a.ref().project().equals(b.ref().project()) && a.ref().key().equals(b.ref().key());
    }

    private static Plan proposal(Scope scope,List<Ref> refs,Map<?,?> args) {
        if (!Set.of("action","input","text","subject","progress","after").containsAll(args.keySet())) throw denied();
        String action=field(args,"action",16),index=field(args,"input",2);
        if (!actions(scope).contains(action)) throw denied();
        Integer progress=null;
        if (args.containsKey("progress")) {
            if (!action.equals("PROGRESS") || !(args.get("progress") instanceof Integer p) || p<0 || p>100) throw denied();
            progress=p;
        }
        Ref target;
        if (action.startsWith("SEND_")) {
            if (!index.isEmpty()) throw denied();
            target=new Ref(action,"","",0,action.equals("SEND_MAIL")?"Outlook 邮件":"WeLink 消息",List.of());
        } else {
            if (!index.matches("[1-9][0-9]?") || Integer.parseInt(index)>refs.size()) throw denied();
            target=refs.get(Integer.parseInt(index)-1);
            if (!target.actions().contains(action)) throw denied();
        }
        String subject=field(args,"subject",160),text=field(args,"text",2000);
        if (!subject.isEmpty() && !Set.of("CREATE","SEND_MAIL").contains(action)) throw denied();
        if (args.containsKey("after") && !"CONTINUE".equals(args.get("after"))) throw denied();
        return new Plan(target,action,subject,text,progress,args.containsKey("after"));
    }

    private static <T> T waitFor(Supplier<T> fetch,java.util.function.Predicate<T> pending) {
        long end=System.nanoTime()+Duration.ofSeconds(19).toNanos();
        int delay=150;
        var item=fetch.get();
        while (pending.test(item) && System.nanoTime()<end) {
            try { Thread.sleep(delay); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            delay=Math.min(900,delay*2);
            item=fetch.get();
        }
        return item;
    }

    private String excerpt(String tenant,String value) {
        if (WeTaskResearch.SENSITIVE.matcher(value).find()) return "敏感内容未提供";
        var segment=new TeamMeetingTranscript.Segment("","","",org.jsoup.Jsoup.parseBodyFragment(value).text());
        String clean=TeamIntake.minimize(List.of(segment),governance.maskingNames(tenant)).get("1");
        return clean.length()>650?clean.substring(0,650)+"…":clean;
    }

    private static int add(List<Ref> refs,Ref ref) {
        if (!refs.contains(ref)) refs.add(ref);
        if (refs.size()>99) throw denied();
        return refs.indexOf(ref)+1;
    }
    private static String minutesProof(List<TeamMeetings.CrewNotes> minutes) {
        return hash(minutes.stream().map(note->hash(note.id())+"/"+note.version()).toList().toString());
    }

    void verifyMinutes(String tenant,String query,String proof) {
        if (!minutesProof(meetings.confirmedForCrew(tenant,query,true)).equals(proof)) throw denied();
    }

    private Reading read(String tenant,Scope grant,String source,String query,List<Ref> refs) {
        var lines=new ArrayList<String>();
        String proof="";
        String scope=source+" · 仅限当前登录人的授权范围";
        String unavailable=source+" 暂无可核验回执，不能据此判断没有记录。请检查连接、授权及适配器状态。";
        switch (source) {
            case "RECEIPTS" -> { return new Reading(deliveries.summary(tenant,grant,query),"READY"); }
            case "MINUTES" -> {
                scope+=" · 最多三场";
                var minutes=meetings.confirmedForCrew(tenant,query,true);
                proof=minutesProof(minutes);
                for (var m:minutes) lines.add("纪要版本 "+m.version()+" · "+excerpt(tenant,m.text()));
            }
            case "TODOS" -> {
                var page=waitFor(()->dispatch(tenant,grant,()->inbox.inbox(Map.of("tenantId",tenant,"size",8))),
                        r->!r.sources().isEmpty() && "CHECKING".equals(r.sources().getFirst().state()));
                if (page.sources().size()!=1 || !"READY".equals(page.sources().getFirst().state())) return new Reading(unavailable);
                scope+=" · 未关联待办共 "+page.total()+" 项，当前最多列八项";
                var items=query.isBlank()?page.items():inbox.currentForCrew(tenant,query);
                for (var t:items) {
                    var allowed=t.version()>0?t.actions():List.<String>of();
                    int n=add(refs,new Ref(source,t.projectKey(),t.externalId(),t.version(),t.projectName()+" · "+t.title(),allowed));
                    lines.add("连接记录"+n+" "+excerpt(tenant,t.projectName()+" · "+t.title()+" "+t.status()
                            +" 进度 "+Objects.toString(t.progress(),"未知")+" 截止 "+Objects.toString(t.dueAt(),"未设置")
                            +" "+Objects.toString(t.description(),""))+" 可提议 "+allowed);
                }
            }
            case "PROJECTS" -> {
                var start=dispatch(tenant,grant,()->projects.begin(tenant,Map.of()));
                if (start.id().isEmpty()) return new Reading(unavailable);
                var result=waitFor(()->projects.read(tenant,start.id()),r->"CHECKING".equals(r.state()));
                if (!Set.of("READY","PARTIAL").contains(result.state())) return new Reading(unavailable);
                scope+=" · 最多八个 "+result.state();
                for (var p:result.items().stream().filter(p->p.name().toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT))
                        || p.key().equalsIgnoreCase(query)).limit(8).toList()) {
                    int n=add(refs,new Ref(source,p.key(),"",0,p.name(),List.of("CREATE")));
                    lines.add("连接记录"+n+" "+excerpt(tenant,p.name())+" 可提议 CREATE");
                }
            }
            case "DESKTOP_NOTES" -> {
                String id=dispatch(tenant,grant,()->desktopNotes.request(tenant,grant.device(),query));
                var result=waitFor(()->desktopNotes.answer(tenant,grant.device(),id),r->Set.of("QUEUED","LEASED").contains(r.state()));
                if (!"READY".equals(result.state())) return new Reading(unavailable);
                lines.add(excerpt(tenant,result.excerpt()));
            }
            case "WELINK" -> {
                try { LocalDate.parse(query); } catch (DateTimeException e) { return new Reading("请提供 YYYY-MM-DD 日期。"); }
                String job=dispatch(tenant,grant,()->queue.submit(tenant,grant.device(),new TeamDeviceQueue.Command(uuid(),true,"LIST",query,
                        null,null,null,null,false,false,null,null,null)));
                var result=waitFor(()->queue.listing(tenant,grant.device(),job),r->Set.of("QUEUED","RUNNING").contains(r.state()));
                if (!"SUCCEEDED".equals(result.state())) return new Reading(unavailable);
                scope+=" · "+query+" 共 "+result.items().size()+" 场，最多十六场";
                for (var m:result.items().stream().limit(16).toList())
                    lines.add(m.start()+" "+excerpt(tenant,m.title()));
            }
            case "MAIL","ISSUES" -> {
                if (query.isBlank() || query.matches("(?i)全部|所有|全部邮件|所有邮件|all|[?*%]+")) return new Reading("请提供具体主题关键词。");
                String provider=source.equals("MAIL")?"outlook":"wetask";
                String actor=ActorContext.current();
                var id=dispatch(tenant,grant,()->exchange.enqueue(tenant,actor,provider,"SEARCH",
                        new AgentExchange.Payload(query,null,null,0,null,null,null,null)));
                var result=waitFor(()->exchange.result(tenant,actor,provider,id),r->Set.of("QUEUED","LEASED").contains(r.state()));
                if (!"READY".equals(result.state())) return new Reading(unavailable);
                scope+=" · 最多八条匹配摘要";
                for (var m:result.matches()) {
                    String prefix="";
                    if ("ISSUES".equals(source)) {
                        int n=add(refs,new Ref(source,m.project(),m.key(),m.version(),m.title(),m.actions()));
                        prefix="连接记录"+n+" 可提议 "+m.actions()+" ";
                    }
                    lines.add(prefix+excerpt(tenant,m.title()+" · "+m.excerpt()));
                }
            }
            default -> throw denied();
        }
        return new Reading(scope+"\n"+(lines.isEmpty()?"当前查询未匹配":String.join("\n",lines)),lines.isEmpty()?"EMPTY":"READY",proof);
    }

    List<Card> publish(String tenant,State state) {
        if (!state.pending().isEmpty()) throw denied();
        verify(tenant,state.scope());
        if (state.plans().isEmpty()) return null;
        var cards=new ArrayList<Card>();
        for (var p:state.plans()) {
            String id="review-"+uuid();
            var targets="SEND_WELINK".equals(p.action())?devices.owned(devices.owner(tenant),state.scope().device()).targets():List.<String>of();
            var ref=p.ref();
            var label=ref.label()+(ref.key().isEmpty()?"":" · "+ref.project()+" / "+ref.key());
            cards.add(new Card(id,label,p.action(),p.subject(),p.text(),p.progress(),targets,p.resume()));
            db.update("""
                    insert into team_agent_context(run_id,token_hash,tenant_id,username,access_hash,state_json,expires_at)
                    values(?,'review',?,?,?,?,?)
                    """,id,tenant,ActorContext.current(),state.scope().identity(),json.writeValueAsString(new Saved(state.scope(),p,"")),
                    Timestamp.from(Instant.now().plusSeconds(600)));
        }
        return cards;
    }

    private Saved saved(String tenant,String id,boolean lock) {
        directory.scope(tenant);
        governance.requireEnabled(tenant,TeamGovernance.CHAT);
        governance.requireEnabled(tenant,POLICY);
        var s=db.query("""
                select state_json from team_agent_context where run_id=? and token_hash='review'
                and tenant_id=? and username=? and expires_at>current_timestamp
                """+(lock?" for update":""),(r,n)->json.readValue(r.getString(1),Saved.class),
                id,tenant,ActorContext.current()).stream().findFirst().orElseThrow(TeamDirectory::denied);
        if (s.receipt().isEmpty()) verify(tenant,s.scope());
        else if (!s.scope().identity().equals(identity(tenant,ActorContext.current(),s.scope().selected()))) throw denied();
        return s;
    }

    @PostMapping(value="/{id}/confirm",consumes="application/json")
    @Transactional
    public Status confirm(@PathVariable String tenant,@PathVariable String id,@RequestBody Approval c) {
        if (!c.confirmed()) throw denied();
        permissions.lock(tenant);
        var s=saved(tenant,id,true);
        var p=s.plan();
        String fingerprint=deliveries.fingerprint(tenant,p,c);
        if (!s.receipt().isEmpty()) {
            deliveries.checkReplay(tenant,id,fingerprint);
            return status(tenant,id);
        }
        var ref=p.ref();
        String action=p.action(),actor=ActorContext.current(),receipt;
        String target=Objects.toString(c.target(),"").strip(),subject=Objects.toString(c.subject(),"").strip();
        String text=Objects.toString(c.text(),"").strip();
        if (text.length()>2000 || !validContent(text) || !validContent(subject) ||
                subject.length()>160 || subject.chars().anyMatch(Character::isISOControl) ||
                Set.of("SEND_MAIL","CREATE").contains(action)!=!subject.isEmpty() ||
                Set.of("SEND_MAIL","SEND_WELINK","SUBMIT","BLOCK").contains(action) && text.isEmpty()
                || action.startsWith("SEND_")!=!target.isEmpty()
                || ("PROGRESS".equals(action)?c.progress()==null || c.progress()<0 || c.progress()>100:c.progress()!=null))
            throw new IllegalArgumentException("请核对目标、标题、正文和实际进度");
        deliveries.checkDuplicate(tenant,fingerprint);
        switch (ref.source()) {
            case "TODOS" -> {
                inbox.requireCurrent(tenant,ref.project(),ref.key(),ref.version());
                receipt=personal.stage(new WeTaskPersonalActions.Command(tenant,ref.project(),ref.key(),ref.version(),action,
                        c.progress(),text,id,true,null,null)).id();
            }
            case "SEND_WELINK" -> receipt=queue.submit(tenant,s.scope().device(),new TeamDeviceQueue.Command(id,true,
                    "SEND",null,null,null,null,null,false,false,target,text,null));
            case "SEND_MAIL","PROJECTS","ISSUES" -> {
                boolean mail=action.equals("SEND_MAIL");
                if (mail && (target.length()>254 || !target.matches("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")))
                    throw new IllegalArgumentException("请核对收件人邮箱");
                receipt=exchange.enqueue(tenant,actor,mail?"outlook":"wetask",action,
                        new AgentExchange.Payload(null,ref.project(),ref.key(),ref.version(),target,subject,text,c.progress()));
            }
            default -> throw denied();
        }
        deliveries.record(tenant,id,receipt,fingerprint,p,c.progress());
        db.update("update team_agent_context set state_json=?, expires_at=? where run_id=?",
                json.writeValueAsString(new Saved(s.scope(),new Plan(ref,action,"","",c.progress(),p.resume()),receipt)),Timestamp.from(Instant.now().plusSeconds(900)),id);
        return new Status("QUEUED");
    }

    // Only fresh, owner-bound successes may ground a dependent step. Never accept
    // an outcome from browser history, the user prompt, or an adapter's free text.
    List<String> verified(String tenant,Scope scope,List<String> ids) {
        if (ids==null || ids.isEmpty()) return List.of();
        if (ids.size()>8 || new HashSet<>(ids).size()!=ids.size()) throw denied();
        var confirmed=new ArrayList<String>();
        for (String id:ids) {
            var s=saved(tenant,id,false);
            if (s.receipt().isEmpty() || !s.scope().equals(scope)
                    || !Set.of("SENT","SUCCEEDED").contains(status(tenant,id).state())) throw denied();
            var p=s.plan();
            confirmed.add(p.action()+" 已成功 "+excerpt(tenant,p.ref().label())+
                    (p.progress()==null?"":" 实际提交进度 "+p.progress()+"%"));
        }
        return confirmed;
    }

    private static boolean validContent(String text) {
        return !WeTaskResearch.SENSITIVE.matcher(text).find() && text.indexOf(0)<0;
    }

    @GetMapping("/{id}")
    public Status status(@PathVariable String tenant,@PathVariable String id) {
        var s=saved(tenant,id,false);
        if (s.receipt().isEmpty()) return new Status("REVIEW");
        String actor=ActorContext.current();
        String state=switch (s.plan().ref().source()) {
            case "TODOS" -> db.queryForObject("""
                    select state from team_wetask_personal_action where id=? and actor=? and tenant_id=? and employee_id=?
                    """,String.class,s.receipt(),actor,tenant,policy.weTaskEmployee(tenant,actor));
            case "SEND_WELINK" -> db.queryForObject("""
                    select j.state from team_device_job j join team_device d on d.id=j.device_id
                    where j.id=? and d.username=? and j.work_scope=?
                    """,String.class,s.receipt(),actor,tenant);
            default -> exchange.result(tenant,actor,s.plan().action().equals("SEND_MAIL")?"outlook":"wetask",s.receipt()).state();
        };
        return new Status(state);
    }
}
