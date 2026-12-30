package com.finflow.studio.assistant;

import com.finflow.studio.assistant.AgentCrewRunController.Member;
import com.finflow.studio.assistant.AgentCrewRunController.Start;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.teamops.*;
import com.finflow.studio.teamops.TaskModels.*;
import com.finflow.studio.teamops.TeamCrewTasks.Target;
import com.finflow.studio.teamops.TeamOrgService.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:brief;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/brief",
        "finflow.teamops.scan-start-ms=3600000","finflow.crew.model-base-url=http://127.0.0.1:1/v1",
        "finflow.worker.base-url=http://127.0.0.1:1"})
class CrewBriefTest extends TeamDatabaseTest {
    @Autowired FixedAccountService accounts;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    @Autowired TeamCrewTasks bridge;
    @Autowired AgentCrewCatalog catalog;
    @Autowired AssistantService assistant;
    @Autowired ProjectService projects;
    @Autowired CrewJobs sessions;
    @Autowired AgentCrewRuns runs;
    @Autowired TeamDraftPolicy policy;
    @Autowired TeamDraftDispatcher dispatcher;
    @Autowired JdbcTemplate db;

    private static final String VAGUE="这个尽快弄好，发一下";
    private static final String SUPPLEMENT="整理本周采购差异表，列出每笔订单、负责人和缺口";
    private static final String DEFAULT="请根据任务要求和验收标准完成工作，标注需要核对的信息。";
    private static String id() { return UUID.randomUUID().toString(); }
    private String tenant,owner,project;
    private Member member;
    private Task task;

    @BeforeEach void setup() {
        try (var admin=ActorContext.bind("default")) {
            tenant=org.create(new CreateTenant("采购部",id(),true)).id();
            owner=accounts.accept(accounts.invite("u"+id(),false).token(),id());
            org.member(tenant,new EditMember(owner,"李静","MEMBER","","",List.of(),"",true,List.of(),0,id(),true));
            project=org.project(tenant,new EditProject("","采购核对","","default","核查记录","ACTIVE",
                    List.of(owner),null,null,List.of(),0,0,id(),true)).id();
            task=tasks.create(tenant,new Input(VAGUE,"","",project,null,List.of(),owner,
                    "default",List.of(),"P2",Instant.now().plusSeconds(86400),"搞定就行",null,null,id(),true)).task();
        }
        try (var user=ActorContext.bind(owner)) {
            var role=new AgentCrewCatalog.Role("主笔","根据任务要求起草核对报告");
            var saved=catalog.save(new AgentCrewCatalog.Crew("",role.name(),0,List.of(role)));
            member=new Member(saved.id(),saved.version());
        }
    }

    private Start command(String mode,String text) {
        return new Start(List.of(member),text,id(),new CrewJobs.Request(null,new Target(tenant,task.id,task.version,mode)));
    }

    @Test void unclearRequestsDoNotQueueOrClaimEvenFromOldClientsAndCannotAuthorizeSubmission() {
        try (var user=ActorContext.bind(owner)) {
            var session=sessions.open(tenant,task.id,task.version,null).sessionId();
            for (String text:List.of(VAGUE,"赶紧，给我搞定！",DEFAULT,
                    DEFAULT+"\n按验收标准逐项写明交付内容、依据和缺口。没有证据的部分标为待确认，不要代替验收人判定通过。",
                    "尽快列出这个","请给出汇总表","列出负责人")) {
                var cmd=command("REVIEW",text);
                assertThatThrownBy(()->runs.submit(session,cmd.requestId(),cmd,null)).hasMessage(CrewBrief.NEED);
            }
            var automatic=command("SUBMIT",SUPPLEMENT);
            assertThatThrownBy(()->runs.submit(session,automatic.requestId(),automatic,null)).hasMessage(CrewBrief.REVIEW);
            assertThat(runs.recent(session)).isEmpty();
            var review=command("REVIEW",SUPPLEMENT);
            var target=review.work().target();
            assertThatThrownBy(()->bridge.claim(target,id(),"主笔",VAGUE)).hasMessage(CrewBrief.NEED);
            assertThatThrownBy(()->bridge.claim(automatic.work().target(),id(),"主笔",SUPPLEMENT)).hasMessage(CrewBrief.REVIEW);
            assertThat(tasks.detail(tenant,task.id).task().version).isEqualTo(task.version);
            var prepared=sessions.prepare(session,CrewJobs.Work.requested(review.work()),review.input());
            assertThat(prepared.target()).isEqualTo(target);
            var key=id();
            var claimed=bridge.claim(target,key,"主笔",review.input());
            assertThat(bridge.claim(target,key,"主笔",review.input())).isEqualTo(claimed);
            assertThat(claimed.version()).isEqualTo(task.version+1);
            assertThat(claimed.mode()).isEqualTo("REVIEW");
            var current=tasks.detail(tenant,task.id).task();
            assertThat(current.status).isEqualTo("IN_PROGRESS");
            assertThat(current.criteria).isEqualTo(task.criteria);
            assertThat(current.description).isEqualTo(task.description);
            assertThatThrownBy(()->bridge.submit(new Target(tenant,task.id,current.version,"SUBMIT"),id(),
                    "主笔",project,id(),1,"a".repeat(64))).hasMessage(CrewBrief.REVIEW);
            assertThatThrownBy(()->sessions.prepare(session,CrewJobs.Work.requested(review.work()),SUPPLEMENT))
                    .hasMessageContaining("任务已更新");
        }
    }

