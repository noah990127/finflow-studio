package com.finflow.studio.teamops;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Set;

/** Shared by the dashboard and the reminder worker. Durations are measured in UTC,
 * calendar-day reminders and weekdays use the organization's deployment time zone. */
@Component
public class TeamNoticePolicy {
    private final ZoneId zone;
    private final int[] staleDays;
    private final int[] escalation;
    private final int advance;
    private final Duration blockedAfter;
    private final Duration reviewAfter;
    private static final Set<String> STALE_STATES =
            Set.of("IN_PROGRESS", "BLOCKED", "RETURNED_FOR_REVISION", "PENDING_CLAIM");

    public TeamNoticePolicy(@Value("${finflow.teamops.zone:Asia/Shanghai}") String zone,
                            @Value("${finflow.teamops.stale-days:2,3,4,5}") String stale,
                            @Value("${finflow.teamops.escalation-days:1,3,7}") String overdue,
                            @Value("${finflow.teamops.due-days:3}") int advance,
                            @Value("${finflow.teamops.blocked-hours:24}") int blockedHours,
                            @Value("${finflow.teamops.review-hours:24}") int reviewHours) {
        this.zone = ZoneId.of(zone);
        this.staleDays = days(stale, 4);
        this.escalation = days(overdue, 3);
        if (escalation[0] >= escalation[1] || escalation[1] >= escalation[2]
                || advance < 1 || advance > 90 || blockedHours < 1 || reviewHours < 1) {
            throw new IllegalArgumentException("请检查 TeamOps 提醒时间和逾期升级配置");
        }
        this.advance = advance;
        this.blockedAfter = Duration.ofHours(blockedHours);
        this.reviewAfter = Duration.ofHours(reviewHours);
    }

    private static int[] days(String value, int size) {
        int[] result = Arrays.stream(value.split(",")).map(String::trim).mapToInt(Integer::parseInt).toArray();
        if (result.length != size || Arrays.stream(result).anyMatch(d -> d < 1 || d > 365)) {
            throw new IllegalArgumentException("TeamOps 提醒天数配置无效");
        }
        return result;
    }

    public ZoneId zone() { return zone; }
    public int dueDays() { return advance; }

    public Instant staleBefore(String priority, Instant now) {
        int count = staleDays[switch (priority) { case "P0" -> 0; case "P1" -> 1; case "P2" -> 2; default -> 3; }];
        var cutoff = now.atZone(zone);
        // Freeze at Friday close over the weekend. A Saturday scan must not add a working day.
        int weekday = cutoff.getDayOfWeek().getValue();
        if (weekday > 5) {
            cutoff = cutoff.toLocalDate().minusDays(weekday - 6).atStartOfDay(zone).minusNanos(1000);
        }
        while (count > 0) {
            cutoff = cutoff.minusDays(1);
            if (cutoff.getDayOfWeek().getValue() <= 5) count--;
        }
        return cutoff.toInstant();
    }

    // After an outage, send the current level only. A submission waits on the reviewer,
    // so do not chase the previous owner while acceptance is pending.
    String reminder(String status, String priority, Instant updated, Instant due, Instant now) {
        if (status.equals("SUBMITTED")) return now.isBefore(updated.plus(reviewAfter)) ? null : "REVIEW_DUE";
        if (!STALE_STATES.contains(status) && !Set.of("EXTENSION_REQUESTED", "UNASSIGNED", "REJECTED_CLAIM").contains(status)) {
            return null;
        }
        if (due != null) {
            if (now.isAfter(due)) {
                long late = Duration.between(due, now).toDays();
                if (late >= escalation[2]) return "OVERDUE_CRITICAL";
                if (late >= escalation[1]) return "OVERDUE_DEPARTMENT";
                if (late >= escalation[0]) return "OVERDUE_PROJECT";
                return "OVERDUE";
            }
            long days = ChronoUnit.DAYS.between(now.atZone(zone).toLocalDate(), due.atZone(zone).toLocalDate());
            if (days == 0) return "DUE_TODAY";
            if (days == 1) return "DUE_1";
            if (days == advance) return "DUE_" + advance;
        }
        if (status.equals("BLOCKED") && !now.isBefore(updated.plus(blockedAfter))) return "BLOCKED_ESCALATION";
        if (STALE_STATES.contains(status) && !updated.isAfter(staleBefore(priority, now))) return "STALE";
        return null;
    }
}
