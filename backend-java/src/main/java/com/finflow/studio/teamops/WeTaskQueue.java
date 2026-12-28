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
        String employee=policy.employeeId(tenant,actor);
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
    void progress(TeamDirectory.Scope scope,TaskModels.Task task,String action) {
        if (!policy.workspace(scope.tenant()) ||
                !Set.of("CLAIM","PROGRESS","BLOCK","RESUME","SUBMIT","ACCEPT","RETURN").contains(action)) return;
        var linked=db.query("""
                select external_id,employee_id,project_key from team_connector_link where tenant_id=? and task_id=?
                """,(r,i)->insert(scope,"PROGRESS",task.id,r.getString(3),task.version,
                new Progress(r.getString(1),r.getString(2),action,task.status,task.progress)),scope.tenant(),task.id);
        if (!linked.isEmpty()) return;
        // The owner can work while the initial dispatch is in flight. Keep actor, order and authorization
        // from each action. A later reassignment must never redirect this progress to another work item.
        var waiting=db.query("""
                select employee_id,project_key from team_connector_job where tenant_id=? and object_id=?
                and provider='wetask' and state in ('LEASED','UNCERTAIN')
                """,(r,i)->insert(scope,"PROGRESS",task.id,r.getString(2),task.version,
                new Progress("",r.getString(1),action,task.status,task.progress)),scope.tenant(),task.id);
        for (String id:waiting) db.update("update team_wetask_work set state='WAIT_LINK' where id=? and state='QUEUED'",id);
    }

    void dispatched(String tenant,String task,String key,String external) {
        var waiting=db.queryForList("""
                select id,payload from team_wetask_work where tenant_id=? and target=? and project_key=?
                and operation='PROGRESS' and state='WAIT_LINK'
                """,tenant,task,key);
        for (var row:waiting) {
            if (external==null) {
                db.update("update team_wetask_work set state='FAILED',finished_at=current_timestamp,payload='{}' where id=?",
                        row.get("id"));
            } else {
                var old=json.readValue(row.get("payload").toString(),Progress.class);
                var progress=new Progress(external,old.employeeId(),old.action(),old.status(),old.progress());
                db.update("update team_wetask_work set state='QUEUED',payload=? where id=?",json.writeValueAsString(progress),row.get("id"));
            }
        }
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
