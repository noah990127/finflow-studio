package com.finflow.studio.runtime;

import com.finflow.studio.auth.ActorContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class CompanyPortalsTest {
    @Test void publicLinksRequireAnAuthenticatedSessionAndNeverForwardTokens(@TempDir Path dir) throws Exception {
        var mapper = JsonMapper.builder().build();
        var file = dir.resolve("portals.json");
        var uri = "https://login.example.org:8443/connect/tasks";
        var valid = "{\"version\":1,\"links\":{\"wetask\":\""+uri+"\"}}";
        Files.writeString(file,valid);
        var api = new CompanyPortals(file.toString(),mapper);
        assertThat(api.portals().getBody()).isEmpty();
        try (var ignored=ActorContext.bind("alice")) {
            assertThat(api.portals().getBody()).isEqualTo(Map.of("wetask",uri));
            assertThat(api.portals().getHeaders().getCacheControl()).contains("no-store");
            assertThat(new CompanyPortals("",mapper).portals().getBody()).isEmpty();
        }
        for (String invalid : new String[]{valid+"{}",valid.replace(":1,",":2,"),
                valid.replace("wetask","token"), valid.replace("https:","http:"),
                valid.replace("//","//credential@"),valid.replace(uri,uri+"?token=private"),
                valid.replace(uri,uri+"#fragment"),valid.replace(uri,"javascript:alert(1)"),
                valid.replace(uri,uri+"/../api"),valid.replace("\"version\":1","\"version\":1,\"version\":1")}) {
            Files.writeString(file,invalid);
            assertThatThrownBy(()->new CompanyPortals(file.toString(),mapper))
                    .isInstanceOf(IllegalStateException.class).hasNoCause().hasMessageNotContaining("private");
        }
    }
}
