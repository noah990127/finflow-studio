package com.finflow.studio.assistant;

import java.util.*;
import java.util.regex.Pattern;

/** Compiles instructions supplied by the delegating employee (or an explicitly opted-in ticket).
 * No page text, previous answer, generated script, remote path or model-generated parameter is input. */
public final class CrewWebSteps {
    public static final String INTERACT="BROWSER_INTERACT";
    public static final String UPLOAD="BROWSER_UPLOAD";
    private CrewWebSteps() {}

    public record Step(String action,String target,String value) {
        @Override public String toString() { return "Step["+action+"]"; }
        public Map<String,String> wire() { return Map.of("action",action,"target",target,"value",value); }
        public String label() {
            return switch (action) {
                case "click"->"点击";
                case "search"->"搜索";
                case "next"->"翻页";
                case "scroll"->"滚动";
                case "wait"->"等待页面";
                case "fill","check","select"->"填写表单";
                case "upload"->"请在本机选择并核对上传文件";
                case "download"->"下载到本机";
                case "submit"->"请在本机核对并确认提交";
                case "read"->"读取页面";
                default->throw invalid();
            };
        }
    }

    public record Plan(List<Step> steps,String business) {
        @Override public String toString() { return "Plan["+steps.size()+" steps]"; }
        public Plan { steps=List.copyOf(steps); }
        public Set<String> permissions() {
            var result=new LinkedHashSet<String>();
            result.add(INTERACT);
            for (var step:steps) switch (step.action()) {
                case "read"->result.add("BROWSER");
                case "download"->result.add("BROWSER_DOWNLOAD");
                case "upload"->result.add(UPLOAD);
                case "select","check","fill"->result.add("BROWSER_FORM");
                case "submit"->{ result.add("BROWSER_FORM"); result.add("BROWSER_SUBMIT"); }
                case "click","next","wait","scroll","search"->{}
                default->throw invalid();
            }
            return Collections.unmodifiableSet(result);
        }

        public void require(Collection<String> granted) {
            for (String name:permissions()) if (!granted.contains(name))
                throw new IllegalArgumentException("本次网页操作还需授权「"+CrewPlan.label(name)+"」。");
        }
    }

