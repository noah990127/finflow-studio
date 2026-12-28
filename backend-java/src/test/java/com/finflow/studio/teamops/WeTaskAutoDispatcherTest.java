package com.finflow.studio.teamops;

import com.finflow.studio.assistant.AgentCrewCatalog;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.teamops.WeTaskAutoDispatcher.Grant;
import com.finflow.studio.teamops.WeTaskInbox.Todo;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;

/** Exercise the durable lanes directly, including the router's self-contained arithmetic path. */
@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:wt-auto;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.default-username=host","finflow.auth.default-password=auto-test-password",
        "finflow.teamops.scan-start-ms=3600000","finflow.storage.root=./target/wetask-auto",
        "finflow.worker.base-url=http://127.0.0.1:1"})
@Transactional
class WeTaskAutoDispatcherTest extends TeamDatabaseTest {
    private static String id() { return UUID.randomUUID().toString(); }
    private static final String TOKEN=id(), AUTH="Bearer "+TOKEN, ORG="north";
    private static final List<String> BOTH=List.of("PROGRESS","SUBMIT");
    private static final WeTaskAutomation.Settings ENABLE=new WeTaskAutomation.Settings(ORG,true,true);
    @Autowired JdbcTemplate db;
    @Autowired WeTaskAutoDispatcher dispatcher;
    @Autowired WeTaskAutomation automation;
    @Autowired WeTaskAutomationGuard guard;
    @Autowired WeTaskInbox inbox;
    @Autowired WeTaskPersonalActions actions;
    @Autowired AgentCrewCatalog members;
    private ActorContext.Scope login;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        var file=Files.createTempFile("auto-actions",".json");
        file.toFile().deleteOnExit();
        Files.writeString(file,"""
                {"tenants":{"north":{"wetaskToken":"%s","wetaskWorkspace":true,"people":{"host":{"employeeId":"001"}}}}}
                """.formatted(TOKEN));
        registry.add("finflow.teamops.connectors",file::toString);
    }

    @BeforeEach void init() {
        login=ActorContext.bind("host");
        db.update("insert into team_tenant(id,name,created_by,created_at,bootstrap_request) values(?,?,?,current_timestamp,?)",
                ORG,"测试","host",id());
        db.update("""
                insert into team_member(tenant_id,username,display_name,role,position_name,enabled,version)
                values(?,'host','员工','MEMBER','',true,1)
                """,ORG);
    }

    @AfterEach void close() { login.close(); }

    private AgentCrewCatalog.Crew addMember() {
        return members.save(new AgentCrewCatalog.Crew(null,"金额复核员",0,
                List.of(new AgentCrewCatalog.Role("金额复核员","核对采购费用、计算金额并撰写核查报告"))));
    }

    private Todo ticket(String project,String code,int progress,List<String> permissions) {
        return new Todo(code,project,"001","项目","复核采购费用","进行中","P2",progress,null,7L,
                "请核对采购费用 23 元和 28 元的合计，撰写一份 Word 核查报告。",permissions);
    }

    private Todo ticket(String code) { return ticket("B",code,0,BOTH); }

    /** Enabling is enough to request the first inbox snapshot. No browser opens the inbox. */
    private String requestRead() {
        addMember();
        automation.settings(ENABLE);
        automation.settings(ENABLE);
        var grants=dispatcher.grants(5);
        assertThat(grants).hasSize(1);
        assertThat(dispatcher.grants(5)).isEmpty();
        dispatcher.discover(grants.getFirst());
        var lease=(WeTaskInbox.Claim)inbox.claim(ORG,AUTH);
        assertThat(lease.employeeId()).isEqualTo("001");
        return lease.leaseId();
    }

    private Grant snapshot(List<Todo> items) {
        String lease=requestRead();
        inbox.receipt(ORG,AUTH,new WeTaskInbox.Receipt(lease,"READY","001",1,items));
        var grant=dispatcher.grants(1).getFirst();
        dispatcher.discover(grant);
        return grant;
    }

    private List<String> states() {
        return db.queryForList("select state from team_wetask_auto_job order by project_key,external_id",String.class);
    }

    @Test void transferringATicketAwayAndBackDoesNotRestoreAnOldApproval() {
        snapshot(List.of(ticket("move")));
        db.update("update team_wetask_auto_job set state='REVIEW'");
        assertThat(inbox.inbox(Map.of("reviewOnly",true)).reviews()).isEqualTo(1);
        for (var items:List.of(List.<Todo>of(),List.of(ticket("move")))) {
            db.update("update team_wetask_todo_read set state='CHECKING',next_page=1");
            var lease=(WeTaskInbox.Claim)inbox.claim(ORG,AUTH);
            inbox.receipt(ORG,AUTH,new WeTaskInbox.Receipt(lease.leaseId(),"READY","001",1,items));
            assertThat(inbox.inbox(Map.of()).reviews()).isZero();
        }
        assertThat(states()).containsExactly("MANUAL");
    }

    @Test void requiresAPersonalMember() {
        assertThatThrownBy(()->automation.settings(ENABLE)).isInstanceOf(IllegalStateException.class);
        assertThat(dispatcher.grants(5)).isEmpty();
    }

    @Test void noEnrollmentWithoutExplicitConsent() {
        addMember();
        assertThat(dispatcher.grants(5)).isEmpty();
        assertThatThrownBy(()->automation.settings(new WeTaskAutomation.Settings(ORG,true,false)))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(inbox.claim(ORG,AUTH)).isEqualTo(Map.of());
        assertThat(dispatcher.grants(5)).isEmpty();
    }

    @Test void onlyCompleteSnapshotsAreConsideredAndTheFirstPageIsNotALimit() {
        String lease=requestRead();
        var first=IntStream.range(0,100).mapToObj(n->ticket("A","read-"+n,0,List.of())).toList();
        inbox.receipt(ORG,AUTH,new WeTaskInbox.Receipt(lease,"PAGE","001",1,first));
        dispatcher.discover(new Grant(ORG,"host",guard.identity(ORG)));
        assertThat(states()).isEmpty();
        var second=List.of(ticket("A","closed",100,BOTH),ticket("A","no-submit",0,List.of("PROGRESS")),
                ticket("A","no-progress",0,List.of("SUBMIT")),ticket("A","mine",0,BOTH),
                ticket("same"),ticket("C","same",0,BOTH));
        inbox.receipt(ORG,AUTH,new WeTaskInbox.Receipt(lease,"READY","001",2,second));
        actions.stage(new WeTaskPersonalActions.Command(ORG,"A","mine",7L,"SUBMIT",null,
                "本人已处理",id(),true,null,null));
        var grant=dispatcher.grants(1).getFirst();
        dispatcher.discover(grant);
        dispatcher.discover(grant);
        assertThat(states()).containsExactly("ROUTING","ROUTING");
        assertThat(db.queryForList("select project_key from team_wetask_auto_job where external_id='same' order by project_key",
                String.class)).containsExactly("B","C");
        assertThat(dispatcher.jobs(10,true)).isEmpty();
        assertThat(dispatcher.jobs(10,false)).hasSize(2);
        assertThat(dispatcher.jobs(10,false)).isEmpty();
    }

    @Test void capTwoOutstandingTwentyPerEmployeePerDayAndNeverReassignStoppedTickets() {
        var grant=snapshot(IntStream.range(0,21).mapToObj(n->ticket("task-"+n)).toList());
        for (int n=0;n<10;n++) {
            var jobs=dispatcher.jobs(10,false);
            assertThat(jobs).hasSize(2);
            dispatcher.discover(grant);
            assertThat(states()).hasSize(2*(n+1));
            for (var job:jobs) automation.stop(new WeTaskAutomation.Stop(ORG,job.project(),job.ticket(),7L,true));
            dispatcher.discover(grant);
        }
        assertThat(states()).hasSize(20).containsOnly("STOPPED");
        db.update("update team_wetask_auto_job set created_at=current_timestamp-interval '25' hour");
        dispatcher.discover(grant);
        assertThat(states()).hasSize(21);
        assertThat(dispatcher.jobs(10,false)).hasSize(1);
    }

    @Test void expiredAndSupersededRoutingLeasesCannotCommitEvenForTheSameEmployee() {
        snapshot(List.of(ticket("one")));
        var old=dispatcher.jobs(1,false).getFirst();
        db.update("update team_wetask_auto_job set due_at=current_timestamp-interval '1' hour");
        dispatcher.process(old);
        assertThat(states()).containsExactly("ROUTING");
        var successor=dispatcher.jobs(1,false).getFirst();
        assertThat(successor.lease()).isNotEqualTo(old.lease());
        dispatcher.process(old);
        assertThat(states()).containsExactly("ROUTING");
        dispatcher.process(successor);
        assertThat(states()).containsExactly("QUEUED");
        var item=inbox.requireCurrent(ORG,"B","one",7);
        assertThat(item.automation().memberName()).isEqualTo("金额复核员");
        assertThat(item.automation().runId()).isNull();
    }

    @Test void changingMembershipDisablesTheGrantAndFencesUnfinishedWork() {
        var grant=snapshot(List.of(ticket("old")));
        var old=dispatcher.jobs(1,false).getFirst();
        db.update("update team_member set version=version+1 where tenant_id=? and username='host'",ORG);
        dispatcher.discover(grant);
        assertThat(states()).containsExactly("STOPPED");
        assertThat(db.queryForObject("select enabled from team_wetask_auto_policy",Boolean.class)).isFalse();
        dispatcher.process(old);
        assertThat(states()).containsExactly("STOPPED");
        assertThat(dispatcher.jobs(1,false)).isEmpty();
        // A delayed worker from the old identity cannot revoke a later explicit opt-in.
        automation.settings(ENABLE);
        dispatcher.discover(grant);
        assertThat(guard.enabled(ORG,"host",guard.identity(ORG))).isTrue();
    }

    @Test void employeeCanTakeOverAndAStaleRoutingResultCannotRestartTheTicket() {
        var grant=snapshot(List.of(ticket("one"),ticket("two")));
        var jobs=dispatcher.jobs(2,false);
        var first=jobs.getFirst();
        automation.stop(new WeTaskAutomation.Stop(ORG,first.project(),first.ticket(),7L,true));
        dispatcher.process(first);
        dispatcher.process(jobs.getLast());
        assertThat(states()).containsExactlyInAnyOrder("STOPPED","QUEUED");
        automation.settings(new WeTaskAutomation.Settings(ORG,false,true));
        dispatcher.discover(grant);
        assertThat(states()).containsOnly("STOPPED");
        assertThat(dispatcher.jobs(10,false)).isEmpty();
    }

    @Test void stoppingAJobWithdrawsPendingProgressButLeavesAnInFlightWriteForReconciliation() {
        snapshot(List.of(ticket("first"),ticket("second")));
        var jobs=dispatcher.jobs(2,false);
        for (var job:jobs) {
            dispatcher.process(job);
            db.update("update team_wetask_auto_job set state='RUNNING' where id=? and state='QUEUED'",job.id());
            var item=inbox.requireCurrent(ORG,job.project(),job.ticket(),job.version());
            var action=actions.progress(job.id(),job.version(),item,false);
            if ("second".equals(job.ticket()))
                db.update("update team_wetask_personal_action set state='LEASED' where id=?",action.id());
            automation.stop(new WeTaskAutomation.Stop(ORG,job.project(),job.ticket(),job.version(),true));
        }
        assertThat(states()).containsExactly("STOPPED","STOPPED");
        assertThat(db.queryForList("select state from team_wetask_personal_action order by external_id",String.class))
                .containsExactly("FAILED","LEASED");
        assertThat(db.queryForObject("select note from team_wetask_personal_action where external_id='first'",String.class))
                .isNull();
    }
}
