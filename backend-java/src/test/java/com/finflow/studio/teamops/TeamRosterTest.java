package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.AuthController;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.auth.SessionTokenService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

import java.util.*;
import java.util.concurrent.*;

import static com.finflow.studio.teamops.TeamOrgService.*;
import static com.finflow.studio.teamops.TeamRosterController.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:team-roster;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.storage.root=./target/team-roster-storage", "finflow.teamops.scan-start-ms=3600000"})
@AutoConfigureMockMvc
class TeamRosterTest extends TeamDatabaseTest {
    @Autowired TeamRosterController roster;
    @Autowired TeamOrgService org;
    @Autowired TeamDirectory directory;
    @Autowired FixedAccountService accounts;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @Autowired SessionTokenService tokens;

    String id() { return UUID.randomUUID().toString(); }
    String tenant() { return org.create(new CreateTenant("研发中心", id(), true)).id(); }
    String account() { return accounts.accept(accounts.invite("u"+id(),false).token(), id()); }
    Row row(String username) { return new Row(username, "", "", "", List.of(), ""); }
    Approval approve(String tenant, List<Row> rows) {
        var preview = roster.preview(tenant, new Draft(rows));
        assertThat(preview.issues()).isEmpty();
        return new Approval(rows, preview.fingerprint(), id(), true);
    }

    @Test void reviewIsScopedToAdminsReadOnlyAndDoesNotEnumerateAccounts() throws Exception {
        String tenant, person;
        try (var ignored = ActorContext.bind("default")) {
            tenant = tenant();
            person = account();
            org.member(tenant,new EditMember(person,person,"LEADER","","",List.of(),"",true,List.of(),0,id(),true));
        }
        String base = "/api/teamops/" + tenant + "/members/batch";
        String body = """
                {"members":[{"username":"missing"},{"username":"default"}]}
                """;
        var admin = new Cookie(AuthController.COOKIE_NAME, tokens.issue("default"));
        var leader = new Cookie(AuthController.COOKIE_NAME, tokens.issue(person));
        mvc.perform(post(base+"/preview").contentType("application/json").content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(base+"/preview").cookie(leader).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        mvc.perform(post(base+"/preview").cookie(admin).contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.issues.length()").value(2))
                .andExpect(jsonPath("$.issues[1].index").value(1)).andExpect(jsonPath("$.fingerprint").value(""))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString()).doesNotContain(person));
        mvc.perform(post(base+"/confirm").cookie(admin).contentType("application/json").content(body))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.sql("select count(*) from team_event where tenant_id=?").param(tenant)
                .query(Integer.class).single()).isEqualTo(2);
    }

    @Test void rejectsMalformedExistingAccountsAndCyclesTogetherWithoutSideEffects() {
        try (var ignored = ActorContext.bind("default")) {
            var tenant = tenant();
            var first = account();
            var second = account();
            var rows = List.of(row("default"),row(first),row(first),row("bad@id"),
                    new Row(second,"","","foreign-unit",List.of(),""),
                    new Row(second,"","","",List.of(),second),row("absent-name"));
            var preview = roster.preview(tenant,new Draft(rows));
            assertThat(preview.issues()).extracting(Issue::index).containsExactly(0,2,3,4,5,6);
            assertThat(preview.fingerprint()).isEmpty();
            var cycle = new Draft(List.of(new Row(first,"","","",List.of(),second),
                    new Row(second,"","","",List.of(),first)));
            assertThat(roster.preview(tenant,cycle).issues()).hasSize(2);
            assertThatThrownBy(() -> roster.preview(tenant,new Draft(Collections.nCopies(101,row(first)))))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(directory.directory(tenant).members()).hasSize(1);
        }
    }

    @Test void staleDirectoryMismatchedRowsAndRevokedAccountsCancelWholeBatch() {
        try (var ignored = ActorContext.bind("default")) {
            var tenant = tenant();
            var first = account();
            var second = account();
            var rows = List.of(row(first), row(second));
            var grant = approve(tenant,rows);
            assertThatThrownBy(() -> roster.confirm(tenant,new Approval(List.of(row(second)),grant.fingerprint(),id(),true)))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> roster.confirm(tenant,new Approval(rows, grant.fingerprint(), id(), false)))
                    .isInstanceOf(IllegalArgumentException.class);
            org.unit(tenant,new EditUnit(null,"市场","","TEAM",0,id(),true));
            assertThatThrownBy(() -> roster.confirm(tenant,grant)).isInstanceOf(IllegalStateException.class);
            var latest = approve(tenant,rows);
            var other = tenant();
            assertThatThrownBy(() -> roster.confirm(other,latest)).isInstanceOf(IllegalStateException.class);
            jdbc.sql("update user_account set enabled=false where username=?").param(second).update();
            assertThatThrownBy(() -> roster.confirm(tenant,latest)).isInstanceOf(IllegalStateException.class);
            assertThat(directory.directory(tenant).members()).hasSize(1);
            assertThat(jdbc.sql("select count(*) from team_event where tenant_id=? and action='ENROLL'")
                    .param(tenant).query(Integer.class).single()).isZero();
        }
    }

    @Test void simultaneousRetriesAddOrdinaryMembersOnceAndKeepReportingOrder() throws Exception {
        try (var ignored = ActorContext.bind("default")) {
            var tenant = tenant();
            var unit = org.unit(tenant,new EditUnit(null,"华东","","DEPARTMENT",0,id(),true)).id();
            var sub = org.unit(tenant,new EditUnit(null,"市场",unit,"TEAM",0,id(),true)).id();
            var first = account();
            var boss = account();
            var rows = List.of(new Row(first,"李工","负责人",sub,List.of("预算"),boss), row(boss));
            assertThat(roster.preview(tenant,new Draft(rows)).departments().get(sub)).isEqualTo("华东 / 市场");
            var grant = approve(tenant,rows);
            try (var executor = Executors.newFixedThreadPool(2)) {
                Callable<Receipt> submit = () -> {
                    try (var user = ActorContext.bind("default")) { return roster.confirm(tenant,grant); }
                };
                var results = executor.invokeAll(List.of(submit,submit));
                for (var item : results) assertThat(item.get().count()).isEqualTo(2);
            }
            assertThatThrownBy(() -> roster.confirm(tenant,new Approval(List.of(row(first)),grant.fingerprint(),grant.requestId(),true)))
                    .isInstanceOf(IllegalStateException.class);
            try (var member = ActorContext.bind(first)) {
                assertThatThrownBy(() -> roster.confirm(tenant,grant)).isInstanceOf(AccessDeniedException.class);
            }
            var members = directory.directory(tenant).members();
            assertThat(members).hasSize(3);
            var m = members.stream().filter(r -> first.equals(r.username())).findFirst().orElseThrow();
            assertThat(m.role()).isEqualTo("MEMBER");
            assertThat(m.manager()).isEqualTo(boss);
            assertThat(m.unitId()).isEqualTo(sub);
            assertThat(jdbc.sql("select count(*) from team_event where tenant_id=? and action='ENROLL'")
                    .param(tenant).query(Integer.class).single()).isEqualTo(1);
        }
    }
}
