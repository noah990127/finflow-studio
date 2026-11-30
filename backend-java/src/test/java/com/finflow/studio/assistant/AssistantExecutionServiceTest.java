package com.finflow.studio.assistant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;
import java.util.Map;

class AssistantExecutionServiceTest {

    @Test void automaticFinalizationAllowsPublicationButRejectsBusinessExecution() {
        assertThat(AssistantExecutionService.allowedDuringFinalization("work.publish_implementation", "WRITE")).isTrue();
        assertThat(AssistantExecutionService.allowedDuringFinalization("work.implementation_status", "READ")).isTrue();
        for (var tool : java.util.List.of("browser.delegate", "work.execute_implementation", "workflow.run", "resource.delete"))
            assertThat(AssistantExecutionService.allowedDuringFinalization(tool, "WRITE")).isFalse();
    }
    @Test void finalizationPendingIsNotFailureAndCompletionRequiresPublishedDefinition() {
        assertThatThrownBy(() -> AssistantExecutionService.finalizationOutcome(Map.of("procedureState", "FINALIZING")))
                .hasMessageContaining("尚不能报告修复完成");
        assertThat(AssistantExecutionService.finalizationOutcome(Map.of("procedureState", "PUBLISHED",
                "savedProcedure", Map.of("definitionId", "fixed")))).contains("已整理并发布", "未验证重跑");
        assertThatThrownBy(() -> AssistantExecutionService.finalizationOutcome(Map.of("procedureState", "NEEDS_REVIEW",
                "procedureIssue", "缺少发送凭据"))).hasMessageContaining("缺少发送凭据");
        assertThatThrownBy(() -> AssistantExecutionService.finalizationOutcome(Map.of("procedureState", "READY",
                "savedProcedure", Map.of("scriptResourceId", "attachment")))).hasMessageContaining("尚未发布");
    }

    @Test
    void everyDiscoverableToolHasAnExecutionHandler() {
        assertThat(AssistantExecutionService.supportedTools())
                .containsExactlyInAnyOrderElementsOf(AssistantCapabilityRegistry.ids());
    }
}
