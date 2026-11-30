package com.finflow.studio.assistant;

import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api/work-shares/{share}/messages")
public class WorkConversationController {
    private final WorkConversationService conversations;
    public WorkConversationController(WorkConversationService conversations) { this.conversations=conversations; }
    @GetMapping public List<WorkConversationService.Turn> history(@PathVariable String share) { return conversations.history(share); }
    @PostMapping public WorkConversationService.Turn send(@PathVariable String share,@RequestBody WorkSharingService.Submission request) { return conversations.send(share,request); }
}
