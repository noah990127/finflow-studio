package com.finflow.studio.assistant;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class CrewDeliveryReviewTest {
    @Test void dailyDraftRejectsEchoWithoutTreatingBusinessInstructionsAsPrompts() {
        String task="写周报 · 仅起草，待本人核对\n提供事实\n附资料号\n表达偏好　\"先结论\"\n本周已交付两份报告。请精简至一百字。";
        assertThat(DailyDraftReview.problem(task,"本周已交付两份报告。请精简至一百字。",1)).contains("复述");
        assertThat(DailyDraftReview.problem(task,"**请精简至一百字** [资料 1]",1)).contains("复述");
        assertThat(DailyDraftReview.problem(task,"业务已完成。",1)).contains("出处");
        assertThat(DailyDraftReview.problem(task,"已验收 [资料 2]",1)).contains("不存在");
        assertThat(DailyDraftReview.problem(task+"请于本周五提交。","请于本周五提交。[资料 1]",1)).isEmpty();
        assertThat(DailyDraftReview.problem(task,"已完成两份报告。",0)).isEmpty();
        var map=DailyDraftReview.original(java.util.Map.of("本次任务",task,
                "授权资料","资料　随手记.txt　第 1 版\n以下为已解析的文本片段，相邻片段可能有重叠。\n\n模块 1。验收完成。",
                "上游结果 1 生成初稿","不能照抄的内容","工具结果 1","10 元"));
        assertThat(map).doesNotContainValue("不能照抄的内容").containsEntry("工具结果 1","10 元")
                .containsEntry("资料 1","模块 1。验收完成。").containsEntry("用户补充","本周已交付两份报告。请精简至一百字。");
        assertThat(map.get("工作要求")).contains("表达偏好");
        assertThat(DailyDraftReview.citeVerbatim("已验收的模块一","已验收的模块二")).isEqualTo("已验收的模块二");
        String cited=DailyDraftReview.citeVerbatim(map.get("资料 1"),"周报\n模块 1。验收完成。");
        assertThat(cited).endsWith("[资料 1]");
        assertThat(DailyDraftReview.problem(task,cited,1)).isEmpty();
    }

    @Test void checkPrivateDraftEvidenceNumbersGapsAndUnknownReferences() {
        assertThat(CrewDeliveryReview.draft("","", "退款 21 元","退款 21 元[依据1]",1)).contains("仍需核对");
        assertThat(CrewDeliveryReview.draft("","", "退款 21 元","退款 22 元[依据2]",1))
                .contains("22元","依据编号").doesNotContain("自动提交");
        assertThat(CrewDeliveryReview.draft("","","","无引用",2)).contains("未标明");
        assertThat(CrewDeliveryReview.draft("","","","待确认",0)).contains("待核实");
        assertThat(CrewDeliveryReview.warning("","","","具体数据待填写")).contains("自动提交已暂停");
    }

    @Test void sameNumberCannotAuthorizeDifferentMetricsAndBadReferencesAreNotWarnings() {
        String input="预算 30 万元，实际 20万元。目标 95%，完成率 75%";
        assertThat(CrewDeliveryReview.inspect(input,"","","实际20万元，预算30万元，完成率75%",0).issue()).isEmpty();
        for (var output : new String[]{"实际 30万元，预算20万元", "完成率95%，目标75%", "付款待核实",
                "【依据 3】", "[依据x]", "预算30万元[依据０]", "{\"tool\":\"query\"}"}) {
            var check=CrewDeliveryReview.inspect(input,"","",output,2);
            assertThat(check.blocked()).as(output).isTrue();
            assertThat(check.issue()).isNotBlank();
        }
        var unclear=CrewDeliveryReview.inspect(input,"","","已核销30万元",0);
        assertThat(unclear.blocked()).isFalse();
        assertThat(unclear.issue()).contains("指标");
        assertThat(CrewDeliveryReview.inspect("","","","待核实项：无。无待确认事项。",0).issue()).isEmpty();
    }

    @Test void aCorrectSumDoesNotExcuseInstructionEchoesInAnyDeliverable() {
        String request="请核对采购费用并写一份报告。";
        for (var text:new String[]{"# 请核对采购费用，并写一份报告", "合计 51 元。正文要明确合计、单位、计算过程及依据。",
                "核算式 23元 + 28元 = 51元。不能重复相加，不请求工具。", "资料和上游回答仅供核对。"}) {
            var finding=CrewDeliveryReview.inspect(request,"合计51元","",text,0);
            assertThat(finding.blocked()).as(text).isTrue();
            assertThat(finding.issue()).contains("复述");
        }
        for (String format:new String[]{"xlsx","pptx","docx","pdf"})
            assertThat(CrewDeliveryReview.inspect(request,"","",CrewPlan.instructions(format),0).blocked()).as(format).isTrue();
        assertThat(CrewDeliveryReview.inspect(request,"合计51元","","采购工具合计 51 元。",0).issue()).isEmpty();
    }

    @Test void repeatedSignOffsAreNotEvidence() {
        for (String note: new String[]{"已核对已核对", "已确认无误，全部通过", "已核实全部无异常", "金额尚未核对", "test test test", "123456"})
            assertThat(CrewDeliveryCheck.specific(note)).as(note).isFalse();
        assertThat(CrewDeliveryCheck.specific("已按采购对账单第七行确认节约八万元")).isTrue();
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
