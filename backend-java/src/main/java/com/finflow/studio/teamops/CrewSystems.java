package com.finflow.studio.teamops;

import com.finflow.studio.assistant.WebObjective;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.WeTaskAutomationGuard.actor;

/** Private, revocable tool destinations. Learning can never create or expand an approval. */
@Service
public class CrewSystems {
    private static final List<String> WEB_TOOLS=List.of(WebObjective.GOAL,"BROWSER_DOWNLOAD","BROWSER_FORM",
            "BROWSER_UPLOAD","BROWSER_SUBMIT");
    private static final Set<String> LABELS=Set.of("查询","汇总","分析","核对","下载","上传","填报","提交","整理","报告","跨系统协作");
    private static final Pattern HASH=Pattern.compile("[a-f0-9]{64}");
    private static final Pattern META_UNSAFE=Pattern.compile(
            "(?i)[\\p{C}\\p{Zl}\\p{Zp}<>\\x60]|://|www\\.|(?:token|password|secret|cookie|api[_-]?key)\\b|[a-z\\d_-]{32,}");

    public record Save(String revision,@JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean confirmed,
                       String deviceId,@JsonDeserialize(using=EnterpriseAgenda.Version.class) Long grantVersion,
                       String name,String purpose,String kind,String url,List<String> tools,String id) {
        @Override public String toString() { return "Save[redacted]"; }
    }
    public record Change(String revision,@JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean confirmed,String id) {}
    public record Site(String id,int version,String name,String purpose,String kind,String url,List<String> tools,boolean active) {
        @Override public String toString() { return "Site["+id+"]"; }
    }
    public record Skill(String id,String label,List<String> systems,int uses,int steps,Instant updatedAt) {}
    public record Catalog(String revision,List<Site> systems,List<Skill> skills) {}

    // Execution records are separate from the HTTP view. Never return fingerprints to the web UI.
    public record Route(String systemId,List<String> path) {
        public Route { path=List.copyOf(path); }
        @Override public String toString() { return "Route["+systemId+"]"; }
    }
    public record Learned(String id,String label,String signature,List<Route> routes,int uses,Instant updatedAt) {
        Skill view() {
            return new Skill(id,label,routes.stream().map(Route::systemId).toList(),uses,
                    routes.stream().mapToInt(r->r.path().size()).sum(),updatedAt);
        }
        @Override public String toString() { return "Learned["+id+"]"; }
    }
    public record Scope(String revision,String deviceId,long grantVersion,List<Site> systems,List<Learned> skills,List<Site> unavailable) {
        public Scope(String revision,String deviceId,long grantVersion,List<Site> systems,List<Learned> skills) {
            this(revision,deviceId,grantVersion,systems,skills,List.of());
        }
    }

    private record Approval(String deviceId,int grantVersion,int member,int session,
                            String id,int version,String name,String purpose,String kind,String url,List<String> tools) {
        Site view(Device device) {
            boolean active=device!=null && device.id().equals(deviceId) && device.grants().version()==grantVersion
                    && device.owner().member()==member && device.owner().session()==session;
            return new Site(id,version,name,purpose,kind,url,List.copyOf(tools),active);
        }
        @Override public String toString() { return "Approval["+id+"]"; }
    }
    private record Stored(long generation,List<Approval> approvals) {}
    private record State(Owner owner,Device device,String revision,List<Approval> approvals,List<Learned> learned) {
        List<Site> sites() { return approvals.stream().map(s->s.view(device)).toList(); }
        Catalog view() { return new Catalog(revision,sites(),learned.stream().map(Learned::view).toList()); }

        void verify(String expected) {
            if (!revision.equals(expected)) throw new IllegalStateException("常用系统或设备授权已变化，请刷新并重新确认。");
        }
        Device pinned(String id,Long version) {
            if (device==null || !device.id().equals(id) || version==null || version!=device.grants().version())
                throw new IllegalStateException("请先为本人的桌面助手授权网页操作，并核对设备。");
            return device;
        }
        Approval existing(String id) {
            return approvals.stream().filter(s->s.id().equals(id)).findFirst().orElseThrow(TeamDirectory::denied);
        }
    }

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TeamDevices devices;

