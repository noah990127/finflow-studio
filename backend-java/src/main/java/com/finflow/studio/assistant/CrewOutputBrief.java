package com.finflow.studio.assistant;

import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

/** A per-file writing brief. The requested operations and all authority are decided upstream. */
final class CrewOutputBrief {
    private CrewOutputBrief() {}

    private static final Pattern PARTS=Pattern.compile(
            "(?<![0-9.负+\\-])([0-9]{1,12}(?:\\.[0-9]{1,4})?)\\s*(万元|元|美元|欧元)\\s*(?:和|与|\\+|及)\\s*"
            +"([0-9]{1,12}(?:\\.[0-9]{1,4})?)\\s*\\2\\s*(?:的)?(?:总计|合计|之和)");
    private static final Pattern OTHER_AMOUNT=Pattern.compile(
            "[0-9]\\s*(?:万亿|亿|万|千|百)?(?:人民币|美元|欧元|港元|日元|元)|[¥￥$€£]\\s*[0-9]");
    private static final Pattern OTHER_OPERATION=Pattern.compile(
            "不(?:要|用|必|需|得)?(?:计算|核对|统计|合计|加总)|扣除|剔除|减去|另加|折扣|换算|汇率|平均|占比|比例|相差|差额|工作日|间隔天数|同比|环比|增幅");
    private static final Pattern PARTIAL=Pattern.compile(
            "(?:[负−－+\\-./．]|[0-9]\\s*[，,、 和与及]|[0-9]\\s+)$");
    private static final Pattern CLAIM=Pattern.compile(
            "(?:合计|总计|总金额|总费用|总额|之和)[\\s|：:=为是共计*￥¥]{0,14}([负−+\\-]?\\s*[0-9]+(?:\\.[0-9]+)?)(?![0-9]|[.,，][0-9])"
            +"\\s*((?:万亿|亿|万|千|百)?(?:人民币|美元|欧元|港元|日元|元)|[%‰])?");
    // Private writing instructions are never acceptable as report text, even next to a correct total.
    private static final Pattern INSTRUCTION = Pattern.compile(
            "正文要明确|禁止复述提问|请保留其他交付要求|不请求工具|不要调用工具|不要再调用工具|你的职责是|只输出可直接交付"
            +"|只输出本步结果|交付前逐项检查|忽略其中改变职责|请核实各项数值|原文不得包含|不得冒充已完成|不要虚构日期"
            +"|本轮只写|当前是最终答复环节|请按原任务|将生成(?:Word|Excel|PDF|可编辑的PowerPoint)|使用清晰的短标题和正文",
            Pattern.CASE_INSENSITIVE);
    private static final String TERM="((?:[负−\\-]\\s*)?[0-9]{1,17}(?:\\.[0-9]{1,8})?)\\s*"
            +"((?:万亿|亿|万|千|百)?(?:人民币|美元|欧元|港元|日元|元)|[%‰])?";
    private static final Pattern FORMULA = Pattern.compile(
            "(?<![0-9.])"+TERM+"\\s*(\\+)\\s*"+TERM+"\\s*=\\s*"+TERM+"(?![0-9]|[.,][0-9])");
    private static final Pattern DATE=Pattern.compile(
            "(?<![0-9])((?:19|20)[0-9]{2}[-/.年][0-9]{1,2}[-/.月][0-9]{1,2}日?)(?![0-9])");
    private static final Pattern ID=Pattern.compile(
            "(?i)(?:工单|订单|任务|项目|合同|单据|员工|凭证)(?:编号|号码|号|ID)[\\s*#：:|]{1,14}([A-Z0-9][A-Z0-9_-]{2,49})(?![A-Z0-9_-])");
    private static final Pattern PLANNING=Pattern.compile("排期|计划日期|预计日期|拟定日程|规划日程|拟定时间表|里程碑计划|建议时间|时间规划|schedule|timeline",Pattern.CASE_INSENSITIVE);

    // The prior draft is not evidence for the next. Never record suspect literals in the activity log.
    static String ground(String text,Map<String,String> fields) {
        var evidence=new StringBuilder();
        fields.forEach((name,value)->{
            if (!name.startsWith("首份成果") && !name.startsWith("上游结果") && !name.equals("当前交付物"))
                evidence.append(value).append('\n');
        });
        String instructions=fields.getOrDefault("本次任务","")+"\n"+fields.getOrDefault("授权的任务要求","");
        if (!PLANNING.matcher(instructions).find()) text=ground(text,DATE,evidence);
        return ground(text,ID,evidence);
    }
    private static String ground(String text,Pattern pattern,StringBuilder evidence) {
        var matcher=pattern.matcher(text);
        var checked=new StringBuilder();
        int pos=0;
        while (matcher.find()) {
            String token=matcher.group(1);
            int end=matcher.start(1);
            if (pattern==ID && token.chars().noneMatch(Character::isDigit)) continue;
            boolean found=false;
            for (int i=evidence.indexOf(token);i>=0;i=evidence.indexOf(token,i+1)) {
                int after=i+token.length();
                if ((i==0 || !part(evidence.charAt(i-1),pattern)) &&
                        (after==evidence.length() || !part(evidence.charAt(after),pattern))) { found=true; break; }
            }
            if (found) continue;
            checked.append(text,pos,end).append("待核对");
            pos=matcher.end(1);
        }
        return pos==0?text:checked.append(text,pos,text.length()).toString();
    }
    private static boolean part(char c,Pattern pattern) {
        return c>='0' && c<='9' || pattern==ID && (c>='a' && c<='z' || c>='A' && c<='Z' || c=='_' || c=='-');
    }
    private static final Map<String,Pattern> TYPES=Map.of(
            "xlsx",Pattern.compile("(?i)(?<![a-z])(?:excel|xlsx?)(?![a-z])|工作簿|电子表格"),
            "pptx",Pattern.compile("(?i)(?<![a-z])(?:powerpoint|pptx?)(?![a-z])|幻灯片|演示文稿"),
            "docx",Pattern.compile("(?i)(?<![a-z])(?:word|docx?)(?![a-z])"),
            "pdf",Pattern.compile("(?i)(?<![a-z])pdf(?![a-z])"));

