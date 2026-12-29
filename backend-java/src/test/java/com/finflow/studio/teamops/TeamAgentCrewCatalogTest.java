package com.finflow.studio.teamops;

import com.finflow.studio.assistant.AgentCrewCatalog;
import com.finflow.studio.assistant.AgentCrewCatalog.Crew;
import com.finflow.studio.assistant.AgentCrewCatalog.Role;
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
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:crew-catalog;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.storage.root=./target/crew-storage", "finflow.teamops.scan-start-ms=3600000"})
@AutoConfigureMockMvc
class TeamAgentCrewCatalogTest extends TeamDatabaseTest {
    private static final String BASE = "/api/assistant/crews";
    private static final String DUTY = "只列有来源的数字";
    @Autowired AgentCrewCatalog catalog;
    @Autowired FixedAccountService accounts;
    @Autowired SessionTokenService tokens;
    @Autowired JsonMapper json;
    @Autowired MockMvc mvc;

    String newAccount() {
        try (var ignored = ActorContext.bind("default")) {
            return accounts.accept(accounts.invite("u"+UUID.randomUUID(), false).token(), UUID.randomUUID().toString());
        }
    }

    @Test void versionedMemberPreservesItsDeliveryAndReviewCriteria() {
        try (var ignored=ActorContext.bind(newAccount())) {
            var saved=catalog.save(new Crew(null,"分析",0,List.of(new Role("分析",DUTY," 明细表 "," 保留来源版本 ",List.of("wetask","device")))));
            var read=catalog.require(saved.id(),saved.version()).roles().getFirst();
            assertThat(read.allowsQuery("wetask")).isTrue();
            assertThat(read.allowsQuery("device/abcd/2")).isTrue();
            assertThat(read.allowsQuery("outlook")).isFalse();
            assertThatThrownBy(()->new Role("分析",DUTY,null,null,List.of("SEND_MAIL"))).isInstanceOf(IllegalArgumentException.class);
            assertThat(read.deliverable()).isEqualTo("明细表");
            assertThat(read.acceptance()).isEqualTo("保留来源版本");
            assertThat(read.brief()).contains(DUTY,"明细表","保留来源版本","不可代替人工验收");
            assertThatThrownBy(()->catalog.save(new Crew(saved.id(),"分析",saved.version(),
                    List.of(new Role("分析",DUTY,null,"过".repeat(601)))))).isInstanceOf(IllegalArgumentException.class);
            assertThat(new Role("旧成员",DUTY).brief()).isEqualTo(DUTY);
        }
    }

    @Test void authenticatesAndKeepsDefinitionsPrivateEvenFromOtherAdministrators() throws Exception {
        var actor = newAccount();
        var user = new Cookie(AuthController.COOKIE_NAME, tokens.issue(actor));
        var admin = new Cookie(AuthController.COOKIE_NAME, tokens.issue("default"));
        String request = """
                {"name":" 资料 ","version":0,"roles":[{"name":"资料","instructions":" 只看原文 "}]}
                """;
        mvc.perform(get(BASE)).andExpect(status().isUnauthorized());
        mvc.perform(post(BASE).contentType("application/json").content(request)).andExpect(status().isUnauthorized());
        var multiple = new Crew(null, "资料", 0, List.of(new Role("资料", DUTY), new Role("核对", DUTY)));
        mvc.perform(post(BASE).cookie(user).contentType("application/json").content(json.writeValueAsBytes(multiple)))
                .andExpect(status().isBadRequest());
        mvc.perform(get(BASE).cookie(user)).andExpect(jsonPath("$.length()").value(0));
        var result = mvc.perform(post(BASE).cookie(user).contentType("application/json").content(request))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.name").value("资料")).andExpect(jsonPath("$.roles[0].name").value("资料"))
                .andExpect(jsonPath("$.roles[0].instructions").value("只看原文"))
                .andExpect(jsonPath("$.roles.length()").value(1)).andReturn();
        var original = json.readValue(result.getResponse().getContentAsByteArray(), Crew.class);
        String path = BASE+"/"+original.id();
        mvc.perform(get(BASE).cookie(user)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$[0].id").value(original.id())).andExpect(jsonPath("$[0].roles[0].name").value("资料"));
        mvc.perform(get(BASE).cookie(admin)).andExpect(jsonPath("$.length()").value(0));
        var revision = renamed(original, "月报");
        var payload = json.writeValueAsBytes(revision);
        mvc.perform(post(BASE).cookie(admin).contentType("application/json").content(payload)).andExpect(status().isConflict());
        mvc.perform(delete(path).param("version","1").cookie(admin)).andExpect(status().isConflict());
        try (var ignored = ActorContext.bind("default")) {
            assertThatThrownBy(() -> catalog.require(original.id(), 1)).isInstanceOf(IllegalStateException.class);
        }
        mvc.perform(post(BASE).cookie(user).contentType("application/json").content(payload))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        mvc.perform(post(BASE).cookie(user).contentType("application/json").content(payload)).andExpect(status().isConflict());
        mvc.perform(delete(path).cookie(user)).andExpect(status().isBadRequest());
        mvc.perform(delete(path).cookie(user).param("version","1")).andExpect(status().isConflict());
        try (var ignored = ActorContext.bind(actor)) {
            assertThatThrownBy(() -> catalog.require(original.id(), 1)).isInstanceOf(IllegalStateException.class);
            assertThat(catalog.require(original.id(), 2)).isEqualTo(new Crew(original.id(), "月报", 2, revision.roles()));
        }
        mvc.perform(delete(path).cookie(user).param("version","2")).andExpect(status().isNoContent());
        mvc.perform(get(BASE).cookie(user)).andExpect(jsonPath("$.length()").value(0));
    }

    @Test void disallowsUnboundAndDisabledContexts() {
        assertThatThrownBy(catalog::list).isInstanceOf(SecurityException.class);
        var user = newAccount();
        try (var admin = ActorContext.bind("default")) { accounts.setEnabled(user, false); }
        try (var inactive = ActorContext.bind(user)) {
            assertThatThrownBy(catalog::list).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> catalog.save(draft("测试"))).isInstanceOf(AccessDeniedException.class);
        }
    }

