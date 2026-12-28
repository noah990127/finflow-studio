package com.finflow.studio.assistant;

import com.finflow.studio.assistant.AgentCrewRunController.Member;
import com.finflow.studio.assistant.AgentCrewRunController.Start;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.teamops.*;
import com.finflow.studio.worker.WorkerClient;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real private inbox, storage, crew executor and submission queue, controlling only inference/rendering. */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:wetask-crew;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.auth.default-username=host","finflow.auth.default-password=test-host-credentials",
        "finflow.storage.root=./target/wetask-crew","finflow.storage.provider=local","finflow.teamops.scan-start-ms=3600000",
        "finflow.crew.model-base-url=http://127.0.0.1:17493/v1","finflow.worker.base-url=http://127.0.0.1:1"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WeTaskCrewSessionsTest extends TeamDatabaseTest {
    private static String id() { return UUID.randomUUID().toString(); }
    private static final String TOKEN=id(), ORG="testorg", ID="WT-18";
    @Autowired FixedAccountService accounts;
    @Autowired JdbcTemplate db;
    @Autowired ProjectService projects;
    @Autowired AssistantService assistant;
    @Autowired AgentCrewCatalog catalog;
    @Autowired AgentCrewRuns runs;
    @Autowired WeTaskInbox inbox;
    @Autowired WeTaskCrewSessions sessions;
    @Autowired WeTaskPersonalActions actions;
    @Autowired DeliverableService files;
    @Autowired tools.jackson.databind.json.JsonMapper json;
    @MockitoSpyBean WorkerClient worker;
    private String project;
    private ActorContext.Scope account;
    private Member member;

    @DynamicPropertySource
    static void policy(DynamicPropertyRegistry registry) throws IOException {
        var file=Files.createTempFile("wetask-crew",".json");
        file.toFile().deleteOnExit();
        Files.writeString(file,"""
            {"tenants":{"testorg":{"wetaskToken":"%s","wetaskWorkspace":true,
            "people":{"host":{"employeeId":"E1"},"alice":{"employeeId":"E2"}}}}}
            """.formatted(TOKEN));
        registry.add("finflow.teamops.connectors",file::toString);
    }

    @BeforeAll void setup() {
        try (var ignored=ActorContext.bind("host")) {
            accounts.accept(accounts.invite("alice",false).token(),id());
            db.update("""
                    insert into team_tenant(id,name,created_by,created_at,bootstrap_request)
                    values('testorg','测试','host',current_timestamp,?)
                    """,id());
            for (String user:List.of("host","alice")) db.update("""
                    insert into team_member(tenant_id,username,display_name,role,position_name,enabled,version)
                    values('testorg',?,?,?,'',true,1)
                    """,user,user,user.equals("host") ? "ADMIN" : "MEMBER");
        }
    }

    @BeforeEach void login() {
        account=ActorContext.bind("alice");
        var name="核对"+id().substring(0,8);
        var saved=catalog.save(new AgentCrewCatalog.Crew(null,name,0,List.of(new AgentCrewCatalog.Role(name,"明确交付内容"))));
        member=new Member(saved.id(),saved.version());
        project=id();
        refresh(7L,"核对回款 alice@corp.example");
        doReturn(Map.of("baseUrl","http://127.0.0.1:17493/v1","executor","direct-api-v2","tools",List.of()))
                .when(worker).fixedWorkModel(eq("snapshot"),any(),any());
    }

    @AfterEach void logout() { account.close(); }

    private void refresh(long version,String description) {
        db.update("delete from team_wetask_todo_read where tenant_id=?",ORG);
        inbox.inbox(Map.of());
        var job=(WeTaskInbox.Claim) inbox.claim(ORG,"Bearer "+TOKEN);
        var item=new WeTaskInbox.Todo(ID,project,"E2","项目","整理清单","进行中","P1",35,null,
                version,description,List.of("PROGRESS","SUBMIT"));
        var other=new WeTaskInbox.Todo(ID,project+"b","E2","项目二","整理清单","进行中","P1",35,null,
                version,description,List.of("SUBMIT"));
        inbox.receipt(ORG,"Bearer "+TOKEN,new WeTaskInbox.Receipt(job.leaseId(),"READY","E2",1,List.of(item,other)));
    }

    private Start command(CrewJobs.Request work) {
        return new Start(List.of(member),"请按要求处理",id(),work);
    }

    private String submit(String session,CrewJobs.Request work) {
        var start=command(work);
        return runs.submit(session,start.requestId(),start,null).id();
    }

    private String open() { return sessions.open(ORG,project,ID,7,null).sessionId(); }
    private CrewJobs.Request personal() { return new CrewJobs.Request(null,null,null,null,7L); }

    @Test void bothCommandsRequireAnUnambiguousIntegerRevision() {
        String open="{\"tenantId\":\"testorg\",\"projectKey\":\"p\",\"externalId\":\"WT-18\",\"version\":7}";
        assertThat(json.readValue(open,WeTaskCrewSessionController.Open.class).version()).isEqualTo(7);
        assertThat(json.readValue("{\"wetaskVersion\":7}",CrewJobs.Request.class).wetaskVersion()).isEqualTo(7);
        for (String malformed:List.of("\"7\"","7.5","true")) {
            assertThatThrownBy(()->json.readValue(open.replace(":7}",":"+malformed+"}"),WeTaskCrewSessionController.Open.class));
            assertThatThrownBy(()->json.readValue("{\"wetaskVersion\":"+malformed+"}",CrewJobs.Request.class));
        }
    }

    @Test void privateSessionIsReusableButCannotBecomeATeamTaskOrImportTeamReports() {
        assertThat(sessions.lookup(ORG,project,ID,7).sessionId()).isEmpty();
        var session=open();
        assertThat(open()).isEqualTo(session);
        assertThat(assistant.listSessions()).noneMatch(row->row.id().equals(session));
        assertThat(runs.projectTools(session).projects()).isEmpty();
        var other=sessions.open(ORG,project+"b",ID,7,null);
        assertThat(other.sessionId()).isNotEqualTo(session);
        assertThatThrownBy(()->submit(session,null)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->submit(session,new CrewJobs.Request(null,null))).isInstanceOf(AccessDeniedException.class);
        var target=new TeamCrewTasks.Target(ORG,ID,7,"SUBMIT");
        assertThatThrownBy(()->submit(session,new CrewJobs.Request(null,target,null,null,7L))).isInstanceOf(AccessDeniedException.class);
        var grant=new TeamCrewReports.Grant(ORG,"p",1,"MEMBER","team.get_overview");
        assertThatThrownBy(()->submit(session,new CrewJobs.Request(null,null,grant,null,7L))).isInstanceOf(AccessDeniedException.class);
        var original=assistant.createSession(projects.list().getFirst().id(),"普通协作");
        assertThatThrownBy(()->submit(original.id(),personal())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->sessions.open(ORG,project,ID,6,null)).isInstanceOf(IllegalStateException.class);
        try (var ignored=ActorContext.bind("host")) {
            assertThatThrownBy(()->runs.recent(session)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->sessions.lookup(ORG,project,ID,7)).isInstanceOf(AccessDeniedException.class);
        }
        assertThat(runs.recent(session)).isEmpty();
        db.update("update team_wetask_todo_read set employee_hash='changed' where username='alice'");
        assertThatThrownBy(()->runs.recent(session)).isInstanceOf(AccessDeniedException.class);
    }

    @Test void submittingReviewedVersionTransfersOnlyThisArtifactsBytesEvenAfterProgressChanges() throws Exception {
        var session=open();
        byte[] artifact;
        try (var document=new XWPFDocument(); var stream=new ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText("交付结论");
            document.write(stream);
            artifact=stream.toByteArray();
        }
        var prompt=new AtomicReference<String>();
        doAnswer(i->{
            prompt.set(i.getArgument(0).toString());
            return Map.of("content","整理完成");
        }).when(worker).fixedWorkModelStreaming(any(),any());
        doReturn(new WorkerClient.DeliverableArtifact(artifact,Map.of())).when(worker).generateDeliverableArtifact(eq("docx"),any());
        var start=command(personal());
        var run=runs.submit(session,start.requestId(),start,null);
        assertThat(runs.submit(session,start.requestId(),start,null).id()).isEqualTo(run.id());
        await().pollInSameThread().atMost(20,TimeUnit.SECONDS).until(()->!"RUNNING".equals(runs.get(session,run.id()).status()));
        var done=runs.get(session,run.id());
        assertThat(done.status()).as(done.error()).isEqualTo("SUCCEEDED");
        assertThat(done.work().wetaskVersion()).isEqualTo(7L);
        assertThat(done.work().target()).isNull();
        assertThat(prompt.get()).contains("核对回款","整理清单","[邮箱]").doesNotContain("alice@","WT-18","E2");
        assertThat(db.queryForObject("select count(*) from team_task",Long.class)).isZero();
        assertThat(db.queryForObject("select count(*) from team_wetask_personal_action",Long.class)).isZero();
        assertThat(db.queryForList("select input_summary from team_tool_call",String.class)).containsOnly("private_wetask");
        assertThatThrownBy(()->sessions.artifact(ORG,project+"b",ID,7,session,run.id())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->runs.deliver(session,run.id())).isInstanceOf(IllegalStateException.class);
        var output=done.work().output();
        files.createEditedVersion(output.resourceId(),output.version(),new byte[]{3,4,5});
        refresh(8L,"核对回款 alice@corp.example");
        var recovered=sessions.lookup(ORG,project,ID,8);
        assertThat(recovered.sessionId()).isEqualTo(session);
        assertThat(recovered.latest().hasArtifact()).isTrue();
        assertThat(recovered.latest().taskVersion()).isEqualTo(7);
        var pinned=sessions.artifact(ORG,project,ID,8,session,run.id());
        assertThat(pinned.bytes()).isEqualTo(artifact);
        assertThat(pinned.name()).endsWith(".docx");
        assertThat(pinned.version()).isEqualTo(1);
        var request=new WeTaskPersonalActions.Command(ORG,project,ID,8L,"SUBMIT",null,"已核对",id(),true,session,run.id());
        var queued=actions.stage(request);
        assertThat(queued.state()).isEqualTo("QUEUED");
        assertThat(actions.stage(request).id()).isEqualTo(queued.id());
        assertThat(db.queryForObject("select content from team_wetask_personal_part where job_id=?",byte[].class,queued.id()))
                .isEqualTo(artifact);
        refresh(9L,"任务要求已变化");
        assertThatThrownBy(()->sessions.artifact(ORG,project,ID,9,session,run.id())).isInstanceOf(IllegalStateException.class);
    }

    @Test void changedRevisionFencesLateModelResultsAndRetry() throws Exception {
        var session=open();
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        doAnswer(i->{
            entered.countDown();
            release.await(20,TimeUnit.SECONDS);
            return Map.of("content","旧结果");
        }).when(worker).fixedWorkModelStreaming(any(),any());
        var run=submit(session,personal());
        try {
            assertThat(entered.await(15,TimeUnit.SECONDS)).isTrue();
            refresh(8L,"新要求");
        } finally { release.countDown(); }
        await().pollInSameThread().atMost(20,TimeUnit.SECONDS).until(()->!"RUNNING".equals(runs.get(session,run).status()));
        var failed=runs.get(session,run);
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.work().output()).isNull();
        assertThatThrownBy(()->runs.submit(session,id(),null,run)).isInstanceOf(IllegalStateException.class);
    }
}
