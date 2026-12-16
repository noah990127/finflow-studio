package com.finflow.studio.assistant;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.project.ProjectService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:agent-work-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=false", "finflow.ai.enabled=false",
        "finflow.worker.base-url=http://127.0.0.1:1", "finflow.storage.root=./target/agent-work-test-storage"
})
class AgentWorkServiceTest {
    @Autowired ExecutionLeases leases;
    @Autowired AgentWorkService works;
    @Autowired ProjectService projects;
    @Autowired AssistantService assistant;
    @Autowired AssistantExecutionService execution;
    @Autowired KnowledgeService files;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;
    @Autowired BrowserAgentService browserAgent;

    @Autowired ManualBrowserComponentService manualBrowser;
    @Test void manualBrowserVersionBelongsToStageAndKeepsPlanUnchanged() {
        var project=projects.create("网页技术组件","");var run=seed(project.id());
        var stages=List.of(new AgentWorkService.Stage("mail","交付","PENDING","","",List.of(),List.of()));
        works.update(run,Map.of("stages",stages));
        var session=works.list(project.id()).getFirst().sessionId();
        var source="async def procedure(page, params, run):\n    await page.goto('http://example.test/')\n";
        var program=new java.util.LinkedHashMap<String,Object>(Map.of("version",3,"title","示例","hash","a".repeat(64),
                "nativeBody","def recorded(page, params):\n    page.goto('http://example.test/')\n","nativeSource",source,
                "steps",List.of(Map.of("id","1","action","goto")),"parameters",List.of()));
        var recordId=UUID.randomUUID().toString();
        var saved=manualBrowser.save(project.id(),session,"mail",new ManualBrowserComponentService.Save(recordId,program,source,false));
        assertThat(saved.status()).isEqualTo("RECORDED");
        assertThat(saved.artifacts()).hasSize(2);
        var verified=manualBrowser.save(project.id(),session,"mail",new ManualBrowserComponentService.Save(recordId,program,source,true));
        assertThat(verified.id()).isEqualTo(saved.id());
        assertThat(verified.status()).isEqualTo("VERIFIED");
        assertThat(manualBrowser.detail(project.id(),session,"mail",saved.id()).program()).isEqualTo(program);
        assertThat(works.list(project.id()).getFirst().stages()).isEqualTo(stages);
        assertThatThrownBy(()->manualBrowser.list(project.id(),session,"unknown")).hasMessageContaining("业务工序不存在");
        try(var ignored=ActorContext.bind("other-user")){
            assertThatThrownBy(()->manualBrowser.list(project.id(),session,"mail")).hasMessageContaining("项目不存在");
        }
    }

    @Test void viewerRequiresDurableTaskOwnershipBeforeRemoteRequest() {
        var task = UUID.randomUUID().toString();
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values(:id,:step,'alice','viewer-session','{}')")
                .param("id",task).param("step",UUID.randomUUID().toString()).update();
        try (var ignored = ActorContext.bind("bob")) {
            assertThatThrownBy(()->browserAgent.viewer(task,"view",false)).hasMessageContaining("浏览器任务不存在");
            assertThatThrownBy(()->browserAgent.viewer(task,"control",true)).hasMessageContaining("浏览器任务不存在");
        }
        try (var ignored = ActorContext.bind("alice")) {
            assertThatThrownBy(()->browserAgent.viewer(task,"arbitrary-endpoint",true)).hasMessageContaining("无效的浏览器查看方式");
        }
    }

