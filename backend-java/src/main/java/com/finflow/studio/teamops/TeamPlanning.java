package com.finflow.studio.teamops;

import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import static com.finflow.studio.teamops.TaskRules.*;

/** Pure planning functions. A proposal cannot change a task, its owner, or its evidence. */
final class TeamPlanning {
    private TeamPlanning() {}
    static final int MAX = 8;
    record Work(String title, String criteria, List<Integer> after) {}
    record Step(String title, String criteria, List<Integer> after, Instant dueAt, String owner, String reason) {}
    record Person(String username, String displayName, long load) {}
    record Window(Instant startsAt, Instant endsAt) {
        boolean contains(Instant time) { return !time.isBefore(startsAt) && time.isBefore(endsAt); }
    }
    record Method(String id, String title, String steps, String checks, String pitfalls) {}
    record Pool(List<TeamDirectory.Member> members, Map<String,Long> loads, Map<String,List<String>> experience,
                Map<String,List<Instant>> bookings, Map<String,Window> windows, ZoneId zone) {}

    private static Set<String> grams(String value) {
        var s = value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]","");
        var grams = new HashSet<String>();
        for (int i=1;i<s.length();i++) grams.add(s.substring(i-1,i+1));
        return grams;
    }
    static double similarity(String a, String b) {
        var left = grams(a);
        var right = grams(b);
        if (left.isEmpty() || right.isEmpty()) return 0;
        int min = Math.min(left.size(),right.size());
        int total = left.size()+right.size();
        left.retainAll(right);
        return 0.5*left.size()/min + 1.0*left.size()/total;
    }
    static boolean experienced(String text,List<String> titles) {
        return titles!=null && titles.stream().anyMatch(t -> similarity(text,t)>=0.5);
    }

    // Semicolons and new lines specify work items, arrows specify a sequential handoff.
    static List<Work> local(String goal, Method method, List<TeamDirectory.Milestone> milestones) {
        String input = method==null ? goal : method.steps();
        var parallel = method==null ? input.split("[;；\\n]+") : new String[]{input};
        var pieces = new ArrayList<String>();
        var starts = new HashSet<Integer>();
        for (String branch:parallel) {
            starts.add(pieces.size());
            Pattern.compile(method==null ? "→|然后|接下来|最后再" : "[\\n]+").splitAsStream(branch)
                    .map(s -> s.replaceFirst("^\\s*\\d{1,2}[.、)）]\\s*","").strip())
                    .filter(s -> !s.isBlank()).forEach(pieces::add);
        }
        if (pieces.size()>MAX) throw new IllegalArgumentException("一次最多拆成 8 项，请分批安排或精简步骤");
        var result = new ArrayList<Work>();
        var checks = method==null ? List.<String>of() : method.checks().lines().toList();
        if (pieces.size()>1 || method!=null) {
            for (String step:pieces) {
                var parts = step.split("验收标准[：:]?",2);
                String criteria = parts.length==2 ? parts[1] : method==null ?
                        "提交「"+TeamIntakeRules.clip(parts[0],100)+"」的结果、核对依据与遗留问题" :
                        checks.size()==pieces.size() ? checks.get(result.size()).replaceFirst("^\\d+、","") : method.checks();
                result.add(new Work(TeamIntakeRules.clip(parts[0],240),criteria,
                        starts.contains(result.size())?List.of():List.of(result.size())));
            }
        } else {
            String name = TeamIntakeRules.clip(goal,120);
            if (!milestones.isEmpty() && milestones.size()<=MAX) {
                var groups=milestones.stream().collect(java.util.stream.Collectors.groupingBy(
                        m->m.dueAt().truncatedTo(java.time.temporal.ChronoUnit.MINUTES), TreeMap::new, java.util.stream.Collectors.toList()));
                List<Integer> prior=List.of();
                for (var group:groups.values()) {
                    var indexes=new ArrayList<Integer>();
                    for (var m:group) {
                        result.add(new Work(m.name(),"按「"+name+"」核对里程碑成果，附完成依据及差异说明",prior));
                        indexes.add(result.size());
                    }
                    prior=indexes;
                }
            } else {
                result.add(new Work("明确范围与基线 · "+name,"列清当前值、结果口径、资源缺口和需要决定的事项，附核对依据",List.of()));
                result.add(new Work("实施 · "+name,"按已核定的范围交付可检查的成果，说明与基线相比的变化和剩余风险",List.of(1)));
                result.add(new Work("验证结果 · "+name,"提交目标值与实际结果的对照、证据和未达标原因，列出后续调整",List.of(2)));
            }
        }
        return result;
    }

    static void validate(Work work,int previous) {
        if (work==null) throw new IllegalArgumentException("缺少计划项");
        required(work.title,240,"任务名称");
        required(work.criteria,2000,"验收标准");
        if (work.after==null || work.after.size()>previous || new HashSet<>(work.after).size()!=work.after.size()
                || work.after.stream().anyMatch(n -> n==null || n<1 || n>previous))
            throw new IllegalArgumentException("只能依赖排在前面的步骤，请核对依赖关系");
    }

    private record Score(String name, int fit, long load, int sameDay, String reason) {}
    private static Score rank(Pool pool, TeamDirectory.Member member, String description, Instant due,
                              Map<String,List<Instant>> planned) {
        String id = member.username();
        var skills = member.skills().stream().filter(s -> !s.isBlank() && description.contains(s.toLowerCase(Locale.ROOT))).toList();
        boolean role = !member.position().isBlank() && description.contains(member.position().toLowerCase(Locale.ROOT));
        boolean experienced = experienced(description,pool.experience.get(id));
        var dates = new ArrayList<>(pool.bookings.getOrDefault(id,List.of()));
        dates.addAll(planned.getOrDefault(id,List.of()));
        var day = due.atZone(pool.zone).toLocalDate();
        int conflicts = (int)dates.stream().filter(t -> day.equals(t.atZone(pool.zone).toLocalDate())).count();
        long load = pool.loads.getOrDefault(id,0L) + planned.getOrDefault(id,List.of()).size();
        var why = new ArrayList<String>();
        if (!skills.isEmpty()) why.add("匹配 "+String.join("、",skills));
        if (role) why.add("岗位匹配");
        if (experienced) why.add("有相似任务验收记录");
        if (why.isEmpty()) why.add("按负荷建议，需核对专长");
        why.add("已有 "+load+" 项");
        if (conflicts>0) why.add("同日到期 "+conflicts+" 项");
        int fit = Math.min(skills.size(),2)*4 + (experienced?3:0) + (role?2:0) - 3*conflicts - (int)Math.min(load/3,6);
        return new Score(id,fit,load,conflicts,String.join(" · ",why));
    }

    static List<Step> arrange(Pool pool,List<Work> work,Instant now,Instant deadline,List<TeamDirectory.Milestone> milestones) {
        if (work==null || work.isEmpty() || work.size()>MAX) throw new IllegalArgumentException("请核对任务数量");
        var planned = new HashMap<String,List<Instant>>();
        var result = new ArrayList<Step>();
        var depth = new int[work.size()];
        for (int i=0;i<work.size();i++) {
            validate(work.get(i),i);
            depth[i] = 1+work.get(i).after.stream().mapToInt(n -> depth[n-1]).max().orElse(0);
        }
        int levels = IntStream.of(depth).max().orElseThrow();
        for (int i=0;i<work.size();i++) {
            var w = work.get(i);
            Instant at = now.plus(Duration.between(now,deadline).dividedBy(levels).multipliedBy(depth[i]));
            if (depth[i]==levels) at=deadline;
            if (work.size()==milestones.size() && w.title.equals(milestones.get(i).name())) at=milestones.get(i).dueAt();
            final Instant due = at;
            var best = pool.members.stream()
                    .filter(m -> !pool.windows.containsKey(m.username()) || !pool.windows.get(m.username()).contains(due))
                    .map(m -> rank(pool,m,(w.title+" "+w.criteria).toLowerCase(Locale.ROOT),due,planned))
                    .sorted(Comparator.comparingInt(Score::fit).reversed().thenComparingInt(Score::sameDay)
                            .thenComparingLong(Score::load).thenComparing(Score::name)).findFirst()
                    .orElse(new Score("",0,0,0,"暂无可用成员，请调整范围或忙闲设置"));
            result.add(new Step(w.title,w.criteria,w.after,due,best.name,best.reason));
            planned.computeIfAbsent(best.name,k -> new ArrayList<>()).add(due);
        }
        return result;
    }
}
