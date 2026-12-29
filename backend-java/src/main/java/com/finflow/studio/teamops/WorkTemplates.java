package com.finflow.studio.teamops;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TaskRules.*;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Reusable instructions are inert text. They never carry a chat, file, tool grant or approval. */
@RestController
@RequestMapping(value="/api/teamops/my-workflows",consumes="application/json")
public class WorkTemplates {
    record Query(String actor,String tenant,String projectId,String view,String term,int page,String editionId) {}
    record Project(String id,String name,boolean manager) {}
    record Draft(String id,String title,String instructions,int version,String projectId,Integer fromVersion) {}
    record Edition(String id,String title,String instructions,int version,String projectId,String state,
                   String author,String reviewer,String feedback,long uses,long forks,Instant createdAt) {}
    record Page(String actor,String tenant,List<TeamDirectory.Tenant> organizations,List<Project> projects,
                List<Draft> drafts,List<Edition> items,boolean more,long pending) {}
    record Personal(String actor,String requestId,String action,String id,int version,String title,String instructions,
                    @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed) {}
    record Action(String actor,String requestId,String tenant,String projectId,String action,String id,int version,
                  String reason,@JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed) {}
    record Result(String id,String instructions) {}
    private static final int PAGE=12;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final JdbcClient db;
    public WorkTemplates(TeamDirectory directory,TeamEvents events,JdbcClient db) {
        this.directory=directory; this.events=events; this.db=db;
    }
    private static <T> ResponseEntity<T> response(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }
    private static IllegalStateException stale() {
        return new IllegalStateException("版本或处理状态已变化，请刷新后重新核对。");
    }
    private static final String PRIVATE="""
            select d.id,d.title,d.instructions,d.version,e.project_id,e.version as from_version
            from team_flow_draft d left join team_flow_edition e on d.origin=e.id
            where d.username=:actor and d.deleted=false
            """;
    private static final String EDITIONS="""
            select id,title,instructions,version,project_id,state,author,reviewer,feedback,uses,forks,created_at
            from team_flow_edition where tenant_id=:tenant
            """;

    // Only private originals span organizations. Forks stay bound to their source project.
    private String origins(TeamDirectory.Scope scope,Map<String,Object> args) {
        if (scope==null || scope.visibleProjects().isEmpty()) return " and d.origin is null";
        args.put("visible",scope.visibleProjects());
        args.put("tenant",scope.tenant());
        return " and (d.origin is null or (e.tenant_id=:tenant and e.project_id in (:visible)"
                +" and e.state in ('PUBLISHED','SUPERSEDED')))";
    }

    @PostMapping("/list")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public ResponseEntity<Page> list(@RequestBody Query q) {
        var actor=directory.actor();
        if (!actor.equals(q.actor())) throw denied();
        if (q.page()<1 || q.page()>100000) throw new IllegalArgumentException("页码无效");
        var organizations=directory.tenants();
        var tenant=clean(q.tenant());
        if (tenant.isEmpty() && !organizations.isEmpty()) tenant=organizations.getFirst().id();
        var scope=tenant.isEmpty()?null:directory.scope(tenant);
        List<Project> projects=List.of();
        long pending=0;
        if (scope!=null && !scope.visibleProjects().isEmpty()) {
            projects=db.sql("select id,name from team_project where tenant_id=:tenant and id in (:ids) order by name,id")
                    .param("tenant",tenant).param("ids",scope.visibleProjects())
                    .query((r,i)->new Project(r.getString(1),r.getString(2),scope.managedProjects().contains(r.getString(1)))).list();
            if (!scope.managedProjects().isEmpty()) pending=db.sql("""
                    select count(*) from team_flow_edition where tenant_id=:tenant and project_id in (:ids)
                    and state='PENDING' and author<>:actor
                    """).param("tenant",tenant).param("ids",scope.managedProjects()).param("actor",actor).query(Long.class).single();
        }
        var args=new HashMap<String,Object>();
        args.put("actor",actor);
        args.put("offset",(q.page()-1)*PAGE);
        args.put("limit",PAGE+1);
        var term=text(q.term(),100,"关键词").toLowerCase(Locale.ROOT);
        args.put("q",term);
        String filter=term.isEmpty()?"":" and position(:q in lower(title || ' ' || instructions))>0";
        if ("MINE".equals(q.view())) {
            var mine=db.sql(PRIVATE+origins(scope,args)
                    +(term.isEmpty()?"":" and position(:q in lower(d.title || ' ' || d.instructions))>0")
                    +" order by d.updated_at desc,d.id limit :limit offset :offset")
                    .params(args).query(Draft.class).list();
            return response(new Page(actor,tenant,organizations,projects,mine.stream().limit(PAGE).toList(),List.of(),
                    mine.size()>PAGE,pending));
        }
        if (scope==null) throw denied();
        var ids=new HashSet<>(scope.visibleProjects());
        if (!clean(q.projectId()).isEmpty()) {
            if (!scope.inProject(q.projectId())) throw denied();
            ids.retainAll(Set.of(q.projectId()));
        }
        String condition=switch (clean(q.view())) {
            case "LIBRARY" -> " and state='PUBLISHED'";
            case "REVIEW" -> {
                ids.retainAll(scope.managedProjects());
                yield " and state='PENDING' and author<>:actor";
            }
            case "HISTORY" -> {
                if (scope.managedProjects().isEmpty()) yield " and author=:actor";
                args.put("managed",scope.managedProjects());
                yield " and (author=:actor or project_id in (:managed))";
            }
            default -> throw new IllegalArgumentException("请选择流程范围");
        };
        args.put("tenant",tenant);
        args.put("ids",ids);
        if (!clean(q.editionId()).isEmpty()) {
            args.put("edition",required(q.editionId(),36,"版本编号"));
            condition+=" and id=:edition";
        }
        var entries=ids.isEmpty()?List.<Edition>of():db.sql(EDITIONS+" and project_id in (:ids)"+condition+filter
                +" order by created_at desc,id limit :limit offset :offset").params(args).query(Edition.class).list();
        return response(new Page(actor,tenant,organizations,projects,List.of(),entries.stream().limit(PAGE).toList(),
                entries.size()>PAGE,pending));
    }

