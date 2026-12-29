package com.finflow.studio.teamops;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TeamAgentMeetingIntentTest {
    private final ZonedDateTime now=ZonedDateTime.parse("2026-12-31T23:00:00+08:00[Asia/Shanghai]");

    private TeamAgentMeetingIntent parse(String q) { return TeamAgentMeetingIntent.parse(q,now); }

    @Test void leavesUnspecifiedNamesDatesAndScopesForSelection() {
        assertThat(parse("请绑定 WeLink 会议到项目")).isEqualTo(
                new TeamAgentMeetingIntent("BIND","","","",null,false,false));
        assertThat(parse("帮我绑定例会")).isEqualTo(parse("请绑定 WeLink 会议到项目"));
        assertThat(parse("绑定每周例会")).isEqualTo(
                new TeamAgentMeetingIntent("BIND","SERIES","","",null,false,false));
        assertThat(parse("绑定本场会议")).isEqualTo(
                new TeamAgentMeetingIntent("BIND","OCCURRENCE","","",null,false,false));
        assertThat(parse("解除例会绑定")).isEqualTo(
                new TeamAgentMeetingIntent("UNBIND","","","",null,false,false));
    }

    @Test void usesMeetingCalendarAndPreservesQuotedNames() {
        assertThat(parse("只把今天这场研发周会关联到星云项目")).isEqualTo(
                new TeamAgentMeetingIntent("BIND","OCCURRENCE","研发周会","星云",now.toLocalDate(),false,false));
        assertThat(parse("将下周二的「研发组 One」整个系列绑定到项目《星云》")).isEqualTo(
                new TeamAgentMeetingIntent("BIND","SERIES","研发组 One","星云",LocalDate.of(2027,1,5),false,false));
        assertThat(parse("给星云项目绑定每周一的研发例会")).isEqualTo(
                new TeamAgentMeetingIntent("BIND","SERIES","研发例会","星云",null,false,false));
        assertThat(parse("取消 2026年12月30日 这次研发评审会的绑定")).isEqualTo(
                new TeamAgentMeetingIntent("UNBIND","OCCURRENCE","研发评审会","",now.toLocalDate().minusDays(1),false,false));
        assertThat(parse("解除研发周会和星云项目的绑定")).isEqualTo(
                new TeamAgentMeetingIntent("UNBIND","","研发周会","星云",null,false,false));
        assertThat(parse("把明天的 WeLink 会议绑定到 A 项目")).isEqualTo(
                new TeamAgentMeetingIntent("BIND","","","A",now.toLocalDate().plusDays(1),false,false));
    }

    @Test void compositeGoalsAndInvitationDataAreSeparated() {
        for (var ref:List.of("（会议链接）","（https://meeting.example/j/123456789?pwd=pause&token=x）",
                "https://meet.example/#/join?conferenceID=123456789&secret=abc", "会议号：123456789")) {
            var intent=parse("帮我把"+ref+"这个周期会议绑定到数据组件开发团队这个项目上，然后每次开完会就发纪要和下发对应任务。");
            assertThat(intent).as(ref).isNotNull();
            assertThat(intent.kind()).isEqualTo("BIND_ENABLE");
            assertThat(intent.scope()).isEqualTo("SERIES");
            assertThat(intent.project()).isEqualTo("数据组件开发团队");
            assertThat(intent.title()).isEmpty();
            assertThat(intent.reference()).isNotNull();
            assertThat(intent.sendRequested() && intent.autoAssign()).isTrue();
            assertThat(intent.allowModel()).isFalse();
            assertThat(intent.toString()).doesNotContain("secret","pwd","123456789");
        }
        var reverse=parse("把研发周会挂到星云项目里，以后每次会后自动分配任务并生成会议纪要");
        assertThat(reverse.kind()).isEqualTo("BIND_ENABLE");
        assertThat(reverse.project()).isEqualTo("星云");
        assertThat(reverse.autoAssign()).isTrue();
        assertThat(reverse.sendRequested()).isFalse();
        assertThat(parse("把研发周会绑定到星云项目，然后每次开完会就发纪要")).extracting(
                TeamAgentMeetingIntent::autoAssign,TeamAgentMeetingIntent::sendRequested).containsExactly(false,true);
        assertThat(parse("把研发周会绑定到星云项目，但不要自动下发任务")).isNull();
        assertThat(parse("把https://internal/j/1和https://internal/j/2的周期会议绑定到项目")).isNull();
        assertThat(parse("如何把这个周期会议绑定到星云项目，然后每次开完会就发纪要")).isNull();
    }

    @Test void separateAutomationAssignmentAndModelHints() {
        assertThat(parse("把周一的研发周会绑定到星云项目并开启自动纪要")).isEqualTo(
                new TeamAgentMeetingIntent("BIND_ENABLE","SERIES","研发周会","星云",LocalDate.of(2026,12,28),false,false));
        assertThat(parse("把明天的「研发周会」整个系列绑定到「星云」项目，并开启会后自动处理和自动派单")).isEqualTo(
                new TeamAgentMeetingIntent("BIND_ENABLE","SERIES","研发周会","星云",now.toLocalDate().plusDays(1),false,true));
        assertThat(parse("给研发周会开自动化")).isEqualTo(
                new TeamAgentMeetingIntent("ENABLE","SERIES","研发周会","",null,false,false));
        assertThat(parse("为研发周会开启自动分配任务")).isEqualTo(
                new TeamAgentMeetingIntent("ENABLE","SERIES","研发周会","",null,false,true));
        assertThat(parse("开启研发周会的会后自动处理，使用 AI 整理纪要和自动指派任务")).isEqualTo(
                new TeamAgentMeetingIntent("ENABLE","SERIES","研发周会","",null,true,true));
        assertThat(parse("把研发周会绑定到 A 项目并启用 AI 自动整理纪要和自动分配任务")).isEqualTo(
                new TeamAgentMeetingIntent("BIND_ENABLE","SERIES","研发周会","A",null,true,true));
        assertThat(parse("关闭周期会议自动化")).isEqualTo(
                new TeamAgentMeetingIntent("PAUSE","SERIES","","",null,false,false));
        assertThat(parse("暂停「研发周会」的会后自动处理")).isEqualTo(
                new TeamAgentMeetingIntent("PAUSE","SERIES","研发周会","",null,false,false));
        assertThat(parse("把研发周会的自动处理关掉")).isEqualTo(parse("暂停「研发周会」的会后自动处理"));
        assertThat(parse("暂停星云项目的研发周会自动化")).isEqualTo(
                new TeamAgentMeetingIntent("PAUSE","SERIES","研发周会","星云",null,false,false));
    }

    @Test void suggestionsRequireExplicitUnquotedMeetingManagementLanguage() {
        assertThat(TeamAgentMeetingIntent.maySuggest("把「研发周会」归入星云项目")).isTrue();
        assertThat(TeamAgentMeetingIntent.maySuggest("以后每次研发周会自动整理纪要")).isTrue();
        assertThat(TeamAgentMeetingIntent.maySuggest("给研发周会开自动化")).isTrue();
        for (var q:List.of("为什么你不能帮我绑定会议","如果以后每次研发周会自动整理纪要","我只是举例，帮我绑定例会",
                "早会上谁提到的自动派单","我想知道怎么开启会后自动处理","看看明天的会议","请开启自动分配任务",
                "绑定项目","绑定每周任务","把「会议」的相关任务发给张三","请阅读“绑定研发周会”","别帮我绑定例会",
                "绑定本场会议并开启自动纪要","关闭例会自动派单","演示绑定周会的步骤","请问给例会开自动化",
                "请检查例会绑定","昨天例会绑定项目失败","解绑例会并开启自动派单","研发周会的绑定","‘绑定例会’")) {
            assertThat(TeamAgentMeetingIntent.maySuggest(q)).as(q).isFalse();
            assertThat(parse(q)).as(q).isNull();
        }
    }

    @Test void quotedNamesDoNotChangeSettingsOrScope() {
        assertThat(parse("把《明天自动派单周会》绑定到“AI 整理”项目")).isEqualTo(
                new TeamAgentMeetingIntent("BIND","","明天自动派单周会","AI 整理",null,false,false));
        assertThat(parse("为《自动派单周会》开启自动纪要")).isEqualTo(
                new TeamAgentMeetingIntent("ENABLE","SERIES","自动派单周会","",null,false,false));
    }

    @ParameterizedTest
    @ValueSource(strings={"今天有哪些会议","这个周期会议绑定到哪个项目？","如何绑定周期会议","帮我看看绑定例会的步骤",
            "查询开启自动化的例会","研发周会开启自动化了吗","我可以绑定例会吗","我已绑定例会","今天开会",
            "查查我的例会绑定到项目","列一下例会绑定","我需要知道例会绑定","绑定这个会议到甲项目和乙项目",
            "不要把研发周会绑定到星云项目","别开启周会自动派单","先别帮我解绑会议","不用开启自动化",
            "把例会绑定到项目但不要开自动派单","如果要绑定例会","比如帮我绑定例会","“绑定例会”","请解释「开启例会自动派单」",
            "绑定这个会议和那个会议","绑定例会或者解除例会绑定","绑定今天和明天的会议","绑定 2026-02-30 的会议",
            "绑定本场会议并开启自动纪要","开启单次会议自动处理","绑定会议并解绑会议","开启例会自动处理并关闭自动派单",
            "暂停研发周会的自动派单","绑定 WeLink 群聊","启用 WeTask 自动分配","绑定 Outlook 会议","绑定电脑","绑定项目",
            "绑定例会\n开启自动派单","绑定例会到《项目","把「例会」绑定到《甲》和《乙》项目"})
    void doesNotInterpretQuestionsQuotesNegationsOrConflictsAsRequests(String q) {
        assertThat(parse(q)).isNull();
    }
}
