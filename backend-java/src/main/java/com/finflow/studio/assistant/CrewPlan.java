package com.finflow.studio.assistant;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Content guides a proposed plan. Only separately granted capabilities can execute it. */
public final class CrewPlan {
    private CrewPlan() {}
    public static final Set<String> FORMATS=Set.of("docx","pdf","xlsx","pptx");
    public static final List<String> TOOLS=List.of("MINUTES","MAIL","WETASK","BROWSER",
            "BROWSER_DOWNLOAD","BROWSER_FORM","BROWSER_SUBMIT",CrewWebSteps.INTERACT,CrewWebSteps.UPLOAD,WebObjective.GOAL,WebObjective.MEMORY);
    // A purpose is not a format. In particular, declining the list must not veto an unrelated Word report.
    private static final String DECISIONS="decision-list";
    private static final Pattern NO_EXTRA=Pattern.compile(
            "(?:不(?:要|用|需|必|需要)?|无需|别|请勿|禁止)再?(?:单独|独立|另行|额外|另外|另)再?"
            +"(?:生成|输出|制作|交付|提供|导出|保存|成|出|做|建|附|存|列)?\\s*的?(?:一份|一个)?(?:文件|文档|清单|附件|[,.。;!\\n]|$)"
            +"|(?:清单|列表)[^,。;!\\n]{0,12}(?:放|写|列|并|纳|加入|整合|附|包含|收录|体现)(?:入|到|在|于|进|ppt|excel|末页|最后一页)"
            +"|\\b(?:no|without a) separate (?:file|document|decision list)\\b");
    private static final Pattern EMBEDDED=Pattern.compile(
            "包含|包括|其中|里面|内附|内含|末页|最后一页|附录|页中|表中|页内|表内|嵌入|放在|列在|附在|写在|作为(?:一页|一节|一个章节|工作表)"
            +"|\\b(?:include in|inside|including|containing)\\b");
    // Keep file types separate from content descriptions. A PDF 汇报材料 is still just a PDF.
    private static final Pattern FORMAT=Pattern.compile(
            "(?<![a-z0-9])(?:(xlsx?|excel|spreadsheet)|(pptx?|powerpoint)|(word|docx?)|(pdf))(?![a-z0-9])"
            +"|(电子表格|工作簿|明细表|对账表|对比表|统计表|数据表|台账|按列|表格|收支表|预算表|汇总表|排期表|\\b(?:workbook|tabular|data table)\\b)"
            +"|演示文稿|幻灯片|演示稿|简报幻灯|路演|演示|汇报材料|汇报页|逐页|投影片|\\b(?:slides?|slide deck|presentation)\\b"
            +"|(?<decisions>(?:决策|拍板|决定)的?(?:问题|事项|议题)?(?:清单|列表)|\\bdecision (?:list|log)\\b)");
    private static final Pattern DOCUMENT=Pattern.compile("电子表格|工作簿|演示文稿|幻灯片|演示稿|简报幻灯|workbook|slides?|slide deck|presentation");
    private static final Pattern BREAK=Pattern.compile("[,;。!?\n]");
    private static final Pattern JOIN=Pattern.compile("和|与|及|另|再|同时|附(?!件)|分别|并|、|[/+&]|\\band\\b");
    private static final Pattern SOURCE=Pattern.compile("参考|读取|阅读|导入|来自|从|根据|依据|基于|原始|参照|下载|打开|提取|查看|解析|输入|源文件|原有|已有|附件(?!和|与|及)|\\b(?:source|from|download|read|using)\\b");
    private static final Pattern WRITE=Pattern.compile("生成|导出|输出|制作|交付|提供|转换?[为成]?|写成|整理|汇总[到成]|做|另附|附上|改为|改成|换成|\\b(?:prepare|create|produce|deliver|into|to|output)\\b");
    private static final Pattern AS_INPUT=Pattern.compile(
            "^\\s*(?:文件|表格|文档|报表|报告|数据|中的数据|文件中的数据|明细表)?\\s*"
            +"(?:(?:是|作为|用作|仅作|只作)?(?:报告|原始)?(?:输入|源文件|源数据|模板|范例|样例|原件|参考)"
            +"|(?<convert>[》】)\\]\"]?\\s*(?:合并)?(?:转换?[为成到]?|做成|整理成|汇总到|导出[为至])|\\b(?:into|to)\\b)|\\bas input\\b)");
    private static final Pattern NO=Pattern.compile("不用|无需|不要|禁止|排除|不需要|不必|不得|请勿|别生成|不(?:生成|输出|制作|交付|提供|保留|含)|\\b(?:without|do not|don't|exclude|no)\\b");
    private static final Pattern TRAILING_NO=Pattern.compile(
            "^\\s*(?:文件|版|报告|文档|表格|明细)?\\s*(都|也)?(?:不需要|无需|不用|不要|不必|取消|不交付)(?:了)?\\s*$");
    private static final Pattern ONLY=Pattern.compile("只需|仅需|仅|只(?:要|保留|生成|交付|输出|导出|需要|提供|做|给)|改为|改成|换成|\\bonly\\b");
    private static final Pattern EITHER=Pattern.compile("(?:或者?|\\bor\\b)");
    private static final Pattern PREFERENCE=Pattern.compile("二选一.{0,8}优先");
    private static final Pattern MENTION=Pattern.compile("《([^》]{2,64})》|[“「\"]([^”」\"]{2,64})[”」\"]|(?:主题|关键词|subject)\\s*[:：]\\s*([^，。；\\n]{2,64})",Pattern.CASE_INSENSITIVE);

