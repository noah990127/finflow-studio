package com.finflow.studio.assistant;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;

/**
 * First-execution technical contract. The saved graph is the authority for
 * dispatch; business stages are a projection, never an instruction to rerun.
 * Each adapter delegates to the existing durable executor, not another engine.
 */
@Service
public class TechnicalWorkflowPlanService {
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    public TechnicalWorkflowPlanService(JdbcClient jdbc,ObjectMapper json,TransactionTemplate tx) {
        this.jdbc=jdbc;this.json=json;this.tx=tx;
    }

    public record Component(String id,String tool,Map<String,Object> arguments,List<String> dependsOn) {}
    public record Group(String id,String title,String goal,String acceptance,List<String> componentIds) {}
    public record Contract(String title,List<Component> components,List<Group> businessStages,WorkflowUsage usage) {
        public Contract(String title,List<Component> components,List<Group> businessStages){this(title,components,businessStages,null);}
    }
    public record Receipt(String componentId,String status,String stepId,Map<String,Object> arguments,Map<String,Object> output,String error) {}
    public record Planned(String hash,Contract contract,List<Receipt> receipts) {}
    public record Ready(Component component,Map<String,Object> arguments) {}
    // Adapter catalog: the document executor persists its expanded prompt and
    // quality subgraph; browser exploration persists observed actions on the
    // same invocation. New component executors can be registered here.
    static final Set<String> ADAPTERS=Set.of("document.generate_bundle","browser.delegate");

    static void validate(Contract plan) {
        if(plan==null||plan.title()==null||plan.title().isBlank()||plan.title().length()>40
                ||plan.components()==null||plan.components().isEmpty()||plan.components().size()>20
                ||plan.businessStages()==null||plan.businessStages().isEmpty()||plan.businessStages().size()>20)
            throw new IllegalArgumentException("需要技术组件计划与业务展示分组");
        boolean compiled=ComponentCompiler.nativePlan(plan);
        var seen=new LinkedHashSet<String>();var tools=new HashSet<String>();
        for(var node:plan.components()){
            if(node==null||!validId(node.id())||seen.contains(node.id())||!(compiled?ComponentCompiler.tools():ADAPTERS).contains(node.tool())
                    ||node.arguments()==null||node.dependsOn()==null||!seen.containsAll(node.dependsOn())
                    ||new HashSet<>(node.dependsOn()).size()!=node.dependsOn().size())
                throw new IllegalArgumentException("技术组件或前序依赖无效");
            // Current adapters support one durable generation bundle and one
            // terminal browser segment. Reject unsupported composition before
            // any effects instead of silently constructing a broken replay.
            if(!compiled && (!tools.add(node.tool())||tools.contains("browser.delegate")&&!node.tool().equals("browser.delegate")))
                throw new IllegalArgumentException("当前组件适配器只支持一个生成子图及末尾一个浏览器子图");
            if(node.arguments().containsKey("stage_id")||node.arguments().containsKey("stage_ids"))
                throw new IllegalArgumentException("业务分组由平台投影，技术参数不应提供业务工序ID");
            validateRefs(node.arguments(),new HashSet<>(node.dependsOn()),0);
            seen.add(node.id());
        }
        var grouped=new ArrayList<String>();var ids=new HashSet<String>();
        for(var group:plan.businessStages()){
            if(group==null||!validId(group.id())||!ids.add(group.id())||blank(group.title(),120)||blank(group.goal(),2000)
                    ||blank(group.acceptance(),2000)||group.componentIds()==null||group.componentIds().isEmpty())
                throw new IllegalArgumentException("业务解释分组无效");
            grouped.addAll(group.componentIds());
            // One outer component owns its technical subgraph. UI can show
            // one meaningful business group per adapter in this initial slice.
            if(!compiled && group.componentIds().size()!=1)throw new IllegalArgumentException("当前适配器的业务分组需关联一个技术组件");
        }
        if(!grouped.equals(new ArrayList<>(seen)))throw new IllegalArgumentException("业务分组必须按顺序覆盖技术计划，不能改写依赖");
    }

