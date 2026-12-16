package com.finflow.studio.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

/** Browser-bound, single-use OpenID Connect code flow. IdP credentials never reach the SPA. */
@RestController
@RequestMapping("/api/auth/sso")
public class OidcController {
    private static final String COOKIE="__Host-STUDIO_OIDC";
    private static final SecureRandom RANDOM=new SecureRandom();
    private final OidcProvider provider;
    private final OidcAccounts accounts;
    private final JdbcTemplate db;

    public OidcController(OidcAccounts accounts, JdbcTemplate db,
                          @Value("${finflow.auth.sso-file:}") String file,
                          @Value("${finflow.auth.sso-identities-file:${FINFLOW_AUTH_SSO_IDENTITIES_FILE:}}") String identitiesFile,
                          @Value("${finflow.auth.enabled:true}") boolean enabled,
                          @Value("${finflow.auth.secure-cookie:false}") boolean secure,
                          @Value("${finflow.auth.jwt-secret}") String signingKey,
                          @Value("${finflow.auth.default-username:default}") String bootstrap,
                          @Value("${finflow.auth.default-password:}") String adminPassword) {
        this.accounts=accounts;
        this.db=db;
        // A missing issuer config must not turn a roster deployment into a local-only installation
        // or trigger deprovisioning of all existing enterprise users.
        if (file.isBlank() && !identitiesFile.isEmpty())
            throw new IllegalStateException("外部账号映射要求同时配置公司登录文件");
        if (!file.isBlank() && (!enabled || !secure || signingKey.strip().length()<48
                || signingKey.toLowerCase(java.util.Locale.ROOT).contains("change")
                || adminPassword.strip().length()<12 || adminPassword.contains("CHANGE_ME")))
            throw new IllegalStateException("公司登录要求启用认证、安全 Cookie、强会话密钥及独立的管理密码");
        this.provider=file.isBlank() ? null : OidcProvider.load(file,identitiesFile,bootstrap);
        accounts.reconcile(provider);
    }

    @GetMapping("/status")
    Map<String,Boolean> status(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");
        return Map.of("enabled",provider!=null);
    }

    private static String random() {
        var bytes=new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String browser(String value, int age) {
        return ResponseCookie.from(COOKIE,value).httpOnly(true).secure(true).sameSite("Lax")
                .path("/").maxAge(age).build().toString();
    }

    @PostMapping(value="/start", headers="X-Studio-Login=1")
    Map<String,String> start(HttpServletResponse response) {
        if (provider==null) throw new SecurityException("公司登录未配置");
        String state=random(), secret=random();
        Instant now=Instant.now();
        db.update("delete from auth_oidc_challenge where expires_at<=?",Timestamp.from(now));
        if (db.queryForObject("select count(*) from auth_oidc_challenge",Long.class)>=5000)
            throw new RateLimitException("登录请求较多，请稍后重试");
        db.update("insert into auth_oidc_challenge(digest,expires_at) values(?,?)",
                OidcProvider.sha(state+"/"+secret),Timestamp.from(now.plusSeconds(300)));
        response.addHeader(HttpHeaders.SET_COOKIE,browser(secret,300));
        response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");
        return Map.of("url",provider.authorization(state,secret));
    }

    private static String param(HttpServletRequest request, String key) {
        var values=request.getParameterValues(key);
        if (values==null || values.length!=1 || values[0].isBlank()) throw new SecurityException();
        return values[0];
    }

    // Consume before the network call, in its own committed statement, even if the IdP later fails.
    private String redeem(HttpServletRequest request) throws Exception {
        if (provider==null || request.getCookies()==null) throw new SecurityException();
        var cookies=Arrays.stream(request.getCookies()).filter(c->COOKIE.equals(c.getName())).toList();
        if (cookies.size()!=1) throw new SecurityException();
        String state=param(request,"state"), secret=cookies.getFirst().getValue();
        if (!state.matches("[A-Za-z0-9_-]{43}") || !secret.matches("[A-Za-z0-9_-]{43}")
                || db.update("delete from auth_oidc_challenge where digest=? and expires_at>?",
                    OidcProvider.sha(state+"/"+secret),Timestamp.from(Instant.now()))!=1) throw new SecurityException();
        if (request.getParameter("error")!=null || (request.getParameter("iss")!=null
                && !provider.issuerMatches(param(request,"iss")))) throw new SecurityException();
        String code=param(request,"code");
        if (code.length()>4096) throw new SecurityException();
        return accounts.issue(provider.exchange(code,secret));
    }

    @GetMapping("/callback")
    void callback(HttpServletRequest request,HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");
        response.setHeader("Referrer-Policy","no-referrer");
        response.setStatus(303);
        response.setHeader(HttpHeaders.LOCATION,"/#/sso-error");
        try {
            String token=redeem(request);
            response.addHeader(HttpHeaders.SET_COOKIE,browser("",0));
            response.addHeader(HttpHeaders.SET_COOKIE,ResponseCookie.from(AuthController.COOKIE_NAME,token)
                    .httpOnly(true).secure(true).sameSite("Lax").path("/").build().toString());
            response.setHeader(HttpHeaders.LOCATION,"/#/");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception rejected) {
            // No code, subject, ID token, provider diagnostics or URL is returned or logged.
        }
    }
}
