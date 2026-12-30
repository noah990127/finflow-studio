package com.finflow.studio.teamops;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Pattern;

import static com.finflow.studio.teamops.TaskRules.*;
import static com.finflow.studio.teamops.TeamDirectory.*;

/** Project members may read published methods without gaining access to their source tasks. */
@RestController
@RequestMapping("/api/teamops/{tenant}/playbooks")
public class TeamPlaybooks {
    public record Content(String title, String scenario, String steps, String checks, String pitfalls) {}
    public record Item(String id, String taskId, String projectId, int version, String state, Content content,
                       String author, Instant createdAt, String reviewer, Instant reviewedAt, String feedback,
                       int validDays, Instant expiresAt, long uses,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String prefillId) {}
    public record Outcomes(long tasks, long planned, long accepted, long firstPass, long cancelled,
                           long reworked, long returns, Long averageSeconds) {}
    public record Page(List<Item> items, boolean more, Map<String,Outcomes> outcomes) {
        public Page(List<Item> items, boolean more) { this(items,more,Map.of()); }
    }
    public record Draft(String taskId, long taskVersion, String projectId, Content content, String submitted,
                        int baseVersion, Item latest, boolean canPublish) {}
    public record Submit(String requestId, String taskId, long taskVersion, int baseVersion,
                         Content content, int validDays, boolean publish, boolean confirmed) {}
    public record Action(String requestId, int version, String action, String reason, boolean confirmed) {}
    private record Operation(String id, Action command) {}

    private static final int PAGE = 12;
    private static final String FROM = """
            from team_playbook b join team_task t on t.tenant_id=b.tenant_id and t.id=b.task_id
              and t.version=b.task_version and t.project_id=b.project_id and t.status='ACCEPTED'
            where b.tenant_id=:tenant
            """;
    static final Pattern PRIVATE = Pattern.compile(
            "(?i)https?://|www[.]|[\\w.+-]+@[\\w.-]+[.]\\w+|(?<!\\d)1[3-9]\\d{9}(?!\\d)|"
            + "(?:密码|口令|密钥|令牌|password|secret|api[_-]?key|token|cookie|authorization)\\s*[:=：]|"
            + "Bearer\\s+\\S+|-----BEGIN .{0,20}PRIVATE KEY-----|机密|禁止分享");

    private final TeamDirectory directory;
    private final TaskQuery tasks;
    private final TeamEvents events;
    private final JdbcClient db;

    public TeamPlaybooks(TeamDirectory directory, TaskQuery tasks, TeamEvents events, JdbcClient db) {
        this.directory = directory;
        this.tasks = tasks;
        this.events = events;
        this.db = db;
    }

    // Source identifiers are projected only after checking TaskQuery visibility.
    private static RowMapper<Item> rows(Set<String> visible, Instant now) {
        return rows(visible,now,null);
    }

    private static RowMapper<Item> rows(Set<String> visible, Instant now, String prefillId) {
        return (r,i) -> {
            var expires = TaskQuery.instant(r,"expires_at");
            String task = r.getString("task_id"), state = r.getString("state");
            if (state.equals("PUBLISHED") && !expires.isAfter(now)) state = "EXPIRED";
            var content = new Content(r.getString("title"),r.getString("scenario"),r.getString("steps"),
                    r.getString("checks"),r.getString("pitfalls"));
            return new Item(r.getString("id"), visible.contains(task) ? task : "",r.getString("project_id"),
                    r.getInt("version"),state,content,r.getString("author"),TaskQuery.instant(r,"created_at"),
                    clean(r.getString("reviewer")),TaskQuery.instant(r,"reviewed_at"),r.getString("feedback"),
                    r.getInt("valid_days"),expires,r.getLong("uses"),prefillId);
        };
    }

