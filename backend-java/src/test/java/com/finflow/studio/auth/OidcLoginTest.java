package com.finflow.studio.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.finflow.studio.teamops.TeamDatabaseTest;
import com.finflow.studio.teamops.EnterprisePolicy;
import com.finflow.studio.teamops.TeamDevices;
import com.finflow.studio.teamops.TeamOrgService;
import com.finflow.studio.teamops.TeamDirectory;
import com.finflow.studio.teamops.TeamRosterController;
import com.finflow.studio.teamops.TeamRosterController.EmployeeInput;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:oidc;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/oidc","finflow.auth.sso-file=",
        "finflow.auth.sso-identities-file=","finflow.auth.sso-guard=false"})
@AutoConfigureMockMvc
class OidcLoginTest extends TeamDatabaseTest {
    private static final String ISSUER="https://idp.example.test";
    private static final String CLIENT="studio";
    private static final String CALLBACK="https://studio.example.test/api/auth/sso/callback";
    private static final String SSO="/api/auth/sso/";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SECRET=UUID.randomUUID().toString();
    private final java.security.KeyPair key = keys();
    @Autowired OidcAccounts managed;
    @Autowired FixedAccountService accounts;
    @Autowired SessionTokenService sessions;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate transactions;
    @Autowired MockMvc mvc;
    @Autowired TeamDevices devices;
    @Autowired TeamOrgService org;

    private static java.security.KeyPair keys() {
        try {
            var generator=KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception ex) { throw new IllegalStateException(ex); }
    }

    private OidcProvider.Config config(OidcProvider.Identity... identities) {
        return new OidcProvider.Config(ISSUER,CLIENT,SECRET,ISSUER+"/authorize",ISSUER+"/token",CALLBACK,
                Base64.getEncoder().encodeToString(key.getPublic().getEncoded()),List.of(identities));
    }
    private OidcProvider provider(OidcProvider.Identity... identities) throws Exception {
        return new OidcProvider(config(identities),"bootstrap");
    }
    private String clientSettings() {
        ObjectNode settings=JSON.valueToTree(config());
        settings.remove("identities");
        return JSON.writeValueAsString(settings);
    }
    private String roster(OidcProvider.Identity... identities) {
        return JSON.writeValueAsString(Map.of("version",1,"issuer",ISSUER,"clientId",CLIENT,
                "identities",List.of(identities)));
    }
    private void restart(String settings, String roster) {
        new OidcController(managed,db,settings,roster,true,true,SECRET.repeat(2),"default",SECRET);
    }
    private String token(String issuer, String client, String user, Instant issued, Instant expires) {
        return JWT.create().withIssuer(issuer).withAudience(client).withSubject(user)
                .withIssuedAt(issued).withExpiresAt(expires).withClaim("nonce",OidcProvider.sha("nonce/"+SECRET))
                .sign(Algorithm.RSA256((RSAPublicKey)key.getPublic(),(RSAPrivateKey)key.getPrivate()));
    }

    @Test void exactSubjectAudienceTimeNonceAndSignatureAreRequired() throws Exception {
        var provider=provider(new OidcProvider.Identity("employee","ABC",false));
        Instant now=Instant.now(),expiry=now.plusSeconds(60);
        String ok=token(ISSUER,CLIENT,"ABC",now,expiry);
        assertThat(provider.verify(ok,SECRET).username()).isEqualTo("employee");
        assertThatThrownBy(()->provider.verify(ok,"different-tab")).isInstanceOf(RuntimeException.class);
        for (var invalid: List.of(token(ISSUER,CLIENT,"abc",now,expiry), token(ISSUER,CLIENT,"default",now,expiry),
                token(ISSUER,"other","ABC",now,expiry),token(ISSUER+"/other",CLIENT,"ABC",now,expiry),
                token(ISSUER,CLIENT,"ABC",now.minusSeconds(301),expiry),
                token(ISSUER,CLIENT,"ABC",now.minusSeconds(5),now.minusSeconds(1)),ok.substring(0,ok.length()-10)+"aaaa"))
            assertThatThrownBy(()->provider.verify(invalid,SECRET)).isInstanceOf(RuntimeException.class);
    }

