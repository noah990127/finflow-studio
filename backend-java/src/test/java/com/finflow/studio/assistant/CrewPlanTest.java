package com.finflow.studio.assistant;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CrewPlanTest {
    @Test void finalMemberSuppliesOnlyAnUnspecifiedManualDeliveryDefault() {
        assertThat(CrewPlan.forMember("","汇总情况",null,"交付 PPT 和 Excel").formats()).containsExactly("pptx","xlsx");
        assertThat(CrewPlan.forMember("交付 PDF","核对情况",null,"交付 PPT 和 Excel").formats()).containsExactly("pdf");
        assertThat(CrewPlan.forMember("","不要 PPT",null,"交付 PPT").formats()).doesNotContain("pptx");
        assertThat(CrewPlan.forMember("","汇总情况",java.util.List.of("pdf"),"Excel").formats()).containsExactly("pdf");
    }

    @Test void aSeparateDecisionListUsesItsOwnWordBriefAcrossManualAndAutomaticRuns() {
        String request="帮我整理本周数据组件开发团队的实际工作进展，结合 WeTask 任务状态、最近几次 WeLink 会议纪要、"
                +"我有权限访问的邮件和相关资料，输出领导汇报 PPT、Excel 任务明细、需要领导决策的问题清单。";
        var ordered=List.of("pptx","xlsx","docx");
        assertThat(CrewPlan.formats(request,"pdf")).isEqualTo(ordered);
        assertThat(CrewPlan.formatsForWork("",request)).isEqualTo(ordered);
        assertThat(CrewPlan.formatsForWork("验收要求　"+request,"按要求办理")).isEqualTo(ordered);
        var plan=CrewPlan.deliverables("工单名称　周报\n说明　"+request,"请按本人工单要求完成成果",ordered);
        assertThat(plan.name("docx")).contains("待决策事项");
        assertThat(plan.brief("docx")).contains("方案","依据","建议","待核实");
        assertThat(plan.brief("xlsx")).contains("逐行","编号","来源");
        assertThat(plan.brief("pptx")).contains("管理结论","风险");
        var original=List.of("pptx","xlsx");
        assertThat(CrewPlan.deliverables(request,"",original).formats()).isEqualTo(original);
        assertThat(CrewPlan.formats("提供决策清单、汇报 PPT 和 Excel 表格",null)).containsExactly("docx","pptx","xlsx");
        assertThat(CrewPlan.formats("请生成 PPT 和 Excel，另附需拍板的事项清单，不用额外生成 PDF",null)).isEqualTo(ordered);
    }

    @Test void namedFormatsAndInlineOrExcludedDecisionListsNeverAddAnUnrequestedDocument() {
        for (var goal:List.of("生成 PPT 和 Excel，不要决策清单","只输出 PPT 和 Excel，待决策事项清单随附在 PPT 末页",
                "输出 PPT 和 Excel，决策清单不需要单独生成","输出 PPT、Excel 和决策清单，清单放入 Excel 里",
                "生成 PPT 和 Excel，内含决策清单","生成 PPT 和 Excel，另附决策清单，不要额外文件",
                "生成 PPT 和 Excel，里面有需要领导决策的问题清单","交付 PPT、Excel 和不单独制作的决策清单",
                "参考待决策问题清单，生成 PPT 和 Excel","交付 PPT 和 Excel 决策清单","输出 PPT、Excel 和决策清单，不要 Word")) {
            assertThat(CrewPlan.formats(goal,null)).as(goal).containsExactly("pptx","xlsx");
        }
        assertThat(CrewPlan.formats("输出 PPT、Excel、待决策事项清单（PDF）",null)).containsExactly("pptx","xlsx","pdf");
        assertThat(CrewPlan.formats("交付 PPT 和 Excel，决策清单另附一份 PDF",null)).containsExactly("pptx","xlsx","pdf");
        assertThat(CrewPlan.formats("输出 PPT 和 Word 报告，不要决策清单",null)).containsExactly("pptx","docx");
        assertThat(CrewPlan.formatsForWork("生成 PPT、Excel 和决策清单","不要单独出文件")).containsExactly("pptx","xlsx");
        assertThat(CrewPlan.formatsForWork("生成 PPT、Excel 和决策清单","只交付 Excel")).containsExactly("xlsx");
    }

    @Test void conversionInputsAndTemplatesAreNotAdditionalDeliverables() {
        assertThat(CrewPlan.formats("把 Excel 转成 PPT 和 PDF",null)).containsExactly("pptx","pdf");
        assertThat(CrewPlan.formats("将 Excel 数据整理成幻灯片",null)).containsExactly("pptx");
        assertThat(CrewPlan.formats("把 Excel、Word 合并导出为 PDF",null)).containsExactly("pdf");
        assertThat(CrewPlan.formats("使用Word作为报告模板，输出PPT和PDF",null)).containsExactly("pptx","pdf");
        assertThat(CrewPlan.formats("读取 PDF 中的明细和 Excel 源数据，整理一份 Word",null)).containsExactly("docx");
        assertThat(CrewPlan.formats("请把 PPT 做成 PDF，Excel 仅作参考",null)).containsExactly("pdf");
        assertThat(CrewPlan.formats("Read Word and Excel then output slides and PDF",null)).containsExactly("pptx","pdf");
    }

    @Test void contentDescriptionsStayWithTheirFileButSeparateFilesKeepRequestOrder() {
        assertThat(CrewPlan.formats("生成 PDF 版汇报材料和 Excel 表格",null)).containsExactly("pdf","xlsx");
        assertThat(CrewPlan.formats("请交付一份 PPT，另附预算明细表",null)).containsExactly("pptx","xlsx");
        assertThat(CrewPlan.formats("根据附件数据生成对账表、PPT",null)).containsExactly("xlsx","pptx");
        assertThat(CrewPlan.formats("生成 Ｗｏｒｄ、Excel、PPT、PDF，重复注明 xlsx",null))
                .containsExactly("docx","xlsx","pptx","pdf");
        assertThat(CrewPlan.formats("交付 Word 报告和 PDF 附件，数据来自 Excel 表格",null))
                .containsExactly("docx","pdf");
        assertThat(CrewPlan.formats("交付 Excel，演示文稿，PDF",null)).containsExactly("xlsx","pptx","pdf");
        assertThat(CrewPlan.formats("预算表，PPT",null)).containsExactly("xlsx","pptx");
        assertThat(CrewPlan.formats("Excel、PPT 二选一，优先 Excel",null)).containsExactly("xlsx");
    }

    @Test void exclusionsApplyToPrefixesSuffixesAndListsIncludingTheFallback() {
        assertThat(CrewPlan.formats("只输出 Word 和 PDF，PPT 不需要",null)).containsExactly("docx","pdf");
        assertThat(CrewPlan.formats("只要 Excel 不要 PPT","pptx")).containsExactly("xlsx");
        assertThat(CrewPlan.formats("Word 和 PDF 都不要，交付 PPT",null)).containsExactly("pptx");
        assertThat(CrewPlan.formats("请勿生成 Word，生成 Excel",null)).containsExactly("xlsx");
        assertThat(CrewPlan.formats("不生成 PDF，不用 PPT","pdf")).containsExactly("docx");
        assertThat(CrewPlan.formats("不要 Word 和 PDF","xlsx")).containsExactly("xlsx");
        assertThatThrownBy(()->CrewPlan.formats("不要 Word 和 PDF",null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->CrewPlan.formats("不用 Word、Excel、PPT 和 PDF","xlsx"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void allTaskLinesContributeUnlessTheOwnerRestrictsDelivery() {
        String context="""
                任务名称　月报
                说明　读取原始 PDF
                第二行　整理成 Excel 明细
                截止时间　明天
                验收标准　附一份 PPT
                最近一次退回意见　另交 Word 文档""";
        assertThat(CrewPlan.formatsForWork(context,"按验收要求执行")).containsExactly("xlsx","pptx","docx");
        assertThat(CrewPlan.formatsForWork(context,"再生成 PDF")).containsExactly("xlsx","pptx","docx","pdf");
        assertThat(CrewPlan.formatsForWork(context,"只交付 PDF 和 Word")).containsExactly("pdf","docx");
        assertThat(CrewPlan.formatsForWork(context,"不要 Word")).containsExactly("xlsx","pptx");
        assertThat(CrewPlan.formatsForWork("任务名称　核验\n说明　复核费用\n验收标准　交付 Excel 和 PPT",""))
                .containsExactly("xlsx","pptx");
        assertThat(CrewPlan.formatsForWork("工单名称　核验\n说明　复核费用\n第二步提交 Excel 和 PPT",""))
                .containsExactly("xlsx","pptx");
    }

    @Test void aBrowserSubmissionNeedsAnExplicitUnambiguousCommandWithItsOwnObject() {
        assertThat(CrewPlan.required("下载 weekly.xlsx，填写并提交表单\n项目：星云"))
                .containsExactly("BROWSER_DOWNLOAD","BROWSER_SUBMIT");
        assertThat(CrewPlan.required("请在指定网页上填写表单并提交")).containsExactly("BROWSER_SUBMIT");
        assertThat(CrewPlan.required("Please fill and submit the form\nSubject: January")).containsExactly("BROWSER_SUBMIT");
        assertThat(CrewPlan.required("Fill in the form then submit")).containsExactly("BROWSER_SUBMIT");
        assertThat(CrewPlan.required("请在本机浏览器中下载 weekly.csv")).containsExactly("BROWSER_DOWNLOAD");
        assertThat(CrewPlan.required("先读取网页，填写表单，不提交")).containsExactly("BROWSER","BROWSER_FORM");
        assertThat(CrewPlan.required("请核对网页数据")).containsExactly("BROWSER");
        assertThat(CrewPlan.browserExcluded("查阅本次指定项目的销售情况")).isFalse();
    }

    @Test void aPreviewOrUnrelatedSubmissionDoesNotAuthorizePostingTheForm() {
        for (var text:java.util.List.of("填写表单，不提交","仅填表，不提交","先预填网页表单，稍后由我提交",
                "请填写网页中的表单，主管确认后提交申请单","填写表单后提交报告到 WeTask",
                "请填写网页表单，结果保存为 PPT 后提交","填写表单，项目：提交申请单",
                "填写表单\n说明：请提交表单","Fill out the form; don’t submit the form",
                "Only fill the form, I will submit the form later","Fill in the form then submit the report"))
            assertThat(CrewPlan.required(text)).as(text).containsExactly("BROWSER_FORM");
    }

    @Test void negatedAndQuotedRequestsCannotBecomeActionsOrImplicitPageReads() {
        for (var text:java.util.List.of("不要读取网页，只生成 Excel","页面禁止打开","请勿录入表单，勿下载附件",
                "不下载文件，也不填写任何网页表单","不填报表单，不提交","不要使用浏览器。请下载附件",
                "整理一份关于如何填写并提交表单的说明文档","表单已经填写并提交，无需再操作","下载报告已经完成",
                "请帮我分析提交表单的失败原因","标题：提交申请单","核查网页消息“请提交表单”是否属实",
                "填写并提交表单？","原文：\n填写并提交表单","“下载 weekly.xlsx，填写并提交表单”",
                "Do not submit the form","Never download this report","Please write instructions on how to submit a form",
                "The form was already submitted","Do not access the website","'Fill and submit the form'")) {
            assertThat(CrewPlan.sources(text,CrewPlan.TOOLS)).as(text).noneMatch(CrewPlan::browser);
            assertThat(CrewPlan.browserExcluded(text)).as(text).isTrue();
        }
    }

    @Test void singleFileCompatibilityAndNoLinksOrEmbeddedWords() {
        assertThat(CrewPlan.format("根据 Excel 整理路演材料","pdf")).isEqualTo("pptx");
        assertThat(CrewPlan.format("根据 PDF 整理台账",null)).isEqualTo("xlsx");
        assertThat(CrewPlan.format("汇总表，最后交付 Word","xlsx")).isEqualTo("docx");
        assertThat(CrewPlan.format("按项目做 PPT 演示，最后只交付 PDF","xlsx")).isEqualTo("pdf");
        assertThat(CrewPlan.format("password policy，参考 https://example.invalid/source.xlsx","pdf")).isEqualTo("pdf");
        assertThat(CrewPlan.formatsForWork("","撰写工作报告")).containsExactly("docx");
    }
}
