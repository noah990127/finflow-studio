package com.finflow.studio.assistant;

import com.finflow.studio.assistant.AssistantCanvasController.Open;
import com.finflow.studio.assistant.AssistantCanvasController.Suggest;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.knowledge.NativeDocumentController;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.teamops.TeamDatabaseTest;
import com.finflow.studio.worker.WorkerClient;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:private-canvas;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.default-username=owner","finflow.auth.default-password=canvas-test-password",
        "finflow.teamops.scan-start-ms=3600000","finflow.storage.root=./target/private-canvas",
        "finflow.crew.model-base-url=http://127.0.0.1:17493/v1","finflow.worker.base-url=http://127.0.0.1:1"})
class AssistantCanvasTest extends TeamDatabaseTest {
    @Autowired AssistantCanvasController canvas;
    @Autowired NativeDocumentController docs;
    @Autowired AgentCrewRuns runs;
    @Autowired AgentCrewCatalog members;
    @Autowired AssistantService assistant;
    @Autowired ProjectService projects;
    @Autowired DeliverableService outputs;
    @Autowired JdbcTemplate db;
    @MockitoSpyBean WorkerClient worker;
    private ActorContext.Scope login;
    private String project,session,runId;
    private Open open;
    private static String key() { return UUID.randomUUID().toString(); }

    @BeforeEach void init() {
        login=ActorContext.bind("owner");
        project=projects.create("个人项目","").id();
        session=assistant.createSession(project,"总结").id();
        open=new Open(session,key(),null,null);
        runId=key();
        db.update("""
                insert into assistant_run(id,session_id,plan_id,idempotency_key,trace_id,status,created_at)
                values(?,?,?,?,?,'SUCCEEDED',current_timestamp)
                """,runId,session,key(),key(),key());
        db.update("""
                insert into assistant_message(id,session_id,role,content,trace_id,created_at)
                values(?,?,'ASSISTANT',?,?,current_timestamp)
                """,open.messageId(),session,"# 技术评审\n\n正文 17 项。",runId);
        doReturn(Map.of("baseUrl","http://127.0.0.1:17493/v1","executor","direct-api-v2","tools",List.of()))
                .when(worker).fixedWorkModel(eq("snapshot"),any(),any());
    }
    @AfterEach void close() { login.close(); }

    @Test void concurrentOpenSurvivesReloadAndRecoveryAddsANewVersion() throws Exception {
        var gate=new CyclicBarrier(2);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->{
                try(var ignored=ActorContext.bind("owner")){
                    gate.await(10,TimeUnit.SECONDS);
                    return canvas.open(new Open(session,null,runId,null));
                }
            });
            gate.await(10,TimeUnit.SECONDS);
            var second=canvas.open(open);
            assertThat(first.get(10,TimeUnit.SECONDS)).isEqualTo(second);
            assertThat(outputs.list(project)).hasSize(1);
            var id=second.resourceId();
            var v1=docs.read("deliverables",id);
            assertThat(v1.content()).isEqualTo("# 技术评审\n\n正文 17 项。");
            assertThat(docs.save("deliverables",id,new NativeDocumentController.Save("二稿",1)).version()).isEqualTo(2);
            assertThatThrownBy(()->docs.save("deliverables",id,new NativeDocumentController.Save("过期",1)))
                    .isInstanceOf(IllegalStateException.class);
            var original=docs.readVersion("deliverables",id,1);
            assertThat(docs.save("deliverables",id,new NativeDocumentController.Save(original.content(),2)).version()).isEqualTo(3);
            assertThat(docs.readVersion("deliverables",id,2).content()).isEqualTo("二稿");
            assertThat(canvas.open(open)).isEqualTo(second);
        }
    }

    @Test void rejectForeignPrivateInputsAndRequireLiteralConsent(){
        var id=canvas.open(open).resourceId();
        try(var ignored=ActorContext.bind("elsewhere")) {
            assertThatThrownBy(()->canvas.open(open)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->canvas.evidence(id)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->canvas.suggest(id,new Suggest(1,"CHECK","正文",null,true)))
                    .isInstanceOf(AccessDeniedException.class);
        }
        for(Object invalid:List.of(false,"true",1)) {
            assertThatThrownBy(()->canvas.suggest(id,new Suggest(1,"CHECK","正文",null,invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(()->canvas.suggest(id,new Suggest(1,"CHECK","正文",new CrewArtifacts.Source(key(),1),true)))
                .isInstanceOf(IllegalStateException.class);
        db.update("update assistant_message set role='USER' where id=?",open.messageId());
        assertThatThrownBy(()->canvas.open(open)).isInstanceOf(AccessDeniedException.class);
        db.update("update project set deleted=true where id=?",project);
        assertThatThrownBy(()->canvas.evidence(id)).isInstanceOf(AccessDeniedException.class);
        verify(worker,never()).fixedWorkModel(eq("execute"),any(),any());
    }

    @Test void readOnlyInferenceRejectsScopeChangeAndUnapprovedSnapshot() throws Exception {
        var id=canvas.open(open).resourceId();
        doAnswer(call->{
            Map<?,?> body=call.getArgument(1);
            assertThat(body.get("inputs")).isEqualTo(Map.of("选区","正文"));
            return Map.of("content","正式正文");
        }).when(worker).fixedWorkModel(eq("execute"),any(),any());
        var command=new Suggest(1,"POLISH","正文",null,true);
        assertThat(canvas.suggest(id,command).text()).isEqualTo("正式正文");
        assertThat(docs.read("deliverables",id).version()).isEqualTo(1);
        doAnswer(call->{
            docs.save("deliverables",id,new NativeDocumentController.Save("另一窗口",1));
            return Map.of("content","过期建议");
        }).when(worker).fixedWorkModel(eq("execute"),any(),any());
        assertThatThrownBy(()->canvas.suggest(id,command)).isInstanceOf(IllegalStateException.class);
        doReturn(Map.of("baseUrl","https://not-selected.invalid","tools",List.of("write")))
                .when(worker).fixedWorkModel(eq("snapshot"),any(),any());
        assertThatThrownBy(()->canvas.suggest(id,new Suggest(2,"EXPAND","另一窗口",null,true)))
                .isInstanceOf(IllegalStateException.class);
        verify(worker,times(2)).fixedWorkModel(eq("execute"),any(),any());
    }

    @Test void crewUsesOnlyFinalTextAndPreservesItsOriginal() throws Exception {
        var selected=List.of("初审","汇报").stream().map(role->{
            var name=role+key().substring(0,6);
            var crew=members.save(new AgentCrewCatalog.Crew(null,name,0,
                    List.of(new AgentCrewCatalog.Role(name,"只依据输入给出核对结果"))));
            return new AgentCrewRunController.Member(crew.id(),crew.version());
        }).toList();
        var start=new AgentCrewRunController.Start(selected,"核对一项",key());
        doReturn(Map.of("content","首轮审查"),Map.of("content","最终文本")).when(worker).fixedWorkModelStreaming(any(),any());
        String run=runs.submit(session,start.requestId(),start,null).id();
        await().atMost(Duration.ofSeconds(20)).until(()->{
            try(var ignored=ActorContext.bind("owner")) { return runs.get(session,run).status().equals("SUCCEEDED"); }
        });
        var result=canvas.open(new Open(session,null,null,run));
        var doc=docs.read("deliverables",result.resourceId());
        assertThat(doc.content()).isEqualTo("最终文本");
        docs.save("deliverables",doc.id(),new NativeDocumentController.Save("修改后",1));
        assertThat(runs.get(session,run).outputs()).containsExactly("首轮审查","最终文本");
    }
}
