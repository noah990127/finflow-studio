package com.finflow.studio.workflow;

import com.finflow.studio.assistant.*;
import com.finflow.studio.business.BusinessAutomation;
import com.finflow.studio.business.BusinessService;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.teamops.TeamDatabaseTest;
import com.finflow.studio.workflow.WorkflowModels.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.*;

/** Independent scheduler, lease, event and executor instances sharing only the relational store and
 * application dependencies. No simulated queue, scheduler, clock, transactions or HTTP gateway. */
@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:scheduling;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=false","finflow.ai.enabled=false","finflow.storage.root=./target/scheduling-storage",
        "finflow.workflow.scheduler-poll-ms=3600000","finflow.workflow.queue-poll-ms=3600000",
        "finflow.business.scheduler-poll-ms=3600000","finflow.worker.base-url=http://127.0.0.1:1"
})
class TeamSchedulingTest extends TeamDatabaseTest {
    @Autowired ApplicationContext parent;
    @Autowired JdbcClient jdbc;
    @Autowired ProjectService projects;
    @Autowired TransactionTemplate tx;
    @Autowired WorkflowDefinitionService definitions;
    @Autowired AssistantService assistant;
    @Autowired BusinessService business;
    @Autowired FixedWorkService fixed;
    private Instance first,second;

    @TestConfiguration(proxyBeanMethods=false)
    @EnableTransactionManagement(proxyTargetClass=true)
    static class Transactions {}

    private class Instance implements AutoCloseable {
        final AnnotationConfigApplicationContext app=new AnnotationConfigApplicationContext();
        final WorkflowRunService runs;
        final WorkflowScheduleService schedules;
        final WorkflowRunEventService events;
        final WorkflowExecutionLeases leases;
        final BusinessAutomation automation;
        final ThreadPoolTaskExecutor executor;
        Instance() {
            app.setParent(parent);
            app.register(Transactions.class,WorkflowExecutionLeases.class,WorkflowRunEventService.class,
                    WorkflowRunService.class,WorkflowScheduleService.class,BusinessAutomation.class);
            app.registerBean("executionCapacity",ExecutionCapacity.class,()->new ExecutionCapacity(jdbc,true,1,1,100));
            app.registerBean("applicationTaskExecutor",ThreadPoolTaskExecutor.class,()->{
                var pool=new ThreadPoolTaskExecutor();
                pool.setCorePoolSize(5);
                return pool;
            });
            app.refresh();
            runs=app.getBean(WorkflowRunService.class);
            schedules=app.getBean(WorkflowScheduleService.class);
            events=app.getBean(WorkflowRunEventService.class);
            leases=app.getBean(WorkflowExecutionLeases.class);
            automation=app.getBean(BusinessAutomation.class);
            executor=app.getBean("applicationTaskExecutor",ThreadPoolTaskExecutor.class);
        }
        @Override public void close(){ app.close(); }
    }

    @BeforeEach void start() { first=new Instance(); second=new Instance(); }
    @AfterEach void stop() {
        if(first!=null) first.close();
        if(second!=null) second.close();
    }

