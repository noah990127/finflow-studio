package com.finflow.studio.runtime;

import com.finflow.studio.auth.ActorContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Deployment-wide navigation only. No redirect, token exchange, account lookup or implicit grant. */
@RestController
final class CompanyPortals {
    private static final Set<String> KEYS = Set.of("wetask", "outlook", "welinkHelp");
    private final Map<String,String> links;

    CompanyPortals(@Value("${FINFLOW_COMPANY_PORTALS_FILE:}") String file, ObjectMapper mapper) {
        if (file.isBlank()) {
            links = Map.of();
            return;
        }
        try {
            var path = Path.of(file);
            if (!path.isAbsolute() || !Files.isRegularFile(path) || Files.size(path)>8192)
                throw new IllegalArgumentException();
            var root = mapper.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(Files.readAllBytes(path));
            if (root.size()!=2 || !root.required("version").isInt() || root.required("version").intValue()!=1)
                throw new IllegalArgumentException();
            var urls = new TreeMap<String,String>();
            for (var entry : root.required("links").asObject().properties()) {
                var value = entry.getValue().stringValue();
                if (!KEYS.contains(entry.getKey()) || value==null || value.length()>512)
                    throw new IllegalArgumentException();
                var url = URI.create(value);
                if (!"https".equals(url.getScheme()) || url.getHost()==null || url.getUserInfo()!=null
                        || url.getPort()==0 || url.getPort()>65535 || url.getRawQuery()!=null
                        || url.getRawFragment()!=null || !url.getRawPath().matches("[a-zA-Z0-9_./~-]*")
                        || List.of(url.getRawPath().split("/")).contains(".."))
                    throw new IllegalArgumentException();
                urls.put(entry.getKey(),value);
            }
            if (urls.isEmpty()) throw new IllegalArgumentException();
            links = Map.copyOf(urls);
        } catch (Exception invalid) {
            throw new IllegalStateException("企业服务入口配置无效，请检查版本、字段和 HTTPS 地址");
        }
    }

    @GetMapping("/api/auth/company-portals")
    ResponseEntity<Map<String,String>> portals() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ActorContext.isBound() ? links : Map.of());
    }
}
