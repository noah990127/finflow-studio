package com.finflow.studio.teamops;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.finflow.studio.teamops.TeamDirectory.*;
import static com.finflow.studio.teamops.TaskRules.text;

/** A fact is built only from official, readable sources. No recording, private output or attachment content. */
@Service
public class TeamReportSources {
    public enum Kind { TASK, MEETING, DECISION, OBJECTIVE }
    public record Key(Kind kind, String id, long version, Instant updatedAt) {}
    public record Fact(Key key, String unitId, String projectId, String title, String status,
                       String detail, Instant dueAt) {}
    public record Section(Kind kind, long total, List<Fact> items) {}
    public record Metrics(long tasks, long accepted, long overdue, Map<String,Long> acceptedByDay) {}
    public record Result(String actor, Instant start, Instant asOf, String zone, List<Section> sections, Metrics metrics) {}
    private record Source(String sql, String searchable) {}
    private record Row(Key key, String unit, String project, String status, Instant due) {}

    // Only static column lists go into SQL. Project, search terms, keys and cursors are parameters.
    private static final Map<Kind,Source> SOURCES = Map.of(
            Kind.TASK, new Source("""
                select t.id,t.version,t.unit_id,t.project_id,t.updated_at,t.due_at,t.status,t.title,
                       t.description,t.last_note,t.progress,
                       (select count(*) from team_delivery v where v.tenant_id=t.tenant_id and v.task_id=t.id) as deliveries
                from team_task t where t.tenant_id=:tenant
                and t.status not in ('DRAFT','PENDING_CONFIRMATION','CANCELLED')
                """, "title,description,last_note"),
            Kind.MEETING, new Source("""
                select m.id,m.version,m.unit_id,m.project_id,r.created_at as updated_at,
                       cast(null as timestamp with time zone) as due_at,m.status,m.title,r.minutes_json
                from team_meeting m join team_meeting_minutes r on r.tenant_id=m.tenant_id
                     and r.meeting_id=m.id and r.version=m.version
                where m.tenant_id=:tenant and m.status='CONFIRMED'
                """, "title,minutes_json"),
            Kind.DECISION, new Source("""
                select d.id,d.version,t.unit_id,t.project_id,d.updated_at,d.due_at,d.status,
                       d.question as title,d.reason,d.result_note,d.recommendation
                from team_decision d join team_task t on t.tenant_id=d.tenant_id and t.id=d.task_id
                where d.tenant_id=:tenant and d.status<>'CANCELLED' and t.status<>'CANCELLED'
                """, "title,reason,result_note,recommendation"),
            Kind.OBJECTIVE, new Source("""
                select o.id,o.version,coalesce(p.unit_id,'') as unit_id,o.project_id,
                    case when o.source='ACCEPTED_TASKS' and a.latest>r.recorded_at then a.latest else r.recorded_at end as updated_at,
                    r.due_at,o.source as status,r.name as title,r.target,o.unit,r.has_report,
                    case when o.source='ACCEPTED_TASKS' then coalesce(a.total,0) else r.actual end as actual
                from team_objective o join team_project p on p.tenant_id=o.tenant_id and p.id=o.project_id
                join team_objective_revision r on r.tenant_id=o.tenant_id and r.objective_id=o.id and r.version=o.version
                left join (select project_id,count(*) as total,max(updated_at) as latest
                           from team_task where tenant_id=:tenant and status='ACCEPTED' group by project_id) a
                         on a.project_id=o.project_id
                where o.tenant_id=:tenant and r.action<>'ARCHIVE'
                ""","title")
    );
    private final JdbcClient db;
    private final TaskQuery tasks;
    private final TeamMeetings meetings;
    private final TeamDecisions decisions;
    private final TeamNoticePolicy policy;
    private final ObjectMapper json;

    public TeamReportSources(JdbcClient db, TaskQuery tasks, TeamMeetings meetings, TeamDecisions decisions,
                             TeamNoticePolicy policy, ObjectMapper json) {
        this.db=db;
        this.tasks=tasks;
        this.meetings=meetings;
        this.decisions=decisions;
        this.policy=policy;
        this.json=json;
    }

