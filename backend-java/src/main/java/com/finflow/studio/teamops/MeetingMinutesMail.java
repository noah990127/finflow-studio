package com.finflow.studio.teamops;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Deterministic, plain-text Outlook body. No transcript, unpublished proposal, directory or model access. */
record MeetingMinutesMail(String subject, String body) {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd", Locale.ROOT);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT);

    static MeetingMinutesMail format(String name, Instant heldAt, int version, TeamIntake.Minutes notes,
                                     List<TeamMeetings.ActionItem> shared, ZoneId zone) {
        var title = line(name);
        var date = heldAt.atZone(zone);
        var subject = "会议纪要 · " + title + "｜" + DATE.format(date) + " · v" + version;
        var body = new StringBuilder("各位同事好，\n\n")
                .append("《").append(title).append("》的会议纪要已确认，请查阅。\n")
                .append("会议时间　").append(TIME.format(date)).append("（").append(zone.getId()).append("）\n")
                .append("纪要版本　v").append(version).append("\n\n");
        var counts = new ArrayList<String>();
        if (!notes.decisions().isEmpty()) counts.add("决策 " + notes.decisions().size() + " 项");
        if (!shared.isEmpty()) counts.add("共同行动项 " + shared.size() + " 项");
        if (!notes.risks().isEmpty()) counts.add("风险 " + notes.risks().size() + " 项");
        if (!notes.questions().isEmpty()) counts.add("待确认 " + notes.questions().size() + " 项");
        if (!counts.isEmpty()) body.append(String.join("　·　",counts)).append("\n\n");

        section(body,"会议决策",notes.decisions());
        if (!shared.isEmpty()) {
            body.append("【共同行动项】\n");
            for (int i=0;i<shared.size();i++) {
                var task=shared.get(i);
                var owner=line(task.owner());
                body.append(i+1).append(". ").append(line(task.title())).append("\n")
                        .append("   负责人　").append(owner.isEmpty()?"待分派":owner)
                        .append("　｜　截止　").append(task.dueAt()==null?"待确认":TIME.format(task.dueAt().atZone(zone))).append("\n")
                        .append("   进展　").append(status(task.status())).append(" · ").append(task.progress()).append("%")
                        .append("　｜　任务版本 v").append(task.version()).append("\n");
            }
            body.append("\n");
        }
        section(body,"风险与阻塞",notes.risks());
        section(body,"待确认事项",notes.questions());
        section(body,"关键事实与进展",notes.facts());
        section(body,"会议议题",notes.topics());
        section(body,"讨论意见（非决议）",notes.opinions());
        if (!shared.isEmpty()) body.append("请各负责人在工作台更新进度。如有阻塞，请注明影响和需要的支持。\n");
        body.append("如需更正，请回复主持人并注明对应条目与依据。谢谢。");
        return new MeetingMinutesMail(subject,body.toString());
    }

    private static String line(String value) {
        return value == null ? "" : value.replaceAll("[\\p{Cc}\\p{Zl}\\p{Zp}\\u202a-\\u202e\\u2066-\\u2069]+"," ").strip();
    }

    private static void section(StringBuilder body,String label,List<String> values) {
        if (values.isEmpty()) return;
        body.append("【").append(label).append("】\n");
        for (int i=0;i<values.size();i++) body.append(i+1).append(". ").append(line(values.get(i))).append("\n");
        body.append("\n");
    }

    private static String status(String value) {
        return switch (value) {
            case "UNASSIGNED" -> "待分派";
            case "PENDING_CLAIM" -> "待领取";
            case "REJECTED_CLAIM" -> "已拒领";
            case "EXTENSION_REQUESTED" -> "申请延期";
            case "IN_PROGRESS" -> "进行中";
            case "BLOCKED" -> "受阻";
            case "SUBMITTED" -> "待验收";
            case "RETURNED_FOR_REVISION" -> "已退回";
            case "ACCEPTED" -> "已验收";
            default -> "请核对状态";
        };
    }
}
