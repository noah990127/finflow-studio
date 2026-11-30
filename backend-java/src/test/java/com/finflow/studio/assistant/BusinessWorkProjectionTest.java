package com.finflow.studio.assistant;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class BusinessWorkProjectionTest {
    @Test void legacyBusinessStagesWithoutGroupingFieldDeserializeAsUngrouped() {
        var mapper = new tools.jackson.databind.ObjectMapper();
        var legacy = "{\"id\":\"legacy\",\"title\":\"读取\",\"goal\":\"读取资料\",\"acceptance\":\"核对\",\"stepIds\":[\"extract\"],\"outcomes\":[{\"stepId\":\"extract\",\"role\":\"PRIMARY\"}]}";
        assertThat(mapper.readValue(legacy, FixedWorkDefinition.BusinessStage.class).atomicBrowser()).isFalse();
        assertThat(mapper.readValue(legacy.substring(0, legacy.length() - 1) + ",\"atomicBrowser\":null}",
                FixedWorkDefinition.BusinessStage.class).atomicBrowser()).isFalse();
    }
    private FixedWorkDefinition definition(List<FixedWorkDefinition.BusinessStage> groups) {
        return new FixedWorkDefinition("任意业务", List.of(
                new FixedWorkDefinition.Step("extract", "读取", "TOOL", "{}", "raw.json", List.of()),
                new FixedWorkDefinition.Step("check", "核对", "PROMPT", "核对输入", "check.md", List.of(new FixedWorkDefinition.Input("data", null, "extract", null)))), Map.of(), groups);
    }
    private FixedWorkDefinition.BusinessStage group(List<String> ids, List<FixedWorkDefinition.Outcome> outcomes) {
        return new FixedWorkDefinition.BusinessStage("review", "核对业务结果", "得到可检查的结果", "检查差异与解释", ids, outcomes);
    }
    private FixedWorkDefinition valid() {
        return definition(List.of(group(List.of("extract", "check"), List.of(new FixedWorkDefinition.Outcome("check", "PRIMARY")))));
    }
    private List<FixedWorkService.StageResult> results(String status, boolean output) {
        var raw = new FixedWorkService.Bound("raw", 1, "raw.json", "FILE");
        return List.of(new FixedWorkService.StageResult("extract", "读取", "SUCCEEDED", List.of(), raw, ""),
                new FixedWorkService.StageResult("check", "核对", status, List.of(raw), output ? new FixedWorkService.Bound("result", 2, "result.md", "FILE") : null, ""));
    }
    @Test void groupsToolsAndHidesInternalInputsWithoutLosingTrace() {
        valid().validate();
        var stages = BusinessWorkProjection.project(valid(), results("SUCCEEDED", true));
        assertThat(stages).hasSize(1);
        assertThat(stages.getFirst().status()).isEqualTo("SUCCEEDED");
        assertThat(stages.getFirst().inputs()).isEmpty();
        assertThat(stages.getFirst().outputs()).extracting(AgentWorkService.ResourceRef::role).containsExactly("INTERNAL", "PRIMARY");
        assertThat(stages.getFirst().outputs().getLast().version()).isEqualTo(2);
    }
    @Test void missingPrimaryCannotBeComplete() {
        assertThat(BusinessWorkProjection.project(valid(), results("SUCCEEDED", false)).getFirst().status()).isEqualTo("FAILED");
        assertThat(BusinessWorkProjection.project(valid(), results("RUNNING", false)).getFirst().status()).isEqualTo("RUNNING");
        assertThat(BusinessWorkProjection.project(valid(), results("CANCELED", false)).getFirst().status()).isEqualTo("CANCELED");
    }
    @Test void rejectsMissingPrimaryAndIncompleteOrReorderedCoverage() {
        for (var ids : List.of(List.of("check"), List.of("check", "extract"), List.of("extract", "check", "check")))
            assertThatThrownBy(() -> definition(List.of(group(ids, List.of(new FixedWorkDefinition.Outcome("check", "PRIMARY"))))).validate()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> definition(List.of(group(List.of("extract", "check"), List.of(new FixedWorkDefinition.Outcome("check", "INTERNAL"))))).validate()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> definition(List.of(group(List.of("extract", "check"), List.of(new FixedWorkDefinition.Outcome("unknown", "PRIMARY"))))).validate()).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void legacyDefinitionsRemainUnchanged() {
        var legacy = definition(List.of()); legacy.validate();
        assertThat(BusinessWorkProjection.project(legacy, results("SUCCEEDED", true))).hasSize(2);
    }

    @Test void browserFilesReplaceExecutionNarrativeAndRetainEveryDeliverable() {
        var files = List.of(new FixedWorkService.Bound("list", 1, "list.md", "FILE"), new FixedWorkService.Bound("sheet", 1, "sheet.csv", "FILE"));
        var record = new FixedWorkService.Bound("log", 1, "execution.md", "FILE");
        var output = FixedWorkService.Bound.browserOutput(files, record);
        assertThat(output.resourceId()).isEqualTo("list");
        var stages = new ArrayList<>(results("SUCCEEDED", true));
        stages.set(1, new FixedWorkService.StageResult("check", "Collect", "SUCCEEDED", List.of(), output, ""));
        var business = BusinessWorkProjection.project(valid(), stages).getFirst();
        assertThat(business.outputs().stream().filter(o -> "PRIMARY".equals(o.role())).map(AgentWorkService.ResourceRef::resourceId)).containsExactly("list", "sheet");
        assertThat(business.outputs().stream().filter(o -> "log".equals(o.resourceId())).findFirst().orElseThrow().role()).isEqualTo("INTERNAL");
        var empty = FixedWorkService.Bound.browserOutput(List.of(), record);
        stages.set(1, new FixedWorkService.StageResult("check", "Collect", "SUCCEEDED", List.of(), empty, ""));
        assertThat(BusinessWorkProjection.project(valid(), stages).getFirst().outputs()).noneMatch(o -> "PRIMARY".equals(o.role()));
        assertThat(BusinessWorkProjection.project(definition(List.of()), stages).getLast().outputs()).isEmpty();
        var mapper = new tools.jackson.databind.ObjectMapper();
        assertThat(mapper.readValue(mapper.writeValueAsString(output), FixedWorkService.Bound.class)).isEqualTo(output);
        assertThat(mapper.readValue("{\"resourceId\":\"legacy\",\"version\":1,\"name\":\"report.md\",\"type\":\"FILE\"}", FixedWorkService.Bound.class).visibleOutputs()).hasSize(1);
    }
}
