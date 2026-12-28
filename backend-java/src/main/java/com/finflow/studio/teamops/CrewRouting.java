package com.finflow.studio.teamops;

import com.finflow.studio.assistant.BrowserGoalPlanner;
import com.finflow.studio.assistant.CrewPlan;
import com.finflow.studio.assistant.WebObjective;
import com.finflow.studio.teamops.CrewSystems.*;
import org.springframework.stereotype.Service;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

import static com.finflow.studio.teamops.TeamDirectory.denied;

/** A recommendation is a subset of this employee's current allowlist, never a permission. */
@Service
class CrewRouting {
    private static final Pattern EXCLUDE=Pattern.compile("(?i)(?:不要|不用|不许|不查|不去|不访问|不得|别|禁止|排除|跳过|无需|请勿|不需要|不包括|切勿|without|except|exclude|skip|never|do not|don't|not )");
    private static final Pattern RETRIEVE=Pattern.compile("(?i)查询|查找|查一下|调取|查阅|核对|对账|检索|比对|获取|最新|实时|进展|报销|库存|预算|看板|工时|网站|网页|门户|系统|内网|下载|上传|填报|填入|填写|预填|提交表单|导出|https?://|\\b(?:portal|dashboard|fetch|lookup|download|upload|website|latest)\\b");
    private static final Pattern LOCAL=Pattern.compile("(?i)(?:只用|仅用|只根据|仅根据|仅依据)(?:我提供的|下列|以下|现有|已给|附件|当前)|不要(?:查|访问|使用)(?:外部|任何|其它|其他|系统|资料|工具)|不联网|无需联网|offline");
    private static final List<String> ALL=List.of(WebObjective.GOAL,"BROWSER_FORM","BROWSER_SUBMIT","BROWSER_DOWNLOAD","BROWSER_UPLOAD");

    private final BrowserGoalPlanner planner;
    private final CrewNativeSources nativeSources;
    CrewRouting(BrowserGoalPlanner planner,CrewNativeSources nativeSources) {
        this.planner=planner;
        this.nativeSources=nativeSources;
    }

    record Leg(Site site,WebObjective objective,List<String> hint) {}
    record Plan(String signature,String label,List<Leg> legs) {}

    static CrewDesktop.GoalFailure stop(String message) {
        return new CrewDesktop.GoalFailure(new BrowserJourney.Stop(message));
    }

    static String label(String text) {
        for (String tag:List.of("提交","上传","填报","下载","核对","汇总","分析","整理","报告","查询"))
            if (text.contains(tag)) return tag;
        return "查询";
    }

    static String signature(String tenant,String goal) {
        // Keep names, IDs, numbers, exclusions and URLs distinct. Only date slots and polite
        // prefixes are interchangeable. The original request is still used for every action.
        String canonical=Normalizer.normalize(goal.strip(),Normalizer.Form.NFKC)
                .replaceFirst("^(?:请帮我|麻烦帮我|麻烦|请|帮我)\\s*","")
                .replaceAll("(?<!\\d)20\\d\\d[-年/]\\d{1,2}[-月/]\\d{1,2}日?(?!\\d)","[日期]")
                .replaceAll("\\s+"," ");
        return TeamDevices.hash(tenant+"\n"+WeTaskAutomationGuard.actor()+"\n"+canonical);
    }

    static boolean standalone(String goal) { return LOCAL.matcher(goal).find() || WebObjective.excluded(goal); }
    static boolean needsLookup(String goal) { return RETRIEVE.matcher(goal).find(); }

    static Set<String> linked(Scope scope,String text) {
        var linked=new LinkedHashSet<String>();
        var links=WeTaskResearch.URL.matcher(text);
        while (links.find()) {
            String uri=WeTaskBrowserReader.validate(links.group(),true);
            var site=scope.systems().stream().filter(s->s.kind().equals("WEB") && uri.equals(s.url())).findFirst()
                    .orElseThrow(()->stop("任务中有尚未授权的网址，请先核对常用系统。"));
            linked.add(site.id());
        }
        return linked;
    }

