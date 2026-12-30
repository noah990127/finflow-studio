package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import static com.finflow.studio.teamops.TeamDevices.*;

/** Transactional outbox. A task result only exports structured progress, never the personal resource or note. */
@Service
class WeTaskQueue {
    private final JdbcTemplate db;
    private final EnterprisePolicy policy;
    private final ObjectMapper json;

    WeTaskQueue(JdbcTemplate db, EnterprisePolicy policy, ObjectMapper json) {
        this.db=db; this.policy=policy; this.json=json;
    }

    String identity(String tenant,String actor) {
        if ("default".equalsIgnoreCase(actor)) throw TeamDirectory.denied();
        String employee=policy.weTaskEmployee(tenant,actor);
        return db.query("""
                select m.version,u.session_version from team_member m join user_account u on u.username=m.username
                where m.tenant_id=? and m.username=? and m.enabled=true and u.enabled=true
                """,(r,i)->hash(employee+"\n"+r.getLong(1)+"\n"+r.getLong(2)),tenant,actor)
                .stream().findFirst().orElseThrow(TeamDirectory::denied);
    }

    String insert(TeamDirectory.Scope scope,String operation,String target,String key,long version,Object data) {
        String id=uuid();
        String digest;
        try { digest=identity(scope.tenant(),scope.actor()); }
        catch (AccessDeniedException denied) {
            if (!operation.equals("PROGRESS")) throw denied;
            digest="";
        }
        db.update("""
            insert into team_wetask_work(id,tenant_id,actor,identity_hash,operation,target,project_key,local_version,
               payload,state,created_at) values (?,?,?,?,?,?,?,?,?,?,current_timestamp)
            """,id,scope.tenant(),scope.actor(),digest,operation,target,key,version,
                json.writeValueAsString(data),digest.isEmpty()?"REVOKED":"QUEUED");
        return id;
    }

    record Progress(String externalId,String employeeId,String action,String status,int progress) {}
    record Destination(String projectKey,String externalId,long version,String proof) {}
    Destination destination(TeamDirectory.Scope scope,TaskModels.Task task,long version) {
        String tenant=scope.tenant();
        if (!policy.teamFiles(tenant) || !task.owner.equals(scope.actor())) return null;
        String employee=policy.weTaskEmployee(tenant,scope.actor());
        long current=version(db,tenant,task.id);
        if (current<1) return null;
        return db.query("""
                select project_key,external_id from team_connector_link
                where tenant_id=? and task_id=? and employee_id=?
                """,(r,i)->new Destination(r.getString(1),r.getString(2),current,
                    hash(json.writeValueAsString(List.of(tenant,scope.actor(),identity(tenant,scope.actor()),task.id,version,
                        r.getString(1),r.getString(2),current)))),tenant,task.id,employee)
                .stream().findFirst().orElse(null);
    }

    // Copies are already in the team evidence tables. Keep only immutable references and digests
    // in the outbox. One transaction with SUBMIT, never an independent second progress write.
    void files(TeamDirectory.Scope scope,TaskModels.Task task,String proof,int count) {
        String tenant=scope.tenant();
        var destination=destination(scope,task,task.version-1);
        if (destination==null || !destination.proof().equals(proof) || pending(db,tenant,task.id))
            throw new IllegalStateException("WeTask 工单、权限或回执已变化，请刷新并重新核对提交目标。");
        var files=manifest(tenant,task.id,task.version);
        var hashes=files.stream().map(WeTaskPersonalBridge.Attachment::sha256).toList();
        if (files.size()!=count || count<1 || count>4 || new HashSet<>(hashes).size()!=count
                || files.stream().anyMatch(f->f.mediaType()==null || f.size()<1 || f.size()>10485760))
            throw new IllegalStateException("本次成果不符合 WeTask 附件要求，请核对格式和内容。");
        String id=insert(scope,"PROGRESS",task.id,destination.projectKey(),task.version,
                new Progress(destination.externalId(),policy.weTaskEmployee(tenant,task.owner),"SUBMIT",task.status,task.progress));
        db.update("update team_wetask_work set file_hashes=?,approved_revision=? where tenant_id=? and id=?",
                String.join(",",hashes),destination.version(),tenant,id);
    }

