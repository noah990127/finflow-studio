package com.finflow.studio.teamops;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.finflow.studio.teamops.EnterpriseDelivery.*;
import static com.finflow.studio.teamops.TaskModels.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:auto-dispatch;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.default-username=host", "finflow.auth.default-password=assignment-test-password",
        "finflow.storage.root=./target/auto-dispatch", "finflow.teamops.scan-start-ms=3600000",
        "finflow.teamops.mail-policy=", "finflow.teamops.meeting-model-enabled=false"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Transactional
class EnterpriseAutoDispatchTest extends TeamDatabaseTest {
    private static final String TENANT = "auto", WT = "wetask", TOKEN = id();
    @Autowired JdbcTemplate db;
    @Autowired FixedAccountService accounts;
    @Autowired TaskService tasks;
    @Autowired TeamMeetings meetings;
    @Autowired EnterpriseAutoAssign rules;
    @Autowired EnterpriseDelivery delivery;
    @Autowired WeTaskWorkspace workspace;
    @Autowired ObjectMapper json;
    private ActorContext.Scope host;

    private static String id() { return UUID.randomUUID().toString(); }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws IOException {
        var file = Files.createTempFile("auto-dispatch", ".json");
        file.toFile().deleteOnExit();
        Files.writeString(file, """
                {"tenants":{"auto":{"wetaskToken":"%s","wetaskWorkspace":true,"wetaskTeamFiles":true,"projects":{"fixed":"P2"},
                 "people":{"host":{"employeeId":"E1"},"alice":{"employeeId":"E2"},"bob":{"employeeId":"E3"}}}}}
                """.formatted(TOKEN));
        registry.add("finflow.teamops.connectors",file::toString);
    }

    @BeforeAll void directory() {
        try (var ignored = ActorContext.bind("host")) {
            db.update("""
                    insert into team_tenant(id,name,created_by,created_at,bootstrap_request)
                    values('auto','团队','host',current_timestamp,?)
                    """,id());
            for (var user : List.of("host","alice","bob","unmapped")) {
                if (!user.equals("host")) accounts.accept(accounts.invite(user,false).token(),id());
                db.update("""
                        insert into team_member(tenant_id,username,display_name,role,position_name,enabled,version)
                        values('auto',?,?,?,'',true,1)
                        """,user,user,user.equals("host") ? "ADMIN" : "MEMBER");
            }
            for (var project : List.of("managed","fixed","local")) {
                db.update("""
                        insert into team_project(tenant_id,id,name,owner,goal,status,planned_progress,version)
                        values('auto',?,?,'host','验收','ACTIVE',0,1)
                        """,project,project);
                for (var person : List.of("alice","bob","unmapped"))
                    db.update("insert into team_project_member values('auto',?,?)",project,person);
            }
            db.update("""
                    insert into team_wetask_binding(tenant_id,project_id,project_key,version,remote_version)
                    values('auto','managed','P1',1,1)
                    """);
        }
    }

    @BeforeEach void signIn() { host = ActorContext.bind("host"); }
    @AfterEach void signOut() { host.close(); }

    private Input assignment(String project,String owner,boolean confirmed) {
        return new Input("验收报告","提交结果","",project,null,List.of(),owner,"host",List.of(),"P2",
                Instant.now().plusSeconds(86400),"完成核查",null,null,id(),confirmed,null,"manager",null);
    }

    private Task create() {
        return tasks.create(TENANT,assignment("managed","alice",true)).task();
    }

    private Task act(Task task,String actor,String action,String owner) {
        var command = new Command(action,task.version,id(),true,"调整安排",51,"仅团队可见",null,null,
                null,"内部核对",null,owner,null,null,null);
        try (var ignored = ActorContext.bind(actor)) {
            var changed = tasks.act(TENANT,task.id,command).task();
            assertThat(tasks.act(TENANT,task.id,command).task().version).isEqualTo(changed.version);
            return changed;
        }
    }

    private Preview preview(Task task) { return delivery.preview(TENANT,WT,task.id); }
    private Job claim() { return delivery.claim(TENANT,WT); }
    private Receipt sent(Job job) { return new Receipt(job.id(),job.lease(),"SENT","WT-1"); }

