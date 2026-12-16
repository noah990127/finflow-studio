package com.finflow.studio.assistant;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.teamops.TeamDatabaseTest;
import com.finflow.studio.worker.WorkerClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:team-fixed-runtime;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=false","finflow.storage.root=./target/team-fixed-runtime","finflow.storage.provider=local",
        "finflow.limits.enabled=true","finflow.limits.concurrent-per-kind=1","finflow.worker.base-url=http://127.0.0.1:1",
        "finflow.limits.queue-poll-ms=3600000","finflow.fixed-work.queue-poll-ms=3600000","finflow.assistant.event-poll-ms=3600000"})
class TeamFixedRuntimeTest extends TeamDatabaseTest {
    @Autowired ConfigurableApplicationContext app;
    @Autowired AssistantService assistant;
    @Autowired AssistantExecutionService execution;
    @Autowired FixedWorkService fixed;
    @Autowired ExecutionLeases leases;
    @Autowired AssistantEventService events;
    @Autowired ProjectService projects;
    @Autowired KnowledgeService files;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate tx;
    @MockitoSpyBean WorkerClient worker;

    private AnnotationConfigApplicationContext peer() {
        var peer=new AnnotationConfigApplicationContext();
        peer.setParent(app);
        peer.setEnvironment(app.getEnvironment());
        peer.register(ExecutionLeases.class,FixedWorkService.class,AssistantExecutionService.class,AssistantEventService.class);
        peer.refresh();
        return peer;
    }
    private static String key() { return UUID.randomUUID().toString(); }
    private record Job(String project,String session,String id) {}
    private Job job() {
        String project=projects.create("运行安全","").id(),session=assistant.createSession(project,"复盘").id(),id=key();
        db.update("""
                insert into assistant_context_snapshot(id,session_id,project_id,page,selection_json,allowed_resource_ids_json,resource_versions_json,context_hash,expires_at,created_at)
                values (?,?,?,'project-home','{}','[]','{}','hash',current_timestamp,current_timestamp)
                """,id,session,project);
        db.update("""
                insert into assistant_plan(id,session_id,context_snapshot_id,goal,summary,version,plan_hash,risk_level,status,affected_resources_json,expires_at,created_at,execution_mode)
                values (?,?,?,'处理文件','',1,'hash','READ_ONLY','RUNNING','[]',current_timestamp,current_timestamp,'AUTO')
                """,id,session,id);
        db.update("""
                insert into assistant_run(id,session_id,plan_id,idempotency_key,trace_id,status,created_at)
                values (?,?,?,?,?,'QUEUED',current_timestamp)
                """,id,session,id,id,id);
        return new Job(project,session,id);
    }

    @Test void oneAssistantSlotAcrossNodesAndOnlyQueuedWorkCanMove() throws Exception {
        try (var ignored=ActorContext.bind("default"); var another=peer(); var threads=Executors.newVirtualThreadPerTaskExecutor()) {
            var other=another.getBean(ExecutionLeases.class);
            var peerRuns=another.getBean(AssistantExecutionService.class);
            var a=job(); var b=job();
            String first=leases.next(),second=other.next();
            var barrier=new CyclicBarrier(2);
            var one=threads.submit(()->{barrier.await();return leases.claimAssistant(a.id,"default",first);});
            var two=threads.submit(()->{barrier.await();return other.claimAssistant(b.id,"default",second);});
            boolean won=one.get(20,TimeUnit.SECONDS);
            assertThat(two.get(20,TimeUnit.SECONDS)).isNotEqualTo(won);
            var running=won?a:b;
            var queued=won?b:a;
            peerRuns.recoverAssistantRuns();
            assertThat(execution.get(running.id).status()).isEqualTo("RUNNING");
            assertThat(execution.get(queued.id).status()).isEqualTo("QUEUED");
            String gateway=db.queryForObject("select gateway_token from assistant_run where id=?",String.class,running.id);
            try (var call=other.callback(running.id,gateway,true)) {
                assertThatThrownBy(()->leases.callback(running.id,gateway,true)).isInstanceOf(IllegalStateException.class);
            }
            db.update("update assistant_run set lease_until=current_timestamp - interval '1' second where id=?",running.id);
            assertThat(leases.renew(running.id,won?first:second,false)).isFalse();
            assertThatThrownBy(()->other.callback(running.id,gateway,true)).isInstanceOf(SecurityException.class);
            peerRuns.sweepAssistantRuns();
            execution.sweepAssistantRuns();
            assertThat(execution.get(running.id).status()).isEqualTo("FAILED");
            assertThat(db.queryForObject("select count(*) from assistant_message where trace_id=?",Integer.class,running.id)).isOne();
            assertThat(other.claimAssistant(running.id,"default",other.next())).isFalse();
            assertThat(other.claimAssistant(queued.id,"default",other.next())).isTrue();
            assertThat(execution.cancel(queued.id).status()).isEqualTo("CANCELED");
        }
    }

