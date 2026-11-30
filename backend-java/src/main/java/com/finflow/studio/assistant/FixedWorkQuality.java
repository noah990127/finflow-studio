package com.finflow.studio.assistant;

import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.deliverable.DeliverableService;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.util.*;

/** Deterministic checks on the exact saved output version, before downstream dispatch. */
@Service
public class FixedWorkQuality {
    public record Check(String stepId, String type, boolean passed, String message) { }
    public record Report(String status, List<Check> checks) { }
    private final KnowledgeService files;
    private final DeliverableService deliverables;
    private final ObjectMapper json;
    public FixedWorkQuality(KnowledgeService files, DeliverableService deliverables, ObjectMapper json) {
        this.files = files; this.deliverables = deliverables; this.json = json;
    }
    public List<Check> evaluate(FixedWorkDefinition definition, String step, FixedWorkService.Bound output) {
        var results = new ArrayList<Check>();
        for (var rule : definition.checks()) {
            if (!step.equals(rule.stepId())) continue;
            boolean passed = false;
            String message = "检查未通过";
            try {
                var path = "DELIVERABLE".equals(output.type()) ? deliverables.path(output.resourceId(), output.version()) : files.filePath(output.resourceId(), output.version());
                if ("NON_EMPTY".equals(rule.type())) passed = Files.size(path) > 0;
                else {
                    if (Files.size(path) > 2_000_000) throw new IllegalArgumentException("检查输入超过2MB");
                    var content = Files.readString(path);
                    if ("TEXT_CONTAINS".equals(rule.type())) passed = content.contains(rule.expected());
                    else {
                        var value = json.readTree(content).at(rule.path());
                        passed = !value.isMissingNode() && !value.isNull()
                                && (!value.isString() || !value.asString().isBlank());
                        if ("JSON_EQUALS".equals(rule.type())) passed = passed && value.equals(json.readTree(rule.expected()));
                    }
                }
                message = passed ? "检查通过" : rule.type() + "检查未通过" + (rule.path() == null ? "" : "：" + rule.path());
            } catch (Exception e) { message = "无法完成检查：" + Objects.toString(e.getMessage(), "读取失败"); }
            results.add(new Check(step, rule.type(), passed, message));
        }
        return results;
    }
    public Report report(FixedWorkDefinition definition, List<Check> checks) {
        String status = definition.checks().isEmpty() ? "NOT_CONFIGURED"
                : checks.stream().anyMatch(c -> !c.passed()) ? "FAILED"
                : checks.size() == definition.checks().size() ? "PASSED" : "PENDING";
        return new Report(status, List.copyOf(checks));
    }
}
