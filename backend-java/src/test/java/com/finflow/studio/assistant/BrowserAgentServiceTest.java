package com.finflow.studio.assistant;

import com.finflow.studio.auth.ActorContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class BrowserAgentServiceTest {
    BrowserAgentService service;
    JdbcClient jdbc;
    @Test void componentDeliveryIsBoundToTerminalTaskAndHashEvenOnFailure() {
        var mapper=new ObjectMapper();
        var id="12345678-1234-1234-1234-123456789012";
        var format="browser-component-delivery-v1";
        var name="browser-procedure-handoff.json";
        var data=new LinkedHashMap<String,Object>(Map.of("format",format,"taskId",id,"execution",Map.of("state","failed"),
                "script",Map.of("state","VALIDATED_DRAFT","executable",false),"trace",Map.of("steps",List.of())));
        var content=mapper.writeValueAsString(data);
        var metadata=new LinkedHashMap<String,Object>(Map.of("format",format,"artifact",name,"hash",HashSupport.sha256(content),"scriptState","VALIDATED_DRAFT"));
        var part=new LinkedHashMap<String,Object>(Map.of("name",name,"bytes",Base64.getEncoder().encodeToString(content.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        var task=Map.<String,Object>of("status",Map.of("state","failed"),"metadata",Map.of("componentDelivery",metadata),
                "artifacts",List.of(Map.of("artifactId","component-delivery","parts",List.of(Map.of("file",part)))));
        assertThat(BrowserAgentService.componentDeliveryContent(id,task,mapper)).contains(content);
        assertThatThrownBy(()->BrowserAgentService.componentDeliveryContent("other-task",task,mapper)).isInstanceOf(IllegalArgumentException.class);
        metadata.put("hash","sha256:tampered");
        assertThatThrownBy(()->BrowserAgentService.componentDeliveryContent(id,task,mapper)).hasMessageContaining("哈希");
        data.put("script",Map.of("state","VALIDATED_DRAFT","executable",true));
        var forged=mapper.writeValueAsString(data);metadata.put("hash",HashSupport.sha256(forged));
        part.put("bytes",Base64.getEncoder().encodeToString(forged.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThatThrownBy(()->BrowserAgentService.componentDeliveryContent(id,task,mapper)).hasMessageContaining("实际任务状态");
    }

    @Test void verificationGoalPreservesOriginalSiteAndNeverUploadsOrPublishes() {
        var goal=BrowserAgentService.verificationGoal(Map.of("url","https://example.org/mail","goal","核对指定交付","allowed_domains",List.of("auth.example.org"),
                "attachment_refs",List.of(Map.of("alias","private")),"stage_ids",List.of("send")));
        assertThat(goal).containsEntry("url","https://example.org/mail").containsEntry("read_only_recovery",true)
                .containsEntry("verification_only",true).containsEntry("approval_mode","CONFIRM")
                .doesNotContainKeys("attachment_refs","attachment_manifest","stage_ids","replay_source");
        assertThat((List<?>)goal.get("allowed_domains")).hasSize(2);
        assertThat(goal.get("goal").toString()).contains("禁止上传","不重新执行原业务","未知");
        var task=new LinkedHashMap<String,Object>();
        task.put("status",Map.of("state","completed"));task.put("metadata",Map.of("verificationOnly",true));
        BrowserAgentService.projectProcedureStatus(task);
        assertThat(task).containsEntry("procedureState","VERIFICATION_ONLY").doesNotContainKeys("savedProcedure","procedureIssue");
    }

    @Test void recoveryCandidateUsesOnlyLatestOriginalTaskAndConservativeSubmissionState() {
        jdbc.sql("insert into assistant_plan(id,session_id,context_snapshot_id,goal,summary,version,plan_hash,risk_level,status,affected_resources_json,expires_at,created_at) values('recovery-plan','session-1','ctx','goal','',1,'hash','READ_ONLY','FAILED','[]',current_timestamp,current_timestamp)").update();
        jdbc.sql("insert into assistant_plan_step(id,plan_id,step_order,tool_name,tool_mode,title,description,arguments_json,risk_level,requires_confirmation,status) values('step-1','recovery-plan',1,'browser.delegate','WRITE','task','','{}','READ_ONLY',false,'SUCCEEDED')").update();
        var json=new ObjectMapper();
        try(var actor=ActorContext.bind("alice")) {
            jdbc.sql("update browser_agent_task set last_result=:result where task_id='task-1'")
                    .param("result",json.writeValueAsString(Map.of("status",Map.of("state","failed"),"metadata",Map.of("sourceSubmissionState","UNKNOWN")))).update();
            assertThat(service.recoveryCandidate("session-1")).contains("task-1");
            assertThat(service.recoveryCandidate("another-session")).isEmpty();
            jdbc.sql("update browser_agent_task set last_result=:result where task_id='task-1'")
                    .param("result",json.writeValueAsString(Map.of("status",Map.of("state","failed"),"metadata",Map.of("sourceSubmissionState","NOT_STARTED")))).update();
            assertThat(service.recoveryCandidate("session-1")).isEmpty();
        }
        try(var actor=ActorContext.bind("bob")) {assertThat(service.recoveryCandidate("session-1")).isEmpty();}
    }

    @Test void readOnlyVerificationActuallyDelegatesOnceAndKeepsOriginalFailure() throws Exception {
        var mapper=new ObjectMapper();
        jdbc.sql("insert into assistant_plan(id,session_id,context_snapshot_id,goal,summary,version,plan_hash,risk_level,status,affected_resources_json,expires_at,created_at) values('source-plan','session-1','ctx','goal','',1,'hash','READ_ONLY','FAILED','[]',current_timestamp,current_timestamp)").update();
        jdbc.sql("insert into assistant_plan(id,session_id,context_snapshot_id,goal,summary,version,plan_hash,risk_level,status,affected_resources_json,expires_at,created_at) values('verify-plan','session-1','ctx','继续','',1,'hash','READ_ONLY','RUNNING','[]',current_timestamp,current_timestamp)").update();
        jdbc.sql("insert into assistant_run(id,session_id,plan_id,idempotency_key,trace_id,status,current_step,created_at) values('verify-run','session-1','verify-plan','verify-key','verify-run','RUNNING',0,current_timestamp)").update();
        jdbc.sql("insert into assistant_plan_step(id,plan_id,step_order,tool_name,tool_mode,title,description,arguments_json,risk_level,requires_confirmation,status) values('step-1','source-plan',1,'browser.delegate','WRITE','task','',:args,'READ_ONLY',false,'SUCCEEDED')")
                .param("args",mapper.writeValueAsString(Map.of("url","https://example.org/mail","goal","交付示例报告","attachment_refs",List.of(Map.of("alias","private"))))).update();
        for(var step:List.of("verify-step","verify-repeat")) {
            jdbc.sql("insert into assistant_plan_step(id,plan_id,step_order,tool_name,tool_mode,title,description,arguments_json,risk_level,requires_confirmation,status) values(:id,'verify-plan',1,'browser.verify_source','WRITE','verify','',:args,'READ_ONLY',false,'RUNNING')")
                    .param("id",step).param("args",mapper.writeValueAsString(Map.of("task_id","task-1"))).update();
        }
        jdbc.sql("update browser_agent_task set last_result=:result where task_id='task-1'")
                .param("result",mapper.writeValueAsString(Map.of("id","task-1","status",Map.of("state","failed"),"metadata",Map.of("sourceSubmissionState","UNKNOWN")))).update();
        var payload=new java.util.concurrent.atomic.AtomicReference<Map<?,?>>();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/health",exchange -> {
            var bytes=mapper.writeValueAsBytes(Map.of("capabilities",List.of("read-only-verification-v1")));
            exchange.getResponseHeaders().add("Content-Type","application/json");
            exchange.sendResponseHeaders(200,bytes.length);
            try(var out=exchange.getResponseBody()){out.write(bytes);}
        });
        server.createContext("/",exchange -> {
            calls.incrementAndGet();
            var request=mapper.readValue(exchange.getRequestBody().readAllBytes(),Map.class);
            payload.set(request);
            var bytes=mapper.writeValueAsBytes(Map.of("jsonrpc","2.0","id","test","result",Map.of("id","verification-task","status",Map.of("state","completed"),"metadata",Map.of("verificationOnly",true))));
            exchange.getResponseHeaders().add("Content-Type","application/json");
            exchange.sendResponseHeaders(200,bytes.length);
            try(var out=exchange.getResponseBody()){out.write(bytes);}
        });
        server.start();
        try(var actor=ActorContext.bind("alice")) {
            var client=new BrowserAgentService(jdbc,mapper,new AssistantEventService(jdbc,mapper),"http://127.0.0.1:"+server.getAddress().getPort(),"test-token-".repeat(4));
            var auth=org.mockito.Mockito.mock(BrowserAuthorizationService.class);
            org.springframework.test.util.ReflectionTestUtils.setField(client,"authorizations",auth);
            assertThat(client.startVerification("verify-step","task-1")).containsEntry("id","verification-task").containsEntry("procedureState","VERIFICATION_ONLY");
            assertThat(client.startVerification("verify-repeat","task-1")).containsEntry("id","verification-task");
            assertThat(calls.get()).isEqualTo(1);
            assertThat(payload.get().toString()).contains("verification_only=true","read_only_recovery=true").doesNotContain("attachmentPayloads","attachment_refs","private");
            assertThat(((Map<?,?>)client.status("task-1").get("status")).get("state")).isEqualTo("failed");
        } finally {server.stop(0);}
    }

    @Test void repairedReportReplacesOnlyObsoletePlatformNoticeAndPreservesBusinessEvidence() {
        String body = "已发送，收件人与发送时间见原记录。";
        String corrected = BrowserAgentService.retainedSummary("【平台核验】本次网页操作已完成，但可重放工序尚未固化：旧错误\n\n" + body);
        assertThat(corrected).contains("固定工序已保存", "尚未验证重跑", body).doesNotContain("旧错误", "尚未固化");
        assertThat(BrowserAgentService.retainedSummary(body)).isEqualTo(body);
        assertThat(BrowserAgentService.retainedSummary(corrected)).isEqualTo(corrected);
    }
    @Test void archivedFinalizationIsNonblockingAnd422IsPersistedWithoutEndlessRequests() throws Exception {
        jdbc.sql("insert into assistant_plan(id,session_id,context_snapshot_id,goal,summary,version,plan_hash,risk_level,status,affected_resources_json,expires_at,created_at) values('plan','session-1','ctx','goal','',1,'hash','READ_ONLY','SUCCEEDED','[]',current_timestamp,current_timestamp)").update();
        jdbc.sql("insert into assistant_plan_step(id,plan_id,step_order,tool_name,tool_mode,title,description,arguments_json,risk_level,requires_confirmation,status) values('step-1','plan',1,'browser.delegate','WRITE','task','','{}','READ_ONLY',false,'SUCCEEDED')").update();
        jdbc.sql("update browser_agent_task set last_result=:result where task_id='task-1'")
                .param("result", new ObjectMapper().writeValueAsString(Map.of("id","task-1","status",Map.of("state","completed"),"metadata",Map.of("procedureError","old failure", "procedureCompilerRevision", "final-flow-v3", "procedureState", "NEEDS_REVIEW")))).update();
        var code = new java.util.concurrent.atomic.AtomicInteger(202);
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/procedures/export", exchange -> {
            requests.incrementAndGet();
            var body = (code.get()==202 ? "{\"status\":\"finalizing\"}" : "{\"error\":\"missing receipt\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(code.get(),body.length);
            try(var out=exchange.getResponseBody()){out.write(body);}
        });
        server.start();
        try(var actor=ActorContext.bind("alice")) {
            var client=new BrowserAgentService(jdbc,new ObjectMapper(),new AssistantEventService(jdbc,new ObjectMapper()),"http://127.0.0.1:"+server.getAddress().getPort(),"test-token-".repeat(4));
            org.springframework.test.util.ReflectionTestUtils.setField(client,"knowledge",org.mockito.Mockito.mock(com.finflow.studio.knowledge.KnowledgeService.class));
            assertThat(client.status("task-1")).containsEntry("procedureState","FINALIZING").doesNotContainKey("procedureIssue");
            code.set(422);
            assertThat(client.status("task-1")).containsEntry("procedureState","NEEDS_REVIEW").containsEntry("procedureIssue","missing receipt");
            var previous=requests.get();client.status("task-1");assertThat(requests.get()).isEqualTo(previous);
            code.set(202);
            assertThat(client.control("task-1","finalize",0)).containsEntry("procedureState","FINALIZING").doesNotContainKey("procedureIssue");
        } finally {server.stop(0);}
    }
    @Test void reconciliationRejectsOtherOwnersAndUnsuccessfulTasks() {
        jdbc.sql("update browser_agent_task set last_result=:result where task_id='task-1'")
                .param("result", new ObjectMapper().writeValueAsString(Map.of("status",Map.of("state","failed")))).update();
        try (var actor = ActorContext.bind("bob")) {
            assertThatThrownBy(() -> service.reconcile("task-1", List.of("a","b"))).isInstanceOf(RuntimeException.class);
        }
        try (var actor = ActorContext.bind("alice")) {
            assertThatThrownBy(() -> service.reconcile("task-1", List.of("a","b"))).hasMessageContaining("尚未成功完成");
        }
    }

    @Test void finalizationRejectsOtherOwnersAndUnsuccessfulTasksBeforeAnyExport() {
        try (var actor = ActorContext.bind("bob")) {
            assertThatThrownBy(() -> service.control("task-1", "finalize", 0)).hasMessageContaining("不存在");
        }
        jdbc.sql("update browser_agent_task set last_result=:result where task_id='task-1'")
                .param("result", new ObjectMapper().writeValueAsString(Map.of("status", Map.of("state", "failed")))).update();
        try (var actor = ActorContext.bind("alice")) {
            var blocked = service.control("task-1", "finalize", 0);
            assertThat(blocked).containsEntry("procedureState", "NEEDS_REVIEW");
            assertThat(((Map<?, ?>) blocked.get("repairAssessment")).get("code")).isEqualTo("SOURCE_UNSUCCESSFUL");
        }
    }

    @Test void partialSourceReturnsActionableDiagnosisWithoutExportAndSurvivesStatusProjection() {
        var receipt = Map.of("parts", List.of(Map.of("text", "已读取5条，第4至8条缺少原文")));
        var task = new LinkedHashMap<String, Object>();
        task.put("status", Map.of("state", "failed", "message", receipt));
        task.put("metadata", Map.of("partialResults", true));
        jdbc.sql("update browser_agent_task set last_result=:result where task_id='task-1'")
                .param("result", new ObjectMapper().writeValueAsString(task)).update();
        try (var actor = ActorContext.bind("alice")) {
            for (int i=0; i<2; i++) {
                var result = service.control("task-1", "finalize", 0);
                assertThat(result).containsEntry("procedureState", "NEEDS_REVIEW").containsEntry("procedureRetryable", false);
                var assessment = (Map<String, Object>) result.get("repairAssessment");
                assertThat(assessment).containsEntry("code", "SOURCE_PARTIAL")
                        .containsEntry("canFinalize", false).containsEntry("sourceResult", receipt);
                assertThat(result).doesNotContainKey("savedProcedure");
            }
        }
        BrowserAgentService.projectProcedureStatus(task);
        assertThat((Map<String, Object>) task.get("repairAssessment")).containsEntry("businessState", "PARTIAL");
    }

    @Test void finalizationAndPublicationHaveSeparateStatesFromBrowserSuccess() {
        var task = new LinkedHashMap<String, Object>();
        task.put("status", Map.of("state", "completed"));
        task.put("metadata", Map.of("procedureState", "FINALIZING"));
        BrowserAgentService.projectProcedureStatus(task);
        assertThat(task).containsEntry("procedureState", "FINALIZING");
        task.put("metadata", Map.of("procedure", Map.of("validation", Map.of("replay", "not_tested"))));
        task.put("savedProcedure", Map.of("definitionId", "new-final-flow"));
        BrowserAgentService.projectProcedureStatus(task);
        assertThat(task).containsEntry("procedureState", "PUBLISHED");
        task.put("metadata", Map.of("procedureError", "缺少实际发送凭据"));
        BrowserAgentService.projectProcedureStatus(task);
        assertThat(task).containsEntry("procedureState", "NEEDS_REVIEW").containsEntry("procedureIssue", "缺少实际发送凭据");
    }
    @Test void replayRejectsOldServiceBeforeSubmittingTask() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var body = new java.util.concurrent.atomic.AtomicReference<>("{\"status\":\"ok\"}");
        server.createContext("/health", exchange -> {
            var bytes = body.get().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try {
            var client = new BrowserAgentService(jdbc, new ObjectMapper(), null,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "test-token-".repeat(4));
            assertThatThrownBy(client::requireArchivedReplay).hasMessageContaining("版本过旧");
            body.set("{\"status\":\"ok\",\"capabilities\":[\"archived-replay-v1\"]}");
            assertThatCode(client::requireArchivedReplay).doesNotThrowAnyException();
        } finally { server.stop(0); }
    }
    @Test void pageValidationFailureCannotBePublishedAsSuccess() throws Exception {
        var code=new java.util.concurrent.atomic.AtomicInteger(422);
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/procedures/validate",exchange->{
            var response=(code.get()==422?"{\"error\":\"第5步页面依赖不成立\"}":"{\"status\":\"passed\",\"revision\":\"page-sequence-v1\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(code.get(),response.length);
            try(var out=exchange.getResponseBody()){out.write(response);}
        });server.start();
        try(var actor=ActorContext.bind("alice")) {
            var client=new BrowserAgentService(jdbc,new ObjectMapper(),null,"http://127.0.0.1:"+server.getAddress().getPort(),"test-token-".repeat(4));
            assertThatThrownBy(()->client.validateBundle(Map.of())).hasMessageContaining("第5步页面依赖");
            code.set(200);assertThatCode(()->client.validateBundle(Map.of())).doesNotThrowAnyException();
            code.set(404);assertThatThrownBy(()->client.validateBundle(Map.of())).hasMessageContaining("阻止发布和执行");
        } finally {server.stop(0);}
    }
    @BeforeEach void setup() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        jdbc = JdbcClient.create(ds);
        var json = new ObjectMapper();
        var result = Map.of("id", "task-1", "status", Map.of("state", "completed"),
                "artifacts", List.of(Map.of("parts", List.of(Map.of("file", Map.of("name", "report.csv", "bytes", "YSxiCg=="))))));
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values('task-1','step-1','alice','session-1',:result)")
                .param("result", json.writeValueAsString(result)).update();
        service = new BrowserAgentService(jdbc, json, new AssistantEventService(jdbc, json), "http://127.0.0.1:1", "test-token-".repeat(4));
    }
    @Test void cachedResultSurvivesAgentRestartAndDoesNotSendFileBytesToModel() {
        try (var ignored = ActorContext.bind("alice")) {
            var status = service.status("task-1");
            assertThat(status).containsEntry("stepId", "step-1");
            assertThat(service.list("session-1").getFirst()).containsEntry("stepId", "step-1");
            assertThat(status).containsKey("files").doesNotContainKey("artifacts");
            assertThat(status.toString()).doesNotContain("YSxiCg==");
            assertThat(new String(service.download("task-1", 0, 0).bytes(), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("a,b\n");
        }
    }
    @Test void otherUserCannotReadControlOrDownloadTask() {
        try (var ignored = ActorContext.bind("bob")) {
            assertThat(service.conversationTasks("session-1")).isEmpty();
            assertThat(service.list("session-1")).isEmpty();
            assertThatThrownBy(() -> service.status("task-1")).hasMessage("浏览器任务不存在");
            assertThatThrownBy(() -> service.download("task-1", 0, 0)).hasMessage("浏览器任务不存在");
            assertThatThrownBy(() -> service.control("task-1", "resume", 1)).hasMessage("浏览器任务不存在");
        }
    }
    @Test void nextTurnReceivesPersistedTaskReferenceWithoutRestartingTask() {
        try (var ignored = ActorContext.bind("alice")) {
            var tasks = service.conversationTasks("session-1");
            assertThat(tasks).hasSize(1);
            assertThat(tasks.getFirst()).containsEntry("task_id", "task-1").containsEntry("cached", true);
            assertThat(tasks.getFirst()).doesNotContainKey("artifacts");
            assertThat(service.conversationTasks("another-session")).isEmpty();
        }
    }
    @Test void historyIncludesOlderTasksAndTheirConversationTraces() {
        jdbc.sql("""
                insert into assistant_plan(id,session_id,context_snapshot_id,goal,summary,version,
                plan_hash,risk_level,status,affected_resources_json,expires_at,created_at)
                values('plan-1','session-1','context','goal','summary',1,'hash','READ_ONLY',
                'SUCCEEDED','[]',current_timestamp,current_timestamp)
                """).update();
        jdbc.sql("""
                insert into assistant_plan_step(id,plan_id,step_order,tool_name,tool_mode,title,
                description,arguments_json,risk_level,requires_confirmation,status)
                values('step-1','plan-1',1,'browser.delegate','WRITE','title','','{}','READ_ONLY',false,'SUCCEEDED')
                """).update();
        jdbc.sql("""
                insert into assistant_run(id,session_id,plan_id,idempotency_key,trace_id,status,created_at)
                values('run-1','session-1','plan-1','key','trace','SUCCEEDED',current_timestamp)
                """).update();
        for (int i = 0; i < 11; i++) jdbc.sql("""
                insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result)
                values(:id,:step,'alice','session-1',:result)
                """).param("id", "older-" + i).param("step", "older-step-" + i)
                .param("result", "{\"status\":{\"state\":\"completed\"}}").update();
        try (var ignored = ActorContext.bind("alice")) {
            assertThat(service.status("task-1").get("conversationTraceIds"))
                    .isEqualTo(List.of("plan-1", "run-1"));
            assertThat(service.list("session-1")).hasSize(12);
        }
    }
    @Test void approvalShowsFullScopeButRejectsOversizedDescription() {
        var approval = BrowserAgentService.approvalDescription(Map.of("url", "https://example.com/?sid=private", "goal", "查询报表", "allowed_domains", List.of("login.example.com")));
        assertThat(approval).contains("查询报表", "login.example.com").doesNotContain("private");
        assertThatThrownBy(() -> BrowserAgentService.approvalDescription(Map.of("url", "https://example.com", "goal", "x".repeat(600), "allowed_domains", List.of("a".repeat(500) + ".com"))))
                .hasMessageContaining("不会截断");
    }
    @Test void dispatchesOnlyMixedBrowserStageAndNeverIncludesCompletedReport() throws Exception {
        var mapper=new ObjectMapper();
        jdbc.sql("insert into assistant_plan(id,session_id,context_snapshot_id,goal,summary,version,plan_hash,risk_level,status,affected_resources_json,expires_at,created_at,execution_mode) values('mixed-plan','session-1','ctx','交付业务成果','',1,'hash','READ_ONLY','RUNNING','[]',current_timestamp,current_timestamp,'AUTO')").update();
        jdbc.sql("insert into assistant_plan_step(id,plan_id,step_order,tool_name,tool_mode,title,description,arguments_json,risk_level,requires_confirmation,status) values('mixed-step','mixed-plan',1,'browser.delegate','WRITE','交付','','{}','READ_ONLY',false,'RUNNING')").update();
        jdbc.sql("insert into assistant_run(id,session_id,plan_id,idempotency_key,trace_id,status,created_at) values('mixed-run','session-1','mixed-plan','mixed-key','trace','RUNNING',current_timestamp)").update();
        var stages=List.of(new AgentWorkService.Stage("report","报告","SUCCEEDED","","",List.of(),List.of(new AgentWorkService.ResourceRef("report-file",1))),
                new AgentWorkService.Stage("delivery","网页交付","RUNNING","","",List.of(),List.of()));
        jdbc.sql("insert into agent_work(run_id,stages_json) values('mixed-run',:stages)").param("stages",mapper.writeValueAsString(stages)).update();
        var received=new java.util.concurrent.atomic.AtomicReference<Map<String,Object>>();
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            received.set(mapper.readValue(exchange.getRequestBody(),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){}));
            var body=mapper.writeValueAsBytes(Map.of("jsonrpc","2.0","id","response","result",Map.of("id","mixed-task","status",Map.of("state","completed"))));
            exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);
            exchange.getResponseBody().write(body);exchange.close();
        });
        server.start();
        try(var ignored=ActorContext.bind("alice")){
            var instance=new BrowserAgentService(jdbc,mapper,new AssistantEventService(jdbc,mapper),"http://127.0.0.1:"+server.getAddress().getPort(),"test-token-".repeat(4));
            org.springframework.test.util.ReflectionTestUtils.setField(instance,"authorizations",org.mockito.Mockito.mock(BrowserAuthorizationService.class));
            var result=instance.start("mixed-step",Map.of("url","https://example.org","goal","读取示例网页","stage_ids",List.of("delivery"),"allowed_domains",List.of("example.org")));
            assertThat(result.get("id")).isEqualTo("mixed-task");
            assertThat(BrowserAgentService.browserStageIds(result)).containsExactly("delivery");
            var sent=mapper.valueToTree(received.get()).at("/params/message/metadata/browserGoal");
            assertThat(sent.path("business_stages").size()).isEqualTo(1);
            assertThat(sent.at("/business_stages/0/id").asString()).isEqualTo("delivery");
            assertThat(sent.has("stage_ids")).isFalse();
            assertThat(jdbc.sql("select bound_stage_ids from browser_agent_task where task_id='mixed-task'").query(String.class).single()).isEqualTo("[\"delivery\"]");
        }finally{server.stop(0);}
    }
}
