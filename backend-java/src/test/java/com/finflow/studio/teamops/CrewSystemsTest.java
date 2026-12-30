package com.finflow.studio.teamops;

import com.finflow.studio.assistant.WebObjective;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.AuthController;
import com.finflow.studio.auth.SessionTokenService;
import com.finflow.studio.teamops.CrewSystems.*;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static com.finflow.studio.teamops.TeamDevices.hash;
import static com.finflow.studio.teamops.TeamDevices.uuid;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:crew-systems;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.auth.default-username=host","finflow.auth.default-password=catalog-test-password",
        "finflow.teamops.scan-start-ms=3600000","finflow.storage.root=./target/crew-systems",
        "finflow.worker.base-url=http://127.0.0.1:1"})
@Transactional
@AutoConfigureMockMvc
class CrewSystemsTest extends TeamDatabaseTest {
    @Autowired JdbcTemplate db;
    @Autowired CrewSystems systems;
    @Autowired CrewSystemsController api;
    @Autowired TeamDevices devices;
    @Autowired ObjectMapper json;
    @Autowired MockMvc mvc;
    @Autowired SessionTokenService tokens;
    private ActorContext.Scope login;
    private TeamDevices.Paired desktop;
    private static final String ORG="north", URL="https://ledger.example.org/#/portal";
    private static final List<String> WEB=List.of("BROWSER_GOAL","BROWSER_DOWNLOAD");
    private static final String SIG=hash("monthly review"), CLICK="click:"+hash("入口"), DOWNLOAD="download:"+hash("明细");

    @BeforeEach void start() {
        login=ActorContext.bind("host");
        for (String org:List.of(ORG,"south")) {
            db.update("insert into team_tenant(id,name,created_by,created_at,bootstrap_request) values(?,?,?,current_timestamp,?)",
                    org,org,"host",uuid());
            member(org,"host");
        }
        desktop=pair();
    }

    @AfterEach void close() { login.close(); }

    private void member(String org,String actor) {
        db.update("""
                insert into team_member(tenant_id,username,display_name,role,position_name,enabled,version)
                values(?,?,'员工','MEMBER','',true,1)
                """,org,actor);
    }

    private TeamDevices.Paired pair() {
        return pair(true);
    }

    private TeamDevices.Paired pair(boolean browser) {
        var code=devices.pairing(ORG,"CLI");
        var paired=devices.pair(new TeamDevices.Enrol(code.code(),"本机",hash(uuid()).substring(0,43),
                List.of("LIST","IMPORT"),List.of(),"CLI",true));
        devices.approve(ORG,paired.deviceId(),paired.fingerprint(),new TeamDevices.Grants(false,false,browser,0));
        return paired;
    }

    private Save web(String revision,String url,List<String> tools,String id) {
        return new Save(revision,true,desktop.deviceId(),1L,"费用系统","核对本月报销","WEB",url,tools,id);
    }
    private Catalog addSite() {
        return api.save(ORG,web(api.list(ORG).revision(),"https://LEDGER.example.org:443#/portal",WEB,null));
    }
    private Scope scope(Catalog catalog) { return systems.require(ORG,catalog.revision(),null,null); }