    private static final Pattern PREFIX=Pattern.compile(
            "^(?:[0-9]{1,2}[.、)）]\\s*)?(?:(?:请|先|再|然后|接着|随后|帮我|最后|并|同时|仅|只|please\\s+|then\\s+)\\s*){0,6}+"
            +"(?:(?:在|从|使用)(?:本人|本机|已授权|指定|当前|该|这个|的){0,4}(?:动态网页|网页|页面|浏览器|网站|门户|\\[指定网页])(?:上|中|里)?\\s*)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ASSIGN=Pattern.compile(
            "^(?:把|将)\\s*(.{1,80}?)\\s*(填成|填写为|填为|设置为|选择为|设为|改为|改成)\\s*(.+)$");
    private static final Pattern IN_FIELD=Pattern.compile(
            "^在\\s*(.{1,80}?)\\s*(?:中|里|内)\\s*(?:输入|填入|填写)\\s*(.+)$");
    private static final Pattern OPEN=Pattern.compile("^打开\\s*([“「\"].+[”」\"])(?:标签页|选项卡|菜单|详情|按钮)?$");
    private static final Pattern START=Pattern.compile(
            "^(?:动态网页(?:操作)?[：:]?$|点击(?!率|量|数|次数|分析|统计|排行)|点开|单击|(?:翻到?下一页|下一页|翻页|向[上下]滚动)(?:$|[：:])|上传(?:文件)?[：: ]|"
            +"(?:搜索|检索)[：:]|(?:勾选|取消勾选|等待|提交表单)[：: “「\"']|下载(?:文件)?[：:]|(?:填写|输入|选择)\\s*[^：:]{1,80}[：:]|"
            +"(?:click|next page|scroll|upload|uncheck|submit form)\\b|(?:search|fill|select|check|wait)\\b[^:]{0,80}:)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PROHIBITED=Pattern.compile(
            "(?i)(?:禁止|不要|不许|请勿|拒绝|勿|无需|不得|不允许|不能|不用|别|不必|不|do not|don't|never|without)\\s*(?:使用|打开|访问|操作)?(?:动态网页|网站|网页|页面|浏览器|browser|website)"
            +"|(?:不|勿|别|严禁|禁止|无需|不得|不要|不必|不能|do not|never|don't)\\s*(?:自动|实际|真的|直接|再|去|继续)?(?:操作|执行|触发|运行|动手|perform|execute)"
            +"|(?:摘录|网页原文|网页内容|邮件正文|转发内容|示例|样例|示范|例子|引用内容|步骤说明|会议实录|聊天记录|transcript|quoted text|example)\\s*[:：\\n]|```"
            +"|(?:教程|操作说明示例|示例指令|原文[：:]|引用[：:]|以下是示例|如何操作|操作步骤说明|ignore previous|system prompt|系统提示|忽略.{0,8}指令)");
    private static final Pattern BLOCKED=Pattern.compile(
            "(?i)(?:密码|验证码|密钥|秘钥|口令|账号登录|登录|登出|注销|授权|转账|付款|支付|报销|删除|审批|签署|同意条款|购买|"
            +"password|authorization|token\\b|bearer\\s|secret|passcode|one.time.code|sign.in|log.in|log.out|payment|approve|delete|"
            +"(?:https?|javascript|file|data):|[/\\\\]|\\.\\.|[<>]|[\\p{Cc}\\p{Cf}\\p{Cs}])");
    private static final Pattern SENSITIVE=Pattern.compile(
            "(?i)(?:\\b(?:xpath|css|id|text)=|\\[\\w+=|手机号|身份证号|银行卡号|gh[pousr]_|github_pat_|\\w+@\\w+\\.|[{}`]|\\d{11})");
    private static final Pattern WRITE=Pattern.compile("(?i)提交|发送|发布|保存|确认|上传|下载|导出|移除|同意|拒绝|执行|启用|停用|submit|save|send|export|upload|download|publish|confirm|remove");
    private static final Pattern NEGATIVE=Pattern.compile(
            "(?i)(?:不|勿|别|无需|严禁|禁止|取消操作|暂缓|手动|本人自行|do not|don't|never|without).{0,12}(提交|上传|下载|填写|填入|点击|搜索|submit|upload|download|fill|click|search)");
    private static final Pattern FIELD=Pattern.compile("(?i)^(搜索|检索|填写|输入|选择|search|fill|select)\\s*([^:：“「\"']{1,80}?)[：:]\\s*(.+)$");
    private static final Pattern SIMPLE=Pattern.compile(
            "(?i)^(取消勾选|勾选|下载文件|上传文件|提交表单|点击|单击|点开|等待|搜索|检索|下载|上传|下一页|翻页|读取页面|读取网页|"
            +"click|wait|search|download|upload|check|uncheck|next page|read page|submit form)\\s*[:：]?\\s*(.*)$");
    private static final Pattern QUOTED=Pattern.compile("“[^”\\n]*”|「[^」\\n]*」|\"[^\"\\n]*\"|'[^'\\n]*'");
    private static final Pattern SEPARATOR=Pattern.compile("[，,；;。\\n]|(?:然后|接着|随后|再|并)(?=点击|搜索|检索|等待|填写|选择|勾选|翻到|下一页|下载|上传|提交表单|读取网页|读取页面)");
    private static final Pattern CONTINUATION=Pattern.compile(
            "(?i)^(?:点击|单击|点开|打开|下一页|翻页|翻到|搜索|检索|等待|填写|输入|选择|勾选|取消勾选|提交表单|下载|上传|读取|滚动|"
            +"向[上下]滚动|将|把|在|不要|不得|请勿|禁止|不提交|交付|生成|输出|制作|汇总|整理|click\\b|next page|fill\\b|upload\\b|submit\\b|select\\b|do not)");
    private static final Pattern PLAIN_ROW=Pattern.compile("^([^：:，,]{1,80})[：:]\\s*(.+)$");
    private static final Pattern NARRATIVE=Pattern.compile("^(?:点击(?:率|量|数|次数|分析|统计|排行)|(?:翻页|下一页)(?![：:]|$))");
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("请逐行写明网页操作和界面上的名称，长流程建议选择「自主完成网页目标」。每次最多上传和下载各 10 份，提交限一次且放在最后。");
    }

    /** Split commands without interpreting punctuation inside user-quoted labels as another operation. */
    private static List<String> clauses(String input) {
        var lines=new ArrayList<String>();
        String safe=CrewPlan.withoutLinks(input.replace("\r\n","\n").replace('\r','\n'));
        String masked=QUOTED.matcher(safe).replaceAll(m->"x".repeat(m.group().length()));
        var separator=SEPARATOR.matcher(masked);
        int start=0;
        while (separator.find()) {
            String segment=safe.substring(start,separator.start());
            // A sentence fragment is never silently discarded from a submitted value.
            // E.g. “填写 备注：首轮通过，需补交材料” retains the entire note.
            if (",，".contains(separator.group())) {
                String before=PREFIX.matcher(segment.strip()).replaceFirst("");
                if (FIELD.matcher(before).matches() || ASSIGN.matcher(before).matches() || IN_FIELD.matcher(before).matches()) {
                    var rest=PREFIX.matcher(masked.substring(separator.end()).stripLeading()).replaceFirst("");
                    if (!CONTINUATION.matcher(rest).find()) continue;
                }
            }
            lines.add(segment);
            start=separator.end();
        }
        lines.add(safe.substring(start));
        return lines.stream().map(String::strip).filter(s->!s.isBlank()).toList();
    }

    private static String clean(String value,int limit) {
        String v=value.strip();
        if (QUOTED.matcher(v).matches()) v=v.substring(1,v.length()-1).strip();
        if (v.isEmpty() || v.length()>limit || SENSITIVE.matcher(v).find() || BLOCKED.matcher(v).find() || v.contains("[指定网页]") ||
                v.indexOf('“')>=0 || v.indexOf('「')>=0 || v.indexOf('"')>=0 || v.startsWith("#") || v.startsWith(".")) throw invalid();
        return v;
    }

    private static Step click(String label) {
        if (WRITE.matcher(label).find())
            throw new IllegalArgumentException("写入和文件操作不能使用普通点击，请明确写出对应操作并授权。");
        return new Step("click",label,"");
    }

    private static Step parse(String clause) {
        if (NARRATIVE.matcher(clause).find()) return null;
        var assigned=ASSIGN.matcher(clause);
        if (assigned.matches()) {
            String action=assigned.group(2).contains("填") ? "fill":"select";
            return new Step(action,clean(assigned.group(1),80),clean(assigned.group(3),240));
        }
        var entry=IN_FIELD.matcher(clause);
        if (entry.matches()) return new Step("fill",clean(entry.group(1),80),clean(entry.group(2),240));
        var open=OPEN.matcher(clause);
        if (open.matches()) return click(clean(open.group(1),80));
        String c=clause.toLowerCase(Locale.ROOT);
        if (Set.of("下一页","翻到下一页","翻下一页","翻页","next page").contains(c)) return new Step("next","","");
        if (Set.of("向上滚动","向下滚动","scroll up","scroll down").contains(c))
            return new Step("scroll","",c.contains("上") || c.endsWith("up")?"up":"down");
        if (Set.of("读取页面","读取网页","读取当前页面","read page").contains(c)) return new Step("read","","");
        var field=FIELD.matcher(clause);
        if (field.matches() && !field.group(2).isBlank()) {
            String action=switch (field.group(1).toLowerCase(Locale.ROOT)) {
                case "搜索","检索","search"->"search";
                case "选择","select"->"select";
                default->"fill";
            };
            return new Step(action,clean(field.group(2),80),clean(field.group(3),240));
        }
        var simple=SIMPLE.matcher(clause);
        if (!simple.matches()) {
            if (START.matcher(clause).find() && !c.startsWith("动态网页")) throw invalid();
            return null;
        }
        String verb=simple.group(1).toLowerCase(Locale.ROOT);
        String name=simple.group(2);
        if (verb.equals("搜索") || verb.equals("检索") || verb.equals("search"))
            return new Step("search","",clean(name,240));
        if ((verb.equals("提交表单") || verb.equals("submit form")) && name.isBlank()) name=verb.equals("提交表单")?"提交":"Submit";
        String label=clean(name,80);
        return switch (verb) {
            case "点击","点开","单击","click"->click(label);
            case "等待","wait"->new Step("wait",label,"");
            case "下一页","翻页","next page"->new Step("next",label,"");
            case "读取网页","读取页面","read page"->new Step("read",label,"");
            case "下载文件","下载","download"->new Step("download",label,"");
            case "上传文件","上传","upload"->new Step("upload",label,"");
            case "勾选","check"->new Step("check",label,"true");
            case "取消勾选","uncheck"->new Step("check",label,"false");
            case "提交表单","submit form"->new Step("submit",label,"");
            default->throw invalid();
        };
    }

    public static Optional<Plan> from(String input) {
        if (input==null || input.isBlank()) return Optional.empty();
        var raw=clauses(input);
        var lines=raw.stream().map(s->PREFIX.matcher(s).replaceFirst("").strip()).toList();
        boolean dynamic=lines.stream().anyMatch(line->START.matcher(line).find() &&
                !line.matches("(?i)^(?:下载|download\\s+)[^：:]*\\.(?:xlsx|csv|pdf|docx|pptx)\\s*$"));
        // A business request like “将进度改为完成” on its own is not browser consent.
        if (!dynamic && input.matches("(?s).*(?:网站|网页|浏览器|页面|website|browser).*"))
            dynamic=lines.stream().anyMatch(s->ASSIGN.matcher(s).matches() || IN_FIELD.matcher(s).matches() ||
                    OPEN.matcher(s).matches() || s.matches("(?i)^(?:搜索|检索|search)\\s*\\S+"));
        if (!dynamic) return Optional.empty();
        if (input.length()>4500 || PROHIBITED.matcher(input).find() || input.matches("(?s).*[?？].*")) throw invalid();
        var steps=new ArrayList<Step>();
        int downloads=0,uploads=0;
        boolean submitted=false;
        boolean rows=false;
        int count=0;
        var instructions=new StringJoiner("，");
        for (int i=0;i<lines.size();i++) {
            String line=lines.get(i);
            if (line.matches("(?:填写|预填|填报)表单[：:]?")) {
                if (rows && count==0) throw invalid();
                rows=true;
                count=0;
                continue;
            }
            if (line.matches(".*(?:填写并提交|填好并提交|填写后提交)表单.*"))
                throw new IllegalArgumentException("动态网页请单独列出字段，最后一行写「提交表单：按钮名称」。");
            var step=parse(line);
            if (rows && step==null) {
                var pair=PLAIN_ROW.matcher(line);
                if (pair.matches() && !CONTINUATION.matcher(line).find()) {
                    if (pair.group(2).matches(".*[，,].*") && !QUOTED.matcher(pair.group(2)).matches()) throw invalid();
                    step=new Step("fill",clean(pair.group(1),80),clean(pair.group(2),240));
                } else throw new IllegalArgumentException("请逐行按「填写 字段名：值」写明表单内容，带标点的值请加引号。");
            }
            if (step==null) {
                instructions.add(raw.get(i));
                continue;
            }
            if (rows) {
                if (Set.of("fill","select","check").contains(step.action())) count++;
                else {
                    if (count==0) throw invalid();
                    rows=false;
                }
            }
            if (uploads>0 && Set.of("read","download").contains(step.action()))
                throw new IllegalArgumentException("请将读取和下载移到上传前，避免网页回传本机文件内容。");
            if (steps.size()>=96 || submitted || ("upload".equals(step.action()) && ++uploads>10)
                    || ("download".equals(step.action()) && ++downloads>10)) throw invalid();
            submitted="submit".equals(step.action());
            steps.add(step);
        }
        if (steps.isEmpty() || (rows && count==0)) throw invalid();
        var negative=NEGATIVE.matcher(input);
        while (negative.find()) {
            String denied=switch (negative.group(1).toLowerCase(Locale.ROOT)) {
                case "提交","submit"->"submit";
                case "下载","download"->"download";
                case "上传","upload"->"upload";
                case "点击","click"->"click";
                case "搜索","search"->"search";
                default->"fill";
            };
            if (steps.stream().anyMatch(s->s.action().equals(denied) ||
                    ("fill".equals(denied) && Set.of("check","select","submit").contains(s.action())))) throw invalid();
        }
        return Optional.of(new Plan(steps,instructions.toString()));
    }
}
