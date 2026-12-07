package com.finflow.studio.assistant;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
class ArtifactRepairPatchTest {
    private final ObjectMapper json=new ObjectMapper();
    @Test void onlyChangesSpecifiedAnchors() {
        String original="# Title\nCorrect rule\nIncorrect sequence\nStable ID G-01\n";
        assertEquals("# Title\nCorrect rule\nSequence pending confirmation\nStable ID G-01\n",
            ArtifactQualityGate.applyAnchoredRepairs(original,"{\"edits\":[{\"old\":\"Incorrect sequence\",\"replacement\":\"Sequence pending confirmation\"}]}",json));
    }
    @Test void noOpIsAValidPreservedVersionNotAProtocolFailure() {
        assertEquals("Stable", ArtifactQualityGate.applyAnchoredRepairs("Stable","{\"edits\":[{\"old\":\"Stable\",\"replacement\":\"Stable\"}]}",json));
    }
    @Test void ambiguousOrInvalidAnchorsFailClosed() {
        assertThrows(IllegalArgumentException.class,()->ArtifactQualityGate.applyAnchoredRepairs("A A B","{\"edits\":[{\"old\":\"A\",\"replacement\":\"X\"}]}",json));
        assertThrows(IllegalArgumentException.class,()->ArtifactQualityGate.applyAnchoredRepairs("A B","{\"edits\":[{\"old\":\"A B\",\"replacement\":\"X\"},{\"old\":\"B\",\"replacement\":\"Y\"}]}",json));
    }
}
