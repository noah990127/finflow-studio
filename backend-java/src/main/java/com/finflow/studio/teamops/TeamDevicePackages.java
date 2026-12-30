package com.finflow.studio.teamops;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import jakarta.annotation.PreDestroy;
import org.springframework.core.io.FileSystemResource;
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
            "([0-9a-f]{64})  databuddy-local-agent-((?:windows|linux|darwin)-(?:amd64|arm64))\\.(zip|exe)");
    record Item(String target,String sha256,String format) {
        String name() {return "databuddy-local-agent-"+target+"."+format;}
    }
    private final TeamDevices devices;
    private final Map<Item,Object> files=new LinkedHashMap<>();
    private final List<Path> installers=new ArrayList<>();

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
            var item=new Item(m.group(2),m.group(1),m.group(3));
            if (item.format().equals("exe") && !item.target().equals("windows-amd64")) throw error();
            files.put(item,null);
        }
        if (files.isEmpty()) throw error();
        for (var item:files.keySet()) {
            if (item.format().equals("zip")) files.put(item,checked(root.resolve(item.name()),item.sha256(),MAX_SIZE));
        }
        try {
            for (var item:files.keySet()) {
                if (item.format().equals("exe")) files.put(item,snapshot(root.resolve(item.name()),item.sha256()));
            }
        } catch (IOException | RuntimeException failure) {
            try { cleanup(); } catch (IOException e) { failure.addSuppressed(e); }
            throw failure;
        }
    }
    // Pin one disk copy per installer at startup. Concurrent downloads and HTTP ranges never
    // allocate the full installer on the heap or reopen a replaced release file.
    private FileSystemResource snapshot(Path file,String expected) throws IOException {
        long max=512L*1024*1024;
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || Files.size(file)>max) throw error();
        Path temp=Files.createTempFile("databuddy-desktop-",".exe");
        try {
            var sha=MessageDigest.getInstance("SHA-256");
            try (var in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS);
                 var out=new DigestOutputStream(Files.newOutputStream(temp),sha)) {
                byte[] block=new byte[128*1024];
                long total=0;
                for (int n;(n=in.read(block))!=-1;) {
                    if (total==0 && (n<2 || block[0]!='M' || block[1]!='Z')) throw error();
                    if ((total+=n)>max) throw error();
                    out.write(block,0,n);
                }
                if (total==0 || !HexFormat.of().formatHex(sha.digest()).equals(expected)) throw error();
            }
            temp.toFile().deleteOnExit();
            installers.add(temp);
            return new FileSystemResource(temp);
        } catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        finally { if (!installers.contains(temp)) Files.deleteIfExists(temp); }
    }
    @PreDestroy
    void cleanup() throws IOException {
        IOException failure=null;
        for (Path path:installers) {
            try { Files.deleteIfExists(path); } catch (IOException e) {
                if (failure==null) failure=e;
                else failure.addSuppressed(e);
            }
        }
        if (failure!=null) throw failure;
    }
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
        devices.panelOwner(tenant);
        return Map.of("items",Collections.unmodifiableSet(files.keySet()));
    }
    String publishedDigest() {
        return files.keySet().stream().filter(i->i.format().equals("exe") && i.target().equals("windows-amd64"))
                .map(Item::sha256).findFirst().orElse(null);
    }

    // Only the immutable Windows installer snapshot is available to paired devices.
    ResponseEntity<?> update(String target,String expected,boolean approved) throws java.io.IOException {
        if (!"windows-amd64".equals(target))
            return ResponseEntity.badRequest().build();
        for (var entry:files.entrySet()) {
            var item=entry.getKey();
            if (!item.target().equals(target) || !(entry.getValue() instanceof FileSystemResource file)) continue;
            var response=ResponseEntity.ok().cacheControl(CacheControl.noStore());
            if (expected==null) return response.body(Map.of("sha256",item.sha256(),"size",file.contentLength(),"approved",approved));
            if (!approved || !item.sha256().equals(expected)) break;
            return response.header("X-Content-Type-Options","nosniff").contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .contentLength(file.contentLength()).body(file);
        }
        return expected==null ? ResponseEntity.ok(Map.of()) : ResponseEntity.status(409).build();
    }

    @GetMapping("/{target}")
    ResponseEntity<?> download(@PathVariable String tenant,@PathVariable String target) {
        devices.panelOwner(tenant);
        for (var entry:files.entrySet()) {
            if (entry.getKey().target().equals(target)) {
                var response=ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .header("X-Content-Type-Options","nosniff")
                        .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\""+entry.getKey().name()+"\"");
                if (entry.getValue() instanceof FileSystemResource file)
                    return response.contentType(MediaType.APPLICATION_OCTET_STREAM).body(file);
                byte[] bytes=(byte[])entry.getValue();
                return response.contentType(MediaType.parseMediaType("application/zip")).contentLength(bytes.length).body(bytes);
            }
        }
        return ResponseEntity.notFound().build();
    }
}