    @Test void authenticatedSameSiteHttpOnlyAndNoCachedOrStaleApprovals() throws Exception {
        String path="/api/teamops/north/crew-systems";
        var cookie=new Cookie(AuthController.COOKIE_NAME,tokens.issue("host"));
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        var response=mvc.perform(get(path).cookie(cookie)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse();
        var initial=json.readValue(response.getContentAsByteArray(),Catalog.class);
        var payload=json.writeValueAsBytes(web(initial.revision(),URL,WEB,null));
        mvc.perform(post(path+"/save").cookie(cookie).contentType("application/json").content(payload)
                        .header("Sec-Fetch-Site","cross-site")).andExpect(status().isForbidden());
        mvc.perform(post(path+"/save").cookie(cookie).contentType("application/json").content(payload))
                .andExpect(status().isOk()).andExpect(jsonPath("$.systems[0].active").value(true))
                .andExpect(jsonPath("$.systems[0].url").value(URL))
                .andExpect(jsonPath("$.systems[0].deviceId").doesNotExist());
        mvc.perform(post(path+"/save").cookie(cookie).contentType("application/json").content(payload))
                .andExpect(status().isConflict());
    }

    @Test void linkedWorkCannotSilentlyChangeSystemOrTenant() {
        var catalog=addSite();
        var consent=new CrewDesktop.Consent(ORG,catalog.revision(),List.of(WebObjective.MEMORY),
                true,desktop.deviceId(),1L);
        systems.checkLinks(ORG,consent,"核对费用 "+URL);
        assertThatThrownBy(()->systems.checkLinks("south",consent,"核对费用")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->systems.checkLinks(ORG,consent,"核对费用 https://another.example.org/"))
                .isInstanceOf(CrewDesktop.GoalFailure.class);
    }

    @Test void onlyExplicitReviewedDeviceBoundHttpsOriginsAndTools() {
        var rev=api.list(ORG).revision();
        assertThat(rev).matches("[0-9a-f]{64}");
        assertThatThrownBy(()->api.save(ORG,new Save(rev,false,desktop.deviceId(),1L,
                "费用","查报销","WEB",URL,WEB,null))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->api.save(ORG,new Save(rev,true,uuid(),1L,
                "费用","查报销","WEB",URL,WEB,null))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->api.save(ORG,new Save(rev,true,desktop.deviceId(),2L,
                "费用","查报销","WEB",URL,WEB,null))).isInstanceOf(IllegalStateException.class);
        for (String url:List.of("","http://ledger.example.org","https://user@ledger.example.org",
                "https://ledger.example.org/?token=abc","https://ledger.example.org/#/delete"))
            assertThatThrownBy(()->api.save(ORG,web(rev,url,WEB,null))).isInstanceOf(IllegalArgumentException.class);
        for (var tools:List.of(List.of("BROWSER"),List.of("BROWSER_GOAL","BROWSER_GOAL"),
                List.of("BROWSER_GOAL","BROWSER_SUBMIT"),List.of("BROWSER_GOAL","WETASK")))
            assertThatThrownBy(()->api.save(ORG,web(rev,URL,tools,null))).isInstanceOf(IllegalArgumentException.class);
        for (String purpose:List.of("密码:123","请参见 https://outside.example.org","首行\n第二行","<script>","a".repeat(121)))
            assertThatThrownBy(()->api.save(ORG,new Save(rev,true,desktop.deviceId(),1L,
                    "费用",purpose,"WEB",URL,WEB,null))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->api.save(ORG,new Save(rev,true,desktop.deviceId(),1L,
                "待办","查待办","WETASK",URL,List.of("WETASK"),null))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->json.readValue("{\"confirmed\":\"true\"}",Save.class)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->json.readValue("{\"grantVersion\":\"1\"}",Save.class)).isInstanceOf(RuntimeException.class);
        var saved=addSite();
        assertThat(saved.systems()).singleElement().satisfies(site->{
            assertThat(site.active()).isTrue();
            assertThat(site.url()).isEqualTo(URL);
            assertThat(site.version()).isEqualTo(1);
        });
        assertThatThrownBy(()->api.save(ORG,web(rev,URL,WEB,null))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->api.save(ORG,new Save(saved.revision(),true,desktop.deviceId(),1L,
                "另一个名称","查报销","WEB",URL,WEB,null))).isInstanceOf(IllegalArgumentException.class);
        assertThat(api.list(ORG)).isEqualTo(saved);
    }

    @Test void successfulCrossSystemRouteHasNoRawContentAndForgettingStopsStaleRuns() {
        var first=addSite();
        var both=api.save(ORG,new Save(first.revision(),true,desktop.deviceId(),1L,
                "我的工单","查待办","WETASK","",List.of("WETASK"),null));
        var current=scope(both);
        systems.verify(ORG,current);
        assertThatThrownBy(()->systems.verify(ORG,current.revision(),uuid(),current.grantVersion()))
                .isInstanceOf(IllegalStateException.class);
        var ids=current.systems().stream().map(Site::id).toList();
        var route=List.of(new Route(ids.get(1),List.of()),new Route(ids.get(0),List.of(CLICK,DOWNLOAD)));
        for (int i=0;i<2;i++) systems.learn(ORG,current,SIG,"核对",route);
        assertThat(scope(both).skills()).singleElement().satisfies(skill->{
            assertThat(skill.signature()).isEqualTo(SIG);
            assertThat(skill.routes()).isEqualTo(route);
            assertThat(skill.uses()).isEqualTo(2);
        });
        var result=api.list(ORG);
        assertThat(result.revision()).isEqualTo(both.revision());
        var shown=result.skills().getFirst();
        assertThat(shown.steps()).isEqualTo(2);
        assertThat(shown.systems()).containsExactly(ids.get(1),ids.get(0));
        assertThat(json.writeValueAsString(result)).doesNotContain(CLICK,DOWNLOAD,SIG,desktop.deviceId(),"grantVersion");
        assertThat(db.queryForObject("select routes_json from team_crew_skill",String.class))
                .doesNotContain("入口","明细","monthly review",URL,"费用系统").contains(CLICK,DOWNLOAD);
        var forgotten=api.forget(ORG,new Change(result.revision(),true,shown.id()));
        assertThat(forgotten.skills()).isEmpty();
        assertThat(forgotten.systems()).isEqualTo(result.systems());
        assertThatThrownBy(()->systems.verify(ORG,current)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->scope(both)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->systems.learn(ORG,current,SIG,"核对",route)).isInstanceOf(IllegalStateException.class);
        assertThat(api.list(ORG).skills()).isEmpty();
    }

    @Test void onlyKnownApprovedActionFingerprintsCanBeRecorded() {
        var current=scope(addSite());
        var site=current.systems().getFirst().id();
        var valid=new Route(site,List.of(CLICK));
        for (var route:List.of(List.of(new Route(site,List.of("click:本月报销"))),
                List.of(new Route(site,List.of("submit:"+hash("执行")))),List.of(valid,valid),
                List.of(new Route(site,Collections.nCopies(121,CLICK))),List.of(new Route(uuid(),List.of()))))
            assertThatThrownBy(()->systems.learn(ORG,current,SIG,"分析",route)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->systems.learn(ORG,current,"raw task","分析",List.of(valid))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->systems.learn(ORG,current,SIG,"私人任务",List.of(valid))).isInstanceOf(AccessDeniedException.class);
        assertThat(scope(api.list(ORG)).skills()).isEmpty();
    }

    @Test void editsAndRevocationsInvalidateLearnedApprovalsAndCanStillBeRemoved() {
        var catalog=addSite();
        String id=catalog.systems().getFirst().id();
        var routes=List.of(new Route(id,List.of(CLICK)));
        systems.learn(ORG,scope(catalog),SIG,"查询",routes);
        var changed=api.save(ORG,web(catalog.revision(),URL,List.of("BROWSER_GOAL"),id));
        assertThat(changed.skills()).isEmpty();
        assertThat(changed.systems().getFirst().version()).isEqualTo(2);
        var current=scope(changed);
        systems.learn(ORG,current,SIG,"查询",routes);
        devices.permissions(ORG,desktop.deviceId(),desktop.fingerprint(),new TeamDevices.Grants(false,false,false,1));
        assertThatThrownBy(()->scope(changed)).isInstanceOf(IllegalStateException.class);
        devices.permissions(ORG,desktop.deviceId(),desktop.fingerprint(),new TeamDevices.Grants(false,false,true,2));
        var stale=api.list(ORG);
        assertThat(stale.systems().getFirst().active()).isFalse();
        assertThat(scope(stale).systems()).isEmpty();
        assertThat(scope(stale).skills()).isEmpty();
        assertThatThrownBy(()->systems.verify(ORG,scope(stale))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->systems.learn(ORG,current,SIG,"查询",routes)).isInstanceOf(IllegalStateException.class);
        devices.revoke(ORG,desktop.deviceId());
        var removed=api.remove(ORG,new Change(api.list(ORG).revision(),true,id));
        assertThat(removed.systems()).isEmpty();
        assertThat(removed.skills()).isEmpty();
    }

    @Test void devicesAndMembershipEpochsNeverAdoptEarlierGrants() {
        var initial=addSite();
        devices.revoke(ORG,desktop.deviceId());
        desktop=pair();
        assertThat(scope(api.list(ORG)).systems()).isEmpty();
        var next=api.save(ORG,web(api.list(ORG).revision(),URL,WEB,initial.systems().getFirst().id()));
        assertThat(scope(next).systems()).hasSize(1);
        db.update("update team_member set version=version+1 where tenant_id=?",ORG);
        assertThat(api.list(ORG).systems().getFirst().active()).isFalse();
        assertThatThrownBy(()->scope(next)).isInstanceOf(IllegalStateException.class);
        db.update("update team_member set enabled=false where tenant_id=?",ORG);
        assertThatThrownBy(()->api.list(ORG)).isInstanceOf(AccessDeniedException.class);
    }

    @Test void oneIdentityAcrossTeamsAndComputersNeverGrantsTeamPermission(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp)
            throws Exception {
        var file=tmp.resolve("policy.json");
        String site=uuid(),north=uuid(),south=uuid();
        java.nio.file.Files.writeString(file,json.writeValueAsString(Map.of(
                "personalWeTask",Map.of("wetaskToken",site,"sharedTenants",List.of(ORG,"south"),
                        "people",Map.of("host",Map.of("employeeId","007"))),
                "tenants",Map.of(ORG,Map.of("wetaskToken",north),"south",Map.of("wetaskToken",south)))));
        var accounts=new WeTaskAccounts(devices,new EnterprisePolicy(file.toString(),json),db);
        var auth="Bearer "+site;
        String personal=TeamDevices.PERSONAL;
        assertThatThrownBy(()->accounts.myAccount(Map.of("force",true))).isInstanceOf(IllegalArgumentException.class);
        assertThat(accounts.myAccount(Map.of()).state()).isEqualTo("CHECKING");
        var check=accounts.claim(personal,auth);
        assertThat(check.employeeId()).isEqualTo("007");
        assertThat(accounts.myAccount(Map.of("refresh",true)).state()).isEqualTo("CHECKING");
        assertThat(accounts.claim(personal,auth).leaseId()).isNull();
        var receipt=new WeTaskAccounts.Receipt(check.leaseId(),"CONNECTED","007");
        assertThatThrownBy(()->accounts.receipt(ORG,"Bearer "+north,receipt)).isInstanceOf(AccessDeniedException.class);
        accounts.receipt(personal,auth,receipt);
        assertThatThrownBy(()->accounts.receipt(personal,auth,receipt)).isInstanceOf(AccessDeniedException.class);
        // WeTask follows the employee even on a device with no local tool grants.
        var second=pair(false);
        for (String route:List.of(ORG,"south",personal)) {
            for (var device:List.of(desktop,second))
                assertThat(accounts.checkAccount(route,device.deviceId(),Map.of()).state()).isEqualTo("CONNECTED");
        }
        assertThat(accounts.claim(ORG,"Bearer "+north).leaseId()).isNull();
        assertThat(accounts.claim("south","Bearer "+south).leaseId()).isNull();
        db.update("update team_member set enabled=false where username='host'");
        assertThatThrownBy(()->accounts.checkAccount(ORG,desktop.deviceId(),Map.of())).isInstanceOf(AccessDeniedException.class);
        assertThat(accounts.myAccount(Map.of()).state()).isEqualTo("CONNECTED");
        devices.revoke(personal,desktop.deviceId());
        devices.revoke(personal,second.deviceId());
        assertThat(accounts.myAccount(Map.of()).state()).isEqualTo("CONNECTED");
        db.update("update user_account set session_version=session_version+1 where username='host'");
        assertThat(accounts.myAccount(Map.of()).state()).isEqualTo("CHECKING");
        var mismatch=accounts.claim(personal,auth);
        accounts.receipt(personal,auth,new WeTaskAccounts.Receipt(mismatch.leaseId(),"CONNECTED","other"));
        assertThat(accounts.myAccount(Map.of()).state()).isEqualTo("MISMATCH");
        db.update("delete from team_wetask_identity_check where username='host'");
        accounts.myAccount(Map.of());
        var obsolete=accounts.claim(personal,auth);
        db.update("update user_account set enabled=false where username='host'");
        assertThatThrownBy(()->accounts.receipt(personal,auth,new WeTaskAccounts.Receipt(obsolete.leaseId(),"CONNECTED","007")))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->accounts.myAccount(Map.of())).isInstanceOf(AccessDeniedException.class);
    }

