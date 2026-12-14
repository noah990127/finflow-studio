package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.auth.AuthController;
import com.finflow.studio.auth.SessionTokenService;
import jakarta.servlet.http.Cookie;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.finflow.studio.teamops.TeamDirectory.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:team-org;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.storage.root=./target/team-org-storage",
        "finflow.teamops.scan-start-ms=3600000"
})
@AutoConfigureMockMvc
class TeamOrgTest extends TeamDatabaseTest {
    @Autowired MockMvc mvc;
    @Autowired SessionTokenService tokens;
    @Autowired TeamOrgService service;
    @Autowired TeamDirectory directory;
    @Autowired FixedAccountService accounts;
    @Autowired JdbcClient jdbc;
    @Autowired JdbcTemplate batch;

    private String account() {
        var name = "u" + key();
        var token = accounts.invite(name, false).token();
        return accounts.accept(token, "a-secure-password");
    }

    private String key() { return UUID.randomUUID().toString(); }
    private String tenant() { return service.create(new CreateTenant("事业部", key(), true)).id(); }
    private String unit(String tenant, String parent, String name) {
        return service.unit(tenant, new EditUnit(null, name, parent, "DEPARTMENT", 0, key(), true)).id();
    }

    private EditMember join(String user, String unit, String role, String manager) {
        return new EditMember(user, user, role, unit, "研发", List.of("SQL"), manager, true, List.of(), 0, key(), true);
    }

    private EditProject project(String unit, String owner, String... colleagues) {
        var due = Instant.parse("2028-08-01T00:00:00Z");
        return new EditProject(null, "客户服务", unit, owner, "首次响应", "ACTIVE",
                List.of(colleagues), null, due, List.of(new Milestone("评审", due, false)), 40, 0, key(), true);
    }

