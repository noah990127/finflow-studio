package com.finflow.studio.teamops;

import com.finflow.studio.assistant.AgentCrewRuns;
import com.finflow.studio.assistant.AssistantService;
import com.finflow.studio.assistant.CrewJobs;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.teamops.TeamCrewReports.Grant;
import com.finflow.studio.teamops.TeamCrewTasks.Target;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:crew-reports;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/crew-report-storage",
        "finflow.teamops.scan-start-ms=3600000"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TeamCrewReportsTest extends TeamDatabaseTest {
    @Autowired TeamCrewReports reports;
    @Autowired TeamGovernanceController policies;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    @Autowired TeamObjectives goals;
    @Autowired FixedAccountService accounts;
    @Autowired AgentCrewRuns runs;
    @Autowired ProjectService projects;
    @Autowired AssistantService personal;
    @Autowired CrewJobs jobs;
    @Autowired JdbcTemplate db;
    private String tenant,project,alternative;
    private ActorContext.Scope admin;
    private TaskModels.Task task;
    private final Instant due=Instant.now().plusSeconds(86400);
    private static final String OVERVIEW="team.get_overview";
    private String key() { return UUID.randomUUID().toString(); }

    @BeforeAll void accounts() {
        try (var ignored=ActorContext.bind("default")) {
            for (var person : List.of("reader","outsider"))
                accounts.accept(accounts.invite(person,false).token(),key());
        }
    }
    @BeforeEach void setup() {
        admin=ActorContext.bind("default");
        tenant=org.create(new TeamOrgService.CreateTenant("统计团队",key(),true)).id();
        for (var person : List.of("reader","outsider"))
            org.member(tenant,new TeamOrgService.EditMember(person,person,"MEMBER","","",List.of(),
                    "",true,List.of(),0,key(),true));
        project=create("不可写入模型的项目标题");
        alternative=create("另一个项目");
        task=assign(project,"reader");
        assign(project,"outsider");
        assign(alternative,"reader");
    }
    private String create(String name) {
        return org.project(tenant,new TeamOrgService.EditProject("",name,"","default","",
                "ACTIVE",List.of("reader","outsider"),null,due,List.of(),0,0,key(),true)).id();
    }
    private TaskModels.Task assign(String id,String owner) {
        return tasks.create(tenant,new TaskModels.Input("内部任务标题","机密内容","",id,null,List.of(),owner,
                "default",List.of(),"P2",due,"内部验收要求",null,null,key(),true)).task();
    }
    @AfterEach void close() { admin.close(); }
    private Grant grant(String tool) { return new Grant(tenant,project,1,"MEMBER",tool); }

    @Test void onlyVisibleCountsAreReturnedAndReceiptsAreAudited() {
        var all=reports.read(new Grant(tenant,project,1,"MANAGE",OVERVIEW),null);
        assertThat(all.summary()).contains("正式任务 2 项").doesNotContain("机密","内部","reader","outsider","标题");
        try (var ignored=ActorContext.bind("reader")) {
            var member=reports.read(grant(OVERVIEW),null);
            assertThat(member.summary()).contains("正式任务 1 项","已验收 0 项");
            assertThat(db.queryForObject("""
                    select count(*) from team_tool_call where id=? and tenant_id=? and actor='reader'
                      and outcome='OK' and tool_name=? and input_summary='crew_project_counts'
                    """,Integer.class,member.traceId(),tenant,OVERVIEW)).isOne();
            assertThat(reports.read(grant("team.get_weekly_report"),null).summary())
                    .contains("新增 1 项","退回 0 项").doesNotContain("内部","reader","outsider");
        }
    }

    @Test void zeroAndMissingAreDistinctAndRawGoalDetailsStayPrivate() {
        goals.create(tenant,project,new TeamObjectives.Create("私有时延","MANUAL","秒",BigDecimal.TEN,
                BigDecimal.ONE,due,"reader",key(),true));
        var other=goals.create(tenant,project,new TeamObjectives.Create("投诉数","MANUAL","次",BigDecimal.TEN,
                BigDecimal.ONE,due,"reader",key(),true));
        goals.report(tenant,project,other.id(),new TeamObjectives.Report(BigDecimal.ZERO,"内部测量凭据",
                Instant.now().minusSeconds(5),1,key(),true));
        try (var ignored=ActorContext.bind("reader")) {
            var row=reports.read(grant("project.get_objective_risks"),null);
            assertThat(row.summary()).contains("待填报 1 项","已达标 1 项","手工目标")
                    .doesNotContain("私有时延","投诉数","内部测量凭据","reader");
        }
    }

    @Test void personalAndDelegatedPickersAreOwnerScopedAndCannotExpandToAnotherProject() {
        var restricted=org.project(tenant,new TeamOrgService.EditProject("","隔离项目","","default","",
                "ACTIVE",List.of("outsider"),null,due,List.of(),0,0,key(),true)).id();
        String session;
        try (var ignored=ActorContext.bind("reader")) {
            session=personal.createSession(projects.create("我的资料","").id(),"草稿").id();
            assertThat(runs.projectTools(session).projects()).filteredOn(p->tenant.equals(p.tenantId()))
                    .extracting(TeamCrewReports.Project::projectId)
                    .containsExactlyInAnyOrder(project,alternative);
            assertThatThrownBy(()->reports.check(new Grant(tenant,restricted,1,"MEMBER",OVERVIEW),null))
                    .isInstanceOf(AccessDeniedException.class);
            var binding=jobs.open(tenant,task.id,task.version,null);
            assertThat(runs.projectTools(binding.sessionId()).projects()).extracting(TeamCrewReports.Project::projectId)
                    .containsExactly(project);
            var target=new Target(tenant,task.id,task.version,"REVIEW");
            assertThat(reports.read(grant(OVERVIEW),target).summary()).contains("正式任务 1 项");
            assertThatThrownBy(()->reports.check(new Grant(tenant,alternative,1,"MEMBER",OVERVIEW),target))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->reports.check(grant(OVERVIEW),new Target(tenant,task.id,task.version,"SUBMIT")))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->reports.check(new Grant(tenant,project,1,"MANAGE",OVERVIEW),null))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->reports.check(new Grant(tenant,project,2,"MEMBER",OVERVIEW),null))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(()->runs.projectTools(session)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->grant("task.create_draft")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new Grant(tenant,"~",1,"MEMBER",OVERVIEW)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void pauseQuotaAndRevocationStopFurtherUse() {
        policies.save(tenant,new TeamGovernance.Edit(OVERVIEW,true,1,null,null,0,true,key()));
        try (var ignored=ActorContext.bind("reader")) {
            reports.read(grant(OVERVIEW),null);
            assertThatThrownBy(()->reports.read(grant(OVERVIEW),null)).isInstanceOf(TeamGovernance.Blocked.class);
        }
        policies.save(tenant,new TeamGovernance.Edit(OVERVIEW,false,1,null,null,1,true,key()));
        try (var ignored=ActorContext.bind("reader")) {
            assertThatThrownBy(()->reports.check(grant(OVERVIEW),null)).isInstanceOf(TeamGovernance.Blocked.class);
        }
        org.member(tenant,new TeamOrgService.EditMember("reader","reader","MEMBER","","",List.of(),
                "",false,List.of(),1,key(),true));
        try (var ignored=ActorContext.bind("reader")) {
            assertThatThrownBy(()->reports.check(grant("team.get_weekly_report"),null))
                    .isInstanceOf(AccessDeniedException.class);
        }
    }
}
