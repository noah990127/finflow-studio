package com.finflow.studio.teamops;

import com.finflow.studio.assistant.CrewJobs;
import com.finflow.studio.assistant.CrewPlan;
import com.finflow.studio.auth.AccessDeniedException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

class CrewDesktopTest {
    private static final String URL="https://reports.example.org/weekly";
    private static CrewDesktop.Consent grant(String... names) {
        return new CrewDesktop.Consent("north",URL,List.of(names),true,"device-A",1L);
    }

    @Test void aGoalUsesOnlyTheConfirmedSiteAndNeverInheritsAnOldGrant() {
        assertThat(grant("BROWSER_GOAL").plan("找出星云项目延期的原因")).containsExactly("BROWSER_GOAL");
        assertThatThrownBy(()->grant("BROWSER_GOAL","BROWSER_INTERACT")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->grant("BROWSER_GOAL").plan("查一下 https://else.example.org/weekly"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->grant("BROWSER_GOAL").plan("上传文件并填写表单")).isInstanceOf(IllegalArgumentException.class);
        assertThat(grant("BROWSER_GOAL","BROWSER_UPLOAD").plan("上传两份文件")).containsExactly("BROWSER_GOAL");
        assertThat(grant("BROWSER").plan("查看网页")).containsExactly("BROWSER");
    }
    @Test void grantsAreExplicitBoundedAndNeverInheritedFromTheModel() {
        assertThatThrownBy(()->grant("BROWSER_SUBMIT")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->grant("BROWSER").plan("不要访问网页")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->grant("MAIL")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->new CrewDesktop.Consent("north",URL,List.of("BROWSER"),false)).isInstanceOf(AccessDeniedException.class);
        var request=grant("BROWSER_FORM","BROWSER_SUBMIT","BROWSER_DOWNLOAD");
        assertThat(request.plan("填写表单，不提交\n项目：星云")).containsExactly("BROWSER_FORM");
        assertThat(request.plan("下载 weekly.xlsx，填写并提交表单\n项目：星云")).containsExactly("BROWSER_DOWNLOAD","BROWSER_SUBMIT");
        assertThatThrownBy(()->grant("BROWSER_FORM").plan("填写并提交表单")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->grant("BROWSER").plan("下载 weekly.xlsx")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->request.plan("下载 https://reports.example.org/other 的资料")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->request.plan("填写表单\n密码：example")).isInstanceOf(IllegalArgumentException.class);
        assertThat(CrewPlan.sources("准备本次会议的汇报",List.of("BROWSER_FORM","BROWSER_SUBMIT","BROWSER_DOWNLOAD"))).isEmpty();
        assertThat(CrewPlan.decodeTools(CrewPlan.encodeTools(CrewPlan.TOOLS))).isEqualTo(CrewPlan.TOOLS);
        assertThat(CrewPlan.encodeTools(CrewPlan.TOOLS)).hasSizeLessThanOrEqualTo(64);
    }

    @Test void legacyWorkRemainsReadableWithoutAuthorizingAnotherOperation() {
        var json=JsonMapper.builder().build();
        var work=json.readValue("""
                {"submitted":false,"log":[],"browser":{"tenantId":"north","url":"https://reports.example.org/weekly",
                            "tools":["BROWSER"],"confirmed":true}}
                """,CrewJobs.Work.class);
        assertThat(work.browser().deviceId()).isNull();
        assertThat(work.browser().grantVersion()).isNull();
        assertThat(json.writeValueAsString(work)).doesNotContain("deviceId","grantVersion");
        var desktop=new CrewDesktop(null,null,null);
        assertThatThrownBy(()->desktop.requireCurrent(work.browser())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->desktop.collect(work.browser(),"run","读取页面",()->{},label->{}))
                .isInstanceOf(AccessDeniedException.class);
        var saved=json.writeValueAsString(grant("BROWSER"));
        assertThat(saved).contains("\"grantVersion\":1","\"deviceId\":\"device-A\"");
        assertThatThrownBy(()->json.readValue(saved.replace("\"grantVersion\":1","\"grantVersion\":1.7"),
                CrewDesktop.Consent.class)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->new CrewDesktop.Consent("north",URL,List.of("BROWSER"),true,"device-A",null))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test void roundTripsOnceOnlyScopeAndForcesHumanReviewInTheCorrectOrganization() {
        var json=JsonMapper.builder().build();
        var target=new TeamCrewTasks.Target("north","task",1,"REVIEW");
        var consent=grant("BROWSER_DOWNLOAD");
        var command=new CrewJobs.Request(null,target,null,null,null,consent);
        assertThat(json.readValue(json.writeValueAsString(command),CrewJobs.Request.class)).isEqualTo(command);
        assertThatThrownBy(()->new CrewJobs.Request(null,new TeamCrewTasks.Target("south","task",1,"REVIEW"),null,null,null,consent))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new CrewJobs.Request(null,new TeamCrewTasks.Target("north","task",1,"SUBMIT"),null,null,null,consent))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
