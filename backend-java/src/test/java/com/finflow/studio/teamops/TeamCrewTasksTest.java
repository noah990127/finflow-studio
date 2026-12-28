package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.teamops.TaskModels.Command;
import com.finflow.studio.teamops.TaskModels.Input;
import com.finflow.studio.teamops.TaskModels.Task;
import com.finflow.studio.teamops.TeamCrewTasks.Target;
import com.finflow.studio.teamops.TeamOrgService.CreateTenant;
import com.finflow.studio.teamops.TeamOrgService.EditMember;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:team-crew-tasks;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/team-crew-tasks","finflow.storage.provider=local",
        "finflow.teamops.scan-start-ms=3600000"})
class TeamCrewTasksTest extends TeamDatabaseTest {
    @Autowired TeamCrewTasks bridge;
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired TeamGovernanceController governance;
    @Autowired TaskService tasks;
    @Autowired ProjectService projects;
    @Autowired DeliverableService deliverables;
    @Autowired TeamEvidence evidence;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate tx;

    private static final String NAME = "核查员 → 主笔";
    private static final Map<String,Object> SNAPSHOT = Map.of("executor","direct-api-v2","tools",List.of(),
            "model","work-model","hash","a".repeat(64));
    private String tenant, owner;
    private Task task;
    private final String run = key();

    private static String key() { return UUID.randomUUID().toString(); }

    private String member(String label) {
        String login = accounts.accept(accounts.invite("u"+key(),false).token(), key());
        org.member(tenant,new EditMember(login,label,"MEMBER","","",List.of(),"",true,List.of(),0,key(),true));
        return login;
    }

    private Task create(String description) {
        return tasks.create(tenant,new Input("区域报告",description,"","",null,List.of(),owner,
                "default",List.of(),"P2",Instant.now().plusSeconds(86400),"含核对记录",null,null,key(),true)).task();
    }

    @BeforeEach void setup() {
        try (var admin = ActorContext.bind("default")) {
            tenant = org.create(new CreateTenant("交付组",key(),true)).id();
            owner = member("王海");
            task = create("王海统计销售额，联系 sales@example.org 参见 https://example.org/path");
        }
    }

    private Target target() { return new Target(tenant,task.id,task.version,"SUBMIT"); }

    private Task latest() { return tasks.detail(tenant,task.id).task(); }

    @ParameterizedTest
    @ValueSource(strings = {"SUBMIT","REVIEW"})
    void ownerDelegatesOnceAndReviewerIndependentlyChecksExactDocument(String mode) throws Exception {
        Target submitted;
        byte[] original;
        try (var user = ActorContext.bind(owner)) {
            assertThat(bridge.context(target())).contains("区域报告","销售额","含核对记录","[成员]","[邮箱]","[链接]")
                    .doesNotContain("王海","sales@example.org","example.org/path");
            var initial = new Target(tenant,task.id,task.version,mode);
            assertThatThrownBy(() -> bridge.checkExecution(initial)).isInstanceOf(IllegalStateException.class);
            Target ready = bridge.claim(initial,run,NAME);
            assertThat(bridge.claim(initial,run,NAME)).isEqualTo(ready);
            assertThat(bridge.claim(ready,run,NAME)).isEqualTo(ready);
            assertThatThrownBy(() -> bridge.claim(initial,run,"其他成员"))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(latest().status).isEqualTo("IN_PROGRESS");
            bridge.checkExecution(ready);
            var progress = new Command("PROGRESS",ready.version(),key(),true,"",83,
                    "已完成模型步骤","",null,"","",null,"",null,null,null);
            assertThatThrownBy(() -> tasks.actForMember(tenant,task.id,progress,mode))
                    .isInstanceOf(AccessDeniedException.class);
            assertThat(latest().progress).isZero();
            var project = projects.create("个人工作","").id();
            try (var doc = new XWPFDocument(); var bytes = new ByteArrayOutputStream()) {
                doc.createParagraph().createRun().setText("季度核对记录");
                doc.write(bytes);
                original = bytes.toByteArray();
            }
            var file = deliverables.importArtifact(project,null,"季度报告","docx","{}",
                    new MockMultipartFile("file","report.docx","application/vnd.openxmlformats-officedocument.wordprocessingml.document",original));
            assertThatThrownBy(() -> bridge.submit(ready,run,NAME,project,file.id(),1,"wrong"))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(latest().version).isEqualTo(ready.version());
            submitted = bridge.submit(ready,run,NAME,project,file.id(),file.currentVersion(),file.checksum());
            assertThat(bridge.submit(ready,run,NAME,project,file.id(),file.currentVersion(),file.checksum())).isEqualTo(submitted);
            assertThat(latest().status).isEqualTo("SUBMITTED");
            assertThat(latest().actions).doesNotContain("ACCEPT");
            assertThatThrownBy(() -> bridge.check(submitted)).isInstanceOf(IllegalStateException.class);
            deliverables.delete(file.id());
        }
        try (var admin = ActorContext.bind("default")) {
            assertThat(evidence.download(tenant,task.id,submitted.version()).bytes()).isEqualTo(original);
            var history = tasks.detail(tenant,task.id).history().stream().filter(a -> a.actor().equals(owner)).toList();
            assertThat(history).extracting(TaskModels.Activity::action).containsExactly("SUBMIT","CLAIM");
            assertThat(history).allSatisfy(action -> {
                assertThat(action.actor()).isEqualTo(owner);
                assertThat(action.note()).contains("AI 成员",NAME,"受负责人委托");
            });
            assertThat(db.queryForObject("""
                    select count(*) from team_event where tenant_id=? and aggregate_id=? and actor=?
                    and details like '%aiMemberDelegation%'
                    """,Integer.class,tenant,task.id,owner)).isEqualTo(2);
            var result = tasks.act(tenant,task.id,new Command("ACCEPT",submitted.version(),key(),true,"",null,
                    "核验通过","",null,"","",null,"",null,null,null));
            assertThat(result.task().status).isEqualTo("ACCEPTED");
        }
        try (var user = ActorContext.bind(owner)) {
            assertThat(bridge.owned(tenant,task.id)).isTrue();
        }
    }

