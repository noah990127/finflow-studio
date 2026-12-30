package com.finflow.studio.assistant;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Conservative, local check for obvious placeholders. A pass is not an AI safety
 * verdict. It grants no tool or publication rights. Keep crewBrief.ts in sync.
 */
public enum CrewBrief {
    READY, GOAL, CHECKS;

    public static final String NEED = "请在协作任务中写明要交付什么、具体核对哪几项。";
    public static final String REVIEW = "原任务要求不完整。补充仅用于本次起草，请关闭自动提交并亲自核对。";

    // Built-in prompts and shortcut text are never evidence of user intent.
    private static final List<String> DEFAULTS = List.of(
            "请根据任务要求和验收标准完成工作，标注需要核对的信息。",
            "请按这张工单的要求完成工作，生成可核对的交付成果，标明依据和需要确认的事项。",
            "按验收标准逐项写明交付内容、依据和缺口。没有证据的部分标为待确认，不要代替验收人判定通过。",
            "按资料编号列出差异和待确认项。引用已有的同名列统计，注明差额方向。单位、范围或口径不一致时不要直接比较。",
            "从任务文字中提取决定和行动项，列出已有的负责人、期限和交付要求。缺失信息标为待确认。"
    );
    private static final Pattern ADDRESS = Pattern.compile(
            "^(?:(?:小|老)\\p{IsHan}|\\p{IsHan}{1,3}(?:总|经理|主管|老师|主任|同学|工)|@[\\p{IsHan}]{2,6}|(?!\\p{IsHan}{1,2}[报表单会件账文书函据款目标案料图信数价票](?=[,、:]))[张王李赵陈刘杨黄周吴徐孙胡朱马郭何林高罗郑梁谢宋唐许韩冯邓曹彭曾肖田董袁潘于蒋蔡余杜叶程苏魏吕丁任沈姚卢姜崔钟谭陆汪范金石廖贾夏韦傅方白邹孟熊秦邱江尹薛闫段雷侯龙史陶黎贺顾毛郝龚邵万钱严赖易常武戴康温阮齐牛文丁宋]\\p{IsHan}{1,2}(?=[,、:]))(?=\\s*[,、:]?\\s*(?:麻烦|请|帮|你|您|把|这个|这件|尽快|赶紧|抓紧))");
    private static final Pattern FILLER = Pattern.compile(
            "按老规矩|老规矩|看着办|看着弄|看着搞|看着来|自行处理|自己看|你定|都可以|都行|随便|随意|就好|看情况|没要求|没意见|没关系|没啥|没什么|不限|不清楚|不确定|不知道|没想好|再说|你懂的|先这样|照旧|照常|老样子|照之前|按之前|跟之前一样|和平时一样"
            +"|这边|那边|这块|那个事|大家|各位|同事们|各位同事|各位领导|同学们|给大家|兄弟|伙计|帮个忙|劳烦|辛苦|能否|能不能|是否|需要|抽空|有空|有时间|后续|记得|顺手|顺便|一会儿|就这|什么|怎么样|怎么|都|还|随|也|去|来|看|给|们|您|哈|啦|咯|哦|呗|呢|嘛|哟|喔|谢谢|拜托|搞一下|弄一下|跟下|过来|出来|一下哈|一下吧|就行了"
            +"|这件事|这个事|这事|这个|这些|那个|那些|事情|这项|这张|任务|工单|问题|工作|材料|东西|成果|结果|事项|内容|相关|要求|标准|验收|领导|老板|之前|上次|刚才|上面|上述|如下|同上|如题|如约|一样"
            +"|请|尽速|催一下|麻烦|帮忙|帮我|帮|给我|给他|给她|一下子|一下|尽快|快些|抓紧|加急|马上|赶快|快点|今天|明天|尽早|及时|赶紧|务必|按时|按期|尽量|优先|稍后|早点|搞定|弄好|做好|办好|搞好|做完|做下|搞下|弄下|完成|处理|跟进|跟一下|跟踪|跟上|解决|落实|安排|交付|提交|发送|转发|发出|发给|发群里|发到群里|发|通知|搞|弄|做|办|下|出去|好了|好|就行|即可|可以|按|根据|依据|然后|先|再|并|后|前|就|了|吧|呀|啊|的|到|和|把|行|得|你|我|他|她"
            +"|达到|符合|通过|合格|没有|没|无|待补充|待确认|待完善|待明确|暂未明确|待沟通|待提供|待定|未定|未知|稍后补|暂缺|暂时|暂不|其他|其它"
            +"|please|handleit|sendit|doit|fixit|handle|this|that|thing|task|done|send|finish|do|asap|soon|urgent|todo|tbd|none|null|unknown|na|ok");
    private static final Pattern DETAIL = Pattern.compile(
            "列出|列明|包括|包含|写明|标注|注明|给出|核对|逐条|按[\\p{L}\\p{N}]{1,12}(?:统计|分组|汇总|列)|对比|对照|比较|依据|保留|检查|附上|至少|不得|不超过|每[笔条项人个]|负责人|截止|差额|合计|金额|来源|缺口|风险|原因|建议|[0-9][项份笔页行列]|include|show|compare|check|with");
    private static final Pattern NOISE = Pattern.compile("[^\\p{L}\\p{N}]");

    private static String clean(String text) {
        return Normalizer.normalize(text==null ? "" : text,Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[\\p{Cf}\\p{M}]","");
    }

    private static String content(String text) {
        String compact=NOISE.matcher(ADDRESS.matcher(clean(text).strip()).replaceFirst("")).replaceAll("");
        return FILLER.matcher(compact).replaceAll("");
    }

    public static CrewBrief ticket(String title,String description) {
        return content(title).isEmpty() && content(description).isEmpty() ? GOAL : READY;
    }

    public static CrewBrief team(String title,String description,String criteria) {
        if (ticket(title,description)==GOAL) return GOAL;
        return content(criteria).isEmpty() ? CHECKS : READY;
    }

    public static void personal(String input) {
        if (content(supplement(input)).isEmpty()) throw new IllegalArgumentException(NEED);
    }

    private static String supplement(String input) {
        String extra=NOISE.matcher(ADDRESS.matcher(clean(input).strip()).replaceFirst("")).replaceAll("");
        for (String prompt:DEFAULTS) extra=extra.replace(NOISE.matcher(clean(prompt)).replaceAll(""),"");
        return extra;
    }

    public void require(String input,boolean autoSubmit) {
        if (this==READY) return;
        if (autoSubmit) throw new IllegalArgumentException(REVIEW);
        String extra=supplement(input);
        String evidence=content(extra);
        if (evidence.codePointCount(0,evidence.length())<(this==GOAL ? 7 : 4) || !DETAIL.matcher(extra).find())
            throw new IllegalArgumentException(NEED);
    }
}