    List<WeTaskPersonalBridge.Attachment> manifest(String tenant,String task,long version) {
        return db.query("""
                select file_name,file_format,size_bytes,checksum,0 as ord from team_output_evidence
                where tenant_id=? and task_id=? and version=?
                union all select file_name,file_format,size_bytes,checksum,file_index from team_output_evidence_file
                where tenant_id=? and task_id=? and version=? order by ord
                """,(r,i)->{
                    String digest=r.getString(4);
                    if (r.getInt(5)!=i || !digest.matches("sha256:[a-f0-9]{64}")) throw TeamDirectory.denied();
                    return new WeTaskPersonalBridge.Attachment(r.getString(1),
                        com.finflow.studio.deliverable.DeliverableModels.OFFICE_TYPES.get(r.getString(2)),r.getInt(3),digest.substring(7));
                },tenant,task,version,tenant,task,version);
    }

    void progress(TeamDirectory.Scope scope,TaskModels.Task task,String action) {
        if (!policy.workspace(scope.tenant()) ||
                !Set.of("CLAIM","PROGRESS","BLOCK","RESUME","SUBMIT","ACCEPT","RETURN").contains(action)) return;
        var linked=db.query("""
                select external_id,employee_id,project_key from team_connector_link where tenant_id=? and task_id=?
                """,(r,i)->insert(scope,"PROGRESS",task.id,r.getString(3),task.version,
                new Progress(r.getString(1),r.getString(2),action,task.status,task.progress)),scope.tenant(),task.id);
        if (!linked.isEmpty()) return;
        // An adapter may be offline, or the manager may be correcting a failed assignment. Only the
        // latest attempt can own new progress. A retry must not duplicate it for every earlier failure.
        String employee;
        try { employee = policy.weTaskEmployee(scope.tenant(),task.owner); }
        catch (AccessDeniedException unmapped) { return; }
        var waiting=db.query("""
                select project_key from (
                    select project_key,state,workspace_identity from team_connector_job
                    where tenant_id=? and object_id=? and provider='wetask' order by attempt desc limit 1
                ) dispatch where state in ('LEASED','UNCERTAIN')
                   or (workspace_identity is not null and state in ('QUEUED','FAILED'))
                """,(r,i)->insert(scope,"PROGRESS",task.id,r.getString(1),task.version,
                new Progress("",employee,action,task.status,task.progress)),scope.tenant(),task.id);
        for (String id:waiting) db.update("update team_wetask_work set state='WAIT_LINK' where id=? and state='QUEUED'",id);
    }

    void discardWaiting(String tenant,String task) {
        // These records were never sent. A superseded assignee's work must not surface as a
        // synchronization failure on the new owner's successfully linked task.
        db.update("""
                update team_wetask_work set state='DISCARDED',finished_at=current_timestamp,payload='{}'
                where tenant_id=? and target=? and operation='PROGRESS' and state='WAIT_LINK'
                """,tenant,task);
    }

    void dispatched(String tenant,String task,String key,String employee,String external) {
        var waiting=db.queryForList("""
                select id,payload from team_wetask_work where tenant_id=? and target=? and project_key=?
                and operation='PROGRESS' and state='WAIT_LINK'
                """,tenant,task,key);
        for (var row:waiting) {
            var old=json.readValue(row.get("payload").toString(),Progress.class);
            if (!employee.equals(old.employeeId())) continue;
            var progress=new Progress(external,employee,old.action(),old.status(),old.progress());
            db.update("update team_wetask_work set state='QUEUED',payload=? where id=?",json.writeValueAsString(progress),row.get("id"));
        }
        // Never replay old work to a replacement project or a different employee after a retry.
        discardWaiting(tenant,task);
    }

    static boolean pending(JdbcTemplate db,String tenant,String target) {
        return !db.queryForList("""
                select id from team_wetask_work where tenant_id=? and target=?
                and state in ('WAIT_LINK','QUEUED','LEASED','UNCERTAIN','VERIFYING','REVIEW') limit 1
                """,tenant,target).isEmpty();
    }

    // WeTask revisions are monotonically increasing per task, regardless of the origin of the mutation.
    static long version(JdbcTemplate db,String tenant,String task) {
        return db.queryForObject("""
                select coalesce(max(rev),0) from (
                    select max(source_version) as rev from team_wetask_event where tenant_id=? and task_id=? and applied=true
                    union all
                    select max(remote_version) as rev from team_wetask_work
                    where tenant_id=? and target=? and operation='PROGRESS' and state='SENT'
                ) revisions
                """,Long.class,tenant,task,tenant,task);
    }
}
