package com.finflow.studio.teamops;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TaskRules.*;

@Service
public class TeamAnalysis {
    private final TaskQuery query;
    private final TeamDirectory directory;
    private final TeamNoticePolicy policy;

    private final TeamStaffing staffing;

    public TeamAnalysis(TaskQuery query, TeamDirectory directory, TeamNoticePolicy policy, TeamStaffing staffing) {
        this.staffing = staffing;
        this.query = query;
        this.directory = directory;
        this.policy = policy;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Suggestion> suggest(String tenant, String unit, String project, String q) {
        var scope = directory.scope(tenant);
        scope.requireManage(unit,project);
        var eligible = directory.eligibleMembers(tenant,unit,project);
        var loads = query.loads(scope);
        var text = text(q, 8500, "任务说明").toLowerCase(Locale.ROOT);
        var away = staffing.unavailable(tenant, java.time.Instant.now());
        var history = query.experience(scope, unit, project);
        record Ranked(Suggestion suggestion, int score) {}
        var data = directory.directory(scope);
        var units = TeamDirectory.descendants(data.units(),clean(unit));
        var projectRoster = data.projects().stream().filter(p -> p.id().equals(clean(project)))
                .flatMap(p -> p.memberIds().stream()).collect(Collectors.toSet());
        return data.members().stream()
                .filter(m -> clean(project).isEmpty() ? units.contains(m.unitId()) || m.teamIds().stream().anyMatch(units::contains)
                        : projectRoster.contains(m.username()))
                .filter(m -> eligible.contains(m.username()) && !away.contains(m.username()) && !m.username().equals(scope.actor()))
                .map(m -> {
                    long load = loads.getOrDefault(m.username(),0L);
                    var skills = m.skills().stream().filter(skill -> text.contains(skill.toLowerCase(Locale.ROOT))).toList();
                    boolean position = !m.position().isEmpty() && text.contains(m.position().toLowerCase(Locale.ROOT));
                    var why = new ArrayList<String>();
                    if (!skills.isEmpty()) why.add("匹配技能 " + String.join("、",skills));
                    if (position) why.add("岗位匹配 " + m.position());
                    boolean related = TeamPlanning.experienced(text,history.get(m.username()));
                    if (related) why.add("有同范围相似任务验收记录");
                    if (why.isEmpty()) why.add("范围内候选，技能待核实");
                    why.add("可见未结 " + load + " 项");
                    return new Ranked(new Suggestion(m.username(),String.join(" · ",why),load),
                            2 * skills.size() + (position ? 1 : 0) + (related ? 2 : 0));
                })
                .sorted(Comparator.comparingInt(Ranked::score).reversed()
                        .thenComparingLong(r -> r.suggestion.load()).thenComparing(r -> r.suggestion.username()))
                .limit(3).map(Ranked::suggestion).toList();
    }

    private record Intent(String filter, String label, String words) {
        Intent(String filter, String label) { this(filter,label,""); }

        boolean matches(String question) {
            return Arrays.stream(words.split("\\|")).anyMatch(question::contains);
        }
    }
    private static final Intent COMPLETED = new Intent("ACCEPTED","已验收","完成|已验收|验收通过|办结|交付");
    private static final List<Intent> INTENTS = List.of(
            new Intent("DELEGATED_RISK","我交办且有风险","交办的风险|交办有风险|交办的有哪些风险|交办的哪些有风险"),
            new Intent("DELEGATED","我交办的未结任务","我交办|我安排下去|我派出|我分派"),
            new Intent("STAGE_REVIEW","待我核验的阶段","我核验|阶段核验|核验证据"),
            new Intent("MY_RESPONSE","收到协调意见，待我确认","收到协调意见|待我解除|等我解除"),
            new Intent("MY_NEXT","可认领或可推进","我接下来|我现在能做|我可以做|可推进"),
            new Intent("WEEK","最近七天更新","周报|本周进展|本周更新|这周进展|这周更新|一周进展|最近七天更新|最近七天进展"),
            new Intent("DAILY","今天更新","日报|今天进展|今天更新|今日更新|今日进展"),
            new Intent("NEEDS_HELP","等我协调","需要我协调|待协调|等我协调"),
            new Intent("MY_REVIEW","等我验收","等我验收|需要我验收|待我验收"),
            new Intent("MY_APPROVAL","等我审批","等我审批|需要我审批"),
            new Intent("WAITING_REPLY","已协调，待反馈","待反馈|等反馈|已协调"),
            new Intent("PRIORITY","需要我处理","需要我处理|等我处理|我先处理|优先处理|我来处理"),
            new Intent("OVERDUE","逾期","逾期|超期|过期|超时"),
            new Intent("DUE","临近截止","临期|即将到期|快到期|快截止"),
            new Intent("STALE","长期未更新","没更新|未更新|没有更新|停滞|没动静"),
            new Intent("BLOCKED","阻塞","阻塞|卡住|卡在|受阻|卡点"),
            new Intent("EXTENSION_REQUESTED","申请延期","申请延期|延期申请"),
            new Intent("RISK","存在风险","风险|异常|预警|延期"),
            new Intent("DECISION","待跟进任务","待跟进|需跟进|决策|协调|拍板|需处理|审批"),
            new Intent("PENDING_CLAIM","待认领","认领|接单|未接"),
            new Intent("SUBMITTED","待验收","待验收|需要验收|等我验收|已提交|等验收"),
            new Intent("OPEN","未结","未完成|没完成|没有完成|待完成|未验收|未结|待办|待处理|待交付|未交付|未办结"),
            COMPLETED,
            new Intent("IN_PROGRESS","进行中","进行中|执行中|在做"),
            new Intent("OPEN","未结","还有多少"),
            new Intent("ALL","全部任务","进度|进展|概况|概览|情况|多少|汇报|任务|工作|报告|总结|汇总|负荷|负载"));

    private static Intent intent(String q) {
        boolean today = q.contains("今天") || q.contains("今日");
        boolean yesterday = q.contains("昨天") || q.contains("昨日");
        boolean thisWeek = q.contains("本周") || q.contains("这周");
        boolean due = q.contains("截止") || q.contains("到期");
        boolean required = q.contains("要完成") || q.contains("需完成") || q.contains("必须完成");
        var match = INTENTS.stream().filter(i -> i.matches(q)).findFirst().orElse(null);
        String filter = match == null ? "" : match.filter;
        if ((today ? 1 : 0) + (yesterday ? 1 : 0) + (thisWeek ? 1 : 0) > 1
                || q.matches(".*(前天|明天|明日|后天|上周|下周|上个月|本月|上月|近\\s*\\d+\\s*天).*"))
            throw new IllegalArgumentException("暂不支持这个时间范围，请改问“今天截止”“昨天完成”或“本周完成”。");
        if (today && (due || required)) {
            if (Set.of("","OPEN","ALL","DUE").contains(filter) || (required && match == COMPLETED))
                return new Intent("TODAY","今天截止的未结任务");
            throw new IllegalArgumentException("暂不能同时筛选截止日期和任务状态，请分别查询“今天截止的待办”和“今天已完成的任务”。");
        }
        if (match == COMPLETED && !due && !required) {
            if (today) return new Intent("ACCEPTED_TODAY","今天验收通过");
            if (yesterday) return new Intent("ACCEPTED_YESTERDAY","昨天验收通过");
            if (thisWeek) return new Intent("ACCEPTED_THIS_WEEK","本周验收通过（周一至今）");
        }
        if (yesterday || (thisWeek && !filter.equals("WEEK")) || required || (due && !filter.equals("DUE"))
                || (today && (filter.isEmpty() || filter.equals("ALL")))
                || (match != COMPLETED && (q.contains("已完成") || q.contains("已验收") || q.contains("完成了"))))
            throw new IllegalArgumentException("暂不支持这个组合，请改问“今天截止的待办”“昨天已完成的任务”或“本周进展”。");
        if (match == null)
            throw new IllegalArgumentException("请指定想看的任务范围，例如“本周进展”“谁有逾期任务”或“需要我拍板的事”");
        if (today && filter.equals("OPEN")) return new Intent("OPEN","当前未结任务（含其他截止日）");
        if (thisWeek && filter.equals("WEEK")) return new Intent("THIS_WEEK","本周更新（周一至今）");
        return match;
    }

    private static <T> String resolve(String question, List<T> rows, Function<T,String> name, Function<T,String> id,
                                      String fallback) {
        var matches = rows.stream().filter(r -> name.apply(r).length() >= 2 && question.contains(name.apply(r)))
                .sorted(Comparator.comparingInt((T r) -> name.apply(r).length()).reversed()).toList();
        if (matches.isEmpty()) return clean(fallback);
        var best = name.apply(matches.getFirst());
        if (matches.stream().skip(1).anyMatch(r -> best.equals(name.apply(r)) || !best.contains(name.apply(r))))
            throw new IllegalArgumentException("匹配到多项，请先用筛选器指定范围");
        return id.apply(matches.getFirst());
    }

    /** Parse a limited query vocabulary; all numbers and source links come from the authorized read model. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Brief brief(String tenant, String question, String unitId, String projectId, String owner, boolean mine) {
        String q = text(question,500,"问题");
        var scope = directory.scope(tenant);
        var data = directory.directory(scope);
        var unit = resolve(q,data.units(),TeamDirectory.Unit::name,TeamDirectory.Unit::id,unitId);
        var project = resolve(q,data.projects(),TeamDirectory.Project::name,TeamDirectory.Project::id,projectId);
        var user = resolve(q,data.members(),TeamDirectory.Member::displayName,TeamDirectory.Member::username,owner);
        var intent = intent(q);
        var page = query.list(scope,unit,project,user,intent.filter,"",mine,1,8);
        var counts = page.counts();
        long formal = counts.get("OPEN") + counts.get("ACCEPTED");
        var labels = data.members().stream().collect(Collectors.toMap(TeamDirectory.Member::username,TeamDirectory.Member::displayName));
        var period = switch (intent.filter) {
            case "DAILY" -> "日报草稿 · ";
            case "WEEK", "THIS_WEEK" -> "周报草稿 · ";
            default -> "";
        };
        var summary = new StringBuilder(period).append(intent.label).append(" ").append(page.total()).append(" 项。");
        if (intent.filter.equals("DECISION")) {
            summary.append(" 此处统计待验收、待分派、逾期、阻塞、拒领或申请延期的任务。方案选择与复核请查看「决策中心」。");
        }
        if (!period.isEmpty()) {
            var end = page.asOf().atZone(policy.zone());
            var start = TaskQuery.reportStart(intent.filter,end);
            var changes = query.activity(scope,unit,project,user,mine,start.toInstant(),page.asOf());
            summary.append("\n").append(start.toLocalDate()).append(" 至 ").append(end.toLocalDate())
                    .append(" 新增 ").append(changes.getOrDefault("CONFIRM",0L))
                    .append(" 项，更新进展 ").append(changes.getOrDefault("PROGRESS",0L))
                    .append(" 项，提交 ").append(changes.getOrDefault("SUBMIT",0L))
                    .append(" 项，验收通过 ").append(changes.getOrDefault("ACCEPT",0L))
                    .append(" 项，退回 ").append(changes.getOrDefault("RETURN",0L)).append(" 项。");
            for (var task : page.items().stream().limit(4).toList()) {
                var who = task.owner.isEmpty() ? "待分派" : labels.getOrDefault(task.owner,task.owner);
                summary.append("\n• ").append(task.title).append(" · ").append(who);
                if (!task.lastNote.isEmpty()) summary.append(" · ").append(task.lastNote,0,Math.min(task.lastNote.length(),120));
                if (!task.risks.isEmpty()) summary.append("（需跟进）");
            }
        } else if (!page.items().isEmpty()) {
            var top = page.items().getFirst();
            String person = top.owner.isEmpty() ? "待分派" : labels.getOrDefault(top.owner,top.owner);
            summary.append("\n优先查看「").append(top.title).append("」 · ").append(person);
            if (top.dueAt != null) summary.append(" · ").append(DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(policy.zone()).format(top.dueAt)).append(" 截止");
            if (!top.lastNote.isEmpty()) summary.append("\n最近说明  ").append(top.lastNote,0,Math.min(140,top.lastNote.length()));
        }
        summary.append("\n当前范围共 ").append(formal).append(" 项正式任务，已验收 ").append(counts.get("ACCEPTED"))
                .append(" 项，待验收 ").append(counts.get("SUBMITTED")).append(" 项，阻塞 ").append(counts.get("BLOCKED"))
                .append(" 项，逾期 ").append(counts.get("OVERDUE")).append(" 项。");
        if (formal > 0 && !period.isEmpty()) {
            summary.append("验收率 ").append(Math.round(100.0 * counts.get("ACCEPTED") / formal)).append("%。");
        }
        if (q.contains("负荷") || q.contains("负载")) {
            var busy = page.groups().stream().filter(g -> g.dimension().equals("owner") && !g.owner().isEmpty() && g.formal() > g.accepted())
                    .sorted(Comparator.comparingLong((Group g) -> g.formal()-g.accepted()).reversed()).limit(3)
                    .map(g -> labels.getOrDefault(g.owner(),g.owner()) + " " + (g.formal()-g.accepted()) + " 项")
                    .collect(Collectors.joining("、"));
            if (!busy.isEmpty()) summary.append("\n未结较多  ").append(busy);
        }
        var method = "按当前账号可见范围统计，正式任务排除草稿和取消，仅验收通过计完成。"
                + (period.isEmpty() ? "完成日期按验收通过时间统计。" : "日报、周报按最后更新时间筛选正式任务，含今天。各类事件按任务去重。")
                + "其余为当前快照。时区 " + policy.zone() + "。来源最多列出 8 项。";
        return new Brief(summary.toString(),page.asOf(),intent.filter,page.items(),method,unit,project,user);
    }
}
