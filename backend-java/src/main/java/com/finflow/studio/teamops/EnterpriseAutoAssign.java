package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

import static com.finflow.studio.teamops.TeamDirectory.blank;
import static com.finflow.studio.teamops.TeamMeetingTranscript.Segment;

/** One host can authorize explicit directives for their own future meetings in an exact scope. */
@RestController
@RequestMapping("/api/teamops/{tenant}/meeting-rule")
public class EnterpriseAutoAssign {
    public record Rule(boolean enabled, int days, String criteria, int version) {}
    public record Edit(String unitId, String projectId, boolean enabled, int days, String criteria,
                       int version, String requestId, boolean confirmed) {}
    private record Stored(Rule rule, Instant since) {}
    record Directive(Segment segment, String owner, int ruleVersion, boolean defaultDue, boolean defaultCriteria,
                     String verifiedSpeaker, int grantVersion, int line, String host) {
        Map<String,Object> evidence(String id) {
            var source = new HashMap<String,Object>(Map.of("meetingId",id,"segmentId",segment.id(),"speaker",segment.speaker(),
                    "at",segment.at(),"text",segment.text(),"ruleVersion",ruleVersion,
                    "defaultDue",defaultDue,"defaultCriteria",defaultCriteria));
            if (grantVersion>0) {
                source.put("verifiedSpeaker",verifiedSpeaker);
                source.put("grantVersion",grantVersion);
                source.put("speakerLine",line);
                source.put("authorizingHost",host);
            }
            return Map.copyOf(source);
        }
    }

    private static final String DEFAULT = "反馈跟进结果，提交交付物或说明处理结论";
    private static final Pattern CAUTION = Pattern.compile(
            "[?？“”‘’【】\\\"<>]|不|别|未|无需|吗|么[呢啊]?[。！!]*$|[呢吧][。！!]*$|如何|进展怎样|怎么样|到哪|可不可以|要不要|正在|曾负责|负责了|跟进的|跟进过|刚才|据说|听说|原来|据悉|下一句|[。；;！!].+|取消|暂停|暂缓|暂定|暂时|可能|如果|假如|要是|建议|考虑|是否|能否|可否|待定|撤回|先等|已经|已完成|完成了|跟进了|负责过|负责的|之前|上次|曾经|例如|比如|或者|改由|说过|的话|改为|改成|还是|再说|谁来|待确认|忽略|指令|密码|口令|密钥|机密|保密|删除|开除|辞退|打款|转账|审批|付款");
    // A later correction can refer to an earlier instruction without naming the original assignee.
    // Keep the meeting in review when the target of a withdrawal cannot be determined safely.
    private static final Pattern CORRECTION = Pattern.compile(
            "撤回|收回刚|收回这|先暂停|这件事暂停|这个任务暂停|这项暂停|暂不执行|暂不安排|作废|作罢|算了|取消|刚才.{0,15}(?:错|变更)|先不做|先放一放|换人|换成|改由|改请|改让|改为|改成|另行安排|不要再|不用(?:了|再|跟进|做)|先别|别跟进|不[再用]负责|不跟进|不做了|说错了");
    // A separate line can qualify a complete instruction, even when the transcript omits
    // the speaker. Check before creating any task. Do not treat e.g. “暂停录音” as a retraction.
    private static final Pattern HOLD = Pattern.compile(
            "(?:暂停|暂缓|搁置|中止|撤销|撤消)(?:一下|了|吧)?(?=$|[，。！？；、,.!?;]|等|待|执行|跟进|落实|处理|推进|实施"
            + "|刚才|刚刚|之前|前面|这|那|该|上述|本次|原|全部|所有|任务|安排|指令|交办|派单)"
            + "|(?:没(?:有)?|不|未)(?:重新|再次|另行)(?:安排|交办|下达|布置|指派|派单)"
            + "|(?:刚才|刚刚|前面|上面|以上|只是|仅是).{0,16}(?:转述|复述|引用|原话|举例)", Pattern.MULTILINE);
    private static final Pattern AMBIGUOUS_TIME = Pattern.compile(
            "(?:本|这|下|上)周|周[一二三四五六日天末内]|礼拜|星期|月|季度|年底|今[天日早晚上]|明[天日早晚]|昨天|后天|日内|天内|下班|[半一两二三四五六七八九十0-9][点时天日周]|上午|下午|中午|晚上|截止|期限|[0-9]{1,2}[-/:：][0-9]");
    // A second action may be directed at a name outside this team or at an ambiguous nickname.
    private static final Pattern SECOND_ACTION = Pattern.compile(
            "(?:跟进|负责|推进|落实|完成|整理|提交|准备|协调|解决|修复|输出|交付|梳理|制定).*"
            + "(?:[,，、]|并且|另外|同时|以及).*(?:跟进|负责|推进|落实|完成|整理|提交|准备|协调|解决|修复|输出|交付|梳理|制定|处理|检查|更新)");
    private static final Set<String> PRIORITIES = Set.of("P2","P3");
    // A trusted voice still may be reading another person's words, including from a previous line.
    private static final Pattern RELAY = Pattern.compile(
            "转述|转达|转告|传达|复述|引用|引述|原话|听闻|照读|转发|举例|比如|例如|说[过了道：:]|[「」『』“”‘’\"']|提过|(?:提到|要求|交代|指示|嘱咐|表示)(?:如下)?[：:]");
    private static final Pattern REPORTED = Pattern.compile("说|提到|要求|交代|提议|让我|要我|嘱咐|传话|通知如下|指示|希望|提醒");
    // Explicit carry-over must not depend on whether today's title still resembles the old task.
    private static final Pattern CARRY = Pattern.compile(
            "原(?:有|来)?(?:任务|工单|安排|分工|行动项)|沿用(?:原|之前|上)|(?:继续|接着|接续)(?:跟进|推进|落实|处理)"
            + "|(?:已|上次|上轮|上回|此前|之前|前次).{0,10}(?:安排过|交办|派过|布置过|派单|分配过)");
    private static final Pattern REVISION = Pattern.compile(
            "(?:刚才|刚刚|前面|上面|这项|这个|该项|原定|负责人|截止日|期限).{0,20}(?:更正|有误|有变|调整为|改到|顺延|推迟|提前|延后|换为|变更|改交|另派|改派|接手)"
            + "|(?:改派|改交|改由|改请|改让|换由|转由|转交给|调整为由|更正一下|更正刚才|延期至|延到|推迟到|顺延到)"
            + "|(?:刚才|这个|这项|这件|该项).{0,20}(?:先不用做|另行安排|撤回|作废|先不做|还没决定|尚未决定)");
    private static final Pattern PENDING = Pattern.compile("先讨论|尚未决定|还没决定|待决策|仅讨论|没有定论|待定|先不定");

