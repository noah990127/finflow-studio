package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.annotation.JsonDeserialize;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static com.finflow.studio.teamops.TaskRules.*;
import static com.finflow.studio.teamops.TeamPlanning.*;

/** Read proposals without holding tenant locks. Commit the reviewed graph in one idempotent transaction. */
@RestController
@RequestMapping("/api/teamops/{tenant}/execution")
public class TeamExecution {
    public record Goal(String unitId,String projectId,int projectVersion,String objectiveId,int objectiveVersion,
                       String goal,Instant dueAt,String methodId) {}
    public record Request(Goal goal,@JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean useModel) {}
    public record Proposal(List<Step> steps,List<Person> people,List<Method> methods,String engine,List<String> alerts,
                           List<String> reviewers,String suggestedReviewer) {}
    public record Dispatch(Goal goal,List<Step> steps,String requestId,
                           @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           String reviewer) {
        public Dispatch(Goal goal,List<Step> steps,String requestId,boolean confirmed) {
            this(goal,steps,requestId,confirmed,null);
        }
    }
    public record Created(String id,List<String> tasks) {}
    public record Ask(String taskId,long version,long stageVersion,
                      @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean useModel) {}
    public record Support(String facts,String gap,String next,String draft,long stageVersion,String engine) {}
    private record Context(TeamDirectory.Scope scope,TeamDirectory.Directory data,TeamDirectory.Project project,
                           Method method,List<Method> choices,Instant now) {}
    private final TeamDirectory directory;
    private final TeamStaffing staffing;
    private final TeamExecutionModel model;
    private final TeamEvents events;
    private final TaskQuery query;
    private final TaskService tasks;
    private final TeamStages stages;
    private final JdbcTemplate db;
    private final ZoneId zone;

    TeamExecution(TeamDirectory directory,TeamStaffing staffing,TeamExecutionModel model,TeamEvents events,TaskQuery query,
                  TaskService tasks,TeamStages stages,JdbcTemplate db,TeamNoticePolicy policy) {
        this.directory=directory;
        this.staffing=staffing;
        this.model=model;
        this.events=events;
        this.query=query;
        this.tasks=tasks;
        this.stages=stages;
        this.db=db;
        zone=policy.zone();
    }

    @GetMapping("/config")
    public Map<String,Boolean> config(@PathVariable String tenant) {
        directory.scope(tenant);
        return Map.of("model",model.enabled());
    }

    private List<Method> methods(String tenant,String project,String title,Instant now) {
        if (project.isEmpty()) return List.of();
        var all = db.query("""
                select b.id,b.title,b.scenario,b.steps,b.checks,b.pitfalls from team_playbook b
                  join team_task t on t.tenant_id=b.tenant_id and t.id=b.task_id and t.version=b.task_version
                  and t.status='ACCEPTED' and t.project_id=b.project_id
                where b.tenant_id=? and b.project_id=? and b.state='PUBLISHED' and b.expires_at>?
                order by b.created_at desc,b.id limit 200
                """,(r,i)->new Method(r.getString(1),r.getString(2),r.getString(4),r.getString(5),r.getString(6)),
                tenant,project,Timestamp.from(now));
        return all.stream().sorted(Comparator.comparingDouble((Method m)-> similarity(title,m.title())).reversed())
                .limit(5).toList();
    }

    private Context context(String tenant,Goal input) {
        if (input==null) throw new IllegalArgumentException("请填写目标");
        var scope=directory.scope(tenant);
        String unit=clean(input.unitId),project=clean(input.projectId);
        scope.requireManage(unit,project);
        var data=directory.directory(scope);
        var title=required(input.goal,500,"目标");
        var now=Instant.now();
        if (input.dueAt==null || !input.dueAt.isAfter(now) || input.dueAt.isAfter(now.plus(Duration.ofDays(3660))))
            throw new IllegalArgumentException("请设置未来十年内的交付期限");
        TeamDirectory.Project p=null;
        if (!project.isEmpty()) {
            p=data.projects().stream().filter(v->v.id().equals(project)).findFirst().orElseThrow(TeamDirectory::denied);
            if (p.version()!=input.projectVersion || !Set.of("ACTIVE","PLANNED").contains(p.status()))
                throw new IllegalStateException("项目已变化或暂停，请核对项目状态");
            if (p.dueAt()!=null && input.dueAt.isAfter(p.dueAt()))
                throw new IllegalArgumentException("交付日期不能超过项目截止时间");
        }
        if (!clean(input.objectiveId).isEmpty() && db.queryForList("""
                select 1 from team_objective o join team_objective_revision r
                 on o.id=r.objective_id and o.tenant_id=r.tenant_id and o.version=r.version
                where o.tenant_id=? and o.project_id=? and o.id=? and o.version=? and r.action<>'ARCHIVE' and r.due_at>=?
                """,tenant,project,input.objectiveId,input.objectiveVersion,Timestamp.from(input.dueAt)).isEmpty())
            throw new IllegalStateException("关联目标或期限有变化，请重新打开目标");
        var choices=methods(tenant,project,title,now);
        Method method=clean(input.methodId).isEmpty()?null:choices.stream().filter(m->m.id().equals(input.methodId))
                .findFirst().orElseThrow(()->new IllegalStateException("方法已下架、过期或不再匹配，请重新规划"));
        return new Context(scope,data,p,method,choices,now);
    }

