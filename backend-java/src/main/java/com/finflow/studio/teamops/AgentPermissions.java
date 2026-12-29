package com.finflow.studio.teamops;

import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.TeamDevices.*;

/** Durable consent belongs to the signed-in employee in one organization. It never
 * replaces live connector, desktop or object authorization. No provider tokens. */
@Service
class AgentPermissions {
    record Grant(String id,List<String> sources,String identity) {}
    record View(String actor,String revision,boolean remembered,List<String> active,List<String> inactive,List<String> changed,
                List<AgentConnections.Option> options,String catalog) {}
    record Change(@JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed,
                  String revision,String mode,List<String> selected,String catalog) {}
    record Current(String principal,String revision,boolean initial,boolean remembered,List<Grant> grants) {
        void require(String supplied) {
            // The HTTP boundary always requires a grant. Unversioned internal calls are initial-only.
            if (!(initial && supplied==null) && !revision.equals(supplied)) throw denied();
        }
        boolean permits(Grant grant) { return !remembered || grants.contains(grant); }
    }

    private final JdbcTemplate db;
    private final ObjectMapper json;

    AgentPermissions(JdbcTemplate db,ObjectMapper json) {
        this.db=db;
        this.json=json;
    }

    void lock(String tenant) {
        if (db.queryForList("select username from team_member where tenant_id=? and username=? and enabled=true for update",
                tenant,ActorContext.current()).isEmpty()) throw denied();
    }

    // Serialize only the enqueue transaction with revocation. Never hold the
    // member lock while waiting for the desktop or an enterprise provider.
    @Transactional
    public <T> T dispatch(String tenant,Supplier<T> submit) {
        lock(tenant);
        return submit.get();
    }

    Current current(String tenant,String principal) {
        return db.query("""
                select revision,principal_hash,remembered,grants_json from team_agent_consent
                 where tenant_id=? and username=?
                """,(r,n)->{
            boolean valid=principal.equals(r.getString(2)) && r.getBoolean(3);
            return new Current(principal,hash(principal+"/"+r.getString(1)),false,valid,
                    valid ? List.of(json.readValue(r.getString(4),Grant[].class)) : List.of());
        },tenant,ActorContext.current()).stream().findFirst()
                .orElseGet(()->new Current(principal,hash(principal+"/initial"),true,false,List.of()));
    }

    // A one-conversation selection is not a standing grant. Keep it out of
    // preference reads, bind it to the current epoch, and expire abandoned tabs.
    Current resolve(String tenant,Current current,String revision) {
        if (revision==null || !revision.startsWith("once-")) {
            current.require(revision);
            return current;
        }
        if (current.remembered()) throw denied();
        return db.query("""
                select state_json from team_agent_context where run_id=? and token_hash='once'
                 and tenant_id=? and username=? and access_hash=? and expires_at>current_timestamp
                """,(r,n)->new Current(current.principal(),revision,false,true,
                List.of(json.readValue(r.getString(1),Grant[].class))),
                revision,tenant,ActorContext.current(),current.revision())
                .stream().findFirst().orElseThrow(TeamDirectory::denied);
    }

    void release(String tenant,String revision) {
        if (revision==null || !revision.startsWith("once-")) throw denied();
        db.update("""
                delete from team_agent_context where run_id=? and token_hash='once'
                and tenant_id=? and username=?
                """,revision,tenant,ActorContext.current());
    }

    private String catalog(List<Grant> live) {
        return hash(json.writeValueAsString(live.stream().sorted(Comparator.comparing(Grant::id)).toList()));
    }

    View view(Current current,List<AgentConnections.Option> options,List<Grant> live) {
        var active=current.grants().stream().filter(live::contains).map(Grant::id).toList();
        var inactive=current.grants().stream().map(Grant::id)
                .filter(id->live.stream().noneMatch(g->g.id().equals(id))).toList();
        var changed=current.grants().stream().map(Grant::id)
                .filter(id->!active.contains(id) && !inactive.contains(id)).toList();
        return new View(ActorContext.current(),current.revision(),current.remembered() && !current.revision().startsWith("once-"),
                active,inactive,changed,options,catalog(live));
    }

    // Caller holds the member lock. Rotate even on revoke or an identical save:
    // old model gateways and unconfirmed proposals must not come back to life.
    Current change(String tenant,Change change,Current current,List<Grant> live) {
        current.require(change.revision());
        if (!change.confirmed() || change.revision()==null) throw denied();
        boolean remember="REMEMBER".equals(change.mode());
        var selected=change.selected();
        List<Grant> saved=new ArrayList<>();
        boolean once="ONCE".equals(change.mode());
        if (once && current.remembered()) throw denied();
        if (remember || once) {
            if (!catalog(live).equals(change.catalog()) || selected==null ||
                    selected.size()>4 || selected.stream().anyMatch(Objects::isNull) ||
                    selected.stream().distinct().count()!=selected.size() ||
                    selected.stream().filter(id->id.startsWith("device/")).count()>1) throw denied();
            for (String id:selected) {
                // May retain an offline selection but never authorize an unseen one.
                saved.add(live.stream().filter(g->g.id().equals(id)).findFirst()
                        .or(()->current.grants().stream().filter(g->g.id().equals(id)).findFirst())
                        .orElseThrow(TeamDirectory::denied));
            }
        } else if (!"REVOKE".equals(change.mode()) || selected==null || !selected.isEmpty()) throw denied();
        var actor=ActorContext.current();
        if (once) {
            String id="once-"+uuid();
            db.update("""
                    insert into team_agent_context(run_id,token_hash,tenant_id,username,access_hash,state_json,expires_at)
                    values(?,'once',?,?,?,?,?)
                    """,id,tenant,actor,current.revision(),json.writeValueAsString(saved),
                    Timestamp.from(Instant.now().plus(Duration.ofHours(8))));
            return new Current(current.principal(),id,false,true,List.copyOf(saved));
        }
        if (current.initial()) db.update("""
                insert into team_agent_consent(tenant_id,username,revision,principal_hash,remembered,grants_json,updated_at)
                values(?,?,?,?,?,?,current_timestamp)
                """,tenant,actor,uuid(),current.principal(),remember,json.writeValueAsString(saved));
        else db.update("""
                update team_agent_consent set revision=?,principal_hash=?,remembered=?,grants_json=?,updated_at=current_timestamp
                where tenant_id=? and username=?
                """,uuid(),current.principal(),remember,json.writeValueAsString(saved),tenant,actor);
        db.update("""
                update team_agent_exchange set state='REVOKED',payload='',result_json='',lease=null
                where tenant_id=? and username=? and operation='SEARCH' and state in ('QUEUED','LEASED','READY')
                """,tenant,actor);
        db.update("delete from team_agent_context where tenant_id=? and username=? and token_hash='once'",tenant,actor);
        return current(tenant,current.principal());
    }
}
