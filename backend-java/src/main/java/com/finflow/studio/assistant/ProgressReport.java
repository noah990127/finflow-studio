package com.finflow.studio.assistant;

import com.finflow.studio.business.BusinessService.Snapshot;
import java.util.*;
import com.finflow.studio.assistant.ProjectTasks.State;
import org.springframework.web.util.HtmlUtils;

final class ProgressReport {
    private static String esc(Object s) { return HtmlUtils.htmlEscape(Objects.toString(s,"待确认")); }
    static Map<String,Object> render(Snapshot now, Snapshot before) {
        var prior=new HashMap<String,Object>();
        before.rows().forEach(row -> prior.put(row.get("id").toString(),row.get("status")));
        var counts=new TreeMap<String,EnumMap<State,Integer>>();
        var changes=new StringBuilder();
        int blocked=0, done=0;
        for(var row:now.rows()) {
            String owner=Objects.toString(row.get("owner"),"待确认");
            var state=row.get("status");
            var group=State.of(Objects.toString(state,""),Objects.toString(row.get("blocker"),""));
            var tasks=counts.computeIfAbsent(owner,k->new EnumMap<>(State.class));
            if(group!=State.CLOSED)tasks.merge(group,1,Integer::sum);
            if("已完成".equals(state)) done++;
            if(group==State.BLOCKED) blocked++;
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
        var html=new StringBuilder("<div style='font:14px/1.65 system-ui;color:#273b56;overflow-wrap:anywhere'>")
                .append("<p>台账第 ").append(now.version()).append(" 版　·　共 ").append(now.rows().size())
                .append(" 项　·　已完成 ").append(done).append(" 项　·　阻塞 ").append(blocked).append(" 项</p>")
                .append("<h3>进度变化与待协调事项</h3><ul style='padding-left:18px'>")
                .append(changes.isEmpty()?"<li>本次没有状态变化或阻塞事项</li>":changes.toString())
                .append("</ul><h3 style='margin-top:24px'>人员任务与并行度</h3>");
        counts.forEach((owner,tasks)->html.append("<p><b>").append(esc(owner)).append("</b>　手上 ")
                .append(tasks.values().stream().mapToInt(Integer::intValue).sum()).append(" 件 · 并行中 ")
                .append(tasks.getOrDefault(State.DOING,0)).append(" 件 · 阻塞 ")
                .append(tasks.getOrDefault(State.BLOCKED,0)).append(" 件</p>"));
        html.append("</div>");
        return Map.of("version",1,"type","html","title","进展与协调简报","content",html.toString());
    }
}
