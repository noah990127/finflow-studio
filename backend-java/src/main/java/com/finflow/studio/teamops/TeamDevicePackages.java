package com.finflow.studio.teamops;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.regex.Pattern;

/** Optional signed-off workstation archives. No executables run on the server.
 * The manifest digest is pinned outside the read-only release directory. */
@RestController
@RequestMapping("/api/teamops/{tenant}/devices/packages")
class TeamDevicePackages {
    private static final int MAX_SIZE=16*1024*1024;
    private static final Pattern LINE=Pattern.compile(
            "([0-9a-f]{64})  databuddy-local-agent-((?:windows|linux|darwin)-(?:amd64|arm64))\\.zip");
    record Item(String target,String sha256) {}
    private final TeamDevices devices;
    private final Map<Item,byte[]> files=new LinkedHashMap<>();

    TeamDevicePackages(TeamDevices devices,
            @Value("${finflow.teamops.device-package-path:}") String path,
            @Value("${finflow.teamops.device-manifest-sha256:}") String expected) throws IOException {
        this.devices=devices;
        if (path.isBlank() && expected.isBlank()) return;
        var root=Path.of(path);
        if (!root.isAbsolute() || !expected.matches("[a-f0-9]{64}")) throw error();
        var manifest=checked(root.resolve("SHA256SUMS"),expected,2048);
        var targets=new HashSet<String>();
        for (var line:new String(manifest,java.nio.charset.StandardCharsets.US_ASCII).lines().toList()) {
            var m=LINE.matcher(line);
            if (!m.matches() || !targets.add(m.group(2))) throw error();
            var item=new Item(m.group(2),m.group(1));
            files.put(item,checked(root.resolve(name(item.target())),item.sha256(),MAX_SIZE));
        }
        if (files.isEmpty()) throw error();
    }
    private static String name(String target) { return "databuddy-local-agent-"+target+".zip"; }
    private static IllegalArgumentException error() {
        return new IllegalArgumentException("请核对桌面助手分发目录、安装包及 SHA256SUMS 清单摘要");
    }
    private static byte[] checked(Path file,String expected,int max) throws IOException {
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || Files.size(file)>max) throw error();
        try (var in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
            var data=in.readNBytes(max+1);
            if (data.length==0 || data.length>max ||
                    !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)).equals(expected)) throw error();
            return data;
        } catch (NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
    }
    @GetMapping
    Map<String,Set<Item>> packages(@PathVariable String tenant) {
        devices.owner(tenant);
        return Map.of("items",Collections.unmodifiableSet(files.keySet()));
    }
    @GetMapping("/{target}")
    ResponseEntity<byte[]> download(@PathVariable String tenant,@PathVariable String target) {
        devices.owner(tenant);
        for (var entry:files.entrySet()) {
            if (entry.getKey().target().equals(target))
                return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip"))
                        .cacheControl(CacheControl.noStore())
                        .header("X-Content-Type-Options","nosniff")
                        .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\""+name(target)+"\"")
                        .contentLength(entry.getValue().length).body(entry.getValue());
        }
        return ResponseEntity.notFound().build();
    }
}
