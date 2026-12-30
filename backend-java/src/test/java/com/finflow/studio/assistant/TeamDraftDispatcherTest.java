package com.finflow.studio.assistant;

import com.finflow.studio.auth.*;
import com.finflow.studio.teamops.*;
import com.finflow.studio.teamops.TaskModels.*;
import com.finflow.studio.teamops.TeamOrgService.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:team-drafts;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/team-draft-tests",
        "finflow.teamops.scan-start-ms=3600000",
        "finflow.crew.model-base-url=http://127.0.0.1:${FINFLOW_CREW_TEST_MODEL_PORT:1}/v1",
        "finflow.worker.base-url=http://127.0.0.1:${FINFLOW_CREW_TEST_WORKER_PORT:1}"})
class TeamDraftDispatcherTest extends TeamDatabaseTest {
    @Autowired FixedAccountService accounts;
    @Autowired com.finflow.studio.deliverable.DeliverableService deliverables;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    @Autowired AgentCrewCatalog catalog;
    @Autowired CrewJobs sessions;
    @Autowired AgentCrewRuns runs;
    @Autowired TeamDraftPolicy policy;
    @Autowired TeamDraftDispatcher dispatcher;
    @Autowired JdbcTemplate db;
    private String tenant,actor,project;
    private static String key() { return UUID.randomUUID().toString(); }

    @BeforeEach void prepare() {
        try (var admin=ActorContext.bind("default")) {
            tenant=org.create(new CreateTenant("核对组",key(),true)).id();
            actor=accounts.accept(accounts.invite("u"+key(),false).token(),key());
            org.member(tenant,new EditMember(actor,"李静","MEMBER","","",List.of(),"",true,List.of(),0,key(),true));
            project=org.project(tenant,new EditProject("","核对项目","","default","核查记录","ACTIVE",
                    List.of(actor),null,null,List.of(),0,0,key(),true)).id();
        }
        try (var user=ActorContext.bind(actor)) { member("核对员","核算金额、计算费用，写明核对过程与结果"); }
    }
    private void member(String label,String instructions) {
        catalog.save(new AgentCrewCatalog.Crew("",label,0,List.of(new AgentCrewCatalog.Role(label,instructions))));
    }
    private TeamDraftPolicy.Save change(boolean enabled) {
        var row=policy.view().projects().getFirst();
        return new TeamDraftPolicy.Save(tenant,project,enabled,row.revision(),true);
    }
    private Task claim(String goal) {
        Task task;
        try (var admin=ActorContext.bind("default")) {
            task=tasks.create(tenant,new Input("采购金额复核",goal,"",project,null,List.of(),actor,"default",
                    List.of(),"P2",Instant.now().plusSeconds(86400),"列出合计",null,null,key(),true)).task();
        }
        var cmd=new Command("CLAIM",task.version,key(),true,"",null,"","",null,"","",null,"",null,null,null);
        var result=tasks.act(tenant,task.id,cmd).task();
        assertThat(tasks.act(tenant,task.id,cmd).task().version).isEqualTo(result.version);
        return result;
    }
    private static final String GOAL="请核对采购费用 23 元和 28 元的合计，撰写一份 Word 核查报告。";

