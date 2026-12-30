package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.regex.Pattern;

import static com.finflow.studio.teamops.TaskRules.clean;

/** Read-side meeting tool. Never dispatch a device command, read a transcript or infer an employee from a name. */
@Service
public class TeamMeetingLookup {
    public record Entry(String title, Instant start, Instant end, String meetingId, String source) {}
    public record Result(String label, String zone, Instant start, Instant end, String deviceDay,
                         boolean next, List<Entry> items, boolean truncated, String related, String topic) {
        Result withFocus(String text) { return new Result(label,zone,start,end,deviceDay,next,items,truncated,text,topic); }
    }
    record Window(String label, Instant start, Instant end, LocalDate day, boolean next) {}
    private final TeamDirectory directory;
    private final TeamMeetings meetings;
    private final EnterprisePolicy policy;
    private final EnterpriseCalendarBindings calendar;
    private final ZoneId zone;

    TeamMeetingLookup(TeamDirectory directory, TeamMeetings meetings, EnterprisePolicy policy,
                      EnterpriseCalendarBindings calendar, TeamNoticePolicy time) {
        this.directory=directory;
        this.meetings=meetings;
        this.policy=policy;
        this.calendar=calendar;
        this.zone=time.zone();
    }

    private static final Pattern SUBJECT=Pattern.compile(
            "会议|日程|例会|晨会|早会|晚会|周会|月会|开会|开(?:什么|哪些|几场|几个|多少场|多少个|一场|一个)会[吗呢么？?\\s]*$|有(?:什么|哪些|几场|几个|多少场|多少个|多少|一场|一个|个|场|要开的|需要参加的)?会[吗呢么？?\\s]*$|哪些会|下一?场会|下个会|meeting\\b|meetings\\b|calendar\\b|schedule\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DATE=Pattern.compile("(?<!\\d)(?:(\\d{4})[-/年])?(\\d{1,2})[-/月](\\d{1,2})[日号]?(?!\\d)");
    private static final Pattern RELATIVE=Pattern.compile(
            "今天|今日|明天|明日|后天|昨天|昨日|前天|本周|下周|这周|上周|本星期|这星期|下星期|上星期|tomorrow|yesterday|today|(?:this|next|last) week");
    static boolean mentions(String q) { return SUBJECT.matcher(q).find(); }
    private static final Pattern LAST = Pattern.compile(
            "(?:上次|上一场|上一次|上回)的?\\s*(.{0,80}?(?:会议|例会|周会|晨会|早会|月会))\\s*(?:都|主要)?(?:讨论|说|讲|决定|聊)(?:过|了)?(?:什么|啥|哪些(?:事|议题|内容)?)[？?。]*$");
    private static final Pattern TOPIC = Pattern.compile(
            "(?:和|与|关于|有关|主题包含|标题包含)\\s*[「“\"]?([^「」“”\"，。？?]{1,80}?)[」”\"]?\\s*(?:(?:有关|相关)的?|的?(?=会议|日程|例会|晨会|周会|月会))");
    static String topic(String input) {
        var match=TOPIC.matcher(input);
        if (!match.find()) return "";
        String title=match.group(1).strip();
        if (title.isEmpty() || match.find()) throw new IllegalArgumentException("请指定一个会议标题关键词。");
        return title;
    }
    static boolean matches(String q) {
        return SUBJECT.matcher(q).find() && !q.matches("(?s).*(?:会议纪要|任务|待办|逾期|交办|进展|工作周报|周会报告|行动项).*");
    }
    private static IllegalArgumentException rangeError() {
        return new IllegalArgumentException("请指定一天或一周，例如“明天下午有哪些会议”“下周的日程”或“2026-12-18 的会议”。");
    }
    static Window window(String input, ZonedDateTime now) {
        String q=input.toLowerCase(Locale.ROOT);
        var today=now.toLocalDate();
        var day=today;
        var dates=DATE.matcher(q);
        var relative=RELATIVE.matcher(q);
        boolean next=q.matches("(?s).*(下一场|下一次|下一个会|下个会|下场会|next meeting).*");
        boolean future=q.matches("(?s).*(现在|当前|接下来|稍后|还有|即将|待开|upcoming|now\\b).*");
        int days=1;
        if (q.matches("(?s).*(本月|上月|下月|个月|今年|季度|近.{1,3}天|未来.{1,3}天|\\d+[点时]|\\d+:\\d+).*")) throw rangeError();
        if (dates.find()) {
            try {
                day=LocalDate.of(dates.group(1)==null ? today.getYear() : Integer.parseInt(dates.group(1)),
                        Integer.parseInt(dates.group(2)),Integer.parseInt(dates.group(3)));
            } catch (DateTimeException e) { throw rangeError(); }
            if (dates.find() || relative.find()) throw rangeError();
        } else if (relative.find()) {
            var token=relative.group();
            day=switch (token) {
                case "今天","今日","today" -> today;
                case "明天","明日","tomorrow" -> today.plusDays(1);
                case "后天" -> today.plusDays(2);
                case "昨天","昨日","yesterday" -> today.minusDays(1);
                case "前天" -> today.minusDays(2);
                default -> {
                    days=7;
                    yield today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                            .plusWeeks(token.startsWith("下") || token.startsWith("next") ? 1 :
                                    token.startsWith("上") || token.startsWith("last") ? -1 : 0);
                }
            };
            if (relative.find()) throw rangeError();
        } else if (q.contains("明早") || q.contains("明晚")) day=today.plusDays(1);
        else if (next || q.contains("接下来") || q.contains("近期") || q.contains("最近")) days=7;
        var weekday=Pattern.compile("(?:周|星期)([一二三四五六日天])").matcher(q);
        if (weekday.find()) {
            day=day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    .plusDays(Math.min(6,"一二三四五六日天".indexOf(weekday.group(1))));
            if (weekday.find()) throw rangeError();
            days=1;
        }
        boolean am=q.matches("(?s).*(上午|早上|今早|明早|morning).*");
        boolean pm=q.matches("(?s).*(下午|afternoon).*");
        boolean evening=q.matches("(?s).*(晚上|今晚|明晚|evening).*");
        if ((am?1:0)+(pm?1:0)+(evening?1:0) > (days==1 ? 1 : 0)) throw rangeError();
        var from=day.atTime(pm ? 12 : evening ? 18 : 0,0).atZone(now.getZone()).toInstant();
        var end=am || pm ? day.atTime(am ? 12 : 18,0).atZone(now.getZone()).toInstant()
                : day.plusDays(days).atStartOfDay(now.getZone()).toInstant();
        if ((next || future) && from.isBefore(now.toInstant())) from=now.toInstant();
        if (day.getYear()<1970 || !end.isAfter(from)) throw rangeError();
        String label=day+(days>1 ? " 至 "+day.plusDays(days-1) : am ? " 上午" : pm ? " 下午" : evening ? " 晚上" : "");
        if (from.equals(now.toInstant())) label+=" · 从现在起";
        if (next) label+=" · 下一场";
        return new Window(label,from,end,day,next);
    }

    // Team and personal lookups share one visibility filter and time window.
    boolean append(TeamDirectory.Scope scope, Window w, String project, String unit, String keyword, List<Entry> rows) {
        String tenant=scope.tenant();
        boolean linked=false;
        if (policy.enabled(tenant,"outlook")) {
            String employee=null;
            try { employee=policy.employeeId(tenant,scope.actor()); }
            catch (AccessDeniedException unavailable) { /* No personal mapping. Keep local records available. */ }
            if (employee!=null) {
                linked=true;
                for (var event : calendar.inWindow(scope,EnterpriseAgenda.digest(employee),w.start(),w.end(),project,unit,keyword)) {
                    if (!w.next() || !event.startsAt().isBefore(w.start()))
                        rows.add(new Entry(event.title(),event.startsAt(),event.endsAt(),"","Outlook"));
                }
            }
        }
        rows.addAll(meetings.scheduled(scope,w.start(),w.end(),project,unit,keyword));
        return linked;
    }

    @Transactional(readOnly=true)
    public TaskModels.Brief read(String tenant,String input,String unitId,String projectId,String owner) {
        var scope=directory.scope(tenant);
        String unit=clean(unitId), project=clean(projectId);
        if (!clean(owner).isEmpty() && !scope.actor().equals(owner))
            throw new IllegalArgumentException("只能查询本人的日程，请清除负责人筛选。");
        if (!unit.isEmpty() && !scope.knownUnits().contains(unit) || !project.isEmpty() && !scope.inProject(project))
            throw TeamDirectory.denied();
        var now=ZonedDateTime.now(zone);
        var previous=LAST.matcher(input);
        if (previous.find()) {
            String title=previous.group(1).strip();
            var notes=meetings.latestPublished(scope,now.toInstant(),project,unit,title);
            String answer=notes.orElse("在可查看的已发布纪要中未找到标题包含“"+title+"”的历史会议。");
            return new TaskModels.Brief(answer,now.toInstant(),"MEETINGS",List.of(),
                    "按开会时间选择最近一场标题匹配的已发布纪要，未读取转写",unit,project,"");
        }
        var keyword=topic(input);
        var w=window(input,now);
        var rows=new ArrayList<Entry>();
        boolean linked=append(scope,w,project,unit,keyword,rows);
        rows.sort(Comparator.comparing(Entry::start));
        boolean scoped=!project.isEmpty() || !unit.isEmpty();
        var items=rows.stream().limit(w.next() ? 1 : 50).toList();
        String deviceDay=scoped ? "" : w.start().atZone(zone).toLocalDate().toString();
        String label=w.label()+(keyword.isEmpty() ? "" : " · 标题包含“"+keyword+"”");
        var result=new Result(label,zone.getId(),w.start(),w.end(),deviceDay,w.next(),items,!w.next() && rows.size()>50,"",keyword);
        var answer=new StringBuilder(label).append(items.isEmpty() ? "，已查来源中未找到匹配会议。" : "");
        var fmt=DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(zone);
        for (var item:items) answer.append("\n").append(fmt.format(item.start())).append("  ")
                .append(item.title()).append(" · ").append(item.source());
        if (result.truncated()) answer.append("\n仅列出前 50 条，请缩小日期范围。");
        String method=(scoped ? "仅查所选范围的会议记录及已绑定日程" : "本人可见的会议记录")
                +(linked ? "、本人组织并已同步的 Outlook 日程" : "，未接入本人的 Outlook 日程")+" · "+zone.getId();
        return new TaskModels.Brief(answer.toString(),now.toInstant(),"MEETINGS",List.of(),method,unit,project,"",result);
    }
}