    private static <T> ResponseEntity<T> privateResponse(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<Page> list(@PathVariable String tenant, @RequestParam(defaultValue="") String projectId,
            @RequestParam(defaultValue="LIBRARY") String view, @RequestParam(defaultValue="") String q,
            @RequestParam(defaultValue="1") int page) {
        var scope = directory.scope(tenant);
        if (page < 1 || page > 100_000) throw new IllegalArgumentException("页码无效");
        if (!projectId.isEmpty() && !scope.inProject(projectId)) throw denied();
        var projects = new HashSet<>(view.equals("REVIEW") ? scope.managedProjects() : scope.visibleProjects());
        if (!projectId.isEmpty()) projects.retainAll(Set.of(projectId));
        var args = new HashMap<String,Object>();
        var now = Instant.now();
        String condition = switch (view) {
            case "LIBRARY" -> {
                args.put("now",Timestamp.from(now));
                yield "b.state='PUBLISHED' and b.expires_at>:now";
            }
            case "REVIEW" -> "b.state='PENDING'";
            case "HISTORY" -> {
                args.put("actor",scope.actor());
                if (scope.managedProjects().isEmpty()) yield "b.author=:actor";
                args.put("managed",scope.managedProjects());
                yield "(b.author=:actor or b.project_id in (:managed))";
            }
            default -> throw new IllegalArgumentException("请选择方法库、待审核或版本记录");
        };
        if (projects.isEmpty()) return privateResponse(new Page(List.of(),false));
        args.put("projects",projects);
        args.put("tenant",tenant);
        args.put("offset",(page-1)*PAGE);
        args.put("limit",PAGE+1);
        String term = text(q,100,"关键词").toLowerCase(Locale.ROOT);
        if (!term.isEmpty()) {
            args.put("q",term);
            condition += " and position(:q in lower(b.title || ' ' || b.scenario || ' ' || b.steps || ' ' || b.checks || ' ' || b.pitfalls))>0";
        }
        record Match(String id, String taskId) {}
        var matches = db.sql("select b.id,b.task_id " + FROM + " and b.project_id in (:projects) and " + condition
                + " order by b.created_at desc,b.id limit :limit offset :offset")
                .params(args).query((r,i) -> new Match(r.getString(1), r.getString(2))).list();
        if (matches.isEmpty()) return privateResponse(new Page(List.of(),false));
        var pageItems = matches.stream().limit(PAGE).toList();
        var visible = tasks.visibleIds(scope,pageItems.stream().map(Match::taskId).toList());
        var items = db.sql("select * from team_playbook where tenant_id=:tenant and id in (:ids) order by created_at desc,id")
                .param("tenant",tenant).param("ids",pageItems.stream().map(Match::id).toList()).query(rows(visible,now)).list();
        return privateResponse(new Page(items,matches.size()>PAGE,outcomes(scope,items)));
    }


    /** A project guide carries approved instructions only, never the originating
     * employee's submission, reviewer notes, source task id or attachments. */
    public record Guide(String id,int version,String projectId,Instant expiresAt,Content content,boolean original) {
        String text() {
            return content.title()+" · 适用 "+content.scenario()+" 步骤 "+content.steps()+" 核对 "+content.checks()
                    +(content.pitfalls().isBlank()?"":" 风险 "+content.pitfalls());
        }
    }
    public record Guides(List<Guide> items,boolean more) {}

    @GetMapping("/for-task")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public ResponseEntity<Guides> forTask(@PathVariable String tenant,@RequestParam String taskId,
                                           @RequestParam long version) {
        var scope=directory.scope(tenant);
        var task=tasks.get(scope,taskId);
        if (task.version!=version) throw new IllegalStateException("任务已变化，请重新打开任务。");
        if (Set.of("DRAFT","PENDING_CONFIRMATION","CANCELLED","ACCEPTED").contains(task.status)) throw denied();
        return privateResponse(guides(scope,task));
    }

    // Both the task drawer and the opt-in agent preview use this ranking.
    // Explicit lineage wins. For ordinary assignments, require meaningful overlap
    // with a published title or scenario. Recency alone is not a recommendation.
    Guides guides(Scope scope,TaskModels.Task task) {
        if (task.projectId.isBlank() || !scope.inProject(task.projectId)) throw denied();
        String original;
        if ("playbook".equals(task.sourceType)) {
            original=db.sql("""
                    select aggregate_id from team_event where tenant_id=? and id=? and actor=?
                    and kind='playbook' and action='TASK'
                    """).params(scope.tenant(),task.sourceId,task.creator).query(String.class).optional().orElse("");
        } else {
            original=db.sql("""
                    select p.method_id from team_execution_item i join team_execution p
                    on p.tenant_id=i.tenant_id and p.id=i.plan_id where i.tenant_id=? and i.task_id=?
                    and p.project_id=? and p.method_id is not null
                    """).params(scope.tenant(),task.id,task.projectId).query(String.class).optional().orElse("");
        }
        var rank=new MethodMatch(task.title,task.criteria);
        record Hit(String id,int score,Instant published) {}
        var order=Comparator.comparingInt(Hit::score).thenComparing(Hit::published).thenComparing(Hit::id);
        var top=new PriorityQueue<>(order);
        String published=FROM+" and b.project_id=:project and b.state='PUBLISHED' and b.expires_at>:now"
                +" and exists (select 1 from team_project p where p.tenant_id=b.tenant_id and p.id=b.project_id and p.status='ACTIVE')";
        var args=Map.of("tenant",scope.tenant(),"project",task.projectId,"now",Timestamp.from(Instant.now()));
        // Score the compact headers across the whole project, not just the first
        // library page. Only read the full text of at most three editions.
        boolean more=false;
        try (var rows=db.sql("select b.id,b.title,b.scenario,b.reviewed_at "+published)
                .params(args).query((rs,n)->{
                    var id=rs.getString(1);
                    int score=original.equals(id)?Integer.MAX_VALUE:rank.score(rs.getString(2),rs.getString(3));
                    return new Hit(id,score,TaskQuery.instant(rs,"reviewed_at"));
                }).stream()) {
            var it=rows.iterator();
            while (it.hasNext()) {
                var hit=it.next();
                if (hit.score()==0) continue;
                top.add(hit);
                if (top.size()>3) { top.remove(); more=true; }
            }
        }
        if (top.isEmpty()) return new Guides(List.of(),false);
        var ids=top.stream().sorted(order.reversed()).map(Hit::id).toList();
        var items=db.sql("select b.id,b.version,b.expires_at,b.title,b.scenario,b.steps,b.checks,b.pitfalls "
                +published+" and b.id in (:ids)").params(args).param("ids",ids)
                .query((rs,n)->new Guide(rs.getString(1),rs.getInt(2),task.projectId,TaskQuery.instant(rs,"expires_at"),
                        new Content(rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),rs.getString(8)),
                        original.equals(rs.getString(1)))).list();
        return new Guides(items.stream().sorted(Comparator.comparingInt(g->ids.indexOf(g.id()))).toList(),more);
    }

