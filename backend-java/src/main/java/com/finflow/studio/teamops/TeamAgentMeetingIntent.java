package com.finflow.studio.teamops;

import java.text.Normalizer;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Hints for the confirmation form only. Names are search terms, never identifiers or grants. */
record TeamAgentMeetingIntent(String kind,String scope,String title,String project,LocalDate date,
                              boolean allowModel,boolean autoAssign,TeamMeetingReference reference,boolean sendRequested) {
    TeamAgentMeetingIntent(String kind,String scope,String title,String project,LocalDate date,boolean model,boolean assign) {
        this(kind,scope,title,project,date,model,assign,null,false);
    }
    private static final Pattern QUOTED=Pattern.compile("「[^「」]+」|《[^《》]+》|“[^“”]+”|\"[^\"]+\"|'[^']+'");
    private static final Pattern NOT_REQUEST=Pattern.compile(
            "(?i)[?;:。!「」《》“”\"'‘’【】\\x60吗呢么哪谁问或]|何时|如何|为何|是否|能否|可以|多少|能帮|有无|原因|为啥|"
            +"[不没别未已]|无需|无须|禁止|拒绝|如果|假如|假设|比如|例如|还是|所有|全部|批量|"
            +"^(?:查|看|列|找|显示|展示|知道|了解|核对|确认|检查|能|演示)|想知道|解释|说明|示例|举例|模拟|写一|告诉|说|提到|"
            +"建议|教程|步骤|方法|状态|情况|结果|失败|成功|刚才|代码|功能|(?:绑定|关联|解绑|开启|启用|暂停|关闭)(?:了|过|的)|"
            +"outlook|wetask|群聊|会议群|群组|账号|设备|发送|分享|导出|发布|删除|修改|创建");
    private static final Pattern CONFLICT=Pattern.compile("[,、和与]|自动|解除|取消|并且|然后|同时");
    private static final Pattern BIND=Pattern.compile("解绑|(?:解除|取消)?(?:绑定|关联)");
    private static final String ON="开启|启用|打开|启动(?!会(?!后))|恢复|开通|开(?=(?:会后)?自动)";
    private static final Pattern SWITCH=Pattern.compile("("+ON+")|暂停|关闭|停用|停止|关掉|关(?=(?:会后)?自动)");
    private static final String ASSIGN="自动(?:派单|派任务|(?:派发|指派|分配|分派)(?:任务)?)";
    private static final String MODEL="(?:使用|用|允许)?(?:AI|大?模型)(?:自动|辅助)?(?:整理|总结|生成)(?:会议)?(?:纪要)?";
    private static final String AUTOMATION="自动(?:化(?:处理)?|处理|(?:生成|整理)?(?:会议)?纪要)";
    private static final String OPTION="(?:会后)?(?:"+AUTOMATION+"|"+ASSIGN+"|"+MODEL+")";
    private static final Pattern OPTIONS=Pattern.compile("(?i)"+OPTION+"(?:,?(?:并且|并|和|以及|及|同时|、|,)"
            +"(?:"+ON+")?"+OPTION+"){0,2}$");
    private static final Pattern MEETING=Pattern.compile("会议|[例周月晨早晚站日场次]会|评审会|复盘会|会$");
    private static final Pattern ONCE=Pattern.compile("(?:这|那|本|单)(?:一)?(?:场|次)|仅此一次|一次性");
    private static final Pattern SERIES=Pattern.compile("(?:整个|整组|这一?个|本|全)?(?:系列|周期性?|循环|重复)(?:会议|会)?"
            +"|每(?:周|星期)[一二三四五六日天]?|每[天日月]");
    private static final Pattern DATE=Pattern.compile("今天|今日|今早|今晚|明天|明日|明早|明晚|后天|昨天|昨日|前天"
            +"|[本这上下]?(?:周|星期)[一二三四五六日天]|(?<!\\d)(?:\\d{4}[-/年])?\\d{1,2}[-/月]\\d{1,2}[日号]?(?!\\d)");

    // Interpret the requested outcomes independently of their order. Require the entire
    // suffix to consist of supported actions, never strip a negation or unknown side effect.
    private static final String AFTER="(?:(?:以后|今后|后续|往后)?(?:每(?:次|场|回))?(?:开完会(?:后)?|会后|散会后|会议结束(?:以|之)?后|结束后)(?:就|都|请|帮我|给我)*)";
    private static final String MINUTES="(?:自动)?(?:整理并发送|生成并发送|整理|生成|输出|发送|推送|发出|发|出|写好|写)(?:一份)?(?:会议)?纪要";
    private static final String TASKS="(?:自动)?(?:下发|分配|分派|拆分并分配|创建并分配|指派|派发|派)(?:相应的?|对应的?|跟进|相关的?|待办)?(?:任务|行动项|待办)|(?:自动)?派单";
    private static final Pattern OUTCOMES=Pattern.compile("(?:,?(?:然后|并且|并|同时|再|且|之后|以后)|,)?"
            +"("+AFTER+"|(?=自动))((?:"+MINUTES+"|"+TASKS+")(?:,?(?:再|并且|并|和|以及|及|同时|、|,)(?:再)?(?:"+MINUTES+"|"+TASKS+"))?)$");
    private static final Pattern DISPATCH=Pattern.compile(TASKS);
    private static final Pattern SEND=Pattern.compile("(?:发送|推送|发出|发)(?:一份)?(?:会议)?纪要");

    private static String canonical(String q) {
        var tail=OUTCOMES.matcher(q);
        if (tail.find() && !SWITCH.matcher(q.substring(0,tail.start())).find()) {
            String subject=q.substring(0,tail.start()).replaceFirst("[,。]$","");
            boolean bind=BIND.matcher(subject).find() || subject.matches(".*(?:挂到|归入|归到|接入|连到|接到).*项目.*");
            if (!bind && !MEETING.matcher(subject).find()) return q;
            if (tail.group(1).isEmpty() && !bind) return q;
            q=subject+(bind?"并开启":"开启")+"自动纪要"+(DISPATCH.matcher(tail.group(2)).find()?"和自动派单":"");
        }
        return q.replaceFirst("(?:挂到|归入|归到|接入|连到|接到)(?=.+项目)","绑定到");
    }

    private static String input(String question,List<String> names) {
        return input(question,names,false);
    }

    private static String input(String question,List<String> names,boolean forSuggestion) {
        if (question==null || question.length()>2000 || question.matches("(?s).*[\\p{C}\\p{Zl}\\p{Zp}].*")) return null;
        // Shield quoted titles and projects before recognizing verbs, dates or consent options.
        var quoted=QUOTED.matcher(Normalizer.normalize(TeamMeetingReference.subject(
                TeamMeetingReference.protect(question)),Normalizer.Form.NFKC));
        String q=quoted.replaceAll(m -> {
            names.add(m.group().substring(1,m.group().length()-1).strip());
            return names.size()==1 ? "\uE000" : "\uE001";
        }).replaceAll("[\\s\\p{Z}]","").replaceFirst("[。!]+$","")
                .replaceFirst("^(?:请你?|麻烦你?)?(?:帮我|替我|给我|为我|我要|我想要?|我需要)?(?:只|仅)?","");
        q=canonical(q);
        // Publishing is never a management tool. A request mentioning distribution can
        // still be discussed by the model without changing what the tool can do.
        if (forSuggestion) q=q.replaceAll("(?:发送|分享|发布)(?=(?:会议)?纪要)","发")
                .replaceAll("创建(?=(?:跟进)?任务)","生成");
        return names.size()>2 || names.contains("") || NOT_REQUEST.matcher(q).find() ? null : q;
    }

    // A model may offer a chooser for other phrasings, never derive a command from quoted content.
    static boolean maySuggest(String question) {
        var names=new ArrayList<String>();
        String q=input(question,names,true);
        if (q==null || q.matches(".*(?:但是|需求|的绑定|的关联).*")) return false;
        if (!MEETING.matcher(q).find() && !q.contains("会后") && names.stream().noneMatch(n->MEETING.matcher(n).find()))
            return false;
        long bindings=BIND.matcher(q).results().count(),switches=SWITCH.matcher(q).results().count();
        if (bindings>1 || switches>1 || q.matches(".*(?:解绑|解除|暂停|关闭|停用|取消|停止|关掉).*")
                && (bindings+switches>1 || DISPATCH.matcher(q).find())) return false;
        if (ONCE.matcher(q).find() && q.matches(".*(?:自动|每次|会后|派单).*")) return false;

        // This is eligibility to *discuss* an action. Let the workspace agent
        // interpret the relationship and the user's goal, not a verb dictionary.
        boolean recurring=SERIES.matcher(q).find() || q.matches(".*(?:每次|每场|以后|今后|往后|后续|每回|固定|会后).*");
        boolean goal=q.matches(".*(?:纪要|行动项|交办|派单|任务|跟进项|待办|落实到人|自动处理).*");
        boolean request=q.matches("^(?:把|将|让|给|为|对|以后|今后|往后|每次|从此|从现在|后续|希望|帮忙).*")
                || question.strip().matches("^(?:帮我|麻烦|请|我想|我要|我需要).*");
        if (request && (recurring && goal || q.contains("项目") && !q.matches(".*项目.+项目.*"))) return true;
        if (q.matches(".*(?:[,、和与]|然后).*") || bindings+switches>1) return false;
        if (q.contains("自动")) {
            if (ONCE.matcher(q).find() || q.matches(".*(?:暂停|关闭|停用|停止|关掉).*(?:"+ASSIGN+").*")) return false;
            return SWITCH.matcher(q).find() || q.matches(".*(?:设置|设为|以后|今后|每次|配置|改成|打开).*");
        }
        return bindings==1 || q.matches(".*(?:挂到|归到|归入|连到|接到|接入).*项目.*");
    }

    static TeamAgentMeetingIntent suggestion(String question,String kind) {
        var protectedText=TeamMeetingReference.protect(question);
        var reference=TeamMeetingReference.read(protectedText);
        // Recover only the user's reference. A suggested category is never a source
        // of permissions, dates, project names, device ids or meeting identifiers.
        return new TeamAgentMeetingIntent(kind,kind.equals("BIND") || kind.equals("UNBIND")?"":"SERIES",
                "","",null,false,false,reference, SEND.matcher(TeamMeetingReference.subject(protectedText)).find());
    }

    static TeamAgentMeetingIntent parse(String question,ZonedDateTime now) {
        var names=new ArrayList<String>();
        String q=input(question,names);
        if (q==null) return null;
        String protectedText=TeamMeetingReference.protect(question);
        var reference=TeamMeetingReference.read(protectedText);
        if (q.indexOf("会议链接")!=q.lastIndexOf("会议链接")) return null;
        if (reference==null && q.contains("会议链接")) reference=new TeamMeetingReference(null,null);
        // A switch requires explicit options at the end. Do not infer them from a meeting name.
        var toggle=SWITCH.matcher(q);
        boolean switched=toggle.find(),pause=switched && toggle.group(1)==null;
        if (switched) q=q.substring(0,toggle.start())+q.substring(toggle.end());
        var options=OPTIONS.matcher(q);
        String settings=options.find() ? options.group() : "";
        if (switched && settings.isEmpty()) return null;
        if (!settings.isEmpty()) {
            String head=q.substring(0,options.start());
            if (!switched && !(head.endsWith("并") && BIND.matcher(head).find())) return null;
            if (switched && BIND.matcher(head).find() && toggle.start()!=head.length()) return null;
            // Pausing the whole series cannot stand in for withdrawing just one optional grant.
            if (pause && !settings.matches("(?:会后)?"+AUTOMATION)) return null;
            q=head.replaceFirst("(?:,?(?:并且|并|同时|和)|,|的)$","");
        }
        boolean enable=!settings.isEmpty() && !pause;
        var target=target(q,enable,pause);
        if (target==null) return null;
        String meeting=target.meeting(),project=target.project();
        if (SWITCH.matcher(meeting+project).find() || CONFLICT.matcher(meeting+project).find()
                || meeting.contains("\uE000") && meeting.contains("\uE001")
                || project.contains("\uE000") && project.contains("\uE001")) return null;
        if (reference!=null && !meeting.contains("会议链接") && !name(meeting,names).contains("会议链接")) return null;
        if (!MEETING.matcher(name(meeting,names)).find() && !MEETING.matcher(meeting).find()
                && !meeting.matches(".*(?:整个周期|整个系列|周期会议|系列会议).*") && !settings.matches(".*(?:会后|纪要).*")) return null;

        boolean once=ONCE.matcher(meeting).find(),series=enable || pause || SERIES.matcher(meeting).find();
        if (once && series) return null;
        // 每周一 describes the series. Only a separate 周一 selects a calendar day.
        meeting=SERIES.matcher(ONCE.matcher(meeting).replaceAll("")).replaceAll("");
        LocalDate date=null;
        var day=DATE.matcher(meeting);
        if (day.find()) {
            try { date=TeamMeetingLookup.window(day.group(),now).day(); }
            catch (IllegalArgumentException invalid) { return null; }
            if (day.find()) return null;
            meeting=day.replaceAll("");
        }
        String title=meeting.replaceFirst("(?i)welink的?","").replaceFirst("^(?:把|将|从|给|为|对)?(?:我的)?","")
                .replaceFirst("^(?:上午|下午|晚上|早上)?的?","").replaceFirst("的$","");
        if (title.matches("(?:这个|该|这条)?(?:会议|例会|周会|会|我的会议)")) title="";
        project=project.replaceFirst("^(?:当前|这个|我的|该)?项目","").replaceFirst("(?:这个|该)?项目(?:上|里|中|下|里面|上面|下面)?$","");
        return new TeamAgentMeetingIntent(target.kind(),series ? "SERIES" : once ? "OCCURRENCE" : "",
                reference==null?name(title,names):"",name(project,names),date,enable && settings.matches("(?i).*"+MODEL+".*"),
                enable && settings.matches(".*"+ASSIGN+".*"),reference,
                enable && SEND.matcher(QUOTED.matcher(TeamMeetingReference.subject(protectedText)).replaceAll("").replaceAll("\\s","")).find());
    }

    private record Target(String kind,String meeting,String project) {}

    private static Target target(String q,boolean enable,boolean pause) {
        q=q.replaceFirst("^(?:解除|取消)(.+?)的?(?:绑定|关联)$","解绑$1");
        var binding=BIND.matcher(q);
        if (!binding.find()) {
            if (!enable && !pause) return null;
            var parts=q.split("(?<=项目)的",2);
            return new Target(enable ? "ENABLE" : "PAUSE",parts[parts.length-1],
                    parts.length==1 ? "" : parts[0].replaceFirst("^[给为对]",""));
        }
        boolean unbind=!List.of("绑定","关联").contains(binding.group());
        if (pause || unbind && enable) return null;
        String kind=unbind ? "UNBIND" : enable ? "BIND_ENABLE" : "BIND";
        String left=q.substring(0,binding.start()),right=q.substring(binding.end()).replaceFirst("^一下","");
        if (binding.find() || left.endsWith("的")) return null;
        if (left.matches("[为给].+项目")) return new Target(kind,right,left.substring(1));
        if (!left.isEmpty() && !left.matches("[把将给为]") && !right.isEmpty())
            return new Target(kind,left,right.replaceFirst("^[到至给]",""));
        String subject=right.isEmpty() ? left : right;
        var parts=subject.split("到|至|从|[与和](?=.+项目$)",2);
        return new Target(kind,parts[0],parts.length==1 ? "" : parts[1]);
    }

    private static String name(String value,List<String> names) {
        if (value.contains("\uE000")) return names.getFirst();
        if (value.contains("\uE001")) return names.get(1);
        return value;
    }
}
