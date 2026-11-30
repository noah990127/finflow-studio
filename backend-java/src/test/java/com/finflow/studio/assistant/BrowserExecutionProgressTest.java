package com.finflow.studio.assistant;

import com.finflow.studio.auth.ActorContext;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class BrowserExecutionProgressTest {
    final ObjectMapper json = new ObjectMapper();
    final JdbcClient jdbc = JdbcClient.create(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));
    BrowserExecutionProgressTest() {
        jdbc.sql("create table browser_agent_task(task_id varchar primary key,step_id varchar,owner_id varchar,session_id varchar,last_result clob,created_at timestamp default current_timestamp)").update();
    }
    void insert(String id, String step, Map<String,Object> task) {
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values(:id,:step,'alice','session',:task)")
                .param("id",id).param("step",step).param("task",json.writeValueAsString(task)).update();
    }
    BrowserAgentService service(String url) {
        return new BrowserAgentService(jdbc,json,new AssistantEventService(jdbc,json),url,"test-token-".repeat(4));
    }
    @Test void progressIsScopedToOwnerSessionAndExactRunAndExcludesTaskSecrets() {
        var snapshot = Map.of("summary","提交操作已执行，结果待核验", "phases",List.of(Map.of("id","verify","status","CANCELED")));
        var task = Map.<String,Object>of("metadata",Map.of("executionProgress",snapshot),"history",List.of("private-body"),"artifacts",List.of("private-file"));
        insert("one","run:browser",task); insert("two","run-other:browser",task);
        try (var actor=ActorContext.bind("alice")) {
            var result=service("http://127.0.0.1:1").executionProgress("session","run");
            assertThat(result).hasSize(1);
            assertThat(result.getFirst()).containsEntry("stepId","browser").containsEntry("summary",snapshot.get("summary"));
            assertThat(result.toString()).doesNotContain("private-body","private-file");
            assertThat(service("http://127.0.0.1:1").executionProgress("other","run")).isEmpty();
        }
        try (var actor=ActorContext.bind("bob")) {
            assertThat(service("http://127.0.0.1:1").executionProgress("session","run")).isEmpty();
        }
    }
    @Test void historicalProgressUsesOnlyReadEndpointAndPersistsTerminalEvidence() throws Exception {
        insert("one","run:browser",Map.of("status",Map.of("state","canceled"),"history",List.of(Map.of("metadata",Map.of("browserGoal",Map.of("replay_bundle",Map.of("hash","exact-bundle")))))));
        var requests=new java.util.concurrent.atomic.AtomicInteger();
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/procedures/progress", exchange -> {
            requests.incrementAndGet();
            assertThat(new String(exchange.getRequestBody().readAllBytes())).contains("exact-bundle");
            var bytes="{\"summary\":\"结果待核验\",\"phases\":[{\"id\":\"verify\",\"status\":\"CANCELED\"}]}".getBytes();
            exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);
            try(var out=exchange.getResponseBody()){out.write(bytes);}
        });server.start();
        try (var actor=ActorContext.bind("alice")) {
            var service=service("http://127.0.0.1:"+server.getAddress().getPort());
            assertThat(service.executionProgress("session","run").getFirst()).containsEntry("summary","结果待核验");
            service.executionProgress("session","run");
            assertThat(requests.get()).isEqualTo(1);
        } finally {server.stop(0);}
    }
    @Test void missingReceiptDoesNotClaimSuccess() {
        insert("one","run:browser",Map.of("status",Map.of("state","failed")));
        try (var actor=ActorContext.bind("alice")) {
            var result=service("http://127.0.0.1:1").executionProgress("session","run").getFirst();
            assertThat(result).containsEntry("phases",List.of());
            assertThat(result.get("summary").toString()).contains("暂无");
        }
    }
}
