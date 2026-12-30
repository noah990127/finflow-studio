package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.teamops.WeTaskInbox.Claim;
import com.finflow.studio.teamops.WeTaskInbox.Item;
import com.finflow.studio.teamops.WeTaskInbox.Receipt;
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
import java.util.*;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:personal-wetask-inbox;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.default-username=employee","finflow.auth.default-password=personal-inbox-test-password",
        "finflow.teamops.scan-start-ms=3600000","finflow.storage.root=./target/personal-wetask-inbox"})
@Transactional
class PersonalWeTaskInboxTest extends TeamDatabaseTest {
    private static final String SITE="personal";
    private static final String NORTH="north";
    private static final String SOUTH="south";
    private static final String EXTERNAL="separate";
    private static String id() { return UUID.randomUUID().toString(); }
    private static final Map<String,String> SECRETS=Map.of(SITE,id(),NORTH,id(),SOUTH,id(),EXTERNAL,id());
    private static String token(String route) { return "Bearer "+SECRETS.get(route); }

    @Autowired JdbcTemplate db;
    @Autowired WeTaskInbox inbox;
    @Autowired EnterprisePolicy policy;
    @Autowired WeTaskPersonalActions actions;
    @Autowired WeTaskPersonalBridge bridge;
    private ActorContext.Scope login;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        var file=Files.createTempFile("site-wetask",".json");
        file.toFile().deleteOnExit();
        Files.writeString(file,"""
                {"personalWeTask":{"wetaskToken":"%s","wetaskTaskBaseUrl":"https://tasks.example.com/ticket",
                     "sharedTenants":["north","south"],"people":{"employee":{"employeeId":"001"},"other":{"employeeId":"002"}}},
                 "tenants":{"north":{"wetaskToken":"%s","wetaskWorkspace":true,"people":{"employee":{"employeeId":"001"}}},
                            "south":{"wetaskToken":"%s","wetaskWorkspace":true},
                            "separate":{"wetaskToken":"%s","wetaskWorkspace":true,"people":{"employee":{"employeeId":"001"}}}}}
                """.formatted(SECRETS.get(SITE),SECRETS.get(NORTH),SECRETS.get(SOUTH),SECRETS.get(EXTERNAL)));
        registry.add("finflow.teamops.connectors",file::toString);
    }

    @BeforeEach void init() { login=ActorContext.bind("employee"); }
    @AfterEach void end() { login.close(); }

    private void join(String tenant) {
        db.update("insert into team_tenant(id,name,created_by,created_at,bootstrap_request) values(?,?,?,current_timestamp,?)",
                tenant,tenant,"employee",id());
        db.update("""
                insert into team_member(tenant_id,username,display_name,role,position_name,enabled,version)
                values(?,'employee','员工','MEMBER','',true,1)
                """,tenant);
    }

    private static Todo todo(String key,String code,String title) {
        return new Todo(code,key,"001","获准项目","待办"+title,"进行中","P2",17,null,7L,"个人说明",List.of("PROGRESS","SUBMIT"));
    }
    private Claim claim(String route) {
        var lease=(Claim)inbox.claim(route,token(route));
        assertThat(lease.employeeId()).isEqualTo("001");
        return lease;
    }
    private void publish(String route,Todo... items) {
        var lease=claim(route);
        assertThat(inbox.receipt(route,token(route),new Receipt(lease.leaseId(),"READY","001",1,List.of(items))))
                .containsEntry("accepted",true);
    }

    @Test void noMembershipNeededAndOnlyCompleteEmployeeVerifiedSnapshotsAreVisible() {
        var first=inbox.inbox(Map.of());
        assertThat(first.enabled()).isTrue();
        assertThat(first.sources()).singleElement().satisfies(s->{
            assertThat(s.tenantId()).isEqualTo(SITE);
            assertThat(s.automatic()).isFalse();
        });
        var lease=claim(SITE);
        inbox.receipt(SITE,token(SITE),new Receipt(lease.leaseId(),"PAGE","001",1,List.of(todo("A","ticket-1","总结"))));
        assertThat(inbox.inbox(Map.of()).items()).isEmpty();
        var done=new Receipt(lease.leaseId(),"READY","001",2,List.of(todo("B","ticket-1","复盘")));
        inbox.receipt(SITE,token(SITE),done);
        var page=inbox.inbox(Map.of("keyword","总结","size",1));
        assertThat(page.allTotal()).isEqualTo(2);
        assertThat(page.total()).isOne();
        assertThat(page.items()).singleElement().satisfies(item->{
            assertThat(item.tenantId()).isEqualTo(SITE);
            assertThat(item.url()).isEqualTo("https://tasks.example.com/ticket/ticket-1");
            assertThat(item.description()).isEqualTo("个人说明");
            assertThat(item.actions()).isEmpty();
            assertThat(item.automation()).isNull();
        });
        assertThat(db.queryForList("select 1 from team_tenant where id='personal'")).isEmpty();
        assertThat(db.queryForList("select 1 from team_member where username='employee'")).isEmpty();
        assertThat(db.queryForObject("select personal_owner from team_wetask_todo_read where tenant_id is null",String.class))
                .isEqualTo("employee");
        assertThatThrownBy(()->inbox.receipt(SITE,token(SITE),done)).isInstanceOf(AccessDeniedException.class);
    }

    @Test void privateReadsNeverGrantTeamAccessNorCrewDelegation() {
        inbox.inbox(Map.of());
        publish(SITE,todo("X","ticket-9","私有"));
        assertThatThrownBy(()->inbox.inbox(Map.of("tenantId",SITE))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->inbox.requireCurrent(SITE,"X","ticket-9")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->inbox.currentForCrew(SITE,"X")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->inbox.candidates(SITE,1)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->inbox.claim(SITE,token(NORTH))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->inbox.claim(NORTH,token(SITE))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->policy.authorize(SITE,"wetask",token(SITE))).isInstanceOf(AccessDeniedException.class);
    }

    @Test void neverReadAnotherUsersSnapshotOrAcceptAnEmployeeMismatch() {
        inbox.inbox(Map.of());
        publish(SITE,todo("X","ticket-9","私有"));
        db.update("insert into user_account(username,password_hash,role,created_at) values('other','unused','USER',current_timestamp)");
        try (var ignored=ActorContext.bind("other")) {
            assertThat(inbox.inbox(Map.of()).items()).isEmpty();
            var lease=(Claim)inbox.claim(SITE,token(SITE));
            assertThat(lease.employeeId()).isEqualTo("002");
            inbox.receipt(SITE,token(SITE),new Receipt(lease.leaseId(),"READY","002",1,List.of(todo("X","ticket-9","私有"))));
            var rejected=inbox.inbox(Map.of());
            assertThat(rejected.items()).isEmpty();
            assertThat(rejected.sources().getFirst().state()).isEqualTo("MISMATCH");
        }
        assertThat(inbox.inbox(Map.of()).items()).hasSize(1);
    }

    @Test void singlePersonalEntryKeepsCurrentTeamCapabilitiesWithoutExportingPrivateTasks() {
        join(NORTH);
        join(SOUTH);
        inbox.inbox(Map.of());
        publish(SITE,todo("A","ticket-1","个人副本"),todo("B","ticket-1","仅本人"));
        publish(NORTH,todo("A","ticket-1","北区"));
        publish(SOUTH,todo("A","ticket-1","南区"));
        var page=inbox.inbox(Map.of("size",1));
        assertThat(page.allTotal()).isEqualTo(2);
        assertThat(page.items()).singleElement().satisfies(item->{
            assertThat(item.tenantId()).isEqualTo(NORTH);
            assertThat(item.actions()).containsExactly("PROGRESS","SUBMIT");
            assertThat(item.version()).isEqualTo(7L);
        });
        assertThat(inbox.inbox(Map.of("page",2,"size",1)).items()).extracting(Item::projectKey).containsExactly("B");
        assertThat(inbox.inbox(Map.of("keyword","个人副本")).total()).isZero();
        assertThat(inbox.inbox(Map.of("tenantId",SOUTH)).items()).extracting(Item::title).containsExactly("待办南区");
        db.update("update team_member set enabled=false,version=version+1 where tenant_id=?",NORTH);
        assertThat(inbox.inbox(Map.of("keyword","南区")).items()).extracting(Item::tenantId).containsExactly(SOUTH);
        db.update("update team_member set enabled=false,version=version+1 where tenant_id=?",SOUTH);
        var remaining=inbox.inbox(Map.of());
        assertThat(remaining.items()).hasSize(2).allMatch(item->item.tenantId().equals(SITE) && item.actions().isEmpty());
        assertThatThrownBy(()->inbox.inbox(Map.of("tenantId",NORTH))).isInstanceOf(AccessDeniedException.class);
    }

    @Test void matchingNumbersInUnrelatedWeTaskInstancesRemainDistinct() {
        join(EXTERNAL);
        join(NORTH);
        inbox.inbox(Map.of());
        publish(SITE,todo("A","t-1","个人副本"));
        publish(NORTH,todo("A","t-1","北区"));
        publish(EXTERNAL,todo("A","t-1","其他实例"));
        assertThat(inbox.inbox(Map.of()).items()).extracting(Item::tenantId).containsExactlyInAnyOrder(NORTH,EXTERNAL);
    }

    private void finish(String tenant) {
        actions.stage(new WeTaskPersonalActions.Command(tenant,"A","t-1",7L,"SUBMIT",null,"完成核对",id(),true,null,null));
        var write=(WeTaskPersonalBridge.Claim)bridge.claim(tenant);
        bridge.receipt(tenant,new WeTaskPersonalBridge.Receipt(write.leaseId(),"SENT","001","A","t-1",8L));
        publish(tenant);
    }

    @Test void writeInvalidatesOnlyTheMatchingEmployeeAndUpstreamSiteCopy() {
        join(NORTH);
        join(EXTERNAL);
        inbox.inbox(Map.of());
        publish(SITE,todo("A","t-1","个人副本"),todo("B","t-1","仅本人"));
        publish(NORTH,todo("A","t-1","北区"));
        publish(EXTERNAL,todo("A","t-1","另一实例"));
        finish(EXTERNAL);
        assertThat(inbox.claim(SITE,token(SITE))).isEqualTo(Map.of());
        assertThat(inbox.inbox(Map.of()).items()).hasSize(2);
        finish(NORTH);
        assertThat(inbox.inbox(Map.of()).items()).extracting(Item::projectKey).containsExactly("B");
        publish(SITE,todo("C","t-3","更新后"));
        assertThat(inbox.inbox(Map.of()).items()).extracting(Item::projectKey).containsExactly("C");
    }

    @Test void alreadyLinkedWorkRemainsOnlyInTeamInboxEvenBeforeTheTeamAdapterAnswers() {
        join(NORTH);
        db.update("""
                insert into team_task(id,tenant_id,unit_id,project_id,source_json,title,description,creator,owner,
                    reviewer,priority,criteria,status,progress,last_note,version,created_at,updated_at)
                values('linked',?,'','','{}','原任务','','employee','employee','employee','P2','','IN_PROGRESS',0,'',1,
                    current_timestamp,current_timestamp)
                """,NORTH);
        db.update("""
                insert into team_connector_link(tenant_id,task_id,external_id,employee_id,project_key,linked_at)
                values(?,'linked','t-1','001','A',current_timestamp)
                """,NORTH);
        inbox.inbox(Map.of());
        publish(SITE,todo("A","t-1","关联"),todo("B","t-1","不同项目"));
        assertThat(inbox.inbox(Map.of()).items()).extracting(Item::projectKey).containsExactly("B");
        db.update("update team_task set status='ACCEPTED' where id='linked'");
        assertThat(inbox.inbox(Map.of()).items()).hasSize(2);
    }

    @Test void sessionChangeInvalidatesInFlightReadAndOldVisibleData() {
        inbox.inbox(Map.of());
        var lease=claim(SITE);
        db.update("update user_account set session_version=session_version+1 where username='employee'");
        var stale=new Receipt(lease.leaseId(),"READY","001",1,List.of(todo("A","t-1","旧会话")));
        assertThat(inbox.receipt(SITE,token(SITE),stale)).containsEntry("accepted",false);
        assertThat(inbox.inbox(Map.of()).items()).isEmpty();
        publish(SITE,todo("A","t-1","新会话"));
        assertThat(inbox.inbox(Map.of()).items()).hasSize(1);
        db.update("update user_account set session_version=session_version+1 where username='employee'");
        assertThat(inbox.inbox(Map.of()).items()).isEmpty();
        db.update("update user_account set enabled=false where username='employee'");
        assertThat(inbox.claim(SITE,token(SITE))).isEqualTo(Map.of());
        assertThatThrownBy(()->inbox.inbox(Map.of())).isInstanceOf(AccessDeniedException.class);
    }
}
