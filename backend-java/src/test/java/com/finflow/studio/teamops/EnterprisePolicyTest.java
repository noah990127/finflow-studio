package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EnterprisePolicyTest {
    @TempDir Path dir;
    private final JsonMapper json = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
    private final String welink = token(), wetask = token(), outlook = token(), other = token();
    private final String config = """
            {"tenants":{
              "north":{"welinkToken":"%s","wetaskToken":"%s","outlookToken":"%s",
                       "people":{"alice":{"employeeId":"E-1","email":"Alice.lee+pilot@corp.example"}},
                       "projects":{"p1":"OPS-1"}},
              "south":{"welinkToken":"%s","people":{"bob":{"employeeId":"E-1"}}}
            }}
            """.formatted(welink, wetask, outlook, other);

    private static String token() {
        var bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private EnterprisePolicy load(String contents) throws IOException {
        Path file = Files.writeString(dir.resolve("secret.json"), contents);
        return new EnterprisePolicy(file.toString(), json);
    }

    @Test void siteWeTaskCanOnlyReadAndOnlyApprovedTeamsCanInheritItsIdentity() throws IOException {
        String shared="""
                {"personalWeTask":{"wetaskToken":"%s","sharedTenants":["north","conflict"],
                     "people":{"alice":{"employeeId":"E-1"}}},
                 "tenants":{"north":{"wetaskToken":"%s"},"south":{"wetaskToken":"%s"},
                    "conflict":{"wetaskToken":"%s","people":{"bob":{"employeeId":"E-1"}}}}}
                """.formatted(wetask,other,welink,outlook);
        var policy=load(shared);
        policy.authorizeWeTaskRead("personal","Bearer "+wetask);
        assertThat(policy.workspace("personal")).isTrue();
        assertThat(policy.weTaskEmployee("personal","alice")).isEqualTo("E-1");
        assertThat(policy.weTaskEmployee("north","alice")).isEqualTo("E-1");
        assertThatThrownBy(()->policy.employeeId("north","alice")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->policy.weTaskEmployee("south","alice")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->policy.weTaskEmployee("conflict","alice")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->policy.weTaskEmployee("personal","default")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->policy.authorize("personal","wetask","Bearer "+wetask)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->policy.authorizeWeTaskRead("north","Bearer "+wetask)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->policy.authorizeWeTaskRead("personal","Bearer "+other)).isInstanceOf(AccessDeniedException.class);
        for (String invalid:List.of(shared.replace(other,wetask),shared.replace("south","personal"),
                shared.replace("\"north\",\"conflict\"","\"unknown\""),
                shared.replace("sharedTenants","projects"),shared.replace("sharedTenants","outlookToken"))) {
            assertThatThrownBy(()->load(invalid)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void taskLinksOnlyUseAnOperatorConfiguredHttpsPrefix() throws IOException {
        var template = config.replace("\"north\":{", "\"north\":{\"wetaskWorkspace\":true,\"wetaskTaskBaseUrl\":\"URL\",");
        var policy = load(template.replace("URL", "https://tasks.example/issues"));
        assertThat(policy.taskUrl("north","ABC/1")).isEqualTo("https://tasks.example/issues/ABC%2F1");
        assertThat(policy.taskUrl("north","..")).isEmpty();
        assertThat(load(config).taskUrl("north","ABC/1")).isEmpty();
        for (var invalid : List.of("http://tasks.example", "https://name@tasks.example", "https://tasks.example/a/../",
                "https://tasks.example/p?foo=1", "https://tasks.example/#x", "https://tasks.example:70000")) {
            assertThatThrownBy(() -> load(template.replace("URL",invalid))).isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> load(template.replace("URL","https://tasks.example").replace("true","false")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test void noFileMeansNoConnectorsOrMappings() {
        var policy = new EnterprisePolicy("", json);
        for (String provider : List.of("welink", "wetask", "outlook")) {
            assertThat(policy.enabled("north", provider)).isFalse();
            assertThatThrownBy(() -> policy.authorize("north", provider, "Bearer " + welink))
                    .isInstanceOf(AccessDeniedException.class);
        }
        assertThatThrownBy(() -> policy.username("north", "E-1")).isInstanceOf(AccessDeniedException.class);
    }

    @Test void onlyTheMatchingTenantAndProviderCanUseEachToken() throws IOException {
        var policy = load(config);
        assertThat(policy.enabled("north", "welink")).isTrue();
        assertThat(policy.enabled("south", "outlook")).isFalse();
        assertThat(policy.enabled("north", "Welink")).isFalse();
        assertThat(policy.enabled(null, null)).isFalse();
        policy.authorize("north", "welink", "Bearer " + welink);
        policy.authorize("north", "wetask", "Bearer " + wetask);
        policy.authorize("north", "outlook", "bearer " + outlook);
        policy.authorize("south", "welink", "Bearer " + other);
        for (String header : new String[]{null, "", welink, "Basic " + welink, "Bearer  " + welink,
                "Bearer " + welink + " ", "Bearer " + wetask, "Bearer " + other}) {
            assertThatThrownBy(() -> policy.authorize("north", "welink", header))
                    .isInstanceOf(AccessDeniedException.class).hasNoCause()
                    .hasMessageNotContaining(welink).hasMessageNotContaining(wetask).hasMessageNotContaining(other);
        }
        assertThatThrownBy(() -> policy.authorize("south", "outlook", "Bearer " + outlook))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> policy.authorize("unknown", "welink", "Bearer " + welink))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test void onlyExactApprovedUsersAddressesAndProjectsResolve() throws IOException {
        var policy = load(config);
        assertThat(policy.username("north", "E-1")).isEqualTo("alice");
        assertThat(policy.username("south", "E-1")).isEqualTo("bob");
        assertThat(policy.employeeId("north", "alice")).isEqualTo("E-1");
        assertThat(policy.email("north", "alice")).isEqualTo("Alice.lee+pilot@corp.example");
        assertThat(policy.projectKey("north", "p1")).isEqualTo("OPS-1");
        assertThatThrownBy(() -> policy.email("south", "bob")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> policy.projectKey("south", "p1")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> policy.employeeId("south", "alice")).isInstanceOf(AccessDeniedException.class);
        for (String value : new String[]{null, "", " ", "e-1", "Alice", "alice ", "alice@corp.example", "OPS-1"}) {
            assertThatThrownBy(() -> policy.username("north", value)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> policy.employeeId("north", value)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> policy.email("north", value)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> policy.projectKey("north", value)).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void delegatedProjectsAreTenantSpecificAndDisjointFromFixedMappings() throws IOException {
        String pool = "\"wetaskProjects\":{\"W-1\":\"协同交付\"},";
        String source = config.replace("\"projects\":", pool + "\"projects\":");
        var policy = load(source);
        assertThat(policy.wetaskProjects("north")).hasSize(1).containsEntry("W-1", "协同交付");
        assertThat(policy.wetaskProjects("south")).isEmpty();
        for (String invalid : List.of(
                source.replace("W-1","OPS-1"), source.replace("W-1","W 1"),
                source.replace("协同交付"," "), source.replace("协同交付","展示\\n名称"),
                source.replace("\"协同交付\"","42"), source.replace("协同交付","名".repeat(161)),
                source.replace("\"W-1\":", "\"W-1\":\"重复\",\"W-1\":"))) {
            rejects(invalid);
        }
    }

    @Test void duplicateKeysAndAmbiguousMappingsFailStartup() {
        for (String invalid : List.of(
                config.replace(other, welink), config.replace(wetask, outlook),
                config.replace("\"north\":", "\"north\":{},\"north\":"),
                config.replace("\"alice\":", "\"alice\":{},\"alice\":"),
                config.replace("\"p1\":", "\"p2\":\"OPS-1\",\"p1\":"),
                config.replace("\"alice\":", "\"eve\":{\"employeeId\":\"E-1\",\"email\":\"eve@corp.example\"},\"alice\":"),
                config.replace("\"alice\":", "\"eve\":{\"employeeId\":\"E-2\",\"email\":\"alice.lee+PILOT@corp.example\"},\"alice\":"))) {
            rejects(invalid);
        }
    }

    @Test void malformedOrUnreadableSecretsFailWithoutEchoingDetails() {
        String missing = dir.resolve("private-secret.json").toString();
        assertThatThrownBy(() -> new EnterprisePolicy(missing, json))
                .isInstanceOf(IllegalStateException.class).hasNoCause().hasMessageNotContaining(missing);
        for (String invalid : List.of(
                config + "{}", config + welink, "{}", "null", "{\"tenants\":[]}",
                config.replace("welinkToken", "unknownToken"), config.replace(welink, "a".repeat(31)),
                config.replace(welink, welink + " smtp"), config.replace(welink, "a".repeat(513)),
                config.replace("E-1", "e".repeat(257)), config.replace("OPS-1", "p".repeat(257)),
                config.replace("p1", "p".repeat(65)), config.replace("alice", "a".repeat(65)),
                config.replace("\"E-1\"", "123"), config.replace("E-1", " "), config.replace("OPS-1", "x y"),
                config.replace("p1", ""), config.replace("alice", ""), config.replace("north", ""),
                config.replace("\"email\"", "\"note\""), config.replace(",\"email\":\"Alice.lee+pilot@corp.example\"", ""))) {
            rejects(invalid);
        }
        for (String address : List.of("Doe <a@corp.example>", "a@corp.example,b@corp.example",
                "a@corp.example\\r\\nBcc: x@corp.example", ".a@corp.example", "a@corp..example", "a@host", "")) {
            rejects(config.replace("Alice.lee+pilot@corp.example", address));
        }
    }

    private void rejects(String invalid) {
        assertThatThrownBy(() -> load(invalid)).isInstanceOf(IllegalStateException.class).hasNoCause()
                .hasMessageNotContaining(welink).hasMessageNotContaining("corp.example")
                .hasMessageNotContaining(dir.toString());
    }
}