    @Test void httpRequiresARealSessionAndAcceptsVersionlessCreates() throws Exception {
        String tenant, person, second;
        try (var ignored = ActorContext.bind("default")) {
            tenant = tenant();
            person = account();
            second = account();
        }
        var admin = new Cookie(AuthController.COOKIE_NAME, tokens.issue("default"));
        var user = new Cookie(AuthController.COOKIE_NAME, tokens.issue(person));
        var api = "/api/teamops/" + tenant;
        mvc.perform(get(api + "/directory")).andExpect(status().isUnauthorized());
        mvc.perform(get(api + "/directory").cookie(user)).andExpect(status().isForbidden());
        mvc.perform(post(api + "/members").cookie(admin).contentType("application/json").content("""
                {"username":"%s","requestId":"%s","confirmed":true}
                """.formatted(person, key()))).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1)).andExpect(jsonPath("$.role").value("MEMBER"));
        mvc.perform(post(api + "/members/batch").cookie(admin).contentType("application/json").content("""
                {"members":[{"username":"%s"}],"requestId":"%s","confirmed":true}
                """.formatted(second, key()))).andExpect(status().isOk()).andExpect(jsonPath("$[0].username").value(second));
        mvc.perform(post(api + "/units").cookie(admin).contentType("application/json").content("""
                {"name":"支持小组","kind":"TEAM","requestId":"%s","confirmed":true}
                """.formatted(key()))).andExpect(status().isOk()).andExpect(jsonPath("$.kind").value("TEAM"));
        mvc.perform(post(api + "/projects").cookie(admin).contentType("application/json").content("""
                {"name":"服务提升","owner":"%s","requestId":"%s","confirmed":true}
                """.formatted(second, key()))).andExpect(status().isOk()).andExpect(jsonPath("$.owner").value(second));
        mvc.perform(post(api + "/members").cookie(user).contentType("application/json").content("""
                {"username":"%s","role":"ADMIN","requestId":"%s","version":1,"confirmed":true}
                """.formatted(person, key()))).andExpect(status().isForbidden());
        mvc.perform(get(api + "/directory").cookie(user)).andExpect(status().isOk())
                .andExpect(jsonPath("$.tenant.role").value("MEMBER"))
                .andExpect(jsonPath("$.projects.length()").value(0));
    }

    @Test void bootstrapIsBoundConfirmedAndIdempotent() {
        assertThatThrownBy(directory::tenants).isInstanceOf(AccessDeniedException.class);
        try (var ignored = ActorContext.bind("default")) {
            var request = new CreateTenant("新团队", key(), true);
            var tenant = service.create(request);
            assertThat(service.create(request)).isEqualTo(tenant);
            assertThatThrownBy(() -> service.create(new CreateTenant("重放", request.requestId(), true)))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> service.create(new CreateTenant("未确认", key(), false)))
                    .isInstanceOf(IllegalArgumentException.class);
            var first = unit(tenant.id(), "", "一级");
            var second = unit(tenant.id(), first, "二级");
            assertThatThrownBy(() -> service.unit(tenant.id(),
                    new EditUnit(first, "一级", second, "TEAM", 1, key(), true))).isInstanceOf(IllegalArgumentException.class);
            var other = tenant();
            assertThatThrownBy(() -> unit(other, first, "越界")).isInstanceOf(AccessDeniedException.class);
            assertThat(directory.scope(other).manages(first, "")).isFalse();
            assertThat(directory.scope(tenant.id()).manages(first, "unknown")).isFalse();
            assertThat(jdbc.sql("select revision from team_tenant where id=?").param(tenant.id())
                    .query(Integer.class).single()).isEqualTo(3);
            try (var user = ActorContext.bind(account())) {
                assertThatThrownBy(() -> service.create(request)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> directory.directory(tenant.id())).isInstanceOf(AccessDeniedException.class);
            }
        }
    }

    @Test void subtreeAndProjectAccessAreIndependentAndRevocable() {
        try (var ignored = ActorContext.bind("default")) {
            var tenant = tenant();
            var root = unit(tenant, "", "服务");
            var child = unit(tenant, root, "客户支持");
            var other = unit(tenant, "", "市场");
            var manager = account();
            var worker = account();
            var participant = account();
            var outsider = account();
            var batch = new Enroll(List.of(join(worker, child, "MEMBER", manager), join(manager, root, "MANAGER", ""),
                    join(participant, other, "MEMBER", outsider), join(outsider, other, "MEMBER", "")), key(), true);
            assertThat(service.enroll(tenant, batch)).isEqualTo(service.enroll(tenant, batch));
            var request = project(child, worker, participant);
            var project = service.project(tenant, request);
            assertThat(service.project(tenant, request)).isEqualTo(project);
            assertThat(directory.recipients(tenant, child, project.id())).containsExactlyInAnyOrder("default", worker, manager);
            assertThat(directory.eligible(tenant, outsider, child, project.id())).isFalse();
            assertThat(directory.eligible(tenant, participant, child, project.id())).isTrue();
            assertThat(directory.eligible(tenant, participant, child, "")).isFalse();
            try (var m = ActorContext.bind(manager)) {
                var view = directory.directory(tenant);
                assertThat(view.managedUnits()).containsExactlyInAnyOrder(root, child);
                assertThat(view.members()).extracting(Member::username).contains(worker, participant).doesNotContain(outsider);
                assertThat(view.units()).extracting(Unit::id).doesNotContain(other);
                var colleague = view.members().stream().filter(person -> person.username().equals(participant)).findFirst().orElseThrow();
                assertThat(colleague.unitId()).isEmpty();
                assertThat(colleague.manager()).isEmpty();
                assertThat(view.projects().getFirst().milestones()).isEqualTo(request.milestones());
                assertThatThrownBy(() -> service.project(tenant, project(child, worker, outsider)))
                        .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> service.project(tenant, project(other, outsider)))
                        .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> service.member(tenant, join(manager, root, "LEADER", "")))
                        .isInstanceOf(AccessDeniedException.class);
            }
            try (var w = ActorContext.bind(worker)) {
                var scope = directory.scope(tenant);
                assertThat(scope.manages(child, project.id())).isTrue();
                assertThat(scope.manages(child, "")).isFalse();
                assertThat(scope.manages(other, project.id())).isFalse();
                assertThatThrownBy(() -> service.project(tenant, new EditProject(project.id(), "变更",
                        child, participant, "", "ACTIVE", project.memberIds(), null, null, List.of(), 10, 1, key(), true)))
                        .isInstanceOf(AccessDeniedException.class);
            }
            try (var p = ActorContext.bind(participant)) {
                var scope = directory.scope(tenant);
                assertThat(scope.inProject(project.id())).isTrue();
                assertThat(scope.manages(child, project.id())).isFalse();
                assertThat(directory.directory(tenant).members()).extracting(Member::username).doesNotContain(outsider);
            }
            accounts.setEnabled(participant, false);
            assertThat(directory.eligible(tenant, participant, child, project.id())).isFalse();
            try (var p = ActorContext.bind(participant)) {
                assertThatThrownBy(() -> directory.scope(tenant)).isInstanceOf(AccessDeniedException.class);
            }
        }
    }

    @Test @Transactional
    void thousandMemberDirectoryIsCompleteAndManagerRevocationTakesEffectImmediately() {
        // Volume fixture creates pre-provisioned accounts in this rollback-only test.
        // Invitations, sessions and deactivation are exercised separately through real accounts.
        try (var ignored = ActorContext.bind("default")) {
            var tenant = tenant();
            var people = new ArrayList<String>();
            for (int i = 0; i < 999; i++) people.add("user-" + key());
            batch.batchUpdate("""
                    insert into user_account(username,password_hash,role,enabled,session_version,created_at)
                    values(?,?,'USER',true,0,current_timestamp)
                    """, people, 100, (ps,name) -> {
                ps.setString(1, name);
                ps.setString(2, key()); // no usable password
            });
            var division = unit(tenant, "", "运营中心");
            var manager = people.getFirst();
            service.member(tenant, join(manager, division, "MANAGER", "default"));
            for (int start = 1; start < people.size(); start += 100) {
                var department = unit(tenant, division, "团队" + start);
                var rows = people.subList(start, Math.min(start + 100, people.size())).stream()
                        .map(user -> join(user, department, "MEMBER", manager)).toList();
                service.enroll(tenant, new Enroll(rows, key(), true));
            }
            var project = service.project(tenant, project(division, "default", people.toArray(String[]::new)));
            assertThat(project.memberIds()).hasSize(1000);
            assertThat(directory.directory(tenant).members()).hasSize(1000);
            try (var m = ActorContext.bind(manager)) {
                var view = directory.directory(tenant);
                assertThat(view.members()).hasSize(1000);
                assertThat(view.managedUnits()).hasSize(11);
                assertThat(view.managedProjects()).containsExactly(project.id());
            }
            service.member(tenant, new EditMember(manager, "负责人", "MEMBER", division, "", List.of(),
                    "default", true, List.of(), 1, key(), true));
            try (var m = ActorContext.bind(manager)) {
                var scope = directory.scope(tenant);
                assertThat(scope.inProject(project.id())).isTrue();
                assertThat(scope.manages(division, project.id())).isFalse();
                assertThat(scope.managedUnits()).isEmpty();
            }
        }
    }

    @Test void enrollmentRollbackSecondaryMembershipAndProfileHistory() {
        try (var ignored = ActorContext.bind("default")) {
            var tenant = tenant();
            var first = unit(tenant, "", "财务");
            var second = unit(tenant, "", "法务");
            var person = account();
            assertThatThrownBy(() -> service.enroll(tenant, new Enroll(List.of(join(person, first, "MEMBER", ""),
                    join("missing", second, "MEMBER", "")), key(), true))).isInstanceOf(IllegalArgumentException.class);
            assertThat(directory.directory(tenant).members()).hasSize(1);
            service.member(tenant, new EditMember(person, "张三", "MANAGER", first, "经理", List.of(), "",
                    true, List.of(second), 0, key(), true));
            try (var p = ActorContext.bind(person)) {
                assertThat(directory.eligible(tenant, person, second, "")).isTrue();
                assertThat(directory.scope(tenant).manages(second, "")).isFalse();
                var profile = service.profile(tenant, new EditProfile("张三", List.of("审计"), 1, key(), true));
                assertThat(profile.skills()).containsExactly("审计");
                assertThat(profile.role()).isEqualTo("MANAGER");
                assertThatThrownBy(() -> service.profile(tenant, new EditProfile("覆盖", List.of(), 1, key(), true)))
                        .isInstanceOf(IllegalStateException.class);
            }
            assertThat(jdbc.sql("select actor from team_org_history where tenant_id=? and aggregate_id=? order by version")
                    .params(tenant, person).query(String.class).list()).containsExactly("default", person);
        }
    }
}
