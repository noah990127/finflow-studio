package com.finflow.studio.teamops;

import com.finflow.studio.worker.WorkerClient;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Preserve a raw transcript alongside addressable excerpts. Unknown speakers and times stay empty. */
record TeamMeetingTranscript(String raw, List<Segment> segments) {
    record Segment(String id, String speaker, String at, String text) { }

    private static final int TEXT_MAX = 100_000;
    private static final Pattern TIME = Pattern.compile(
            "^\\[?((?:\\d{1,3}:)?[0-5]?\\d:[0-5]\\d(?:[.,]\\d{1,3})?)\\]?\\s*(.*)$");
    private static final Pattern SPEAKER = Pattern.compile("^([\\p{L}\\d._ -]{1,40})[：:]\\s*(.+)$");
    private static final Pattern VOICE = Pattern.compile("^<v\\s+([^>]{1,80})>(.+?)(?:</v>)?$");
    private static final Set<String> LABELS = Set.of("行动项", "待办", "任务", "决议", "决定", "决策", "风险", "观点",
            "事实", "议题", "待澄清", "问题", "建议", "结论", "主题", "议程", "待确认", "待决", "待拍板", "待协调", "观点与建议", "意见",
            "提议", "会议决议", "最终决定", "会议决定", "讨论意见", "正式通过", "一致通过", "阻塞", "阻碍", "隐患", "困难", "卡点",
            "依赖", "现状", "进展", "最新进展", "数据", "当前进度", "当前风险", "验收", "负责人", "截止", "todo", "action", "http", "https");

    TeamMeetingTranscript {
        if (raw.length() > TEXT_MAX || raw.indexOf('\0') >= 0) throw new IllegalArgumentException("转写文本需为不超过十万字的有效文本");
        if (segments.isEmpty()) throw new IllegalArgumentException("请提供有内容的转写或任务说明");
        if (segments.size() > 5000) throw new IllegalArgumentException("转写超过 5000 段，请分场次导入");
        segments = List.copyOf(segments);
    }