    private static boolean names(String text,Site s) {
        String name=s.name();
        boolean named=name.matches("[a-zA-Z0-9 ._-]+")
                ?Pattern.compile("(?i)(?<![a-z0-9])"+Pattern.quote(name)+"(?![a-z0-9])").matcher(text).find()
                :text.contains(name);
        return named || Arrays.stream(s.purpose().split("[、,，;；|\\s]+"))
                .anyMatch(p->p.length()>=3 && !p.matches("查询|资料|工作|汇总|分析|系统|项目|查询资料") && text.contains(p));
    }
    private static boolean excluded(String text,Site site) {
        for (String part:text.split("[。；;，,\\n]")) {
            if (EXCLUDE.matcher(part).find() && (names(part,site) || part.contains(site.url()) && !site.url().isEmpty()))
                return true;
        }
        return false;
    }

    Plan plan(String tenant,Scope scope,String goal,Runnable verify,Set<String> collected) {
        if (goal==null || goal.isBlank() || goal.length()>6000 || WeTaskResearch.SENSITIVE.matcher(goal).find())
            throw stop("请缩短目标，去掉敏感字段后重试。");
        String signature=signature(tenant,goal),label=label(goal);
        var empty=new Plan(signature,label,List.of());
        var links=linked(scope,goal);
        if (standalone(goal)) return empty;
        var required=new LinkedHashSet<>(links);
        var candidates=new LinkedHashMap<String,Site>();
        String text=CrewPlan.withoutLinks(goal).replaceAll("“[^”]*”|「[^」]*」|\"[^\"]*\""," ");
        if (scope.unavailable().stream().anyMatch(s->names(text,s) && !excluded(goal,s)))
            throw stop("目标中指定的系统授权已失效，请重新授权后再试。");
        for (Site site:scope.systems()) {
            if (!site.active() || collected.contains(site.kind()) || excluded(goal,site)) continue;
            boolean nativeTool=!site.kind().equals("WEB");
            if (nativeTool && !nativeSources.applicable(site.kind(),goal)) continue;
            if (nativeTool || names(text,site)) required.add(site.id());
            candidates.put(site.id(),site);
        }
        if (!candidates.keySet().containsAll(required)) throw denied();
        // Named but unavailable destinations are not a request to find a substitute.
        var destination=Pattern.compile("(?:再到|再去|转到|切换到|上传到|提交到|填入)([^，,。；;\\s]{1,16}?(?:系统|网站|门户))")
                .matcher(currentRequest(goal));
        while (destination.find()) {
            String named=destination.group(1);
            if (candidates.values().stream().noneMatch(s->names(named,s)))
                throw stop("没有找到指定的获准系统，请检查名称、用途或授权。");
        }
        var skill=scope.skills().stream().filter(s->s.signature().equals(signature))
                .filter(s->s.routes().stream().allMatch(r->candidates.containsKey(r.systemId())))
                .filter(s->s.routes().stream().map(Route::systemId).toList().containsAll(required)).findFirst();
        var ids=new LinkedHashSet<String>();
        var hints=new HashMap<String,List<String>>();
        if (skill.isPresent()) {
            for (var r:skill.get().routes()) {
                ids.add(r.systemId());
                hints.put(r.systemId(),r.path());
            }
        } else {
            ids.addAll(required);
            // Exact named destinations and unique aliases are deterministic. For implicit business
            // goals ask the workspace model. Its response may neither invent nor remove a destination.
            if (!candidates.isEmpty() && (required.isEmpty() || required.size()<candidates.size()
                    && (text.matches("(?s).*(?:以及|同时|并且|结合|参考|再查|对照|和|与|再到|并将|再把|然后|之后).*")))) {
                var choices=new ArrayList<>(candidates.values());
                var fields=new LinkedHashMap<String,String>();
                fields.put("目标",goal);
                for (int i=0;i<choices.size();i++) {
                    var s=choices.get(i);
                    fields.put("候选 "+(i+1),s.name()+" · "+s.kind()+" · "+s.purpose());
                }
                var past=scope.skills().stream().filter(s->s.label().equals(label))
                        .filter(s->s.routes().stream().allMatch(r->candidates.containsKey(r.systemId())))
                        .map(s->s.routes().stream().map(r->choices.indexOf(candidates.get(r.systemId()))+1).toList())
                        .distinct().limit(4).toList();
                if (!past.isEmpty()) fields.put("历史同类任务参考顺序",past.toString());
                var picked=planner.route(tenant,fields,choices.size(),verify);
                if (picked==null) throw stop("无法核实系统选择，请核对常用系统的用途或稍后重试。");
                for (int n:picked) ids.add(choices.get(n-1).id());
            }
        }
        if (ids.isEmpty()) {
            if ((collected.isEmpty() && needsLookup(text)) || WebObjective.applicable(goal,ALL)) throw stop("没有匹配的已授权系统，请补充系统用途或核对权限。");
            return empty;
        }
        if (ids.size()>4) throw stop("一次最多协作四个系统，请缩小目标范围。");
        var selected=ids.stream().map(candidates::get).toList();
        var requested=WebObjective.forTask(goal,ALL);
        Site download=requested.downloads()>0 ? target(currentRequest(goal),selected,List.of("BROWSER_DOWNLOAD"),true) : null;
        var writes=new ArrayList<String>();
        if (requested.fill() || requested.submit()) writes.add("BROWSER_FORM");
        if (requested.submit()) writes.add("BROWSER_SUBMIT");
        if (requested.uploads()>0) writes.add("BROWSER_UPLOAD");
        Site write=writes.isEmpty()?null:target(currentRequest(goal),selected,writes,false);
        var legs=new ArrayList<Leg>();
        for (var s:selected) {
            WebObjective objective=null;
            if (s.kind().equals("WEB")) {
                var verbs=new TreeSet<>(List.of("read","click","next","search","scroll","wait"));
                if (s==download) verbs.add("download");
                if (s==write) {
                    if (requested.fill()) verbs.addAll(List.of("fill","select","check"));
                    if (requested.submit()) verbs.add("submit");
                    if (requested.uploads()>0) verbs.add("upload");
                }
                objective=new WebObjective(List.copyOf(verbs),s==download?requested.downloads():0,
                        s==write?requested.uploads():0,requested.downloadLimit(),requested.uploadLimit(),
                        s==write && requested.fill(),s==write && requested.submit());
            }
            legs.add(new Leg(s,objective,hints.getOrDefault(s.id(),List.of())));
        }
        // Complete all read-only stages before any file release, mutation, or human confirmation.
        legs.sort(Comparator.comparingInt(l->l.site()==write?2:l.site()==download?1:0));
        return new Plan(signature,label,List.copyOf(legs));
    }

