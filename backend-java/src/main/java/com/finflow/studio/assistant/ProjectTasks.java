package com.finflow.studio.assistant;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** A period-scoped workload. Also accepts a business object snapshot's rows. */
record ProjectTasks(String project, String period, LocalDate asOf, List<Person> people, List<Task> tasks) {
    record Person(String employeeId, String name) {}
    record Task(String id, String title, Person person, String status, String stream,
                LocalDate dueDate, String priority, String blocker, List<String> dependsOn, String evidence) {
        State state(){return State.of(status,blocker);}
        boolean active(){return state()!=State.CLOSED;}
        boolean blocked(){return state()==State.BLOCKED;}
        boolean late(LocalDate date) { return active() && dueDate!=null && dueDate.isBefore(date); }
    }
    enum State {
        DOING("并行中"), PENDING("待开始"), BLOCKED("阻塞"), OTHER("待确认"), CLOSED("已结束");
        final String label;
        State(String label){this.label=label;}
        static State of(String status,String blocker) {
            String s=status.strip().toLowerCase(Locale.ROOT);
            if(Set.of("已完成","已关闭","已取消","完成","取消","done","completed","closed","cancelled","canceled").contains(s))return CLOSED;
            if(!blocker.isBlank() || Set.of("阻塞","受阻","已阻塞","blocked").contains(s))return BLOCKED;
            return switch(s) {
                case "进行中","处理中","执行中","开发中","测试中","联调中","in progress","in_progress","doing","active" -> DOING;
                case "待开始","未开始","待办","未启动","未进行","todo","to do","open","pending","not started" -> PENDING;
                default -> OTHER;
            };
        }
    }
    static ProjectTasks read(JsonNode data) {
        if(!data.isObject())throw new IllegalArgumentException("data 应为含 tasks 的项目对象或任务台账快照");
        var roster = new LinkedHashMap<String,Person>();
        var byName = new HashMap<String,List<Person>>();
        var people=data.path("people");
        if(!people.isMissingNode() && (!people.isArray() || people.size()>300))
            throw new IllegalArgumentException("people 应为不超过 300 人的数组");
        for(var p:people) {
            String id=field(p,"employeeId",true,64), name=field(p,"name",true,80);
            var person=new Person(id,name);
            if(roster.putIfAbsent(id,person)!=null)throw new IllegalArgumentException("工号重复："+id);
            byName.computeIfAbsent(name,k->new ArrayList<>()).add(person);
        }
        var rows=data.has("tasks")?data.path("tasks"):data.path("rows");
        if(!rows.isArray() || rows.size()>500)throw new IllegalArgumentException("需要 tasks 或 rows 数组，单次最多 500 条任务");
        var tasks=new LinkedHashMap<String,Task>();
        var extra=new LinkedHashSet<Person>();
        for(var row:rows) {
            String id=field(row,"id",true,100);
            String employee=field(row,"employeeId",false,64), owner=field(row,"owner",false,80);
            Person person;
            if(!employee.isBlank()) {
                person=roster.get(employee);
                if(person==null || !owner.isEmpty() && !person.name().equals(owner))
                    throw new IllegalArgumentException(id+" 的工号或姓名与人员表不一致");
            } else {
                var matches=byName.getOrDefault(owner,List.of());
                if(matches.size()>1)throw new IllegalArgumentException(id+" 存在同名人员，请指定 employeeId");
                if(matches.isEmpty()){
                    person=new Person("",owner.isBlank()?"未分配":owner);
                    extra.add(person);
                }else person=matches.getFirst();
            }
            var deps=row.path("dependsOn");
            if(!deps.isMissingNode() && (!deps.isArray() || deps.size()>50))
                throw new IllegalArgumentException(id+" 的 dependsOn 应为任务编号数组，最多 50 项");
            var ids=new LinkedHashSet<String>();
            for(var dep:deps){
                if(!dep.isString() || dep.asString().isBlank() || dep.asString().length()>100 || dep.asString().strip().equals(id))
                    throw new IllegalArgumentException(id+" 的前置任务无效");
                ids.add(dep.asString().strip());
            }
            var task=new Task(id,field(row,"title",true,160),person,field(row,"status",true,40),
                    field(row,"stream",false,30),date(row,"dueDate"),
                    field(row,"priority",false,30),field(row,"blocker",false,300),List.copyOf(ids),field(row,"evidence",false,1000));
            if(tasks.putIfAbsent(id,task)!=null)throw new IllegalArgumentException("重复任务编号："+id);
        }
        var all=new ArrayList<>(roster.values());
        all.addAll(extra);
        String name=field(data,"project",false,120);
        if(name.isBlank())name=field(data,"title",false,160);
        var date=date(data,"asOf");
        return new ProjectTasks(name.isBlank()?"项目任务":name,field(data,"period",false,80),
                date==null?LocalDate.now():date,List.copyOf(all),List.copyOf(tasks.values()));
    }

    static String field(JsonNode row,String key,boolean required,int limit) {
        var item=row.path(key);
        if(!required && (item.isMissingNode() || item.isNull()))return "";
        if(!item.isString() || required && item.asString().isBlank() || item.asString().length()>limit)
            throw new IllegalArgumentException(key+" 应为"+(required?"非空":"")+"文本，最多 "+limit+" 字");
        return item.asString().strip();
    }
    private static LocalDate date(JsonNode row,String key){
        var value=field(row,key,false,10);
        try{return value.isEmpty()?null:LocalDate.parse(value);}
        catch(DateTimeParseException e){throw new IllegalArgumentException(key+" 请使用 YYYY-MM-DD");}
    }
}
