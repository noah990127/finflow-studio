package com.finflow.studio.teamops;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

/** The local assistant can relay a company assertion, but cannot nominate speakers or sign for them.
 * Ed25519 covers the ASCII first component (unpadded base64url of the exact UTF-8 JSON bytes).
 * Missing or untrusted provenance leaves the material in the host's private draft. */
@Component
final class TeamSeriesProof {
    record Proof(List<String> participants, List<Integer> lines, Map<Integer,String> speakers) {
        Proof(List<String> participants,List<Integer> lines) { this(participants,lines,Map.of()); }
    }

    private static final Set<String> FIELDS = Set.of("version","tenant","host","jobId","meetingId","seriesId",
            "heldAt","title","transcriptSha256","participants","verifiedHostLines");
    private static final Pattern WHEN = Pattern.compile(
            "\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d(?:\\.\\d{1,9})?(?:Z|[+-]\\d\\d:\\d\\d)");
    private static final Pattern USER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
    private static final ObjectReader READER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build().readerFor(JsonNode.class);
    private final PublicKey key;

    TeamSeriesProof(@Value("${finflow.teamops.series-public-key:}") String publicKey) {
        key = load(publicKey);
    }

    private static PublicKey load(String encoded) {
        if (encoded == null || encoded.isBlank() || encoded.length() > 128) return null;
        try {
            var der = Base64.getDecoder().decode(encoded.strip());
            var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
            return Arrays.equals(key.getEncoded(),der) ? key : null;
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            return null;
        }
    }

    boolean enabled() { return key != null; }

    private static byte[] decode(String value) {
        byte[] bytes = Base64.getUrlDecoder().decode(value);
        if (!Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(value))
            throw new IllegalArgumentException();
        return bytes;
    }

    private JsonNode authenticate(String token) throws GeneralSecurityException, CharacterCodingException {
        int dot = token.indexOf('.');
        // Exactly 64 signature bytes yield 86 unpadded base64url characters.
        if (dot < 1 || token.length() - dot != 87) return null;
        var encoded = token.substring(0,dot);
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(encoded.getBytes(US_ASCII));
        if (!verifier.verify(decode(token.substring(dot+1)))) return null;
        String payload = UTF_8.newDecoder().decode(ByteBuffer.wrap(decode(encoded))).toString();
        return READER.readTree(payload);
    }

    private static boolean matches(JsonNode node, String field, String expected) {
        return expected != null && !expected.isBlank() && node.path(field).isString()
                && expected.equals(node.get(field).stringValue());
    }

    Proof verify(String attestation, String tenant, String actor, String jobId, String meetingId, String seriesId,
                 Instant heldAt, String title, String text) {
        return verify(attestation,tenant,actor,jobId,meetingId,seriesId,heldAt,title,text,null);
    }

    // Keys are employee IDs at the enterprise endpoint, Studio logins in signed assertions.
    static Map<Integer,String> speakerLines(JsonNode groups,String text,Collection<Integer> hostLines,
                                             String host,Collection<String> participants) {
        if (groups==null || !groups.isObject() || groups.isEmpty() || groups.size()>1000 || hostLines==null) return null;
        var raw=text.replaceFirst("^\ufeff","").split("\\R",-1);
        var occupied=new HashSet<>(hostLines);
        var lines=new HashMap<Integer,String>();
        for (var speaker:groups.propertyNames()) {
            var numbers=groups.get(speaker);
            if (speaker.isBlank() || host.equals(speaker) || !participants.contains(speaker)
                    || !numbers.isArray() || numbers.isEmpty()) return null;
            for (var entry:numbers) {
                if (!entry.isInt()) return null;
                int n=entry.intValue();
                if (n<1 || n>raw.length || raw[n-1].isBlank() || !occupied.add(n) || occupied.size()>5000) return null;
                lines.put(n,speaker);
            }
        }
        return Map.copyOf(lines);
    }

    Proof verify(String attestation, String tenant, String actor, String jobId, String meetingId, String seriesId,
                 Instant heldAt, String title, String text,String project) {
        if (!enabled() || attestation == null || attestation.length() > 65_536
                || text == null || text.isBlank() || text.length() > 60_000 || !UTF_8.newEncoder().canEncode(text))
            return null;
        try {
            var node = authenticate(attestation);
            if (node==null || !node.isObject() || !node.path("version").isInt()) return null;
            int version=node.get("version").intValue();
            var fields=new HashSet<>(FIELDS);
            if (version==2) {
                if (!matches(node,"projectId",project)) return null;
                fields.addAll(Set.of("projectId","verifiedSpeakerLines"));
            } else if (version!=1) return null;
            if (!fields.equals(node.propertyNames())
                    || !matches(node,"tenant",tenant) || !matches(node,"host",actor)
                    || !matches(node,"jobId",jobId) || !matches(node,"meetingId",meetingId)
                    || !matches(node,"seriesId",seriesId) || !matches(node,"title",title)
                    || !matches(node,"transcriptSha256", TeamDevices.hash(text))) return null;
            var start = node.get("heldAt");
            if (!start.isString() || !WHEN.matcher(start.stringValue()).matches()
                    || !OffsetDateTime.parse(start.stringValue()).toInstant().equals(heldAt)) return null;
            var names = node.get("participants");
            var verified = node.get("verifiedHostLines");
            if (!names.isArray() || names.isEmpty() || names.size()>1000
                    || !verified.isArray() || (version==1 && verified.isEmpty()) || verified.size()>5000) return null;
            var people = new LinkedHashSet<String>();
            for (var name : names) {
                if (!name.isString() || !USER.matcher(name.stringValue()).matches()
                        || !people.add(name.stringValue())) return null;
            }
            var lines = new LinkedHashSet<Integer>();
            var raw = text.replaceFirst("^\ufeff","").split("\\R",-1);
            for (var line : verified) {
                if (!line.isInt()) return null;
                int n = line.intValue();
                if (n<1 || n>raw.length || raw[n-1].isBlank() || !lines.add(n)) return null;
            }
            if (version==1) return new Proof(List.copyOf(people),List.copyOf(lines));
            var speakers=speakerLines(node.get("verifiedSpeakerLines"),text,lines,actor,people);
            return speakers==null ? null : new Proof(List.copyOf(people),List.copyOf(lines),speakers);
        } catch (GeneralSecurityException | CharacterCodingException | RuntimeException invalid) {
            // Never echo invalid JSON, signature contents, provenance or transcript to logs or clients.
            return null;
        }
    }
}
