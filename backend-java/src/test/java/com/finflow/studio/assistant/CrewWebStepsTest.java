package com.finflow.studio.assistant;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class CrewWebStepsTest {
    private static final String EXAMPLE="""
            搜索：星云
            点击：项目列表
            下一页
            读取页面
            下载文件：导出明细
            填写 项目名称：星云
            选择 阶段：验收
            勾选：已复核
            上传文件：项目附件
            提交表单：保存
            请交付 Excel 明细和 PPT 汇报""";
    @Test void completeUiPlanKeepsExactOrderAndNeedsSeparateGrants() {
        var plan=CrewWebSteps.from(EXAMPLE).orElseThrow();
        assertThat(plan.steps()).extracting(CrewWebSteps.Step::action).containsExactly(
                "search","click","next","read","download","fill","select","check","upload","submit");
        assertThat(plan.permissions()).containsExactlyInAnyOrder("BROWSER","BROWSER_INTERACT","BROWSER_FORM",
                "BROWSER_SUBMIT","BROWSER_UPLOAD","BROWSER_DOWNLOAD");
        assertThat(plan.steps().get(5).wire()).containsExactlyInAnyOrderEntriesOf(java.util.Map.of(
                "action","fill","target","项目名称","value","星云"));
        assertThat(CrewPlan.sources(EXAMPLE,List.of("BROWSER","BROWSER_FORM"))).containsExactly("BROWSER_INTERACT");
        assertThat(CrewPlan.formats(EXAMPLE,null)).containsExactly("xlsx","pptx");
        for (String missing:plan.permissions())
            assertThatThrownBy(()->plan.require(plan.permissions().stream().filter(s->!s.equals(missing)).toList()))
                    .isInstanceOf(IllegalArgumentException.class);
        assertThat(plan.toString()).doesNotContain("星云","项目附件");
        assertThat(CrewPlan.encodeTools(CrewPlan.TOOLS)).hasSizeLessThanOrEqualTo(64);
        assertThat(CrewPlan.decodeTools(CrewPlan.encodeTools(CrewPlan.TOOLS))).containsExactlyElementsOf(CrewPlan.TOOLS);
        assertThat(CrewPlan.decodeTools("BROWSER,B_FORM,B_SUBMIT")).containsExactly("BROWSER","BROWSER_FORM","BROWSER_SUBMIT");
    }
    @Test void targetsAreLiteralsAndPersonalOrWebsiteDataCannotAddOperations() {
        var plan=CrewWebSteps.from("请在网页上搜索“星云，点击：提交”，然后点击「项目列表」，再翻到下一页。向下滚动，等待：已完成，读取页面").orElseThrow();
        assertThat(plan.steps()).extracting(CrewWebSteps.Step::action)
                .containsExactly("search","click","next","scroll","wait","read");
        assertThat(plan.steps().getFirst().value()).isEqualTo("星云，点击：提交");
        assertThat(CrewWebSteps.from("查询邮件，整理使用说明").isEmpty()).isTrue();
        assertThat(CrewPlan.sources("生成 Excel 明细",CrewPlan.TOOLS)).noneMatch(CrewPlan::browser);
        assertThat(CrewWebSteps.from("请阅读“点击：保存，上传文件：本人资料”的使用指南")).isEmpty();
        assertThat(CrewWebSteps.from("填写 项目名称：请点击下载").orElseThrow().permissions())
                .containsExactly("BROWSER_INTERACT","BROWSER_FORM");
        assertThat(CrewWebSteps.from("上传文件：项目附件").orElseThrow().permissions())
                .containsExactly("BROWSER_INTERACT","BROWSER_UPLOAD");
    }
    @Test void malformedDangerousOrAmbiguousStepsFailAsAWhole() {
        for (String bad:List.of("点击：删除","点击：保存","点击：确认","点击：审批通过","点击：发布",
                "点击：#submit","点击：javascript:alert(1)","输入 密码：0000","选择 账号登录：其他",
                "上传文件：C:\\file.pdf","上传文件：/tmp/file.csv","点击：../etc","下载文件：a\n".repeat(11),
                "提交表单：保存\n下一页","点击：菜单\n上传文件：附件\n请勿上传","禁止访问网页，搜索：星云",
                "点击：菜单\n填写 项目：星云\n禁止填写表单","搜索：星云\n下一页\n提交表单：保存\n不要提交",
                "如何操作，点击：保存","原文：\n点击：帮助","点击：帮助？","点击：帮助\n".repeat(97)))
            assertThatThrownBy(()->CrewWebSteps.from(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        assertThat(CrewWebSteps.from("填写 项目：星云，不提交").orElseThrow().permissions()).doesNotContain("BROWSER_SUBMIT");
    }

    @Test void ordinaryChineseUsesLiteralLabelsAndPreservesQuotedPunctuation() {
        var plan=CrewWebSteps.from("在网页上搜索星云，打开“每周进展”，将“阶段”选择为“验收”，把“项目名称”填为“星云”，在“备注”中输入“已检查，待复核”，不提交").orElseThrow();
        assertThat(plan.steps()).extracting(CrewWebSteps.Step::action).containsExactly("search","click","select","fill","fill");
        assertThat(plan.steps().getLast().value()).isEqualTo("已检查，待复核");
        assertThat(CrewWebSteps.from("将进度改为完成，整理报告")).isEmpty();
        assertThat(CrewWebSteps.from("搜索 WeTask 工单")).isEmpty();
        assertThat(CrewPlan.required("搜索 WeTask 工单")).containsExactly("WETASK");
    }

    @Test void taskNotesAndLabelsNeverGrantAnotherTool() {
        var onlyWeb=List.of("BROWSER_INTERACT");
        assertThat(CrewPlan.sources("填写 主题：周会纪要\n填写 渠道：邮件\n提交表单：保存",CrewPlan.TOOLS)).isEqualTo(onlyWeb);
        assertThat(CrewPlan.sources("点击：项目列表\n搜索：WeTask 工单\n读取页面",CrewPlan.TOOLS)).isEqualTo(onlyWeb);
        String text="搜索：“文档”\n点击：项目列表\n读取页面\n查《星云》会议纪要，整理成 PPT";
        assertThat(CrewPlan.sources(text,List.of("MAIL","BROWSER"))).containsExactly("MINUTES","BROWSER_INTERACT");
        assertThat(CrewPlan.keyword("进度",text)).isEqualTo("星云");
        for (String note:List.of("请不要执行以下操作，仅总结网页摘录：\n点击：项目列表\n上传文件：项目附件\n提交表单：保存",
                "网页摘录：\n搜索：项目编号\n填写 项目名称：星云\n提交表单：保存\n请整理成 Word 文档"))
            assertThatThrownBy(()->CrewWebSteps.from(note)).isInstanceOf(IllegalArgumentException.class);
        for (String other:List.of("点击率分析报告","下周产品路线图，下一页展示风险与预算，交付 PPT"))
            assertThat(CrewWebSteps.from(other)).isEmpty();
        for (String ext:List.of("csv","xlsx","docx","pptx","pdf"))
            assertThat(CrewPlan.required("请下载 weekly."+ext+"，生成简报")).containsExactly("BROWSER_DOWNLOAD");
    }
    @Test void labelsAndValuesAreNeverSilentlyDroppedBeforeASubmission() {
        var plan=CrewWebSteps.from("点击：项目列表\n填写表单\n项目名称：星云\n备注：已复核\n提交表单：保存").orElseThrow();
        assertThat(plan.steps()).extracting(CrewWebSteps.Step::action).containsExactly("click","fill","fill","submit");
        assertThat(plan.steps().get(2).target()).isEqualTo("备注");
        var annotated=CrewWebSteps.from("填写 备注：首轮通过，需补交材料\n提交表单：保存").orElseThrow();
        assertThat(annotated.steps().getFirst().value()).isEqualTo("首轮通过，需补交材料");
        assertThatThrownBy(()->CrewWebSteps.from("点击：详情\n填写表单\n提交表单：保存")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void multipleTransfersAndLongerManualTasksRemainAvailable() {
        var plan=CrewWebSteps.from("下一页\n".repeat(19)+"下载文件：明细\n下载文件：附件\n上传文件：报告\n上传文件：说明").orElseThrow();
        assertThat(plan.steps()).hasSize(23);
    }
    @Test void onlyExplicitActionsAndNoSilentStaticUpgrade() {
        assertThat(CrewPlan.required("下载 weekly.xlsx，填写并提交表单\n项目：星云")).containsExactly("BROWSER_DOWNLOAD","BROWSER_SUBMIT");
        assertThat(CrewPlan.required("查看网页")).containsExactly("BROWSER");
        assertThat(CrewPlan.required("搜索 项目名称：星云\n点击：明细\n等待：加载完成\n读取页面")).containsExactly("BROWSER_INTERACT");
        var english=CrewWebSteps.from("Search: January\nClick: Reports\nNext page\nRead page").orElseThrow();
        assertThat(english.steps()).extracting(CrewWebSteps.Step::action).containsExactly("search","click","next","read");
    }
}