    CrewSystems(JdbcTemplate db,ObjectMapper json,TeamDevices devices) {
        this.db=db;
        this.json=json;
        this.devices=devices;
    }

    // Scope selects only constant table names, never a user-provided SQL identifier.
    private static String catalog(Owner owner) {
        return personal(owner.tenant()) ? "personal_crew_catalog" : "team_crew_catalog";
    }
    private static String skillsTable(Owner owner) {
        return personal(owner.tenant()) ? "personal_crew_skill" : "team_crew_skill";
    }

    private State read(String tenant,boolean includeSkills) {
        actor(); // Never accept the fallback account, including with a valid membership.
        var owner=devices.panelOwner(tenant);
        var device=devices.browserDevice(owner.actor(),null).filter(d->d.owner().equals(owner)).orElse(null);
        var stored=db.query("select generation,systems_json from "+catalog(owner)+" where tenant_id=? and username=?",
                (r,i)->new Stored(r.getLong(1),List.of(json.readValue(r.getString(2),Approval[].class))),
                tenant,owner.actor()).stream().findFirst().orElse(new Stored(0,List.of()));
        String revision=hash(json.writeValueAsString(List.of(tenant,owner.actor(),owner.member(),owner.session(),
                stored.generation(),device==null?"":device.id(),device==null?0:device.grants().version())));
        return new State(owner,device,revision,stored.approvals(),
                includeSkills?skills(owner,stored.generation()):List.of());
    }

    private List<Learned> skills(Owner owner,long generation) {
        var learned=db.query("""
                select id,label,signature,routes_json,successes,updated_at from %s
                where tenant_id=? and username=? order by updated_at desc,id
                """.formatted(skillsTable(owner)),(r,i)->new Learned(r.getString(1),r.getString(2),r.getString(3),
                List.of(json.readValue(r.getString(4),Route[].class)),r.getInt(5),r.getTimestamp(6).toInstant()),
                owner.tenant(),owner.actor());
        // Avoid a torn read if another instance revoked an approval while loading the skills.
        long latest=db.queryForObject("select coalesce(max(generation),0) from "+catalog(owner)+" where tenant_id=? and username=?",
                Long.class,owner.tenant(),owner.actor());
        if (latest!=generation) throw new IllegalStateException("常用系统已变化，请刷新。");
        return learned;
    }

    public Catalog list(String tenant) { return read(tenant,true).view(); }

    /** Recheck live grants per operation without fetching the user's learned paths. */
    public void verify(String tenant,String revision,String deviceId,long grantVersion) {
        var state=read(tenant,false);
        state.verify(revision);
        state.pinned(deviceId,grantVersion);
        if (state.sites().stream().noneMatch(Site::active)) throw denied();
    }

    public void verify(String tenant,Scope scope) {
        verify(tenant,scope.revision(),scope.deviceId(),scope.grantVersion());
    }

    public String checkLinks(String tenant,CrewDesktop.Consent consent,String text) {
        if (!consent.tenantId().equals(tenant) || !consent.tools().contains(WebObjective.MEMORY)) throw denied();
        var scope=require(tenant,consent.url(),consent.deviceId(),consent.grantVersion());
        if (scope.systems().isEmpty()) throw denied();
        return WeTaskResearch.URL.matcher(text).replaceAll(match->{
            String url=WeTaskBrowserReader.validate(match.group(),true);
            var site=scope.systems().stream().filter(s->s.kind().equals("WEB") && url.equals(s.url())).findFirst()
                    .orElseThrow(()->CrewRouting.stop("任务中有尚未授权的网址，请先核对常用系统。"));
            return java.util.regex.Matcher.quoteReplacement("["+site.name()+"]");
        });
    }

