package com.finflow.studio.assistant;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/assistant/task-crew-session")
public class CrewTaskSessionController {
    public record Open(String tenantId,String taskId,long version,String projectId) {}
    private final CrewJobs jobs;

    public CrewTaskSessionController(CrewJobs jobs) { this.jobs=jobs; }

    @GetMapping
    public ResponseEntity<CrewJobs.TaskSession> get(@RequestParam String tenantId,@RequestParam String taskId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(jobs.lookup(tenantId,taskId));
    }

    public record Dismiss(String tenantId,String taskId,long version,String runId) {}

    @PostMapping("/dismiss")
    public ResponseEntity<CrewJobs.TaskSession> dismiss(@RequestBody Dismiss request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(jobs.dismiss(request.tenantId(),request.taskId(),request.version(),request.runId()));
    }

    @PostMapping
    public ResponseEntity<CrewJobs.TaskSession> open(@RequestBody Open request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(jobs.open(request.tenantId(),request.taskId(),request.version(),request.projectId()));
    }
}
