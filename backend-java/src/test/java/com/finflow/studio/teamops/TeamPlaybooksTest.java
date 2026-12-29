package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.finflow.studio.teamops.TeamOrgService.*;
import static com.finflow.studio.teamops.TeamPlaybooks.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:team-playbooks;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/playbooks-test",
        "finflow.teamops.scan-start-ms=3600000"
})
class TeamPlaybooksTest extends TeamDatabaseTest {
    @Autowired TeamPlaybooks books;
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired TaskService tasks;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    ActorContext.Scope principal;
    String tenant, project, unit, owner, reader, outsider;
    TaskModels.Task task;
    final Content content = new Content("月末核对","跨期数据","依次汇总、比对差额","差异全部解释","先统一计量单位");
    String key() { return UUID.randomUUID().toString(); }

    String enroll(String name) {
        String id = accounts.accept(accounts.invite("u"+key(),false).token(),key());
        org.member(tenant,new EditMember(id,name,"MEMBER",unit,"",List.of(),"",true,List.of(),0,key(),true));
        return id;
    }

    @BeforeEach void setup() {
        principal = ActorContext.bind("default");
        tenant = org.create(new CreateTenant("产品组",key(),true)).id();
        unit = org.unit(tenant,new EditUnit(null,"平台","","TEAM",0,key(),true)).id();
        owner = enroll("小陈");
        reader = enroll("小林");
        outsider = enroll("小刘");
        project = org.project(tenant,new EditProject("","改版",unit,"default","目标","ACTIVE",List.of(owner,reader),
                null,null,List.of(),0,0,key(),true)).id();
        task = tasks.create(tenant,new TaskModels.Input("原始任务","内部原始说明",unit,project,null,List.of(),
                owner,"default",List.of(),"P2",Instant.now().plusSeconds(86400),"原检查要求",null,null,key(),true)).task();
    }
    @AfterEach void close() { principal.close(); }

    void transition(String action) {
        var fields = Map.of("version",task.version,"action",action,"confirmed",true,"requestId",key(),
                "note",action.equals("SUBMIT") ? "个人提交段落" : "任务记录","noEvidenceReason","现场核对",
                "reason",action.equals("RETURN") ? "检查未通过" : "");
        task = tasks.act(tenant,task.id,json.convertValue(fields,TaskModels.Command.class)).task();
    }
    void accept() {
        try (var user = ActorContext.bind(owner)) { transition("CLAIM"); transition("SUBMIT"); }
        transition("ACCEPT");
    }
    Submit proposal(int base, boolean publish) {
        return new Submit(key(),task.id,task.version,base,content,30,publish,true);
    }
    Action action(Item item, String action) {
        return new Action(key(),item.version(),action,"请明确操作范围",true);
    }
    List<Item> entries(String view) { return books.list(tenant,"",view,"",1).getBody().items(); }

