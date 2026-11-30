package com.finflow.studio.auth;

import com.auth0.jwt.JWT;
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
    private final FixedAccountService accounts;
    private final long sessionHours;

    public SessionTokenService(FixedAccountService accounts, @Value("${finflow.auth.jwt-secret}") String secret,
                               @Value("${finflow.auth.session-hours:12}") long sessionHours) {
        this.accounts = accounts;
        this.algorithm = Algorithm.HMAC256(secret);
        this.sessionHours = sessionHours;
    }

    public String issue(String username) {
        var now = Instant.now();
        return JWT.create().withIssuer(ISSUER).withSubject(username)
                .withClaim("version", accounts.version(username)).withIssuedAt(Date.from(now)).withExpiresAt(Date.from(now.plus(sessionHours, ChronoUnit.HOURS)))
                .sign(algorithm);
    }

    public String verify(String token) {
        var decoded=JWT.require(algorithm).withIssuer(ISSUER).build().verify(token);
        var version=decoded.getClaim("version").asInt();
        if(accounts.version(decoded.getSubject())!=(version==null?0:version)) throw new SecurityException("登录状态已失效");
        return decoded.getSubject();
    }
}