    @Test void independentUpstreamsNeverInheritSiteStatusEvenWithMatchingEmployeeId(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        var file=tmp.resolve("policy.json");
        String site=uuid(),north=uuid();
        var people=Map.of("host",Map.of("employeeId","007"));
        java.nio.file.Files.writeString(file,json.writeValueAsString(Map.of(
                "personalWeTask",Map.of("wetaskToken",site,"people",people),
                "tenants",Map.of(ORG,Map.of("wetaskToken",north,"people",people)))));
        var accounts=new WeTaskAccounts(devices,new EnterprisePolicy(file.toString(),json),db);
        accounts.myAccount(Map.of());
        var personal=accounts.claim("personal","Bearer "+site);
        accounts.receipt("personal","Bearer "+site,new WeTaskAccounts.Receipt(personal.leaseId(),"CONNECTED","007"));
        assertThat(accounts.checkAccount(ORG,desktop.deviceId(),Map.of()).state()).isEqualTo("CHECKING");
        var local=accounts.claim(ORG,"Bearer "+north);
        assertThat(local.employeeId()).isEqualTo("007");
        accounts.receipt(ORG,"Bearer "+north,new WeTaskAccounts.Receipt(local.leaseId(),"LOGIN_REQUIRED",null));
        assertThat(accounts.checkAccount(ORG,desktop.deviceId(),Map.of()).state()).isEqualTo("LOGIN_REQUIRED");
        assertThat(accounts.myAccount(Map.of()).state()).isEqualTo("CONNECTED");
    }

