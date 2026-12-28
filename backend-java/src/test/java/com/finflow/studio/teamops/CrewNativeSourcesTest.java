package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:crew-native;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.default-username=host","finflow.auth.default-password=native-test-password",
        "finflow.teamops.scan-start-ms=3600000","finflow.storage.root=./target/crew-native",
        "finflow.teamops.meeting-model-enabled=false","finflow.worker.base-url=http://127.0.0.1:1"})
@Transactional
class CrewNativeSourcesTest extends TeamDatabaseTest {
    private static String id() { return UUID.randomUUID().toString(); }
    private static final String TOKEN=id(), ORG="north";
    @Autowired JdbcTemplate db;
    @Autowired CrewNativeSources sources;
    @Autowired WeTaskInbox inbox;
    @Autowired TeamMeetings meetings;
    private ActorContext.Scope login;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        var file=Files.createTempFile("crew-native",".json");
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
                values(?,'host','张明','ADMIN','',true,1)
                """,ORG);
    }

    @AfterEach void close() { login.close(); }

    @Test void topicHintsCannotCreateOrOverridePrivateReadIntent() {
        assertThat(sources.applicable("MINUTES","总结星云项目最近的讨论")).isTrue();
        assertThat(sources.applicable("WETASK","星云项目有哪些我该办的事")).isTrue();
        String both="汇总星云的会议纪要和我的待办";
        assertThat(sources.applicable("MINUTES",both)).isTrue();
        assertThat(sources.applicable("WETASK",both)).isTrue();
        assertThat(sources.applicable("WETASK","结合星云会议纪要，不要去查 WeTask 待办")).isFalse();
        assertThat(sources.applicable("MINUTES","只查我的待办，不要参考会议纪要")).isFalse();
        assertThat(sources.applicable("WETASK","在网页输入“我的 WeTask 待办”")).isFalse();
        assertThat(sources.applicable("MINUTES","打开 https://example.org/会议纪要")).isFalse();
        assertThat(sources.applicable("WETASK","整理一下星云项目")).isFalse();
        assertThat(sources.applicable("MAIL","查看邮件")).isFalse();
    }

    private WeTaskInbox.Todo todo(String code,String project,String name,String title) {
        return new WeTaskInbox.Todo(code,project,"001",name,title,"进行中","P2",38,null,7L,
                "私有描述不应出现",List.of("PROGRESS","SUBMIT"));
    }

    private void snapshot() {
        inbox.inbox(Map.of("tenantId",ORG));
        var lease=(WeTaskInbox.Claim)inbox.claim(ORG,"Bearer "+TOKEN);
        inbox.receipt(ORG,"Bearer "+TOKEN,new WeTaskInbox.Receipt(lease.leaseId(),"PAGE","001",1,
                IntStream.range(0,100).mapToObj(i->todo("T"+i,"A","无关项目","隐私材料")).toList()));
        inbox.receipt(ORG,"Bearer "+TOKEN,new WeTaskInbox.Receipt(lease.leaseId(),"READY","001",2,List.of(
                todo("WT-1","B","星云一期","<b>核算支出</b> 张明 https://example.org/c?k=v"),
                todo("WT-2","C","星云二期","对齐交期 user@example.org"),
                todo("WT-3","D","机密","密钥：不得读取"))));
    }

    @Test void searchEntireVerifiedInboxRedactAndRevalidateBeforeDelivery() {
        snapshot();
        String goal="星云项目有哪些我该办的事";
        var result=sources.read(ORG,"WETASK",goal);
        assertThat(result.text()).contains("星云一期","星云二期","核算支出","对齐交期","38%")
                .doesNotContain("张明","example.org","<b>","隐私材料","私有描述","不得读取");
        assertThat(result.proof()).matches("[0-9a-f]{64}");
        assertThat(result.toString()).doesNotContain("核算支出",result.proof());
        sources.verify(ORG,"WETASK",goal,result.proof());
        assertThatThrownBy(()->sources.verify(ORG,"WETASK","列出星云项目待办",result.proof()))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(sources.read(ORG,"WETASK","查工单 WT-2").text()).contains("对齐交期").doesNotContain("核算支出");
        assertThatThrownBy(()->sources.read(ORG,"WETASK","查工单 WT-3")).isInstanceOf(IllegalStateException.class);
        db.update("update team_wetask_todo_item set source_version=8 where external_id='WT-1'");
        assertThatThrownBy(()->sources.verify(ORG,"WETASK",goal,result.proof())).isInstanceOf(AccessDeniedException.class);
    }

    @Test void ownProgressCannotInvalidateOtherProjectsEvidence() {
        snapshot();
        // External ticket numbers may coincide across projects.
        db.update("update team_wetask_todo_item set external_id='WT-1' where project_key='C'");
        var self=inbox.requireCurrent(ORG,"B","WT-1");
        String goal="星云项目有哪些我该办的事";
        var result=sources.read(ORG,"WETASK",goal,self);
        assertThat(result.text()).contains("星云二期","对齐交期").doesNotContain("星云一期","核算支出");
        assertThat(sources.read(ORG,"WETASK",goal).text()).contains("星云一期","星云二期");
        db.update("update team_wetask_todo_item set progress=50,source_version=8 where project_key='B'");
        var latest=inbox.requireCurrent(ORG,"B","WT-1",8);
        sources.verify(ORG,"WETASK",goal,result.proof(),latest);
        assertThatThrownBy(()->sources.verify(ORG,"WETASK",goal,result.proof())).isInstanceOf(AccessDeniedException.class);
        db.update("update team_wetask_todo_item set source_version=9 where project_key='C'");
        assertThatThrownBy(()->sources.verify(ORG,"WETASK",goal,result.proof(),latest)).isInstanceOf(AccessDeniedException.class);
    }

    @Test void noCrossAccountOrExpiredRead() {
        snapshot();
        String goal="列出我的 WeTask 待办";
        var result=sources.read(ORG,"WETASK",goal);
        assertThat(result.text()).contains("隐私材料").doesNotContain("私有描述");
        try (var ignored=ActorContext.bind("default")) {
            assertThatThrownBy(()->sources.verify(ORG,"WETASK",goal,result.proof())).isInstanceOf(AccessDeniedException.class);
        }
        db.update("update team_wetask_todo_read set synced_at=?",TeamDevices.time(Instant.now().minusSeconds(360)));
        assertThatThrownBy(()->sources.verify(ORG,"WETASK",goal,result.proof())).isInstanceOf(AccessDeniedException.class);
    }

    @Test void noSnapshotRequestsAnEmployeeSyncWithoutInventingData() {
        assertThatThrownBy(()->sources.read(ORG,"WETASK","汇总一下我的 WeTask 待办生成一份周报"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("同步");
        var claim=(WeTaskInbox.Claim)inbox.claim(ORG,"Bearer "+TOKEN);
        assertThat(claim.employeeId()).isEqualTo("001");
    }

    @Test void confirmedExcerptOnlyAndVisibilityRechecked() {
        var request=new TeamMeetings.Request(id(),"","","私密逐字稿\n决策：每季度发布。",false,
                "Asia/Shanghai","星云周例会","",List.of(),false,Instant.now());
        var draft=meetings.create(ORG,request,null);
        String goal="总结星云项目最近的讨论";
        assertThatThrownBy(()->sources.read(ORG,"MINUTES",goal)).isInstanceOf(IllegalStateException.class);
        meetings.confirm(ORG,draft.id,new TeamMeetings.Confirmation(id(),draft.version,draft.minutes,true));
        var result=sources.read(ORG,"MINUTES",goal);
        assertThat(result.text()).contains("星云周例会","每季度发布").doesNotContain("私密逐字稿",draft.id);
        sources.verify(ORG,"MINUTES",goal,result.proof());
        assertThat(sources.read(ORG,"MINUTES","汇总最近的会议纪要").text()).contains("每季度发布");
        assertThat(sources.read(ORG,"MINUTES","汇总一下我的会议纪要和待办生成一份周报").text()).contains("每季度发布");
        assertThatThrownBy(()->sources.read(ORG,"MINUTES","总结未匹配项目最近的讨论")).isInstanceOf(IllegalStateException.class);
        db.update("update team_member set role='MEMBER' where tenant_id=?",ORG);
        assertThatThrownBy(()->sources.verify(ORG,"MINUTES",goal,result.proof())).isInstanceOf(AccessDeniedException.class);
    }
}
