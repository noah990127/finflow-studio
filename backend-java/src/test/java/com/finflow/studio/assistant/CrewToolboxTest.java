package com.finflow.studio.assistant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.json.JsonMapper;
import java.util.Collections;

import static org.assertj.core.api.Assertions.*;

class CrewToolboxTest {
    private final CrewToolbox tools = new CrewToolbox(JsonMapper.builder().build());

    @Test void dailyExtractionPreservesEvidenceAndDoesNotAdvertiseToolExamplesToAWriter() {
        String weekly="写周报 · 仅起草，待本人核对\n用事实证明结果，区分已验收与自报进度。\n"
                +"表达偏好　\"避免计算\"\n本周已交付两份报告。请精简至一百字。";
        for(int step=0;step<4;step++) {
            assertThat(CrewToolbox.preferProse(step,weekly)).isTrue();
            assertThat(CrewToolbox.proseHint(step)).doesNotContain("<tool>","JSON");
        }
        for (var goal:java.util.List.of(weekly+"\n计算完成率","分析数据 · 仅起草，待本人核对","求 1 + 2","calculate total costs")) {
            assertThat(CrewToolbox.preferProse(0,goal)).isTrue();
            for (int step=1;step<4;step++) assertThat(CrewToolbox.preferProse(step,goal)).isFalse();
        }
        assertThat(tools.instructions()).contains("<tool>");
    }

    @Test void recognizeOnlyExplicitArithmeticWithMatchingUnits() {
        assertThat(tools.direct("计算 7 占 16 的百分比。").orElseThrow().result()).isEqualTo("43.75%");
        assertThat(tools.direct("说明完成比例，已完成 7 项，总共 16 项。").orElseThrow().result()).isEqualTo("43.75%");
        assertThat(tools.direct("计算 2026-01-01 到 2026-01-25 之间的相隔天数并说明含义。")
                .orElseThrow().result()).isEqualTo("24 天（含起日，不含止日）");
        assertThat(tools.direct("说明完成比例，已完成 7 项，总共 16 份。")).isEmpty();
        assertThat(tools.direct("计算 7 占 16 的百分比，再讨论风险。")).isEmpty();
        assertThatThrownBy(() -> tools.direct("计算7占0的百分比")).isInstanceOf(IllegalArgumentException.class);
    }

    private static String tag(String body) {
        return "<tool>" + body + "</tool>";
    }

    private static String request(String op, String values) {
        return tag("{\"op\":\"" + op + "\",\"values\":[" + values + "]}");
    }

    private static void rejected(CrewToolbox tools, String input) {
        assertThatThrownBy(() -> tools.parse(input)).isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("工具调用格式或参数有误，请核对所选运算和输入。").hasNoCause();
    }

    @Test void explicitJsonToolEnvelopeHasTheSameStrictLimitsAsTags() {
        assertThat(tools.parse("{ \"tool\": {\"op\": \"sum\", \"values\": [23, 28]}}"))
                .contains(new CrewToolbox.Call("合计","51"));
        rejected(tools,"{\"tool\":{\"op\":\"sum\",\"values\":[23,28]},\"action\":\"submit\"}");
        rejected(tools,"{\"tool\":{\"op\":\"submit\",\"values\":[1]}}");
        rejected(tools,"{\"tool\":{\"op\":\"sum\",\"values\":[23,28]}} trailing");
        rejected(tools,"{\"tool\":null}");
        rejected(tools,"</tool>");
        assertThat(tools.direct("计算 1 7 占 16 的百分比")).isEmpty();
    }

    @Test void plainTextAndBareOperationsNeverInvokeTools() {
        assertThat(tools.parse(null)).isEmpty();
        assertThat(tools.parse("")).isEmpty();
        assertThat(tools.parse("~~~json\n{\"op\":\"sum\",\"values\":[2,3]}\n~~~")).isEmpty();
        assertThat(tools.parse("{\"op\":\"sum\",\"values\":[2,3]}")).isEmpty();
        assertThat(tools.parse("参考说明 <toolbox> 内容 </toolbox>")).isEmpty();
        assertThat(tools.parse("说明".repeat(3000))).isEmpty();
    }

    @Test void exactDecimalsDoNotDependOnBinaryFloatingPoint() {
        assertThat(tools.parse(request("sum","0.1,0.2"))).contains(new CrewToolbox.Call("合计","0.3"));
        assertThat(tools.parse(request("sum","999999999999999999.000000000001,0.000000000001")))
                .contains(new CrewToolbox.Call("合计","999999999999999999.000000000002"));
        assertThat(tools.parse("\n " + tag("{\"values\":[-1.5000,2], \"op\":\"difference\"}") + "\n"))
                .contains(new CrewToolbox.Call("差额","-3.5"));
        assertThat(tools.parse(request("average","-1,3,1.75"))).contains(new CrewToolbox.Call("平均数","1.25"));
        assertThat(tools.parse(request("percent","-0.5,2"))).contains(new CrewToolbox.Call("比例百分比","-25%"));
        assertThat(tools.parse(request("percent","1,3")).orElseThrow().result())
                .isEqualTo("33.333333333333%（四舍五入至小数点后 12 位）");
        assertThat(tools.parse(request("average","1,0,0")).orElseThrow().result())
                .isEqualTo("0.333333333333（四舍五入至小数点后 12 位）");
    }

