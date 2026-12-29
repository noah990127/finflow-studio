package com.finflow.studio.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;

@Component
public class AuthenticationFilter extends OncePerRequestFilter {
    private final SessionTokenService tokens;
    private final boolean enabled;

    public AuthenticationFilter(SessionTokenService tokens,
                                @Value("${finflow.auth.enabled:true}") boolean enabled) {
        this.tokens = tokens;
        this.enabled = enabled;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        var uri = request.getRequestURI();
        return !enabled || !uri.startsWith("/api/") || "OPTIONS".equals(request.getMethod()) || uri.startsWith("/actuator/")
                || uri.startsWith("/internal/") || uri.equals("/api/auth/login")
                || uri.equals("/api/auth/sso/status") || uri.equals("/api/auth/sso/start")
                || uri.equals("/api/auth/sso/callback")
                || uri.equals("/api/auth/accept-invite") || uri.equals("/api/auth/logout") || isOfficeCallback(uri) || isOfficeContent(uri);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var token = request.getCookies() == null ? null : Arrays.stream(request.getCookies())
                .filter(cookie -> AuthController.COOKIE_NAME.equals(cookie.getName()))
                .map(Cookie::getValue).findFirst().orElse(null);
        String actor;
        try {
            actor = token == null ? null : tokens.verify(token);
        } catch (org.springframework.dao.DataAccessException unavailable) {
            // Losing a database connection is not evidence that a user's session was revoked.
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            response.setHeader("Retry-After","2");
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":\"AUTH_UNAVAILABLE\",\"message\":\"暂时无法核对登录状态，请稍后重试\"}");
            return;
        } catch (com.auth0.jwt.exceptions.JWTVerificationException | SecurityException exception) {
            unauthorized(response);
            return;
        }
        // verify() has already checked the current session version on an enabled account.
        if (actor == null) {
            unauthorized(response);
            return;
        }
        try (var ignored = ActorContext.bind(actor)) {
            chain.doFilter(request, response);
        }
    }

    private boolean isOfficeCallback(String uri) {
        return uri.matches("/api/office/(files|deliverables)/[^/]+/callback")
                || uri.matches("/api/office/collaboration/[0-9a-f-]{36}/callback");
    }

    private boolean isOfficeContent(String uri) {
        return uri.matches("/api/office/(files|deliverables)/[^/]+/content")
                || uri.matches("/api/office/collaboration/[0-9a-f-]{36}/content");
    }

    private void unauthorized(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"UNAUTHENTICATED\",\"message\":\"登录状态已失效，请重新登录\",\"timestamp\":\""
                + Instant.now() + "\"}");
    }
}