    private static String currentRequest(String goal) {
        return goal.replaceAll("“[^”]*”|「[^」]*」|《[^》]*》|\"[^\"]*\""," ");
    }

    private static Site target(String goal,List<Site> selected,List<String> tools,boolean download) {
        // Resolve a stated destination independently of grants. A missing permission on B
        // may never redirect a write, file release, or download to an authorized source A.
        var action=Pattern.compile(download?"(?i)下载|另存|导出文件|导出附件|\\bdownloads?\\b":
                "(?i)填报|填写|填入|填到|预填|填好|填表|录入|勾选|选中|登记|上传|添加附件|附上本机|提交|保存表单|保存更改|\\b(?:upload|fill|submit)s?\\b");
        var named=new LinkedHashSet<Site>();
        for (String part:goal.split("[，,。；;\\n]|然后|随后|接着|之后|(?=再到|再去)")) {
            if (!action.matcher(part).find() || EXCLUDE.matcher(part).find()) continue;
            var mentioned=selected.stream().filter(s->names(part,s) || !s.url().isBlank() && part.contains(s.url())).toList();
            if (mentioned.size()>1) {
                var directed=mentioned.stream().filter(s->Pattern.compile("(?:到|向|往|在|给|至)\\s*"+Pattern.quote(s.name()))
                        .matcher(part).find()).toList();
                if (directed.size()==1) mentioned=directed;
            }
            if (mentioned.isEmpty() && part.matches(".*(?:去|在|往|到|向|给|至).{1,16}(?:系统|网站|门户).*"))
                throw stop("无法确认目标系统，请核对系统名称及用途。");
            named.addAll(mentioned);
        }
        if (named.size()>1) throw stop("本次操作涉及多个可能的目的地，请明确一个要办理的系统。");
        var allowed=(named.isEmpty()?selected:named).stream()
                .filter(s->s.kind().equals("WEB") && s.tools().containsAll(tools)).toList();
        if (allowed.size()!=1) throw stop("找不到唯一获准办理该操作的系统，请核对填写、上传、提交或下载权限。");
        return allowed.getFirst();
    }
}