    public Scope require(String tenant,String revision,String deviceId,Long grantVersion) {
        var state=read(tenant,true);
        state.verify(revision);
        if (deviceId==null && grantVersion==null && state.device()!=null) {
            deviceId=state.device().id();
            grantVersion=(long)state.device().grants().version();
        }
        var device=state.pinned(deviceId,grantVersion);
        var sites=state.sites().stream().filter(Site::active).toList();
        var skills=state.learned().stream().filter(s->valid(s.routes(),sites)).toList();
        return new Scope(state.revision(),device.id(),device.grants().version(),sites,skills,
                state.sites().stream().filter(s->!s.active()).toList());
    }

    // Serialize initial creation, edits and learning across instances using the existing account row.
    private State locked(String tenant,String revision) {
        String actor=actor();
        if (db.queryForList("select username from user_account where username=? for update",actor).isEmpty()) throw denied();
        // Revocation/expiry can change the device independently of a user-account update.
        db.queryForList("""
                select id from team_device where username=? and tenant_id is not distinct from ? and browser_enabled=true
                and state='ACTIVE' order by id for update
                """,actor,storageTenant(tenant));
        var state=read(tenant,true);
        state.verify(revision);
        return state;
    }

    private Catalog publish(State state,List<Approval> approvals) {
        var owner=state.owner();
        String entries=json.writeValueAsString(approvals);
        if (db.update("""
                update %s set generation=generation+1,systems_json=? where tenant_id=? and username=?
                """.formatted(catalog(owner)),entries,owner.tenant(),owner.actor())==0)
            db.update("insert into "+catalog(owner)+"(tenant_id,username,generation,systems_json) values(?,?,1,?)",
                    owner.tenant(),owner.actor(),entries);
        return list(owner.tenant());
    }

    private static String text(String value,int limit) {
        check(value!=null && !value.isBlank() && value.length()<=limit &&
                !META_UNSAFE.matcher(value).find() && !WeTaskResearch.SENSITIVE.matcher(value).find(),
                "请用简短的单行文字描述系统名称和用途，勿包含网址、账号凭据或敏感内容。");
        return value.strip();
    }

    private static List<String> tools(Save input) {
        var tools=input.tools();
        if (tools==null || tools.stream().anyMatch(Objects::isNull)) throw denied();
        if ("WEB".equals(input.kind())) {
            check(tools.contains(WebObjective.GOAL) && WEB_TOOLS.containsAll(tools)
                    && tools.size()==new HashSet<>(tools).size()
                    && (!tools.contains("BROWSER_SUBMIT") || tools.contains("BROWSER_FORM")),"请核对网页操作授权。");
            return WEB_TOOLS.stream().filter(tools::contains).toList();
        }
        if (!("WETASK".equals(input.kind()) || "MINUTES".equals(input.kind()))
                || !List.of(input.kind()).equals(tools) || !"".equals(input.url())) throw denied();
        return List.of(input.kind());
    }

    @Transactional
    public Catalog save(String tenant,Save input) {
        if (!Boolean.TRUE.equals(input.confirmed())) throw denied();
        var state=locked(tenant,input.revision());
        var device=state.pinned(input.deviceId(),input.grantVersion());
        var owner=state.owner();
        String name=text(input.name(),40),purpose=text(input.purpose(),120);
        var tools=tools(input);
        boolean web="WEB".equals(input.kind());
        if (!web && personal(tenant)) throw denied();
        String url=web?WeTaskBrowserReader.validate(input.url(),true):"";
        check(!web || (!url.isBlank() && url.length()<=1024),"请指定固定的 HTTPS 页面。");
        var approvals=new ArrayList<>(state.approvals());
        var old=input.id()==null?null:state.existing(input.id());
        check(old!=null || approvals.size()<32,"最多可记住 32 个系统，请先移除不再使用的系统。");
        for (var current:approvals) {
            if (current.equals(old)) continue;
            check(!current.name().equalsIgnoreCase(name),"已有同名系统，请更换名称。");
            check(!current.kind().equals(input.kind()) || !current.url().equals(url),"已记录该系统，请直接修改已有授权。");
        }
        var entry=new Approval(device.id(),device.grants().version(),owner.member(),owner.session(),
                old==null?uuid():old.id(),old==null?1:old.version()+1,name,purpose,input.kind(),url,tools);
        if (old==null) approvals.add(entry);
        else {
            approvals.set(approvals.indexOf(old),entry);
            clearRelated(state,old.id());
        }
        return publish(state,approvals);
    }

