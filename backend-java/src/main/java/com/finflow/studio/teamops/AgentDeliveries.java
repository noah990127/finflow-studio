package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.TeamDevices.hash;

/** A private, short-lived view over existing outboxes. No duplicate work queue, no
 * prompt, subject, address, response body or capabilities to resume a model run. */
@RestController
@RequestMapping("/api/teamops/my-agent-receipts")
public class AgentDeliveries {
    record Item(String id,String organization,String action,Integer progress,Instant submittedAt,
                String state,boolean cancellable) {}
    record Page(String actor,List<Item> items,String next) {}
    record Cancel(@JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed) {}
    private record Row(String tenant,String job,String source,String identity,String expected,Item item) {}

    private final JdbcTemplate db;
    private final TeamDirectory directory;
    private final EnterprisePolicy policy;
    private final TeamDeviceQueue devices;
    private final ObjectMapper json;

    AgentDeliveries(JdbcTemplate db,TeamDirectory directory,EnterprisePolicy policy,TeamDeviceQueue devices,ObjectMapper json) {
        this.db=db;
        this.directory=directory;
        this.policy=policy;
        this.devices=devices;
        this.json=json;
    }

    String fingerprint(String tenant,AgentConnections.Plan plan,AgentConnections.Approval input) {
        var ref=plan.ref();
        // Hash the values actually approved, not the model's original draft.
        return hash(json.writeValueAsString(List.of(tenant,ActorContext.current(),plan.action(),
                ref.project(),ref.key(),ref.version(),Objects.toString(input.target(),"").strip(),
                Objects.toString(input.subject(),"").strip(),Objects.toString(input.text(),"").strip(),
                Objects.toString(input.progress(),""))));
    }

    void checkReplay(String tenant,String card,String fingerprint) {
        // An old card is never allowed to submit twice, including pre-upgrade cards.
        var saved=db.queryForList("select fingerprint from team_agent_delivery where card_id=? and username=? and tenant_id=?",
                String.class,card,ActorContext.current(),tenant);
        if (saved.isEmpty() || !fingerprint.equals(saved.getFirst()))
            throw new IllegalStateException("该操作已按之前确认的内容提交，请查看操作回执。");
    }

    // Keep the fingerprint of an unresolved write after the private history has
    // disappeared. This predicate must not require a still-visible session.
    private static final String PENDING = """
            (exists (select 1 from team_agent_exchange e where e.id=a.job_id and e.tenant_id=a.tenant_id
                     and e.username=a.username and e.operation=a.operation and a.source in ('ISSUES','PROJECTS','SEND_MAIL')
                     and (e.state in ('LEASED','UNCERTAIN') or (e.state='QUEUED' and e.deadline>current_timestamp)))
             or exists (select 1 from team_wetask_personal_action p where p.id=a.job_id and p.tenant_id=a.tenant_id
                        and p.actor=a.username and a.source='TODOS' and p.state in ('QUEUED','LEASED','UNCERTAIN','VERIFYING'))
             or exists (select 1 from team_device_job j where j.id=a.job_id and j.work_scope=a.tenant_id and j.kind='SEND' and a.source='SEND_WELINK'
                        and (j.state in ('RUNNING','UNCERTAIN') or (j.state='QUEUED' and j.expires_at>current_timestamp))))
            """;