    @Test void existingConnectorVerifiesOnceWithoutAskingForAnOrganization(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp)
            throws Exception {
        var file=tmp.resolve("policy.json");
        String north=uuid(),south=uuid();
        var people=Map.of("host",Map.of("employeeId","007"));
        java.nio.file.Files.writeString(file,json.writeValueAsString(Map.of("tenants",Map.of(
                ORG,Map.of("wetaskToken",north,"people",people),"south",Map.of("wetaskToken",south,"people",people)))));
        var accounts=new WeTaskAccounts(devices,new EnterprisePolicy(file.toString(),json),db);
        assertThat(accounts.myAccount(Map.of()).state()).isEqualTo("CHECKING");
        var first=accounts.claim(ORG,"Bearer "+north);
        assertThat(first.employeeId()).isEqualTo("007");
        assertThat(accounts.claim("south","Bearer "+south).leaseId()).isNull();
        db.update("update team_member set enabled=false where tenant_id=? and username='host'",ORG);
        assertThatThrownBy(()->accounts.receipt(ORG,"Bearer "+north,new WeTaskAccounts.Receipt(first.leaseId(),"CONNECTED","007")))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(accounts.myAccount(Map.of()).state()).isEqualTo("CHECKING");
        var next=accounts.claim("south","Bearer "+south);
        accounts.receipt("south","Bearer "+south,new WeTaskAccounts.Receipt(next.leaseId(),"CONNECTED","007"));
        assertThat(accounts.myAccount(Map.of()).state()).isEqualTo("CONNECTED");
    }