    // Narrow agent projection. Never query personal drafts, review notes, files or source task text.
    record Reference(String kind,String id,String projectId,String project,String title,int version,String excerpt) {}
    record Knowledge(List<Reference> items,boolean more) {}

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Knowledge knowledge(String tenant,String project,String keyword) {
        return knowledge(tenant,project,keyword,1);
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Knowledge knowledge(String tenant,String project,String keyword,int page) {
        if (page<1 || page>1_000_000) throw new IllegalArgumentException("资料页码无效");
        var scope=directory.scope(tenant);
        if (!project.isEmpty() && !scope.inProject(project)) throw denied();
        if (scope.visibleProjects().isEmpty()) return new Knowledge(List.of(),false);
        var args=new HashMap<String,Object>();
        args.put("tenant",tenant);
        args.put("ids",project.isEmpty()?scope.visibleProjects():Set.of(project));
        args.put("now",Timestamp.from(Instant.now()));
        String term=text(keyword,120,"关键词").toLowerCase(Locale.ROOT);
        args.put("term",term);
        args.put("skip",(page-1L)*3);
        var flows=db.sql("""
                select b.id,b.project_id,p.name,b.title,b.version,b.instructions
                from team_flow_edition b join team_project p on p.tenant_id=b.tenant_id and p.id=b.project_id
                where b.tenant_id=:tenant and b.project_id in (:ids) and b.state='PUBLISHED'
                  and position(:term in lower(b.title || ' ' || b.instructions))>0
                order by case when position(:term in lower(b.title))>0 then 0 else 1 end,
                         b.reviewed_at desc,b.id limit 4 offset :skip
                """).params(args).query((r,i)->new Reference("standard",r.getString(1),r.getString(2),r.getString(3),
                        r.getString(4),r.getInt(5),r.getString(6))).list();
        var methods=db.sql("""
                select b.id,b.project_id,(select p.name from team_project p
                    where p.tenant_id=b.tenant_id and p.id=b.project_id),b.title,b.version,
                    b.scenario,b.steps,b.checks,b.pitfalls
                """+FROM+"""
                 and b.project_id in (:ids) and b.state='PUBLISHED' and b.expires_at>:now
                 and position(:term in lower(b.title || ' ' || b.scenario || ' ' || b.steps || ' ' || b.checks || ' ' || b.pitfalls))>0
                order by case when position(:term in lower(b.title))>0 then 0 else 1 end,
                         b.reviewed_at desc,b.id limit 4 offset :skip
                """).params(args).query((r,i)->new Reference("method",r.getString(1),r.getString(2),r.getString(3),
                        r.getString(4),r.getInt(5),"适用 "+r.getString(6)+" 步骤 "+r.getString(7)
                        +" 核对 "+r.getString(8)+" 风险 "+r.getString(9))).list();
        var result=new ArrayList<Reference>();
        for (var group:List.of(flows,methods)) for (var item:group.stream().limit(3).toList()) {
            String excerpt=item.excerpt();
            if (excerpt.length()>450) {
                int hit=term.isEmpty()?-1:excerpt.toLowerCase(Locale.ROOT).indexOf(term);
                int start=Math.max(0,Math.min(hit-120,excerpt.length()-450));
                excerpt=(start>0?"…":"")+excerpt.substring(start,start+450)+(start+450<excerpt.length()?"…":"");
            }
            result.add(new Reference(item.kind(),item.id(),item.projectId(),item.project(),item.title(),item.version(),excerpt));
        }
        return new Knowledge(result,flows.size()>3 || methods.size()>3);
    }

    // Recheck immutable references before sending a callback or releasing a completed answer.
    void verifyKnowledge(Scope scope,String project,List<TeamAgent.Evidence> evidence) {
        var flows=new HashSet<String>();
        var methods=new HashSet<String>();
        for (var section:evidence) for (var ref:section.sources()) {
            if ("standard".equals(ref.kind())) flows.add(ref.id());
            if ("method".equals(ref.kind())) methods.add(ref.id());
        }
        if (flows.isEmpty() && methods.isEmpty()) return;
        var projects=project.isEmpty()?scope.visibleProjects():Set.of(project);
        if (projects.isEmpty() || !scope.visibleProjects().containsAll(projects)) throw denied();
        if (!flows.isEmpty() && db.sql("""
                select count(*) from team_flow_edition where tenant_id=:tenant and project_id in (:projects)
                  and id in (:ids) and state='PUBLISHED'
                """).param("tenant",scope.tenant()).param("projects",projects).param("ids",flows).query(Long.class).single()!=flows.size())
            throw denied();
        if (!methods.isEmpty() && db.sql("select count(*) "+FROM+"""
                 and b.project_id in (:projects) and b.id in (:ids) and b.state='PUBLISHED' and b.expires_at>current_timestamp
                """).param("tenant",scope.tenant()).param("projects",projects).param("ids",methods).query(Long.class).single()!=methods.size())
            throw denied();
    }

    // Aggregate only the current page of managed editions. CONFIRM excludes drafts (even
    // cancelled drafts). Plans own disjoint tasks and already pin the exact method edition.
    private Map<String,Outcomes> outcomes(Scope scope,List<Item> items) {
        var result = new HashMap<String,Outcomes>();
        for (var item : items) {
            if (scope.managedProjects().contains(item.projectId()) && item.reviewedAt()!=null && !"RETURNED".equals(item.state()))
                result.put(item.id(),new Outcomes(0,0,0,0,0,0,0,null));
        }
        if (result.isEmpty()) return result;
        db.sql("""
                select method_id, count(*), sum(planned),
                  sum(case when status='ACCEPTED' then 1 else 0 end),
                  sum(case when status='ACCEPTED' and revisions=0 then 1 else 0 end),
                  sum(case when status='CANCELLED' then 1 else 0 end),
                  sum(case when revisions>0 then 1 else 0 end), sum(revisions),
                  avg(case when status='ACCEPTED' and finished>=started
                      then extract(epoch from finished)-extract(epoch from started) end)
                from (
                  select m.method_id,m.task_id,m.planned,m.status,
                    min(case when a.action='CONFIRM' then a.created_at end) as started,
                    max(case when a.action='ACCEPT' then a.created_at end) as finished,
                    sum(case when a.action='RETURN' then 1 else 0 end) as revisions
                  from (
                    select e.aggregate_id as method_id,t.tenant_id,t.id as task_id,t.status,0 as planned
                    from team_event e
                    join team_playbook b on b.tenant_id=e.tenant_id and b.id=e.aggregate_id
                    join team_task t on t.tenant_id=e.tenant_id and t.source_type='playbook' and t.source_id=e.id
                         and t.project_id=b.project_id and t.creator=e.actor
                    where e.tenant_id=:tenant and e.kind='playbook' and e.action='TASK' and e.aggregate_id in (:ids)
                    union all
                    select e.method_id,t.tenant_id,t.id,t.status,1
                    from team_execution e
                    join team_playbook b on b.tenant_id=e.tenant_id and b.id=e.method_id and e.project_id=b.project_id
                    join team_execution_item i on i.tenant_id=e.tenant_id and i.plan_id=e.id
                    join team_task t on t.tenant_id=i.tenant_id and t.id=i.task_id and t.project_id=e.project_id
                    where e.tenant_id=:tenant and e.method_id in (:ids)
                  ) m
                  join team_activity a on a.tenant_id=m.tenant_id and a.task_id=m.task_id
                       and a.action in ('CONFIRM','RETURN','ACCEPT')
                  group by m.method_id,m.task_id,m.planned,m.status
                ) deliveries where started is not null group by method_id
                """).param("tenant",scope.tenant()).param("ids",List.copyOf(result.keySet()))
                .query((rs,n) -> {
                    var average = rs.getBigDecimal(9);
                    return Map.entry(rs.getString(1),new Outcomes(rs.getLong(2),rs.getLong(3),rs.getLong(4),
                            rs.getLong(5),rs.getLong(6),rs.getLong(7),rs.getLong(8),
                            average==null ? null : Math.round(average.doubleValue())));
                }).list().forEach(entry -> result.put(entry.getKey(),entry.getValue()));
        return result;
    }

    private TaskModels.Task source(Scope scope, String id) {
        var task = tasks.get(scope,id);
        if (!task.status.equals("ACCEPTED") || !scope.inProject(task.projectId)
                || !(scope.actor().equals(task.owner) || scope.manages(task.unitId,task.projectId))) throw denied();
        return task;
    }

    private Item latest(String tenant, String task) {
        return db.sql("select b.* " + FROM + " and b.task_id=:task order by b.version desc limit 1")
                .param("tenant",tenant).param("task",task).query(rows(Set.of(task),Instant.now())).optional().orElse(null);
    }

    @GetMapping("/draft/{taskId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<Draft> draft(@PathVariable String tenant, @PathVariable String taskId) {
        var scope = directory.scope(tenant);
        var task = source(scope,taskId);
        var prior = latest(tenant,taskId);
        int baseVersion = prior == null ? 0 : prior.version();
        boolean manager = scope.manages(task.unitId,task.projectId);
        if (prior != null && !manager && !prior.author().equals(scope.actor()) && !prior.state().equals("PUBLISHED"))
            prior = null;
        // A manager reviewing someone else's submission gets no extracted text.
        String submitted = db.sql("""
                select note from team_activity where tenant_id=? and task_id=? and actor=? and action='SUBMIT'
                order by version desc limit 1
                """).params(tenant,taskId,scope.actor()).query(String.class).optional().orElse("");
        // Never copy submission text into the fields to be published.
        Content content = prior == null ? new Content(TeamIntakeRules.clip(task.title,160),task.title,"",task.criteria,"")
                : prior.content();
        // Only a project manager can see the entire delivery chain. Keep raw notes, identities and
        // files out of the draft, and never replace an author's previous edition.
        if (manager && baseVersion==0) content=retrospective(scope,task,content);
        return privateResponse(new Draft(taskId,task.version,task.projectId,content,submitted,baseVersion,prior,manager));
    }

    private Content retrospective(Scope scope,TaskModels.Task source,Content fallback) {
        record Part(String id,String goal,String title,String criteria,String state,boolean late,int revisions) {}
        var rows=db.sql("""
                select t.id,e.goal,t.title,t.criteria,t.status,t.updated_at>t.due_at as late,
                  (select count(*) from team_activity a where a.tenant_id=t.tenant_id and a.task_id=t.id
                     and a.action='RETURN') as revisions
                from team_execution_item anchor join team_execution e on e.tenant_id=anchor.tenant_id and anchor.plan_id=e.id
                  join team_execution_item i on i.tenant_id=e.tenant_id and i.plan_id=e.id
                  join team_task t on t.id=i.task_id and t.tenant_id=i.tenant_id and t.project_id=e.project_id
                where anchor.tenant_id=? and anchor.task_id=? and e.project_id=? order by i.step_no
                """).params(scope.tenant(),source.id,source.projectId).query((r,i)->new Part(r.getString(1),r.getString(2),
                r.getString(3),r.getString(4),r.getString(5),r.getBoolean(6),r.getInt(7))).list();
        if (rows.isEmpty() || !rows.getLast().id.equals(source.id) || rows.stream().anyMatch(r->!"ACCEPTED".equals(r.state)))
            return fallback;
        var steps=new StringJoiner("\n");
        var checks=new StringJoiner("\n");
        var lessons=new StringJoiner("\n");
        int index=0;
        for (var r:rows) {
            index++;
            steps.add(index+"、"+r.title);
            checks.add(index+"、"+TeamIntakeRules.clip(r.criteria,230));
            if (r.revisions>0) lessons.add("步骤 "+index+" 曾退回 "+r.revisions+" 次，可在交付前先核对验收条件。");
            if (r.late) lessons.add("步骤 "+index+" 验收晚于期限，请预留核对和修改时间。");
        }
        String goal=rows.getFirst().goal;
        var parts=List.of(goal,steps.toString(),checks.toString(),lessons.toString());
        if (parts.stream().anyMatch(s->PRIVATE.matcher(s).find())) return fallback;
        return new Content(TeamIntakeRules.clip(goal,160),goal,steps.toString(),checks.toString(),lessons.toString());
    }

    private static Content checked(Content raw) {
        if (raw == null) throw new IllegalArgumentException("请填写工作方法");
        var content = new Content(required(raw.title(),160,"方法名称"), required(raw.scenario(),500,"适用场景"),
                required(raw.steps(),4000,"操作步骤"), required(raw.checks(),2000,"验收标准"),
                text(raw.pitfalls(),1000,"注意事项"));
        for (String part : List.of(content.title(),content.scenario(),content.steps(),content.checks(),content.pitfalls()))
            if (PRIVATE.matcher(part).find())
                throw new IllegalArgumentException("检测到链接、联系方式或疑似敏感内容，请脱敏后再提交");
        return content;
    }

    private void retire(String tenant, String task) {
        db.sql("""
                update team_playbook set state='SUPERSEDED' where tenant_id=? and task_id=? and state='PUBLISHED'
                """).params(tenant,task).update();
    }

    @PostMapping
    @Transactional
    public ResponseEntity<Item> submit(@PathVariable String tenant, @RequestBody Submit request) {
        if (!request.confirmed() || request.validDays()<1 || request.validDays()>365)
            throw new IllegalArgumentException("请检查分享内容并确认 1 至 365 天的有效期");
        var content = checked(request.content());
        String prior = events.begin(tenant,request.requestId(),request);
        var scope = directory.scope(tenant);
        var task = source(scope,request.taskId());
        if (request.publish()) scope.requireManage(task.unitId,task.projectId);
        else if (!scope.actor().equals(task.owner)) throw denied();
        if (prior != null) return privateResponse(item(scope,prior));
        var last = latest(tenant,task.id);
        if (task.version!=request.taskVersion() || request.baseVersion()!=(last==null?0:last.version())
                || (last!=null && last.state().equals("PENDING")))
            throw new IllegalStateException("版本已变化或已有待审核申请，请刷新后核对");
        int version = request.baseVersion()+1;
        var now = Instant.now();
        var id = UUID.randomUUID().toString();
        boolean publish = request.publish();
        if (publish) retire(tenant,task.id);
        db.sql("""
                insert into team_playbook(tenant_id,id,task_id,task_version,project_id,version,state,
                    title,scenario,steps,checks,pitfalls,author,created_at,reviewer,reviewed_at,valid_days,expires_at)
                values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """).params(tenant,id,task.id,task.version,task.projectId,version,publish ? "PUBLISHED" : "PENDING",
                content.title(),content.scenario(),content.steps(),content.checks(),content.pitfalls(),
                scope.actor(),Timestamp.from(now),publish ? scope.actor() : null,publish ? Timestamp.from(now) : null,
                request.validDays(),publish ? Timestamp.from(now.plus(request.validDays(),ChronoUnit.DAYS)) : null).update();
        events.emit(tenant,request.requestId(),"playbook",id,publish?"PUBLISH":"SUBMIT",
                Map.of("version",version,"projectId",task.projectId),List.of());
        return privateResponse(item(scope,id));
    }

    private Item item(Scope scope, String id) {
        return item(scope,id,null);
    }

    private Item item(Scope scope, String id, String requestId) {
        String prefillId = requestId==null ? null : db.sql("""
                select id from team_event where tenant_id=? and actor=? and request_id=?
                     and kind='playbook' and aggregate_id=? and action='TASK'
                """).params(scope.tenant(),scope.actor(),requestId,id).query(String.class).single();
        String task = db.sql("select b.task_id " + FROM + " and b.id=:id").param("tenant",scope.tenant())
                .param("id",id).query(String.class).optional().orElseThrow(TeamDirectory::denied);
        var visible = tasks.visibleIds(scope,List.of(task));
        var item = db.sql("select b.* " + FROM + " and b.id=:id").param("tenant",scope.tenant())
                .param("id",id).query(rows(visible,Instant.now(),prefillId)).single();
        if (!scope.inProject(item.projectId()) || !(item.state().equals("PUBLISHED")
                || item.author().equals(scope.actor()) || scope.managedProjects().contains(item.projectId()))) throw denied();
        return item;
    }

    @PostMapping("/{id}/actions")
    @Transactional
    public ResponseEntity<Item> act(@PathVariable String tenant, @PathVariable String id, @RequestBody Action command) {
        if (!command.confirmed() || command.action()==null) throw new IllegalArgumentException("请确认操作");
        var prior = events.begin(tenant,command.requestId(),new Operation(id,command));
        var scope = directory.scope(tenant);
        var current = item(scope,id);
        var action = command.action();
        boolean reuse = action.equals("AGENT") || action.equals("TASK");
        if (!action.equals("AGENT") && !(action.equals("WITHDRAW") && current.author().equals(scope.actor())))
            scope.requireManage(scope.projectUnits().get(current.projectId()),current.projectId());
        if (reuse && !current.state().equals("PUBLISHED")) throw new IllegalStateException("方法已过期或下架，请刷新");
        String receipt = action.equals("TASK") ? command.requestId() : null;
        if (prior != null) return privateResponse(receipt==null ? current : item(scope,id,receipt));
        if (current.version()!=command.version()) throw new IllegalStateException("请核对方法版本");
        switch (action) {
            case "APPROVE", "RETURN" -> {
                if (!current.state().equals("PENDING")) throw new IllegalStateException("申请已处理");
                boolean approve = action.equals("APPROVE");
                var now = Instant.now();
                if (approve) retire(tenant,current.taskId());
                db.sql("""
                        update team_playbook set state=?,reviewer=?,reviewed_at=?,feedback=?,expires_at=?
                        where tenant_id=? and id=?
                        """).params(approve?"PUBLISHED":"RETURNED",scope.actor(),Timestamp.from(now),
                        approve?"":required(command.reason(),500,"退回原因"),
                        approve?Timestamp.from(now.plus(current.validDays(),ChronoUnit.DAYS)):null,tenant,id).update();
            }
            case "WITHDRAW" -> {
                if (!Set.of("PENDING","PUBLISHED").contains(current.state()))
                    throw new IllegalStateException("当前版本不支持撤回");
                db.sql("update team_playbook set state='WITHDRAWN' where tenant_id=? and id=?")
                        .params(tenant,id).update();
            }
            case "AGENT", "TASK" -> db.sql("update team_playbook set uses=uses+1 where tenant_id=? and id=?")
                    .params(tenant,id).update();
            default -> throw new IllegalArgumentException("不支持的操作");
        }
        events.emit(tenant,command.requestId(),"playbook",id,action,
                Map.of("version",current.version(),"projectId",current.projectId()),List.of());
        return privateResponse(item(scope,id,receipt));
    }
}