    @Test void automatedDraftReturnsToOwnerBeforeRoutingOrConsumingDailyQuota() {
        try (var user=ActorContext.bind(owner)) {
            var row=policy.view().projects().getFirst();
            policy.save(new TeamDraftPolicy.Save(tenant,project,true,row.revision(),true));
            var cmd=new Command("CLAIM",task.version,id(),true,"",null,"","",null,"","",null,"",null,null,null);
            tasks.act(tenant,task.id,cmd);
            var job=dispatcher.take(1).getFirst();
            dispatcher.process(job);
            var session=sessions.lookup(tenant,task.id);
            assertThat(session.latest()).isNull();
            assertThat(session.automatic().pending()).isFalse();
            assertThat(session.automatic().reason()).isEqualTo(CrewBrief.NEED);
            assertThat(db.queryForObject("select count(*) from team_draft_job where actor=? and started_at is not null",
                    Integer.class,owner)).isZero();
        }
    }

    @Test void ordinaryPrivateSessionRejectsEmptyGesturesButShortConcreteRequestsRemainUsable() {
        try (var user=ActorContext.bind(owner)) {
            String session=assistant.createSession(projects.create("个人空间","").id(),"个人工作").id();
            var request=new Start(List.of(member),VAGUE,id());
            assertThatThrownBy(()->runs.submit(session,request.requestId(),request,null)).hasMessage(CrewBrief.NEED);
            assertThat(runs.recent(session)).isEmpty();
            for (String placeholder:List.of("麻烦你把这个弄好发一下哈","你看着弄吧","按老规矩搞好就行",
                    "小李，麻烦你这个发一下","张三，帮我处理下","都行","随便","完成就可以了","ＴＢＤ","请尽快\u200b发一下")) {
                assertThatThrownBy(()->CrewBrief.personal(placeholder)).as(placeholder).hasMessage(CrewBrief.NEED);
                assertThat(CrewBrief.team(placeholder,"","注明单位")).as(placeholder).isEqualTo(CrewBrief.GOAL);
                assertThat(CrewBrief.team("采购月报","",placeholder)).as(placeholder).isEqualTo(CrewBrief.CHECKS);
            }
            for (String goal:List.of("AI","IT","周报，尽快处理","邮件，帮我处理","采购表，尽快发一下","差额表，尽快弄好发一下","小李的月报","采购对账","起草通知","核对金额","写周报"))
                assertThat(CrewBrief.team(goal,"","注明来源")).as(goal).isEqualTo(CrewBrief.READY);
            assertThatThrownBy(()->CrewBrief.GOAL.require(DEFAULT.replaceAll("[，。]",""),false)).hasMessage(CrewBrief.NEED);
            CrewBrief.personal("写周报");
            assertThat(CrewBrief.team("月报","核对","注明单位")).isEqualTo(CrewBrief.READY);
            assertThat(CrewBrief.team("月报","核对","完成即可")).isEqualTo(CrewBrief.CHECKS);
            CrewBrief.CHECKS.require("列出差额",false);
            assertThat(CrewBrief.ticket("这\u200b件 事", "ＴＢＤ")).isEqualTo(CrewBrief.GOAL);
            assertThat(CrewBrief.ticket("处理",SUPPLEMENT)).isEqualTo(CrewBrief.READY);
        }
    }
}
