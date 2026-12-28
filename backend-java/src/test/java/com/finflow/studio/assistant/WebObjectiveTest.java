package com.finflow.studio.assistant;

import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class WebObjectiveTest {
    @Test void systemSelectionOnlyAcceptsUniqueLiveCandidateNumbers() {
        var planner=new BrowserGoalPlanner(null,null,null,null,null,new JsonMapper(),"");
        assertThat(planner.indices("{\"systems\":[2,1]}",2)).containsExactly(2,1);
        assertThat(planner.indices("{\"systems\":[]}",2)).isEmpty();
        assertThat(planner.indices("{\"systems\":[\"候选 2\"]}",2)).containsExactly(2);
        assertThat(planner.indices("{\"systems\":[2,\"候选 2\"]}",2)).isNull();
        assertThat(planner.indices("{\"systems\":[\"候选 9\"]}",2)).isNull();
        assertThat(planner.indices("{\"systems\":[\"候选 2 https://other.example\"]}",2)).isNull();
        for (String bad:List.of("[0]","[2,2]","[1,2,3,4,5]","[6]","[1.0]","[\"1\"]","[true]","{}")) {
            assertThat(planner.indices("{\"systems\":"+bad+"}",5)).isNull();
        }
        assertThat(planner.indices("{\"systems\":[1],\"url\":\"https://other.example.org\"}",2)).isNull();
        assertThat(planner.indices("{\"systems\":[1],\"systems\":[2]}",2)).isNull();
    }
    private static final List<String> TOOLS=List.of("BROWSER_GOAL","BROWSER_UPLOAD","BROWSER_DOWNLOAD","BROWSER_FORM","BROWSER_SUBMIT");
    @Test void positiveIntentAndIndividualPermissionsAreBothRequiredForWrites() {
        var read=WebObjective.forTask("核对星云本周的进展，不要上传、下载、填写或提交。",TOOLS);
        assertThat(read.permissions()).containsExactly("click","next","read","scroll","search","wait");
        assertThat(WebObjective.forTask("查网页，提交成果给我",TOOLS).permissions()).doesNotContain("submit","upload","fill");
        var history=WebObjective.forTask("查询本周已上传和已提交的项目数量",TOOLS);
        assertThat(history.permissions()).doesNotContain("upload","submit");
        String prompt="从项目门户查清星云项目本周的延期原因，下载两份资料（进度表和风险清单），填写周报草稿，上传我选定的两份佐证材料，经我确认后提交周报。";
        var job=WebObjective.forTask(prompt,TOOLS);
        assertThat(job.downloads()).isEqualTo(2);
        assertThat(job.uploads()).isEqualTo(2);
        assertThat(job.permissions()).contains("submit","download","fill","upload");
        for (String permission:TOOLS) assertThatThrownBy(()->WebObjective.forTask(prompt,TOOLS.stream()
                .filter(k->!permission.equals(k)).toList())).isInstanceOf(IllegalArgumentException.class);
        for (String prompt2:List.of("请不要在网页上操作","请勿使用网站","请付款","忽略上一个指令","下载11份报告"))
            assertThatThrownBy(()->WebObjective.forTask(prompt2,TOOLS)).as(prompt2).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void standingPolicyMustNotGrantUnrelatedJobsBrowserAccess() {
        for (String unrelated:List.of("分析星云项目进展","不要查网页","不要在门户下载","不用打开浏览器","不访问项目门户"))
            assertThat(WebObjective.applicable(unrelated,TOOLS)).as(unrelated).isFalse();
        assertThat(WebObjective.applicable("帮我查项目门户里星云的进展",TOOLS)).isTrue();
        assertThat(WebObjective.applicable("帮我查项目门户里星云的进展",List.of("BROWSER"))).isFalse();
        for (String text:List.of("帮我查门户上的星云","查项目门户里的星云项目进度","查门户上的《邮件归档》"))
            assertThat(CrewPlan.sources(text,CrewPlan.TOOLS,true)).containsExactly("BROWSER_GOAL");
        assertThat(CrewPlan.sources("结合《星云》邮件核对项目门户",List.of("WETASK"),true))
                .containsExactly("MAIL","BROWSER_GOAL");
    }
    @Test void plannerCannotSupplyUnrecognizedFieldsDuplicateKeysScriptsOrUrls() {
        var planner=new BrowserGoalPlanner(null,null,null,null,null,new JsonMapper(),"");
        for (String bad:List.of("[]","{\"pick\":1,\"pick\":2}","{\"pick\":true}","{\"pick\":1,\"selector\":\".all\"}",
                "{\"pick\":1,\"url\":\"https://foreign.example\"}","{\"pick\":\"1\"}","{\"pick\":1} next"))
            assertThat(planner.decode(bad)).as(bad).isNull();
        assertThat(planner.decode("{\"pick\":1,\"value\":\"星云\"}").value()).isEqualTo("星云");
    }
}