    @Test void sameComputerChecksEachWeTaskMappingIndependently(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp)
            throws Exception {
        var file=tmp.resolve("policy.json");
        var north=uuid();
        var south=uuid();
        java.nio.file.Files.writeString(file,json.writeValueAsString(Map.of("tenants",Map.of(
                ORG,Map.of("wetaskToken",north,"people",Map.of("host",Map.of("employeeId","north7"))),
                "south",Map.of("wetaskToken",south,"people",Map.of("host",Map.of("employeeId","south9")))))));
        var accounts=new WeTaskAccounts(devices,new EnterprisePolicy(file.toString(),json),db);
        var device=desktop.deviceId();
        for (String tenant:List.of(ORG,"south"))
            assertThat(accounts.checkAccount(tenant,device,Map.of()).state()).isEqualTo("CHECKING");
        var a=accounts.claim(ORG,"Bearer "+north);
        var b=accounts.claim("south","Bearer "+south);
        assertThat(a.employeeId()).isEqualTo("north7");
        assertThat(b.employeeId()).isEqualTo("south9");
        var result=new WeTaskAccounts.Receipt(a.leaseId(),"CONNECTED",a.employeeId());
        assertThatThrownBy(()->accounts.receipt("south","Bearer "+south,result)).isInstanceOf(AccessDeniedException.class);
        accounts.receipt(ORG,"Bearer "+north,result);
        db.update("update team_member set version=version+1 where username='host' and tenant_id='south'");
        assertThatThrownBy(()->accounts.receipt("south","Bearer "+south,
                new WeTaskAccounts.Receipt(b.leaseId(),"CONNECTED",b.employeeId()))).isInstanceOf(AccessDeniedException.class);
        assertThat(accounts.checkAccount("south",device,Map.of()).state()).isEqualTo("CHECKING");
        var again=accounts.claim("south","Bearer "+south);
        assertThat(again.leaseId()).isNotEqualTo(b.leaseId());
        accounts.receipt("south","Bearer "+south,new WeTaskAccounts.Receipt(again.leaseId(),"CONNECTED","north7"));
        assertThat(accounts.checkAccount("south",device,Map.of()).state()).isEqualTo("MISMATCH");
        assertThat(accounts.checkAccount(ORG,device,Map.of()).state()).isEqualTo("CONNECTED");
        assertThat(accounts.checkAccount(TeamDevices.PERSONAL,device,Map.of()).state()).isEqualTo("MISMATCH");
    }

