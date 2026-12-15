package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;

import static com.finflow.studio.teamops.TeamOrgService.*;
import static com.finflow.studio.teamops.TeamProjectSubscriptions.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:subscriptions;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.storage.root=./target/subscription-storage", "finflow.teamops.mail-policy=",
        "finflow.teamops.scan-start-ms=3600000"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TeamProjectSubscriptionsTest extends TeamDatabaseTest {
    private static final String TOKEN = id();
    private static final String TENANT = "reminders";
    private static final State OFF = new State(false, false, false, 0);
    private final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    private String project;

    @DynamicPropertySource
    static void connectors(DynamicPropertyRegistry properties) throws IOException {
        var path = Files.createTempFile("reminders", ".json");
        path.toFile().deleteOnExit();
        Files.writeString(path, """
                {"tenants":{"reminders":{"outlookToken":"%s","people":{
                  "default":{"employeeId":"A01","email":"one@example.test"},
                  "owner":{"employeeId":"B02","email":"two@example.test"}
                }}}}
                """.formatted(TOKEN));
        properties.add("finflow.teamops.connectors",path::toString);
    }

    @Autowired TeamNoticeScanner scanner;
    @Autowired TeamSubscriptionScanner automation;
    @Autowired TeamProjectSubscriptions subscriptions;
    @Autowired TeamNotices notices;
    @Autowired TeamOrgService org;
    @Autowired TeamDirectory directory;
    @Autowired FixedAccountService accounts;
    @Autowired EnterpriseAgenda agenda;
    @Autowired EnterpriseCalendarBindings bindings;
    @Autowired TaskService tasks;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient db;

    private static String id() { return UUID.randomUUID().toString(); }

    @BeforeAll void seed() {
        try (var ignored = ActorContext.bind("default")) {
            db.sql("""
                    insert into team_tenant(id,name,created_by,created_at,bootstrap_request)
                    values('reminders','组织','default',current_timestamp,'test')
                    """).update();
            db.sql("""
                    insert into team_member(tenant_id,username,display_name,role,position_name,enabled,version)
                    values('reminders','default','管理员','ADMIN','',true,1)
                    """).update();
            for (String user : List.of("owner","staff")) {
                accounts.accept(accounts.invite(user,false).token(),id());
                org.member(TENANT,new EditMember(user,user,"MEMBER","","",List.of(),"",
                        true,List.of(),0,id(),true));
            }
        }
    }

    @BeforeEach void prepare() { project = assign("", "owner"); }

    private String assign(String previous, String owner) {
        try (var ignored = ActorContext.bind("default")) {
            return org.project(TENANT, new EditProject(previous,"发布项目","",owner,"","ACTIVE",
                    List.of("owner","staff"),null,null,List.of(),0,previous.isEmpty() ? 0 : 1,id(),true)).id();
        }
    }

    private List<TeamNotices.Item> alerts(String action) {
        return notices.inbox(TENANT,1,100,false).items().stream()
                .filter(n -> n.aggregateId().equals(project) && n.action().equals(action)).toList();
    }

    private Edit edit(boolean brief, boolean progress, boolean risk, long version) {
        return new Edit(brief,progress,risk,version,id(),true);
    }

    @Test void validatesTheWholeCommandAndBindsReplaysToTheProjectAndActor() {
        String other = assign("","owner");
        String unmapped = assign("", "staff");
        var edit = edit(true,false,true,0);
        try (var ignored = ActorContext.bind("staff")) {
            assertThatThrownBy(() -> subscriptions.save(TENANT,unmapped,edit)).isInstanceOf(AccessDeniedException.class);
            assertThat(subscriptions.save(TENANT,unmapped,edit(false,true,true,0)).progress()).isTrue();
            assertThatThrownBy(() -> subscriptions.state(TENANT,project)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> subscriptions.save(TENANT,project,edit)).isInstanceOf(AccessDeniedException.class);
        }
        try (var ignored = ActorContext.bind("owner")) {
            assertThat(subscriptions.state(TENANT,project)).isEqualTo(OFF);
            assertThatThrownBy(() -> subscriptions.save(TENANT,project,new Edit(true,false,null,0L,id(),true)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> subscriptions.save(TENANT,project,new Edit(true,false,true,0L,id(),false)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> json.readValue("{\"brief\":\"true\"}", Edit.class)).isInstanceOf(RuntimeException.class);
            var state = subscriptions.save(TENANT,project,edit);
            assertThat(state).isEqualTo(new State(true,false,true,1));
            assertThat(subscriptions.save(TENANT,project,edit)).isEqualTo(state);
            assertThatThrownBy(() -> subscriptions.save(TENANT,other,edit)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> subscriptions.save(TENANT,project,edit(false,false,false,0)))
                    .isInstanceOf(IllegalStateException.class);
            var next = subscriptions.save(TENANT,project,edit(false,false,false,1));
            assertThat(subscriptions.save(TENANT,project,edit)).isEqualTo(next);
            assertThat(subscriptions.state(TENANT,other)).isEqualTo(OFF);
        }
        try (var ignored = ActorContext.bind("default")) {
            assertThat(subscriptions.state(TENANT,project)).isEqualTo(OFF);
            var otherTenant = org.create(new CreateTenant("其他组织",id(),true)).id();
            assertThatThrownBy(() -> subscriptions.save(otherTenant,project,edit)).isInstanceOf(AccessDeniedException.class);
        }
    }

    private TaskModels.Task task(Instant due) {
        try (var ignored = ActorContext.bind("default")) {
            return tasks.create(TENANT,new TaskModels.Input("保密任务","","",project,"",List.of(),"staff",
                    "default",List.of(),"P2",due,"标准","","",id(),true)).task();
        }
    }

    private void act(String actor, TaskModels.Task task, String action) {
        try (var ignored = ActorContext.bind(actor)) {
            var result = tasks.act(TENANT,task.id,new TaskModels.Command(action,task.version,id(),true,
                    "原因",42,"私密内容","",null,"","",null,"",null,null,null));
            task.version = result.task().version;
        }
    }

    @Test void coalescesNewProgressWithoutConsumingPendingWorkOrReplayingActivityWhileOff() {
        var a = task(now.plusSeconds(7200));
        var b = task(now.plusSeconds(7300));
        act("staff",a,"CLAIM");
        act("staff",b,"CLAIM");
        try (var owner = ActorContext.bind("owner")) {
            subscriptions.save(TENANT,project,edit(false,true,false,0));
            act("default",a,"REMIND");
            scanner.scan(TENANT,now);
            assertThat(alerts("PROJECT_PROGRESS")).isEmpty();
            act("staff",a,"PROGRESS");
            act("staff",a,"PROGRESS");
            act("staff",b,"PROGRESS");
            scanner.scan(TENANT,now);
            var alert = alerts("PROJECT_PROGRESS").getFirst();
            assertThat(alert.title()).contains("2 项任务").doesNotContain("保密任务","私密内容");
            assertThat(notices.canDeliver(TENANT,alert.id())).isFalse();
            notices.read(TENANT,new TeamNotices.Read(alert.id(),id()));
            act("staff",a,"PROGRESS");
            subscriptions.save(TENANT,project,edit(false,true,true,1));
            scanner.scan(TENANT,now.plusSeconds(3599));
            assertThat(alerts("PROJECT_PROGRESS")).hasSize(1);
            scanner.scan(TENANT,now.plusSeconds(3600));
            scanner.scan(TENANT,now.plusSeconds(3601));
            assertThat(alerts("PROJECT_PROGRESS")).hasSize(2);
            subscriptions.save(TENANT,project,edit(false,false,false,2));
            act("staff",a,"PROGRESS");
            subscriptions.save(TENANT,project,edit(false,true,false,3));
            scanner.scan(TENANT,now.plusSeconds(9000));
            assertThat(alerts("PROJECT_PROGRESS")).hasSize(2);
        }
    }

    @Test void concurrentScansSkipTheActorAndDoNotGenerateMoreProjectChanges() throws Exception {
        var original = task(now.plusSeconds(86400));
        assign(project,"staff");
        try (var actor = ActorContext.bind("staff")) {
            subscriptions.save(TENANT,project,edit(false,true,false,0));
            act("staff",original,"CLAIM");
            act("staff",original,"PROGRESS");
            automation.scan(TENANT,now);
            assertThat(alerts("PROJECT_PROGRESS")).isEmpty();
        }
        try (var admin = ActorContext.bind("default")) {
            subscriptions.save(TENANT,project,edit(false,true,false,0));
            act("staff",original,"PROGRESS");
            long revision = revision();
            try (var threads = Executors.newFixedThreadPool(2)) {
                var first = threads.submit(() -> automation.scan(TENANT,now));
                var second = threads.submit(() -> automation.scan(TENANT,now));
                first.get();
                second.get();
            }
            automation.scan(TENANT,now.plusSeconds(7200));
            assertThat(alerts("PROJECT_PROGRESS")).hasSize(1);
            assertThat(revision()).isEqualTo(revision);
        }
        try (var actor = ActorContext.bind("staff")) {
            assertThat(alerts("PROJECT_PROGRESS")).isEmpty();
        }
    }

    private long revision() {
        return db.sql("select revision from team_tenant where id=?").param(TENANT).query(Long.class).single();
    }

    @Test void onlyNewRisksRearmAndAFormerManagerLosesEvenHistoricalReceipts() {
        var a = task(now.plusSeconds(20));
        var b = task(now.plusSeconds(40));
        act("staff",a,"CLAIM");
        act("staff",a,"BLOCK");
        try (var owner = ActorContext.bind("owner")) {
            scanner.scan(TENANT,now);
            assertThat(alerts("PROJECT_RISK")).isEmpty();
            var edit = edit(false,false,true,0);
            subscriptions.save(TENANT,project,edit);
            scanner.scan(TENANT,now);
            var first = alerts("PROJECT_RISK").getFirst();
            assertThat(notices.canDeliver(TENANT,first.id())).isFalse();
            act("default",a,"GUIDANCE");
            scanner.scan(TENANT,now.plusSeconds(1));
            assertThat(alerts("PROJECT_RISK")).hasSize(1);
            act("staff",a,"RESUME");
            act("staff",a,"BLOCK");
            scanner.scan(TENANT,now.plusSeconds(5));
            assertThat(alerts("PROJECT_RISK")).hasSize(2);
            scanner.scan(TENANT,now.plusSeconds(45));
            scanner.scan(TENANT,now.plusSeconds(50));
            assertThat(alerts("PROJECT_RISK")).hasSize(3).anyMatch(r -> r.title().contains("2 项任务"));
            assign(project,"default");
            assertThat(directory.scope(TENANT).inProject(project)).isTrue();
            assertThat(alerts("PROJECT_RISK")).isEmpty();
            assertThatThrownBy(() -> notices.read(TENANT,new TeamNotices.Read(first.id(),id())))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> subscriptions.save(TENANT,project,edit)).isInstanceOf(AccessDeniedException.class);
            act("staff",b,"CLAIM");
            act("staff",b,"BLOCK");
            scanner.scan(TENANT,now.plusSeconds(60));
            assertThat(db.sql("select count(*) from team_event where tenant_id=? and aggregate_id=? and action='PROJECT_RISK'")
                    .params(TENANT,project).query(Integer.class).single()).isEqualTo(3);
        }
    }

    private void schedule(String external, String employee, String series, long version, Instant at) {
        agenda.calendar(TENANT,"Bearer " + TOKEN,new EnterpriseAgenda.Appointment(external,employee,version,at == null,
                at == null ? null : "私密日程",at,at == null ? null : at.plusSeconds(900),at == null ? null : "UTC",series));
    }

    private void bind(String external, String kind, String target) {
        bindings.bind(TENANT,new EnterpriseCalendarBindings.Edit(external,1L,kind,target,0L,id(),true));
    }

    @Test void matchesOnlyTheOrganizersEffectiveLiveOutlookBindingAndDeduplicatesRenames() {
        String other = assign("","owner");
        Instant start = now.plusSeconds(1800);
        try (var owner = ActorContext.bind("owner")) {
            subscriptions.save(TENANT,project,edit(true,false,false,0));
            schedule("private-slot","B02","weekly",1,start);
            schedule("exception","B02","weekly",1,start);
            schedule("cancelled","B02","weekly",1,start);
            schedule("cancelled","B02","weekly",2,null);
            schedule("started","B02","weekly",1,now.minusSeconds(1));
            bind("private-slot","SERIES",project);
            bind("exception","INSTANCE",other);
            try (var admin = ActorContext.bind("default")) {
                schedule("others","A01","weekly",1,start);
                bind("others","INSTANCE",project);
            }
            scanner.scan(TENANT,now.minusSeconds(1));
            assertThat(alerts("PROJECT_BRIEF")).isEmpty();
            scanner.scan(TENANT,now);
            schedule("private-slot","B02","weekly",2,start);
            scanner.scan(TENANT,now.plusSeconds(60));
            var rows = alerts("PROJECT_BRIEF");
            assertThat(rows).hasSize(1);
            assertThat(rows.getFirst().kind()).isEqualTo("project");
            assertThat(notices.canDeliver(TENANT,rows.getFirst().id())).isFalse();
            assertThat(json.writeValueAsString(rows)).doesNotContain("private-slot","weekly","私密日程","B02");
            assertThat(db.sql("select details from team_event where tenant_id=? and aggregate_id=? and action='PROJECT_BRIEF'")
                    .params(TENANT,project).query(String.class).single())
                    .doesNotContain("private-slot","weekly","私密日程","B02",EnterpriseAgenda.digest("B02"));
            schedule("private-slot","B02","weekly",3,start.plusSeconds(600));
            scanner.scan(TENANT,now.plusSeconds(600));
            assertThat(alerts("PROJECT_BRIEF")).hasSize(2);
            try (var admin = ActorContext.bind("default")) {
                assertThat(alerts("PROJECT_BRIEF")).isEmpty();
            }
        }
    }
}
