package com.finflow.studio.assistant;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/assistant/task-auto-drafts")
public class TeamDraftController {
    private final TeamDraftPolicy policy;
    public TeamDraftController(TeamDraftPolicy policy) { this.policy=policy; }

    @GetMapping
    public ResponseEntity<TeamDraftPolicy.View> view() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(policy.view());
    }

    @PostMapping
    public ResponseEntity<TeamDraftPolicy.View> save(@RequestBody TeamDraftPolicy.Save request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(policy.save(request));
    }
}
