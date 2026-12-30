package com.finflow.studio.teamops;

import com.finflow.studio.assistant.CrewJobs;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.teamops.TeamCrewTasks.Target;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:team-crew-handoff;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/team-crew-handoff","finflow.storage.provider=local",
        "finflow.teamops.scan-start-ms=3600000"})
class TeamCrewHandoffTest extends TeamDatabaseTest {
    @Autowired TeamCrewTasks crew;
    @Autowired TeamCrewHandoffController endpoint;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    @Autowired TeamPlaybooks methods;
    @Autowired TeamDecisions decisions;
    @Autowired TeamObjectives goals;
    @Autowired TeamGovernanceController policies;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    ActorContext.Scope admin;
    String tenant,project,owner,peer;
    TaskModels.Task task;
    Instant due=Instant.now().plusSeconds(86400);
    String key() { return UUID.randomUUID().toString(); }

    String enroll(String display) {
        String user="u"+key();
        db.update("insert into user_account(username,password_hash,role,created_at) values(?,?,'USER',current_timestamp)",user,key());
        org.member(tenant,new TeamOrgService.EditMember(user,display,"MEMBER","","",List.of(),"",true,List.of(),0,key(),true));
        return user;
    }
    String project(String label,String goal) {
        return org.project(tenant,new TeamOrgService.EditProject("",label,"","default",goal,"ACTIVE",List.of(owner,peer),
                null,due,List.of(),0,0,key(),true)).id();
    }
    TaskModels.Task assign(String person) {
        return tasks.create(tenant,new TaskModels.Input("月末核对数据","复核数据","",project,null,List.of(),person,"default",
                List.of(),"P2",due,"提供核验记录",null,null,key(),true)).task();
    }
    TaskModels.Task act(TaskModels.Task target,String action,String note) {
        return tasks.act(tenant,target.id,json.convertValue(Map.of("action",action,"version",target.version,"note",note,
                "progress",62,"noEvidenceReason","当面核验","confirmed",true,"requestId",key()),TaskModels.Command.class)).task();
    }
    Target target() { return new Target(tenant,task.id,task.version,"REVIEW"); }
    Target pinned() { return new Target(tenant,task.id,task.version,"REVIEW",crew.handoff(target()).revision()); }

    @BeforeEach void setup() {
        admin=ActorContext.bind("default");
        tenant=org.create(new TeamOrgService.CreateTenant("交付组",key(),true)).id();
        owner=enroll("张奕");
        peer=enroll("沈淮");
        project=project("财务","明确结算标准");
        task=assign(owner);
    }
    @AfterEach void close() { admin.close(); }

    @Test void pendingCorrectionSurvivesResumeAndOnlyTheMostRecentReviewReachesTheCrew() {
        try (var user=ActorContext.bind(owner)) {
            task=act(act(task,"CLAIM",""),"SUBMIT","非公开提交正文");
        }
        task=withReason(task,"RETURN","补齐华南核验记录");
        try (var user=ActorContext.bind(owner)) {
            var old=target();
            task=act(withReason(task,"BLOCK","联系财务的私人沟通"),"RESUME","");
            assertThat(task.status).isEqualTo("IN_PROGRESS");
            assertThatThrownBy(()->crew.context(old)).isInstanceOf(IllegalStateException.class);
            assertThat(crew.context(target())).contains("补齐华南核验记录")
                    .doesNotContain("非公开提交正文","私人沟通");
            task=act(task,"SUBMIT","补充依据");
        }
        task=withReason(task,"RETURN","核验华北单据");
        try (var user=ActorContext.bind(owner)) {
            assertThat(crew.context(target())).contains("核验华北单据").doesNotContain("补齐华南核验记录");
        }
    }

    private TaskModels.Task withReason(TaskModels.Task item,String action,String reason) {
        return tasks.act(tenant,item.id,json.convertValue(Map.of("action",action,"version",item.version,
                "reason",reason,"confirmed",true,"requestId",key()),TaskModels.Command.class)).task();
    }

