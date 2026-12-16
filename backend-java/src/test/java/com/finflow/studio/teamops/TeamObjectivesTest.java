package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.AuthController;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.auth.SessionTokenService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.finflow.studio.teamops.TeamObjectives.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:team-objectives;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.auth.default-username=default",
        "finflow.storage.root=./target/objective-test-storage","finflow.teamops.scan-start-ms=3600000"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TeamObjectivesTest extends TeamDatabaseTest {
    @Autowired TeamObjectives goals;
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired SessionTokenService tokens;
    @Autowired TaskService tasks;
    @Autowired JdbcClient db;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    ActorContext.Scope admin;
    String tenant, project;
    Instant due;
    static String key() { return UUID.randomUUID().toString(); }
    static BigDecimal number(String value) { return new BigDecimal(value); }

    @BeforeAll void users() {
        try (var ignored = ActorContext.bind("default")) {
            for (var user : List.of("editor","reader","outsider"))
                accounts.accept(accounts.invite(user,false).token(),key());
        }
    }

    @BeforeEach void setup() {
        admin = ActorContext.bind("default");
        due = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        tenant = org.create(new TeamOrgService.CreateTenant("研发",key(),true)).id();
        for (var user : List.of("editor","reader","outsider"))
            org.member(tenant,new TeamOrgService.EditMember(user,user,"MEMBER","","",List.of(),"",
                    true,List.of(),0,key(),true));
        project = project("",List.of("editor","reader"));
    }

    @AfterEach void close() { admin.close(); }

    String project(String id, List<String> members) {
        return org.project(tenant,new TeamOrgService.EditProject(id,"数据迁移","","default","",
                "ACTIVE",members,null,due,List.of(),0,id.isEmpty() ? 0 : 1,key(),true)).id();
    }

    Create manual(String baseline, String target) {
        return new Create("响应时长","MANUAL","秒",number(baseline),number(target),due,"editor",key(),true);
    }

    @Test void reporterCanRecordReductionsButCannotEditAndLosesAccessOnRemoval() {
        var create = manual("12.50","7.50");
        var item = goals.create(tenant,project,create);
        assertThat(goals.create(tenant,project,create).id()).isEqualTo(item.id());
        var observation = Instant.now().minusSeconds(300).truncatedTo(ChronoUnit.SECONDS);
        var report = new Report(number("10"),"性能报表第 8 页",observation,1,key(),true);
        try (var ignored = ActorContext.bind("reader")) {
            assertThat(goals.list(tenant,project).items().getFirst().canReport()).isFalse();
            assertThatThrownBy(() -> goals.report(tenant,project,item.id(),report)).isInstanceOf(AccessDeniedException.class);
        }
        try (var ignored = ActorContext.bind("editor")) {
            assertThatThrownBy(() -> goals.create(tenant,project,manual("0","10"))).isInstanceOf(AccessDeniedException.class);
            var updated = goals.report(tenant,project,item.id(),report);
            assertThat(updated.progress()).isEqualByComparingTo("50");
            assertThat(updated.gap()).isEqualByComparingTo("2.5");
            assertThat(updated.observedAt()).isEqualTo(observation);
            assertThat(goals.report(tenant,project,item.id(),report).version()).isEqualTo(2);
            assertThatThrownBy(() -> goals.report(tenant,project,item.id(),new Report(number("9"),"更改",
                    observation,1,report.requestId(),true))).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> goals.edit(tenant,project,item.id(),new Edit("新指标",number("7"),due,
                    "editor",2,key(),true))).isInstanceOf(AccessDeniedException.class);
        }
        var changed = goals.edit(tenant,project,item.id(),new Edit("延迟",number("7.5"),due,
                "editor",2,key(),true));
        assertThat(changed.evidence()).isEqualTo(report.evidence());
        assertThatThrownBy(() -> goals.archive(tenant,project,item.id(),new Archive(true,2,key(),true)))
                .isInstanceOf(IllegalStateException.class);
        var history = goals.history(tenant,project,item.id(),1);
        assertThat(history.total()).isEqualTo(3L);
        assertThat(history.items()).extracting(Revision::action).containsExactly("EDIT","REPORT","CREATE");
        assertThat(history.items().get(1).actor()).isEqualTo("editor");
        assertThat(history.items().getLast().name()).isEqualTo("响应时长");
        assertThat(goals.history(tenant,project,item.id(),2).items()).isEmpty();
        project(project,List.of("reader"));
        try (var ignored = ActorContext.bind("editor")) {
            assertThatThrownBy(() -> goals.list(tenant,project)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> goals.history(tenant,project,item.id(),1)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> goals.report(tenant,project,item.id(),report)).isInstanceOf(AccessDeniedException.class);
            assertThat(goals.risks(tenant).activeCount()).isZero();
        }
    }

    @Test void upwardGoalsHaveIndependentDeadlineAndPaceRisksWithoutChangingTaskProgress() {
        var late = goals.create(tenant,project,manual("20","70"));
        var behind = goals.create(tenant,project,manual("10","30"));
        var met = goals.create(tenant,project,manual("0","1"));
        var now = Instant.now();
        for (var goal : List.of(late,behind)) {
            db.sql("update team_objective set created_at=? where id=?")
                    .params(Timestamp.from(now.minus(1,ChronoUnit.DAYS)),goal.id()).update();
        }
        db.sql("update team_objective_revision set due_at=? where objective_id=?")
                .params(Timestamp.from(now.minusSeconds(600)),late.id()).update();
        var decreased = goals.report(tenant,project,late.id(),new Report(number("15"),"台账",now,1,key(),true));
        goals.report(tenant,project,behind.id(),new Report(number("10"),"实测与基线相同",now,1,key(),true));
        assertThat(decreased.state()).isEqualTo("OVERDUE");
        assertThat(decreased.gap()).isEqualByComparingTo("55");
        assertThat(decreased.progress()).isEqualByComparingTo("-10");
        assertThat(decreased.deviation()).isEqualByComparingTo("-110");
        var exceeded = goals.report(tenant,project,met.id(),new Report(number("1.25"),"月报",now,1,key(),true));
        assertThat(exceeded.progress()).isEqualByComparingTo("125");
        assertThat(exceeded.gap()).isEqualByComparingTo("-0.25");
        var summary = goals.risks(tenant);
        assertThat(summary.activeCount()).isEqualTo(3);
        assertThat(summary.metCount()).isOne();
        assertThat(summary.behindCount()).isOne();
        assertThat(summary.overdueCount()).isOne();
        assertThat(summary.riskProjectCount()).isOne();
        assertThat(summary.items()).extracting(Risk::id).containsExactly(late.id(),behind.id());
        assertThat(summary.items().getLast().expected().doubleValue()).isCloseTo(50d,within(0.1));
        assertThat(goals.archive(tenant,project,late.id(),new Archive(true,2,key(),true)).state()).isEqualTo("ARCHIVED");
        assertThat(goals.risks(tenant).overdueCount()).isZero();
        assertThat(goals.archive(tenant,project,late.id(),new Archive(false,3,key(),true)).state()).isEqualTo("OVERDUE");
        assertThat(db.sql("select count(*) from team_task where tenant_id=?").param(tenant).query(Integer.class).single())
                .isZero();
    }

    @Test void separateUnreportedFromMeasuredZeroAndAutomaticallyCountedZero() {
        var missing = goals.create(tenant,project,manual("12","8"));
        assertThat(missing.state()).isEqualTo("UNREPORTED");
        var automatic = goals.create(tenant,project,new Create("验收","ACCEPTED_TASKS","项",BigDecimal.ZERO,
                number("2"),due,"",key(),true));
        assertThat(automatic.state()).isEqualTo("ON_TRACK");
        var now = Instant.now();
        db.sql("update team_objective set created_at=? where id=?")
                .params(Timestamp.from(now.minusSeconds(3600)),missing.id()).update();
        db.sql("update team_objective_revision set due_at=? where objective_id=?")
                .params(Timestamp.from(now.minusSeconds(300)),missing.id()).update();
        var before = goals.risks(tenant);
        assertThat(before.activeCount()).isEqualTo(2);
        assertThat(before.metCount()+before.behindCount()+before.overdueCount()).isZero();
        assertThat(before.riskProjectCount()).isZero();
        assertThat(before.items()).isEmpty();
        assertThat(before.unreportedCount()).isOne();
        assertThat(before.unreported()).extracting(Unreported::id).containsExactly(missing.id());
        assertThat(before.unreported().getFirst().reporter()).isEqualTo("editor");
        assertThat(before.unreported().getFirst().canReport()).isTrue();
        assertThat(goals.history(tenant,project,missing.id(),1).deadline().actual()).isNull();
        try (var ignored = ActorContext.bind("reader")) {
            assertThat(goals.risks(tenant).activeCount()).isOne();
            assertThat(goals.risks(tenant).unreported().getFirst().canReport()).isFalse();
        }
        try (var ignored = ActorContext.bind("outsider")) {
            assertThat(goals.risks(tenant).unreported()).isEmpty();
            assertThat(goals.risks(tenant).unreportedCount()).isZero();
        }
        goals.archive(tenant,project,missing.id(),new Archive(true,1,key(),true));
        assertThat(goals.risks(tenant).unreportedCount()).isZero();
        assertThat(goals.archive(tenant,project,missing.id(),new Archive(false,2,key(),true)).state()).isEqualTo("UNREPORTED");
        try (var ignored = ActorContext.bind("editor")) {
            assertThat(goals.risks(tenant).unreported().getFirst().canReport()).isTrue();
            var result = goals.report(tenant,project,missing.id(),new Report(BigDecimal.ZERO,"秒表",now,3,key(),true));
            assertThat(result.state()).isEqualTo("MET");
            var history = goals.history(tenant,project,missing.id(),1);
            assertThat(history.deadline().actual()).isNull();
            assertThat(history.items()).extracting(Revision::hasReport).containsExactly(true,false,false,false);
            assertThat(goals.risks(tenant).unreportedCount()).isZero();
            assertThat(goals.risks(tenant).metCount()).isOne();
        }
    }

    @Test void historySeparatesTheDeadlineGapFromLaterRecoveryAndMissingObservations() {
        var item = goals.create(tenant,project,manual("10","2"));
        assertThat(goals.history(tenant,project,item.id(),1).deadline()).isNull();
        var now = Instant.now();
        db.sql("update team_objective set created_at=? where id=?")
                .params(Timestamp.from(now.minusSeconds(1200)),item.id()).update();
        db.sql("update team_objective_revision set due_at=? where objective_id=?")
                .params(Timestamp.from(now.minusSeconds(300)),item.id()).update();
        assertThat(goals.history(tenant,project,item.id(),1).deadline().actual()).isNull();
        goals.report(tenant,project,item.id(),new Report(number("4.5"),"抽样",now.minusSeconds(600),1,key(),true));
        var latest = goals.report(tenant,project,item.id(),new Report(number("1"),"复测",now,2,key(),true));
        assertThat(latest.state()).isEqualTo("MET");
        var atDue = goals.history(tenant,project,item.id(),1).deadline();
        assertThat(atDue.actual()).isEqualByComparingTo("4.5");
        assertThat(atDue.gap()).isEqualByComparingTo("2.5");
        assertThatThrownBy(() -> goals.archive(tenant,project,item.id(),new Archive(null,3,key(),true)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void validatesNumbersReporterEvidenceAndTimestamps() {
        for (var create : List.of(manual("1","1"),manual("0.00001","5"),manual("1","1000000000"),
                new Create("指标","MANUAL","秒",number("0"),number("1"),due,"outsider",key(),true),
                new Create("指标","MANUAL","秒",number("0"),number("1"),due,"",key(),false)))
            assertThatThrownBy(() -> goals.create(tenant,project,create))
                    .isInstanceOfAny(IllegalArgumentException.class,AccessDeniedException.class);
        var item = goals.create(tenant,project,manual("1","10"));
        var now = Instant.now();
        for (var invalid : List.of(new Report(number("5")," ",now,1,key(),true),
                new Report(number("5"),"依据",due,1,key(),true),new Report(number("5"),"依据",now,1,key(),false)))
            assertThatThrownBy(() -> goals.report(tenant,project,item.id(),invalid)).isInstanceOf(IllegalArgumentException.class);
        goals.report(tenant,project,item.id(),new Report(number("5"),"依据",now,1,key(),true));
        assertThatThrownBy(() -> goals.report(tenant,project,item.id(),
                new Report(number("6"),"旧数据",now.minusSeconds(2),2,key(),true))).isInstanceOf(IllegalArgumentException.class);
        assertThat(goals.history(tenant,project,item.id(),1).total()).isEqualTo(2);
    }

    TaskModels.Task act(TaskModels.Task task, String action) {
        var body = new HashMap<String,Object>(Map.of("action",action,"version",task.version,"requestId",key(),"confirmed",true));
        if (action.equals("SUBMIT")) body.putAll(Map.of("note","已核对","noEvidenceReason","现场核对"));
        return tasks.act(tenant,task.id,json.convertValue(body,TaskModels.Command.class)).task();
    }

    TaskModels.Task submitted() {
        var task = tasks.create(tenant,new TaskModels.Input("迁移报表","", "", project,null,List.of(),"editor",
                "default",List.of(),"P2",due,"数据一致",null,null,key(),true)).task();
        try (var ignored = ActorContext.bind("editor")) {
            return act(act(task,"CLAIM"),"SUBMIT");
        }
    }

    @Test void automationCountsOnlyAcceptedProjectTasksAndKeepsManagerOnlyAudit() {
        act(submitted(),"ACCEPT");
        var stale = new Create("已验收","ACCEPTED_TASKS","项",BigDecimal.ZERO,number("5"),due,"",key(),true);
        assertThatThrownBy(() -> goals.create(tenant,project,stale)).isInstanceOf(IllegalStateException.class);
        var item = goals.create(tenant,project,new Create("已验收","ACCEPTED_TASKS","项",number("1"),
                number("3"),due,"",key(),true));
        var next = submitted();
        assertThat(goals.list(tenant,project).items().getFirst().progress()).isEqualByComparingTo("0");
        act(next,"ACCEPT");
        var after = goals.list(tenant,project);
        assertThat(after.acceptedCount()).isEqualTo(2L);
        assertThat(after.items().getFirst().progress()).isEqualByComparingTo("50");
        assertThatThrownBy(() -> goals.report(tenant,project,item.id(),
                new Report(number("8"),"手工",Instant.now(),1,key(),true))).isInstanceOf(AccessDeniedException.class);
        var history = goals.history(tenant,project,item.id(),1);
        assertThat(history.total()).isEqualTo(2);
        assertThat(history.items().getFirst().taskId()).isEqualTo(next.id);
        assertThat(history.items().getFirst().actual()).isEqualByComparingTo("2");
        assertThat(history.items().getFirst().actor()).isEqualTo("default");
        try (var ignored = ActorContext.bind("reader")) {
            assertThat(goals.list(tenant,project).acceptedCount()).isNull();
            assertThat(goals.list(tenant,project).items()).isEmpty();
            assertThat(goals.risks(tenant).activeCount()).isZero();
            assertThatThrownBy(() -> goals.history(tenant,project,item.id(),1)).isInstanceOf(AccessDeniedException.class);
        }
        goals.archive(tenant,project,item.id(),new Archive(true,1,key(),true));
        act(submitted(),"ACCEPT");
        assertThat(goals.list(tenant,project).items().getFirst().actual()).isEqualByComparingTo("2");
        assertThat(goals.archive(tenant,project,item.id(),new Archive(false,2,key(),true)).state()).isEqualTo("MET");
        db.sql("""
                update team_objective_revision set due_at=(select updated_at from team_task where tenant_id=? and id=?)
                where objective_id=? and version=3
                """).params(tenant,next.id,item.id()).update();
        var atDue = goals.history(tenant,project,item.id(),1).deadline();
        assertThat(atDue.actual()).isEqualByComparingTo("2");
        assertThat(atDue.gap()).isEqualByComparingTo("1");
    }

    @Test void httpRequiresSessionAndExactTenantAndProject() throws Exception {
        var path = "/api/teamops/"+tenant+"/projects/"+project+"/objectives";
        var cookie = new Cookie(AuthController.COOKIE_NAME,tokens.issue("default"));
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).cookie(new Cookie(AuthController.COOKIE_NAME,tokens.issue("outsider"))))
                .andExpect(status().isForbidden());
        var response = mvc.perform(post(path).cookie(cookie).contentType("application/json")
                        .content(json.writeValueAsBytes(manual("50","25")))).andExpect(status().isOk())
                .andExpect(jsonPath("$.actual").value(50)).andReturn();
        var id = json.readTree(response.getResponse().getContentAsByteArray()).get("id").asString();
        mvc.perform(get("/api/teamops/"+tenant+"/objective-risks").cookie(cookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.activeCount").value(1));
        var other = org.create(new TeamOrgService.CreateTenant("第二组织",key(),true)).id();
        var another = project("",List.of());
        mvc.perform(get(path.replace(tenant,other)+"/"+id+"/history").cookie(cookie)).andExpect(status().isForbidden());
        mvc.perform(get(path.replace(project,another)+"/"+id+"/history").cookie(cookie)).andExpect(status().isForbidden());
    }
}
