package com.finflow.studio.assistant;

import java.util.Map;
import java.util.Objects;

/** Recovery is determined by the durable business receipt, not the coordinator
 * turn, artifact existence or a model's description of its last action. */
final class BrowserBusinessAttempt {
    private BrowserBusinessAttempt() {}
    static String submission(Map<?,?> metadata) {
        if (metadata.get("manualOutcome") != null) return "UNKNOWN";
        if (metadata.get("businessAttempt") instanceof Map<?,?> attempt) {
            return switch (Objects.toString(attempt.get("submissionState"), "")) {
                case "NOT_STARTED", "DISPATCHED", "VERIFIED" -> attempt.get("submissionState").toString();
                default -> "UNKNOWN";
            };
        }
        if (metadata.get("attachmentCheckpoint") instanceof Map<?,?> checkpoint) {
            var state=Objects.toString(checkpoint.get("submissionState"), "");
            if (!state.isBlank()) return switch (state) {
                case "NOT_DISPATCHED" -> "NOT_STARTED";
                case "DISPATCHED" -> "DISPATCHED";
                case "BUSINESS_VERIFIED" -> "VERIFIED";
                default -> "UNKNOWN";
            };
        }
        var progress=metadata.get("executionProgress") instanceof Map<?,?> m?m:Map.of();
        return Objects.toString(metadata.containsKey("sourceSubmissionState")?metadata.get("sourceSubmissionState"):progress.get("submissionState"),"UNKNOWN");
    }
}
