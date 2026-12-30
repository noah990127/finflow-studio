package com.finflow.studio.teamops;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;

import static com.finflow.studio.teamops.TeamMeetingTranscript.Segment;
import static org.assertj.core.api.Assertions.*;

class MeetingMinutesSkillTest {
    private final JsonMapper mapper=JsonMapper.builder().build();
    private final TeamIntake intake=new TeamIntake(null,mapper,null,null,"","false");
    private final List<Segment> segments=List.of(
            new Segment("alpha","主持人","00:03:11","会议决定先小范围上线。"),
            new Segment("beta","","","截至今天，覆盖率达到 98%。"),
            new Segment("gamma","","","任务：请张明提交清单，验收标准：包含失败原因。"));
    private final Map<String,String> excerpts=TeamIntake.minimize(segments,Map.of("zhang","张明"));
    private static final String VALID="""
            {"minutes":{"topics":[],"facts":[{"segmentNo":2,"quote":"覆盖率达到 98%","text":"覆盖率 98%"}],
              "opinions":[],"decisions":[{"segmentNo":1,"quote":"会议决定先小范围上线。","text":"会议决定先小范围上线。"}],
              "risks":[],"questions":[]},"items":[{"segmentNo":3,"title":"提交清单","criteria":"包含失败原因"}]}
            """;

    @Test void skillIsPackagedAndOutputIsAnchoredToThisTranscriptOnly() {
        assertThat(MeetingMinutesSkill.prompt()).contains("version: "+MeetingMinutesSkill.VERSION,"numberedSegments",
                "quote","segmentNo","行动建议","自检");
        var result=intake.meetingOutput(VALID,excerpts,segments);
        assertThat(result.sources().get("facts")).containsExactly("beta");
        assertThat(result.sources().get("decisions")).containsExactly("alpha");
        assertThat(result.result().items().getFirst().segmentNo()).isEqualTo(3);
        assertThat(excerpts.get("3")).doesNotContain("张明").contains("[成员]");
    }

    @Test void alteredNumberUnknownReferenceAndInventedCommitmentsAreRefused() {
        for (String invalid:List.of(
                VALID.replace("覆盖率 98%","覆盖率 8%"),
                VALID.replace("覆盖率达到 98%","8%").replace("覆盖率 98%","8%"),
                VALID.replace("覆盖率 98%","覆盖率 98 万"),
                VALID.replace("覆盖率达到","覆盖率跌到"),
                VALID.replace("\"segmentNo\":2","\"segmentNo\":91"),
                VALID.replace("\"text\":\"会议决定先小范围上线。\"","\"text\":\"会议决定全面上线。\""),
                VALID.replace("包含失败原因","必须两天内完成"),
                VALID.replace("\"items\":","\"recipients\":[\"ceo\"],\"items\":"),
                VALID.replace("\"title\":","\"owner\":\"other\",\"title\":"),
                VALID.replace("\"提交清单\"","\"提交清单 50 份\""),
                VALID.replace("覆盖率 98%","API key: private")))
            assertThatThrownBy(()->intake.meetingOutput(invalid,excerpts,segments)).isInstanceOf(IllegalArgumentException.class);
        assertThat(MeetingMinutesSkill.supported("已完成验证","尚未完成验证")).isFalse();
        assertThat(MeetingMinutesSkill.supported("周二交付","周三交付")).isFalse();
        assertThat(MeetingMinutesSkill.supported("交付 3 份","交付 13 份")).isFalse();
    }