    Crew draft(String name) { return new Crew(null, name, 0, List.of(new Role(name, DUTY))); }
    Crew renamed(Crew crew, String name) { return new Crew(crew.id(), name, crew.version(), draft(name).roles()); }

    @Test void enforcesOneMemberPerDefinitionAndUniqueNamesByOwner() {
        try (var user = ActorContext.bind(newAccount())) {
            for (var invalid : List.of(draft("  "), draft("x".repeat(33)), draft("a\nb"),
                    new Crew(null,"a",1,draft("a").roles()), new Crew(null,"a",0,null),
                    new Crew(null,"a",0,Collections.singletonList(null)), new Crew(null,"a",0,List.of()),
                    new Crew(null,"a",0,List.of(new Role("a", DUTY), new Role("b", DUTY))),
                    new Crew(null,"a",0,List.of(new Role("b", DUTY))),
                    new Crew(null,"a",0,List.of(new Role("a", "b".repeat(1201)))),
                    new Crew(null,"a",0,List.of(new Role("a", "  ")))))
                assertThatThrownBy(() -> catalog.save(invalid)).isInstanceOf(IllegalArgumentException.class);
            var name = "a".repeat(32);
            var crew = catalog.save(new Crew(null, name, 0, List.of(new Role(name, "c".repeat(1200)))));
            assertThatThrownBy(() -> catalog.save(draft("\u00a0 A" + "a".repeat(31) + "\ufeff")))
                    .isInstanceOf(IllegalStateException.class);
            var other = catalog.save(draft("独立执行"));
            assertThatThrownBy(() -> catalog.save(renamed(other, crew.name())))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(catalog.list()).containsExactlyInAnyOrder(crew, other);
            try (var second = ActorContext.bind(newAccount())) {
                assertThat(catalog.save(draft(other.name())).name()).isEqualTo(other.name());
            }
        }
    }

    @Test void concurrentSavesHonorLastSlotAndReviewVersion() throws Exception {
        var actor = newAccount();
        try (var user = ActorContext.bind(actor)) {
            for (int i = 0; i < 49; i++) catalog.save(draft("成员"+i));
            race(actor, draft("成员A"), draft("成员B"));
            assertThat(catalog.list()).hasSize(50);
            var one = catalog.list().getFirst();
            race(actor, renamed(one, "版本A"), renamed(one, "版本B"));
            assertThat(catalog.require(one.id(), 2).name()).isIn("版本A", "版本B");
        }
    }

    void race(String actor, Crew first, Crew second) throws Exception {
        var ready = new CyclicBarrier(2);
        var changes = List.of(first,second).stream().<Callable<Boolean>>map(change -> () -> {
            try (var ignored = ActorContext.bind(actor)) {
                ready.await();
                catalog.save(change);
                return true;
            } catch (IllegalStateException expectedConflict) {
                return false;
            }
        }).toList();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = pool.invokeAll(changes);
            assertThat(results.get(0).get()).isNotEqualTo(results.get(1).get());
        }
    }
}