    private static boolean validId(String id){return id!=null&&id.matches("[A-Za-z0-9_-]{1,80}");}
    private static boolean blank(String text,int max){return text==null||text.isBlank()||text.length()>max;}
    private static void validateRefs(Object value,Set<String> deps,int depth){
        if(depth>20)throw new IllegalArgumentException("技术参数嵌套过深");
        if(value instanceof Map<?,?> map){
            if(map.containsKey("$component")){
                if(map.size()!=2||!(map.get("$component") instanceof String id)||!deps.contains(id)
                        ||!(map.get("path") instanceof String path)||!path.startsWith("/")||path.length()>300||path.matches(".*~(?![01]).*"))
                    throw new IllegalArgumentException("动态引用必须绑定直接前序组件的实际输出路径");
            }else map.values().forEach(v->validateRefs(v,deps,depth+1));
        }else if(value instanceof List<?> list)list.forEach(v->validateRefs(v,deps,depth+1));
    }
    static Object resolve(Object value,Map<String,Map<String,Object>> outputs,ObjectMapper json){
        if(value instanceof Map<?,?> map){
            if(map.containsKey("$component")){
                var source=outputs.get(map.get("$component"));
                if(source==null)throw new IllegalStateException("前序技术组件尚无成功凭据");
                var found=json.valueToTree(source).at(Objects.toString(map.get("path")));
                if(found.isMissingNode()||found.isNull())throw new IllegalStateException("前序凭据缺少计划绑定字段："+map.get("path"));
                return json.convertValue(found,Object.class);
            }
            var result=new LinkedHashMap<String,Object>();map.forEach((k,v)->result.put(k.toString(),resolve(v,outputs,json)));return result;
        }
        if(value instanceof List<?> list)return list.stream().map(v->resolve(v,outputs,json)).toList();
        return value;
    }
    Group group(Contract plan,Component component){
        return plan.businessStages().stream().filter(g->g.componentIds().contains(component.id())).findFirst().orElseThrow();
    }

    Optional<Planned> get(String run){
        return jdbc.sql("select plan_hash,plan_json from technical_workflow_plan where run_id=:run").param("run",run)
                .query((rs,n)->new Planned(rs.getString(1),json.readValue(rs.getString(2),Contract.class),receipts(run))).optional();
    }
    private List<Receipt> receipts(String run){
        return jdbc.sql("select component_id,status,step_id,bound_args_json,output_json,error_detail from technical_component_execution where run_id=:run order by component_order")
                .param("run",run).query((rs,n)->new Receipt(rs.getString(1),rs.getString(2),rs.getString(3),
                        json.readValue(rs.getString(4),new TypeReference<Map<String,Object>>(){}),
                        json.readValue(rs.getString(5),new TypeReference<Map<String,Object>>(){}),rs.getString(6))).list().stream()
                .map(this::guidedReceipt).toList();
    }

    private Receipt guidedReceipt(Receipt receipt) {
        if (!"DELEGATED".equals(receipt.status()) || !(receipt.output().get("fixedRunId") instanceof String id)) return receipt;
        if(receipt.output().containsKey("definitionId")){
            var stages=jdbc.sql("select stages_json from fixed_work_run where id=:id").param("id",id).query(String.class).single();
            for(var stage:json.readValue(stages,FixedWorkService.StageResult[].class)) if(stage.id().equals(receipt.componentId())){
                var output=new LinkedHashMap<>(receipt.output());
                if(stage.output()!=null)output.put("file",stage.output());
                return new Receipt(stage.id(),stage.status(),stage.id(),receipt.arguments(),output,stage.error());
            }
        }
        return jdbc.sql("select status,error from fixed_work_run where id=:id").param("id",id)
                .query((row,n)-> switch(row.getString(1)) {
                    case "SUCCEEDED" -> new Receipt(receipt.componentId(),"SUCCEEDED",receipt.stepId(),receipt.arguments(),receipt.output(),"");
                    case "FAILED","CANCELED" -> new Receipt(receipt.componentId(),"NEEDS_VERIFICATION",receipt.stepId(),receipt.arguments(),receipt.output(),row.getString(2));
                    default -> receipt;
                }).optional().orElse(receipt);
    }
    boolean exists(String run){return jdbc.sql("select count(*) from technical_workflow_plan where run_id=:run").param("run",run).query(Integer.class).single()>0;}

