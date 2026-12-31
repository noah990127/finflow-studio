package com.finflow.studio.teamops;

import com.finflow.studio.assistant.AgentCrewCatalog;
import com.finflow.studio.assistant.AgentCrewCatalog.Crew;
import com.finflow.studio.assistant.AgentCrewCatalog.Role;
import com.finflow.studio.assistant.AgentCrewRunController.Member;
import com.finflow.studio.assistant.AgentCrewRunController.Start;
import com.finflow.studio.assistant.AgentCrewRuns;
import com.finflow.studio.assistant.AssistantService;
import com.finflow.studio.assistant.CrewArtifacts;
import com.finflow.studio.assistant.CrewDeliveryCheck;
import com.finflow.studio.assistant.WeTaskCrewSessions.Reviewed;
import com.finflow.studio.assistant.CrewJobs;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.project.Project;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.worker.WorkerClient;

import java.io.ByteArrayOutputStream;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:crew-run;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/crew-run-storage","finflow.teamops.scan-start-ms=3600000",
        "finflow.crew.model-base-url=http://127.0.0.1:17493/v1","finflow.worker.base-url=http://127.0.0.1:1"})
class TeamAgentCrewRunTest extends TeamDatabaseTest {
    @Autowired AgentCrewCatalog catalog;
    @Autowired AgentCrewRuns runs;
    @Autowired FixedAccountService accounts;
    @Autowired ProjectService projects;
    @Autowired AssistantService assistant;
    @Autowired JdbcTemplate jdbc;
    @Autowired CrewJobs jobs;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    @Autowired TeamInbox inbox;
    @Autowired TeamEvidence evidence;
    @Autowired JsonMapper json;
    @MockitoSpyBean WorkerClient worker;

    private String key() { return UUID.randomUUID().toString(); }

    private Member member(String name) {
        var crew = catalog.save(new Crew(null, name, 0, List.of(new Role(name,"仅参考用户提供的文本"))));
        return new Member(crew.id(),crew.version());
    }

    private String session() {
        return assistant.createSession(projects.create("个人空间","").id(), "私有工作").id();
    }

    private AgentCrewRuns.Run start(String session, Start request) {
        return runs.submit(session,request.requestId(),request,null);
    }