    private void deleteSkill(Owner owner,String id) {
        if (db.update("delete from "+skillsTable(owner)+" where tenant_id=? and username=? and id=?",
                owner.tenant(),owner.actor(),id)!=1) throw denied();
    }

    private void clearRelated(State state,String id) {
        for (var skill:state.learned())
            if (skill.routes().stream().anyMatch(route->route.systemId().equals(id))) deleteSkill(state.owner(),skill.id());
    }

    @Transactional
    public Catalog remove(String tenant,Change change) {
        if (!Boolean.TRUE.equals(change.confirmed())) throw denied();
        var state=locked(tenant,change.revision());
        var approvals=new ArrayList<>(state.approvals());
        approvals.remove(state.existing(change.id()));
        clearRelated(state,change.id());
        return publish(state,approvals);
    }

    @Transactional
    public Catalog forget(String tenant,Change change) {
        if (!Boolean.TRUE.equals(change.confirmed())) throw denied();
        var state=locked(tenant,change.revision());
        deleteSkill(state.owner(),change.id());
        return publish(state,state.approvals());
    }

    private static boolean allowed(String step,List<String> tools) {
        int split=step.indexOf(':');
        if (split<=0 || !HASH.matcher(step.substring(split+1)).matches()) return false;
        return switch (step.substring(0,split)) {
            case "click","search","next","scroll","wait" -> tools.contains(WebObjective.GOAL);
            case "fill","check","select" -> tools.contains("BROWSER_FORM");
            case "download" -> tools.contains("BROWSER_DOWNLOAD");
            case "upload" -> tools.contains("BROWSER_UPLOAD");
            case "submit" -> tools.contains("BROWSER_SUBMIT");
            default -> false;
        };
    }

    private static boolean valid(List<Route> routes,List<Site> sites) {
        if (routes.isEmpty() || routes.size()>4) return false;
        var seen=new HashSet<String>();
        for (var route:routes) {
            if (!seen.add(route.systemId()) || route.path().size()>120) return false;
            var site=sites.stream().filter(s->s.active() && s.id().equals(route.systemId())).findFirst();
            if (site.isEmpty() || route.path().stream().anyMatch(step->!allowed(step,site.get().tools()))) return false;
        }
        return true;
    }

    /** Called internally only after a verified success. Re-read grants, never trust the supplied snapshot. */
    @Transactional
    public void learn(String tenant,Scope scope,String signature,String label,List<Route> routes) {
        var state=locked(tenant,scope.revision());
        state.pinned(scope.deviceId(),scope.grantVersion());
        routes=List.copyOf(routes);
        if (signature==null || !HASH.matcher(signature).matches() || label==null || !LABELS.contains(label)
                || !valid(routes,state.sites())) throw denied();
        var owner=state.owner();
        String encoded=json.writeValueAsString(routes);
        var now=time(Instant.now());
        if (db.update("""
                update %s set label=?,routes_json=?,successes=successes+1,updated_at=?
                where tenant_id=? and username=? and signature=?
                """.formatted(skillsTable(owner)),label,encoded,now,tenant,owner.actor(),signature)==0) {
            if (state.learned().size()>=128) deleteSkill(owner,state.learned().getLast().id());
            db.update("""
                    insert into %s(id,tenant_id,username,signature,label,routes_json,successes,updated_at)
                    values(?,?,?,?,?,?,1,?)
                    """.formatted(skillsTable(owner)),uuid(),tenant,owner.actor(),signature,label,encoded,now);
        }
    }
}
