package com.finflow.studio.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;

/** One trusted IdP per installation. Never resolve keys or destinations from an inbound token. */
final class OidcProvider {
    record Identity(String username, String subject, boolean adoptExisting, String employeeId, String displayName) {
        Identity(String username,String subject,boolean adoptExisting) { this(username,subject,adoptExisting,null,null); }
    }
    record Config(String issuer, String clientId, String clientSecret, String authorizationEndpoint,
                  String tokenEndpoint, String redirectUri, String publicKey, List<Identity> identities) {}
    record Grant(String username, String identityHash, Instant expiresAt) {}
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(tools.jackson.databind.MapperFeature.ALLOW_COERCION_OF_SCALARS).build();
    private final Config config;
    private final Algorithm algorithm;
    private final HttpClient client;
    private final Map<String, Identity> users = new LinkedHashMap<>();

    private static final int FILE_LIMIT = 4 * 1024 * 1024;

    private static byte[] read(Path path) throws IOException {
        if (!Files.isRegularFile(path) || Files.size(path)>FILE_LIMIT) throw new IllegalArgumentException();
        try (var input=Files.newInputStream(path)) {
            var data=input.readNBytes(FILE_LIMIT+1);
            if (data.length>FILE_LIMIT) throw new IllegalArgumentException();
            return data;
        }
    }

    private static ObjectNode readObject(Path path) throws IOException {
        if (!path.isAbsolute()) throw new IllegalArgumentException();
        // Reject malformed UTF-8 rather than silently replacing bytes in identifiers.
        var text=UTF_8.newDecoder().decode(ByteBuffer.wrap(read(path))).toString();
        if (!(JSON.readTree(text) instanceof ObjectNode node)) throw new IllegalArgumentException();
        return node;
    }

    // Separate, operator-approved snapshot. Never select an IdP, credentials or endpoints from a roster.
    private static void attachIdentities(ObjectNode settings, ObjectNode roster) {
        var entries=roster.path("identities");
        if (settings.has("identities") || roster.size()!=4
                || !roster.path("version").isInt() || roster.path("version").intValue()!=1
                || !roster.path("issuer").isString() || !roster.get("issuer").equals(settings.get("issuer"))
                || !roster.path("clientId").isString() || !roster.get("clientId").equals(settings.get("clientId"))
                || !entries.isArray() || entries.isEmpty()) throw new IllegalArgumentException();
        for (var item : entries) {
            if (item.size()<3 || item.size()>5 || !item.path("subject").isString() || !item.path("username").isString()
                    || !item.path("adoptExisting").isBoolean()) throw new IllegalArgumentException();
        }
        settings.set("identities",entries);
    }

    static OidcProvider load(String file, String identitiesFile, String bootstrap) {
        try {
            var path=Path.of(file);
            if (identitiesFile.isEmpty())
                return new OidcProvider(JSON.readValue(read(path),Config.class),bootstrap);
            var settings=readObject(path);
            attachIdentities(settings,readObject(Path.of(identitiesFile)));
            return new OidcProvider(JSON.treeToValue(settings,Config.class), bootstrap);
        } catch (Exception invalid) {
            // Do not attach parser exceptions: a line excerpt could contain the OIDC client secret.
            throw new IllegalStateException("请检查公司登录文件、HTTPS 地址、签名公钥和账号映射"
                    + (identitiesFile.isEmpty() ? "" : "，外部名单须单独提供且与登录配置匹配"));
        }
    }

    private static URI endpoint(String value) {
        URI uri=URI.create(value);
        if (!"https".equals(uri.getScheme()) || uri.getHost()==null || uri.getRawUserInfo()!=null
                || uri.getRawFragment()!=null || uri.getRawQuery()!=null) throw new IllegalArgumentException();
        return uri;
    }

