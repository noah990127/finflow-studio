package com.finflow.studio.teamops;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** Providers must support at least 24 hours of idempotent replay for the same key and payload. */
public interface TeamNoticeMailProvider {
    record Message(String from, String to, String subject, String text) {}
    record Result(String state, String code, String providerId) {}

    Result send(String key, Message message) throws IOException, InterruptedException;

    /** Resend's HTTPS adapter. A 2xx with a provider ID means accepted, not delivered. */
    class Resend implements TeamNoticeMailProvider {
        private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        private final String token;
        private final JsonMapper json;
        private final URI endpoint;

        public Resend(String token, JsonMapper json) {
            this(token, json, URI.create("https://api.resend.com/emails"));
        }

        Resend(String token, JsonMapper json, URI endpoint) {
            this.token = token;
            this.json = json;
            this.endpoint = endpoint;
        }

        @Override
        public Result send(String key, Message message) throws IOException, InterruptedException {
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + token)
                    .header("Idempotency-Key", key)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of(
                            "from", message.from(), "to", new String[]{message.to()},
                            "subject", message.subject(), "text", message.text())))).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            String code = "HTTP_" + status;
            if (status >= 200 && status < 300) {
                var id = json.readTree(response.body()).path("id").asString("");
                if (id.matches("[a-zA-Z0-9_-]{1,128}")) return new Result("ACCEPTED", code, id);
                return new Result("RETRY", "MISSING_ID", "");
            }
            boolean transientFailure = status >= 500 || status == 408 || status == 429 || status == 409;
            return new Result(transientFailure ? "RETRY" : "FAILED", code, "");
        }
    }
}