    private List<TeamDirectory.Member> people(Context context,Goal goal) {
        var tenant=context.scope.tenant();
        var eligible=directory.eligibleMembers(tenant,goal.unitId,goal.projectId);
        var away=staffing.unavailable(tenant,context.now);
        var project=context.project;
        var roster=project==null?Set.<String>of():new HashSet<>(project.memberIds());
        var units=TeamDirectory.descendants(context.data.units(),clean(goal.unitId));
        return context.data.members().stream().filter(m->eligible.contains(m.username())
                && !m.username().equals(context.scope.actor()) && !away.contains(m.username())
                && (project!=null ? roster.contains(m.username()) || project.owner().equals(m.username()) :
                    units.contains(m.unitId()) || m.teamIds().stream().anyMatch(units::contains))).toList();
    }

    // Route routine acceptance to the project owner or direct unit manager where possible.
    // The person dispatching can always retain review, and sees the proposed reviewer before confirming.
    private List<String> reviewers(Context c,Goal g,List<TeamDirectory.Member> people) {
        var result=new LinkedHashSet<String>();
        String actor=c.scope.actor();
        if (c.project!=null && people.stream().anyMatch(m->m.username().equals(c.project.owner())))
            result.add(c.project.owner());
        people.stream().filter(m->m.role().equals("MANAGER") && m.unitId().equals(clean(g.unitId)))
                .map(TeamDirectory.Member::username).forEach(result::add);
        result.add(actor);
        return List.copyOf(result);
    }

    private Map<String,Window> windows(String tenant) {
        var values=new HashMap<String,Window>();
        db.query("select username,starts_at,ends_at from team_availability where tenant_id=? and state<>'AVAILABLE'",
                r->{ values.put(r.getString(1),new Window(r.getTimestamp(2).toInstant(),r.getTimestamp(3).toInstant())); },tenant);
        return values;
    }

    // Do not load the entire organization during a slow model call. Rebuild the candidate pool afterwards.
    private void stillAuthorized(String tenant,Goal g) {
        var scope=directory.scope(tenant);
        scope.requireManage(g.unitId,g.projectId);
        if (!clean(g.methodId).isEmpty() && db.queryForList("""
                select 1 from team_playbook where tenant_id=? and id=? and project_id=?
                    and state='PUBLISHED' and expires_at>current_timestamp
                """,tenant,g.methodId,g.projectId).isEmpty()) throw TeamDirectory.denied();
    }

