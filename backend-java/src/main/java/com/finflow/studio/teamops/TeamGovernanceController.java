package com.finflow.studio.teamops;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

import static com.finflow.studio.teamops.TeamDirectory.blank;

/** The audit projection deliberately excludes domain payloads, prompts, files, request IDs and credentials. */
@RestController
@RequestMapping("/api/teamops/{tenant}/governance")
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class TeamGovernanceController {
    public record Filters(String kind, String actor, String action, String outcome, String ref,
                          LocalDate from, LocalDate through) {}
    public record Export(Filters filters, String requestId,
                         @JsonDeserialize(using = TeamDecisions.Confirmation.class) boolean confirmed) {}
    public record Item(String id, Instant createdAt, String kind, String actor, String action, String ref,
                       String outcome, Long elapsedMs, Integer policyVersion, String inputSummary,
                       String modelName, String modelHash, Long inputTokens, Long outputTokens, Long cachedTokens,
                       BigDecimal inputPrice, BigDecimal outputPrice, BigDecimal estimatedCny, Instant finishedAt) {}
    public record Page(List<Item> items, boolean more) {}
    public record Replay(Item record, List<Item> history, boolean earlier, Map<String,TeamGovernance.Policy> policy) {}
    public record Download(Instant exportedAt, String tenant, String zone, List<Item> items) {}

    private static final int SIZE = 25, MAX_EXPORT = 5000;
    private final TeamGovernance governance;
    private final JdbcClient jdbc;
    private final TeamNoticePolicy notice;
    private final TeamEvents events;
    private final ObjectMapper mapper;

    public TeamGovernanceController(TeamGovernance governance, JdbcClient jdbc, TeamNoticePolicy notice,
                                    TeamEvents events, ObjectMapper mapper) {
        this.governance = governance;
        this.jdbc = jdbc;
        this.notice = notice;
        this.events = events;
        this.mapper = mapper;
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @GetMapping
    public ResponseEntity<TeamGovernance.Overview> policies(@PathVariable String tenant) {
        return noStore(governance.overview(tenant));
    }

    @Transactional
    @PostMapping("/policy")
    public ResponseEntity<TeamGovernance.Overview> save(@PathVariable String tenant, @RequestBody TeamGovernance.Edit edit) {
        return noStore(governance.save(tenant,edit));
    }

    @GetMapping("/audit")
    public ResponseEntity<Page> audit(@PathVariable String tenant, @ModelAttribute Filters filters,
                                      @RequestParam(defaultValue="1") int page) {
        governance.admin(tenant);
        if (page < 1 || page > 1_000_000) throw new IllegalArgumentException("无效页码");
        return noStore(search(tenant,filters,"",SIZE,(page-1)*SIZE,null));
    }

    @GetMapping("/audit/{id}")
    public ResponseEntity<Replay> replay(@PathVariable String tenant, @PathVariable String id) {
        governance.admin(tenant);
        if (blank(id).isEmpty()) throw TeamDirectory.denied();
        var found = search(tenant,new Filters(null,null,null,null,null,null,null),id,1,0,null);
        if (found.items.isEmpty()) throw TeamDirectory.denied();
        var item = found.items.getFirst();
        // A read-only trace, never dispatch the original tool or deserialize a stored command.
        var policy = new LinkedHashMap<String,TeamGovernance.Policy>();
        if ("agent_policy".equals(item.kind)) {
            var details = jdbc.sql("""
                    select details from team_event where tenant_id=? and id=? and kind='agent_policy'
                    """).params(tenant,item.id).query(String.class).single();
            var change = mapper.readTree(details);
            for (var field : List.of("before","after"))
                policy.put(field,mapper.treeToValue(change.path(field),TeamGovernance.Policy.class));
        }
        Page trace = new Page(List.of(),false);
        if (!item.ref.isBlank() && !"agent".equals(item.kind)) {
            trace = search(tenant,new Filters(item.kind,null,null,null,item.ref,null,null),"",50,0,item.createdAt);
        }
        return noStore(new Replay(item,trace.items,trace.more,policy));
    }

    @Transactional
    @PostMapping("/export")
    public ResponseEntity<Download> download(@PathVariable String tenant, @RequestBody Export request) {
        governance.admin(tenant);
        if (!request.confirmed || request.filters == null) throw new IllegalArgumentException("请确认导出范围");
        var rows = search(tenant,request.filters,"",MAX_EXPORT,0,null);
        if (rows.more) throw new IllegalArgumentException("超过 5000 条，请按日期或操作人缩小范围");
        if (events.begin(tenant,request.requestId,request) != null)
            throw new IllegalStateException("此导出请求已处理，请重新确认导出");
        governance.admin(tenant);
        String id = UUID.randomUUID().toString();
        events.emit(tenant,request.requestId,"audit",id,"EXPORT",Map.of("count",rows.items.size()),List.of());
        return noStore(new Download(Instant.now(),tenant,notice.zone().getId(),rows.items));
    }

    // Common projection for old and new calls. Use typed NULLs for H2 and PostgreSQL.
    private static final String SOURCE = """
            select * from (
                select id,created_at,kind,actor,action,aggregate_id as ref,'OK' as outcome,
                    cast(null as bigint) as elapsed_ms,cast(null as integer) as policy_version,
                    cast(null as varchar(160)) as input_summary,cast(null as varchar(160)) as model_name,
                    cast(null as varchar(64)) as model_hash,cast(null as bigint) as input_tokens,
                    cast(null as bigint) as output_tokens,cast(null as bigint) as cached_tokens,
                    cast(null as numeric(14,6)) as input_price,cast(null as numeric(14,6)) as output_price,
                    cast(null as numeric(24,10)) as estimated_cny,cast(null as timestamp with time zone) as finished_at
                from team_event where tenant_id=:tenant and kind<>''
                union all
                select id,created_at,'agent',actor,tool_name,id,
                    case when outcome='RUNNING' and created_at<:old then 'UNKNOWN' else outcome end,
                    elapsed_ms,policy_version,
                    input_summary,model_name,model_hash,input_tokens,output_tokens,cached_tokens,
                    input_price,output_price,estimated_cny,finished_at
                from team_tool_call where tenant_id=:tenant
            ) a where 1=1
            """;

    private Page search(String tenant, Filters f, String id, int limit, int offset, Instant stop) {
        var args = new HashMap<String,Object>();
        args.put("tenant",tenant);
        args.put("old",Timestamp.from(Instant.now().minusSeconds(600)));
        StringBuilder sql = new StringBuilder(SOURCE);
        Map.of("kind",blank(f.kind),"actor",blank(f.actor),"action",blank(f.action),
                "outcome",blank(f.outcome),"ref",blank(f.ref),"id",id).forEach((key,value) -> {
            if (value.isEmpty()) return;
            if (value.length()>128 || value.indexOf(0)>=0) throw new IllegalArgumentException("筛选条件过长");
            sql.append(" and ").append(key).append("=:").append(key);
            args.put(key,value);
        });
        if (f.from != null) {
            sql.append(" and created_at>=:since");
            args.put("since",Timestamp.from(f.from.atStartOfDay(notice.zone()).toInstant()));
        }
        if (f.through != null) {
            if (f.from != null && f.through.isBefore(f.from)) throw new IllegalArgumentException("结束日期不能早于开始日期");
            sql.append(" and created_at<:until");
            args.put("until",Timestamp.from(f.through.plusDays(1).atStartOfDay(notice.zone()).toInstant()));
        }
        if (stop != null) {
            sql.append(" and created_at<=:stopAt");
            args.put("stopAt",Timestamp.from(stop));
        }
        sql.append(" order by created_at desc,id desc limit :size offset :skip");
        args.put("size",limit+1);
        args.put("skip",offset);
        var rows = jdbc.sql(sql.toString()).params(args).query((r,n) -> {
            var end = r.getTimestamp("finished_at");
            String outcome = r.getString("outcome");
            var start = r.getTimestamp("created_at").toInstant();
            return new Item(r.getString("id"), start,r.getString("kind"),r.getString("actor"),
                    r.getString("action"),r.getString("ref"),outcome,r.getObject("elapsed_ms",Long.class),
                    r.getObject("policy_version",Integer.class),r.getString("input_summary"),r.getString("model_name"),
                    r.getString("model_hash"),r.getObject("input_tokens",Long.class),r.getObject("output_tokens",Long.class),
                    r.getObject("cached_tokens",Long.class),r.getBigDecimal("input_price"),r.getBigDecimal("output_price"),
                    r.getBigDecimal("estimated_cny"),end == null ? null : end.toInstant());
        }).list();
        return new Page(rows.subList(0,Math.min(limit,rows.size())),rows.size() > limit);
    }
}
