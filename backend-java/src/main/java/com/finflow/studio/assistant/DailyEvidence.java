package com.finflow.studio.assistant;

import java.util.function.BiFunction;

/** Map the whole source, without sending file names or dropping the tail of a long document. */
final class DailyEvidence {
    static final int MAX_FILES=50;
    static final int MAX_CHARS=120000;
    static final class Invalid extends IllegalArgumentException {
        Invalid(String message) { super(message); }
    }
    private DailyEvidence() {}
    static String fit(String original,int budget,BiFunction<String,Integer,String> summarize) {
        if (original.length()<=budget) return original;
        if (original.length()>MAX_CHARS)
            throw new Invalid("单份资料的解析文字超过 12 万字，请拆分后处理。");
        String label="【分段摘要，须核对原文】\n";
        int limit=budget-label.length();
        var pieces=new StringBuilder();
        for(int from=0;from<original.length();) {
            int end=Math.min(original.length(),from+10000);
            if (end<original.length() && Character.isHighSurrogate(original.charAt(end-1))) end--;
            String span=original.substring(from,end);
            int size=Math.min(700,limit);
            if(!span.isBlank()) pieces.append(span.length()<=size?span:compress(span,size,summarize)).append('\n');
            from=end;
        }
        String result=pieces.toString().strip();
        if (result.isEmpty()) throw new Invalid("材料中没有可核对的文字，请检查解析结果。");
        return label+(result.length()<=limit?result:compress(result,limit,summarize));
    }
    private static String compress(String source,int size,BiFunction<String,Integer,String> summarize) {
        for(int attempt=0;attempt<2;attempt++){
            String text=summarize.apply(source,size/(attempt+1));
            if (text!=null && !text.isBlank() && text.length()<=size && text.indexOf(0)<0) return text.strip();
        }
        throw new Invalid("分段摘要未通过长度或内容检查。没有跳过这份资料，可从已处理的文件继续。");
    }
}
