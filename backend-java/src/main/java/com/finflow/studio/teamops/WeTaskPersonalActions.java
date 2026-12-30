package com.finflow.studio.teamops;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.finflow.studio.assistant.WeTaskCrewSessions;
import com.finflow.studio.auth.ActorContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Private edits have a separate outbox. They never create project membership, team tasks or team events. */
@RestController
public class WeTaskPersonalActions {
    static final int CHUNK=384*1024;
    private static final int MAX_FILE=20*1024*1024;
    private static final Map<String,String> TYPES=com.finflow.studio.deliverable.DeliverableModels.OFFICE_TYPES;
    private static final String TABLE="team_wetask_personal_action";
    private final JdbcTemplate db;
    private final EnterprisePolicy policy;
    private final WeTaskInbox inbox;
    private final WeTaskQueue identity;
    private final WeTaskCrewSessions crews;
    private final ObjectMapper json;
    private final WeTaskAutomationGuard guard;

    WeTaskPersonalActions(JdbcTemplate db,EnterprisePolicy policy,WeTaskInbox inbox,WeTaskQueue identity,
                          WeTaskCrewSessions crews,ObjectMapper json,WeTaskAutomationGuard guard) {
        this.guard=guard;
        this.db=db;
        this.policy=policy;
        this.inbox=inbox;
        this.identity=identity;
        this.crews=crews;
        this.json=json;
    }

    public record Key(String tenantId,String projectKey,String externalId) {}
    public record Command(String tenantId,String projectKey,String externalId,
                          @JsonDeserialize(using=EnterpriseAgenda.Version.class) Long version,String action,
                          @JsonDeserialize(using=EnterpriseAgenda.HostLine.class) Integer progress,String note,
                          String requestId,@JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean confirmed,
                          String sessionId,String runId,
                          @JsonInclude(JsonInclude.Include.NON_NULL) List<WeTaskCrewSessions.Reviewed> reviewedArtifacts) {
        public Command(String tenantId,String projectKey,String externalId,Long version,String action,Integer progress,
                       String note,String requestId,Boolean confirmed,String sessionId,String runId) {
            this(tenantId,projectKey,externalId,version,action,progress,note,requestId,confirmed,sessionId,runId,null);
        }
        Key key() { return new Key(tenantId,projectKey,externalId); }
    }
    public record Status(String id,String action,String state,long version,long remoteVersion,Instant updatedAt) {}
    private record FileInfo(String name,String mediaType,int size,String sha256) {}
    private record Copy(FileInfo info,byte[] bytes) {}
    private record Fingerprint(Command command,FileInfo upload) {}
    private record Previous(Status status,String fingerprint) {}