    @PostMapping("/propose")
    public Proposal propose(@PathVariable String tenant,@RequestBody Request request) {
        var g=request.goal;
        var ctx=context(tenant,g);
        var milestones=ctx.project!=null && clean(g.goal).equals(clean(ctx.project.goal())) && ctx.method==null ?
                ctx.project.milestones().stream().filter(m->!m.completed() && m.dueAt()!=null && m.dueAt().isAfter(ctx.now)
                        && !m.dueAt().isAfter(g.dueAt)).sorted(Comparator.comparing(TeamDirectory.Milestone::dueAt)).toList()
                :List.<TeamDirectory.Milestone>of();
        var work=request.useModel ? model.plan(tenant,g.goal,ctx.method,()->stillAuthorized(tenant,g)) : local(g.goal,ctx.method,milestones);
        var fresh=request.useModel?context(tenant,g):ctx;
        var all=people(fresh,g);
        var reviews=reviewers(fresh,g,all);
        var windows=windows(tenant);
        var preferred=reviews.size()==2 || fresh.project!=null && reviews.getFirst().equals(fresh.project.owner())
                ? reviews.getFirst() : fresh.scope.actor();
        var available=all.stream().filter(m->!m.username().equals(preferred)).toList();
        var pool=new Pool(available.isEmpty()?all:available,query.loads(fresh.scope),query.experience(fresh.scope,g.unitId,g.projectId),
                query.bookings(fresh.scope,fresh.now.minus(Duration.ofDays(1)),g.dueAt.plus(Duration.ofDays(1))),windows,zone);
        var steps=arrange(pool,work,fresh.now,g.dueAt,request.useModel?List.of():milestones);
        var suggested=steps.stream().anyMatch(s->preferred.equals(s.owner()) ||
                windows.containsKey(preferred) && windows.get(preferred).contains(s.dueAt()))
                ? fresh.scope.actor():preferred;
        var candidates=all.stream().map(m->new Person(m.username(),m.displayName(),
                pool.loads().getOrDefault(m.username(),0L))).toList();
        var alerts=new ArrayList<String>();
        if (candidates.isEmpty()) alerts.add("当前范围没有可分派成员。请先添加成员或检查忙闲安排。");
        if (steps.stream().anyMatch(s->s.reason().contains("同日到期"))) alerts.add("有成员同一天需要交付多项工作，请核对人选和期限。");
        var existing=db.queryForList("""
                select title from team_task where tenant_id=? and unit_id=? and project_id=?
                  and status not in ('DRAFT','PENDING_CONFIRMATION','ACCEPTED','CANCELLED')
                order by updated_at desc,id limit 500
                """,String.class,tenant,clean(g.unitId),clean(g.projectId));
        existing.stream().filter(v->similarity(g.goal,v)>.65 || steps.stream().anyMatch(s->similarity(s.title(),v)>.7))
                .limit(3).forEach(v->alerts.add("核对是否重复 · "+v));
        return new Proposal(steps,candidates,fresh.choices,request.useModel?"模型建议":ctx.method!=null?"项目方法":
                milestones.isEmpty()?"本地规划规则":"项目里程碑",alerts,reviews,suggested);
    }

    @PostMapping("/dispatch")
    @Transactional
    public Created dispatch(@PathVariable String tenant,@RequestBody Dispatch input) {
        if (!input.confirmed || input.steps==null || input.steps.isEmpty() || input.steps.size()>MAX || input.goal==null)
            throw new IllegalArgumentException("请核对并确认 1 到 8 项工作");
        var g=input.goal;
        String project=clean(g.projectId),unit=clean(g.unitId);
        directory.scope(tenant).requireManage(unit,project);
        var prior=events.begin(tenant,input.requestId,input);
        directory.scope(tenant).requireManage(unit,project);
        if (prior!=null) return new Created(prior,db.queryForList("""
                select task_id from team_execution_item where tenant_id=? and plan_id=? order by step_no
                """,String.class,tenant,prior));
        var c=context(tenant,g);
        var people=people(c,g);
        var members=people.stream().map(TeamDirectory.Member::username).toList();
        var reviewer=clean(input.reviewer).isEmpty()?c.scope.actor():input.reviewer;
        if (!reviewers(c,g,people).contains(reviewer)) throw TeamDirectory.denied();
        if (!db.queryForList("""
                select 1 from team_execution e join team_execution_item i on i.tenant_id=e.tenant_id and i.plan_id=e.id
                  join team_task t on t.tenant_id=i.tenant_id and t.id=i.task_id
                where e.tenant_id=? and e.unit_id=? and e.project_id=? and e.goal=?
                  and t.status not in ('ACCEPTED','CANCELLED') limit 1
                """,tenant,unit,project,clean(g.goal)).isEmpty())
            throw new IllegalStateException("相同目标已有未结计划，请在执行跟踪里核对");
        String plan=UUID.randomUUID().toString();
        boolean quantified=!clean(g.objectiveId).isEmpty();
        db.update("""
                insert into team_execution(tenant_id,id,unit_id,project_id,objective_id,objective_version,
                    goal,deadline,method_id,actor,created_at) values(?,?,?,?,?,?,?,?,?,?,?)
                """,tenant,plan,unit,project,quantified?g.objectiveId:null,quantified?g.objectiveVersion:null,
                clean(g.goal),Timestamp.from(g.dueAt),c.method==null?null:c.method.id(),c.scope.actor(),Timestamp.from(c.now));
        var created=new ArrayList<String>();
        var windows=windows(tenant);
        var titles=new HashSet<String>();
        for (var step:input.steps) {
            if (step==null || !members.contains(step.owner())) throw new IllegalStateException("负责人不在当前可用范围，请重新规划");
            validate(new Work(step.title(),step.criteria(),step.after()),created.size());
            if (!titles.add(clean(step.title()))) throw new IllegalArgumentException("同一计划的任务名称请勿重复");
            var due=step.dueAt();
            if (due==null || !due.isAfter(c.now) || due.isAfter(g.dueAt)
                    || step.after().stream().anyMatch(n->!input.steps.get(n-1).dueAt().isBefore(due)))
                throw new IllegalArgumentException("任务期限须晚于前置步骤，且在目标期限以内");
            if (windows.containsKey(step.owner()) && windows.get(step.owner()).contains(due))
                throw new IllegalStateException("第 "+(created.size()+1)+" 项负责人在截止时段不便接单，请调整人选或期限");
            if (reviewer.equals(step.owner())) throw new IllegalArgumentException("验收人不得执行同一计划的任务，请更换人选");
            if (!reviewer.equals(c.scope.actor()) && windows.containsKey(reviewer) && windows.get(reviewer).contains(due))
                throw new IllegalStateException("验收人在交付时段不便处理，请调整验收人");
            var deps=step.after().stream().map(n->created.get(n-1)).toList();
            var in=new TaskModels.Input(step.title(),"目标 · "+clean(g.goal),unit,project,null,deps,
                    step.owner(),reviewer,List.of(),"P2",due,step.criteria(),null,null,UUID.randomUUID().toString(),true,null,
                    project.isEmpty()?"manager":"project",null);
            var task=tasks.create(tenant,in).task();
            created.add(task.id);
            db.update("insert into team_execution_item(tenant_id,plan_id,task_id,step_no) values(?,?,?,?)",
                    tenant,plan,task.id,created.size());
        }
        if (c.method!=null) db.update("update team_playbook set uses=uses+1 where tenant_id=? and id=?",tenant,c.method.id());
        events.emit(tenant,input.requestId,"execution",plan,"DISPATCH",Map.of("count",created.size(),"projectId",project),List.of());
        return new Created(plan,created);
    }

