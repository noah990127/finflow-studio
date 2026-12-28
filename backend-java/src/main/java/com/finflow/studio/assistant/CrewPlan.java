package com.finflow.studio.assistant;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Content guides a proposed plan. Only separately granted capabilities can execute it. */
public final class CrewPlan {
    private CrewPlan() {}
    public static final Set<String> FORMATS=Set.of("docx","pdf","xlsx","pptx");
    public static final List<String> TOOLS=List.of("MINUTES","MAIL","WETASK","BROWSER");
    private static final Pattern FORMAT=Pattern.compile(
            "(?i)(?:\\b(?:xlsx?|excel|spreadsheet|pptx?|powerpoint|pdf|word|docx?)\\b|演示文稿|幻灯片|电子表格|工作簿|演示稿|简报幻灯|(?<![a-z0-9])(?:excel|spreadsheet|pptx?|powerpoint|xlsx?|pdf|word|docx?)(?![a-z0-9]))");
    private static final Pattern PRESENT=Pattern.compile("路演|演示|汇报材料|汇报页|逐页|投影片|slides?|slide deck|presentation");
    private static final Pattern TABLE=Pattern.compile("明细表|对账表|对比表|统计表|数据表|台账|按列|表格|收支表|预算表|汇总表|排期表|workbook|tabular|data table");
    private static final Pattern MENTION=Pattern.compile("《([^》]{2,64})》|[“「\"]([^”」\"]{2,64})[”」\"]|(?:主题|关键词|subject)\\s*[:：]\\s*([^，。；\\n]{2,64})",Pattern.CASE_INSENSITIVE);

