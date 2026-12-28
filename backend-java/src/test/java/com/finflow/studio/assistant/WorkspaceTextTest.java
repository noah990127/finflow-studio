package com.finflow.studio.assistant;

import com.finflow.studio.worker.WorkerClient;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkspaceTextTest {
    private static WorkspaceAgentRuntime runtime(String mode, boolean selected, boolean ready) {
        var worker=mock(WorkerClient.class);
        when(worker.health()).thenReturn(Map.of("status","online","agentEnabled",true,"agentRuntimeMode",mode,
            "continuousAgent",true,"workspaceTextSelected",selected,"workspaceText",ready));
        return new WorkspaceAgentRuntime(worker);
    }

    private static Map<String,Object> snapshot(String mode,String url) {
        return new HashMap<>(Map.of("executor","workspace-text-v1","provider","workspace","runtime",mode,
            "baseUrl",url,"tools",List.of(),"model","corp/chat","hash","b".repeat(64)));
    }

    @Test void oneConfigurationSupportsBothToolFreeTransportsAndHonorsLegacyPins() {
        String gateway="https://model.corp.example/api";
        for (var mode:List.of("codex-cli","opencode")) {
            var runtime=runtime(mode,true,true);
            var valid=snapshot(mode,mode.equals("codex-cli")?"":gateway);
            assertThat(runtime.textAvailable("")).isTrue();
            assertThat(runtime.approvedText(valid,"")).isTrue();
            assertThat(runtime.approvedText(valid,gateway)).isEqualTo(mode.equals("opencode"));
            assertThat(runtime.approvedText(valid,"https://other.corp.example")).isFalse();
            for (var entry:Map.<String,Object>of("executor","direct-api-v2","provider","custom","tools",List.of("mail"),
                    "model","","hash","invalid","runtime",mode.equals("opencode")?"codex-cli":"opencode").entrySet()) {
                var changed=new HashMap<>(valid);
                changed.put(entry.getKey(),entry.getValue());
                assertThat(runtime.approvedText(changed,"")).as(entry.getKey()).isFalse();
            }
            for (var url:List.of("http://bad","https://person@bad","https://bad/path?key=ignored","https://bad/#token","//bad"))
                assertThat(runtime.approvedText(snapshot(mode,url),"")).isFalse();
        }
    }

    @Test void brokenSiteDoesNotDowngradeToAPreviouslyConfiguredProviderOrPersonalKey() {
        var runtime=runtime("opencode",true,false);
        var pin="https://model.corp.example/api";
        var old=Map.of("executor","direct-api-v2","baseUrl",pin,"tools",List.of());
        assertThat(runtime.textAvailable(pin)).isFalse();
        assertThat(runtime.approvedText(old,pin)).isFalse();
        var jdbc=mock(JdbcTemplate.class);
        var secrets=mock(ModelSecretStore.class);
        var settings=new AssistantModelSettings(jdbc,secrets,runtime);
        assertThat(settings.textConfiguration("session",null)).isEmpty();
        assertThat(settings.textConfiguration("session",old)).isEmpty();
        assertThat(settings.textConfiguration("session",snapshot("opencode",pin))).isEmpty();
        verifyNoInteractions(jdbc,secrets);
    }

    @Test void legacyWorkerRequiresExplicitlyPinnedHttpsEndpointAndNoTools() {
        var runtime=runtime("codex-cli",false,false);
        var pin="https://model.corp.example/api";
        var old=Map.of("executor","direct-api-v2","baseUrl",pin,"tools",List.of());
        assertThat(runtime.textAvailable("")).isFalse();
        assertThat(runtime.textAvailable(pin)).isTrue();
        assertThat(runtime.approvedText(old,pin)).isTrue();
        assertThat(runtime.approvedText(old,"")).isFalse();
        assertThat(runtime.approvedText(snapshot("codex-cli",pin),pin)).isFalse();
        assertThat(runtime.approvedText(Map.of("executor","direct-api-v2","baseUrl",pin,"tools",List.of("mail")),pin)).isFalse();
    }
}
