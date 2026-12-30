package com.finflow.studio.teamops;

import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TaskRules.clean;
import static com.finflow.studio.teamops.TeamOrgService.EditProject;

/** Authenticated MCP operations. No remote calls or model inference under database locks.
 * WeTask owns the project identity, title, goal and state. Studio keeps local access and planning metadata.
 */
@RestController
public class WeTaskWorkspace {
    static final String UI="/api/teamops/{tenant}/wetask-workspace";
    static final String API="/internal/teamops/{tenant}/wetask/workspace";
    private final EnterprisePolicy policy;
    private final EnterpriseProjectBindings bindings;
    private final TeamDirectory directory;
    private final TeamOrgService org;
    private final WeTaskProjects reads;
    private final TaskQuery tasks;
    private final WeTaskQueue queue;
    private final EnterpriseDelivery delivery;
    private final JdbcTemplate db;
    private final TeamEvents events;
    private final ObjectMapper json;

    WeTaskWorkspace(EnterprisePolicy policy,EnterpriseProjectBindings bindings,TeamDirectory directory,TeamOrgService org,
                    WeTaskProjects reads,TaskQuery tasks,WeTaskQueue queue,JdbcTemplate db,TeamEvents events,ObjectMapper json,
                    EnterpriseDelivery delivery) {
        this.delivery=delivery;
        this.policy=policy; this.bindings=bindings; this.directory=directory; this.org=org; this.reads=reads;
        this.tasks=tasks; this.queue=queue; this.db=db; this.events=events; this.json=json;
    }

    public record Request(String operation, String projectKey, String readId, EditProject project, String deleteName,
                          @JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean confirmed,String requestId) {}
    public record FileStatus(long version,int count,String state) {}
    public record State(String id,String operation,String target,String state,long version,FileStatus lastSubmission) {
        State(String id,String operation,String target,String state,long version) {
            this(id,operation,target,state,version,null);
        }
    }
    public record Board(boolean enabled,Map<String,String> sources,List<State> pending,Set<String> detachable) {}
    private record Row(String id,String actor,String digest,String operation,String target,String key,long version,String data,String state,String hashes,long approvedRevision) {}
    public record Claim(String leaseId,String idempotencyKey,String employeeId,String operation,String projectKey,
                        long expectedVersion,boolean verifyOnly,Object fields) {}
    public record Fields(String name,String goal,String status) {}
    public record Receipt(String leaseId,String outcome,String verifiedEmployeeId,String projectKey,
                          String externalId,Long remoteVersion,Fields project) {}

    private static void require(boolean ok,String message) {
        if (!ok) throw new IllegalStateException(message);
    }

