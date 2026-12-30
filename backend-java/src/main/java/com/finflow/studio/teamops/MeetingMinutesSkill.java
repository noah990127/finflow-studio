package com.finflow.studio.teamops;

import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

import static com.finflow.studio.teamops.TeamIntake.*;
import static com.finflow.studio.teamops.TeamMeetingTranscript.Segment;

/** The model never supplies a database identifier. Resolve every cited ordinal against this capture only. */
final class MeetingMinutesSkill {
    static final String VERSION = "meeting-minutes-v2";
    static final List<String> SECTIONS = List.of("topics","facts","opinions","decisions","risks","questions");
    private static final Pattern DECISION = Pattern.compile("决策|决定|决议|一致通过|正式通过");
    private static final Pattern UNSETTLED = Pattern.compile(
            "[？?]|如果|假如|尚未|暂未|没有|并未|待定|未决定|待确认|待审批|待拍板|未通过|未批准|未决|未作出|是否|"
            + "待决定|待决策|尚待|有待|未做|未作|还没|仍需|拟定|拟决定|计划决定|建议|可能|考虑|希望|提议|商量|举例|例如|比如|"
            + "决定权|决定因素|决策权|决策人|讨论决定前|引用|转述|听说|上次|上回|上周|之前的|并非|不代表|"
            + "不是|不能决定|不会决定|不做决定|不作决定|未达成|尚无|撤销|作废|撤回|取消原|[“”‘’\"]");
    private static final Pattern REVISION = Pattern.compile(
            "(?:撤销|撤回|取消|更正|推翻|作废).{0,14}(?:决定|决议|决策|刚才|上条|上一条|前面)|(?:决定|决议|决策).{0,12}(?:撤回|撤销|作废)");
    private static final Pattern QUANTITY = Pattern.compile(
            "[-+]?\\d+(?:[.,:]\\d+)*(?:%|％|万元|亿元|元|万|亿|人|页|天|小时|分钟|月|日|年|倍|个|条|项)?"
            + "|(?:本|下下|下|这)?(?:周|星期)[一二三四五六日天]|今天|明天|后天|昨日|明日|今日");
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}\\u202a-\\u202e\\u2066-\\u2069]");
    private static final Pattern RESERVED = Pattern.compile("^(?:决策|决议|决定|行动项|交办|待办|任务)[：:]");
    private static final List<String> QUALIFIERS = List.of("尚未","未完成","未通过","未上线","未提交","未决定","不能","不会","没有","不含","不超过",
            "不少于","暂缓","暂停","延期","预计","估计","拟于","可能","待定","仅供","约为","计划","建议","不建议","如果");

    private MeetingMinutesSkill() {}

    // Fail closed if the signed-in build does not contain the corresponding skill version.
    private static final class Resource {
        static final String PROMPT = read();
        static String read() {
            try {
                var skill = new ClassPathResource("skills/meeting-minutes/SKILL.md").getContentAsString(StandardCharsets.UTF_8)
                        .replace("\r\n","\n");
                if (skill.contains("\nversion: "+VERSION+"\n") && skill.length() <= 16000) return skill;
            } catch (IOException missing) {
                // The existing local path can still produce a reviewable draft.
            }
            return "";
        }
    }

    static String prompt() {
        if (Resource.PROMPT.isEmpty()) throw invalid();
        return Resource.PROMPT;
    }

    static boolean decided(String text) {
        return DECISION.matcher(text).find() && !UNSETTLED.matcher(text).find() && !REVISION.matcher(text).find();
    }

    static boolean revises(String text) { return REVISION.matcher(text).find(); }

    static List<List<String>> sections(Minutes m) {
        return List.of(m.topics(),m.facts(),m.opinions(),m.decisions(),m.risks(),m.questions());
    }

    record Notes(Minutes minutes, Map<String,List<String>> sources) {}

    static Notes review(JsonNode minutes, Map<String,String> excerpts, List<Segment> segments) {
        if (!minutes.isObject() || minutes.size()!=6) throw invalid();
        var lines = new ArrayList<List<String>>();
        var sources = new LinkedHashMap<String,List<String>>();
        int correction = 0;
        for (int i=0;i<segments.size();i++) if (revises(segments.get(i).text())) correction=i+1;
        for (var key:SECTIONS) {
            var rows = minutes.path(key);
            if (!rows.isArray() || rows.size()>100) throw invalid();
            var kept = new LinkedHashMap<String,String>();
            for (var row:rows) {
                if (!row.isObject() || row.size()!=3 || !row.path("segmentNo").isInt()
                        || !row.path("quote").isString() || !row.path("text").isString()) throw invalid();
                int index=row.path("segmentNo").intValue();
                String quote=row.path("quote").stringValue().strip(), text=row.path("text").stringValue().strip();
                String source=excerpts.get(Integer.toString(index));
                if (index<1 || index>segments.size() || source==null || quote.isBlank() || !source.contains(quote)
                        || text.isEmpty() || text.length()>2000 || CONTROL.matcher(text).find()
                        || TeamIntake.containsCredential(text)) throw invalid();
                if (key.equals("decisions")) {
                    if (index<=correction || !decided(source) || !source.equals(text) || !source.equals(quote)) throw invalid();
                // A substring may omit a negation or turn “98%” into “8%”. Check both transitions.
                } else if (RESERVED.matcher(text).find() || !supported(quote,source) || !supported(text,quote)) throw invalid();
                kept.putIfAbsent(text,segments.get(index-1).id());
            }
            lines.add(List.copyOf(kept.keySet()));
            sources.put(key,List.copyOf(kept.values()));
        }
        var value=new Minutes(lines.get(0),lines.get(1),lines.get(2),lines.get(3),lines.get(4),lines.get(5));
        value.validate();
        return new Notes(value, sources);
    }

    // Mechanical checks complement, not replace, the host's semantic review.
    static boolean supported(String text, String quote) {
        if (text.isBlank() || quote.isBlank()) return false;
        var numbers=new HashSet<String>();
        QUANTITY.matcher(quote).results().forEach(m->numbers.add(m.group()));
        if (QUANTITY.matcher(text).results().anyMatch(m -> !numbers.contains(m.group()))) return false;
        for (var q:QUALIFIERS) if (quote.contains(q) && !text.contains(q)) return false;
        if (quote.contains(text)) return true;
        for (int i=1;i<text.length();i++) {
            char current=text.charAt(i), previous=text.charAt(i-1);
            if (Character.isLetterOrDigit(current) && Character.isLetterOrDigit(previous)
                    && quote.contains(text.substring(i-1,i+1))) return true;
        }
        return false;
    }

    static Map<String,List<String>> localSources(Minutes minutes,List<Segment> segments) {
        var byText=new HashMap<String,String>();
        for (var segment:segments) byText.putIfAbsent(segment.text(),segment.id());
        var sources=new LinkedHashMap<String,List<String>>();
        var lines=sections(minutes);
        for (int i=0;i<SECTIONS.size();i++)
            sources.put(SECTIONS.get(i), lines.get(i).stream().map(line->byText.getOrDefault(line,"")).toList());
        return sources;
    }

    // Human corrections keep an anchor only for exact unchanged text in the same section.
    // Return no private draft content, including for a participant who cannot read v1.
    static Map<String,List<String>> publishedSources(Draft draft, Minutes current) {
        if (draft.minuteSources()==null || draft.minutes()==null) return Map.of();
        var result=new LinkedHashMap<String,List<String>>();
        var before=sections(draft.minutes());
        var after=sections(current);
        for (int i=0;i<SECTIONS.size();i++) {
            String key=SECTIONS.get(i);
            var ids=draft.minuteSources().get(key);
            if (ids==null || ids.size()!=before.get(i).size()) continue;
            var lookup=new HashMap<String,String>();
            for (int n=0;n<ids.size();n++) lookup.put(before.get(i).get(n),ids.get(n));
            result.put(key, after.get(i).stream().map(line->lookup.getOrDefault(line,"")).toList());
        }
        return result;
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("纪要证据或格式不符合要求"); }
}
