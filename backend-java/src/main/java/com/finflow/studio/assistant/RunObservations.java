package com.finflow.studio.assistant;

import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class RunObservations {
    private final JdbcClient jdbc;
    RunObservations(JdbcClient jdbc) { this.jdbc = jdbc; }

    boolean record(String session, String run, String stage, boolean retry, Map<String,Object> event) {
        var type = event.get("type");
        if (!"model_start".equals(type) && !"usage".equals(type)) return false;
        if (!(event.get("callId") instanceof String id) || id.length() > 64) return false;
        if ("model_start".equals(type)) {
            String model = String.valueOf(event.getOrDefault("model", "unknown"));
            jdbc.sql("""
                insert into model_call_observation(id,session_id,run_id,stage,model,retry,started_at)
                values(:id,:session,:run,:stage,:model,:retry,:now) on conflict do nothing
                """).param("id",id).param("session",session).param("run",run)
                .param("stage",stage.substring(0,Math.min(stage.length(),320)))
                .param("model",model.substring(0,Math.min(model.length(),200)))
                .param("retry",retry || number(event.get("attempt"),0L)>1)
                .param("now",Instant.now()).update();
        } else {
            jdbc.sql("""
                update model_call_observation set input_tokens=:input, output_tokens=:output,
                    cached_tokens=:cached,finished_at=:now
                where id=:id and run_id=:run and session_id=:session and finished_at is null
                """).param("id",id).param("run",run).param("session",session)
                .param("input",number(event.get("inputTokens"),null),Types.BIGINT)
                .param("output",number(event.get("outputTokens"),null),Types.BIGINT)
                .param("cached",number(event.get("cachedInputTokens"),null),Types.BIGINT)
                .param("now",Instant.now()).update();
        }
        return true;
    }
    private static Long number(Object value, Long fallback) {
        if ((value instanceof Integer || value instanceof Long) && ((Number)value).longValue()>=0)
            return ((Number)value).longValue();
        return fallback;
    }

    public record Usage(String stage,String model,long calls,long observed,long input,long output,
                        long cached,long retries,long retryObserved,long retryTokens) {}
    private static final String AGGREGATE = """
        select stage,model,count(*),count(input_tokens + output_tokens),
               coalesce(sum(input_tokens),0),coalesce(sum(output_tokens),0),coalesce(sum(cached_tokens),0),
               count(case when retry then 1 end),
               count(case when retry then input_tokens + output_tokens end),
               coalesce(sum(case when retry then input_tokens + output_tokens end),0)
        from model_call_observation
        """;
    List<Usage> usage(String session,String run) {
        var rows = new java.util.ArrayList<>(grouped(jdbc.sql(AGGREGATE+" where session_id=:session and run_id=:run group by stage,model order by min(started_at),stage,model")
            .param("session",session).param("run",run)));
        rows.addAll(jdbc.sql("""
            select distinct g.stage from guided_attempt_observation g join fixed_work_run r on r.id=g.run_id
            where g.run_id=:run and r.session_id=:session and g.mode='REPLAY'
            """).param("session",session).param("run",run).query((rs,n)->new Usage(rs.getString(1),"Playwright",0,0,0,0,0,0,0,0)).list());
        return rows;
    }
    private List<Usage> grouped(JdbcClient.StatementSpec statement) {
        return statement.query((rs,n)->new Usage(rs.getString(1),rs.getString(2),rs.getLong(3),rs.getLong(4),rs.getLong(5),rs.getLong(6),rs.getLong(7),rs.getLong(8),rs.getLong(9),rs.getLong(10))).list();
    }
}
