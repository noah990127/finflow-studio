package com.finflow.studio.teamops;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/teamops/{tenant}/transcriptions")
public class TeamTranscriptionController {
    private final TeamTranscriptions queue;
    private final ObjectMapper json;

    TeamTranscriptionController(TeamTranscriptions queue, ObjectMapper json) {
        this.queue = queue;
        this.json = json;
    }

    record Change(String requestId) {}

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<Map<String,String>> submit(@PathVariable String tenant, @RequestParam("file") MultipartFile file,
                                              @RequestParam String request) {
        TeamMeetings.Request input;
        try {
            input = json.readValue(request, TeamMeetings.Request.class);
            if (input == null) throw new IllegalArgumentException();
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("会议参数格式无效");
        }
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                .body(Map.of("id", queue.submit(tenant, input, file)));
    }

    @GetMapping
    ResponseEntity<List<TeamTranscriptions.Status>> list(@PathVariable String tenant) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(queue.list(tenant));
    }

    @PostMapping("/{id}/resume")
    void resume(@PathVariable String tenant, @PathVariable String id, @RequestBody Change change) {
        queue.change(tenant, id, change.requestId(), false);
    }

    @PostMapping("/{id}/cancel")
    void cancel(@PathVariable String tenant, @PathVariable String id, @RequestBody Change change) {
        queue.change(tenant, id, change.requestId(), true);
    }
}