    @Test void noFallbackNoOtherTenantNoOtherEmployeeEvenForKnownIds() {
        var initial=addSite();
        var id=initial.systems().getFirst().id();
        assertThat(api.list("south").systems()).isEmpty();
        assertThatThrownBy(()->api.save("south",web(initial.revision(),URL,WEB,null)))
                .isInstanceOf(IllegalStateException.class);
        var south=api.save("south",web(api.list("south").revision(),URL,WEB,null));
        assertThat(south.systems().getFirst().id()).isNotEqualTo(id);
        assertThat(api.list(TeamDevices.PERSONAL).systems()).isEmpty();
        db.update("update team_member set enabled=false where tenant_id='south' and username='host'");
        assertThatThrownBy(()->api.list("south")).isInstanceOf(AccessDeniedException.class);
        assertThat(api.list(ORG).systems().getFirst().active()).isTrue();
        db.update("insert into user_account(username,password_hash,role,created_at) values('second','unused','USER',current_timestamp)");
        member(ORG,"second");
        try (var other=ActorContext.bind("second")) {
            assertThat(api.list(ORG).systems()).isEmpty();
            assertThatThrownBy(()->api.remove(ORG,new Change(api.list(ORG).revision(),true,id)))
                    .isInstanceOf(AccessDeniedException.class);
        }
        try (var fallback=ActorContext.bind("default")) {
            assertThatThrownBy(()->api.list(ORG)).isInstanceOf(AccessDeniedException.class);
        }
        assertThat(api.list(ORG)).isEqualTo(initial);
    }
}
