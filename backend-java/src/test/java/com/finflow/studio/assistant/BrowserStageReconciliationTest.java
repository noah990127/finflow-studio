package com.finflow.studio.assistant;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class BrowserStageReconciliationTest {
    AgentWorkService.Stage stage(String id, String status, List<AgentWorkService.ResourceRef> outputs) {
        return new AgentWorkService.Stage(id,id,status,"planned","",List.of(new AgentWorkService.ResourceRef("input",1)),outputs);
    }
    @Test void oldUnboundPlanBecomesOneRecordedExecutionAndKeepsInputs() {
        var original=List.of(stage("query","RUNNING",List.of()),stage("send","PENDING",List.of()),stage("freeze","PENDING",List.of()));
        var result=BrowserAgentService.reconcileStages(original,List.of("query","send","freeze"),"黄金通知");
        assertThat(result).hasSize(1);
        assertThat(result.getFirst().title()).isEqualTo("黄金通知");
        assertThat(result.getFirst().status()).isEqualTo("SUCCEEDED");
        assertThat(result.getFirst().inputs()).hasSize(1);
        assertThat(original).hasSize(3);
        assertThat(original.getFirst().status()).isEqualTo("RUNNING");
    }
    @Test void stalePlanAndIndependentResultsCannotBeMerged() {
        var pending=List.of(stage("query","RUNNING",List.of()),stage("send","PENDING",List.of()));
        assertThatThrownBy(()->BrowserAgentService.reconcileStages(pending,List.of("send","query"),"work")).hasMessageContaining("已变化");
        var completed=List.of(stage("query","SUCCEEDED",List.of()),stage("send","PENDING",List.of()));
        assertThatThrownBy(()->BrowserAgentService.reconcileStages(completed,List.of("query","send"),"work")).hasMessageContaining("独立执行结果");
        var outputs=List.of(stage("query","RUNNING",List.of(new AgentWorkService.ResourceRef("file",1))),stage("send","PENDING",List.of()));
        assertThatThrownBy(()->BrowserAgentService.reconcileStages(outputs,List.of("query","send"),"work")).hasMessageContaining("独立执行结果");
    }
}
