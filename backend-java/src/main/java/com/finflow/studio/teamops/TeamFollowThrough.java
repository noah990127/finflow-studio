package com.finflow.studio.teamops;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/teamops/{tenant}/execution")
@Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
public class TeamFollowThrough {
    record Check(String id,String title,String owner,Instant due,int progress,boolean absent,
                 boolean stalled,Integer verified,boolean active) {}
    public record Signal(String id,String title,String owner,String reason,int priority) {}
    record Signals(List<Signal> items,boolean truncated) {}
    public record Item(String id,String title,String owner,Instant dueAt,String status,int progress,Integer verified,
                       int revisions,boolean late) {}
    public record Trail(String id,String projectId,String goal,Instant dueAt,String objectiveId,String method,
                        List<Item> tasks,int accepted,int returned,int late) {}
    public record Page(List<Trail> items,boolean more) {}
    private final TeamDirectory directory;
    private final JdbcClient db;
    public TeamFollowThrough(TeamDirectory directory,JdbcClient db) {
        this.directory=directory;
        this.db=db;
    }

    static List<Signal> prioritize(List<Check> rows,ZoneId zone) {
        record Slot(String owner, LocalDate day) {}
        var due=rows.stream().collect(Collectors.groupingBy(c->new Slot(c.owner,c.due.atZone(zone).toLocalDate()),Collectors.counting()));
        var result=new ArrayList<Signal>();
        var seen=new HashSet<Slot>();
        for (var r:rows) {
            var slot=new Slot(r.owner,r.due.atZone(zone).toLocalDate());
            if (!r.active) result.add(new Signal(r.id,r.title,r.owner,"负责人已停用，需重新指派",0));
            else if (r.stalled) result.add(new Signal(r.id,r.title,r.owner,"前置阻塞或期限冲突，需协调顺序",1));
            else if (r.absent) result.add(new Signal(r.id,r.title,r.owner,"负责人忙闲安排冲突，需检查接手人",2));
            else if (r.verified!=null && r.progress-r.verified>=30)
                result.add(new Signal(r.id,r.title,r.owner,"自报 "+r.progress+"%，阶段已核验 "+r.verified+"%，请核对依据",3));
            else if (due.get(slot)>=3 && seen.add(slot))
                result.add(new Signal(r.id,r.title,r.owner,"同日有 "+due.get(slot)+" 项交付，需核对资源",4));
        }
        result.sort(Comparator.comparingInt(Signal::priority));
        return result;
    }

    @GetMapping("/tracking")
    public Page tracking(@PathVariable String tenant,@RequestParam(defaultValue="1") int page,
                         @RequestParam(defaultValue="") String objectiveId) {
        if (page<1 || page>100000) throw new IllegalArgumentException("页码无效");
        var scope=directory.scope(tenant);
        var args=new HashMap<String,Object>();
        args.put("tenant",tenant);
        args.put("offset",(page-1)*8);
        var constraints=new ArrayList<String>();
        if (!scope.managedUnits().isEmpty()) {
            constraints.add("(e.project_id='' and e.unit_id in (:units))");
            args.put("units",scope.managedUnits());
        }
        if (!scope.managedProjects().isEmpty()) {
            constraints.add("e.project_id in (:projects)");
            args.put("projects",scope.managedProjects());
        }
        if (constraints.isEmpty()) return new Page(List.of(),false);
        String filter="("+String.join(" or ",constraints)+")";
        if (!objectiveId.isEmpty()) {
            args.put("objective",objectiveId);
            filter+=" and e.objective_id=:objective";
        }
        record Header(String id,String project,String goal,Instant due,String objective,String method) {}
        var rows=db.sql("""
                select e.*,b.title as method from team_execution e
                  left join team_playbook b on b.tenant_id=e.tenant_id and b.id=e.method_id
                    and b.state='PUBLISHED' and b.expires_at>current_timestamp
                where e.tenant_id=:tenant and
                """+filter+" order by e.created_at desc,e.id limit 9 offset :offset")
                .params(args).query((r,i)->new Header(r.getString("id"),r.getString("project_id"),r.getString("goal"),
                        r.getTimestamp("deadline").toInstant(),r.getString("objective_id"),r.getString("method"))).list();
        if (rows.isEmpty()) return new Page(List.of(),false);
        var items=new LinkedHashMap<String,List<Item>>();
        db.sql("""
                select i.plan_id,t.id,t.title,t.owner,t.due_at,t.status,t.progress,t.updated_at,
                  (select cast(sum(case when s.status='VERIFIED' then s.weight else 0 end) as integer)
                    from team_stage s where s.tenant_id=t.tenant_id and s.task_id=t.id) as verified,
                  (select count(*) from team_activity a where a.tenant_id=t.tenant_id and a.task_id=t.id
                    and a.action='RETURN') as revisions
                from team_execution_item i join team_task t on t.tenant_id=i.tenant_id and t.id=i.task_id
                where i.tenant_id=:tenant and i.plan_id in (:plans) order by i.plan_id,i.step_no
                """).param("tenant",tenant).param("plans",rows.stream().limit(8).map(Header::id).toList())
                .query((r,i)->{
                    var due=r.getTimestamp(5).toInstant();
                    String status=r.getString(6);
                    var item=new Item(r.getString(2),r.getString(3),r.getString(4),due,status,r.getInt(7),
                            r.getObject(9,Integer.class),r.getInt(10),"ACCEPTED".equals(status)&&r.getTimestamp(8).toInstant().isAfter(due));
                    items.computeIfAbsent(r.getString(1),k->new ArrayList<>()).add(item);
                    return item.id();
                }).list();
        return new Page(rows.stream().limit(8).map(h->{
            var steps=items.get(h.id);
            return new Trail(h.id,h.project,h.goal,h.due,h.objective,h.method,steps,
                    (int)steps.stream().filter(s->s.status.equals("ACCEPTED")).count(),
                    steps.stream().mapToInt(Item::revisions).sum(),(int)steps.stream().filter(Item::late).count());
        }).toList(),rows.size()>8);
    }
}