    OidcProvider(Config config, String bootstrap) throws Exception {
        this.config=config;
        endpoint(config.issuer());
        endpoint(config.authorizationEndpoint());
        endpoint(config.tokenEndpoint());
        if (!"/api/auth/sso/callback".equals(endpoint(config.redirectUri()).getRawPath())
                || config.clientId().isBlank() || config.clientSecret().isBlank()) throw new IllegalArgumentException();
        var names = new HashSet<String>();
        var numbers = new HashSet<String>();
        for (var user : config.identities()) {
            if (user.employeeId()!=null && (!user.employeeId().matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
                    || !numbers.add(user.employeeId()))) throw new IllegalArgumentException();
            if (user.displayName()!=null && (user.employeeId()==null || user.displayName().isBlank()
                    || user.displayName().length()>80 || user.displayName().chars().anyMatch(Character::isISOControl)))
                throw new IllegalArgumentException();
            if (!user.username().matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{2,63}") || user.subject().isBlank()
                    || !user.subject().matches("[!-~]{1,255}") || user.username().equalsIgnoreCase(bootstrap)
                    || user.username().equalsIgnoreCase("default") || !names.add(user.username().toLowerCase(Locale.ROOT))
                    || users.putIfAbsent(user.subject(),user)!=null) throw new IllegalArgumentException();
        }
        var spec = new X509EncodedKeySpec(Base64.getDecoder().decode(config.publicKey()));
        var key = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(spec);
        if (key.getModulus().bitLength()<2048) throw new IllegalArgumentException();
        algorithm=Algorithm.RSA256(key,null);
        client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    Collection<Identity> identities() { return users.values(); }
    String identityHash(Identity identity) { return sha(config.issuer()+"\n"+identity.subject()); }
    boolean issuerMatches(String value) { return config.issuer().equals(value); }
    static String sha(String input) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(input.getBytes(UTF_8)));
        } catch (java.security.GeneralSecurityException impossible) { throw new IllegalStateException(); }
    }
    private static String form(String input) { return URLEncoder.encode(input,UTF_8); }

    String authorization(String state, String secret) {
        return config.authorizationEndpoint()+"?response_type=code&scope=openid&client_id="+form(config.clientId())
                +"&redirect_uri="+form(config.redirectUri())+"&state="+state+"&nonce="+sha("nonce/"+secret)
                +"&code_challenge_method=S256&code_challenge="+sha(sha("verifier/"+secret));
    }

    Grant exchange(String code, String secret) throws Exception {
        String body = "grant_type=authorization_code&code="+form(code)+"&redirect_uri="+form(config.redirectUri())
                +"&code_verifier="+sha("verifier/"+secret);
        String basic=Base64.getEncoder().encodeToString((form(config.clientId())+":"+form(config.clientSecret())).getBytes(UTF_8));
        var request=HttpRequest.newBuilder(URI.create(config.tokenEndpoint())).timeout(Duration.ofSeconds(12))
                .header("Content-Type","application/x-www-form-urlencoded").header("Authorization","Basic "+basic)
                .header("Accept","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response=client.send(request,HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode()!=200 || response.body().length>131072) throw new SecurityException();
        var payload=JSON.readTree(response.body());
        if (payload.has("error") || !payload.path("id_token").isString()) throw new SecurityException();
        return verify(payload.get("id_token").stringValue(), secret);
    }

    Grant verify(String token, String secret) {
        var decoded=JWT.require(algorithm).withIssuer(config.issuer()).withAudience(config.clientId())
                .withClaim("nonce",sha("nonce/"+secret)).build().verify(token);
        // Reject ambiguous or malformed claims even when an IdP would coerce them to strings.
        var claims=JSON.readTree(Base64.getUrlDecoder().decode(decoded.getPayload()));
        var now=Instant.now();
        if (decoded.getAudience().size()!=1 || !claims.path("sub").isString()
                || (claims.has("azp") && !config.clientId().equals(claims.path("azp").asString()))
                || !claims.path("exp").isIntegralNumber() || !claims.path("iat").isIntegralNumber()
                || decoded.getIssuedAtAsInstant().isBefore(now.minusSeconds(300))
                || !decoded.getExpiresAtAsInstant().isAfter(now)) throw new SecurityException();
        var user=users.get(decoded.getSubject());
        if (user==null) throw new SecurityException();
        return new Grant(user.username(),identityHash(user),decoded.getExpiresAtAsInstant());
    }
}