    @ModelAttribute
    void protect(HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site")) ||
                !ActorContext.isBound() || "default".equalsIgnoreCase(ActorContext.current())) throw denied();
    }

    private String actor(Key key) {
        check(key.tenantId()!=null && key.tenantId().length()<=64 && key.projectKey()!=null &&
                !key.projectKey().isBlank() && key.projectKey().length()<=256 && key.externalId()!=null &&
                key.externalId().matches("[A-Za-z0-9_:.@/-]{1,160}"),"请核对工单编号和项目");
        if (!policy.workspace(key.tenantId())) throw denied();
        return ActorContext.current();
    }

    static String publicState(String state) {
        return state.startsWith("FILES_") ? state.substring(6) : state;
    }

    private static Previous row(ResultSet r,int index) throws SQLException {
        return new Previous(new Status(r.getString("id"),r.getString("operation"),publicState(r.getString("state")),
                r.getLong("source_version"),r.getLong("remote_version"),TaskQuery.instant(r,"updated_at")),
                r.getString("request_hash"));
    }

    private Status latest(Key key,String actor) {
        return db.query("select * from "+TABLE+"""
                 where tenant_id=? and actor=? and project_key=? and external_id=? and employee_id=?
                 order by created_at desc,id desc limit 1
                """,WeTaskPersonalActions::row,key.tenantId(),actor,key.projectKey(),key.externalId(),
                policy.weTaskEmployee(key.tenantId(),actor)).stream().findFirst().map(Previous::status)
                .orElse(new Status("","","NONE",0,0,null));
    }

    @PostMapping(value=WeTaskInbox.UI+"/status",consumes="application/json")
    @Transactional(readOnly=true)
    public Status status(@RequestBody Key key) {
        String actor=actor(key);
        identity.identity(key.tenantId(),actor);
        // The final receipt remains available to its originator after a completed item leaves the list.
        return latest(key,actor);
    }

    @PostMapping(value=WeTaskInbox.UI+"/actions",consumes="application/json")
    @Transactional
    public Status stage(@RequestBody Command command) {
        check(command.reviewedArtifacts()==null || command.reviewedArtifacts().size()<=1,"请一次核对并提交全部成果");
        return submit(command,null);
    }

    // A separate endpoint fails closed on an older Studio server that does not parse reviewedArtifacts.
    @PostMapping(value=WeTaskInbox.UI+"/actions/files",consumes="application/json")
    @Transactional
    public Status stageFiles(@RequestBody Command command) {
        check(command.reviewedArtifacts()!=null && command.reviewedArtifacts().size()>=2,"请选择本次生成的全部成果");
        return submit(command,null);
    }

    @PostMapping(value=WeTaskInbox.UI+"/actions",consumes="multipart/form-data")
    @Transactional
    public Status upload(@RequestPart("command") Command command,@RequestPart("file") MultipartFile file) {
        check("SUBMIT".equals(command.action()) && command.runId()==null && command.sessionId()==null,
                "请选择一份成果提交");
        check(file.getSize()>0 && file.getSize()<=MAX_FILE,"请提交不超过 20 MB 的非空文件");
        try {
            return submit(command,copy(file.getOriginalFilename(),file.getBytes()));
        } catch (IOException unreadable) {
            throw new IllegalArgumentException("无法读取文件，请重新选择");
        }
    }

    private static Copy copy(String name,byte[] contents) {
        check(name!=null && name.length()<=240 && name.lastIndexOf('.')>0 && !name.contains("/")
                && !name.contains("\\") && TeamEvidencePolicy.shareable(name,""),"请核对成果名称和分享范围");
        String format=name.substring(name.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
        check(TYPES.containsKey(format) && contents.length>0 && contents.length<=MAX_FILE,
                "请提交不超过 20 MB 的 PDF、DOCX、XLSX、PPTX 或 CSV 成果");
        TeamEvidencePolicy.validate(format,contents);
        try {
            String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(contents));
            return new Copy(new FileInfo(TeamEvidencePolicy.filename(name,format),TYPES.get(format),
                    contents.length,digest),contents);
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private Status submit(Command c,Copy upload) {
        return submit(c,upload,null,0);
    }

    /** Only the scheduler can exercise standing consent, and only for the two progress milestones. */
    @Transactional
    public Status progress(String job,long original,WeTaskInbox.Item item,boolean ready) {
        if (ready && !guard.readyForProgress(job,WeTaskAutomationGuard.actor()))
            throw new IllegalStateException("成果仍需本人处理，未同步自动进度。");
        int progress=Math.max(item.progress()==null?0:item.progress(),ready?80:10);
        var command=new Command(item.tenantId(),item.projectKey(),item.externalId(),item.version(),"PROGRESS",progress,
                ready?"AI 成员已生成成果，等待负责人审核。":"AI 成员已开始处理，成果将由负责人审核。",
                "auto-"+job+(ready?"-ready":"-start"),true,null,null);
        return submit(command,null,job,original);
    }

    private Status submit(Command c,Copy upload,String automation,long original) {
        String actor=actor(c.key());
        confirmed(Boolean.TRUE.equals(c.confirmed()));
        check(c.requestId()!=null && c.requestId().matches("[A-Za-z0-9._:-]{1,100}") && c.version()!=null &&
                c.version()>0 && c.version()<=WeTaskInbox.MAX_VERSION && c.action()!=null &&
                WeTaskInbox.ACTIONS.contains(c.action()),"请核对工单操作、版本和请求编号");
        if (automation==null && c.requestId().startsWith("auto-")) throw denied();
        boolean artifact=c.runId()!=null || c.sessionId()!=null;
        check(!artifact || ("SUBMIT".equals(c.action()) && upload==null && id(c.runId()) && id(c.sessionId())),
                "请从当前工单选择已核对的 AI 成果");
        if (c.reviewedArtifacts()!=null) {
            check(artifact && !c.reviewedArtifacts().isEmpty() && c.reviewedArtifacts().size()<=4 &&
                    c.reviewedArtifacts().stream().allMatch(f->f!=null && id(f.resourceId()) && f.version()>0 &&
                            f.checksum()!=null && f.checksum().matches("sha256:[0-9a-f]{64}")),"请核对成果清单及文件版本");
        }
        String note=WeTaskInbox.detail(c.note()).strip();
        check(!"BLOCK".equals(c.action()) || !note.isBlank(),"请填写阻塞原因");
        check(!"SUBMIT".equals(c.action()) || !note.isBlank() || artifact || upload!=null,"请填写成果说明或选择成果文件");
        check("PROGRESS".equals(c.action()) ? c.progress()!=null && c.progress()>=0 && c.progress()<=100
                : c.progress()==null,"进度应为 0 到 100 的整数");
        // Serialize only this user's tabs, including retries after an HTTP timeout.
        if (db.queryForList("select username from user_account where username=? and enabled=true for update",actor).isEmpty())
            throw denied();
        String tenant=c.tenantId();
        String auth=identity.identity(tenant,actor);
        String fingerprint=hash(json.writeValueAsString(new Fingerprint(c,upload==null?null:upload.info())));
        var prior=db.query("select * from "+TABLE+" where tenant_id=? and actor=? and request_id=? and employee_id=?",
                WeTaskPersonalActions::row,tenant,actor,c.requestId(),policy.weTaskEmployee(tenant,actor));
        if (!prior.isEmpty()) {
            if (!fingerprint.equals(prior.getFirst().fingerprint())) throw new IllegalStateException("请求编号已用于其他操作");
            return prior.getFirst().status();
        }
        String reviewedRun=c.reviewedArtifacts()!=null && c.reviewedArtifacts().size()>1 ? c.runId() : null;
        if (reviewedRun!=null && !db.queryForList("""
                select 1 from team_wetask_personal_action where reviewed_run_id=? and tenant_id=? and actor=?
                    and project_key=? and external_id=?
                """,reviewedRun,tenant,actor,c.projectKey(),c.externalId()).isEmpty())
            throw new IllegalStateException("本次成果已提交或正在核对，请查看原提交回执");
        var item=inbox.requireCurrent(tenant,c.projectKey(),c.externalId(),c.version());
        if (!item.actions().contains(c.action())) throw denied();
        var auto=item.automation();
        if (automation!=null) guard.requireRunning(automation,item,original);
        else if (auto!=null && Set.of("ROUTING","GATHERING","QUEUED","RUNNING").contains(auto.state()))
            throw new IllegalStateException("请先改为手动处理，避免与 AI 重复更新");
        if (automation==null && auto!=null && "REVIEW".equals(auto.state()) && "SUBMIT".equals(c.action()) &&
                (!Objects.equals(auto.sessionId(),c.sessionId()) || !Objects.equals(auto.runId(),c.runId())))
            throw new IllegalStateException("请确认本次 AI 成果，或改为手动处理后另行提交");
        Status last=latest(c.key(),actor);
        if (Set.of("QUEUED","LEASED","UNCERTAIN","VERIFYING").contains(last.state()))
            throw new IllegalStateException("上一条工单操作正在同步或核对，请勿重复提交");
        if (last.remoteVersion()>c.version() || ("CONFLICT".equals(last.state()) && last.version()>=c.version()))
            throw new IllegalStateException("请刷新 WeTask 待办并核对新版本");
        if (upload!=null && !db.queryForList("""
                select 1 from assistant_crew_delivery where owner_id=? and checksum=?
                and (bound_task=true or state not in ('CLEAR','VERIFIED')) limit 1
                """,actor,"sha256:"+upload.info().sha256()).isEmpty())
            throw new IllegalStateException("该文件为任务绑定或待核验的 AI 成果，请从原协作记录核实提交，或上传修正后的新版本。");
        var bundle=new ArrayList<Copy>();
        if (artifact) {
            var outputs=crews.artifacts(tenant,c.projectKey(),c.externalId(),c.version(),c.sessionId(),c.runId(),c.reviewedArtifacts());
            for (var output:outputs) {
                var verified=copy(output.name(),output.bytes());
                if (!verified.info().sha256().equals(output.checksum()) || !verified.info().mediaType().equals(output.mediaType()))
                    throw new IllegalStateException("成果内容已变更");
                if (outputs.size()==1) upload=verified;
                else bundle.add(verified);
            }
        }
        String id=uuid();
        Instant now=Instant.now();
        FileInfo file=upload==null?null:upload.info();
        db.update("""
            insert into team_wetask_personal_action(id,tenant_id,actor,identity_hash,employee_id,request_id,request_hash,
                project_key,external_id,source_version,operation,progress,note,file_name,media_type,size_bytes,checksum,
                state,due_at,created_at,updated_at,file_hashes,reviewed_run_id)
            values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,id,tenant,actor,auth,policy.weTaskEmployee(tenant,actor),c.requestId(),fingerprint,c.projectKey(),c.externalId(),
                c.version(),c.action(),c.progress(),note.isEmpty()?null:note,file==null?null:file.name(),
                file==null?null:file.mediaType(),file==null?null:file.size(),file==null?null:file.sha256(),
                bundle.isEmpty()?"QUEUED":"FILES_QUEUED",time(now),time(now),time(now),
                bundle.isEmpty()?null:String.join(",",bundle.stream().map(copied->copied.info().sha256()).toList()),reviewedRun);
        if (automation!=null) {
            db.update("update team_wetask_personal_action set automation_id=? where id=?",automation,id);
        } else if ("SUBMIT".equals(c.action()) && auto!=null && "REVIEW".equals(auto.state())) {
            db.update("""
                    update team_wetask_auto_job set state='SUBMITTING',submission_id=?,updated_at=?,reason='正在核对提交回执'
                    where tenant_id=? and actor=? and employee_hash=? and project_key=? and external_id=? and state='REVIEW'
                    """,id,time(now),tenant,actor,guard.employeeHash(tenant),c.projectKey(),c.externalId());
        }
        if (upload!=null) {
            var parts=new ArrayList<Object[]>();
            for (int start=0;start<file.size();start+=CHUNK)
                parts.add(new Object[]{id,start,Arrays.copyOfRange(upload.bytes(),start,Math.min(start+CHUNK,file.size()))});
            db.batchUpdate("insert into team_wetask_personal_part(job_id,part_start,content) values(?,?,?)",parts);
        }
        for (int index=0;index<bundle.size();index++) {
            var part=bundle.get(index);
            var info=part.info();
            db.update("""
                    insert into team_wetask_personal_file(job_id,file_index,file_name,media_type,size_bytes,checksum)
                    values(?,?,?,?,?,?)
                    """,id,index,info.name(),info.mediaType(),info.size(),info.sha256());
            var chunks=new ArrayList<Object[]>();
            for (int start=0;start<info.size();start+=CHUNK)
                chunks.add(new Object[]{id,index,start,Arrays.copyOfRange(part.bytes(),start,Math.min(start+CHUNK,info.size()))});
            db.batchUpdate("insert into team_wetask_personal_file_part(job_id,file_index,part_start,content) values(?,?,?,?)",chunks);
        }
        return new Status(id,c.action(),"QUEUED",c.version(),0,now);
    }

    private static boolean id(String value) {
        return value!=null && !value.isBlank() && value.length()<=64;
    }
}
