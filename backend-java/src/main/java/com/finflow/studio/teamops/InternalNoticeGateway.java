package com.finflow.studio.teamops;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.NetUtil;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

/** The enterprise-owned adapter is a separate HTTPS service. Never load site code into Studio. */
final class InternalNoticeGateway implements TeamNoticeMailProvider {
    static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private static final Result BAD_RECEIPT = new Result("UNCERTAIN", "INVALID_RECEIPT", "");
    private final URI endpoint;
    private final WebClient client;

    static URI endpoint(String value) {
        URI uri = URI.create(value);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":")
                || !"/v1/notifications".equals(uri.getRawPath()) || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getHost().contains("%"))
            throw new IllegalArgumentException();
        var literal = NetUtil.createInetAddressFromIpAddressString(uri.getHost());
        if (literal != null && !isInternal(literal)) throw new IllegalArgumentException();
        return uri;
    }

    static boolean isInternal(InetAddress ip) {
        if (ip == null) return false;
        byte[] address = ip.getAddress();
        return ip.isLoopbackAddress() || (address.length == 4 && ip.isSiteLocalAddress())
                || (address.length == 16 && (address[0] & 0xfe) == 0xfc);
    }

    // Intercept every resolved socket at connect time. Checking the host only at startup
    // would allow a later address change to route the token and message to an external IP.
    private static final class PrivateAddressOnly extends ChannelOutboundHandlerAdapter {
        @Override public void connect(ChannelHandlerContext ctx, SocketAddress remote, SocketAddress local,
                                      ChannelPromise promise) {
            if (remote instanceof InetSocketAddress socket && isInternal(socket.getAddress())) {
                ctx.connect(remote, local, promise);
            } else {
                promise.tryFailure(new IOException("通知网关不在内网地址范围内"));
                ctx.close();
            }
        }
    }

    InternalNoticeGateway(URI endpoint, String token) {
        this(endpoint, token, HttpClient.newConnection().secure());
    }

    InternalNoticeGateway(URI endpoint, String token, HttpClient tlsClient) {
        this.endpoint = endpoint;
        var http = tlsClient.noProxy().followRedirect(false).disableRetry(true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5000)
                .doOnChannelInit((observer, channel, remote) ->
                        channel.pipeline().addFirst("privateMail", new PrivateAddressOnly()));
        this.client = WebClient.builder().clientConnector(new ReactorClientHttpConnector(http))
                .defaultHeaders(headers -> headers.setBearerAuth(token))
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(4096))
                .build();
    }

    @Override public Result send(String key, Message message) {
        var payload = Map.of("version", 1, "template", TeamNoticeMailer.TEMPLATE, "from", message.from(),
                "to", message.to(), "subject", message.subject(), "text", message.text());
        return client.post().uri(endpoint).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                .bodyValue(JSON.writeValueAsBytes(payload))
                .exchangeToMono(response -> receipt(key, response))
                .block(Duration.ofSeconds(15));
    }

    private static Mono<Result> receipt(String key, ClientResponse response) {
        int status = response.statusCode().value();
        String code = "HTTP_" + status;
        if (!response.statusCode().is2xxSuccessful()) {
            boolean retry = status >= 500 || status == 408 || status == 409 || status == 429;
            return Mono.just(new Result(retry ? "RETRY" : "FAILED", code, ""));
        }
        if (status != 200 && status != 202) return Mono.just(BAD_RECEIPT);
        try {
            var types = response.headers().header("Content-Type");
            if (types.size() != 1 || !MediaType.APPLICATION_JSON.equalsTypeAndSubtype(
                    MediaType.parseMediaType(types.getFirst()))) return Mono.just(BAD_RECEIPT);
        } catch (IllegalArgumentException invalidType) {
            return Mono.just(BAD_RECEIPT);
        }
        return response.bodyToMono(byte[].class).map(body -> {
            JsonNode node = JSON.readTree(body);
            if (!node.isObject() || !node.propertyNames().equals(Set.of("version", "id", "idempotencyKey"))
                    || !node.path("version").isInt() || node.path("version").intValue() != 1
                    || !key.equals(node.path("idempotencyKey").stringValue())) return BAD_RECEIPT;
            String id = node.path("id").stringValue();
            return id != null && id.matches("[A-Za-z0-9_-]{1,128}") ? new Result("ACCEPTED", code, id) : BAD_RECEIPT;
        }).defaultIfEmpty(BAD_RECEIPT).onErrorReturn(BAD_RECEIPT);
    }
}