    @Test void onlyOwnAcceptedTextIsPreviewedAndMembersNeverGainSourceAccess() {
        assertThatThrownBy(() -> books.draft(tenant,task.id)).isInstanceOf(AccessDeniedException.class);
        accept();
        var draft = books.draft(tenant,task.id);
        assertThat(draft.getHeaders().getCacheControl()).contains("no-store");
        assertThat(draft.getBody().submitted()).isEmpty();
        Item pending;
        try (var user = ActorContext.bind(owner)) {
            var mine = books.draft(tenant,task.id).getBody();
            assertThat(mine.submitted()).isEqualTo("个人提交段落");
            assertThat(mine.content().steps()).isEmpty();
            assertThatThrownBy(() -> books.submit(tenant,proposal(0,true))).isInstanceOf(AccessDeniedException.class);
            var command = proposal(0,false);
            pending = books.submit(tenant,command).getBody();
            assertThat(books.submit(tenant,command).getBody()).isEqualTo(pending);
            assertThatThrownBy(() -> books.act(tenant,pending.id(),action(pending,"APPROVE")))
                    .isInstanceOf(AccessDeniedException.class);
        }
        try (var user = ActorContext.bind(reader)) {
            assertThat(entries("LIBRARY")).isEmpty();
            assertThat(entries("REVIEW")).isEmpty();
            assertThat(entries("HISTORY")).isEmpty();
            assertThatThrownBy(() -> books.draft(tenant,task.id)).isInstanceOf(AccessDeniedException.class);
        }
        assertThat(entries("REVIEW")).hasSize(1);
        var approve = action(pending,"APPROVE");
        var published = books.act(tenant,pending.id(),approve).getBody();
        assertThat(published.reviewer()).isEqualTo("default");
        assertThat(published.taskId()).isEqualTo(task.id);
        assertThat(books.act(tenant,pending.id(),approve).getBody().state()).isEqualTo("PUBLISHED");
        try (var user = ActorContext.bind(reader)) {
            assertThat(books.list(tenant,project,"LIBRARY","计量",1).getBody().items()).hasSize(1);
            assertThat(books.list(tenant,project,"LIBRARY","%",1).getBody().items()).isEmpty();
            var knowledge=books.knowledge(tenant,project,"汇总");
            assertThat(knowledge.items()).hasSize(1);
            var source=knowledge.items().getFirst();
            assertThat(source.kind()).isEqualTo("method");
            assertThat(source.project()).isEqualTo("改版");
            assertThat(source.version()).isOne();
            assertThat(source.excerpt()).contains("差异全部解释");
            assertThat(json.writeValueAsString(knowledge)).doesNotContain("个人提交段落","原始任务",task.id);
            var readable = entries("LIBRARY").getFirst();
            assertThat(readable.taskId()).isEmpty();
            assertThat(json.writeValueAsString(readable)).doesNotContain("原始任务","个人提交段落","原检查要求","内部原始说明");
            assertThatThrownBy(() -> books.act(tenant,pending.id(),action(pending,"TASK"))).isInstanceOf(AccessDeniedException.class);
            var use = action(readable,"AGENT");
            assertThat(books.act(tenant,pending.id(),use).getBody().uses()).isOne();
            assertThat(books.act(tenant,pending.id(),use).getBody().uses()).isOne();
        }
        assertThat(db.queryForList("select details from team_event where tenant_id=? and kind='playbook'",String.class,tenant))
                .allSatisfy(value -> assertThat(value).doesNotContain("个人提交段落","月末核对","计量"));
    }

