package com.finflow.studio.assistant;

import com.finflow.studio.deliverable.DeliverableModels.*;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.worker.WorkerClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Service
public class FixedToolExecutor {
    private final WorkerClient worker;
    private final KnowledgeService knowledge;
    private final DeliverableService deliverables;
    private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private BrowserAgentService browserAgent;
    @org.springframework.beans.factory.annotation.Autowired
    private FixedInteractionService interactions;
    @org.springframework.beans.factory.annotation.Autowired
    private GuidedBrowserService guided;
    @org.springframework.beans.factory.annotation.Autowired
    private WorkbookTool workbook;
    @org.springframework.beans.factory.annotation.Autowired
    private com.finflow.studio.business.BusinessService business;
    @org.springframework.beans.factory.annotation.Autowired
    private ObjectProjection projection;
    @org.springframework.beans.factory.annotation.Autowired
    private com.finflow.studio.business.BusinessConnections connections;
    @org.springframework.beans.factory.annotation.Autowired
    private com.finflow.studio.business.BusinessSourcePull sourcePull;
    @org.springframework.beans.factory.annotation.Autowired
    private com.finflow.studio.business.BusinessCatalog catalog;
    public FixedToolExecutor(WorkerClient worker, KnowledgeService knowledge, DeliverableService deliverables, ObjectMapper json) {
        this.worker = worker; this.knowledge = knowledge; this.deliverables = deliverables; this.json = json;
    }

    @SuppressWarnings("unchecked")
    public FixedWorkService.Bound execute(String project, FixedWorkDefinition.Step step, Map<String, String> inputs, Runnable check) {
        return execute(project, step, inputs, check, "", "");
    }

