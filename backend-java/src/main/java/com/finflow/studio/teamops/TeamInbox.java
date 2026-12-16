package com.finflow.studio.teamops;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static com.finflow.studio.teamops.TeamDirectory.*;
import static com.finflow.studio.teamops.TaskQuery.instant;

/** The personal workbench shows responsibilities across memberships, never a union of management dashboards. */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class TeamInbox {
    public record Item(String tenantId, String tenantName, String id, String title, String status, String priority,
                       Instant dueAt, Instant updatedAt, int progress, String unitId, String unitName,
                       String projectId, String projectName, String owner, String role, String delegation) {}
    public record Page(List<Item> items, long total, Map<String,Long> counts, Instant asOf, String revision,
                       TeamDecisions.PersonalPage decisions) {}
    private record Membership(String tenant, String role, String unit, int version, long revision, boolean hasDelegations) {}

    private final TeamDirectory directory;
    private final NamedParameterJdbcTemplate db;
    private final TeamNoticePolicy policy;

    private final TeamDecisions decisions;

    public TeamInbox(TeamDirectory directory, NamedParameterJdbcTemplate db, TeamNoticePolicy policy, TeamDecisions decisions) {
        this.decisions = decisions;
        this.directory = directory;
        this.db = db;
        this.policy = policy;
    }

    private List<Membership> memberships(String actor) {
        return db.query("""
                select m.tenant_id,m.role,m.unit_id,m.version,t.revision,
                       exists(select 1 from assistant_crew_task_session x where x.owner_id=:actor and x.tenant_id=m.tenant_id)
                from team_member m join team_tenant t on t.id=m.tenant_id
                where m.username=:actor and m.enabled=true order by m.tenant_id
                """, Map.of("actor", actor), (rs,i) -> new Membership(rs.getString(1), rs.getString(2),
                blank(rs.getString(3)), rs.getInt(4), rs.getLong(5), rs.getBoolean(6)));
    }

    public String revision() {
        var actor = directory.actor();
        return revision(actor, memberships(actor), Instant.now());
    }

    private String revision(String actor, List<Membership> memberships, Instant now) {
        // A closed tab can resume after midnight or a deadline without any database write.
        var value = new StringBuilder(actor).append('/').append(now.getEpochSecond() / 60);
        for (var m : memberships)
            value.append('/').append(m.tenant()).append(':').append(m.version()).append(':').append(m.revision());
        // The owner can leave the dialog and still see a failed run or a new deliverable. A private
        // handoff changes this digest only, without generating a team event or touching task activity.
        if (memberships.stream().anyMatch(Membership::hasDelegations))
            db.query("select d.run_id,d.delegation from (" + DELEGATION +
                            ") d where d.delegation is not null order by d.run_id",
                    Map.of("actor",actor), rs -> {
                        value.append('/').append(rs.getString(1)).append(':').append(rs.getString(2));
                    });
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private enum Filter {
        ALL("1=1"),
        REVIEW("i.relation in ('REVIEWER','DEPUTY')"),
        AI_ATTENTION("d.delegation in ('REVIEW','SUBMIT_FAILED','FAILED','STALE')"),
        CLAIM("i.relation='OWNER' and t.status='PENDING_CLAIM'"),
        OVERDUE("i.relation<>'CREATOR' and t.due_at<:now"),
        DUE("i.relation<>'CREATOR' and t.due_at>=:now and t.due_at<:dueLimit"),
        TODAY("i.relation<>'CREATOR' and t.due_at>=:startToday and t.due_at<:startTomorrow"),
        IN_PROGRESS("t.status='IN_PROGRESS'"),
        BLOCKED("t.status='BLOCKED'"),
        SUBMITTED("t.status='SUBMITTED'"),
        OWNED("i.relation='OWNER'"),
        COLLABORATING("i.relation='COLLABORATOR'"),
        DRAFT("i.relation='CREATOR'");

        final String condition;
        Filter(String condition) { this.condition = condition; }
    }

    // Pick the latest run BEFORE excluding canceled or dismissed results. Otherwise an earlier failure
    // resurfaces after a retry. Never union AI work into the inbox: it belongs to an existing owner row.
    private static final String DELEGATION = """
            select c.tenant_id,c.task_id,r.id as run_id,
                case when r.status='RUNNING' then 'RUNNING'
                     when r.attention_dismissed or r.status='CANCELED' or r.handoff='SUBMITTED' then null
                     when r.target_version<>a.version then 'STALE'
                     when r.status='FAILED' then 'FAILED'
                     when r.status='SUCCEEDED' then r.handoff end as delegation
            from assistant_crew_task_session c
            join team_task a on a.id=c.task_id and a.tenant_id=c.tenant_id and a.owner=c.owner_id
            join team_member am on am.tenant_id=c.tenant_id and am.username=c.owner_id and am.enabled
            join assistant_session s on s.id=c.session_id and s.default_user_id=c.owner_id and s.status='ACTIVE'
            join project pp on pp.id=s.project_id and pp.owner_id=c.owner_id and not pp.deleted
            join user_account au on au.username=c.owner_id and au.enabled
            join assistant_crew_run r on r.session_id=c.session_id and r.owner_id=c.owner_id
            where c.owner_id=:actor and a.status in ('PENDING_CLAIM','IN_PROGRESS','RETURNED_FOR_REVISION')
              and not a.transfer_pending and r.target_version is not null
              and r.id=(select z.id from assistant_crew_run z
                        where z.session_id=c.session_id and z.owner_id=c.owner_id and z.work_json is not null
                        order by z.created_at desc,z.id desc limit 1)
            """;

    // Each branch uses a person/tenant lookup. Owner, collaborator and reviewer are mutually
    // exclusive on a formal task; drafts are deliberately visible only through the creator branch.
    // Keep the common path free of joins to the private assistant history. The indexed
    // membership probe and the task list use the same repeatable-read snapshot.
    private static final String WITH_RUNS = " left join (" + DELEGATION +
            ") d on i.relation='OWNER' and d.tenant_id=i.tenant_id and d.task_id=i.id ";
    private static final String NO_RUNS = " cross join (select cast(null as varchar(20)) as delegation) d ";
    private static final String FROM = """
            from (
                select tenant_id,id,'OWNER' as relation from team_task
                where tenant_id in (:tenants) and owner=:actor
                union all
                select v.tenant_id,v.id,'REVIEWER' from team_task v
                where v.tenant_id in (:tenants) and v.reviewer=:actor and
                  (v.status='SUBMITTED' or (v.status in ('IN_PROGRESS','RETURNED_FOR_REVISION','BLOCKED','EXTENSION_REQUESTED')
                    and exists(select 1 from team_stage s where s.tenant_id=v.tenant_id and s.task_id=v.id
                    and s.submitted_by=v.owner and s.status='SUBMITTED')))
                union all
                select t.tenant_id,t.id,'DEPUTY' from team_availability dw
                join team_task t on t.tenant_id=dw.tenant_id and t.reviewer=dw.username
                where dw.tenant_id in (:tenants) and dw.deputy=:actor and dw.starts_at<=:now and dw.ends_at>:now and
                """ + TeamStaffing.DEPUTY_REVIEW + """
                union all
                select tenant_id,task_id,'COLLABORATOR' from team_collaborator
                where tenant_id in (:tenants) and username=:actor
                union all
                select tenant_id,id,'CREATOR' from team_task
                where tenant_id in (:tenants) and creator=:actor and status in ('DRAFT','PENDING_CONFIRMATION')
            ) i
            join team_task t on t.tenant_id=i.tenant_id and t.id=i.id
            join team_member m on m.tenant_id=t.tenant_id and m.username=:actor and m.enabled=true
            join team_tenant o on o.id=t.tenant_id
            left join team_unit u on u.tenant_id=t.tenant_id and u.id=t.unit_id
            left join team_project p on p.tenant_id=t.tenant_id and p.id=t.project_id and coalesce(p.unit_id,'')=t.unit_id
            left join team_project_member pm on pm.tenant_id=p.tenant_id and pm.project_id=p.id and pm.username=:actor
            %s
            where t.status not in ('ACCEPTED','CANCELLED')
            and (i.relation='CREATOR' or t.status not in ('DRAFT','PENDING_CONFIRMATION'))
            and (t.unit_id='' or u.id is not null)
            and (t.project_id='' or p.id is not null)
            """;

    private static final String ORDER = """
            order by case
                when i.relation in ('REVIEWER','DEPUTY') then 0
                when i.relation='OWNER' and t.status='PENDING_CLAIM' then 1
                when i.relation='CREATOR' then 6
                when t.status in ('SUBMITTED','EXTENSION_REQUESTED','REJECTED_CLAIM','UNASSIGNED')
                     or (i.relation='COLLABORATOR' and t.status not in ('IN_PROGRESS','RETURNED_FOR_REVISION')) then 7
                when t.due_at<:now then 2
                when d.delegation in ('REVIEW','SUBMIT_FAILED','FAILED','STALE') then 3
                when d.delegation='RUNNING' then 7
                when t.status='RETURNED_FOR_REVISION' then 3
                when t.status='BLOCKED' then 4
                else 5 end,
                t.priority,t.due_at nulls last,t.updated_at desc,t.id limit :size offset :offset
            """;

    // Load every relevant unit tree in one query. Scope keys are pairs: unit IDs never grant
    // access outside their tenant. A secondary membership never grants management rights.
    private String scope(List<Membership> memberships, Map<String,Object> args) {
        var trees = new HashMap<String,List<Unit>>();
        var affiliations = new HashMap<String,Set<String>>();
        db.query("""
                select u.tenant_id,u.id,u.parent_id,f.username from team_unit u
                left join team_affiliation f on f.tenant_id=u.tenant_id and f.unit_id=u.id and f.username=:actor
                where u.tenant_id in (:tenants)
                """, args, rs -> {
            var tenant = rs.getString(1);
            var id = rs.getString(2);
            trees.computeIfAbsent(tenant, key -> new ArrayList<>())
                    .add(new Unit(id,"",blank(rs.getString(3)),"",0));
            if (rs.getString(4) != null)
                affiliations.computeIfAbsent(tenant, key -> new HashSet<>()).add(id);
        });
        var managed = new ArrayList<Object[]>();
        var affiliated = new ArrayList<Object[]>();
        for (var m : memberships) {
            if (Set.of("ADMIN", "LEADER").contains(m.role())) continue;
            var units = trees.getOrDefault(m.tenant(), List.of());
            if (m.role().equals("MANAGER")) {
                for (var id : descendants(units,m.unit())) managed.add(new Object[]{m.tenant(),id});
            }
            var parents = parents(units);
            var allowed = ancestors(parents, m.unit());
            for (var id : affiliations.getOrDefault(m.tenant(), Set.of())) allowed.addAll(ancestors(parents,id));
            for (var id : allowed) affiliated.add(new Object[]{m.tenant(),id});
        }
        String supervise = "m.role in ('ADMIN','LEADER') or p.owner=:actor";
        if (!managed.isEmpty()) {
            args.put("managed", managed);
            supervise += " or (t.tenant_id,t.unit_id) in (:managed)";
        }
        String member = "t.unit_id=''";
        if (!affiliated.isEmpty()) {
            args.put("affiliated", affiliated);
            member += " or (t.tenant_id,t.unit_id) in (:affiliated)";
        }
        return " and (" + supervise + " or (i.relation not in ('CREATOR','DEPUTY') and (pm.username=:actor or (t.project_id='' and (" +
                member + "))))) ";
    }

    public Page list(String filter, int page, int size) {
        return list(filter, page, size, 0);
    }

    public Page list(String filter, int page, int size, int decisionPage) {
        return list(filter,page,size,decisionPage,false);
    }

    public Page list(String filter, int page, int size, int decisionPage, boolean countsOnly) {
        if (page < 1 || size < 1 || size > 100) throw new IllegalArgumentException("每页应为 1 至 100 条，页码从 1 开始");
        Filter selected;
        try { selected = Filter.valueOf(blank(filter)); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("未知个人任务筛选条件"); }
        String actor = directory.actor();
        var now = Instant.now();
        var memberships = memberships(actor);
        var revision = revision(actor, memberships, now);
        var counts = new LinkedHashMap<String,Long>();
        for (var f : Filter.values()) counts.put(f.name(), 0L);
        var tenants = memberships.stream().map(Membership::tenant).toList();
        var pending = decisions.personal(actor, tenants, countsOnly ? 0 : decisionPage);
        if (memberships.isEmpty()) return new Page(List.of(), 0, counts, now, revision, pending);

        var args = new HashMap<String,Object>();
        args.put("actor", actor);
        args.put("tenants", tenants);
        args.put("now", Timestamp.from(now));
        var today = now.atZone(policy.zone()).toLocalDate();
        args.put("startToday", Timestamp.from(today.atStartOfDay(policy.zone()).toInstant()));
        args.put("startTomorrow", Timestamp.from(today.plusDays(1).atStartOfDay(policy.zone()).toInstant()));
        var limit = today.plusDays(1L + policy.dueDays()).atStartOfDay(policy.zone());
        args.put("dueLimit", Timestamp.from(limit.toInstant()));
        var where = FROM.formatted(memberships.stream().anyMatch(Membership::hasDelegations) ? WITH_RUNS : NO_RUNS)
                + scope(memberships, args);
        var aggregates = Arrays.stream(Filter.values()).map(f -> "count(case when " + f.condition + " then 1 end)")
                .collect(Collectors.joining(","));
        db.query("select " + aggregates + " " + where, args, rs -> {
            int i = 1;
            for (var f : Filter.values()) counts.put(f.name(), rs.getLong(i++));
        });
        long total = counts.get(selected.name());
        long offset = (page - 1L) * size;
        if (countsOnly || offset >= total) return new Page(List.of(), total, counts, now, revision, pending);
        args.put("size", size);
        args.put("offset", offset);
        var rows = db.query("""
                select t.tenant_id,o.name,t.id,t.title,t.status,t.priority,t.due_at,t.updated_at,t.progress,
                       t.unit_id,u.name,t.project_id,p.name,t.owner,i.relation,d.delegation
                """ + where + " and (" + selected.condition + ") " + ORDER, args,
                (rs,i) -> new Item(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), instant(rs,"due_at"), instant(rs,"updated_at"),
                        rs.getInt(9), rs.getString(10), blank(rs.getString(11)), rs.getString(12),
                        blank(rs.getString(13)), rs.getString(14), rs.getString(15), blank(rs.getString(16))));
        return new Page(rows, total, counts, now, revision, pending);
    }
}
