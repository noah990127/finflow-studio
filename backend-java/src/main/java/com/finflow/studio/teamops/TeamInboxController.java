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
                                        @RequestParam(defaultValue="false") boolean countsOnly,
                                        @RequestParam(defaultValue="false") boolean watch,
                                        @RequestParam(defaultValue="") String since) {
        var data = inbox.read(filter,page,size,decisionPage,countsOnly,watch,since);
        if (data.isEmpty()) return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data.get());
    }

    @GetMapping("/focus")
    ResponseEntity<TeamInbox.Page> focus(@RequestParam(defaultValue="false") boolean watch,
                                         @RequestParam(defaultValue="") String since) {
        return inbox.focus(watch,since)
                .map(data -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data))
                .orElseGet(() -> ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build());
    }

    @GetMapping("/revision")
    ResponseEntity<Map<String,String>> revision() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("revision", inbox.revision()));
    }

    // Keep private search terms out of URLs, proxy access logs and browser history.
    record Search(String keyword,String filter,int page,int size,int decisionPage,String since) {}

    @PostMapping(value="/search", consumes="application/json")
    ResponseEntity<TeamInbox.Page> search(@RequestBody Search request) {
        var data = inbox.search(request.filter(), request.page(), request.size(), request.decisionPage(),
                request.since(), request.keyword());
        if (data.isEmpty()) return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data.get());
    }
}