    private static Instant instant(ResultSet r, String column) throws SQLException {
        var t=r.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    private static Row row(Kind kind, ResultSet r) throws SQLException {
        return new Row(new Key(kind,r.getString("id"),r.getLong("version"),instant(r,"updated_at")),
                r.getString("unit_id"),r.getString("project_id"),r.getString("status"),instant(r,"due_at"));
    }

    private Set<String> visible(Scope scope, Kind kind, List<Row> rows) {
        var ids = rows.stream().map(r -> r.key.id).toList();
        return switch (kind) {
            case TASK -> tasks.visibleIds(scope,ids);
            case MEETING -> meetings.visibleIds(scope.tenant(),ids);
            case DECISION -> decisions.visibleIds(scope.tenant(),ids);
            case OBJECTIVE -> rows.stream().filter(r -> scope.inProject(r.project)
                            && ("MANUAL".equals(r.status) || scope.managedProjects().contains(r.project)))
                    .map(r -> r.key.id).collect(Collectors.toSet());
        };
    }

    private static String excerpt(String text) {
        String clean = text.strip().replaceAll("\\s+"," ");
        return clean.codePointCount(0,clean.length()) <= 160 ? clean : clean.substring(0,clean.offsetByCodePoints(0,160)) + "…";
    }

    private String minutes(String data) {
        var m=json.readValue(data,TeamIntake.Minutes.class);
        return Stream.of(Map.entry("决议",m.decisions()),Map.entry("风险",m.risks()),
                        Map.entry("事实",m.facts()),Map.entry("议题",m.topics()))
                .filter(e -> !e.getValue().isEmpty()).map(e -> e.getKey()+" · "+e.getValue().getFirst())
                .limit(2).collect(Collectors.joining(" / "));
    }

    private Fact fact(Kind kind, ResultSet r) throws SQLException {
        var info=row(kind,r);
        String detail = switch (kind) {
            case TASK -> "进度 " + r.getInt("progress") + "%" +
                    (r.getInt("deliveries") > 0 ? " · 提交 " + r.getInt("deliveries") + " 次" : "") +
                    (r.getString("last_note").isBlank() ? "" : " · " + r.getString("last_note"));
            case MEETING -> minutes(r.getString("minutes_json"));
            case DECISION -> !r.getString("result_note").isBlank() ? "执行反馈 · " + r.getString("result_note")
                    : !r.getString("reason").isBlank() ? "处理说明 · " + r.getString("reason")
                    : "建议 · " + r.getString("recommendation");
            case OBJECTIVE -> ("MANUAL".equals(info.status) && !r.getBoolean("has_report")
                    ? "待填报" : "实际 " + r.getBigDecimal("actual").stripTrailingZeros().toPlainString())
                    + " / 目标 " + r.getBigDecimal("target").stripTrailingZeros().toPlainString() + " " + r.getString("unit");
        };
        return new Fact(info.key,info.unit,info.project,r.getString("title"),info.status,excerpt(detail),info.due);
    }

    private List<Fact> hydrate(Scope scope, Kind kind, List<String> ids) {
        if (ids.isEmpty()) return List.of();
        return db.sql("select * from (" + SOURCES.get(kind).sql + ") s where id in (:ids) order by updated_at desc,id")
                .param("tenant",scope.tenant()).param("ids",ids).query((r,n) -> fact(kind,r)).list();
    }

    private class Totals {
        long tasks, accepted, overdue;
        final Map<String,Long> byDay = new TreeMap<>();
        void count(Row row, Instant now) {
            if (row.key.kind != Kind.TASK) return;
            tasks++;
            if (row.status.equals("ACCEPTED")) {
                accepted++;
                byDay.merge(row.key.updatedAt.atZone(policy.zone()).toLocalDate().toString(),1L,Long::sum);
            } else if (row.due!=null && row.due.isBefore(now)) overdue++;
        }
        Metrics result() { return new Metrics(tasks,accepted,overdue,byDay); }
    }

    Metrics metrics(List<Fact> selected, Instant at) {
        var totals = new Totals();
        for (var f:selected) totals.count(new Row(f.key,f.unitId,f.projectId,f.status,f.dueAt),at);
        return totals.result();
    }

    static final int PAGE_SIZE = 5;
    Result search(Scope scope, String projectId, String input, int days, Kind only, int page) {
        String project=text(projectId,64,"项目"), q=text(input,100,"检索词").toLowerCase(Locale.ROOT);
        if (!project.isEmpty() && !scope.inProject(project)) throw denied();
        if (!Set.of(0,1,7,30).contains(days) || page<1 || (page>1 && only==null))
            throw new IllegalArgumentException("请检查时间和页码");
        Instant now=Instant.now(), start=days==0 ? null :
                now.atZone(policy.zone()).toLocalDate().minusDays(days-1).atStartOfDay(policy.zone()).toInstant();
        var sections=new ArrayList<Section>();
        var totals=new Totals();
        // Count the full authorized set. Never page the first N raw records before applying their ACL.
        for (Kind kind : Kind.values()) {
            if (only!=null && only!=kind) continue;
            Source source=SOURCES.get(kind);
            String sql="select id,version,unit_id,project_id,updated_at,due_at,status from ("+source.sql+") s where updated_at<=:now";
            var args=new HashMap<String,Object>();
            args.put("tenant",scope.tenant());
            args.put("now",Timestamp.from(now));
            if (start!=null) { sql+=" and updated_at>=:start"; args.put("start",Timestamp.from(start)); }
            if (!project.isEmpty()) { sql+=" and project_id=:project"; args.put("project",project); }
            if (!q.isEmpty()) {
                sql+=Arrays.stream(source.searchable.split(","))
                        .map(col -> "position(:q in lower("+col+"))>0").collect(Collectors.joining(" or "," and (",")"));
                args.put("q",q);
            }
            long total=0, offset=(page-1L)*PAGE_SIZE;
            var ids=new ArrayList<String>();
            for (;;) {
                var rows=db.sql(sql+" order by updated_at desc,id limit 250").params(args)
                        .query((r,n) -> row(kind,r)).list();
                var allowed=visible(scope,kind,rows);
                for (var r:rows) {
                    if (!allowed.contains(r.key.id)) continue;
                    totals.count(r,now);
                    if (total++>=offset && ids.size()<PAGE_SIZE) ids.add(r.key.id);
                }
                if (rows.size()<250) break;
                if (!args.containsKey("cursor")) sql+=" and (updated_at<:cursor or (updated_at=:cursor and id>:last))";
                var last=rows.getLast().key;
                args.put("cursor",Timestamp.from(last.updatedAt));
                args.put("last",last.id);
            }
            sections.add(new Section(kind,total,hydrate(scope,kind,ids)));
        }
        return new Result(scope.actor(),start,now,policy.zone().toString(),sections,totals.result());
    }

    /** Rebuild the displayed facts under each actor's own rights. A correction invalidates older minutes. */
    List<Fact> load(Scope scope, List<Key> keys, boolean manager, boolean exact) {
        if (keys==null || keys.isEmpty() || keys.size()>30) throw new IllegalArgumentException("请选择 1 至 30 条来源");
        var groups = new EnumMap<Kind,Set<String>>(Kind.class);
        for (var key:keys) {
            if (key==null || key.kind==null || blank(key.id).isEmpty() || key.id.length()>64 || key.id.contains("\0")
                    || !groups.computeIfAbsent(key.kind,k->new HashSet<>()).add(key.id))
                throw new IllegalArgumentException("请检查简报引用，不可重复");
        }
        var all=new ArrayList<Fact>();
        for (var e:groups.entrySet()) {
            Kind kind=e.getKey();
            var rows=db.sql("select id,version,unit_id,project_id,updated_at,due_at,status from ("+SOURCES.get(kind).sql+") s where id in (:ids)")
                    .param("tenant",scope.tenant()).param("ids",e.getValue()).query((r,n)->row(kind,r)).list();
            if (rows.size()!=e.getValue().size() || !visible(scope,kind,rows).containsAll(e.getValue())
                    || (manager && rows.stream().anyMatch(r -> !scope.manages(r.unit,r.project)))) throw denied();
            if ((exact || kind==Kind.MEETING) && rows.stream().anyMatch(r -> !keys.contains(r.key)))
                throw new IllegalStateException("来源已更新，请重新生成简报");
            if (exact) all.addAll(hydrate(scope,kind,List.copyOf(e.getValue())));
        }
        return all;
    }
}