    @Test void checkOwnershipAndRejectUnreviewedConfigurations() {
        try (var admin = ActorContext.bind("default")) {
            String other = accounts.accept(accounts.invite("u"+key(), false).token(),key());
            var session = session();
            var reviewer = member("复核");
            assertThatThrownBy(() -> start(session,new Start(List.of(reviewer,reviewer),"采购",key())))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> start(session,new Start(List.of(reviewer)," ",key())))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> start(session,new Start(List.of(reviewer),"A".repeat(12001),key())))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(runs.recent(session)).isEmpty();
            try (var user = ActorContext.bind(other)) {
                var privateSession = session();
                assertThatThrownBy(() -> runs.recent(session)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> start(privateSession,new Start(List.of(reviewer),"核对",key())))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(runs.recent(privateSession)).isEmpty();
            }
        }
    }

    @Test void newDelegationsWithoutATargetUseOnlyTheDedicatedPersonalSpace() {
        try (var admin = ActorContext.bind("default")) {
            String owner = accounts.accept(accounts.invite("u"+key(), false).token(),key());
            String tenant = org.create(new TeamOrgService.CreateTenant("委派组",key(),true)).id();
            org.member(tenant,new TeamOrgService.EditMember(owner,"小周","MEMBER","","",List.of(),"",true,List.of(),0,key(),true));
            String spaceId = null;
            for (String title : List.of("周报", "月报")) {
                var task = tasks.create(tenant,new TaskModels.Input(title,"汇总进度","","",null,List.of(),owner,
                        "default",List.of(),"P2",Instant.now().plusSeconds(86400),"含核对记录",null,null,key(),true)).task();
                try (var actor = ActorContext.bind(owner)) {
                    var manual = projects.create(spaceId == null ? "个人空间" : "最近的业务项目", "");
                    var opened = jobs.open(tenant,task.id,task.version,spaceId == null ? null : " ");
                    var project = projects.get(assistant.getSession(opened.sessionId()).projectId());
                    assertThat(project.personalSpace()).isTrue();
                    if (spaceId == null) spaceId = project.id();
                    assertThat(project.id()).isEqualTo(spaceId);
                    assertThat(projects.list()).filteredOn(Project::personalSpace).containsExactly(project);
                    assertThat(jobs.open(tenant,task.id,task.version,manual.id())).isEqualTo(opened);
                }
            }
        }
    }

    @Test void delegatedSessionIsPrivateBoundToOneTaskAndDoesNotClaimOnOfflineWorker() {
        try (var admin = ActorContext.bind("default")) {
            String owner = accounts.accept(accounts.invite("u"+key(), false).token(),key());
            String tenant = org.create(new TeamOrgService.CreateTenant("工作组",key(),true)).id();
            org.member(tenant,new TeamOrgService.EditMember(owner,"小周","MEMBER","","",List.of(),"",true,List.of(),0,key(),true));
            var task = tasks.create(tenant,new TaskModels.Input("周报","汇总本周进度","","",null,List.of(),owner,
                    "default",List.of(),"P2",java.time.Instant.now().plusSeconds(86400),"含核对记录",null,null,key(),true)).task();
            String foreign = projects.create("主管项目","").id();
            assertThatThrownBy(() -> jobs.lookup(tenant,task.id)).isInstanceOf(AccessDeniedException.class);
            try (var account = ActorContext.bind(owner)) {
                var reviewer = member("周报审核");
                var privateSession = session();
                var project = assistant.getSession(privateSession).projectId();
                assertThat(jobs.lookup(tenant,task.id).sessionId()).isEmpty();
                assertThatThrownBy(() -> jobs.open(tenant,task.id,task.version,foreign)).isInstanceOf(IllegalArgumentException.class);
                var opened = jobs.open(tenant,task.id,task.version,project);
                assertThat(assistant.getSession(opened.sessionId()).projectId()).isEqualTo(project);
                assertThat(projects.list()).noneMatch(Project::personalSpace);
                assertThat(jobs.open(tenant,task.id,task.version,null)).isEqualTo(opened);
                assertThat(assistant.listSessions()).extracting("id").contains(privateSession).doesNotContain(opened.sessionId());
                var target = new TeamCrewTasks.Target(tenant,task.id,task.version,"REVIEW");
                var request = new Start(List.of(reviewer),"准备报告",key(),new CrewJobs.Request(null,target));
                assertThatThrownBy(() -> start(privateSession,request)).isInstanceOf(AccessDeniedException.class);
                var forged = new TeamCrewTasks.Target(tenant,key(),task.version,"SUBMIT");
                assertThatThrownBy(() -> start(opened.sessionId(),new Start(List.of(reviewer),"准备报告",key(),
                        new CrewJobs.Request(null,forged)))).isInstanceOf(AccessDeniedException.class);
                var privateRevision = inbox.revision();
                var run = start(opened.sessionId(),request);
                await().pollInSameThread().until(() -> runs.get(opened.sessionId(),run.id()).status().equals("FAILED"));
                assertThat(jobs.lookup(tenant,task.id).latest().id()).isEqualTo(run.id());
                var current = tasks.detail(tenant,task.id).task();
                assertThat(current.version).isEqualTo(task.version);
                assertThat(current.status).isEqualTo("PENDING_CLAIM");
                var page = inbox.list("AI_ATTENTION",1,5);
                assertThat(page.revision()).isNotEqualTo(privateRevision);
                assertThat(page.counts()).containsEntry("AI_ATTENTION",1L).containsEntry("ALL",1L);
                assertThat(page.items()).extracting(TeamInbox.Item::delegation).containsExactly("FAILED");
                assertThatThrownBy(() -> jobs.dismiss(tenant,task.id,task.version,key())).isInstanceOf(IllegalStateException.class);

                // A changed task can no longer accept the old delegation, even for the same owner.
                var claimed = tasks.act(tenant,task.id,new TaskModels.Command("CLAIM",task.version,key(),true,"",null,
                        "自行认领","",null,"","",null,"",null,null,null)).task();
                assertThat(inbox.list("ALL",1,1).items().getFirst().delegation()).isEqualTo("STALE");
                assertThatThrownBy(() -> jobs.dismiss(tenant,task.id,task.version,run.id())).isInstanceOf(IllegalStateException.class);
                try (var outsider = ActorContext.bind("default")) {
                    assertThat(inbox.list("AI_ATTENTION",1,5).items()).noneMatch(row -> row.id().equals(task.id));
                    assertThatThrownBy(() -> jobs.dismiss(tenant,task.id,claimed.version,run.id()))
                            .isInstanceOf(AccessDeniedException.class);
                }
                var stale = inbox.revision();
                assertThat(jobs.dismiss(tenant,task.id,claimed.version,run.id()).latest().attentionDismissed()).isTrue();
                assertThat(inbox.revision()).isNotEqualTo(stale);
                assertThat(inbox.list("AI_ATTENTION",1,5).total()).isZero();
                assertThat(inbox.list("ALL",1,1).total()).isEqualTo(1);
                assertThat(tasks.detail(tenant,task.id).task().version).isEqualTo(claimed.version);
            }
        }
    }

    @Test void upgradeRecoversOnlyTheLatestPrivateHandoffAcrossBatches() {
        try (var admin = ActorContext.bind("default")) {
            var owner = accounts.accept(accounts.invite("u"+key(),false).token(),key());
            var tenant = org.create(new TeamOrgService.CreateTenant("历史委派",key(),true)).id();
            org.member(tenant,new TeamOrgService.EditMember(owner,"小周","MEMBER","","",List.of(),"",true,List.of(),0,key(),true));
            var task = tasks.create(tenant,new TaskModels.Input("月报","核对","","",null,List.of(),owner,
                    "default",List.of(),"P2",Instant.now().plusSeconds(86400),"核对依据",null,null,key(),true)).task();
            try (var user = ActorContext.bind(owner)) {
                var session = jobs.open(tenant,task.id,task.version,null).sessionId();
                var personal = session();
                var time = Instant.now().minusSeconds(60);
                var output = new CrewArtifacts.Output(key(),key(),1,key(),"报告.docx");
                // A corrupt old payload must not prevent the next batch or expose an unrelated session.
                for (int i=0;i<=35;i++) {
                    var target = new TeamCrewTasks.Target(tenant,task.id,task.version,i==34?"SUBMIT":"REVIEW");
                    var work = new CrewJobs.Work(null,target,"已保存",List.of(),output,false,"私有资料","要求");
                    jdbc.update("""
                            insert into assistant_crew_run(id,session_id,owner_id,request_id,request_hash,name,title,
                            members_json,crew_json,input_text,outputs_json,completed,total,status,created_at,work_json)
                            values(?,?,?,?,'hash','成员','月报','[]','{}','','[]',1,1,'SUCCEEDED',?,?)
                            """, key(),i==35?personal:session,owner,key(),Timestamp.from(time.plusSeconds(i)),
                            i==0?"{":json.writeValueAsString(work));
                }
                ReflectionTestUtils.invokeMethod(jobs,"indexExistingDelegations");
                assertThat(jdbc.queryForObject("select count(*) from assistant_crew_run where owner_id=? and target_version is not null",
                        Integer.class,owner)).isEqualTo(34);
                assertThat(inbox.list("AI_ATTENTION",1,5).items()).extracting(TeamInbox.Item::delegation)
                        .containsExactly("SUBMIT_FAILED");
                var latest = jobs.lookup(tenant,task.id).latest();
                assertThat(latest.submitFailed()).isTrue();
                jobs.dismiss(tenant,task.id,task.version,latest.id());
                ReflectionTestUtils.invokeMethod(jobs,"indexExistingDelegations");
                assertThat(inbox.list("AI_ATTENTION",1,5).total()).isZero();
                assertThat(tasks.detail(tenant,task.id).task().version).isEqualTo(task.version);
            }
        }
    }

    @Test void invalidToolResponseIsNotExecutedRetriedOrIncludedInTheError() {
        doReturn(Map.of("baseUrl","http://127.0.0.1:17493/v1","executor","direct-api-v2","tools",List.of()))
                .when(worker).fixedWorkModel(eq("snapshot"),any(),any());
        doReturn(Map.of("content","<tool>私人原文</tool>")).when(worker).fixedWorkModelStreaming(any(),any());
        try (var admin = ActorContext.bind("default")) {
            var session = session();
            var run = start(session,new Start(List.of(member("核算员")),"整理表格",key(),
                    new CrewJobs.Request(null,null)));
            await().pollInSameThread().until(() -> !runs.get(session,run.id()).status().equals("RUNNING"));
            var failed = runs.get(session,run.id());
            assertThat(failed.status()).isEqualTo("FAILED");
            assertThat(failed.error()).contains("工具请求无效").doesNotContain("私人原文");
            assertThat(failed.work().output()).isNull();
            assertThat(failed.outputs()).isEmpty();
            verify(worker).fixedWorkModelStreaming(any(),any());
        }
    }

    @ParameterizedTest
    @ValueSource(strings={"预计节约 8万元","实际30万元，预算20万元","预算30万元，实际待核实","实际20万元[依据2]"})
    void ownerMustResolveDeliveryProblemsBeforeSending(String sentence) throws Exception {
        doReturn(Map.of("baseUrl","http://127.0.0.1:17493/v1","executor","direct-api-v2","tools",List.of()))
                .when(worker).fixedWorkModel(eq("snapshot"),any(),any());
        doReturn(Map.of("content",sentence)).when(worker).fixedWorkModelStreaming(any(),any());
        try (var doc = new XWPFDocument(); var bytes = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText(sentence);
            doc.write(bytes);
            doReturn(new WorkerClient.DeliverableArtifact(bytes.toByteArray(),Map.of()))
                    .when(worker).generateDeliverableArtifact(eq("docx"),any());
        }
        try (var admin = ActorContext.bind("default")) {
            var owner = accounts.accept(accounts.invite("u"+key(),false).token(),key());
            var tenant = org.create(new TeamOrgService.CreateTenant("核对组",key(),true)).id();
            org.member(tenant,new TeamOrgService.EditMember(owner,"小周","MEMBER","","",List.of(),"",true,List.of(),0,key(),true));
            var task = tasks.create(tenant,new TaskModels.Input("月报","计算费用","","",null,List.of(),owner,
                    "default",List.of(),"P2",Instant.now().plusSeconds(86400),"注明单位",null,null,key(),true)).task();
            try (var user = ActorContext.bind(owner)) {
                var session = jobs.open(tenant,task.id,task.version,null).sessionId();
                var target = new TeamCrewTasks.Target(tenant,task.id,task.version,"SUBMIT");
                var run = start(session,new Start(List.of(member("主笔")),"整理月报，预算30万元，实际20万元",key(),new CrewJobs.Request(null,target)));
                await().pollInSameThread().until(() -> !runs.get(session,run.id()).status().equals("RUNNING"));
                var saved = runs.get(session,run.id());
                assertThat(saved.status()).isEqualTo("SUCCEEDED");
                assertThat(saved.work().submitted()).isFalse();
                var output=saved.work().output();
                var selection=new TaskModels.OutputSelection(output.projectId(),output.resourceId(),output.version(),output.checksum(),true);
                var bypass=new TaskModels.Command("SUBMIT",saved.work().target().version(),key(),true,"",null,
                        "绕开协作窗口","",null, "", "",null,"",null,null,null,selection);
                assertThat(evidence.outputs(tenant,task.id,output.projectId(),"",1).items()).isEmpty();
                assertThatThrownBy(()->tasks.act(tenant,task.id,bypass)).isInstanceOf(AccessDeniedException.class);
                var check=saved.work().deliveryCheck();
                assertThat(check.issues()).hasSize(1);
                assertThat(saved.work().log().getLast()).contains("自动提交已暂停");
                assertThatThrownBy(()->runs.deliver(session,run.id())).isInstanceOf(IllegalStateException.class);
                assertThat(jdbc.queryForObject("select work_json from assistant_crew_run where id=?",String.class,run.id()))
                        .doesNotContain("\"output\":");
                assertThat(inbox.list("AI_ATTENTION",1,2).items().getFirst().delegation()).isEqualTo("REVIEW");
                assertThat(tasks.detail(tenant,task.id).task().status).isEqualTo("IN_PROGRESS");
                String note="已按采购对账单第七行确认节约八万元";
                if (!sentence.contains("8万元")) {
                    assertThat(check.state()).isEqualTo(CrewDeliveryCheck.State.BLOCKED);
                    assertThatThrownBy(()->runs.verifyDelivery(session,run.id(),check.files(),note))
                            .isInstanceOf(IllegalStateException.class);
                    assertThat(tasks.detail(tenant,task.id).task().status).isEqualTo("IN_PROGRESS");
                    return;
                }
                assertThat(check.state()).isEqualTo(CrewDeliveryCheck.State.CHECK);
                var file=check.files().getFirst();
                var newer=new Reviewed(file.resourceId(),file.version()+1,file.checksum());
                assertThatThrownBy(()->runs.verifyDelivery(session,run.id(),List.of(newer),note))
                        .isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(()->runs.verifyDelivery(session,run.id(),check.files(),"好"))
                        .isInstanceOf(IllegalArgumentException.class);
                try (var other=ActorContext.bind("default")) {
                    assertThatThrownBy(()->runs.verifyDelivery(session,run.id(),check.files(),note))
                            .isInstanceOf(AccessDeniedException.class);
                }
                var checked=runs.verifyDelivery(session,run.id(),check.files(),note).work().deliveryCheck();
                assertThat(checked.state()).isEqualTo(CrewDeliveryCheck.State.VERIFIED);
                assertThat(evidence.outputs(tenant,task.id,output.projectId(),"",1).items()).isEmpty();
                assertThatThrownBy(()->tasks.act(tenant,task.id,bypass)).isInstanceOf(AccessDeniedException.class);
                assertThat(checked.note()).isEqualTo(note);
                assertThat(runs.verifyDelivery(session,run.id(),check.files(),note).work().deliveryCheck()).isEqualTo(checked);
                assertThatThrownBy(()->runs.verifyDelivery(session,run.id(),check.files(),"另一份不一致的确认记录"))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(tasks.detail(tenant,task.id).task().status).isEqualTo("IN_PROGRESS");
                runs.deliver(session,run.id());
                assertThat(tasks.detail(tenant,task.id).task().status).isEqualTo("SUBMITTED");
                assertThat(tasks.detail(tenant,task.id).history().toString()).doesNotContain(note);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"REVIEW","SUBMIT"})
    void modelStepsAndRenderRetryPreserveHumanProgressAndStaleClock(String mode) throws Exception {
        // Deliberately fail rendering after both model roles complete. Only the external worker is stubbed.
        doReturn(Map.of("baseUrl","http://127.0.0.1:17493/v1","executor","direct-api-v2","tools",List.of()))
                .when(worker).fixedWorkModel(eq("snapshot"),any(),any());
        doReturn(Map.of("content","核对完成"),Map.of("content","核对记录"))
                .when(worker).fixedWorkModelStreaming(any(),any());
        try (var doc = new XWPFDocument(); var bytes = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText("核对记录");
            doc.write(bytes);
            doThrow(new IllegalStateException("render failed"))
                    .doReturn(new WorkerClient.DeliverableArtifact(bytes.toByteArray(),Map.of()))
                    .when(worker).generateDeliverableArtifact(eq("docx"),any());
        }
        try (var admin = ActorContext.bind("default")) {
            var owner = accounts.accept(accounts.invite("u"+key(),false).token(),key());
            var tenant = org.create(new TeamOrgService.CreateTenant("交付组",key(),true)).id();
            org.member(tenant,new TeamOrgService.EditMember(owner,"小周","MEMBER","","",List.of(),"",true,List.of(),0,key(),true));
            var task = tasks.create(tenant,new TaskModels.Input("月报","统计销售数据","","",null,List.of(),owner,
                    "default",List.of(),"P2",Instant.now().plusSeconds(86400),"含核对记录",null,null,key(),true)).task();
            try (var user = ActorContext.bind(owner)) {
                var claimed = tasks.act(tenant,task.id,new TaskModels.Command("CLAIM",task.version,key(),true,"",null,
                        "已认领","",null,"","",null,"",null,null,null)).task();
                tasks.act(tenant,task.id,new TaskModels.Command("PROGRESS",claimed.version,key(),true,"",12,
                        "已收集部分数据","继续核对",null,"","",null,"",null,null,null));
                jdbc.update("update team_task set updated_at=? where tenant_id=? and id=?",
                        Timestamp.from(Instant.now().minus(15,ChronoUnit.DAYS)),tenant,task.id);
                var before = tasks.detail(tenant,task.id);
                assertThat(before.task().risks).contains("STALE");
                var target = new TeamCrewTasks.Target(tenant,task.id,before.task().version,mode);
                var session = jobs.open(tenant,task.id,target.version(),null).sessionId();
                var run = start(session,new Start(List.of(member("分析"),member("主笔")),"整理月报",key(),
                        new CrewJobs.Request(null,target)));
                await().pollInSameThread().until(() -> runs.get(session,run.id()).status().equals("FAILED"));
                var failed = runs.get(session,run.id());
                assertThat(failed.completed()).isEqualTo(2);
                assertThat(failed.work().output()).isNull();
                assertThat(failed.work().target()).isEqualTo(target);
                assertThat(tasks.detail(tenant,task.id)).usingRecursiveComparison().isEqualTo(before);

                assertThat(inbox.list("AI_ATTENTION",1,2).items().getFirst().delegation()).isEqualTo("FAILED");
                jobs.dismiss(tenant,task.id,target.version(),run.id());
                assertThat(inbox.list("AI_ATTENTION",1,2).total()).isZero();
                var retry = runs.submit(session,key(),null,run.id());
                await().pollInSameThread().until(() -> runs.get(session,retry.id()).status().equals("SUCCEEDED"));
                var ready = runs.get(session,retry.id());
                assertThat(ready.work().output()).isNotNull();
                assertThat(ready.work().submitted()).isEqualTo("SUBMIT".equals(mode));
                if ("REVIEW".equals(mode)) {
                    assertThat(tasks.detail(tenant,task.id)).usingRecursiveComparison().isEqualTo(before);
                    var pending = inbox.list("AI_ATTENTION",1,2);
                    assertThat(pending.items()).extracting(TeamInbox.Item::delegation).containsExactly("REVIEW");
                    assertThat(pending.counts().get("ALL")).isEqualTo(1L);
                    assertThatThrownBy(() -> jobs.dismiss(tenant,task.id,target.version(),run.id()))
                            .isInstanceOf(IllegalStateException.class);
                    runs.deliver(session,retry.id());
                }
                assertThat(inbox.list("AI_ATTENTION",1,2).total()).isZero();
                var after = tasks.detail(tenant,task.id);
                assertThat(after.task().status).isEqualTo("SUBMITTED");
                assertThat(after.task().progress).isEqualTo(12);
                assertThat(after.task().version).isEqualTo(target.version()+1);
                assertThat(after.history()).hasSize(before.history().size()+1);
                assertThat(after.history().getFirst().attachment()).isNotNull();
            }
        }
    }

    @Test void failureIsPrivateRecoverableAndIdempotent() {
        try (var admin = ActorContext.bind("default")) {
            var session = session();
            var a = member("检查");
            var b = member("整理");
            var request = new Start(List.of(a,b),"整理清单",key());
            var run = start(session,request);
            await().pollInSameThread().until(() -> runs.get(session,run.id()).status().equals("FAILED"));
            var failed = runs.get(session,run.id());
            assertThat(failed.error()).contains("Worker").doesNotContain("127.0.0.1");
            assertThat(failed.outputs()).isEmpty();
            assertThat(failed.name()).isEqualTo("检查 → 整理");
            assertThat(start(session,request).id()).isEqualTo(run.id());
            assertThatThrownBy(() -> start(session,new Start(List.of(b,a),"整理清单",request.requestId())))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(runs.recent(session)).hasSize(1);
            assertThat(jdbc.queryForObject("select count(*) from assistant_message where session_id=?",Integer.class,session)).isZero();
            var elsewhere = session();
            assertThatThrownBy(() -> runs.get(elsewhere,run.id())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> runs.cancel(elsewhere,run.id())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> runs.delete(elsewhere,run.id())).isInstanceOf(IllegalStateException.class);

            // A completed checkpoint survives restart. A new request resumes only the remaining member.
            jdbc.update("update assistant_crew_run set status='RUNNING',completed=1,outputs_json=? where id=?",
                    "[\"已核对\"]",run.id());
            assertThatThrownBy(() -> runs.delete(session,run.id())).isInstanceOf(IllegalStateException.class);
            jdbc.update("update assistant_crew_run set status='FAILED' where id=?",run.id());
            var retry = runs.submit(session,key(),null,run.id());
            assertThat(retry.id()).isNotEqualTo(run.id());
            assertThat(retry.outputs()).containsExactly("已核对");
            await().pollInSameThread().until(() -> runs.get(session,retry.id()).status().equals("FAILED"));
            catalog.delete(b.id(),b.version());
            assertThatThrownBy(() -> runs.submit(session,key(),null,run.id())).isInstanceOf(IllegalStateException.class);
            assertThat(runs.get(session,run.id()).crew().roles().getLast().name()).isEqualTo("整理");
            jdbc.update("update assistant_crew_run set status='RUNNING' where id=?",retry.id());
            assertThat(runs.cancel(session,retry.id()).status()).isEqualTo("CANCELED");
            assertThatThrownBy(() -> runs.submit(session,key(),null,retry.id())).isInstanceOf(IllegalStateException.class);
            runs.delete(session,run.id());
            assertThat(runs.recent(session)).extracting("id").containsExactly(retry.id());
        }
    }
}