    Planned install(String run,Map<String,Object> arguments){
        // Purpose is display metadata, independent of the executable graph and its hash.
        var graph = new LinkedHashMap<>(arguments);
        var description = (String) graph.remove("description");
        var contract=json.convertValue(graph,Contract.class);
        validate(contract);
        if(ComponentCompiler.nativePlan(contract)) {
            ComponentCompiler.compile(run,contract,json);
            // Literal revision references are checked against the project before any object is created.
            for(var component:contract.components()) if("object.commit".equals(component.tool())
                    && component.arguments().get("sourceRevisions") instanceof List<?> refs) {
                for(var ref:refs) if(ref instanceof String id && jdbc.sql("""
                    select count(*) from business_source_revision v
                    join business_source_collection c on c.id=v.collection_id
                    join assistant_session s on s.project_id=c.project_id
                    join assistant_run r on s.id=r.session_id where v.id=:id and r.id=:run
                    """).param("id",id).param("run",run).query(Integer.class).single()!=1)
                    throw new IllegalArgumentException("任务表需要资料修订记录。请先登记资料并绑定 source.pending 的 revisionIds，不能使用文件编号或拼接版本。");
            }
        }
        else for(var node:contract.components()){
            var args=new LinkedHashMap<>(node.arguments());
            var group=group(contract,node);
            if(node.tool().equals("document.generate_bundle")){
                args.put("stage_id",group.id());
                AssistantToolContracts.validate(node.tool(),args);
            }else{
                args.put("stage_ids",List.of(group.id()));
                // Only actual file ID/version fields may be dynamically
                // bound for browser delivery. Never derive the destination
                // or goal from uncontrolled source content.
                var attachments=args.get("attachment_refs");
                if(attachments instanceof List<?> list){
                    var checked=new ArrayList<Map<String,Object>>();
                    for(var raw:list){
                        if(!(raw instanceof Map<?,?> ref)||!(ref.get("alias") instanceof String alias))
                            throw new IllegalArgumentException("附件计划必须声明稳定别名");
                        var id=ref.get("resourceId");var v=ref.get("version");
                        var preview=new LinkedHashMap<String,Object>();ref.forEach((k,value)->preview.put(k.toString(),value));
                        if(id instanceof Map<?,?> dynamic){
                            if(!(v instanceof Map<?,?> ver)||!Objects.equals(dynamic.get("$component"),ver.get("$component"))
                                    ||!Objects.toString(dynamic.get("path"),"").matches("^/artifacts/[0-9]+/resourceId$")
                                    ||!Objects.toString(ver.get("path"),"").equals(Objects.toString(dynamic.get("path")).replace("/resourceId","/version")))
                                throw new IllegalArgumentException("附件ID与版本必须绑定同一实际前序产物");
                            preview.put("resourceId","00000000-0000-0000-0000-000000000000");preview.put("version",1);
                        }else if(v instanceof Map<?,?>)throw new IllegalArgumentException("附件ID和版本不能混用动态及静态绑定");
                        checked.add(preview);
                    }
                    args.put("attachment_refs",checked);
                }
                AssistantToolContracts.validate(node.tool(),args);
            }
        }
        String encoded=json.writeValueAsString(contract);
        if(encoded.length()>180000)throw new IllegalArgumentException("技术工作流计划过长");
        String hash=HashSupport.sha256(json.writeValueAsString(contract.components()));
        return tx.execute(status->{
            var runState=jdbc.sql("select status from assistant_run where id=:run for update").param("run",run).query(String.class).single();
            if(!"RUNNING".equals(runState))throw new IllegalStateException("任务已结束");
            var existing=get(run);
            if(existing.isPresent()){
                if(!existing.get().hash().equals(hash)||!json.valueToTree(existing.get().contract()).equals(json.valueToTree(contract)))throw new IllegalStateException("技术计划已保存；执行中禁止重写，请从原断点继续");
                return existing.get();
            }
            if(jdbc.sql("select count(*) from assistant_plan_step s join assistant_run r on r.plan_id=s.plan_id where r.id=:run and s.tool_name in ('document.generate_bundle','browser.delegate') and s.status<>'PENDING'")
                    .param("run",run).query(Integer.class).single()>0)
                throw new IllegalStateException("已有业务执行凭据；不能另建技术计划覆盖");
            jdbc.sql("insert into technical_workflow_plan(run_id,plan_hash,plan_json,created_at) values(:run,:hash,:plan,:now)")
                    .param("run",run).param("hash",hash).param("plan",encoded).param("now",Instant.now()).update();
            if(ComponentCompiler.nativePlan(contract))jdbc.sql("""
                    update technical_workflow_plan set base_version=(select coalesce(max(d.version),0) from fixed_work_definition d
                    join assistant_run r on r.session_id=d.session_id where r.id=:run) where run_id=:run
                    """).param("run",run).update();
            int order=0;
            for(var node:contract.components())jdbc.sql("insert into technical_component_execution(run_id,component_id,component_order,status,updated_at) values(:run,:id,:order,'PENDING',:now)")
                    .param("run",run).param("id",node.id()).param("order",order++).param("now",Instant.now()).update();
            // Materialize a display projection only after storing the graph.
            var stages=contract.businessStages().stream().map(g->new AgentWorkService.Stage(g.id(),g.title(),"PENDING",g.goal(),"",List.of(),List.of())).toList();
            writeProjection(run,stages);
            if (description != null) jdbc.sql("update agent_work set description=:description where run_id=:run")
                    .param("description", description.strip()).param("run", run).update();
            return get(run).orElseThrow();
        });
    }
    private void writeProjection(String run,List<AgentWorkService.Stage> stages){
        var data=json.writeValueAsString(stages);
        int changed=jdbc.sql("update agent_work set stages_json=:v where run_id=:run").param("v",data).param("run",run).update();
        if(changed==0)jdbc.sql("insert into agent_work(run_id,stages_json) values(:run,:v)").param("run",run).param("v",data).update();
    }

