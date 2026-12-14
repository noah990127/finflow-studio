package com.finflow.studio.teamops;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;

@RestController
@RequestMapping("/api/teamops/{tenant}/tasks/{id}/stages")
public class TeamStagesController {
    private final TeamStages stages;
    private final ObjectMapper json;

    TeamStagesController(TeamStages stages,ObjectMapper json) {
        this.stages = stages;
        this.json = json;
    }

    @GetMapping
    public ResponseEntity<TeamStages.Plan> read(@PathVariable String tenant,@PathVariable String id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(stages.read(tenant,id));
    }

    private static final Set<String> INPUT = Set.of("action","taskVersion","version","confirmed","requestId",
            "position","stages","evidenceId","reason");
    private static boolean integer(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0;
    }

    @PostMapping
    public ResponseEntity<TeamStages.Plan> act(@PathVariable String tenant,@PathVariable String id,@RequestBody JsonNode body) {
        if (!body.isObject() || !INPUT.containsAll(body.propertyNames())
                || !integer(body.path("version")) || !integer(body.path("taskVersion"))
                || !body.path("action").isString() || !body.path("requestId").isString()
                || !body.path("confirmed").isBoolean() || !body.get("confirmed").booleanValue()
                || body.has("position") && (!integer(body.get("position")) || body.get("position").longValue()>10)
                || body.has("reason") && !body.get("reason").isString()
                || body.has("evidenceId") && !body.get("evidenceId").isString())
            throw new IllegalArgumentException("请检查阶段、版本和确认信息");
        if (body.has("stages")) {
            var steps = body.get("stages");
            if (!steps.isArray() || steps.size()>10) throw new IllegalArgumentException("请检查阶段列表");
            for (var step : steps) {
                if (step.size()!=2 || !step.path("title").isString() || !integer(step.path("weight"))
                        || step.get("weight").longValue()>100)
                    throw new IllegalArgumentException("请填写阶段名称和整数权重");
            }
        }
        var result = stages.act(tenant,id,json.convertValue(body,TeamStages.Command.class));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}
