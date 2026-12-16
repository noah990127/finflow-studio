package com.finflow.studio.teamops;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.netty.handler.ssl.SslContextBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import reactor.netty.http.client.HttpClient;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static com.finflow.studio.teamops.InternalNoticeGateway.*;
import static com.finflow.studio.teamops.TeamNoticeMailProvider.*;
import static org.assertj.core.api.Assertions.*;

class TeamNoticeGatewayTest {
    private static final String TOKEN = "a".repeat(47);
    private static final String KEY = "teamops/notice-1";
    private static final Message ALERT = new Message("studio@example.org", "user@example.org",
            "团队工作台有新消息", "请登录团队工作台查看未读通知。\nhttps://studio.example.org/#/team");

    @Test void invalidGatewayConfigurationsNeverFallBackOrLeakPolicy(@TempDir Path dir) throws Exception {
        var path = dir.resolve("policy.json");
        var valid = """
                {"provider":"internal-https","version":1,"endpoint":"https://mail.example.org/v1/notifications",
                 "apiKey":"%s","from":"studio@example.org","workspaceUrl":"https://studio.example.org/#/team",
                 "tenants":{"example":{"approvedSince":"2026-01-01T00:00:00Z","recipients":{"alice":"user@example.org"}}}}
                """.formatted(TOKEN);
        var providers = new StaticListableBeanFactory().getBeanProvider(TeamNoticeMailProvider.class);
        assertThatThrownBy(() -> new TeamNoticeMailer(null, null, JSON, "", providers, true))
                .isInstanceOf(IllegalStateException.class);
        var old = JSON.readTree(valid).asObject();
        old.remove("version");
        old.remove("provider");
        old.remove("endpoint");
        Files.writeString(path, JSON.writeValueAsString(old));
        assertThatThrownBy(() -> new TeamNoticeMailer(null, null, JSON, path.toString(), providers, true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("必须提供");
        Files.writeString(path, valid);
        new TeamNoticeMailer(null, null, JSON, path.toString(), providers, true);
        for (var invalid : List.of(valid.replace("\"version\":1", "\"version\":2"),
                valid.replace("\"version\":1", "\"version\":\"1\""),
                valid.replace("\"version\":1,", ""), valid.replace("internal-https", "resend"),
                valid.replace("\"provider\"", "\"gateway\""), valid.replace("apiKey", "apiKeys"),
                valid.replace(TOKEN,"a".repeat(31)), valid.replace("approvedSince","approvedAt"),
                valid.replace("\"example\":", "\"bad tenant\":"), valid.replace("\"alice\"", "\"a b\""),
                valid.replace("https://mail","http://mail"), valid.replace("/#/team","/?access=secret"),
                valid.replace("user@example.org","user@example.org\\nCc: another@example.org"),
                valid.replace("\"from\"", "\"version\":1,\"from\""),
                valid.replace("\"recipients\"", "\"extra\":1,\"recipients\""), valid + "{}")) {
            Files.writeString(path, invalid);
            assertThatThrownBy(() -> new TeamNoticeMailer(null, null, JSON, path.toString(), providers))
                    .isInstanceOf(IllegalStateException.class).hasNoCause().hasMessageNotContaining(TOKEN)
                    .hasMessageNotContaining("example.org").hasMessageNotContaining(path.toString());
        }
    }

    @Test void endpointsAreBoundToPrivateSocketsAndExactlyOnePath() throws Exception {
        for (var value : List.of("http://mail", "https://owner@mail", "https://mail:0", "https://mail:65536",
                "https://mail/other", "https://mail?", "https://mail#", "https://192.0.2.8", "https://[2001:db8::1]",
                "https://169.254.1.1", "https://0.0.0.0", "https://[::]")) {
            assertThatThrownBy(() -> endpoint(value + "/v1/notifications"))
                    .as(value).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(isInternal(null)).isFalse();
        for (String address : List.of("127.0.0.1", "::1", "192.168.1.3","172.16.0.2","10.0.0.1","fd00::1"))
            assertThat(isInternal(InetAddress.getByName(address))).as(address).isTrue();
        for (String address : List.of("0.0.0.0", "169.254.1.1", "192.0.2.8", "2001:db8::1", "fe80::1"))
            assertThat(isInternal(InetAddress.getByName(address))).as(address).isFalse();
    }

    @Test void realTlsRoundTripChecksReceiptKeyAndNeverFollowsRedirects(@TempDir Path dir) throws Exception {
        var store = dir.resolve("server.p12");
        var tool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        var process = new ProcessBuilder(tool.toString(), "-genkeypair", "-alias", "server", "-keyalg", "EC",
                "-dname", "CN=localhost", "-ext", "SAN=IP:127.0.0.1", "-validity", "1", "-storetype", "PKCS12",
                "-keystore", store.toString(), "-storepass", "changeit").inheritIO().start();
        assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        var keys = KeyStore.getInstance(store.toFile(), "changeit".toCharArray());
        var factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys,"changeit".toCharArray());
        var ssl = SSLContext.getInstance("TLS");
        ssl.init(factory.getKeyManagers(), null, null);
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keys);
        var clientContext = SslContextBuilder.forClient().trustManager(trust).build();
        var tls = HttpClient.newConnection().secure(spec -> spec.sslContext(clientContext));
        var server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(ssl));
        String origin = "https://127.0.0.1:" + server.getAddress().getPort();
        var requests = new CopyOnWriteArrayList<String>();
        String accepted = "{\"version\":1,\"id\":\"mail-42\",\"idempotencyKey\":\"" + KEY + "\"}";
        var replies = List.of("", accepted, "", accepted.replace(KEY,"wrong-key"), accepted + "{}",
                accepted.replace("\"version\"", "\"version\":1,\"version\""), accepted.replace("42","@"),
                " ".repeat(4500) + accepted, accepted.replace("1,", "2,"));
        int[] status = {503, 202, 307, 200, 200, 200, 200, 200, 200};
        server.createContext("/", exchange -> {
            try (exchange) {
                int index = requests.size();
                var headers = exchange.getRequestHeaders();
                requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                if (!"POST".equals(exchange.getRequestMethod())
                        || !"/v1/notifications".equals(exchange.getRequestURI().toString())
                        || !KEY.equals(headers.getFirst("Idempotency-Key"))
                        || !("Bearer " + TOKEN).equals(headers.getFirst("Authorization"))
                        || headers.getFirst("Cookie") != null || index >= status.length) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                if (status[index] == 307) exchange.getResponseHeaders().add("Location", origin + "/rejected");
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                var bytes = replies.get(index).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status[index], bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var gateway = new InternalNoticeGateway(endpoint(origin + "/v1/notifications"), TOKEN, tls);
            assertThat(gateway.send(KEY, ALERT)).isEqualTo(new Result("RETRY","HTTP_503",""));
            assertThat(gateway.send(KEY, ALERT)).isEqualTo(new Result("ACCEPTED","HTTP_202","mail-42"));
            assertThat(gateway.send(KEY, ALERT)).isEqualTo(new Result("FAILED","HTTP_307",""));
            for (int i=3; i<status.length; i++)
                assertThat(gateway.send(KEY, ALERT)).as("invalid receipt %d", i)
                        .isEqualTo(new Result("UNCERTAIN","INVALID_RECEIPT",""));
            assertThat(requests).hasSize(status.length).containsOnly(requests.getFirst());
            var body = JSON.readTree(requests.getFirst());
            assertThat(body.propertyNames()).isEqualTo(Set.of("version","template","from","to","subject","text"));
            assertThat(body.get("version").intValue()).isEqualTo(1);
            assertThat(body.get("template").stringValue()).isEqualTo("unread-v1");
            assertThat(body.get("to").stringValue()).isEqualTo(ALERT.to());
            assertThat(body.get("text").stringValue()).isEqualTo(ALERT.text());
        } finally {
            server.stop(0);
        }
    }
}
