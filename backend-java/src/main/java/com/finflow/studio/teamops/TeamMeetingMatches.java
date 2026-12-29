package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Bounded local candidate retrieval. Scores never authorize a merge or disclose another meeting. */
@Component
public class TeamMeetingMatches {
    public record Match(String id, String title, String owner, String status, long version, String reason) {}
    record Signature(String text, Set<String> pairs, Set<String> numbers) {}
    private record Prior(String id, String title, String owner, String status, long version, Signature signature) {}
    private record Ranked(Match item, double score) {}
    private static final int LIMIT = 2000;
    private static final Pattern DATES = Pattern.compile(
            "(?:大后天|今天|今日|明天|明早|明日|后天|昨天|(?:下下|上|下|本|这)?(?:周|星期|礼拜)[一二三四五六日天末]|(?:下下|上|下|本|这)周" +
            "|(?<!\\d)(?:\\d{4}[-/年])?\\d{1,2}[-/月]\\d{1,2}日?(?!\\d))" +
            "(?:早上|上午|中午|下午|晚上)?(?:\\d{1,2}(?:[:：]\\d{2}|[点时]半?))?之?前?");
    private static final Pattern BOILERPLATE = Pattern.compile(
            "验收标准.*|交付标准.*|^(?:任务|待办|行动项|请|由|再)|原(?:有|来)?(?:任务|工单|安排|分工|行动项)"
            + "|(?:上次|上轮|上回|此前|之前)(?:已|已经)?(?:安排|交办|布置)过的?|这次继续|继续|接着|跟进|推进|安排|负责|落实|一下|尽快|牵头|你来|[\\p{P}\\p{Z}\\s]");
    private static final Pattern NUMBER = Pattern.compile("\\d+");
    private final JdbcTemplate db;

    public TeamMeetingMatches(JdbcTemplate db) { this.db = db; }

    // Only invoked on a freshly authorized editor's detail. An exact managed scope grants access to
    // every task in it, including drafts. Never broaden to descendants or fetch a prior transcript.
    void annotate(String tenant, TeamMeetings.Meeting m) {
        if (!m.canEdit || m.items.stream().noneMatch(s -> s.createdTaskId() == null)) return;
        var priors = db.query("""
                select t.id,t.title,t.owner,t.status,t.version,u.display_name
                from team_task t left join team_member u on t.tenant_id=u.tenant_id and t.owner=u.username
                where t.tenant_id=? and t.unit_id=? and t.project_id=? and t.status not in ('CANCELLED','ACCEPTED')
                order by t.updated_at desc,t.id limit ?
                """,(rs,n) -> new Prior(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getLong(5), signature(rs.getString(2), rs.getString(3), rs.getString(6))),
                tenant,m.unitId,m.projectId,LIMIT+1);
        m.matchesLimited = priors.size() > LIMIT;
        if (priors.isEmpty()) return;
        var names = new HashMap<String,String>();
        db.query("select username,display_name from team_member where tenant_id=?",
                (rs,n) -> names.put(rs.getString(1),rs.getString(2)), tenant);
        var matches = new HashMap<String,List<Match>>();
        for (var item : m.items) {
            if (item.createdTaskId() != null) continue;
            var sig = signature(taskTitle(m.title,item.title()), item.owner(), names.get(item.owner()));
            var ranked = new ArrayList<Ranked>();
            for (int n=0; n<Math.min(LIMIT,priors.size()); n++) {
                var old = priors.get(n);
                double similarity = similarity(sig, old.signature);
                boolean same = !old.owner.isBlank() && old.owner.equals(item.owner());
                if (similarity < (same ? 0.64 : 0.84)) continue;
                String reason = (similarity == 1 ? "关键词一致" : "内容相近")
                        + (same ? "，负责人相同" : "，请核对分工");
                ranked.add(new Ranked(new Match(old.id, old.title, old.owner, old.status, old.version, reason),
                        similarity + (same ? 0.08 : 0)));
            }
            if (!ranked.isEmpty()) matches.put(item.segmentId(), ranked.stream()
                    .sorted(Comparator.comparingDouble(Ranked::score).reversed()).limit(3).map(Ranked::item).toList());
        }
        m.matches = matches;
    }

    static String taskTitle(String meeting, String proposal) {
        return proposal.matches(".*(?:跟进|负责|推进|落实)(一下)?(这个事|这件事|这事|一下|这个问题)?[。！!]*$")
                ? TeamIntakeRules.clip(meeting + " · " + proposal, 240) : proposal;
    }

    static Signature signature(String title, String account, String name) {
        String text = title;
        if (!account.isBlank()) {
            if (text.contains(account))
                text = text.replaceAll("(?<![a-zA-Z0-9_.-])@?"+Pattern.quote(account)+"(?![a-zA-Z0-9_.-])", "");
            if (name != null && name.length() >= 2) text = text.replace(name, "");
        }
        text = Normalizer.normalize(text,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        text = BOILERPLATE.matcher(DATES.matcher(text).replaceAll("")).replaceAll("")
                .replace("对接","联调").replace("故障","问题").replace("修正","修复").replace("核查","核对");
        var numbers = new HashSet<String>();
        NUMBER.matcher(text).results().forEach(r -> numbers.add(r.group()));
        var pairs = new HashSet<String>();
        for (int n = 1; n < text.length(); n++) pairs.add(text.substring(n-1, n+1));
        return new Signature(text,pairs,numbers);
    }

    static double similarity(Signature a, Signature b) {
        if (a.text.isBlank() || b.text.isBlank() || !a.numbers.equals(b.numbers)) return 0;
        if (a.text.equals(b.text)) return 1;
        var shorter = a.text.length() > b.text.length() ? b : a;
        var longer = shorter == a ? b : a;
        if (shorter.text.length() < 4) return 0;
        if (longer.text.contains(shorter.text) && longer.text.length() <= shorter.text.length()+5) return 0.87;
        int overlap = 0;
        for (String pair : shorter.pairs) if (longer.pairs.contains(pair)) overlap++;
        return 2.0 * overlap / (a.pairs.size()+b.pairs.size());
    }
}
