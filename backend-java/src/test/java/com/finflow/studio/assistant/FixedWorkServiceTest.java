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
    @Autowired AssistantExecutionService execution;
    @Autowired AgentWorkService works;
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

    @Autowired TechnicalWorkflowPlanService technicalPlans;

    @Test void technicalFirstPlansBeforeBusinessProjectionAndExecutesGenerationWithoutAgentUpdates() throws Exception {
        var c=seed();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=request->{
            // The frozen outer contract and actual native generation subgraph
            // both exist before any model invocation.
            assertThat(technicalPlans.get(c.run())).isPresent();
            assertThat(jdbc.sql("select count(*) from document_generation_job where last_run_id=:r")
                    .param("r",c.run()).query(Integer.class).single()).isEqualTo(1);
            calls.incrementAndGet();
            String prompt=request.get("prompt").toString();
            if(prompt.startsWith("质量验收："))return Map.of("content",accepted());
            return Map.of("content",prompt.contains("阶段1：")?facts():"# R01 approved artifact");
        };
        var plan=Map.<String,Object>of("title","采购知识建模","description","从采购文件梳理业务流程、缺口与规则，形成三份建模报告。","components",List.of(
                Map.of("id","generate","tool","document.generate_bundle","dependsOn",List.of(),
                        "arguments",Map.of("title","采购知识建模","instruction","Use exact evidence",
                                "source_refs",List.of(Map.of("alias","source","resourceId",c.input(),"version",1)),
                                "output_specs",List.of(Map.of("key","flow","fileName","flow.md"),Map.of("key","gaps","fileName","gaps.md"),Map.of("key","report","fileName","report.md"))))),
                "businessStages",List.of(Map.of("id","analysis","title","业务知识建模","goal","生成三个成果","acceptance","核对原文","componentIds",List.of("generate"))));
        var installed=execution.callContinuousTool(c.run(),"token",Map.of("tool","work.plan_components","arguments",plan));
        assertThat(installed.get("success")).isEqualTo(true);
        assertThat(works.list(c.project())).filteredOn(w -> w.sessionId().equals(c.session()))
                .extracting(AgentWorkService.Work::description).containsExactly(plan.get("description").toString());
        var hash=technicalPlans.get(c.run()).orElseThrow().hash();
        assertThat(calls.get()).isZero();
        assertThat(works.stages(c.run())).extracting(AgentWorkService.Stage::status).containsExactly("PENDING");
        var fake=execution.callContinuousTool(c.run(),"token",Map.of("tool","work.update","arguments",Map.of("stages",List.of(Map.of("id","fake","status","SUCCEEDED")))));
        assertThat(fake.get("success")).isEqualTo(true);
        assertThat(works.stages(c.run())).extracting(AgentWorkService.Stage::id).containsExactly("analysis");
        var result=execution.callContinuousTool(c.run(),"token",Map.of("tool","work.run_components","arguments",Map.of()));
        assertThat(result.get("success")).isEqualTo(true);
        assertThat(calls.get()).isEqualTo(5);
        var receipts=technicalPlans.get(c.run()).orElseThrow();
        assertThat(receipts.hash()).isEqualTo(hash);
        assertThat(receipts.receipts()).extracting(TechnicalWorkflowPlanService.Receipt::status).containsExactly("SUCCEEDED");
        assertThat(works.stages(c.run())).extracting(AgentWorkService.Stage::status).containsExactly("SUCCEEDED");
        assertThat(works.stages(c.run()).getFirst().outputs()).hasSize(3);
        var def=fixed.state(c.project(),c.session()).definition();
        assertThat(def).isNotNull();
        assertThat(def.implementation().steps()).hasSize(5);
        var again=execution.callContinuousTool(c.run(),"token",Map.of("tool","work.run_components","arguments",Map.of()));
        assertThat(again.get("success")).isEqualTo(true);
        assertThat(calls.get()).isEqualTo(5);
        assertThat(fixed.state(c.project(),c.session()).definition().id()).isEqualTo(def.id());
        completeAgent(c);fixed.start(c.project(),c.session(),new FixedWorkService.Start(def.id(),UUID.randomUUID().toString()));
        assertThat(waitRun(c).status()).isEqualTo("SUCCEEDED");
        assertThat(fixed.state(c.project(),c.session()).definition().hash()).isEqualTo(def.hash());
        assertThat(calls.get()).isEqualTo(10);
    }

    @Test void structuredViewsUseOneReviewedModelAndSameFixedReplayDefinition() throws Exception {
        var c=seed();var calls=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=r->{calls.incrementAndGet();var prompt=r.get("prompt").toString();
            if(prompt.startsWith("质量验收："))return Map.of("content",accepted());
            assertThat(prompt).startsWith(EvidenceModel.MARKER);return Map.of("content",json.writeValueAsString(EvidenceModelTest.model()));};
        var plan=Map.<String,Object>of("title","共享建模","description","根据原文生成三份建模视图。", "components",List.of(Map.of("id","generate","tool","document.generate_bundle","dependsOn",List.of(),"arguments",Map.of("title","业务梳理","instruction","依原文建模，不猜测顺序","source_refs",List.of(Map.of("alias","source","resourceId",c.input(),"version",1)),"output_specs",List.of(Map.of("key","flow","fileName","flow.md","view","FLOW"),Map.of("key","gaps","fileName","gaps.md","view","GAPS"),Map.of("key","report","fileName","report.md","view","REPORT"))))),"businessStages",List.of(Map.of("id","analysis","title","建模","goal","生成三份视图","acceptance","核对原文","componentIds",List.of("generate"))));
        assertThat(execution.callContinuousTool(c.run(),"token",Map.of("tool","work.plan_components","arguments",plan)).get("success")).isEqualTo(true);
        var result=execution.callContinuousTool(c.run(),"token",Map.of("tool","work.run_components","arguments",Map.of()));
        assertThat(result.get("success")).withFailMessage(result.toString()).isEqualTo(true);assertThat(calls.get()).isEqualTo(2);
        var def=fixed.state(c.project(),c.session()).definition();assertThat(def.implementation().steps()).extracting(FixedWorkDefinition.Step::kind).containsExactly("PROMPT","QUALITY","TOOL","TOOL","TOOL");
        var outputs=works.stages(c.run()).getFirst().outputs();assertThat(outputs).hasSize(3);
        for(var ref:outputs){var content=java.nio.file.Files.readString(files.filePath(ref.resourceId(),ref.version()));assertThat(content).contains("F01","G01","input.csv · v1");}
        completeAgent(c);fixed.start(c.project(),c.session(),new FixedWorkService.Start(def.id(),UUID.randomUUID().toString()));
        var replay=waitRun(c);assertThat(replay.status()).withFailMessage(replay.error()).isEqualTo("SUCCEEDED");assertThat(calls.get()).isEqualTo(4);
        assertThat(fixed.state(c.project(),c.session()).definition().hash()).isEqualTo(def.hash());
    }

    @Test void structuredReviewRepairsInvalidCitationProtocolAndAppliesOnlyRecordPatch() throws Exception {
        var c=seed();var calls=new java.util.concurrent.atomic.AtomicInteger();var reviews=new java.util.concurrent.atomic.AtomicInteger();
        var original=EvidenceModelTest.model();var f=original.facts().getFirst();
        var wrong=new EvidenceModel.Model(original.schema(),original.scope(),List.of(new EvidenceModel.Fact(f.id(),f.kind(),"原文金额为20",f.source(),"@E0001","编号")),original.nodes(),original.relationships(),original.uncertainties(),original.checks());
        worker.generate=r->{calls.incrementAndGet();var prompt=r.get("prompt").toString();
            if(prompt.startsWith("质量验收：")){
                int n=reviews.incrementAndGet();if(n>5)return Map.of("content",accepted());
                var inputs=(Map<?,?>)r.get("inputs");assertThat(inputs.get("source_evidence_0").toString()).contains("@E0001");
                assertThat(inputs.get("prior_review_decisions")).isNull();
                assertThat(prompt).contains("唯一编号协议");
                return Map.of("content",json.writeValueAsString(Map.of("findings",List.of(Map.of("artifact","artifact_1","severity","BLOCKER","issue","F01金额错误","revision","F01改为10","observed","artifact_1:F01","basis",n==1?"不存在的引文":"source_evidence_0:@E0001","criterion","SOURCE_CONFLICT","claimField","text","claimValue",json.readTree(inputs.get("artifact_1").toString()).path("facts").get(0).path("text").asText())))));
            }
            if(prompt.startsWith("质量修订：")){assertThat(prompt).contains("仅允许编号级编辑");return Map.of("content",json.writeValueAsString(Map.of("edits",List.of(Map.of("collection","facts","id","F01","record",new EvidenceModel.Fact(f.id(),f.kind(),f.text(),f.source(),"@E0001","编号"))))));}
            return Map.of("content",json.writeValueAsString(wrong));};
        var args=new LinkedHashMap<>(seedGeneration(c,c.input()));
        args.put("output_specs",List.of(Map.of("key","flow","fileName","flow.md","view","FLOW"),Map.of("key","gaps","fileName","gaps.md","view","GAPS"),Map.of("key","report","fileName","report.md","view","REPORT")));
        var result=fixed.generateMarkdownBundle(c.run(),args,()->{},e->{});assertThat(calls.get()).isEqualTo(9);assertThat(reviews.get()).isEqualTo(6);
        for(var raw:(List<?>)result.get("artifacts")){var ref=(Map<?,?>)raw;var content=java.nio.file.Files.readString(files.filePath(ref.get("resourceId").toString(),((Number)ref.get("version")).intValue()));assertThat(content).contains("原文金额为10").doesNotContain("原文金额为20");}
        assertThat(jdbc.sql("select count(*) from artifact_quality_event where event_type='STALE_FINDINGS_RECHECK'").query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("select status from artifact_quality_checkpoint where session_id=:s").param("s",c.session()).query(String.class).single()).isEqualTo("PASSED");
    }

    @Test void technicalPlanRecoveryKeepsFrozenGraphAndAlreadyGeneratedReceipts(){
        var c=seed();
        var plan=Map.<String,Object>of("title","恢复测试","description","根据业务资料生成报告。","components",List.of(
                Map.of("id","generate","tool","document.generate_bundle","dependsOn",List.of(),
                        "arguments",Map.of("title","采购知识建模","instruction","Use exact evidence",
                                "source_refs",List.of(Map.of("alias","source","resourceId",c.input(),"version",1)),
                                "output_specs",List.of(Map.of("key","flow","fileName","flow.md"),Map.of("key","gaps","fileName","gaps.md"),Map.of("key","report","fileName","report.md"))))),
                "businessStages",List.of(Map.of("id","analysis","title","业务知识建模","goal","生成三个成果","acceptance","核对原文","componentIds",List.of("generate"))));
        assertThat(execution.callContinuousTool(c.run(),"token",Map.of("tool","work.plan_components","arguments",plan)).get("success")).isEqualTo(true);
        var hash=technicalPlans.get(c.run()).orElseThrow().hash();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=request->{
            String prompt=request.get("prompt").toString();
            if(prompt.contains("阶段1："))return Map.of("content",facts());
            if(prompt.contains("gaps.md"))throw new IllegalStateException("simulated unavailable model");
            calls.incrementAndGet();return Map.of("content","# R01 approved artifact");
        };
        assertThat(execution.callContinuousTool(c.run(),"token",Map.of("tool","work.run_components","arguments",Map.of())).get("success")).isEqualTo(false);
        var original=works.stages(c.run()).getFirst().outputs();
        assertThat(original).hasSize(1);
        var jobId=jdbc.sql("select id from document_generation_job where last_run_id=:r").param("r",c.run()).query(String.class).single();
        var next=newGenerationRun(c,"FAILED");
        assertThat(fixed.prepareGenerationResume(next.run())).isPresent();
        technicalPlans.adoptGenerationResume(next.run(),c.run());
        worker.generate=request->{
            String prompt=request.get("prompt").toString();
            assertThat(prompt).doesNotContain("当前阶段只生成一个最终成果：flow.md","阶段1：");
            if(prompt.startsWith("质量验收："))return Map.of("content",accepted());
            return Map.of("content","# R01 approved artifact");
        };
        assertThat(execution.callContinuousTool(next.run(),"token",Map.of("tool","work.run_components","arguments",Map.of())).get("success")).isEqualTo(true);
        assertThat(technicalPlans.get(next.run()).orElseThrow().hash()).isEqualTo(hash);
        assertThat(jdbc.sql("select id from document_generation_job where last_run_id=:r").param("r",next.run()).query(String.class).single()).isEqualTo(jobId);
        assertThat(works.stages(next.run()).getFirst().outputs()).containsAll(original).hasSize(3);
    }


    private Map<String,Object> component(String id,String tool,Map<String,Object> args,String...deps){
        return Map.of("id",id,"tool",tool,"arguments",args,"dependsOn",List.of(deps));
    }
    private void planGraph(Context c,List<Map<String,Object>> components){
        var group=Map.of("id","weekly","title","例会风险分析","goal","生成本周分析","acceptance","核对本轮记录",
                "componentIds",components.stream().map(n->n.get("id")).toList());
        var plan=new LinkedHashMap<String,Object>(Map.of("title","会议工作流","description","分析例会记录并输出风险清单。","components",components,"businessStages",List.of(group)));
        if(components.stream().anyMatch(n->"browser.guided".equals(n.get("tool"))))
            plan.put("usage",Map.of("mode","LINK","instructions","直接发新会议链接","placeholder","会议链接","example","","inheritance",""));
        assertThat(execution.callContinuousTool(c.run(),"token",Map.of("tool","work.plan_components","arguments",plan))).containsEntry("success",true);
    }
    private Map<String,Object> runGraph(Context c){
        return execution.callContinuousTool(c.run(),"token",Map.of("tool","work.run_components","arguments",Map.of()));
    }
    @Autowired com.finflow.studio.business.BusinessService registers;

    @Test void assistantRerunReplacesOnlyThisRoundsTextAndCannotReuseOldInput() throws Exception {
        var c=seed();
        var usage=new WorkflowUsage("TEXT","发本轮资料","本轮资料：","","");
        var step=new FixedWorkDefinition.Step("summary","摘要","PROMPT","总结本轮资料","摘要.md",
                List.of(new FixedWorkDefinition.Input("source",c.input(),null,null)));
        var plan=new FixedWorkDefinition("每周摘要",List.of(step),Map.of(),List.of(),List.of(),null,List.of(),usage);
        var def=fixed.publish(c.run(),Map.of("implementation",plan,"expected_version",0));
        assertThat(fixed.conversationInput(c.project(),c.session(),"上次有什么变化？")).isNull();
        assertThatThrownBy(()->fixed.startForAgent(c.run())).hasMessageContaining("本轮新资料");
        var run=fixed.fromConversation(c.run(),c.project(),c.session(),fixed.conversationInput(c.project(),c.session(),"本轮资料：第二次内容"));
        assertThat(run.inputText()).isEqualTo("第二次内容");
        assertThat(run.snapshot().get("summary/source").resourceId()).isNotEqualTo(c.input());
        assertThat(waitRun(c).status()).isEqualTo("SUCCEEDED");
        assertThat(fixed.state(c.project(),c.session()).definition().implementation().usage()).isEqualTo(usage);
        completeAgent(c);
        assertThatThrownBy(()->fixed.start(c.project(),c.session(),new FixedWorkService.Start(def.id(),"third")))
                .hasMessageContaining("本轮新资料");
    }
    @Test void onlyExplicitSameSiteReplacementKeepsMeetingQueryAndFragment() {
        String url="https://meeting.example.com/meeting?id=2#/transcript";
        assertThat(WorkflowUsage.link("这是这周的会议："+url)).isEqualTo(url);
        assertThat(WorkflowUsage.link("这是要删除的链接："+url)).isNull();
        assertThat(WorkflowUsage.link(url+" 请解释")).isNull();
        assertThat(WorkflowUsage.sameSite("https://meeting.example.com/1",url)).isEqualTo(url);
        for(String wrong:List.of("http://meeting.example.com/1","https://meeting.example.com:8080/1",
                "https://user@meeting.example.com/2","https://other.example.com/2"))
            assertThatThrownBy(()->WorkflowUsage.sameSite(url,wrong)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void unnumberedTaskRequiresUniqueNameOwnerAndLiteralEvidence() {
        String quote="小周负责的审批接口已打通";
        var delta=json.readTree("""
            {"changes":[{"id":"打通审批接口","values":{"owner":"小周","title":"审批接口","status":"已完成","evidence":"小周负责的审批接口已打通"}}]}
            """);
        var known=Map.of("id","打通审批接口","title","打通审批接口","owner","小周");
        var current=json.valueToTree(Map.of("rows",List.of(known)));
        ProgressPlan.validateChanges(delta,quote,current);
        for(var other:List.of(Map.of("title","另一个审批接口"),Map.of("title","审批接口","owner","小周"))) {
            var ambiguous=json.valueToTree(Map.of("rows",List.of(known,other)));
            assertThatThrownBy(()->ProgressPlan.validateChanges(delta,quote,ambiguous)).isInstanceOf(ModelJsonOutput.Invalid.class);
        }
        assertThatThrownBy(()->ProgressPlan.validateChanges(delta,"没有原话",current)).isInstanceOf(ModelJsonOutput.Invalid.class);
        var changed=json.readTree(current.toString().replace("小周","小王"));
        assertThatThrownBy(()->ProgressPlan.validateChanges(delta,quote,changed)).isInstanceOf(ModelJsonOutput.Invalid.class);
    }

    @Test void projectToolsRunAsRegisteredComponentsOnOneSnapshot() throws Exception {
        var c=seed();
        String source=new ProjectReportTest().data;
        var file=files.importBytes(c.project(),"tasks.json","application/json",source.getBytes());
        var input=Map.<String,Object>of("inputs",List.of(Map.of("alias","plan","resourceId",file.id())),
                "data",Map.of("$input","plan","as","json"));
        var original=worker.generate;
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        try{
            worker.generate=request->{
                calls.incrementAndGet();
                assertThat(request).containsKeys("snapshot","inputs","prompt","jsonOutput");
                return Map.of("content",new ProjectReportTest().answer);
            };
            planGraph(c,List.of(component("load","project.workload",input),component("risk","project.risk_report",input)));
            assertThat(runGraph(c)).containsEntry("success",true);
            var result=waitRun(c);
            assertThat(result.status()).as(result.error()).isEqualTo("SUCCEEDED");
            assertThat(calls.get()).isEqualTo(1);
            for(var step:result.stages()) {
                var output=step.output();
                assertThat(output.name()).endsWith(".view.json");
                var doc=json.readTree(java.nio.file.Files.readString(files.filePath(output.resourceId(),output.version())));
                assertThat(doc.path("content").asString()).contains(step.id().equals("load")?"人员任务热力图":"20 分");
            }
        }finally{worker.generate=original;}
    }
    @Test void progressWorkflowMaintainsIdentityAcrossUpdatesAndDuplicateDocuments() throws Exception {
        var c=seed();
        String key=ProgressPlan.key(c.session());
        String monday="A 验收等数据。B 文档完成。";
        String friday="A 数据已补齐。";
        var a=files.importBytes(c.project(),"a.md","text/markdown",monday.getBytes());
        var b=files.importBytes(c.project(),"b.md","text/markdown",friday.getBytes());
        var again=files.importBytes(c.project(),"copy.md","text/markdown",friday.getBytes());
        var graph=ComponentCompiler.compile(c.run(),ProgressPlan.build(c.session(),"项目跟踪",a.id()),json);
        var rebound=ComponentCompiler.compile(c.run(),ProgressPlan.build(c.session(),"项目跟踪",b.id()),json);
        assertThat(fixed.reusableInputs(graph,rebound)).containsExactlyEntriesOf(Map.of(a.id(),b.id()));
        var def=fixed.publish(c.run(),Map.of("implementation",graph,"expected_version",0));
        completeAgent(c);
        var count=new java.util.concurrent.atomic.AtomicInteger();
        var original=worker.generate;
        try {
            worker.generate=request->{
                int n=count.incrementAndGet();
                var input=(Map<?,?>)request.get("inputs");
                var history=input.get("current").toString();
                assertThat(history).doesNotContain("schema","evidence","等数据");
                if (n==3) assertThat(history).contains("验收","林","文档","王");
                if(n==1)return Map.of("content","{\"changes\":[]}");
                String changes=n==2?"""
                    {"changes":[{"id":"A","values":{"title":"验收","owner":"林","hours":12,"status":"阻塞","blocker":"等数据","evidence":"A 验收等数据。"}},
                    {"id":"B","values":{"title":"文档","owner":"王","hours":null,"status":"已完成","evidence":"B 文档完成。"}}]}
                    """:"""
                    {"changes":[{"id":"A","values":{"title":"数据已补齐","owner":"林","status":"已完成","evidence":"A 数据已补齐。"}}]}
                    """;
                return Map.of("content",changes);
            };
            fixed.start(c.project(),c.session(),new FixedWorkService.Start(def.id(),"first"));
            var first=waitRun(c);
            assertThat(first.status()).as(first.error()).isEqualTo("SUCCEEDED");
            assertThat(count.get()).isEqualTo(2);
            fixed.start(c.project(),c.session(),new FixedWorkService.Start(def.id(),"second",Map.of(a.id(),b.id())));
            var second=waitRun(c);
            assertThat(second.status()).as(second.error()).isEqualTo("SUCCEEDED");
            var out=second.stages().getLast().output();
            assertThat(out.resourceId()).isEqualTo(first.stages().getLast().output().resourceId());
            assertThat(out.version()).isEqualTo(2);
            assertThat(java.nio.file.Files.readString(files.filePath(out.resourceId(),2))).contains("阻塞 → ","验收","已完成");
            assertThat(java.nio.file.Files.readString(files.filePath(out.resourceId(),1))).contains("手上 1 件 · 并行中 0 件 · 阻塞 1 件");
            fixed.start(c.project(),c.session(),new FixedWorkService.Start(def.id(),"again",Map.of(a.id(),again.id())));
            var duplicate=waitRun(c);
            assertThat(duplicate.status()).as(duplicate.error()).isEqualTo("SUCCEEDED");
            assertThat(duplicate.stages().getLast().output()).isEqualTo(out);
            assertThat(count.get()).isEqualTo(3);
            var snapshot=registers.read(c.project(),key,null);
            assertThat(snapshot.version()).isEqualTo(2);
            assertThat(snapshot.rows()).hasSize(2);
            assertThat(snapshot.rows().getFirst()).containsEntry("title","验收").containsEntry("status","已完成");
            assertThat(snapshot.rows().getLast()).containsEntry("owner","王");
            assertThat(registers.revision(c.project(),snapshot.evidence().getFirst()).content()).isEqualTo(friday);
        } finally { worker.generate=original; }
    }

    @Test void onePlanRunsRepeatedToolsAndRebindsOnlyCurrentInputs() throws Exception {
        var c=seed();
        var file=files.importBytes(c.project(),"minutes.md","text/markdown","本周进度良好".getBytes());
        var other=files.importBytes(c.project(),"next.md","text/markdown","下周存在风险".getBytes());
        var read=Map.of("$input","source","as","text");
        planGraph(c,List.of(
            component("notes","document.markdown",Map.of("inputs",List.of(Map.of("alias","source","resourceId",file.id())),"content",read)),
            component("report","document.markdown",Map.of("inputs",List.of(Map.of("alias","source","stepId","notes")),"content",read),"notes")));
        var dispatched=runGraph(c);
        assertThat(dispatched).containsEntry("success",true);
        var first=waitRun(c);
        assertThat(first.status()).as(first.error()).isEqualTo("SUCCEEDED");
        assertThat(runGraph(c).get("output")).isEqualTo(dispatched.get("output"));
        assertThat(fixed.state(c.project(),c.session()).runs()).hasSize(1);
        completeAgent(c);
        var request=new FixedWorkService.Start(first.definitionId(),"changed",Map.of(file.id(),other.id()));
        fixed.start(c.project(),c.session(),request);
        var second=waitRun(c);
        assertThat(second.status()).as(second.error()).isEqualTo("SUCCEEDED");
        assertThat(second.snapshot().get("notes/source").resourceId()).isEqualTo(other.id());
        var out=second.stages().getLast().output();
        assertThat(java.nio.file.Files.readString(files.filePath(out.resourceId(),out.version()))).contains("下周存在风险").doesNotContain("本周进度良好");
        assertThat(first.snapshot().get("notes/source").resourceId()).isEqualTo(file.id());
        assertThat(second.definitionId()).isEqualTo(first.definitionId());
        assertThat(fixed.versions(c.project(),c.session())).hasSize(1);
        assertThatThrownBy(()->fixed.start(c.project(),c.session(),new FixedWorkService.Start(first.definitionId(),"changed",Map.of(file.id(),file.id()))))
            .hasMessageContaining("输入不一致");
    }

    @Test void downloadCheckpointSurvivesRecoveryAndDoesNotRepeatCompletedSteps() throws Exception {
        var c=seed();
        var domain="mail-technical-fixture.invalid";
        planGraph(c,List.of(
                component("before","document.markdown",Map.of("content","会议项目")),
                component("export","browser.guided",Map.of("url","https://"+domain+"/","goal","导出会议记录","download","*"),"before"),
                component("after","document.markdown",Map.of("inputs",List.of(Map.of("alias","notes","stepId","export")),"content",Map.of("$input","notes")),"export")));
        assertThat(runGraph(c)).containsEntry("failureType","AUTHORIZATION");
        var grant=UUID.randomUUID().toString();
        jdbc.sql("insert into browser_user_grant(id,owner_id,kind,scope_key,label,status,created_at,expires_at) values(:id,:owner,'DOMAIN',:key,:domain,'ACTIVE',:now,:expiry)")
                .param("id",grant).param("owner",ActorContext.current()).param("domain",domain).param("key",HashSupport.sha256("browser-domain:v1:"+domain))
                .param("now",Instant.now()).param("expiry",Instant.now().plusSeconds(300)).update();
        try {

            assertThat(runGraph(c)).containsEntry("success",true);
            var prompt=webPrompt(c);
            fixed.recoverInterruptedRuns();
            assertThat(webPrompt(c).taskId()).isEqualTo(prompt.taskId());
            var code="async def procedure(page, params, run): pass";
            var program=Map.<String,Object>of("version",3,"title","模拟操作","entry","https://"+domain+"/","hash","b".repeat(64),
                    "nativeBody","def recorded(page, params): pass","nativeSource",code,"steps",List.of(Map.of("id","1","action","goto")),"parameters",List.of());
            var demo=new ManualBrowserComponentService.Save(UUID.randomUUID().toString(),program,code,false);

            assertThatThrownBy(()->guided.decide(prompt.taskId(),new GuidedBrowserService.Decision(true,"",demo,null))).hasMessageContaining("下载文件");
            var imported=guided.saveDownload(prompt.taskId(),UUID.randomUUID(),new MockMultipartFile("file","minutes.md","text/markdown","会议进度".getBytes()));
            guided.decide(prompt.taskId(),new GuidedBrowserService.Decision(true,"",demo,null));
            assertThatThrownBy(()->guided.decide(prompt.taskId(),new GuidedBrowserService.Decision(true,"",demo,null))).isInstanceOf(IllegalStateException.class);
            var done=waitRun(c);
            assertThat(done.status()).as(done.error()).isEqualTo("SUCCEEDED");
            assertThat(done.stages().getLast().inputs().getFirst().resourceId()).isEqualTo(imported.id());
            String fresh="https://"+domain+"/?week=2#/minutes";
            assertThatThrownBy(()->fixed.conversationInput(c.project(),c.session(),"https://other.example.com/")).hasMessageContaining("同一网站");
            fixed.fromConversation(c.run(),c.project(),c.session(),fixed.conversationInput(c.project(),c.session(),"这是这周的会议："+fresh));
            var replay=webPrompt(c);
            assertThat(replay.url()).isEqualTo(fresh);
            assertThat(replay.dynamicEntry()).isTrue();
            completeAgent(c);
            var attempt=new GuidedBrowserService.Attempt(replay.taskId(),"b".repeat(64),"FAILED","NOT_STARTED",false,false,false,1,"未找到目标");
            guided.decide(replay.taskId(),new GuidedBrowserService.Decision(false,"",null,null,attempt));
            var failure=waitRun(c);
            assertThat(failure.recoveryAction()).isEqualTo("RESUME");
            fixed.resume(c.project(),c.session(),failure.id(),new FixedWorkService.Resume("continue"));
            var retry=webPrompt(c);
            assertThat(retry.taskId()).isNotEqualTo(replay.taskId());
            assertThat(retry.url()).isEqualTo(fresh);
            assertThat(fixed.state(c.project(),c.session()).runs().getFirst().stages().getFirst().output()).isEqualTo(failure.stages().getFirst().output());
            var uncertain=new GuidedBrowserService.Attempt(retry.taskId(),"b".repeat(64),"FAILED","UNKNOWN",false,false,true,2,"提交结果未知");
            guided.decide(retry.taskId(),new GuidedBrowserService.Decision(false,"",null,null,uncertain));
            var stopped=waitRun(c);
            assertThat(stopped.canResume()).isFalse();
            assertThat(stopped.recoveryAction()).isEqualTo("NONE");
            assertThatThrownBy(()->fixed.start(c.project(),c.session(),new FixedWorkService.Start(done.definitionId(),"duplicate"))).isInstanceOf(IllegalStateException.class);
        } finally {jdbc.sql("delete from browser_user_grant where id=:id").param("id",grant).update();}
    }
    @Autowired GuidedBrowserService guided;
    private GuidedBrowserService.Prompt webPrompt(Context c) throws Exception {
        for(int i=0;i<150;i++){
            var r=fixed.state(c.project(),c.session()).runs().getFirst();
            if("FAILED".equals(r.status())) throw new AssertionError(r.error());
            if("WAITING_INPUT".equals(r.status())) return guided.describe(r.interaction().taskId());
            Thread.sleep(40);
        }
        throw new AssertionError("没有进入网页办理");
    }
    @Test void researchReadsFreshPagesAndBindsOnlyTheReportToMessageBody() throws Exception {
        var c=seed();
        var priorSearches=worker.searches.get();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=request->{calls.incrementAndGet();String prompt=request.get("prompt").toString();
            return Map.of("content",prompt.startsWith("质量验收：")?accepted():prompt.contains("阶段1：")?facts():"# R01 approved");};
        var attachments=List.of(Map.of("alias","message_body",
                "resourceId",Map.of("$component","generate","path","/artifacts/0/resourceId"),
                "version",Map.of("$component","generate","path","/artifacts/0/version")));
        var plan=Map.<String,Object>of("title","行情调研与交付","description","汇总行情调研成果并发送。","components",List.of(
                Map.of("id","generate","tool","document.generate_bundle","dependsOn",List.of(),"arguments",Map.of(
                        "title","行情调研","instruction","Use exact evidence","source_refs",List.of(),"research_topic","近期A股行情",
                        "output_specs",List.of(Map.of("key","report","fileName","report.md")))),
                Map.of("id","deliver","tool","browser.delegate","dependsOn",List.of("generate"),"arguments",Map.of(
                        "url","https://mail-technical-fixture.invalid/","goal","仅用正文发送总结","human_login",false,"allowed_domains",List.of("mail-technical-fixture.invalid"),"form_values",Map.of("recipient","demo@example.test","subject","近期行情"),"attachment_refs",attachments))),
                "businessStages",List.of(Map.of("id","analysis","title","行情调研","goal","总结本轮公开资料","acceptance","核对原文","componentIds",List.of("generate")),
                        Map.of("id","delivery","title","成果交付","goal","正文交付","acceptance","核对实际结果","componentIds",List.of("deliver"))));
        assertThat(execution.callContinuousTool(c.run(),"token",Map.of("tool","work.plan_components","arguments",plan)).get("success")).isEqualTo(true);
        var result=execution.callContinuousTool(c.run(),"token",Map.of("tool","work.run_components","arguments",Map.of()));
        assertThat(result.get("failureType")).isEqualTo("COMPONENT_AUTHORIZATION_REQUIRED");
        var action=(Map<?,?>)result.get("requiredAction");assertThat(action.get("tool")).isEqualTo("browser.delegate");
        var actual=(Map<?,?>)action.get("arguments");var refs=(List<?>)actual.get("attachment_refs");
        var generated=works.stages(c.run()).getFirst().outputs();
        assertThat(refs).hasSize(1);
        var ref=(Map<?,?>)refs.getFirst();
        assertThat(ref.get("resourceId")).isEqualTo(generated.getFirst().resourceId());
        assertThat(ref.get("version")).isEqualTo(generated.getFirst().version());
        assertThat(technicalPlans.get(c.run()).orElseThrow().receipts()).extracting(TechnicalWorkflowPlanService.Receipt::status).containsExactly("SUCCEEDED","READY");
        assertThat(works.stages(c.run())).extracting(AgentWorkService.Stage::id).containsExactly("analysis","delivery");
        assertThat(works.stages(c.run()).getLast().inputs()).isEqualTo(generated);
        assertThat(calls.get()).isEqualTo(3);
        execution.callContinuousTool(c.run(),"token",Map.of("tool","work.run_components","arguments",Map.of()));
        assertThat(calls.get()).isEqualTo(3);
        verify(browserValidation,never()).start(anyString(),anyMap());
        var domain="mail-technical-fixture.invalid";
        var grant=UUID.randomUUID().toString();
        jdbc.sql("insert into browser_user_grant(id,owner_id,kind,scope_key,label,status,created_at,expires_at) values(:id,:owner,'DOMAIN',:key,:domain,'ACTIVE',:now,:expiry)")
                .param("id",grant).param("owner",ActorContext.current()).param("domain",domain).param("key",HashSupport.sha256("browser-domain:v1:"+domain))
                .param("now",Instant.now()).param("expiry",Instant.now().plusSeconds(300)).update();
        try {
            var dispatched=execution.callContinuousTool(c.run(),"token",Map.of("tool","work.run_components","arguments",Map.of()));
            assertThat(dispatched).as(dispatched.toString()).containsEntry("success",true);
            assertThat(dispatched).containsKey("guidedBrowserRun").containsEntry("taskComplete",false);
            var prompt=webPrompt(c);
            assertThat(prompt.saved()).isNull();
            assertThat(prompt.files()).isEmpty();
            var downloadId=UUID.randomUUID();
            var file=new org.springframework.mock.web.MockMultipartFile("file","export.csv","text/csv","a,b".getBytes());
            var imported=guided.saveDownload(prompt.taskId(),downloadId,file);
            assertThat(imported.projectId()).isEqualTo(c.project());
            assertThat(guided.saveDownload(prompt.taskId(),downloadId,file).id()).isEqualTo(imported.id());
            assertThat(imported.currentVersion()).isEqualTo(1);
            assertThat(prompt.body().resourceId()).isEqualTo(generated.getFirst().resourceId());
            assertThat(prompt.formValues()).containsEntry("subject","近期行情");
            assertThat(worker.searches.get()).isEqualTo(priorSearches+1);
            assertThat(calls.get()).isEqualTo(3);
            var code="async def procedure(page, params, run): pass";
            var program=Map.<String,Object>of("version",3,"title","模拟操作","entry","https://"+domain+"/","hash","b".repeat(64),
                    "nativeBody","def recorded(page, params): pass","nativeSource",code,"steps",List.of(Map.of("id","1","action","goto")),"parameters",List.of());
            var demo=new ManualBrowserComponentService.Save(UUID.randomUUID().toString(),program,code,false);
            guided.decide(prompt.taskId(),new GuidedBrowserService.Decision(true,"",demo,null));
            assertThat(waitRun(c).status()).isEqualTo("SUCCEEDED");
            assertThat(technicalPlans.get(c.run()).orElseThrow().receipts().getLast().status()).isEqualTo("SUCCEEDED");
            assertThatThrownBy(()->guided.describe(prompt.taskId())).isInstanceOf(IllegalStateException.class);
            completeAgent(c);
            var def=fixed.state(c.project(),c.session()).definition();
            fixed.start(c.project(),c.session(),new FixedWorkService.Start(def.id(),UUID.randomUUID().toString()));
            var again=webPrompt(c);
            assertThat(def.verified()).isFalse();
            assertThat(again.saved().version().status()).isEqualTo("RECORDED");
            assertThat(again.saved().program()).isEqualTo(program);
            assertThat(again.files()).isEmpty();
            assertThat(again.body()).isNotEqualTo(prompt.body());
            assertThat(worker.searches.get()).isEqualTo(priorSearches+2);
            assertThat(calls.get()).isEqualTo(6);
            assertThatThrownBy(()->guided.decide(again.taskId(),new GuidedBrowserService.Decision(true,"",null,"wrong"))).isInstanceOf(IllegalArgumentException.class);
            guided.decide(again.taskId(),new GuidedBrowserService.Decision(true,"",null,"b".repeat(64)));
            assertThat(waitRun(c).status()).isEqualTo("SUCCEEDED");
            assertThat(fixed.state(c.project(),c.session()).definition().verified()).isTrue();
            assertThat(jdbc.sql("select status from manual_browser_component where id=:id")
                    .param("id",again.saved().version().id()).query(String.class).single()).isEqualTo("VERIFIED");
            verify(browserValidation,never()).start(anyString(),anyMap());
        } finally {jdbc.sql("delete from browser_user_grant where id=:id").param("id",grant).update();}
    }

    @Test void technicalPlanResolvesExactAcceptedVersionHandoffAndDoesNotBypassBrowserAuthorization() throws Exception {
        var c=seed();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=request->{calls.incrementAndGet();String prompt=request.get("prompt").toString();
            return Map.of("content",prompt.startsWith("质量验收：")?accepted():prompt.contains("阶段1：")?facts():"# R01 approved");};
        var attachments=new ArrayList<Map<String,Object>>();
        for(int i=0;i<3;i++)attachments.add(Map.of("alias","file"+i,"resourceId",Map.of("$component","generate","path","/artifacts/"+i+"/resourceId"),
                "version",Map.of("$component","generate","path","/artifacts/"+i+"/version")));
        var plan=Map.<String,Object>of("title","采购知识建模与交付","description","整理采购文件并交付建模成果。","components",List.of(
                Map.of("id","generate","tool","document.generate_bundle","dependsOn",List.of(),"arguments",Map.of(
                        "title","采购知识建模","instruction","Use exact evidence","source_refs",List.of(Map.of("alias","source","resourceId",c.input(),"version",1)),
                        "output_specs",List.of(Map.of("key","flow","fileName","flow.md"),Map.of("key","gaps","fileName","gaps.md"),Map.of("key","report","fileName","report.md")))),
                Map.of("id","deliver","tool","browser.delegate","dependsOn",List.of("generate"),"arguments",Map.of(
                        "url","https://mail-technical-fixture.invalid/","goal","仅测试计划中三份文件的附件交付","human_login",false,"allowed_domains",List.of("mail-technical-fixture.invalid"),"attachment_refs",attachments))),
                "businessStages",List.of(Map.of("id","analysis","title","业务建模","goal","生成三个成果","acceptance","核对原文","componentIds",List.of("generate")),
                        Map.of("id","delivery","title","成果交付","goal","交付三个成果","acceptance","核对实际结果","componentIds",List.of("deliver"))));
        assertThat(execution.callContinuousTool(c.run(),"token",Map.of("tool","work.plan_components","arguments",plan)).get("success")).isEqualTo(true);
        var result=execution.callContinuousTool(c.run(),"token",Map.of("tool","work.run_components","arguments",Map.of()));
        assertThat(result.get("failureType")).isEqualTo("COMPONENT_AUTHORIZATION_REQUIRED");
        var action=(Map<?,?>)result.get("requiredAction");assertThat(action.get("tool")).isEqualTo("browser.delegate");
        var actual=(Map<?,?>)action.get("arguments");var refs=(List<?>)actual.get("attachment_refs");
        var generated=works.stages(c.run()).getFirst().outputs();
        assertThat(refs).hasSize(3);
        for(int i=0;i<3;i++){var ref=(Map<?,?>)refs.get(i);assertThat(ref.get("resourceId")).isEqualTo(generated.get(i).resourceId());assertThat(ref.get("version")).isEqualTo(generated.get(i).version());}
        assertThat(technicalPlans.get(c.run()).orElseThrow().receipts()).extracting(TechnicalWorkflowPlanService.Receipt::status).containsExactly("SUCCEEDED","READY");
        assertThat(works.stages(c.run())).extracting(AgentWorkService.Stage::id).containsExactly("analysis","delivery");
        assertThat(works.stages(c.run()).getLast().inputs()).isEqualTo(generated);
        assertThat(calls.get()).isEqualTo(5);
        execution.callContinuousTool(c.run(),"token",Map.of("tool","work.run_components","arguments",Map.of()));
        assertThat(calls.get()).isEqualTo(5);
        verify(browserValidation,never()).start(anyString(),anyMap());
        var domain="mail-technical-fixture.invalid";
        var grant=UUID.randomUUID().toString();
        jdbc.sql("insert into browser_user_grant(id,owner_id,kind,scope_key,label,status,created_at,expires_at) values(:id,:owner,'DOMAIN',:key,:domain,'ACTIVE',:now,:expiry)")
                .param("id",grant).param("owner",ActorContext.current()).param("domain",domain).param("key",HashSupport.sha256("browser-domain:v1:"+domain))
                .param("now",Instant.now()).param("expiry",Instant.now().plusSeconds(300)).update();
        try {
            var dispatched=execution.callContinuousTool(c.run(),"token",Map.of("tool","work.run_components","arguments",Map.of()));
            assertThat(dispatched).as(dispatched.toString()).containsEntry("success",true);
            assertThat(dispatched).containsKey("guidedBrowserRun").containsEntry("taskComplete",false);
            var prompt=webPrompt(c);
            assertThat(prompt.saved()).isNull();
            assertThat(prompt.files()).extracting(FixedWorkService.Bound::resourceId).containsExactlyElementsOf(generated.stream().map(AgentWorkService.ResourceRef::resourceId).toList());
            assertThat(calls.get()).isEqualTo(5);
            var code="async def procedure(page, params, run): pass";
            var program=Map.<String,Object>of("version",3,"title","模拟操作","entry","https://"+domain+"/","hash","b".repeat(64),
                    "nativeBody","def recorded(page, params): pass","nativeSource",code,"steps",List.of(Map.of("id","1","action","goto")),"parameters",List.of());
            var demo=new ManualBrowserComponentService.Save(UUID.randomUUID().toString(),program,code,false);
            guided.decide(prompt.taskId(),new GuidedBrowserService.Decision(true,"",demo,null));
            assertThat(waitRun(c).status()).isEqualTo("SUCCEEDED");
            assertThat(technicalPlans.get(c.run()).orElseThrow().receipts().getLast().status()).isEqualTo("SUCCEEDED");
            assertThatThrownBy(()->guided.describe(prompt.taskId())).isInstanceOf(IllegalStateException.class);
            completeAgent(c);
            var def=fixed.state(c.project(),c.session()).definition();
            fixed.start(c.project(),c.session(),new FixedWorkService.Start(def.id(),UUID.randomUUID().toString()));
            var again=webPrompt(c);
            assertThat(def.verified()).isFalse();
            assertThat(again.saved().version().status()).isEqualTo("RECORDED");
            assertThat(again.saved().program()).isEqualTo(program);
            assertThat(again.files()).hasSize(3);
            assertThat(again.files()).isNotEqualTo(prompt.files());
            assertThat(calls.get()).isEqualTo(10);
            assertThatThrownBy(()->guided.decide(again.taskId(),new GuidedBrowserService.Decision(true,"",null,"wrong"))).isInstanceOf(IllegalArgumentException.class);
            guided.decide(again.taskId(),new GuidedBrowserService.Decision(true,"",null,"b".repeat(64)));
            assertThat(waitRun(c).status()).isEqualTo("SUCCEEDED");
            assertThat(fixed.state(c.project(),c.session()).definition().verified()).isTrue();
            assertThat(jdbc.sql("select status from manual_browser_component where id=:id")
                    .param("id",again.saved().version().id()).query(String.class).single()).isEqualTo("VERIFIED");
            verify(browserValidation,never()).start(anyString(),anyMap());
        } finally {jdbc.sql("delete from browser_user_grant where id=:id").param("id",grant).update();}
    }

    @Test void terminalBrowserHandoffIsArchivedAndLinkedEvenWhenBusinessNeedsVerification(){
        var c=seed();var taskId=UUID.randomUUID().toString();var stepId=UUID.randomUUID().toString();
        var plan=Map.<String,Object>of("title","测试浏览器交付","components",List.of(Map.of("id","browser","tool","browser.delegate","arguments",Map.of("url","https://fixture.invalid/","goal","模拟核验","allowed_domains",List.of("fixture.invalid")),"dependsOn",List.of())),
                "businessStages",List.of(Map.of("id","delivery","title","交付","goal","模拟交付","acceptance","核对本次结果","componentIds",List.of("browser"))));
        technicalPlans.install(c.run(),plan);
        String planId=jdbc.sql("select plan_id from assistant_run where id=:run").param("run",c.run()).query(String.class).single();
        jdbc.sql("insert into assistant_plan_step(id,plan_id,step_order,tool_name,tool_mode,title,description,arguments_json,risk_level,requires_confirmation,status) values(:id,:p,1,'browser.delegate','WRITE','交付','','{}','READ_ONLY',false,'SUCCEEDED')").param("id",stepId).param("p",planId).update();
        jdbc.sql("update technical_component_execution set step_id=:step,status='DELEGATED',output_json=:output where run_id=:run and component_id='browser'").param("step",stepId).param("output",json.writeValueAsString(Map.of("taskId",taskId))).param("run",c.run()).update();
        var actor=ActorContext.current();var format="browser-component-delivery-v1";var artifactName="browser-procedure-handoff.json";
        var payload=json.writeValueAsString(Map.of("format",format,"taskId",taskId,"execution",Map.of("state","failed","submissionState","DISPATCHED"),"trace",Map.of("steps",List.of(Map.of("tool","workflow_click"))),"script",Map.of("state","DRAFT_RETAINED","executable",false)));
        var raw=Map.<String,Object>of("id",taskId,"status",Map.of("state","failed"),"metadata",Map.of("sourceSubmissionState","DISPATCHED","componentDelivery",Map.of("format",format,"artifact",artifactName,"hash",HashSupport.sha256(payload),"scriptState","DRAFT_RETAINED")),
                "artifacts",List.of(Map.of("artifactId","component-delivery","parts",List.of(Map.of("file",Map.of("name",artifactName,"bytes",Base64.getEncoder().encodeToString(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8))))))));
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values(:id,:step,:actor,:session,:result)").param("id",taskId).param("step",stepId).param("actor",actor).param("session",c.session()).param("result",json.writeValueAsString(raw)).update();
        var service=new BrowserAgentService(jdbc,json,null,"http://127.0.0.1:1","test-token-".repeat(4));
        org.springframework.test.util.ReflectionTestUtils.setField(service,"knowledge",files);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"fixedWorks",fixed);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"technicalArtifacts",technicalArtifacts);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"componentPlans",technicalPlans);
        var status=service.status(taskId);assertThat(status).containsKey("componentDeliveryArchive").doesNotContainKey("savedProcedure");
        var archive=technicalArtifacts.list("BROWSER_HANDOFF",taskId);assertThat(archive).hasSize(1);assertThat(technicalArtifacts.read(archive.getFirst())).isEqualTo(payload);
        assertThat(visibility.internalIds(c.project())).contains(archive.getFirst().resourceId());
        var receipt=technicalPlans.get(c.run()).orElseThrow().receipts().getFirst();
        assertThat(receipt.status()).isEqualTo("NEEDS_VERIFICATION");assertThat(receipt.output()).containsKeys("taskId","componentDelivery").doesNotContainKey("procedure");
        service.status(taskId);assertThat(technicalArtifacts.list("BROWSER_HANDOFF",taskId)).isEqualTo(archive);
        assertThat(technicalPlans.get(c.run()).orElseThrow().receipts().getFirst().status()).isEqualTo("NEEDS_VERIFICATION");
    }

    @Test void directFirstRunUsesParsedPdfAndGeneratesReusableLogicOnlyAfterRealFiles() throws Exception {
        var c=seed();
        var source=files.importBytes(c.project(),"synthetic.pdf","application/pdf","synthetic test".getBytes());
        for(int i=0;i<100 && !"READY".equals(files.get(source.id()).parseStatus());i++)Thread.sleep(20);
        var versionId=jdbc.sql("select id from file_version where resource_id=:id and version_number=1").param("id",source.id()).query(String.class).single();
        jdbc.sql("insert into knowledge_ref(id,project_id,resource_id,file_version_id,version_number,chunk_index,source_name,text_content,location_json,content_hash,created_at) values(:ref,:project,:resource,:version,1,0,'synthetic.pdf','R01 sample evidence','{\"page\":1}','fixture',current_timestamp)")
                .param("ref",source.id()+":v1:0").param("project",c.project()).param("resource",source.id()).param("version",versionId).update();
        var args=seedGeneration(c,source.id());
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=request->{
            calls.incrementAndGet();
            if(request.get("prompt").toString().startsWith("质量验收："))return Map.of("content",accepted());
            assertThat(request.get("inputs").toString()).contains("R01 sample evidence","page","version");
            if(request.get("prompt").toString().contains("阶段1："))return Map.of("content",facts());
            assertThat(request.get("inputs").toString()).contains("_shared_facts","R01");
            return Map.of("content","# 独立报告 R01");
        };
        AssistantToolContracts.validate("document.generate_bundle",args);
        assertThat(fixed.state(c.project(),c.session()).definition()).isNull();
        var result=fixed.generateMarkdownBundle(c.run(),args,()->{},e->{});
        assertThat(calls.get()).isEqualTo(5);
        assertThat((List<?>)result.get("artifacts")).hasSize(3);
        var implementation=(FixedWorkDefinition)result.get("implementation");
        assertThat(implementation.steps()).hasSize(5);
        assertThat(implementation.steps().getLast().kind()).isEqualTo("QUALITY");
        assertThat(implementation.steps().getFirst().inputs().getFirst().resourceId()).isEqualTo(source.id());
        assertThat(implementation.steps().getFirst().code()).doesNotContain("R01 sample evidence");
        assertThat(fixed.state(c.project(),c.session()).definition()).isNull();
        var d=fixed.publish(c.run(),Map.of("implementation",implementation,"expected_version",0));
        completeAgent(c);fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));
        assertThat(waitRun(c).status()).isEqualTo("SUCCEEDED");
        assertThat(calls.get()).isEqualTo(10);
    }

    private String accepted(){return "{\"accepted\":true,\"findings\":[]}";}
    private String facts(){return "{\"facts\":[{\"id\":\"R01\",\"evidence\":\"synthetic\"}],\"uncertainties\":[],\"relationships\":[]}";}

    @Test void invalidFactsRetryOnlyTheModelInFirstGenerationAndReplay() throws Exception {
        var c=seed();
        var args=seedGeneration(c,c.input());
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var input=new java.util.concurrent.atomic.AtomicReference<Object>();
        worker.generate=request->{
            String prompt=request.get("prompt").toString();
            if (prompt.startsWith("质量验收：")) return Map.of("content",accepted());
            if (!prompt.contains("阶段1：")) {
                assertThat(request).doesNotContainKey("jsonOutput");
                assertThat(request.get("inputs").toString()).contains("R01");
                return Map.of("content","# R01 report");
            }
            assertThat(request).containsEntry("jsonOutput",true);
            assertThat(prompt).contains("/facts","/relationships","/uncertainties");
            int n=calls.incrementAndGet();
            if(n%2==1){
                input.set(request.get("inputs"));
                return Map.of("content","{\"facts\":[],\"relationships\":[]}");
            }
            assertThat(request.get("inputs")).isEqualTo(input.get());
            assertThat(prompt).contains("上次输出未通过校验","字段为空 /uncertainties");
            return Map.of("content","\ufeff```json\n"+facts()+"\n```");
        };
        var result=fixed.generateMarkdownBundle(c.run(),args,()->{},e->{});
        assertThat(calls).hasValue(2);
        var d=fixed.publish(c.run(),Map.of("implementation",result.get("implementation"),"expected_version",0));
        completeAgent(c);
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));
        var run=waitRun(c);
        assertThat(run.status()).isEqualTo("SUCCEEDED");
        assertThat(calls).hasValue(4);
        var output=run.stages().getFirst().output();
        assertThat(java.nio.file.Files.readString(files.filePath(output.resourceId(),output.version()))).isEqualTo(facts());
    }

    @Test void invalidJsonStopsBeforeSaveAndCanResumeFromTheSameJob() throws Exception {
        var c=seed();
        var args=seedGeneration(c,c.input());
        var count=new java.util.concurrent.atomic.AtomicInteger();
        var messages=new ArrayList<String>();
        worker.generate=request->{
            count.incrementAndGet();
            return Map.of("content",facts()+" private-text");
        };
        assertThatThrownBy(()->fixed.generateMarkdownBundle(c.run(),args,()->{},e->messages.add(e.toString())))
                .hasMessageContaining("共享分析底稿","自动修正后","JSON 语法错误").hasMessageNotContaining("private-text");
        assertThat(count).hasValue(2);
        assertThat(messages.toString()).contains("model_validation").doesNotContain("private-text");
        var raw=jdbc.sql("select stages_json from document_generation_job where last_run_id=:r")
                .param("r",c.run()).query(String.class).single();
        var stages=json.readValue(raw,FixedWorkService.StageResult[].class);
        assertThat(stages[0].status()).isEqualTo("FAILED");
        assertThat(stages).allMatch(st->st.output()==null);
        var resumed=newGenerationRun(c,"FAILED");
        var contract=fixed.prepareGenerationResume(resumed.run()).orElseThrow();
        worker.generate=r->{
            String prompt=r.get("prompt").toString();
            return Map.of("content",prompt.startsWith("质量验收：")?accepted():prompt.contains("阶段1：")?facts():"# R01 report");
        };
        assertThat((List<?>)fixed.generateMarkdownBundle(resumed.run(),contract,()->{},e->{}).get("artifacts")).hasSize(3);
    }

    @Test void jsonContractRejectsDuplicateKeysMultipleValuesAndPartialObjects() {
        for (var text:List.of("{\"a\":1,\"a\":2}",facts()+facts(),"{\"incomplete\":","[]","{}","null","text "+facts())) {
            assertThatThrownBy(()->ModelJsonOutput.validate(json,text,List.of())).isInstanceOf(ModelJsonOutput.Invalid.class);
        }
    }

    private Map<String,Object> seedGeneration(Context c,String source){
        var stage=new AgentWorkService.Stage("model","通用成果生成","RUNNING","","",List.of(new AgentWorkService.ResourceRef(source,1)),List.of());
        jdbc.sql("insert into agent_work(run_id,stages_json) values(:run,:stages)").param("run",c.run()).param("stages",json.writeValueAsString(List.of(stage))).update();
        return Map.of("stage_id","model","title","通用成果生成","instruction","Use exact evidence",
                "source_refs",List.of(Map.of("alias","source","resourceId",source,"version",1)),
                "output_specs",List.of(Map.of("key","report","fileName","report.md"),Map.of("key","flow","fileName","flow.md"),Map.of("key","gaps","fileName","gaps.md","instruction","include uncertainty")));
    }

    private Context newGenerationRun(Context c,String previousStatus){
        jdbc.sql("update assistant_run set status=:status where id=:id").param("status",previousStatus).param("id",c.run()).update();
        var id=UUID.randomUUID().toString();
        jdbc.sql("insert into assistant_context_snapshot(id,session_id,project_id,page,selection_json,allowed_resource_ids_json,resource_versions_json,context_hash,expires_at,created_at) values(:id,:s,:p,'project-home','{}','[]','{}','hash',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)")
                .param("id",id).param("s",c.session()).param("p",c.project()).update();
        jdbc.sql("insert into assistant_plan(id,session_id,context_snapshot_id,goal,summary,version,plan_hash,risk_level,status,affected_resources_json,expires_at,created_at,execution_mode) values(:id,:s,:id,'继续执行','',1,'hash','READ_ONLY','RUNNING','[]',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'AUTO')")
                .param("id",id).param("s",c.session()).update();
        jdbc.sql("insert into assistant_run(id,session_id,plan_id,idempotency_key,trace_id,status,created_at,gateway_token) values(:id,:s,:id,:id,:id,'RUNNING',CURRENT_TIMESTAMP,'token')")
                .param("id",id).param("s",c.session()).update();
        return new Context(c.project(),c.session(),id,c.input());
    }

    @Test void failedPhaseResumesAcrossAgentRunsWithoutRegeneratingSavedOutputs() throws Exception {
        var c=seed();var args=seedGeneration(c,c.input());
        var calls=new ArrayList<String>();
        worker.generate=request->{var prompt=request.get("prompt").toString();calls.add(prompt);
            if(prompt.contains("阶段1："))return Map.of("content",facts());
            if(prompt.contains("flow.md（flow）"))throw new IllegalStateException("模型输出上限");
            return Map.of("content","# " + prompt.substring(prompt.indexOf("当前阶段只生成一个最终成果"),Math.min(prompt.length(),prompt.indexOf("当前阶段只生成一个最终成果")+40)));};
        org.assertj.core.api.Assertions.assertThatThrownBy(()->fixed.generateMarkdownBundle(c.run(),args,()->{},e->{})).hasMessageContaining("输出上限");
        assertThat(calls).hasSize(3);
        assertThat(fixed.state(c.project(),c.session()).definition()).isNull();
        var old=jdbc.sql("select stages_json from agent_work where run_id=:id").param("id",c.run()).query(String.class).single();
        var first=json.readValue(old,AgentWorkService.Stage[].class)[0].outputs().getFirst();
        var resumed=newGenerationRun(c,"FAILED");
        var stored=fixed.prepareGenerationResume(resumed.run()).orElseThrow();
        assertThat((tools.jackson.databind.JsonNode)json.valueToTree(stored)).isEqualTo(json.valueToTree(args));
        worker.generate=request->{var prompt=request.get("prompt").toString();calls.add(prompt);
            if(prompt.startsWith("质量验收："))return Map.of("content",accepted());
            assertThat(prompt).doesNotContain("阶段1：","report.md（report）");
            assertThat(request.get("inputs").toString()).contains("R01");
            return Map.of("content","# resumed report");};
        var result=fixed.generateMarkdownBundle(resumed.run(),stored,()->{},e->{});
        assertThat(calls).hasSize(6);
        var outputs=(List<?>)result.get("artifacts");
        assertThat(outputs).hasSize(3);
        assertThat(((Map<?,?>)outputs.getFirst()).get("resourceId")).isEqualTo(first.resourceId());
        assertThat(jdbc.sql("select count(*) from document_generation_job where session_id=:s").param("s",c.session()).query(Integer.class).single()).isEqualTo(1);
        assertThat(fixed.generateMarkdownBundle(resumed.run(),stored,()->{},e->{}).get("artifacts")).isEqualTo(outputs);
        assertThat(calls).hasSize(6);
    }

    @Test void legacyUnpublishedGenerationCanRecoverOriginalContractWithoutReplanning() throws Exception {
        var c=seed();var args=seedGeneration(c,c.input());
        jdbc.sql("insert into assistant_plan_step(id,plan_id,step_order,tool_name,tool_mode,title,description,arguments_json,risk_level,requires_confirmation,status,error_detail) values(:id,:plan,1,'document.generate_bundle','WRITE','旧生成','',:args,'CREATE_VERSION',false,'FAILED','输出上限；未保存不完整成果')")
                .param("id",UUID.randomUUID().toString()).param("plan",c.run()).param("args",json.writeValueAsString(args)).update();
        jdbc.sql("update assistant_run set status='FAILED' where id=:id").param("id",c.run()).update();
        assertThat(fixed.state(c.project(),c.session()).preparation().state()).isEqualTo("RESUME_GENERATION");
        var next=newGenerationRun(c,"FAILED");var request=fixed.prepareGenerationResume(next.run()).orElseThrow();
        worker.generate=model->Map.of("content",model.get("prompt").toString().startsWith("质量验收：")?accepted():model.get("prompt").toString().contains("阶段1：")?facts():"# 独立成果");
        assertThat((List<?>)fixed.generateMarkdownBundle(next.run(),request,()->{},e->{}).get("artifacts")).hasSize(3);
    }

    @Test void fixedReplayCanResumeIndividualGeneratedReport() throws Exception {
        var c=seed();var args=seedGeneration(c,c.input());
        worker.generate=r->Map.of("content",r.get("prompt").toString().startsWith("质量验收：")?accepted():r.get("prompt").toString().contains("阶段1：")?facts():"# 初次成果");
        var first=fixed.generateMarkdownBundle(c.run(),args,()->{},e->{});
        var d=fixed.publish(c.run(),Map.of("implementation",first.get("implementation"),"expected_version",0));completeAgent(c);
        var calls=new ArrayList<String>();
        worker.generate=r->{var p=r.get("prompt").toString();calls.add(p);
            if(p.contains("flow.md（flow）"))throw new IllegalStateException("生成中断");
            return Map.of("content",p.contains("阶段1：")?facts():"# 新报告");};
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));
        var failed=waitRun(c);assertThat(failed.status()).isEqualTo("FAILED");assertThat(failed.canResume()).isTrue();assertThat(calls).hasSize(3);
        var saved=failed.stages().get(1).output().resourceId();
        worker.generate=r->{var p=r.get("prompt").toString();calls.add(p);if(p.startsWith("质量验收："))return Map.of("content",accepted());assertThat(p).doesNotContain("阶段1：","report.md（report）");return Map.of("content","# 恢复成果");};
        fixed.resume(c.project(),c.session(),failed.id(),new FixedWorkService.Resume(UUID.randomUUID().toString()));
        var done=waitRun(c);assertThat(done.status()).isEqualTo("SUCCEEDED");assertThat(calls).hasSize(6);
        assertThat(done.stages().get(1).output().resourceId()).isEqualTo(saved);
    }

    @Test void reviewRevisesOnlyAffectedFilesAndResumePreservesCommittedRevision() throws Exception {
        var c=seed();var args=seedGeneration(c,c.input());
        var calls=new ArrayList<String>();
        var review=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=r->{
            var prompt=r.get("prompt").toString();calls.add(prompt);
            if(prompt.contains("阶段1："))return Map.of("content",facts());
            if(prompt.startsWith("质量验收：")){
                if(review.incrementAndGet()==1)return Map.of("content","{\"accepted\":false,\"findings\":[{\"artifact\":\"artifact_1\",\"issue\":\"编号不一致\",\"revision\":\"对齐R01\",\"severity\":\"BLOCKER\",\"observed\":\"初稿\",\"basis\":\"synthetic\"},{\"artifact\":\"artifact_2\",\"issue\":\"流程遗漏\",\"revision\":\"补充已知分支\",\"severity\":\"BLOCKER\",\"observed\":\"初稿\",\"basis\":\"synthetic\"}]}");
                return Map.of("content",accepted());
            }
            if(prompt.startsWith("质量修订：只修订成果 artifact_1"))return Map.of("content","# 修订后的报告 R01");
            if(prompt.startsWith("质量修订：只修订成果 artifact_2"))throw new IllegalStateException("本阶段超时");
            return Map.of("content","# 初稿 R01");
        };
        assertThatThrownBy(()->fixed.generateMarkdownBundle(c.run(),args,()->{},e->{})).hasMessageContaining("超时");
        assertThat(calls).hasSize(7);assertThat(fixed.state(c.project(),c.session()).definition()).isNull();
        var saved=json.readValue(jdbc.sql("select stages_json from agent_work where run_id=:id").param("id",c.run()).query(String.class).single(),AgentWorkService.Stage[].class)[0];
        assertThat(saved.outputs()).hasSize(3);
        assertThat(saved.outputs().getFirst().version()).isEqualTo(2);
        var resumed=newGenerationRun(c,"FAILED");
        assertThat(fixed.state(c.project(),c.session()).definition()).isNull();
        var contract=fixed.prepareGenerationResume(resumed.run()).orElseThrow();
        worker.generate=r->{var p=r.get("prompt").toString();calls.add(p);
            if(p.startsWith("质量验收："))return Map.of("content",accepted());
            assertThat(p).startsWith("质量修订：只修订成果 artifact_2");
            var frozen=(Map<?,?>)r.get("inputs");
            assertThat(frozen.get("artifact_1")).isEqualTo("# 初稿 R01");
            assertThat(frozen.get("bundle_repair_decisions").toString()).contains("编号不一致","流程遗漏");
            return Map.of("content","# 修订后的流程 R01");};
        var result=fixed.generateMarkdownBundle(resumed.run(),contract,()->{},e->{});
        assertThat(calls).hasSize(9);
        var outputs=(List<?>)result.get("artifacts");
        assertThat(((Map<?,?>)outputs.get(0)).get("resourceId")).isEqualTo(saved.outputs().get(0).resourceId());
        assertThat(((Map<?,?>)outputs.get(0)).get("version")).isEqualTo(2);
        assertThat(((Map<?,?>)outputs.get(1)).get("version")).isEqualTo(2);
        assertThat(((Map<?,?>)outputs.get(2)).get("version")).isEqualTo(1);
        assertThat(fixed.publish(resumed.run(),Map.of("implementation",result.get("implementation"),"expected_version",0)).implementation().steps().getLast().kind()).isEqualTo("QUALITY");
    }

    @Test void advisoryFindingsNeverBlockDeliveryOrTriggerAnotherRewrite() throws Exception {
        var c=seed();var args=seedGeneration(c,c.input());
        var calls=new ArrayList<String>();
        worker.generate=r->{
            var p=r.get("prompt").toString();calls.add(p);
            if(p.startsWith("质量验收："))return Map.of("content",json.writeValueAsString(Map.of("accepted",false,"findings",List.of(
                    Map.of("artifact","artifact_1","severity","ADVISORY","issue","三份成果一致，建议增加非必要交叉引用","revision","可选优化"),
                    Map.of("artifact","artifact_2","severity","ADVISORY","issue","未发现实质冲突，无需修订")))));
            if(p.contains("阶段1："))return Map.of("content",facts());
            assertThat(p).doesNotStartWith("质量修订");
            return Map.of("content","# 已完成成果");
        };
        var generated=fixed.generateMarkdownBundle(c.run(),args,()->{},e->{});
        assertThat(calls).hasSize(5);
        var outputs=(List<?>)generated.get("artifacts");
        assertThat(outputs).allMatch(o->Objects.equals(((Map<?,?>)o).get("version"),1));
        var receipt=jdbc.sql("select details_json from artifact_quality_event where checkpoint_id in (select id from artifact_quality_checkpoint where session_id=:s) and event_type='ACCEPTED'")
                .param("s",c.session()).query(String.class).single();
        assertThat(receipt).contains("advisories","无需修订");
        var definition=fixed.publish(c.run(),Map.of("implementation",generated.get("implementation"),"expected_version",0));
        assertThat(definition.verified()).isFalse();
        assertThat(fixed.state(c.project(),c.session()).runs()).isEmpty();
    }

    @Test void finalAdjudicationSeparatesPersistentBlockersFromNonBlockingAdvice() throws Exception {
        var c=seed();var args=seedGeneration(c,c.input());
        var reviews=new java.util.concurrent.atomic.AtomicInteger();
        var revisions=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=r->{
            var prompt=r.get("prompt").toString();
            if(prompt.contains("阶段1："))return Map.of("content",facts());
            if(prompt.startsWith("质量验收：")){
                reviews.incrementAndGet();
                var inputs=(Map<?,?>)r.get("inputs");
                if(inputs.containsKey("remaining_blockers")){
                    assertThat(prompt).contains("最终阻断项裁决");
                    return Map.of("content",json.writeValueAsString(Map.of("findings",List.of(Map.of("artifact","artifact_1","severity","ADVISORY","issue","实际要求已经满足，仅为措辞建议")))));
                }
                return Map.of("content",json.writeValueAsString(Map.of("findings",List.of(Map.of("artifact","artifact_1","severity","BLOCKER","issue","需要对齐依据","revision","核查 R01","observed","R01","basis","synthetic")))));
            }
            if(prompt.startsWith("质量修订：")){return Map.of("content","# R01 成果 修订"+revisions.incrementAndGet());}
            return Map.of("content","# R01 成果");
        };
        var result=fixed.generateMarkdownBundle(c.run(),args,()->{},e->{});
        assertThat(((List<?>)result.get("artifacts"))).hasSize(3);
        assertThat(reviews.get()).isEqualTo(4);
        assertThat(revisions.get()).isEqualTo(2);
        assertThat(((List<?>)result.get("artifacts"))).anyMatch(o->Objects.equals(((Map<?,?>)o).get("version"),3));
        assertThat(jdbc.sql("select count(*) from artifact_quality_event where checkpoint_id in (select id from artifact_quality_checkpoint where session_id=:s) and event_type='BLOCKER_ADJUDICATION'").param("s",c.session()).query(Integer.class).single()).isEqualTo(1);
    }

    @Test void persistentMaterialDefectStaysBlockedEvenWhenModelClaimsAccepted() throws Exception {
        var c=seed();var args=seedGeneration(c,c.input());
        worker.generate=r->{
            var prompt=r.get("prompt").toString();
            if(prompt.contains("阶段1："))return Map.of("content",facts());
            if(prompt.startsWith("质量验收："))
                return Map.of("content",json.writeValueAsString(Map.of("accepted",true,"findings",List.of(Map.of("artifact","artifact_1","severity","BLOCKER","issue","原文依据缺失","revision","补充 R01","observed","初稿","basis","synthetic")))));
            return Map.of("content","# 初稿");
        };
        assertThatThrownBy(()->fixed.generateMarkdownBundle(c.run(),args,()->{},e->{})).hasMessageContaining("1 项实质性阻断问题","原文依据缺失");
        assertThat(jdbc.sql("select round_number from artifact_quality_checkpoint where session_id=:s").param("s",c.session()).query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("select count(*) from artifact_quality_event where checkpoint_id in (select id from artifact_quality_checkpoint where session_id=:s) and event_type='REVISION_STALLED'").param("s",c.session()).query(Integer.class).single()).isEqualTo(1);
        assertThat(fixed.state(c.project(),c.session()).definition()).isNull();
        assertThat(jdbc.sql("select status from artifact_quality_checkpoint where session_id=:s").param("s",c.session()).query(String.class).single()).isEqualTo("NEEDS_REVIEW");
        // Simulate a legacy checkpoint with unclassified findings, including
        // the exact shape of historical review failures. No draft is regenerated.
        jdbc.sql("update artifact_quality_checkpoint set findings_json=:f where session_id=:s")
                .param("f",json.writeValueAsString(List.of(Map.of("artifact","artifact_1","issue","无实质冲突，仅可读性建议","revision","无需修订"))))
                .param("s",c.session()).update();
        var next=newGenerationRun(c,"FAILED");
        var resumed=fixed.prepareGenerationResume(next.run()).orElseThrow();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=r->{calls.incrementAndGet();assertThat(r.get("prompt").toString()).startsWith("质量验收：");
            return Map.of("content",json.writeValueAsString(Map.of("accepted",false,"findings",List.of(Map.of("artifact","artifact_1","severity","ADVISORY","issue","无需修订")))));};
        var result=fixed.generateMarkdownBundle(next.run(),resumed,()->{},e->{});
        assertThat(calls.get()).isEqualTo(1);
        assertThat(((List<?>)result.get("artifacts"))).allMatch(o->Objects.equals(((Map<?,?>)o).get("version"),1));
        assertThat(fixed.publish(next.run(),Map.of("implementation",result.get("implementation"),"expected_version",0)).verified()).isFalse();
    }

    @Test void invalidReviewAnchorAutomaticallyRetriesWithSpecificFeedback() throws Exception {
        var c=seed();var args=seedGeneration(c,c.input());var reviews=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=r->{
            var p=r.get("prompt").toString();
            if(p.contains("阶段1："))return Map.of("content",facts());
            if(p.startsWith("质量验收：")){
                if(reviews.incrementAndGet()==1)return Map.of("content",json.writeValueAsString(Map.of("findings",List.of(Map.of("artifact","artifact_1","severity","BLOCKER","issue","编号错误","revision","修订编号","observed","不存在的文本","basis","synthetic")))));
                var inputs=(Map<?,?>)r.get("inputs");
                assertThat(inputs.get("validation_feedback").toString()).contains("artifact_1","observed");
                assertThat(inputs.get("invalid_review_response").toString()).contains("不存在的文本");
                return Map.of("content",accepted());
            }
            assertThat(p).doesNotStartWith("质量修订");
            return Map.of("content","# 初稿");
        };
        var result=fixed.generateMarkdownBundle(c.run(),args,()->{},e->{});
        assertThat(reviews.get()).isEqualTo(2);
        assertThat(((List<?>)result.get("artifacts"))).allMatch(o->Objects.equals(((Map<?,?>)o).get("version"),1));
    }

    @Autowired ArtifactQualityGate artifactQualityGate;
    @Test void reviewProtocolRejectsWrongArtifactAndDerivesAcceptanceFromSeverity() {
        var contract=new ArtifactQualityGate.Contract("必须注明原文依据","evidence",List.of("artifact_1","artifact_2"),2);
        var input=Map.of("shared_evidence","编号 R01","artifact_1","报告使用R03","artifact_2","使用R01");
        var blocker=Map.of("artifact","artifact_1","severity","BLOCKER","issue","编号错误","revision","改为R01","observed","报告使用R03","basis","编号 R01");
        var verdict=artifactQualityGate.verdict(json.writeValueAsString(Map.of("accepted",true,"findings",List.of(blocker))),contract,input);
        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.findings()).hasSize(1);
        var wrong=new LinkedHashMap<String,String>(blocker);wrong.put("artifact","artifact_2");
        assertThatThrownBy(()->artifactQualityGate.verdict(json.writeValueAsString(Map.of("findings",List.of(wrong))),contract,input)).hasMessageContaining("原文引文");
    }

    @Test void reviewLineReferencesMustBelongToCurrentBoundArtifactAndSource() {
        var contract=new ArtifactQualityGate.Contract("必须引用原文","evidence",List.of("artifact_1","artifact_2"),2);
        var input=Map.of("shared_evidence","共享底稿","artifact_1","标题\n使用编号R03","artifact_2","同级成果 R01","source_evidence_0","原文\n编号应为R01");
        var finding=new LinkedHashMap<String,String>(Map.of("artifact","artifact_1","severity","BLOCKER","issue","编号错误","revision","改为R01","observed","artifact_1： L2","basis","source_evidence_0:L2"));
        var result=artifactQualityGate.verdict(json.writeValueAsString(Map.of("findings",List.of(finding))),contract,input);
        assertThat(result.findings().getFirst().observed()).isEqualTo("使用编号R03");
        assertThat(result.findings().getFirst().basis()).isEqualTo("编号应为R01");
        finding.put("observed","artifact_2:L1");
        assertThatThrownBy(()->artifactQualityGate.verdict(json.writeValueAsString(Map.of("findings",List.of(finding))),contract,input)).hasMessageContaining("原文引文");
        finding.put("observed","artifact_1:L999");
        assertThatThrownBy(()->artifactQualityGate.verdict(json.writeValueAsString(Map.of("findings",List.of(finding))),contract,input)).hasMessageContaining("原文引文");
    }

    @Test void malformedAggregateReviewFallsBackToEachArtifactWithCompletePeerEvidence() throws Exception {
        var c=seed();var args=seedGeneration(c,c.input());
        var reviewed=new java.util.ArrayList<String>();var aggregate=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=r->{
            var p=r.get("prompt").toString();if(p.contains("阶段1："))return Map.of("content",facts());
            if(p.startsWith("质量验收：")){
                var inputs=(Map<?,?>)r.get("inputs");
                for(var alias:List.of("artifact_1","artifact_2","artifact_3"))assertThat(inputs.containsKey(alias)).isTrue();
                for(var alias:List.of("artifact_1","artifact_2","artifact_3"))
                    if(p.contains("本次仅审核 "+alias)){reviewed.add(alias);return Map.of("content","PASS");}
                aggregate.incrementAndGet();return Map.of("content","{\"findings\":[");
            }
            assertThat(p).doesNotStartWith("质量修订");
            return Map.of("content","# 原稿");
        };
        var result=fixed.generateMarkdownBundle(c.run(),args,()->{},e->{});
        assertThat(aggregate).hasValue(2);
        assertThat(reviewed).containsExactly("artifact_1","artifact_2","artifact_3");
        assertThat(((List<?>)result.get("artifacts"))).hasSize(3);
    }

    @Test void externalReviewReopensOnlyQualityAndUpdatesDependentInputVersions() throws Exception {
        var c=seed();var args=seedGeneration(c,c.input());
        worker.generate=r->Map.of("content",r.get("prompt").toString().startsWith("质量验收：")?accepted():r.get("prompt").toString().contains("阶段1：")?facts():"# 原始初稿");
        var first=fixed.generateMarkdownBundle(c.run(),args,()->{},e->{});
        var primary=works.stages(c.run()).getFirst();
        var flagged=new AgentWorkService.Stage(primary.id(),primary.title(),"FAILED","后续复核发现原文明确要求遗漏","",primary.inputs(),primary.outputs());
        var next=new AgentWorkService.Stage("delivery","后续交付","PENDING","","",primary.outputs(),List.of());
        works.update(c.run(),Map.of("stages",List.of(flagged,next)));
        assertThat(fixed.hasIncompleteGeneration(c.run())).isTrue();
        var active=fixed.reopenGenerationReview(c.run(),works.stages(c.run())).orElseThrow();
        assertThat(fixed.reopenGenerationReview(c.run(),works.stages(c.run()))).isEmpty();
        var reviews=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=r->{
            var prompt=r.get("prompt").toString();var input=(Map<?,?>)r.get("inputs");
            if(prompt.startsWith("质量验收：")){
                assertThat(input.get("external_review_observations").toString()).contains("原文明确要求遗漏");
                assertThat(input.get("source_evidence_0").toString()).contains("amount");
                if(reviews.incrementAndGet()==1)return Map.of("content",json.writeValueAsString(Map.of("findings",List.of(Map.of("artifact","artifact_1","severity","BLOCKER","issue","缺少依据","revision","补充原文金额","observed","原始初稿","basis","amount")))));
                return Map.of("content",accepted());
            }
            assertThat(prompt).startsWith("质量修订：只修订成果 artifact_1");
            return Map.of("content","# 修订后原文金额");
        };
        var recovered=fixed.generateMarkdownBundle(c.run(),active,()->{},e->{});
        var stages=works.stages(c.run());
        assertThat(stages.getFirst().status()).isEqualTo("SUCCEEDED");
        assertThat(stages.getFirst().outputs().getFirst().version()).isEqualTo(2);
        assertThat(stages.getLast().inputs()).isEqualTo(stages.getFirst().outputs());
        assertThat(fixed.hasIncompleteGeneration(c.run())).isFalse();
        assertThat(((List<?>)recovered.get("artifacts"))).hasSize(3);
    }

    @Test void completedOlderDraftWithEditsResumesOnlyQualityValidation() throws Exception {
        var c=seed();var args=seedGeneration(c,c.input());
        worker.generate=r->Map.of("content",r.get("prompt").toString().startsWith("质量验收：")?accepted():r.get("prompt").toString().contains("阶段1：")?facts():"# 初稿");
        var result=fixed.generateMarkdownBundle(c.run(),args,()->{},e->{});
        var outputs=(List<?>)result.get("artifacts");var first=(Map<?,?>)outputs.getFirst();
        var id=Objects.toString(first.get("resourceId"));files.createTextVersion(id,1,"# 人工修订".getBytes());
        // Simulate a historical pre-quality job; the new engine must adopt the
        // latest edited candidate version, not regenerate the draft or trust it blindly.
        var plan=(FixedWorkDefinition)result.get("implementation");
        var group=plan.businessStages().getFirst();
        var old=new FixedWorkDefinition(plan.title(),plan.steps().subList(0,4),plan.modelSnapshot(),
                List.of(new FixedWorkDefinition.BusinessStage(group.id(),group.title(),group.goal(),group.acceptance(),group.stepIds().subList(0,4),group.outcomes().subList(0,3))),
                plan.results(),plan.inputGuide(),plan.checks().stream().filter(x->!x.stepId().equals(plan.steps().getLast().id())).toList());
        var phases=Arrays.asList(json.readValue(jdbc.sql("select stages_json from document_generation_job where last_run_id=:r").param("r",c.run()).query(String.class).single(),FixedWorkService.StageResult[].class));
        jdbc.sql("update document_generation_job set plan_json=:plan,stages_json=:phases where last_run_id=:r")
                .param("plan",json.writeValueAsString(old)).param("phases",json.writeValueAsString(phases.subList(0,4))).param("r",c.run()).update();
        jdbc.sql("delete from artifact_quality_checkpoint where id like :key").param("key","generation:"+result.get("generationId")+":%").update();
        jdbc.sql("update assistant_run set status='FAILED' where id=:id").param("id",c.run()).update();
        assertThat(fixed.state(c.project(),c.session()).preparation().state()).isEqualTo("RESUME_GENERATION");
        var next=newGenerationRun(c,"FAILED");var restored=fixed.prepareGenerationResume(next.run()).orElseThrow();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=r->{calls.incrementAndGet();assertThat(r.get("prompt").toString()).startsWith("质量验收：");assertThat(r.get("inputs").toString()).contains("人工修订");return Map.of("content",accepted());};
        var done=fixed.generateMarkdownBundle(next.run(),restored,()->{},e->{});
        assertThat(calls).hasValue(1);
        var finalRef=(Map<?,?>)((List<?>)done.get("artifacts")).getFirst();
        assertThat(finalRef.get("resourceId")).isEqualTo(id);assertThat(finalRef.get("version")).isEqualTo(2);
    }

    @Test void fixedQualityRecoveryKeepsPreviouslyRevisedVersionAndNeverRerunsDrafts() throws Exception {
        var c=seed();var args=seedGeneration(c,c.input());
        worker.generate=r->Map.of("content",r.get("prompt").toString().startsWith("质量验收：")?accepted():r.get("prompt").toString().contains("阶段1：")?facts():"# 初稿");
        var original=fixed.generateMarkdownBundle(c.run(),args,()->{},e->{});
        var d=fixed.publish(c.run(),Map.of("implementation",original.get("implementation"),"expected_version",0));completeAgent(c);
        var calls=new ArrayList<String>();
        worker.generate=r->{var prompt=r.get("prompt").toString();calls.add(prompt);
            if(prompt.startsWith("质量验收："))return Map.of("content","{\"accepted\":false,\"findings\":[{\"artifact\":\"artifact_1\",\"issue\":\"A\",\"revision\":\"fix A\",\"severity\":\"BLOCKER\",\"observed\":\"初稿\",\"basis\":\"synthetic\"},{\"artifact\":\"artifact_2\",\"issue\":\"B\",\"revision\":\"fix B\",\"severity\":\"BLOCKER\",\"observed\":\"初稿\",\"basis\":\"synthetic\"}]}");
            if(prompt.startsWith("质量修订：只修订成果 artifact_1"))return Map.of("content","# 修订A");
            if(prompt.startsWith("质量修订：只修订成果 artifact_2"))throw new IllegalStateException("修订中断");
            return Map.of("content",prompt.contains("阶段1：")?facts():"# 初稿");};
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));
        var failed=waitRun(c);assertThat(failed.status()).isEqualTo("FAILED");assertThat(failed.canResume()).isTrue();
        assertThat(failed.stages().get(1).output().version()).isEqualTo(2);assertThat(calls).hasSize(7);
        worker.generate=r->{var p=r.get("prompt").toString();calls.add(p);
            if(p.startsWith("质量验收："))return Map.of("content",accepted());
            assertThat(p).startsWith("质量修订：只修订成果 artifact_2");return Map.of("content","# 修订B");};
        fixed.resume(c.project(),c.session(),failed.id(),new FixedWorkService.Resume(UUID.randomUUID().toString()));
        var done=waitRun(c);assertThat(done.status()).isEqualTo("SUCCEEDED");assertThat(calls).hasSize(9);
        assertThat(done.stages().get(1).output()).isEqualTo(failed.stages().get(1).output());
        assertThat(done.stages().get(2).output().version()).isEqualTo(2);
        assertThat(done.quality().status()).isEqualTo("PASSED");
    }

    @Test void singleStructuredInferenceProducesThreeRealMarkdownFiles() throws Exception {
        var c=seed();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        worker.generate=request -> {calls.incrementAndGet();return Map.of("content","{\"report\":\"# 报告 R01\",\"flow\":\"# 流程 R01\",\"gaps\":\"# 缺口 R01\"}");};
        var steps=new ArrayList<FixedWorkDefinition.Step>();
        steps.add(new FixedWorkDefinition.Step("bundle","共享业务分析","PROMPT","Return one JSON object","bundle.json",List.of(new FixedWorkDefinition.Input("source",c.input(),null,null))));
        for(var key:List.of("report","flow","gaps")) {
            var code=json.writeValueAsString(Map.of("tool","document.markdown","version",1,
                    "arguments",Map.of("content",Map.of("$input","bundle","as","json","path","/"+key))));
            steps.add(new FixedWorkDefinition.Step(key,key,"TOOL",code,key+".md",List.of(new FixedWorkDefinition.Input("bundle",null,"bundle",null))));
        }
        var group=new FixedWorkDefinition.BusinessStage("model","统一业务分析","生成三份报告","检验一致性",
                steps.stream().map(FixedWorkDefinition.Step::id).toList(),List.of(new FixedWorkDefinition.Outcome("report","PRIMARY"),
                new FixedWorkDefinition.Outcome("flow","PRIMARY"),new FixedWorkDefinition.Outcome("gaps","PRIMARY")));
        var d=fixed.publish(c.run(),Map.of("implementation",new FixedWorkDefinition("统一业务分析",steps,Map.of(),List.of(group)),"expected_version",0));
        completeAgent(c);
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));
        var finished=waitRun(c);
        assertThat(finished.status()).isEqualTo("SUCCEEDED");
        assertThat(calls.get()).isEqualTo(1);
        assertThat(finished.stages()).hasSize(4);
        assertThat(finished.stages().getFirst().output().name()).endsWith(".json");
        for(var stage:finished.stages().subList(1,4)) {
            assertThat(stage.output().name()).endsWith(".md");
            assertThat(java.nio.file.Files.readString(files.filePath(stage.output().resourceId(),stage.output().version()))).contains("R01");
        }
    }

    @Test void unresolvedBrowserSubmissionBlocksNewRunUntilVerifiedReceipt() throws Exception {
        var c=seed();var definition=publish(c,"PROMPT","Return a short summary");completeAgent(c);
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(definition.id(),UUID.randomUUID().toString()));var run=waitRun(c);
        jdbc.sql("update fixed_work_run set status='FAILED' where id=:id").param("id",run.id()).update();
        var task=UUID.randomUUID().toString();var evidence=json.writeValueAsString(Map.of("metadata",Map.of("executionProgress",Map.of("submissionState","DISPATCHED","verificationState","PENDING"))));
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values(:id,:step,'default',:session,:result)")
            .param("id",task).param("step",run.id()+":browser").param("session",c.session()).param("result",evidence).update();
        assertThatThrownBy(()->fixed.start(c.project(),c.session(),new FixedWorkService.Start(definition.id(),UUID.randomUUID().toString()))).hasMessageContaining("提交结果尚未核实");
        assertThat(fixed.state(c.project(),c.session()).submissionBlocked()).isTrue();
        var verified=json.writeValueAsString(Map.of("status",Map.of("state","completed"),
                "metadata",Map.of("executionProgress",Map.of("submissionState","DISPATCHED","verificationState","VERIFIED"))));
        jdbc.sql("update browser_agent_task set last_result=:result where task_id=:id")
            .param("id",task).param("result",verified).update();
        assertThatCode(()->fixed.assertNoUnverifiedSubmission(c.session())).doesNotThrowAnyException();
        assertThat(fixed.state(c.project(),c.session()).submissionBlocked()).isFalse();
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

    @Test void failedBusinessDoesNotStopHandoffArchiveRetry(){
        var browser=mock(BrowserAgentService.class);var reconciler=new TechnicalArchiveReconciler(jdbc,browser,journal);
        var id=UUID.randomUUID().toString();
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values(:id,:id,'default','background-test','{}')").param("id",id).update();
        var status=Map.of("state","failed");var metadata=Map.of("componentDelivery",Map.of("hash","receipt"));
        when(browser.status(id)).thenReturn(Map.of("status",status,"metadata",metadata,"componentDeliveryIssue","temporary failure"),
                Map.of("status",status,"metadata",metadata,"componentDeliveryArchive",Map.of("resourceId","saved")));
        reconciler.reconcileBrowser(id);
        assertThat(jdbc.sql("select reconciled from browser_agent_task where task_id=:id").param("id",id).query(Boolean.class).single()).isFalse();
        reconciler.reconcileBrowser(id);
        assertThat(jdbc.sql("select reconciled from browser_agent_task where task_id=:id").param("id",id).query(Boolean.class).single()).isTrue();
        verify(browser,times(2)).status(id);verifyNoMoreInteractions(browser);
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
        journal.begin(id, d.id(), d.implementation(), step, 0, Map.of(), false);
        assertThatThrownBy(() -> journal.begin(id, d.id(), d.implementation(), step, 0, Map.of(), false))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        journal.interrupted(id, "未收到明确结果，不自动重试");
        journal.archive(c.project(), id);
        assertThat(journal.entries(id).getFirst().get("status")).isEqualTo("NEEDS_VERIFICATION");
        assertThat(technicalArtifacts.list("EXECUTION", id)).hasSize(1);
    }
    @Test void textGenerationFailureIsRecoverableAndKeepsSafeProgressMetadata() {
        var c = seed();
        var d = publish(c, "PROMPT", "固定提示词");
        var id = UUID.randomUUID().toString();
        var step = d.implementation().steps().getFirst();
        journal.begin(id, d.id(), d.implementation(), step, 0, Map.of());
        journal.modelProgress(id, step.id(), Map.of("phase","generating","attempt",2,"elapsedSeconds",500,"text","private content"));
        journal.interrupted(id, "模型连续 420 秒未返回有效进展");
        var entry = journal.entries(id).getFirst();
        assertThat(entry.get("status")).isEqualTo("FAILED");
        assertThat(entry.get("replaySafe")).isEqualTo(true);
        assertThat(entry.get("progress").toString()).contains("generating", "500").doesNotContain("private content");
    }

    @org.springframework.boot.test.context.TestConfiguration
    static class Config {
        @org.springframework.context.annotation.Bean
        @org.springframework.context.annotation.Primary
        FakeWorker fixedTestWorker() { return new FakeWorker(); }
    }
    static class FakeWorker extends WorkerClient {
        final java.util.concurrent.atomic.AtomicInteger searches=new java.util.concurrent.atomic.AtomicInteger();
        @Override public Map<String,Object> discoverResearchSources(String topic,int maxSources) {
            return Map.of("sources",List.of(Map.of("url","https://research.invalid/report/"+searches.incrementAndGet())));
        }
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
        public Map<String,Object> fixedWorkModelStreaming(Object request, java.util.function.Consumer<Map<String,Object>> progress) {
            progress.accept(Map.of("type","progress","phase","generating","attempt",1,"elapsedSeconds",1));
            return generate.apply((Map<String,Object>)request);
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

    @Test void firstPassRetainsWholeWorkflowBeforePublicationAndWithoutSecondRun() {
        var c=seed();
        var r=new AgentWorkService.ResourceRef(c.input(),1);
        var before=List.of(new AgentWorkService.Stage("prepare","准备材料","PENDING","依据输入生成材料","",List.of(r),List.of()),
                new AgentWorkService.Stage("review","验收材料","PENDING","检查成果完整","",List.of(),List.of()));
        works.update(c.run(),Map.of("stages",before));
        var initial=fixed.state(c.project(),c.session()).capture();
        assertThat(initial.totalStages()).isEqualTo(2);
        assertThat(initial.readyStages()).isZero();
        assertThat(initial.state()).isEqualTo("CAPTURED");
        var first=new FixedWorkDefinition.Step("prepare","准备材料","PROMPT","处理输入","初稿.md",List.of(new FixedWorkDefinition.Input("source",c.input(),null,null)));
        var second=new FixedWorkDefinition.Step("review","验收材料","PROMPT","核对成果","最终.md",List.of(new FixedWorkDefinition.Input("draft",null,"prepare",null)));
        var group1=new FixedWorkDefinition.BusinessStage("prepare","准备材料","依据输入生成材料","核对材料",List.of("prepare"),List.of(new FixedWorkDefinition.Outcome("prepare","PRIMARY")));
        var group2=new FixedWorkDefinition.BusinessStage("review","验收材料","检查成果完整","核对最终成果",List.of("review"),List.of(new FixedWorkDefinition.Outcome("review","PRIMARY")));
        var result=files.importBytes(c.project(),"初稿.md","text/markdown","sample".getBytes());
        var out=new AgentWorkService.ResourceRef(result.id(),1);
        var completed=new AgentWorkService.Stage("prepare","准备材料","SUCCEEDED","已完成","",List.of(r),List.of(out));
        works.update(c.run(),Map.of("stages",List.of(completed,before.getLast())));
        fixed.publish(c.run(),Map.of("implementation",new FixedWorkDefinition("示例",List.of(first),Map.of(),List.of(group1)),"expected_version",0));
        var partial=fixed.state(c.project(),c.session()).capture();
        assertThat(partial.totalStages()).isEqualTo(2);
        assertThat(partial.readyStages()).isEqualTo(1);
        assertThat(partial.stages().getFirst().goal()).isEqualTo("依据输入生成材料");
        assertThat(partial.revision()).isGreaterThan(initial.revision());
        works.update(c.run(),Map.of("stages",List.of(new AgentWorkService.Stage("review","验收材料","SUCCEEDED","","",List.of(out),List.of(out)))));
        var definition=fixed.publish(c.run(),Map.of("implementation",new FixedWorkDefinition("示例",List.of(first,second),Map.of(),List.of(group1,group2)),"expected_version",1));
        completeAgent(c);
        var finalState=fixed.state(c.project(),c.session());
        assertThat(finalState.capture().state()).isEqualTo("READY");
        assertThat(finalState.capture().readyStages()).isEqualTo(2);
        assertThat(finalState.runs()).isEmpty();
        assertThat(definition.verified()).isFalse();
        assertThat(fixed.state(c.project(),c.session()).capture().revision()).isEqualTo(finalState.capture().revision());
        assertThat(jdbc.sql("select count(*) from workflow_capture_revision where session_id=:s").param("s",c.session()).query(Integer.class).single()).isEqualTo(finalState.capture().revision());
    }

    @Test void captureRetainsUnconfirmedExternalStageWithoutPublishingIt() {
        var c=seed();
        var result=files.importBytes(c.project(),"材料.md","text/markdown","sample".getBytes());
        var ref=new AgentWorkService.ResourceRef(result.id(),1);
        works.update(c.run(),Map.of("stages",List.of(new AgentWorkService.Stage("prepare","准备材料","SUCCEEDED","","",List.of(),List.of(ref)),
                new AgentWorkService.Stage("deliver","外部交付","RUNNING","交付本轮材料","",List.of(ref),List.of()))));
        var step=new FixedWorkDefinition.Step("prepare","准备材料","PROMPT","生成材料","材料.md",List.of(new FixedWorkDefinition.Input("source",c.input(),null,null)));
        var group=new FixedWorkDefinition.BusinessStage("prepare","准备材料","生成材料","核对材料",List.of("prepare"),List.of(new FixedWorkDefinition.Outcome("prepare","PRIMARY")));
        var prefix=fixed.publish(c.run(),Map.of("implementation",new FixedWorkDefinition("示例",List.of(step),Map.of(),List.of(group)),"expected_version",0));
        var task=UUID.randomUUID().toString();var sourceStep=UUID.randomUUID().toString();
        jdbc.sql("insert into assistant_plan_step(id,plan_id,step_order,tool_name,tool_mode,title,description,arguments_json,risk_level,requires_confirmation,status) values(:id,:plan,1,'browser.delegate','WRITE','交付','','{}','READ_ONLY',true,'SUCCEEDED')")
                .param("id",sourceStep).param("plan",c.run()).update();
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result,bound_stage_ids,reconciled) values(:task,:step,:owner,:session,:result,:stages,true)")
                .param("task",task).param("step",sourceStep).param("owner",ActorContext.current()).param("session",c.session())
                .param("result",json.writeValueAsString(Map.of("status",Map.of("state","failed"),"metadata",Map.of("sourceSubmissionState","UNKNOWN"))))
                .param("stages",json.writeValueAsString(List.of("deliver"))).update();
        completeAgent(c);
        var state=fixed.state(c.project(),c.session());
        assertThat(state.capture().state()).isEqualTo("VERIFY_REQUIRED");
        assertThat(state.capture().totalStages()).isEqualTo(2);
        assertThat(state.capture().readyStages()).isEqualTo(1);
        assertThat(state.capture().stages().getLast().sourceTaskId()).isEqualTo(task);
        assertThat(state.capture().stages().getLast().sourceStepId()).isEqualTo(sourceStep);
        assertThat(state.capture().stages().getLast().inputs()).containsExactly(ref);
        assertThat(state.definition().id()).isEqualTo(prefix.id());
        assertThat(state.runs()).isEmpty();
    }

    @Test void mixedBrowserAttachmentReplayUsesCurrentFileRatherThanArchivedBytes() throws Exception {
        var c=seed();
        var step=new FixedWorkDefinition.Step("report","生成报告","PROMPT","生成报告","报告.md",List.of(new FixedWorkDefinition.Input("source",c.input(),null,null)));
        var group=new FixedWorkDefinition.BusinessStage("report","生成报告","生成报告","核对报告",List.of("report"),List.of(new FixedWorkDefinition.Outcome("report","PRIMARY")));
        var old=fixed.publish(c.run(),Map.of("implementation",new FixedWorkDefinition("混合业务",List.of(step),Map.of(),List.of(group)),"expected_version",0));
        fixed.startForAgent(c.run());var first=waitRun(c);assertThat(first.status()).isEqualTo("SUCCEEDED");
        var output=first.stages().getFirst().output();
        var ref=new AgentWorkService.ResourceRef(output.resourceId(),output.version());
        var plan=List.of(new AgentWorkService.Stage("report","生成报告","SUCCEEDED","","",List.of(),List.of(ref)),
                new AgentWorkService.Stage("delivery","网页交付","SUCCEEDED","","",List.of(ref),List.of()));
        jdbc.sql("insert into agent_work(run_id,stages_json) values(:run,:stages)").param("run",c.run()).param("stages",json.writeValueAsString(plan)).update();
        var parameters=files.importBytes(c.project(),"参数.json","application/json","{}".getBytes()).id();
        var task=UUID.randomUUID().toString();var hash="a".repeat(64);
        var refs=List.of(new BrowserAttachmentSupport.Ref("report",output.resourceId(),output.version()));
        var merged=fixed.retainBrowser(c.run(),task,hash,parameters,List.of("delivery"),old.id(),refs);
        var browser=merged.implementation().steps().getLast();
        assertThat(browser.inputs()).anyMatch(input->"report".equals(input.stepId()));
        assertThat(FixedToolCall.attachmentBindings(FixedToolCall.parse(json,browser).arguments())).containsEntry("report","file1");
        assertThat(browser.code()).doesNotContain("result",output.resourceId());
        assertThat(merged.verified()).isFalse();
        completeAgent(c);
        var captured=new java.util.concurrent.atomic.AtomicReference<BrowserAttachmentSupport.Transfer>();
        when(browserValidation.replayResult(eq(task),eq(hash),anyMap(),eq(c.session()),anyString(),any(),any(),any(BrowserAttachmentSupport.Transfer.class))).thenAnswer(call->{
            captured.set(call.getArgument(7));
            return new BrowserAgentService.ReplayResult("模拟交付验证",List.of());
        });
        worker.generate=request->Map.of("content","new report bytes");
        fixed.start(c.project(),c.session(),new FixedWorkService.Start(merged.id(),UUID.randomUUID().toString()));
        var repeated=waitRun(c);
        assertThat(repeated.status()).isEqualTo("SUCCEEDED");
        assertThat(captured.get()).isNotNull();
        assertThat(new String(Base64.getDecoder().decode(captured.get().payloads().get("report")),java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("new report bytes");
        assertThat(captured.get().manifest().getFirst().get("name")).isEqualTo("报告.md");
    }

    @Test void attachmentSelectionRejectsUnrelatedFilesAndUsesExactVersion() {
        var c=seed();
        var file=files.importBytes(c.project(),"模拟附件.md","text/markdown","first".getBytes());
        files.createTextVersion(file.id(),1,"second".getBytes());
        var stage=new AgentWorkService.Stage("deliver","交付","RUNNING","","",List.of(new AgentWorkService.ResourceRef(file.id(),1)),List.of());
        var allowed=BrowserAttachmentSupport.parse(List.of(Map.of("alias","report","resourceId",file.id(),"version",1)),List.of(stage));
        var transfer=BrowserAttachmentSupport.prepare(files,c.project(),allowed);
        assertThat(new String(Base64.getDecoder().decode(transfer.payloads().get("report")))).isEqualTo("first");
        assertThat(transfer.manifest().getFirst()).containsEntry("name","模拟附件.md").containsKey("sha256");
        assertThatThrownBy(()->BrowserAttachmentSupport.parse(List.of(Map.of("alias","report","resourceId",file.id(),"version",2)),List.of(stage))).hasMessageContaining("已登记");
        assertThatThrownBy(()->BrowserAttachmentSupport.prepare(files,"another-project",allowed)).hasMessageContaining("当前项目");
    }

    @Test void mixedBrowserArchivalAppendsScopedStageAndBindsCurrentUpstreamText() throws Exception {
        var c=seed();
        var step=new FixedWorkDefinition.Step("report","生成报告","PROMPT","生成报告","报告.md",List.of(new FixedWorkDefinition.Input("source",c.input(),null,null)));
        var group=new FixedWorkDefinition.BusinessStage("report","生成报告","生成报告","核对报告",List.of("report"),List.of(new FixedWorkDefinition.Outcome("report","PRIMARY")));
        var old=fixed.publish(c.run(),Map.of("implementation",new FixedWorkDefinition("混合业务",List.of(step),Map.of(),List.of(group)),"expected_version",0));
        fixed.startForAgent(c.run());var run=waitRun(c);assertThat(run.status()).isEqualTo("SUCCEEDED");
        var output=run.stages().getFirst().output();
        var report=new AgentWorkService.ResourceRef(output.resourceId(),output.version());
        var plan=List.of(new AgentWorkService.Stage("report","生成报告","SUCCEEDED","","",List.of(),List.of(report)),
                new AgentWorkService.Stage("delivery","浏览器交付","SUCCEEDED","","",List.of(report),List.of()));
        var incomplete=new AgentWorkService.Work(c.run(),c.session(),"混合业务","FAILED","交付未完成","混合业务",Instant.now().minusSeconds(60),
                List.of(plan.getFirst(),new AgentWorkService.Stage("delivery","浏览器交付","FAILED","交付未完成","",List.of(report),List.of())),Map.of("fixedRunId",run.id()));
        var projected=fixed.overlay(c.project(),incomplete);
        assertThat(projected.status()).isEqualTo("FAILED");
        assertThat(projected.stages()).containsExactlyElementsOf(incomplete.stages());
        assertThat(projected.result()).containsEntry("workStatus","MIXED_PARTIAL");
        jdbc.sql("insert into agent_work(run_id,stages_json) values(:run,:stages)").param("run",c.run()).param("stages",json.writeValueAsString(plan)).update();
        var parameters=files.importBytes(c.project(),"参数.json","application/json","{\"body\":\"result\",\"subject\":\"报告\"}".getBytes()).id();
        var task=UUID.randomUUID().toString();var hash="a".repeat(64);
        assertThatThrownBy(()->fixed.retainBrowser(c.run(),task,hash,parameters,List.of("delivery"),"outdated")).hasMessageContaining("版本");
        var merged=fixed.retainBrowser(c.run(),task,hash,parameters,List.of("delivery"),old.id());
        assertThat(merged.version()).isEqualTo(old.version()+1);assertThat(merged.verified()).isFalse();
        assertThat(merged.implementation().steps().getFirst()).isEqualTo(old.implementation().steps().getFirst());
        assertThat(merged.implementation().modelSnapshot()).isEqualTo(old.implementation().modelSnapshot());
        assertThat(merged.implementation().businessStages()).extracting(FixedWorkDefinition.BusinessStage::id).containsExactly("report","delivery");
        var browser=merged.implementation().steps().getLast();
        assertThat(browser.inputs()).anyMatch(input->"report".equals(input.stepId()));
        var call=FixedToolCall.parse(json,browser);
        var resolved=(Map<?,?>)FixedToolCall.bind(call.arguments(),Map.of("parameters","{\"body\":\"result\",\"subject\":\"报告\"}","upstream1","本轮新成果"),json);
        assertThat(resolved.get("parameters")).isEqualTo(Map.of("body","本轮新成果","subject","报告"));
        assertThat(fixed.retainBrowser(c.run(),task,hash,parameters,List.of("delivery"),old.id()).id()).isEqualTo(merged.id());
        assertThat(fixed.state(c.project(),c.session()).runs()).hasSize(1); // archival never replays
    }

    @Test void archiveOnlyReviewPreservesFailedExecutionAndDoesNotInvokeModel() throws Exception {
        var c = seed(); var d = publish(c,"PROMPT","固定提示词");
        worker.generate = request -> { throw new IllegalStateException("模型生成超时"); };
        fixed.startForAgent(c.run()); var failed = waitRun(c);
        assertThat(failed.status()).isEqualTo("FAILED");
        completeAgent(c);
        var maintenance = UUID.randomUUID().toString();
        jdbc.sql("""
                insert into assistant_plan(id,session_id,context_snapshot_id,goal,summary,version,plan_hash,risk_level,status,affected_resources_json,expires_at,created_at,execution_mode)
                values (:id,:session,:context,'固化工序','',1,'hash','READ_ONLY','RUNNING','[]',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'AUTO')
                """).param("id",maintenance).param("session",c.session()).param("context",c.run()).update();
        jdbc.sql("""
                insert into assistant_run(id,session_id,plan_id,idempotency_key,trace_id,status,created_at,gateway_token)
                values (:id,:session,:id,:id,:id,'RUNNING',CURRENT_TIMESTAMP,'token')
                """).param("id",maintenance).param("session",c.session()).update();
        jdbc.sql("""
                insert into assistant_plan_step(id,plan_id,step_order,tool_name,tool_mode,title,description,arguments_json,risk_level,requires_confirmation,status)
                values(:id,:plan,1,'agent.execute','READ','自主处理任务','','{}','READ_ONLY',false,'PENDING')
                """).param("id",UUID.randomUUID().toString()).param("plan",maintenance).update();
        assertThat(execution.completeExistingImplementationOnly(execution.get(maintenance),"固化工序",new LinkedHashMap<>())).isTrue();
        var completed=execution.get(maintenance);
        assertThat(completed.status()).isEqualTo("SUCCEEDED");
        assertThat(completed.resultSummary()).contains("第 1 版已发布", "尚未通过成功运行验证", "未重新执行业务");
        assertThat(completed.result()).containsEntry("workStatus","IMPLEMENTATION_ONLY");
        var current=fixed.state(c.project(),c.session());
        assertThat(current.definition().id()).isEqualTo(d.id());
        assertThat(current.runs()).hasSize(1);
        assertThat(current.runs().getFirst().id()).isEqualTo(failed.id());
        assertThat(current.runs().getFirst().status()).isEqualTo("FAILED");
        assertThat(works.list(c.project()).stream().filter(work -> work.sessionId().equals(c.session())).findFirst().orElseThrow().status()).isEqualTo("FAILED");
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
        assertThat(fixed.state(c.project(),c.session()).runs()).hasSize(1);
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
    @Test void executionMetricsRemainAvailable() {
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
