package com.finflow.studio.teamops;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.*;

class TeamNoticePolicyTest {
    private final TeamNoticePolicy policy = new TeamNoticePolicy("Asia/Shanghai", "2,3,4,5", "1,3,7", 3, 24, 48);
    private final Instant monday = Instant.parse("2026-12-14T03:00:00Z");

    @Test void appliesLocalCalendarDaysAndElapsedEscalationBoundaries() {
        assertThat(policy.reminder("PENDING_CLAIM", "P1", monday, monday.plus(Duration.ofDays(3)), monday)).isEqualTo("DUE_3");
        assertThat(policy.reminder("PENDING_CLAIM", "P1", monday, monday.plus(Duration.ofHours(13)), monday)).isEqualTo("DUE_1");
        assertThat(policy.reminder("PENDING_CLAIM", "P1", monday, monday.plus(Duration.ofHours(12)), monday)).isEqualTo("DUE_TODAY");
        assertThat(policy.reminder("IN_PROGRESS", "P1", monday, monday, monday.plusSeconds(1))).isEqualTo("OVERDUE");
        assertThat(policy.reminder("IN_PROGRESS", "P1", monday, monday, monday.plus(Duration.ofDays(1)))).isEqualTo("OVERDUE_PROJECT");
        assertThat(policy.reminder("IN_PROGRESS", "P1", monday, monday, monday.plus(Duration.ofDays(3)))).isEqualTo("OVERDUE_DEPARTMENT");
        assertThat(policy.reminder("IN_PROGRESS", "P1", monday, monday, monday.plus(Duration.ofDays(8)))).isEqualTo("OVERDUE_CRITICAL");
        assertThat(policy.reminder("ACCEPTED", "P1", monday, monday, monday.plus(Duration.ofDays(8)))).isNull();
        assertThat(policy.reminder("DRAFT", "P1", monday, monday, monday.plus(Duration.ofDays(8)))).isNull();
    }

    @Test void usesWeekdaysForStalenessAndSeparateBlockedAndReviewTimeouts() {
        assertThat(policy.staleBefore("P0", monday)).isEqualTo(Instant.parse("2026-12-10T03:00:00Z"));
        assertThat(policy.staleBefore("P0", monday.minus(Duration.ofDays(1))))
                .isEqualTo(policy.staleBefore("P0", monday.minus(Duration.ofDays(2))))
                .isBefore(Instant.parse("2026-12-10T03:00:00Z"));
        assertThat(policy.staleBefore("P3", monday)).isEqualTo(Instant.parse("2026-12-07T03:00:00Z"));
        assertThat(policy.reminder("IN_PROGRESS", "P0", monday.minus(Duration.ofDays(4)), null, monday)).isEqualTo("STALE");
        assertThat(policy.reminder("IN_PROGRESS", "P0", monday.minus(Duration.ofDays(3)), null, monday)).isNull();
        assertThat(policy.reminder("BLOCKED", "P0", monday, null, monday.plus(Duration.ofDays(1)))).isEqualTo("BLOCKED_ESCALATION");
        assertThat(policy.reminder("SUBMITTED", "P0", monday, monday, monday.plus(Duration.ofDays(1)))).isNull();
        assertThat(policy.reminder("SUBMITTED", "P0", monday, monday, monday.plus(Duration.ofDays(2)))).isEqualTo("REVIEW_DUE");
        assertThatThrownBy(() -> new TeamNoticePolicy("UTC","2,3,4,5","3,1,7",3,24,24))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