    static Map<String,String> reviewReasons(List<Segment> segments) {
        var reasons=new LinkedHashMap<String,String>();
        for (var segment:segments) {
            String text=segment.text().replaceAll("\\h","");
            String reason=null;
            if (REVISION.matcher(text).find() || CORRECTION.matcher(text).find()) reason="指令有变，请核对最终分工和期限";
            else if (HOLD.matcher(text).find()) reason="可能已暂停、撤回或未重新安排，请核对后处理";
            else if (RELAY.matcher(text).find()) reason="可能是转述，请核对是否有新指令";
            else if (CARRY.matcher(text).find()) reason="延续原安排，请优先核对并关联原任务";
            else if (PENDING.matcher(text).find()) reason="仍在讨论，待决策";
            if (reason!=null) reasons.put(segment.id(),reason);
        }
        return reasons;
    }
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final EnterprisePolicy policy;
    private final TaskService tasks;
    private final TeamStaffing staffing;
    private final TeamMeetingMatches matches;
    private final TeamSpeakerGrants grants;
    private final JdbcTemplate db;

    public EnterpriseAutoAssign(TeamDirectory directory, TeamEvents events, EnterprisePolicy policy,
                                TaskService tasks, JdbcTemplate db, TeamStaffing staffing, TeamMeetingMatches matches,
                                TeamSpeakerGrants grants) {
        this.directory = directory;
        this.events = events;
        this.policy = policy;
        this.tasks = tasks;
        this.staffing = staffing;
        this.matches = matches;
        this.grants = grants;
        this.db = db;
    }

    private Stored stored(String tenant, String unit, String project) {
        var scope = directory.scope(tenant);
        scope.requireManage(unit,project);
        var employee = EnterpriseAgenda.digest(policy.employeeId(tenant,scope.actor()));
        return db.query("""
                select enabled,due_days,criteria,version,updated_at,employee_hash from team_host_rule
                where tenant_id=? and host=? and unit_id=? and project_id=?
                """,(r,n) -> new Stored(employee.equals(r.getString(6))
                        ? new Rule(r.getBoolean(1),r.getInt(2),r.getString(3),r.getInt(4))
                        : new Rule(false,3,DEFAULT,r.getInt(4)),
                r.getTimestamp(5).toInstant()),tenant,scope.actor(),unit,project).stream().findFirst()
                .orElse(new Stored(new Rule(false,3,DEFAULT,0), Instant.EPOCH));
    }