    String seed(String projectId) {
        var session = assistant.createSession(projectId, "经营分析");
        var id = UUID.randomUUID().toString();
        jdbc.sql("""
            insert into assistant_context_snapshot(id, session_id, project_id, page, selection_json, allowed_resource_ids_json,
              resource_versions_json, context_hash, expires_at, created_at)
            values (:id, :session, :project, 'project-home', '{}', '[]', '{}', 'hash', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
            """).param("id", id).param("session", session.id()).param("project", projectId).update();
        jdbc.sql("""
            insert into assistant_plan(id, session_id, context_snapshot_id, goal, summary, version, plan_hash, risk_level,
              status, affected_resources_json, expires_at, created_at, execution_mode)
            values (:id, :session, :id, '经营分析', '', 1, 'hash', 'READ_ONLY', 'RUNNING', '[]', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 'AUTO')
            """).param("id", id).param("session", session.id()).update();
        jdbc.sql("""
            insert into assistant_run(id, session_id, plan_id, idempotency_key, trace_id, status, created_at, gateway_token,lease_token,lease_until)
            values (:id, :session, :id, :id, :id, 'RUNNING', CURRENT_TIMESTAMP, 'test-token',:id,current_timestamp + interval '600' second)
            """).param("id", id).param("session", session.id()).update();
        return id;
    }

    @Test void agentCanFinalizeOriginalTaskOnceAndPollWithoutDelegatingAgain() {
        var project = projects.create("固化工具测试", "");
        var run = seed(project.id());
        var mock = org.mockito.Mockito.mock(BrowserAgentService.class);
        var pending = Map.<String, Object>of("id", "original-task", "procedureState", "FINALIZING");
        org.mockito.Mockito.when(mock.control("original-task", "finalize", 0)).thenReturn(pending);
        org.mockito.Mockito.when(mock.status("original-task")).thenReturn(pending);
        org.springframework.test.util.ReflectionTestUtils.setField(execution, "browserAgent", mock);
        try {
            var request = Map.<String, Object>of("tool", "browser.finalize", "arguments", Map.of("task_id", "original-task"));
            assertThat(execution.callContinuousTool(run, "test-token", request)).containsEntry("success", true).containsEntry("output", pending);
            assertThat(execution.callContinuousTool(run, "test-token", request)).containsEntry("output", pending);
            org.mockito.Mockito.verify(mock, org.mockito.Mockito.times(1)).control("original-task", "finalize", 0);
            org.mockito.Mockito.verify(mock, org.mockito.Mockito.times(1)).status("original-task");
            org.mockito.Mockito.verifyNoMoreInteractions(mock);
            assertThat(jdbc.sql("select effects_json from assistant_run where id=:id").param("id", run).query(String.class).single())
                    .contains("browserFinalizationTask", "original-task");
            org.mockito.Mockito.when(mock.status("original-task")).thenReturn(Map.of("procedureState", "PUBLISHED", "savedProcedure", Map.of("definitionId", "definition")));
            try (var call=leases.callback(run,"test-token",false)) {
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(execution, "finishRun", execution.get(run),
                        "model claims completion", new java.util.LinkedHashMap<String, Object>(Map.of("browserFinalizationTask", "original-task")));
            }
            assertThat(jdbc.sql("select result_summary from assistant_run where id=:id").param("id", run).query(String.class).single())
                    .contains("固定工序已整理并发布").doesNotContain("model claims completion");
            assertThat(jdbc.sql("select effects_json from assistant_run where id=:id").param("id", run).query(String.class).single())
                    .contains("FINALIZED");
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(execution, "browserAgent", browserAgent);
        }
    }