    @Test void allReviewedFilesBelongToOneDeliveryVersionAndOneReviewerDecision() throws Exception {
        Target submitted;
        try (var user=ActorContext.bind(owner)) {
            var ready=bridge.claim(new Target(tenant,task.id,task.version,"REVIEW"),run,NAME);
            var project=projects.create("个人工作","").id();
            var picks=new java.util.ArrayList<TaskModels.OutputSelection>();
            for (int i=0;i<2;i++) {
                try (var doc=new XWPFDocument(); var bytes=new ByteArrayOutputStream()) {
                    doc.createParagraph().createRun().setText("核查记录 "+i);
                    doc.write(bytes);
                    var resource=deliverables.importArtifact(project,null,"季度报告 "+i,"docx","{}",
                            new MockMultipartFile("file","report.docx","application/vnd.openxmlformats-officedocument.wordprocessingml.document",bytes.toByteArray()));
                    picks.add(new TaskModels.OutputSelection(project,resource.id(),1,resource.checksum(),true));
                }
            }
            var invalid=new TaskModels.OutputSelection(project,picks.getLast().resourceId(),1,"stale",true);
            assertThatThrownBy(()->bridge.submitBundle(ready,run,NAME,List.of(picks.getFirst(),invalid)))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(latest().version).isEqualTo(ready.version());
            assertThatThrownBy(()->bridge.submitBundle(ready,run,NAME,List.of(picks.getFirst(),picks.getFirst())))
                    .isInstanceOf(AccessDeniedException.class);
            submitted=bridge.submitBundle(ready,run,NAME,picks);
            assertThat(bridge.submitBundle(ready,run,NAME,picks)).isEqualTo(submitted);
            assertThatThrownBy(()->bridge.submitBundle(ready,run,NAME,picks.reversed())).isInstanceOf(IllegalStateException.class);
            for (var pick:picks) deliverables.delete(pick.resourceId());
        }
        try (var admin=ActorContext.bind("default")) {
            var record=tasks.detail(tenant,task.id).history().getFirst();
            assertThat(record.attachments()).hasSize(2);
            assertThat(record.attachment()).isEqualTo(record.attachments().getFirst());
            for (int i=0;i<2;i++) {
                var snapshot=evidence.download(tenant,task.id,submitted.version(),i);
                assertThat(snapshot.attachment()).isEqualTo(record.attachments().get(i));
                assertThat(snapshot.bytes()).isNotEmpty();
            }
            assertThatThrownBy(()->evidence.download(tenant,task.id,submitted.version(),2)).isInstanceOf(AccessDeniedException.class);
            assertThat(tasks.act(tenant,task.id,new Command("ACCEPT",submitted.version(),key(),true,"",null,
                    "整组核对通过","",null,"","",null,"",null,null,null)).task().status).isEqualTo("ACCEPTED");
        }
    }

