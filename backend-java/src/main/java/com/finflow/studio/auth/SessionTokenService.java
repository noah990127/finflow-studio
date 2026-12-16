package com.finflow.studio.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.interfaces.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;

@Service
public class SessionTokenService {
    private static final String ISSUER = "finflow-studio";
    private final Algorithm algorithm;
    private final JWTVerifier verifier;
    private final FixedAccountService accounts;
    private final long sessionHours;

    public SessionTokenService(FixedAccountService accounts, @Value("${finflow.auth.jwt-secret}") String secret,
                               @Value("${finflow.auth.session-hours:12}") long sessionHours) {
        this.accounts = accounts;
        this.algorithm = Algorithm.HMAC256(secret);
        this.verifier = JWT.require(algorithm).withIssuer(ISSUER).build();
        this.sessionHours = sessionHours;
    }

    public String issue(String username) {
        return issueUntil(username, Instant.MAX);
    }

    String issueUntil(String username, Instant limit) {
        var now = Instant.now();
        var expiry = now.plus(sessionHours, ChronoUnit.HOURS);
        if (expiry.isAfter(limit)) expiry = limit;
        int version=accounts.version(username);
        if (version<0 || !expiry.isAfter(now)) throw new SecurityException("账号或登录状态已失效");
        return JWT.create().withIssuer(ISSUER).withSubject(username)
                .withClaim("version", version).withIssuedAt(Date.from(now)).withExpiresAt(Date.from(expiry))
                .sign(algorithm);
    }

    public String verify(String token) {
        var decoded=verifier.verify(token);
        var version=decoded.getClaim("version").asInt();
        if(version==null || version<0 || accounts.version(decoded.getSubject())!=version) throw new SecurityException("登录状态已失效");
        return decoded.getSubject();
    }
}
