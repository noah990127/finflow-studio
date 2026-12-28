package com.finflow.studio.teamops;

import com.finflow.studio.auth.*;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:team-execution;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.storage.root=./target/team-execution-storage",
        "finflow.teamops.scan-start-ms=3600000"
})
@AutoConfigureMockMvc
class TeamExecutionTest extends TeamDatabaseTest {
    @Autowired MockMvc mvc;
    @Autowired SessionTokenService tokens;
    @Autowired FixedAccountService accounts;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    @Autowired TeamAnalysis analytics;
    @Autowired TeamToday today;
    @Autowired TeamDecisionBrief decisionBrief;
    @Autowired TeamNotices notices;
    @Autowired TeamTools tools;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    String tenant, child, dept, staff, manager, other, project;
    ActorContext.Scope principal;
    Instant due = Instant.now().plus(Duration.ofDays(10)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

    String key() { return UUID.randomUUID().toString(); }

    @BeforeEach void setup() {
        principal = ActorContext.bind("default");
        tenant = org.create(new CreateTenant("产品事业群",key(),true)).id();
        dept = org.unit(tenant,new EditUnit(null,"交付部","","DEPARTMENT",0,key(),true)).id();
        child = org.unit(tenant,new EditUnit(null,"数据组",dept,"TEAM",0,key(),true)).id();
        var second = org.unit(tenant,new EditUnit(null,"市场部","","DEPARTMENT",0,key(),true)).id();
        manager = enroll("主管",dept,"MANAGER");
        staff = enroll("小林",child,"MEMBER");
        other = enroll("其他主管",second,"MANAGER");
        project = org.project(tenant,new EditProject("","数据迁移",child,manager,"迁移记录","ACTIVE",
                List.of(staff),null,due,List.of(),40,0,key(),true)).id();
    }

    @AfterEach void close() { principal.close(); }

    String enroll(String name, String unit, String role) {
        String username = accounts.accept(accounts.invite("u"+key(),false).token(),key());
        org.member(tenant,new EditMember(username,name,role,unit,"工程",List.of("报表"),"",true,List.of(),0,key(),true));
        return username;
    }

    Input input(boolean confirmed, String request) {
        return new Input("报表迁移验收","任务说明",child,project,null,List.of(),staff,manager,List.of(),
                "P1",due,"数据一致",null,null,request,confirmed);
    }

    Command command(Task t, String action, Map<String,Object> fields) {
        var data = new HashMap<String,Object>(Map.of("action",action,"confirmed",true,"version",t.version,"requestId",key()));
        data.putAll(fields);
        return json.convertValue(data,Command.class);
    }

    Task act(Task t, String action, Map<String,Object> fields) {
        return tasks.act(tenant,t.id,command(t,action,fields)).task();
    }

    Page list(String filter) { return tasks.list(tenant,"","","",filter,"",false,1,10); }


    @Autowired TeamExecution execution;
    @Autowired TeamFollowThrough follow;
    @Autowired TeamExecutionModel model;
    @Autowired TeamStaffing staffing;
    @Autowired TeamPlaybooks books;

    TeamExecution.Goal goal() {
        return new TeamExecution.Goal(child,project,1,"",0,"核对报表→迁移数据→验证可用性",due.minusSeconds(60),"");
    }
    TeamExecution.Dispatch dispatch(TeamExecution.Goal g,List<TeamPlanning.Step> steps) {
        return new TeamExecution.Dispatch(g,steps,key(),true);
    }
    TeamExecution.Proposal propose(TeamExecution.Goal g) {
        return execution.propose(tenant,new TeamExecution.Request(g,false));
    }

    @Test void goalToInboxToEvidenceAndReturnToLibrary() {
        var g=goal();
        var proposed=propose(g);
        assertThat(proposed.steps()).hasSize(3);
        assertThat(proposed.steps().get(1).after()).containsExactly(1);
        assertThat(proposed.people()).extracting(TeamPlanning.Person::username).containsExactlyInAnyOrder(staff,manager);
        assertThat(list("ALL").total()).isZero();
        var command=dispatch(g,proposed.steps());
        var result=execution.dispatch(tenant,command);
        assertThat(execution.dispatch(tenant,command)).isEqualTo(result);
        assertThatThrownBy(()->execution.dispatch(tenant,dispatch(g,proposed.steps()))).hasMessageContaining("未结计划");
        assertThat(list("ALL").total()).isEqualTo(3);
        var trail=follow.tracking(tenant,1,"").items().getFirst();
        assertThat(trail.accepted()).isZero();
        for (var id:result.tasks()) {
            Task t=tasks.detail(tenant,id).task();
            try (var ignored=ActorContext.bind(t.owner)) {
                t=act(t,"CLAIM",Map.of());
                t=act(t,"PROGRESS",Map.of("progress",40,"note","已复核四成记录"));
                var aide=execution.assist(tenant,new TeamExecution.Ask(id,t.version,0,false));
                assertThat(aide.facts()).contains("40%","未验收");
                t=act(t,"SUBMIT",Map.of("note","完成复核","noEvidenceReason","现场核验"));
            }
            assertThat(execution.assist(tenant,new TeamExecution.Ask(id,t.version,0,false)).gap()).contains("未附");
            act(t,"ACCEPT",Map.of());
        }
        assertThat(follow.tracking(tenant,1,"").items().getFirst().accepted()).isEqualTo(3);
        var last=tasks.detail(tenant,result.tasks().getLast()).task();
        var retro=books.draft(tenant,last.id).getBody().content();
        assertThat(retro.steps()).contains("1、核对报表","2、迁移数据","3、验证可用性");
        assertThat(retro.steps()).doesNotContain("完成复核");
        var method=books.submit(tenant,new TeamPlaybooks.Submit(key(),last.id,last.version,0,
                new TeamPlaybooks.Content("迁移数据","项目迁移","导出数据\n核对迁移结果","差异为零",""),30,true,true)).getBody();
        var again=new TeamExecution.Goal(child,project,1,"",0,"迁移数据",g.dueAt(),method.id());
        var reuse=propose(again);
        assertThat(reuse.steps()).hasSize(2);
        execution.dispatch(tenant,dispatch(again,reuse.steps()));
        var page=books.list(tenant,project,"LIBRARY","",1).getBody();
        assertThat(page.items().getFirst().uses()).isEqualTo(1);
        assertThat(page.outcomes().get(method.id())).isEqualTo(new TeamPlaybooks.Outcomes(2,2,0,0,0,0,0,null));
    }

    @Test void reviewRejectsCyclesAndRollsBackPartiallyWrittenStepsAndEvents() {
        var g=goal();
        var steps=new ArrayList<>(propose(g).steps());
        steps.set(1,new TeamPlanning.Step("错误步骤","核对",List.of(2),g.dueAt(),staff,""));
        assertThatThrownBy(()->execution.dispatch(tenant,dispatch(g,steps))).hasMessageContaining("依赖");
        assertThat(list("ALL").total()).isZero();
        assertThat(follow.tracking(tenant,1,"").items()).isEmpty();
        assertThat(db.queryForObject("select count(*) from team_event where tenant_id=? and kind='task'",Long.class,tenant)).isZero();
        assertThatThrownBy(()->execution.dispatch(tenant,new TeamExecution.Dispatch(g,steps,key(),false))).hasMessageContaining("确认");
        steps.set(1,new TeamPlanning.Step("其他部门","检查",List.of(),g.dueAt(),other,""));
        assertThatThrownBy(()->execution.dispatch(tenant,dispatch(g,steps))).hasMessageContaining("负责人");
        assertThat(list("ALL").total()).isZero();
    }

    @Test void staffingChangesAffectBothSuggestionsAndApproval() {
        var g=goal();
        var proposed=propose(g);
        var candidate=proposed.steps().getFirst().owner();
        try (var ignored=ActorContext.bind(candidate)) {
            staffing.change(tenant,new TeamStaffing.Change("LEAVE",Instant.now().minusSeconds(60),
                    Instant.now().plusSeconds(600),"","","",0,true,key()));
        }
        assertThat(propose(g).people()).extracting(TeamPlanning.Person::username).doesNotContain(candidate);
        assertThat(analytics.suggest(tenant,child,project,"迁移")).extracting(Suggestion::username).doesNotContain(candidate);
        assertThatThrownBy(()->execution.dispatch(tenant,dispatch(g,proposed.steps()))).hasMessageContaining("负责人");
    }

    @Test void otherManagersCannotDiscoverPlansOrSeeResourceSignals() {
        var g=goal();
        var all=new ArrayList<TeamPlanning.Step>();
        for (int i=1;i<=3;i++) all.add(new TeamPlanning.Step("同日交付"+i,"明确核对",List.of(),g.dueAt(),staff,""));
        var creation=execution.dispatch(tenant,dispatch(g,all));
        assertThat(today.today(tenant).signals()).anyMatch(s->s.reason().contains("同日"));
        try (var ignored=ActorContext.bind(other)) {
            assertThat(today.today(tenant).signals()).isEmpty();
            assertThat(follow.tracking(tenant,1,"").items()).isEmpty();
            assertThatThrownBy(()->propose(g)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->execution.assist(tenant,new TeamExecution.Ask(creation.tasks().getFirst(),4,0,false)))
                    .isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void projectLeadCanReviewRoutineWorkWithoutRoutingEveryDecisionUpward() {
        var g=goal();
        var p=propose(g);
        assertThat(p.suggestedReviewer()).isEqualTo(manager);
        assertThat(p.steps()).extracting(TeamPlanning.Step::owner).containsOnly(staff);
        assertThatThrownBy(()->execution.dispatch(tenant,new TeamExecution.Dispatch(g,p.steps(),key(),true,other)))
                .isInstanceOf(AccessDeniedException.class);
        var assigned=execution.dispatch(tenant,new TeamExecution.Dispatch(g,p.steps(),key(),true,manager));
        var task=tasks.detail(tenant,assigned.tasks().getFirst()).task();
        assertThat(task.reviewer).isEqualTo(manager);
        try (var ignored=ActorContext.bind(staff)) {
            task=act(act(task,"CLAIM",Map.of()),"SUBMIT",Map.of("note","提交","noEvidenceReason","现场核对"));
        }
        assertThat(list("MY_REVIEW").total()).isZero();
        try (var ignored=ActorContext.bind(manager)) {
            assertThat(list("MY_REVIEW").total()).isOne();
            act(task,"ACCEPT",Map.of());
        }
        assertThat(follow.tracking(tenant,1,"").items().getFirst().accepted()).isOne();
    }

    @Test void independentBranchesAndEqualMilestonesDoNotBlockOneAnother() {
        var flow=TeamPlanning.local("甲；乙→丙；丁→戊",null,List.of());
        assertThat(flow.stream().map(TeamPlanning.Work::after)).containsExactly(
                List.of(),List.of(),List.of(2),List.of(),List.of(4));
        var steps=TeamPlanning.local("项目目标",null,List.of(
                new TeamDirectory.Milestone("甲",due.minusSeconds(600),false),
                new TeamDirectory.Milestone("乙",due.minusSeconds(600),false),
                new TeamDirectory.Milestone("丙",due,false)));
        assertThat(steps.stream().map(TeamPlanning.Work::after)).containsExactly(List.of(),List.of(),List.of(1,2));
    }

    @Test void avoidUpwardAssignmentAndRecheckFutureLeaveAtDispatch() {
        var unitGoal=new TeamExecution.Goal(child,"",0,"",0,"一项工作",goal().dueAt(),"");
        var p=propose(unitGoal);
        assertThat(p.people()).extracting(TeamPlanning.Person::username).containsExactly(staff);
        try (var ignored=ActorContext.bind(staff)) {
            staffing.change(tenant,new TeamStaffing.Change("LEAVE",due.minusSeconds(600),due.plusSeconds(600),
                    "","","",0,true,key()));
        }
        assertThat(propose(unitGoal).steps().getLast().owner()).isEmpty();
        assertThatThrownBy(()->execution.dispatch(tenant,dispatch(unitGoal,p.steps()))).hasMessageContaining("截止时段");
        assertThat(list("ALL").total()).isZero();
    }

    @Test void inferenceNeedsConfigurationAndOnlyAcceptsAcyclicStructuredText() {
        assertThatThrownBy(()->execution.propose(tenant,new TeamExecution.Request(goal(),true)))
                .isInstanceOf(IllegalStateException.class);
        var data="""
                {"steps":[{"title":"核对","criteria":"完整","after":[]},{"title":"验证","criteria":"准确","after":[1]}]}
                """;
        assertThat(model.parsePlan(json.readTree(data))).hasSize(2);
        for (String bad:List.of(data.replace("[1]","[2]"),data.replace("[1]","[1,1]"),
                data.replace("验证","核对"),data.replace("准确","可验证的结果和所需依据"),data.replace("准确",""),data.replace("[1]","[true]"))) {
            assertThatThrownBy(()->model.parsePlan(json.readTree(bad))).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
