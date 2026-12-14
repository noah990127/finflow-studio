package com.finflow.studio.workflow;

import com.finflow.studio.project.ProjectService;
import com.finflow.studio.worker.WorkerClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import static org.mockito.Mockito.doReturn;
import com.finflow.studio.workflow.WorkflowModels.EdgeDefinition;
import com.finflow.studio.workflow.WorkflowModels.NodeDefinition;
import com.finflow.studio.workflow.WorkflowModels.NodeType;
import com.finflow.studio.workflow.WorkflowModels.ReviewRequest;
import com.finflow.studio.workflow.WorkflowModels.SaveRequest;
import com.finflow.studio.workflow.WorkflowModels.WorkflowDocument;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:finflow-workflow-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=false",
        "finflow.ai.enabled=false",
        "finflow.storage.root=${java.io.tmpdir}/finflow-workflow-test"
})
@AutoConfigureMockMvc
class WorkflowFlowTest {
    @MockitoSpyBean WorkerClient worker;
    @Autowired ProjectService projects;
    @Autowired WorkflowDefinitionService definitions;
    @Autowired WorkflowRunService runs;
    @Autowired WorkflowPatchService patches;
    @Autowired WorkflowTemplateService templates;
    @Autowired MockMvc mockMvc;

    @Test
    void allowsBrowserToSaveWorkflowVersionsWithPut() throws Exception {
        mockMvc.perform(options("/api/workflows/example")
                        .header("Origin", "http://127.0.0.1:5174")
                        .header("Access-Control-Request-Method", "PUT"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Methods",
                        org.hamcrest.Matchers.containsString("PUT")));
    }