    @GetMapping(UI)
    public Board board(@PathVariable String tenant) {
        var scope=directory.scope(tenant);
        if (!policy.workspace(tenant)) return new Board(false,Map.of(),List.of(),Set.of());
        var sources=new HashMap<String,String>();
        db.query("""
                select project_id,remote_version,removed,detached from team_wetask_binding where tenant_id=?
                """,rs->{
            String id=rs.getString(1);
            if (scope.inProject(id)) sources.put(id,rs.getBoolean(4)?"DETACHED":rs.getBoolean(3)?"REMOVED":rs.getObject(2)==null?"LEGACY":"MANAGED");
        },tenant);
        for (var id:scope.managedProjects()) if(policy.fixedProject(tenant,id)) sources.putIfAbsent(id,"LEGACY");
        var pending=db.query("""
                select id,operation,target,state,local_version from team_wetask_work where tenant_id=?
                and actor=? and operation<>'PROGRESS' and state<>'SENT'
                and (finished_at is null or finished_at>?) order by created_at desc limit 30
                """,(r,i)->new State(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5)),
                tenant,scope.actor(),time(Instant.now().minusSeconds(3600)));
        var detachable=new HashSet<String>();
        if (scope.admin()) sources.forEach((id,state)->{
            if ("MANAGED".equals(state) && !policy.fixedProject(tenant,id)) detachable.add(id);
        });
        return new Board(true,sources,pending,detachable);
    }

    @GetMapping(UI+"/tasks/{taskId}/files-target")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Object destination(@PathVariable String tenant,@PathVariable String taskId) {
        var scope=directory.scope(tenant);
        var task=tasks.get(scope,taskId);
        if (!policy.teamFiles(tenant) || !scope.actor().equals(task.owner)) return Map.of();
        var to=queue.destination(scope,task,task.version);
        if (to==null || WeTaskQueue.pending(db,tenant,taskId)) return Map.of("pending",true);
        return to;
    }

    @GetMapping(UI+"/tasks/{taskId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public State task(@PathVariable String tenant,@PathVariable String taskId) {
        tasks.get(directory.scope(tenant),taskId);
        if (!policy.workspace(tenant)) return new State("","","","OFF",0);
        var progress=db.query("""
                select id,state,local_version from team_wetask_work where tenant_id=? and target=?
                and operation='PROGRESS' and state<>'DISCARDED' order by local_version desc limit 1
                """,(r,i)->new State(r.getString(1),"PROGRESS",taskId,r.getString(2),r.getLong(3)),tenant,taskId)
                .stream().findFirst().orElse(null);
        boolean linked=!db.queryForList("select 1 from team_connector_link where tenant_id=? and task_id=?",tenant,taskId).isEmpty();
        if (!linked) {
            var creation=delivery.creation(tenant,taskId);
            if (creation!=null) {
                boolean active=Set.of("QUEUED","LEASED").contains(creation.state());
                if (active && progress!=null && "WAIT_LINK".equals(progress.state())) return progress;
                return new State(creation.id(),"DISPATCH",taskId,active?"CREATING":"CREATE_"+creation.state(),creation.version());
            }
        }
        if (progress==null) return new State("","PROGRESS",taskId,linked?"LINKED":"UNLINKED",0);
        // Only disclose a user's own latest approved bundle. A newer progress ACK
        // must never be presented as proof that the attachments were delivered.
        var submission=db.query("""
                select local_version,file_hashes,state from team_wetask_work where tenant_id=? and target=?
                  and actor=? and file_hashes is not null order by local_version desc limit 1
                """,(r,i)->new FileStatus(r.getLong(1),r.getString(2).split(",").length,r.getString(3)),
                tenant,taskId,ActorContext.current()).stream().findFirst().orElse(null);
        return new State(progress.id(),progress.operation(),taskId,progress.state(),progress.version(),submission);
    }

    @GetMapping(UI+"/jobs/{id}")
    public State status(@PathVariable String tenant,@PathVariable String id) {
        var scope=directory.scope(tenant);
        return db.query("""
                select operation,target,state,local_version from team_wetask_work where tenant_id=? and actor=? and id=?
                """,(r,i)->new State(id,r.getString(1),r.getString(2),r.getString(3),r.getLong(4)),tenant,scope.actor(),id)
                .stream().findFirst().orElseThrow(TeamDirectory::denied);
    }

    public record Resolution(String ticket, String requestId,
            @JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean confirmed) {}
    private record Review(String job,Resolution resolution) {}

    // A revoked principal must never be impersonated. An administrator may close the hold after manual
    // upstream reconciliation. This never records success, sends a write or applies the revoked payload.
    @PostMapping(UI+"/jobs/{id}/resolve")
    @Transactional
    public Map<String,String> resolve(@PathVariable String tenant,@PathVariable String id,@RequestBody Resolution request) {
        if (!policy.workspace(tenant) || !directory.scope(tenant).admin() || !Boolean.TRUE.equals(request.confirmed()))
            throw denied();
        require(clean(request.ticket()).matches("[A-Za-z0-9_.-]{1,100}"),"请填写已核对的工单编号");
        String replay=events.begin(tenant,request.requestId(),new Review(id,request));
        if (!directory.scope(tenant).admin()) throw denied();
        if (replay==null) {
            var work=row(tenant,"id=? and state='REVIEW' for update",id);
            require(work!=null,"该请求不处于人工核对状态");
            finish(tenant,work,"CONFLICT",work.target(),work.key(),null);
            events.emit(tenant,request.requestId(),"wetask_request",id,"RECONCILE",
                    Map.of("ticket",clean(request.ticket())),List.of());
        }
        return Map.of("state","CONFLICT");
    }

    private long remote(String tenant,String target) {
        return db.query("select remote_version from team_wetask_binding where tenant_id=? and project_id=? and removed=false",
                (r,i)->r.getLong(1),tenant,target).stream().findFirst().orElse(0L);
    }

    private void unique(String tenant,String target,String key) {
        require(!key.isBlank() && key.length()<=256 && key.codePoints().noneMatch(c->Character.isWhitespace(c)
                || Character.isISOControl(c) || Character.getType(c)==Character.FORMAT),"WeTask 项目编号无效");
        if (policy.fixedProject(tenant,target)) require(policy.projectKey(tenant,target).equals(key),"项目映射已被管理员固定");
        else require(!policy.reserved(tenant,key),"项目编号已被保留");
        require(db.queryForList("select 1 from team_wetask_binding where tenant_id=? and project_key=? and project_id<>?",
                tenant,key,target).isEmpty(),"此 WeTask 项目已经接入，请使用已有项目");
    }

    private void canDelete(TeamDirectory.Scope scope,EditProject edit,String name) {
        if (!scope.admin()) throw denied();
        String tenant=scope.tenant();
        var project=directory.projects(tenant,Set.of(edit.id())).stream().findFirst().orElseThrow(TeamDirectory::denied);
        require(project.name().equals(name) && project.status().equals("ARCHIVED"),"请先归档并输入完整的 WeTask 项目名称");
        requireSettled(tenant,edit.id());
    }

    private void requireSettled(String tenant,String projectId) {
        require(db.queryForList("""
                select 1 from team_task where tenant_id=? and project_id=? and status not in ('ACCEPTED','CANCELLED') limit 1
                """,tenant,projectId).isEmpty(),"请先处理项目下的任务");
        require(db.queryForList("""
                select 1 from team_connector_job j join team_task t on t.tenant_id=j.tenant_id and t.id=j.object_id
                where t.tenant_id=? and t.project_id=? and j.provider='wetask'
                and j.state in ('QUEUED','LEASED','UNCERTAIN') limit 1
                """,tenant,projectId).isEmpty(),"请先核对未完成的派单");
        require(db.queryForList("""
                select 1 from team_wetask_work w join team_task t on t.tenant_id=w.tenant_id and t.id=w.target
                where t.tenant_id=? and t.project_id=? and w.state in ('WAIT_LINK','QUEUED','UNCERTAIN','LEASED','VERIFYING','REVIEW') limit 1
                """,tenant,projectId).isEmpty(),"请先核对未完成的同步");
    }

    public record Detach(String projectId,long version,String name,String requestId,
            @JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean confirmed) {}

    /** Local only. Retain the mapping as an inactive reservation to protect the history
     * from being reused with a different upstream project. Never enqueue DELETE or UPDATE. */
    @PostMapping(UI+"/detach")
    @Transactional
    public Map<String,String> detach(@PathVariable String tenant,@RequestBody Detach request) {
        if (!policy.workspace(tenant) || !Boolean.TRUE.equals(request.confirmed())) throw denied();
        String id=clean(request.projectId());
        String replay=events.begin(tenant,request.requestId(),request);
        var scope=directory.scope(tenant);
        if (!scope.admin() || !scope.inProject(id) || policy.fixedProject(tenant,id)) throw denied();
        if (replay==null) {
            String key=bindings.projectKey(tenant,id);
            require(!key.isBlank() && remote(tenant,id)>0,"请核对当前 WeTask 连接");
            requireSettled(tenant,id);
            require(db.queryForList("""
                    select 1 from team_wetask_work where tenant_id=? and (target=? or project_key=?)
                      and state in ('WAIT_LINK','QUEUED','LEASED','UNCERTAIN','VERIFYING','REVIEW') limit 1
                    """,tenant,id,key).isEmpty(),"请先核对项目和任务的同步回执");
            require(db.queryForList("""
                    select 1 from team_device_binding where tenant_id=? and project_id=? and auto_enabled
                    union all select 1 from team_host_rule where tenant_id=? and project_id=? and enabled
                    """,tenant,id,tenant,id).isEmpty(),"请先暂停本项目的会议自动化和自动派单规则");
            require(db.update("""
                    update team_project set status='ARCHIVED',version=version+1
                    where tenant_id=? and id=? and version=? and name=?
                    """,tenant,id,request.version(),request.name())==1,"项目已变更或名称不一致，请刷新后核对");
            require(db.update("""
                    update team_wetask_binding set detached=true,removed=true,version=version+1
                    where tenant_id=? and project_id=? and project_key=? and not removed
                    """,tenant,id,key)==1,"项目连接已变化，请刷新");
            events.emit(tenant,request.requestId(),"wetask_binding",id,"DETACH",
                    Map.of("version",request.version()+1),List.of());
        }
        return Map.of("id",id,"state",board(tenant).sources().getOrDefault(id,"NONE"));
    }

    private long detachedVersion(String tenant,String target,String key) {
        return db.query("""
                select remote_version from team_wetask_binding
                where tenant_id=? and project_id=? and project_key=? and detached and removed
                """,(r,i)->r.getLong(1),tenant,target,key).stream().findFirst().orElse(0L);
    }

    private void requireConnectable(TeamDirectory.Scope scope,String target,String key) {
        String tenant=scope.tenant();
        if (org.managed(tenant,target)) {
            if (!scope.admin() || policy.fixedProject(tenant,target)) throw denied();
            require(detachedVersion(tenant,target,key)>0,"只可重新接入原 WeTask 项目，不能覆盖现有连接");
        } else {
            var existing=bindings.projectKey(tenant,target);
            require(existing.isEmpty() || existing.equals(key),"不能覆盖已有绑定");
        }
    }

    @PostMapping(UI+"/projects")
    @Transactional
    public State stage(@PathVariable String tenant,@RequestBody Request request) {
        if (!policy.workspace(tenant) || !Boolean.TRUE.equals(request.confirmed()) || request.project()==null) throw denied();
        String replay=events.begin(tenant,request.requestId(),request);
        if (replay!=null) return status(tenant,replay);
        var scope=directory.scope(tenant);
        var edit=request.project();
        var target=clean(edit.id());
        var op=clean(request.operation());
        var key=bindings.projectKey(tenant,target);
        if (op.equals("CREATE")) {
            require(target.isEmpty(),"新建不能指定现有项目");
        } else if (op.equals("CONNECT")) {
            key=clean(request.projectKey());
            requireConnectable(scope,target,key);
            unique(tenant,target,key);
            require(!clean(request.readId()).isEmpty(),"请从本人的 WeTask 项目中选择");
            var selection=reads.read(tenant,request.readId());
            final String selected=key;
            require(selection.items().stream().anyMatch(p->p.key().equals(selected) && p.name().equals(edit.name())),
                    "请重新读取本人 WeTask 项目");
        } else {
            require(Set.of("UPDATE","REFRESH","DELETE").contains(op) && !target.isEmpty() && !key.isEmpty(),
                    "请先从 WeTask 接入现有项目");
            if (!op.equals("REFRESH")) require(remote(tenant,target)>0,"请先刷新 WeTask 项目");
            if (op.equals("DELETE")) canDelete(scope,edit,request.deleteName());
        }
        org.prepareProject(tenant,edit,false);
        require(db.queryForList("""
                select 1 from team_wetask_work where tenant_id=? and operation<>'PROGRESS'
                  and state in ('QUEUED','LEASED','UNCERTAIN','VERIFYING','REVIEW')
                  and (target<>'' and target=? or project_key<>'' and project_key=? or target='' and actor=? and ?='')
                """,tenant,target,key,scope.actor(),target).isEmpty(),"已有项目变更等待 WeTask 核对");
        String id=queue.insert(scope,op,target,key,edit.version(),request);
        events.emit(tenant,request.requestId(),"wetask_request",id,op,Map.of("version",edit.version()),List.of());
        return status(tenant,id);
    }

    private void authorize(String tenant,String token) {
        policy.authorize(tenant,"wetask",token);
        if (!policy.workspace(tenant)) throw denied();
        if (db.queryForList("select id from team_tenant where id=? for update",tenant).isEmpty()) throw denied();
    }

    private Row row(String tenant,String condition,Object arg) {
        return db.query("select * from team_wetask_work where tenant_id=? and "+condition,(r,i)->
                new Row(r.getString("id"),r.getString("actor"),r.getString("identity_hash"),r.getString("operation"),
                        r.getString("target"),r.getString("project_key"),r.getLong("local_version"),
                        r.getString("payload"),r.getString("state"),r.getString("file_hashes"),r.getLong("approved_revision")),tenant,arg).stream().findFirst().orElse(null);
    }

    @ModelAttribute
    void protect(jakarta.servlet.http.HttpServletRequest request,jakarta.servlet.http.HttpServletResponse response) {
        reads.protect(request,response);
    }

    private static final String DUE="""
            (state='QUEUED' or (state in ('LEASED','VERIFYING','UNCERTAIN') and lease_until<=?))
            and not exists (select 1 from team_wetask_work prior
                where prior.tenant_id=team_wetask_work.tenant_id and prior.target=team_wetask_work.target
                and prior.local_version<team_wetask_work.local_version and prior.operation='PROGRESS'
                and prior.state in ('WAIT_LINK','QUEUED','LEASED','VERIFYING','UNCERTAIN','REVIEW'))
            order by created_at,local_version,id limit 1
            """;

    private Object check(String tenant,Row row) {
        var scope=directory.scope(tenant);
        if (!queue.identity(tenant,row.actor()).equals(row.digest())) throw denied();
        if (row.operation().equals("PROGRESS")) {
            var t=tasks.get(scope,row.target());
            var p=json.readValue(row.data(),WeTaskQueue.Progress.class);
            directory.requireMember(tenant,t.owner,t.unitId,t.projectId);
            boolean collaborator=p.action().equals("PROGRESS") && t.collaborators.contains(scope.actor())
                    && directory.eligible(tenant,scope.actor(),t.unitId,t.projectId);
            if (!(collaborator || t.owner.equals(scope.actor()) || t.reviewer.equals(scope.actor()) || scope.manages(t.unitId,t.projectId))
                    || !policy.weTaskEmployee(tenant,t.owner).equals(p.employeeId())
                    || !bindings.projectKey(tenant,t.projectId).equals(row.key()) || row.key().isEmpty()
                    || db.queryForList("""
                        select 1 from team_connector_link where tenant_id=? and task_id=? and external_id=?
                        and project_key=? and employee_id=?
                        """,tenant,row.target(),p.externalId(),row.key(),p.employeeId()).isEmpty()) throw denied();
            if (row.hashes()!=null && (!policy.teamFiles(tenant) || !"SUBMIT".equals(p.action())
                    || !scope.actor().equals(t.owner) || row.approvedRevision()<1)) throw denied();
            return p;
        }
        var req=json.readValue(row.data(),Request.class);
        var edit=req.project();
        var valid=org.prepareProject(tenant,edit,false);
        if (!row.operation().equals("CREATE")) {
            unique(tenant,row.target(),row.key());
            if (!row.operation().equals("CONNECT") && !row.key().equals(bindings.projectKey(tenant,row.target())))
                throw denied();
        }
        if (row.operation().equals("CONNECT")) requireConnectable(scope,row.target(),row.key());
        if (row.operation().equals("DELETE")) canDelete(scope,edit,req.deleteName());
        return switch (row.operation()) {
            case "CREATE","UPDATE" -> new Fields(valid.name(),valid.goal(),valid.status());
            default -> Map.of();
        };
    }

    private void finish(String tenant,Row row,String state,String target,String key,Long revision) {
        db.update("""
            update team_wetask_work set state=?,target=?,project_key=?,remote_version=?,finished_at=current_timestamp,
            lease_id=null,lease_until=null,payload='{}' where tenant_id=? and id=?
            """,state,target,key,revision,tenant,row.id());
    }

    private long revision(String tenant,Row row) {
        return row.operation().equals("PROGRESS") ? WeTaskQueue.version(db,tenant,row.target()) : remote(tenant,row.target());
    }

    @Transactional
    @PostMapping(API+"/claim")
    public Object claim(@PathVariable String tenant,@RequestHeader(value="Authorization",required=false) String auth) {
        return claim(tenant,auth,false);
    }

    @Transactional
    @PostMapping(API+"/files-claim")
    public Object claimFiles(@PathVariable String tenant,@RequestHeader(value="Authorization",required=false) String auth) {
        return claim(tenant,auth,true);
    }

    private Object claim(String tenant,String auth,boolean files) {
        policy.authorize(tenant,"wetask",auth);
        if (!policy.workspace(tenant) || (files && !policy.teamFiles(tenant))) throw denied();
        var now=Instant.now();
        String ready=(files?"file_hashes is not null and ":"file_hashes is null and ")+DUE;
        if (row(tenant,ready,time(now))==null) return Map.of();
        authorize(tenant,auth);
        var row=row(tenant,ready+" for update",time(now));
        if (row==null) return Map.of();
        boolean verify=!row.state().equals("QUEUED");
        try (var ignored=ActorContext.bind(row.actor())) {
            var fields=check(tenant,row);
            String lease=uuid();
            if (files && !verify && (revision(tenant,row)!=row.approvedRevision() ||
                    !currentSubmission(tenant,row))) {
                finish(tenant,row,"CONFLICT",row.target(),row.key(),null);
                return Map.of();
            }
            db.update("""
                update team_wetask_work set state=?,lease_id=?,lease_until=? where tenant_id=? and id=?
                """,verify?"VERIFYING":"LEASED",lease,time(now.plusSeconds(files?300:90)),tenant,row.id());
            if (files) {
                var p=(WeTaskQueue.Progress)fields;
                var hashes=List.of(row.hashes().split(","));
                var manifest=verify?null:queue.manifest(tenant,row.target(),row.version());
                if (!verify && !manifest.stream().map(WeTaskPersonalBridge.Attachment::sha256).toList().equals(hashes))
                    throw denied();
                return new WeTaskPersonalBridge.FilesClaim(lease,verify,row.id(),p.employeeId(),row.key(),p.externalId(),
                        row.approvedRevision(),"SUBMIT",null,manifest,hashes);
            }
            return new Claim(lease,row.id(),policy.weTaskEmployee(tenant,row.actor()),row.operation(),row.key(),
                    revision(tenant,row),verify,verify?Map.of():fields);
        } catch (com.finflow.studio.auth.AccessDeniedException | IllegalArgumentException | IllegalStateException e) {
            if (verify) {
                // A revoked session cannot prove that an in-flight write did not happen.
                db.update("update team_wetask_work set state='REVIEW',lease_id=null,lease_until=null where tenant_id=? and id=?",
                        tenant,row.id());
            } else finish(tenant,row,"REVOKED",row.target(),row.key(),null);
            return Map.of();
        }
    }

    private boolean currentSubmission(String tenant,Row row) {
        // An immediate acceptance confirms that exact submission. The subsequent
        // ACCEPT progress is queued behind this file bundle. A return, reassignment
        // or later submission must never release the old attachments.
        return !db.queryForList("""
                select 1 from team_task t where tenant_id=? and id=? and owner=? and
                    ((version=? and status='SUBMITTED') or
                     (version=? and status='ACCEPTED' and exists (
                        select 1 from team_activity a where a.tenant_id=t.tenant_id and a.task_id=t.id
                         and a.version=t.version and a.action='ACCEPT' and a.from_status='SUBMITTED')))
                """,tenant,row.target(),row.actor(),row.version(),row.version()+1).isEmpty();
    }

    @Transactional
    @PostMapping(API+"/files-read")
    public WeTaskPersonalBridge.FilesPart readFiles(@PathVariable String tenant,
            @RequestHeader(value="Authorization",required=false) String auth,
            @RequestBody WeTaskPersonalBridge.FilesRead read) {
        policy.authorize(tenant,"wetask",auth);
        if (!policy.teamFiles(tenant) || read.fileIndex()==null || read.offset()==null) throw denied();
        int i=read.fileIndex(),offset=read.offset(),chunk=WeTaskPersonalActions.CHUNK;
        var row=row(tenant,"lease_id=? and file_hashes is not null and state='LEASED' and lease_until>current_timestamp for update",
                read.leaseId());
        if (row==null || i<0 || i>=row.hashes().split(",").length || offset<0 || offset>=10485760 || offset%chunk!=0)
            throw denied();
        try (var ignored=ActorContext.bind(row.actor())) {
            check(tenant,row);
            if (!currentSubmission(tenant,row) || revision(tenant,row)!=row.approvedRevision()) throw denied();
            var args=new ArrayList<Object>(List.of(offset+1,chunk,tenant,row.target(),row.version()));
            if (i>0) args.add(i);
            byte[] bytes=db.queryForObject("select substring(content,?,?) from "+
                    (i==0?"team_output_evidence":"team_output_evidence_file")+
                    " where tenant_id=? and task_id=? and version=?"+(i==0?"":" and file_index=?"),byte[].class,args.toArray());
            if (bytes==null || bytes.length==0) throw denied();
            return new WeTaskPersonalBridge.FilesPart(i,offset,Base64.getEncoder().encodeToString(bytes));
        }
    }

    @Transactional
    @PostMapping(API+"/files-receipt")
    public Map<String,String> filesReceipt(@PathVariable String tenant,
            @RequestHeader(value="Authorization",required=false) String auth,
            @RequestBody WeTaskPersonalBridge.FilesReceipt receipt) {
        if (!policy.teamFiles(tenant)) throw denied();
        return complete(tenant,auth,new Receipt(receipt.leaseId(),receipt.outcome(),receipt.verifiedEmployeeId(),
                receipt.projectKey(),receipt.externalId(),receipt.remoteVersion(),null),true,receipt.attachmentSha256());
    }

    private String projectReceipt(String tenant,Row row,Receipt receipt) {
        String key=receipt.projectKey();
        unique(tenant,row.target(),key);
        var e=json.readValue(row.data(),Request.class).project();
        boolean removed=row.operation().equals("DELETE");
        var f=receipt.project();
        long detached=row.operation().equals("CONNECT") ? detachedVersion(tenant,row.target(),key) : 0;
        require(receipt.remoteVersion()>=detached,"WeTask 项目版本早于解除时的版本，请重新核对");
        if (removed || row.operation().equals("REFRESH") || detached>0) {
            // A read or delete must never double as a roster or ownership change.
            var p=directory.projects(tenant,Set.of(row.target())).getFirst();
            e=new EditProject(p.id(),p.name(),p.unitId(),p.owner(),p.goal(),p.status(),p.memberIds(),
                    p.startAt(),p.dueAt(),p.milestones(),p.plannedProgress(),p.version(),"",true);
            if (removed) f=new Fields(p.name(),p.goal(),"ARCHIVED");
        }
        require(f!=null && !clean(f.name()).isEmpty() && f.goal()!=null && !clean(f.status()).isEmpty(),"缺少 WeTask 项目详情");
        var saved=org.project(tenant,new EditProject(e.id(),f.name(),e.unitId(),e.owner(),f.goal(),f.status(),
                e.memberIds(),e.startAt(),e.dueAt(),e.milestones(),e.plannedProgress(),e.version(),
                "wetask:"+row.id(),true,e.plan()));
        int n=db.update("""
                update team_wetask_binding set project_key=?,version=version+1,remote_version=?,removed=?,detached=false
                where tenant_id=? and project_id=?
                """,key,receipt.remoteVersion(),removed,tenant,saved.id());
        if (n==0) db.update("""
                insert into team_wetask_binding(tenant_id,project_id,project_key,version,remote_version,removed)
                values(?,?,?,1,?,?)
                """,tenant,saved.id(),key,receipt.remoteVersion(),removed);
        return saved.id();
    }

    @Transactional
    @PostMapping(API+"/receipt")
    public Map<String,String> receipt(@PathVariable String tenant,
            @RequestHeader(value="Authorization",required=false) String auth,@RequestBody Receipt receipt) {
        return complete(tenant,auth,receipt,false,null);
    }

    private Map<String,String> complete(String tenant,String auth,Receipt receipt,boolean files,List<String> hashes) {
        authorize(tenant,auth);
        var row=row(tenant,"lease_id=? and state in ('LEASED','VERIFYING') and lease_until>current_timestamp for update",
                receipt.leaseId());
        if (row==null || files!=(row.hashes()!=null)) throw denied();
        String outcome=clean(receipt.outcome());
        if (files && outcome.equals("REVOKED")) {
            finish(tenant,row,outcome,row.target(),row.key(),null);
            return Map.of("state",outcome);
        }
        if (files && outcome.equals("SENT"))
            require(List.of(row.hashes().split(",")).equals(hashes),"请核对上游所有附件及顺序");
        require(Set.of("SENT","FAILED","UNCERTAIN","CONFLICT").contains(outcome),"WeTask 回执无效");
        if (outcome.equals("UNCERTAIN")) {
            db.update("""
                    update team_wetask_work set state='UNCERTAIN',lease_id=null,lease_until=? where tenant_id=? and id=?
                    """,time(Instant.now().plusSeconds(30)),tenant,row.id());
        } else if (outcome.equals("SENT")) {
            try (var ignored=ActorContext.bind(row.actor())) {
                var fields=check(tenant,row);
                if (!policy.weTaskEmployee(tenant,row.actor()).equals(receipt.verifiedEmployeeId())) throw denied();
                require(row.operation().equals("CREATE") || row.key().equals(receipt.projectKey()),"WeTask 项目不一致");
                long base=revision(tenant,row);
                require(receipt.remoteVersion()!=null && receipt.remoteVersion()>0 &&
                        (receipt.remoteVersion()>base || (row.operation().equals("REFRESH") && receipt.remoteVersion()==base)),
                        "WeTask 版本未确认");
                String target=row.target();
                if (fields instanceof WeTaskQueue.Progress progress) {
                    require(progress.externalId().equals(receipt.externalId()),"WeTask 任务不一致");
                } else {
                    require(receipt.projectKey()!=null,"缺少 WeTask 项目编号");
                    target=projectReceipt(tenant,row,receipt);
                }
                finish(tenant,row,outcome,target,receipt.projectKey(),receipt.remoteVersion());
            }
        } else finish(tenant,row,outcome,row.target(),row.key(),null);
        return Map.of("state",outcome);
    }
}