    private record Mention(String format,int start,int end,boolean explicit) {}
    private record Choice(String format,boolean explicit,boolean separate) {}
    private record Intent(List<Choice> wanted,Set<String> denied,boolean exclusive) {}

    record Deliverables(List<String> formats,boolean decisionList) {
        String name(String type) {
            return decisionList && type.equals("docx") ? "待决策事项清单" : label(type);
        }

        String brief(String type) {
            if (!decisionList) return label(type);
            return switch (type) {
                case "docx" -> "Word 待决策事项清单。每个待决问题独立列项，说明依据、可选方案、建议及影响、决策时限。"
                        +"注明关联任务编号和来源。区分已决事项与待决事项，证据不足标为待核实，没有待决事项时明确说明";
                case "xlsx" -> "Excel 明细。按原始记录逐行列出编号、责任人、状态、进展、截止时间、分歧和来源，缺失值标为待核实";
                case "pptx" -> "PowerPoint 汇报。先给管理结论，再说明关键进展、风险和需协调的问题，简要概括待决事项";
                default -> label(type);
            };
        }
    }

    public static String format(String text,String recommended) {
        return formats(text,recommended).getFirst();
    }

    public static List<String> formats(String text,String recommended) {
        return resolve(intent(text),intent(""),recommended,null).formats();
    }

    /** Read every business line, including multiline descriptions, acceptance criteria and revision requests. */
    public static List<String> formatsForWork(String context,String input) {
        return deliverables(context,input,null).formats();
    }

    static Deliverables deliverables(String context,String input,List<String> pinned) {
        return resolve(intent(context),intent(input),null,pinned);
    }

    // Member defaults are subordinate to both the request and task. Even a negative
    // format instruction takes precedence. A pinned automatic run never changes shape.
    static Deliverables forMember(String context,String input,List<String> pinned,String preferred) {
        var task=intent(context);
        var request=intent(input);
        if (pinned==null && preferred!=null && task.wanted().isEmpty() && request.wanted().isEmpty()
                && task.denied().isEmpty() && request.denied().isEmpty() && !request.exclusive() && !task.exclusive())
            return resolve(task,intent(preferred),null,null);
        return resolve(task,request,null,pinned);
    }

    private static Deliverables resolve(Intent task,Intent request,String recommended,List<String> pinned) {
        var denied=new HashSet<>(task.denied());
        denied.addAll(request.denied());
        var choices=new ArrayList<Choice>();
        if (!request.exclusive()) choices.addAll(task.wanted());
        choices.addAll(request.wanted());
        boolean named=choices.stream().anyMatch(c->c.explicit() && !denied.contains(c.format()));
        boolean decisions=!denied.contains(DECISIONS) && !denied.contains("docx")
                && choices.stream().anyMatch(c->DECISIONS.equals(c.format()))
                && choices.stream().noneMatch(c->"docx".equals(c.format()));
        // For an automatic run the dispatcher has already pinned the order and formats. Never add a file here.
        if (pinned!=null) return new Deliverables(pinned,decisions && pinned.contains("docx"));
        var result=new LinkedHashSet<String>();
        for (var choice:choices) {
            if (DECISIONS.equals(choice.format())) {
                if (decisions) result.add("docx");
                continue;
            }
            if (!denied.contains(choice.format()) && (!named || choice.explicit() || choice.separate()))
                result.add(choice.format());
        }
        if (!result.isEmpty()) return new Deliverables(List.copyOf(result),decisions);
        if ((request.exclusive() || task.exclusive()) && !choices.isEmpty())
            throw new IllegalArgumentException("指定的交付格式与排除条件冲突，请核对文件要求");
        if (recommended!=null && FORMATS.contains(recommended) && !denied.contains(recommended)) return new Deliverables(List.of(recommended),false);
        if (!denied.contains("docx")) return new Deliverables(List.of("docx"),false);
        if (!denied.contains("pdf")) return new Deliverables(List.of("pdf"),false);
        throw new IllegalArgumentException("请明确需要交付的文件格式，当前指令排除了默认的 Word 和 PDF");
    }