    public static String format(String text,String recommended) {
        String clean=Normalizer.normalize(text,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        var matches=FORMAT.matcher(clean);
        String explicit=null;
        while (matches.find()) {
            String before=clean.substring(Math.max(0,matches.start()-8),matches.start());
            if (before.matches("(?s).*(?:无需|不要|排除|读取|来源|参考|导入|从|根据|基于|原始|参照|不用)\\s*(?:的)?$")) continue;
            String f=matches.group();
            explicit=f.startsWith("xl") || Set.of("excel","spreadsheet","电子表格","工作簿").contains(f) ? "xlsx"
                    : f.equals("pdf")?"pdf": f.equals("word") || f.startsWith("doc")?"docx":"pptx";
        }
        if (explicit!=null) return explicit;
        if (PRESENT.matcher(clean).find()) return "pptx";
        if (TABLE.matcher(clean).find()) return "xlsx";
        return recommended!=null && FORMATS.contains(recommended)?recommended:"docx";
    }

    public static String instructions(String format) {
        return switch (format) {
            case "xlsx" -> "将生成 Excel 工作簿。每个工作表用一行 ## 短标题，随后输出 Markdown 表格，必须有列名、分隔行、逐条数据。金额和百分比使用数值，单位放在列名；不要生成公式或代码。";
            case "pptx" -> "将生成可编辑的 PowerPoint。按内容分成多页，每页以 ## 加独立标题开头，随后用 2 到 4 条简短要点说明。不要写排版指令。";
            case "pdf" -> "将生成 PDF，使用清晰的短标题和正文。";
            default -> "将生成 Word 文档，使用清晰的短标题和正文。";
        };
    }

    public static String label(String type) {
        return switch (type) {
            case "xlsx" -> "Excel";
            case "pptx" -> "PowerPoint";
            case "pdf" -> "PDF";
            case "MINUTES" -> "WeLink 会议纪要";
            case "MAIL" -> "Outlook 邮件";
            case "WETASK" -> "相关 WeTask 工单";
            case "BROWSER" -> "本机网页";
            default -> "Word";
        };
    }

    private static boolean mentions(String input,String regex) {
        return Pattern.compile(regex,Pattern.CASE_INSENSITIVE).matcher(input).find();
    }

    // Do not forward credentials, tracking parameters or internal addresses to a model.
    public static String withoutLinks(String text) {
        return text.replaceAll("(?i)https?://[^\\s，。；、<>‘’“”「」]+","[指定网页]");
    }

    public static List<String> required(String input) {
        return sources(input,List.of());
    }

    public static List<String> sources(String input,List<String> recommended) {
        var result=new ArrayList<String>();
        if (mentions(input,"会议纪要|会议记录|周会纪要|例会纪要|会后纪要|(?:查|根据|结合|参考|读取).{0,18}(?:周会|例会|纪要)|meeting (?:minutes|notes)")) result.add("MINUTES");
        if (mentions(input,"邮件|邮箱|收件箱|来信|outlook|\\be-?mails?\\b|\\binbox\\b")
                && !mentions(input,"(?:起草|写一封|草拟|拟一封|draft an?).{0,6}(?:邮件|e-?mail)")) result.add("MAIL");
        if (mentions(input,"(?:查|汇总|搜索|核对|读取|结合|参考|根据|相关|其他|其它|关联|梳理|列出|统计|对比|拉取|整理).{0,24}(?:wetask|工单|项目待办|项目进度)|wetask.{0,16}(?:列表|待办|相关|工单|进度)|related (?:tickets|tasks)|\\bWT-\\d+")) result.add("WETASK");
        if (mentions(input,"网页|浏览器|网站|页面|https?://|\\bbrowser\\b|web ?page|dashboard")) result.add("BROWSER");
        // A model recommendation can resolve ambiguous references, but cannot invent private
        // data sources or override exclusions written on the ticket.
        var hints=Map.of("MINUTES","会议|纪要|例会|周会|会上|会中|会议记录|会后|we[lL]ink|meeting|minutes",
                "MAIL","来信|发件人|收件人|邮件|邮箱|抄送|往来函件|回信|回复函|收件箱|mail|outlook|inbox",
                "WETASK","WeTask|工单|待办|项目|里程碑|任务清单|ticket|milestone",
                "BROWSER","页面|网页|网站|浏览器|看板|仪表盘|门户|https?://|browser|dashboard");
        for (String proposed:recommended) {
            if (hints.containsKey(proposed) && !result.contains(proposed) && mentions(input,hints.get(proposed))) result.add(proposed);
        }
        result.removeIf(source -> mentions(input,"(?:无需|不用|不要|不必|禁止|不得|排除|不要读取|无需访问|without|do not|never)"+
                "[^，。；,;\\n]{0,12}(?:"+hints.get(source)+")"));
        if (mentions(input,"(?:起草|写一封|草拟|拟一封|draft an?).{0,6}(?:邮件|e-?mail)")
                && !mentions(input,"(?:查|结合|参考|根据|读取).{0,12}(?:邮件|来信|邮箱)")) result.remove("MAIL");
        return List.copyOf(result);
    }

    /** Connector queries must quote a literal ticket keyword. No model-authored DSL or other source data. */
    public static String keyword(String title,String description) {
        String text=title+"\n"+Objects.toString(description,"");
        var matcher=MENTION.matcher(text);
        if (matcher.find()) {
            for (int i=1;i<=matcher.groupCount();i++) if (matcher.group(i)!=null) return term(matcher.group(i));
        }
        var ticket=Pattern.compile("(?i)\\b[A-Z][A-Z0-9_]{1,12}-[0-9]{1,14}\\b").matcher(text);
        if (ticket.find()) return ticket.group();
        String subject=title.replaceAll("(?i)(?:请|帮我|总结|汇总|分析|整理|查询|查找|搜索|读取|根据|参考|结合|生成|输出|制作|相关|最近|最新|本周|本月|上周|本次|个人|我的|WeLink|WeTask|Outlook|会议纪要|会议记录|纪要|邮件|工单|项目进度|待办|汇报|Excel|PPTX?|Word|PDF|表格|报告|明细|并|和|的|[，、。:：])"," ").strip();
        return Arrays.stream(subject.split("\\s+")).map(CrewPlan::term).max(Comparator.comparingInt(String::length)).orElse("");
    }

    private static String term(String s) {
        s=s.strip();
        if (s.length()>64 || !s.matches("[\\p{L}\\p{N}][\\p{L}\\p{N} _.-]{1,63}")
                || s.matches("(?i)所有|全部|任何|公司|工作|项目|领导|大家|团队|所有人|最新|最近|数据|资料|文件|信息|内容|本周|本月|今年|进展|结果|email|data|info|all|any|everything|project|the|meeting|report|mail|inbox")) return "";
        return s;
    }
}