    private void race(Runnable a,Runnable b) throws Exception {
        var go=new CountDownLatch(1);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var left=pool.submit(()->{go.await();a.run();return null;});
            var right=pool.submit(()->{go.await();b.run();return null;});
            go.countDown();
            left.get(30,TimeUnit.SECONDS);
            right.get(30,TimeUnit.SECONDS);
        }
    }

    private void until(BooleanSupplier condition) throws Exception {
        var end=Instant.now().plusSeconds(20);
        while (!condition.getAsBoolean() && Instant.now().isBefore(end)) Thread.sleep(25);
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private String workflow(boolean review) {
        var project=projects.create("跨实例计划","").id();
        var source=new NodeDefinition("source",NodeType.RESOURCE,"资料",0,0,Map.of());
        var confirm=new NodeDefinition("approval",NodeType.REVIEW,"验收",200,0,Map.of("instructions","请验收"));
        return definitions.create(project,new SaveRequest("每天检查","",review?List.of(source,confirm):List.of(source),
                review?List.of(new EdgeDefinition("link","source","approval")):List.of(),
                ExecutionMode.SCHEDULED,new ScheduleDefinition(ScheduleFrequency.DAILY,"09:15",null,null,"Asia/Shanghai"),null)).id();
    }

    private Instant due(String id) {
        jdbc.sql("update workflow_definition set next_run_at=:due where id=:id")
                .param("due",Instant.now().minusSeconds(120)).param("id",id).update();
        return definitions.get(id).nextRunAt();
    }

    @Test void rolledBackCursorAndTwoInstancesProduceOneFrozenRunAndOneReview() throws Exception {
        var id=workflow(true);
        var occurrence=due(id);
        tx.executeWithoutResult(status->{
            first.schedules.runDueWorkflows();
            assertThat(first.runs.list(id)).hasSize(1);
            status.setRollbackOnly();
        });
        assertThat(second.runs.list(id)).isEmpty();
        assertThat(definitions.get(id).nextRunAt()).isEqualTo(occurrence);
        race(first.schedules::runDueWorkflows,second.schedules::runDueWorkflows);
        assertThat(first.runs.list(id)).hasSize(1);
        String run=first.runs.list(id).getFirst().id();
        assertThat(definitions.get(id).nextRunAt()).isAfter(Instant.now());
        until(()->"WAITING_REVIEW".equals(second.runs.get(run).status()));
        assertThatThrownBy(()->second.runs.start(id)).isInstanceOf(IllegalStateException.class);
        first.runs.recoverInterruptedRuns();
        assertThat(second.runs.get(run).status()).isEqualTo("WAITING_REVIEW");
        var winners=new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Consumer<Instance> confirm=instance->{
            try { instance.runs.confirmReview(run,new ReviewRequest("核对完成","")); winners.incrementAndGet(); }
            catch (IllegalStateException stale) { assertThat(stale).hasMessageContaining("复核"); }
        };
        race(()->confirm.accept(first),()->confirm.accept(second));
        assertThat(winners.get()).isOne();
        until(()->"SUCCEEDED".equals(first.runs.get(run).status()));
        assertThat(first.events.list(run,0)).extracting(WorkflowRunEventService.RunProgressEvent::sequence)
                .isSorted().doesNotHaveDuplicates();
        assertThat(second.events.list(run,0).stream().filter(e->"RUN_COMPLETED".equals(e.type()))).hasSize(1);
    }

    @Test void committedQueueSurvivesRejectedLocalExecutorAndConcurrentRescan() throws Exception {
        first.executor.shutdown();
        var id=workflow(false);
        due(id);
        first.schedules.runDueWorkflows();
        var run=first.runs.list(id).getFirst();
        assertThat(run.status()).isEqualTo("QUEUED");
        race(first.runs::recoverInterruptedRuns,second.runs::recoverInterruptedRuns);
        until(()->"SUCCEEDED".equals(second.runs.get(run.id()).status()));
        assertThat(first.runs.list(id)).hasSize(1);
        assertThat(second.events.list(run.id(),0).stream().filter(e->"NODE_STARTED".equals(e.type()))).hasSize(1);
    }

    @Test void onlyLeaseOwnerMayFinishAndExpiredWorkStaysPaused() throws Exception {
        first.executor.shutdown();
        var id=workflow(false);
        due(id);
        first.schedules.runDueWorkflows();
        String run=first.runs.list(id).getFirst().id();
        var ticket=first.leases.claim(run);
        assertThat(ticket).isNotNull();
        second.runs.recoverInterruptedRuns();
        second.leases.shutdown();
        assertThat(first.runs.get(run).status()).isEqualTo("RUNNING");
        second=newPeer(second);
        var other=first.runs.start(workflow(false));
        assertThat(second.leases.claim(other.id())).isNull();
        assertThat(first.runs.cancel(other.id()).status()).isEqualTo("CANCELED");
        jdbc.sql("update workflow_run set lease_until=:expired where id=:id")
                .param("expired",Instant.now().minusSeconds(5)).param("id",run).update();
        first.leases.heartbeat();
        race(first.runs::recoverInterruptedRuns,second.runs::recoverInterruptedRuns);
        first.leases.complete(ticket,"SUCCEEDED","","{}");
        assertThat(first.runs.get(run).status()).isEqualTo("FAILED");
        assertThat(definitions.get(id).nextRunAt()).isNull();
        second.schedules.runDueWorkflows();
        assertThat(second.runs.list(id)).hasSize(1);
        assertThat(second.events.list(run,0).stream().filter(e->"RUN_COMPLETED".equals(e.type()))).hasSize(1);
    }

    private Instance newPeer(Instance old) { old.close(); return new Instance(); }

    @Test void hardDeadlineStopsHeartbeatAndFencesLateNodeResults() {
        first.executor.shutdown();
        var run=first.runs.start(workflow(false)).id();
        var ticket=first.leases.claim(run);
        first.leases.guarded(ticket,()->jdbc.sql("update workflow_node_run set status='RUNNING' where run_id=:id").param("id",run).update());
        jdbc.sql("update workflow_run set execution_deadline=:past where id=:id")
                .param("past",Instant.now().minusSeconds(2)).param("id",run).update();
        first.leases.heartbeat();
        assertThatThrownBy(()->first.leases.guarded(ticket,()->fail("迟到的写入不可执行")))
                .isInstanceOf(CancellationException.class);
        second.runs.recoverInterruptedRuns();
        assertThat(second.runs.get(run).nodes().getFirst().status()).isEqualTo("FAILED");
        assertThatThrownBy(()->first.events.publish(run,"NODE_COMPLETED","source","资料","SUCCEEDED",100,"",""))
                .isInstanceOf(CancellationException.class);
        assertThatThrownBy(()->parent.getBean(WorkflowFactService.class)
                .beginActivity(run,"source","TOOL_CALL","late","迟到的工具回调",Map.of()))
                .isInstanceOf(CancellationException.class);
        assertThat(second.events.list(run,0).getLast().type()).isEqualTo("RUN_COMPLETED");
    }

    @Test void twoBusinessSchedulersCommitOneFireAndOneFixedQueueEntry() throws Exception {
        String project=projects.create("调度回执","").id();
        var session=assistant.createSession(project,"读取台账").id();
        business.create(project,new BusinessService.Create("ledger","工作台账",new BusinessService.Schema(
                List.of(new BusinessService.Field("name","名称","text",true)),
                List.of(new BusinessService.View("list","列表","table",null,null,null,null)))));
        var step=new FixedWorkDefinition.Step("read","读取台账","TOOL",
                "{\"tool\":\"object.read\",\"version\":1,\"arguments\":{\"key\":\"ledger\"}}","台账.json",List.of());
        var definition=fixed.publishDefinition(project,session,Map.of("implementation",
                new FixedWorkDefinition("读取台账",List.of(step),Map.of()),"expected_version",0));
        var validation=fixed.start(project,session,new FixedWorkService.Start(definition.id(),UUID.randomUUID().toString()));
        until(()->"SUCCEEDED".equals(fixed.authorizedRun(project,session,validation.id()).status()));
        var binding=first.automation.save(project,new BusinessAutomation.Save(session,definition.id(),"每天读取",60,true));
        jdbc.sql("update business_automation set next_at=:due where id=:id")
                .param("due",Instant.now().minusSeconds(120)).param("id",binding.id()).update();
        tx.executeWithoutResult(status->{first.automation.tick(); status.setRollbackOnly();});
        assertThat(second.automation.history(project,binding.id())).isEmpty();
        assertThat(fixed.state(project,session).runs()).hasSize(1);
        race(first.automation::tick,second.automation::tick);
        var history=second.automation.history(project,binding.id());
        assertThat(history).hasSize(1);
        var receipt=history.getFirst();
        assertThat(receipt.firstRunId()).isNotBlank().isEqualTo(receipt.runId());
        until(()->"SUCCEEDED".equals(fixed.authorizedRun(project,session,receipt.runId()).status()));
        race(first.automation::tick,second.automation::tick);
        assertThat(first.automation.history(project,binding.id()).getFirst().status()).isEqualTo("SUCCEEDED");
        assertThat(fixed.state(project,session).runs()).hasSize(2);
    }
}
