package com.finflow.studio.assistant;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/projects/{projectId}/works/{sessionId}/implementation")
public class FixedWorkController {
    private final FixedWorkService works;
    public FixedWorkController(FixedWorkService works) { this.works = works; }
    @PutMapping
    FixedWorkService.Definition publish(@PathVariable String projectId, @PathVariable String sessionId, @RequestBody java.util.Map<String,Object> request) {
        return works.publishDefinition(projectId,sessionId,request);
    }
    @GetMapping
    FixedWorkService.State state(@PathVariable String projectId, @PathVariable String sessionId) {
        return works.state(projectId, sessionId);
    }
    @GetMapping("/preflight")
    FixedWorkService.Preflight preflight(@PathVariable String projectId, @PathVariable String sessionId) {
        return works.preflight(projectId, sessionId);
    }
    @PostMapping("/check-repair")
    FixedWorkService.RepairResult checkAndRepair(@PathVariable String projectId, @PathVariable String sessionId,
                                                @RequestBody FixedWorkService.RepairRequest request) {
        return works.checkAndRepair(projectId,sessionId,request);
    }
    @PostMapping("/runs")
    FixedWorkService.Run start(@PathVariable String projectId, @PathVariable String sessionId, @RequestBody FixedWorkService.Start request) {
        return works.start(projectId, sessionId, request);
    }
    @GetMapping("/versions")
    java.util.List<FixedWorkService.Revision> versions(@PathVariable String projectId,@PathVariable String sessionId) {
        return works.versions(projectId,sessionId);
    }
    @GetMapping("/versions/{definitionId}")
    FixedWorkService.Definition definition(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String definitionId) {
        return works.definition(projectId, sessionId, definitionId);
    }
    @PostMapping("/runs/{runId}/cancel")
    void cancel(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String runId) {
        works.cancel(projectId, sessionId, runId);
    }
    @PostMapping("/runs/{runId}/resume")
    FixedWorkService.Run resume(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String runId, @RequestBody FixedWorkService.Resume request) {
        return works.resume(projectId,sessionId,runId,request);
    }
    @GetMapping("/runs/{runId}/downloads")
    java.util.List<FixedWorkService.SavedDownload> downloads(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String runId) {
        return works.savedDownloads(projectId, sessionId, runId);
    }
    @GetMapping("/runs/{runId}/turn-usage")
    FixedWorkService.TurnUsage turnUsage(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String runId) {
        return works.turnUsage(projectId,sessionId,runId);
    }
    @GetMapping("/runs/{runId}/usage")
    java.util.List<RunObservations.Usage> usage(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String runId) {
        return works.usage(projectId,sessionId,runId);
    }
    @GetMapping("/runs/{runId}/details")
    java.util.Map<String, Object> details(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String runId) {
        return works.executionDetails(projectId, sessionId, runId);
    }
    @GetMapping("/runs/{runId}/progress")
    java.util.List<java.util.Map<String,Object>> progress(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String runId) {
        return works.executionProgress(projectId, sessionId, runId);
    }
    public record InteractionRequest(String taskId, int promptId) { }
    @PostMapping("/runs/{runId}/interaction/{action}")
    void interact(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String runId,
                  @PathVariable String action, @RequestBody InteractionRequest request) {
        works.controlInteraction(projectId, sessionId, runId, request.taskId(), request.promptId(), action);
    }
}
