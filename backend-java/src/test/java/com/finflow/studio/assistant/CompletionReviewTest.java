package com.finflow.studio.assistant;

import com.finflow.studio.assistant.AssistantModels.PlanStep;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class CompletionReviewTest {
    @Test void initialBusinessExecutionMustNotEnterFixedModelEngine() {
        for(var goal:List.of("根据当前项目资料生成三个Markdown报告","执行采购业务建模并固定工序","继续","先生成报告，不要重新执行"))
            assertThat(AssistantExecutionService.isExplicitFixedExecutionRequest(goal)).isFalse();
        for(var goal:List.of("重跑","重新执行固定工序","再次执行","运行固定工序","再跑一次"))
            assertThat(AssistantExecutionService.isExplicitFixedExecutionRequest(goal)).isTrue();
        assertThat(AssistantExecutionService.allowedDuringFinalization("work.update","READ")).isFalse();
        assertThat(AssistantExecutionService.allowedDuringFinalization("work.publish_implementation","WRITE")).isTrue();
    }

    @Test void onlyExplicitShortRecoveryRequestsTriggerDeterministicRecovery() {
        for(var goal:List.of("继续","继续执行。","恢复执行","继续核对","核对上次结果"))
            assertThat(AssistantExecutionService.isExplicitBrowserContinuation(goal)).isTrue();
        for(var goal:List.of("不要继续","继续发送邮件","只整理历史","停止","继续生成报告","核对并发送"))
            assertThat(AssistantExecutionService.isExplicitBrowserContinuation(goal)).isFalse();
    }

    @Test void waitingQuestionIsNotHiddenByHistoricalStaleStage() {
        var stale = new AgentWorkService.Stage("quote", "查询", "STALE", "待核对历史执行", "", List.of(), List.of());
        var waiting = new AgentWorkService.Stage("confirm", "确认", "WAITING_INPUT", "", "仅固化还是重新执行？", List.of(), List.of());
        assertThat(AssistantExecutionService.completionBlocker(List.of(stale, waiting))).isEmpty();
        assertThat(AssistantExecutionService.completionBlocker(List.of(stale))).contains(stale);
    }

    private PlanStep step(String tool, String mode, String status) {
        return new PlanStep(tool, 1, tool, mode, tool, "", Map.of(), null, false, status);
    }

    @Test void historicalReadsIgnoreCoordinatorButNeverClaimExecution() {
        assertThat(AssistantExecutionService.isReadOnlyReview(List.of(
                step("agent.execute", "WRITE", "SUCCEEDED"),
                step("resource.read", "READ", "SUCCEEDED")), Map.of())).isTrue();
    }

    @Test void emptyFailedAndWriteOperationsAreNotReviews() {
        assertThat(AssistantExecutionService.isReadOnlyReview(List.of(), Map.of())).isFalse();
        assertThat(AssistantExecutionService.isReadOnlyReview(List.of(step("resource.read", "READ", "FAILED")), Map.of())).isFalse();
        assertThat(AssistantExecutionService.isReadOnlyReview(List.of(step("resource.create", "WRITE", "SUCCEEDED")), Map.of())).isFalse();
    }

    @Test void publishedExecutedAndDelegatedWorkKeepCompletionChecks() {
        for (var key : List.of("fixedImplementationId", "fixedRunId", "browserAgentTask")) {
            assertThat(AssistantExecutionService.isReadOnlyReview(
                    List.of(step("resource.read", "READ", "SUCCEEDED")), Map.of(key, "id"))).isFalse();
        }
    }
    @Test void archiveOnlyIntentNeverMatchesMixedBusinessOrRepairRequests() {
        for (var goal : List.of("固化工序", "固定工序。", "仅固化工序", "检查固定工序", "请帮我固化当前工序一下"))
            assertThat(AssistantExecutionService.isImplementationOnlyRequest(goal)).isTrue();
        for (var goal : List.of("固化工序并执行", "重新执行固定工序", "重新固化工序", "修复固化工序", "根据资料生成采购报告并固化工序"))
            assertThat(AssistantExecutionService.isImplementationOnlyRequest(goal)).isFalse();
    }
}
