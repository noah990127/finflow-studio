package com.finflow.studio.assistant;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class CrewDeliveryReviewTest {
    @Test void checkPrivateDraftEvidenceNumbersGapsAndUnknownReferences() {
        assertThat(CrewDeliveryReview.draft("","", "退款 21 元","退款 21 元[依据1]",1)).contains("仍需核对");
        assertThat(CrewDeliveryReview.draft("","", "退款 21 元","退款 22 元[依据2]",1))
                .contains("22元","依据编号").doesNotContain("自动提交");
        assertThat(CrewDeliveryReview.draft("","","","无引用",2)).contains("未标明");
        assertThat(CrewDeliveryReview.draft("","","","待确认",0)).contains("待核实");
        assertThat(CrewDeliveryReview.warning("","","","具体数据待填写")).contains("自动提交已暂停");
    }

    @Test void requireLocalToolValueBeforePassingTheAnswerToTheNextMember() {
        assertThat(CrewDeliveryReview.reportsToolResult("51","合计 51.00 元")).isTrue();
        assertThat(CrewDeliveryReview.reportsToolResult("1500.55","合计 1,500.55 元")).isTrue();
        assertThat(CrewDeliveryReview.reportsToolResult("-2.1%","变动 − 2.10％")).isTrue();
        assertThat(CrewDeliveryReview.reportsToolResult("24 天（含起日，不含止日）","共 24天。")).isTrue();
        assertThat(CrewDeliveryReview.reportsToolResult("24 天（含起日，不含止日）","共 24个月。")).isFalse();
        assertThat(CrewDeliveryReview.reportsToolResult("43.75%","43.75")).isFalse();
        for (String wrong : new String[]{"无结果","151","0.51","51.001","-51","− 51","51%","51‰","51个百分点",
                "{\"op\":\"sum\", \"values\":[23,28]}"})
            assertThat(CrewDeliveryReview.reportsToolResult("51",wrong)).as(wrong).isFalse();
    }

    @Test void quotedOperationsStayPrivateAndDoNotCountAsToolReceipts() {
        for (String answer : new String[] {
                "{\"op\":\"sum\",\"values\":[23,28]}",
                "```json\n{\"values\" : [1,2], \"op\" : \"sum\"}\n```",
                "示例 {\"tool\" : {\"op\":\"sum\"}}"}) {
            assertThat(CrewDeliveryReview.warning(answer,"",null,answer)).contains("自动提交已暂停","工具回执");
        }
        assertThat(CrewDeliveryReview.warning("","",null,"核对结束，合计 51")).isEmpty();
        assertThat(CrewDeliveryReview.warning("","",null,"{\"values\": [1,2]}")).isEmpty();
    }

    @Test void requireTheSameUnitAndSignInTheReviewedSources() {
        var context = "预算 1,000.50 元";
        assertThat(CrewDeliveryReview.warning("目标 ３０％",context,"差额 -12万元",
                "1. 预算1000.50元，目标30%，差额−12万元")).isEmpty();
        assertThat(CrewDeliveryReview.warning("占比 12%",context,"差额 -12万元",
                "差额 12万元，增加12个百分点，总额1000.50美元"))
                .contains("12万元","12个百分点","1000.50美元");
        assertThat(CrewDeliveryReview.warning("项目 45","",null,"利润率 45%")).contains("45%");
        assertThat(CrewDeliveryReview.warning("成本 ¥120","",null,"改为 $120")).contains("$120");
        assertThat(CrewDeliveryReview.warning("","",null,"已核对 2 份材料，需人工确认")).isEmpty();
    }
}
