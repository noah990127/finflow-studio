package com.finflow.studio.teamops;

import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("/api/teamops/{tenant}/tasks/{id}")
public class TeamEvidenceController {
    private final TeamEvidence evidence;

    public TeamEvidenceController(TeamEvidence evidence) { this.evidence = evidence; }

    @GetMapping("/outputs")
    ResponseEntity<TeamEvidence.Outputs> outputs(@PathVariable String tenant, @PathVariable String id,
            @RequestParam String projectId, @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "1") int page) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(evidence.outputs(tenant,id,projectId,q,page));
    }

    @GetMapping("/evidence/{version}")
    ResponseEntity<byte[]> download(@PathVariable String tenant, @PathVariable String id, @PathVariable long version,
                                    @RequestParam(defaultValue="0") int index) {
        var file = evidence.download(tenant,id,version,index);
        var disposition = ContentDisposition.attachment().filename(file.attachment().name(), StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION,disposition.toString())
                .header("X-Content-Type-Options","nosniff")
                .header("Content-Security-Policy","default-src 'none'; sandbox")
                .contentType(MediaType.APPLICATION_OCTET_STREAM).body(file.bytes());
    }
}
