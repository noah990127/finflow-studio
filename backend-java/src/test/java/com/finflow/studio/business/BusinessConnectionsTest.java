package com.finflow.studio.business;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.auth.ActorContext;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:connections-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1","finflow.auth.enabled=false","finflow.ai.enabled=false","finflow.storage.root=./target/connection-test-storage","finflow.agent.key-file=./target/connection-test.key","finflow.business.scheduler-poll-ms=3600000"})
class BusinessConnectionsTest {
 static final ObjectMapper JSON=new ObjectMapper();static final HttpServer SERVER;
 static final AtomicInteger writes=new AtomicInteger();static final AtomicReference<String> revision=new AtomicReference<>("1");static final AtomicReference<Map<String,Object>> values=new AtomicReference<>(Map.of("status","open"));static final AtomicBoolean loseResponse=new AtomicBoolean(),ready=new AtomicBoolean(),badSecond=new AtomicBoolean();
 static {try{SERVER=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);SERVER.createContext("/records/A",exchange->{int code=200;String body="";
  try{if(exchange.getRequestMethod().equals("PATCH")){writes.incrementAndGet();if(!revision.get().equals(exchange.getRequestHeaders().getFirst("If-Match"))){code=412;}else{Map<?,?> request=JSON.readValue(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8),Map.class);var next=new LinkedHashMap<>(values.get());((Map<?,?>)request.get("changes")).forEach((k,v)->next.put(k.toString(),v));values.set(next);revision.set("2");if(loseResponse.get()){exchange.close();return;}}}body=JSON.writeValueAsString(Map.of("id","A","revision",revision.get(),"values",values.get()));var bytes=body.getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(code,bytes.length);exchange.getResponseBody().write(bytes);}finally{exchange.close();}});
  SERVER.createContext("/sources",exchange->{try{var item=new LinkedHashMap<String,Object>(Map.of("ready",ready.get(),"itemKey","meeting-1","revision","v1","title","周会","content","接口完成","sourceUrl","https://example.test/meeting/1","happenedAt","2026-11-26T09:00:00Z"));var items=new ArrayList<Object>();items.add(item);if(badSecond.get())items.add(Map.of("ready",true,"itemKey","missing-fields"));var bytes=JSON.writeValueAsString(Map.of("items",items,"nextCursor","page-2")).getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);}finally{exchange.close();}});SERVER.start();}catch(Exception e){throw new ExceptionInInitializerError(e);}}
 static String base(){return "http://127.0.0.1:"+SERVER.getAddress().getPort();}
 @DynamicPropertySource static void settings(DynamicPropertyRegistry r){r.add("finflow.connectors.allowed-origins",BusinessConnectionsTest::base);}
 @AfterAll static void stop(){SERVER.stop(0);}
 @Autowired BusinessConnections connections;@Autowired BusinessService business;@Autowired BusinessSourcePull pull;@Autowired ProjectService projects;@Autowired org.springframework.jdbc.core.simple.JdbcClient jdbc;
 String project;
 @BeforeEach void seed(){writes.set(0);revision.set("1");values.set(Map.of("status","open"));loseResponse.set(false);ready.set(false);badSecond.set(false);project=projects.create("External records","").id();connections.configure(project,new BusinessConnections.Configure("board","任务接口",base(),"",List.of("status")));}
 BusinessConnections.Update request(String key){return new BusinessConnections.Update("A","1",key,Map.of("status","done"));}
 @Test void updateChecksRevisionAndReadsBackWithoutRepeatingWrites(){var result=connections.update(project,"board",request("op-1"));assertThat(result.status()).isEqualTo("VERIFIED");assertThat(writes).hasValue(1);assertThat(connections.update(project,"board",request("op-1")).id()).isEqualTo(result.id());assertThat(writes).hasValue(1);assertThatThrownBy(()->connections.update(project,"board",new BusinessConnections.Update("A","2","op-1",Map.of("status","other")))).hasMessageContaining("不同变更");assertThat(writes).hasValue(1);}
 @Test void changedTargetAndOutOfScopeFieldsNeverSubmit(){revision.set("newer");assertThat(connections.update(project,"board",request("conflict")).status()).isEqualTo("CONFLICT");assertThat(writes).hasValue(0);assertThatThrownBy(()->connections.update(project,"board",new BusinessConnections.Update("A","newer","bad",Map.of("owner","user")))).hasMessageContaining("超出连接授权");assertThat(writes).hasValue(0);}
 @Test void lostResponseIsUnknownAndOnlyVerificationCanResolveIt(){loseResponse.set(true);var result=connections.update(project,"board",request("lost"));assertThat(result.status()).isEqualTo("UNKNOWN");assertThat(writes).hasValue(1);assertThat(connections.update(project,"board",request("lost")).status()).isEqualTo("UNKNOWN");assertThat(connections.verify(project,"board",result.id()).status()).isEqualTo("VERIFIED");assertThat(writes).hasValue(1);}
 @Test void disabledCrossProjectAndUnapprovedOriginsAreBlocked(){connections.enabled(project,"board",false);assertThatThrownBy(()->connections.update(project,"board",request("disabled"))).hasMessageContaining("已停用");assertThatThrownBy(()->connections.configure(project,new BusinessConnections.Configure("bad","bad","https://unapproved.example","",List.of()))).hasMessageContaining("不在服务器允许");try(var ignored=ActorContext.bind("other-user")){assertThatThrownBy(()->connections.read(project,"board","A")).hasMessageContaining("项目不存在");}assertThat(writes).hasValue(0);}
 @Test void unfinishedSourcesDoNotAdvanceAndRepeatedPollsDeduplicate(){business.createCollection(project,"meetings","会议空间");assertThat(pull.pull(project,"meetings","board").get("waitingForReady")).isEqualTo(true);assertThat(business.revisions(project,"meetings",null,null)).isEmpty();assertThat(jdbc.sql("select count(*) from business_source_cursor where project_id=:p").param("p",project).query(Integer.class).single()).isZero();ready.set(true);pull.pull(project,"meetings","board");pull.pull(project,"meetings","board");assertThat(business.revisions(project,"meetings",null,null)).hasSize(1);assertThat(jdbc.sql("select cursor_value from business_source_cursor where project_id=:p").param("p",project).query(String.class).single()).isEqualTo("page-2");}
 @Test void malformedPageRollsBackBothDocumentsAndCursor(){business.createCollection(project,"meetings","会议空间");ready.set(true);badSecond.set(true);assertThatThrownBy(()->pull.pull(project,"meetings","board")).isInstanceOf(RuntimeException.class);assertThat(business.revisions(project,"meetings",null,null)).isEmpty();assertThat(jdbc.sql("select count(*) from business_source_cursor where project_id=:p").param("p",project).query(Integer.class).single()).isZero();}
}