    @Test void disallowsManagerAndCollaboratorImpersonationAndRejectsStaleAndRevokedAccess() {
        try (var admin = ActorContext.bind("default")) {
            var colleague = member("协作人");
            task = tasks.create(tenant,new Input("原始数据复核","","","",null,List.of(),owner,
                    "default",List.of(colleague),"P2",Instant.now().plusSeconds(86400),"复核数据",null,null,key(),true)).task();
            assertThatThrownBy(() -> bridge.claim(target(),run,NAME)).isInstanceOf(AccessDeniedException.class);
            Target claimed;
            try (var user = ActorContext.bind(owner)) {
                claimed = bridge.claim(target(),run,NAME);
            }
            try (var user = ActorContext.bind(colleague)) {
                assertThat(latest().actions).contains("PROGRESS");
                assertThat(bridge.owned(tenant,task.id)).isFalse();
                assertThatThrownBy(() -> bridge.checkExecution(claimed)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> bridge.context(claimed)).isInstanceOf(AccessDeniedException.class);
                tasks.act(tenant,task.id,new Command("PROGRESS",claimed.version(),key(),true,"",97,
                        "不能传给模型的备注","",null,"","",null,"",null,null,null));
            }
            try (var user = ActorContext.bind(owner)) {
                assertThatThrownBy(() -> bridge.checkExecution(claimed)).isInstanceOf(IllegalStateException.class);
                Target approved = new Target(tenant,task.id,latest().version,"REVIEW");
                assertThat(bridge.context(approved)).doesNotContain("不能传给模型");
                bridge.checkExecution(approved);
                assertThat(latest().progress).isEqualTo(97);
                db.update("update team_member set enabled=false where tenant_id=? and username=?",tenant,owner);
                assertThat(bridge.owned(tenant,task.id)).isFalse();
                assertThatThrownBy(() -> bridge.checkExecution(approved)).isInstanceOf(AccessDeniedException.class);
            }
        }
    }

    @Test void rollbackAndSimultaneousDuplicateClaimCannotDoubleAdvance() throws Exception {
        try (var user = ActorContext.bind(owner)) {
            tx.executeWithoutResult(txn -> {
                var claimed = bridge.claim(target(),run,NAME);
                bridge.checkExecution(claimed);
                txn.setRollbackOnly();
            });
            assertThat(latest().version).isEqualTo(task.version);
            assertThat(latest().status).isEqualTo("PENDING_CLAIM");
        }
        var barrier = new CyclicBarrier(2);
        Callable<Target> call = () -> {
            try (var user = ActorContext.bind(owner)) {
                barrier.await();
                return bridge.claim(target(),run,NAME);
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var replies = pool.invokeAll(List.of(call,call));
            assertThat(replies.getFirst().get()).isEqualTo(replies.getLast().get());
        }
        try (var user = ActorContext.bind(owner)) {
            assertThat(latest().version).isEqualTo(task.version+1);
        }
    }

    @Test void secondRoleMustRespectDailyLimitAndPauseEvenAfterFirstSucceeded() {
        var agent = TeamGovernance.PROGRESS;
        try (var admin = ActorContext.bind("default")) {
            governance.save(tenant,new TeamGovernance.Edit(agent,true,1,null,null,0,true,key()));
            try (var user = ActorContext.bind(owner)) {
                try (var permit = bridge.authorize(target(), SNAPSHOT)) {
                    permit.receipt(Map.of("usage",Map.of("inputTokens",400,"outputTokens",80)));
                    permit.success();
                }
                assertThatThrownBy(() -> bridge.authorize(target(), SNAPSHOT)).hasMessageContaining("限额");
            }
            governance.save(tenant,new TeamGovernance.Edit(agent,false,1,null,null,1,true,key()));
            try (var user = ActorContext.bind(owner)) {
                assertThatThrownBy(() -> bridge.authorize(target(), SNAPSHOT)).hasMessageContaining("暂停");
            }
            assertThat(db.queryForList("select outcome from team_tool_call where tenant_id=?",String.class,tenant))
                    .containsExactlyInAnyOrder("LIMIT","PAUSED","OK");
            assertThat(db.queryForObject("""
                    select input_tokens from team_tool_call where tenant_id=? and outcome='OK'
                    """,Long.class,tenant)).isEqualTo(400);
            task = create("密码：不可公开的内容");
            try (var user = ActorContext.bind(owner)) {
                assertThatThrownBy(() -> bridge.context(target())).hasMessageContaining("凭据");
            }
        }
    }
}