    // Called inside the member-locked confirmation transaction. Separate tabs and
    // independent replans can produce different review ids for exactly the same work.
    void checkDuplicate(String tenant,String fingerprint) {
        var now=Instant.now();
        var previous=rows(ActorContext.current(),tenant,"","",fingerprint,1);
        if (Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from team_agent_delivery a where a.tenant_id=? and a.username=?
                    and a.fingerprint=? and a.created_at>? and
                """+PENDING+")",Boolean.class,tenant,ActorContext.current(),fingerprint,Timestamp.from(now.minusSeconds(30L*86400)))))
            throw new IllegalStateException("已有相同操作，未重复提交。请先核实原操作的上游回执。");
        if (previous.isEmpty()) return;
        Item last=previous.getFirst().item();
        if (Set.of("CANCELLED","EXPIRED","FAILED","REVOKED","CONFLICT").contains(last.state())) return;
        if (Set.of("SENT","SUCCEEDED").contains(last.state()) && last.submittedAt().isBefore(now.minusSeconds(180))) return;
        throw new IllegalStateException("已有相同操作，未重复提交。请先查看操作回执，编号 "+last.id().substring(7,15)+"。");
    }

    void record(String tenant,String card,String job,String fingerprint,AgentConnections.Plan plan,Integer progress) {
        if (db.update("""
                insert into team_agent_delivery(card_id,tenant_id,username,member_version,session_version,
                       source,operation,progress,job_id,fingerprint,created_at)
                select ?,m.tenant_id,m.username,m.version,u.session_version,?,?,?,?,?,?
                from team_member m join user_account u on m.username=u.username
                where m.username=? and m.tenant_id=? and u.enabled=true and m.enabled=true
                """,card,plan.ref().source(),plan.action(),progress,job,fingerprint,Timestamp.from(Instant.now()),
                ActorContext.current(),tenant)!=1) throw denied();
    }

    // The UI sees the outbox's current outcome, including reconciliation after a
    // lost acknowledgement. No per-row provider call and no organization-wide view.
    private List<Row> rows(String actor,String tenant,String before,String card,String fingerprint,int limit) {
        return rows(actor,tenant,before,card,fingerprint,limit,null,"");
    }

    private List<Row> rows(String actor,String tenant,String before,String card,String fingerprint,int limit,
                           AgentConnections.Scope grant,String channel) {
        String query="""
                select a.*,t.name as organization,coalesce(p.state,j.state,e.state,'UNKNOWN') as outcome,
                    coalesce(p.identity_hash,e.identity_hash) as original_identity,
                    e.deadline,j.expires_at,j.lease_until,p.due_at
                from team_agent_delivery a
                join team_tenant t on t.id=a.tenant_id
                join team_member m on m.tenant_id=a.tenant_id and m.username=a.username
                    and m.version=a.member_version and m.enabled=true
                join user_account u on u.username=a.username and u.session_version=a.session_version and u.enabled=true
                left join team_agent_exchange e on e.id=a.job_id and e.tenant_id=a.tenant_id
                    and e.username=a.username and e.operation=a.operation and a.source in ('ISSUES','PROJECTS','SEND_MAIL')
                left join team_wetask_personal_action p on p.id=a.job_id and p.tenant_id=a.tenant_id
                    and p.actor=a.username and a.source='TODOS'
                left join team_device_job j on j.id=a.job_id and j.work_scope=a.tenant_id and j.kind='SEND' and a.source='SEND_WELINK'
                where a.username=? and a.created_at>?
                """;
        var now=Instant.now();
        var params=new ArrayList<Object>(List.of(actor,Timestamp.from(now.minusSeconds(86400))));
        if (!tenant.isEmpty()) { query+=" and a.tenant_id=?"; params.add(tenant); }
        if (!card.isEmpty()) { query+=" and a.card_id=?"; params.add(card); }
        if (!fingerprint.isEmpty()) { query+=" and a.fingerprint=?"; params.add(fingerprint); }
        if (grant!=null) {
            var allow=new ArrayList<String>();
            if ((channel.isEmpty() || channel.equals("MAIL")) && grant.sources().contains("MAIL"))
                allow.add("a.source='SEND_MAIL'");
            if (channel.isEmpty() || channel.equals("WETASK")) {
                for (String key:List.of("TODOS","PROJECTS","ISSUES")) if (grant.sources().contains(key)) {
                    allow.add("a.source=?");
                    params.add(key);
                }
            }
            if ((channel.isEmpty() || channel.equals("WELINK")) && grant.sources().contains("MESSAGE")) {
                allow.add("(a.source='SEND_WELINK' and j.device_id=?)");
                params.add(grant.device());
            }
            if (allow.isEmpty()) throw denied();
            query+=" and ("+String.join(" or ",allow)+")";
        }
        if (!before.isEmpty()) {
            var cursor=db.queryForList("select created_at from team_agent_delivery where username=? and card_id=?",
                    Timestamp.class,actor,before).stream().findFirst()
                    .orElseThrow(()->new IllegalArgumentException("回执已过期，请刷新列表"));
            query+=" and (a.created_at<? or (a.created_at=? and a.card_id<?))";
            params.addAll(List.of(cursor,cursor,before));
        }
        params.add(limit);
        return db.query(query+" order by a.created_at desc,a.card_id desc limit ?",(r,n)->{
            String source=r.getString("source"), state=WeTaskPersonalActions.publicState(r.getString("outcome"));
            var deadline=r.getTimestamp("deadline");
            if (deadline!=null && !deadline.toInstant().isAfter(now)) {
                if ("LEASED".equals(state)) state="UNCERTAIN";
                else if ("QUEUED".equals(state)) state="EXPIRED";
            }
            if ("SEND_WELINK".equals(source)) {
                if ("RUNNING".equals(state) && !r.getTimestamp("lease_until").toInstant().isAfter(now)) state="UNCERTAIN";
                if ("QUEUED".equals(state) && !r.getTimestamp("expires_at").toInstant().isAfter(now)) state="EXPIRED";
            }
            if ("TODOS".equals(source) && "LEASED".equals(state) && !r.getTimestamp("due_at").toInstant().isAfter(now))
                state="UNCERTAIN";
            var item=new Item(r.getString("card_id"),r.getString("organization"),r.getString("operation"),
                    r.getObject("progress",Integer.class),r.getTimestamp("created_at").toInstant(),state,
                    "QUEUED".equals(state) && !"TODOS".equals(source));
            return new Row(r.getString("tenant_id"),r.getString("job_id"),source,r.getString("original_identity"),
                    "\n"+r.getInt("member_version")+"\n"+r.getInt("session_version"),item);
        },params.toArray());
    }

    private boolean owned(Row row,String actor) {
        if ("SEND_WELINK".equals(row.source())) return true;
        try {
            String employee="SEND_MAIL".equals(row.source()) ? policy.employeeId(row.tenant(),actor)
                    : policy.weTaskEmployee(row.tenant(),actor);
            return hash(employee+row.expected()).equals(row.identity());
        }
        catch (AccessDeniedException unavailable) { return false; }
    }

    // A history lookup can explain outcomes, never serve as the proof required
    // to continue an approved plan. No card ids, names, recipients or free text.
    String summary(String tenant,AgentConnections.Scope grant,String channel) {
        String actor=ActorContext.current();
        var entries=rows(actor,tenant,"","","",9,grant,channel);
        var lines=entries.stream().limit(8).filter(row->owned(row,actor)).map(Row::item)
                .map(i->i.submittedAt()+" "+i.action()+(i.progress()==null?"":" "+i.progress()+"%")+" "+i.state()).toList();
        return "近24小时本人已确认操作，按提交时间倒序，最多8项。仅 SENT 或 SUCCEEDED 有成功回执，不能推断具体收件人或工单。"
                +(entries.size()>8?"还有更早的操作。":"")
                +(lines.isEmpty()?"此范围未查到可核对记录。":"\n"+String.join("\n",lines));
    }

    @GetMapping
    public Page list(@RequestParam(defaultValue="") String tenant,@RequestParam(defaultValue="") String before) {
        String actor=directory.actor();
        if (tenant.length()>64 || before.length()>64) throw denied();
        var found=rows(actor,tenant,before,"","",21);
        var visible=found.stream().limit(20).filter(r->owned(r,actor)).map(Row::item).toList();
        return new Page(actor,visible,found.size()>20?found.get(19).item().id():"");
    }

    @Transactional
    @PostMapping(value="/{id}/cancel",consumes="application/json")
    public Item cancel(@PathVariable String id,@RequestBody Cancel command) {
        String actor=directory.actor();
        if (!command.confirmed() || !id.matches("review-[a-f0-9-]{36}")) throw denied();
        var row=rows(actor,"","",id,"",1).stream().filter(r->owned(r,actor)).findFirst()
                .orElseThrow(TeamDirectory::denied);
        var item=row.item();
        if ("CANCELLED".equals(item.state())) return item;
        if (!item.cancellable()) throw new IllegalStateException("任务已领取或结束，无法取消。请核对回执。");
        if ("SEND_WELINK".equals(row.source())) devices.cancel(row.tenant(),row.job());
        else if (db.update("""
                update team_agent_exchange set state='CANCELLED',payload=''
                  where id=? and username=? and tenant_id=? and state='QUEUED' and deadline>current_timestamp
                """,row.job(),actor,row.tenant())!=1)
            throw new IllegalStateException("任务已领取或结束，无法取消。请核对回执。");
        return new Item(id,item.organization(),item.action(),item.progress(),item.submittedAt(),"CANCELLED",false);
    }

    @Scheduled(fixedDelay=3600000)
    void expire() {
        var now=Instant.now();
        db.update("delete from team_agent_delivery a where a.created_at<=? or (a.created_at<=? and not "+PENDING+")",
                Timestamp.from(now.minusSeconds(30L*86400)),Timestamp.from(now.minusSeconds(86400)));
    }
}
