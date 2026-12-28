package com.finflow.studio.assistant;

import java.util.*;
import tools.jackson.databind.ObjectMapper;

/** Versioned, allowlisted functions; bindings replace values, never executable code. */
public record FixedToolCall(String tool, int version, Map<String, Object> arguments) {
    private record PendingInput(String alias) { }
    private static final Map<String, Set<String>> PARAMETERS = parameters();
    static Set<String> registered() { return PARAMETERS.keySet(); }
    private static Map<String,Set<String>> parameters() {
        var map = new LinkedHashMap<String,Set<String>>(Map.of(
            "presentation.render", Set.of("document"),
            "research.discover", Set.of("topic", "maxSources"),
            "research.fetch", Set.of("url"),
            "research.collect", Set.of("sources", "maxSources"),
            "browser.run", Set.of("script", "parameters"),
            "browser.replay", Set.of("sourceTask", "hash", "parameters", "attachments"),
            "document.render", Set.of("format", "pptSkill", "document"),
            "document.markdown", Set.of("content"),
            "document.model_view", Set.of("model","view","receipt"),
            "table.update", Set.of("input", "sheet", "keyColumn", "ownerColumn", "columns", "scope", "changes")));
        map.put("browser.guided",Set.of("slot","stage","url","goal","attachments","allowed_domains","form_values","download"));
        com.finflow.studio.business.BusinessComponents.ALL.forEach(c -> map.put(c.id(),c.parameters()));
        return Collections.unmodifiableMap(map);
    }

