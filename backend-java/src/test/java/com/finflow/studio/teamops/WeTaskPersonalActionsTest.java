package com.finflow.studio.teamops;

import com.finflow.studio.assistant.CrewArtifacts;
import com.finflow.studio.assistant.WeTaskCrewSessions;
import com.finflow.studio.assistant.WeTaskCrewSessions.Reviewed;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.project.ProjectService;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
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
    @Autowired WeTaskCrewSessions sessions;
    @Autowired DeliverableService files;
    @Autowired CrewArtifacts artifacts;
    @Autowired ProjectService projects;
    @Autowired tools.jackson.databind.json.JsonMapper json;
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

    @Test void searchMatchesVisibleIdentityAndProjectButNeverPrivateInstructions() {
        for (var word:List.of("核对","外部项目","ticket-1","TICKET-1","测试")) {
            var result=inbox.inbox(Map.of("keyword",word));
            assertThat(result.total()).isOne();
            assertThat(result.matching()).isOne();
            assertThat(result.items()).extracting(WeTaskInbox.Item::externalId).containsExactly("ticket-1");
        }
        for (var word:List.of("汇报进度","%","_")) {
            var page=inbox.inbox(Map.of("keyword",word));
            assertThat(page.items()).isEmpty();
            assertThat(page.total()).isZero();
            assertThat(page.allTotal()).isOne();
        }
        var review=inbox.inbox(Map.of("keyword","ticket","reviewOnly",true));
        assertThat(review.total()).isZero();
        assertThat(review.matching()).isOne();
        assertThatThrownBy(()->inbox.inbox(Map.of("keyword",List.of("A")))).isInstanceOf(IllegalArgumentException.class);
    }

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
        assertThat(db.queryForList("select 1 from team_wetask_personal_file")).isEmpty();
        assertThat(db.queryForList("select 1 from team_wetask_personal_file_part")).isEmpty();
        assertThat(db.queryForList("select 1 from team_wetask_personal_action where note is not null or file_name is not null")).isEmpty();
    }

    private record Review(String session,String run,List<Reviewed> reviewed) {
        WeTaskPersonalActions.Command submit(List<Reviewed> selection,String requestId) {
            return new WeTaskPersonalActions.Command(ORG,"A","ticket-1",7L,"SUBMIT",null,"逐份核对完成",
                    requestId,true,session,run,selection);
        }
        WeTaskPersonalActions.Command submit() { return submit(reviewed,id()); }
    }

    /** Exercise actual OOXML, immutable version storage, an employee-scoped session and the database outbox. */
    private Review review() throws Exception {
        String project=projects.create("工作交付","").id();
        String session=sessions.open(ORG,"A","ticket-1",7,project).sessionId();
        String run=id();
        var sheet=artifacts.publish(project,run,"预算","|项目|预算|\n|---|---|\n|项目一|1200|","xlsx");
        var bytes=new ByteArrayOutputStream();
        try (var doc=new XWPFDocument()) {
            doc.createParagraph().createRun().setText("完成本月预算核对");
            doc.write(bytes);
        }
        var file=files.importArtifact(project,null,"说明","docx",null,
                new MockMultipartFile("file","报告.docx",null,bytes.toByteArray()));
        var report=new CrewArtifacts.Output(project,file.id(),file.currentVersion(),file.checksum(),file.name(),file.format());
        var todo=inbox.requireCurrent(ORG,"A","ticket-1",7);
        String requirements="sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(json.writeValueAsBytes(List.of(todo.title(),todo.description()))));
        var manifest=List.of(sheet,report);
        var selection=manifest.stream().map(f->new Reviewed(f.resourceId(),f.version(),f.checksum())).toList();
        var work=Map.of("phase","已完成","log",List.of(),"output",sheet,"submitted",false,
                "wetaskVersion",7L,"wetaskRequirements",requirements,"artifacts",manifest,
                "deliveryCheck",Map.of("state","CLEAR","files",selection,"issues",List.of()));
        db.update("""
                insert into assistant_crew_run(id,session_id,owner_id,request_id,request_hash,name,title,
                    members_json,crew_json,input_text,outputs_json,completed,total,status,created_at,work_json)
                values(?,?,'host',?,?,'交付','审核','[]','{}','','[]',1,1,'SUCCEEDED',current_timestamp,?)
                """,run,session,id(),id(),json.writeValueAsString(work));
        return new Review(session,run,selection);
    }

    @Test void multiFileReviewMustIdentifyEveryVersionInOrder() throws Exception {
        var run=review();
        var selection=run.reviewed();
        var first=selection.getFirst();
        var wrongVersion=List.of(new Reviewed(first.resourceId(),2,first.checksum()),selection.getLast());
        assertThatThrownBy(()->actions.stage(run.submit(null,id()))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->actions.stage(run.submit())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->actions.stageFiles(run.submit(List.of(first),id()))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->actions.stageFiles(run.submit(selection.reversed(),id()))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->actions.stageFiles(run.submit(wrongVersion,id()))).isInstanceOf(IllegalStateException.class);
        assertThat(actions.status(KEY).state()).isEqualTo("NONE");
        purged();
    }

    @Test void reviewedFilesHaveOneLeaseOneReceiptAndNoLegacyFallback() throws Exception {
        var run=review();
        var cmd=run.submit();
        var queued=actions.stageFiles(cmd);
        assertThat(actions.stageFiles(cmd).id()).isEqualTo(queued.id());
        assertThatThrownBy(()->actions.stageFiles(run.submit(run.reviewed().reversed(),cmd.requestId())))
                .isInstanceOf(IllegalStateException.class);
        assertThat(bridge.claim(ORG)).isEqualTo(Map.of());
        var claim=(FilesClaim)bridge.filesClaim(ORG,Map.of());
        assertThat(claim.idempotencyKey()).isEqualTo(queued.id());
        assertThat(claim.attachments()).extracting(Attachment::name).containsExactly("预算.xlsx","说明.docx");
        assertThat(claim.attachmentSha256()).isEqualTo(run.reviewed().stream().map(f->f.checksum().substring(7)).toList());
        String lease=claim.leaseId();
        assertThatThrownBy(()->bridge.file(ORG,new Read(lease,0))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->bridge.filesRead(ORG,new FilesRead(lease,2,0))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->bridge.filesRead(ORG,new FilesRead(lease,0,1))).isInstanceOf(AccessDeniedException.class);
        for (int index=0;index<2;index++) {
            var part=bridge.filesRead(ORG,new FilesRead(lease,index,0));
            assertThat(part.fileIndex()).isEqualTo(index);
            assertThat(Base64.getDecoder().decode(part.content()))
                    .isEqualTo(Files.readAllBytes(files.path(run.reviewed().get(index).resourceId(),1)));
        }
        assertThatThrownBy(()->bridge.receipt(ORG,new Receipt(lease,"SENT","001","A","ticket-1",8L)))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->bridge.filesReceipt(ORG,new FilesReceipt(lease,"SENT","001","A","ticket-1",8L,
                List.of(claim.attachmentSha256().getFirst())))).isInstanceOf(AccessDeniedException.class);
        var receipt=new FilesReceipt(lease,"SENT","001","A","ticket-1",8L,claim.attachmentSha256());
        assertThat(bridge.filesReceipt(ORG,receipt)).containsEntry("state","SENT");
        assertThat(bridge.filesReceipt(ORG,receipt)).containsEntry("state","SENT");
        assertThat(actions.status(KEY).remoteVersion()).isEqualTo(8);
        assertThat(actions.stageFiles(cmd).id()).isEqualTo(queued.id());
        var refresh=(WeTaskInbox.Claim)inbox.claim(ORG,AUTH);
        inbox.receipt(ORG,AUTH,new WeTaskInbox.Receipt(refresh.leaseId(),"READY","001",1,List.of(
                new WeTaskInbox.Todo("ticket-1","A","001","外部项目","核对","进行中","",80,null,8L,
                        "请核对\n汇报进度",List.of("PROGRESS","SUBMIT")))));
        var duplicate=new WeTaskPersonalActions.Command(ORG,"A","ticket-1",8L,"SUBMIT",null,"更新后重发",
                id(),true,run.session(),run.run(),run.reviewed());
        assertThatThrownBy(()->actions.stageFiles(duplicate)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("原提交回执");
        assertThat(bridge.filesClaim(ORG,Map.of())).isEqualTo(Map.of());
        purged();
    }

    @Test void onlyADefinitiveNonWriteReleasesTheReviewedRunForFreshApproval() throws Exception {
        var run=review();
        var original=run.submit();
        var first=actions.stageFiles(original);
        var lease=(FilesClaim)bridge.filesClaim(ORG,Map.of());
        bridge.filesReceipt(ORG,new FilesReceipt(lease.leaseId(),"UNCERTAIN",null,null,null,null,null));
        assertThatThrownBy(()->actions.stageFiles(run.submit())).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("原提交回执");
        overdue();
        var lookup=(FilesClaim)bridge.filesClaim(ORG,Map.of());
        bridge.filesReceipt(ORG,new FilesReceipt(lookup.leaseId(),"FAILED",null,null,null,null,null));
        assertThat(actions.stageFiles(original).state()).isEqualTo("FAILED");
        var retry=actions.stageFiles(run.submit());
        assertThat(retry.id()).isNotEqualTo(first.id());
        assertThat(retry.state()).isEqualTo("QUEUED");
        assertThat(((FilesClaim)bridge.filesClaim(ORG,Map.of())).idempotencyKey()).isEqualTo(retry.id());
    }

    @Test void expiredMultiFileLeaseAllowsOnlyReconciliationOfTheWholeSet() throws Exception {
        var cmd=review().submit();
        actions.stageFiles(cmd);
        var first=(FilesClaim)bridge.filesClaim(ORG,Map.of());
        overdue();
        bridge.expire();
        purged();
        assertThat(actions.status(KEY).state()).isEqualTo("UNCERTAIN");
        overdue();
        assertThat(bridge.claim(ORG)).isEqualTo(Map.of());
        var retry=(FilesClaim)bridge.filesClaim(ORG,Map.of());
        assertThat(retry.verifyOnly()).isTrue();
        assertThat(retry.idempotencyKey()).isEqualTo(first.idempotencyKey());
        assertThat(retry.attachments()).isNull();
        assertThat(retry.note()).isNull();
        assertThat(retry.attachmentSha256()).isEqualTo(first.attachmentSha256());
        assertThatThrownBy(()->bridge.filesRead(ORG,new FilesRead(retry.leaseId(),0,0))).isInstanceOf(AccessDeniedException.class);
        bridge.filesReceipt(ORG,new FilesReceipt(retry.leaseId(),"SENT","001","A","ticket-1",8L,first.attachmentSha256()));
        assertThat(actions.status(KEY).state()).isEqualTo("SENT");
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
