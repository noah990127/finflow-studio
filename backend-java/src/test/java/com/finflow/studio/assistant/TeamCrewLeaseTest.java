package com.finflow.studio.assistant;

import com.finflow.studio.assistant.AgentCrewRunController.Member;
import com.finflow.studio.assistant.AgentCrewRunController.Start;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.auth.RateLimitException;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.teamops.TaskModels;
import com.finflow.studio.teamops.TaskService;
import com.finflow.studio.teamops.TeamCrewTasks;
import com.finflow.studio.teamops.TeamDatabaseTest;
import com.finflow.studio.teamops.TeamOrgService;
import com.finflow.studio.worker.WorkerClient;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Two independent Spring executors share SQL and storage. Only the remote worker is controlled. */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:crew-leases;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/crew-leases","finflow.storage.provider=local",
        "finflow.teamops.scan-start-ms=3600000","finflow.limits.enabled=true","finflow.limits.concurrent-per-kind=1",
        "finflow.crew.model-base-url=http://127.0.0.1:17493/v1","finflow.worker.base-url=http://127.0.0.1:1"})
class TeamCrewLeaseTest extends TeamDatabaseTest {
    @Autowired ConfigurableApplicationContext app;
    @Autowired AgentCrewRuns runs;
    @Autowired CrewLeases leases;
    @Autowired AgentCrewCatalog members;
    @Autowired AssistantService assistant;
    @Autowired ProjectService projects;
    @Autowired FixedAccountService accounts;
    @Autowired CrewJobs jobs;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    @Autowired JdbcTemplate db;
    @MockitoSpyBean WorkerClient worker;

    private static String key() { return UUID.randomUUID().toString(); }
    private String user() { return accounts.accept(accounts.invite("u"+key(),false).token(),key()); }
    private String session() { return assistant.createSession(projects.create("个人空间","").id(),"工作").id(); }
    private Member member() {
        var name = "核对" + key().substring(0,8);
        var crew = members.save(new AgentCrewCatalog.Crew(null,name,0,
                List.of(new AgentCrewCatalog.Role(name,"仅参考提供的资料"))));
        return new Member(crew.id(),crew.version());
    }
    private int charges(String actor) {
        return db.queryForObject("select usage_count from user_account where username=?",Integer.class,actor);
    }
    private AnnotationConfigApplicationContext peer() {
        var peer = new AnnotationConfigApplicationContext();
        peer.setParent(app);
        peer.setEnvironment(app.getEnvironment());
        peer.register(CrewLeases.class,CrewWorkExecutor.class,AgentCrewRuns.class);
        peer.refresh();
        return peer;
    }
    @BeforeEach void model() {
        doReturn(Map.of("baseUrl","http://127.0.0.1:17493/v1","executor","direct-api-v2","tools",List.of()))
                .when(worker).fixedWorkModel(eq("snapshot"),any(),any());
    }

