package com.finflow.studio.teamops;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.AuthController;
import com.finflow.studio.auth.SessionTokenService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:device-socket;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.auth.default-username=default", "finflow.teamops.devices-enabled=true",
        "finflow.storage.root=./target/device-socket-storage", "server.address=127.0.0.1", "server.ssl.enabled=true"
})
class TeamDeviceSocketTest extends TeamDatabaseTest {
    private static Path store;
    private HttpClient client;
    @Value("${local.server.port}") int port;
    @Autowired ObjectMapper json;
    @Autowired SessionTokenService tokens;
    @Autowired TeamDevices devices;
    @Autowired org.springframework.jdbc.core.JdbcTemplate db;
    @Autowired TransactionTemplate transactions;

    @DynamicPropertySource
    static void tls(DynamicPropertyRegistry properties) throws Exception {
        // Issue a fresh loopback certificate. The client trusts only this certificate and verifies the host.
        store = Files.createTempDirectory("team-device-tls").resolve("server.p12");
        store.getParent().toFile().deleteOnExit();
        store.toFile().deleteOnExit();
        var tool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        var process = new ProcessBuilder(tool.toString(), "-genkeypair", "-alias", "server", "-keyalg", "EC",
                "-dname", "CN=localhost", "-ext", "SAN=IP:127.0.0.1", "-validity", "1", "-storetype", "PKCS12",
                "-keystore", store.toString(), "-storepass", "changeit").inheritIO().start();
        assertThat(process.waitFor(20, SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        properties.add("server.ssl.key-store", () -> store.toUri().toString());
        properties.add("server.ssl.key-store-password", () -> "changeit");
        var packages=Files.createDirectory(store.getParent().resolve("packages"));
        var file=Files.writeString(packages.resolve("databuddy-local-agent-windows-amd64.exe"),"MZrelease");
        var sums=Files.writeString(packages.resolve("SHA256SUMS"),digest(file)+"  "+file.getFileName()+"\n");
        for (var p:List.of(packages,file,sums)) p.toFile().deleteOnExit();
        var pin=digest(sums);
        properties.add("finflow.teamops.device-package-path",packages::toString);
        properties.add("finflow.teamops.device-manifest-sha256",()->pin);
    }

    private static String digest(Path path) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    @BeforeEach void connect() throws Exception {
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(KeyStore.getInstance(store.toFile(), "changeit".toCharArray()));
        var context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        client = HttpClient.newBuilder().sslContext(context).connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach void close() { client.close(); }

    private JsonNode post(String path, Object body) throws Exception {
        var origin = "https://127.0.0.1:" + port;
        var request = HttpRequest.newBuilder(URI.create(origin + path)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (path.startsWith("/api/")) request.header("Origin", origin)
                .header("Cookie", AuthController.COOKIE_NAME + "=" + tokens.issue("default"));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path).isEqualTo(200);
        return json.readTree(response.body());
    }

    private JsonNode devicePost(String route, String auth, String body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/device/teamops/" + route))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (auth != null) request.header("Authorization", auth);
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(route).isEqualTo(expected);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        return json.readTree(response.body());
    }

    private JsonNode panel(String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).header("Cookie", AuthController.COOKIE_NAME + "=" + tokens.issue("default"));
        var response = client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body());
    }

    @Test void quickPairViaBrowserNeverGrantsOrSelectsAnotherMachine() throws Exception {
        var tenant=post("/api/teamops/tenants", new TeamOrgService.CreateTenant("助手","quick",true)).get("id").asString();
        var path="/api/teamops/"+tenant+"/devices";
        // Another team may already have used this employee's computer.
        var before=panel(path+"/summary");
        String code="ABCDEFGH234567ABCDEF", challenge=TeamDevices.hash(code);
        var registered=post(path+"/quick-pair",Map.of("confirmed",true,"challenge",challenge,
                "accountCheck",TeamDevices.hash(challenge+":user:default")));
        assertThat(registered.has("code")).isFalse();
        assertThat(panel(path+"/summary")).isEqualTo(before);
        String secret=Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));
        var paired=post("/device/teamops/pair",new TeamDevices.Enrol(code,"本机",secret,
                List.of("LIST","IMPORT"),List.of(),"CLI",true));
        var id=paired.get("deviceId").asString();
        var summary=panel(path+"/summary").get(0);
        assertThat(summary.get("state").asString()).isEqualTo("PENDING");
        assertThat(summary.has("secret")).isFalse();
        assertThat(summary.at("/grants/meetings").asBoolean()).isFalse();
        post(path+"/"+id+"/approve", Map.of("confirmed",true,"fingerprint",paired.get("fingerprint"),
                "grants",new TeamDevices.Grants(true,false,false,0)));
        assertThat(panel(path+"/summary").at("/0/state").asString()).isEqualTo("ACTIVE");
    }

    private JsonNode updateClaim(String auth) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("https://127.0.0.1:"+port+"/device/teamops/claim"))
                .header("Content-Type","application/json").header("Authorization",auth)
                .header("X-Databuddy-Update-Check","1")
                .POST(HttpRequest.BodyPublishers.ofString("{\"mode\":\"LOGIN\"}")).build();
        var response=client.send(request,HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private JsonNode offer(String auth,String mode) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("https://127.0.0.1:"+port+"/device/teamops/update"))
                .header("Content-Type","application/json").header("Authorization",auth)
                .header("X-Databuddy-Update-Consent",mode)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("target","windows-amd64"))));
        var response=client.send(request.build(),HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private HttpRequest download(String auth,String digest) throws Exception {
        return HttpRequest.newBuilder(URI.create("https://127.0.0.1:"+port+"/device/teamops/update"))
                .header("Content-Type","application/json").header("Authorization",auth)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of(
                        "target","windows-amd64","sha256",digest)))).build();
    }

    @Test void notificationsAndChecksNeverDownloadAndConfirmationIsScopedToOneDeviceAndRelease() throws Exception {
        var tenant=post("/api/teamops/tenants",new TeamOrgService.CreateTenant("升级确认","update-consent",true)).get("id").asString();
        var path="/api/teamops/"+tenant+"/devices";
        var code=post(path+"/pairing",Map.of("confirmed",true,"meetingSource","CLI")).get("code").asString();
        var secret=Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));
        var paired=post("/device/teamops/pair",new TeamDevices.Enrol(code,"电脑",secret,
                List.of("LIST","IMPORT"),List.of(),"CLI",true));
        var id=paired.get("deviceId").asString();
        var auth="Bearer "+id+"."+secret;
        var fingerprint=paired.get("fingerprint").asString();
        var base=path+"/"+id;
        post(base+"/approve",Map.of("confirmed",true,"fingerprint",fingerprint,
                "grants",new TeamDevices.Grants(true,false,false,0)));
        updateClaim(auth);
        var release=offer(auth,"1");
        var digest=release.get("sha256").asString();
        var target=json.writeValueAsString(Map.of("target","windows-amd64"));
        var binary=download(auth,digest);
        var old="a".repeat(64);
        var available=json.writeValueAsString(Map.of("phase","AVAILABLE","version","1.2","installed",old,"target",digest));
        var checking=json.writeValueAsString(Map.of("phase","CHECKING","version","1.2","installed",old));
        assertThat(release.get("approved").asBoolean()).isFalse();
        assertThat(release.get("size").asInt()).isEqualTo(9);
        assertThat(devicePost("update",auth,target,200).isEmpty()).isTrue();
        assertThat(client.send(binary,HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(409);
        // Old helpers report UNPUBLISHED after receiving {}. Their web panel must
        // still surface a usable offer without triggering their auto-downloader.
        var legacy=json.writeValueAsString(Map.of("phase","UNPUBLISHED","version","1.2","installed",old));
        devicePost("update/status",auth,legacy,200);
        assertThat(panel(path+"/summary").at("/0/update/phase").asString()).isEqualTo("AVAILABLE");
        assertThat(panel(path+"/summary").at("/0/update/offer").asString()).isEqualTo(digest);
        post(base+"/update/check",Map.of("confirmed",true,"fingerprint",fingerprint));
        assertThat(devicePost("update/poll",auth,"{}",200).get("updateCheck").asString()).matches("[a-f0-9-]{36}");
        assertThat(offer(auth,"1").get("approved").asBoolean()).isFalse();
        assertThat(client.send(binary,HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(409);
        devicePost("update/status",auth,checking,200);
        devicePost("update/status",auth,available,200);
        var local=json.writeValueAsString(Map.of("confirmed",true,"offer",digest));
        devicePost("update/install",auth,json.writeValueAsString(Map.of("confirmed",false,"offer",digest)),401);
        devicePost("update/install",auth,json.writeValueAsString(Map.of("confirmed",true,"offer",old)),400);
        try (var actor=ActorContext.bind("default")) {
            assertThrows(com.finflow.studio.auth.AccessDeniedException.class,()->
                    devices.requestInstall(tenant,id,"wrong",digest,digest));
            assertThrows(IllegalArgumentException.class,()->devices.requestInstall(tenant,id,fingerprint,digest,old));
        }
        var install=Map.of("confirmed",true,"fingerprint",fingerprint,"offer",digest);
        assertThat(post(base+"/update/install",install).get("accepted").asBoolean()).isTrue();
        devicePost("update/install",auth,local,400);
        var request=devicePost("update/poll",auth,"{}",200).get("updateCheck");
        assertThat(request.asString()).matches("[a-f0-9-]{36}");
        assertThat(devicePost("update/poll",auth,"{}",200).get("updateCheck")).isEqualTo(request);
        devicePost("update/status",auth,checking,200);
        assertThat(offer(auth,"1").get("approved").asBoolean()).isTrue();
        assertThat(offer(auth,"commit").get("approved").asBoolean()).isFalse();
        assertThat(devicePost("update",auth,target,200).get("sha256").asString()).isEqualTo(digest);
        assertThat(client.send(download(auth,old),HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(409);
        var a=client.sendAsync(binary,HttpResponse.BodyHandlers.ofByteArray());
        var b=client.sendAsync(binary,HttpResponse.BodyHandlers.ofByteArray());
        var first=a.get(10,SECONDS);
        var second=b.get(10,SECONDS);
        assertThat(List.of(first.statusCode(),second.statusCode())).containsExactlyInAnyOrder(200,409);
        var accepted=first.statusCode()==200?first:second;
        assertThat(accepted.headers().firstValue("Content-Length")).contains("9");
        assertThat(accepted.body()).isEqualTo("MZrelease".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(offer(auth,"1").get("approved").asBoolean()).isFalse();
        assertThat(offer(auth,"commit").get("approved").asBoolean()).isTrue();
        devicePost("status",auth,json.writeValueAsString(Map.of("mode","STOPPED")),200);
        assertThat(offer(auth,"commit").get("approved").asBoolean()).isTrue();
        assertThat(panel(path+"/summary").at("/0/online").asBoolean()).isFalse();
        devicePost("update/status",auth,json.writeValueAsString(Map.of("phase","INSTALL_FAILED","version","1.2","installed",old)),200);
        assertThat(offer(auth,"commit").get("approved").asBoolean()).isFalse();
        assertThat(client.send(binary,HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(409);
        updateClaim(auth);
        devicePost("update/status",auth,available,200);
        assertThat(offer(auth,"1").get("approved").asBoolean()).isFalse();
        devicePost("update/install",auth,local,200);
        assertThat(offer(auth,"1").get("approved").asBoolean()).isTrue();
        post(base+"/revoke",Map.of("confirmed",true));
        assertThat(client.send(binary,HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
    }

    @Test void manualChecksRequireMatchingActiveDesktopAndCoalesceUntilAcknowledged() throws Exception {
        var tenant=post("/api/teamops/tenants",new TeamOrgService.CreateTenant("手动升级","manual-update",true)).get("id").asString();
        var path="/api/teamops/"+tenant+"/devices";
        var code=post(path+"/pairing",Map.of("confirmed",true,"meetingSource","CLI")).get("code").asString();
        var secret=Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));
        var paired=post("/device/teamops/pair",new TeamDevices.Enrol(code,"测试电脑",secret,
                List.of("LIST","IMPORT"),List.of(),"CLI",true));
        var id=paired.get("deviceId").asString();
        var auth="Bearer "+id+"."+secret;
        var fingerprint=paired.get("fingerprint").asString();
        String local="{\"confirmed\":true}";
        devicePost("update/check",auth,local,403);
        post(path+"/"+id+"/approve",Map.of("confirmed",true,"fingerprint",fingerprint,
                "grants",new TeamDevices.Grants(true,false,false,0)));
        var base=path+"/"+id+"/update/check";
        var confirm=Map.of("fingerprint",fingerprint,"confirmed",true);
        var report=Map.of("phase","STARTED","version","1.2","installed","a".repeat(64));
        devicePost("claim",auth,"{\"mode\":\"LOGIN\"}",200);
        devicePost("update/status",auth,json.writeValueAsString(report),200);
        devicePost("update/check",auth,local,400);
        assertThat(updateClaim(auth).hasNonNull("updateCheck")).isFalse();
        assertThat(panel(path+"/summary").at("/0/updateControl").asString()).isEqualTo("READY");
        try (var actor=ActorContext.bind("default")) {
            assertThrows(com.finflow.studio.auth.AccessDeniedException.class,()->devices.requestUpdate(tenant,id,"wrong"));
            assertThrows(com.finflow.studio.auth.AccessDeniedException.class,()->devices.requestUpdate("other",id,fingerprint));
        }
        devicePost("update/check",auth,"{\"confirmed\":true,\"url\":\"other\"}",401);
        var listener=new Listener();
        var socket=open(auth,listener);
        assertThat(post(base,confirm).get("accepted").asBoolean()).isTrue();
        assertThat(listener.events.poll(5,SECONDS)).isEqualTo("wake");
        post(base,confirm);
        var first=updateClaim(auth);
        assertThat(first.get("job").isNull()).isTrue();
        String ticket=first.get("updateCheck").asString();
        assertThat(ticket).matches("[a-f0-9-]{36}");
        assertThat(updateClaim(auth).get("updateCheck").asString()).isEqualTo(ticket);
        var summary=panel(path+"/summary");
        assertThat(summary.at("/0/updateControl").asString()).isEqualTo("PENDING");
        assertThat(summary.toString()).doesNotContain(ticket);
        devicePost("update/status",auth,json.writeValueAsString(Map.of("phase","CHECKING","version","1.2",
                "installed","a".repeat(64))),200);
        assertThat(updateClaim(auth).hasNonNull("updateCheck")).isFalse();
        assertThat(panel(path+"/summary").at("/0/updateControl").asString()).isEqualTo("BUSY");
        devicePost("update/check",auth,local,400);
        devicePost("update/status",auth,json.writeValueAsString(Map.of("phase","DOWNLOAD_FAILED","version","1.2",
                "installed","a".repeat(64))),200);
        db.update("update team_device set update_check_at=? where id=?",new java.sql.Timestamp(0),id);
        devicePost("update/check",auth,local,200);
        assertThat(updateClaim(auth).get("updateCheck").asString()).isNotEqualTo(ticket);
        db.update("update team_device set update_check_at=? where id=?",new java.sql.Timestamp(0),id);
        assertThat(updateClaim(auth).hasNonNull("updateCheck")).isFalse();
        assertThat(panel(path+"/summary").at("/0/updateControl").asString()).isEqualTo("EXPIRED");
        post(base,confirm);
        devicePost("status",auth,"{\"mode\":\"STOPPED\"}",200);
        devicePost("update/check",auth,local,400);
        assertThat(updateClaim(auth).hasNonNull("updateCheck")).isFalse();
        post(path+"/"+id+"/revoke",Map.of("confirmed",true));
        devicePost("update/check",auth,local,401);
        socket.abort();
    }

    @Test void updatesArePrivateAndRequireMatchingRestartBeforeReportingSuccess() throws Exception {
        var tenant=post("/api/teamops/tenants",new TeamOrgService.CreateTenant("升级","update-ui",true)).get("id").asString();
        var path="/api/teamops/"+tenant+"/devices";
        var code=post(path+"/pairing",Map.of("confirmed",true,"meetingSource","CLI")).get("code").asString();
        var secret=Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));
        var paired=post("/device/teamops/pair",new TeamDevices.Enrol(code,"电脑",secret,
                List.of("LIST","IMPORT"),List.of(),"CLI",true));
        var id=paired.get("deviceId").asString();
        var auth="Bearer "+id+"."+secret;
        String route="update/status";
        String old="a".repeat(64);
        var first=Map.of("phase","STARTED","version","1.2","installed",old);
        String snapshot=json.writeValueAsString(Map.of("read",true));
        devicePost(route,null,snapshot,401);
        devicePost(route,auth,snapshot,401);
        devicePost(route,null,json.writeValueAsString(first),401);
        devicePost(route,auth,json.writeValueAsString(first),401);
        post(path+"/"+id+"/approve",Map.of("confirmed",true,"fingerprint",paired.get("fingerprint"),
                "grants",new TeamDevices.Grants(true,false,false,0)));
        var digest=offer(auth,"1").get("sha256").asString();
        var progress=new java.util.HashMap<String,Object>(first);
        progress.put("phase","DOWNLOADING");
        for (var value:List.of(-1,101,"42",0.1)) {
            progress.put("progress",value);
            devicePost(route,auth,json.writeValueAsString(progress),401);
        }
        progress.put("progress",42);
        devicePost(route,auth,json.writeValueAsString(progress),200);
        var summary=panel(path+"/summary").get(0);
        assertThat(summary.at("/update/progress").asInt()).isEqualTo(42);
        assertThat(summary.get("online").asBoolean()).isFalse();
        assertThat(summary.toString()).doesNotContain(old,secret,digest);
        var local=devicePost(route,auth,snapshot,200);
        assertThat(local.get("online").asBoolean()).isFalse();
        assertThat(local.get("update")).isEqualTo(summary.get("update"));
        assertThat(local.toString()).doesNotContain(old,secret,digest,id);
        devicePost(route,auth,json.writeValueAsString(Map.of("read",true,"deviceId",id)),401);
        var detailed=new java.util.HashMap<>(progress);
        detailed.putAll(Map.of("downloadedBytes",420,"totalBytes",1000,"bytesPerSecond",60));
        var ack=devicePost(route,auth,json.writeValueAsString(detailed),200);
        assertThat(ack.get("details").asBoolean()).isTrue();
        assertThat(ack.at("/update/downloadedBytes").asInt()).isEqualTo(420);
        assertThat(ack.at("/update/phaseStartedAt")).isEqualTo(summary.at("/update/phaseStartedAt"));
        assertThat(panel(path+"/summary").at("/0/update/bytesPerSecond").asInt()).isEqualTo(60);
        for (var bad:java.util.List.of(Map.of("bytesPerSecond",-1), Map.of("downloadedBytes",0),
                Map.of("downloadedBytes",1001),Map.of("totalBytes",536870913),Map.of("totalBytes","1000"))) {
            var invalid=new java.util.HashMap<>(detailed);
            invalid.putAll(bad);
            devicePost(route,auth,json.writeValueAsString(invalid),401);
        }
        progress.put("url","https://example.org");
        devicePost(route,auth,json.writeValueAsString(progress),401);
        var change=new java.util.HashMap<String,Object>(first);
        change.put("phase","UPDATED");
        devicePost(route,auth,json.writeValueAsString(change),401);
        change.put("phase","CURRENT");
        devicePost(route,auth,json.writeValueAsString(change),401);
        change.put("phase","INSTALLING");
        change.put("target","f".repeat(64));
        change.put("version","1.3");
        devicePost(route,auth,json.writeValueAsString(change),401);
        change.put("target",digest);
        devicePost(route,auth,json.writeValueAsString(change),200);
        var installing=panel(path).at("/devices/0/update");
        assertThat(installing.get("version").asString()).isEqualTo("1.2");
        assertThat(installing.get("targetVersion").asString()).isEqualTo("1.3");
        assertThat(installing.get("updatedAt").isNull()).isTrue();
        assertThat(installing.get("downloadedBytes").isNull()).isTrue();
        devicePost("claim",auth,"{\"mode\":\"LOGIN\"}",200);
        devicePost(route,auth,json.writeValueAsString(first),200);
        assertThat(panel(path+"/summary").at("/0/update/phase").asString()).isEqualTo("RETAINED");
        devicePost(route,auth,json.writeValueAsString(change),200);
        var started=Map.of("phase","STARTED","version","1.3","installed",digest);
        devicePost(route,auth,json.writeValueAsString(started),401); // no new background connection yet
        devicePost("claim",auth,"{\"mode\":\"LOGIN\"}",200);
        devicePost(route,auth,json.writeValueAsString(started),200);
        var activated=panel(path).at("/devices/0/update");
        assertThat(activated.get("phase").asString()).isEqualTo("UPDATED");
        assertThat(activated.get("updatedAt").isString()).isTrue();
        assertThat(activated.toString()).doesNotContain(digest);
        devicePost(route,auth,json.writeValueAsString(Map.of("phase","CURRENT","version","1.3","installed",digest)),200);
        assertThat(panel(path+"/summary").at("/0/update/updatedAt")).isEqualTo(activated.get("updatedAt"));
        post(path+"/"+id+"/revoke",Map.of("confirmed",true));
        devicePost(route,auth,json.writeValueAsString(started),401);
        devicePost(route,auth,snapshot,401);
        assertThat(panel(path+"/summary").at("/0/update").isNull()).isTrue();
    }

    @Test void statusCannotClaimWorkOrRefreshPresenceAndStopKeepsTheGrant() throws Exception {
        var tenant = post("/api/teamops/tenants", new TeamOrgService.CreateTenant("设备", "presence", true)).get("id").asString();
        var path = "/api/teamops/" + tenant + "/devices";
        var code = post(path + "/pairing", Map.of("confirmed", true)).get("code").asString();
        var secret = Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));
        var paired = post("/device/teamops/pair", new TeamDevices.Enrol(code, "工作电脑", secret,
                List.of("LIST", "IMPORT"), List.of(), "CLI"));
        var id = paired.get("deviceId").asString();
        var auth = "Bearer " + id + "." + secret;
        devicePost("status", null, "{}", 401);
        devicePost("status", auth + "x", "{}", 401);
        var target="{\"target\":\"windows-amd64\"}";
        devicePost("update",null,target,401);
        devicePost("update",auth,target,401);
        assertThat(devicePost("status", auth, "{}", 200)).isEqualTo(json.readTree("{\"state\":\"PENDING\"}"));
        post(path + "/" + id + "/approve", Map.of("confirmed", true, "fingerprint", paired.get("fingerprint")));
        var job = post(path + "/" + id + "/jobs", Map.of("requestId", "presence-list", "confirmed", true,
                "kind", "LIST", "date", "2026-12-14")).get("id");
        devicePost("claim", auth, "{\"mode\":\"STOPPED\"}", 400);
        devicePost("claim", auth, "{\"mode\":\"LOGIN\",\"actor\":\"other\"}", 400);
        devicePost("claim", auth, "{\"mode\":\"STOPPED\",\"mode\":\"LOGIN\"}", 400);
        devicePost("status", auth, "{\"mode\":\"LOGIN\"}", 400);
        assertThat(devicePost("status", auth, "{}", 200)).isEqualTo(json.readTree("{\"state\":\"ACTIVE\"}"));
        assertThat(devicePost("update",auth,target,200).isEmpty()).isTrue();
        devicePost("update",auth,"{\"target\":\"windows-amd64\",\"url\":\"external\"}",401);
        var download=download(auth,offer(auth,"1").get("sha256").asString());
        assertThat(client.send(download,HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(409);
        assertThat(client.send(HttpRequest.newBuilder(download,(k,v)->true).header("Cookie","session=x").build(),
                HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        var before = panel(path);
        assertThat(before.at("/devices/0/lastSeenAt").isNull()).isTrue();
        assertThat(before.at("/jobs/0/state").asString()).isEqualTo("QUEUED");
        assertThat(devicePost("claim", auth, "{\"mode\":\"LOGIN\"}", 200).at("/job/id")).isEqualTo(job);
        var running = panel(path).at("/devices/0");
        assertThat(running.get("online").asBoolean()).isTrue();
        assertThat(running.get("runtimeMode").asString()).isEqualTo("LOGIN");
        devicePost("status", auth, "{}", 200);
        assertThat(panel(path).at("/devices/0")).isEqualTo(running);
        devicePost("status", auth, "{\"mode\":\"STOPPED\"}", 200);
        var stopped = panel(path);
        assertThat(stopped.at("/devices/0/online").asBoolean()).isFalse();
        assertThat(stopped.at("/devices/0/runtimeMode").isNull()).isTrue();
        assertThat(stopped.at("/devices/0/lastSeenAt")).isEqualTo(running.get("lastSeenAt"));
        assertThat(stopped.at("/jobs/0/state").asString()).isEqualTo("RUNNING");
        assertThat(devicePost("claim", auth, "{}", 200).get("job").isNull()).isTrue();
        assertThat(panel(path).at("/devices/0/runtimeMode").asString()).isEqualTo("MANUAL");
        post(path + "/" + id + "/revoke", Map.of("confirmed", true));
        devicePost("status", auth, "{}", 401);
        devicePost("update",auth,target,401);
    }

    @Test void webBindingsUseOnlyMetadataFromTheApprovedDevice() throws Exception {
        var tenant=post("/api/teamops/tenants",new TeamOrgService.CreateTenant("会议","bind-team",true)).get("id").asString();
        var base="/api/teamops/"+tenant;
        var project=post(base+"/projects",new TeamOrgService.EditProject("","周会项目","","default","例会",
                "ACTIVE",List.of(),null,null,List.of(),0,0,"bind-project",true)).get("id").asString();
        var path=base+"/devices";
        assertThat(panel(path).has("bindings")).isFalse();
        var code=post(path+"/pairing",Map.of("confirmed",true)).get("code").asString();
        var secret=Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));
        var paired=post("/device/teamops/pair",new TeamDevices.Enrol(code,"个人电脑",secret,List.of("LIST","IMPORT"),List.of(),"CLI"));
        var device=paired.get("deviceId").asString();
        String auth="Bearer "+device+"."+secret, url=path+"/"+device;
        post(url+"/approve",Map.of("confirmed",true,"fingerprint",paired.get("fingerprint")));
        var job=post(url+"/jobs",Map.of("requestId","weekly-list","confirmed",true,
                "kind","LIST","date","2026-12-14")).get("id");
        var lease=devicePost("claim",auth,"{}",200).at("/job/lease");
        var row=Map.of("id","w1","title","周会","heldAt","2026-12-14T08:00:00Z","seriesId","s1");
        devicePost("receipt",auth,json.writeValueAsString(Map.of("id",job,"lease",lease,"outcome","SUCCESS",
                "result",Map.of("meetings",List.of(row)))),200);
        var binding=post(url+"/bindings",Map.of("requestId","weekly-bind","confirmed",true,
                "listJobId",job,"meetingId","w1","scope","SERIES","projectId",project,"unitId","")).get("id");
        var panel=panel(path);
        assertThat(panel.at("/bindings/0/id")).isEqualTo(binding);
        assertThat(panel.at("/bindings/0/projectId").asString()).isEqualTo(project);
        assertThat(panel.at("/bindings/0/title").asString()).isEqualTo("周会");
        assertThat(panel.at("/jobs/0/meetings/0/seriesBindingId")).isEqualTo(binding);
        assertThat(panel.at("/jobs/0/meetings/0/bindingId")).isEqualTo(binding);
        post(url+"/bindings/"+binding.asString()+"/remove",Map.of("requestId","weekly-remove","confirmed",true));
        assertThat(panel(path).at("/jobs/0/meetings/0")).isEqualTo(json.valueToTree(row));
    }

    private URI wake() { return URI.create("wss://127.0.0.1:" + port + "/device/teamops/wake"); }

    private void denied(WebSocket.Builder builder, URI uri, int status) {
        var failure = assertThrows(ExecutionException.class,
                () -> builder.buildAsync(uri, new Listener()).get(5, SECONDS));
        assertThat(failure.getCause()).isInstanceOfSatisfying(WebSocketHandshakeException.class,
                ex -> assertThat(ex.getResponse().statusCode()).isEqualTo(status));
    }

    private WebSocket open(String auth, Listener listener) throws Exception {
        var socket = client.newWebSocketBuilder().header("Authorization", auth).buildAsync(wake(), listener).get(5, SECONDS);
        socket.sendPing(ByteBuffer.wrap(new byte[]{1})).get(5, SECONDS);
        listener.pong.get(5, SECONDS); // The server has installed the channel before we trigger a wake.
        return socket;
    }

    @Test void onlyAuthenticatedDevicesReceiveCommittedWakeAndRevocationDisconnects() throws Exception {
        var tenant = post("/api/teamops/tenants", new TeamOrgService.CreateTenant("测试", "socket", true)).get("id").asString();
        var path = "/api/teamops/" + tenant + "/devices";
        var code = post(path + "/pairing", Map.of("confirmed", true)).get("code").asString();
        var secret = Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));
        var paired = post("/device/teamops/pair", new TeamDevices.Enrol(code, "测试设备", secret,
                List.of("LIST", "IMPORT"), List.of(), "CLI"));
        var id = paired.get("deviceId").asString();
        var fingerprint = paired.get("fingerprint").asString();
        var auth = "Bearer " + id + "." + secret;
        denied(client.newWebSocketBuilder().header("Cookie", AuthController.COOKIE_NAME + "=" + tokens.issue("default")), wake(), 401);
        denied(client.newWebSocketBuilder().header("Authorization", "Bearer " + id + "." + "A".repeat(43)), wake(), 401);
        denied(client.newWebSocketBuilder().header("Authorization", auth).header("Origin", "https://127.0.0.1:" + port), wake(), 403);
        denied(client.newWebSocketBuilder().header("Authorization", auth), URI.create(wake() + "?token=ignored"), 403);

        var listener = new Listener();
        open(auth, listener);
        try (var actor = ActorContext.bind("default")) {
            transactions.executeWithoutResult(tx -> {
                devices.approve(tenant, id, fingerprint);
                tx.setRollbackOnly();
            });
        }
        assertThat(listener.events.poll(250, TimeUnit.MILLISECONDS)).isNull();
        post(path + "/" + id + "/approve", Map.of("confirmed", true, "fingerprint", fingerprint));
        assertThat(listener.events.poll(5, SECONDS)).isEqualTo("wake");

        var replacement = new Listener();
        var second = open(auth, replacement);
        assertThat(listener.events.poll(5, SECONDS)).isEqualTo(1008);
        post(path + "/" + id + "/jobs", Map.of("requestId", "socket-list", "confirmed", true,
                "kind", "LIST", "date", "2026-12-14"));
        assertThat(replacement.events.poll(5, SECONDS)).isEqualTo("wake");
        second.sendText("wake", true).get(5, SECONDS);
        assertThat(replacement.events.poll(5, SECONDS)).isEqualTo(1008);
        var binary = new Listener();
        open(auth, binary).sendBinary(ByteBuffer.wrap(new byte[]{1}), true).get(5, SECONDS);
        assertThat(binary.events.poll(5, SECONDS)).isEqualTo(1008);
        var active = new Listener();
        open(auth, active);
        post(path + "/" + id + "/revoke", Map.of("confirmed", true));
        assertThat(active.events.poll(5, SECONDS)).isEqualTo(1008);
        denied(client.newWebSocketBuilder().header("Authorization", auth), wake(), 401);
    }

    private static class Listener implements WebSocket.Listener {
        final BlockingQueue<Object> events = new LinkedBlockingQueue<>();
        final CompletableFuture<Void> pong = new CompletableFuture<>();
        @Override public void onOpen(WebSocket socket) { socket.request(Long.MAX_VALUE); }
        @Override public CompletionStage<?> onPong(WebSocket socket, ByteBuffer data) {
            pong.complete(null);
            return null;
        }
        @Override public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            events.add(data.toString());
            return null;
        }
        @Override public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
            events.add(status);
            return null;
        }
    }
}
