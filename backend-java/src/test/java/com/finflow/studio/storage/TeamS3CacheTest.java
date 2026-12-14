package com.finflow.studio.storage;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/** Test the AWS SDK's actual HTTP response and file handling against a loopback fixture. */
class TeamS3CacheTest {
    @Test void cachedObjectIsEvictedOnDeleteAndFailedGetLeavesNoTemporaryData(@TempDir Path cache) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var reads = new AtomicInteger();
        var source = "private content".getBytes(StandardCharsets.UTF_8);
        var object = cache.resolve("source");
        Files.write(object, source);
        server.createContext("/testbucket/meeting.wav", exchange -> {
            try (exchange) {
                if ("DELETE".equals(exchange.getRequestMethod())) {
                    Files.delete(object);
                    exchange.sendResponseHeaders(204, -1);
                } else if (Files.isRegularFile(object)) {
                    reads.incrementAndGet();
                    exchange.sendResponseHeaders(200, source.length);
                    Files.copy(object, exchange.getResponseBody());
                } else exchange.sendResponseHeaders(404, -1);
            }
        });
        server.start();
        try {
            var store = new S3BlobStore("testbucket","us-east-1","http://127.0.0.1:" + server.getAddress().getPort(),
                    "local-test", "local-test",true, cache.toString());
            String key = "s3://testbucket/meeting.wav";
            var local = store.materialize(key);
            assertThat(Files.readAllBytes(local)).isEqualTo(source);
            assertThat(store.materialize(key)).isEqualTo(local);
            assertThat(reads.get()).isOne();
            store.delete(key);
            assertThat(local).doesNotExist();
            assertThatThrownBy(() -> store.materialize(key)).isInstanceOf(IllegalStateException.class);
            assertThat(cache).isEmptyDirectory();
        } finally {
            server.stop(0);
        }
    }
}
