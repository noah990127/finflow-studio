package com.finflow.studio.auth;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/** Bound failed and in-flight requests even when many employees share an ingress address. */
@Component
public class LoginThrottle {
    private static final class Window {
        final long start;
        int attempts;

        Window(long start) { this.start = start; }
    }

    private final Map<String, Window> windows = new HashMap<>();

    public final class Attempt {
        private final Window[] reservations;
        private boolean completed;

        private Attempt(Window... reservations) {
            this.reservations = reservations;
            for (var window : reservations) window.attempts++;
        }

        // Refund exactly this successful request. A late completion never affects
        // another request or a newer time window under the same key.
        public void success() {
            synchronized (LoginThrottle.this) {
                if (completed) return;
                completed = true;
                for (var window : reservations) window.attempts--;
            }
        }
    }

    public synchronized Attempt check(String address, String username) {
        long now = Instant.now().getEpochSecond();
        windows.entrySet().removeIf(e -> now - e.getValue().start >= 600 || e.getValue().attempts == 0);
        return new Attempt(window("global", now, 120, 60),
                window("ip:" + address, now, 120, 600),
                window("user:" + username, now, 10, 600));
    }

    private Window window(String key, long now, int maximum, int seconds) {
        var window = windows.get(key);
        if (window == null || now - window.start >= seconds) {
            if (window == null && windows.size() >= 10000) throw limited();
            window = new Window(now);
            windows.put(key, window);
        }
        if (window.attempts >= maximum) throw limited();
        return window;
    }

    private RateLimitException limited() {
        return new RateLimitException("登录尝试较多，请稍后再试");
    }
}