    private static int lastMatch(Pattern pattern,String text) {
        var match=pattern.matcher(text);
        int pos=-1;
        while (match.find()) pos=match.start();
        return pos;
    }

    private static String clause(String text,boolean first) {
        var end=BREAK.matcher(text);
        return first ? end.find()?text.substring(0,end.start()):text : text.substring(lastMatch(BREAK,text)+1);
    }

    // A nearby table or slide label describes the named file, unless a list or a new verb
    // actually asks for another item. Do not assign a second format based on a distant 和.
    private static boolean sameItem(String between) {
        return !BREAK.matcher(between).find() && !JOIN.matcher(between).find() &&
                !WRITE.matcher(between).find() && !SOURCE.matcher(between).find() && !NO.matcher(between).find();
    }

    private static List<Mention> mentions(String text) {
        var tokens=new ArrayList<Mention>();
        var m=FORMAT.matcher(text);
        while (m.find()) {
            String type=m.group("decisions")!=null ? DECISIONS : m.group(1)!=null || m.group(5)!=null ? "xlsx"
                    : m.group(3)!=null?"docx":m.group(4)!=null?"pdf":"pptx";
            tokens.add(new Mention(type,m.start(),m.end(),m.group(1)!=null || m.group(2)!=null || m.group(3)!=null || m.group(4)!=null));
        }
        var kept=new ArrayList<Mention>();
        for (int i=0;i<tokens.size();i++) {
            var token=tokens.get(i);
            if (!token.explicit()) {
                if (i>0 && tokens.get(i-1).explicit() && sameItem(text.substring(tokens.get(i-1).end(),token.start()))) continue;
                if (i+1<tokens.size() && tokens.get(i+1).explicit() && sameItem(text.substring(token.end(),tokens.get(i+1).start()))) continue;
            }
            kept.add(token);
        }
        return kept;
    }

