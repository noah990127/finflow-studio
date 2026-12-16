package com.finflow.studio.teamops;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/teamops/inbox")
public class TeamInboxController {
    private final TeamInbox inbox;

    public TeamInboxController(TeamInbox inbox) {
        this.inbox = inbox;
    }

    @GetMapping
    ResponseEntity<TeamInbox.Page> list(@RequestParam(defaultValue="ALL") String filter,
                                        @RequestParam(defaultValue="1") int page,
                                        @RequestParam(defaultValue="20") int size,
                                        @RequestParam(defaultValue="0") int decisionPage,
                                        @RequestParam(defaultValue="false") boolean countsOnly) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(inbox.list(filter, page, size, decisionPage, countsOnly));
    }

    @GetMapping("/revision")
    ResponseEntity<Map<String,String>> revision() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("revision", inbox.revision()));
    }
}