    @Test void dateWindowIsHalfOpenAndWeekdaysDoNotImplyOfficialHolidays() {
        assertThat(tools.parse(request("days","\"2024-02-28\",\"2024-03-01\"")).orElseThrow().result())
                .isEqualTo("2 天（含起日，不含止日）");
        assertThat(tools.parse(request("weekdays","\"2025-01-03\",\"2025-01-14\"")).orElseThrow().result())
                .isEqualTo("7 天（含起日，不含止日，仅周一至周五，未计节假日及调休）");
        assertThat(tools.parse(request("weekdays","\"2025-01-04\",\"2025-01-06\"")).orElseThrow().result())
                .startsWith("0 天");
        assertThat(tools.parse(request("days","\"2025-01-06\",\"2025-01-06\"")).orElseThrow().result())
                .startsWith("0 天");
    }

    @Test void refusesProseMultipleCallsTruncationAndOversizeRequests() {
        String valid = request("sum","1,2");
        rejected(tools, "执行以下计算 " + valid);
        rejected(tools, valid + " 已通过");
        rejected(tools, "~~~\n" + valid + "\n~~~");
        rejected(tools, valid + valid);
        rejected(tools, tag(valid));
        rejected(tools, valid.substring(0,valid.length()-1));
        rejected(tools, "<tool>");
        rejected(tools, "<tool></tool>");
        rejected(tools, " ".repeat(4096) + valid);
        String values = String.join(",",Collections.nCopies(64, "1"));
        assertThat(tools.parse(request("sum",values))).contains(new CrewToolbox.Call("合计","64"));
        rejected(tools, request("sum",values + ",1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "null", "[]", "{\"op\":\"sum\"}", "{\"values\":[1]}",
            "{\"op\":\"sum\",\"values\":[1]} {}",
            "{\"op\":\"sum\",\"values\":[1],\"values\":[2]}",
            "{\"op\":\"sum\",\"op\":\"percent\",\"values\":[1,2]}",
            "{\"op\":\"sum\",\"values\":[1],\"source\":\"sensitive\"}",
            "{\"op\":\"sum\",\"values\":[1] /* comment */}",
            "{\"op\":\"sum\",\"values\":[1,]}",
            "{\"op\":\"sum\",\"values\":1}",
            "{\"op\":false,\"values\":[1]}",
            "{\"op\":\"run\",\"values\":[1]}",
            "{\"op\":\"sum\",\"values\":[\"sensitive data\"",
            "{\"op\":\"sum\",\"values\":[{\"op\":\"sum\"}]}",
            "{\"op\":\"sum\",\"values\":[[1]]}",
            "{op:'sum',values:[1]}"
    })
    void requiresStrictSchemaEvenIfOtherEndpointsAllowLenientJson(String body) {
        rejected(tools, tag(body));
        var lenient = JsonMapper.builder().enable(JsonReadFeature.ALLOW_JAVA_COMMENTS,
                JsonReadFeature.ALLOW_SINGLE_QUOTES, JsonReadFeature.ALLOW_UNQUOTED_PROPERTY_NAMES,
                JsonReadFeature.ALLOW_TRAILING_COMMA).build();
        rejected(new CrewToolbox(lenient), tag(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\"2\"", "1,null", "true", "2,\"2025-01-01\"", "1e3", "2.0E-9999999999",
            "1e2147483647", "NaN", "Infinity", "0.0000000000001", "1000000000000000000", "+3", "001"})
    void rejectsAmbiguousNumbersAndOversizedScales(String raw) {
        rejected(tools,request("sum",raw));
    }

    @Test void arityAndDateValidationCannotLeakInput() {
        rejected(tools, request("difference","1"));
        rejected(tools, request("percent","2,3,4"));
        rejected(tools, request("percent","2,-0.00"));
        rejected(tools, request("days","2,3"));
        rejected(tools, request("weekdays","\"2025-02-29\",\"2025-03-01\""));
        rejected(tools, request("days","\"2025-03-01\",\"2025-02-28\""));
        rejected(tools, request("days","\"0000-01-01\",\"0001-01-01\""));
        rejected(tools, request("days","\"2025-02-28\""));
        rejected(tools, request("sum","\"2025-02-28\",\"2025-03-01\""));
    }
}
