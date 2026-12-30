package com.finflow.studio.teamops;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.assistant.WeTaskCrewSessions;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** A lease permits exactly one attempted write. After an ambiguous attempt only lookup is allowed. */
@RestController
@RequestMapping(WeTaskInbox.API+"/actions")
public class WeTaskPersonalBridge {
    private final JdbcTemplate db;
    private final EnterprisePolicy policy;
    private final WeTaskQueue identity;

    private final TeamInbox team;
    private final WeTaskAutomationGuard guard;
    private record Grant(String actions,String linkedTask) {}

    WeTaskPersonalBridge(JdbcTemplate db,EnterprisePolicy policy,WeTaskQueue identity,TeamInbox team,WeTaskAutomationGuard guard) {
        this.guard=guard;
        this.team=team;
        this.db=db;
        this.policy=policy;
        this.identity=identity;
    }

    public record Attachment(String name,String mediaType,int size,String sha256) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Claim(String leaseId,boolean verifyOnly,String idempotencyKey,String employeeId,
                        String projectKey,String externalId,long expectedVersion,String action,
                        Integer progress,String note,Attachment attachment) {}
    public record Read(String leaseId,@JsonDeserialize(using=EnterpriseAgenda.HostLine.class) Integer offset) {}
    public record Part(int offset,String content) {}
    public record Receipt(String leaseId,String outcome,String verifiedEmployeeId,String projectKey,
                          String externalId,@JsonDeserialize(using=EnterpriseAgenda.Version.class) Long remoteVersion) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FilesClaim(String leaseId,boolean verifyOnly,String idempotencyKey,String employeeId,
                             String projectKey,String externalId,long expectedVersion,String action,String note,
                             List<Attachment> attachments,List<String> attachmentSha256) {}
    public record FilesRead(String leaseId,@JsonDeserialize(using=EnterpriseAgenda.HostLine.class) Integer fileIndex,
                            @JsonDeserialize(using=EnterpriseAgenda.HostLine.class) Integer offset) {}
    public record FilesPart(int fileIndex,int offset,String content) {}
    public record FilesReceipt(String leaseId,String outcome,String verifiedEmployeeId,String projectKey,
                               String externalId,@JsonDeserialize(using=EnterpriseAgenda.Version.class) Long remoteVersion,
                               List<String> attachmentSha256) {}

    private record Job(String id,String tenant,String actor,String identity,String employee,String project,String external,
                       long version,String action,String state,Instant due,Instant created,Integer progress,
                       String note,Attachment file,Long remote,String automation,List<String> hashes) {
        boolean multiple() { return hashes!=null; }
    }
    private static Job job(ResultSet r,int index) throws SQLException {
        var file=r.getString("file_name")==null ? null : new Attachment(r.getString("file_name"),
                r.getString("media_type"),r.getInt("size_bytes"),r.getString("checksum"));
        String hashes=r.getString("file_hashes");
        return new Job(r.getString("id"),r.getString("tenant_id"),r.getString("actor"),r.getString("identity_hash"),
                r.getString("employee_id"),r.getString("project_key"),r.getString("external_id"),r.getLong("source_version"),
                r.getString("operation"),WeTaskPersonalActions.publicState(r.getString("state")),TaskQuery.instant(r,"due_at"),TaskQuery.instant(r,"created_at"),
                r.getObject("progress",Integer.class),r.getString("note"),file,r.getObject("remote_version",Long.class),r.getString("automation_id"),
                hashes==null?null:List.of(hashes.split(",",-1)));
    }