    private TeamStages.Plan evidence(String tenant,Ask input) {
        var plan=stages.read(tenant,required(input.taskId,64,"任务"));
        if (plan.taskVersion()!=input.version || input.useModel && plan.version()!=input.stageVersion)
            throw new IllegalStateException("任务或阶段已更新，请重新核对");
        return plan;
    }

    @PostMapping("/assist")
    public Support assist(@PathVariable String tenant,@RequestBody Ask input) {
        var detail=tasks.detail(tenant,required(input.taskId,64,"任务"));
        var task=detail.task();
        var actor=directory.actor();
        if (task.version!=input.version || (!actor.equals(task.owner) && !actor.equals(task.reviewer)) ||
                Set.of("CANCELLED","DRAFT","PENDING_CONFIRMATION").contains(task.status)) throw TeamDirectory.denied();
        var plan=evidence(tenant,input);
        var facts="自报 "+task.progress+"% · "+(plan.version()==0?"未设阶段":"经核验 "+plan.verifiedProgress()+"%")
                +" · "+(task.status.equals("ACCEPTED")?"已验收":"未验收");
        var gaps=new ArrayList<String>();
        if (plan.version()!=0 && task.progress>plan.verifiedProgress())
            gaps.add("自报比已核验阶段高 "+(task.progress-plan.verifiedProgress())+" 个百分点，请核对依据");
        if (task.risks.contains("DEPENDENCY")) gaps.add("前置事项未验收");
        if (task.status.equals("BLOCKED")) gaps.add("存在待协调的阻塞");
        if (task.dueAt!=null && task.dueAt.isBefore(Instant.now()) && !task.status.equals("ACCEPTED")) gaps.add("已过截止时间");
        if (task.status.equals("SUBMITTED") && detail.history().stream().filter(h->h.action().equals("SUBMIT")).findFirst()
                .filter(h->h.attachment()==null && h.evidenceUrl().isEmpty()).isPresent()) gaps.add("提交未附文件或链接，请核对免附说明");
        var steps=plan.stages().stream().filter(s->s.status().equals("VERIFIED")).map(TeamStages.Stage::title).toList();
        var next=plan.stages().stream().filter(s->!s.status().equals("VERIFIED")).map(TeamStages.Stage::title)
                .findFirst().orElse("对照验收标准复核交付物与缺口");
        if (!input.useModel) return new Support(facts,String.join("。",gaps),next,"",plan.version(),"本地核对");
        var note=detail.history().stream().filter(h->Set.of("PROGRESS","SUBMIT").contains(h.action()) && !h.note().isBlank())
                .findFirst().map(TaskModels.Activity::note).orElse("");
        var advice=model.assist(tenant,List.of(task.title,task.criteria,facts+" "+String.join("、",steps),note),
                ()->evidence(tenant,input));
        gaps.add(advice.assessment());
        return new Support(facts,String.join("。",gaps),advice.next(),advice.draft(),plan.version(),"模型建议");
    }
}
