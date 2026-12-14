package com.finflow.studio.assistant;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;

@Service
public class TechnicalExecutionJournal {
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final TechnicalArtifactService artifacts;
    public TechnicalExecutionJournal(JdbcClient jdbc, ObjectMapper json, TechnicalArtifactService artifacts) {
        this.jdbc = jdbc; this.json = json; this.artifacts = artifacts;
    }
    public void begin(String run, String definition, FixedWorkDefinition implementation, FixedWorkDefinition.Step step,
                      int order, Map<String, FixedWorkService.Bound> inputs) {
        begin(run, definition, implementation, step, order, inputs, "PROMPT".equals(step.kind()));
    }
    public void begin(String run, String definition, FixedWorkDefinition implementation, FixedWorkDefinition.Step step,
                      int order, Map<String, FixedWorkService.Bound> inputs, boolean replaySafe) {
        var stage = implementation.businessStages().stream().filter(s -> s.stepIds().contains(step.id())).map(FixedWorkDefinition.BusinessStage::id).findFirst().orElse(step.id());
        // A duplicate dispatch is an error; a previous uncertain write is never silently retried.
        jdbc.sql("insert into technical_step_execution(run_id,step_id,definition_id,business_stage_id,step_order,code_hash,inputs_json,status,started_at,replay_safe) values(:run,:step,:definition,:stage,:order,:hash,:inputs,'DISPATCHING',:now,:safe)")
                .param("run", run).param("step", step.id()).param("definition", definition).param("stage", stage).param("order", order)
                .param("safe", replaySafe).param("hash", HashSupport.sha256(step.code())).param("inputs", json.writeValueAsString(inputs)).param("now", Instant.now()).update();
    }
    public void complete(String run, String step, FixedWorkService.Bound output) {
        jdbc.sql("update technical_step_execution set status='SUCCEEDED',output_json=:output,finished_at=:now where run_id=:run and step_id=:step and status='DISPATCHING'")
                .param("run", run).param("step", step).param("output", json.writeValueAsString(output)).param("now", Instant.now()).update();
    }
    public void modelProgress(String run, String step, Map<String, Object> event) {
        var safe = new LinkedHashMap<String, Object>();
        for (var key : List.of("phase", "attempt", "elapsedSeconds")) if (event.containsKey(key)) safe.put(key, event.get(key));
        safe.put("updatedAt", Instant.now().toString());
        jdbc.sql("update technical_step_execution set progress_json=:progress where run_id=:run and step_id=:step and status='DISPATCHING'")
                .param("run", run).param("step", step).param("progress", json.writeValueAsString(safe)).update();
    }
    public void interrupted(String run, String error) {
        jdbc.sql("update technical_step_execution set status='FAILED',error=:error,finished_at=:now where run_id=:run and status='DISPATCHING' and replay_safe=true")
                .param("run", run).param("error", error.isBlank() ? "本步未完成；可安全继续执行" : error).param("now", Instant.now()).update();
        jdbc.sql("""
                update technical_step_execution set status='FAILED',error=:error,finished_at=:now
                where run_id=:run and status='DISPATCHING' and step_id in (
                    select c.step_id from guided_checkpoint c join guided_attempt_observation a on a.task_id=c.task_id
                    where c.run_id=:run and a.outcome='BEFORE_ACTION')
                """).param("run",run).param("error",error).param("now",Instant.now()).update();
        jdbc.sql("update technical_step_execution set status='NEEDS_VERIFICATION',error=:error,finished_at=:now where run_id=:run and status='DISPATCHING'")
                .param("run", run).param("error", "本轮中断或调用未返回明确结果；不得自动重复提交").param("now", Instant.now()).update();
    }
    public List<Map<String, Object>> entries(String run) {
        return jdbc.sql("select * from technical_step_execution where run_id=:run order by step_order")
                .param("run", run).query((rs, row) -> {
                    var value = new LinkedHashMap<String, Object>();
                    for (var field : List.of("step_id", "definition_id", "business_stage_id", "code_hash", "status", "error")) value.put(field, rs.getString(field));
                    value.put("progress", json.readValue(rs.getString("progress_json"), Map.class));
                    value.put("replaySafe", rs.getBoolean("replay_safe"));
                    value.put("inputs", json.readValue(rs.getString("inputs_json"), Map.class));
                    value.put("output", json.readValue(rs.getString("output_json"), Map.class));
                    value.put("startedAt", rs.getTimestamp("started_at").toInstant().toString());
                    value.put("finishedAt", rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toInstant().toString());
                    return (Map<String, Object>) value;
                }).list();
    }
    public void archive(String project, String run) {
        artifacts.save(project, "EXECUTION", run, "@journal", "执行记录-" + run.substring(0, 8) + ".json",
                json.writeValueAsString(Map.of("version", 1, "runId", run, "steps", entries(run))));
    }
}