    static TeamMeetingTranscript decode(byte[] bytes, boolean subtitles) {
        try {
            return parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(), subtitles);
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("请使用 UTF-8 编码的文本文件");
        }
    }

    static TeamMeetingTranscript parse(String text, boolean subtitles) {
        return parse(text, subtitles, null);
    }

    // Preserve provenance across timestamps, blank lines and multiple segments within one utterance.
    static TeamMeetingTranscript parse(String text, boolean subtitles, List<Integer> lineNumbers) {
        if (text == null || text.length() > TEXT_MAX) throw new IllegalArgumentException("请输入不超过十万字的文本");
        var out = new ArrayList<Segment>();
        var lines = text.replaceFirst("^\ufeff", "").split("\\R");
        String cue = "";
        for (int i = 0; i < lines.length; i++) {
            var line = lines[i].strip();
            if (line.isEmpty()) { cue = ""; continue; }
            if (subtitles && (line.startsWith("WEBVTT") || (i + 1 < lines.length && lines[i + 1].contains("-->")))) continue;
            String at = cue, speaker = "";
            var time = TIME.matcher(line);
            if (time.matches()) {
                at = time.group(1).replace(',', '.');
                line = time.group(2);
                if (line.startsWith("-->")) { cue = at; continue; }
            }
            var voice = VOICE.matcher(line);
            var person = SPEAKER.matcher(line);
            if (voice.matches()) {
                speaker = voice.group(1).strip();
                line = voice.group(2);
            } else if (person.matches() && !LABELS.contains(person.group(1).strip().toLowerCase(Locale.ROOT))
                    && !person.group(1).matches("[Pp][0-3]")
                    && !(person.group(1).matches(".*\\d") && person.group(2).matches("^\\d{2}.*"))) {
                speaker = person.group(1).strip();
                line = person.group(2);
            }
            int before = out.size();
            append(out, speaker, at, line);
            if (lineNumbers != null)
                for (int n = before; n < out.size(); n++) lineNumbers.add(i + 1);
        }
        return new TeamMeetingTranscript(text, out);
    }

    // Preserve the original text separately. Never split on a name alone (it might be a recipient).
    // A verified host line split here is *always* left for review by EnterpriseAutoAssign.
    private static final Pattern BOUNDARY = Pattern.compile("[，,。]|(?:并且|同时|另外|以及)");
    private static final Pattern HESITANT = Pattern.compile(
            "[？?“”‘’\"]|如果|或者|是否|考虑|例如|比如|可能|待定|还是|取消|暂停|暂缓|撤回|不要|改为|改由|不再|建议|假如|听说");
    private static final Pattern DIRECTIVE = Pattern.compile(
            "负责|提交|交付|落实|跟进|梳理|完成|整理|安排|推进|输出|提供|准备|解决|修复|制定|协调|核对|查明|处理|检查|复核|更新");

    TeamMeetingTranscript splitDirectives(Map<String,String> people, List<Integer> lines) {
        if (people.isEmpty()) return this;
        var output = new ArrayList<Segment>();
        var expanded = new ArrayList<Integer>();
        for (int index = 0; index < segments.size(); index++) {
            var segment = segments.get(index);
            int before = output.size();
            String text = segment.text();
            int from = 0;
            if (!HESITANT.matcher(text).find()) {
                var boundaries = BOUNDARY.matcher(text);
                while (boundaries.find()) {
                    // Check only the next clause so later names do not mask a clear directive.
                    String right = text.substring(boundaries.end(), Math.min(boundaries.end()+160, text.length())).strip();
                    var stop = BOUNDARY.matcher(right);
                    if (stop.find()) {
                        String first = right.substring(0, stop.start());
                        // “李强，你来跟进” places a second comma after the addressee.
                        if (DIRECTIVE.matcher(first).find() || TeamIntakeRules.owner(first,people).isEmpty())
                            right = first;
                        else if (stop.find()) right = right.substring(0, stop.start());
                    }
                    if (!DIRECTIVE.matcher(right).find()) continue;
                    String who = TeamIntakeRules.owner(right, people);
                    if (who.isEmpty()) continue;
                    String prefix = right.replaceFirst("^(?:请|由|让|安排|交给)?\\s*@?", "");
                    String name = people.get(who);
                    if (!prefix.startsWith(who) && !(name.length() >= 2 && prefix.startsWith(name))) continue;
                    String left = text.substring(from, boundaries.start()).strip();
                    if (!DIRECTIVE.matcher(left).find() || TeamIntakeRules.owner(left, people).isEmpty()) continue;
                    output.add(new Segment(UUID.randomUUID().toString(), segment.speaker(), segment.at(), left));
                    from = boundaries.end();
                }
            }
            output.add(from == 0 ? segment : new Segment(UUID.randomUUID().toString(),
                    segment.speaker(), segment.at(), text.substring(from).strip()));
            if (lines != null)
                for (int n = before; n < output.size(); n++) expanded.add(lines.get(index));
        }
        if (lines != null) {
            lines.clear();
            lines.addAll(expanded);
        }
        return new TeamMeetingTranscript(raw, output);
    }

    static TeamMeetingTranscript media(WorkerClient.ParsedDocument transcript) {
        var out = new ArrayList<Segment>();
        var raw = new StringBuilder();
        for (var chunk : transcript.chunks()) {
            if (chunk.location() == null || !(chunk.location().get("start_seconds") instanceof Number start)
                    || !Double.isFinite(start.doubleValue()) || start.doubleValue() < 0) {
                throw new IllegalStateException("转写结果缺少有效时间戳，请重新转写");
            }
            long seconds = start.longValue();
            String at = String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
            var speaker = Objects.toString(chunk.location().get("speaker"), "");
            raw.append('[').append(at).append("] ").append(chunk.text()).append('\n');
            if (raw.length() > TEXT_MAX) throw new IllegalArgumentException("转写超过十万字，请分场次导入");
            append(out, speaker, at, chunk.text());
        }
        return new TeamMeetingTranscript(raw.toString(), out);
    }

    private static void append(List<Segment> out, String speaker, String at, String line) {
        // Separate multiple actions from the same utterance without discarding the speaker or timestamp.
        for (var part : line.split("[；;](?!\\s*(?:验收|交付标准|截止|负责人))|(?<=。)(?=\\s*(?:待办|行动项|任务|决策|风险|@))")) {
            var text = part.strip();
            for (int from = 0; from < text.length();) {
                int end = Math.min(text.length(), from + 2000);
                if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
                out.add(new Segment(UUID.randomUUID().toString(), speaker, at, text.substring(from, end)));
                from = end;
            }
        }
    }
}
