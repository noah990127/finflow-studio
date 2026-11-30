package com.finflow.studio.business;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.assistant.*;
import com.finflow.studio.worker.WorkerClient;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:business-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1","finflow.auth.enabled=false","finflow.ai.enabled=false","finflow.storage.root=./target/business-test-storage","finflow.business.scheduler-poll-ms=3600000"})
class BusinessServiceTest {
 @Autowired BusinessCatalog catalog;@Autowired BusinessService business;@Autowired ProjectService projects;@Autowired FixedWorkService fixed;@Autowired AssistantService assistant;@Autowired BusinessAutomation automation;@Autowired JdbcClient jdbc;@Autowired ObjectMapper json;
 @MockitoBean WorkerClient worker;
 String project;
 @BeforeEach void setup(){project=projects.create("Business tests","").id();when(worker.fixedWorkModel(eq("snapshot"),any())).thenReturn(Map.of("provider","test","model","fixed"));when(worker.parse(any(),anyString())).thenReturn(new WorkerClient.ParsedDocument("test","text/plain","test",0,List.of(),List.of()));}
 BusinessService.Schema schema(){return new BusinessService.Schema(List.of(new BusinessService.Field("name","名称","text",true),new BusinessService.Field("group","分组","text",true),new BusinessService.Field("hours","工时","number",false)),List.of(new BusinessService.View("list","记录","table",null,null,null,null),new BusinessService.View("heat","分组热力图","heatmap","name",null,"group","hours")));}
 void object(){business.create(project,new BusinessService.Create("ledger","业务台账",schema()));}
 BusinessService.Revision source(String revision,String content){business.createCollection(project,"meetings","周会");return business.append(project,"meetings",new BusinessService.Append("meeting-1",revision,"第一次周会",content,"https://example.test/meeting/1",Instant.parse("2026-11-26T09:00:00Z")));}
 BusinessService.Commit change(int version,String operation,List<String> evidence){return new BusinessService.Commit(version,operation,"weekly",List.of(new BusinessService.Change("A",Map.of("name","接口开发","group","一组","hours",12))),evidence);}
 @Test void repeatedSourcesAndObjectWritesAreIdempotentAndHistoryIsImmutable(){object();var r=source("v1","完成接口");assertThat(source("v1","完成接口").id()).isEqualTo(r.id());assertThatThrownBy(()->source("v1","不同内容")).isInstanceOf(IllegalStateException.class);var commit=change(0,"operation-1",List.of(r.id()));var first=business.commit(project,"ledger",commit,"run-1");assertThat(first.version()).isEqualTo(1);assertThat(business.commit(project,"ledger",commit,"retry").version()).isEqualTo(1);assertThat(business.revisions(project,"meetings","ledger","weekly")).isEmpty();assertThat(business.revisions(project,"meetings","ledger","another-consumer")).hasSize(1);
  assertThatThrownBy(()->business.commit(project,"ledger",change(1,"different-request",List.of(r.id())),"run")).hasMessageContaining("已被此工序处理");
  var revised=source("v2","已核对新的安排");assertThat(business.revisions(project,"meetings","ledger","weekly")).extracting(BusinessService.Revision::id).containsExactly(revised.id());business.commit(project,"ledger",new BusinessService.Commit(1,"operation-2","weekly",List.of(new BusinessService.Change("A",Map.of("hours",8))),List.of(revised.id())),"run-2");assertThat(((Number)business.read(project,"ledger",1).rows().getFirst().get("hours")).intValue()).isEqualTo(12);assertThat(((Number)business.read(project,"ledger",null).rows().getFirst().get("hours")).intValue()).isEqualTo(8);
 }
 @Test void conflictingVersionAndInvalidFieldsNeverConsumeSources(){object();var r=source("v1","安排");business.commit(project,"ledger",change(0,"first",List.of()),"");assertThatThrownBy(()->business.commit(project,"ledger",change(0,"stale",List.of(r.id())),"")).hasMessageContaining("已被更新");assertThatThrownBy(()->business.commit(project,"ledger",new BusinessService.Commit(1,"bad","weekly",List.of(new BusinessService.Change("A",Map.of("secret",10))),List.of(r.id())),"")).hasMessageContaining("未声明字段");assertThat(business.revisions(project,"meetings","ledger","weekly")).hasSize(1);assertThat(business.read(project,"ledger",null).version()).isEqualTo(1);}
 @Test void noCrossProjectOrActorEvidenceAndKeysCannotChangePayload(){object();var other=projects.create("Other","").id();business.createCollection(other,"meetings","Other");var r=business.append(other,"meetings",new BusinessService.Append("m","1","Other","text","",Instant.now()));assertThatThrownBy(()->business.commit(project,"ledger",change(0,"foreign",List.of(r.id())),"")).hasMessageContaining("不在当前项目");business.commit(project,"ledger",change(0,"same",List.of()),"");assertThatThrownBy(()->business.commit(project,"ledger",change(1,"same",List.of()),"")).hasMessageContaining("不同内容");try(var ignored=ActorContext.bind("other-user")){assertThatThrownBy(()->business.read(project,"ledger",null)).hasMessageContaining("项目不存在");assertThatThrownBy(()->business.revision(other,r.id())).hasMessageContaining("项目不存在");}}
 @Test void matrixKeepsMissingDistinctFromZeroAndRejectsBadSchema(){object();business.commit(project,"ledger",new BusinessService.Commit(0,"matrix","manual",List.of(new BusinessService.Change("a",Map.of("name","甲","group","X","hours",0)),new BusinessService.Change("b",Map.of("name","乙","group","X"))),List.of()),"");var view=business.view(project,"ledger","heat",1);var matrix=(Map<?,?>)view.get("matrix");assertThat((List<?>)matrix.get("values")).hasSize(2);assertThat(((List<?>)((List<?>)matrix.get("values")).get(0)).getFirst()).isEqualTo(0.0);assertThat(((List<?>)((List<?>)matrix.get("values")).get(1)).getFirst()).isNull();var bad=new BusinessService.Schema(schema().fields(),List.of(new BusinessService.View("bad","bad","heatmap","name",null,"group","name")));assertThatThrownBy(()->business.create(project,new BusinessService.Create("bad","bad",bad))).hasMessageContaining("数值字段");}
 @Test void concurrentUpdatesOnlyOneWins() throws Exception {object();try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)){var a=pool.submit(()->{try{business.commit(project,"ledger",change(0,"a",List.of()),"");return true;}catch(IllegalStateException e){return false;}});var b=pool.submit(()->{try{business.commit(project,"ledger",change(0,"b",List.of()),"");return true;}catch(IllegalStateException e){return false;}});assertThat(List.of(a.get(),b.get())).containsExactlyInAnyOrder(true,false);assertThat(business.read(project,"ledger",null).version()).isEqualTo(1);}}
 FixedWorkService.Definition publish(String session,String title){var step=new FixedWorkDefinition.Step("read","读取台账","TOOL",json.writeValueAsString(Map.of("tool","object.read","version",1,"arguments",Map.of("key","ledger"))),"当前台账.json",List.of());return fixed.publishDefinition(project,session,Map.of("implementation",new FixedWorkDefinition(title,List.of(step),Map.of()),"expected_version",0));}
 void awaitRun(String session)throws Exception {for(int i=0;i<200;i++){var runs=fixed.state(project,session).runs();if(!runs.isEmpty()&&Set.of("SUCCEEDED","FAILED").contains(runs.getFirst().status())){assertThat(runs.getFirst().status()).isEqualTo("SUCCEEDED");return;}Thread.sleep(25);}throw new AssertionError("run timeout");}
 @Test void schedulerPersistsRequestAndDoesNotRepeatDeliveredRun()throws Exception {object();var session=assistant.createSession(project,"自动读取").id();var d=publish(session,"自动读取");var binding=automation.save(project,new BusinessAutomation.Save(session,d.id(),"自动读取",60,true));automation.tick();awaitRun(session);automation.tick();assertThat(fixed.state(project,session).runs()).hasSize(1);assertThat(automation.list(project).getFirst().lastRun()).isEqualTo(fixed.state(project,session).runs().getFirst().id());automation.pause(project,binding.id());jdbc.sql("update business_automation set next_at=:now where id=:id").param("now",Instant.now().minusSeconds(100)).param("id",binding.id()).update();automation.tick();assertThat(fixed.state(project,session).runs()).hasSize(1);}
 @Test void recoveredDispatchUsesSameRequestIdentity()throws Exception {object();var session=assistant.createSession(project,"恢复").id();var d=publish(session,"恢复");var b=automation.save(project,new BusinessAutomation.Save(session,d.id(),"恢复",60,true));var request=UUID.randomUUID().toString();jdbc.sql("update business_automation set pending_request=:r where id=:id").param("r",request).param("id",b.id()).update();fixed.startAutomation(project,session,new FixedWorkService.Start(d.id(),request));awaitRun(session);automation.tick();assertThat(fixed.state(project,session).runs()).hasSize(1);assertThat(jdbc.sql("select pending_request from business_automation where id=:id").param("id",b.id()).query(String.class).single()).isEmpty();}
 @Test void scheduledVersionChangePausesInsteadOfSilentlyUpgrading() {object();var session=assistant.createSession(project,"版本绑定").id();var d=publish(session,"版本绑定");automation.save(project,new BusinessAutomation.Save(session,d.id(),"版本绑定",60,true));var steps=List.of(new FixedWorkDefinition.Step("read","读取","TOOL","{\"tool\":\"object.read\",\"version\":1,\"arguments\":{\"key\":\"ledger\"}}","new.json",List.of()));fixed.publishDefinition(project,session,Map.of("implementation",new FixedWorkDefinition("新版本",steps,Map.of()),"expected_version",1));automation.tick();assertThat(automation.list(project).getFirst().enabled()).isFalse();assertThat(automation.list(project).getFirst().error()).contains("新版本");assertThat(fixed.state(project,session).runs()).isEmpty();}
 @Test void failedAutomationNeedsSuccessfulManualValidationBeforeEnabling() throws Exception {
  object();var session=assistant.createSession(project,"人工核对恢复").id();var d=publish(session,"人工核对恢复");var binding=automation.save(project,new BusinessAutomation.Save(session,d.id(),"人工核对恢复",60,true));automation.tick();awaitRun(session);
  var original=fixed.state(project,session).runs().getFirst().id();jdbc.sql("update fixed_work_run set status='FAILED' where id=:id").param("id",original).update();automation.pause(project,binding.id());
  assertThatThrownBy(()->automation.save(project,new BusinessAutomation.Save(session,d.id(),"人工核对恢复",60,true))).hasMessageContaining("手动验证");
  fixed.start(project,session,new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));awaitRun(session);
  var latest=fixed.state(project,session).runs().getFirst().id();var restored=automation.save(project,new BusinessAutomation.Save(session,d.id(),"人工核对恢复",60,true));assertThat(restored.enabled()).isTrue();assertThat(restored.lastRun()).isEqualTo(latest);
 }
 @Test void catalogUsesStableStepsAndRejectsCrossProjectOrLostUpdates() {
  object();var session=assistant.createSession(project,"资料整理").id();publish(session,"资料整理");
  var rule=new BusinessCatalog.Rule(null,session,"read","ledger","业务台账","UNFILED","台账",false);
  var c=catalog.save(project,new BusinessCatalog.Save(0,List.of(rule)));assertThat(c.version()).isEqualTo(1);assertThat(catalog.read(project).rules()).containsExactly(rule);
  assertThatThrownBy(()->catalog.save(project,new BusinessCatalog.Save(0,List.of()))).hasMessageContaining("已更新");
  var other=projects.create("其他","").id();assertThatThrownBy(()->catalog.save(other,new BusinessCatalog.Save(0,List.of(rule)))).hasMessageContaining("不在当前项目");
  assertThatThrownBy(()->catalog.save(project,new BusinessCatalog.Save(1,List.of(rule,rule)))).hasMessageContaining("登记一次");
  assertThat(catalog.read(project).version()).isEqualTo(1);
 }
 @Test void categoriesAreProjectDefinedOrderedAndSafeToRemove() {
  assertThat(catalog.read(project).categories()).containsExactly(BusinessCatalog.UNFILED);
  object();business.createCollection(project,"interviews","客户访谈");
  var categories=List.of(new BusinessCatalog.Category("customers","客户资料"),new BusinessCatalog.Category("contracts","合同"));
  var rule=new BusinessCatalog.Rule(null,null,null,"object:ledger","客户跟进","customers","记录",false);
  var collection=new BusinessCatalog.Rule(null,null,null,"collection:interviews","访谈历史","customers","记录",false);
  var saved=catalog.save(project,new BusinessCatalog.Save(0,List.of(rule,collection),categories));
  assertThat(saved.categories()).extracting(BusinessCatalog.Category::id).containsExactly("customers","contracts","UNFILED");
  assertThat(catalog.read(projects.create("新项目", "").id()).categories()).containsExactly(BusinessCatalog.UNFILED);
  var renamed=List.of(new BusinessCatalog.Category("contracts","签约资料"),new BusinessCatalog.Category("customers","客户与调研"));
  catalog.save(project,new BusinessCatalog.Save(1,saved.rules(),renamed));
  assertThat(catalog.read(project).categories()).extracting(BusinessCatalog.Category::title).containsExactly("签约资料","客户与调研","未分类");
  assertThatThrownBy(()->catalog.save(project,new BusinessCatalog.Save(2,saved.rules(),List.of()))).hasMessageContaining("移除分类前");
  assertThatThrownBy(()->catalog.save(project,new BusinessCatalog.Save(2,List.of(),List.of(new BusinessCatalog.Category("a","重复"),new BusinessCatalog.Category("b","重复"))))).hasMessageContaining("不能重复");
  var reassigned=saved.rules().stream().map(r->new BusinessCatalog.Rule(r.resourceId(),r.sessionId(),r.stepId(),r.groupKey(),r.title(),"UNFILED",r.viewLabel(),r.hidden())).toList();
  catalog.save(project,new BusinessCatalog.Save(2,reassigned,List.of()));
  assertThat(catalog.read(project).categories()).containsExactly(BusinessCatalog.UNFILED);
  assertThat(catalog.read(project).rules()).hasSize(2);
  assertThat(business.read(project,"ledger",null).title()).isEqualTo("业务台账");
  var other=projects.create("隔离项目", "").id();
  assertThatThrownBy(()->catalog.save(other,new BusinessCatalog.Save(0,reassigned,List.of()))).hasMessageContaining("不在当前项目");
 }
 @Test void legacyCatalogLabelsArePreservedWithoutBecomingNewProjectDefaults() {
  jdbc.sql("insert into business_catalog(project_id,version,rules_json,categories_json) values(:p,1,'[]',:c)").param("p",project)
   .param("c","[{\"id\":\"LEDGER\",\"title\":\"业务台账\"}]").update();
  catalog.save(project,new BusinessCatalog.Save(1,List.of()));
  assertThat(catalog.read(project).categories()).extracting(BusinessCatalog.Category::id).containsExactly("LEDGER","UNFILED");
 }
 @Test void libraryProvenanceIncludesRunsBeyondExecutionHistoryWindow() {
  object();var session=assistant.createSession(project,"长期资料").id();var d=publish(session,"长期资料");
  for(int i=0;i<35;i++)jdbc.sql("insert into fixed_work_run(id,definition_id,session_id,request_id,status,snapshot_json,stages_json,created_at) values(:id,:d,:s,:request,'SUCCEEDED','{}',:stages,:now)")
    .param("id",UUID.randomUUID().toString()).param("d",d.id()).param("s",session).param("request","library-"+i)
    .param("stages",json.writeValueAsString(List.of(Map.of("id","read","output",Map.of("resourceId","file-"+i,"name","台账.json")))))
    .param("now",Instant.now().plusSeconds(i)).update();
  assertThat(catalog.outputs(project)).hasSize(35);
  assertThat(catalog.outputs(projects.create("隔离项目","").id())).isEmpty();
 }
 @Test void fixedComponentsBindEvidenceVersionsAndNativeViews() throws Exception {
  object();var source=source("v1","登记接口任务");var session=assistant.createSession(project,"资料更新台账").id();
  var steps=List.of(
    new FixedWorkDefinition.Step("pending","读取新增资料","TOOL",json.writeValueAsString(Map.of("tool","source.pending","version",1,"arguments",Map.of("key","meetings","objectKey","ledger","consumerKey","weekly"))),"待处理资料.json",List.of()),
    new FixedWorkDefinition.Step("current","读取当前台账","TOOL",json.writeValueAsString(Map.of("tool","object.read","version",1,"arguments",Map.of("key","ledger"))),"当前状态.json",List.of()),
    new FixedWorkDefinition.Step("commit","更新台账","TOOL",json.writeValueAsString(Map.of("tool","object.commit","version",1,"arguments",Map.of("key","ledger","expectedVersion",Map.of("$input","current","as","json","path","/version"),"operationKey","meeting-change-1","consumerKey","weekly","changes",List.of(Map.of("id","A","values",Map.of("name","接口开发","group","一组","hours",12))),"sourceRevisions",Map.of("$input","pending","as","json","path","/revisionIds")))),"更新记录.json",List.of(new FixedWorkDefinition.Input("current",null,"current",null),new FixedWorkDefinition.Input("pending",null,"pending",null))),
    new FixedWorkDefinition.Step("view","展示热力图","TOOL",json.writeValueAsString(Map.of("tool","object.view","version",1,"arguments",Map.of("key","ledger","viewId","heat","version",Map.of("$input","committed","as","json","path","/version")))),"热力图.view.json",List.of(new FixedWorkDefinition.Input("committed",null,"commit",null))));
  var d=fixed.publishDefinition(project,session,Map.of("implementation",new FixedWorkDefinition("连续资料更新",steps,Map.of()),"expected_version",0));fixed.start(project,session,new FixedWorkService.Start(d.id(),UUID.randomUUID().toString()));awaitRun(session);
  assertThat(business.read(project,"ledger",null).evidence()).containsExactly(source.id());assertThat(business.revisions(project,"meetings","ledger","weekly")).isEmpty();assertThat(fixed.state(project,session).runs().getFirst().stages()).hasSize(4);assertThat(catalog.outputs(project)).hasSize(4);
 }

}
