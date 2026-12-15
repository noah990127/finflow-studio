package com.finflow.studio.assistant;

import com.finflow.studio.assistant.AgentCrewRuns.Run;
import com.finflow.studio.assistant.AgentCrewRuns.Summary;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/assistant/sessions/{sessionId}/crew-runs")
public class AgentCrewRunController {
    public record Member(String id, int version) {}
    public record Start(List<Member> members, String input, String requestId) {}
    public record Retry(String requestId) {}

    private final AgentCrewRuns runs;

    public AgentCrewRunController(AgentCrewRuns runs) { this.runs = runs; }

    private static <T> ResponseEntity<T> privateResponse(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @GetMapping
    public ResponseEntity<List<Summary>> recent(@PathVariable String sessionId) {
        return privateResponse(runs.recent(sessionId));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Run> detail(@PathVariable String sessionId, @PathVariable String id) {
        return privateResponse(runs.get(sessionId, id));
    }

    @PostMapping
    public ResponseEntity<Run> start(@PathVariable String sessionId, @RequestBody Start input) {
        return privateResponse(runs.submit(sessionId, input.requestId(), input, null));
    }

    @PostMapping("/{id}/retry")
    public ResponseEntity<Run> retry(@PathVariable String sessionId, @PathVariable String id, @RequestBody Retry input) {
        return privateResponse(runs.submit(sessionId, input.requestId(), null, id));
    }

    @PostMapping("/{id}/cancel")
    public ResponseEntity<Run> cancel(@PathVariable String sessionId, @PathVariable String id) {
        return privateResponse(runs.cancel(sessionId, id));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String sessionId, @PathVariable String id) {
        runs.delete(sessionId, id);
    }
}