    // An already dispatched model/render operation may return despite cancellation.
    private static final class Late implements AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        volatile Thread thread;
        void hold() {
            thread = Thread.currentThread();
            entered.countDown();
            while (true) {
                try {
                    if (release.await(45,TimeUnit.SECONDS)) return;
                    throw new AssertionError("timeout");
                } catch (InterruptedException ignored) { /* transport did not stop */ }
            }
        }
        void started() throws Exception { assertThat(entered.await(15,TimeUnit.SECONDS)).isTrue(); }
        @Override public void close() throws Exception {
            release.countDown();
            if (thread!=null) {
                thread.join(15000);
                assertThat(thread.isAlive()).isFalse();
            }
        }
    }

    @Test void peerStartupAndShutdownPreserveLiveLeasesAndRemoteCancellationFencesLateReply() throws Exception {
        try (var admin=ActorContext.bind("default")) {
            var actor=user();
            try (var account=ActorContext.bind(actor)) {
                var session=session();
                var start=new Start(List.of(member()),"审核",key());
                String id;
                try (var late=new Late()) {
                    doAnswer(i->{late.hold(); return Map.of("content","过期结果");})
                            .when(worker).fixedWorkModelStreaming(any(),any());
                    id=runs.submit(session,start.requestId(),start,null).id();
                    late.started();
                    try (var other=peer()) {
                        var second=other.getBean(CrewLeases.class);
                        assertThat(second.node()).isNotEqualTo(leases.node());
                        assertThat(second.renew(id)).isFalse();
                        assertThatThrownBy(()->second.admit(id,actor)).isInstanceOf(CancellationException.class);
                        assertThat(charges(actor)).isOne();
                        assertThat(other.getBean(AgentCrewRuns.class).submit(session,start.requestId(),start,null).id()).isEqualTo(id);
                    }
                    assertThat(runs.get(session,id).status()).isEqualTo("RUNNING");
                    db.update("update assistant_crew_run set lease_until=current_timestamp + interval '45' second where id=?",id);
                    await().atMost(30,TimeUnit.SECONDS).until(()->db.queryForObject("""
                            select lease_until>current_timestamp + interval '60' second from assistant_crew_run where id=?
                            """,Boolean.class,id));
                    try (var other=peer()) {
                        assertThat(other.getBean(AgentCrewRuns.class).cancel(session,id).status()).isEqualTo("CANCELED");
                    }
                    assertThat(leases.renew(id)).isFalse();
                }
                var canceled=runs.get(session,id);
                assertThat(canceled.status()).isEqualTo("CANCELED");
                assertThat(canceled.outputs()).isEmpty();
                assertThat(charges(actor)).isOne();
            }
        }
    }

    @Test void twoConcurrentOwnersCompeteForOneSharedSlot() throws Exception {
        try (var admin=ActorContext.bind("default"); var other=peer(); var late=new Late();
             var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            doAnswer(i->{late.hold(); return Map.of("content","完成");})
                    .when(worker).fixedWorkModelStreaming(any(),any());
            var barrier=new CyclicBarrier(2);
            String a=user(), b=user();
            var first=pool.submit(compete(a,runs,barrier));
            var second=pool.submit(compete(b,other.getBean(AgentCrewRuns.class),barrier));
            var admitted=List.of(first.get(30,TimeUnit.SECONDS),second.get(30,TimeUnit.SECONDS));
            assertThat(admitted).containsExactlyInAnyOrder(true,false);
            late.started();
            assertThat(charges(a)+charges(b)).isOne();
        }
    }

    private Callable<Boolean> compete(String actor,AgentCrewRuns node,CyclicBarrier barrier) {
        return () -> {
            try (var account=ActorContext.bind(actor)) {
                var start=new Start(List.of(member()),"整理",key());
                var session=session();
                barrier.await(15,TimeUnit.SECONDS);
                try { node.submit(session,start.requestId(),start,null); return true; }
                catch (RateLimitException full) { return false; }
            }
        };
    }

    @Test void expiryRequiresManualResumeAndANewRequestCannotForkTheOldCheckpoint() throws Exception {
        try (var admin=ActorContext.bind("default"); var other=peer()) {
            var actor=user();
            try (var account=ActorContext.bind(actor)) {
                var second=other.getBean(AgentCrewRuns.class);
                var session=session();
                var start=new Start(List.of(member(),member()),"核对",key());
                String id;
                try (var late=new Late()) {
                    doReturn(Map.of("content","已保存"))
                            .doAnswer(i->{late.hold(); return Map.of("content","迟到结果");})
                            .doReturn(Map.of("content","确认后继续"))
                            .when(worker).fixedWorkModelStreaming(any(),any());
                    id=runs.submit(session,start.requestId(),start,null).id();
                    late.started();
                    db.update("update assistant_crew_run set lease_until=current_timestamp - interval '1' second where id=?",id);
                    other.getBean(CrewLeases.class).expire();
                    assertThat(second.get(session,id).status()).isEqualTo("FAILED");
                    assertThat(second.recent(session)).hasSize(1);
                    assertThat(charges(actor)).isEqualTo(2);
                    var retry=second.submit(session,key(),null,id);
                    await().pollInSameThread().atMost(20,TimeUnit.SECONDS)
                            .until(()->second.get(session,retry.id()).status().equals("SUCCEEDED"));
                    assertThat(second.get(session,retry.id()).outputs()).containsExactly("已保存","确认后继续");
                    assertThatThrownBy(()->runs.submit(session,key(),null,id)).hasMessageContaining("已经继续");
                }
                assertThat(runs.get(session,id).outputs()).containsExactly("已保存");
                // Includes the unresolved second call. Only explicit continuation could admit its replacement.
                assertThat(charges(actor)).isEqualTo(3);
            }
        }
    }

    @Test void dailyTimeoutKeepsEvidenceAndWaitsForAnExplicitResume() throws Exception {
        try (var doc=new XWPFDocument(); var bytes=new ByteArrayOutputStream(); var admin=ActorContext.bind("default")) {
            doc.createParagraph().createRun().setText("复核结果");
            doc.write(bytes);
            var actor=user();
            try (var account=ActorContext.bind(actor)) {
                var project=projects.create("核对重试","").id();
                var session=assistant.createSession(project,"周报").id();
                var members=List.of(new Member("daily-evidence",1),new Member("daily-draft",1));
                var input=new Start(members,"本周工作",key(),new CrewJobs.Request(null,null));
                var requests=new AtomicInteger();
                doAnswer(i->switch(requests.incrementAndGet()) {
                    case 1 -> Map.of("content","已提取的依据");
                    case 2 -> throw new WorkerClient.InferenceTimeout("first_token");
                    default -> Map.of("content","复核结果");
                }).when(worker).fixedWorkModelStreaming(any(),any());
                doReturn(new WorkerClient.DeliverableArtifact(bytes.toByteArray(),Map.of())).when(worker)
                        .generateDeliverableArtifact(eq("docx"),any());
                var id=runs.submit(session,input.requestId(),input,null).id();
                await().pollInSameThread().atMost(java.time.Duration.ofSeconds(25)).until(()->!"RUNNING".equals(runs.get(session,id).status()));
                var failed=runs.get(session,id);
                assertThat(failed.status()).isEqualTo("FAILED");
                assertThat(failed.error()).contains("首次输出超时","断点重试");
                assertThat(failed.outputs()).containsExactly("已提取的依据");
                assertThat(requests).hasValue(2);
                var next=runs.submit(session,key(),null,id).id();
                await().pollInSameThread().atMost(java.time.Duration.ofSeconds(25)).until(()->!"RUNNING".equals(runs.get(session,next).status()));
                var done=runs.get(session,next);
                assertThat(done.status()).describedAs(done.error()).isEqualTo("SUCCEEDED");
                assertThat(done.outputs()).containsExactly("已提取的依据","复核结果");
                assertThat(requests).hasValue(3);
            }
        }
    }

    @Test void pendingDraftIsPrivateCancelableAndChecksTheOriginalVersionOnAnotherNode() {
        try (var root=ActorContext.bind("default"); var second=peer()) {
            var actor=user();
            var stranger=user();
            var daily=app.getBean(DailyWork.class);
            try (var mine=ActorContext.bind(actor)) {
                String project=projects.create("异步资料","").id(), file=key(), version=key();
                db.update("""
                    insert into file_resource(id,project_id,name,media_type,status,current_version,created_at,updated_at)
                    values(?,?,'报告.txt','text/plain','PROCESSING',1,current_timestamp,current_timestamp)
                    """,file,project);
                db.update("""
                    insert into file_version(id,resource_id,version_number,original_name,media_type,storage_path,
                    size_bytes,checksum,parse_status,created_at)
                    values(?,?,1,'报告.txt','text/plain','unused',8,'sha256:unused','QUEUED',current_timestamp)
                    """,version,file);
                var session=assistant.createSession(project,"私人资料").id();
                var input=new Start(List.of(new Member("daily-evidence",1),new Member("daily-draft",1)),
                        "仅核对已选择的文件",key(),new CrewJobs.Request(new CrewArtifacts.Source(file,1),null));
                var first=runs.submit(session,input.requestId(),input,null);
                assertThat(first.status()).isEqualTo("RUNNING");
                assertThat(first.work().phase()).contains("后台解析资料");
                assertThat(runs.submit(session,input.requestId(),input,null).id()).isEqualTo(first.id());
                assertThat(daily.attention().getBody().running()).isTrue();
                assertThat(daily.attention().getBody().active()).extracting(DailyWork.Result::id).containsExactly(first.id());
                daily.seen(first.id());
                assertThat(daily.attention().getBody().active()).extracting(DailyWork.Result::status).containsExactly("RUNNING");
                assertThat(daily.attention().getBody().results()).isEmpty();
                var node=second.getBean(AgentCrewRuns.class);
                assertThat(node.cancel(session,first.id()).status()).isEqualTo("CANCELED");
                var next=new Start(input.members(),input.input(),key(),input.work());
                var run=runs.submit(session,next.requestId(),next,null);
                db.update("update file_resource set current_version=2 where id=?",file);
                db.update("update assistant_crew_run set daily_due=current_timestamp where id=?",run.id());
                node.startReadyDrafts();
                assertThat(runs.get(session,run.id()).status()).isEqualTo("FAILED");
                assertThat(daily.attention().getBody().active()).isEmpty();
                assertThat(daily.attention().getBody().results()).extracting(DailyWork.Result::id).containsExactly(run.id());
                try (var account=ActorContext.bind(stranger)) {
                    assertThat(daily.attention().getBody().results()).isEmpty();
                    daily.seen(run.id());
                }
                assertThat(daily.attention().getBody().results()).hasSize(1);
                daily.seen(run.id());
                assertThat(daily.attention().getBody().results()).isEmpty();
                assertThat(charges(actor)).isZero();
            }
        }
    }

    @Test void queuedDailyDraftSurvivesCapacityPressureAndHasOneOwner() throws Exception {
        try (var root=ActorContext.bind("default"); var second=peer(); var pool=Executors.newVirtualThreadPerTaskExecutor();
             var doc=new XWPFDocument(); var bytes=new ByteArrayOutputStream(); var mine=ActorContext.bind(user())) {
            var pending=session();
            String id;
            var calls=new AtomicInteger();
            try(var late=new Late()){
                var occupied=session();
                var other=new Start(List.of(member()),"正在处理另一项",key());
                doAnswer(i->{
                    if(calls.incrementAndGet()==1) late.hold();
                    return Map.of("content","核实完毕");
                }).when(worker).fixedWorkModelStreaming(any(),any());
                var held=runs.submit(occupied,other.requestId(),other,null);
                late.started();
                var start=new Start(List.of(new Member("daily-evidence",1),new Member("daily-draft",1)),
                        "第二项",key(),new CrewJobs.Request(null,null));
                var draft=runs.submit(pending,start.requestId(),start,null);
                id=draft.id();
                assertThat(draft.work().phase()).contains("等待空闲");
                doc.createParagraph().createRun().setText("核实完毕");
                doc.write(bytes);
                doReturn(new WorkerClient.DeliverableArtifact(bytes.toByteArray(),Map.of())).when(worker)
                        .generateDeliverableArtifact(eq("docx"),any());
                runs.cancel(occupied,held.id());
            }
            db.update("update assistant_crew_run set daily_due=current_timestamp where id=?",id);
            var a=pool.submit(runs::startReadyDrafts);
            var b=pool.submit(second.getBean(AgentCrewRuns.class)::startReadyDrafts);
            a.get(20,TimeUnit.SECONDS);
            b.get(20,TimeUnit.SECONDS);
            await().pollInSameThread().atMost(20,TimeUnit.SECONDS).until(()->!"RUNNING".equals(runs.get(pending,id).status()));
            var result=runs.get(pending,id);
            assertThat(result.status()).describedAs(result.error()).isEqualTo("SUCCEEDED");
            assertThat(calls).hasValue(3);
        }
    }

    @Test void dailyWritingHasFourPersistedStagesAndOwnerOnlyHistory() throws Exception {
        try (var doc=new XWPFDocument(); var bytes=new ByteArrayOutputStream(); var admin=ActorContext.bind("default")) {
            doc.createParagraph().createRun().setText("起草结果");
            doc.write(bytes);
            var actor=user();
            var other=user();
            try (var account=ActorContext.bind(actor)) {
                var project=projects.create("日常资料","").id();
                var session=assistant.createSession(project,"写周报").id();
                var daily=app.getBean(DailyWork.class);
                var selected=List.of("daily-evidence","daily-draft","daily-check","daily-revise")
                        .stream().map(s->new Member(s,1)).toList();
                var work=new CrewJobs.Request(null,null);
                assertThatThrownBy(()->new Start(selected,"错误文件",key(),work,List.of("docx","docx")))
                        .isInstanceOf(IllegalArgumentException.class);
                var normal=new Start(List.of(member()),"非场景用例",key(),work,List.of("xlsx"));
                assertThatThrownBy(()->runs.submit(session,normal.requestId(),normal,null))
                        .isInstanceOf(IllegalArgumentException.class);
                var invalid=new Start(selected.subList(1,4),"坏顺序",key(),work);
                assertThatThrownBy(()->runs.submit(session,invalid.requestId(),invalid,null))
                        .isInstanceOf(IllegalArgumentException.class);
                var input=new Start(selected,"本周工作，独立核查后修订。请精简至一百字。",key(),work,List.of("docx"));
                AtomicInteger stages=new AtomicInteger();
                AtomicBoolean truncated=new AtomicBoolean();
                AtomicBoolean echoed=new AtomicBoolean();
                doAnswer(i->{
                    var prompt=i.getArgument(0,Map.class).get("prompt").toString();
                    assertThat(prompt).doesNotContain("<tool>","sum 合计");
                    if(stages.get()==0) assertThat(prompt).contains("保留出处");
                    if(stages.get()==1 && truncated.compareAndSet(false,true)) throw new WorkerClient.OutputLimit();
                    if(stages.get()==3 && echoed.compareAndSet(false,true)) return Map.of("content","请精简至一百字。");
                    return Map.of("content","起草结果"+stages.incrementAndGet());
                }).when(worker).fixedWorkModelStreaming(any(),any());
                doReturn(new WorkerClient.DeliverableArtifact(bytes.toByteArray(),Map.of())).when(worker)
                        .generateDeliverableArtifact(eq("docx"),any());
                var id=runs.submit(session,input.requestId(),input,null).id();
                await().pollInSameThread().atMost(java.time.Duration.ofSeconds(25)).until(()->!"RUNNING".equals(runs.get(session,id).status()));
                var done=runs.get(session,id);
                assertThat(done.status()).describedAs(done.error()).isEqualTo("SUCCEEDED");
                assertThat(done.dailyFormats()).containsExactly("docx");
                assertThat(done.outputs()).containsExactly("起草结果1","起草结果2","起草结果3","起草结果4");
                assertThat(truncated).isTrue();
                assertThat(echoed).isTrue();
                assertThat(done.work().log()).anyMatch(entry->entry.contains("丢弃本次终稿"));
                assertThat(done.work().log()).anyMatch(entry->entry.contains("丢弃残稿"));
                assertThat(done.work().submitted()).isFalse();
                assertThat(done.work().artifacts()).hasSize(1);
                assertThat(runs.submit(session,input.requestId(),input,null).id()).isEqualTo(id);
                assertThat(daily.history(project).getBody()).extracting(DailyWork.Item::id).containsExactly(id);
                try(var someone=ActorContext.bind(other)){
                    assertThat(daily.history(project).getBody()).isEmpty();
                    assertThatThrownBy(()->runs.get(session,id)).isInstanceOf(com.finflow.studio.auth.AccessDeniedException.class);
                }
            }
        }
    }

    @Test void expiredRenderCannotSubmitLateOrForkAResumedCheckpoint() throws Exception {
        try (var doc=new XWPFDocument(); var bytes=new ByteArrayOutputStream(); var admin=ActorContext.bind("default")) {
            doc.createParagraph().createRun().setText("审核记录");
            doc.write(bytes);
            var actor=user();
            var tenant=org.create(new TeamOrgService.CreateTenant("测试组",key(),true)).id();
            org.member(tenant,new TeamOrgService.EditMember(actor,"小周","MEMBER","","",List.of(),"",true,List.of(),0,key(),true));
            var task=tasks.create(tenant,new TaskModels.Input("汇报","整理验收材料","","",null,List.of(),actor,
                    "default",List.of(),"P2",Instant.now().plusSeconds(86400),"含核对记录",null,null,key(),true)).task();
            try (var account=ActorContext.bind(actor)) {
                var session=jobs.open(tenant,task.id,task.version,null).sessionId();
                var target=new TeamCrewTasks.Target(tenant,task.id,task.version,"SUBMIT");
                var start=new Start(List.of(member()),"准备报告",key(),new CrewJobs.Request(null,target));
                var renders=new AtomicInteger();
                var renderingInsideTransaction=new AtomicBoolean();
                String id;
                try (var late=new Late()) {
                    doReturn(Map.of("content","审核记录")).when(worker).fixedWorkModelStreaming(any(),any());
                    doAnswer(i->{
                        if (TransactionSynchronizationManager.isActualTransactionActive()) renderingInsideTransaction.set(true);
                        if (renders.incrementAndGet()==1) late.hold();
                        return new WorkerClient.DeliverableArtifact(bytes.toByteArray(),Map.of());
                    }).when(worker).generateDeliverableArtifact(eq("docx"),any());
                    id=runs.submit(session,start.requestId(),start,null).id();
                    late.started();
                    db.update("update assistant_crew_run set lease_until=current_timestamp - interval '1' second where id=?",id);
                    assertThat(leases.renew(id)).isFalse();
                    assertThatThrownBy(()->leases.admit(id,actor)).isInstanceOf(CancellationException.class);
                    try (var other=peer()) {
                        var second=other.getBean(AgentCrewRuns.class);
                        var interrupted=second.get(session,id);
                        assertThat(interrupted.status()).isEqualTo("FAILED");
                        assertThat(interrupted.outputs()).containsExactly("审核记录");
                        assertThat(interrupted.error()).contains("计费");
                        var request=key();
                        var retry=second.submit(session,request,null,id);
                        assertThat(second.submit(session,request,null,id).id()).isEqualTo(retry.id());
                        await().pollInSameThread().atMost(20,TimeUnit.SECONDS)
                                .until(()->second.get(session,retry.id()).work().submitted());
                        assertThatThrownBy(()->runs.submit(session,key(),null,id)).isInstanceOf(IllegalStateException.class);
                    }
                }
                assertThat(charges(actor)).isOne();
                assertThat(renderingInsideTransaction).isFalse();
                assertThat(runs.get(session,id).work().output()).isNull();
                var history=tasks.detail(tenant,task.id).history();
                assertThat(history.stream().filter(a->a.action().equals("SUBMIT"))).hasSize(1);
                var project=assistant.getSession(session).projectId();
                assertThat(db.queryForObject("select count(*) from deliverable_resource where project_id=?",
                        Integer.class,project)).isOne();
            }
        }
    }
}
