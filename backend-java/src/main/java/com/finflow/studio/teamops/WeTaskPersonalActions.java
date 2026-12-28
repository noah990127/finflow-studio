package com.finflow.studio.teamops;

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
    private static final Map<String,String> TYPES=Map.of(
            "docx","application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "pptx","application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "csv","text/csv","pdf","application/pdf");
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
                          String sessionId,String runId) {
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

    private static Previous row(ResultSet r,int index) throws SQLException {
        return new Previous(new Status(r.getString("id"),r.getString("operation"),r.getString("state"),
                r.getLong("source_version"),r.getLong("remote_version"),TaskQuery.instant(r,"updated_at")),
                r.getString("request_hash"));
    }

    private Status latest(Key key,String actor) {
        return db.query("select * from "+TABLE+"""
                 where tenant_id=? and actor=? and project_key=? and external_id=? and employee_id=?
                 order by created_at desc,id desc limit 1
                """,WeTaskPersonalActions::row,key.tenantId(),actor,key.projectKey(),key.externalId(),
                policy.employeeId(key.tenantId(),actor)).stream().findFirst().map(Previous::status)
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
                "请提交不超过 20 MB 的 PDF、DOCX、PPTX 或 CSV 成果");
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
        int progress=Math.max(item.progress()==null?0:item.progress(),ready?80:10);
        var command=new Command(item.tenantId(),item.projectKey(),item.externalId(),item.version(),"PROGRESS",progress,
                ready?"AI 成员已生成文稿，等待负责人审核。":"AI 成员已开始处理，成果将由负责人审核。",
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
                WeTaskPersonalActions::row,tenant,actor,c.requestId(),policy.employeeId(tenant,actor));
        if (!prior.isEmpty()) {
            if (!fingerprint.equals(prior.getFirst().fingerprint())) throw new IllegalStateException("请求编号已用于其他操作");
            return prior.getFirst().status();
        }
        var item=inbox.requireCurrent(tenant,c.projectKey(),c.externalId(),c.version());
        if (!item.actions().contains(c.action())) throw denied();
        var auto=item.automation();
        if (automation!=null) guard.requireRunning(automation,item,original);
        else if (auto!=null && Set.of("ROUTING","QUEUED","RUNNING").contains(auto.state()))
            throw new IllegalStateException("请先改为手动处理，避免与 AI 重复更新");
        if (automation==null && auto!=null && "REVIEW".equals(auto.state()) && "SUBMIT".equals(c.action()) &&
                (!Objects.equals(auto.sessionId(),c.sessionId()) || !Objects.equals(auto.runId(),c.runId())))
            throw new IllegalStateException("请确认本次 AI 成果，或改为手动处理后另行提交");
        Status last=latest(c.key(),actor);
        if (Set.of("QUEUED","LEASED","UNCERTAIN","VERIFYING").contains(last.state()))
            throw new IllegalStateException("上一条工单操作正在同步或核对，请勿重复提交");
        if (last.remoteVersion()>c.version() || ("CONFLICT".equals(last.state()) && last.version()>=c.version()))
            throw new IllegalStateException("请刷新 WeTask 待办并核对新版本");
        if (artifact) {
            var output=crews.artifact(tenant,c.projectKey(),c.externalId(),c.version(),c.sessionId(),c.runId());
            upload=copy(output.name(),output.bytes());
            if (!upload.info().sha256().equals(output.checksum())) throw new IllegalStateException("成果内容已变更");
        }
        String id=uuid();
        Instant now=Instant.now();
        FileInfo file=upload==null?null:upload.info();
        db.update("""
            insert into team_wetask_personal_action(id,tenant_id,actor,identity_hash,employee_id,request_id,request_hash,
                project_key,external_id,source_version,operation,progress,note,file_name,media_type,size_bytes,checksum,
                state,due_at,created_at,updated_at) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'QUEUED',?,?,?)
            """,id,tenant,actor,auth,policy.employeeId(tenant,actor),c.requestId(),fingerprint,c.projectKey(),c.externalId(),
                c.version(),c.action(),c.progress(),note.isEmpty()?null:note,file==null?null:file.name(),
                file==null?null:file.mediaType(),file==null?null:file.size(),file==null?null:file.sha256(),time(now),time(now),time(now));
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
        return new Status(id,c.action(),"QUEUED",c.version(),0,now);
    }

    private static boolean id(String value) {
        return value!=null && !value.isBlank() && value.length()<=64;
    }
}