    @Test void rejectDefaultAdminAliasAndReusedSubjects() {
        var user=new OidcProvider.Identity("tester","A",false);
        for (String name : List.of("default","DEFAULT","bootstrap"))
            assertThatThrownBy(()->provider(new OidcProvider.Identity(name,"A",true))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->provider(user,new OidcProvider.Identity("other","A",false))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->provider(user,new OidcProvider.Identity("TESTER","B",false))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void trustedEmployeeNumbersCanJoinMultipleTeamsWithoutSharingPrivileges(
            @Autowired TeamRosterController roster, @Autowired TeamDirectory directory, @TempDir Path tmp) throws Exception {
        var identity=new OidcProvider.Identity("numbered-staff","staff-subject",false,"000712","李工");
        assertThatThrownBy(()->provider(identity,new OidcProvider.Identity("another","second",false,"000712","同事")))
                .isInstanceOf(IllegalArgumentException.class);
        String first,second,team,extra;
        try(var admin=ActorContext.bind("default")) {
            first=org.create(new TeamOrgService.CreateTenant("团队甲",UUID.randomUUID().toString(),true)).id();
            second=org.create(new TeamOrgService.CreateTenant("团队乙",UUID.randomUUID().toString(),true)).id();
            team=org.unit(first,new TeamOrgService.EditUnit("","平台组","","TEAM",0,UUID.randomUUID().toString(),true)).id();
            extra=org.unit(first,new TeamOrgService.EditUnit("","专项组","","TEAM",0,UUID.randomUUID().toString(),true)).id();
            managed.reconcile(provider(identity));
            var file=tmp.resolve("work-account.json");
            Files.writeString(file,JSON.writeValueAsString(Map.of("tenants",Map.of(),"personalWeTask",
                    Map.of("wetaskToken",UUID.randomUUID().toString()))));
            var verified=new EnterprisePolicy(file.toString(),JSON,managed);
            assertThat(verified.employeeId("personal",identity.username())).isEqualTo("000712");
            Files.writeString(file,JSON.writeValueAsString(Map.of("tenants",Map.of(),"personalWeTask",
                    Map.of("wetaskToken",UUID.randomUUID().toString(),"people",
                            Map.of(identity.username(),Map.of("employeeId","712"))))));
            var conflict=new EnterprisePolicy(file.toString(),JSON,managed);
            assertThatThrownBy(()->conflict.employeeId("personal",identity.username())).isInstanceOf(AccessDeniedException.class);
            var ids=List.of("000712");
            assertThatThrownBy(()->roster.previewEmployees(first,new EmployeeInput(List.of("712"),team,null,null,false)))
                    .isInstanceOf(IllegalArgumentException.class);
            for (var target:List.of(team,extra,"")) {
                String tenant=target.isEmpty()?second:first;
                var draft=new EmployeeInput(ids,target,null,null,false);
                var snapshot=roster.previewEmployees(tenant,draft);
                assertThat(snapshot.people().getFirst().displayName()).isEqualTo("李工");
                assertThat(snapshot.people().getFirst().existing()).isEqualTo(target.equals(extra));
                var approval=new EmployeeInput(ids,target,snapshot.fingerprint(),UUID.randomUUID().toString(),true);
                if (target.isEmpty()) {
                    assertThatThrownBy(()->roster.confirmEmployees(first,approval)).isInstanceOf(IllegalArgumentException.class);
                }
                assertThat(roster.confirmEmployees(tenant,approval).count()).isOne();
                assertThat(roster.confirmEmployees(tenant,approval).count()).isOne();
            }
            assertThat(org.timeline(first,"member",identity.username(),null,0).items())
                    .extracting(TeamOrgService.Revision::version).containsExactly(2,1);
        }
        try(var user=ActorContext.bind(identity.username())) {
            assertThat(directory.tenants()).extracting(TeamDirectory.Tenant::id).containsExactlyInAnyOrder(first,second);
            assertThat(directory.scope(first).admin()).isFalse();
            var self=directory.directory(first).members().stream().filter(m->m.username().equals(identity.username())).findFirst().orElseThrow();
            assertThat(self.unitId()).isEqualTo(team);
            assertThat(self.teamIds()).containsExactly(extra);
            assertThatThrownBy(()->roster.previewEmployees(first,new EmployeeInput(List.of("000712"),"",null,null,false)))
                    .isInstanceOf(AccessDeniedException.class);
        }
        try(var admin=ActorContext.bind("default")) {
            org.member(first,new TeamOrgService.EditMember(identity.username(),"李工","MEMBER",team,"",List.of(),"",false,List.of(),2,UUID.randomUUID().toString(),true));
        }
        try(var user=ActorContext.bind(identity.username())) {
            assertThatThrownBy(()->directory.scope(first)).isInstanceOf(AccessDeniedException.class);
            assertThat(directory.tenants()).extracting(TeamDirectory.Tenant::id).containsExactly(second);
        }
    }

    @Test void splitSettingsBindAnExclusiveTypedRosterToTheExactClient(@TempDir Path dir) throws Exception {
        var file=Files.writeString(dir.resolve("oidc.json"),clientSettings());
        var list=dir.resolve("identities.json");
        var user=new OidcProvider.Identity("tester","unique-key",false);
        String valid=roster(user);
        org.assertj.core.api.ThrowableAssert.ThrowingCallable check=()->
                OidcProvider.load(file.toString(),list.toString(),"bootstrap");
        assertThatThrownBy(check).isInstanceOf(IllegalStateException.class).hasNoCause();
        Files.writeString(list,valid);
        var provider=OidcProvider.load(file.toString(),list.toString(),"bootstrap");
        assertThat(provider.identities()).containsExactly(user);
        assertThat(provider.identityHash(user)).isEqualTo(provider(user).identityHash(user));
        assertThatThrownBy(()->OidcProvider.load(file.toString(),"","bootstrap"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->OidcProvider.load(file.toString(),"./identities.json","bootstrap"))
                .isInstanceOf(IllegalStateException.class);
        for (var invalid : List.of(
                roster(), valid+"{}", valid.replace(ISSUER,ISSUER+"/other"),valid.replace(CLIENT,"another"),
                valid.replace("\"version\":1","\"version\":2"),valid.replace("\"version\":1","\"version\":1.0"),
                valid.replace("\"version\":1","\"version\":\"1\""),
                valid.replace("\"version\":1","\"version\":1,\"version\":1"),
                valid.replace("\"version\":1","\"version\":1,\"role\":\"ADMIN\""),
                valid.replace("\"unique-key\"","999"),valid.replace("\"tester\"","888"),
                valid.replace("false","\"false\""),valid.replace("false","null"),
                valid.replace("\"adoptExisting\"","\"typo\""),
                valid.replace("\"adoptExisting\":false","\"adoptExisting\":false,\"enabled\":false"),
                roster(user,user),roster(user,new OidcProvider.Identity("other","unique-key",false)),
                roster(user,new OidcProvider.Identity("TESTER","second",false)),
                roster(new OidcProvider.Identity("default","unique-key",false)),
                roster(new OidcProvider.Identity("bootstrap","unique-key",false)))) {
            assertThat(invalid).isNotEqualTo(valid);
            Files.writeString(list,invalid);
            assertThatThrownBy(check).isInstanceOf(IllegalStateException.class)
                    .hasMessageNotContaining("unique-key").hasMessageNotContaining(SECRET).hasNoCause();
        }
        Files.write(list,new byte[]{(byte)0xff});
        assertThatThrownBy(check).isInstanceOf(IllegalStateException.class).hasNoCause();
        Files.writeString(list," ".repeat(4*1024*1024)+valid);
        assertThatThrownBy(check).isInstanceOf(IllegalStateException.class).hasNoCause();
        Files.writeString(list,valid);
        Files.writeString(file,JSON.writeValueAsString(config(user)));
        assertThatThrownBy(check).isInstanceOf(IllegalStateException.class);
        Files.writeString(file,clientSettings().replaceFirst("\\{","{\"identities\":null,"));
        assertThatThrownBy(check).isInstanceOf(IllegalStateException.class);
    }

    @Test void splitUpgradePreservesExistingBindingsAndRevokesRemovedEmployeesOnRestart(@TempDir Path dir)
            throws Exception {
        var keep=new OidcProvider.Identity("u"+UUID.randomUUID(),"kept",false);
        var departing=new OidcProvider.Identity("u"+UUID.randomUUID(),"departing",false);
        var settings=Files.writeString(dir.resolve("oidc.json"),JSON.writeValueAsString(config(keep,departing)));
        var list=dir.resolve("identities.json");
        try {
            restart(settings.toString(),"");
            String current=sessions.issue(keep.username()), revoked=sessions.issue(departing.username());
            Files.writeString(settings,clientSettings());
            Files.writeString(list,roster(keep,departing));
            restart(settings.toString(),list.toString());
            assertThat(sessions.verify(current)).isEqualTo(keep.username());
            assertThat(sessions.verify(revoked)).isEqualTo(departing.username());
            assertThatThrownBy(()->restart("",list.toString())).isInstanceOf(IllegalStateException.class);
            Files.writeString(list,roster());
            assertThatThrownBy(()->restart(settings.toString(),list.toString())).isInstanceOf(IllegalStateException.class);
            assertThat(sessions.verify(revoked)).isEqualTo(departing.username());
            Files.writeString(list,roster(keep));
            restart(settings.toString(),list.toString());
            assertThat(managed.allowsEmployee(departing.username())).isFalse();
            assertThatThrownBy(()->sessions.verify(revoked)).isInstanceOf(SecurityException.class);
            Files.writeString(list,roster(keep,departing));
            restart(settings.toString(),list.toString());
            assertThat(accounts.exists(departing.username())).isFalse();
            assertThat(sessions.verify(current)).isEqualTo(keep.username());
        } finally { managed.reconcile(null); }
    }

    @Test void siteGuardRejectsMissingSettingsOrEmptyRosterBeforeRevokingExistingAccounts(@TempDir Path dir)
            throws Exception {
        managed.reconcile(null);
        var site=new OidcAccounts(db,transactions,sessions,true);
        var first=new OidcProvider.Identity("u"+UUID.randomUUID(),"guard-1",false);
        var second=new OidcProvider.Identity("u"+UUID.randomUUID(),"guard-2",false);
        try {
            // Sites without any active enterprise bindings can still run local-only.
            site.reconcile(null);
            site.reconcile(provider(first,second));
            String session=sessions.issue(first.username()), other=sessions.issue(second.username());
            var empty=Files.writeString(dir.resolve("empty.json"),JSON.writeValueAsString(config()));
            for (var settings : List.of("",empty.toString())) {
                assertThatThrownBy(()->new OidcController(site,db,settings,"",true,true,SECRET.repeat(2),"default",SECRET))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("阻止批量停用");
                assertThat(site.allowsEmployee("not-an-employee")).isFalse();
                assertThat(sessions.verify(session)).isEqualTo(first.username());
                assertThat(sessions.verify(other)).isEqualTo(second.username());
                assertThat(db.queryForObject("select count(*) from auth_enterprise_identity where active",
                        Integer.class)).isEqualTo(2);
            }
            // A valid nonempty roster must still remove departing employees.
            site.reconcile(provider(first));
            assertThat(sessions.verify(session)).isEqualTo(first.username());
            assertThatThrownBy(()->sessions.verify(other)).isInstanceOf(SecurityException.class);
            // The explicit, manual decommissioning path is unchanged.
            managed.reconcile(null);
            assertThatThrownBy(()->sessions.verify(session)).isInstanceOf(SecurityException.class);
            site.reconcile(null);
        } finally { managed.reconcile(null); }
    }

    @Test void approveAdoptionExplicitlyAndAbortTheWholeRosterOnConflicts(@TempDir Path dir) throws Exception {
        var settings=Files.writeString(dir.resolve("oidc.json"),clientSettings()).toString();
        var list=dir.resolve("identities.json");
        var local="u"+UUID.randomUUID();
        var fresh=new OidcProvider.Identity("u"+UUID.randomUUID(),"fresh",false);
        try (var admin=ActorContext.bind("default")) {
            accounts.accept(accounts.invite(local,false).token(),SECRET);
            String session=sessions.issue(local);
            Files.writeString(list,roster(fresh,new OidcProvider.Identity(local,"adopt",false)));
            assertThatThrownBy(()->restart(settings,list.toString())).isInstanceOf(IllegalStateException.class);
            assertThat(accounts.exists(fresh.username())).isFalse();
            assertThat(sessions.verify(session)).isEqualTo(local);
            Files.writeString(list,roster(fresh,new OidcProvider.Identity(local,"adopt",true)));
            restart(settings,list.toString());
            assertThat(accounts.exists(fresh.username())).isTrue();
            assertThatThrownBy(()->sessions.verify(session)).isInstanceOf(SecurityException.class);
            assertThat(accounts.authenticate(local,SECRET)).isFalse();
            assertThat(accounts.admin(local)).isFalse();
        } finally { managed.reconcile(null); }
    }

    @Test void approvedAdoptionInvalidatesLocalLoginsSessionsAndResetLinksWithoutTakingOverAnotherUser() throws Exception {
        var name="u"+UUID.randomUUID();
        String reset;
        try (var admin=ActorContext.bind("default")) {
            accounts.accept(accounts.invite(name,false).token(),SECRET);
            reset=accounts.invite(name,true).token();
        }
        String old=sessions.issue(name);
        assertThatThrownBy(()->managed.reconcile(provider(new OidcProvider.Identity(name,"stable",false))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(accounts.authenticate(name,SECRET)).isTrue();
        var provider=provider(new OidcProvider.Identity(name,"stable",true));
        managed.reconcile(provider);
        var grant=provider.verify(token(ISSUER,CLIENT,"stable",Instant.now(),Instant.now().plusSeconds(70)),SECRET);
        String session=managed.issue(grant);
        assertThat(sessions.verify(session)).isEqualTo(name);
        assertThat(JWT.decode(session).getExpiresAtAsInstant()).isEqualTo(grant.expiresAt());
        assertThat(accounts.authenticate(name,SECRET)).isFalse();
        assertThatThrownBy(()->sessions.verify(old)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(()->accounts.accept(reset,SECRET)).isInstanceOf(IllegalArgumentException.class);
        try (var admin=ActorContext.bind("default")) {
            assertThatThrownBy(()->accounts.invite(name,true)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(()->managed.reconcile(provider(new OidcProvider.Identity(name,"different",true))))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->managed.reconcile(provider(new OidcProvider.Identity("someone","stable",false))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(sessions.verify(session)).isEqualTo(name);
        managed.reconcile(null);
        assertThatThrownBy(()->sessions.verify(session)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(()->managed.issue(grant)).isInstanceOf(SecurityException.class);
        try (var admin=ActorContext.bind("default")) {
            assertThatThrownBy(()->accounts.setEnabled(name,true)).isInstanceOf(IllegalArgumentException.class);
            managed.reconcile(provider);
            assertThat(accounts.exists(name)).isFalse();
            accounts.setEnabled(name,true);
            assertThat(sessions.verify(managed.issue(grant))).isEqualTo(name);
            assertThatThrownBy(()->sessions.verify(session)).isInstanceOf(SecurityException.class);
        }
    }

    @Test void oldSharedGrantAndEmployeeMappingsStopWorkingWhilePersonalAndAdminAccessRemain() throws Exception {
        Path mapping=Files.createTempFile("people",".json");
        try (var ignored=ActorContext.bind("default")) {
            managed.reconcile(null);
            var tenant=org.create(new TeamOrgService.CreateTenant("研发",UUID.randomUUID().toString(),true)).id();
            var secret=OidcProvider.sha(UUID.randomUUID().toString());
            var req=new TeamDevices.Enrol(devices.pairing(tenant,"CLI").code(),"电脑",secret,List.of("LIST","IMPORT"),List.of(),"CLI");
            var paired=devices.pair(req);
            devices.approve(tenant,paired.deviceId(),paired.fingerprint());
            String header="Bearer "+paired.deviceId()+"."+secret;
            assertThat(devices.status(header,false)).isEqualTo("ACTIVE");
            String local="u"+UUID.randomUUID();
            accounts.accept(accounts.invite(local,false).token(),SECRET);
            Files.writeString(mapping,"""
                    {"tenants":{"org":{"people":{"default":{"employeeId":"shared"},"%s":{"employeeId":"local"},
                        "named-employee":{"employeeId":"mapped"}}}}}
                    """.formatted(local));
            var policy=new EnterprisePolicy(mapping.toString(),JSON,managed);
            assertThat(policy.employeeId("org","default")).isEqualTo("shared");
            managed.reconcile(provider(new OidcProvider.Identity("named-employee","named",false)));
            assertThat(accounts.admin("default")).isTrue();
            assertThat(accounts.authenticate(local,SECRET)).isTrue();
            assertThatThrownBy(()->devices.pairing(tenant,"CLI")).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->devices.status(header,false)).isInstanceOf(SecurityException.class);
            assertThatThrownBy(()->policy.employeeId("org","default")).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->policy.username("org","shared")).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->policy.employeeId("org",local)).isInstanceOf(AccessDeniedException.class);
            assertThat(policy.username("org","mapped")).isEqualTo("named-employee");
            managed.reconcile(null);
            assertThatThrownBy(()->devices.status(header,false)).isInstanceOf(SecurityException.class);
        } finally { Files.deleteIfExists(mapping); }
    }

    @Test void disabledByDefaultAndLoginStateIsConsumedExactlyOnce() throws Exception {
        mvc.perform(get(SSO+"status")).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
        mvc.perform(post(SSO+"start").header("X-Studio-Login","1")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
        Path path=Files.createTempFile("oidc-test",".json");
        try {
            Files.write(path,JSON.writeValueAsBytes(config(new OidcProvider.Identity("sso-only","other",false))));
            var controller=new OidcController(managed,db,path.toString(),"",true,true,SECRET.repeat(2),"default",SECRET);
            var response=new org.springframework.mock.web.MockHttpServletResponse();
            URI url=URI.create(controller.start(response).get("url"));
            assertThat(url.getQuery()).contains("scope=openid","code_challenge_method=S256","nonce=").doesNotContain(SECRET);
            var state=url.getQuery().split("&state=")[1].split("&")[0];
            var cookie=response.getCookie("__Host-STUDIO_OIDC");
            assertThat(cookie.getSecure()).isTrue();
            assertThat(cookie.isHttpOnly()).isTrue();
            var request=new org.springframework.mock.web.MockHttpServletRequest();
            request.setParameter("state",state);
            request.setParameter("error","access_denied");
            request.setCookies(new Cookie(cookie.getName(),"X".repeat(43)));
            controller.callback(request,response);
            assertThat(db.queryForObject("select count(*) from auth_oidc_challenge",Integer.class)).isOne();
            request.setCookies(cookie);
            controller.callback(request,response);
            assertThat(db.queryForObject("select count(*) from auth_oidc_challenge",Integer.class)).isZero();
            assertThat(response.getHeader("Location")).isEqualTo("/#/sso-error");
            assertThat(response.getCookie(AuthController.COOKIE_NAME)).isNull();
            assertThat(accounts.admin("sso-only")).isFalse();
            assertThat(accounts.authenticate("sso-only",SECRET)).isFalse();
        } finally { Files.deleteIfExists(path); }
    }
}