    private Draft own(String actor,String id) {
        var row=db.sql("""
                select d.id,d.title,d.instructions,d.version,e.project_id,e.version as from_version
                from team_flow_draft d left join team_flow_edition e on d.origin=e.id
                where d.id=? and d.username=? and d.deleted=false
                and (d.origin is null or e.state in ('PUBLISHED','SUPERSEDED'))
                """).params(id,actor).query(Draft.class).optional().orElseThrow(TeamDirectory::denied);
        if (row.projectId()!=null) {
            String tenant=db.sql("select e.tenant_id from team_flow_draft d join team_flow_edition e on d.origin=e.id where d.id=?")
                    .param(id).query(String.class).single();
            if (!directory.scope(tenant).inProject(row.projectId())) throw denied();
        }
        return row;
    }

    private void reserve(String actor) {
        if (db.sql("select username from user_account where username=? and enabled=true for update")
                .param(actor).query(String.class).optional().isEmpty()) throw denied();
    }
    private void insert(String id,String actor,String title,String body,String origin) {
        if (db.sql("select count(*) from team_flow_draft where username=? and deleted=false")
                .param(actor).query(Long.class).single()>=200)
            throw new IllegalStateException("个人流程已达 200 项，请先移除不再使用的流程。");
        db.sql("""
                insert into team_flow_draft(id,username,title,instructions,version,updated_at,origin)
                values(?,?,?,?,1,current_timestamp,?)
                """).params(id,actor,title,body,origin).update();
    }

    @PostMapping("/personal")
    @Transactional
    public ResponseEntity<Result> personal(@RequestBody Personal c) {
        String actor=directory.actor();
        if (!actor.equals(c.actor()) || !c.confirmed()) throw denied();
        var id=clean(c.id());
        if ("USE".equals(c.action())) {
            var saved=own(actor,id);
            if (saved.version()!=c.version()) throw stale();
            return response(new Result(id,saved.instructions()));
        }
        reserve(actor);
        if ("DELETE".equals(c.action())) {
            if (db.sql("""
                    update team_flow_draft set deleted=true,title='',instructions='',origin=null
                    where id=? and username=? and version=? and deleted=false
                    """).params(id,actor,c.version()).update()!=1) throw stale();
            return response(new Result(id,""));
        }
        if (!"SAVE".equals(c.action())) throw denied();
        String title=required(c.title(),100,"名称"), body=required(c.instructions(),12000,"流程内容");
        if (WeTaskResearch.SENSITIVE.matcher(title+" "+body).find())
            throw new IllegalArgumentException("请移除凭据、验证码或受限内容。");
        if (id.isEmpty()) {
            id=UUID.fromString(required(c.requestId(),36,"请求编号")).toString();
            if (c.version()!=0) throw stale();
            if (db.sql("select id from team_flow_draft where id=?").param(id).query(String.class).optional().isPresent()) {
                var old=own(actor,id);
                if (old.version()!=1 || !old.title().equals(title) || !old.instructions().equals(body)) throw stale();
            } else insert(id,actor,title,body,null);
        } else {
            var old=own(actor,id);
            if (old.version()!=c.version()) {
                if (old.version()!=c.version()+1 || !old.title().equals(title) || !old.instructions().equals(body)) throw stale();
            } else db.sql("""
                    update team_flow_draft set title=?,instructions=?,version=version+1,updated_at=current_timestamp
                    where id=? and username=?
                    """).params(title,body,id,actor).update();
        }
        return response(new Result(id,""));
    }

    private static void checkExtract(String value) {
        if (TeamPlaybooks.PRIVATE.matcher(value).find() || WeTaskResearch.SENSITIVE.matcher(value).find())
            throw new IllegalArgumentException("共享前请移除链接、联系方式、凭据及敏感信息。");
    }

