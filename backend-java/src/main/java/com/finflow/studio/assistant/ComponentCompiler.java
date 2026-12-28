package com.finflow.studio.assistant;

import com.finflow.studio.business.BusinessComponents;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static com.finflow.studio.assistant.TechnicalWorkflowPlanService.*;

/** A conversation declares bindings. Only the fixed runner executes them. */
final class ComponentCompiler {
    private ComponentCompiler() {}
    static List<String> tools() {
        var names=new TreeSet<>(FixedToolCall.registered());
        names.removeAll(Set.of("browser.run","browser.replay","document.model_view","external.update"));
        names.addAll(List.of("prompt","sql"));
        return List.copyOf(names);
    }
    static boolean nativePlan(Contract plan) {
        return plan.components().stream().anyMatch(c->c!=null && c.tool()!=null && tools().contains(c.tool()));
    }
    static boolean writes(Contract plan) {
        return plan.components().stream().anyMatch(c->"table.update".equals(c.tool()) ||
                BusinessComponents.find(c.tool()).map(b->!"READ_ONLY".equals(b.effect())).orElse(false));
    }
    static Map<String,Object> approval(Planned plan) {
        if(!nativePlan(plan.contract())) throw new IllegalArgumentException("当前计划不支持整图执行");
        var args=new LinkedHashMap<String,Object>();
        args.put("planHash",plan.hash());
        var domains=new TreeSet<String>();
        for(var c:plan.contract().components()) if("browser.guided".equals(c.tool())) {
            var sites=BrowserAuthorizationService.requestedDomains(c.arguments());
            domains.addAll(sites);
            args.putIfAbsent("url","https://"+sites.getFirst()+"/");
        }
        if(!domains.isEmpty()) args.put("allowed_domains",List.copyOf(domains));
        return args;
    }

    static FixedWorkDefinition compile(String run,Contract plan,ObjectMapper json) {
        var steps=new ArrayList<FixedWorkDefinition.Step>();
        var groups=new ArrayList<FixedWorkDefinition.BusinessStage>();
        var checks=new ArrayList<FixedWorkDefinition.QualityCheck>();
        for(var group:plan.businessStages()) {
            var outcomes=new ArrayList<FixedWorkDefinition.Outcome>();
            for(var id:group.componentIds()) {
                var node=plan.components().get(steps.size());
                if(!node.id().equals(id) || !tools().contains(node.tool()))
                    throw new IllegalArgumentException("请按声明顺序使用可固定组件，不能混入旧版委派");
                var args=new LinkedHashMap<>(node.arguments());
                String title=text(args,"stepTitle",group.title());
                String output=text(args,"outputName",id+".md");
                Object raw=args.remove("inputs");
                if(raw!=null && !(raw instanceof List<?>)) throw new IllegalArgumentException("inputs 必须是数组");
                var inputs=raw==null?List.<FixedWorkDefinition.Input>of():List.of(json.convertValue(raw,FixedWorkDefinition.Input[].class));
                for(var input:inputs) if(input.stepId()!=null && !input.stepId().isBlank() && !node.dependsOn().contains(input.stepId()))
                    throw new IllegalArgumentException("输入必须引用声明的前序组件");
                String role=text(args,"role",id.equals(group.componentIds().getLast())?"PRIMARY":"SUPPORTING");
                outcomes.add(new FixedWorkDefinition.Outcome(id,role));
                var rules=args.remove("checks");
                if(rules!=null) for(var check:json.convertValue(rules,FixedWorkDefinition.QualityCheck[].class))
                    checks.add(new FixedWorkDefinition.QualityCheck(id,check.type(),check.path(),check.expected()));
                String kind="TOOL",code;
                if(Set.of("prompt","sql").contains(node.tool())) {
                    kind=node.tool().toUpperCase(Locale.ROOT);
                    code=text(args,"code","");
                    if(!args.isEmpty()) throw new IllegalArgumentException("存在未识别的计算参数："+args.keySet());
                } else {
                    if("browser.guided".equals(node.tool())) {
                        if(args.containsKey("slot")||args.containsKey("stage")) throw new IllegalArgumentException("网页示范由系统分配");
                        args.put("slot",UUID.nameUUIDFromBytes((run+":"+id).getBytes(StandardCharsets.UTF_8)).toString());
                        args.put("stage",group.id());
                        if(!inputs.isEmpty() && !args.containsKey("attachments")) {
                            var files=new LinkedHashMap<String,String>();
                            inputs.forEach(i->files.put(i.alias(),i.alias()));
                            args.put("attachments",files);
                        }
                    }
                    code=json.writeValueAsString(new FixedToolCall(node.tool(),1,args));
                }
                steps.add(new FixedWorkDefinition.Step(id,title,kind,code,output,inputs));
            }
            groups.add(new FixedWorkDefinition.BusinessStage(group.id(),group.title(),group.goal(),group.acceptance(),group.componentIds(),outcomes));
        }
        var definition=new FixedWorkDefinition(plan.title(),steps,Map.of(),groups,List.of(),null,checks,plan.usage());
        if(plan.usage()!=null && "TEXT".equals(plan.usage().mode()))WorkflowUsage.textSource(steps);
        if(plan.usage()!=null && "LINK".equals(plan.usage().mode())) {
            var browsers=plan.components().stream().filter(n->n.tool().startsWith("browser.")).toList();
            if(browsers.size()!=1 || !"browser.guided".equals(browsers.getFirst().tool())
                || Objects.toString(browsers.getFirst().arguments().get("download"),"").isBlank())
                throw new IllegalArgumentException("LINK 需要一个带 download 的网页下载步骤");
        }
        definition.validate();
        return definition;
    }
    private static String text(Map<String,Object> args,String key,String fallback) {
        if(!args.containsKey(key))return fallback;
        if(args.remove(key) instanceof String s && !s.isBlank()) return s;
        throw new IllegalArgumentException(key+" 需要非空文本");
    }
}
