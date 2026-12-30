package com.finflow.studio.assistant;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class CrewOutputBriefTest {
    @Test void onlyOriginalSourcesCanSupportFactualDatesAndTicketNumbers() {
        var fields=java.util.Map.of("授权资料","工单编号：AB-1123，日期 2026-04-26",
                "上游结果 1","工单编号：123456", "首份成果","2023年1月1日");
        String checked=CrewOutputBrief.ground("2026-04-26 工单号：AB-1123\n工单编号：123456\n核查日期：2023年1月1日\n| 订单号 | 123 |",fields);
        assertThat(checked).isEqualTo("2026-04-26 工单号：AB-1123\n工单编号：待核对\n核查日期：待核对\n| 订单号 | 待核对 |");
        assertThat(CrewOutputBrief.ground("2026-04-26",java.util.Map.of("本次任务","请拟定排期"))).isEqualTo("2026-04-26");
    }
    @Test void corroboratingTotalsAreNotAddedAgain() {
        var sum=CrewOutputBrief.exactSum("核对采购费用 23 元和 28 元的合计，整理明细").orElseThrow();
        assertThat(sum.consistent("|合计|51|")).isTrue();
        assertThat(sum.withBreakdown("核实","xlsx")).contains("| 23 |","| 28 |","| 51 |");
        assertThat(sum.withBreakdown("核实","pptx")).contains("23元 + 28元 = 51元");
        assertThat(sum.consistent("凭证 51 元，合计：102 元")).isFalse();
        assertThat(sum.consistent("项目 151 元")).isFalse();
        for(String bad:List.of("详见第 51 页", "凭证 51 元", "订单号 51", "合计负 51 元，另有 51 元",
                "−23元+28元=51元", "23元+28元=−51元", "23元+28元=51港元", "23%+28%=51%"))
            assertThat(sum.consistent(bad)).as(bad).isFalse();
        assertThat(CrewOutputBrief.exactSum("核对 23 美元和 28 元的合计")).isEmpty();
        assertThat(CrewOutputBrief.exactSum("核对 3 元、23 元和 28 元的合计")).isEmpty();
        assertThat(CrewOutputBrief.exactSum("1 元和 2 元的合计、4 元和 5 元的合计")).isEmpty();
        assertThat(CrewOutputBrief.focus("准备 Excel 明细、PPT 汇报",List.of("xlsx","pptx"),"xlsx"))
                .contains("Excel").doesNotContain("PPT");
    }
    @Test void calculateOneExplicitPairWithoutReadingFragmentsOrReplacingOtherWork() {
        var sum=CrewOutputBrief.exactSum("任务名称　采购金额复核\n说明　请核对采购费用 23 元和 28 元的合计，撰写一份 Word 核查报告。"
                +"\n截止时间　2026-06-20T02:00:00Z\n验收标准　列出合计").orElseThrow();
        assertThat(sum.equation()).isEqualTo("23元 + 28元 = 51元");
        assertThat(sum.receipt()).contains(sum.equation(),"核对依据","合计 51元","付款状态");
        assertThat(sum.consistent(sum.receipt())).isTrue();
        assertThat(sum.consistent("本次任务的两笔金额已经过精确计算。核算式为 23元 + 28元 = 51元。"
                +"正文要明确合计、单位、计算过程及依据，禁止复述提问。请保留其他交付要求。不能重复相加，不请求工具。")).isFalse();
        assertThat(sum.consistent("核算式为 23元 + 28元 = 51元。你的职\u200b责是核算")).isFalse();
        assertThat(sum.consistent("核算式为 23元 + 28元 = 52元。合计 51元")).isFalse();
        assertThat(sum.consistent("核算式为 20元 + 31元 = 51元。合计 51元")).isFalse();
        assertThat(sum.consistent("核算式为 23元 + 28美元 = 51元。合计 51元")).isFalse();
        assertThat(sum.withBreakdown("采购合计 51 元","docx")).contains("核对依据",sum.equation());
        assertThat(sum.withBreakdown(sum.receipt(),"docx")).isEqualTo(sum.receipt());
        assertThat(sum.conclusion()).contains("合计 51元","仅核对算术关系");
        assertThat(sum.consistent("请核对采购费用 23 元和 28 元的合计，撰写一份 Word 核查报告。")).isFalse();
        assertThat(sum.consistent("采购费用合计 51 元")).isTrue();
        assertThat(sum.consistent("原凭证 51 元，合计 51 万元")).isFalse();
        assertThat(sum.consistent("原凭证 51 元，合计 − 51 元")).isFalse();
        assertThat(sum.consistent("原凭证 51 元，合计 51%")).isFalse();
        assertThat(CrewOutputBrief.exactSum("1.10美元与2.20美元之和").orElseThrow().equation())
                .endsWith("3.3美元");
        for (String task:java.util.List.of("负 23元和28元的合计","−23元和28元的合计","1,023元和28元的合计",
                "1 023元和28元的合计","3元，23元和28元的合计","3、23元和28元的合计","23元和28元的合计再扣除3元",
                "23元和28元的合计并计算占比","不要计算23元和28元的合计","23元和28美元的合计"))
            assertThat(CrewOutputBrief.exactSum(task)).as(task).isEmpty();
    }
}