    @Transactional
    @PostMapping("/actions")
    public ResponseEntity<Result> act(@RequestBody Action c) {
        String actor=directory.actor(), tenant=required(c.tenant(),64,"组织"), project=required(c.projectId(),64,"项目");
        if (!actor.equals(c.actor()) || !c.confirmed()) throw denied();
        var replay=events.begin(tenant,c.requestId(),c);
        var scope=directory.scope(tenant);
        if (!scope.inProject(project)) throw denied();
        String id=required(c.id(),36,"版本编号"), action=required(c.action(),12,"操作");
        boolean manager=scope.managedProjects().contains(project);
        if (replay!=null && !action.equals("USE")) return response(new Result(replay,""));
        Collection<String> recipients=List.of();
        String body="";
        if ("SUBMIT".equals(action)) {
            reserve(actor);
            var draft=own(actor,id);
            if (draft.version()!=c.version()) throw stale();
            if (draft.projectId()!=null && (!draft.projectId().equals(project) || db.sql("""
                    select 1 from team_flow_draft d join team_flow_edition e on d.origin=e.id
                    where d.id=? and e.tenant_id=? and e.project_id=?
                    """).params(id,tenant,project).query(Integer.class).optional().isEmpty())) throw denied();
            checkExtract(draft.title()+" "+draft.instructions());
            var last=db.sql("""
                    select version,state,draft_version from team_flow_edition where tenant_id=? and project_id=? and draft_id=?
                    order by version desc limit 1
                    """).params(tenant,project,id).query((r,i)->{
                if ("PENDING".equals(r.getString(2))) throw new IllegalStateException("已有一版待审核，可先在版本记录撤回。");
                if ("PUBLISHED".equals(r.getString(2)) && r.getInt(3)==draft.version())
                    throw new IllegalStateException("当前版本已发布。");
                return r.getInt(1);
            }).optional().orElse(0);
            recipients=directory.recipients(tenant,scope.projectUnits().get(project),project);
            id=UUID.randomUUID().toString();
            db.sql("""
                    insert into team_flow_edition(id,tenant_id,project_id,draft_id,draft_version,version,title,instructions,
                                                 author,state,created_at)
                    values(?,?,?,?,?,?,?,?,?,'PENDING',current_timestamp)
                    """).params(id,tenant,project,draft.id(),draft.version(),last+1,draft.title(),draft.instructions(),actor).update();
        } else {
            var edition=db.sql(EDITIONS+" and project_id=:project and id=:id").param("tenant",tenant)
                    .param("project",project).param("id",id).query(Edition.class).optional().orElseThrow(TeamDirectory::denied);
            boolean author=edition.author().equals(actor);
            if (!author && Set.of("APPROVE","RETURN","WITHDRAW").contains(action))
                recipients=db.sql("select username from team_member where tenant_id=? and username=? and enabled=true")
                        .params(tenant,edition.author()).query(String.class).list();
            if (edition.version()!=c.version()) throw stale();
            switch (action) {
                case "APPROVE","RETURN" -> {
                    if (!manager || author) throw denied();
                    if (!"PENDING".equals(edition.state())) throw stale();
                    String reason="RETURN".equals(action)?required(c.reason(),500,"退回原因"):"";
                    if (reason.isEmpty()) {
                        checkExtract(edition.title()+" "+edition.instructions());
                        db.sql("""
                                update team_flow_edition set state='SUPERSEDED'
                                where tenant_id=? and project_id=? and state='PUBLISHED'
                                and draft_id=(select draft_id from team_flow_edition where id=?)
                                """).params(tenant,project,id).update();
                    } else checkExtract(reason);
                    db.sql("update team_flow_edition set state=?,reviewer=?,reviewed_at=current_timestamp,feedback=? where id=?")
                            .params(reason.isEmpty()?"PUBLISHED":"RETURNED",actor,reason,id).update();
                }
                case "WITHDRAW" -> {
                    if (!manager && !author) throw denied();
                    if (!Set.of("PENDING","PUBLISHED").contains(edition.state())) throw stale();
                    db.sql("update team_flow_edition set state='WITHDRAWN' where id=?").param(id).update();
                }
                case "USE","FORK" -> {
                    if (!"PUBLISHED".equals(edition.state())) throw stale();
                    if (replay!=null) return response(new Result(id,edition.instructions()));
                    if (action.equals("FORK")) {
                        reserve(actor);
                        insert(UUID.randomUUID().toString(),actor,edition.title(),edition.instructions(),id);
                        db.sql("update team_flow_edition set forks=forks+1 where id=?").param(id).update();
                    } else {
                        db.sql("update team_flow_edition set uses=uses+1 where id=?").param(id).update();
                        body=edition.instructions();
                    }
                }
                default -> throw denied();
            }
        }
        events.emit(tenant,c.requestId(),"workflow",id,action,Map.of("projectId",project),recipients);
        return response(new Result(id,body));
    }
}
