package com.finflow.studio.teamops;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.assistant.CanvasReviews;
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
                       String projectId, String projectName, String owner, String role, String delegation, long version, String signal) {}
    public record Page(List<Item> items, long total, Map<String,Long> counts, Instant asOf, String revision,
                       TeamDecisions.PersonalPage decisions, Map<String,Long> allCounts, int canvasReviews, boolean hasTeams) {}
    private record Membership(String tenant, String role, String unit, int version, long revision, boolean hasDelegations,
                              long directoryRevision, boolean hasDeputy, boolean hasDecisions, boolean otherRoles, boolean hasReviews) {}

    private final NamedParameterJdbcTemplate db;
    private final TeamNoticePolicy policy;

    private final TeamDecisions decisions;

    public TeamInbox(NamedParameterJdbcTemplate db, TeamNoticePolicy policy, TeamDecisions decisions) {
        this.decisions = decisions;
        this.db = db;
        this.policy = policy;
    }

    private static String actor() {
        if (!ActorContext.isBound()) throw denied();
        return ActorContext.current();
    }

    // The enabled account and its memberships must be read from this transaction's snapshot.
    // A left join distinguishes an enabled user with no teams from an invalidated account.
    private List<Membership> memberships(String actor, boolean page) {
        String routes = page ? """
                , t.directory_revision,
                  exists(select 1 from team_availability w where w.tenant_id=m.tenant_id and w.deputy=:actor),
                  exists(select 1 from team_decision d where d.tenant_id=m.tenant_id
                    and (d.decider=:actor or d.requester=:actor) and d.status not in ('CLOSED','CANCELLED')),
                  (exists(select 1 from team_task v where v.tenant_id=m.tenant_id and v.reviewer=:actor
                        and v.status in ('SUBMITTED','IN_PROGRESS','RETURNED_FOR_REVISION','BLOCKED','EXTENSION_REQUESTED'))
                   or exists(select 1 from team_collaborator c where c.tenant_id=m.tenant_id and c.username=:actor)
                   or exists(select 1 from team_task g where g.tenant_id=m.tenant_id and g.creator=:actor
                        and g.status in ('DRAFT','PENDING_CONFIRMATION')))
                """ : ", 0, false, false, false ";
        var result = db.query("""
                select m.tenant_id,m.role,m.unit_id,m.version,t.revision,
                       exists(select 1 from assistant_crew_task_session x where x.owner_id=:actor and x.tenant_id=m.tenant_id)
                """ + routes + """
                , (exists(select 1 from assistant_canvas_review r where r.recipient=:actor and r.state='OPEN')
                   or exists(select 1 from assistant_canvas_review r where r.owner_id=:actor and r.state='ANSWERED'))

                from user_account a left join team_member m on m.username=a.username and m.enabled=true
                left join team_tenant t on t.id=m.tenant_id
                where a.username=:actor and a.enabled=true order by m.tenant_id
                """, Map.of("actor", actor), (rs,i) -> new Membership(rs.getString(1), rs.getString(2),
                blank(rs.getString(3)), rs.getInt(4), rs.getLong(5), rs.getBoolean(6), rs.getLong(7),
                rs.getBoolean(8), rs.getBoolean(9), rs.getBoolean(10),rs.getBoolean(11)));
        if (result.isEmpty()) throw denied();
        return result.getFirst().tenant() == null ? List.of() : result;
    }

    public String revision() {
        var actor = actor();
        var memberships = memberships(actor,false);
        return withReviews(revision(actor,memberships,Instant.now()),reviewKeys(memberships,actor));
    }

    private List<String> reviewKeys(List<Membership> memberships,String actor) {
        return memberships.stream().anyMatch(Membership::hasReviews)
                ? CanvasReviews.pendingKeys(db,actor) : List.of();
    }

    private static String withReviews(String revision,List<String> keys) {
        return keys.isEmpty()?revision:digest(new StringBuilder(revision).append("/reviews/").append(keys));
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
        return digest(value);
    }

    private static String digest(StringBuilder value) {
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
        RETURNED_FOR_REVISION("t.status='RETURNED_FOR_REVISION'"),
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
            ") d on i.relation='OWNER' and d.tenant_id=t.tenant_id and d.task_id=t.id ";
    private static final String NO_RUNS = " cross join (select cast(null as varchar(20)) as delegation) d ";
    private static final String OWNER = """
            from (select tenant_id,id,'OWNER' as relation from team_task
                  where tenant_id in (:tenants) and owner=:actor
            """;
    private static final String OTHER_ROLES = """
                union all
                select v.tenant_id,v.id,'REVIEWER' from team_task v
                where v.tenant_id in (:tenants) and v.reviewer=:actor and
                  (v.status='SUBMITTED' or (v.status in ('IN_PROGRESS','RETURNED_FOR_REVISION','BLOCKED','EXTENSION_REQUESTED')
                    and exists(select 1 from team_stage s where s.tenant_id=v.tenant_id and s.task_id=v.id
                    and s.submitted_by=v.owner and s.status='SUBMITTED')))
                union all
                select tenant_id,task_id,'COLLABORATOR' from team_collaborator
                where tenant_id in (:tenants) and username=:actor
                union all
                select tenant_id,id,'CREATOR' from team_task
                where tenant_id in (:tenants) and creator=:actor and status in ('DRAFT','PENDING_CONFIRMATION')
            """;
    private static final String DEPUTY = """
                union all
                select t.tenant_id,t.id,'DEPUTY' from team_availability dw
                join team_task t on t.tenant_id=dw.tenant_id and t.reviewer=dw.username
                where dw.tenant_id in (:tenants) and dw.deputy=:actor and dw.starts_at<=:now and dw.ends_at>:now and
                """ + TeamStaffing.DEPUTY_REVIEW;
    private static final String ROLES_JOIN = ") i join team_task t on t.tenant_id=i.tenant_id and t.id=i.id ";
    private static final String OWNER_ONLY = "from team_task t cross join (select 'OWNER' as relation) i ";
    private static final String FROM = """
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

    // On the home page bubble up the work that needs a person now. A running private AI
    // assignment should not crowd out a decision, returned draft, or request for help.
    // Sort before LIMIT and never transmit the manager's message in the preview.
    private static final String FOCUS_JOIN = """
            left join team_activity latest on i.relation='OWNER' and latest.tenant_id=t.tenant_id
              and latest.task_id=t.id and latest.version=t.version and latest.action in ('REMIND','GUIDANCE')
            """;
    private static final String FOCUS_ORDER = """
            order by case
                when i.relation in ('REVIEWER','DEPUTY') then 1
                when i.relation='CREATOR' then 7
                when t.status in ('SUBMITTED','EXTENSION_REQUESTED','REJECTED_CLAIM','UNASSIGNED')
                  or (i.relation='COLLABORATOR' and t.status not in ('IN_PROGRESS','RETURNED_FOR_REVISION')) then 9
                when d.delegation in ('REVIEW','SUBMIT_FAILED','FAILED','STALE') then 0
                when latest.action is not null then 0
                when d.delegation='RUNNING' then 8
                when t.due_at<:now or t.status='RETURNED_FOR_REVISION' then 2
                when t.status='BLOCKED' then 3
                when t.due_at<:startTomorrow then 4
                when t.status='PENDING_CLAIM' then 5
                else 6 end,
                t.priority,t.due_at nulls last,t.updated_at desc,t.tenant_id,t.id limit :size offset :offset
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

    private String responsibilities(List<Membership> memberships, Map<String,Object> args,
                                    boolean extra, boolean deputy, boolean runs) {
        return responsibilities(memberships,args,extra,deputy,runs,false);
    }

    private String responsibilities(List<Membership> memberships, Map<String,Object> args,
                                    boolean extra, boolean deputy, boolean runs, boolean focus) {
        boolean ownerOnly = !extra && !deputy;
        var roles = ownerOnly ? OWNER_ONLY : OWNER + (extra ? OTHER_ROLES : "") + (deputy ? DEPUTY : "") + ROLES_JOIN;
        return roles + FROM.formatted((runs ? WITH_RUNS : NO_RUNS) + (focus ? " " + FOCUS_JOIN : ""))
                + (ownerOnly ? " and t.tenant_id in (:tenants) and t.owner=:actor " : "") + scope(memberships,args);
    }

    // Use the same scope and roles as the all-items tab. A link alone must not hide an external
    // responsibility after a transfer, loss of project access or a change of reviewer.
    String visibleTaskKeys(Map<String,Object> args, Set<String> selected) {
        return visibleTaskKeys(args,selected,actor());
    }

    // Lease requests have connector credentials. Resolve the employee from the persisted command.
    boolean holdsAssignment(String actor,String tenant,String task) {
        var args = new HashMap<String,Object>();
        args.put("linkedTask",task);
        var visible = visibleTaskKeys(args,Set.of(tenant),actor);
        return !db.queryForList("select id from ("+visible+") a where a.id=:linkedTask",args,String.class).isEmpty();
    }

    private String visibleTaskKeys(Map<String,Object> args, Set<String> selected,String actor) {
        var active = memberships(actor,true).stream().filter(m -> selected.contains(m.tenant())).toList();
        if (active.isEmpty()) return "select tenant_id,id from team_task where 1=0";
        args.put("actor",actor);
        args.put("tenants",active.stream().map(Membership::tenant).toList());
        args.put("now",Timestamp.from(Instant.now()));
        return "select t.tenant_id,t.id " + responsibilities(active,args,active.stream().anyMatch(Membership::otherRoles),
                active.stream().anyMatch(Membership::hasDeputy),false);
    }

    public Page list(String filter, int page, int size) {
        return list(filter, page, size, 0);
    }

    public Page list(String filter, int page, int size, int decisionPage) {
        return list(filter,page,size,decisionPage,false);
    }

    public Page list(String filter, int page, int size, int decisionPage, boolean countsOnly) {
        return read(filter,page,size,decisionPage,countsOnly,false,"").orElseThrow();
    }

    // A list without a selected task can watch its own rows. Details depend on more data
    // (e.g. a predecessor, a reassignment, a decision), so they always use the wider revision.
    // Never cache authorization or a response across requests. Bound the probe even on big queues.
    private String personalRevision(String actor, List<Membership> memberships, Instant now, List<String> tenants) {
        var value = new StringBuilder("owner/").append(actor).append('/').append(now.atZone(policy.zone()).toLocalDate());
        for (var m : memberships) value.append('/').append(m.tenant()).append(':').append(m.version())
                .append(':').append(m.directoryRevision());
        if (!tenants.isEmpty()) {
            var rows = db.query("""
                    select id,version,due_at from team_task where tenant_id in (:tenants) and owner=:actor
                      and status not in ('DRAFT','PENDING_CONFIRMATION','ACCEPTED','CANCELLED')
                    order by id limit 129
                    """, Map.of("actor",actor,"tenants",tenants), (rs,i) -> {
                var due = instant(rs,"due_at");
                return rs.getString(1) + ":" + rs.getLong(2) + ":" + (due != null && due.isBefore(now));
            });
            if (rows.size() > 128) return revision(actor,memberships,now);
            for (String row : rows) value.append('/').append(row);
        }
        return digest(value);
    }

    private static final String FIELDS = """
            select t.tenant_id,o.name,t.id,t.title,t.status,t.priority,t.due_at,t.updated_at,t.progress,
                   t.unit_id,u.name,t.project_id,p.name,t.owner,i.relation,d.delegation,t.version
            """;

    private static Item item(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Item(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), instant(rs,"due_at"), instant(rs,"updated_at"),
                rs.getInt(9), rs.getString(10), blank(rs.getString(11)), rs.getString(12),
                blank(rs.getString(13)), rs.getString(14), rs.getString(15), blank(rs.getString(16)),
                rs.getLong(17),blank(rs.getString(18)));
    }

    private static String totals(String window) {
        return Arrays.stream(Filter.values()).map(f -> "count(case when " + f.condition + " then 1 end)" + window)
                .collect(Collectors.joining(","));
    }

    private static final String TOTALS = totals("");
    private static final String ROW = FIELDS + ", '' as owner_signal ";
    private static final String FIRST_PAGE = ROW + ", " + totals(" over ()") + " ";
    private static final String FOCUS_PAGE = FIELDS + ", latest.action as owner_signal, " + totals(" over ()") + " ";

    public Optional<Page> focus(boolean watch,String since) {
        return read("ALL",1,8,1,false,watch,since,"",true);
    }

    public Optional<Page> read(String filter, int page, int size, int decisionPage, boolean countsOnly,
                               boolean watch, String since) {
        return read(filter,page,size,decisionPage,countsOnly,watch,since,"",false);
    }

    static String keyword(Object value) {
        if (!(value instanceof String text) || text.isBlank() || text.length() > 100 ||
                text.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("请输入 1 到 100 个字符的待办关键词");
        return text.strip().toLowerCase(Locale.ROOT);
    }

    public Optional<Page> search(String filter,int page,int size,int decisionPage,String since,String keyword) {
        return read(filter,page,size,decisionPage,false,false,since,keyword(keyword),false);
    }

    private Optional<Page> read(String filter, int page, int size, int decisionPage, boolean countsOnly,
                                boolean watch, String since, String keyword, boolean focus) {
        if (page < 1 || size < 1 || size > 100) throw new IllegalArgumentException("每页应为 1 至 100 条，页码从 1 开始");
        Filter selected;
        try { selected = Filter.valueOf(blank(filter)); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("未知个人任务筛选条件"); }
        if (decisionPage < 0) throw new IllegalArgumentException("决策页码无效");
        String actor = actor();
        var now = Instant.now();
        var memberships = memberships(actor,true);
        var tenants = memberships.stream().map(Membership::tenant).toList();
        boolean extra = memberships.stream().anyMatch(Membership::otherRoles);
        boolean deputy = memberships.stream().anyMatch(Membership::hasDeputy);
        boolean runs = memberships.stream().anyMatch(Membership::hasDelegations);
        boolean decisionsPossible = memberships.stream().anyMatch(Membership::hasDecisions);
        boolean ownerOnly = !extra && !deputy;
        var revision = watch && ownerOnly && !runs && !decisionsPossible
                ? personalRevision(actor,memberships,now,tenants) : revision(actor,memberships,now);
        var reviews=reviewKeys(memberships,actor);
        revision=withReviews(revision,reviews);
        if (focus) revision = digest(new StringBuilder("focus/").append(revision));
        if (!keyword.isEmpty())
            revision = digest(new StringBuilder(revision).append('/').append(selected).append('/').append(page)
                    .append('/').append(size).append('/').append(decisionPage).append('/').append(keyword));
        if (revision.equals(since)) return Optional.empty();
        var counts = new LinkedHashMap<String,Long>();
        for (var f : Filter.values()) counts.put(f.name(), 0L);
        var pending = decisionsPossible ? decisions.personal(actor, tenants, countsOnly ? 0 : decisionPage, keyword)
                : new TeamDecisions.PersonalPage(0,List.of(),0);
        if (memberships.isEmpty()) return Optional.of(new Page(List.of(), 0, counts, now, revision, pending,null,0,false));

        var args = new HashMap<String,Object>();
        args.put("actor", actor);
        args.put("tenants", tenants);
        args.put("now", Timestamp.from(now));
        var today = now.atZone(policy.zone()).toLocalDate();
        args.put("startToday", Timestamp.from(today.atStartOfDay(policy.zone()).toInstant()));
        args.put("startTomorrow", Timestamp.from(today.plusDays(1).atStartOfDay(policy.zone()).toInstant()));
        var limit = today.plusDays(1L + policy.dueDays()).atStartOfDay(policy.zone());
        args.put("dueLimit", Timestamp.from(limit.toInstant()));
        var where = responsibilities(memberships,args,extra,deputy,runs,focus);
        // Resolve the whole authorized queue before matching, including linked WeTask
        // ids hidden from the separate WeTask feed. The outer badge stays unfiltered.
        var allCounts = keyword.isEmpty() ? null : new LinkedHashMap<String,Long>();
        if (allCounts != null) {
            totals(where,args,allCounts);
            args.put("term",keyword);
            where += """
                    and (position(:term in lower(t.title))>0 or position(:term in lower(o.name))>0
                      or position(:term in lower(p.name))>0 or position(:term in lower(u.name))>0
                      or exists(select 1 from team_connector_link l where l.tenant_id=t.tenant_id and l.task_id=t.id
                              and (position(:term in lower(l.external_id))>0 or position(:term in lower(l.project_key))>0)))
                    """;
        }
        args.put("size",size);
        args.put("offset",(page - 1L) * size);
        // One indexed pass returns the most common page and every badge. The window sees
        // all authorized rows before LIMIT. A genuinely empty inbox keeps zero counts.
        if (!countsOnly && page == 1 && selected == Filter.ALL) {
            var sql = focus ? FOCUS_PAGE + where + FOCUS_ORDER : FIRST_PAGE + where + ORDER;
            var rows = db.query(sql, args, (rs,i) -> {
                if (i == 0) {
                    int column = 19;
                    for (var f : Filter.values()) counts.put(f.name(),rs.getLong(column++));
                }
                return item(rs);
            });
            return Optional.of(new Page(rows,counts.get("ALL"),counts,now,revision,pending,allCounts,reviews.size(),true));
        }
        totals(where,args,counts);
        long total = counts.get(selected.name());
        List<Item> rows = countsOnly || (page - 1L) * size >= total ? List.of() :
                db.query(ROW + where + " and (" + selected.condition + ") " + ORDER, args, (rs,i) -> item(rs));
        return Optional.of(new Page(rows,total,counts,now,revision,pending,allCounts,reviews.size(),true));
    }

    private void totals(String where,Map<String,Object> args,Map<String,Long> counts) {
        db.query("select " + TOTALS + " " + where, args, rs -> {
            int i = 1;
            for (var f : Filter.values()) counts.put(f.name(), rs.getLong(i++));
        });
    }
}
