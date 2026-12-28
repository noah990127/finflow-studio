package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static com.finflow.studio.teamops.WeTaskPersonalBridge.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:wt-personal;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.default-username=host","finflow.auth.default-password=personal-test-password",
        "finflow.teamops.scan-start-ms=3600000","finflow.storage.root=./target/wetask-personal"})
@Transactional
class WeTaskPersonalActionsTest extends TeamDatabaseTest {
    private static String id() { return UUID.randomUUID().toString(); }
    private static final String SECRET=id();
    private static final String AUTH="Bearer "+SECRET;
    private static final String ORG="north";
    private static final WeTaskPersonalActions.Key KEY=new WeTaskPersonalActions.Key(ORG,"A","ticket-1");
    @Autowired JdbcTemplate db;
    @Autowired WeTaskInbox inbox;
    @Autowired WeTaskPersonalActions actions;
    @Autowired WeTaskPersonalBridge bridge;
    private ActorContext.Scope login;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        var file=Files.createTempFile("personal-actions",".json");
        file.toFile().deleteOnExit();
        Files.writeString(file,"""
                {"tenants":{"north":{"wetaskToken":"%s","wetaskWorkspace":true,"people":{"host":{"employeeId":"001"}}}}}
                """.formatted(SECRET));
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
        inbox.inbox(Map.of());
        var read=(WeTaskInbox.Claim)inbox.claim(ORG,AUTH);
        inbox.receipt(ORG,AUTH,new WeTaskInbox.Receipt(read.leaseId(),"READY","001",1,List.of(
                new WeTaskInbox.Todo("ticket-1","A","001","外部项目","核对","进行中","",0,null,7L,
                        "请核对\n汇报进度",List.of("PROGRESS","SUBMIT")))));
    }

    @AfterEach void end() { login.close(); }

    private WeTaskPersonalActions.Command command() {
        return new WeTaskPersonalActions.Command(ORG,"A","ticket-1",7L,"SUBMIT",null,"成果备注",id(),true,null,null);
    }

    private void upload() {
        actions.upload(command(),new MockMultipartFile("file","result.csv","text/csv",
                "subject,value\ntotal,16".getBytes(StandardCharsets.UTF_8)));
    }

    private void overdue() {
        db.update("update team_wetask_personal_action set due_at=current_timestamp-interval '1' hour");
    }

    private void purged() {
        assertThat(db.queryForList("select 1 from team_wetask_personal_part")).isEmpty();
        assertThat(db.queryForList("select 1 from team_wetask_personal_action where note is not null or file_name is not null")).isEmpty();
    }

    @Test void unknownIsLookupOnlyAndOriginalKeyIsStable() {
        upload();
        var first=(Claim)bridge.claim(ORG);
        assertThat(first.verifyOnly()).isFalse();
        assertThat(first.attachment()).isNotNull();
        assertThat(first.note()).isEqualTo("成果备注");
        assertThat(bridge.claim(ORG)).isEqualTo(Map.of());
        bridge.receipt(ORG,new Receipt(first.leaseId(),"UNCERTAIN",null,null,null,null));
        purged();
        assertThat(actions.status(KEY).state()).isEqualTo("UNCERTAIN");
        assertThatThrownBy(()->actions.stage(command())).isInstanceOf(IllegalStateException.class);
        overdue();
        var retry=(Claim)bridge.claim(ORG);
        assertThat(retry.verifyOnly()).isTrue();
        assertThat(retry.note()).isNull();
        assertThat(retry.attachment()).isNull();
        assertThat(retry.idempotencyKey()).isEqualTo(first.idempotencyKey());
        assertThat(retry.leaseId()).isNotEqualTo(first.leaseId());
        assertThatThrownBy(()->bridge.file(ORG,new Read(retry.leaseId(),0))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->bridge.receipt(ORG,new Receipt(first.leaseId(),"SENT","001","A","ticket-1",8L)))
                .isInstanceOf(AccessDeniedException.class);
        bridge.receipt(ORG,new Receipt(retry.leaseId(),"SENT","001","A","ticket-1",8L));
        assertThat(actions.status(KEY).remoteVersion()).isEqualTo(8L);
        assertThat(bridge.claim(ORG)).isEqualTo(Map.of());
    }

    @Test void lostLeaseAndAbandonedPayloadExpireWithoutRepeatingTheWrite() {
        upload();
        var first=(Claim)bridge.claim(ORG);
        overdue();
        bridge.expire();
        purged();
        assertThat(actions.status(KEY).state()).isEqualTo("UNCERTAIN");
        overdue();
        var check=(Claim)bridge.claim(ORG);
        assertThat(check.verifyOnly()).isTrue();
        assertThat(check.idempotencyKey()).isEqualTo(first.idempotencyKey());
        bridge.receipt(ORG,new Receipt(check.leaseId(),"FAILED",null,null,null,null));
        upload();
        overdue();
        bridge.expire();
        purged();
        assertThat(actions.status(KEY).state()).isEqualTo("FAILED");
        assertThat(bridge.claim(ORG)).isEqualTo(Map.of());
    }

    @Test void newMembershipCannotInheritThePreviousEmployeesGrant() {
        upload();
        db.update("update team_member set version=version+1 where tenant_id=?",ORG);
        assertThat(bridge.claim(ORG)).isEqualTo(Map.of());
        assertThat(actions.status(KEY).state()).isEqualTo("REVOKED");
        purged();
        assertThatThrownBy(()->actions.stage(command())).isInstanceOf(AccessDeniedException.class);
    }

    @Test void aPreviousAssigneesLinkDoesNotBlockTheCurrentEmployeesPrivateWork() {
        db.update("""
                insert into team_task(id,tenant_id,unit_id,project_id,source_json,title,description,creator,owner,
                    reviewer,priority,criteria,status,progress,last_note,version,created_at,updated_at)
                values('prior',?,'','','{}','原任务','','other','other','other','P2','','IN_PROGRESS',0,'',1,
                    current_timestamp,current_timestamp)
                """,ORG);
        db.update("""
                insert into team_connector_link(tenant_id,task_id,external_id,employee_id,project_key,linked_at)
                values(?,'prior','ticket-1','002','A',current_timestamp)
                """,ORG);
        upload();
        var lease=(Claim)bridge.claim(ORG);
        assertThat(lease.employeeId()).isEqualTo("001");
        assertThat(bridge.file(ORG,new Read(lease.leaseId(),0)).content()).isNotBlank();
        db.update("update team_task set owner='host' where tenant_id=? and id='prior'",ORG);
        assertThatThrownBy(()->bridge.file(ORG,new Read(lease.leaseId(),0))).isInstanceOf(AccessDeniedException.class);
    }

    @Test void snapshotRevocationAlsoStopsFileReads() {
        upload();
        var lease=(Claim)bridge.claim(ORG);
        db.update("update team_wetask_todo_read set state='LOGIN_REQUIRED'");
        assertThatThrownBy(()->bridge.file(ORG,new Read(lease.leaseId(),0))).isInstanceOf(AccessDeniedException.class);
    }

    @Test void conflictForcesANewSnapshotAndCannotBeRetriedAgainstSameRevision() {
        actions.stage(command());
        var lease=(Claim)bridge.claim(ORG);
        bridge.receipt(ORG,new Receipt(lease.leaseId(),"CONFLICT",null,null,null,null));
        assertThat(inbox.claim(ORG,AUTH)).isInstanceOf(WeTaskInbox.Claim.class);
        assertThatThrownBy(()->actions.stage(command())).isInstanceOf(IllegalStateException.class);
        assertThat(bridge.claim(ORG)).isEqualTo(Map.of());
    }
}
