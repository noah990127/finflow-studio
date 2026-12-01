package com.finflow.studio.assistant;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.data.DataTransformService;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.worker.WorkerClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:fixed-work-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=false", "finflow.ai.enabled=false", "finflow.storage.root=./target/fixed-work-test-storage"})
class FixedWorkServiceTest {
    @Autowired tools.jackson.databind.ObjectMapper json;
    @org.junit.jupiter.api.BeforeEach void resetGenerator() { worker.generate = request -> Map.of("content","result"); }
    @Autowired FixedWorkService fixed;
    @Autowired ExecutionReviewController reviews;
    @MockitoBean BrowserAgentService browserValidation;
    @Autowired ProjectService projects;
    @Autowired KnowledgeService files;
    @Autowired AssistantService assistant;
    @Autowired JdbcClient jdbc;
    @Autowired FakeWorker worker;
    @Autowired FixedInteractionService interactions;
    @Autowired TechnicalArtifactService technicalArtifacts;
    @Autowired TechnicalExecutionJournal journal;
    @Autowired com.finflow.studio.workspace.ResourceVisibilityService visibility;

    @Test void reviewsAreIdempotentOwnerScopedAndNeverAlterExecution() throws Exception {
        var c=seed();files.createTextVersion(c.input(),1,"https://example.org/quote".getBytes());var definition=publish(c,"TOOL","{\"tool\":\"research.fetch\",\"version\":1,\"arguments\":{\"url\":{\"$input\":\"source\"}}}");completeAgent(c);
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(definition.id(),UUID.randomUUID().toString()));
        var run=waitRun(c);var status=run.status();var request=new ExecutionReviewController.Request(UUID.randomUUID().toString(),"VERIFICATION","UNKNOWN","已检查目标页面，暂无送达回执");
        var first=reviews.save(c.project(),c.session(),run.id(),request);
        assertThat(reviews.save(c.project(),c.session(),run.id(),request).id()).isEqualTo(first.id());
        assertThat(reviews.list(c.project(),c.session(),run.id())).hasSize(1);
        assertThat(fixed.authorizedRun(c.project(),c.session(),run.id()).status()).isEqualTo(status);
        try(var ignored=ActorContext.bind("another-user")){assertThatThrownBy(()->reviews.list(c.project(),c.session(),run.id())).isInstanceOf(RuntimeException.class);assertThatThrownBy(()->reviews.save(c.project(),c.session(),run.id(),request)).isInstanceOf(RuntimeException.class);}
        assertThatThrownBy(()->reviews.save(c.project(),c.session(),run.id(),new ExecutionReviewController.Request(UUID.randomUUID().toString(),"VERIFICATION","WRONG","无效的核验结果"))).isInstanceOf(IllegalArgumentException.class);
        jdbc.sql("update fixed_work_run set status='RUNNING' where id=:id").param("id",run.id()).update();
        assertThatThrownBy(()->reviews.save(c.project(),c.session(),run.id(),new ExecutionReviewController.Request(UUID.randomUUID().toString(),"VERIFICATION","CONFIRMED","确认结果已完成"))).isInstanceOf(IllegalStateException.class);
        jdbc.sql("update fixed_work_run set status=:status where id=:id").param("id",run.id()).param("status",status).update();
    }

    @Test void unresolvedBrowserSubmissionBlocksNewRunUntilHumanVerification() throws Exception {
        var c=seed();var definition=publish(c,"PROMPT","Return a short summary");completeAgent(c);
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(definition.id(),UUID.randomUUID().toString()));var run=waitRun(c);
        jdbc.sql("update fixed_work_run set status='FAILED' where id=:id").param("id",run.id()).update();
        var task=UUID.randomUUID().toString();var evidence=json.writeValueAsString(Map.of("metadata",Map.of("executionProgress",Map.of("submissionState","DISPATCHED","verificationState","PENDING"))));
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values(:id,:step,'default',:session,:result)")
            .param("id",task).param("step",run.id()+":browser").param("session",c.session()).param("result",evidence).update();
        assertThatThrownBy(()->fixed.start(c.project(),c.session(),new FixedWorkService.Start(definition.id(),UUID.randomUUID().toString()))).hasMessageContaining("提交结果尚未核实");
        reviews.save(c.project(),c.session(),run.id(),new ExecutionReviewController.Request(UUID.randomUUID().toString(),"VERIFICATION","UNKNOWN","目前仍没有找到回执"));
        assertThatThrownBy(()->fixed.assertNoUnverifiedSubmission(c.session())).hasMessageContaining("尚未核实");
        reviews.save(c.project(),c.session(),run.id(),new ExecutionReviewController.Request(UUID.randomUUID().toString(),"VERIFICATION","CONFIRMED","已在目标网站核对到对应回执"));
        assertThatCode(()->fixed.assertNoUnverifiedSubmission(c.session())).doesNotThrowAnyException();
        assertThat(fixed.authorizedRun(c.project(),c.session(),run.id()).status()).isEqualTo("FAILED");
    }

    @Test void invalidBrowserArchiveIsRejectedBeforePublicationAndBeforeRunCreation() {
        var c=seed();var source=UUID.randomUUID().toString();var hash="a".repeat(64);
        doThrow(new IllegalArgumentException("页面依赖不成立")).when(browserValidation).validateReference(source,hash,c.session());
        assertThatThrownBy(()->fixed.retainBrowser(c.run(),source,hash,c.input())).hasMessageContaining("页面依赖");
        assertThat(fixed.state(c.project(),c.session()).definition()).isNull();
        reset(browserValidation);
        var definition=fixed.retainBrowser(c.run(),source,hash,c.input());completeAgent(c);
        doThrow(new IllegalArgumentException("页面依赖不成立")).when(browserValidation).validateReference(source,hash,c.session());
        assertThatThrownBy(()->fixed.start(c.project(),c.session(),new FixedWorkService.Start(definition.id(),UUID.randomUUID().toString()))).hasMessageContaining("页面依赖");
        assertThat(fixed.state(c.project(),c.session()).runs()).isEmpty();
        assertThatThrownBy(()->fixed.publishDefinition(c.project(),c.session(),Map.of("implementation",definition.implementation(),"expected_version",definition.version()))).hasMessageContaining("页面依赖");
        assertThat(fixed.state(c.project(),c.session()).definition().id()).isEqualTo(definition.id());
    }

    @Test void publishedCodeIsPinnedAndEachExecutionArchivesItsActualInputs() throws Exception {
        var c = seed();
        files.createTextVersion(c.input(), 1, "https://example.org/first".getBytes());
        var d = publish(c, "TOOL", """
                {"tool":"research.fetch","version":1,"arguments":{"url":{"$input":"source"}}}
                """);
        var archived = fixed.state(c.project(), c.session()).artifacts();
        assertThat(archived).hasSize(2);
        var code = archived.stream().filter(a -> !a.part().equals("@manifest")).findFirst().orElseThrow();
        assertThat(visibility.internalIds(c.project())).contains(code.resourceId());
        var originalCode = technicalArtifacts.read(code);
        files.createTextVersion(code.resourceId(), 1, "manually changed display version".getBytes());
        assertThat(technicalArtifacts.loadDefinition(d.id(), d.hash()).steps().getFirst().code()).isEqualTo(originalCode);
        completeAgent(c);
        fixed.start(c.project(), c.session(), new FixedWorkService.Start(d.id(), UUID.randomUUID().toString()));
        var first = waitRun(c);
        assertThat(first.status()).isEqualTo("SUCCEEDED");
        files.createTextVersion(c.input(), 2, "https://example.org/second".getBytes());
        fixed.start(c.project(), c.session(), new FixedWorkService.Start(d.id(), UUID.randomUUID().toString()));
        var second = waitRun(c);
        assertThat(second.status()).isEqualTo("SUCCEEDED");
        var firstEntry = journal.entries(first.id()).getFirst();
        var secondEntry = journal.entries(second.id()).getFirst();
        assertThat(firstEntry.get("code_hash")).isEqualTo(secondEntry.get("code_hash"));
        assertThat(firstEntry.get("inputs")).isNotEqualTo(secondEntry.get("inputs"));
        assertThat(secondEntry.get("status")).isEqualTo("SUCCEEDED");
        for (int i = 0; i < 100 && technicalArtifacts.list("EXECUTION", second.id()).isEmpty(); i++) Thread.sleep(20);
        assertThat(technicalArtifacts.list("EXECUTION", second.id())).hasSize(1);
        assertThat(fixed.executionDetails(c.project(), c.session(), second.id())).containsKey("implementationArtifacts");
        assertThatThrownBy(() -> technicalArtifacts.save(c.project(), "DEFINITION", d.id(), code.part(), "overwrite.txt", "different"))
                .hasMessageContaining("不可覆盖");
    }

    @Test void corruptedPinnedCodeBlocksDispatch() throws Exception {
        var c = seed();
        var d = publish(c, "PROMPT", "固定提示词");
        var code = technicalArtifacts.list("DEFINITION", d.id()).stream().filter(a -> !a.part().equals("@manifest")).findFirst().orElseThrow();
        java.nio.file.Files.writeString(files.filePath(code.resourceId(), code.version()), "corrupted");
        completeAgent(c);
        assertThatThrownBy(() -> fixed.start(c.project(), c.session(), new FixedWorkService.Start(d.id(), UUID.randomUUID().toString())))
                .hasMessageContaining("完整性校验失败");
        assertThat(fixed.state(c.project(), c.session()).runs()).isEmpty();
    }

    @Test void backgroundReconciliationRetriesPersistenceWithoutStartingBrowserTasks() {
        var browser = mock(BrowserAgentService.class);
        var reconciler = new TechnicalArchiveReconciler(jdbc, browser, journal);
        var id = UUID.randomUUID().toString();
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values(:id,:id,'default','background-test','{}')")
                .param("id", id).update();
        when(browser.status(id)).thenReturn(
                Map.of("status", Map.of("state", "completed"), "archiveIssue", "temporary failure"),
                Map.of("status", Map.of("state", "completed"), "procedureState", "PUBLISHED"));
        reconciler.reconcileBrowser(id);
        assertThat(jdbc.sql("select reconciled from browser_agent_task where task_id=:id").param("id", id).query(Boolean.class).single()).isFalse();
        reconciler.reconcile();
        assertThat(jdbc.sql("select reconciled from browser_agent_task where task_id=:id").param("id", id).query(Boolean.class).single()).isTrue();
        reconciler.reconcile();
        verify(browser, times(2)).status(id);
        verifyNoMoreInteractions(browser);
    }

    @Test void staticValidationRejectionStopsBackgroundRetriesButRemainsVisible() {
        var browser = mock(BrowserAgentService.class);
        var reconciler = new TechnicalArchiveReconciler(jdbc, browser, journal);
        var id = UUID.randomUUID().toString();
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values(:id,:id,'default','background-test','{}')")
                .param("id", id).update();
        when(browser.status(id)).thenReturn(Map.of("status", Map.of("state", "completed"),
                "procedureState", "NEEDS_REVIEW", "procedureError", "missing page",
                "procedureIssue", "missing page", "procedureValidationBlocked", true));
        reconciler.reconcileBrowser(id);
        assertThat(jdbc.sql("select reconciled from browser_agent_task where task_id=:id").param("id", id).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("select reconciliation_error from browser_agent_task where task_id=:id").param("id", id).query(String.class).single()).isEqualTo("STATIC_VALIDATION: missing page");
        reconciler.reconcile();
        verify(browser, times(1)).status(id);
    }

    @Test void backgroundKeepsFollowingFinalizationAfterBusinessCompletion() {
        var browser = mock(BrowserAgentService.class);
        var reconciler = new TechnicalArchiveReconciler(jdbc, browser, journal);
        var id = UUID.randomUUID().toString();
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values(:id,:id,'default','background-test','{}')").param("id", id).update();
        when(browser.status(id)).thenReturn(
                Map.of("status", Map.of("state", "completed"), "procedureState", "FINALIZING"),
                Map.of("status", Map.of("state", "completed"), "procedureState", "READY"),
                Map.of("status", Map.of("state", "completed"), "procedureState", "PUBLISHED"));
        for (int i = 0; i < 2; i++) {
            reconciler.reconcileBrowser(id);
            assertThat(jdbc.sql("select reconciled from browser_agent_task where task_id=:id").param("id", id).query(Boolean.class).single()).isFalse();
        }
        reconciler.reconcileBrowser(id);
        assertThat(jdbc.sql("select reconciled from browser_agent_task where task_id=:id").param("id", id).query(Boolean.class).single()).isTrue();
        verify(browser, times(3)).status(id);
        verifyNoMoreInteractions(browser);
    }

    @Test void browserCompletionAppendsVersionsAndOldPollingCannotOverwriteThem() {
        var c = seed();
        var first = fixed.retainBrowser(c.run(), "11111111-1111-1111-1111-111111111111", "a".repeat(64), c.input());
        assertThat(fixed.retainBrowser(c.run(), "11111111-1111-1111-1111-111111111111", "a".repeat(64), c.input()).id()).isEqualTo(first.id());
        var next = UUID.randomUUID().toString();
        jdbc.sql("insert into assistant_run(id,session_id,plan_id,idempotency_key,trace_id,status,created_at) values(:id,:session,:plan,:id,:id,'SUCCEEDED',CURRENT_TIMESTAMP)")
                .param("id", next).param("session", c.session()).param("plan", c.run()).update();
        assertThat(fixed.retainBrowser(next, "11111111-1111-1111-1111-111111111111", "a".repeat(64), c.input()).id()).isEqualTo(first.id());
        var second = fixed.retainBrowser(next, "22222222-2222-2222-2222-222222222222", "b".repeat(64), c.input());
        assertThat(second.version()).isEqualTo(first.version() + 1);
        assertThat(fixed.retainBrowser(c.run(), "11111111-1111-1111-1111-111111111111", "a".repeat(64), c.input()).id()).isEqualTo(first.id());
        assertThat(fixed.state(c.project(), c.session()).definition().id()).isEqualTo(second.id());
        assertThat(technicalArtifacts.list("DEFINITION", first.id())).isNotEmpty();
        assertThat(technicalArtifacts.list("DEFINITION", second.id())).isNotEmpty();
    }

    @Test void unchangedImplementationGetsANewVersionForANewWorkButNotForRetries() {
        var c = seed();
        var first = publish(c, "SQL", "select * from source");
        var next = UUID.randomUUID().toString();
        jdbc.sql("insert into assistant_run(id,session_id,plan_id,idempotency_key,trace_id,status,created_at) values(:id,:session,:plan,:id,:id,'RUNNING',CURRENT_TIMESTAMP)")
                .param("id", next).param("session", c.session()).param("plan", c.run()).update();
        var args = Map.<String, Object>of("implementation", implementation(c, "SQL", "select * from source"), "expected_version", first.version());
        var second = fixed.publish(next, args);
        assertThat(second.version()).isEqualTo(first.version() + 1);
        assertThat(second.hash()).isEqualTo(first.hash());
        assertThat(fixed.publish(next, args).id()).isEqualTo(second.id());
    }

    @Test void ambiguousDispatchCannotBeSilentlyRetriedOrReportedSuccessful() {
        var c = seed();
        var d = publish(c, "PROMPT", "固定提示词");
        var id = UUID.randomUUID().toString();
        var step = d.implementation().steps().getFirst();
        journal.begin(id, d.id(), d.implementation(), step, 0, Map.of());
        assertThatThrownBy(() -> journal.begin(id, d.id(), d.implementation(), step, 0, Map.of()))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        journal.interrupted(id, "未收到明确结果，不自动重试");
        journal.archive(c.project(), id);
        assertThat(journal.entries(id).getFirst().get("status")).isEqualTo("NEEDS_VERIFICATION");
        assertThat(technicalArtifacts.list("EXECUTION", id)).hasSize(1);
    }
    @org.springframework.boot.test.context.TestConfiguration
    static class Config {
        @org.springframework.context.annotation.Bean
        @org.springframework.context.annotation.Primary
        FakeWorker fixedTestWorker() { return new FakeWorker(); }
    }
    static class FakeWorker extends WorkerClient {
        final List<String> fetched = new java.util.concurrent.CopyOnWriteArrayList<>();
        @Override public Map<String,Object> fetchResearchSource(String url) {
            fetched.add(url);
            return Map.of("url",url,"text","fresh text for " + url);
        }
        volatile java.util.function.Function<Map<String,Object>, Map<String,Object>> generate = request -> Map.of("content","result");
        FakeWorker() { super("http://127.0.0.1:1"); }
        @Override public ParsedDocument parse(java.nio.file.Path path, String name) {
            return new ParsedDocument(name,"text/plain",name,0,List.of(),List.of());
        }
        @Override @SuppressWarnings("unchecked")
        public Map<String,Object> fixedWorkModel(String operation, Object request) {
            return operation.equals("snapshot") ? Map.of("provider","test","model","fixed") : generate.apply((Map<String,Object>)request);
        }
    }
    @MockitoBean DataTransformService transforms;

    @Test void publicationValidatesExistingParameterFieldsWithoutRunningTools() {
        var c=seed();
        files.createTextVersion(c.input(),1,"{\"topic\":\"news\",\"maxSources\":\"5\"}".getBytes());
        String code="""
            {"tool":"research.discover","version":1,"arguments":{
              "topic":{"$input":"source","as":"json","path":"/topic"},
              "maxSources":{"$input":"source","as":"json","path":"/maxSources"}}}
            """;
        assertThatThrownBy(() -> publish(c,"TOOL",code)).hasMessageContaining("参数校验失败").hasMessageContaining("maxSources");
        assertThat(fixed.state(c.project(),c.session()).definition()).isNull();
        files.createTextVersion(c.input(),2,"{\"topic\":\"news\",\"maxSources\":5}".getBytes());
        assertThat(publish(c,"TOOL",code).version()).isEqualTo(1);
        assertThat(fixed.state(c.project(),c.session()).runs()).isEmpty();
    }

    @Test void fixedFetchBindsNewInputAndKeepsEarlierOutput() throws Exception {
        var c=seed();
        files.createTextVersion(c.input(), 1, "https://example.org/old".getBytes());
        var d=publish(c,"TOOL","""
                {"tool":"research.fetch","version":1,"arguments":{"url":{"$input":"source"}}}
                """);
        fixed.requirePublished(c.run()); completeAgent(c);
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));
        var first=waitRun(c);
        assertThat(first.status()).isEqualTo("SUCCEEDED");
        var old=java.nio.file.Files.readString(files.filePath(first.stages().getFirst().output().resourceId(),1));
        files.createTextVersion(c.input(), 2, "https://example.org/new".getBytes());
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));
        var second=waitRun(c);
        assertThat(second.status()).isEqualTo("SUCCEEDED");
        assertThat(second.definitionId()).isEqualTo(first.definitionId());
        assertThat(second.stages().getFirst().inputs().getFirst().version()).isEqualTo(3);
        assertThat(second.stages().getFirst().output().resourceId()).isNotEqualTo(first.stages().getFirst().output().resourceId());
        assertThat(java.nio.file.Files.readString(files.filePath(first.stages().getFirst().output().resourceId(),1))).isEqualTo(old);
        assertThat(worker.fetched).contains("https://example.org/old","https://example.org/new");
    }

    @Test void businessContractIsVersionedAndOldRunsKeepTheirOwnGrouping() throws Exception {
        worker.generate = request -> Map.of("content", "readable business result");
        var c = seed();
        var steps = List.of(
                new FixedWorkDefinition.Step("prepare", "整理数据", "PROMPT", "整理输入", "prepared.md", List.of(new FixedWorkDefinition.Input("source", c.input(), null, null))),
                new FixedWorkDefinition.Step("summary", "形成结论", "PROMPT", "总结输入", "summary.md", List.of(new FixedWorkDefinition.Input("source", null, "prepare", null))));
        var group = new FixedWorkDefinition.BusinessStage("review", "检查业务成果", "形成结果", "核对内容", List.of("prepare", "summary"),
                List.of(new FixedWorkDefinition.Outcome("summary", "PRIMARY")));
        var first = fixed.publish(c.run(), Map.of("implementation", new FixedWorkDefinition("业务工作", steps, Map.of(), List.of(group)), "expected_version", 0));
        fixed.startForAgent(c.run());
        var finished = waitRun(c);
        assertThat(finished.status()).isEqualTo("SUCCEEDED");
        assertThat(finished.businessStages()).hasSize(1);
        assertThat(finished.businessStages().getFirst().outputs()).extracting(AgentWorkService.ResourceRef::role).containsExactly("INTERNAL", "PRIMARY");
        var renamed = new FixedWorkDefinition.BusinessStage("review", "重新检查", group.goal(), group.acceptance(), group.stepIds(), group.outcomes());
        var second = fixed.publish(c.run(), Map.of("implementation", new FixedWorkDefinition("业务工作", steps, Map.of(), List.of(renamed)), "expected_version", 1));
        assertThat(second.hash()).isNotEqualTo(first.hash());
        assertThat(fixed.state(c.project(), c.session()).runs().getFirst().businessStages().getFirst().title()).isEqualTo("检查业务成果");
    }

    @Test void businessModelingSkillCanSaveAndRepeatThreeMarkdownResultsThroughGenericExecution() throws Exception {
        var c = seed();
        files.createTextVersion(c.input(), 1, "申请由部门负责人审批".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        // Simulate only the model response; publish, execute, bind, store and replay real platform files.
        worker.generate = request -> {
            var inputs = (Map<?, ?>) request.get("inputs");
            String source = inputs.get("source").toString();
            return Map.of("content", "# " + request.get("prompt") + "\n\n" + source);
        };
        var names = List.of("业务梳理报告", "业务缺口报告", "业务流程图");
        var ids = List.of("report", "gaps", "flow");
        var steps = java.util.stream.IntStream.range(0, 3).mapToObj(i ->
            new FixedWorkDefinition.Step(ids.get(i), names.get(i), "PROMPT", names.get(i), names.get(i) + ".md",
                List.of(new FixedWorkDefinition.Input("source", c.input(), null, null)))).toList();
        var stage = new FixedWorkDefinition.BusinessStage("modeling", "业务梳理", "依据材料形成三个成果", "核对原文与范围", ids,
                ids.stream().map(id -> new FixedWorkDefinition.Outcome(id, "PRIMARY")).toList());
        var definition = fixed.publish(c.run(), Map.of("implementation", new FixedWorkDefinition("业务梳理", steps, Map.of(), List.of(stage)), "expected_version", 0));
        fixed.startForAgent(c.run());
        var first = waitRun(c);
        assertThat(first.status()).isEqualTo("SUCCEEDED");
        assertThat(first.businessStages().getFirst().outputs()).extracting(AgentWorkService.ResourceRef::role).containsExactly("PRIMARY", "PRIMARY", "PRIMARY");
        var firstOutputs = first.stages().stream().map(step -> step.output()).toList();
        for (int i = 0; i < 3; i++) {
            assertThat(java.nio.file.Files.readString(files.filePath(firstOutputs.get(i).resourceId(), firstOutputs.get(i).version())))
                    .contains(names.get(i), "部门负责人审批");
        }
        completeAgent(c);
        files.createTextVersion(c.input(), 2, "申请由财务负责人审批".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        fixed.start(c.project(), c.session(), new FixedWorkService.Start(definition.id(), UUID.randomUUID().toString()));
        var replay = waitRun(c);
        assertThat(replay.status()).isEqualTo("SUCCEEDED");
        assertThat(replay.definitionId()).isEqualTo(first.definitionId());
        for (int i = 0; i < 3; i++) {
            var artifact = replay.stages().get(i).output();
            assertThat(java.nio.file.Files.readString(files.filePath(artifact.resourceId(), artifact.version())))
                    .contains(names.get(i), "财务负责人审批").doesNotContain("部门负责人审批");
            assertThat(java.nio.file.Files.readString(files.filePath(firstOutputs.get(i).resourceId(), firstOutputs.get(i).version())))
                    .contains("部门负责人审批");
        }
    }

    @Test void completionRequiresPublishedImplementationAndRejectsUnsafeTools() {
        var c=seed();
        assertThatThrownBy(() -> fixed.requirePublished(c.run())).isInstanceOf(FixedWorkService.UnpublishedWork.class);
        assertThatThrownBy(() -> publish(c,"TOOL","{\"tool\":\"resource.delete\",\"version\":1,\"arguments\":{}}"))
                .hasMessageContaining("不受支持");
    }

    @Test void waitingInteractionProjectsOnlyItsOwnRunAndStopsOnTerminalState() {
        var c = seed();
        var definition = publish(c, "PROMPT", "Summarize");
        var id = UUID.randomUUID().toString();
        jdbc.sql("""
                insert into fixed_work_run(id,definition_id,session_id,request_id,status,snapshot_json,stages_json,error,created_at)
                values(:id,:definition,:session,:id,'RUNNING','{}',:stages,'',CURRENT_TIMESTAMP)
                """).param("id", id).param("definition", definition.id()).param("session", c.session())
                .param("stages", "[{\"id\":\"s1\",\"title\":\"处理数据\",\"status\":\"RUNNING\",\"inputs\":[],\"output\":null,\"error\":\"\"}]").update();
        interactions.record(id, new FixedInteractionService.Interaction("s1", "test-provider", "task-1", 2, "WAITING_INPUT", "需要确认", false));
        var run = fixed.state(c.project(), c.session()).runs().getFirst();
        assertThat(run.status()).isEqualTo("WAITING_INPUT");
        assertThat(run.stages().getFirst().status()).isEqualTo("WAITING_INPUT");
        assertThat(run.businessStages().getFirst().status()).isEqualTo("WAITING_INPUT");
        assertThatThrownBy(() -> interactions.control(id, "other-task", 2, "resume")).hasMessageContaining("待办已变化");
        assertThatThrownBy(() -> interactions.control(id, "task-1", 1, "resume")).hasMessageContaining("待办已变化");
        var other = seed();
        assertThatThrownBy(() -> fixed.controlInteraction(other.project(), other.session(), id, "task-1", 2, "resume"))
                .hasMessageContaining("执行记录不存在");
        jdbc.sql("update fixed_work_run set status='FAILED' where id=:id").param("id", id).update();
        assertThat(fixed.state(c.project(), c.session()).runs().getFirst().interaction()).isNull();
        assertThatThrownBy(() -> fixed.controlInteraction(c.project(), c.session(), id, "task-1", 2, "resume"))
                .hasMessageContaining("没有待处理事项");
    }

    @Test void completionRejectsForeignOrMissingImplementationReference() {
        var current = seed();
        var other = seed();
        var definition = publish(other, "PROMPT", "Summarize input");
        for (var id : List.of(definition.id(), UUID.randomUUID().toString())) {
            jdbc.sql("update assistant_run set effects_json=:effects where id=:id")
                    .param("effects", "{\"fixedImplementationId\":\"" + id + "\"}")
                    .param("id", current.run()).update();
            assertThatThrownBy(() -> fixed.requirePublished(current.run())).hasMessageContaining("不属于当前工作");
        }
    }

    @Test void failedFixedAttemptDoesNotReplaceActiveAgentRecovery() throws Exception {
        worker.generate = request -> { throw new IllegalStateException("模型生成超时"); };
        var c = seed();
        publish(c, "PROMPT", "固定提示词");
        fixed.startForAgent(c.run());
        assertThat(waitRun(c).status()).isEqualTo("FAILED");
        var stage = new AgentWorkService.Stage("business", "整理资料", "RUNNING", "正在恢复", "", List.of(), List.of());
        var work = new AgentWorkService.Work(c.run(), c.session(), "整理资料", "RUNNING", "", "整理资料", Instant.now().minusSeconds(60), List.of(stage), Map.of());
        assertThat(fixed.overlay(c.project(), work)).isEqualTo(work);
        var ended = new AgentWorkService.Work(c.run(), c.session(), "整理资料", "FAILED", "", "整理资料", work.createdAt(), List.of(stage), Map.of());
        assertThat(fixed.overlay(c.project(), ended).status()).isEqualTo("FAILED");
    }

    @Test void agentCanExecutePublishedWorkWithoutEndingItsConversation() throws Exception {
        worker.generate = request -> Map.of("content", "result");
        var c = seed();
        var d = publish(c, "PROMPT", "Summarize the input without tools");
        assertThatThrownBy(() -> fixed.start(c.project(), c.session(),
                new FixedWorkService.Start(d.id(), UUID.randomUUID().toString())))
                .hasMessageContaining("Agent正在修改");
        AssistantToolContracts.validate("work.execute_implementation", Map.of());
        var first = fixed.startForAgent(c.run());
        assertThat(waitRun(c).status()).isEqualTo("SUCCEEDED");
        assertThat(fixed.startForAgent(c.run()).id()).isEqualTo(first.id());
        assertThat(fixed.state(c.project(), c.session()).definition().verified()).isTrue();
        var revised = new FixedWorkDefinition(d.implementation().title(), List.of(
                new FixedWorkDefinition.Step("analysis", "Revised analysis", "PROMPT", "Produce a shorter summary",
                        "revised.md", List.of(new FixedWorkDefinition.Input("source", c.input(), null, null)))), Map.of());
        fixed.publish(c.run(), Map.of("implementation", revised, "expected_version", 1));
        assertThat(fixed.startForAgent(c.run()).id()).isNotEqualTo(first.id());
        assertThat(waitRun(c).status()).isEqualTo("SUCCEEDED");
        completeAgent(c);
        assertThatThrownBy(() -> fixed.startForAgent(c.run())).isInstanceOf(RuntimeException.class);
    }

    @Test void implementationFollowsProjectCreatedDuringTheConversation() {
        var c=seed(); var target=projects.create("新建工作项目", "").id();
        jdbc.sql("update assistant_run set effects_json=:effects where id=:id")
                .param("effects","{\"currentProjectId\":\""+target+"\"}").param("id",c.run()).update();
        jdbc.sql("update assistant_session set project_id=:project where id=:id")
                .param("project",target).param("id",c.session()).update();
        var def=new FixedWorkDefinition("新项目采集",List.of(new FixedWorkDefinition.Step("fetch","采集网页","TOOL",
                "{\"tool\":\"research.fetch\",\"version\":1,\"arguments\":{\"url\":\"https://example.org\"}}","snapshot.json",List.of())),Map.of());
        var published=fixed.publish(c.run(),Map.of("implementation",def,"expected_version",0));
        assertThat(fixed.state(target,c.session()).definition().id()).isEqualTo(published.id());
        assertThat(fixed.state(c.project(),c.session()).definition()).isNull();
    }

    record Context(String project, String session, String run, String input) { }
    Context seed() {
        var project = projects.create("固定执行测试", "").id();
        var session = assistant.createSession(project, "固定执行").id();
        var id = UUID.randomUUID().toString();
        jdbc.sql("""
                insert into assistant_context_snapshot(id,session_id,project_id,page,selection_json,allowed_resource_ids_json,resource_versions_json,context_hash,expires_at,created_at)
                values (:id,:session,:project,'project-home','{}','[]','{}','hash',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """).param("id",id).param("session",session).param("project",project).update();
        jdbc.sql("""
                insert into assistant_plan(id,session_id,context_snapshot_id,goal,summary,version,plan_hash,risk_level,status,affected_resources_json,expires_at,created_at,execution_mode)
                values (:id,:session,:id,'测试','',1,'hash','READ_ONLY','RUNNING','[]',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'AUTO')
                """).param("id",id).param("session",session).update();
        jdbc.sql("""
                insert into assistant_run(id,session_id,plan_id,idempotency_key,trace_id,status,created_at,gateway_token)
                values (:id,:session,:id,:id,:id,'RUNNING',CURRENT_TIMESTAMP,'token')
                """).param("id",id).param("session",session).update();
        var file = files.upload(project, null, new MockMultipartFile("file","input.csv","text/csv","amount\n10\n".getBytes()));
        return new Context(project, session, id, file.id());
    }
    FixedWorkDefinition implementation(Context c, String kind, String code) {
        return new FixedWorkDefinition("固定业务流程", List.of(new FixedWorkDefinition.Step("s1", "处理数据", kind, code, "result",
                List.of(new FixedWorkDefinition.Input("source",c.input(),null,null)))), Map.of());
    }
    FixedWorkService.Definition publish(Context c, String kind, String code) {
        return fixed.publish(c.run(), Map.of("implementation",implementation(c, kind, code),"expected_version",0));
    }
    void completeAgent(Context c) { jdbc.sql("update assistant_run set status='SUCCEEDED' where id=:id").param("id",c.run()).update(); }
    FixedWorkService.Run waitRun(Context c) throws Exception {
        for (int i=0;i<100;i++) {
            var run = fixed.state(c.project(),c.session()).runs().getFirst();
            if (Set.of("SUCCEEDED","FAILED","CANCELED").contains(run.status())) return run;
            Thread.sleep(30);
        }
        throw new AssertionError("run did not finish");
    }
    @Test void frozenSqlUsesLatestSavedInputWithoutRegeneratingAndRetainsRuns() throws Exception {
        var c=seed(); var sql="select amount * 2 as amount from source";
        var definition=publish(c,"SQL",sql); completeAgent(c);
        when(transforms.execute(eq(c.project()),anyMap(),anyMap())).thenAnswer(call -> {
            Map<String,Object> config=call.getArgument(1); Map<String,Map<String,Object>> upstream=call.getArgument(2);
            assertThat(config.get("script")).isEqualTo(sql);
            var input=upstream.get("source");
            var text=java.nio.file.Files.readString(files.filePath(c.input(), (Integer)input.get("version")));
            var output=files.importBytes(c.project(),"out.csv","text/csv",text.getBytes());
            return new DataTransformService.ExecutionResult(output,Map.of(),Map.of());
        });
        var request=new FixedWorkService.Start(definition.id(),UUID.randomUUID().toString());
        var first=fixed.start(c.project(),c.session(),request); var finished=waitRun(c);
        assertThat(finished.status()).isEqualTo("SUCCEEDED");
        assertThat(fixed.start(c.project(),c.session(),request).id()).isEqualTo(first.id());
        assertThat(finished.snapshot().get("s1/source").version()).isEqualTo(1);
        files.upload(c.project(),c.input(),new MockMultipartFile("file","input.csv","text/csv","amount\n20\n".getBytes()));
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(definition.id(),UUID.randomUUID().toString()));
        var second=waitRun(c);
        assertThat(second.status()).isEqualTo("SUCCEEDED");
        assertThat(second.snapshot().get("s1/source").version()).isEqualTo(2);
        assertThat(second.stages().getFirst().output().resourceId()).isNotEqualTo(finished.stages().getFirst().output().resourceId());
        assertThat(fixed.state(c.project(),c.session()).definition().hash()).isEqualTo(definition.hash());
        assertThat(fixed.state(c.project(),c.session()).definition().verified()).isTrue();
        verify(transforms,never()).generate(anyString(),any());
    }
    @Test void failureDoesNotRepairSqlOrRunDownstream() throws Exception {
        var c=seed(); var d=publish(c,"SQL","select missing_column from source"); completeAgent(c);
        when(transforms.execute(eq(c.project()),anyMap(),anyMap())).thenThrow(new IllegalArgumentException("missing_column不存在"));
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));
        var run=waitRun(c);
        assertThat(run.status()).isEqualTo("FAILED"); assertThat(run.error()).contains("missing_column");
        assertThat(fixed.state(c.project(),c.session()).definition().verified()).isFalse();
        verify(transforms,never()).generate(anyString(),any());
    }
    @Test void fixedPromptUsesSnapshotAndCanBeInterruptedWithoutOutput() throws Exception {
        var c=seed(); var entered=new CountDownLatch(1);
        var d=publish(c,"PROMPT","Summarize inputs only."); completeAgent(c);
        worker.generate = request -> {
            assertThat(request.get("prompt")).isEqualTo("Summarize inputs only.");
            assertThat(request.get("snapshot")).isEqualTo(Map.of("provider","test","model","fixed"));
            entered.countDown(); try { Thread.sleep(10000); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new java.util.concurrent.CancellationException(); } return Map.of("content","must not be saved");
        };
        var run=fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));
        assertThat(entered.await(3,TimeUnit.SECONDS)).isTrue();
        var queued=fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));
        assertThat(queued.status()).isEqualTo("QUEUED");
        fixed.cancel(c.project(),c.session(),queued.id());
        fixed.cancel(c.project(),c.session(),run.id());
        assertThat(waitRun(c).status()).isEqualTo("CANCELED");
        assertThat(waitRun(c).stages().getFirst().output()).isNull();
    }
    @Test void versionConflictAndOtherUserAreRejected() {
        var c=seed(); var d=publish(c,"SQL","select * from source");
        assertThatThrownBy(() -> publish(c,"SQL","select amount from source")).hasMessageContaining("版本已变化");
        var updated=fixed.publish(c.run(),Map.of("implementation",implementation(c,"SQL","select amount from source"),"expected_version",1));
        assertThat(updated.version()).isEqualTo(2); assertThat(updated.hash()).isNotEqualTo(d.hash());
        try(var ignored=ActorContext.bind("other-user")) {
            assertThatThrownBy(() -> fixed.state(c.project(),c.session())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> fixed.publish(c.run(),Map.of("implementation",implementation(c,"SQL","select * from source")))).isInstanceOf(IllegalArgumentException.class);
        }
    }
    @Test void rejectsCyclesAndUnsupportedExecutionKinds() {
        var cyclic=new FixedWorkDefinition("test",List.of(new FixedWorkDefinition.Step("s","step","SQL","select * from source","out",List.of(new FixedWorkDefinition.Input("source",null,"s",null)))),Map.of());
        assertThatThrownBy(cyclic::validate).hasMessageContaining("前序");
        var c=seed(); assertThatThrownBy(() -> publish(c,"AGENT","do anything")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void previousOutputBindingReadsManualEditsWithoutOverwritingOldOutput() throws Exception {
        var c=seed();
        var implementation=new FixedWorkDefinition("可编辑底稿", List.of(new FixedWorkDefinition.Step("s1","汇总","PROMPT","保留人工说明再汇总","summary.md",
                List.of(new FixedWorkDefinition.Input("draft",c.input(),null,"s1")))),Map.of());
        var definition=fixed.publish(c.run(),Map.of("implementation",implementation,"expected_version",0)); completeAgent(c);
        worker.generate = request -> Map.of("content","first result");
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(definition.id(),UUID.randomUUID().toString()));
        var first=waitRun(c); assertThat(first.status()).isEqualTo("SUCCEEDED");
        var output=first.stages().getFirst().output();
        files.upload(c.project(),output.resourceId(),new MockMultipartFile("file","summary.md","text/markdown","human edits".getBytes()));
        worker.generate = request -> {
            assertThat(request.get("inputs")).isEqualTo(Map.of("draft","human edits"));
            return Map.of("content","new result preserving human edits");
        };
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(definition.id(),UUID.randomUUID().toString()));
        var second=waitRun(c); assertThat(second.status()).isEqualTo("SUCCEEDED");
        assertThat(second.snapshot().get("s1/draft").version()).isEqualTo(2);
        assertThat(java.nio.file.Files.readString(files.filePath(output.resourceId(),2))).isEqualTo("human edits");
        assertThat(second.stages().getFirst().output().resourceId()).isNotEqualTo(output.resourceId());
    }

    @Test void queueRetainsDistinctInputsDeduplicatesAndExecutesInOrder() throws Exception {
        var c=seed(); var d=publish(c,"PROMPT","queue"); completeAgent(c);
        var entered=new CountDownLatch(1); var release=new CountDownLatch(1);
        var seen=new java.util.concurrent.CopyOnWriteArrayList<String>();
        worker.generate=request->{
            String text=((Map<?,?>)request.get("inputs")).get("source").toString(); seen.add(text);
            if(text.equals("first")) { entered.countDown(); try { release.await(5,TimeUnit.SECONDS); } catch(InterruptedException e) { throw new RuntimeException(e); } }
            return Map.of("content",text);
        };
        try {
            var first=fixed.submitInput(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()),c.input(),"first","default","");
            assertThat(entered.await(3,TimeUnit.SECONDS)).isTrue();
            var key=UUID.randomUUID().toString();
            var second=fixed.submitInput(c.project(),c.session(),new FixedWorkService.Start(d.id(),key),c.input(),"second","default","");
            assertThat(second.status()).isEqualTo("QUEUED"); assertThat(second.queuePosition()).isEqualTo(2);
            assertThat(fixed.submitInput(c.project(),c.session(),new FixedWorkService.Start(d.id(),key),c.input(),"second","default","").id()).isEqualTo(second.id());
            assertThat(second.snapshot()).isNotEqualTo(first.snapshot());
            release.countDown(); fixed.dispatchQueued();
            assertThat(waitRun(c).status()).isEqualTo("SUCCEEDED");
            assertThat(seen).containsExactly("first","second");
        } finally { release.countDown(); }
    }
    @Test void recoveryReusesSuccessfulOutputAndPreservesHistory() throws Exception {
        var c=seed(); var calls=new java.util.concurrent.ConcurrentHashMap<String,Integer>();
        var impl=new FixedWorkDefinition("Recovery",List.of(
                new FixedWorkDefinition.Step("a","Extract","PROMPT","extract","a.md",List.of(new FixedWorkDefinition.Input("source",c.input(),null,null))),
                new FixedWorkDefinition.Step("b","Report","PROMPT","report","b.md",List.of(new FixedWorkDefinition.Input("data",null,"a",null)))),Map.of());
        var d=fixed.publish(c.run(),Map.of("implementation",impl,"expected_version",0)); completeAgent(c);
        worker.generate=request->{var prompt=request.get("prompt").toString();int n=calls.merge(prompt,1,Integer::sum);
            if(prompt.equals("report")&&n==1)throw new IllegalStateException("temporary provider failure");return Map.of("content",prompt+" output");};
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));
        var failed=waitRun(c);assertThat(failed.status()).isEqualTo("FAILED");assertThat(failed.canResume()).isTrue();
        for(int i=0;i<100&&technicalArtifacts.list("EXECUTION",failed.id()).isEmpty();i++)Thread.sleep(20);
        var request=new FixedWorkService.Resume(UUID.randomUUID().toString());
        var recovered=fixed.resume(c.project(),c.session(),failed.id(),request);
        assertThat(fixed.resume(c.project(),c.session(),failed.id(),request).id()).isEqualTo(recovered.id());
        var done=waitRun(c);assertThat(done.status()).isEqualTo("SUCCEEDED");assertThat(done.parentRunId()).isEqualTo(failed.id());
        assertThat(done.stages().getFirst().output()).isEqualTo(failed.stages().getFirst().output());
        assertThat(calls).containsEntry("extract",1).containsEntry("report",2);
        assertThat(fixed.state(c.project(),c.session()).runs().stream().filter(r->r.id().equals(failed.id())).findFirst().orElseThrow().status()).isEqualTo("FAILED");
    }
    @Test void failedQualityBlocksDownstreamAndRecoveryRechecksTheSavedOutput() throws Exception {
        var c=seed(); var downstream=new java.util.concurrent.atomic.AtomicInteger();
        var impl=new FixedWorkDefinition("Checked",List.of(
                new FixedWorkDefinition.Step("a","Extract","PROMPT","extract","a.md",List.of(new FixedWorkDefinition.Input("source",c.input(),null,null))),
                new FixedWorkDefinition.Step("b","Report","PROMPT","report","b.md",List.of(new FixedWorkDefinition.Input("data",null,"a",null)))),Map.of(),List.of(),List.of(),null,
                List.of(new FixedWorkDefinition.QualityCheck("a","JSON_REQUIRED","/total",null),new FixedWorkDefinition.QualityCheck("a","JSON_EQUALS","/total","10")));
        var d=fixed.publish(c.run(),Map.of("implementation",impl,"expected_version",0));completeAgent(c);
        worker.generate=request->{if(request.get("prompt").equals("report"))downstream.incrementAndGet();return Map.of("content","{}");};
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));
        var failed=waitRun(c);assertThat(failed.status()).isEqualTo("FAILED");assertThat(failed.quality().status()).isEqualTo("FAILED");assertThat(downstream).hasValue(0);
        assertThat(failed.stages().getFirst().output()).isNotNull();
        for(int i=0;i<100&&technicalArtifacts.list("EXECUTION",failed.id()).isEmpty();i++)Thread.sleep(20);
        worker.generate=request->Map.of("content","{\"total\":10}");
        fixed.resume(c.project(),c.session(),failed.id(),new FixedWorkService.Resume(UUID.randomUUID().toString()));
        var done=waitRun(c);assertThat(done.status()).isEqualTo("SUCCEEDED");assertThat(done.quality().status()).isEqualTo("PASSED");
        assertThat(done.quality().checks()).allMatch(FixedWorkQuality.Check::passed);
    }
    @Test void ambiguousExternalStepCannotBeResumed() {
        var c=seed();var d=fixed.retainBrowser(c.run(),UUID.randomUUID().toString(),"a".repeat(64),c.input());completeAgent(c);
        var step=d.implementation().steps().getFirst(); var id=UUID.randomUUID().toString();
        jdbc.sql("insert into fixed_work_run(id,definition_id,session_id,request_id,status,snapshot_json,stages_json,error,created_at) values(:id,:definition,:session,:id,'FAILED','{}',:stages,'unknown result',CURRENT_TIMESTAMP)")
                .param("id",id).param("definition",d.id()).param("session",c.session())
                .param("stages",json.writeValueAsString(List.of(new FixedWorkService.StageResult(step.id(),step.title(),"RUNNING",List.of(),null,"")))).update();
        var failed=fixed.state(c.project(),c.session()).runs().getFirst();assertThat(failed.canResume()).isFalse();
        assertThatThrownBy(()->fixed.resume(c.project(),c.session(),id,new FixedWorkService.Resume(UUID.randomUUID().toString()))).hasMessageContaining("不能自动重放");
    }


    @Test void failedBrowserReadWithTerminalNoSubmissionReceiptCanResume() {
        var c=seed();var d=fixed.retainBrowser(c.run(),UUID.randomUUID().toString(),"a".repeat(64),c.input());completeAgent(c);
        var step=d.implementation().steps().getFirst();var id=UUID.randomUUID().toString();
        jdbc.sql("insert into fixed_work_run(id,definition_id,session_id,request_id,status,snapshot_json,stages_json,error,created_at) values(:id,:definition,:session,:id,'FAILED','{}',:stages,'read failure',CURRENT_TIMESTAMP)")
                .param("id",id).param("definition",d.id()).param("session",c.session())
                .param("stages",json.writeValueAsString(List.of(new FixedWorkService.StageResult(step.id(),step.title(),"FAILED",List.of(),null,"read failure")))).update();
        var task=UUID.randomUUID().toString();
        var evidence=Map.of("status",Map.of("state","failed"),"metadata",Map.of("executionProgress",Map.of("submissionState","NOT_STARTED","verificationState","PENDING")));
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result,reconciled) values(:id,:step,'default',:session,:result,true)")
                .param("id",task).param("step",id+":"+step.id()).param("session",c.session()).param("result",json.writeValueAsString(evidence)).update();
        var run=fixed.state(c.project(),c.session()).runs().getFirst();assertThat(run.canResume()).isTrue();assertThatCode(()->fixed.assertNoUnverifiedSubmission(c.session())).doesNotThrowAnyException();
        jdbc.sql("update browser_agent_task set last_result=:result where task_id=:id").param("id",task).param("result",json.writeValueAsString(Map.of("status",Map.of("state","working"),"metadata",evidence.get("metadata")))).update();
        assertThat(fixed.state(c.project(),c.session()).runs().getFirst().canResume()).isFalse();
    }

    @Test void restartPreservesQueuedSubmissionsButNeverReplaysDispatchedWork() throws Exception {
        var c=seed();var d=publish(c,"PROMPT","restart");completeAgent(c);
        var stopped=UUID.randomUUID().toString();var queued=UUID.randomUUID().toString();
        var stage=new FixedWorkService.StageResult("s1","处理数据","PENDING",List.of(),null,"");
        var snapshot=Map.of("s1/source",new FixedWorkService.Bound(c.input(),1,"input.csv","FILE"));
        for(var item:List.of(List.of(stopped,"RUNNING"),List.of(queued,"QUEUED"))) {
            jdbc.sql("insert into fixed_work_run(id,definition_id,session_id,request_id,status,snapshot_json,stages_json,error,created_at) values(:id,:definition,:session,:id,:status,:snapshot,:stages,'',CURRENT_TIMESTAMP)")
                    .param("id",item.get(0)).param("definition",d.id()).param("session",c.session()).param("status",item.get(1))
                    .param("snapshot",json.writeValueAsString(snapshot)).param("stages",json.writeValueAsString(List.of(item.get(1).equals("RUNNING") ? new FixedWorkService.StageResult("s1","处理数据","RUNNING",List.of(),null,"") : stage))).update();
        }
        var calls=new java.util.concurrent.atomic.AtomicInteger();worker.generate=request->{calls.incrementAndGet();return Map.of("content","ok");};
        fixed.recoverInterruptedRuns();fixed.dispatchQueued();
        for(int i=0;i<150&&!"SUCCEEDED".equals(jdbc.sql("select status from fixed_work_run where id=:id").param("id",queued).query(String.class).single());i++)Thread.sleep(20);
        assertThat(jdbc.sql("select status from fixed_work_run where id=:id").param("id",stopped).query(String.class).single()).isEqualTo("FAILED");
        assertThat(jdbc.sql("select status from fixed_work_run where id=:id").param("id",queued).query(String.class).single()).isEqualTo("SUCCEEDED");
        assertThat(calls).hasValue(1);
        assertThat(fixed.authorizedRun(c.project(),c.session(),stopped).stages().getFirst().status()).isEqualTo("FAILED");
    }


    @Test void queuedRoundBindsThePrecedingCompletedOutputAtDispatch() throws Exception {
        var c=seed();
        var impl=new FixedWorkDefinition("Continuous result",List.of(new FixedWorkDefinition.Step("s1","Update","PROMPT","update","result.md",
                List.of(new FixedWorkDefinition.Input("source",c.input(),null,"s1")))),Map.of());
        var d=fixed.publish(c.run(),Map.of("implementation",impl,"expected_version",0));completeAgent(c);
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var seen=new java.util.concurrent.CopyOnWriteArrayList<String>();
        worker.generate=request->{String text=((Map<?,?>)request.get("inputs")).get("source").toString();seen.add(text);
            if(seen.size()==1){entered.countDown();try{release.await(5,TimeUnit.SECONDS);}catch(InterruptedException e){throw new RuntimeException(e);}}
            return Map.of("content","updated result");};
        try {
            fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));assertThat(entered.await(3,TimeUnit.SECONDS)).isTrue();
            fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));release.countDown();
            assertThat(waitRun(c).status()).isEqualTo("SUCCEEDED");assertThat(seen).hasSize(2);assertThat(seen.get(1)).isEqualTo("updated result");
        } finally {release.countDown();}
    }

    @Autowired SupportFeedbackController support;
    @Autowired ExperienceMetricsController metrics;
    private String originalBrowserTask(Context c, String state, Map<String,Object> metadata) {
        var step=UUID.randomUUID().toString(); var task=UUID.randomUUID().toString();
        jdbc.sql("insert into assistant_plan_step(id,plan_id,step_order,tool_name,tool_mode,title,description,arguments_json,risk_level,requires_confirmation,status) values(:id,:plan,1,'browser.delegate','WRITE','browser','','{}','READ_ONLY',false,'SUCCEEDED')")
                .param("id",step).param("plan",c.run()).update();
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result,reconciled) values(:id,:step,'default',:session,:result,true)")
                .param("id",task).param("step",step).param("session",c.session()).param("result",json.writeValueAsString(Map.of("status",Map.of("state",state),"metadata",metadata))).update();
        completeAgent(c);return task;
    }
    @Test void boundBrowserBusinessStagesKeepTheirOrderAndShareOneAtomicExecution() {
        var c=seed();var source=UUID.randomUUID().toString();var hash="a".repeat(64);
        var stages=List.of(new AgentWorkService.Stage("read","读取数据","PENDING","","",List.of(),List.of()),
                new AgentWorkService.Stage("analyze","分析内容","PENDING","","",List.of(),List.of()),
                new AgentWorkService.Stage("report","生成报告","PENDING","","",List.of(),List.of()));
        jdbc.sql("insert into agent_work(run_id,stages_json) values(:run,:stages)").param("run",c.run()).param("stages",json.writeValueAsString(stages)).update();
        completeAgent(c);
        assertThatThrownBy(()->fixed.retainBrowser(c.run(),source,hash,c.input())).hasMessageContaining("业务工序绑定");
        var definition=fixed.retainBrowser(c.run(),source,hash,c.input(),List.of("read","analyze","report"));
        assertThat(definition.implementation().steps()).hasSize(1);
        assertThat(definition.implementation().businessStages()).extracting(FixedWorkDefinition.BusinessStage::id).containsExactly("read","analyze","report");
        var output=new FixedWorkService.Bound("output",1,"report.md","KNOWLEDGE_FILE");
        var projected=BusinessWorkProjection.project(definition.implementation(),List.of(new FixedWorkService.StageResult("browser","browser","SUCCEEDED",List.of(),output,"")));
        assertThat(projected).extracting(AgentWorkService.Stage::status).containsExactly("SUCCEEDED","SUCCEEDED","SUCCEEDED");
        assertThat(projected.getFirst().outputs()).isEmpty();assertThat(projected.getLast().outputs()).hasSize(1);
    }

    @Test void preparationStateIsReadOnlyAndDoesNotStartAnArchiveOrBusinessRun() {
        var c=seed();var id=originalBrowserTask(c,"completed",Map.of("procedureState","FINALIZING"));
        var state=fixed.state(c.project(),c.session());
        assertThat(state.preparation().state()).isEqualTo("FINALIZING");assertThat(state.preparation().sourceTaskId()).isEqualTo(id);
        assertThat(state.definition()).isNull();assertThat(state.runs()).isEmpty();
        verify(browserValidation,never()).control(anyString(),anyString(),anyInt());verify(browserValidation,never()).start(anyString(),anyMap());
    }

    @Test void incompleteReadOnlySourceHasBusinessContinuationAndNeverStartsCompiler() {
        var c=seed();var task=originalBrowserTask(c,"failed",Map.of("partialResults",true));
        when(browserValidation.sourceSubmissionState(task,c.session())).thenReturn("NOT_STARTED");
        var result=fixed.checkAndRepair(c.project(),c.session(),new FixedWorkService.RepairRequest(""));
        assertThat(result.nextAction()).isEqualTo("CONTINUE_BUSINESS");
        assertThat(result.sourceTaskId()).isEqualTo(task);assertThat(result.sourceGoal()).isEqualTo("测试");
        assertThat(result.ready()).isFalse();assertThat(fixed.state(c.project(),c.session()).definition()).isNull();
        verify(browserValidation,never()).control(anyString(),anyString(),anyInt());
        verify(browserValidation,never()).start(anyString(),anyMap());
    }
    @Test void ambiguousSourceCannotBeContinuedOrCompiled() {
        var c=seed();var task=originalBrowserTask(c,"failed",Map.of("sourceSubmissionState","DISPATCHED","partialResults",true));
        var result=fixed.checkAndRepair(c.project(),c.session(),new FixedWorkService.RepairRequest(""));
        assertThat(result.nextAction()).isEqualTo("VERIFY_SOURCE");
        verify(browserValidation,never()).control(anyString(),anyString(),anyInt());
        verify(browserValidation,never()).start(anyString(),anyMap());
    }
    @Test void completedSourceUsesArchiveToolAndPendingCompilationIsPolled() {
        var c=seed();var task=originalBrowserTask(c,"completed",Map.of("procedureState","FINALIZING"));
        when(browserValidation.status(task)).thenReturn(Map.of("procedureState","FINALIZING"));
        var result=fixed.checkAndRepair(c.project(),c.session(),new FixedWorkService.RepairRequest(""));
        assertThat(result.nextAction()).isEqualTo("WAIT_ARCHIVE");
        verify(browserValidation).status(task);verify(browserValidation,never()).control(anyString(),anyString(),anyInt());
        verify(browserValidation,never()).start(anyString(),anyMap());
    }
    @Test void missingArchiveUsesOriginalCompletedTaskRatherThanGenericRepairPrompt() {
        var c=seed();var task=originalBrowserTask(c,"completed",Map.of());
        when(browserValidation.control(task,"finalize",0)).thenReturn(Map.of("procedureState","NEEDS_REVIEW","procedureIssue","缺少结果凭据"));
        var result=fixed.checkAndRepair(c.project(),c.session(),new FixedWorkService.RepairRequest(""));
        assertThat(result.nextAction()).isEqualTo("REVIEW_ARCHIVE");assertThat(result.message()).contains("缺少结果凭据");
        verify(browserValidation).control(task,"finalize",0);verify(browserValidation,never()).start(anyString(),anyMap());
    }

    @Test void checkRepairDoesNotExecuteHealthyWorkOrInventSuccess() {
        var c=seed();var d=publish(c,"PROMPT","summarize");completeAgent(c);
        var report=fixed.checkAndRepair(c.project(),c.session(),new FixedWorkService.RepairRequest(d.id()));
        assertThat(report.ready()).isTrue();assertThat(report.repaired()).isEmpty();
        assertThat(fixed.state(c.project(),c.session()).runs()).isEmpty();
        assertThat(fixed.state(c.project(),c.session()).definition().verified()).isFalse();
        assertThat(fixed.checkAndRepair(c.project(),c.session(),new FixedWorkService.RepairRequest(d.id())).definitionId()).isEqualTo(d.id());
        verify(browserValidation,never()).start(anyString(),anyMap());
    }
    @Test void checkRepairReportsMissingInputsForAgentWithoutGuessingReplacement() throws Exception {
        var c=seed();var d=publish(c,"PROMPT","summarize");completeAgent(c);java.nio.file.Files.delete(files.filePath(c.input(),1));
        var report=fixed.checkAndRepair(c.project(),c.session(),new FixedWorkService.RepairRequest(d.id()));
        assertThat(report.ready()).isFalse();assertThat(report.issues()).isNotEmpty();assertThat(report.message()).contains("Agent");
        assertThat(fixed.state(c.project(),c.session()).definition().id()).isEqualTo(d.id());assertThat(fixed.state(c.project(),c.session()).runs()).isEmpty();
    }
    @Test void checkRepairRetainsAmbiguousSubmissionAndDoesNotWriteHumanReview() throws Exception {
        var c=seed();var d=publish(c,"PROMPT","summary");completeAgent(c);
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));var run=waitRun(c);
        jdbc.sql("update fixed_work_run set status='FAILED' where id=:id").param("id",run.id()).update();
        var task=UUID.randomUUID().toString();var evidence=json.writeValueAsString(Map.of("metadata",Map.of("executionProgress",Map.of("submissionState","DISPATCHED","verificationState","PENDING"))));
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values(:id,:step,'default',:session,:result)")
            .param("id",task).param("step",run.id()+":browser").param("session",c.session()).param("result",evidence).update();
        var report=fixed.checkAndRepair(c.project(),c.session(),new FixedWorkService.RepairRequest(d.id()));
        assertThat(report.ready()).isFalse();assertThat(report.message()).contains("可靠回执");
        assertThat(reviews.list(c.project(),c.session(),run.id())).isEmpty();assertThat(fixed.state(c.project(),c.session()).runs()).hasSize(1);
        assertThat(fixed.authorizedRun(c.project(),c.session(),run.id()).status()).isEqualTo("FAILED");
        verify(browserValidation).executionProgress(c.session(),run.id());verify(browserValidation,never()).start(anyString(),anyMap());
    }
    @Test void checkRepairRejectsBusyStaleAndForeignWork() {
        var c=seed();var d=publish(c,"PROMPT","summary");
        assertThatThrownBy(()->fixed.checkAndRepair(c.project(),c.session(),new FixedWorkService.RepairRequest(d.id()))).hasMessageContaining("仍在处理");
        completeAgent(c);
        assertThatThrownBy(()->fixed.checkAndRepair(c.project(),c.session(),new FixedWorkService.RepairRequest("old-version"))).hasMessageContaining("已更新");
        try(var ignored=ActorContext.bind("foreign-user")) {
            assertThatThrownBy(()->fixed.checkAndRepair(c.project(),c.session(),new FixedWorkService.RepairRequest(d.id()))).isInstanceOf(RuntimeException.class);
        }
        assertThat(fixed.state(c.project(),c.session()).runs()).isEmpty();
    }
    @Test void checkRepairRepairsBrokenBrowserPageBindingsAndPreservesHistory() {
        var c=seed();var source=UUID.randomUUID().toString();var hash="a".repeat(64);var newHash="b".repeat(64);
        var code=json.writeValueAsString(Map.of("tool","browser.replay","version",1,"arguments",Map.of("sourceTask",source,"hash",hash,"parameters",Map.of("value",Map.of("$input","source")))));
        var d=publish(c,"TOOL",code);completeAgent(c);
        doThrow(new IllegalArgumentException("页面定位不唯一")).when(browserValidation).validateReference(source,hash,c.session());
        when(browserValidation.repairPages(source,d.id())).thenAnswer(call -> fixed.publishDefinition(c.project(),c.session(),Map.of("expected_version",1,"implementation",implementation(c,"TOOL",code.replace(hash,newHash)))));
        var report=fixed.checkAndRepair(c.project(),c.session(),new FixedWorkService.RepairRequest(d.id()));
        assertThat(report.ready()).isTrue();assertThat(report.repaired()).hasSize(1);
        var updated=fixed.state(c.project(),c.session());assertThat(updated.definition().version()).isEqualTo(2);assertThat(updated.definition().verified()).isFalse();assertThat(updated.runs()).isEmpty();
        assertThat(fixed.definition(c.project(),c.session(),d.id()).implementation().steps().getFirst().code()).contains(hash);
        assertThat(fixed.checkAndRepair(c.project(),c.session(),new FixedWorkService.RepairRequest(updated.definition().id())).repaired()).isEmpty();
        verify(browserValidation,times(1)).repairPages(source,d.id());verify(browserValidation,never()).start(anyString(),anyMap());
    }

    @Test void preflightDetectsMissingPhysicalFilesWithoutStartingOrChangingVersion() throws Exception {
        var c=seed();var d=publish(c,"PROMPT","summarize");completeAgent(c);
        assertThat(fixed.preflight(c.project(),c.session()).ready()).isTrue();
        java.nio.file.Files.delete(files.filePath(c.input(),1));
        var report=fixed.preflight(c.project(),c.session());assertThat(report.ready()).isFalse();assertThat(report.issues().getFirst().title()).isEqualTo("处理数据");
        assertThatThrownBy(()->fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()))).hasMessageContaining("执行前检查");
        assertThat(fixed.state(c.project(),c.session()).runs()).isEmpty();assertThat(fixed.state(c.project(),c.session()).definition().id()).isEqualTo(d.id());
    }
    @Test void largePromptInputIsRejectedBeforeQueueAndSqlCanStillReadIt() throws Exception {
        var c=seed();files.createTextVersion(c.input(),1,"x".repeat(2_000_001).getBytes());var d=publish(c,"PROMPT","summarize");completeAgent(c);
        assertThat(fixed.preflight(c.project(),c.session()).issues().getFirst().message()).contains("超过2MB");
        assertThatThrownBy(()->fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()))).hasMessageContaining("超过2MB");
    }
    @Test void watchdogStopsTimedOutWorkWithoutRepeatingIt() throws Exception {
        var c=seed();var d=publish(c,"PROMPT","slow");completeAgent(c);var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var calls=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=request->{calls.incrementAndGet();entered.countDown();try{release.await(5,TimeUnit.SECONDS);}catch(InterruptedException e){throw new RuntimeException(e);}return Map.of("content","late");};
        try {
            var run=fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));assertThat(entered.await(3,TimeUnit.SECONDS)).isTrue();
            jdbc.sql("update fixed_work_run set started_at=:old where id=:id").param("old",java.time.Instant.now().minusSeconds(3600)).param("id",run.id()).update();
            fixed.stopOverdueRuns();var stopped=waitRun(c);assertThat(stopped.status()).isEqualTo("CANCELED");assertThat(stopped.error()).contains("超时");assertThat(calls).hasValue(1);
        } finally {release.countDown();}
    }
    @Test void feedbackCanBeResolvedWithoutChangingOriginalEvidenceAndConflictsAreRejected() throws Exception {
        var c=seed();var d=publish(c,"PROMPT","feedback");completeAgent(c);fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));var run=waitRun(c);
        var item=reviews.save(c.project(),c.session(),run.id(),new ExecutionReviewController.Request(UUID.randomUUID().toString(),"FEEDBACK","RECEIVED","下载按钮没有响应，请排查"));
        support.update(item.id(),new SupportFeedbackController.Update("IN_PROGRESS","正在检查下载响应",0));
        assertThatThrownBy(()->support.update(item.id(),new SupportFeedbackController.Update("RESOLVED","修复已经验证通过",0))).hasMessageContaining("已更新");
        assertThatThrownBy(()->support.update(item.id(),new SupportFeedbackController.Update("RESOLVED","",1))).isInstanceOf(IllegalArgumentException.class);
        support.update(item.id(),new SupportFeedbackController.Update("RESOLVED","下载入口已修复并验证",1));
        var saved=reviews.list(c.project(),c.session(),run.id()).getFirst();assertThat(saved.supportStatus()).isEqualTo("RESOLVED");assertThat(saved.note()).isEqualTo(item.note());assertThat(saved.resolution()).contains("已修复");
        assertThat(fixed.authorizedRun(c.project(),c.session(),run.id()).status()).isEqualTo(run.status());
        assertThat(metrics.read()).containsKeys("counts","p95Seconds","recentFailures","usage");
    }


    @Test void historicalBrowserRunsProjectActualArtifactsWithoutRewritingExecutionHistory() {
        var c = seed();
        var d = fixed.retainBrowser(c.run(), UUID.randomUUID().toString(), "a".repeat(64), c.input()); completeAgent(c);
        var run = UUID.randomUUID().toString(); var task = UUID.randomUUID().toString();
        var step = d.implementation().steps().getFirst();
        var record = new FixedWorkService.Bound(c.input(), 1, "execution.md", "FILE");
        var original = json.writeValueAsString(List.of(new FixedWorkService.StageResult(step.id(), step.title(), "SUCCEEDED", List.of(), record, "")));
        jdbc.sql("insert into fixed_work_run(id,definition_id,session_id,request_id,status,snapshot_json,stages_json,created_at) values(:id,:definition,:session,:id,'SUCCEEDED','{}',:stages,CURRENT_TIMESTAMP)")
                .param("id", run).param("definition", d.id()).param("session", c.session()).param("stages", original).update();
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result,reconciled) values(:id,:step,'default',:session,'{}',true)")
                .param("id", task).param("step", run + ":" + step.id()).param("session", c.session()).update();
        var actual = new FixedWorkService.Bound("actual-output", 1, "list.md", "FILE");
        when(browserValidation.archivedTaskFiles(task)).thenReturn(List.of(actual));
        var projected = fixed.authorizedRun(c.project(), c.session(), run);
        assertThat(projected.stages().getFirst().output().resourceId()).isEqualTo("actual-output");
        assertThat(projected.businessStages().getFirst().outputs().stream().filter(o -> "PRIMARY".equals(o.role())).map(AgentWorkService.ResourceRef::resourceId)).containsExactly("actual-output");
        assertThat(jdbc.sql("select stages_json from fixed_work_run where id=:id").param("id", run).query(String.class).single()).isEqualTo(original);
    }
}