    Optional<Ready> next(String run){
        var plan=get(run).orElseThrow(()->new IllegalStateException("请先保存技术计划"));
        if(ComponentCompiler.nativePlan(plan.contract()))return Optional.empty();
        var succeeded=new LinkedHashMap<String,Map<String,Object>>();
        for(var receipt:plan.receipts()){
            if("SUCCEEDED".equals(receipt.status())){succeeded.put(receipt.componentId(),receipt.output());continue;}
            if(!"PENDING".equals(receipt.status())&&!"READY".equals(receipt.status()))return Optional.empty();
            var component=plan.contract().components().stream().filter(c->c.id().equals(receipt.componentId())).findFirst().orElseThrow();
            if(!succeeded.keySet().containsAll(component.dependsOn()))return Optional.empty();
            @SuppressWarnings("unchecked")
            var args=(Map<String,Object>)resolve(component.arguments(),succeeded,json);
            var group=group(plan.contract(),component);
            if("document.generate_bundle".equals(component.tool()))args.put("stage_id",group.id());
            if("browser.delegate".equals(component.tool()))args.put("stage_ids",List.of(group.id()));
            AssistantToolContracts.validate(component.tool(),args);
            return Optional.of(new Ready(component,args));
        }
        return Optional.empty();
    }

    /** Only the frozen, currently ready call is allowed. Preparing an
     * authorization does not mark a component as dispatched. */
    void prepare(String run,Ready ready){
        tx.executeWithoutResult(t->{
            var plan=get(run).orElseThrow();var group=group(plan.contract(),ready.component());
            int changed=jdbc.sql("update technical_component_execution set status='READY',bound_args_json=:args,updated_at=:now where run_id=:r and component_id=:id and status in ('PENDING','READY')")
                    .param("args",json.writeValueAsString(ready.arguments())).param("now",Instant.now()).param("r",run).param("id",ready.component().id()).update();
            if(changed!=1)throw new IllegalStateException("组件已派发或存在待核验结果");
            // Existing executors consume this materialized compatibility
            // view; its input refs are derived from exact resolved bindings.
            var refs=new ArrayList<AgentWorkService.ResourceRef>();
            var field=ready.component().tool().equals("document.generate_bundle")?"source_refs":"attachment_refs";
            if(ready.arguments().get(field) instanceof List<?> list)for(var raw:list){
                var ref=(Map<?,?>)raw;refs.add(new AgentWorkService.ResourceRef(Objects.toString(ref.get("resourceId")),((Number)ref.get("version")).intValue(),"PRIMARY"));
            }
            var current=jdbc.sql("select stages_json from agent_work where run_id=:r").param("r",run).query(String.class).single();
            var stages=Arrays.stream(json.readValue(current,AgentWorkService.Stage[].class)).map(s->s.id().equals(group.id())
                    ?new AgentWorkService.Stage(s.id(),s.title(),"PENDING",group.goal(),"",refs,s.outputs()):s).toList();
            writeProjection(run,stages);
        });
    }