    @Test void onlyTheOwnerCanPinTheVisiblePreviewAndAllExpandedDraftsWaitForReview() {
        assertThatThrownBy(()->crew.handoff(target())).isInstanceOf(AccessDeniedException.class);
        try (var user=ActorContext.bind(owner)) {
            assertThatThrownBy(()->endpoint.preview(tenant,task.id,task.version,"cross-site")).isInstanceOf(AccessDeniedException.class);
            var response=endpoint.preview(tenant,task.id,task.version,"same-origin");
            assertThat(response.getHeaders().getCacheControl()).contains("no-store");
            var pinned=pinned();
            assertThat(response.getBody().revision()).isEqualTo(pinned.handoff());
            assertThat(crew.context(target())).doesNotContain("结算标准");
            assertThat(json.writeValueAsString(target())).doesNotContain("handoff");
            assertThat(json.readValue(json.writeValueAsString(pinned),Target.class)).isEqualTo(pinned);
            assertThatThrownBy(()->new Target(tenant,task.id,task.version,"SUBMIT",pinned.handoff())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->new CrewJobs.Request(null,pinned,new TeamCrewReports.Grant(tenant,project,1,"MEMBER","team.get_overview")))
                    .isInstanceOf(IllegalArgumentException.class);
            var claimed=crew.claim(pinned,key(),"数据助理");
            assertThat(claimed.handoff()).isEqualTo(pinned.handoff());
            assertThat(crew.handoff(claimed).text()).contains("明确结算标准");
            assertThat(db.queryForObject("select count(*) from team_tool_call where tenant_id=? and tool_name='project.list_mine' and outcome='OK'",
                    Integer.class,tenant)).isEqualTo(1);
            assertThatThrownBy(()->crew.check(pinned)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void actorOnlyProgressVisibleDecisionsAndRelevantGoalsAreBoundToTheExactTask() {
        var second=project("人力","其他项目目标");
        goals.create(tenant,second,new TeamObjectives.Create("其他项目指标","MANUAL","次",BigDecimal.TEN,BigDecimal.ONE,due,owner,key(),true));
        goals.create(tenant,project,new TeamObjectives.Create("差错数","MANUAL","次",BigDecimal.TEN,BigDecimal.ONE,due,owner,key(),true));
        var metric=goals.create(tenant,project,new TeamObjectives.Create("投诉数","MANUAL","次",BigDecimal.TEN,BigDecimal.ONE,due,owner,key(),true));
        goals.report(tenant,project,metric.id(),new TeamObjectives.Report(BigDecimal.ZERO,"不应传给模型的附件说明",Instant.now().minusSeconds(3),1,key(),true));
        Target pending;
        TeamDecisions.Item decision;
        try (var user=ActorContext.bind(owner)) {
            task=act(act(task,"CLAIM",""),"PROGRESS","张奕已核对华东数据");
            decision=decisions.create(tenant,new TeamDecisions.Create(task.id,"default","确定上线顺序",
                    List.of(new TeamDecisions.Option("先试点","降低风险"),new TeamDecisions.Option("分期","留出缓冲")),
                    "尚未批准的推荐",Instant.now().plusSeconds(3600),key(),true)).decision();
            pending=pinned();
            assertThat(crew.handoff(target()).text()).contains("[成员]已核对华东数据","62%","尚待拍板","尚未填报","最近实际 0次")
                    .doesNotContain("不应传给模型的附件说明","其他项目","张奕","先试点","尚未批准的推荐");
        }
        decisions.act(tenant,decision.id(),new TeamDecisions.Command("DECIDE",1,key(),true,"先试点再推进",0,null,null));
        try (var user=ActorContext.bind(owner)) {
            assertThatThrownBy(()->crew.check(pending)).isInstanceOf(IllegalStateException.class);
            assertThat(crew.handoff(target()).text()).contains("已拍板","选定 先试点").doesNotContain("尚待拍板","分期");
        }
    }


    TeamPlaybooks.Item publish(String name,String steps) {
        var source=assign(peer);
        try (var user=ActorContext.bind(peer)) {
            source=act(act(source,"CLAIM",""),"SUBMIT","仅本人提交的记录");
        }
        source=act(source,"ACCEPT","完成");
        var content=new TeamPlaybooks.Content(name,"特定场景",steps,"逐行查验","先确认单位");
        return methods.submit(tenant,new TeamPlaybooks.Submit(key(),source.id,source.version,0,content,30,true,true)).getBody();
    }

    @Test void aRelevantMethodOutranksNewUnrelatedContentAndCannotBeUsedAfterWithdrawal() {
        var guide=publish("月末核对","先核对明细再核对总额");
        for (int i=0;i<4;i++) publish("合同盖章 "+i,"不相关的盖章资料");
        Target pinned;
        try (var user=ActorContext.bind(owner)) {
            var result=methods.forTask(tenant,task.id,task.version);
            assertThat(result.getHeaders().getCacheControl()).contains("no-store");
            assertThat(result.getBody().items()).extracting(TeamPlaybooks.Guide::id).containsExactly(guide.id());
            assertThat(json.writeValueAsString(result.getBody())).doesNotContain(peer,guide.taskId(),"仅本人提交","盖章资料");
            assertThat(crew.handoff(target()).text()).contains("先核对明细再核对总额").doesNotContain("盖章资料");
            assertThatThrownBy(()->methods.forTask(tenant,task.id,task.version+1)).isInstanceOf(IllegalStateException.class);
            pinned=pinned();
        }
        methods.act(tenant,guide.id(),new TeamPlaybooks.Action(key(),guide.version(),"WITHDRAW","",true));
        try (var user=ActorContext.bind(owner)) {
            assertThat(methods.forTask(tenant,task.id,task.version).getBody().items()).isEmpty();
            assertThatThrownBy(()->crew.checkExecution(pinned)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void linkedMethodKeepsItsLineageButLongGuidanceNeverReachesTheModelInFragments() {
        var edition=publish("结算清单","凭据整理首段"+"按分区核对明细。".repeat(100)+"必须执行的例外条件");
        var receipt=methods.act(tenant,edition.id(),new TeamPlaybooks.Action(key(),edition.version(),"TASK","",true))
                .getBody().prefillId();
        task=tasks.create(tenant,new TaskModels.Input("检查第一批资料","","",project,null,List.of(),
                owner,"default",List.of(),"P2",due,"出具明细",null,null,key(),true,null,
                "playbook",receipt+":"+edition.version())).task();
        try (var user=ActorContext.bind(owner)) {
            var guide=methods.forTask(tenant,task.id,task.version).getBody().items().getFirst();
            assertThat(guide.original()).isTrue();
            assertThat(guide.content().steps()).endsWith("必须执行的例外条件");
            var bundle=crew.handoff(target());
            assertThat(bundle.omitted()).isTrue();
            assertThat(bundle.text()).doesNotContain("凭据整理首段","必须执行的例外条件");
        }
        db.update("delete from team_project_member where tenant_id=? and project_id=? and username=?",tenant,project,owner);
        try (var user=ActorContext.bind(owner)) {
            assertThatThrownBy(()->methods.forTask(tenant,task.id,task.version)).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void matchingIgnoresBoilerplateAndRecognizesSpecificTechnicalTerms() {
        var match=new MethodMatch("请完成审计数据核对工作","梳理 Docker 镜像");
        assertThat(match.score("完成工作","核对项目数据")).isZero();
        assertThat(match.score("审计数据核对","特定阶段")).isPositive();
        assertThat(match.score("DOCKER","特定阶段")).isPositive();
    }
    @Test void sharedMethodUsesApprovedEditionOnlyAndPolicyPausesInvalidateTheRead() {
        var source=assign(peer);
        try (var user=ActorContext.bind(peer)) {
            source=act(act(source,"CLAIM",""),"SUBMIT","无权读取的提交原文");
        }
        source=act(source,"ACCEPT","核对完毕");
        var content=new TeamPlaybooks.Content("月末核对","跨期数据","依次汇总、比对差额","差异全部解释","先统一计量单位");
        TeamPlaybooks.Item draft;
        try (var user=ActorContext.bind(peer)) {
            draft=methods.submit(tenant,new TeamPlaybooks.Submit(key(),source.id,source.version,0,content,30,false,true)).getBody();
        }
        try (var user=ActorContext.bind(owner)) {
            assertThat(crew.handoff(target()).text()).doesNotContain("统一计量单位");
        }
        methods.act(tenant,draft.id(),new TeamPlaybooks.Action(key(),draft.version(),"APPROVE","核对无误",true));
        Target saved;
        try (var user=ActorContext.bind(owner)) {
            task=act(act(task,"CLAIM",""),"PROGRESS","联系 staff@example.org 获取内部文档");
            var bundle=crew.handoff(target());
            assertThat(bundle.omitted()).isTrue();
            assertThat(bundle.text()).contains("方法参考","统一计量单位").doesNotContain("无权读取的提交原文","staff@","联系","内部文档");
            saved=pinned();
        }
        policies.save(tenant,new TeamGovernance.Edit("playbook.search",false,0,null,null,0,true,key()));
        try (var user=ActorContext.bind(owner)) {
            assertThatThrownBy(()->crew.checkExecution(saved)).isInstanceOf(IllegalStateException.class);
            assertThat(crew.handoff(target()).text()).doesNotContain("统一计量单位");
        }
    }
}