    @Test void optInOnlyAppliesToFutureClaimsAndPauseFencesConcurrentLease() throws Exception {
        try (var user=ActorContext.bind(actor)) {
            var old=claim(GOAL);
            assertThat(dispatcher.take(1)).isEmpty();
            var request=change(true);
            assertThat(policy.save(request).projects().getFirst().enabled()).isTrue();
            assertThatThrownBy(()->policy.save(request)).isInstanceOf(IllegalStateException.class);
            var task=claim(GOAL);
            assertThat(sessions.lookup(tenant,task.id).automatic().pending()).isTrue();
            assertThat(sessions.lookup(tenant,old.id).automatic()).isNull();
            assertThat(policy.view().activity()).extracting(TeamDraftPolicy.Activity::taskId).containsExactly(task.id);
            try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
                var a=pool.submit(()->dispatcher.take(1));
                var b=pool.submit(()->dispatcher.take(1));
                var selected=new java.util.ArrayList<>(a.get()); selected.addAll(b.get());
                assertThat(selected).hasSize(1);
                policy.save(change(false));
                dispatcher.process(selected.getFirst());
            }
            assertThat(sessions.lookup(tenant,task.id).latest()).isNull();
            assertThat(sessions.lookup(tenant,old.id).latest()).isNull();
            assertThat(policy.view().activity().getFirst().status()).isEqualTo("CANCELED");
        }
    }

    @Test void staleIdentityOrMemberEditsCannotExpandAuthority() {
        try (var user=ActorContext.bind(actor)) {
            var save=change(true);
            assertThatThrownBy(()->policy.save(new TeamDraftPolicy.Save(tenant,project,true,save.revision(),false)))
                    .isInstanceOf(IllegalArgumentException.class);
            policy.save(save);
            claim(GOAL);
            var job=dispatcher.take(1).getFirst();
            member("撰稿员","撰写报告");
            assertThat(policy.view().projects().getFirst().changed()).isTrue();
            dispatcher.process(job);
            assertThat(policy.view().activity().getFirst().status()).isEqualTo("MANUAL");
            policy.save(change(true));
            db.update("update user_account set session_version=session_version+1 where username=?",actor);
            assertThat(policy.view().projects().getFirst().enabled()).isFalse();
            assertThatThrownBy(()->policy.require(tenant,project,2)).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void manualDelegationAndUnsafeOrExternalTasksAreNotOverridden() {
        try (var user=ActorContext.bind(actor)) {
            policy.save(change(true));
            var task=claim(GOAL);
            sessions.open(tenant,task.id,task.version,null);
            var approval=claim("请审批付款，并发送邮件");
            claim("请根据会议纪要核对费用");
            var jobs=dispatcher.take(5);
            assertThat(jobs).hasSize(3);
            jobs.forEach(dispatcher::process);
            var warning=sessions.lookup(tenant,approval.id).automatic();
            assertThat(warning.pending()).isFalse();
            assertThat(warning.reason()).contains("人工操作");
            assertThat(policy.view().activity()).allMatch(x->x.status().equals("MANUAL"));
            assertThat(policy.view().activity()).extracting(TeamDraftPolicy.Activity::reason)
                    .anyMatch(s->s.contains("人工操作")).anyMatch(s->s.contains("资料不足"));
            assertThat(db.queryForObject("select count(*) from assistant_crew_run where owner_id=?",Integer.class,actor)).isZero();
        }
    }

    @Test void oldLeaseFailsClosedAndTaskVersionChangeRequiresNewManualDelegation() {
        try (var user=ActorContext.bind(actor)) {
            policy.save(change(true));
            var task=claim(GOAL);
            var job=dispatcher.take(1).getFirst();
            var progress=new Command("PROGRESS",task.version,key(),true,"",34,"已经自行开始准备","核对",null,"","",null,"",null,null,null);
            tasks.act(tenant,task.id,progress);
            dispatcher.process(job);
            assertThat(policy.view().activity().getFirst().status()).isEqualTo("STALE");
            assertThat(sessions.lookup(tenant,task.id).latest()).isNull();
            var next=claim(GOAL);
            var stale=dispatcher.take(1).getFirst();
            db.update("update team_draft_job set due_at=current_timestamp - interval '1' second where id=?",stale.id());
            assertThat(dispatcher.take(1)).isEmpty();
            dispatcher.process(stale);
            assertThat(sessions.lookup(tenant,next.id).latest()).isNull();
            assertThat(policy.view().activity()).anyMatch(row->row.taskId().equals(next.id) && row.status().equals("MANUAL"));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named="FINFLOW_CREW_TEST_MODEL_PORT",matches="[1-9][0-9]{3,4}")
    void realWorkerPreparesOnePrivateVersionWithNoAutomaticSubmission() throws Exception {
        try (var user=ActorContext.bind(actor)) {
            member("撰稿员","撰写培训讲稿");
            policy.save(change(true));
            var task=claim(GOAL);
            var job=dispatcher.take(1).getFirst();
            dispatcher.process(job);
            dispatcher.process(job);
            var session=sessions.lookup(tenant,task.id);
            assertThat(session.latest()).as(policy.view().activity().toString()).isNotNull();
            var run=runs.get(session.sessionId(),session.latest().id());
            for (int i=0;i<260 && run.status().equals("RUNNING");i++) {
                Thread.sleep(1000);
                run=runs.get(session.sessionId(),run.id());
            }
            assertThat(run.status()).as(run.error()).isEqualTo("SUCCEEDED");
            assertThat(run.name()).isEqualTo("核对员");
            assertThat(run.work().output().format()).isEqualTo("docx");
            var output=run.work().output();
            try (var bytes=java.nio.file.Files.newInputStream(deliverables.path(output.resourceId(),output.version()));
                 var doc=new org.apache.poi.xwpf.usermodel.XWPFDocument(bytes);
                 var reader=new org.apache.poi.xwpf.extractor.XWPFWordExtractor(doc)) {
                var report=reader.getText().replaceAll("[\\p{Z}\\s*#]","");
                assertThat(report).contains("23元+28元=51元")
                        .doesNotContain("正文要明确","禁止复述提问","你的职责是","请保留其他交付要求",
                                "不请求工具","将生成Word文档","<tool>");
            }
            assertThat(run.work().submitted()).isFalse();
            assertThat(run.work().target().mode()).isEqualTo("REVIEW");
            assertThat(tasks.detail(tenant,task.id).task().version).isEqualTo(task.version);
            assertThat(runs.recent(session.sessionId())).hasSize(1);
            policy.save(change(false));
            var review=run.work().deliveryCheck();
            if (review.state()==CrewDeliveryCheck.State.CHECK)
                runs.verifyDelivery(session.sessionId(),run.id(),review.files(),"按采购费用原单核实二十三加二十八合计五十一元");
            assertThat(runs.deliver(session.sessionId(),run.id()).work().submitted()).isTrue();
            assertThat(tasks.detail(tenant,task.id).task().status).isEqualTo("SUBMITTED");
        }
    }
}