    @Test void localDetachArchivesOnlyTheProjectionAndCannotDispatchOrDelete() {
        assertThat(workspace.board(TENANT).detachable()).containsExactly("managed");
        var cmd=new WeTaskWorkspace.Detach("managed",1,"managed",id(),true);
        assertThat(workspace.detach(TENANT,cmd)).containsEntry("state","DETACHED");
        assertThat(workspace.detach(TENANT,cmd)).containsEntry("state","DETACHED");
        assertThat(workspace.board(TENANT).detachable()).isEmpty();
        assertThat(db.queryForObject("select version from team_project where tenant_id='auto' and id='managed' and status='ARCHIVED'",Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("select project_key from team_wetask_binding where tenant_id='auto' and project_id='managed' and detached and removed",String.class)).isEqualTo("P1");
        assertThat(db.queryForList("select 1 from team_wetask_work where tenant_id='auto'")).isEmpty();
        assertThatThrownBy(this::create).isInstanceOf(IllegalStateException.class);
    }

    @Test void detachRequiresAdminCurrentVersionNameAndConfirmation() {
        var valid=new WeTaskWorkspace.Detach("managed",1,"managed",id(),true);
        try (var ignored = ActorContext.bind("alice")) {
            assertThat(workspace.board(TENANT).detachable()).isEmpty();
            assertThatThrownBy(()->workspace.detach(TENANT,valid)).isInstanceOf(com.finflow.studio.auth.AccessDeniedException.class);
        }
        for(var denied:List.of(new WeTaskWorkspace.Detach("managed",1,"managed",id(),false),
                new WeTaskWorkspace.Detach("fixed",1,"fixed",id(),true)))
            assertThatThrownBy(()->workspace.detach(TENANT,denied)).isInstanceOf(com.finflow.studio.auth.AccessDeniedException.class);
        for(var invalid:List.of(new WeTaskWorkspace.Detach("managed",2,"managed",id(),true),
                new WeTaskWorkspace.Detach("managed",1,"another",id(),true)))
            assertThatThrownBy(()->workspace.detach(TENANT,invalid)).isInstanceOf(IllegalStateException.class);
        create();
        assertThatThrownBy(()->workspace.detach(TENANT,valid)).hasMessageContaining("处理项目下的任务");
        assertThat(workspace.board(TENANT).sources()).containsEntry("managed","MANAGED");
    }

    @Test void employeeSeesCreationAndExpiredLeaseWithoutPreviewOrDeliveryCredentials() {
        var task = create();
        try (var ignored = ActorContext.bind("alice")) {
            assertThat(preview(task).state()).isEqualTo("UNAVAILABLE");
            var pending = workspace.task(TENANT,task.id);
            assertThat(pending.operation()).isEqualTo("DISPATCH");
            assertThat(pending.state()).isEqualTo("CREATING");
            assertThat(pending.version()).isEqualTo(task.version);
            var job = claim();
            var leased = workspace.task(TENANT,task.id);
            assertThat(leased.state()).isEqualTo("CREATING");
            assertThat(json.writeValueAsString(leased)).doesNotContain(
                    job.lease(),job.idempotencyKey(),TOKEN,"actorEmployeeId","employeeId",task.title);
            db.update("update team_connector_job set lease_until=? where tenant_id=? and id=?",
                    java.sql.Timestamp.from(Instant.now().minusSeconds(1)),TENANT,job.id());
            assertThat(workspace.task(TENANT,task.id).state()).isEqualTo("CREATE_UNCERTAIN");
            assertThat(claim()).isNull();
            delivery.complete(TENANT,WT,sent(job),true);
            assertThat(workspace.task(TENANT,task.id).state()).isEqualTo("LINKED");
        }
    }

    @Test void draftsAndUnassignedTasksWaitForOneFormalAssignment() {
        tasks.create(TENANT,assignment("local","alice",true));
        var draft = tasks.create(TENANT,assignment("fixed","alice",false)).task();
        var unassigned = tasks.create(TENANT,assignment("managed","",true)).task();
        assertThat(claim()).isNull();
        var confirmed = act(draft,"host","CONFIRM",null);
        assertThat(preview(confirmed).canSend()).isFalse();
        var first = claim();
        assertThat(first.objectId()).isEqualTo(draft.id);
        assertThat(first.actorEmployeeId()).isEqualTo("E1");
        assertThat(json.readTree(json.writeValueAsBytes(first)).get("actorEmployeeId").stringValue()).isEqualTo("E1");
        assertThat(((EnterpriseDispatch.Assignment) first.payload()).projectKey()).isEqualTo("P2");
        var assigned = act(unassigned,"host","ASSIGN","bob");
        assertThat(preview(assigned).state()).isEqualTo("QUEUED");
        assertThat(((EnterpriseDispatch.Assignment) claim().payload()).ownerEmployeeId()).isEqualTo("E3");
        assertThat(claim()).isNull();
    }

    @Test void privateMeetingDirectiveQueuesOnceWithoutSpeechOrUnpublishedMinutes() {
        String text = "主持人：请alice跟进接口联调。\nalice：内部评估。";
        var meeting = meetings.create(TENANT,new TeamMeetings.Request(id(),"","managed",text,false,"UTC",
                "私密周会","",List.of("alice"),true,Instant.now().minusSeconds(60)),null);
        assertThat(claim()).isNull();
        assertThat(rules.routeSeries(TENANT,meeting,text,List.of(1),"UTC",3,"提交联调结果",4,Instant.EPOCH)).isOne();
        var job = claim();
        assertThat(tasks.detail(TENANT,job.objectId()).task().title).contains("接口联调");
        assertThat(job.actorEmployeeId()).isEqualTo("E1");
        assertThat(((EnterpriseDispatch.Assignment)job.payload()).description()).contains(job.objectId());
        assertThat(json.writeValueAsString(job)).doesNotContain("联调","内部评估","私密周会","alice");
        assertThat(claim()).isNull();
    }

    @Test void withdrawnOrReportedInstructionsLeaveTheWholeMeetingInReviewBeforeAnyDispatch() {
        String instruction = "主持人：请alice跟进接口联调。";
        String second = "主持人：请bob提交测试报告。";
        record Example(String text, List<Integer> verified) {}
        for (var sample : List.of(
                new Example(instruction+"\r\n"+second+"\r\n\r\n主持人：暂时暂停，等我通知。",List.of(1,2,4)),
                new Example(instruction+"\n主持人：撤销刚才的安排。",List.of(1,2)),
                new Example(instruction+"\n主持人：这件事暂缓执行。",List.of(1,2)),
                new Example(instruction+"\n暂 停\n等我通知。",List.of(1)),
                new Example(instruction+"\n主持人：刚才说的alice先不用做了，改由bob负责。",List.of(1,2)),
                new Example(instruction+"\n截止日期推迟到下周五。",List.of(1)),
                new Example(instruction+"\n改由bob负责。",List.of(1)),
                new Example(instruction+"\n这件事还没决定是否实施。",List.of(1)),
                new Example(instruction+"\n主持人：更正一下，转由bob接手。",List.of(1,2)),
                new Example(instruction+"\n上次已安排过，这次继续跟进。",List.of(1)),
                new Example("主持人：请alice跟进原任务，核查设备延期。",List.of(1)),
                new Example("主持人：王经理之前提过：\n\n"+instruction,List.of(1,3)),
                new Example(instruction+"\n主持人：刚才只是转述王经理的要求。",List.of(1,2)),
                new Example(instruction+"\n主持人：今天没重新安排。",List.of(1,2)))) {
            var meeting = meetings.create(TENANT,new TeamMeetings.Request(id(),"","managed",sample.text(),false,"UTC",
                    "项目周会","",List.of("alice","bob"),true,Instant.now().minusSeconds(60)),null);
            assertThat(rules.routeSeries(TENANT,meeting,sample.text(),sample.verified(),"UTC",3,"提交结果",4,Instant.EPOCH))
                    .as(sample.text()).isZero();
            var draft = meetings.detail(TENANT,meeting.id);
            assertThat(draft.status).isEqualTo("DRAFT");
            assertThat(draft.linkedTasks).isEmpty();
            assertThat(claim()).isNull();
        }
    }

    @Test void unrelatedRecordingAndControlLabelsDoNotCancelAnExplicitInstruction() {
        String text = "主持人：请alice跟进接口联调。\n主持人：暂停录音十分钟。\n主持人：页面有暂停和撤销按钮。";
        var meeting = meetings.create(TENANT,new TeamMeetings.Request(id(),"","managed",text,false,"UTC",
                "项目周会","",List.of("alice"),true,Instant.now().minusSeconds(60)),null);
        assertThat(rules.routeSeries(TENANT,meeting,text,List.of(1,2,3),"UTC",3,"提交结果",4,Instant.EPOCH)).isOne();
        assertThat(tasks.detail(TENANT,claim().objectId()).task().title).contains("接口联调");
        assertThat(claim()).isNull();
    }

    @Test void reviewedOfficeBundleCommitsWithSubmissionAndRemainsIndependentOfPrivateDrafts(
            @Autowired com.finflow.studio.project.ProjectService projects,
            @Autowired com.finflow.studio.deliverable.DeliverableService deliverables) throws Exception {
        var t=create();
        delivery.complete(TENANT,WT,sent(claim()),false);
        var active=act(t,"alice","CLAIM",null);
        String auth="Bearer "+TOKEN;
        var progress=(WeTaskWorkspace.Claim)workspace.claim(TENANT,auth);
        workspace.receipt(TENANT,auth,new WeTaskWorkspace.Receipt(progress.leaseId(),"SENT","E2","P1","WT-1",1L,null));
        try(var ignored=ActorContext.bind("alice")) {
            var target=(WeTaskQueue.Destination)workspace.destination(TENANT,t.id);
            var project=projects.create("个人工作","").id();
            var picks=new java.util.ArrayList<OutputSelection>();
            var contents=new java.util.ArrayList<byte[]>();
            for(int i=0;i<2;i++) {
                try (var doc=new org.apache.poi.xwpf.usermodel.XWPFDocument();var bytes=new java.io.ByteArrayOutputStream()) {
                    doc.createParagraph().createRun().setText("季度数据 "+i);
                    doc.write(bytes);
                    contents.add(bytes.toByteArray());
                    var resource=deliverables.importArtifact(project,null,"季度报告 "+i,"docx","{}",
                            new org.springframework.mock.web.MockMultipartFile("file","report.docx",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",contents.get(i)));
                    picks.add(new OutputSelection(project,resource.id(),1,resource.checksum(),true,i==0?target.proof():null));
                }
            }
            var command=new Command("SUBMIT",active.version,id(),true,"",null,"提交两份成果","",null,
                    "","",null,"",null,null,null,picks.getFirst());
            var submitted=tasks.submitBundle(TENANT,t.id,command,List.of(picks.getLast())).task();
            assertThat(tasks.submitBundle(TENANT,t.id,command,List.of(picks.getLast())).task().version).isEqualTo(submitted.version);
            for(var pick:picks) deliverables.delete(pick.resourceId());
            act(submitted,"host","ACCEPT",null);
            assertThat(workspace.claim(TENANT,auth)).isEqualTo(java.util.Map.of());
            var bundle=(WeTaskPersonalBridge.FilesClaim)workspace.claimFiles(TENANT,auth);
            assertThat(bundle.attachments()).hasSize(2);
            for(int i=0;i<2;i++) {
                var part=workspace.readFiles(TENANT,auth,new WeTaskPersonalBridge.FilesRead(bundle.leaseId(),i,0));
                assertThat(java.util.Base64.getDecoder().decode(part.content())).isEqualTo(contents.get(i));
            }
            workspace.filesReceipt(TENANT,auth,new WeTaskPersonalBridge.FilesReceipt(
                    bundle.leaseId(),"SENT","E2","P1","WT-1",2L,bundle.attachmentSha256()));
            var acceptance=(WeTaskWorkspace.Claim)workspace.claim(TENANT,auth);
            assertThat(acceptance.expectedVersion()).isEqualTo(2L);
            assertThat(workspace.task(TENANT,t.id).lastSubmission())
                    .isEqualTo(new WeTaskWorkspace.FileStatus(submitted.version,2,"SENT"));
            assertThat(workspace.claimFiles(TENANT,auth)).isEqualTo(java.util.Map.of());
        }
    }

    @Test void approvedTeamBundleRequiresExactManifestAndExpiredLeasesCanOnlyReconcile(
            @Autowired TeamDirectory directory,@Autowired WeTaskQueue queue) {
        var t=create();
        var job=claim();
        delivery.complete(TENANT,WT,sent(job),false);
        var active=act(t,"alice","CLAIM",null);
        var auth="Bearer "+TOKEN;
        var progress=(WeTaskWorkspace.Claim)workspace.claim(TENANT,auth);
        workspace.receipt(TENANT,auth,new WeTaskWorkspace.Receipt(progress.leaseId(),"SENT","E2","P1","WT-1",1L,null));
        assertThat(workspace.destination(TENANT,t.id)).isEqualTo(java.util.Map.of());
        try(var ignored=ActorContext.bind("alice")) {
            var choice=(WeTaskQueue.Destination)workspace.destination(TENANT,t.id);
            assertThat(choice.externalId()).isEqualTo("WT-1");
            var submitted=act(active,"alice","SUBMIT",null);
            // Seed a previously reviewed team evidence pair independently of the private file store.
            db.update("delete from team_wetask_work where target=? and state='QUEUED'",t.id);
            var first="first".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var second="second".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            db.update("insert into team_output_evidence values('auto',?,?,'a.docx','docx',1,5,?,?)",
                    t.id,submitted.version,"sha256:"+TeamDevices.hash("first"),first);
            db.update("insert into team_output_evidence_file values('auto',?,?,1,'b.xlsx','xlsx',1,6,?,?)",
                    t.id,submitted.version,"sha256:"+TeamDevices.hash("second"),second);
            var scope=directory.scope(TENANT);
            assertThatThrownBy(()->queue.files(scope,submitted,"wrong-ticket",2)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(()->queue.files(scope,submitted,choice.proof(),1)).isInstanceOf(IllegalStateException.class);
            queue.files(scope,submitted,choice.proof(),2);
            assertThat(workspace.claim(TENANT,auth)).isEqualTo(java.util.Map.of());
            var bundle=(WeTaskPersonalBridge.FilesClaim)workspace.claimFiles(TENANT,auth);
            assertThat(bundle.verifyOnly()).isFalse();
            assertThat(bundle.attachments()).extracting(WeTaskPersonalBridge.Attachment::name).containsExactly("a.docx","b.xlsx");
            var chunk=new WeTaskPersonalBridge.FilesRead(bundle.leaseId(),1,0);
            assertThat(java.util.Base64.getDecoder().decode(workspace.readFiles(TENANT,auth,chunk).content())).isEqualTo(second);
            assertThatThrownBy(()->workspace.receipt(TENANT,auth,new WeTaskWorkspace.Receipt(bundle.leaseId(),"SENT",
                    "E2","P1","WT-1",2L,null))).isInstanceOf(com.finflow.studio.auth.AccessDeniedException.class);
            assertThatThrownBy(()->workspace.filesReceipt(TENANT,auth,new WeTaskPersonalBridge.FilesReceipt(
                    bundle.leaseId(),"SENT","E2","P1","WT-1",2L,bundle.attachmentSha256().reversed())))
                    .isInstanceOf(IllegalStateException.class);
            db.update("update team_wetask_work set lease_until=? where lease_id=?",java.sql.Timestamp.from(Instant.EPOCH),bundle.leaseId());
            var verify=(WeTaskPersonalBridge.FilesClaim)workspace.claimFiles(TENANT,auth);
            assertThat(verify.verifyOnly()).isTrue();
            assertThat(verify.idempotencyKey()).isEqualTo(bundle.idempotencyKey());
            assertThat(verify.attachments()).isNull();
            assertThatThrownBy(()->workspace.readFiles(TENANT,auth,new WeTaskPersonalBridge.FilesRead(verify.leaseId(),0,0)))
                    .isInstanceOf(com.finflow.studio.auth.AccessDeniedException.class);
            workspace.filesReceipt(TENANT,auth,new WeTaskPersonalBridge.FilesReceipt(
                    verify.leaseId(),"SENT","E2","P1","WT-1",2L,bundle.attachmentSha256()));
            assertThat(workspace.task(TENANT,t.id).state()).isEqualTo("SENT");
            assertThat(workspace.task(TENANT,t.id).lastSubmission())
                    .isEqualTo(new WeTaskWorkspace.FileStatus(submitted.version,2,"SENT"));
            assertThat(workspace.claimFiles(TENANT,auth)).isEqualTo(java.util.Map.of());
        }
        assertThat(workspace.task(TENANT,t.id).lastSubmission()).isNull();
    }

    @Test void progressBeforeClaimSurvivesExplicitFailureAndKeepsTheSameExternalCreationKey() {
        var input = assignment("managed","alice",true);
        var task = tasks.create(TENANT,input).task();
        assertThat(tasks.create(TENANT,input).task().id).isEqualTo(task.id);
        var started = act(task,"alice","CLAIM",null);
        var changed = act(started,"alice","PROGRESS",null);
        var submitted = act(changed,"alice","SUBMIT",null);
        assertThat(workspace.task(TENANT,task.id).state()).isEqualTo("WAIT_LINK");
        assertThat(workspace.claim(TENANT,"Bearer " + TOKEN)).isEqualTo(java.util.Map.of());
        var first = claim();
        assertThat(first.version()).isEqualTo(task.version);
        assertThat(first.idempotencyKey()).matches("[a-f0-9]{64}");
        assertThat(json.writeValueAsString(first)).doesNotContain("仅团队可见","内部核对");
        delivery.complete(TENANT,WT,new Receipt(first.id(),first.lease(),"FAILED",null),false);
        var accepted = act(submitted,"host","ACCEPT",null);
        assertThat(workspace.task(TENANT,task.id).state()).isEqualTo("CREATE_FAILED");
        var plan = preview(accepted);
        assertThat(plan.canSend()).isTrue();
        assertThat(plan.state()).isEqualTo("FAILED");
        assertThat(claim()).isNull();
        var retry = new Approval(id(),plan.version(),plan.fingerprint(),true);
        delivery.approve(TENANT,WT,task.id,retry);
        delivery.approve(TENANT,WT,task.id,retry);
        assertThat(workspace.task(TENANT,task.id).state()).isEqualTo("WAIT_LINK");
        var job = claim();
        assertThat(job.idempotencyKey()).isEqualTo(first.idempotencyKey());
        assertThat(job.actorEmployeeId()).isEqualTo("E1");
        assertThat(claim()).isNull();
        delivery.complete(TENANT,WT,sent(job),false);
        delivery.complete(TENANT,WT,sent(job),false);
        long rev = 0;
        for (var action : List.of("CLAIM","PROGRESS","SUBMIT","ACCEPT")) {
            var next = (WeTaskWorkspace.Claim) workspace.claim(TENANT,"Bearer " + TOKEN);
            var fields = (WeTaskQueue.Progress) next.fields();
            assertThat(fields.externalId()).isEqualTo("WT-1");
            assertThat(fields.action()).isEqualTo(action);
            assertThat(next.expectedVersion()).isEqualTo(rev);
            assertThat(next.employeeId()).isEqualTo(action.equals("ACCEPT") ? "E1" : "E2");
            workspace.receipt(TENANT,"Bearer " + TOKEN,new WeTaskWorkspace.Receipt(next.leaseId(),"SENT",
                    next.employeeId(),"P1","WT-1",++rev,null));
        }
        assertThat(workspace.claim(TENANT,"Bearer " + TOKEN)).isEqualTo(java.util.Map.of());
    }

    @Test void reassignmentReplacesOnlyUnleasedJobsAndNeverRedirectsOldProgress() {
        var started = act(create(),"alice","CLAIM",null);
        var transfer = act(started,"alice","REQUEST_TRANSFER",null);
        var changed = act(transfer,"host","APPROVE_TRANSFER","bob");
        var job = claim();
        assertThat(((EnterpriseDispatch.Assignment) job.payload()).ownerEmployeeId()).isEqualTo("E3");
        delivery.complete(TENANT,WT,new Receipt(job.id(),job.lease(),"UNCERTAIN",null),false);
        var back = act(changed,"host","ASSIGN","alice");
        assertThat(preview(back).state()).isEqualTo("UNCERTAIN");
        assertThat(preview(back).canSend()).isFalse();
        assertThat(claim()).isNull();
        delivery.complete(TENANT,WT,sent(job),true);
        assertThat(workspace.claim(TENANT,"Bearer " + TOKEN)).isEqualTo(java.util.Map.of());
        assertThat(workspace.task(TENANT,job.objectId()).state()).isEqualTo("LINKED");
        var linked = act(back,"host","ASSIGN","bob");
        assertThat(preview(linked).state()).isEqualTo("LINKED");
        assertThat(claim()).isNull();
    }

    @Test void newOwnerCanStartDuringReconciliationButOnlyTheirWorkFollowsTheCorrectedRetry() {
        var task = create();
        var job = claim();
        var started = act(task,"alice","CLAIM",null);
        delivery.complete(TENANT,WT,new Receipt(job.id(),job.lease(),"UNCERTAIN",null),false);
        var assigned = act(started,"host","ASSIGN","bob");
        var changed = act(assigned,"bob","CLAIM",null);
        assertThat(workspace.task(TENANT,task.id).state()).isEqualTo("CREATE_UNCERTAIN");
        assertThat(claim()).isNull();
        delivery.complete(TENANT,WT,new Receipt(job.id(),job.lease(),"FAILED",null),true);
        var preview = preview(changed);
        delivery.approve(TENANT,WT,task.id,new Approval(id(),preview.version(),preview.fingerprint(),true));
        var retry = claim();
        assertThat(((EnterpriseDispatch.Assignment)retry.payload()).ownerEmployeeId()).isEqualTo("E3");
        delivery.complete(TENANT,WT,sent(retry),false);
        var next = (WeTaskWorkspace.Claim)workspace.claim(TENANT,"Bearer " + TOKEN);
        assertThat(next.employeeId()).isEqualTo("E3");
        assertThat(((WeTaskQueue.Progress)next.fields()).action()).isEqualTo("CLAIM");
        assertThat(db.queryForObject("""
                select count(*) from team_wetask_work where tenant_id='auto' and target=? and state<>'DISCARDED'
                """,Integer.class,task.id)).isOne();
    }

    @Test void deadlineChangeBeforePickupUsesTheApprovedDateAndRetainsPendingWork() {
        var started = act(create(),"alice","CLAIM",null);
        var due = started.dueAt.plusSeconds(3600);
        Task extended;
        try (var ignored = ActorContext.bind("alice")) {
            var request = new Command("EXTEND",started.version,id(),true,"等待材料",null,null,null,null,
                    null,null,due,null,null,null,null);
            extended = tasks.act(TENANT,started.id,request).task();
        }
        act(extended,"host","APPROVE_EXTENSION",null);
        var job = claim();
        assertThat(((EnterpriseDispatch.Assignment)job.payload()).dueAt()).isEqualTo(due.toString());
        assertThat(claim()).isNull();
        delivery.complete(TENANT,WT,sent(job),false);
        var next = (WeTaskWorkspace.Claim)workspace.claim(TENANT,"Bearer " + TOKEN);
        assertThat(((WeTaskQueue.Progress)next.fields()).action()).isEqualTo("CLAIM");
    }

    @Test void aRevokedSessionOrProjectMembershipStopsQueuedDispatchAndReleasesWaitingProgress() {
        var started = act(create(),"alice","CLAIM",null);
        db.update("update user_account set session_version=session_version+1 where username='host'");
        assertThat(claim()).isNull();
        assertThat(preview(started).state()).isEqualTo("CANCELLED");
        assertThat(workspace.task(TENANT,started.id).state()).isEqualTo("CREATE_CANCELLED");
        assertThat(WeTaskQueue.pending(db,TENANT,started.id)).isFalse();
        var another = create();
        db.update("delete from team_project_member where tenant_id='auto' and project_id='managed' and username='alice'");
        assertThat(claim()).isNull();
        assertThat(preview(another).canSend()).isFalse();
    }

    @Test void missingMappingIsVisibleAndACancelledAssignmentCannotLeak() {
        var task = tasks.create(TENANT,assignment("managed","unmapped",true)).task();
        assertThat(preview(task).state()).isEqualTo("FAILED");
        assertThat(workspace.task(TENANT,task.id).state()).isEqualTo("CREATE_FAILED");
        assertThat(preview(task).reason()).contains("工号映射");
        assertThat(preview(task).canSend()).isFalse();
        var changed = act(task,"host","ASSIGN","alice");
        var started = act(changed,"alice","CLAIM",null);
        act(started,"host","CANCEL",null);
        assertThat(claim()).isNull();
        assertThat(WeTaskQueue.pending(db,TENANT,task.id)).isFalse();
    }
}
