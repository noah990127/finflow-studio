package com.finflow.studio.assistant;

import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/browser/agent-tasks")
public class BrowserAgentController {
    private final BrowserAgentService service;
    public BrowserAgentController(BrowserAgentService service) { this.service = service; }
    public record DesktopRequest(String operation, String code) {}
    @PostMapping("/desktop")
    public Map<String,Object> desktop(@RequestBody DesktopRequest request) {
        return service.desktop(request.operation(),request.code());
    }
    @GetMapping public List<Map<String, Object>> list(@RequestParam String sessionId) { return service.list(sessionId); }
    @GetMapping("/{id}/files/{artifact}/{part}") public org.springframework.http.ResponseEntity<byte[]> download(
            @PathVariable String id, @PathVariable int artifact, @PathVariable int part) {
        var file = service.download(id, artifact, part);
        return org.springframework.http.ResponseEntity.ok().contentType(org.springframework.http.MediaType.APPLICATION_OCTET_STREAM)
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Disposition", org.springframework.http.ContentDisposition.attachment()
                        .filename(file.name(), java.nio.charset.StandardCharsets.UTF_8).build().toString())
                .body(file.bytes());
    }
    public record Reconcile(List<String> expectedStageIds) { }
    @PostMapping("/{id}/reconcile") public Map<String,Object> reconcile(@PathVariable String id, @RequestBody Reconcile body) {
        service.reconcile(id, body.expectedStageIds());
        return service.status(id);
    }
    public record Repair(String expectedDefinitionId) { }
    @PostMapping("/{id}/repair-pages") public FixedWorkService.Definition repairPages(@PathVariable String id, @RequestBody Repair body) {
        return service.repairPages(id, body.expectedDefinitionId());
    }
    public record ViewRequest(String mode) { }
    @GetMapping("/{id}/viewer") public Map<String,Object> viewerStatus(@PathVariable String id) { return service.viewer(id, "view", false); }
    @PostMapping("/{id}/viewer") public org.springframework.http.ResponseEntity<Map<String,Object>> viewerTicket(@PathVariable String id, @RequestBody ViewRequest request) {
        return org.springframework.http.ResponseEntity.ok().header("Cache-Control", "no-store").body(service.viewer(id, request.mode(), true));
    }
    public record Control(int promptId) { }
    @PostMapping("/{id}/{action}") public Map<String, Object> control(@PathVariable String id,
            @PathVariable String action, @RequestBody Control body) { return service.control(id, action, body.promptId()); }
}
