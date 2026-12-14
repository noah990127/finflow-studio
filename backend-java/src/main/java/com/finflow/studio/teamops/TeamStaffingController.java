package com.finflow.studio.teamops;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/teamops/{tenant}/availability")
class TeamStaffingController {
    private final TeamStaffing staffing;

    TeamStaffingController(TeamStaffing staffing) { this.staffing = staffing; }

    @GetMapping
    TeamStaffing.Window current(@PathVariable String tenant) { return staffing.current(tenant); }

    @GetMapping("/assignee")
    TeamStaffing.Capacity capacity(@PathVariable String tenant, @RequestParam String username,
                                   @RequestParam(defaultValue="") String unitId,
                                   @RequestParam(defaultValue="") String projectId) {
        return staffing.capacity(tenant,unitId,projectId,username);
    }

    @PostMapping
    TeamStaffing.Window save(@PathVariable String tenant, @RequestBody TeamStaffing.Change change) {
        return staffing.change(tenant,change);
    }
}