    void claim(String run,String step,String tool,Map<String,Object> args){
        if(!exists(run)||!ADAPTERS.contains(tool))return;
        var ready=next(run).orElseThrow(()->new IllegalStateException("原技术计划没有可派发组件；禁止重复执行"));
        if(!ready.component().tool().equals(tool)||!json.valueToTree(ready.arguments()).equals(json.valueToTree(args)))
            throw new IllegalArgumentException("执行参数偏离已保存技术计划");
        // First dispatch (including an approved call) must have the exact
        // input projection prepared by the engine, not Agent work.update.
        prepare(run,ready);
        int changed=jdbc.sql("update technical_component_execution set status='DISPATCHING',step_id=:step,updated_at=:now where run_id=:r and component_id=:id and status='READY'")
                .param("step",step).param("now",Instant.now()).param("r",run).param("id",ready.component().id()).update();
        if(changed!=1)throw new IllegalStateException("技术组件派发冲突");
    }
    void finish(String run,String step,String tool,Map<String,Object> effects,boolean success,String error){
        if(!exists(run)||!ADAPTERS.contains(tool))return;
        var result=new LinkedHashMap<String,Object>();
        if(success){
            if(tool.equals("document.generate_bundle")&&effects.get("generatedBundle") instanceof Map<?,?> bundle)
                result.put("artifacts",bundle.get("artifacts"));
            if(tool.equals("browser.delegate")&&effects.get("browserAgentTask") instanceof Map<?,?> task)
                result.put("taskId",task.get("id"));
            if(tool.equals("browser.delegate") && effects.get("guidedBrowserRun") instanceof String id)
                result.put("fixedRunId",id);
        }
        String state=!success?"FAILED":tool.equals("browser.delegate")?"DELEGATED":"SUCCEEDED";
        // Persist only the typed business output references, not model text or
        // browser credentials. Browser task status remains externally tracked.
        jdbc.sql("update technical_component_execution set status=:status,output_json=:output,error_detail=:error,updated_at=:now where run_id=:r and step_id=:step and status='DISPATCHING'")
                .param("status",state).param("output",json.writeValueAsString(result)).param("error",Objects.toString(error,""))
                .param("now",Instant.now()).param("r",run).param("step",step).update();
    }
    Optional<String> componentId(String run,String tool){
        return get(run).flatMap(p->p.contract().components().stream().filter(c->tool.equals(c.tool())).map(Component::id).findFirst());
    }
    /** Actual external result is independent of dispatch and compilation.
     * Called only from the existing owner-scoped browser status service. */
    void reconcileBrowser(String taskId,Map<String,Object> task){
        if(!(task.get("status") instanceof Map<?,?> status))return;
        var statusValue=Objects.toString(status.get("state"),"");
        if(!Set.of("completed","failed","canceled","rejected").contains(statusValue))return;
        var meta=task.get("metadata") instanceof Map<?,?> m?m:Map.of();
        var state="completed".equals(statusValue)?"SUCCEEDED":
                "NOT_STARTED".equals(BrowserBusinessAttempt.submission(meta))?"FAILED":"NEEDS_VERIFICATION";
        tx.executeWithoutResult(t->{
            var rows=jdbc.sql("""
                select run_id,component_id,status,output_json from technical_component_execution
                where step_id in (select step_id from browser_agent_task where task_id=:id and owner_id=:owner)
                and status in ('DELEGATED','SUCCEEDED','FAILED','NEEDS_VERIFICATION') for update
                """).param("id",taskId).param("owner",com.finflow.studio.auth.ActorContext.current())
                    .query((rs,n)->List.of(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4))).list();
            for(var row:rows){
                var output=json.readValue(row.get(3),new TypeReference<Map<String,Object>>(){});
                var merged=new LinkedHashMap<>(output);
                // The original execution receipt and the separately validated
                // script may arrive at different times. Never rerun to fill them.
                if(task.get("componentDeliveryArchive") instanceof Map<?,?> archive)merged.put("componentDelivery",archive);
                if(task.get("savedProcedure") instanceof Map<?,?> procedure)merged.put("procedure",procedure);
                String next="DELEGATED".equals(row.get(2))?state:row.get(2);
                if(next.equals(row.get(2))&&merged.equals(output))continue;
                jdbc.sql("update technical_component_execution set status=:state,output_json=:output,updated_at=:now where run_id=:run and component_id=:component")
                        .param("state",next).param("output",json.writeValueAsString(merged)).param("now",Instant.now())
                        .param("run",row.get(0)).param("component",row.get(1)).update();
            }
        });
    }
    FixedWorkService.Run dispatch(String run,FixedWorkService runner) {
        return tx.execute(t->{
            var base=jdbc.sql("select base_version from technical_workflow_plan where run_id=:run for update")
                    .param("run",run).query(Integer.class).single();
            var plan=get(run).orElseThrow();
            var first=plan.receipts().getFirst();
            if(first.output().get("fixedRunId") instanceof String id){
                var session=jdbc.sql("select session_id from assistant_run where id=:run").param("run",run).query(String.class).single();
                return runner.authorizedRun(runner.projectForRun(run),session,id);
            }
            var fixed=runner.dispatchCompiled(run,ComponentCompiler.compile(run,plan.contract(),json),base);
            int count=jdbc.sql("""
                update technical_component_execution set status='DELEGATED',output_json=:out,updated_at=:now
                where run_id=:run and status='PENDING'
                """).param("run",run).param("now",Instant.now())
                .param("out",json.writeValueAsString(Map.of("fixedRunId",fixed.id(),"definitionId",fixed.definitionId()))).update();
            if(count!=plan.receipts().size())throw new IllegalStateException("计划已派发，未重复提交");
            return fixed;
        });
    }

    boolean allDispatched(String run){
        if(jdbc.sql("select count(*) from technical_workflow_plan where run_id=:run and base_version is not null").param("run",run).query(Integer.class).single()>0)
            return jdbc.sql("select count(*) from technical_component_execution where run_id=:run and status<>'DELEGATED'").param("run",run).query(Integer.class).single()==0;
        return get(run).map(p->p.receipts().stream().allMatch(r->Set.of("SUCCEEDED","DELEGATED").contains(r.status()))).orElse(false);
    }

    /** Recovery transfers the immutable plan and durable completed receipts,
     * not the Agent's last message. Failed generation is safely resumable;
     * a delegated browser is never silently dispatched again. */
    void adoptGenerationResume(String run,String previous){
        var original=get(previous);
        if(original.isEmpty()||exists(run))return;
        var prior=original.get();
        if(prior.receipts().stream().anyMatch(r->Set.of("DELEGATED","NEEDS_VERIFICATION").contains(r.status()) || ("DISPATCHING".equals(r.status()) && prior.contract().components().stream().anyMatch(c->c.id().equals(r.componentId())&&"browser.delegate".equals(c.tool())))))
            throw new IllegalStateException("原技术流程存在外部执行记录，不能自动重派发");
        tx.executeWithoutResult(t->{
            jdbc.sql("insert into technical_workflow_plan(run_id,plan_hash,plan_json,created_at) values(:r,:h,:p,:now)")
                    .param("r",run).param("h",prior.hash()).param("p",json.writeValueAsString(prior.contract())).param("now",Instant.now()).update();
            int index=0;
            for(var receipt:prior.receipts())jdbc.sql("insert into technical_component_execution(run_id,component_id,component_order,status,bound_args_json,output_json,updated_at) values(:r,:id,:order,:state,:args,:out,:now)")
                    .param("r",run).param("id",receipt.componentId()).param("order",index++).param("state","SUCCEEDED".equals(receipt.status())?"SUCCEEDED":"PENDING")
                    .param("args",json.writeValueAsString(receipt.arguments())).param("out",json.writeValueAsString(receipt.output())).param("now",Instant.now()).update();
        });
    }
}