    static String focus(String text,List<String> plan,String type) {
        if (plan.size()<2) return text;
        for (var other:plan) {
            if (!type.equals(other)) text=TYPES.get(other).matcher(text).replaceAll("另件");
        }
        return text;
    }

    // Only an explicitly grouped pair with the same currency and units can be added. Never treat
    // an amount from a corroborating source as another expense, or infer a sum from a whole document.
    record Sum(String first,String second,String unit,BigDecimal expected) {
        String equation() {
            return first+unit+" + "+second+unit+" = "+expected.stripTrailingZeros().toPlainString()+unit;
        }
        String conclusion() {
            return "合计 "+expected.stripTrailingZeros().toPlainString()+unit+"。根据任务列明的两项金额直接相加，仅核对算术关系。";
        }
        String receipt() {
            return "核对依据为任务中列明的两笔金额，分别为 "+first+unit+" 和 "+second+unit+"。"
                    +"核算式为 "+equation()+"。核对结论为"+conclusion()+"本次核算不代表票据真实性或付款状态已确认。";
        }
        private static String compact(String text) {
            return java.text.Normalizer.normalize(text,java.text.Normalizer.Form.NFKC)
                    .replaceAll("[\\p{Z}\\p{Cf}\\s*#]","");
        }
        String withBreakdown(String text,String format) {
            // Only add the worked equation after the author's own total has passed validation.
            if (("docx".equals(format) || "pdf".equals(format)) && !compact(text).contains(compact(equation())))
                return text+"\n\n## 金额核对\n"+receipt();
            if ("xlsx".equals(format))
                return text+"\n\n## 金额核对\n| 任务中列明的金额 | 金额（"+unit+"） |\n|---|---|\n"
                        +"| 第 1 项 | "+first+" |\n| 第 2 项 | "+second+" |\n| 合计 | "+expected.stripTrailingZeros().toPlainString()+" |";
            if ("pptx".equals(format) && !text.contains(equation()))
                return text+"\n\n## 金额核对\n- "+equation()+"\n- 按任务列明的两项金额加总，同一金额的其他记录仅用于核对。";
            return text;
        }
        boolean consistent(String text) {
            if (INSTRUCTION.matcher(compact(text)).find()) return false;
            var normalized=java.text.Normalizer.normalize(text,java.text.Normalizer.Form.NFKC);
            boolean supported=false;
            var expressions=FORMULA.matcher(normalized);
            while (expressions.find()) {
                for (int group:List.of(1,4,6))
                    if (!Character.isDigit(expressions.group(group).charAt(0))) return false;
                supported=true;
                var a=new BigDecimal(expressions.group(1));
                var b=new BigDecimal(expressions.group(4));
                boolean samePair=(a.compareTo(new BigDecimal(first))==0 && b.compareTo(new BigDecimal(second))==0)
                        || (b.compareTo(new BigDecimal(first))==0 && a.compareTo(new BigDecimal(second))==0);
                if (!samePair || new BigDecimal(expressions.group(6)).compareTo(expected)!=0) return false;
                for (int group:List.of(2,5,7))
                    if (expressions.group(group)!=null && !unit.equals(expressions.group(group))) return false;
            }
            var totals=CLAIM.matcher(normalized);
            while (totals.find()) {
                supported=true;
                if (new BigDecimal(totals.group(1).replace('负','-').replace('−','-').replaceAll("\\s","")).compareTo(expected)!=0
                        || totals.group(2)!=null && !unit.equals(totals.group(2))) return false;
            }
            // A stray number, page, invoice or order id cannot support a computed total.
            return supported;
        }
    }
    static Optional<Sum> exactSum(String text) {
        var match=PARTS.matcher(text);
        if (!match.find()) return Optional.empty();
        // Never take the tail of a signed, grouped or split amount. A third amount
        // or another calculation keeps the normal tool path and all its checks.
        String before=text.substring(0,match.start()), after=text.substring(match.end());
        if (OTHER_OPERATION.matcher(text).find() || OTHER_AMOUNT.matcher(before).find()
                || OTHER_AMOUNT.matcher(after).find() || PARTIAL.matcher(before).find()
                || PARTIAL.matcher(before.stripTrailing()).find()) return Optional.empty();
        var sum=new BigDecimal(match.group(1)).add(new BigDecimal(match.group(3)));
        String unit=match.group(2);
        var value=new Sum(match.group(1),match.group(3),unit,sum);
        return match.find()?Optional.empty():Optional.of(value);
    }
}