    @Test
    void savesDraftRejectsCycleAndRunsFrozenVersion() throws Exception {
        var project = projects.create("工作流测试", "个人自动化编排");
        var draftNode = new NodeDefinition("ref", NodeType.REF_SEARCH, "查找参考", 100, 100, Map.of());
        var draft = definitions.create(project.id(), new SaveRequest("月度分析", "测试草稿",
                List.of(draftNode), List.of()));
        assertThat(draft.status()).isEqualTo("DRAFT");

        var left = new NodeDefinition("left", NodeType.REF_SEARCH, "查找一", 100, 100,
                Map.of("query", "收入"));
        var right = new NodeDefinition("right", NodeType.REF_SEARCH, "查找二", 350, 100,
                Map.of("query", "成本"));
        var cycle = definitions.validate(project.id(), new WorkflowDocument("循环", "",
                List.of(left, right), List.of(new EdgeDefinition("e1", "left", "right"),
                        new EdgeDefinition("e2", "right", "left"))));
        assertThat(cycle.valid()).isFalse();
        assertThat(cycle.issues()).extracting(WorkflowModels.ValidationIssue::message)
                .contains("步骤之间形成了循环，请调整连线");

        var disconnectedAnalysis = definitions.validate(project.id(), new WorkflowDocument("分析", "",
                List.of(new NodeDefinition("analysis", NodeType.AI_ANALYSIS, "智能分析", 100, 100,
                        Map.of("prompt", "分析经营情况"))), List.of()));
        assertThat(disconnectedAnalysis.issues()).extracting(WorkflowModels.ValidationIssue::message)
                .contains("请连接需要分析的资料或数据");

        var ready = definitions.update(draft.id(), new SaveRequest("月度分析", "可运行版本",
                List.of(new NodeDefinition("ref", NodeType.REF_SEARCH, "查找参考", 100, 100,
                        Map.of("query", "收入变化", "limit", 5))), List.of()));
        assertThat(ready.status()).isEqualTo("READY");
        assertThat(ready.currentVersion()).isEqualTo(2);

        var run = runs.start(ready.id());
        var deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline)) {
            run = runs.get(run.id());
            if (List.of("SUCCEEDED", "FAILED", "CANCELED").contains(run.status())) break;
            Thread.sleep(50);
        }
        assertThat(run.status()).as(run.errorMessage()).isEqualTo("SUCCEEDED");
        assertThat(run.workflowVersion()).isEqualTo(2);
        assertThat(run.nodes()).singleElement().satisfies(node -> {
            assertThat(node.status()).isEqualTo("SUCCEEDED");
            assertThat(node.output()).containsEntry("count", 0);
        });
    }

    @Test
    void supportsMultipleProjectWorkflowsAndRejectsStaleSave() {
        var project = projects.create("多工作流测试", "项目级工作流集合");
        assertThatThrownBy(() -> definitions.getProjectWorkflow(project.id()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("还没有工作流");
        var first = definitions.ensureProjectWorkflow(project.id());
        var same = definitions.getProjectWorkflow(project.id());
        assertThat(same.id()).isEqualTo(first.id());
        assertThat(same.status()).isEqualTo("DRAFT");

        var node = new NodeDefinition("analysis", NodeType.AI_ANALYSIS, "分析", 100, 100,
                Map.of("prompt", "分析数据变化", "maxPoints", 6));
        var resultNode = new NodeDefinition("result", NodeType.DELIVERABLE, "生成成果", 400, 100,
                Map.of("generationPrompt", "生成董事会汇报", "title", "旧标题", "format", "PPTX",
                        "subtitle", "旧副标题", "heading", "旧章节", "lengthHint", "10页",
                        "targetAudience", "董事会", "includeCitations", true,
                        "citationStyle", "GB_T_7714", "pptSkill", "guizang-huawei-style-c"));
        var saved = definitions.saveProjectWorkflow(project.id(), new SaveRequest("主工作流", "",
                List.of(node, resultNode), List.of(new EdgeDefinition("analysis-result", "analysis", "result")),
                first.currentVersion()));
        assertThat(saved.currentVersion()).isEqualTo(2);
        assertThat(saved.nodes().getFirst().config()).doesNotContainKey("maxPoints");
        assertThat(saved.nodes().get(1).config())
                .containsEntry("generationPrompt", "生成董事会汇报")
                .containsEntry("format", "PPTX")
                .doesNotContainKeys("title", "subtitle", "heading", "targetAudience", "lengthHint")
                .containsEntry("citationStyle", "GB_T_7714")
                .containsEntry("pptSkill", "guizang-huawei-style-c")
                .containsEntry("includeCitations", true);

        assertThatThrownBy(() -> definitions.saveProjectWorkflow(project.id(), new SaveRequest("旧版本", "",
                List.of(node), List.of(), first.currentVersion())))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("刷新");
        var second = definitions.create(project.id(), new SaveRequest("另一个工作流", "",
                List.of(node), List.of()));
        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(definitions.list(project.id())).extracting(WorkflowModels.WorkflowResponse::name)
                .containsExactlyInAnyOrder("主工作流", "另一个工作流");
    }

    @Test
    void normalizesCommonCitationStyleSpellingsBeforeValidation() {
        var project = projects.create("引用格式规范化", "兼容模型常见写法");
        var result = definitions.create(project.id(), new SaveRequest("引用测试", "",
                List.of(new NodeDefinition("source", NodeType.REF_SEARCH, "查找资料", 100, 100,
                                Map.of("query", "公开资料")),
                        new NodeDefinition("output", NodeType.DELIVERABLE, "生成成果", 400, 100,
                        Map.of("generationPrompt", "生成带引用的报告", "format", "PPTX",
                                "includeCitations", true, "citationStyle", "GB/T 7714"))),
                List.of(new EdgeDefinition("source-output", "source", "output"))));

        assertThat(result.status()).isEqualTo("READY");
        assertThat(result.nodes().get(1).config()).containsEntry("citationStyle", "GB_T_7714");
    }

    @Test
    void readingADeletedProjectWorkflowDoesNotRecreateIt() {
        var project = projects.create("删除工作流测试", "验证读取无副作用");
        var workflow = definitions.ensureProjectWorkflow(project.id());

        definitions.delete(workflow.id());

        assertThat(definitions.list(project.id())).isEmpty();
        assertThatThrownBy(() -> definitions.getProjectWorkflow(project.id()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("还没有工作流");
        assertThat(definitions.list(project.id())).isEmpty();
    }

    @Test
    void exposesNodeProtocolAppliesPatchAndCapturesExecutionFacts() throws Exception {
        var registry = mockMvc.perform(get("/api/workflow-node-types"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(registry).contains("AGENT_TASK", "SUB_WORKFLOW", "studio-mcp");

        var project = projects.create("阶段ABC测试", "协议、补丁和事实链");
        var workflow = definitions.create(project.id(), new SaveRequest("研究链路", "",
                List.of(new NodeDefinition("source", NodeType.REF_SEARCH, "读取资料", 100, 100,
                        Map.of("query", "经营情况", "limit", 3))), List.of()));
        var patch = new WorkflowModels.WorkflowPatch(workflow.currentVersion(), "增加分析步骤",
                List.of(new WorkflowModels.PatchOperation("add_node", null, null,
                                new NodeDefinition("agent", NodeType.REF_SEARCH, "补充资料", 380, 100,
                                        Map.of("query", "风险提示", "limit", 3)), null, null),
                        new WorkflowModels.PatchOperation("add_edge", null, null, null,
                                new EdgeDefinition("source-agent", "source", "agent"), null)),
                List.of(), List.of(), List.of());
        var preview = patches.preview(workflow.id(), patch);
        assertThat(preview.validation().valid()).isTrue();
        var updated = patches.apply(workflow.id(), patch);
        assertThat(updated.currentVersion()).isEqualTo(2);

        var run = runs.start(updated.id());
        var deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline)) {
            run = runs.get(run.id());
            if (List.of("SUCCEEDED", "FAILED", "CANCELED").contains(run.status())) break;
            Thread.sleep(50);
        }
        assertThat(run.status()).as(run.errorMessage()).isEqualTo("SUCCEEDED");
        assertThat(run.nodes()).allSatisfy(node -> assertThat(node.activities()).isNotEmpty());
        assertThat(templates.list()).anySatisfy(template -> {
            assertThat(template.builtIn()).isTrue();
            assertThat(template.definition().nodes()).extracting(NodeDefinition::type).contains(NodeType.AGENT_TASK);
        });
    }

    @Test
    void pausesForReviewPersistsAdjustmentAndResumes() throws Exception {
        // Only the source is synthetic. Exercise the real pause, persistence and resume without public network I/O.
        doReturn(Map.of("text", "Reference data for manual review")).when(worker)
                .fetchResearchSource("https://example.com/report");
        var project = projects.create("人工复核测试", "严谨财经作业");
        var source = new NodeDefinition("source", NodeType.LINK_INPUT, "中间分析", 80, 100,
                Map.of("url", "https://example.com/report", "title", "模拟报告"));
        var review = new NodeDefinition("review", NodeType.REVIEW, "复核分析结论", 340, 100,
                Map.of("instructions", "核对数字和口径", "editable", true, "requireComment", true));
        var after = new NodeDefinition("after", NodeType.REF_SEARCH, "后续步骤", 600, 100,
                Map.of("query", "经确认的结论", "limit", 3));
        var workflow = definitions.create(project.id(), new SaveRequest("带复核的工作流", "",
                List.of(source, review, after), List.of(new EdgeDefinition("e1", "source", "review"),
                        new EdgeDefinition("e2", "review", "after"))));

        var run = runs.start(workflow.id());
        var deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline)) {
            run = runs.get(run.id());
            if ("WAITING_REVIEW".equals(run.status())) break;
            Thread.sleep(50);
        }
        assertThat(run.status()).isEqualTo("WAITING_REVIEW");
        assertThat(run.nodes()).filteredOn(node -> node.nodeId().equals("review")).singleElement()
                .satisfies(node -> assertThat(node.output()).containsEntry("reviewStatus", "WAITING_REVIEW"));

        run = runs.confirmReview(run.id(), new ReviewRequest("已核对口径", "调整后的正式分析结论"));
        deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline)) {
            run = runs.get(run.id());
            if (List.of("SUCCEEDED", "FAILED", "CANCELED").contains(run.status())) break;
            Thread.sleep(50);
        }
        assertThat(run.status()).as(run.errorMessage()).isEqualTo("SUCCEEDED");
        assertThat(run.nodes()).filteredOn(node -> node.nodeId().equals("review")).singleElement().satisfies(node -> {
            assertThat(node.status()).isEqualTo("SUCCEEDED");
            assertThat(node.output()).containsEntry("analysis", "调整后的正式分析结论")
                    .containsEntry("reviewComment", "已核对口径")
                    .containsEntry("reviewStatus", "CONFIRMED");
        });
        assertThat(run.nodes()).filteredOn(node -> node.nodeId().equals("after")).singleElement()
                .satisfies(node -> assertThat(node.status()).isEqualTo("SUCCEEDED"));
    }
}
