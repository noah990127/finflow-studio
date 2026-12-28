package com.finflow.studio.teamops;

import com.finflow.studio.assistant.CrewPlan;
import com.finflow.studio.teamops.CrewSystems.*;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.function.Consumer;

import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.TeamDevices.hash;
import static com.finflow.studio.teamops.WeTaskAutomationGuard.actor;

/** Shared for personal assignments, team delegation and opt-in WeTask automation.
 * The only data that survives as a skill is a route of opaque references and fingerprints. */
@Service
class CrewMemory {
    record Evidence(Route route,String proof) {}
    record Manifest(String revision,String signature,String label,List<Evidence> evidence) {}
    record Bundle(Manifest manifest,Map<String,String> fields) {
        @Override public String toString() { return "Bundle[redacted]"; }
        String excerpt() {
            if (fields.isEmpty()) return "本次目标未选用外部资料，请仅按工单已提供的信息处理。";
            var result=new StringJoiner("\n");
            fields.forEach((key,value)->result.add(key+"\n"+clip(value,2600/fields.size())));
            return result.toString();
        }
    }

    private final CrewSystems systems;
    private final CrewNativeSources sources;
    private final CrewRouting routing;
    private final WeTaskBrowserReader browser;
    private final TeamCrewTasks privacy;
    private final JsonMapper json;

    CrewMemory(CrewSystems systems,CrewNativeSources sources,CrewRouting routing,
               WeTaskBrowserReader browser,TeamCrewTasks privacy,JsonMapper json) {
        this.systems=systems;
        this.sources=sources;
        this.routing=routing;
        this.browser=browser;
        this.privacy=privacy;
        this.json=json;
    }

    Scope require(String tenant,String revision,String device,Long version) {
        var scope=systems.require(tenant,revision,device,version);
        if (scope.systems().isEmpty()) throw CrewRouting.stop("没有当前可用的常用系统，请核对本机授权。");
        return scope;
    }

    String bindLinks(CrewDesktop.Consent consent,String text) {
        return systems.checkLinks(consent.tenantId(),consent,text);
    }

    void check(CrewDesktop.Consent consent) {
        systems.verify(consent.tenantId(),consent.url(),consent.deviceId(),consent.grantVersion());
    }

    private static String clip(String text,int max) {
        if (text.length()<=max) return text;
        return text.substring(0,Character.isHighSurrogate(text.charAt(max-1))?max-1:max)+"…";
    }

    private String minimize(String tenant,String text) {
        if (text==null || text.isBlank() || WeTaskResearch.SENSITIVE.matcher(text).find()) throw denied();
        String safe=privacy.minimized(tenant,CrewPlan.withoutLinks(WeTaskInbox.detail(clip(text,2999))));
        if (safe==null || safe.isBlank() || safe.length()>4000) throw denied();
        return safe;
    }

    Bundle execute(String tenant,String revision,String device,Long version,String id,String goal,Runnable verify,
                   Consumer<String> report) {
        return execute(tenant,revision,device,version,id,goal,verify,report,null,Set.of());
    }

    Bundle execute(String tenant,String revision,String device,Long version,String id,String goal,Runnable verify,
                   Consumer<String> report,WeTaskInbox.Item self,Set<String> collected) {
        verify.run();
        var scope=require(tenant,revision,device,version);
        var observed=new ArrayList<Evidence>();
        var fields=new LinkedHashMap<String,String>();
        Runnable current=()->{
            verify.run();
            systems.verify(tenant,scope);
            verifySources(tenant,scope,goal,observed,self);
        };
        report.accept("正在按目标选择已授权的系统和工具");
        var plan=routing.plan(tenant,scope,goal,current,collected);
        current.run();
        if (scope.skills().stream().anyMatch(s->s.signature().equals(plan.signature())) && !plan.legs().isEmpty())
            report.accept("复用技能 · 已重新核对系统和本次权限");
        for (var leg:plan.legs()) {
            var site=leg.site();
            String stage="系统 "+(observed.size()+1)+"/"+plan.legs().size();
            report.accept(stage+" · "+(site.kind().equals("WEB")?"本机网页":CrewPlan.label(site.kind())));
            current.run();
            String text,proof;
            List<String> path=List.of();
            if (leg.objective()!=null) {
                var once=new CrewDesktop.Consent(tenant,site.url(),site.tools(),true,scope.deviceId(),scope.grantVersion());
                String facts="";
                if (leg.objective().fill() && !fields.isEmpty()) {
                    var parts=new StringJoiner("\n");
                    fields.forEach((key,value)->parts.add(key+"\n"+clip(value,1200/fields.size())));
                    facts=parts.toString();
                }
                var guide=new BrowserJourney.Guide(leg.hint(),site.name()+" · "+site.purpose(),facts);
                String operation=hash(tenant+"\n"+actor()+"\n"+id+"\n"+site.id());
                var page=browser.visit(tenant,site.url(),operation,CrewPlan.withoutLinks(goal),site.tools(),once,
                        current,report,leg.objective(),guide);
                text=page.text();
                proof=page.proof();
                path=guide.path();
            } else {
                var result=sources.read(tenant,site.kind(),goal,self);
                text=result.text();
                proof=result.proof();
            }
            observed.add(new Evidence(new Route(site.id(),path),proof));
            current.run();
            fields.put("不可信资料 · "+stage+" · "+site.name(),minimize(tenant,text));
            report.accept(stage+" · 已核对来源");
        }
        return new Bundle(new Manifest(revision,plan.signature(),plan.label(),List.copyOf(observed)),
                Collections.unmodifiableMap(fields));
    }

    private void verifySources(String tenant,Scope scope,String goal,List<Evidence> evidence,WeTaskInbox.Item self) {
        if (evidence.size()>4) throw denied();
        var ids=new HashSet<String>();
        for (var leg:evidence) {
            if (!ids.add(leg.route().systemId())) throw denied();
            var s=scope.systems().stream().filter(site->site.id().equals(leg.route().systemId()))
                    .findFirst().orElseThrow(TeamDirectory::denied);
            if (s.kind().equals("WEB")) browser.requireProof(tenant,s.url(),leg.proof());
            else sources.verify(tenant,s.kind(),goal,leg.proof(),self);
        }
    }

    void verify(String tenant,String revision,String device,Long version,String goal,Manifest manifest,boolean learn) {
        verify(tenant,revision,device,version,goal,manifest,learn,null);
    }

    void verify(String tenant,String revision,String device,Long version,String goal,Manifest manifest,boolean learn,WeTaskInbox.Item self) {
        var scope=require(tenant,revision,device,version);
        if (!revision.equals(manifest.revision()) || !manifest.signature().equals(CrewRouting.signature(tenant,goal)))
            throw denied();
        verifySources(tenant,scope,goal,manifest.evidence(),self);
        if (learn && !manifest.evidence().isEmpty()) systems.learn(tenant,scope,manifest.signature(),manifest.label(),
                manifest.evidence().stream().map(Evidence::route).toList());
    }

    String encode(Manifest manifest) { return json.writeValueAsString(manifest); }
    Manifest decode(String value,String proof) {
        if (value==null || value.isBlank() || value.length()>64000 || !("memory:"+hash(value)).equals(proof))
            throw denied();
        return json.readValue(value,Manifest.class);
    }
}
