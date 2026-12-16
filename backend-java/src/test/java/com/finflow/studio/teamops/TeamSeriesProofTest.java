package com.finflow.studio.teamops;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.security.*;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class TeamSeriesProofTest {
    private static final String TEXT = "\ufeff会议纪要\r\n\r\n主持人：李四跟进接口联调。\r\n";
    private static final Instant HELD = Instant.parse("2026-11-04T02:00:00Z");
    private static final String PAYLOAD = """
            {"version":1,"tenant":"dept","host":"mgr","jobId":"job-1","meetingId":"m1",
             "seriesId":"s1","heldAt":"2026-11-04T10:00:00+08:00","title":"周会",
             "transcriptSha256":"%s","participants":["peer"],"verifiedHostLines":[3]}
            """.formatted(TeamDevices.hash(TEXT));
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static KeyPair pair;
    private static TeamSeriesProof verifier;

    @BeforeAll static void setup() throws Exception {
        pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        verifier = new TeamSeriesProof(Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()));
    }

    private String sign(String payload) throws Exception {
        var encoded = B64.encodeToString(payload.getBytes(UTF_8));
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(pair.getPrivate());
        signer.update(encoded.getBytes(US_ASCII));
        return encoded + "." + B64.encodeToString(signer.sign());
    }

    private TeamSeriesProof.Proof verify(TeamSeriesProof keys,String assertion) {
        return keys.verify(assertion,"dept","mgr","job-1","m1","s1",HELD,"周会",TEXT);
    }

    @Test void verifiedHostLineCountsBlankLinesAndPreservesTheExactTranscript() throws Exception {
        var assertion = sign(PAYLOAD);
        assertThat(verifier.enabled()).isTrue();
        assertThat(verify(verifier,assertion))
                .isEqualTo(new TeamSeriesProof.Proof(List.of("peer"),List.of(3)));
        assertThat(verifier.verify(assertion,"dept","mgr","job-1","m1","s1",HELD,"周会",TEXT.strip())).isNull();
    }

    @Test void speakerLinesAreProjectBoundDistinctAndAttested() throws Exception {
        String payload=PAYLOAD.replace("version\":1","version\":2")
                .replace("[3]","[],\"projectId\":\"p1\",\"verifiedSpeakerLines\":{\"peer\":[3]}");
        String assertion=sign(payload);
        assertThat(verifier.verify(assertion,"dept","mgr","job-1","m1","s1",HELD,"周会",TEXT,"p1").speakers())
                .containsExactly(java.util.Map.entry(3,"peer"));
        assertThat(verify(verifier,assertion)).isNull();
        assertThat(verifier.verify(assertion,"dept","mgr","job-1","m1","s1",HELD,"周会",TEXT,"other")).isNull();
        assertThat(verifier.verify(assertion,"dept","mgr","job-2","m1","s1",HELD,"周会",TEXT,"p1")).isNull();
        for (String bad:List.of(payload.replace("[]","[3]"),payload.replace("[3]","[3,3]"),
                payload.replace("[3]","[2]"),payload.replace("[3]","[true]"),
                payload.replace("[3]","[\"3\"]"),payload.replace("[3]","[]"),
                payload.replace("[3]","[3],\"peer\":[1]"),payload.replace("\"peer\":","\"absent\":"),
                payload.replace("\"peer\"","\"mgr\""),payload.replace("version\":2","version\":1"))) {
            assertThat(verifier.verify(sign(bad),"dept","mgr","job-1","m1","s1",HELD,"周会",TEXT,"p1")).isNull();
        }
    }

    @Test void freshlySignedChangesToScopeInstanceOrContentCannotReplay() throws Exception {
        for (String part : List.of("dept","mgr","job-1","m1","s1","周会","10:00:00", TeamDevices.hash(TEXT))) {
            assertThat(verify(verifier,sign(PAYLOAD.replace(part,"other")))).as(part).isNull();
        }
        assertThat(verify(verifier,sign(PAYLOAD.replace("10:00:00","10:00:01")))).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings={"[0]","[-1]","[2]","[4]","[5]","[2147483651]","[3,3]","[]","null",
            "[true]","[\"3\"]","[3.0]","[3e0]","[3,null]","3"})
    void invalidOrAmbiguousLineNumbersCannotAuthorizeDispatch(String lines) throws Exception {
        assertThat(verify(verifier,sign(PAYLOAD.replace("[3]",lines)))).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings={"[]","null","\"peer\"","[null]","[\"\"]","[42]","[\"peer\",\"peer\"]",
            "[\"peer \"]","[\"a/b\"]","[\"名字\"]"})
    void participantsAreDistinctAccountIdentifiers(String participants) throws Exception {
        assertThat(verify(verifier,sign(PAYLOAD.replace("[\"peer\"]",participants)))).isNull();
    }

    @Test void strictlyTypedEvenWhenSignedAndGlobalParserIsLenient() throws Exception {
        for (String prefix : List.of("\"unexpected\":1,", "\"host\":\"mgr\",", "\"host\":\"other\",",
                "\"verifiedHostLines\":[3],", "\"version\":1,", "/*comment*/")) {
            assertThat(verify(verifier,sign("{" + prefix + PAYLOAD.substring(1)))).isNull();
        }
        for (String version : List.of("null","true","1.0","1e0","\"1\"","2","2147483649")) {
            assertThat(verify(verifier,sign(PAYLOAD.replace("version\":1","version\":"+version)))).isNull();
        }
        assertThat(verify(verifier,sign(PAYLOAD + "{}"))).isNull();
        assertThat(verify(verifier,sign(PAYLOAD.replace("\"title\":\"周会\",","")))).isNull();
    }

    @Test void noFallbackOnMissingUnconfiguredOrTamperedEvidence() throws Exception {
        var assertion = sign(PAYLOAD);
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var otherKey = new TeamSeriesProof(Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
        assertThat(verify(otherKey,assertion)).isNull();
        assertThat(verify(verifier,null)).isNull();
        for (String missing : List.of("","invalid","AAAA",Base64.getEncoder().encodeToString(key.getPrivate().getEncoded()))) {
            var disabled = new TeamSeriesProof(missing);
            assertThat(disabled.enabled()).isFalse();
            assertThat(verify(disabled,assertion)).isNull();
        }
        var dot = assertion.indexOf('.');
        var changed = B64.encodeToString(PAYLOAD.replace("peer","former").getBytes(UTF_8)) + assertion.substring(dot);
        for (String malformed : List.of("", "x".repeat(65_537), ".","x.y", changed, assertion+"=",
                assertion.substring(0,dot)+"."+assertion.substring(dot), assertion.substring(0,dot+1)+"A".repeat(86))) {
            assertThat(verify(verifier,malformed)).isNull();
        }
    }
}
