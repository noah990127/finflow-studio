package com.finflow.studio.assistant;

import com.finflow.studio.business.BusinessService.Snapshot;
import java.util.*;
import java.math.BigDecimal;
import org.springframework.web.util.HtmlUtils;

final class ProgressReport {
    private static String esc(Object s) { return HtmlUtils.htmlEscape(Objects.toString(s,"待确认")); }
    static Map<String,Object> render(Snapshot now, Snapshot before) {
        var prior=new HashMap<String,Object>();
        before.rows().forEach(row -> prior.put(row.get("id").toString(),row.get("status")));
        var hours=new TreeMap<String,BigDecimal>();
        var unknown=new HashMap<String,Integer>();
        var changes=new StringBuilder();
        int blocked=0, done=0;
        for(var row:now.rows()) {
            String owner=Objects.toString(row.get("owner"),"待确认");
            var state=row.get("status");
            hours.putIfAbsent(owner,BigDecimal.ZERO);
            if("已完成".equals(state)) done++;
            else if(row.get("hours") instanceof Number n) hours.merge(owner,new BigDecimal(n.toString()),BigDecimal::add);
            else unknown.merge(owner,1,Integer::sum);
            if("阻塞".equals(state)) blocked++;
            var old=prior.get(row.get("id").toString());
            if(!Objects.equals(old,state) || "阻塞".equals(state)) {
                changes.append("<li style='margin:10px 0'><b>").append(esc(row.get("title"))).append("</b> · ")
                        .append(esc(owner)).append("　");
                if(old!=null && !old.equals(state)) changes.append(esc(old)).append(" → ");
                changes.append("<strong style='color:").append("阻塞".equals(state)?"#b54708":"#194e86").append("'>")
                        .append(esc(state)).append("</strong>");
                if("阻塞".equals(state)) changes.append("　").append(esc(row.get("blocker")));
                changes.append("</li>");
            }
        }
        var max=hours.values().stream().max(BigDecimal::compareTo).orElse(BigDecimal.ONE).max(BigDecimal.ONE);
        var html=new StringBuilder("<div style='font:14px/1.65 system-ui;color:#273b56;overflow-wrap:anywhere'>")
                .append("<p>台账第 ").append(now.version()).append(" 版　·　共 ").append(now.rows().size())
                .append(" 项　·　已完成 ").append(done).append(" 项　·　阻塞 ").append(blocked).append(" 项</p>")
                .append("<h3>进度变化与待协调事项</h3><ul style='padding-left:18px'>")
                .append(changes.isEmpty()?"<li>本次没有状态变化或阻塞事项</li>":changes.toString())
                .append("</ul><h3 style='margin-top:24px'>按负责人汇总剩余工时</h3>");
        hours.forEach((owner,h)-> {
            int width=h.multiply(BigDecimal.valueOf(100)).divideToIntegralValue(max).intValue();
            html.append("<div style='margin:12px 0'>").append(esc(owner)).append("　")
                    .append(h.stripTrailingZeros().toPlainString()).append(" 小时");
            if(unknown.containsKey(owner)) html.append("，另有 ").append(unknown.get(owner)).append(" 项工时待确认");
            html.append("<div style='background:#edf2f8;border-radius:4px;margin-top:4px'><div style='background:#326bcb;height:10px;border-radius:4px;width:")
                    .append(width).append("%'></div></div></div>");
        });
        html.append("<p style='color:#566980'>仅统计有工时估算的未完成事项，未计入其他项目和个人可用时间。</p></div>");
        return Map.of("version",1,"type","html","title","进展与协调简报","content",html.toString());
    }
}