    @Test void shutdownExpiresOnlyItsOwnJobsAndCallbacksCannotUseOldCredentials() {
        try (var ignored=ActorContext.bind("default")) {
            var active=job();
            try (var another=peer()) {
                var other=another.getBean(ExecutionLeases.class);
                assertThat(other.claimAssistant(active.id,"default",other.next())).isTrue();
                assertThat(leases.claimAssistant(active.id,"default",leases.next())).isFalse();
            }
            execution.sweepAssistantRuns();
            assertThat(execution.get(active.id).status()).isEqualTo("FAILED");
            var live=job();
            String token=leases.next();
            assertThat(leases.claimAssistant(live.id,"default",token)).isTrue();
            String old=db.queryForObject("select gateway_token from assistant_run where id=?",String.class,live.id);
            db.update("update assistant_run set status='QUEUED',lease_until=null,lease_token=null where id=?",live.id);
            assertThat(leases.claimAssistant(live.id,"default",leases.next())).isTrue();
            try(var another=peer()) { another.getBean(AssistantExecutionService.class).recoverAssistantRuns(); }
            assertThat(leases.renew(live.id,token,false)).isFalse();
            assertThatThrownBy(()->leases.callback(live.id,old,true)).isInstanceOf(SecurityException.class);
            assertThat(execution.cancel(live.id).status()).isEqualTo("CANCELED");
        }
    }

    @Test void secondInstanceCannotRestartOrPublishALateFixedStep() throws Exception {
        try (var ignored=ActorContext.bind("default"); var another=peer()) {
            doReturn(new WorkerClient.ParsedDocument("input.csv","text/plain","amount",0,List.of(),List.of()))
                    .when(worker).parse(any(),any());
            doReturn(Map.of("provider","test","model","fixed")).when(worker).fixedWorkModel(eq("snapshot"),any());
            var c=job();
            assertThat(leases.claimAssistant(c.id,"default",leases.next())).isTrue();
            var file=files.upload(c.project,null,new MockMultipartFile("file","input.csv","text/csv","amount\n1\n".getBytes()));
            var plan=new FixedWorkDefinition("分析",List.of(new FixedWorkDefinition.Step("s1","汇总","PROMPT","汇总金额","result",
                    List.of(new FixedWorkDefinition.Input("source",file.id(),null,null)))),Map.of());
            var def=fixed.publish(c.id,Map.of("implementation",plan,"expected_version",0));
            db.update("update assistant_run set status='SUCCEEDED' where id=?",c.id);
            var calls=new AtomicInteger();
            var entered=new CountDownLatch(1);
            var release=new CountDownLatch(1);
            var late=new CompletableFuture<Thread>();
            doAnswer(i->{
                calls.incrementAndGet();
                late.complete(Thread.currentThread());
                entered.countDown();
                for (;;) {
                    try { if (release.await(45,TimeUnit.SECONDS)) break; throw new AssertionError("timeout"); }
                    catch (InterruptedException ignoredInterrupt) { /* provider still answered */ }
                }
                return Map.of("content","已失效的结果");
            }).when(worker).fixedWorkModelStreaming(any(),any());
            var start=new FixedWorkService.Start(def.id(),key());
            String id=fixed.start(c.project,c.session,start).id();
            try {
                assertThat(entered.await(25,TimeUnit.SECONDS)).isTrue();
                var second=another.getBean(FixedWorkService.class);
                second.recoverInterruptedRuns();
                assertThat(second.start(c.project,c.session,start).id()).isEqualTo(id);
                second.dispatchQueued();
                assertThat(fixed.authorizedRun(c.project,c.session,id).status()).isEqualTo("RUNNING");
                assertThat(db.queryForObject("select status from technical_step_execution where run_id=?",String.class,id)).isEqualTo("DISPATCHING");
                db.update("update fixed_work_run set lease_until=current_timestamp - interval '1' second where id=?",id);
                second.sweepInterrupted();
                assertThat(fixed.authorizedRun(c.project,c.session,id).status()).isEqualTo("FAILED");
            } finally { release.countDown(); }
            await().atMost(15,TimeUnit.SECONDS).until(()->!late.join().isAlive());
            var stopped=fixed.authorizedRun(c.project,c.session,id);
            assertThat(stopped.status()).isEqualTo("FAILED");
            assertThat(stopped.stages().getFirst().output()).isNull();
            assertThat(db.queryForObject("select status from technical_step_execution where run_id=?",String.class,id)).isEqualTo("FAILED");
            assertThat(calls).hasValue(1);
        }
    }

    @Test void twoPublishersSerializeAndReplayRemoteEventsInCommitOrder() throws Exception {
        try (var ignored=ActorContext.bind("default"); var another=peer(); var threads=Executors.newVirtualThreadPerTaskExecutor()) {
            var remote=another.getBean(AssistantEventService.class);
            var session=assistant.createSession(projects.create("事件","").id(),"订阅").id();
            events.subscribe(session,0);
            var tasks=new ArrayList<Future<?>>();
            for (int i=0;i<12;i++) {
                var source=(i%2==0)?events:remote;
                tasks.add(threads.submit(()->tx.executeWithoutResult(s->source.publish(session,null,"test",Map.of()))));
            }
            for (var task:tasks) task.get(20,TimeUnit.SECONDS);
            tx.executeWithoutResult(t->{events.publish(session,null,"rolled_back",Map.of());t.setRollbackOnly();});
            tx.executeWithoutResult(t->remote.publish(session,null,"test",Map.of()));
            events.replayPending();
            var rows=events.list(session,0);
            assertThat(rows).hasSize(13).noneMatch(e->"rolled_back".equals(e.type()));
            for (int i=0;i<rows.size();i++) assertThat(rows.get(i).eventSeq()).isEqualTo(i+1);
            var subscriptions=(Map<?,?>)ReflectionTestUtils.getField(events,"emitters");
            var subscriber=((List<?>)subscriptions.get(session)).getFirst();
            assertThat(ReflectionTestUtils.getField(subscriber,"cursor")).isEqualTo(13L);
        }
    }
}
