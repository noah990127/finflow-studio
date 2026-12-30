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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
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
    @Autowired WeTaskAutomationGuard guard;
    @Autowired DeliverableService files;
    @Autowired tools.jackson.databind.json.JsonMapper json;
    @MockitoSpyBean WorkerClient worker;
    private String project;
    private ActorContext.Scope account;
    private Member member;
    private String claimLease;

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

    @AfterEach void logout() {
        account.close();
        db.update("delete from team_wetask_personal_action where tenant_id=? and automation_id is not null",ORG);
        db.update("delete from team_wetask_auto_job where tenant_id=?",ORG);
        db.update("delete from team_wetask_auto_policy where tenant_id=?",ORG);
    }

    @Test void vagueTicketNeedsHumanInputBeforeAWorkSessionCanStart() {
        refresh(7L,"这个尽快弄好，发一下","待确认");
        var session=open();
        var empty=command(personal());
        assertThatThrownBy(()->runs.submit(session,empty.requestId(),empty,null)).hasMessage(CrewBrief.NEED);
        assertThat(runs.recent(session)).isEmpty();
        assertThatThrownBy(()->sessions.prepare(session,CrewJobs.Work.requested(personal()),null))
                .hasMessage(CrewBrief.NEED);
        var prepared=sessions.prepare(session,CrewJobs.Work.requested(personal()),"整理本周采购差异表，列出每笔订单、负责人和缺口");
        assertThat(prepared.wetaskVersion()).isEqualTo(7L);
        assertThat(prepared.target()).isNull();
    }

    private void refresh(long version,String description) {
        refresh(version,"整理清单",description);
    }

    private void refresh(long version,String title,String description) {
        db.update("delete from team_wetask_todo_read where tenant_id=?",ORG);
        inbox.inbox(Map.of());
        var job=(WeTaskInbox.Claim) inbox.claim(ORG,"Bearer "+TOKEN);
        var item=new WeTaskInbox.Todo(ID,project,"E2","项目",title,"进行中","P1",35,null,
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

    private String queue() {
        String job=id();
        claimLease=id();
        var item=inbox.requireCurrent(ORG,project,ID,7);
        String identity=guard.identity(ORG);
        db.update("""
                insert into team_wetask_auto_policy(tenant_id,actor,identity_hash,enabled,due_at)
                values(?,'alice',?,true,current_timestamp + interval '1' hour)
                """,ORG,identity);
        db.update("""
                insert into team_wetask_auto_job(id,tenant_id,actor,employee_hash,identity_hash,project_key,
                    external_id,source_version,member_id,member_version,state,requirements_hash,lease_id,due_at)
                values(?,?,'alice',?,?,?,?,7,?,?,'QUEUED',?,?,current_timestamp + interval '1' hour)
                """,job,ORG,guard.employeeHash(ORG),identity,project,ID,member.id(),member.version(),guard.requirements(item),claimLease);
        return job;
    }

    private AgentCrewRuns.Run startAutomatic(String job) {
        return runs.submitAutomatic(job,inbox.requireCurrent(ORG,project,ID,7),catalog.require(member.id(),member.version()),claimLease);
    }

    private void acknowledgeProgress(String job,String description) {
        db.update("""
                insert into team_wetask_personal_action(id,tenant_id,actor,identity_hash,employee_id,request_id,request_hash,
                    project_key,external_id,source_version,operation,progress,state,remote_version,due_at,created_at,updated_at,automation_id)
                values(?,?,'alice',?,'E2',?,'test',?,?,7,'PROGRESS',35,'SENT',8,current_timestamp,current_timestamp,current_timestamp,?)
                """,id(),ORG,guard.identity(ORG),id(),project,ID,job);
        refresh(8,description);
    }

    private AgentCrewRuns.Run done(String session,String run) {
        await().pollInSameThread().atMost(20,TimeUnit.SECONDS).until(()->!"RUNNING".equals(runs.get(session,run).status()));
        return runs.get(session,run);
    }

    private void renderDocument() throws IOException {
        try (var document=new XWPFDocument(); var stream=new ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText("核对清单");
            document.write(stream);
            doReturn(new WorkerClient.DeliverableArtifact(stream.toByteArray(),Map.of()))
                    .when(worker).generateDeliverableArtifact(eq("docx"),any());
        }
    }

    @Test void multiFileStorageCannotOfferLegacyReadersAPartialSubmission() throws Exception {
        String session=open();
        renderDocument();
        doReturn(Map.of("content","## 核对项目\n|项目|进展|\n|---|---|\n|回款|待确认|"))
                .when(worker).fixedWorkModelStreaming(any(),any());
        var start=new Start(List.of(member),"请交付 Excel 明细和 Word 报告",id(),personal());
        var result=done(session,runs.submit(session,start.requestId(),start,null).id());
        assertThat(result.status()).isEqualTo("SUCCEEDED");
        assertThat(result.work().artifacts()).hasSize(2);
        var check=result.work().deliveryCheck();
        assertThat(check.state()).isEqualTo(CrewDeliveryCheck.State.BLOCKED);
        assertThatThrownBy(()->sessions.artifacts(ORG,project,ID,7,session,result.id(),check.files()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("未解决");
        assertThatThrownBy(()->runs.verifyDelivery(session,result.id(),check.files(),"两份文件均已确认"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(result.work().output()).isEqualTo(result.work().artifacts().getFirst());
        var stored=db.queryForObject("select work_json from assistant_crew_run where id=?",String.class,result.id());
        assertThat(stored).contains("\"artifacts\"").doesNotContain("\"output\":");
        var output=result.work().output();
        var same=java.nio.file.Files.readAllBytes(files.path(output.resourceId(),output.version()));
        var attached=new org.springframework.mock.web.MockMultipartFile("file","改名副本."+output.format(),null,same);
        var raw=new WeTaskPersonalActions.Command(ORG,project,ID,7L,"SUBMIT",null,"改名",id(),true,null,null);
        assertThatThrownBy(()->actions.upload(raw,attached)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("原协作记录");
        runs.delete(session,result.id());
        assertThatThrownBy(()->actions.upload(raw,attached)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("原协作记录");
        assertThat(db.queryForObject("select count(*) from team_wetask_personal_action",Long.class)).isZero();
    }

    @Test void missingBrowserConsentCannotSilentlyProduceAReportForAnUnexecutedAction() {
        var session=open();
        var start=new Start(List.of(member),"搜索：星云\n下一页\n读取页面\n交付 Word",id(),personal());
        assertThatThrownBy(()->runs.submit(session,start.requestId(),start,null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("操作动态网页");
        assertThat(runs.recent(session)).isEmpty();
        verify(worker,never()).fixedWorkModelStreaming(any(),any());
    }

    @Test void failedSecondFileLeavesNoPartialDelivery() {
        String session=open();
        var before=db.queryForObject("select count(*) from deliverable_resource",Long.class);
        doReturn(Map.of("content","## 核对项目\n|项目|进展|\n|---|---|\n|回款|待确认|"))
                .doThrow(new IllegalStateException("第二份成果失败")).when(worker).fixedWorkModelStreaming(any(),any());
        var start=new Start(List.of(member),"请交付 Excel 明细和 PPT 汇报",id(),personal());
        var result=done(session,runs.submit(session,start.requestId(),start,null).id());
        assertThat(result.status()).isEqualTo("FAILED");
        assertThat(result.work().output()).isNull();
        assertThat(result.work().artifacts()).isEmpty();
        assertThat(db.queryForObject("select count(*) from deliverable_resource",Long.class)).isEqualTo(before);
        verify(worker,times(2)).fixedWorkModelStreaming(any(),any());
    }

    @Test void automaticJobUsesOnePrivateRunAndAcceptsOnlyItsOwnProgressReceipt() throws Exception {
        String job=queue();
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var prompt=new AtomicReference<String>();
        doAnswer(i->{
            prompt.set(i.getArgument(0).toString());
            entered.countDown();
            release.await(20,TimeUnit.SECONDS);
            return Map.of("content","回款共8万元");
        }).when(worker).fixedWorkModelStreaming(any(),any());
        renderDocument();
        var run=startAutomatic(job);
        String session=open();
        try {
            assertThat(entered.await(15,TimeUnit.SECONDS)).isTrue();
            assertThat(db.queryForObject("""
                    select count(*) from team_wetask_auto_job where id=? and session_id=? and run_id=? and state='RUNNING'
                    """,Long.class,job,session,run.id())).isEqualTo(1);
            assertThatThrownBy(()->startAutomatic(job)).isInstanceOf(AccessDeniedException.class);
            assertThat(runs.recent(session)).hasSize(1);
            assertThat(prompt.get()).contains("核对回款","[邮箱]").doesNotContain("alice@","WT-18","E2");
            acknowledgeProgress(job,"核对回款 alice@corp.example");
        } finally { release.countDown(); }
        var result=done(session,run.id());
        assertThat(result.status()).as(result.error()).isEqualTo("SUCCEEDED");
        assertThat(result.work().automationId()).isEqualTo(job);
        assertThat(result.work().source()).isNull();
        assertThat(result.work().batch()).isNull();
        assertThat(result.work().target()).isNull();
        assertThat(result.work().report()).isNull();
        assertThat(result.work().submitted()).isFalse();
        var check=result.work().deliveryCheck();
        assertThat(check.state()).isEqualTo(CrewDeliveryCheck.State.CHECK);
        assertThatThrownBy(()->sessions.artifact(ORG,project,ID,8,session,run.id()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("核实");
        runs.verifyDelivery(session,run.id(),check.files(),"按六月对账单核实回款八万元");
        var manual=new CrewJobs.Request(null,null,null,null,8L);
        for (String state:List.of("RUNNING","REVIEW","SUBMITTING")) {
            db.update("update team_wetask_auto_job set state=? where id=?",state,job);
            assertThatThrownBy(()->submit(session,manual)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(()->runs.delete(session,run.id())).isInstanceOf(IllegalStateException.class);
            assertThat(sessions.artifact(ORG,project,ID,8,session,run.id()).bytes()).isNotEmpty();
        }
        assertThat(db.queryForObject("""
                select count(*) from team_wetask_personal_action where project_key=? and operation='SUBMIT'
                """,Long.class,project)).isZero();
    }

    @Test void aProgressReceiptCannotConcealChangedTaskRequirements() throws Exception {
        String job=queue();
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        doAnswer(i->{
            entered.countDown();
            release.await(20,TimeUnit.SECONDS);
            return Map.of("content","旧结果");
        }).when(worker).fixedWorkModelStreaming(any(),any());
        var run=startAutomatic(job);
        var session=open();
        try {
            assertThat(entered.await(15,TimeUnit.SECONDS)).isTrue();
            acknowledgeProgress(job,"范围已改变");
        } finally { release.countDown(); }
        var stopped=done(session,run.id());
        assertThat(stopped.status()).isEqualTo("FAILED");
        assertThat(stopped.work().output()).isNull();
        assertThatThrownBy(()->runs.submit(session,id(),null,run.id())).isInstanceOf(IllegalStateException.class);
    }

    @Test void optingOutFencesAnInFlightReplyAndAManualRetryHasNoAutomaticAuthority() throws Exception {
        String job=queue();
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        doAnswer(i->{
            entered.countDown();
            release.await(20,TimeUnit.SECONDS);
            return Map.of("content","已失效");
        }).when(worker).fixedWorkModelStreaming(any(),any());
        var run=startAutomatic(job);
        var session=open();
        try {
            assertThat(entered.await(15,TimeUnit.SECONDS)).isTrue();
            db.update("update team_wetask_auto_policy set enabled=false where tenant_id=?",ORG);
        } finally { release.countDown(); }
        var stopped=done(session,run.id());
        assertThat(stopped.status()).isEqualTo("FAILED");
        assertThat(stopped.outputs()).isEmpty();
        assertThat(stopped.work().output()).isNull();
        doReturn(Map.of("content","经本人授权重试")).when(worker).fixedWorkModelStreaming(any(),any());
        renderDocument();
        assertThatThrownBy(()->runs.submit(session,id(),null,run.id())).isInstanceOf(IllegalStateException.class);
        db.update("update team_wetask_auto_job set state='STOPPED' where id=?",job);
        var retry=runs.submit(session,id(),null,run.id());
        var manual=done(session,retry.id());
        assertThat(manual.status()).as(manual.error()).isEqualTo("SUCCEEDED");
        assertThat(manual.work().automationId()).isNull();
    }

    @Test void losingReadPermissionDuringInferenceSuppressesResponseAndManualReplay() throws Exception {
        String job=queue();
        db.update("update team_wetask_auto_policy set tools='WETASK' where tenant_id=?",ORG);
        db.update("update team_wetask_auto_job set planned_tools='WETASK' where id=?",job);
        db.update("""
                insert into team_wetask_material(id,job_id,tenant_id,kind,state,keyword,excerpt,proof,expires_at)
                values(?,?,?,'WETASK','READY','星云','仅本次模型处理','enterprise',current_timestamp+interval '1' hour)
                """,id(),job,ORG);
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        doAnswer(i->{
            entered.countDown();
            release.await(20,TimeUnit.SECONDS);
            return Map.of("content","撤权后不可保存的内容");
        }).when(worker).fixedWorkModelStreaming(any(),any());
        var run=startAutomatic(job);
        var session=open();
        try {
            assertThat(entered.await(15,TimeUnit.SECONDS)).isTrue();
            db.update("update team_wetask_auto_policy set tools='' where tenant_id=?",ORG);
        } finally { release.countDown(); }
        var stopped=done(session,run.id());
        assertThat(stopped.status()).isEqualTo("FAILED");
        assertThat(stopped.outputs()).isEmpty();
        assertThat(stopped.work().output()).isNull();
        db.update("update team_wetask_auto_job set state='STOPPED' where id=?",job);
        assertThatThrownBy(()->runs.submit(session,id(),null,run.id()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("重新选择资料");
    }

    @Test void expiredOrReassignedLeaseCannotStartEvenWhenJobStillQueued() {
        var job=queue();
        db.update("update team_wetask_auto_job set lease_id=? where id=?",id(),job);
        assertThatThrownBy(()->startAutomatic(job)).isInstanceOf(AccessDeniedException.class);
        db.update("update team_wetask_auto_job set lease_id=?,due_at=current_timestamp-interval '1' hour where id=?",claimLease,job);
        assertThatThrownBy(()->startAutomatic(job)).isInstanceOf(AccessDeniedException.class);
        assertThat(sessions.lookup(ORG,project,ID,7).sessionId()).isEmpty();
    }

    @Test void queuedAutomationBlocksManualRunsOnlyForTheSameTicket() throws Exception {
        var selected=open();
        String job=queue();
        for (var state:List.of("QUEUED","ROUTING")) {
            db.update("update team_wetask_auto_job set state=? where id=?",state,job);
            assertThatThrownBy(()->submit(selected,personal())).isInstanceOf(IllegalStateException.class);
        }
        assertThat(runs.recent(selected)).isEmpty();
        var other=sessions.open(ORG,project+"b",ID,7,null).sessionId();
        doReturn(Map.of("content","同号不同项目的独立交付")).when(worker).fixedWorkModelStreaming(any(),any());
        renderDocument();
        assertThat(done(other,submit(other,personal())).status()).isEqualTo("SUCCEEDED");
    }

    @Test void racingDispatchersAndAManualTabStillCreateExactlyOneBillableRun() throws Exception {
        String session=open();
        String job=queue();
        doReturn(Map.of("content","核对完成")).when(worker).fixedWorkModelStreaming(any(),any());
        renderDocument();
        var gate=new CyclicBarrier(3);
        Callable<Boolean> start=()->{
            try (var ignored=ActorContext.bind("alice")) {
                gate.await(10,TimeUnit.SECONDS);
                try { startAutomatic(job); return true; }
                catch (AccessDeniedException duplicate) { return false; }
            }
        };
        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var first=pool.submit(start);
            var second=pool.submit(start);
            gate.await(10,TimeUnit.SECONDS);
            assertThatThrownBy(()->submit(session,personal())).isInstanceOf(IllegalStateException.class);
            assertThat(List.of(first.get(20,TimeUnit.SECONDS),second.get(20,TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true,false);
        }
        var history=runs.recent(session);
        assertThat(history).hasSize(1);
        var winner=done(session,history.getFirst().id());
        assertThat(winner.status()).as(winner.error()).isEqualTo("SUCCEEDED");
        assertThat(winner.work().automationId()).isEqualTo(job);
        verify(worker,times(1)).fixedWorkModelStreaming(any(),any());
    }

    @Test void automaticAssignmentDoesNotSupersedeAnExistingManualRun() throws Exception {
        doReturn(Map.of("content","本人已委派")).when(worker).fixedWorkModelStreaming(any(),any());
        renderDocument();
        var session=open();
        var manual=done(session,submit(session,personal()));
        assertThat(manual.status()).as(manual.error()).isEqualTo("SUCCEEDED");
        var job=queue();
        assertThatThrownBy(()->startAutomatic(job)).isInstanceOf(AccessDeniedException.class);
        assertThat(runs.recent(session)).hasSize(1);
        assertThat(db.queryForObject("select run_id from team_wetask_auto_job where id=?",String.class,job)).isNull();
    }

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
