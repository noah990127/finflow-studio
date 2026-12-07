package com.finflow.studio.assistant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class GenerationContinuationIntentTest {
 @Test void explicitPriorCheckpointUsesRecoveryRatherThanPlanning() {
    assertTrue(AssistantExecutionService.isGenerationContinuation("继续执行"));
    assertTrue(AssistantExecutionService.isGenerationContinuation("继续执行已保存的质量阶段断点，按原文复核三份成果；不要重新生成。"));
    assertFalse(AssistantExecutionService.isGenerationContinuation("继续执行上次断点，更换输入文档"));
    assertFalse(AssistantExecutionService.isGenerationContinuation("继续生成新的年度报告"));
 }
}
