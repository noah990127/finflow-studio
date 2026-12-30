package com.finflow.studio.assistant;

import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Conservative backstop for unattended delivery. Presence is not proof of correctness. */
final class CrewDeliveryReview {
    private CrewDeliveryReview() {}

    // A unit or a currency sign is required. "12" in an identifier cannot justify "12万元".
    private static final String NUMBER = "(?:[0-9]{1,3}(?:,[0-9]{3})++|[0-9]++)(?:\\.[0-9]++)?";
    private static final String UNIT = "(?:%|‰|个百分点|(?:万亿|亿|万|千|百)?(?:人民币|美元|欧元|港元|日元|元))";
    private static final Pattern FIGURE = Pattern.compile(
            "(?<![0-9.])(?:[+−-][ \\t]*+)?(?:[¥$€£][ \\t]*+" + NUMBER + "[ \\t]*+" + UNIT + "?|"
                    + NUMBER + "[ \\t]*+" + UNIT + ")");

    // A model may quote an operation as a JSON example instead of actually requesting a tool.
    // It has no authority to invoke anything. Keep it private until a human has checked the answer.
    private static final Pattern TOOL_KEY = Pattern.compile("\"tool\"\\s*+:");
    private static final Pattern OP_KEY = Pattern.compile("\"op\"\\s*+:");
    private static final Pattern VALUES_KEY = Pattern.compile("\"values\"\\s*+:");

    private static final Pattern RESULT_NUMBER = Pattern.compile(
            "((?:[+−-][ \\t]*+|(?<![0-9.]))" + NUMBER + ")[ \\t]*+(%|‰|天|个百分点)?");
    static boolean reportsToolResult(String expected, String answer) {
        // Only check the result returned by the local calculator for this particular step.
        // A longer numeric string containing the digits or a number with a different sign/unit is not a match.
        var wanted = RESULT_NUMBER.matcher(expected);
        if (!wanted.lookingAt()) return false;
        var found = RESULT_NUMBER.matcher(Normalizer.normalize(answer, Normalizer.Form.NFKC));
        var value = decimal(wanted.group(1));
        while (found.find()) {
            if (java.util.Objects.equals(wanted.group(2),found.group(2))
                    && value.compareTo(decimal(found.group(1)))==0) return true;
        }
        return false;
    }

    private static java.math.BigDecimal decimal(String figure) {
        return new java.math.BigDecimal(figure.replace(" ","").replace("\t","")
                .replace(",","").replace('−','-'));
    }

    private static Set<String> figures(String text) {
        var values = new LinkedHashSet<String>();
        if (text == null || text.isBlank()) return values;
        var matcher = FIGURE.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC));
        while (matcher.find()) {
            values.add(matcher.group().replace(" ", "").replace("\t","").replace(",","").replace('−','-'));
        }
        return values;
    }

    private static final Pattern CITATION=Pattern.compile("\\[依据([0-9]++)]");
    private static final Pattern OPEN_ITEM=Pattern.compile("待补充|待填写|待核实|待确认|待核对|尚待拍板|未提供依据|未能核实|需要确认|(?i:\\bTODO\\b|\\bTBD\\b)");

    /** Facts and acceptance are adjudicated by the owner. These checks only identify review priorities. */
    static String draft(String input,String context,String material,String answer,int entries) {
        var checks=new java.util.ArrayList<String>();
        String issue=warning(input,context,material,answer);
        if (!issue.isEmpty()) checks.add(issue.replace("自动提交已暂停。",""));
        var citation=CITATION.matcher(answer);
        boolean found=false;
        while (citation.find()) {
            found=true;
            var index=citation.group(1);
            if (index.length()>2 || index.startsWith("0") || Integer.parseInt(index)>entries) {
                checks.add("正文有找不到对应记录的依据编号，请核对原文。");
                break;
            }
        }
        if (!found && entries>0) checks.add("正文未标明依据编号，请核实是否采用项目资料。");
        if (checks.isEmpty()) return "未发现明显的金额、比例、工具请求或编号异常。仍需核对事实和验收标准。";
        return String.join(" ",checks);
    }

    static String warning(String input, String context, String material, String answer) {
        if (answer != null && (TOOL_KEY.matcher(answer).find()
                || (OP_KEY.matcher(answer).find() && VALUES_KEY.matcher(answer).find())))
            return "自动提交已暂停。正文可能包含未执行的工具请求，请核对工具回执和最终成果。";
        var extra = figures(answer);
        // Upstream model output and model-selected calculator operands are not independent evidence.
        extra.removeAll(figures(input));
        extra.removeAll(figures(context));
        extra.removeAll(figures(material));
        if (extra.isEmpty()) return answer!=null && OPEN_ITEM.matcher(answer).find()
                ? "自动提交已暂停。正文仍有待核实或待补充的内容，请先核对。":"";
        var examples = extra.stream().limit(3).map(n -> n.length()>32 ? n.substring(0,30)+"…" : n).toList();
        return "自动提交已暂停。请核对" + String.join("、",examples)
                + (extra.size()>3 ? "等 " + extra.size() + " 项" : "")
                + "的计算依据。任务和授权资料中未找到相同数值及单位。";
    }
}
