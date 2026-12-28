package com.finflow.studio.teamops;

import com.finflow.studio.assistant.CrewPlan;
import org.jsoup.Jsoup;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.text.Normalizer;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

import static com.finflow.studio.teamops.TeamDevices.hash;
import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.WeTaskAutomationGuard.actor;

/**
 * Read-only evidence for a private, human-initiated crew run. The caller checks the saved grant
 * separately. Neither a model-generated query nor a web page can choose a tenant, employee or topic.
 */
@Service
public class CrewNativeSources {
    public record Result(String tool,String text,String proof) {
        @Override public String toString() { return "CrewNativeSources.Result["+tool+"]"; }
    }

    private final TeamMeetings meetings;
    private final WeTaskInbox inbox;
    private final TeamGovernance governance;
    private final WeTaskAutomationGuard guard;
    private final JdbcTemplate db;

    CrewNativeSources(TeamMeetings meetings,WeTaskInbox inbox,TeamGovernance governance,
                      WeTaskAutomationGuard guard,JdbcTemplate db) {
        this.meetings=meetings;
        this.inbox=inbox;
        this.governance=governance;
        this.guard=guard;
        this.db=db;
    }

    private static final Pattern NOTES=Pattern.compile(
            "(?i)会议纪要|会议记录|会后纪要|周例会|周会|例会|纪要|会上|会中|讨论|会议(?:结论|决定|决策)|meeting (?:minutes|notes)|discussions?");
    private static final Pattern TODOS=Pattern.compile(
            "(?i)wetask|工单|待办|待处理的?任务|我的任务|我(?:该|要|需要|应当|还要)(?:办|做|处理|跟进)的?事|任务清单|WT-\\d+|\\b(?:to-?dos?|tickets?|my tasks)\\b");
    private static final Pattern EXCLUDE=Pattern.compile(
            "(?i)不(?:要|用|必|得|需要|允许|能|查|看|读取|涉及)|无需|禁止|排除|别查|别看|请勿|\\b(?:without|don't|not|never|exclude|skip)\\b");
    private static final Pattern QUOTED=Pattern.compile("《[^》]*》|“[^”]*”|「[^」]*」|\"[^\"]*\"");
    private static final Pattern DATA=Pattern.compile("(?i)填入|输入|点击|上传|下载|搜索框|表单|按钮|\\b(?:type|fill|click|upload|download)\\b");
    private static final Pattern TICKET=Pattern.compile("(?i)(?<![a-z0-9_])[a-z][a-z0-9_]{1,12}-[0-9]{1,14}(?![a-z0-9_])");
    private static final Pattern READ=Pattern.compile("(?i)查|看|读|列出|整理|总结|汇总|梳理|对照|对比|结合|参考|核对|提取|根据|依据|统计|复盘|分析|回顾|哪些|什么|最近|最新|\\b(?:read|using|list|summari[sz]e|review|find|recent|compare)\\b");

    /** A saved permission is not a request to use it. Ignore page labels, form values and URLs. */
    public boolean applicable(String tool,String goal) {
        return clause(tool,goal)!=null;
    }

    private static String clause(String tool,String goal) {
        var source="MINUTES".equals(tool) ? NOTES : "WETASK".equals(tool) ? TODOS : null;
        if (source==null || goal==null || goal.isBlank() || goal.length()>16000) return null;
        String request=CrewPlan.withoutLinks(Normalizer.normalize(goal,Normalizer.Form.NFKC));
        String candidate=null;
        for (String part:request.split("[,;。!?\\n]")) {
            String instruction=QUOTED.matcher(part).replaceAll(" ");
            if (!source.matcher(instruction).find()) continue;
            if (EXCLUDE.matcher(instruction).find()) return null;
            if (DATA.matcher(instruction).find()) continue;
            if (candidate==null && (READ.matcher(instruction).find() || instruction.matches("(?i)\\s*(?:我的)?(?:待办|会议纪要|wetask待办|工单)\\s*")))
                candidate=part;
        }
        return candidate;
    }

    private static String topic(String clause) {
        var ticket=TICKET.matcher(clause);
        if (ticket.find()) return ticket.group();
        if (QUOTED.matcher(clause).find() || clause.matches("(?i).*(主题|关键词|subject)\\s*:.*")) {
            String literal=CrewPlan.keyword(clause,"",true);
            if (literal.isBlank()) throw new IllegalArgumentException("请给出具体的项目名或主题。");
            return literal;
        }
        // Strip only the request framing. Never retry with a blank topic after a scoped miss.
        String text=clause.replaceFirst("(?i)(?:生成|做成|制作|输出|整理成|并写)(?:一份|一个|\\s)*(?:周报|简报|汇报|报告|表格|PPTX?|Word|PDF|Excel)\\s*$","");
        text=TODOS.matcher(NOTES.matcher(text).replaceAll(" ")).replaceAll(" ");
        text=text.replaceAll("(?i)(?:一下|查看|列出|查阅|查询|查找|读取|有哪些|我有|还有|需要|已发布|已经确认|已确认|项目|本人|我的|帮我|请|给我|以及|进度|情况|如何|[的与及和把我]|\\b(?:my|and|the|for|of|project)\\b)"," ");
        text=READ.matcher(text).replaceAll(" ");
        return CrewPlan.keyword(text,"",true);
    }

    static String containsLiteral(String keyword) {
        return "%"+keyword.toLowerCase(Locale.ROOT).replace("!","!!").replace("%","!%").replace("_","!_")+"%";
    }