    @Test void persistsBusinessStagesAndListsOnlyTheCurrentProject() {
        var p = projects.create("工序测试", ""); var other = projects.create("另一项目", "");
        var run = seed(p.id());
        var stages = List.of(new AgentWorkService.Stage("check", "核对差异", "WAITING_INPUT", "发现跨月退款",
                "退款按哪个月份归属？", List.of(), List.of()));
        works.update(run, Map.of("stages", stages));
        assertThat(works.list(p.id()).getFirst().stages()).isEqualTo(stages);
        assertThat(works.list(other.id())).isEmpty();
        try (var ignored = ActorContext.bind("another-user")) {
            assertThatThrownBy(() -> works.list(p.id())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> works.update(run, Map.of("stages", stages))).isInstanceOf(IllegalArgumentException.class);
        }
        jdbc.sql("update assistant_run set status = 'CANCELED' where id = :id").param("id", run).update();
        assertThatThrownBy(() -> works.update(run, Map.of("stages", stages))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void browserAttachmentsAreArchivedEvenWhenPublicationFails() {
        var project = projects.create("浏览器附件归档", ""); var run = seed(project.id());
        var session = jdbc.sql("select session_id from assistant_run where id=:id").param("id", run).query(String.class).single();
        var taskId = UUID.randomUUID().toString(); var step = UUID.randomUUID().toString();
        jdbc.sql("insert into assistant_plan_step(id,plan_id,step_order,tool_name,tool_mode,title,description,arguments_json,risk_level,requires_confirmation,status) values(:id,:plan,1,'browser.delegate','WRITE','浏览器','','{}','READ_ONLY',false,'SUCCEEDED')")
                .param("id", step).param("plan", run).update();
        var task = Map.of("id", taskId, "status", Map.of("state", "completed"), "metadata", Map.of("procedureError", "需要整理动作", "procedureState", "NEEDS_REVIEW", "procedureArchiveRevision", "final-flow-v5"),
                "artifacts", List.of(Map.of("parts", List.of(Map.of("file", Map.of("name", "report.md", "mimeType", "text/markdown", "bytes", "IyBSZXBvcnQ="))))));
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values(:id,:step,:owner,:session,:result)")
                .param("id", taskId).param("step", step).param("owner", ActorContext.current()).param("session", session).param("result", json.writeValueAsString(task)).update();
        var first = browserAgent.status(taskId);
        assertThat(first).doesNotContainKey("archiveIssue");
        assertThat((List<?>) first.get("archivedResources")).hasSize(1);
        var delivered = (AgentWorkService.ResourceRef) ((List<?>) first.get("archivedResources")).getFirst();
        assertThat(delivered.role()).isEqualTo("PRIMARY");
        var report = files.upload(project.id(), null, new MockMultipartFile("file", "execution.md", "text/markdown", "Execution description".getBytes()));
        jdbc.sql("insert into browser_procedure_artifact(task_id,script_resource_id,parameters_resource_id,result_resource_id,content_hash) values(:task,:file,:file,:file,'hash')")
                .param("task", taskId).param("file", report.id()).update();
        jdbc.sql("update assistant_run set status='SUCCEEDED',effects_json=:effects where id=:id")
                .param("id", run).param("effects", json.writeValueAsString(Map.of("workStatus", "DELEGATED", "browserAgentTask", Map.of("id", taskId)))).update();
        var original = new AgentWorkService.Stage("browser", "Report", "SUCCEEDED", "", "", List.of(), List.of(
                new AgentWorkService.ResourceRef(report.id(), 1, "PRIMARY"), new AgentWorkService.ResourceRef(delivered.resourceId(), 1, "SUPPORTING")));
        jdbc.sql("insert into agent_work(run_id,stages_json) values(:run,:stages)").param("run", run).param("stages", json.writeValueAsString(List.of(original))).update();
        var projected = works.list(project.id()).getFirst().stages().getFirst().outputs();
        assertThat(projected.stream().filter(o -> "PRIMARY".equals(o.role())).toList()).containsExactly(delivered);
        assertThat(projected.stream().filter(o -> report.id().equals(o.resourceId())).findFirst().orElseThrow().role()).isEqualTo("INTERNAL");
        assertThat(files.get(report.id()).currentVersion()).isEqualTo(1);

        assertThat(browserAgent.status(taskId).get("archivedResources")).isEqualTo(first.get("archivedResources"));
        assertThat(jdbc.sql("select count(*) from browser_task_artifact where task_id=:id").param("id", taskId).query(Integer.class).single()).isEqualTo(1);
        assertThat(first).containsEntry("procedureState", "NEEDS_REVIEW").doesNotContainKey("savedProcedure");
    }

    @Test void reviewsAreDurableAndBoundToArtifactVersion() {
        var p = projects.create("产物检查", "");
        var file = files.upload(p.id(), null, new MockMultipartFile("file", "sales.csv", "text/csv", "region,sales\neast,10".getBytes()));
        works.review(p.id(), new AgentWorkService.ResourceRef(file.id(), 1));
        assertThat(works.reviews(p.id())).hasSize(1);
        var updated = files.upload(p.id(), file.id(), new MockMultipartFile("file", "sales.csv", "text/csv", "region,sales\neast,20".getBytes()));
        assertThat(updated.currentVersion()).isEqualTo(2);
        assertThatThrownBy(() -> works.review(p.id(), new AgentWorkService.ResourceRef(file.id(), 1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("已更新");
        assertThat(works.reviews(p.id()).getFirst().version()).isEqualTo(1);
        works.review(p.id(), new AgentWorkService.ResourceRef(file.id(), 2));
        assertThat(works.reviews(p.id())).hasSize(2);
        var other = projects.create("不可混用", "");
        assertThatThrownBy(() -> works.review(other.id(), new AgentWorkService.ResourceRef(file.id(), 2))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void gatewayRejectsMissingTokenAndCrossProjectOrStaleArtifactRefs() {
        var p = projects.create("网关", ""); var run = seed(p.id());
        var stage = new AgentWorkService.Stage("s", "形成汇报", "SUCCEEDED", "报告已保存", "", List.of(),
                List.of(new AgentWorkService.ResourceRef("invented-id", 1)));
        var args = json.convertValue(Map.of("stages", List.of(stage)), Map.class);
        assertThatThrownBy(() -> execution.callContinuousTool(run, "wrong-token", Map.of("tool", "work.update", "arguments", args)))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> works.update(run, args)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("当前项目");
    }

    @Test void rejectsDuplicateStagesAndEmptySuccess() {
        var stage = new AgentWorkService.Stage("s", "整理资料", "PENDING", "", "", List.of(), List.of());
        assertThatThrownBy(() -> AgentWorkService.validateStages(List.of(stage, stage))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AgentWorkService.validateStages(List.of(new AgentWorkService.Stage("s", "汇报", "SUCCEEDED", "", "", List.of(), List.of()))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void workTitleIsIndependentOfOriginalGoalAndScopedToProject() {
        var p = projects.create("标题测试", ""); var run = seed(p.id());
        var stage = new AgentWorkService.Stage("s", "分析差异", "PENDING", "", "", List.of(), List.of());
        works.update(run, Map.of("title", "月度预算差异分析", "stages", List.of(stage)));
        var work = works.list(p.id()).getFirst();
        assertThat(work.title()).isEqualTo("月度预算差异分析");
        assertThat(work.goal()).isEqualTo("经营分析");
        works.rename(p.id(), work.sessionId(), "季度经营复核");
        assertThat(works.list(p.id()).getFirst().title()).isEqualTo("季度经营复核");
        assertThat(jdbc.sql("select title from assistant_session where id = :id").param("id", work.sessionId()).query(String.class).single()).isEqualTo("经营分析");
        var other = projects.create("其他项目", "");
        assertThatThrownBy(() -> works.rename(other.id(), work.sessionId(), "越界修改")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> works.rename(p.id(), work.sessionId(), " ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void nextTurnInheritsPendingStagesRatherThanInventingVersionChanges() {
        var p = projects.create("历史工序", ""); var original = seed(p.id());
        works.update(original, Map.of("stages", List.of(new AgentWorkService.Stage(
                "quote", "查询", "RUNNING", "", "", List.of(), List.of()))));
        var next = seed(p.id());
        jdbc.sql("update assistant_run set session_id=(select session_id from assistant_run where id=:old), created_at=DATEADD('SECOND',1,current_timestamp) where id=:next")
                .param("old", original).param("next", next).update();
        assertThat(works.list(p.id()).getFirst().stages()).extracting(AgentWorkService.Stage::status)
                .containsExactly("PENDING");
    }

    @Test void sourceVersionChangesInvalidateDependentStages() {
        var p = projects.create("依赖版本", ""); var run = seed(p.id());
        var source = files.upload(p.id(), null, new MockMultipartFile("file", "source.csv", "text/csv", "x\n1".getBytes()));
        var output = files.upload(p.id(), null, new MockMultipartFile("file", "output.csv", "text/csv", "x\n1".getBytes()));
        var stages = List.of(
                new AgentWorkService.Stage("a", "核对", "SUCCEEDED", "已核对", "", List.of(new AgentWorkService.ResourceRef(source.id(), 1)), List.of(new AgentWorkService.ResourceRef(output.id(), 1))),
                new AgentWorkService.Stage("b", "形成汇报", "SUCCEEDED", "结论已记录", "", List.of(new AgentWorkService.ResourceRef(output.id(), 1)), List.of()));
        works.update(run, Map.of("stages", stages));
        files.upload(p.id(), source.id(), new MockMultipartFile("file", "source.csv", "text/csv", "x\n2".getBytes()));
        assertThat(works.list(p.id()).getFirst().stages()).extracting(AgentWorkService.Stage::status).containsExactly("STALE", "STALE");
    }

    @Test void schedulingToolsExposeCurrentWorkAndRequireApprovalBeforeEnabling() {
        var p=projects.create("调度工具", ""); var run=seed(p.id());
        var read=execution.callContinuousTool(run,"test-token",Map.of("tool","work.schedule_status","arguments",Map.of()));
        assertThat(read.get("success")).isEqualTo(true);
        var args=Map.<String,Object>of("definition_id","fixture-id","schedule_type","CRON","cron_expression","0 0 9 * * *","timezone","Asia/Shanghai");
        var denied=execution.callContinuousTool(run,"test-token",Map.of("tool","work.schedule_configure","arguments",args));
        assertThat(denied.get("failureType")).isEqualTo("AUTHORIZATION");
        assertThat(jdbc.sql("select count(*) from business_automation where project_id=:p").param("p",p.id()).query(Integer.class).single()).isZero();
    }

    @Test void autoModeStillRequiresAuthorizationForDestructiveTools() {
        var p = projects.create("危险操作", ""); var run = seed(p.id());
        var response = execution.callContinuousTool(run, "test-token", Map.of("tool", "project.delete", "arguments", Map.of("project_id", p.id())));
        assertThat(response.get("failureType")).isEqualTo("AUTHORIZATION");
        assertThat(projects.get(p.id()).id()).isEqualTo(p.id());
    }

    @Test void replayArtifactsAreArchivedUsingFixedRunContextWithoutAnotherBrowserRequest() throws Exception {
        var project = projects.create("重跑成果归档", ""); var source = seed(project.id());
        var session = jdbc.sql("select session_id from assistant_run where id=:id").param("id", source).query(String.class).single();
        var definition = UUID.randomUUID().toString(); var run = UUID.randomUUID().toString(); var task = UUID.randomUUID().toString();
        jdbc.sql("insert into fixed_work_definition(id,project_id,session_id,source_run_id,version,definition_json,content_hash,created_at) values(:id,:project,:session,:source,1,'{}','hash',CURRENT_TIMESTAMP)")
                .param("id", definition).param("project", project.id()).param("session", session).param("source", source).update();
        jdbc.sql("insert into fixed_work_run(id,definition_id,session_id,request_id,status,snapshot_json,stages_json,created_at) values(:id,:definition,:session,:id,'SUCCEEDED','{}','[]',CURRENT_TIMESTAMP)")
                .param("id", run).param("definition", definition).param("session", session).update();
        var content = "# Actual output";
        var encoded = java.util.Base64.getEncoder().encodeToString(content.getBytes());
        var parts = List.of(Map.of("file", Map.of("name", "actual.md", "bytes", encoded, "mimeType", "text/markdown")),
                Map.of("file", Map.of("name", "table.csv", "bytes", encoded)), Map.of("file", Map.of("name", "browser-procedure.json", "bytes", encoded)));
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values(:id,:step,:owner,:session,:result)")
                .param("id", task).param("step", run + ":browser").param("owner", ActorContext.current()).param("session", session)
                .param("result", json.writeValueAsString(Map.of("status", Map.of("state", "completed"), "artifacts", List.of(Map.of("parts", parts))))).update();
        var outputs = browserAgent.archivedTaskFiles(task);
        assertThat(outputs).extracting(FixedWorkService.Bound::name).containsExactly("actual.md", "table.csv");
        assertThat(java.nio.file.Files.readString(files.filePath(outputs.getFirst().resourceId(), 1))).isEqualTo(content);
        assertThat(browserAgent.archivedTaskFiles(task)).isEqualTo(outputs);
        try (var ignored = ActorContext.bind("other-owner")) {
            assertThatThrownBy(() -> browserAgent.archivedTaskFiles(task)).hasMessageContaining("不存在");
        }
    }
    @Test void mixedBrowserScopePreservesPriorIndependentResults() {
        var report = new AgentWorkService.Stage("report","报告","SUCCEEDED","报告完成","",List.of(),List.of(new AgentWorkService.ResourceRef("report-file",1)));
        var web = new AgentWorkService.Stage("deliver","交付","RUNNING","","",report.outputs(),List.of());
        var next = new AgentWorkService.Stage("next","归档","PENDING","","",List.of(),List.of());
        assertThat(BrowserAgentService.delegatedStages(List.of(report,web),null)).containsExactly(web);
        assertThat(BrowserAgentService.requiresProjectAttachments(Map.of("goal","将报告作为附件发送"),List.of(web))).isTrue();
        assertThat(BrowserAgentService.requiresProjectAttachments(Map.of("goal","读取网页数据"),List.of(web))).isFalse();
        assertThat(BrowserAgentService.delegatedStages(List.of(report,web,next),List.of("deliver"))).containsExactly(web);
        assertThatThrownBy(()->BrowserAgentService.delegatedStages(List.of(report,web,next),null)).hasMessageContaining("stage_ids");
        assertThatThrownBy(()->BrowserAgentService.delegatedStages(List.of(report,web),List.of("report"))).hasMessageContaining("范围");
        var work=new AgentWorkService.Work("id","s","任务","RUNNING","","任务",java.time.Instant.now(),List.of(report,web,next),Map.of());
        var task=Map.<String,Object>of("status",Map.of("state","completed"),"metadata",Map.of("businessStageIds",List.of("deliver")));
        var projected=AgentWorkService.projectBrowserOutcome(work,task,List.of(new AgentWorkService.ResourceRef("receipt",1)));
        assertThat(projected.stages().getFirst()).isEqualTo(report);
        assertThat(projected.stages().get(1).status()).isEqualTo("SUCCEEDED");
        assertThat(projected.stages().getLast()).isEqualTo(next);
        assertThat(projected.status()).isEqualTo("PENDING");
        assertThat(projected.result()).containsEntry("workStatus","BROWSER_PARTIAL");
        var failed=AgentWorkService.projectBrowserOutcome(work,Map.of("status",Map.of("state","failed"),"metadata",Map.of("businessStageIds",List.of("deliver"))),List.of());
        assertThat(failed.stages().getFirst()).isEqualTo(report);
        assertThat(failed.stages().get(1).status()).isEqualTo("FAILED");
    }
    @Test void finalFailureIncludesActualLastToolCause() {
        var project=projects.create("错误详情测试","");
        var run=seed(project.id());
        jdbc.sql("insert into assistant_plan_step(id,plan_id,step_order,tool_name,tool_mode,title,description,arguments_json,risk_level,requires_confirmation,status,error_detail) values(:id,:plan,1,'browser.delegate','WRITE','执行浏览器任务','','{}','READ_ONLY',false,'FAILED','附件版本无法读取，未启动浏览器操作')")
                .param("id",UUID.randomUUID().toString()).param("plan",run).update();
        try (var call=leases.callback(run,"test-token",false)) {
            assertThatThrownBy(()->org.springframework.test.util.ReflectionTestUtils.invokeMethod(execution,"finishRun",execution.get(run),"",new java.util.LinkedHashMap<String,Object>()))
                    .hasMessageContaining("执行浏览器任务失败","附件版本无法读取");
        }
    }
}
