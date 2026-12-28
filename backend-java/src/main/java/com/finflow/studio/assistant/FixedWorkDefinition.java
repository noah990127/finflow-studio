package com.finflow.studio.assistant;

import java.util.*;

/** Immutable linear implementation. References to earlier steps form an explicit dataflow. */
public record FixedWorkDefinition(String title, List<Step> steps, Map<String, Object> modelSnapshot,
                                  List<BusinessStage> businessStages, List<Result> results, String inputGuide, List<QualityCheck> checks,
                                  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) WorkflowUsage usage) {
    public FixedWorkDefinition(String title,List<Step> steps,Map<String,Object> modelSnapshot,List<BusinessStage> businessStages,List<Result> results,String inputGuide,List<QualityCheck> checks) {
        this(title, steps, modelSnapshot, businessStages, results, inputGuide, checks, null);
    }
    public FixedWorkDefinition(String title, List<Step> steps, Map<String,Object> modelSnapshot, List<BusinessStage> businessStages, List<Result> results, String inputGuide) {
        this(title, steps, modelSnapshot, businessStages, results, inputGuide, List.of());
    }
    public FixedWorkDefinition(String title, List<Step> steps, Map<String, Object> modelSnapshot, List<BusinessStage> businessStages, List<Result> results) {
        this(title,steps,modelSnapshot,businessStages,results,null);
    }
    public FixedWorkDefinition(String title, List<Step> steps, Map<String, Object> modelSnapshot, List<BusinessStage> businessStages) {
        this(title, steps, modelSnapshot, businessStages, List.of());
    }
    public FixedWorkDefinition(String title, List<Step> steps, Map<String, Object> modelSnapshot) {
        this(title, steps, modelSnapshot, List.of());
    }
    public FixedWorkDefinition {
        checks = checks == null ? List.of() : List.copyOf(checks);
        businessStages = businessStages == null ? List.of() : List.copyOf(businessStages);
        results = results == null ? List.of() : List.copyOf(results);
    }
    /** Stable display slots; contents still belong to their original resource and execution version. */
    public record QualityCheck(String stepId, String type, String path, String expected) { }
    public record Result(String stepId, String title, String scope) { }
    public record Outcome(String stepId, String role) { }
    public record BusinessStage(String id, String title, String goal, String acceptance,
                                List<String> stepIds, List<Outcome> outcomes, Boolean atomicBrowser) {
        public BusinessStage {
            // Historical JSON has no atomicBrowser field. Preserve its original semantics.
            atomicBrowser = Boolean.TRUE.equals(atomicBrowser);
        }
        public BusinessStage(String id,String title,String goal,String acceptance,List<String> stepIds,List<Outcome> outcomes) {
            this(id,title,goal,acceptance,stepIds,outcomes,false);
        }
    }
    public record Input(String alias, String resourceId, String stepId, String previousOutput) { }
    public record Step(String id, String title, String kind, String code, String outputName, List<Input> inputs) { }

    public void validate() {
        if (inputGuide != null && inputGuide.length() > 1000) throw new IllegalArgumentException("输入说明不能超过1000字符");
        if (title == null || title.isBlank() || title.length() > 120 || steps == null || steps.isEmpty() || steps.size() > 30)
            throw new IllegalArgumentException("实现需要名称和1至30个工序");
        var seen = new HashSet<String>();
        if (steps.stream().filter(Objects::nonNull).map(Step::code).filter(Objects::nonNull).mapToInt(String::length).sum() > 200000)
            throw new IllegalArgumentException("实现内容超过200000字符");
        var allIds = new HashSet<String>();
        for (var step : steps) {
            if (step == null || step.id() == null || !step.id().matches("[A-Za-z0-9_-]{1,80}") || !allIds.add(step.id()))
                throw new IllegalArgumentException("工序ID无效或重复");
        }
        for (var step : steps) {
            if (step.title() == null || step.title().isBlank() || step.title().length() > 120
                    || !Set.of("SQL", "PROMPT", "TOOL", "QUALITY").contains(Objects.toString(step.kind(), ""))
                    || step.code() == null || step.code().isBlank() || step.code().length() > 50000
                    || step.outputName() == null || !step.outputName().matches("[^/\\\\\\p{Cntrl}]{1,200}")
                    || step.inputs() == null || (!"TOOL".equals(step.kind()) && step.inputs().isEmpty()) || step.inputs().size() > 20)
                throw new IllegalArgumentException("工序必须包含固定SQL或提示词、输入和输出名称");
            if ("SQL".equals(step.kind()) && !step.code().strip().toLowerCase(Locale.ROOT).matches("(?s)^(select|with)\\b.*"))
                throw new IllegalArgumentException("SQL工序只允许固定只读查询，不允许动态生成或修复");
            var aliases = new HashSet<String>();
            for (var input : step.inputs()) {
                if (input == null || input.alias() == null || !input.alias().matches("[A-Za-z_][A-Za-z0-9_]{0,63}")
                        || !aliases.add(input.alias().toLowerCase(Locale.ROOT))) throw new IllegalArgumentException("输入别名无效或重复");
                boolean resource = present(input.resourceId()), upstream = present(input.stepId()), previous = present(input.previousOutput());
                if (previous) {
                    if (upstream || !resource || !allIds.contains(input.previousOutput()))
                        throw new IllegalArgumentException("历史产物输入需要有效工序和首轮资源ID");
                } else if (resource == upstream) throw new IllegalArgumentException("每个输入必须绑定一个资源或前序工序");
                if (upstream && !seen.contains(input.stepId())) throw new IllegalArgumentException("只能引用已声明的前序工序，不能循环引用");
            }
            if("QUALITY".equals(step.kind()))ArtifactQualityGate.validate(step,steps.stream().filter(s->seen.contains(s.id())).toList(),new tools.jackson.databind.ObjectMapper());
            if("TOOL".equals(step.kind())&&step.code().contains("\"document.model_view\"")){
                var mapper=new tools.jackson.databind.ObjectMapper();var call=FixedToolCall.parse(mapper,step);
                if("document.model_view".equals(call.tool())){
                    String modelAlias=Objects.toString(((Map<?,?>)call.arguments().get("model")).get("$input"));
                    String receiptAlias=Objects.toString(((Map<?,?>)call.arguments().get("receipt")).get("$input"));
                    var modelInput=step.inputs().stream().filter(i->i.alias().equals(modelAlias)).findFirst().orElseThrow();
                    var receiptInput=step.inputs().stream().filter(i->i.alias().equals(receiptAlias)).findFirst().orElseThrow();
                    var model=steps.stream().filter(s->seen.contains(s.id())&&s.id().equals(modelInput.stepId())).findFirst().orElseThrow(()->new IllegalArgumentException("结构化视图必须引用前序共享模型"));
                    var gate=steps.stream().filter(s->seen.contains(s.id())&&s.id().equals(receiptInput.stepId())).findFirst().orElseThrow(()->new IllegalArgumentException("结构化视图必须引用前序验收凭据"));
                    if(!"PROMPT".equals(model.kind())||!model.code().startsWith(EvidenceModel.MARKER+"\n")||!"QUALITY".equals(gate.kind())||gate.inputs().size()!=1||!model.id().equals(gate.inputs().getFirst().stepId())||!step.inputs().stream().filter(i->!i.alias().equals(modelAlias)&&!i.alias().equals(receiptAlias)).toList().equals(model.inputs()))
                        throw new IllegalArgumentException("结构化视图须引用同一模型的实际验收凭据及原始来源");
                }
            }
            seen.add(step.id());
        }
        if (checks.size() > 100) throw new IllegalArgumentException("最多配置100项成果检查");
        for (var check : checks) {
            if (check == null || !allIds.contains(check.stepId()) || !Set.of("NON_EMPTY", "TEXT_CONTAINS", "JSON_REQUIRED", "JSON_EQUALS").contains(Objects.toString(check.type(), "")))
                throw new IllegalArgumentException("成果检查需要有效步骤和检查类型");
            if (check.type().startsWith("JSON_") && (check.path() == null || !check.path().startsWith("/") || check.path().length() > 500 || check.path().matches(".*~(?![01]).*")))
                throw new IllegalArgumentException("JSON检查需要有效JSON Pointer路径");
            if (Set.of("TEXT_CONTAINS", "JSON_EQUALS").contains(check.type()) && (check.expected() == null || check.expected().isBlank() || check.expected().length() > 2000))
                throw new IllegalArgumentException("成果检查需要非空预期值（最多2000字符）");
        }
        validateBusinessStages();
        var resultIds = new HashSet<String>();
        if (results.size() > 30) throw new IllegalArgumentException("主要成果不能超过30项");
        for (var result : results) {
            if (result == null || !allIds.contains(result.stepId()) || !resultIds.add(result.stepId())
                    || result.title() == null || result.title().isBlank() || result.title().length() > 120
                    || !Set.of("CURRENT", "PER_RUN").contains(Objects.toString(result.scope(), "")))
                throw new IllegalArgumentException("成果需要有效且唯一的技术步骤、名称以及CURRENT或PER_RUN范围");
            if (businessStages.stream().flatMap(s -> s.outcomes().stream()).anyMatch(o -> o.stepId().equals(result.stepId()) && "INTERNAL".equals(o.role())))
                throw new IllegalArgumentException("内部技术产物不能作为主要成果展示");
        }
    }

    private void validateBusinessStages() {
        if (businessStages.isEmpty()) return; // Read and rerun historical definitions without inventing a grouping.
        if (businessStages.size() > 30) throw new IllegalArgumentException("业务工序不能超过30个");
        // An atomic browser group may be one segment of a mixed work. Compress
        // only contiguous stages that explicitly share the same browser step.
        var ids = new HashSet<String>();
        var orderedSteps = new ArrayList<String>();
        for (int stageIndex=0;stageIndex<businessStages.size();stageIndex++) {
            var stage=businessStages.get(stageIndex);
            if (stage == null || stage.id() == null || !stage.id().matches("[A-Za-z0-9_-]{1,80}") || !ids.add(stage.id())
                    || stage.title() == null || stage.title().isBlank() || stage.title().length() > 120
                    || stage.goal() == null || stage.goal().isBlank() || stage.goal().length() > 2000
                    || stage.acceptance() == null || stage.acceptance().isBlank() || stage.acceptance().length() > 2000
                    || stage.stepIds() == null || stage.stepIds().isEmpty() || stage.outcomes() == null)
                throw new IllegalArgumentException("业务工序需要唯一ID、名称、目标、验收说明、技术步骤和成果定义");
            boolean atomic=Boolean.TRUE.equals(stage.atomicBrowser());
            boolean previousAtomic=atomic && stageIndex>0 && sameAtomicStep(businessStages.get(stageIndex-1),stage);
            boolean nextAtomic=atomic && stageIndex+1<businessStages.size() && sameAtomicStep(stage,businessStages.get(stageIndex+1));
            if (atomic) {
                if (stage.stepIds().size()!=1 || !previousAtomic && !nextAtomic)
                    throw new IllegalArgumentException("共用浏览器执行的业务工序必须明确属于同一个连续原子浏览器步骤");
                var member=steps.stream().filter(step->step.id().equals(stage.stepIds().getFirst())).findFirst().orElseThrow(()->new IllegalArgumentException("共用浏览器工序缺少技术步骤"));
                try {
                    if (!"TOOL".equals(member.kind()) || !"browser.replay".equals(new tools.jackson.databind.ObjectMapper().readValue(member.code(),Map.class).get("tool"))) throw new IllegalArgumentException();
                } catch (RuntimeException invalid) { throw new IllegalArgumentException("共用业务工序仅支持固定浏览器执行"); }
            }
            if (!previousAtomic) orderedSteps.addAll(stage.stepIds());
            var outputs = new HashSet<String>();
            boolean primary = false;
            for (var outcome : stage.outcomes()) {
                if (outcome == null || !stage.stepIds().contains(outcome.stepId()) || !outputs.add(outcome.stepId())
                        || !Set.of("PRIMARY", "SUPPORTING", "INTERNAL").contains(Objects.toString(outcome.role(), "")))
                    throw new IllegalArgumentException("成果必须关联本工序的技术步骤，并声明有效且不重复的角色");
                primary |= "PRIMARY".equals(outcome.role());
            }
            if (atomic) {
                boolean last=!nextAtomic;
                if (last && !primary || !last && !stage.outcomes().isEmpty())
                    throw new IllegalArgumentException("共用浏览器执行只将实际交付成果关联至最后一道业务工序");
            } else if (!primary) throw new IllegalArgumentException("每道业务工序至少需要一个可检查的主要成果");
        }
        if (!orderedSteps.equals(steps.stream().map(Step::id).toList()))
            throw new IllegalArgumentException("业务工序必须按执行顺序完整且唯一地覆盖技术步骤，不允许遗漏、重复或交叉");
    }
    private static boolean sameAtomicStep(BusinessStage left,BusinessStage right) {
        return left!=null && right!=null && Boolean.TRUE.equals(left.atomicBrowser()) && Boolean.TRUE.equals(right.atomicBrowser())
                && Objects.equals(left.stepIds(),right.stepIds());
    }
    private static boolean present(String value) { return value != null && !value.isBlank(); }
}
