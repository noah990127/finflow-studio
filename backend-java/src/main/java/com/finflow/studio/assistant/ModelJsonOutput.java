package com.finflow.studio.assistant;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.regex.Pattern;

/** Validate the entire response before it can become a file or a downstream input. */
final class ModelJsonOutput {
    private static final Pattern FENCE = Pattern.compile("(?is)^```(?:json)?[ \\t]*\\R(.*)\\R[ \\t]*```$");
    static final class Invalid extends RuntimeException {
        Invalid(String reason) { super(reason); }
    }

    static JsonNode validate(ObjectMapper json, String content, List<FixedWorkDefinition.QualityCheck> required) {
        String text = content.strip();
        if (text.startsWith("\uFEFF")) text = text.substring(1).strip();
        var fenced = FENCE.matcher(text);
        if (fenced.matches()) text = fenced.group(1);
        JsonNode tree;
        try {
            tree = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(text);
        } catch (tools.jackson.core.JacksonException malformed) {
            // Parser excerpts may contain confidential source text. Keep only coordinates.
            var at = malformed.getLocation();
            throw new Invalid("JSON 语法错误、字段重复或包含多余内容" +
                    (at == null ? "" : "（第 " + at.getLineNr() + " 行，第 " + at.getColumnNr() + " 列）"));
        }
        if (tree == null || !tree.isObject() || tree.isEmpty()) throw new Invalid("需要一个非空 JSON 对象");
        for (var rule : required) {
            var value = tree.at(rule.path());
            if (value.isMissingNode() || value.isNull() || value.isString() && value.asString().isBlank())
                throw new Invalid("缺少必填字段或字段为空 " + rule.path());
        }
        return tree;
    }
}