    public static FixedToolCall parse(ObjectMapper json, FixedWorkDefinition.Step step) {
        FixedToolCall call;
        try { call = json.readValue(step.code(), FixedToolCall.class); }
        catch (tools.jackson.core.JacksonException error) { throw new IllegalArgumentException("固定工具code必须是有效的工具调用JSON", error); }
        if (call == null || call.version != 1 || call.tool == null || !PARAMETERS.containsKey(call.tool) || call.arguments == null
                || !PARAMETERS.get(call.tool).containsAll(call.arguments.keySet()))
            throw new IllegalArgumentException("固定工具名称、版本或参数不受支持");
        var required = switch (call.tool) {
            case "research.discover" -> "topic";
            case "research.fetch" -> "url";
            case "research.collect" -> "sources";
            case "browser.guided" -> "slot";
            case "browser.run" -> "script";
            case "browser.replay" -> "sourceTask";
            case "table.update" -> "changes";
            case "document.markdown" -> "content";
            case "document.model_view" -> "model";
            default -> "document";
        };
        if (com.finflow.studio.business.BusinessComponents.find(call.tool()).isPresent()) required = null;
        if (required != null && !call.arguments.containsKey(required)) throw new IllegalArgumentException("固定工具缺少参数：" + required);
        if("table.update".equals(call.tool())) {
            for(var key:List.of("input","sheet","keyColumn","ownerColumn","columns","scope"))
                if(!call.arguments.containsKey(key) || containsBinding(call.arguments.get(key)))throw new IllegalArgumentException("台账写入范围必须固化："+key);
            if(step.inputs().stream().noneMatch(i -> i.alias().equals(call.arguments.get("input"))))throw new IllegalArgumentException("台账必须引用已声明输入");
        }
        if ("browser.guided".equals(call.tool)) {
            if (containsBinding(call.arguments) || !Objects.toString(call.arguments.get("slot"),"").matches("[a-f0-9-]{36}"))
                throw new IllegalArgumentException("网页操作需要固定的业务范围");
            if (call.arguments.containsKey("download")) string(call.arguments.get("download"), "download", 200);
            string(call.arguments.get("stage"),"stage",160);
            string(call.arguments.get("goal"),"goal",2000);
            BrowserAuthorizationService.requestedDomains(call.arguments);
            if(!new HashSet<>(attachmentBindings(call.arguments).values()).equals(new HashSet<>(step.inputs().stream().map(FixedWorkDefinition.Input::alias).toList())))
                throw new IllegalArgumentException("网页操作资料绑定不完整");
        }
        if ("browser.run".equals(call.tool)) {
            if (!(call.arguments.get("script") instanceof Map<?, ?> script) || containsBinding(script))
                throw new IllegalArgumentException("浏览器脚本必须固化，不允许用输入替换操作逻辑");
            if (!call.arguments.containsKey("parameters")) throw new IllegalArgumentException("浏览器执行缺少parameters");
        }
        if ("browser.replay".equals(call.tool)) {
            if (!(call.arguments.get("sourceTask") instanceof String id) || !id.matches("[a-f0-9-]{36}")
                    || !(call.arguments.get("hash") instanceof String hash) || !hash.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("浏览器重放必须绑定固定任务和实现校验值");
            if (call.arguments.containsKey("attachments")) {
                var map=attachmentBindings(call.arguments);
                var inputAliases=step.inputs().stream().map(FixedWorkDefinition.Input::alias).toList();
                if (!inputAliases.containsAll(map.values())) throw new IllegalArgumentException("浏览器附件必须绑定已声明的文件输入");
            }
        }
        if ("document.render".equals(call.tool) && !Set.of("pptx", "docx", "pdf", "html_slides").contains(Objects.toString(call.arguments.get("format"), "")))
            throw new IllegalArgumentException("文档格式必须固定为pptx、docx、pdf或html_slides");
        if ("document.model_view".equals(call.tool) && (!(call.arguments.get("model") instanceof Map<?,?> model)
                || !model.keySet().equals(Set.of("$input","as")) || !"json".equals(model.get("as"))
                || !(call.arguments.get("receipt") instanceof Map<?,?> receipt)||!receipt.keySet().equals(Set.of("$input","as"))||!"json".equals(receipt.get("as"))||Objects.equals(receipt.get("$input"),model.get("$input"))
                || !EvidenceModel.VIEWS.contains(Objects.toString(call.arguments.get("view"),""))))
            throw new IllegalArgumentException("结构化视图必须绑定完整前序模型及固定视图类型");
        com.finflow.studio.business.BusinessComponents.find(call.tool()).ifPresent(component -> {
            if (!call.arguments.keySet().equals(component.parameters())) throw new IllegalArgumentException("业务组件参数不完整或包含未知字段");
            for (var name : component.fixedParameters()) if (containsBinding(call.arguments.get(name))) throw new IllegalArgumentException("业务目标与规则必须固化：" + name);
            for (var name : component.fixedParameters()) if (!Set.of("schema","rules","categories").contains(name)) string(call.arguments.get(name),name,200);
        });
        var aliases = new HashSet<String>();
        step.inputs().forEach(i -> aliases.add(i.alias()));
        if ("object.merge_file".equals(call.tool()) && (!aliases.equals(Set.of("current","source","delta"))
                || step.inputs().stream().noneMatch(i->"source".equals(i.alias()) && i.resourceId()!=null && !i.resourceId().isBlank())))
            throw new IllegalArgumentException("更新台账需要原始资料、当前台账和变更清单");
        validateBindings(call.arguments, aliases);
        @SuppressWarnings("unchecked")
        var pending = (Map<String, Object>) bind(call.arguments, Map.of(), json, true);
        call.validateArguments(pending);
        return call;
    }

    private static void validateBindings(Object value, Set<String> aliases) {
        if (value instanceof Map<?, ?> map) {
            if (map.containsKey("$input")) {
                if (!Set.of("$input", "as", "path").containsAll(map.keySet()) || !aliases.contains(map.get("$input"))
                        || !Set.of("text", "json").contains(Objects.toString(map.get("as"), "text")))
                    throw new IllegalArgumentException("无效输入绑定；仅允许声明的别名及text/json格式");
                if (map.containsKey("path") && (!(map.get("path") instanceof String path)
                        || !path.matches("(?:/(?:[^~/]|~[01])*)*") || !"json".equals(map.get("as"))))
                    throw new IllegalArgumentException("字段绑定path必须是JSON Pointer，且as必须为json，例如/topic");
            } else map.values().forEach(v -> validateBindings(v, aliases));
        } else if (value instanceof List<?> list) list.forEach(v -> validateBindings(v, aliases));
    }

    private static boolean containsBinding(Object value) {
        if (value instanceof Map<?, ?> map) return map.containsKey("$input") || map.values().stream().anyMatch(FixedToolCall::containsBinding);
        return value instanceof List<?> list && list.stream().anyMatch(FixedToolCall::containsBinding);
    }

    public static Object bind(Object value, Map<String, String> inputs, ObjectMapper json) {
        return bind(value, inputs, json, false);
    }

    public static Object bind(Object value, Map<String, String> inputs, ObjectMapper json, boolean partial) {
        if (value instanceof Map<?, ?> map) {
            if (map.containsKey("$input")) {
                var text = inputs.get(String.valueOf(map.get("$input")));
                if (text == null && partial) return new PendingInput(String.valueOf(map.get("$input")));
                if (text == null) throw new IllegalArgumentException("缺少固定工具输入：" + map.get("$input"));
                try {
                    if (map.containsKey("path")) {
                        var selected = json.readTree(text).at(String.valueOf(map.get("path")));
                        if (selected.isMissingNode() || selected.isNull())
                            throw new IllegalArgumentException("输入 " + map.get("$input") + " 缺少字段：" + map.get("path"));
                        return json.convertValue(selected, Object.class);
                    }
                    return "json".equals(map.get("as")) ? json.readValue(text, Object.class) : text;
                } catch (tools.jackson.core.JacksonException error) {
                    throw new IllegalArgumentException("输入 " + map.get("$input") + " 不是有效JSON，请检查参数文件格式", error);
                }
            }
            var result = new LinkedHashMap<String, Object>();
            map.forEach((k, v) -> result.put(String.valueOf(k), bind(v, inputs, json, partial)));
            return result;
        }
        if (value instanceof List<?> list) return list.stream().map(v -> bind(v, inputs, json, partial)).toList();
        return value;
    }

    static Map<String,String> attachmentBindings(Map<String,Object> arguments) {
        if (!arguments.containsKey("attachments")) return Map.of();
        if (!(arguments.get("attachments") instanceof Map<?,?> values) || values.isEmpty() || values.size()>10)
            throw new IllegalArgumentException("浏览器附件绑定必须是1至10项别名到文件输入的映射");
        var result=new LinkedHashMap<String,String>();var seen=new HashSet<String>();
        values.forEach((key,value)->{
            if (!(key instanceof String alias) || !alias.matches("[A-Za-z][A-Za-z0-9_-]{0,39}") || !(value instanceof String input) || !input.matches("[A-Za-z0-9_-]{1,80}") || !seen.add(input))
                throw new IllegalArgumentException("浏览器附件只能引用准确的、不同的文件输入");
            result.put(alias,input);
        });
        return result;
    }
    public void validateArguments(Map<String, Object> args) {
        switch (tool) {
            case ProjectReport.LOAD, ProjectReport.RISK -> {
                if(!binding(args.get("data")) && !(args.get("data") instanceof Map<?,?>))
                    throw new IllegalArgumentException("项目报告 data 必须是对象或绑定 JSON 输入");
            }
            case "document.markdown" -> { if (!binding(args.get("content"))) string(args.get("content"),"content",500000); }
            case "document.model_view" -> {
                if(!EvidenceModel.VIEWS.contains(Objects.toString(args.get("view"),"")))throw new IllegalArgumentException("结构化成果视图必须固定");
                if(!binding(args.get("model"))&&!(args.get("model") instanceof Map<?,?>)||!binding(args.get("receipt"))&&!(args.get("receipt") instanceof Map<?,?>))throw new IllegalArgumentException("结构化成果需要已绑定模型及验收凭据");
            }
            case "presentation.render" -> {
                if (!binding(args.get("document"))) {
                    if (!(args.get("document") instanceof Map<?,?> document)
                            || !Objects.toString(document.get("version"), "").equals("1")
                            || !Set.of("tasks","chart","markdown","mermaid","html","heatmap","table").contains(document.get("type")))
                        throw new IllegalArgumentException("成果视图需要version=1及受支持的type");
                    string(document.get("title"), "title", 200);
                    PresentationDocument.validate(document);
                    if (Set.of("markdown","mermaid","html").contains(document.get("type"))) string(document.get("content"), "content", 500000);
                    if ("tasks".equals(document.get("type")) && (!(document.get("tasks") instanceof List<?> tasks) || tasks.size()>5000))
                        throw new IllegalArgumentException("任务视图需要最多5000项任务");
                    if ("chart".equals(document.get("type")) && !(document.get("chart") instanceof Map<?,?>)) throw new IllegalArgumentException("图表视图缺少chart");
                }
            }
            case "table.update" -> {
                for(var key:List.of("input","sheet","keyColumn","ownerColumn"))string(args.get(key),key,100);
                if(!Set.of("OWN","ALL").contains(args.get("scope")))throw new IllegalArgumentException("台账范围必须是OWN或ALL");
                if(!(args.get("columns") instanceof List<?> columns) || columns.isEmpty() || columns.size()>30 || columns.stream().anyMatch(c -> !(c instanceof String)))throw new IllegalArgumentException("台账可写列无效");
                if(!binding(args.get("changes"))) {
                    if(!(args.get("changes") instanceof List<?> changes) || changes.size()>100)throw new IllegalArgumentException("变更必须是最多100项的数组");
                    for(var value:changes) {
                        if(!(value instanceof Map<?,?> change) || !Set.of("id","values").containsAll(change.keySet()) || !(change.get("id") instanceof String id) || id.length()>100 || !(change.get("values") instanceof Map<?,?> values) || values.isEmpty() || values.size()>30)
                            throw new IllegalArgumentException("变更需要id及values");
                        if(!columns.containsAll(values.keySet()) || values.values().stream().anyMatch(v -> !(v instanceof String s) || s.length()>30000))throw new IllegalArgumentException("变更字段越界或内容不是有效文本");
                    }
                }
            }
            case "browser.replay" -> {
                if (!binding(args.get("parameters"))) {
                    if (!(args.get("parameters") instanceof Map<?, ?> map) || map.size() > 100)
                        throw new IllegalArgumentException("浏览器输入必须为JSON对象，最多100项");
                    for (var value : map.values()) if (!binding(value) && (!(value instanceof String text) || text.length() > 10000))
                        throw new IllegalArgumentException("浏览器输入值必须为不超过10000字符的字符串");
                }
            }
            case "research.discover" -> {
                var topic = args.get("topic");
                if (!binding(topic)) {
                    string(topic, "topic", 500);
                    if (((String) topic).strip().startsWith("{") || ((String) topic).strip().startsWith("["))
                        throw new IllegalArgumentException("topic不能使用整份JSON参数，请用path绑定具体检索字段，例如/topic");
                }
            }
            case "research.fetch" -> { if (!binding(args.get("url"))) url(args.get("url")); }
            case "research.collect" -> {
                var sources = args.get("sources");
                if (!binding(sources)) {
                    if (sources instanceof Map<?, ?> map) sources = map.get("sources");
                    if (!binding(sources)) {
                        if (!(sources instanceof List<?> list) || list.isEmpty()) throw new IllegalArgumentException("sources必须是非空来源数组或包含sources的对象");
                        for (var source : list) {
                            var value = source instanceof Map<?, ?> map && !binding(source) ? map.get("url") : source;
                            if (!binding(value)) url(value);
                        }
                    }
                }
            }
            case "document.render" -> {
                var format = Objects.toString(args.get("format"), "");
                var skill = args.get("pptSkill");
                if (skill != null && !binding(skill)) {
                    if (!(skill instanceof String)) throw new IllegalArgumentException("pptSkill必须为字符串");
                    if (!((String) skill).isBlank() && !com.finflow.studio.deliverable.DeliverableService.formatSupportsSkill(format, (String) skill))
                        throw new IllegalArgumentException("输出格式与模板不兼容：" + format + " / " + skill);
                }
                var doc = args.get("document");
                if (!binding(doc)) {
                    if (!(doc instanceof Map<?, ?> map)) throw new IllegalArgumentException("document必须为JSON对象");
                    for (var key : List.of("title", "subtitle")) optionalType(map, key, String.class);
                    optionalType(map, "includeCitations", Boolean.class);
                    optionalType(map, "presentationBrief", Map.class);
                    var sections = map.get("sections");
                    if (!binding(sections)) {
                        if (!(sections instanceof List<?> list) || list.isEmpty() || list.size() > 100)
                            throw new IllegalArgumentException("sections需要1至100个章节");
                        for (var section : list) if (!binding(section)) {
                            if (!(section instanceof Map<?, ?> s)) throw new IllegalArgumentException("章节必须为对象");
                            if (!binding(s.get("heading"))) string(s.get("heading"), "heading", Integer.MAX_VALUE);
                            for (var key : List.of("paragraphs", "bullets", "refIds")) {
                                optionalType(s, key, List.class);
                                if (s.get(key) instanceof List<?> values) for (var value : values)
                                    if (!binding(value) && !(value instanceof String)) throw new IllegalArgumentException(key + "的元素必须为字符串");
                            }
                            for (var key : List.of("chapter", "coreMessage", "layout")) optionalType(s,key,String.class);
                            for (var key : List.of("chart", "visual")) optionalType(s,key,Map.class);
                        }
                    }
                }
            }
            case "browser.run" -> {
                if (!binding(args.get("parameters")) && !(args.get("parameters") instanceof Map<?, ?>))
                    throw new IllegalArgumentException("浏览器parameters必须为JSON对象");
                if (args.get("parameters") instanceof Map<?, ?> parameters) {
                    if (parameters.size() > 30) throw new IllegalArgumentException("浏览器parameters最多30项");
                    for (var value : parameters.values()) if (!binding(value) && (!(value instanceof String text) || text.length() > 2000))
                        throw new IllegalArgumentException("浏览器参数值必须为不超过2000字符的字符串");
                }
            }
            default -> { }
        }
        if (args.containsKey("maxSources") && !binding(args.get("maxSources"))) {
            var n = args.get("maxSources");
            if (!(n instanceof Number number) || number.doubleValue() != number.intValue() || number.intValue() < 3 || number.intValue() > 20)
                throw new IllegalArgumentException("maxSources必须为3至20的整数，不能是字符串或小数");
        }
    }

    private static boolean binding(Object value) { return value instanceof PendingInput; }
    private static void optionalType(Map<?, ?> values, String key, Class<?> type) {
        var value=values.get(key);
        if (value != null && !binding(value) && !type.isInstance(value))
            throw new IllegalArgumentException(key + "类型必须为" + type.getSimpleName());
    }
    private static void string(Object value, String name, int max) {
        if (!(value instanceof String text) || text.isBlank() || text.codePointCount(0, text.length()) > max)
            throw new IllegalArgumentException(name + "必须为非空字符串，最多" + max + "字符");
    }
    private static void url(Object value) {
        string(value, "url", 20000);
        try {
            var uri = java.net.URI.create((String) value);
            if (!Set.of("http", "https").contains(Objects.toString(uri.getScheme(), "")) || uri.getHost() == null) throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) { throw new IllegalArgumentException("url必须为有效的http/https网址"); }
    }
}
