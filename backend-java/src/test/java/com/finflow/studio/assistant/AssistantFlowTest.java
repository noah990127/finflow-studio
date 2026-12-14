package com.finflow.studio.assistant;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.finflow.studio.assistant.AssistantModels.PlanStep;
import com.finflow.studio.assistant.AssistantModels.RiskLevel;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.workflow.WorkflowDefinitionService;
import com.finflow.studio.workflow.WorkflowModels.ExecutionMode;
import com.finflow.studio.workflow.WorkflowModels.NodeDefinition;
import com.finflow.studio.workflow.WorkflowModels.NodeType;
import com.finflow.studio.workflow.WorkflowModels.SaveRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;
import java.util.List;
import java.util.LinkedHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:finflow-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=false",
        "finflow.ai.enabled=false",
        "finflow.worker.base-url=http://127.0.0.1:1"
})
@AutoConfigureMockMvc
class AssistantFlowTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    AssistantExecutionService execution;

    @Autowired
    ProjectService projects;

    @Autowired
    WorkflowDefinitionService workflows;


    @Test void retryingTheSameMessageReturnsTheOriginalPlanAndNeverAddsAnotherUserMessage() throws Exception {
        var project=json(postJson("/api/projects",Map.of("name","请求去重验证","description",""))).get("id").asText();
        var session=json(postJson("/api/projects/"+project+"/assistant/sessions",Map.of("title","去重"))).get("id").asText();
        var body=Map.of("projectId",project,"text","根据当前项目创建一条分析工作流","page","project-home","executionMode","APPROVAL","requestId",java.util.UUID.randomUUID().toString());
        var path="/api/assistant/sessions/"+session+"/messages";
        var first=json(postJson(path,body));var second=json(postJson(path,body));assertThat(second).isEqualTo(first);
        var messages=json(mockMvc.perform(get(path)).andReturn().getResponse().getContentAsString());
        assertThat(java.util.stream.StreamSupport.stream(messages.spliterator(),false).filter(m->m.get("role").asText().equals("USER")).count()).isEqualTo(1);
        var changed=new java.util.HashMap<String,Object>(body);changed.put("text","这是另一个需求");
        mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(changed))).andExpect(status().isBadRequest());
    }
    @Test
    void aReadyWorkflowEditCompletesWithoutWaitingForAnotherModelTurn() {
        var effects = Map.<String, Object>of("workflow", Map.of(
                "name", "未来两个月活动工作流",
                "status", "READY",
                "currentVersion", 3,
                "nodes", List.of(Map.of("id", "source"), Map.of("id", "analysis"), Map.of("id", "output")),
                "edges", List.of(Map.of("source", "source", "target", "analysis"),
                        Map.of("source", "analysis", "target", "output"))));

        assertThat(execution.deterministicWorkflowCompletion(
                "workflow.edit", "把刚刚的沉淀为可复用的工作流", effects))
                .contains("已创建并验证可复用工作流")
                .contains("3 个步骤和 2 条连线");
        assertThat(execution.deterministicWorkflowCompletion(
                "workflow.edit", "编辑并运行工作流", effects)).isNull();
        assertThat(execution.deterministicWorkflowCompletion(
                "workflow.prepare", "运行这个可复用工作流并写个PPT", effects)).isNull();
        assertThat(execution.deterministicWorkflowCompletion(
                "workflow.prepare", "只创建可复用工作流，不要运行", effects))
                .contains("已创建并验证可复用工作流");
        assertThat(execution.deterministicWorkflowCompletion(
                "workflow.prepare", "把这项工作做成可复用流程，最后生成HTML和PPT", effects)).isNull();
    }

    @Test
    void aSuccessfulWorkflowRunCompletesForTheFormatsRequestedByTheTool() {
        var project = projects.create("工作流完成判定", "测试");
        var workflow = workflows.create(project.id(), new SaveRequest(
                "福田活动调研工作流", "测试", List.of(
                new NodeDefinition("control", NodeType.CONTROL, "准备", 0, 0, Map.of())),
                List.of(), ExecutionMode.MANUAL, null, null));
        var step = step("workflow.run", Map.of("workflow_id", workflow.id(),
                "goal", "调研福田今晚活动并写个PPT", "output_formats", List.of("PPTX")));
        var effects = Map.<String, Object>of(
                "workflowRunStatus", "SUCCEEDED", "workflowId", workflow.id(),
                "deliverables", List.of(Map.of("id", "deck-1", "name", "福田今晚活动指南", "format", "pptx")));

        assertThat(execution.deterministicWorkflowRunCompletion(step,
                "调研福田今晚活动并写个PPT", effects))
                .contains("已运行并验证工作流")
                .contains("福田今晚活动指南");

        var repeated = execution.completedWorkflowRunObservation("workflow.run", step.arguments(),
                "调研福田今晚活动并写个PPT", effects);
        assertThat(repeated).containsEntry("success", true).containsEntry("taskComplete", true);
        assertThat(repeated.get("result")).isEqualTo("相同工作流已经成功完成，已跳过重复运行");

        var htmlStep = step("workflow.run", Map.of("workflow_id", workflow.id(),
                "goal", "同时生成网页报告", "output_formats", List.of("HTML_SLIDES")));
        assertThat(execution.deterministicWorkflowRunCompletion(htmlStep,
                "同时生成网页报告", effects)).isNull();
    }

    @Test
    void toolObservationsAreBoundedButKeepIdentifiers() {
        var longText = "资料正文".repeat(1000);
        var output = execution.observationOutput(Map.of(), Map.of(
                "resource", Map.of("id", "resource-1", "content", longText),
                "citations", java.util.stream.IntStream.range(0, 30)
                        .mapToObj(index -> Map.of("id", "ref-" + index, "excerpt", longText)).toList()));

        assertThat(output.toString()).contains("resource-1", "ref-0", "完整内容保留在工作区")
                .hasSizeLessThan(25_000);
    }

    @Test
    void unavailablePlannerCannotSubstituteConfigurationForRequestedDeliverable() throws Exception {
        var project=projects.create("不可用时的成果请求","").id();
        var session=json(postJson("/api/projects/"+project+"/assistant/sessions",Map.of("title","需要实际成果")));
        mockMvc.perform(post("/api/assistant/sessions/"+session.get("id").asText()+"/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("projectId",project,
                        "text","根据当前收入字段创建一条数据清理工作流，并生成 PPT 汇报","page","workflow",
                        "selection",Map.of("type","dataset_columns","resourceId","dataset-1","range",List.of("收入")),
                        "clientContextVersion",3))))
                .andExpect(status().isConflict());
    }

    @Test
    void modifyingPlanRequiresAValidConfirmation() throws Exception {
        var project = json(postJson("/api/projects", Map.of(
                "name", "测试项目",
                "description", "助手闭环测试"
        )));
        var session = json(postJson("/api/projects/" + project.get("id").asText() + "/assistant/sessions",
                Map.of("title", "测试会话")));
        var response = json(postJson("/api/assistant/sessions/" + session.get("id").asText() + "/messages",
                Map.of(
                        "projectId", project.get("id").asText(),
                        "text", "根据当前收入字段创建一条数据清理工作流，配置 PPT 汇报，暂不运行",
                        "page", "workflow",
                        "selection", Map.of(
                                "type", "dataset_columns",
                                "resourceId", "dataset-1",
                                "range", new String[]{"收入"}
                        ),
                        "clientContextVersion", 3
                )));

        var plan = response.get("plan");
        assertThat(plan.get("status").asText()).isEqualTo("WAITING_CONFIRMATION");
        assertThat(plan.get("steps")).anySatisfy(step ->
                assertThat(step.get("requiresConfirmation").asBoolean()).isTrue());

        var confirmBody = Map.of(
                "planVersion", plan.get("version").asInt(),
                "planHash", plan.get("planHash").asText(),
                "idempotencyKey", "test-key-1",
                "expectedResourceVersions", Map.of("dataset-1", 3)
        );
        var run = json(postJson("/api/assistant/plans/" + plan.get("id").asText() + "/confirm", confirmBody));
        assertThat(run.get("id").asText()).isNotBlank();
    }

    @Test
    void exposesSearchableToolCatalogWithRiskAndConfirmationPolicy() throws Exception {
        var tools = json(mockMvc.perform(post("/api/assistant/tools/search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(Map.of("query", "workflow"))))
                .andExpect(status().is2xxSuccessful())
                .andReturn()
                .getResponse()
                .getContentAsString());

        assertThat(tools).anySatisfy(tool -> {
            assertThat(tool.get("id").asText()).isEqualTo("workflow.run");
            assertThat(tool.get("risk").asText()).isEqualTo("CREATE_VERSION");
            assertThat(tool.get("requiresConfirmation").asBoolean()).isTrue();
        });
    }

    @Test
    void planningPublishesAgentActivityEvents() throws Exception {
        var project = json(postJson("/api/projects", Map.of(
                "name", "事件流测试",
                "description", "验证 Agent 活动流"
        )));
        var session = json(postJson("/api/projects/" + project.get("id").asText() + "/assistant/sessions",
                Map.of("title", "事件流")));
        json(postJson("/api/assistant/sessions/" + session.get("id").asText() + "/messages",
                Map.of("projectId", project.get("id").asText(), "text", "打开项目概览", "page", "project-home", "clientContextVersion", 1)));

        var history = json(mockMvc.perform(get("/api/assistant/sessions/" + session.get("id").asText() + "/event-history"))
                .andExpect(status().is2xxSuccessful())
                .andReturn()
                .getResponse()
                .getContentAsString());
        assertThat(history).anySatisfy(event -> assertThat(event.get("type").asText()).isEqualTo("agent.thinking_summary"));
        assertThat(history).anySatisfy(event -> assertThat(event.get("type").asText()).isEqualTo("agent.plan_updated"));
    }

    @Test
    void autoModeRunsWriteToolsWithoutConfirmationAndKeepsConversationHistory() throws Exception {
        var project = json(postJson("/api/projects", Map.of(
                "name", "Auto Agent 测试", "description", "验证自动执行和历史记录")));
        var session = json(postJson("/api/projects/" + project.get("id").asText() + "/assistant/sessions",
                Map.of("title", "Auto 会话")));

        var response = json(postJson("/api/assistant/sessions/" + session.get("id").asText() + "/messages",
                Map.of("projectId", project.get("id").asText(), "text", "根据当前项目创建一条分析工作流", "page", "project-home",
                        "clientContextVersion", 1, "executionMode", "AUTO")));

        assertThat(response.get("run").isNull()).isFalse();
        assertThat(response.get("plan").get("status").asText()).isEqualTo("PLAN_READY");
        assertThat(response.get("plan").get("steps")).allSatisfy(step ->
                assertThat(step.get("requiresConfirmation").asBoolean()).isFalse());

        var messages = json(mockMvc.perform(get("/api/assistant/sessions/" + session.get("id").asText() + "/messages"))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString());
        assertThat(messages).extracting(item -> item.get("role").asText())
                .containsSequence("USER", "ASSISTANT");
    }

    @Test
    void listsGlobalConversationSessionsForHistorySwitching() throws Exception {
        var project = json(postJson("/api/projects", Map.of(
                "name", "会话切换测试", "description", "验证历史会话列表")));
        var projectId = project.get("id").asText();
        var first = json(postJson("/api/projects/" + projectId + "/assistant/sessions", Map.of("title", "第一段对话")));
        var second = json(postJson("/api/projects/" + projectId + "/assistant/sessions", Map.of("title", "第二段对话")));

        var sessions = json(mockMvc.perform(get("/api/assistant/sessions"))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString());

        assertThat(sessions).extracting(item -> item.get("id").asText())
                .startsWith(second.get("id").asText(), first.get("id").asText());
    }

    @Test
    void reusesTheSameConversationWithTheCurrentlyVisibleProjectContext() throws Exception {
        var firstProject = json(postJson("/api/projects", Map.of("name", "项目甲", "description", "")));
        var secondProject = json(postJson("/api/projects", Map.of("name", "项目乙", "description", "")));
        var session = json(postJson("/api/projects/" + firstProject.get("id").asText() + "/assistant/sessions",
                Map.of("title", "项目甲对话")));

        mockMvc.perform(post("/api/assistant/sessions/" + session.get("id").asText() + "/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(Map.of(
                                "projectId", secondProject.get("id").asText(),
                                "text", "在项目乙中新建文件", "page", "project-home"))))
                .andExpect(status().is2xxSuccessful());

        var updatedSession = json(mockMvc.perform(get("/api/assistant/sessions/" + session.get("id").asText()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(updatedSession.get("projectId").asText()).isEqualTo(secondProject.get("id").asText());

        var messages = json(mockMvc.perform(get("/api/assistant/sessions/" + session.get("id").asText() + "/messages"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(messages).extracting(item -> item.get("role").asText()).contains("USER", "ASSISTANT");
    }

    @Test
    void workspaceToolsCreateReadAndRunRealResources() {
        var project = projects.create("Agent 工具场景", "验证工作区与工作流工具真实执行");
        var effects = new LinkedHashMap<String, Object>();

        var folderResult = execution.executeStep(step("folder.create", Map.of(
                "project_id", project.id(), "group", "knowledge", "name", "战略资料")), effects);
        assertThat(folderResult).contains("已创建目录");
        var folderId = effects.get("folderId").toString();

        var uploadResult = execution.executeStep(step("resource.upload", Map.of(
                "project_id", project.id(), "folder_id", folderId, "file_name", "strategy-notes.md",
                "media_type", "text/markdown", "content", "2026 strategy and operating evidence")), effects);
        assertThat(uploadResult).contains("已上传");
        var resourceId = effects.get("resourceId").toString();

        var readResult = execution.executeStep(step("resource.read", Map.of(
                "project_id", project.id(), "resource_id", resourceId)), effects);
        assertThat(readResult).contains("已读取资源");
        var resource = (Map<?, ?>) effects.get("resource");
        assertThat(resource.get("content").toString()).contains("operating evidence");

        var workflow = workflows.create(project.id(), new SaveRequest(
                "Agent 可执行工作流", "真实运行检查",
                List.of(new NodeDefinition("control_1", NodeType.CONTROL, "准备成果", 120, 120, Map.of())),
                List.of(), ExecutionMode.MANUAL, null, null));
        effects.put("workflowId", workflow.id());

        var runResult = execution.executeStep(step("workflow.run", Map.of(
                "project_id", project.id(), "workflow_id", "${workflow.prepare.workflow_id}")), effects);
        assertThat(runResult).isEqualTo("工作流已启动，正在按节点执行");
        assertThat(effects).containsKeys("workflowRunId", "workflowRunStatus");

        var outputArguments = Map.<String, Object>of(
                "project_id", project.id(), "goal", "生成网页摘要", "output_formats", List.of("HTML_SLIDES"));
        execution.executeStep(step("workflow.add_outputs", outputArguments), effects);
        var duplicateResult = execution.executeStep(step("workflow.add_outputs", outputArguments), effects);
        assertThat(duplicateResult).contains("已经在工作流中");
        assertThat(workflows.get(workflow.id()).nodes().stream()
                .filter(node -> node.type() == NodeType.DELIVERABLE)).hasSize(1);

        var prepareEffects = new LinkedHashMap<String, Object>();
        execution.executeStep(step("workflow.prepare", Map.of(
                "project_id", project.id(), "name", "月度经营分析", "goal", "分析资料并输出12页PPT和HTML网页报告")), prepareEffects);
        var prepared = workflows.get(prepareEffects.get("workflowId").toString());
        assertThat(prepared.name()).isEqualTo("月度经营分析");
        assertThat(prepared.description()).isEqualTo("分析资料并输出12页PPT和HTML网页报告");
        var outputNodes = prepared.nodes().stream()
                .filter(node -> node.type() == NodeType.DELIVERABLE)
                .toList();
        assertThat(outputNodes).hasSize(2);
        assertThat(outputNodes).allSatisfy(node -> assertThat(node.config())
                .containsKeys("generationPrompt", "format", "includeCitations", "citationStyle", "pptSkill")
                .doesNotContainKeys("title", "subtitle", "heading", "targetAudience", "lengthHint")
                .containsEntry("includeCitations", true)
                .containsEntry("citationStyle", "IEEE"));
        assertThat(outputNodes.stream()
                .map(node -> node.config().get("format").toString()))
                .containsExactlyInAnyOrder("PPTX", "HTML_SLIDES");

        var disposable = workflows.create(project.id(), new SaveRequest(
                "待删除工作流", "验证 Agent 删除工具", List.of(), List.of()));
        var deleteResult = execution.executeStep(step("workflow.delete", Map.of(
                "project_id", project.id(), "workflow_id", disposable.id())), effects);
        assertThat(deleteResult).isEqualTo("已删除工作流“待删除工作流”");
        assertThat(workflows.list(project.id())).noneMatch(item -> item.id().equals(disposable.id()));
    }

    @Test
    void preparesExecutableWebResearchWhenTheProjectHasNoSources() {
        var project = projects.create("空项目研究", "验证 Agent 创建的查找节点真的联网");
        var effects = new LinkedHashMap<String, Object>();

        execution.executeStep(step("workflow.prepare", Map.of(
                "project_id", project.id(),
                "name", "事件舆情分析",
                "goal", "调研近期事件的时间线与舆论变化，生成带来源的PPT",
                "output_formats", List.of("PPTX"))), effects);

        var workflow = workflows.get(effects.get("workflowId").toString());
        assertThat(workflow.nodes()).filteredOn(node -> node.type() == NodeType.REF_SEARCH)
                .singleElement().satisfies(node -> assertThat(node.config())
                        .containsEntry("includeWeb", true)
                        .containsEntry("limit", 5)
                        .doesNotContainKey("maxSources"));
        assertThat(workflow.edges()).anySatisfy(edge -> assertThat(edge.target())
                .startsWith("analysis_"));
    }

    @Test
    void compilesADeepAgentWorkflowSpecInsteadOfUsingTheFixedThreeNodeSkeleton() {
        var project = projects.create("动态舆情分析", "验证模型规划工作流");
        var effects = new LinkedHashMap<String, Object>();
        var nodes = List.of(
                Map.of("key", "official", "type", "REF_SEARCH", "name", "核验官方信息",
                        "purpose", "获取公告和官方回应", "config", Map.of(
                                "query", "目标事件 官方公告 回应", "includeWeb", true, "limit", 6),
                        "depends_on", List.of()),
                Map.of("key", "media", "type", "REF_SEARCH", "name", "观察媒体讨论",
                        "purpose", "获取主流媒体和行业讨论", "config", Map.of(
                                "query", "目标事件 媒体报道 舆论", "includeWeb", true, "limit", 6),
                        "depends_on", List.of()),
                Map.of("key", "synthesis", "type", "AI_ANALYSIS", "name", "交叉核验并分析",
                        "purpose", "形成时间线并区分事实与争议", "config", Map.of(
                                "prompt", "按时间线、已确认事实、争议点和舆情阶段输出，并逐项保留来源"),
                        "depends_on", List.of("official", "media")),
                Map.of("key", "deck", "type", "DELIVERABLE", "name", "生成管理简报",
                        "purpose", "输出便于汇报的结论", "config", Map.of(
                                "generationPrompt", "生成结论先行、带来源的专业PPT", "format", "PPTX",
                                "includeCitations", true, "citationStyle", "IEEE",
                                "pptSkill", "studio-professional-native"),
                        "depends_on", List.of("synthesis")));
        var spec = Map.<String, Object>of(
                "version", "1.0", "name", "事件舆情动态分析", "description", "并行检索并交叉核验后输出简报",
                "nodes", nodes);

        execution.executeStep(step("workflow.prepare", Map.of(
                "project_id", project.id(), "goal", "分析事件时间线和当前舆论，输出PPT",
                "output_formats", List.of("PPTX"), "workflow_spec", spec)), effects);

        var workflow = workflows.get(effects.get("workflowId").toString());
        assertThat(effects).containsEntry("workflowPlanningMode", "deep-agent-spec");
        assertThat(workflow.name()).isEqualTo("事件舆情动态分析");
        assertThat(workflow.nodes()).extracting(NodeDefinition::name)
                .containsExactlyInAnyOrder("核验官方信息", "观察媒体讨论", "交叉核验并分析", "生成管理简报");
        var analysis = workflow.nodes().stream().filter(node -> "交叉核验并分析".equals(node.name())).findFirst().orElseThrow();
        assertThat(workflow.edges()).filteredOn(edge -> edge.target().equals(analysis.id())).hasSize(2);
        assertThat(workflow.nodes()).allSatisfy(node -> assertThat(node.x()).isGreaterThanOrEqualTo(80));
    }

    @Test
    void rejectsAWorkflowSpecWithAnUnknownDependency() {
        var project = projects.create("错误动态流程", "验证动态规划约束");
        var spec = Map.<String, Object>of(
                "version", "1.0", "name", "错误流程", "description", "包含无效依赖",
                "nodes", List.of(Map.of(
                        "key", "analysis", "type", "AI_ANALYSIS", "name", "分析",
                        "purpose", "形成结论", "config", Map.of("prompt", "分析资料"),
                        "depends_on", List.of("missing-source"))));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> execution.executeStep(step("workflow.prepare", Map.of(
                "project_id", project.id(), "goal", "分析资料", "workflow_spec", spec)), new LinkedHashMap<>()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不存在的上游")
                .hasMessageContaining("missing-source");
    }

    private PlanStep step(String tool, Map<String, Object> arguments) {
        return new PlanStep("test-" + tool, 1, tool, "WRITE", tool, tool, arguments,
                RiskLevel.CREATE_VERSION, false, "PENDING");
    }

    private String postJson(String path, Object body) throws Exception {
        return mockMvc.perform(post(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(body)))
                .andExpect(status().is2xxSuccessful())
                .andReturn()
                .getResponse()
                .getContentAsString();
    }

    private JsonNode json(String value) throws Exception {
        return objectMapper.readTree(value);
    }
}