    public Result read(String tenant,String tool,String goal) {
        return read(tenant,tool,goal,null);
    }

    public Result read(String tenant,String tool,String goal,WeTaskInbox.Item self) {
        return collect(tenant,tool,goal,true,self);
    }

    /** Reconstruct the same private evidence using current visibility, without persisting its contents. */
    @Transactional(readOnly=true)
    public void verify(String tenant,String tool,String goal,String expectedProof) {
        verify(tenant,tool,goal,expectedProof,null);
    }

    @Transactional(readOnly=true)
    public void verify(String tenant,String tool,String goal,String expectedProof,WeTaskInbox.Item self) {
        if (expectedProof==null || !expectedProof.matches("[0-9a-f]{64}")) throw denied();
        try {
            if (!expectedProof.equals(collect(tenant,tool,goal,false,self).proof())) throw denied();
        } catch (IllegalStateException | IllegalArgumentException unavailable) {
            throw denied();
        }
    }

    private Result collect(String tenant,String tool,String goal,boolean initial,WeTaskInbox.Item self) {
        String request=clause(tool,goal);
        if (tenant==null || tenant.isBlank() || request==null) throw denied();
        if (self!=null && !tenant.equals(self.tenantId())) throw denied();
        String user=actor();
        String keyword=topic(request);
        String identity;
        var stamps=new ArrayList<String>();
        var excerpts=new ArrayList<String>();
        String heading;
        if ("MINUTES".equals(tool)) {
            identity=db.query("""
                    select m.version,u.session_version from team_member m join user_account u on u.username=m.username
                    where m.tenant_id=? and m.username=? and m.enabled=true and u.enabled=true
                    """,(row,n)->row.getLong(1)+"/"+row.getLong(2),tenant,user)
                    .stream().findFirst().orElseThrow(TeamDirectory::denied);
            heading="已发布会议纪要摘录（按时间倒序，最多 3 场）";
            for (var note:meetings.confirmedForCrew(tenant,keyword,true)) {
                stamps.add(hash(note.id())+"/"+note.version());
                excerpts.add(plain(note.text()));
            }
            if (excerpts.isEmpty()) throw new IllegalStateException("没有找到本人可见、已确认发布的相关纪要。");
        } else {
            identity=guard.identity(tenant);
            // Automatic runs already have an attributed, current item. Their dispatcher owns refresh.
            if (initial && self==null) {
                var page=inbox.inbox(Map.of("tenantId",tenant,"size",1));
                var source=page.sources().stream().findFirst().orElseThrow(TeamDirectory::denied);
                if (source.asOf()==null || source.asOf().isBefore(Instant.now().minusSeconds(180)))
                    throw new IllegalStateException("尚无有效的本人 WeTask 待办快照，请检查连接，待同步后重试。");
            }
            heading="本人 WeTask 跨项目待办摘录（按到期日，最多 8 项，不含团队工作台已展示的同一任务）";
            // The job guard verifies the source assignment and our acknowledged progress separately.
            // Only independent evidence may contribute mutable facts and versions to this proof.
            if (self!=null) heading+="，不含当前工单";
            for (var item:inbox.currentForCrew(tenant,keyword,self)) {
                stamps.add(hash(item.projectKey())+"/"+hash(item.externalId())+"/"+item.version());
                String line=item.projectName()+" · "+item.externalId()+" "+item.title()+" "+item.status()
                        +" "+item.priority()+(item.progress()==null?"":" "+item.progress()+"%")
                        +(item.dueAt()==null?"":" 到期 "+item.dueAt());
                excerpts.add(plain(line));
            }
            if (excerpts.isEmpty()) throw new IllegalStateException("没有找到本人当前可见的相关 WeTask 待办。");
        }
        // Mask before clipping so an email, employee name or credential on a clipping boundary
        // can never be split into an unrecognizable fragment and forwarded in plaintext.
        var segments=excerpts.stream().map(s->new TeamMeetingTranscript.Segment("","","",s)).toList();
        var redacted=TeamIntake.minimize(segments,governance.maskingNames(tenant)).values();
        int limit="MINUTES".equals(tool)?900:340;
        var lines=new StringJoiner("\n");
        for (String line:redacted) lines.add(line.codePointCount(0,line.length())<=limit ?
                line : line.substring(0,line.offsetByCodePoints(0,limit))+"…");
        String text=lines.toString();
        String proof=hash(String.join("\n","crew-native-v1",hash(tenant),hash(user),identity,tool,hash(goal),
                String.join(",",stamps),hash(text)));
        return new Result(tool,heading+"\n"+text,proof);
    }

    private static String plain(String input) {
        String text=CrewPlan.withoutLinks(Jsoup.parseBodyFragment(input).text())
                .replaceAll("(?i)(?:[a-z][a-z0-9+.-]*://|www\\.)[^\\s，。；、<>]+","[链接]");
        if (text.isBlank() || WeTaskResearch.SENSITIVE.matcher(text).find() || text.matches("(?s).*<[^>]*>.*"))
            throw new IllegalStateException("资料含敏感字段或格式异常，请手动核对。");
        // Bound work on long minutes. Discard the partial token at the cut.
        if (text.length()>4000) {
            int end=3999;
            while (end>0 && !Character.isWhitespace(text.charAt(end)) && "。；，、".indexOf(text.charAt(end))<0) end--;
            if (end<900) throw new IllegalStateException("资料过长，请缩小主题范围。");
            text=text.substring(0,end)+"…";
        }
        return WeTaskInbox.detail(text);
    }
}
