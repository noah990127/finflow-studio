package com.finflow.studio.teamops;

import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/teamops/{tenant}/notices")
public class TeamNoticeController {
    private final TeamNotices notices;

    public TeamNoticeController(TeamNotices notices) {
        this.notices = notices;
    }

    @GetMapping
    public TeamNotices.Inbox list(@PathVariable String tenant,
                                  @RequestParam(defaultValue = "1") int page,
                                  @RequestParam(defaultValue = "30") int size,
                                  @RequestParam(defaultValue = "false") boolean unreadOnly) {
        return notices.inbox(tenant, page, size, unreadOnly);
    }

    @PostMapping("/read")
    public Map<String, Boolean> read(@PathVariable String tenant, @RequestBody TeamNotices.Read request) {
        notices.read(tenant, request);
        return Map.of("read", true);
    }
}
