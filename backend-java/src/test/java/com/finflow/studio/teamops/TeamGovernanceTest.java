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

import java.math.BigDecimal;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.*;

import static com.finflow.studio.teamops.TeamGovernance.*;
import static com.finflow.studio.teamops.TeamGovernanceController.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:team-governance;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/team-governance-storage",
        "finflow.teamops.meeting-model-enabled=true","finflow.teamops.scan-start-ms=3600000"})
@AutoConfigureMockMvc
class TeamGovernanceTest extends TeamDatabaseTest {
    @Autowired TeamGovernance governance;
    @Autowired TeamGovernanceController api;
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired TeamTools tools;
    @Autowired TeamIntake intake;
    @Autowired MockMvc mvc;
    @Autowired SessionTokenService sessions;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    String tenant;
    ActorContext.Scope identity;
    static String key() { return UUID.randomUUID().toString(); }

    @BeforeEach void setup() {
        identity = ActorContext.bind("default");
        tenant = org.create(new CreateTenant("审计组织",key(),true)).id();
    }
    @AfterEach void close() { identity.close(); }
    Filters filter(String kind) { return new Filters(kind,null,null,null,null,null,null); }

    @Test void serializedAdmissionCountsFailuresAndRetainsDeniedAttemptsWithoutExecutingCommands() throws Exception {
        String tool = "task.search";
        var rule = new Edit(tool,true,2,null,null,0,true,key());
        api.save(tenant,rule);
        api.save(tenant,rule);
        assertThatThrownBy(() -> api.save(tenant,new Edit(tool,true,3,null,null,0,true,key())))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> tools.invoke(tenant,tool,Map.of("bad","private"),""))
                .isInstanceOf(IllegalArgumentException.class);
        Callable<String> read = () -> {
            try (var actor = ActorContext.bind("default")) {
                tools.invoke(tenant,tool,Map.of(),"");
                return "ok";
            } catch (IllegalStateException ex) { return ex.getMessage(); }
        };
        try (var pool = Executors.newFixedThreadPool(5)) {
            var results = new ArrayList<String>();
            for (var result : pool.invokeAll(Collections.nCopies(5,read))) results.add(result.get());
            assertThat(results).containsOnlyOnce("ok").containsOnly("ok","此能力已达到组织日限额");
        }
        var stats = api.policies(tenant).getBody().rows().stream()
                .filter(row -> tool.equals(row.agent().name())).findFirst().orElseThrow();
        assertThat(stats.today().admitted()).isEqualTo(2);
        assertThat(stats.today().blocked()).isEqualTo(4);
        assertThat(stats.policy().version()).isEqualTo(1);
        api.save(tenant,new Edit("task.create_draft",false,0,null,null,0,true,key()));
        assertThatThrownBy(() -> tools.invoke(tenant,"task.create_draft",Map.of("title","private"),key()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("暂停");
        assertThat(db.queryForObject("select count(*) from team_task where tenant_id=?",Integer.class,tenant)).isZero();
        var events = api.audit(tenant,filter("agent"),1).getBody().items();
        assertThat(events).extracting(Item::outcome).contains("LIMIT","INVALID_REQUEST","OK","PAUSED");
        assertThat(json.writeValueAsString(events)).doesNotContain("private");
    }

    @Test void costUsesAdmissionPriceIgnoresSensitiveDataAndMissingUsageStaysUnknown() {
        api.save(tenant,new Edit(MEETING,true,0,new BigDecimal("8.2"),new BigDecimal("18.5"),0,true,key()));
        try (var run = governance.start(tenant,MEETING,"segments=2")) {
            run.model(Map.of("model","local-1","hash","a".repeat(64),"baseUrl","private"));
            run.receipt(Map.of("usage",Map.of("inputTokens",1000,"outputTokens",300,"cachedInputTokens",450),
                    "content","private"));
            api.save(tenant,new Edit(MEETING,true,0,null,null,1,true,key()));
            run.success();
        }
        try (var run = governance.start(tenant,MEETING,"")) {
            run.receipt(Map.of("usage",Map.of("inputTokens",0,"outputTokens",-1)));
        }
        var items = api.audit(tenant,filter("agent"),1).getBody().items();
        var priced = items.stream().filter(i -> i.outcome().equals("OK")).findFirst().orElseThrow();
        var unknown = items.stream().filter(i -> i.outcome().equals("FAILED")).findFirst().orElseThrow();
        assertThat(priced.estimatedCny()).isEqualByComparingTo("0.01375");
        assertThat(priced.cachedTokens()).isEqualTo(450);
        assertThat(priced.modelName()).isEqualTo("local-1");
        assertThat(priced.policyVersion()).isOne();
        assertThat(unknown.estimatedCny()).isNull();
        assertThat(unknown.outputTokens()).isNull();
        assertThat(json.writeValueAsString(items)).doesNotContain("private");
        assertThatThrownBy(() -> api.save(tenant,new Edit(MEETING,true,1,BigDecimal.ONE,null,2,true,key())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void meetingEndpointCannotUseCredentialsToolsOrDriftFromPin() {
        var pin = "https://example.org/v1";
        TeamIntake.requireSafeEndpoint(Map.of("baseUrl",pin,"tools",List.of()),pin);
        assertThatThrownBy(() -> TeamIntake.requireSafeEndpoint(Map.of("baseUrl",pin,"tools",List.of("write")),pin))
                .isInstanceOf(IllegalStateException.class);
        for (var address : List.of("http://example.org","https://unknown.example.org","https://user@example.org",
                "https://example.org?credential=x", "https://example.org#x")) {
            assertThatThrownBy(() -> TeamIntake.requireSafeEndpoint(Map.of("baseUrl",address,"tools",List.of()),pin))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void pausedModelKeepsLocalDraftAvailableAndDoesNotContactWorker() {
        api.save(tenant,new Edit(INTAKE,false,0,null,null,0,true,key()));
        var draft = intake.generate(List.of(new TeamMeetingTranscript.Segment("1","","","请明天交付预算")),
                false,true,Map.of(), ZonedDateTime.now(),tenant).draft();
        assertThat(draft.mode()).isEqualTo("RULES");
        assertThat(draft.warning()).contains("暂停");
        assertThat(api.audit(tenant,filter("agent"),1).getBody().items()).extracting(Item::outcome).containsExactly("PAUSED");
        var change = api.audit(tenant,filter("agent_policy"),1).getBody().items().getFirst();
        var replay = api.replay(tenant,change.id()).getBody();
        assertThat(replay.policy().get("before").enabled()).isTrue();
        assertThat(replay.policy().get("after").enabled()).isFalse();
        assertThat(replay.history()).hasSize(1);
    }

    @Test void auditSearchProjectionExportAndReadOnlyReplayRemainTenantScoped() {
        String other = org.create(new CreateTenant("另一家",key(),true)).id();
        String id = (String)tools.invoke(tenant,"task.create_draft",Map.of("title","私密任务"),key()).get("correlation_id");
        assertThat(api.replay(tenant,id).getBody().record().outcome()).isEqualTo("OK");
        assertThat(api.audit(tenant,new Filters("agent",null,null,null,id,null,null),1).getBody().items()).hasSize(1);
        assertThatThrownBy(() -> api.replay(other,id)).isInstanceOf(AccessDeniedException.class);
        assertThat(api.audit(other,filter("agent"),1).getBody().items()).isEmpty();
        var export = new Export(filter(""),key(),true);
        var data = api.download(tenant,export).getBody();
        assertThat(data.items()).extracting(Item::kind).contains("tenant","agent","task");
        assertThat(json.writeValueAsString(data)).doesNotContain("私密任务","snapshot","request_id","details");
        assertThatThrownBy(() -> api.download(tenant,export)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> api.download(tenant,new Export(filter(""),key(),false))).isInstanceOf(IllegalArgumentException.class);
        assertThat(api.audit(tenant,filter("audit"),1).getBody().items()).hasSize(1);
        assertThat(db.queryForObject("select count(*) from team_task where tenant_id=?",Integer.class,tenant)).isOne();
        String member = accounts.accept(accounts.invite("u"+key(),false).token(),key());
        org.member(tenant,new EditMember(member,"同事","LEADER","","",List.of(),"",true,List.of(),0,key(),true));
        try (var ignored = ActorContext.bind(member)) {
            assertThatThrownBy(() -> api.policies(tenant)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> api.audit(tenant,filter(""),1)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> api.replay(tenant,id)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> api.download(tenant,export)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> api.save(tenant,new Edit(INTAKE,false,0,null,null,0,true,key())))
                    .isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void httpContractIncludesNoStoreAndStrictConfirmation() throws Exception {
        var cookie = new Cookie(AuthController.COOKIE_NAME,sessions.issue("default"));
        var path = "/api/teamops/"+tenant+"/governance";
        mvc.perform(get(path+"/audit?kind=tenant&from=2020-01-01&actor=default").cookie(cookie))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.items[0].action").value("CREATE"));
        var request = json.writeValueAsString(new Edit(DECISION,false,6,null,null,0,true,key()));
        mvc.perform(post(path+"/policy").cookie(cookie).contentType("application/json")
                .content(request.replace("true","\"true\""))).andExpect(status().isBadRequest());
        mvc.perform(post(path+"/policy").cookie(cookie).contentType("application/json").content(request))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rows[2].policy.dailyLimit").value(6));
        mvc.perform(post(path+"/export").cookie(cookie).contentType("application/json")
                .content(json.writeValueAsString(new Export(filter("agent_policy"),key(),true))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].ref").value(DECISION));
    }
}
