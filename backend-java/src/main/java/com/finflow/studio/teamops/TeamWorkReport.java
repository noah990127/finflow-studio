package com.finflow.studio.teamops;

import java.time.ZonedDateTime;
import java.util.*;
import java.util.stream.Collectors;

/** A scoped, repeatable-read report. Only visible task projections, no private inbox, files or employee profiles. */
public record TeamWorkReport(String heading, String scope, String period, String zone, String through, String highlight,
                             long updated, long added, long progressed, long submitted, long accepted, long returned,
                             long open, long overdue, long blocked, long reviewing, List<Section> sections) {
    static final int LIMIT=6;
    public record Section(String kind,String title,long total,List<Item> items) {}
    public record Item(String id, String title, String owner, String project, String status, String priority,
                       int progress, String due, String change, String note, String next, String reason) {}
    private static String name(String value,String blank,Map<String,String> labels) {
        return "~".equals(value)?blank:labels.getOrDefault(value,"已筛选");
    }
    static String excerpt(String value,int limit) {
        if (value==null) return "";
        String line=value.replaceAll("[\\p{Cntrl}\\p{Cf}\\p{Z}]+"," ").strip();
        return line.codePointCount(0,line.length())<=limit?line:line.substring(0,line.offsetByCodePoints(0,limit))+"…";
    }

    static TeamWorkReport create(TeamDirectory.Directory data, String filter, String unit,String project,String owner,
                                 boolean mine, ZonedDateTime start,ZonedDateTime end, ZonedDateTime horizon,
                                 TaskModels.Page page, Map<String,Long> events,List<Section> sections) {
        var labels=new StringJoiner(" · ").add(data.tenant().name()).add(mine?"与我相关的任务":"我可见的团队任务");
        if (!unit.isBlank()) labels.add(name(unit,"未设部门",data.units().stream().collect(Collectors.toMap(TeamDirectory.Unit::id,TeamDirectory.Unit::name))));
        if (!project.isBlank()) labels.add(name(project,"未关联项目",data.projects().stream().collect(Collectors.toMap(TeamDirectory.Project::id,TeamDirectory.Project::name))));
        if (!owner.isBlank()) labels.add(name(owner,"待分派",data.members().stream().collect(Collectors.toMap(TeamDirectory.Member::username,TeamDirectory.Member::displayName))));
        var counts=page.counts();
        var brief=new StringBuilder();
        if (page.total()==0) brief.append("本期没有可见的正式任务更新。");
        else brief.append("本期 ").append(page.total()).append(" 项有更新，验收通过 ").append(events.getOrDefault("ACCEPT",0L))
                .append(" 项，退回 ").append(events.getOrDefault("RETURN",0L)).append(" 项。");
        // Report urgency even when nobody edited the underlying task this period.
        var attention=sections.stream().filter(s->Set.of("HELP","REVIEW","DUE").contains(s.kind())).findFirst().orElse(null);
        if (attention!=null) {
            var first=attention.items().getFirst();
            brief.append("建议先").append(switch (attention.kind()) {
                case "HELP" -> "协调"; case "REVIEW" -> "核对验收"; default -> "确认交付安排";
            }).append("「").append(excerpt(first.title(),52)).append("」");
            if (!first.reason().isEmpty()) brief.append("（").append(first.reason()).append("）");
            brief.append("。");
        } else if (counts.get("OPEN")>0) {
            brief.append("当前未结 ").append(counts.get("OPEN")).append(" 项，关注后续节点。");
        } else if (page.total()==0) brief.append("当前范围也没有未结任务，可核对组织和筛选条件。");
        String heading=switch(filter){
            case "DAILY" -> "日报草稿 · 今天更新";
            case "THIS_WEEK" -> "周报草稿 · 本周更新（周一至今）";
            default -> "周报草稿 · 最近七天更新";
        };
        return new TeamWorkReport(heading,labels.toString(),start.toLocalDate()+" 至 "+end.toLocalDate(),
                end.getZone().getId(),horizon.minusDays(1).toLocalDate().toString(),brief.toString(),page.total(),
                events.getOrDefault("CONFIRM",0L),events.getOrDefault("PROGRESS",0L),events.getOrDefault("SUBMIT",0L),
                events.getOrDefault("ACCEPT",0L),events.getOrDefault("RETURN",0L),counts.get("OPEN"),counts.get("OVERDUE"),
                counts.get("BLOCKED"),counts.get("SUBMITTED"),sections);
    }
}