    @SuppressWarnings("unchecked")
    public FixedWorkService.Bound execute(String project, FixedWorkDefinition.Step step, Map<String, String> inputs, Runnable check, String session, String run) {
        return execute(project,step,inputs,check,session,run,Map.of(),com.finflow.studio.auth.ActorContext.current());
    }
    @SuppressWarnings("unchecked")
    public FixedWorkService.Bound execute(String project, FixedWorkDefinition.Step step, Map<String, String> inputs, Runnable check, String session, String run, Map<String,FixedWorkService.Bound> bound, String actor) {
        return execute(project,step,inputs,check,session,run,bound,actor,null);
    }
    @SuppressWarnings("unchecked")
    FixedWorkService.Bound execute(String project, FixedWorkDefinition.Step step, Map<String,String> inputs,
            Runnable check,String session,String run,Map<String,FixedWorkService.Bound> bound,String actor,
            java.util.function.Function<Map<String,Object>,String> inference) {
        var call = FixedToolCall.parse(json, step);
        var args = (Map<String, Object>) FixedToolCall.bind(call.arguments(), inputs, json);
        call.validateArguments(args);
        check.run();
        if(ProjectReport.supports(call.tool())) {
            var data=ProjectTasks.read(json.valueToTree(args.get("data")));
            if(ProjectReport.RISK.equals(call.tool()) && inference==null)throw new IllegalStateException("请通过工作流使用已配置的风险分析模型");
            var report=ProjectReport.LOAD.equals(call.tool()) ? WorkloadReport.render(data) : ProjectRiskReport.render(data,json,inference);
            check.run();
            var name=step.outputName();
            if(!name.endsWith(".view.json"))name+=".view.json";
            var bytes=json.writeValueAsString(report).getBytes(StandardCharsets.UTF_8);
            if(bytes.length>2_000_000)throw new IllegalArgumentException("成果过大，请按阶段拆分");
            var file=knowledge.importBytes(project,name,"application/json",bytes);
            return new FixedWorkService.Bound(file.id(),file.currentVersion(),file.name(),"FILE");
        }
        if (com.finflow.studio.business.BusinessComponents.find(call.tool()).isPresent()) {
            var key = Objects.toString(args.get("key"), "");
            if ("object.progress".equals(call.tool()) || "object.view".equals(call.tool()) && key.equals(ProgressPlan.key(session))) {
                String view="object.progress".equals(call.tool()) ? "@progress" : Objects.toString(args.get("viewId"));
                int version=json.convertValue(args.get("version"),Integer.class);
                String name=step.outputName().endsWith(".view.json")?step.outputName():step.outputName()+".view.json";
                return projection.save(project,key,version,view,name);
            }
            Object result = switch(call.tool()) {
                case "object.merge_file" -> {
                    if (!key.equals(ProgressPlan.key(session))) throw new IllegalArgumentException("任务表不属于本工作流");
                    var source=bound.get("source");
                    var current=json.readTree(inputs.get("current"));
                    if(!key.equals(current.path("key").asString("")) || !current.path("version").isIntegralNumber()
                            || source==null || !"FILE".equals(source.type())) throw new IllegalArgumentException("请绑定本轮原文件及任务表版本");
                    var delta=json.readTree(inputs.get("delta"));
                    var changes=new ArrayList<com.finflow.studio.business.BusinessService.Change>();
                    if(!business.processed(project,key,inputs.get("source"))) {
                        ProgressPlan.validateChanges(delta,inputs.get("source"),current);
                        for(var change:delta.path("changes")) {
                            var values=new LinkedHashMap<String,Object>();
                            for(String field:List.of("title","owner","status","hours","blocker","evidence"))
                                values.put(field,json.convertValue(change.path("values").get(field),Object.class));
                            String item=change.path("id").asString();
                            values.put("code",item);
                            if("已完成".equals(values.get("status"))) {
                                values.put("hours",0); values.put("blocker",null);
                            }
                            changes.add(new com.finflow.studio.business.BusinessService.Change(item,values));
                        }
                    }
                    yield business.mergeFile(project,key,current.path("version").asInt(),source.resourceId(),source.version(),
                            source.name(),inputs.get("source"),changes,run);
                }
                case "catalog.read" -> catalog.read(project);
                case "catalog.organize", "catalog.configure" -> catalog.save(project,json.convertValue(args,com.finflow.studio.business.BusinessCatalog.Save.class));
                case "source.pull" -> sourcePull.pull(project,key,Objects.toString(args.get("connectionKey")));
                case "external.read" -> connections.read(project,key,Objects.toString(args.get("recordId")));
                case "external.update" -> {
                    var body=new LinkedHashMap<>(args);body.remove("key");
                    var operation=connections.update(project,key,json.convertValue(body,com.finflow.studio.business.BusinessConnections.Update.class));
                    if(!operation.status().equals("VERIFIED"))throw new IllegalStateException("外部操作尚未核实："+operation.status()+"；请在业务资料的连接记录中核对，禁止重复提交");
                    yield operation;
                }
                case "external.verify" -> {
                    var operation=connections.verify(project,key,Objects.toString(args.get("operationId")));
                    if(!operation.status().equals("VERIFIED"))throw new IllegalStateException("外部结果仍待核验，不会重提");
                    yield operation;
                }
                case "object.define" -> business.create(project,json.convertValue(args,com.finflow.studio.business.BusinessService.Create.class));
                case "object.read" -> business.read(project,key,null);
                case "object.commit" -> {
                    var body=new LinkedHashMap<>(args);body.remove("key");
                    yield business.commit(project,key,json.convertValue(body,com.finflow.studio.business.BusinessService.Commit.class),run);
                }
                case "object.view" -> business.view(project,key,Objects.toString(args.get("viewId")),json.convertValue(args.get("version"),Integer.class));
                case "source.define" -> business.createCollection(project,key,Objects.toString(args.get("title")));
                case "source.append" -> business.append(project,key,json.convertValue(args.get("record"),com.finflow.studio.business.BusinessService.Append.class));
                case "source.pending" -> {
                    var items=business.revisions(project,key,Objects.toString(args.get("objectKey")),Objects.toString(args.get("consumerKey")));
                    yield Map.of("items",items,"revisionIds",items.stream().map(com.finflow.studio.business.BusinessService.Revision::id).toList());
                }
                default -> throw new IllegalArgumentException("未知业务组件");
            };
            check.run();
            var name=step.outputName();
            if(call.tool().equals("object.view")&&!name.endsWith(".view.json"))name+=".view.json";
            var file=knowledge.importBytes(project,name,"application/json",json.writeValueAsString(result).getBytes(StandardCharsets.UTF_8));
            return new FixedWorkService.Bound(file.id(),file.currentVersion(),file.name(),"FILE");
        }
        if("table.update".equals(call.tool())) return workbook.apply(project,bound.get(args.get("input")),args,actor,check);
        if ("browser.guided".equals(call.tool())) {
            if (!actor.equals(com.finflow.studio.auth.ActorContext.current())) throw new IllegalStateException("请由工作所有者办理网页操作");
            return guided.request(project,session,run,step,args,bound,check);
        }
        if ("browser.replay".equals(call.tool())) {
            if (session.isBlank() || run.isBlank()) throw new IllegalArgumentException("浏览器重放缺少执行上下文");
            java.util.function.Consumer<Map<String,Object>> observer=task -> {
                        var status = (Map<?, ?>)task.get("status");
                        var meta = task.get("metadata") instanceof Map<?, ?> value ? value : Map.of();
                        String message = "";
                        if (status.get("message") instanceof Map<?, ?> m && m.get("parts") instanceof List<?> parts)
                            message = parts.stream().filter(Map.class::isInstance).map(p -> Objects.toString(((Map<?, ?>)p).get("text"), "")).reduce("", String::concat);
                        interactions.record(run, new FixedInteractionService.Interaction(step.id(), "browser", task.get("id").toString(),
                                meta.get("promptId") instanceof Number n ? n.intValue() : 0,
                                "input-required".equals(status.get("state")) ? "WAITING_INPUT" : "RUNNING", message,
                                Boolean.TRUE.equals(meta.get("canFocus")),
                                meta.get("interaction") instanceof Map<?, ?> pending ? Objects.toString(pending.get("kind"), "INPUT") : "INPUT"));
                    };
            var fileAliases=FixedToolCall.attachmentBindings(args);
            BrowserAgentService.ReplayResult result;
            if (fileAliases.isEmpty()) {
                result=browserAgent.replayResult(args.get("sourceTask").toString(),args.get("hash").toString(),
                        (Map<String,Object>)args.get("parameters"),session,run+":"+step.id(),check,observer);
            } else {
                var refs=fileAliases.entrySet().stream().map(entry->{
                    var file=bound.get(entry.getValue());
                    if(file==null || !"FILE".equals(file.type())) throw new IllegalStateException("本轮附件不是有效项目文件");
                    return new BrowserAttachmentSupport.Ref(entry.getKey(),file.resourceId(),file.version());
                }).toList();
                var transfer=BrowserAttachmentSupport.prepare(knowledge,project,refs);
                result=browserAgent.replayResult(args.get("sourceTask").toString(),args.get("hash").toString(),
                        (Map<String,Object>)args.get("parameters"),session,run+":"+step.id(),check,observer,transfer);
            }
            check.run();
            var file = knowledge.importBytes(project, "浏览器执行记录.md", "text/markdown", result.summary().getBytes(StandardCharsets.UTF_8));
            return FixedWorkService.Bound.browserOutput(result.files(),
                    new FixedWorkService.Bound(file.id(), file.currentVersion(), file.name(), "FILE"));
        }
        if ("browser.run".equals(call.tool())) {
            var result = worker.browser("run", args);
            check.run();
            if (!(result.get("audit") instanceof Map<?, ?> audit) || !"SUCCEEDED".equals(audit.get("status")))
                throw new IllegalStateException("浏览器执行未通过结果校验");
            var bytes = Base64.getDecoder().decode(Objects.toString(result.get("contentBase64"), ""));
            if (bytes.length == 0 || bytes.length > 10 * 1024 * 1024) throw new IllegalStateException("浏览器下载文件为空或过大");
            var name = step.outputName().replaceFirst("(?i)\\.csv$", "");
            var output = knowledge.importBytes(project, name + ".csv", "text/csv", bytes);
            var evidence = new LinkedHashMap<String, Object>();
            audit.forEach((k, v) -> evidence.put(String.valueOf(k), v));
            evidence.put("outputResourceId", output.id());
            var suffix = "-" + output.id().substring(0, 8);
            knowledge.importBytes(project, name + "-执行记录" + suffix + ".json", "application/json", json.writeValueAsString(evidence).getBytes(StandardCharsets.UTF_8));
            if (result.get("screenshotBase64") instanceof String screenshot && !screenshot.isBlank())
                knowledge.importBytes(project, name + "-页面凭证" + suffix + ".png", "image/png", Base64.getDecoder().decode(screenshot));
            return new FixedWorkService.Bound(output.id(), output.currentVersion(), output.name(), "FILE");
        }
        if (Set.of("document.markdown","document.model_view").contains(call.tool())) {
            String content;
            if("document.model_view".equals(call.tool())){
                var modelAlias=Objects.toString(((Map<?,?>)call.arguments().get("model")).get("$input"),"");
                var receiptAlias=Objects.toString(((Map<?,?>)call.arguments().get("receipt")).get("$input"),"");
                var modelRef=bound.get(modelAlias);var receipt=(Map<?,?>)args.get("receipt");
                if(modelRef==null||!Boolean.TRUE.equals(receipt.get("accepted"))||!(receipt.get("versions") instanceof Map<?,?> versions)||!versions.values().stream().anyMatch(v->v instanceof Map<?,?> ref&&modelRef.resourceId().equals(ref.get("resourceId"))&&ref.get("version") instanceof Number number&&number.intValue()==modelRef.version()))
                    throw new IllegalStateException("结构化成果缺少当前模型版本的成功验收凭据，不能生成");
                var sourceTexts=new LinkedHashMap<String,String>();var sources=new LinkedHashMap<String,String>();
                for(var entry:inputs.entrySet())if(!entry.getKey().equals(modelAlias)&&!entry.getKey().equals(receiptAlias)){
                    var alias="source_evidence_"+sourceTexts.size();sourceTexts.put(alias,entry.getValue());var ref=bound.get(entry.getKey());
                    if(ref!=null)sources.put(alias,ref.name()+" · v"+ref.version());
                }
                var model=EvidenceModel.validate(args.get("model"),sourceTexts,json);
                var locations=new LinkedHashMap<String,String>();for(var fact:model.facts())locations.put(fact.id(),EvidenceModel.locate(fact,sourceTexts.get(fact.source()),json));
                content=EvidenceModel.render(model,Objects.toString(args.get("view")),step.outputName(),sources,locations);
            }else content=(String)args.get("content");
            if(content.isBlank())throw new IllegalArgumentException("Markdown成果不能为空");
            var name=step.outputName().replaceFirst("(?i)\\.md$","")+".md";
            var file=knowledge.importBytes(project,name,"text/markdown",content.getBytes(StandardCharsets.UTF_8));
            return new FixedWorkService.Bound(file.id(),file.currentVersion(),file.name(),"FILE");
        }
        if ("presentation.render".equals(call.tool())) {
            var content = json.writeValueAsString(args.get("document"));
            if (content.length() > 2000000) throw new IllegalArgumentException("成果视图超过2MB");
            var name = step.outputName().endsWith(".view.json") ? step.outputName() : step.outputName() + ".view.json";
            var file = knowledge.importBytes(project, name, "application/json", content.getBytes(StandardCharsets.UTF_8));
            return new FixedWorkService.Bound(file.id(), file.currentVersion(), file.name(), "FILE");
        }
        if ("document.render".equals(call.tool())) {
            if (!(args.get("document") instanceof Map<?, ?> document)) throw new IllegalArgumentException("文档输入必须是包含sections的JSON对象");
            var sections = json.convertValue(normalizeSections(document.get("sections")), SectionRequest[].class);
            if (sections == null || sections.length == 0 || sections.length > 100) throw new IllegalArgumentException("文档需要1至100个内容章节");
            for (var section : sections) if (section == null || section.heading() == null || section.heading().isBlank())
                throw new IllegalArgumentException("文档章节缺少标题");
            // The renderer consumes supplied sections; it must never draft or rewrite them through an agent.
            var title = Objects.toString(document.get("title"), "").strip();
            if (title.isBlank()) title = step.outputName().replaceFirst("(?i)\\.(pptx|docx|pdf|html)$", "");
            var format = String.valueOf(args.get("format"));
            var pptSkill = Set.of("pptx", "html_slides").contains(format.toLowerCase(Locale.ROOT))
                    ? Objects.toString(args.get("pptSkill"), "") : "";
            var output = deliverables.create(new CreateRequest(project, null, title,
                    Objects.toString(document.get("subtitle"), ""), format,
                    pptSkill, !Boolean.FALSE.equals(document.get("includeCitations")),
                    "IEEE", Arrays.asList(sections), "fixed",
                    document.get("presentationBrief") instanceof Map<?, ?> brief
                            ? (Map<String, Object>) brief : Map.of()));
            return new FixedWorkService.Bound(output.id(), output.currentVersion(), output.name(), "DELIVERABLE");
        }
        Object result;
        switch (call.tool()) {
            case "research.discover" -> {
                var response = worker.discoverResearchSources(required(args, "topic"), limit(args));
                var status = Objects.toString(response.get("status"), "");
                if (Set.of("unavailable", "failed").contains(status))
                    throw new IllegalStateException("联网搜索失败：" + Objects.toString(response.get("summary"), "搜索服务暂不可用"));
                if ("empty".equals(status))
                    throw new IllegalStateException("联网搜索已完成，但没有匹配来源；请调整检索范围或关键词后重试");
                if (!(response.get("sources") instanceof List<?> sources) || sources.isEmpty())
                    throw new IllegalStateException("搜索未返回来源；请检查搜索服务，不会把空结果当作调研完成");
                result = response;
            }
            case "research.fetch" -> result = fetch(required(args, "url"));
            case "research.collect" -> {
                var raw = args.get("sources");
                if (raw instanceof Map<?, ?> map) raw = map.get("sources");
                if (!(raw instanceof List<?> sources) || sources.isEmpty()) throw new IllegalArgumentException("采集输入需要非空sources列表");
                var collected = new ArrayList<Map<String, Object>>();
                var failures = new ArrayList<Map<String, Object>>();
                for (var source : sources.stream().limit(limit(args)).toList()) {
                    check.run();
                    var url = source instanceof Map<?, ?> map ? Objects.toString(map.get("url"), "") : Objects.toString(source, "");
                    try {
                        collected.add(fetch(url));
                    } catch (RuntimeException exception) {
                        // Cancellation must stop the run, not become a failed source.
                        check.run();
                        if (Thread.currentThread().isInterrupted()) throw exception;
                        failures.add(Map.of("url", url, "error",
                                Objects.toString(exception.getMessage(), "网页读取失败")));
                    }
                }
                if (collected.isEmpty()) throw new IllegalStateException("网页采集全部失败（" + failures.size()
                        + "个来源）；首个失败地址：" + failures.getFirst().get("url")
                        + "；原因：" + failures.getFirst().get("error"));
                result = Map.of("sources", collected, "failedSources", failures,
                        "status", failures.isEmpty() ? "complete" : "partial",
                        "summary", failures.isEmpty() ? "全部候选来源已读取"
                                : "部分候选来源未能读取；报告只能引用sources中的正文，并须披露failedSources及证据局限，不能把采集成功视为事实已核验");
            }
            default -> throw new IllegalArgumentException("未注册的固定执行工具");
        }
        check.run();
        var file = knowledge.importBytes(project, step.outputName().replaceFirst("(?i)\\.json$", "") + ".json",
                "application/json", json.writeValueAsString(result).getBytes(StandardCharsets.UTF_8));
        return new FixedWorkService.Bound(file.id(), file.currentVersion(), file.name(), "FILE");
    }
    private Map<String, Object> fetch(String url) {
        var response = worker.fetchResearchSource(url);
        if (Objects.toString(response.get("text"), "").isBlank()) throw new IllegalStateException("网页没有正文，不生成空快照");
        return response;
    }
    private Object normalizeSections(Object raw) {
        if (!(raw instanceof List<?> sections)) return raw;
        return sections.stream().map(item -> {
            if (!(item instanceof Map<?, ?> section)) return item;
            var normalized = new LinkedHashMap<String, Object>();
            section.forEach((key, value) -> normalized.put(String.valueOf(key), value));
            if (section.get("citations") instanceof List<?> citations) {
                normalized.put("citations", citations.stream().map(value -> {
                    if (!(value instanceof Map<?, ?> citation)) return value;
                    var ref = new LinkedHashMap<String, Object>();
                    for (var key : List.of("id", "resourceId", "sourceName", "text", "contentHash"))
                        if (citation.get(key) != null) ref.put(key, String.valueOf(citation.get(key)));
                    // External web citations have no internal resource version.
                    ref.put("version", citation.get("version") == null ? 0 : citation.get("version"));
                    ref.putIfAbsent("sourceName", Objects.toString(citation.get("title"), "未命名资料"));
                    if (!ref.containsKey("id") && citation.get("url") != null)
                        ref.put("id", String.valueOf(citation.get("url")));
                    var location = new LinkedHashMap<String, Object>();
                    if (citation.get("location") instanceof Map<?, ?> existing)
                        existing.forEach((key, v) -> location.put(String.valueOf(key), v));
                    for (var key : List.of("url", "publisher", "publishedAt"))
                        if (citation.get(key) != null) location.put(key, citation.get(key));
                    ref.put("location", location);
                    return ref;
                }).toList());
            }
            return normalized;
        }).toList();
    }
    private static String required(Map<String, Object> args, String name) {
        if (!(args.get(name) instanceof String value) || value.isBlank() || value.length() > 20000)
            throw new IllegalArgumentException("工具参数无效：" + name);
        return value.strip();
    }
    private static int limit(Map<String, Object> args) {
        int n = args.get("maxSources") instanceof Number value ? value.intValue() : 5;
        if (n < 3 || n > 20) throw new IllegalArgumentException("来源数量必须为3至20");
        return n;
    }
}
