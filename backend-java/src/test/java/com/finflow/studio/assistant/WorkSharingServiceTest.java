package com.finflow.studio.assistant;

import com.finflow.studio.auth.*;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.worker.WorkerClient;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:work-share-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "finflow.auth.enabled=false", "finflow.ai.enabled=false", "finflow.storage.root=./target/share-test-storage"})
class WorkSharingServiceTest {
    @Autowired WorkSharingService shares;
    @Autowired FixedWorkService fixed;
    @Autowired ProjectService projects;
    @Autowired AssistantService assistant;
    @Autowired KnowledgeService files;
    @Autowired WorkbookTool tables;
    @Autowired WorkConversationService conversations;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;
    @MockitoBean WorkerClient worker;
    @MockitoBean FixedAccountService accounts;
    @MockitoBean WorkConversationRouter router;

    private volatile org.mockito.stubbing.Answer<Map<String,Object>> generate=call->Map.of("content","# Result\nCompleted");
    @BeforeEach void configure() {
        when(accounts.exists(anyString())).thenAnswer(c->Set.of("member","viewer","other").contains(c.getArgument(0)));
        doReturn(Map.of("provider","test","model","fixed")).when(worker).fixedWorkModel(eq("snapshot"),any());
        doAnswer(call->generate.answer(call)).when(worker).fixedWorkModelStreaming(any(),any());
        when(worker.parse(any(),anyString())).thenReturn(new WorkerClient.ParsedDocument("test","text/plain","test",0,List.of(),List.of()));
    }
    @org.junit.jupiter.api.AfterEach void stopBackgroundExecutionsBeforeMocksReset() throws Exception {
        var pending=jdbc.sql("select r.id,r.session_id,d.project_id from fixed_work_run r join fixed_work_definition d on d.id=r.definition_id where r.status in ('QUEUED','RUNNING','CANCEL_REQUESTED','WAITING_INPUT')")
            .query((rs,i)->List.of(rs.getString(1),rs.getString(2),rs.getString(3))).list();
        for(var run:pending) fixed.cancel(run.get(2),run.get(1),run.get(0));
        for(int i=0;i<150;i++) {
            if(jdbc.sql("select count(*) from fixed_work_run where status in ('QUEUED','RUNNING','CANCEL_REQUESTED')").query(Integer.class).single()==0 && ((java.util.Map<?,?>)org.springframework.test.util.ReflectionTestUtils.getField(fixed,"threads")).isEmpty()) return;
            Thread.sleep(20);
        }
        throw new AssertionError("Background workflow did not stop before test teardown");
    }
    record Fixture(String project,String session,String input,String privateFile,FixedWorkService.Definition definition,WorkSharingService.State share){}
    FixedWorkDefinition definition(String input,String prompt){return new FixedWorkDefinition("Shared native work",List.of(new FixedWorkDefinition.Step("summary","Summary","PROMPT",prompt,"result.md",List.of(new FixedWorkDefinition.Input("request",input,null,null)))),Map.of());}
    Fixture seed(){
        var project=projects.create("Sharing test","").id();var session=assistant.createSession(project,"Shared native work").id();
        var input=files.importBytes(project,"request.md","text/markdown","template".getBytes()).id();
        var secret=files.importBytes(project,"private.md","text/markdown","not shared".getBytes()).id();
        var d=fixed.publishDefinition(project,session,Map.of("implementation",definition(input,"Summarize"),"expected_version",0));
        var share=shares.publish(project,session,new WorkSharingService.Publish(d.id(),input,List.of(new WorkSharingService.Grant("member","RUN"),new WorkSharingService.Grant("viewer","VIEW"))));
        return new Fixture(project,session,input,secret,d,share);
    }
    FixedWorkService.Run waitRun(Fixture f) throws Exception {
        for(int i=0;i<250;i++){var r=fixed.state(f.project,f.session).runs().getFirst();if(Set.of("SUCCEEDED","FAILED","CANCELED").contains(r.status()))return r;Thread.sleep(20);}throw new AssertionError("execution timeout");
    }
    @Test void memberUsesNativeRunAndSnapshotWithNoDefinitionEditingOrPrivateAccess() throws Exception {
        var f=seed();var request=new WorkSharingService.Submission(UUID.randomUUID().toString(),"Please register my topic");
        String id;
        try(var ignored=ActorContext.bind("member")){
            var state=shares.state(f.share.id());assertThat(state.viewer()).isEqualTo("member");
            assertThat(state.work().stages().getFirst().inputs()).hasSize(1);
            assertThat(state.resources()).noneMatch(r->r.id().equals(f.privateFile));
            assertThatThrownBy(()->shares.resource(f.share.id(),f.privateFile,()->"bad")).isInstanceOf(WorkSharingService.Denied.class);
            assertThatThrownBy(()->fixed.publishDefinition(f.project,f.session,Map.of())).isInstanceOf(IllegalArgumentException.class);
            id=shares.submit(f.share.id(),request).id();
            assertThat(shares.submit(f.share.id(),request).id()).isEqualTo(id);
            assertThatThrownBy(()->shares.submit(f.share.id(),new WorkSharingService.Submission(request.requestId(),"changed"))).hasMessageContaining("内容不一致");
        }
        var run=waitRun(f);assertThat(run.status()).isEqualTo("SUCCEEDED");assertThat(run.actor()).isEqualTo("member");
        assertThat(run.definitionId()).isEqualTo(f.definition.id());assertThat(run.snapshot().get("summary/request").resourceId()).isNotEqualTo(f.input);
        assertThat(java.nio.file.Files.readString(files.filePath(f.input,1))).isEqualTo("template");
        assertThat(fixed.state(f.project,f.session).runs()).hasSize(1);
        assertThat(jdbc.sql("select actor_id from work_share_audit where share_id=:id and action='SUBMIT' limit 1").param("id",f.share.id()).query(String.class).single()).isEqualTo("member");
        try(var ignored=ActorContext.bind("viewer")){
            assertThat(shares.state(f.share.id()).fixed().runs().getFirst().id()).isEqualTo(id);
            assertThatThrownBy(()->shares.submit(f.share.id(),request)).isInstanceOf(WorkSharingService.Denied.class);
            assertThatThrownBy(()->shares.cancel(f.share.id(),id)).isInstanceOf(WorkSharingService.Denied.class);
        }
        try(var ignored=ActorContext.bind("other")){assertThat(shares.list()).isEmpty();assertThatThrownBy(()->shares.state(f.share.id())).isInstanceOf(WorkSharingService.Denied.class);}
    }
    @Test void repeatKeepsOwnInputCreatesNewRunAndDeduplicatesTransportRetries() throws Exception {
        var f=seed();
        try(var ignored=ActorContext.bind("member")){
            shares.submit(f.share.id(),new WorkSharingService.Submission(UUID.randomUUID().toString(),"same input"));
        }
        var first=waitRun(f);
        var request=new WorkSharingService.Submission(UUID.randomUUID().toString(),null);
        String secondId;
        try(var ignored=ActorContext.bind("member")){
            var second=shares.repeat(f.share.id(),request);
            secondId=second.id();
            assertThat(secondId).isNotEqualTo(first.id());
            assertThat(second.inputText()).isEqualTo("same input");
            assertThat(second.snapshot().get("summary/request")).isEqualTo(first.snapshot().get("summary/request"));
            assertThat(shares.repeat(f.share.id(),request).id()).isEqualTo(secondId);
        }
        assertThat(waitRun(f).status()).isEqualTo("SUCCEEDED");
        try(var ignored=ActorContext.bind("viewer")){
            assertThatThrownBy(()->shares.repeat(f.share.id(),request)).isInstanceOf(WorkSharingService.Denied.class);
        }
        // Owner's first execution must not inherit a member's private submitted input.
        var ownerRun=shares.repeat(f.share.id(),new WorkSharingService.Submission(UUID.randomUUID().toString(),null));
        assertThat(ownerRun.snapshot().get("summary/request").resourceId()).isEqualTo(f.input);
        assertThat(ownerRun.inputText()).isEmpty();
        waitRun(f);
    }
    @Test void changedDefinitionRequiresRepublishingAndRevocationTakesEffect(){
        var f=seed();
        var revised=fixed.publishDefinition(f.project,f.session,Map.of("implementation",definition(f.input,"Revised"),"expected_version",1));
        try(var ignored=ActorContext.bind("member")){
            assertThat(shares.state(f.share.id()).outdated()).isTrue();
            assertThatThrownBy(()->shares.submit(f.share.id(),new WorkSharingService.Submission(UUID.randomUUID().toString(),"new"))).hasMessageContaining("版本已变化");
        }
        shares.publish(f.project,f.session,new WorkSharingService.Publish(revised.id(),f.input,List.of()));
        try(var ignored=ActorContext.bind("member")){assertThatThrownBy(()->shares.state(f.share.id())).isInstanceOf(WorkSharingService.Denied.class);}
        assertThat(fixed.state(f.project,f.session).runs()).isEmpty();
    }
    @Test void workbookEnforcesOwnershipVersionAndTextOnlyWrites() throws Exception {
        var project=projects.create("Workbook","").id();byte[] bytes;
        try(var book=new XSSFWorkbook();var out=new ByteArrayOutputStream()){
            var sheet=book.createSheet("Rows");var h=sheet.createRow(0);h.createCell(0).setCellValue("id");h.createCell(1).setCellValue("owner");h.createCell(2).setCellValue("topic");
            var r=sheet.createRow(1);r.createCell(0).setCellValue("row1");r.createCell(1).setCellValue("other");r.createCell(2).setCellValue("original");book.write(out);bytes=out.toByteArray();
        }
        var file=files.importBytes(project,"ledger.xlsx","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",bytes);
        var bound=new FixedWorkService.Bound(file.id(),1,file.name(),"FILE");
        var args=new HashMap<String,Object>(Map.of("input","ledger","sheet","Rows","keyColumn","id","ownerColumn","owner","columns",List.of("topic"),"scope","OWN","changes",List.of(Map.of("id","row1","values",Map.of("topic","hijack")))));
        assertThatThrownBy(()->tables.apply(project,bound,args,"member",()->{})).hasMessageContaining("他人");
        args.put("changes",List.of(Map.of("id","","values",Map.of("topic","=1+2"))));
        var result=tables.apply(project,bound,args,"member",()->{});assertThat(result.version()).isEqualTo(2);
        assertThat(WorkbookTool.readJson(files.filePath(file.id(),2),json)).contains("member","=1+2","original");
        assertThatThrownBy(()->tables.apply(project,bound,args,"member",()->{})).hasMessageContaining("已被其他人更新");
        try(var book=new XSSFWorkbook(java.nio.file.Files.newInputStream(files.filePath(file.id(),2)))){assertThat(book.getSheetAt(0).getRow(2).getCell(2).getCellType()).isEqualTo(org.apache.poi.ss.usermodel.CellType.STRING);}
    }
    @Test void tableToolContractRejectsDynamicScopeAndUnknownColumns(){
        var dynamic=new FixedWorkDefinition.Step("write","write","TOOL","{\"tool\":\"table.update\",\"version\":1,\"arguments\":{\"input\":\"ledger\",\"sheet\":\"Rows\",\"keyColumn\":\"id\",\"ownerColumn\":\"owner\",\"columns\":[\"topic\"],\"scope\":{\"$input\":\"request\"},\"changes\":[]}}","result.xlsx",List.of(new FixedWorkDefinition.Input("ledger","a",null,null),new FixedWorkDefinition.Input("request","b",null,null)));
        assertThatThrownBy(()->FixedToolCall.parse(json,dynamic)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new FixedToolCall("table.update",1,Map.of()).validateArguments(Map.of("input","ledger","sheet","Rows","keyColumn","id","ownerColumn","owner","columns",List.of("topic"),"scope","OWN","changes",List.of(Map.of("id","","values",Map.of("owner","other")))))).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void updatesInlineStringsWithoutRetainingOldTextOrDuplicatingPreviewColumns() throws Exception {
        var project=projects.create("Inline string workbook","").id();byte[] bytes;
        try(var book=new XSSFWorkbook();var out=new ByteArrayOutputStream()){
            var sheet=book.createSheet("Rows");var h=sheet.createRow(0);h.createCell(0).setCellValue("id");h.createCell(1).setCellValue("owner");h.createCell(2).setCellValue("status");
            var row=sheet.createRow(1);row.createCell(0).setCellValue("row1");row.createCell(1).setCellValue("member");
            var cell=row.createCell(2);cell.getCTCell().setT(org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType.INLINE_STR);cell.getCTCell().addNewIs().setT("old");
            book.write(out);bytes=out.toByteArray();
        }
        var file=files.importBytes(project,"inline.xlsx","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",bytes);
        var args=Map.<String,Object>of("input","ledger","sheet","Rows","keyColumn","id","ownerColumn","owner","columns",List.of("status"),"scope","OWN","changes",List.of(Map.of("id","row1","values",Map.of("status","complete"))));
        var result=tables.apply(project,new FixedWorkService.Bound(file.id(),1,file.name(),"FILE"),args,"member",()->{});
        var path=files.filePath(file.id(),result.version());
        assertThat(WorkbookTool.readJson(path,json)).contains("complete").doesNotContain("old");
        var repeated=tables.apply(project,result,args,"member",()->{});
        assertThat(repeated.version()).isEqualTo(result.version());
        assertThat(files.get(file.id()).currentVersion()).isEqualTo(result.version());
        var preview=new com.finflow.studio.preview.SpreadsheetPreviewService().preview(path,"Rows",null,100);
        assertThat(preview.rows()).containsExactly(List.of("row1","member","complete"));
    }
    @Test void sharedQuestionsArePrivateAndNeverRunTheWorkflow() {
        var f=seed();
        when(router.decide(anyString(),anyMap())).thenReturn(new WorkConversationRouter.Decision("ANSWER","还没有完成的成果。",""));
        var request=new WorkSharingService.Submission(UUID.randomUUID().toString(),"有哪些结果？");
        try(var ignored=ActorContext.bind("viewer")) {
            var answer=conversations.send(f.share.id(),request);
            assertThat(answer.status()).isEqualTo("DONE"); assertThat(answer.runId()).isEmpty();
            assertThat(conversations.send(f.share.id(),request).id()).isEqualTo(answer.id());
            assertThat(conversations.history(f.share.id())).hasSize(1);
        }
        try(var ignored=ActorContext.bind("member")) { assertThat(conversations.history(f.share.id())).isEmpty(); }
        assertThat(conversations.history(f.share.id())).isEmpty();
        assertThat(fixed.state(f.project,f.session).runs()).isEmpty();
        verify(router,times(1)).decide(anyString(),anyMap());
    }
    @Test void readOnlyPermissionIsEnforcedEvenWhenModelRequestsExecution() {
        var f=seed();
        when(router.decide(anyString(),anyMap())).thenReturn(new WorkConversationRouter.Decision("RUN","开始处理","overwrite"));
        try(var ignored=ActorContext.bind("viewer")) {
            var answer=conversations.send(f.share.id(),new WorkSharingService.Submission(UUID.randomUUID().toString(),"修改成果"));
            assertThat(answer.runId()).isEmpty(); assertThat(answer.reply()).contains("没有执行和修改权限");
        }
        assertThat(fixed.state(f.project,f.session).runs()).isEmpty();
    }
    @Test void conversationUsesTheSameFixedExecutorAndDeduplicates() throws Exception {
        var f=seed();
        when(router.decide(anyString(),anyMap())).thenReturn(new WorkConversationRouter.Decision("RUN","准备好了","Summarize this input"));
        var request=new WorkSharingService.Submission(UUID.randomUUID().toString(),"总结这份输入");
        try(var ignored=ActorContext.bind("member")) {
            var answer=conversations.send(f.share.id(),request);
            assertThat(answer.runId()).isNotBlank();
            assertThat(conversations.send(f.share.id(),request).runId()).isEqualTo(answer.runId());
            assertThatThrownBy(()->conversations.send(f.share.id(),new WorkSharingService.Submission(request.requestId(),"changed"))).hasMessageContaining("内容不一致");
        }
        assertThat(waitRun(f).status()).isEqualTo("SUCCEEDED");
        assertThat(fixed.state(f.project,f.session).runs()).hasSize(1);
    }
    @Test void unclearRequestsAndProcessChangesNeverMutateDefinitions() {
        var f=seed();
        when(router.decide(anyString(),anyMap())).thenReturn(new WorkConversationRouter.Decision("CLARIFY","请提供要处理的内容。",""),new WorkConversationRouter.Decision("CHANGE_PROCESS","修改流程",""));
        try(var ignored=ActorContext.bind("member")) {
            assertThat(conversations.send(f.share.id(),new WorkSharingService.Submission(UUID.randomUUID().toString(),"处理一下")).intent()).isEqualTo("CLARIFY");
            assertThat(conversations.send(f.share.id(),new WorkSharingService.Submission(UUID.randomUUID().toString(),"以后换个规则")).reply()).contains("当前工序未改变");
        }
        assertThat(fixed.state(f.project,f.session).definition().id()).isEqualTo(f.definition.id());
        assertThat(fixed.state(f.project,f.session).runs()).isEmpty();
    }
    @Test void failedInferenceDoesNotExecuteAndIsNotRetriedByRequestReplay() {
        var f=seed();
        when(router.decide(anyString(),anyMap())).thenThrow(new IllegalArgumentException("bad model JSON"));
        var request=new WorkSharingService.Submission(UUID.randomUUID().toString(),"处理内容");
        try(var ignored=ActorContext.bind("member")) {
            assertThat(conversations.send(f.share.id(),request).status()).isEqualTo("FAILED");
            assertThat(conversations.send(f.share.id(),request).status()).isEqualTo("FAILED");
        }
        verify(router,times(1)).decide(anyString(),anyMap());
        assertThat(fixed.state(f.project,f.session).runs()).isEmpty();
    }
    @Test void revocationDuringInferencePreventsExecution() {
        var f=seed();
        when(router.decide(anyString(),anyMap())).thenAnswer(call->{
            jdbc.sql("delete from work_share_grant where share_id=:id and username='member'").param("id",f.share.id()).update();
            return new WorkConversationRouter.Decision("RUN","执行","input");
        });
        try(var ignored=ActorContext.bind("member")) {
            assertThatThrownBy(()->conversations.send(f.share.id(),new WorkSharingService.Submission(UUID.randomUUID().toString(),"执行一次"))).isInstanceOf(WorkSharingService.Denied.class);
            assertThatThrownBy(()->conversations.history(f.share.id())).isInstanceOf(WorkSharingService.Denied.class);
        }
        assertThat(fixed.state(f.project,f.session).runs()).isEmpty();
    }

    @Test void distinctWorkflowsQueueSharedWorkbookWritesAndBindLatestVersion() throws Exception {
        String project=projects.create("Concurrent ledger","").id(); byte[] bytes;
        try(var book=new XSSFWorkbook();var out=new ByteArrayOutputStream()) {
            var row=book.createSheet("Rows").createRow(0);row.createCell(0).setCellValue("id");row.createCell(1).setCellValue("owner");row.createCell(2).setCellValue("topic");
            book.write(out);bytes=out.toByteArray();
        }
        var ledger=files.importBytes(project,"ledger.xlsx","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",bytes);
        var input=files.importBytes(project,"request.md","text/markdown","fixture".getBytes());
        var sessions=new ArrayList<String>();var definitions=new ArrayList<FixedWorkService.Definition>();
        for(var name:List.of("first","second")) {
            var chat=assistant.createSession(project,name).id();sessions.add(chat);
            var args=Map.of("input","ledger","sheet","Rows","keyColumn","id","ownerColumn","owner","columns",List.of("topic"),"scope","ALL","changes",Map.of("$input","changes","as","json"));
            var impl=new FixedWorkDefinition(name,List.of(
                new FixedWorkDefinition.Step("prepare","Prepare","PROMPT",name,"changes.md",List.of(new FixedWorkDefinition.Input("request",input.id(),null,null),new FixedWorkDefinition.Input("ledger",ledger.id(),null,null))),
                new FixedWorkDefinition.Step("write","Write","TOOL",json.writeValueAsString(Map.of("tool","table.update","version",1,"arguments",args)),"ledger.xlsx",List.of(new FixedWorkDefinition.Input("changes",null,"prepare",null),new FixedWorkDefinition.Input("ledger",ledger.id(),null,null)))),Map.of());
            definitions.add(fixed.publishDefinition(project,chat,Map.of("implementation",impl,"expected_version",0)));
        }
        var entered=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
        var prompts=new java.util.concurrent.CopyOnWriteArrayList<String>();
        generate=call->{
            Map<?,?> request=call.getArgument(0);String name=request.get("prompt").toString();prompts.add(name);
            if(name.equals("first")){entered.countDown();assertThat(release.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();}
            else assertThat(((Map<?,?>)request.get("inputs")).get("ledger").toString()).contains("first");
            return Map.of("content",json.writeValueAsString(List.of(Map.of("id","","values",Map.of("topic",name)))));
        };
        try {
            fixed.start(project,sessions.get(0),new FixedWorkService.Start(definitions.get(0).id(),UUID.randomUUID().toString()));
            assertThat(entered.await(5,java.util.concurrent.TimeUnit.SECONDS)).as("first run: %s",fixed.state(project,sessions.get(0)).runs()).isTrue();
            var queued=fixed.start(project,sessions.get(1),new FixedWorkService.Start(definitions.get(1).id(),UUID.randomUUID().toString()));
            assertThat(queued.status()).isEqualTo("QUEUED");assertThat(prompts).containsExactly("first");
            release.countDown();
            for(var chat:sessions) {
                FixedWorkService.Run run=null;
                for(int i=0;i<250;i++){run=fixed.state(project,chat).runs().getFirst();if(Set.of("FAILED","SUCCEEDED").contains(run.status()))break;Thread.sleep(20);}
                assertThat(run.status()).isEqualTo("SUCCEEDED");
            }
            assertThat(files.get(ledger.id()).currentVersion()).isEqualTo(3);
            assertThat(WorkbookTool.readJson(files.filePath(ledger.id(),3),json)).contains("first","second");
            assertThat(fixed.state(project,sessions.get(1)).runs().getFirst().snapshot().get("write/ledger").version()).isEqualTo(2);
        } finally {release.countDown();}
    }
    @Test void sharedRecoveryEnforcesSubmitterAndViewerPermissions() throws Exception {
        var f=seed();doThrow(new IllegalStateException("temporary failure")).when(worker).fixedWorkModelStreaming(any(),any());
        String id;
        try(var ignored=ActorContext.bind("member")){id=shares.submit(f.share.id(),new WorkSharingService.Submission(UUID.randomUUID().toString(),"test input")).id();}
        assertThat(waitRun(f).status()).isEqualTo("FAILED");
        try(var ignored=ActorContext.bind("viewer")){
            assertThatThrownBy(()->shares.resume(f.share.id(),id,new FixedWorkService.Resume(UUID.randomUUID().toString()))).isInstanceOf(WorkSharingService.Denied.class);
        }
        doReturn(Map.of("content","recovered")).when(worker).fixedWorkModelStreaming(any(),any());
        Thread.sleep(100);
        try(var ignored=ActorContext.bind("member")){assertThat(shares.resume(f.share.id(),id,new FixedWorkService.Resume(UUID.randomUUID().toString())).actor()).isEqualTo("member");}
        assertThat(waitRun(f).status()).isEqualTo("SUCCEEDED");
    }

}
