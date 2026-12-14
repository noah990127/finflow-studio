package com.finflow.studio.teamops;

import com.finflow.studio.auth.*;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static com.finflow.studio.teamops.TaskModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:enterprise-progress;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.storage.root=./target/enterprise-progress-storage",
        "finflow.teamops.scan-start-ms=3600000"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EnterpriseProgressTest extends TeamDatabaseTest {
    private static final String TOKEN = key(), OTHER = key(), WELINK = key();
    private static final String INTERNAL = "/internal/teamops/alpha/wetask/";
    private static final String AUTH = "Bearer " + TOKEN;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired TaskService tasks;
    @Autowired SessionTokenService tokens;
    @Autowired FixedAccountService accounts;
    @Autowired EnterpriseProgress adapter;
    @Autowired EnterpriseDelivery delivery;
    Task task;
    String externalId, ui;

    static String key() { return UUID.randomUUID().toString(); }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws IOException {
        var file = Files.createTempFile("wetask-progress-test-", ".json");
        file.toFile().deleteOnExit();
        Files.writeString(file,"""
                {"tenants":{"alpha":{"wetaskToken":"%s","welinkToken":"%s",
                 "people":{"owner":{"employeeId":"E01"},"peer":{"employeeId":"E02"}},
                 "projects":{"local":"P01","elsewhere":"P02"}},"beta":{"wetaskToken":"%s"}}}
                """.formatted(TOKEN,WELINK,OTHER));
        registry.add("finflow.teamops.connectors",file::toString);
    }

    @BeforeAll void directory() {
        try (var ignored = ActorContext.bind("default")) {
            db.update("""
                    insert into team_tenant(id,name,created_by,created_at,bootstrap_request)
                    values('alpha','试点','default',current_timestamp,?)
                    """,key());
            for (String user : List.of("owner","peer","default")) {
                boolean admin = user.equals("default");
                if (!admin) accounts.accept(accounts.invite(user,false).token(),key());
                db.update("""
                        insert into team_member(tenant_id,username,display_name,role,position_name,enabled,version)
                        values('alpha',?,?,?,'',true,1)
                        """,user,user,admin ? "ADMIN" : "MEMBER");
            }
            db.update("""
                    insert into team_project(tenant_id,id,name,owner,goal,status,planned_progress,version)
                    values('alpha','local','试点项目','default','验收','ACTIVE',0,1)
                    """);
            db.update("insert into team_project_member values('alpha','local','owner'),('alpha','local','peer')");
        }
    }

    private Task create() {
        try (var ignored = ActorContext.bind("default")) {
            return tasks.create("alpha",new Input("核对结果","","","local",null,List.of(),"owner","default",
                    List.of(),"P2",Instant.now().plusSeconds(86400),"审核",null,null,key(),true)).task();
        }
    }

    @BeforeEach void setup() {
        task = create();
        externalId = "W-" + key();
        ui = "/api/teamops/alpha/tasks/" + task.id + "/external-progress";
    }

    private Cookie cookie(String user) { return new Cookie(AuthController.COOKIE_NAME,tokens.issue(user)); }

    private ResultActions attach(String user, String requestId, boolean confirmed) throws Exception {
        var body = new EnterpriseProgress.Attach(externalId,task.version,requestId,confirmed);
        return mvc.perform(post(ui).cookie(cookie(user)).contentType("application/json").content(json.writeValueAsBytes(body)));
    }

    private void link() throws Exception {
        attach("default",key(),true).andExpect(status().isOk()).andExpect(jsonPath("$.linked").value(true))
                .andExpect(jsonPath("$.sourceVersion").isEmpty()).andExpect(jsonPath("$.externalId").value(externalId));
    }

    private Map<String,Object> event(long sequence, String action) {
        return new HashMap<>(Map.of("eventId",key(),"externalId",externalId,"projectKey","P01","employeeId","E01",
                "version",task.version+sequence-1,"sourceVersion",sequence,"action",action));
    }

    private ResultActions send(Map<String,Object> body) throws Exception {
        return mvc.perform(post(INTERNAL + "progress").header("Authorization",AUTH)
                .contentType("application/json").content(json.writeValueAsBytes(body)));
    }

    private EnterpriseDelivery.Job claimDispatch(Task item) {
        try (var ignored = ActorContext.bind("default")) {
            var preview = delivery.preview("alpha","wetask",item.id);
            var approval = new EnterpriseDelivery.Approval(key(),item.version,preview.fingerprint(),true);
            delivery.approve("alpha","wetask",item.id,approval);
        }
        return delivery.claim("alpha","wetask");
    }

    private void report(EnterpriseDelivery.Job job, String outcome, String external, boolean reconcile) {
        var receipt = new EnterpriseDelivery.Receipt(job.id(),job.lease(),outcome,external);
        delivery.complete("alpha","wetask",receipt,reconcile);
    }

    @Test void serviceAuthorizationIsIndependentOfSessionAndTenant() throws Exception {
        link();
        var bytes = json.writeValueAsBytes(event(1,"CLAIM"));
        mvc.perform(post(INTERNAL + "progress").cookie(cookie("default"))
                .contentType("application/json").content(bytes)).andExpect(status().isForbidden());
        mvc.perform(get(INTERNAL + "links")).andExpect(status().isForbidden());
        for (String token : List.of(OTHER,WELINK)) {
            mvc.perform(post(INTERNAL + "progress").header("Authorization","Bearer " + token)
                    .contentType("application/json").content(bytes)).andExpect(status().isForbidden());
        }
        mvc.perform(get("/internal/teamops/beta/wetask/links").header("Authorization",AUTH))
                .andExpect(status().isForbidden());
        mvc.perform(get("/internal/teamops/beta/wetask/links").header("Authorization","Bearer " + OTHER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get(ui).header("Authorization",AUTH)).andExpect(status().isUnauthorized());
        mvc.perform(get(ui).cookie(cookie("peer"))).andExpect(status().isForbidden());
    }

    @Test void managerAttachesOnceAndCannotRaceOutstandingDispatch() throws Exception {
        send(event(1,"CLAIM")).andExpect(status().isForbidden());
        mvc.perform(get(ui).cookie(cookie("default"))).andExpect(jsonPath("$.canLink").value(true));
        attach("owner",key(),true).andExpect(status().isForbidden());
        attach("default",key(),false).andExpect(status().isBadRequest());
        var job = claimDispatch(task);
        attach("default",key(),true).andExpect(status().isConflict());
        report(job,"UNCERTAIN",null,false);
        attach("default",key(),true).andExpect(status().isConflict());
        report(job,"FAILED",null,true);
        var request = key();
        attach("default",request,true).andExpect(status().isOk());
        attach("default",request,true).andExpect(status().isOk());
        attach("default",key(),true).andExpect(status().isConflict());
        var another = create();
        mvc.perform(post("/api/teamops/alpha/tasks/" + another.id + "/external-progress").cookie(cookie("default"))
                .contentType("application/json").content(json.writeValueAsBytes(
                        new EnterpriseProgress.Attach(externalId,another.version,key(),true)))).andExpect(status().isConflict());
        assertThat(db.queryForObject("select count(*) from team_event where aggregate_id=? and action='LINK_WETASK'",
                Integer.class,task.id)).isOne();
    }

    @Test void serviceCannotOverrideOwnerProjectOrDisabledMembership() throws Exception {
        link();
        var claim = event(1,"CLAIM");
        claim.put("employeeId","E02");
        send(claim).andExpect(status().isForbidden());
        claim.put("employeeId","E01");
        claim.put("projectKey","P02");
        send(claim).andExpect(status().isForbidden());
        try {
            db.update("update team_member set enabled=false where tenant_id='alpha' and username='owner'");
            send(event(1,"CLAIM")).andExpect(status().isForbidden());
            mvc.perform(get(ui).cookie(cookie("default"))).andExpect(jsonPath("$.needsReconciliation").value(true));
        } finally {
            db.update("update team_member set enabled=true where tenant_id='alpha' and username='owner'");
        }
        try (var ignored = ActorContext.bind("default")) {
            task = tasks.act("alpha",task.id,json.convertValue(Map.of("action","ASSIGN","version",task.version,
                    "requestId",key(),"confirmed",true,"owner","peer","reason","调岗"),Command.class)).task();
        }
        send(event(1,"CLAIM")).andExpect(status().isForbidden());
        mvc.perform(get(ui).cookie(cookie("default"))).andExpect(jsonPath("$.needsReconciliation").value(true));
    }

    @Test void concurrentRetriesAreIdempotentAndOutOfOrderEventsNeverOverwriteWork() throws Exception {
        link();
        var claim = event(1,"CLAIM");
        claim.put("sourceVersion",10);
        var input = json.convertValue(claim,EnterpriseProgress.Change.class);
        Callable<String> run = () -> {
            try (var ignored = ActorContext.bind("peer")) {
                String outcome = adapter.progress("alpha",AUTH,input).outcome();
                assertThat(ActorContext.current()).isEqualTo("peer");
                return outcome;
            }
        };
        try (var pool = Executors.newFixedThreadPool(4)) {
            var outcomes = new ArrayList<String>();
            for (var future : pool.invokeAll(List.of(run,run,run,run))) outcomes.add(future.get());
            assertThat(outcomes).containsExactlyInAnyOrder("APPLIED","DUPLICATE","DUPLICATE","DUPLICATE");
        }
        claim.put("note","修改内容");
        send(claim).andExpect(status().isConflict());
        var late = event(2,"PROGRESS");
        late.putAll(Map.of("note","过期","progress",60));
        send(late).andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("STALE"))
                .andExpect(jsonPath("$.sourceVersion").value(10));
        send(late).andExpect(jsonPath("$.outcome").value("DUPLICATE"));
        var update = event(11,"PROGRESS");
        update.putAll(Map.of("note","有效更新","progress",30));
        send(update).andExpect(status().isConflict());
        update.put("version",task.version+1);
        send(update).andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("APPLIED"));
        assertThat(db.queryForObject("select count(*) from team_activity where task_id=? and actor='owner'",
                Integer.class,task.id)).isEqualTo(2);
        assertThat(db.queryForObject("select progress from team_task where id=?",Integer.class,task.id)).isEqualTo(30);
    }

    @Test void ownerAndLeaderSeeTheSameProgressAndRetriesDoNotRenotify() throws Exception {
        link();
        send(event(1,"CLAIM")).andExpect(status().isOk());
        var update = event(2,"PROGRESS");
        update.putAll(Map.of("note","已完成核对","progress",75));
        send(update).andExpect(jsonPath("$.outcome").value("APPLIED"));
        send(update).andExpect(jsonPath("$.outcome").value("DUPLICATE"));
        for (String viewer : List.of("owner","default")) {
            try (var ignored = ActorContext.bind(viewer)) {
                var page = tasks.list("alpha","","local","","IN_PROGRESS","",viewer.equals("owner"),1,30);
                assertThat(page.items()).filteredOn(t -> t.id.equals(task.id)).singleElement().satisfies(t -> {
                    assertThat(t.progress).isEqualTo(75);
                    assertThat(t.lastNote).isEqualTo("已完成核对");
                    assertThat(t.version).isEqualTo(task.version+2);
                });
            }
        }
        assertThat(db.queryForObject("""
                select count(*) from team_notice n join team_event e on e.tenant_id=n.tenant_id and e.id=n.event_id
                where e.tenant_id='alpha' and e.aggregate_id=? and e.action='PROGRESS' and n.recipient='default'
                """,Integer.class,task.id)).isOne();
    }

    @Test void remoteCompletionRequiresEvidenceAndIndependentReview() throws Exception {
        var job = claimDispatch(task);
        send(event(1,"CLAIM")).andExpect(status().isForbidden());
        report(job,"SENT",externalId,false);
        send(event(1,"CLAIM")).andExpect(jsonPath("$.status").value("IN_PROGRESS"));
        var progress = event(2,"PROGRESS");
        progress.putAll(Map.of("progress",90,"note","已核对"));
        send(progress).andExpect(jsonPath("$.outcome").value("APPLIED"));
        var blocked = event(3,"BLOCK");
        blocked.put("reason","等待审批");
        send(blocked).andExpect(jsonPath("$.status").value("BLOCKED"));
        send(event(4,"RESUME")).andExpect(jsonPath("$.status").value("IN_PROGRESS"));
        var submit = event(5,"SUBMIT");
        submit.put("note","就绪");
        send(submit).andExpect(status().isBadRequest());
        submit.put("evidenceUrl","https://example.org/result");
        send(submit).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUBMITTED"));
        send(event(6,"ACCEPT")).andExpect(status().isBadRequest());
        mvc.perform(get(ui).cookie(cookie("owner"))).andExpect(jsonPath("$.lastAction").value("SUBMIT"))
                .andExpect(jsonPath("$.sourceVersion").value(5)).andExpect(jsonPath("$.syncedAt").isNotEmpty());
        assertThat(ActorContext.isBound()).isFalse();
        try (var ignored = ActorContext.bind("default")) {
            var detail = tasks.detail("alpha",task.id);
            assertThat(detail.task().version).isEqualTo(task.version+5);
            assertThat(detail.history().getFirst().actor()).isEqualTo("owner");
            assertThat(detail.history().getFirst().evidenceUrl()).isEqualTo("https://example.org/result");
            assertThat(detail.task().actions).contains("ACCEPT");
            var approval = json.convertValue(Map.of("action","ACCEPT","version",detail.task().version,
                    "requestId",key(),"confirmed",true),Command.class);
            assertThat(tasks.act("alpha",task.id,approval).task().status).isEqualTo("ACCEPTED");
        }
    }

    private JsonNode currentLink() throws Exception {
        var result = mvc.perform(get(INTERNAL+"links").header("Authorization",AUTH))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        for (var item : json.readTree(result).get("items")) {
            if (task.id.equals(item.get("taskId").stringValue())) return item;
        }
        throw new AssertionError("Missing task binding");
    }

    @Test void outgoingProgressDistinguishesLocalChangesFromInboundEchoWithoutLeakingNotes() throws Exception {
        report(claimDispatch(task),"SENT",externalId,false);
        var initial = currentLink();
        assertThat(initial.get("source").stringValue()).isEqualTo("LOCAL");
        assertThat(initial.get("progress").intValue()).isZero();
        send(event(1,"CLAIM")).andExpect(status().isOk());
        var inbound = event(2,"PROGRESS");
        inbound.putAll(Map.of("note","上游备注","progress",45));
        send(inbound).andExpect(status().isOk());
        var remote = currentLink();
        assertThat(remote.get("source").stringValue()).isEqualTo("WETASK");
        assertThat(remote.get("progress").intValue()).isEqualTo(45);
        assertThat(remote.toString()).doesNotContain("上游备注","note","lastNote");
        try (var ignored = ActorContext.bind("owner")) {
            var update = json.convertValue(Map.of("action","PROGRESS","version",task.version+2,
                    "requestId",key(),"note","本地备注","progress",65),Command.class);
            task = tasks.act("alpha",task.id,update).task();
        }
        var local = currentLink();
        assertThat(local.get("source").stringValue()).isEqualTo("LOCAL");
        assertThat(local.get("progress").intValue()).isEqualTo(65);
        assertThat(Instant.parse(local.get("updatedAt").stringValue())).isEqualTo(task.updatedAt);
        assertThat(local.toString()).doesNotContain("本地备注","note","lastNote");
        try (var ignored = ActorContext.bind("default")) {
            var reassign = json.convertValue(Map.of("action","ASSIGN","version",task.version,
                    "requestId",key(),"confirmed",true,"owner","peer","reason","移交"),Command.class);
            tasks.act("alpha",task.id,reassign);
        }
        var stale = currentLink();
        assertThat(stale.get("needsReconciliation").booleanValue()).isTrue();
        assertThat(stale.propertyNames()).doesNotContain("progress","updatedAt","source");
    }

    @Test void reconciliationPagesListOnlyBoundTasksWithoutRepeats() throws Exception {
        link();
        var other = create();
        report(claimDispatch(other),"SENT",key(),false);
        var hidden = create();
        mvc.perform(get(INTERNAL+"links").header("Authorization",AUTH).param("size","201"))
                .andExpect(status().isBadRequest());
        var seen = new HashSet<String>();
        String after = "";
        do {
            var page = adapter.links("alpha",AUTH,after,1);
            assertThat(page.items()).hasSize(1);
            assertThat(page.items().getFirst().linkedAt()).isNotNull();
            assertThat(seen.add(page.items().getFirst().taskId())).isTrue();
            after = page.nextAfter();
        } while (!after.isEmpty());
        assertThat(seen).contains(task.id,other.id).doesNotContain(hidden.id);
    }
}
