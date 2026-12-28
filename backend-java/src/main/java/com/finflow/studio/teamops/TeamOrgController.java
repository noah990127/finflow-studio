package com.finflow.studio.teamops;

import com.finflow.studio.teamops.TeamDirectory.*;
import com.finflow.studio.teamops.TeamOrgService.*;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/teamops")
public class TeamOrgController {
    private final TeamDirectory directory;
    private final TeamOrgService service;

    private final EnterprisePolicy policy;

    public TeamOrgController(TeamDirectory directory, TeamOrgService service, EnterprisePolicy policy) {
        this.policy = policy;
        this.directory = directory;
        this.service = service;
    }

    @GetMapping("/tenants")
    List<Tenant> tenants() { return directory.tenants(); }

    @PostMapping("/tenants")
    Tenant create(@RequestBody CreateTenant request) { return service.create(request); }

    @GetMapping("/{tenant}/directory")
    Directory directory(@PathVariable String tenant) { return directory.directory(tenant); }

    @GetMapping("/{tenant}/org-history")
    Timeline timeline(@PathVariable String tenant, @RequestParam String kind, @RequestParam String key,
                      @RequestParam(required = false) java.time.Instant at, @RequestParam(defaultValue="0") int before) {
        return service.timeline(tenant,kind,key,at,before);
    }

    @PostMapping("/{tenant}/units")
    Unit unit(@PathVariable String tenant, @RequestBody EditUnit request) { return service.unit(tenant, request); }

    @PostMapping("/{tenant}/members")
    Member member(@PathVariable String tenant, @RequestBody EditMember request) { return service.member(tenant, request); }

    @PostMapping("/{tenant}/members/batch")
    List<Member> enroll(@PathVariable String tenant, @RequestBody Enroll request) { return service.enroll(tenant, request); }

    @PostMapping("/{tenant}/profile")
    Member profile(@PathVariable String tenant, @RequestBody EditProfile request) { return service.profile(tenant, request); }

    @PostMapping("/{tenant}/projects")
    Project project(@PathVariable String tenant, @RequestBody EditProject request) {
        if (policy.workspace(tenant) || service.managed(tenant,request.id())) throw new IllegalStateException("该组织的项目由 WeTask 管理，请刷新工作台后提交");
        return service.project(tenant, request);
    }
}
