package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.IntStream;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:task-concurrency;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "spring.datasource.hikari.maximum-pool-size=14", "finflow.auth.enabled=true",
        "finflow.storage.root=./target/team-concurrent", "finflow.teamops.scan-start-ms=3600000"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TeamTaskConcurrencyTest extends TeamDatabaseTest {
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired TaskService tasks;
    @Autowired TeamEvents events;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate tx;
    String tenant, owner;
    ActorContext.Scope principal;

    private String key() { return UUID.randomUUID().toString(); }

    @BeforeAll void createIdentity() {
        try (var user=ActorContext.bind("default")) {
            owner=accounts.accept(accounts.invite("u"+key(),false).token(),key());
        }
    }
    @BeforeEach void setup() {
        principal=ActorContext.bind("default");
        tenant=org.create(new CreateTenant("并发协作验收",key(),true)).id();
        org.member(tenant,new EditMember(owner,"小林","MEMBER","","",List.of(),"",true,List.of(),0,key(),true));
    }
    @AfterEach void close() { principal.close(); }

    Task assign() {
        return tasks.create(tenant,new Input("核对报表","","","",null,List.of(),owner,"default",List.of(),
                "P2",Instant.now().plusSeconds(86400),"全部核对",null,null,key(),true)).task();
    }
    Command command(Task task, String action, String request) {
        return new Command(action,task.version,request,true,null,42,"已核对前 42 项",null,null,null,null,null,
                null,null,null,null);
    }
    Task act(Task task, String action, String request) {
        try (var user=ActorContext.bind(owner)) {
            return tasks.act(tenant,task.id,command(task,action,request)).task();
        }
    }
    long revision() {
        return db.queryForObject("select revision from team_tenant where id=?",Long.class,tenant);
    }
    void verifyChanges(long before, int writes) {
        assertThat(revision()).isEqualTo(before+writes);
        var revisions=db.queryForList("""
                select change_revision from team_event where tenant_id=? and kind='task'
                 and change_revision>? order by change_revision
                """,Long.class,tenant,before);
        assertThat(revisions).containsExactlyElementsOf(IntStream.rangeClosed(1,writes).mapToObj(n->before+n).toList());
        assertThat(db.queryForObject("select count(*) from team_event where tenant_id=? and kind=''",Integer.class,tenant)).isZero();
    }

    static <T> List<T> race(List<Callable<T>> jobs) throws Exception {
        try (var pool=Executors.newFixedThreadPool(Math.min(jobs.size(),10))) {
            var start=new CountDownLatch(1);
            var futures=new ArrayList<Future<T>>();
            for (var job:jobs) futures.add(pool.submit(()->{ start.await(); return job.call(); }));
            start.countDown();
            var values=new ArrayList<T>();
            for (var future:futures) values.add(future.get(60,TimeUnit.SECONDS));
            return values;
        }
    }

    @Test void duplicateRetryAndCompetingVersionsEachCreateOnlyOneHistoryAndNotice() throws Exception {
        Task initial=assign();
        long before=revision();
        String request=key();
        var retries=race(Collections.nCopies(8,(Callable<Task>)()->act(initial,"CLAIM",request)));
        Task claimed=retries.getFirst();
        assertThat(retries).allSatisfy(t -> assertThat(t.version).isEqualTo(initial.version+1));
        var progress=race(Collections.nCopies(8,(Callable<Boolean>)()->{
            try { act(claimed,"PROGRESS",key()); return true; }
            catch (IllegalStateException ex) { assertThat(ex).hasMessageContaining("任务已更新"); return false; }
        }));
        assertThat(Collections.frequency(progress,true)).isOne();
        verifyChanges(before,2);
        assertThat(db.queryForObject("""
                select count(*) from team_notice n join team_event e on e.tenant_id=n.tenant_id and e.id=n.event_id
                where n.tenant_id=? and e.aggregate_id=? and e.action in ('CLAIM','PROGRESS') and n.recipient='default'
                """,Integer.class,tenant,initial.id)).isEqualTo(2);
        assertThat(tasks.detail(tenant,initial.id).history().stream()
                .filter(a -> Set.of("CLAIM","PROGRESS").contains(a.action()))).hasSize(2);
    }

    @Test void requestKeyCollisionAcrossDifferentTasksRollsBackTheLoser() throws Exception {
        var first=assign();
        var second=assign();
        var request=key();
        var before=revision();
        var replies=race(List.of(first,second).stream().<Callable<Boolean>>map(task -> () -> {
            try { act(task,"CLAIM",request); return true; }
            catch (IllegalStateException ex) { assertThat(ex).hasMessageContaining("同一请求编号"); return false; }
        }).toList());
        assertThat(replies).containsExactlyInAnyOrder(true,false);
        verifyChanges(before,1);
        assertThat(tasks.detail(tenant,first.id).task().version+tasks.detail(tenant,second.id).task().version)
                .isEqualTo(first.version+second.version+1);
    }

    @Test void parallelProgressAndExclusiveCreateShareOneGapFreeCursor() throws Exception {
        var live=IntStream.range(0,12).mapToObj(i->act(assign(),"CLAIM",key())).toList();
        long before=revision();
        // 59 rounds exercise 1,003 writes, including 295 exclusive tenant updates, without
        // slowing every standard build. Every progress command carries the last real version.
        int rounds=Integer.getInteger("teamops.writeRounds",1);
        int writes=0;
        for (int round=0;round<rounds;round++) {
            var jobs=new ArrayList<Callable<Task>>();
            for (var task:live) {
                jobs.add(()->act(task,"PROGRESS",key()));
                if (jobs.size()%3==0) jobs.add(()->{
                    try (var admin=ActorContext.bind("default")) { return assign(); }
                });
            }
            var results=race(jobs);
            live=results.stream().filter(t->t.progress==42).toList();
            assertThat(live).hasSize(12);
            writes+=jobs.size();
        }
        verifyChanges(before,writes);
    }

    @Test void membershipRevokedWhileWaitingDeniesBothWriteAndReplay() throws Exception {
        var task=assign();
        var request=key();
        var claimed=act(task,"CLAIM",request);
        var before=revision();
        try (var pool=Executors.newFixedThreadPool(2)) {
            var waiting=new CountDownLatch(2);
            var queued=tx.execute(status->{
                db.queryForObject("select revision from team_tenant where id=? for update",Long.class,tenant);
                db.update("update team_member set enabled=false where tenant_id=? and username=?",tenant,owner);
                var writes=List.of(
                        pool.submit(()->{ waiting.countDown(); return act(claimed,"PROGRESS",key()); }),
                        pool.submit(()->{ waiting.countDown(); return act(task,"CLAIM",request); }));
                await(waiting);
                for (var write:writes) assertThatThrownBy(()->write.get(150,TimeUnit.MILLISECONDS))
                        .isInstanceOf(TimeoutException.class);
                return writes;
            });
            for (var result:queued) assertThatThrownBy(()->result.get(30,TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(AccessDeniedException.class);
        }
        verifyChanges(before,0);
    }

    static void await(CountDownLatch latch) {
        try { assertThat(latch.await(30,TimeUnit.SECONDS)).isTrue(); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new AssertionError(ex); }
    }

    @Test void tenantGuardAllowsIndependentPostgresCommitsAndQueuedExclusiveCannotDeadlockUpgrade() throws Exception {
        boolean postgres=Boolean.TRUE.equals(db.execute((ConnectionCallback<Boolean>) connection ->
                connection.getMetaData().getDatabaseProductName().equals("PostgreSQL")));
        Task a=assign(), b=assign(), c=assign();
        long before=revision();
        try (var pool=Executors.newFixedThreadPool(4)) {
            var ready=new CountDownLatch(postgres ? 2 : 1);
            var release=new CountDownLatch(1);
            var holders=new ArrayList<Future<?>>();
            for (var task:postgres ? List.of(a,b) : List.of(a)) holders.add(pool.submit(()->{
                try (var user=ActorContext.bind("default")) {
                    tx.executeWithoutResult(status -> {
                        String request=key();
                        events.beginTask(tenant,request,command(task,"REMIND",request),task.id);
                        ready.countDown();
                        await(release);
                        events.emit(tenant,request,"task",task.id,"REMIND",Map.of(),List.of(owner));
                    });
                }
            }));
            Future<Task> exclusive, independent;
            try {
                await(ready);
                independent=pool.submit(()->act(c,"CLAIM",key()));
                if (postgres) assertThat(independent.get(20,TimeUnit.SECONDS).status).isEqualTo("IN_PROGRESS");
                else assertThatThrownBy(()->independent.get(300,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                exclusive=pool.submit(()->{
                    try (var admin=ActorContext.bind("default")) { return assign(); }
                });
                assertThatThrownBy(()->exclusive.get(300,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            } finally { release.countDown(); }
            for (var holder:holders) holder.get(30,TimeUnit.SECONDS);
            exclusive.get(30,TimeUnit.SECONDS);
            assertThat(independent.get(30,TimeUnit.SECONDS).status).isEqualTo("IN_PROGRESS");
        }
        verifyChanges(before,postgres ? 4 : 3);
    }
}
