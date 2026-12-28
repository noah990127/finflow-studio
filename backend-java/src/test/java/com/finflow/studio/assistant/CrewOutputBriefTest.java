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
        assertThat(CrewOutputBrief.exactSum("核对 23 美元和 28 元的合计")).isEmpty();
        assertThat(CrewOutputBrief.exactSum("核对 3 元、23 元和 28 元的合计")).isEmpty();
        assertThat(CrewOutputBrief.exactSum("1 元和 2 元的合计、4 元和 5 元的合计")).isEmpty();
        assertThat(CrewOutputBrief.focus("准备 Excel 明细、PPT 汇报",List.of("xlsx","pptx"),"xlsx"))
                .contains("Excel").doesNotContain("PPT");
    }
}