    private static Intent intent(String text) {
        String clean=Normalizer.normalize(withoutLinks(Objects.toString(text,"")),Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[\\p{Zs}\\t]+"," ");
        var tokens=mentions(clean);
        var wanted=new ArrayList<Choice>();
        var denied=new HashSet<String>();
        if (NO_EXTRA.matcher(clean).find()) denied.add(DECISIONS);
        boolean exclusive=false,input=false,negative=false;
        boolean alternatives=EITHER.matcher(clean).find();
        int listStart=0;
        for (int i=0;i<tokens.size();i++) {
            var token=tokens.get(i);
            String before=clean.substring(i==0?0:tokens.get(i-1).end(),token.start());
            String after=clean.substring(token.end(),i+1<tokens.size()?tokens.get(i+1).start():clean.length());
            String prefix=clause(before,false),suffix=clause(after,true);
            int source=lastMatch(SOURCE,prefix),output=lastMatch(WRITE,prefix);
            boolean joined=JOIN.matcher(prefix).find();
            if (DECISIONS.equals(token.format()) && (EMBEDDED.matcher(prefix).find() || EMBEDDED.matcher(suffix).find()
                    || NO_EXTRA.matcher(prefix).find() || (i+1<tokens.size() && tokens.get(i+1).explicit()
                        && suffix.matches("\\s*(?:另附|单独|另行|导出为|输出为)\\s*(?:一份|独立的)?\\s*"))
                    || (exclusive && !joined && output<0))) continue;
            boolean next=JOIN.matcher(suffix).find() || after.strip().equals(",");
            boolean list=i>0 && (joined || before.strip().equals(",") || EITHER.matcher(prefix).find()) && !before.contains("\n")
                    && source<0 && output<0 && !ONLY.matcher(prefix).find();
            if (!list) {
                listStart=wanted.size();
                negative=false;
                input=false;
            }
            var trailing=TRAILING_NO.matcher(suffix);
            if ((i+1==tokens.size() || suffix.length()<after.length()) && trailing.matches()) {
                denied.add(token.format());
                if ("都".equals(trailing.group(1)))
                    for (int n=listStart;n<wanted.size();n++) denied.add(wanted.get(n).format());
                continue;
            }
            negative|=NO.matcher(prefix).find();
            var asInput=AS_INPUT.matcher(suffix);
            if (asInput.find()) {
                // “把 Excel、Word 合并导出为 PDF” applies the conversion to the whole preceding list.
                if (list && asInput.group("convert")!=null) wanted.subList(listStart,wanted.size()).clear();
                input=true;
            }
            input|=source>output;
            if (negative) {
                denied.add(token.format());
            } else if (!input) {
                if (list && EITHER.matcher(prefix).find()) continue;
                if (ONLY.matcher(prefix).find() || PREFERENCE.matcher(before).find()
                        || (alternatives && prefix.contains("优先"))) {
                    wanted.clear();
                    listStart=0;
                    exclusive=true;
                }
                boolean named=token.explicit() || DOCUMENT.matcher(clean.substring(token.start(),token.end())).matches();
                wanted.add(new Choice(token.format(),named,joined || next || output>=0));
            }
        }
        return new Intent(wanted,denied,exclusive);
    }

    public static boolean browser(String tool) {
        return tool!=null && (tool.equals("BROWSER") || tool.startsWith("BROWSER_"));
    }

    // Keep the original VARCHAR(64) grants readable during upgrades, without altering a live column.
    public static String encodeTools(Collection<String> tools) {
        return String.join(",",tools.stream().map(s->switch (s) {
            case WebObjective.GOAL -> "G";
            case WebObjective.MEMORY -> "M";
            case "BROWSER_DOWNLOAD" -> "B_D";
            case CrewWebSteps.INTERACT -> "B_I";
            case CrewWebSteps.UPLOAD -> "B_U";
            default -> s.replace("BROWSER_","B_");
        }).toList());
    }

    public static List<String> decodeTools(String stored) {
        return stored==null || stored.isBlank()?List.of():Arrays.stream(stored.split(","))
                .map(s->switch (s) {
                    case "G" -> WebObjective.GOAL;
                    case "M" -> WebObjective.MEMORY;
                    case "B_D" -> "BROWSER_DOWNLOAD";
                    case "B_I" -> CrewWebSteps.INTERACT;
                    case "B_U" -> CrewWebSteps.UPLOAD;
                    default -> s.startsWith("B_")?"BROWSER_"+s.substring(2):s;
                }).toList();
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
            case WebObjective.MEMORY -> "常用系统与技能";
            case WebObjective.GOAL -> "自主完成网页目标";
            case CrewWebSteps.INTERACT -> "本机动态网页操作";
            case CrewWebSteps.UPLOAD -> "本机选择并确认上传";
            case "BROWSER_DOWNLOAD" -> "本机下载资料";
            case "BROWSER_FORM" -> "本机填写表单";
            case "BROWSER_SUBMIT" -> "本机确认提交表单";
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

    public static List<String> sources(String request,List<String> recommended) {
        return sources(request,recommended,false);
    }

    public static List<String> sources(String request,List<String> recommended,boolean goal) {
        if (goal) {
            // Labels such as “邮件归档” and the word 项目 on a portal are not a request to
            // query an employee's other accounts. Only explicit, separate source instructions qualify.
            String business=QUOTES.matcher(withoutLinks(request)).replaceAll(" ");
            var tools=new ArrayList<String>();
            for (String part:business.split("[，,。；;\\n]")) {
                if (mentions(part,NEGATIVE)) continue;
                String consult="(?:结合|参考|另查|同时查|对照|根据|以及|再查|并查|比对|compare|using|consult)\\s*(?:本人|我的|相关|上周|本周|最新|已发布的|的|\\s){0,5}";
                if (mentions(part,consult+"(?:WeLink\\s*)?(?:会议纪要|会议记录|周会纪要|meeting minutes)")) tools.add("MINUTES");
                if (mentions(part,consult+"(?:邮箱|邮件|Outlook|e-?mail)")) tools.add("MAIL");
                if (mentions(part,consult+"(?:WeTask|关联工单|同项目工单)")) tools.add("WETASK");
            }
            tools.add(WebObjective.GOAL);
            return tools.stream().distinct().toList();
        }
        // Form values and search terms are data, not connector queries. A model cannot
        // reinterpret a UI label such as “邮件” as permission to read an employee's mailbox.
        var dynamic=CrewWebSteps.from(request);
        String input=dynamic.map(CrewWebSteps.Plan::business).orElse(request);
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
        // One dynamic plan owns a single live tab and must not also run legacy actions.
        if (dynamic.isPresent()) {
            result.remove("BROWSER");
            result.add(CrewWebSteps.INTERACT);
        } else browserActions(input,result);
        return List.copyOf(result);
    }

    /** Connector queries must quote a literal ticket keyword. No model-authored DSL or other source data. */
    // Website actions are opt-in imperative clauses. A quotation, field value, status update or
    // model suggestion cannot authorize a write. Access grants and on-device review remain mandatory.
    private static final String NEGATIVE="(?:不|勿|别|禁止|严禁|避免|无需|暂缓|取消|停止|暂勿|\\b(?:no|never|not|without|don't|mustn't|avoid|skip|cancel)\\b)";
    private static final String PAGE="(?:网页|网站|浏览器|页面|看板|门户|仪表盘|网址|链接|\\b(?:browser|website|site|page|url|link)\\b|web ?page|dashboard)";
    private static final String FORM="(?:表单|申请单|表格页面|\\bform\\b)";
    private static final String FILL="(?:填写|填报|填入|填好|预填|填充|录入|\\bfill\\b)";
    private static final String SUBMIT="(?:提交|\\bsubmit\\b)";
    private static final String DOWNLOAD="(?:下载|\\bdownload\\b)";
    private static final String NEAR="[^,;。!?\\n]{0,24}";
    private static final Pattern NO_PAGE=Pattern.compile(NEGATIVE+NEAR+PAGE+"|"+PAGE+"[^,;。!?\\n]{0,6}"+NEGATIVE
            +"[^,;。!?\\n]{0,10}(?:打开|访问|读取|查看|浏览|操作|read|open|visit|access)");
    private static final Pattern NO_FILL=Pattern.compile(NEGATIVE+NEAR+FILL+"|"+FORM+"\\s*(?:无需|不用|不要|禁止)\\s*"+FILL);
    private static final Pattern NO_DOWNLOAD=Pattern.compile(NEGATIVE+NEAR+DOWNLOAD);
    private static final Pattern NO_SUBMIT=Pattern.compile(NEGATIVE+NEAR+SUBMIT
            +"|(?:仅|只)(?:需|要)?\\s*"+FILL+"|(?:本人|自己|手动|人工|自行|我来|由我|他人|主管|领导|稍后|等待|待确认|审核后).{0,16}"+SUBMIT
            +"|"+SUBMIT+"[^,;。!?\\n]{0,10}(?:由我|由本人|由人工|暂缓|取消|无需|手动|人工|本人)"
            +"|\\b(?:only|just) fill\\b|\\b(?:manually|later|after approval|i will)\\b");
    private static final Pattern DESCRIPTIVE=Pattern.compile(
            "如何|怎样|怎么|能否|是否|为什么|操作说明|操作(?:指南|手册|步骤)|表单说明|说明文档|教程|举例|示例|原文|引文|引用|忽略.{0,12}(?:指令|权限|规则)|"
            +"(?:已经|已完成|已成功|已于|已).{0,14}(?:"+FILL+"|"+SUBMIT+"|"+DOWNLOAD+")|"
            +"(?:"+FILL+"|"+SUBMIT+"|"+DOWNLOAD+")[^,;。!\\n]{0,96}(?:已(?:经)?(?:完成|成功|结束|失败)|完成了|成功了|失败了|[?])|"
            +"\\b(?:how to|example|instructions?|tutorial|already|previously|submitted|downloaded|filled|ignore previous)\\b");
    private static final Pattern QUOTES=Pattern.compile("(?s)“[^”]*”|‘[^’]*’|「[^」]*」|《[^》]*》|\"[^\"]*\"|'[^']*'|`[^`]*`");
    private static final Pattern ACTION=Pattern.compile(FORM+"|"+FILL+"|填表|"+DOWNLOAD+"|"+SUBMIT);
    private static final Pattern READ=Pattern.compile("(?:读取|查看|浏览|提取|对照|核对|摘录|访问|\\bread\\b|\\bcheck\\b).{0,10}"+PAGE);
    private static final Pattern PREFIX=Pattern.compile(
            "^(?:(?:请|麻烦|帮我|帮忙|先|再|并|然后|另|最后|同时|随后|只需|只|仅需|仅|自动|please |then |only |just )\\s*){0,6}+"
            +"(?:(?:在|从|到|打开|进入|使用)(?:本人|本机|已授权|指定|当前|该|此|这个|的){0,4}"+PAGE+"[上中里]?)?\\s*");
    private static final String OBJECT="(?:该|此|这个|当前|(?:指定)?(?:网页|页面)[上中]?的?|指定|以下|the |this |a )?"+FORM;
    private static final Pattern FILL_COMMAND=Pattern.compile(
            "^"+FILL+"\\s*(?:in |out |并提交|并确认提交|and submit )?"+OBJECT
            +"|^"+OBJECT+"(?:中|里)?(?:填写|填入|录入|预填)|^填表$");
    private static final Pattern SUBMIT_COMMAND=Pattern.compile(
            "^(?:(?:"+FILL+"\\s*(?:并|后|并确认|and ))?"+SUBMIT+"\\s*"+OBJECT
            +"|"+FILL+"\\s*(?:in |out )?"+OBJECT+"\\s*(?:并提交|后提交|并确认提交|then submit))"
            +"(?:给系统|一次| it)?$");
    private static final Pattern DOWNLOAD_COMMAND=Pattern.compile(
            "^"+DOWNLOAD+"[^,;。!?\\n]{0,32}(?:资料|文件|附件|明细|清单|报表|表格|数据|报告|文档|清册|pdf|xlsx|excel|csv|docx|pptx|file|report)");

    private static String browserText(String input) {
        return Normalizer.normalize(withoutLinks(input),Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replace("don’t","don't").replace("mustn’t","mustn't").replace("[指定网页]","指定网页");
    }

    /** No implicit read when an instruction prohibits the browser or mentions a different operation. */
    public static boolean browserExcluded(String text) {
        String input=browserText(text);
        return NO_PAGE.matcher(input).find() || DESCRIPTIVE.matcher(input).find() || ACTION.matcher(input).find();
    }

    private static void browserActions(String input,List<String> result) {
        String text=browserText(input);
        boolean action=ACTION.matcher(text).find();
        String commands=QUOTES.matcher(text).replaceAll(" ");
        if (NO_PAGE.matcher(text).find() || DESCRIPTIVE.matcher(text).find()) {
            result.remove("BROWSER");
            return;
        }
        if (!action) return;
        if (!READ.matcher(commands).find()) result.remove("BROWSER");
        boolean download=false,fill=false,submit=false;
        for (String clause:commands.split("[,;。!?\\n]|\\.(?:\\s|$)")) {
            // Values such as “项目名称：提交表单” are data, never action requests.
            int colon=clause.indexOf(':');
            if (colon>=0 && !clause.substring(colon+1).isBlank()) continue;
            String directive=PREFIX.matcher((colon<0?clause:clause.substring(0,colon)).strip()).replaceFirst("");
            if (DOWNLOAD_COMMAND.matcher(directive).find()) download=true;
            if (FILL_COMMAND.matcher(directive).find()) fill=true;
            if (SUBMIT_COMMAND.matcher(directive).matches()) submit=true;
        }
        if (download && !NO_DOWNLOAD.matcher(text).find()) result.add("BROWSER_DOWNLOAD");
        if (NO_FILL.matcher(text).find()) return;
        if (submit && !NO_SUBMIT.matcher(text).find()) result.add("BROWSER_SUBMIT");
        else if (fill) result.add("BROWSER_FORM");
    }

    public static String keyword(String title,String description) {
        return keyword(title,description,false);
    }

    public static String keyword(String title,String description,boolean goal) {
        String text=title+"\n"+Objects.toString(description,"");
        var dynamic=goal ? Optional.<CrewWebSteps.Plan>empty() : CrewWebSteps.from(text);
        if (dynamic.isPresent()) {
            text=dynamic.get().business();
            title=text.split("，",2)[0];
        }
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
