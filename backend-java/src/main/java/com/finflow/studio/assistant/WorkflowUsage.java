package com.finflow.studio.assistant;

import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;

/** Instructions belong to the published version. Only a declared slot can change on rerun. */
public record WorkflowUsage(String mode, String instructions, String placeholder, String example, String inheritance) {
    private static final Pattern LINK = Pattern.compile("(?iu)^(?:这是(?:本周|这周|本次|这次|今天|新一轮)?的?(?:会议|周会|例会|资料|链接)(?:链接)?[：:]\\s*)?(https?://[^\\s<>]+)$");
    public WorkflowUsage {
        if (mode==null || !List.of("TEXT","LINK","REUSE").contains(mode)) throw new IllegalArgumentException("使用方式须为 TEXT、LINK 或 REUSE");
        instructions = clean(instructions, 160);
        placeholder = clean(placeholder, 60);
        example = clean(example, 160);
        inheritance = clean(inheritance, 160);
        if (instructions.isBlank() || placeholder.isBlank()) throw new IllegalArgumentException("请说明每次使用方式和输入提示");
    }
    private static String clean(String value, int limit) {
        var s=Objects.toString(value,"").strip();
        if(s.length()>limit || s.matches("(?is).*https?://\\S*[?#]\\S*.*"))
            throw new IllegalArgumentException("使用说明过长或包含带参数的网址，请用简短示例");
        return s;
    }
    boolean fresh(){return !"REUSE".equals(mode);}
    static String link(String goal) {
        var match=LINK.matcher(goal.strip());
        return match.matches()?match.group(1):null;
    }
    static String sameSite(String original,String value) {
        var base=URI.create(original);
        var url=URI.create(value);
        if(value.length()>4096 || url.getScheme()==null || url.getHost()==null || url.getUserInfo()!=null ||
           !Set.of("https","http").contains(url.getScheme().toLowerCase(Locale.ROOT)) ||
           !url.getScheme().equalsIgnoreCase(base.getScheme()) || !url.getHost().equalsIgnoreCase(base.getHost()) ||
           url.getPort()!=base.getPort())
            throw new IllegalArgumentException("请发送与原工作流同一网站的业务链接");
        return value;
    }
    static String textSource(List<FixedWorkDefinition.Step> steps) {
        var ids=steps.stream().flatMap(s->s.inputs().stream())
                .filter(i->i.previousOutput()==null || i.previousOutput().isBlank())
                .map(FixedWorkDefinition.Input::resourceId).filter(id->id!=null && !id.isBlank()).distinct().toList();
        if(ids.size()!=1)throw new IllegalArgumentException("TEXT 需要一份明确的本轮输入资料，历史资料请用 previousOutput");
        return ids.getFirst();
    }
}
