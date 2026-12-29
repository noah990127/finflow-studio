package com.finflow.studio.teamops;

import org.junit.jupiter.api.Test;
import java.time.*;
import static org.assertj.core.api.Assertions.*;

class TeamMeetingLookupTest {
    private final ZonedDateTime now=ZonedDateTime.parse("2026-12-31T23:00:00+08:00[Asia/Shanghai]");
    @Test void topicIsALiteralWithinTheExistingTimeAndAccessFilters() {
        assertThat(TeamMeetingLookup.topic("本周和数据组件有关的会议有哪些？")).isEqualTo("数据组件");
        assertThat(TeamMeetingLookup.topic("明天关于A%_的会议")).isEqualTo("A%_");
        assertThat(TeamMeetingLookup.topic("今天有哪些会议？")).isEmpty();
        assertThatThrownBy(()->TeamMeetingLookup.topic("和采购有关的会议以及与审计有关的例会"))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void parseChineseDatesAcrossYearAndWeekBoundaries() {
        var current=TeamMeetingLookup.window("看一下我现在有哪些会议",now);
        assertThat(current.start()).isEqualTo(now.toInstant());
        assertThat(current.end()).isEqualTo(Instant.parse("2026-12-31T16:00:00Z"));
        var afternoon=TeamMeetingLookup.window("明天下午有会吗",now);
        assertThat(afternoon.start()).isEqualTo(Instant.parse("2027-01-01T04:00:00Z"));
        assertThat(afternoon.end()).isEqualTo(Instant.parse("2027-01-01T10:00:00Z"));
        var week=TeamMeetingLookup.window("下周二的日程",now);
        assertThat(week.day()).isEqualTo(LocalDate.of(2027,1,5));
        assertThat(TeamMeetingLookup.window("下一场会议",now).next()).isTrue();
        assertThat(TeamMeetingLookup.window("2026年12月30日开会吗",now).day()).isEqualTo(now.toLocalDate().minusDays(1));
        assertThatThrownBy(()->TeamMeetingLookup.window("2026-02-30会议",now)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->TeamMeetingLookup.window("今天和明天的日程",now)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void distinguishAWeekOfMeetingsFromUnrelatedConversation() {
        var week=TeamMeetingLookup.window("这周会议有哪些",now);
        assertThat(Duration.between(week.start(),week.end()).toDays()).isEqualTo(7);
        assertThat(TeamMeetingLookup.matches("我现在有机会吗")).isFalse();
        assertThat(TeamMeetingLookup.matches("我今天有几个会？")).isTrue();
    }

    @Test void modelCanOnlyChooseOneKnownReadTool() {
        var json=tools.jackson.databind.json.JsonMapper.builder().build();
        assertThat(TeamExecutionModel.parseRoute(json.readTree("{\"tool\":\"MEETINGS\"}")))
                .isEqualTo(TeamExecutionModel.Route.MEETINGS);
        for (var payload:new String[]{"{\"tool\":\"MEETINGS\",\"owner\":\"another\"}",
                "{\"tool\":\"employee.add\"}","{\"tool\":42}","[]","{\"tenant\":\"FOCUS\"}"})
            assertThatThrownBy(()->TeamExecutionModel.parseRoute(json.readTree(payload))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void useLocalMidnightEvenOnShortDays() {
        var dst=ZonedDateTime.parse("2026-03-08T11:00:00-04:00[America/New_York]");
        var day=TeamMeetingLookup.window("今天的日程",dst);
        assertThat(Duration.between(day.start(),day.end()).toHours()).isEqualTo(23);
    }
}
