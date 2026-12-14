package com.finflow.studio.teamops;

import org.springframework.core.io.FileSystemResource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import static com.finflow.studio.teamops.TeamMeetings.*;

@RestController
@RequestMapping("/api/teamops/{tenant}")
public class TeamMeetingController {
    private final TeamMeetings meetings;
    private final ObjectMapper json;

    public TeamMeetingController(TeamMeetings meetings, ObjectMapper json) {
        this.meetings = meetings;
        this.json = json;
    }

    @PostMapping("/intake")
    TeamIntake.Draft intake(@PathVariable String tenant, @RequestBody Request request) {
        return meetings.suggest(tenant, request);
    }

    @PostMapping("/meetings")
    Meeting capture(@PathVariable String tenant, @RequestBody Request request) {
        return meetings.create(tenant, request, null);
    }

    @PostMapping(value = "/meetings/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    Meeting upload(@PathVariable String tenant, @RequestParam("file") MultipartFile file, @RequestParam String request) {
        Request body;
        try {
            body = json.readValue(request, Request.class);
            if (body == null) throw new IllegalArgumentException();
        } catch (RuntimeException ex) { throw new IllegalArgumentException("会议参数格式无效"); }
        return meetings.create(tenant, body, file);
    }

    @GetMapping("/meetings")
    Page list(@PathVariable String tenant, @RequestParam(defaultValue = "1") int page) {
        return meetings.list(tenant, page);
    }

    @GetMapping("/meetings/{id}")
    Meeting detail(@PathVariable String tenant, @PathVariable String id) {
        return meetings.detail(tenant, id);
    }

    @PostMapping("/meetings/{id}/confirm")
    Meeting confirm(@PathVariable String tenant, @PathVariable String id, @RequestBody Confirmation request) {
        return meetings.confirm(tenant, id, request);
    }

    @GetMapping("/meetings/{id}/versions/{version}")
    Revision revision(@PathVariable String tenant, @PathVariable String id, @PathVariable int version) {
        return meetings.revision(tenant, id, version);
    }

    @GetMapping("/meetings/{id}/recording")
    ResponseEntity<FileSystemResource> recording(@PathVariable String tenant, @PathVariable String id) {
        var file = meetings.recording(tenant, id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options","nosniff")
                .contentType(MediaType.parseMediaType(file.type())).body(new FileSystemResource(file.path()));
    }
}
