package com.finflow.studio.assistant;
import com.finflow.studio.business.BusinessCatalog;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.worker.WorkerClient;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.mock.web.MockMultipartFile;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:meeting-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1","finflow.auth.enabled=false","finflow.ai.enabled=false","finflow.storage.root=./target/meeting-test-storage"})
class MeetingWorkflowTest {
 @Autowired MeetingWorkflow flow;
 @Autowired BusinessCatalog catalog;
 @Autowired ProjectService projects;
 @Autowired JdbcClient db;
 @Autowired ObjectMapper json;
 @MockitoBean WorkerClient worker;
 String p;
 String answer;
 @BeforeEach void setup(){
    when(worker.fixedWorkModel(eq("execute"),any(),any(Duration.class))).thenAnswer(call->Map.of("content",answer));
    p=projects.create("采购平台","").id();
    when(worker.parse(any(),anyString())).thenReturn(new WorkerClient.ParsedDocument("test","text/plain","test",0,List.of(),List.of()));
    when(worker.fixedWorkModel(eq("snapshot"),any(),any(Duration.class))).thenReturn(Map.of("provider","test","model","fixed"));
 }
 String ingest(String id,int version,String day,String quote,Double hours,String status)throws Exception{
    var file=new MockMultipartFile("file","例会.md","text/markdown",(day+"\n"+quote).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var result=flow.attach(p,"UNFILED",id,version-1,file);
    var blocked="阻塞".equals(status);
    var task=new MeetingAnalysis.Task("采购接口","采购接口开发",quote.contains("张三")?"张三":null,status,hours,blocked?"财务未提供接口":null,quote);
    var note=new MeetingAnalysis.Note(day,quote,List.of(),blocked?List.of(quote):List.of(),List.of(task));
    answer=json.writeValueAsString(note);
    flow.analyze(p,result,new MeetingWorkflow.Analyze(version,null));
    return result;
 }
 @Test void recurring()throws Exception{
    var a="https://internal.test/meeting?id=1";
    var b="https://internal.test/meeting?id=2";
    var ids=flow.queue(p,new MeetingWorkflow.Batch("UNFILED",List.of(a,b,a)));
    assertThat(ids).hasSize(2);
    ingest(ids.getFirst(),1,"2026-12-01","张三负责采购接口开发，还剩40小时",40d,"进行中");
    assertThat(flow.board(p).tasks().getFirst()).containsEntry("hours",40d);
    assertThat(flow.queue(p,new MeetingWorkflow.Batch("UNFILED",List.of(b)))).containsExactly(ids.getLast());
    String third=ingest("",1,"2026-12-15","采购接口阻塞，财务未提供接口",null,"阻塞");
    ingest(ids.getLast(),1,"2026-12-08","采购接口还剩20小时",20d,null);
    flow.analyze(p,third,new MeetingWorkflow.Analyze(1,null));
    verify(worker,times(3)).fixedWorkModel(eq("execute"),any(),any(Duration.class));
    assertThat(flow.board(p).tasks()).hasSize(1);
    assertThat(flow.board(p).tasks().getFirst()).containsEntry("hours",20d).containsEntry("owner","张三").containsEntry("status","阻塞");
    assertThat(flow.board(p).report().get("content").toString()).contains("20","财务未提供接口");
    assertThat(MeetingHistory.context(db,json,p,"张三")).contains("40小时","20小时","财务未提供接口");
    assertThat(MeetingHistory.context(db,json,projects.create("其他","").id(),"张三")).isEmpty();
    ingest(third,2,"2026-12-15","采购接口已完成",0d,"已完成");
    assertThat(flow.board(p).tasks().getFirst()).containsEntry("status","已完成").doesNotContainKey("blocker");
    assertThat(flow.board(p).meetings()).hasSize(3);
 }
 @Test void existingFilesAndCategories() throws Exception {
    var id=ingest("",1,"2026-12-01","张三负责采购接口开发，还剩40小时",40d,"进行中");
    var e=flow.board(p).meetings().getFirst();
    var input=new MeetingWorkflow.Existing(e.resourceId(),1,"UNFILED");
    assertThat(flow.existing(p,List.of(input))).containsExactly(id);
    var cat=catalog.read(p);
    var rule=cat.rules().getFirst();
    var changed=new BusinessCatalog.Rule(e.resourceId(),null,null,rule.groupKey(),rule.title(),"week",rule.title(),false);
    catalog.save(p,new BusinessCatalog.Save(cat.version(),List.of(changed),List.of(new BusinessCatalog.Category("week","例会"))));
    assertThat(flow.board(p).meetings().getFirst().category()).isEqualTo("week");
    var other=projects.create("隔离","").id();
    assertThatThrownBy(()->flow.existing(other,List.of(input))).isInstanceOf(RuntimeException.class);
    assertThat(flow.board(other).meetings()).isEmpty();
 }
 @Test void invalidBatch(){
    assertThatThrownBy(()->flow.queue(p,new MeetingWorkflow.Batch("UNFILED",List.of("https://test.com/1","https://test.com/?sid=secret")))).isInstanceOf(IllegalArgumentException.class);
    assertThat(flow.board(p).meetings()).isEmpty();
 }
}
