package com.finflow.studio.teamops;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Local, deterministic matching. No task text is placed in URLs or sent to a model. */
final class MethodMatch {
    private static final Pattern WORD=Pattern.compile("\\p{IsHan}+|[a-z][a-z0-9]{2,}");
    private static final Set<String> GENERIC=Set.of("工作","项目","任务","方法","检查","完成","结果","提交","整理",
            "核对","处理","数据","提供","本次","验收","流程","进行","要求","准备","团队","汇总","执行","确认");
    private final String title;
    private final Set<String> primary, secondary;

    MethodMatch(String title,String criteria) {
        this.title=clean(title);
        primary=terms(this.title);
        secondary=terms(clean(criteria));
    }

    private static String clean(String value) {
        return Normalizer.normalize(Objects.toString(value,""),Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).strip();
    }

    private static Set<String> terms(String value) {
        var words=new HashSet<String>();
        var matcher=WORD.matcher(value);
        while (matcher.find()) {
            String part=matcher.group();
            if (part.charAt(0)<128) words.add(part);
            else {
                int[] chars=part.codePoints().toArray();
                for (int i=1;i<chars.length;i++) {
                    String pair=new String(chars,i-1,2);
                    if (!GENERIC.contains(pair)) words.add(pair);
                }
            }
        }
        return words;
    }

    int score(String name,String scenario) {
        String method=clean(name);
        var labels=terms(method);
        if (!labels.isEmpty() && title.contains(method)) return 10000+labels.size();
        var candidates=terms(clean(scenario));
        candidates.addAll(labels);
        int score=0, overlap=0;
        for (var token:candidates) {
            boolean main=primary.contains(token);
            if (!main && !secondary.contains(token)) continue;
            score+=(main?4:1)*(labels.contains(token)?3:1);
            overlap+=token.length()>2?2:1;
        }
        return overlap>=2 ? score : 0;
    }
}