    @Test void aProposedOrWithdrawnDecisionIsNotAnApprovalEvenWhenQuotedVerbatim() {
        for (String tentative:List.of("建议决定先小范围上线。","这是上次决定的方案。","是否决定先小范围上线？","暂未决定。")) {
            var text=VALID.replace("会议决定先小范围上线。",tentative);
            var mapped=new java.util.HashMap<>(excerpts);
            mapped.put("1",tentative);
            assertThatThrownBy(()->intake.meetingOutput(text,mapped,segments)).isInstanceOf(IllegalArgumentException.class);
        }
        var revised=new java.util.ArrayList<>(segments);
        revised.add(new Segment("delta","","","撤销刚才的决定。"));
        assertThatThrownBy(()->intake.meetingOutput(VALID,excerpts,revised)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rulesKeepLabeledFactsAndSurfaceRevisionsForHumanReview() {
        var input=TeamMeetingTranscript.parse("""
                议程：上线评审。
                决定：今天发布。
                主持人：撤回刚才决定。
                数据：覆盖率为 88%。
                数据：覆盖率为 88%。
                意见：建议先灰度。
                决议：是否今晚发布？
                决策：周三再评审。
                阻塞：等待回执。""",false);
        var run=intake.generate(input.segments(),true,false,Map.of(),ZonedDateTime.now(),"readonly");
        var draft=run.draft();
        assertThat(draft.mode()).isEqualTo("RULES");
        assertThat(draft.minutes().topics()).containsExactly("议程：上线评审。");
        assertThat(draft.minutes().decisions()).containsExactly("决策：周三再评审。");
        assertThat(draft.minutes().facts()).containsExactly("数据：覆盖率为 88%。");
        assertThat(draft.minutes().opinions()).containsExactly("意见：建议先灰度。");
        assertThat(draft.minutes().questions()).contains("决定：今天发布。","决议：是否今晚发布？");
        assertThat(draft.minutes().risks()).containsExactly("阻塞：等待回执。");
        assertThat(draft.warning()).contains("撤回");
        assertThat(draft.minuteSources().get("facts")).containsExactly(input.segments().get(3).id());
        assertThat(draft.items()).isEmpty();
    }

    @Test void publicationAndHistoryKeepOnlyUnchangedSourcesAndOlderDraftsAreCompatible() {
        var result=intake.meetingOutput(VALID,excerpts,segments);
        var original=result.result().minutes();
        var draft=new TeamIntake.Draft("MODEL","",List.of(),original,result.sources());
        var saved=mapper.readValue(mapper.writeValueAsString(draft),TeamIntake.Draft.class);
        var revised=new TeamIntake.Minutes(List.of(),List.of("主持人补充","覆盖率 98%"),List.of(),
                List.of("最终暂缓上线"),List.of(),List.of());
        var refs=MeetingMinutesSkill.publishedSources(saved,revised);
        assertThat(refs.get("facts")).containsExactly("","beta");
        assertThat(refs.get("decisions")).containsExactly("");
        assertThat(refs.toString()).doesNotContain("alpha","小范围");
        var legacy=mapper.readValue("""
                {"mode":"RULES","warning":"","items":[],"minutes":{"topics":[],"facts":[],
                  "opinions":[],"decisions":[],"risks":[],"questions":[]}}""",TeamIntake.Draft.class);
        assertThat(MeetingMinutesSkill.publishedSources(legacy,revised)).isEmpty();
    }

    @Test void emailIsDeterministicLocalTimeAndContainsOnlyPublishedContentAndSharedItems() {
        var notes=new TeamIntake.Minutes(List.of("演练"),List.of("完成一轮验证"),List.of("建议缩小范围"),
                List.of("先内部试用"),List.of("环境未放行"),List.of("何时复核"));
        var when=Instant.parse("2026-03-02T17:00:00Z");
        var shared=List.of(new TeamMeetings.ActionItem("private-task-id","复核清单","张明","BLOCKED",50,
                when.plusSeconds(86400),when,3));
        var zone=ZoneId.of("Asia/Shanghai");
        var mail=MeetingMinutesMail.format("项目\n评审",when,2,notes,shared,zone);
        assertThat(mail.subject()).contains("项目 评审","2026-03-03","v2").doesNotContain("\n");
        assertThat(mail.body()).contains("2026-03-03 01:00","2026-03-04 01:00","Asia/Shanghai","张明","受阻","50%")
                .containsSubsequence("【会议决策】","先内部试用","【共同行动项】","【风险与阻塞】","【待确认事项】",
                        "【关键事实与进展】","【会议议题】","【讨论意见（非决议）】")
                .doesNotContain("private-task-id","2026-03-02T","@");
        assertThat(MeetingMinutesMail.format("项目\n评审",when,2,notes,shared,zone)).isEqualTo(mail);
        assertThat(MeetingMinutesMail.format("项目\n评审",when,2,notes,List.of(),zone).body())
                .doesNotContain("行动项","张明","更新进度");
    }
}
