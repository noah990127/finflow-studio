package com.finflow.studio.assistant;

import java.util.*;
import static com.finflow.studio.assistant.ProjectReport.*;
import static com.finflow.studio.assistant.ProjectTasks.State;

final class WorkloadReport {
    private WorkloadReport(){}
    private record Load(ProjectTasks.Person person,List<ProjectTasks.Task> tasks) {
        int count(State state){return (int) tasks.stream().filter(t->t.state()==state).count();}
        int parallel(){return count(State.DOING);}
    }
    static Map<String,Object> render(ProjectTasks data) {
        var assigned=new LinkedHashMap<ProjectTasks.Person,List<ProjectTasks.Task>>();
        data.people().forEach(p->assigned.put(p,new ArrayList<>()));
        data.tasks().stream().filter(ProjectTasks.Task::active).forEach(t->assigned.get(t.person()).add(t));
        var loads=assigned.entrySet().stream().map(e->new Load(e.getKey(),e.getValue()))
                .sorted(Comparator.comparingInt(Load::parallel).thenComparingInt(l->l.tasks().size()).reversed()).toList();
        int active=loads.stream().mapToInt(l->l.tasks().size()).sum();
        int doing=loads.stream().mapToInt(Load::parallel).sum();
        int blocked=loads.stream().mapToInt(l->l.count(State.BLOCKED)).sum();
        boolean unknown=loads.stream().anyMatch(l->l.count(State.OTHER)>0);
        var out=new StringBuilder(head(data,"任务分布"));
        out.append("<section class='stats'>").append(stat(active,"手上任务","")).append(stat(doing,"正在推进","blue"))
            .append(stat(loads.stream().mapToInt(l->l.count(State.PENDING)).sum(),"待开始",""))
            .append(stat(blocked,"阻塞","warm")).append("</section>");
        out.append("<h3>人员任务热力图</h3><div class='legend'>按并行件数排序 · 点击成员查看任务</div>");
        if(loads.isEmpty())out.append("<p>本期没有人员或任务记录。</p>");
        out.append("<section class='load' style='--cols:").append(unknown?4:3).append("'><div class='grid labels'><span>成员 / 工号</span><span>手上任务</span><div class='cells'>");
        var columns=new ArrayList<>(List.of(State.DOING,State.PENDING,State.BLOCKED));
        if(unknown)columns.add(State.OTHER);
        for(var col:columns)out.append("<span>").append(col.label).append("</span>");
        out.append("</div></div>");
        for(var l:loads){
            out.append("<details><summary class='grid'><div class='name'>").append(esc(l.person().name()));
            if(!l.person().employeeId().isBlank())out.append("<small>").append(esc(l.person().employeeId())).append("</small>");
            out.append("</div><div class='total'><b>").append(l.tasks().size()).append("</b> 件</div><div class='cells'>");
            for(var col:columns){
                int count=l.count(col);
                String tone=count==0?"h0":switch(col){
                    case DOING -> "h"+Math.min(4,count);
                    case BLOCKED -> "blocked";
                    default -> "waiting";
                };
                out.append("<div class='").append(tone).append("'><span>").append(col.label).append("</span>").append(count).append(" 件</div>");
            }
            out.append("</div></summary><div class='expanded'>");
            if(l.tasks().isEmpty())out.append("本期没有未完成任务");
            for(var col:columns)for(var task:l.tasks())if(task.state()==col)
                out.append("<div><b>").append(esc(task.status())).append("</b>　").append(esc(task.title()))
                    .append(" · ").append(esc(task.id())).append(task.stream().isBlank()?"":" · "+esc(task.stream()))
                    .append(task.dueDate()==null?"":" · 截止 "+task.dueDate())
                    .append(task.blocker().isBlank()?"":" · "+esc(task.blocker())).append("</div>");
            out.append("</div></details>");
        }
        out.append("</section><footer>手上任务包括所有未完成事项。并行中只统计正在推进的任务，蓝色越深，件数越多。橙色表示阻塞。已完成、取消和关闭的任务不计入。</footer>");
        return document("人员任务与并行度",out.toString());
    }
}
