package com.finflow.studio.assistant;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
class BrowserBusinessAttemptTest {
    @Test void explicitFinalSubmissionOverridesUploadAndLegacyHistory() {
        assertEquals("NOT_STARTED", BrowserBusinessAttempt.submission(Map.of(
            "sourceSubmissionState","UNKNOWN","attachmentCheckpoint",Map.of("submissionState","NOT_DISPATCHED"))));
        assertEquals("UNKNOWN", BrowserBusinessAttempt.submission(Map.of(
            "sourceSubmissionState","NOT_STARTED","businessAttempt",Map.of("submissionState","UNKNOWN"))));
        assertEquals("VERIFIED", BrowserBusinessAttempt.submission(Map.of(
            "businessAttempt",Map.of("submissionState","VERIFIED"))));
        assertEquals("UNKNOWN", BrowserBusinessAttempt.submission(Map.of(
            "manualOutcome",Map.of("state","REVIEW_REQUIRED"),"businessAttempt",Map.of("submissionState","NOT_STARTED"))));
    }
}
