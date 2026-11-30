package com.finflow.studio.assistant;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
class BrowserFinalizationAwaiterTest {
 @Test void waitsForPublicationInsteadOfCompletingOnAcceptedRequest(){
  var polls=new AtomicInteger();
  var result=BrowserFinalizationAwaiter.await(()->polls.incrementAndGet()<3?Map.of("procedureState","FINALIZING"):Map.of("procedureState","PUBLISHED","savedProcedure",Map.of("definitionId","saved")),()->false,Duration.ofSeconds(1),Duration.ZERO);
  assertThat(polls.get()).isEqualTo(3);assertThat(AssistantExecutionService.finalizationOutcome(result)).contains("已整理并发布");
 }
 @Test void failureCancellationAndTimeoutNeverReportSuccess(){
  var result=BrowserFinalizationAwaiter.await(()->Map.of("procedureState","NEEDS_REVIEW","procedureIssue","缺少业务结果凭据"),()->false,Duration.ofSeconds(1),Duration.ZERO);
  assertThatThrownBy(()->AssistantExecutionService.finalizationOutcome(result)).hasMessageContaining("缺少业务结果凭据");
  assertThatThrownBy(()->BrowserFinalizationAwaiter.await(()->Map.of("procedureState","FINALIZING"),()->true,Duration.ofSeconds(1),Duration.ZERO)).hasMessageContaining("已停止");
  assertThatThrownBy(()->BrowserFinalizationAwaiter.await(()->Map.of("procedureState","FINALIZING"),()->false,Duration.ZERO,Duration.ZERO)).hasMessageContaining("暂不能报告修复成功");
 }
 @Test void originalUserConfirmationIsPreservedBeforeDelegation(){
  assertThat(BrowserAgentService.requiresExplicitConfirmation("发送前向我展示正文，获得确认后发送")).isTrue();
  assertThat(BrowserAgentService.requiresExplicitConfirmation("Ask for my confirmation before sending")).isTrue();
  assertThat(BrowserAgentService.requiresExplicitConfirmation("查询黄金价格并发送日报")).isFalse();
 }
}
