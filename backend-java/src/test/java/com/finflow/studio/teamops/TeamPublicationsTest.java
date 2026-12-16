package com.finflow.studio.teamops;

import com.finflow.studio.auth.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamOrgService.*;
import static com.finflow.studio.teamops.TeamPublications.*;
import static com.finflow.studio.teamops.TeamReportSources.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:publications;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.auth.default-username=admin","finflow.teamops.meeting-model-enabled=false",
        "finflow.storage.root=./target/publication-storage","finflow.teamops.scan-start-ms=3600000",
        "finflow.teamops.mail-policy="
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TeamPublicationsTest extends TeamDatabaseTest {
    @Autowired TeamPublications publications;
    @Autowired TeamOrgService org;
    @Autowired TeamMeetings meetings;
    @Autowired TeamDecisions decisions;
    @Autowired TeamObjectives goals;
    @Autowired TaskService tasks;
    @Autowired FixedAccountService accounts;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    private String tenant,dept,project;
    private ActorContext.Scope admin;
    private static String key() { return UUID.randomUUID().toString(); }
    private static Command command(Action action) { return new Command(action,key(),true); }

    @BeforeAll void accounts() {
        try (var ignored=ActorContext.bind("admin")) {
            for (var user:List.of("owner","manager","peer","outside")) accounts.accept(accounts.invite(user,false).token(),key());
        }
    }
    @BeforeEach void prepare() {
        admin=ActorContext.bind("admin");
        tenant=org.create(new CreateTenant("交付中心",key(),true)).id();
        dept=org.unit(tenant,new EditUnit("","工程部","","DEPARTMENT",0,key(),true)).id();
        for (var user:List.of("owner","peer","manager","outside"))
            org.member(tenant,new EditMember(user,user,user.equals("manager")?"MANAGER":"MEMBER",dept,
                    "",List.of(),"",true,List.of(),0,key(),true));
        project=org.project(tenant,new EditProject("","平台交付",dept,"admin","","ACTIVE",
                List.of("owner","peer"),null,null,List.of(),0,0,key(),true)).id();
    }
    @AfterEach void close() { admin.close(); }
    private TaskModels.Task task(String title) {
        return tasks.create(tenant,new TaskModels.Input(title,"",dept,project,"",List.of(),"owner","admin",
                List.of("peer"),"P2",Instant.now().plusSeconds(86400),"核验日志","","",key(),true)).task();
    }
    private TeamMeetings.Meeting meeting() {
        var draft=meetings.create(tenant,new TeamMeetings.Request(key(),dept,project,
                "决策：每周五核对预算。\n私下讨论不上报。",false,"Asia/Shanghai","例会","",
                List.of("manager","owner"),false,Instant.now()),null);
        return meetings.confirm(tenant,draft.id,new TeamMeetings.Confirmation(key(),draft.version,draft.minutes,true));
    }
    private Result results(String q) { return publications.search(tenant,new Search("",q,7,null,1)); }
    private List<Key> keys() { return results("").sections().stream().flatMap(s -> s.items().stream()).map(Fact::key).toList(); }
    private Submit submit(String reader) { return new Submit(keys(),"manager",List.of(reader),key(),true); }

    @Test void fourSourcesIndependentReviewPublicationReadAndWithdrawal() {
        var task=task("预算核定");
        meeting();
        try (var ignored=ActorContext.bind("owner")) {
            decisions.create(tenant,new TeamDecisions.Create(task.id,"manager","预算怎么分配",
                    List.of(new TeamDecisions.Option("按部门","本地控制"),new TeamDecisions.Option("按项目","优先重点")),
                    "按项目",Instant.now().plusSeconds(3600),key(),true));
        }
        goals.create(tenant,project,new TeamObjectives.Create("预算上限","MANUAL","元",BigDecimal.ZERO,BigDecimal.TEN,
                Instant.now().plusSeconds(86400),"owner",key(),true));
        assertThat(results("预算").sections()).extracting(Section::total).containsExactly(1L,1L,1L,1L);
        assertThat(results("私下讨论").sections()).allMatch(s->s.total()==0);
        assertThat(publications.reviewers(tenant,keys())).extracting(Person::username).containsExactly("manager");
        assertThatThrownBy(()->publications.submit(tenant,submit("peer"))).isInstanceOf(AccessDeniedException.class);
        assertThat(ActorContext.current()).isEqualTo("admin");
        var input=submit("owner");
        var id=publications.submit(tenant,input).id();
        assertThat(publications.submit(tenant,input).id()).isEqualTo(id);
        assertThatThrownBy(()->publications.act(tenant,id,command(Action.PUBLISH))).isInstanceOf(AccessDeniedException.class);
        try (var ignored=ActorContext.bind("owner")) {
            assertThat(publications.list(tenant,Folder.RECEIVED,1).total()).isZero();
            assertThatThrownBy(()->publications.detail(tenant,id)).isInstanceOf(AccessDeniedException.class);
        }
        try (var ignored=ActorContext.bind("manager")) {
            assertThat(publications.counts(tenant).pending()).isOne();
            assertThat(publications.list(tenant,Folder.REVIEW,1).total()).isOne();
            assertThat(publications.detail(tenant,id).readers()).containsExactly("owner");
            var approval=command(Action.PUBLISH);
            publications.act(tenant,id,approval);
            publications.act(tenant,id,approval);
            assertThat(ActorContext.current()).isEqualTo("manager");
        }
        try (var ignored=ActorContext.bind("owner")) {
            var report=publications.detail(tenant,id);
            assertThat(report.readers()).isEmpty();
            assertThat(report.facts()).hasSize(4);
            assertThat(report.metrics().tasks()).isOne();
            assertThat(publications.counts(tenant).unread()).isOne();
            assertThat(publications.list(tenant,Folder.RECEIVED,1).items().getFirst().unread()).isTrue();
            publications.act(tenant,id,command(Action.READ));
            assertThat(publications.counts(tenant).unread()).isZero();
        }
        try (var ignored=ActorContext.bind("peer")) {
            assertThatThrownBy(()->publications.detail(tenant,id)).isInstanceOf(AccessDeniedException.class);
            assertThat(keys()).extracting(Key::kind).containsExactly(Kind.TASK,Kind.OBJECTIVE);
        }
        assertThat(db.queryForObject("select count(*) from team_event where tenant_id=? and kind='publication' and details like '%预算%'",Long.class,tenant)).isZero();
        publications.act(tenant,id,command(Action.WITHDRAW));
        try (var ignored=ActorContext.bind("owner")) {
            assertThatThrownBy(()->publications.detail(tenant,id)).isInstanceOf(AccessDeniedException.class);
            assertThat(publications.list(tenant,Folder.RECEIVED,1).total()).isZero();
        }
    }

    @Test void permissionsCheckedBeforeAndAfterApproval() {
        task("权限检查");
        var pending=publications.submit(tenant,submit("peer")).id();
        var published=publications.submit(tenant,submit("peer")).id();
        try (var ignored=ActorContext.bind("manager")) { publications.act(tenant,published,command(Action.PUBLISH)); }
        db.update("delete from team_project_member where tenant_id=? and project_id=? and username='peer'",tenant,project);
        try (var ignored=ActorContext.bind("peer")) {
            assertThat(keys()).isEmpty();
            assertThatThrownBy(()->publications.detail(tenant,published)).isInstanceOf(AccessDeniedException.class);
        }
        try (var ignored=ActorContext.bind("manager")) {
            assertThatThrownBy(()->publications.act(tenant,pending,command(Action.PUBLISH))).isInstanceOf(AccessDeniedException.class);
            assertThat(publications.counts(tenant).pending()).isOne();
            publications.act(tenant,pending,command(Action.REJECT));
        }
        assertThat(publications.detail(tenant,pending).status()).isEqualTo("REJECTED");
    }

    @Test void cannotPublishStaleOrForgedSources() {
        var meeting=meeting();
        var input=submit("owner");
        var id=publications.submit(tenant,input).id();
        meetings.confirm(tenant,meeting.id,new TeamMeetings.Confirmation(key(),meeting.version,meeting.minutes,true));
        assertThatThrownBy(()->publications.submit(tenant,new Submit(input.keys(),"manager",input.readers(),key(),true)))
                .isInstanceOf(IllegalStateException.class);
        try (var ignored=ActorContext.bind("manager")) {
            assertThatThrownBy(()->publications.act(tenant,id,command(Action.PUBLISH))).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(()->publications.detail(tenant,id)).isInstanceOf(IllegalStateException.class);
        }
        var other=org.create(new CreateTenant("其他组织",key(),true)).id();
        var cross=submit("owner");
        assertThatThrownBy(()->publications.submit(other,cross)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->publications.submit(tenant,new Submit(keys(),"admin",List.of("owner"),key(),true)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->json.readValue("{\"confirmed\":1}",Submit.class)).isInstanceOf(Exception.class);
    }

    @Test void publicationShowsMeasuredZeroOnlyAfterReportingAndNeverTreatsBaselineAsActual() {
        var manual=goals.create(tenant,project,new TeamObjectives.Create("工单数","MANUAL","件",BigDecimal.ONE,
                BigDecimal.TEN,Instant.now().plusSeconds(86400),"owner",key(),true));
        var search=new Search(project,"",7,Kind.OBJECTIVE,1);
        assertThat(publications.search(tenant,search).sections().getFirst().items().getFirst().detail())
                .isEqualTo("待填报 / 目标 10 件");
        goals.report(tenant,project,manual.id(),new TeamObjectives.Report(BigDecimal.ZERO,"盘点",
                Instant.now(),1,key(),true));
        goals.create(tenant,project,new TeamObjectives.Create("验收数","ACCEPTED_TASKS","项",BigDecimal.ZERO,
                BigDecimal.TEN,Instant.now().plusSeconds(86400),"",key(),true));
        assertThat(publications.search(tenant,search).sections().getFirst().items()).extracting(Fact::detail)
                .containsExactlyInAnyOrder("实际 0 / 目标 10 件","实际 0 / 目标 10 项");
    }

    @Test void objectiveCountsRemainPrivateAndPaginationCountsAllMatchingTasks() {
        for(int i=0;i<6;i++) task("跟进_"+i);
        goals.create(tenant,project,new TeamObjectives.Create("完成数","ACCEPTED_TASKS","项",BigDecimal.ZERO,BigDecimal.TEN,
                Instant.now().plusSeconds(86400),"",key(),true));
        assertThat(keys()).extracting(Key::kind).contains(Kind.OBJECTIVE);
        var r=publications.search(tenant,new Search(project,"跟进_",0,Kind.TASK,2));
        assertThat(r.sections().getFirst().items()).hasSize(1);
        assertThat(r.metrics().tasks()).isEqualTo(6L);
        assertThat(results("%").metrics().tasks()).isZero();
        try (var ignored=ActorContext.bind("owner")) {
            assertThat(keys()).extracting(Key::kind).doesNotContain(Kind.OBJECTIVE);
        }
    }
}