    @ModelAttribute
    void authorize(@PathVariable String tenant,@RequestHeader(value="Authorization",required=false) String auth,
                   HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if (request.getHeader("Cookie")!=null || request.getHeader("Origin")!=null ||
                "cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) throw denied();
        policy.authorize(tenant,"wetask",auth);
        if (!policy.workspace(tenant)) throw denied();
    }

    private boolean current(Job row) {
        try {
            return row.identity().equals(identity.identity(row.tenant(),row.actor()));
        } catch (AccessDeniedException revoked) { return false; }
    }

    // Check again when the adapter actually collects the request. Never reuse a stale or reassigned
    // employee snapshot. The adapter must additionally verify the live upstream user, role and revision.
    private String blocked(Job row,Instant now) {
        if (!current(row)) return "REVOKED";
        if (row.automation()!=null && (!"PROGRESS".equals(row.action()) || !guard.canDeliver(row.automation(),
                row.identity(),row.actor(),row.tenant(),row.project(),row.external()))) return "REVOKED";
        var allowed=db.query("""
              select i.permitted_actions,l.task_id from team_wetask_todo_read r
              join team_wetask_todo_item i on i.read_id=r.id and i.batch_id=r.visible_id
              left join team_connector_link l on l.tenant_id=r.tenant_id
                 and l.project_key=i.project_key and l.external_id=i.external_id
              where r.tenant_id=? and r.username=? and r.employee_hash=? and r.state in ('READY','CHECKING')
              and r.expires_at>? and r.synced_at>? and i.project_key=? and i.external_id=? and i.source_version=?
              """,(r,i)->new Grant(r.getString(1),r.getString(2)),row.tenant(),row.actor(),
                hash(row.employee()),time(now),time(now.minusSeconds(180)),
                row.project(),row.external(),row.version());
        if (allowed.isEmpty()) return "FAILED";
        var grant=allowed.getFirst();
        if (grant.linkedTask()!=null && team.holdsAssignment(row.actor(),row.tenant(),grant.linkedTask())) return "FAILED";
        return Arrays.asList(grant.actions().split(",")).contains(row.action()) ? null : "REVOKED";
    }

    private Job lock(String tenant,String lease) {
        return db.query("""
                select * from team_wetask_personal_action where tenant_id=? and lease_id=? for update
                """,WeTaskPersonalBridge::job,tenant,lease).stream().findFirst().orElseThrow(TeamDirectory::denied);
    }

    @PostMapping(value="/claim",consumes="application/json")
    @Transactional
    public Object claim(@PathVariable String tenant) {
        return take(tenant,false);
    }

    // Never hand a bundle to a consumer that only understands a single attachment.
    @PostMapping(value="/files-claim",consumes="application/json")
    @Transactional
    public Object filesClaim(@PathVariable String tenant,@RequestBody Map<String,Object> request) {
        if (!request.isEmpty()) throw denied();
        return take(tenant,true);
    }

    private Object take(String tenant,boolean multiple) {
        String prefix=multiple?"FILES_":"";
        Instant now=Instant.now();
        for (int n=0;n<8;n++) {
            var candidates=db.query("""
                select * from team_wetask_personal_action where tenant_id=?
                and state in (?,?,?,?) and due_at<=?
                order by due_at,id limit 1 for update skip locked
                """,WeTaskPersonalBridge::job,tenant,prefix+"QUEUED",prefix+"LEASED",
                    prefix+"UNCERTAIN",prefix+"VERIFYING",time(now));
            if (candidates.isEmpty()) break;
            var row=candidates.getFirst();
            if (multiple!=row.multiple() || (multiple && (!"SUBMIT".equals(row.action())
                    || row.hashes().size()<2 || row.hashes().size()>4))) throw denied();
            boolean verify=!"QUEUED".equals(row.state());
            if (!verify) {
                String failure=row.created().isBefore(now.minusSeconds(900))?"FAILED":blocked(row,now);
                if (failure!=null) {
                    finish(row,failure,null,now);
                    continue;
                }
            } else {
                // A lost or expired lease can only be investigated with its original key.
                purge(row.id());
            }
            String lease=uuid();
            db.update("""
                update team_wetask_personal_action set state=?,lease_id=?,due_at=?,updated_at=? where id=?
                """,prefix+(verify?"VERIFYING":"LEASED"),lease,time(now.plusSeconds(120)),time(now),row.id());
            if (multiple)
                return new FilesClaim(lease,verify,row.id(),row.employee(),row.project(),row.external(),row.version(),
                        row.action(),verify?null:row.note(),verify?null:manifest(row),row.hashes());
            return new Claim(lease,verify,row.id(),row.employee(),row.project(),row.external(),row.version(),
                    row.action(),verify?null:row.progress(),verify?null:row.note(),verify?null:row.file());
        }
        return Map.of();
    }

    private List<Attachment> manifest(Job row) {
        var files=db.query("""
               select file_index,file_name,media_type,size_bytes,checksum from team_wetask_personal_file
               where job_id=? order by file_index
               """,(r,i)->{
            if (i!=r.getInt(1)) throw denied();
            return new Attachment(r.getString(2),r.getString(3),r.getInt(4),r.getString(5));
        },row.id());
        if (!files.stream().map(Attachment::sha256).toList().equals(row.hashes())
                || files.stream().mapToLong(Attachment::size).sum()>WeTaskCrewSessions.MAX_TOTAL) throw denied();
        return files;
    }

    @PostMapping(value="/files-read",consumes="application/json")
    @Transactional
    public FilesPart filesRead(@PathVariable String tenant,@RequestBody FilesRead read) {
        var row=lock(tenant,read.leaseId());
        if (!row.multiple() || !"LEASED".equals(row.state()) || !row.due().isAfter(Instant.now())
                || read.fileIndex()==null || read.fileIndex()<0 || read.fileIndex()>=row.hashes().size()
                || read.offset()==null || read.offset()<0 || read.offset()%WeTaskPersonalActions.CHUNK!=0
                || blocked(row,Instant.now())!=null) throw denied();
        int size=manifest(row).get(read.fileIndex()).size();
        if (read.offset()>=size) throw denied();
        var bytes=db.queryForObject("""
                select content from team_wetask_personal_file_part where job_id=? and file_index=? and part_start=?
                """,byte[].class,row.id(),read.fileIndex(),read.offset());
        if (bytes==null || bytes.length!=Math.min(WeTaskPersonalActions.CHUNK,size-read.offset())) throw denied();
        return new FilesPart(read.fileIndex(),read.offset(),Base64.getEncoder().encodeToString(bytes));
    }

    @PostMapping(value="/file",consumes="application/json")
    @Transactional
    public Part file(@PathVariable String tenant,@RequestBody Read read) {
        var row=lock(tenant,read.leaseId());
        if (row.multiple() || !row.state().equals("LEASED") || !row.due().isAfter(Instant.now()) || row.file()==null
                || read.offset()==null || read.offset()<0 || read.offset()>=row.file().size()
                || read.offset()%WeTaskPersonalActions.CHUNK!=0 || blocked(row,Instant.now())!=null) throw denied();
        var bytes=db.queryForObject("select content from team_wetask_personal_part where job_id=? and part_start=?",
                byte[].class,row.id(),read.offset());
        return new Part(read.offset(),Base64.getEncoder().encodeToString(bytes));
    }

    @PostMapping(value="/receipt",consumes="application/json")
    @Transactional
    public Map<String,String> receipt(@PathVariable String tenant,@RequestBody Receipt receipt) {
        return acknowledge(tenant,receipt,false,null);
    }

    @PostMapping(value="/files-receipt",consumes="application/json")
    @Transactional
    public Map<String,String> filesReceipt(@PathVariable String tenant,@RequestBody FilesReceipt receipt) {
        return acknowledge(tenant,new Receipt(receipt.leaseId(),receipt.outcome(),receipt.verifiedEmployeeId(),
                receipt.projectKey(),receipt.externalId(),receipt.remoteVersion()),true,receipt.attachmentSha256());
    }

    private Map<String,String> acknowledge(String tenant,Receipt receipt,boolean multiple,List<String> hashes) {
        Job row=lock(tenant,receipt.leaseId());
        if (multiple!=row.multiple() || !Objects.equals("SENT".equals(receipt.outcome())?row.hashes():null,hashes))
            throw denied();
        Instant now=Instant.now();
        String state=receipt.outcome();
        check(state!=null && Set.of("SENT","FAILED","CONFLICT","REVOKED","UNCERTAIN").contains(state),
                "请核对 WeTask 回执");
        if (state.equals("SENT")) {
            if (!row.employee().equals(receipt.verifiedEmployeeId()) || !row.project().equals(receipt.projectKey())
                    || !row.external().equals(receipt.externalId())) throw denied();
            if (receipt.remoteVersion()==null || receipt.remoteVersion()<=row.version() ||
                    receipt.remoteVersion()>WeTaskInbox.MAX_VERSION) throw new IllegalStateException("请核对 WeTask 版本");
        } else check(receipt.remoteVersion()==null,"请核对回执版本");
        if (row.state().equals(state) && Objects.equals(row.remote(),receipt.remoteVersion())) return Map.of("state",state);
        if (!Set.of("LEASED","VERIFYING").contains(row.state()) || !row.due().isAfter(now))
            throw new IllegalStateException("回执已过期，请按原请求核对");
        finish(row,state,receipt.remoteVersion(),now);
        if (Set.of("SENT","CONFLICT","REVOKED").contains(state) && current(row)) refresh(row,now);
        return Map.of("state",state);
    }

    // Invalidate any read begun before the write. Only the next complete source snapshot can replace
    // the list. A successful submit is not assumed to mean approval or removal from the upstream inbox.
    private void refresh(Job row,Instant now) {
        // Match the inbox lock order (site first). A write can invalidate a duplicate in the
        // private index only if this connector shares its upstream and authenticated employee.
        record ReadToRefresh(String id,boolean site) {}
        var reads=db.query("""
                select id,tenant_id from team_wetask_todo_read where username=? and employee_hash=?
                and state in ('READY','CHECKING') and (tenant_id=? or
                   (? and tenant_id is null and personal_owner=? and expires_at>? and session_version=
                      (select session_version from user_account where username=? and enabled=true)))
                order by tenant_id nulls first for update
                """,(r,n)->new ReadToRefresh(r.getString(1),r.getString(2)==null),
                row.actor(),hash(row.employee()),row.tenant(),policy.sharesWeTask(row.tenant()),row.actor(),time(now),row.actor());
        for (var read:reads) {
            String id=read.id();
            // Never expose a stale private copy if the team refresh completes first.
            if (read.site()) db.update("""
                    delete from team_wetask_todo_item where read_id=? and project_key=? and external_id=?
                    """,id,row.project(),row.external());
            db.update("""
                    delete from team_wetask_todo_item where read_id=? and batch_id in
                      (select lease_id from team_wetask_todo_read where id=?)
                    """,id,id);
            db.update("""
                    update team_wetask_todo_read set state='CHECKING',lease_id=null,lease_until=null,next_page=1,
                    requested_at=?,expires_at=? where id=?
                    """,time(now),time(now.plusSeconds(180)),id);
        }
    }

    private void purge(String id) {
        db.update("delete from team_wetask_personal_part where job_id=?",id);
        db.update("delete from team_wetask_personal_file where job_id=?",id);
        db.update("""
            update team_wetask_personal_action set file_name=null,media_type=null,size_bytes=null,note=null where id=?
            """,id);
    }

    private void finish(Job row,String state,Long remote,Instant now) {
        purge(row.id());
        if ("SUBMIT".equals(row.action()) && !"UNCERTAIN".equals(state)) {
            boolean sent="SENT".equals(state);
            // A known non-write can be corrected and reviewed under a fresh request. A lost reply cannot.
            if (row.multiple() && !sent)
                db.update("update team_wetask_personal_action set reviewed_run_id=null where id=?",row.id());
            db.update("""
                    update team_wetask_auto_job set state=?,reason=?,updated_at=? where submission_id=? and state='SUBMITTING'
                    """,sent?"SUBMITTED":"REVIEW",sent?"已由本人确认并提交":"提交未完成，请核对最新工单",time(now),row.id());
        }
        db.update("""
                update team_wetask_personal_action set state=?,remote_version=?,updated_at=?,due_at=? where id=?
                """,row.multiple() && "UNCERTAIN".equals(state)?"FILES_UNCERTAIN":state,
                remote,time(now),time(now.plusSeconds("UNCERTAIN".equals(state)?20:0)),row.id());
    }

    @Scheduled(fixedDelay=60000)
    @Transactional
    public void expire() {
        Instant now=Instant.now();
        var overdue=db.query("""
                select * from team_wetask_personal_action where
                    (state in ('QUEUED','FILES_QUEUED') and due_at<?) or (state in ('LEASED','FILES_LEASED') and due_at<=?)
                order by due_at limit 100 for update skip locked
                """,WeTaskPersonalBridge::job,time(now.minusSeconds(900)),time(now));
        for (var row:overdue) finish(row,row.state().equals("LEASED")?"UNCERTAIN":"FAILED",null,now);
    }
}
