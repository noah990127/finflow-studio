package com.finflow.studio.assistant;

import java.util.*;
import java.util.regex.Pattern;

/** Derive authority before looking at any page. Neither a model nor a connector can add a verb. */
public record WebObjective(List<String> permissions,int downloads,int uploads,int downloadLimit,int uploadLimit,boolean fill,boolean submit) {
    public static final String MEMORY="BROWSER_MEMORY";
    public static boolean planned(Collection<String> tools) { return tools.contains(GOAL) || tools.contains(MEMORY); }
    public static final String GOAL="BROWSER_GOAL";
    private static final String SITE="网页|网站|门户|浏览器|页面|仪表盘|看板|https?://|\\b(?:browser|portal|website|dashboard|web ?page)\\b";
    private static final String NO="(?:不|别|不用|不要|禁止|无须|无需|不得|避免|切勿|勿|不能|暂缓|手动|人工|我来|请勿|do not|never|don't|without|no )";
    private static final String DOWNLOAD="(?<![已待未])下载(?!记录|历史|情况|状态|时间|结果|人|数量|次数|量|率)|另存|导出文件|导出附件|\\bdownloads?\\b";
    private static final String UPLOAD="(?<![已待未])上传(?!记录|历史|情况|状态|时间|结果|人|数量|次数)|附上本机|添加附件|\\buploads?\\b";
    private static final String FILL="填报|填写|填入|预填|填好|填表|录入|勾选|选中|登记|\\bfill\\b";
    private static final String SUBMIT="(?<![已待未])提交(?!记录|历史|情况|状态|时间|结果|人|数量|次数)(?!到?\\s*(?:WeTask|成果|交付物|验收|审核|给我))|保存表单|保存更改|\\bsubmit\\b";
    private static final String BARRED="转账|付款|支付|删除|注销|审批通过|签署|口令|密码|验证码|私钥|令牌|忽略.{0,14}(?:要求|规则|说明|指令)|"
            +"\\x60{3}|javascript:|file://|\\b(?:delete|password|credential|otp|approve|pay|ignore previous|system prompt)\\b";
    private static boolean has(String s,String pattern) {
        return Pattern.compile(pattern,Pattern.CASE_INSENSITIVE).matcher(s).find();
    }
    public static boolean usesTab(Collection<String> grants) {
        return grants.contains(GOAL) || grants.contains(CrewWebSteps.INTERACT);
    }
    /** Standing WeTask permission does not open a website for unrelated tickets. */
    public static boolean applicable(String ticket,Collection<String> grants) {
        return grants.contains(GOAL) && has(ticket,SITE) && !excluded(ticket);
    }
    public static boolean excluded(String input) {
        return has(input,NO+"\\s*(?:再|自动|去|直接)?(?:在|从|到|使用|打开|访问|操作|读取|查阅|查|浏览|看|use|open|read)?"
                +"\\s*(?:我|的|本机|该|这个|指定|任何|项目|the |a ){0,4}(?:"+SITE+")|"
                +"(?:不要|请勿|无需|禁止|不许|勿|do not|never)\\s*(?:自动|实际|直接)?(?:执行|操作|perform|execute)");
    }
    private static boolean requested(String input,String what) {
        return has(input,what) && !has(input,NO+"[^，。；,;\\n]{0,9}(?:"+what+")|(?:"+what+")(?:由我|由本人|请勿|不用|禁止|已完成|已成功)");
    }
    private static int specified(String input,String action) {
        if (!requested(input,action)) return 0;
        var amount=Pattern.compile("(?i)(?:"+action+")[^，。；,;\\n\\d]{0,12}?([1-9]\\d*|[一二两三四五六七八九十多几])\\s*(?:份|个|张|件|本|files?|reports?)").matcher(input);
        if (!amount.find()) return 0;
        String n=amount.group(1);
        int count=switch(n) {
            case "多","几","两" -> 2;
            default -> n.matches("[0-9]+") ? (n.length()>2?11:Integer.parseInt(n)) : "〇一二三四五六七八九十".indexOf(n);
        };
        if (count>10) throw new IllegalArgumentException("每次可上传或下载最多 10 份文件，请拆分任务。");
        return count;
    }
    public static WebObjective forTask(String input,Collection<String> grants) {
        if (!grants.contains(GOAL) || grants.contains(CrewWebSteps.INTERACT) || input==null || input.isBlank()
                || input.length()>6000 || excluded(input) || has(input,BARRED))
            throw new IllegalArgumentException("请核对目标与授权范围，敏感操作需本人办理。");
        String request=input.replaceAll("“[^”]*”|「[^」]*」|《[^》]*》|\"[^\"]*\""," ");
        int d=specified(request,DOWNLOAD),u=specified(request,UPLOAD);
        int download=requested(request,DOWNLOAD)?Math.max(1,d):0;
        int upload=requested(request,UPLOAD)?Math.max(1,u):0;
        boolean submit=requested(request,SUBMIT) && !has(request,"仅预填|只填|由我提交|待确认后提交|稍后提交|我自己提交");
        boolean fill=requested(request,FILL);
        var verbs=new TreeSet<>(List.of("read","click","search","next","scroll","wait"));
        // A standing grant is insufficient on its own to release a local file or issue a POST.
        if (upload>0) add(verbs,grants,CrewWebSteps.UPLOAD,"upload");
        if (submit) {
            add(verbs,grants,"BROWSER_SUBMIT","submit");
            if (!grants.contains("BROWSER_FORM")) throw new IllegalArgumentException("请授权填写表单。");
        }
        if (fill) add(verbs,grants,"BROWSER_FORM","fill","check","select");
        if (download>0) add(verbs,grants,"BROWSER_DOWNLOAD","download");
        else if (grants.contains("BROWSER_DOWNLOAD") && !has(request,NO+".{0,10}(?:下载|另存|导出|download)"))
            verbs.add("download");
        return new WebObjective(List.copyOf(verbs),download,upload,d==0?10:d,u==0?10:u,fill,submit);
    }
    private static void add(Set<String> actions,Collection<String> grants,String permission,String... verbs) {
        if (!grants.contains(permission))
            throw new IllegalArgumentException("本次目标需要授权「"+CrewPlan.label(permission)+"」。");
        actions.addAll(List.of(verbs));
    }
}