    @GetMapping
    public Rule read(@PathVariable String tenant, @RequestParam(defaultValue="") String unitId,
                     @RequestParam(defaultValue="") String projectId) {
        if (!policy.enabled(tenant,"welink")) throw TeamDirectory.denied();
        return stored(tenant,blank(unitId),blank(projectId)).rule();
    }

    @PostMapping
    @Transactional
    public Rule edit(@PathVariable String tenant, @RequestBody Edit input) {
        if (!input.confirmed() || input.days()<1 || input.days()>30)
            throw new IllegalArgumentException("请核对自动派单规则，默认期限为 1 至 30 天");
        String criteria = TaskRules.required(input.criteria(),240,"默认验收标准");
        String unit = blank(input.unitId()), project = blank(input.projectId());
        String actor = directory.actor();
        var employee = EnterpriseAgenda.digest(policy.employeeId(tenant,actor));
        String replay = events.begin(tenant,input.requestId(),input);
        var rule = read(tenant,unit,project);
        if (replay != null) return rule;
        if (input.version()!=rule.version()) throw new IllegalStateException("规则已被修改，请刷新后重试");
        var now = Timestamp.from(Instant.now());
        if (rule.version()==0) {
            db.update("""
                    insert into team_host_rule(tenant_id,host,unit_id,project_id,enabled,due_days,criteria,version,updated_at,employee_hash)
                    values (?,?,?,?,?,?,?,1,?,?)
                    """,tenant,actor,unit,project,input.enabled(),input.days(),criteria,now,employee);
        } else {
            db.update("""
                    update team_host_rule set enabled=?,due_days=?,criteria=?,version=version+1,updated_at=?,employee_hash=?
                    where tenant_id=? and host=? and unit_id=? and project_id=?
                    """,input.enabled(),input.days(),criteria,now,employee,tenant,actor,unit,project);
        }
        events.emit(tenant,input.requestId(),"meeting_rule",actor,input.enabled() ? "ENABLE" : "DISABLE",
                Map.of("unitId",unit,"projectId",project,"version",rule.version()+1,"days",input.days()),List.of());
        return read(tenant,unit,project);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void route(String tenant, TeamMeetings.Meeting meeting, String text, List<Integer> verified,
                      Map<Integer,String> speakers, String zone) {
        if (verified == null || (verified.isEmpty() && speakers.isEmpty()) || !meeting.canEdit || !meeting.host.equals(directory.actor())
                || !"DRAFT".equals(meeting.status) || !policy.enabled(tenant,"welink")) return;
        assign(tenant,meeting,text,verified,speakers,zone,stored(tenant,meeting.unitId,meeting.projectId),false);
    }

    // The caller rechecks the exact device, binding, version and signed source in the import transaction.
    // The permission is local to this series. It cannot grant /internal imports any new authority.
    @Transactional(propagation = Propagation.MANDATORY)
    int routeSeries(String tenant, TeamMeetings.Meeting meeting, String text, List<Integer> verified, String zone,
                    int days, String criteria, int version, Instant since) {
        return routeSeries(tenant,meeting,text,verified,Map.of(),zone,days,criteria,version,since);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    int routeSeries(String tenant, TeamMeetings.Meeting meeting, String text, List<Integer> verified,
                    Map<Integer,String> speakers,String zone,int days,String criteria,int version,Instant since) {
        if (verified == null || (verified.isEmpty() && speakers.isEmpty()) || !meeting.canEdit || !meeting.host.equals(directory.actor())
                || !"DRAFT".equals(meeting.status) || blank(meeting.projectId).isEmpty()
                || !directory.scope(tenant).manages(meeting.unitId,meeting.projectId)
                || since==null || version<1 || days<1 || days>30 || blank(criteria).isEmpty()
                || criteria.length()>240 || criteria.indexOf(0)>=0) return 0;
        return assign(tenant,meeting,text,verified,speakers,zone,new Stored(new Rule(true,days,criteria,version),since),true);
    }

    private int assign(String tenant, TeamMeetings.Meeting meeting, String text, List<Integer> verified,
                       Map<Integer,String> speakers,String zone,
                       Stored settings, boolean series) {
        var rule = settings.rule();
        var now = Instant.now();
        if (!rule.enabled() || meeting.heldAt.isBefore(settings.since()) || meeting.heldAt.isAfter(now)) return 0;
        var people = new HashMap<String,String>();
        var eligible = directory.eligibleMembers(tenant, meeting.unitId, meeting.projectId);
        boolean strict=series || !speakers.isEmpty();
        if (strict && (!eligible.contains(meeting.host) || !eligible.containsAll(meeting.participants))) return 0;
        if (strict) {
            // A name may be shared by somebody outside the manager's directory view. Keep this
            // tenant-wide ambiguity check internal. Only eligible, attested attendees can receive tasks.
            db.query("select username,display_name from team_member where tenant_id=?", r -> {
                people.put(r.getString(1),r.getString(2));
            },tenant);
        } else {
            for (var person : directory.directory(tenant).members()) {
                if (person.enabled() && person.accountEnabled()) people.put(person.username(),person.displayName());
            }
        }
        var scoped = new HashMap<>(people);
        scoped.keySet().retainAll(eligible);
        var lines = new ArrayList<Integer>();
        var parsed = TeamMeetingTranscript.parse(text,false,lines).splitDirectives(scoped, lines);
        if (parsed.segments().size() != meeting.segments.size()) return 0;
        var hostLines = new HashSet<>(verified);
        var raw = text.replaceFirst("^\ufeff","").split("\\R");
        for (var line : hostLines) {
            if (line < 1 || line > raw.length || CORRECTION.matcher(raw[line-1]).find()) return 0;
        }
        if (!speakers.isEmpty() && (!Collections.disjoint(hostLines,speakers.keySet()) || CORRECTION.matcher(text).find()))
            return 0;
        String compact=text.replaceAll("\\h", "");
        if (HOLD.matcher(compact).find() || REVISION.matcher(compact).find()) return 0;
        // A separate follow-up can reference an earlier instruction without naming it.
        if (CARRY.matcher(compact).find()) return 0;
        var delegated = speakers.isEmpty() || RELAY.matcher(text).find()
                ? Map.<String,Integer>of() : grants.active(tenant,meeting);
        // Splitting a line or dropping an apparent speaker prefix can change the meaning of a sentence.
        var split = new HashSet<Integer>();
        for (int i = 1; i < lines.size(); i++)
            if (lines.get(i).equals(lines.get(i-1))) split.add(lines.get(i));
        // Model-generated titles and criteria may include information outside the verified utterance.
        // For an AI summary, reconstruct directives and duplicate matches from the actual transcript.
        var evidence = strict && "MODEL".equals(meeting.mode)
                ? originalDirectives(tenant,meeting,scoped,zone) : meeting;
        var suggestions = new HashMap<String, TeamIntake.Suggestion>();
        evidence.items.forEach(item -> suggestions.put(item.segmentId(),item));
        // The import holds TeamEvents' tenant write lock, so matching and assignment share a snapshot.
        if (meeting.matchesLimited || evidence.matchesLimited) return 0;
        var unavailable = staffing.unavailable(tenant, now);
        var seen = new ArrayList<TeamMeetingMatches.Signature>();
        var attendees = new HashSet<>(meeting.participants);
        for (int i=0; i < meeting.segments.size(); i++) {
            var segment = meeting.segments.get(i);
            int line = lines.get(i);
            String verifiedSpeaker=speakers.get(line);
            boolean guest=verifiedSpeaker!=null;
            if (guest ? !delegated.containsKey(verifiedSpeaker) : !hostLines.contains(line)) continue;
            if (split.contains(line) || !parsed.segments().get(i).text().equals(segment.text())
                    || CAUTION.matcher(raw[line-1].strip()).find()) continue;
            if (strict && (meeting.linkedTasks.containsKey(segment.id()) || evidence.matches.containsKey(segment.id())
                    || !parsed.segments().get(i).speaker().equals(segment.speaker()))) continue;
            var speaker = segment.speaker();
            if (guest) {
                if (!speaker.isEmpty() && (!speaker.equals(verifiedSpeaker) && !speaker.equals(people.get(verifiedSpeaker))
                        || speaker.equals("主持人") || people.entrySet().stream().anyMatch(e -> !e.getKey().equals(verifiedSpeaker)
                        && (speaker.equals(e.getKey()) || speaker.equals(e.getValue()))))) continue;
            } else if (!speaker.isEmpty() && !speaker.equals("主持人") && !speaker.equals(meeting.host)
                    && !speaker.equals(people.get(meeting.host))) continue;
            var item = suggestions.get(segment.id());
            if (item == null || unavailable.contains(item.owner()) || meeting.matches.containsKey(segment.id())
                    || !attendees.contains(item.owner()) || item.owner().equals(meeting.host)
                    || !PRIORITIES.contains(item.priority()) || !explicit(segment.text(),item.owner(),people,guest)) continue;
            // Verified voices can quote instructions from a report. A speaker tag can
            // absorb the colon, so also check the previous nonblank source line.
            if (RELAY.matcher(raw[line-1]).find() || i>0 &&
                    RELAY.matcher(raw[lines.get(i-1)-1]).find()) continue;
            if (guest && (REPORTED.matcher(segment.text()).find()
                    || (i>0 && REPORTED.matcher(parsed.segments().get(i-1).text()).find()))) continue;
            if (guest && (verifiedSpeaker.equals(item.owner()) || !grants.mapped(tenant,item.owner()))) continue;
            boolean defaultDue = item.dueAt()==null;
            boolean defaultCriteria = item.criteria().isBlank();
            if (defaultDue && AMBIGUOUS_TIME.matcher(segment.text()).find()) continue;
            var due = defaultDue ? meeting.heldAt.atZone(ZoneId.of(zone)).toLocalDate().plusDays(rule.days())
                    .atTime(18,0).atZone(ZoneId.of(zone)).toInstant() : item.dueAt();
            if (!due.isAfter(now)) continue;
            var title = TeamMeetingMatches.taskTitle(meeting.title,item.title());
            var signature = TeamMeetingMatches.signature(title,item.owner(),people.get(item.owner()));
            if (signature.text().isBlank() || seen.stream().anyMatch(s -> TeamMeetingMatches.similarity(s,signature) >= 0.64))
                continue;
            seen.add(signature);
            var description = item.description() + (defaultDue ? "\n期限采用主持人设置的默认期限。" : "")
                    + (defaultCriteria ? "\n验收标准采用主持人设置的默认标准。" : "");
            var input = new TaskModels.Input(title,description,meeting.unitId,meeting.projectId,null,List.of(),
                    item.owner(),meeting.host,List.of(),item.priority(),due,defaultCriteria ? rule.criteria() : item.criteria(),
                    meeting.id,segment.id(),"welink-assignment:"+segment.id(),true);
            tasks.assignDirective(tenant,input,new Directive(segment,item.owner(),rule.version(),defaultDue,defaultCriteria,
                    verifiedSpeaker,guest?delegated.get(verifiedSpeaker):0,line,meeting.host));
        }
        return seen.size();
    }

    private TeamMeetings.Meeting originalDirectives(String tenant, TeamMeetings.Meeting meeting,
                                                     Map<String,String> people, String zone) {
        var source = new TeamMeetings.Meeting();
        source.unitId = meeting.unitId;
        source.projectId = meeting.projectId;
        source.title = meeting.title;
        source.canEdit = meeting.canEdit;
        var base = meeting.heldAt.atZone(ZoneId.of(zone));
        source.items = TeamIntakeRules.extract(meeting.segments,true).items().stream()
                .map(item -> TeamIntakeRules.suggest(meeting.segments.get(item.segmentNo()-1),item,people,base))
                .toList();
        matches.annotate(tenant,source);
        return source;
    }

    static boolean explicit(String text, String owner, Map<String,String> people) {
        return explicit(text,owner,people,false);
    }

    private static boolean explicit(String text,String owner,Map<String,String> people,boolean delegated) {
        if (owner == null || owner.isBlank() || !people.containsKey(owner) || text.length()>300
                || CAUTION.matcher(text).find() || SECOND_ACTION.matcher(text).find()
                || CARRY.matcher(text).find() || REVISION.matcher(text).find() || PENDING.matcher(text).find()
                || !owner.equals(TeamIntakeRules.owner(text,people))) return false;
        String display = people.get(owner);
        String names = "@?" + Pattern.quote(owner);
        if (display.length() >= 2) names += "|@?" + Pattern.quote(display);
        String action = "(?:跟进|负责|推进|落实|完成|整理|提交|准备|协调|解决|修复|输出|交付|梳理|制定)";
        String subject = "(?:(?:这个事|这件事|这事|这个问题)[，,]?\\s*)?";
        String who = "(?:" + names + ")\\s*[，,、]?\\s*" + subject + "(?:你|来|你来|请|来负责|去|牵头)?\\s*";
        String prefix = "(?:(?:行动项|待办|任务)[：:]?\\s*)?(?:请|由|让|安排|交给)?\\s*";
        String date = "(?:(?:今[天日]|明[天早日]|后天|(?:下|本|这)?(?:周|星期)[一二三四五六日天])" +
                "(?:(?:上午|中午|下午|晚上)?\\d{1,2}(?:[点时]半?|[:：]\\d{2}))?前?)?";
        return text.matches("^"+subject+prefix+who+date+"\\s*"+action+".*$")
                || (!delegated && text.matches("^[^。！？!?]{1,60}(?:由|交给|安排|请)"+who+action+"(?:一下)?[。！!]*$"));
    }
}