    @Test void immutableVersionsReturnWithdrawAndExpireWithoutRevivingOlderContent() {
        accept();
        var v1 = books.submit(tenant,proposal(0,true)).getBody();
        assertThat(books.act(tenant,v1.id(),action(v1,"TASK")).getBody().uses()).isOne();
        assertThatThrownBy(() -> books.submit(tenant,proposal(0,true))).isInstanceOf(IllegalStateException.class);
        Item v2;
        try (var user = ActorContext.bind(owner)) { v2 = books.submit(tenant,proposal(1,false)).getBody(); }
        assertThatThrownBy(() -> books.submit(tenant,proposal(2,true))).isInstanceOf(IllegalStateException.class);
        assertThat(books.act(tenant,v2.id(),action(v2,"RETURN")).getBody().feedback()).isEqualTo("请明确操作范围");
        assertThat(entries("LIBRARY")).extracting(Item::version).containsExactly(1);
        var v3 = books.submit(tenant,proposal(2,true)).getBody();
        assertThat(entries("HISTORY")).extracting(Item::state).containsExactlyInAnyOrder("SUPERSEDED","RETURNED","PUBLISHED");
        assertThatThrownBy(() -> books.act(tenant,v1.id(),action(v1,"AGENT"))).isInstanceOf(IllegalStateException.class);
        db.update("update team_playbook set expires_at=? where tenant_id=? and id=?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(1)),tenant,v3.id());
        assertThat(entries("LIBRARY")).isEmpty();
        assertThatThrownBy(() -> books.act(tenant,v3.id(),action(v3,"AGENT"))).isInstanceOf(IllegalStateException.class);
        assertThat(books.knowledge(tenant,project,"汇总").items()).isEmpty();
        var v4 = books.submit(tenant,proposal(3,true)).getBody();
        books.act(tenant,v4.id(),action(v4,"WITHDRAW"));
        assertThat(entries("LIBRARY")).isEmpty();
        try (var user = ActorContext.bind(owner)) {
            var next = books.draft(tenant,task.id).getBody();
            assertThat(next.latest()).isNull();
            assertThat(next.baseVersion()).isEqualTo(4);
        }
    }

    @Test void rechecksSourceTenantAndCurrentProjectMembershipOnReplay() {
        accept();
        var other = org.create(new CreateTenant("其他租户",key(),true)).id();
        assertThatThrownBy(() -> books.draft(other,task.id)).isInstanceOf(AccessDeniedException.class);
        var item = books.submit(tenant,proposal(0,true)).getBody();
        assertThatThrownBy(() -> books.act(other,item.id(),action(item,"TASK"))).isInstanceOf(AccessDeniedException.class);
        try (var user = ActorContext.bind(outsider)) {
            assertThat(entries("LIBRARY")).isEmpty();
            assertThatThrownBy(() -> books.act(tenant,item.id(),action(item,"AGENT"))).isInstanceOf(AccessDeniedException.class);
        }
        try (var user = ActorContext.bind(reader)) {
            var use = action(item,"AGENT");
            books.act(tenant,item.id(),use);
            db.update("delete from team_project_member where tenant_id=? and project_id=? and username=?",tenant,project,reader);
            assertThat(entries("LIBRARY")).isEmpty();
            assertThatThrownBy(() -> books.act(tenant,item.id(),use)).isInstanceOf(AccessDeniedException.class);
        }
    }

    TaskModels.Input prefilled(String receipt, int version, String projectId, boolean confirmed) {
        return new TaskModels.Input("来自方法的任务","私有补充",unit,projectId,null,List.of(),
                owner,"default",List.of(),"P2",Instant.now().plusSeconds(86400),content.checks(),null,null,
                key(),confirmed,null,"playbook",receipt+":"+version);
    }

    @Test void onlyConfirmedTasksCountAndFeedbackStaysWithEdition() {
        accept();
        var original = task;
        var edition = books.submit(tenant,proposal(0,true)).getBody();
        var prefill = action(edition,"TASK");
        var receipt = books.act(tenant,edition.id(),prefill).getBody().prefillId();
        assertThat(receipt).isNotBlank();
        assertThat(books.act(tenant,edition.id(),prefill).getBody().prefillId()).isEqualTo(receipt);
        assertThat(entries("LIBRARY").getFirst().prefillId()).isNull();
        var create = prefilled(receipt,1,project,false);
        task = tasks.create(tenant,create).task();
        assertThat(tasks.create(tenant,create).task().id).isEqualTo(task.id);
        assertThatThrownBy(() -> tasks.create(tenant,prefilled(receipt,1,project,true))).hasMessageContaining("已创建");
        assertThat(books.list(tenant,project,"LIBRARY","",1).getBody().outcomes().get(edition.id()).tasks()).isZero();
        transition("CONFIRM");
        try (var user = ActorContext.bind(owner)) { transition("CLAIM"); transition("SUBMIT"); }
        for (int i=0; i<2; i++) {
            transition("RETURN");
            try (var user = ActorContext.bind(owner)) { transition("SUBMIT"); }
        }
        transition("ACCEPT");
        var another = books.act(tenant,edition.id(),action(edition,"TASK")).getBody();
        task = tasks.create(tenant,prefilled(another.prefillId(),1,project,true)).task();
        accept();
        task = original;
        var second = books.submit(tenant,proposal(1,true)).getBody();
        var page = books.list(tenant,project,"HISTORY","",1).getBody();
        var result = page.outcomes().get(edition.id());
        assertThat(result.averageSeconds()).isNotNull().isNotNegative();
        assertThat(result).isEqualTo(new Outcomes(2,0,2,1,0,1,2,result.averageSeconds()));
        assertThat(page.outcomes().get(second.id()).tasks()).isZero();
        assertThat(json.writeValueAsString(page.outcomes())).doesNotContain(receipt,"私有补充",owner,"个人提交段落");
        try (var user = ActorContext.bind(reader)) {
            assertThat(books.list(tenant,project,"LIBRARY","",1).getBody().outcomes()).isEmpty();
        }
    }

    @Test void prefillIsBoundToActorProjectAndPublishedEditionEvenOnDraftConfirmation() {
        accept();
        var edition = books.submit(tenant,proposal(0,true)).getBody();
        var receipt = books.act(tenant,edition.id(),action(edition,"TASK")).getBody().prefillId();
        String other = org.project(tenant,new EditProject("","另一个项目",unit,"default","目标","ACTIVE",List.of(owner),
                null,null,List.of(),0,0,key(),true)).id();
        assertThatThrownBy(() -> tasks.create(tenant,prefilled(receipt,1,other,true))).hasMessageContaining("失效");
        assertThatThrownBy(() -> tasks.create(tenant,prefilled(receipt,2,project,true))).hasMessageContaining("失效");
        assertThatThrownBy(() -> tasks.create(tenant,prefilled(edition.id(),1,project,true))).hasMessageContaining("失效");
        try (var user = ActorContext.bind(reader)) {
            assertThatThrownBy(() -> tasks.create(tenant,prefilled(receipt,1,project,true))).isInstanceOf(AccessDeniedException.class);
        }
        var draft = tasks.create(tenant,prefilled(receipt,1,project,false)).task();
        var unused = books.act(tenant,edition.id(),action(edition,"TASK")).getBody().prefillId();
        books.submit(tenant,proposal(1,true));
        assertThatThrownBy(() -> tasks.create(tenant,prefilled(unused,1,project,true))).hasMessageContaining("失效");
        task = draft;
        assertThatThrownBy(() -> transition("CONFIRM")).hasMessageContaining("失效");
        assertThat(books.list(tenant,project,"HISTORY","",1).getBody().outcomes().get(edition.id()).tasks()).isZero();
    }

    @Test void unsafeOrUnconfirmedContentCannotEnterReviewOrAudit() {
        accept();
        for (String bad : List.of("https://内部.example/资料","token=private","13800000000","a@example.org","机密")) {
            var unsafe = new Content("方法","场景",bad,"标准","");
            assertThatThrownBy(() -> books.submit(tenant,new Submit(key(),task.id,task.version,0,unsafe,90,true,true)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> books.submit(tenant,new Submit(key(),task.id,task.version,0,content,90,true,false)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(entries("HISTORY")).isEmpty();
    }

    @Test void pagesOnlyVisibleEditionsAndFiltersBeforePagination() {
        accept();
        for (int i = 0; i < 13; i++) books.submit(tenant,proposal(i,true));
        var first = books.list(tenant,project,"HISTORY","比对",1).getBody();
        var next = books.list(tenant,project,"HISTORY","比对",2).getBody();
        assertThat(first.more()).isTrue();
        assertThat(first.items()).hasSize(12);
        assertThat(next.more()).isFalse();
        assertThat(next.items()).hasSize(1).doesNotContainAnyElementsOf(first.items());
        assertThat(books.list(tenant,project,"HISTORY","不匹配",1).getBody().more()).isFalse();
        try (var user = ActorContext.bind(reader)) {
            assertThat(entries("HISTORY")).isEmpty();
            assertThat(entries("LIBRARY")).extracting(Item::version).containsExactly(13);
        }
    }
}
