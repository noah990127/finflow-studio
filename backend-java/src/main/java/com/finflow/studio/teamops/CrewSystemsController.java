package com.finflow.studio.teamops;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

import static com.finflow.studio.teamops.TeamDirectory.denied;

@RestController
@RequestMapping("/api/teamops/{tenant}/crew-systems")
public class CrewSystemsController {
    private final CrewSystems systems;

    CrewSystemsController(CrewSystems systems) { this.systems=systems; }

    @ModelAttribute
    void secure(HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) throw denied();
    }

    @GetMapping
    public CrewSystems.Catalog list(@PathVariable String tenant) {
        return systems.list(tenant);
    }

    @PostMapping(value="/save",consumes="application/json")
    public CrewSystems.Catalog save(@PathVariable String tenant,@RequestBody CrewSystems.Save input) {
        return systems.save(tenant,input);
    }

    @PostMapping(value="/remove",consumes="application/json")
    public CrewSystems.Catalog remove(@PathVariable String tenant,@RequestBody CrewSystems.Change input) {
        return systems.remove(tenant,input);
    }

    @PostMapping(value="/forget",consumes="application/json")
    public CrewSystems.Catalog forget(@PathVariable String tenant,@RequestBody CrewSystems.Change input) {
        return systems.forget(tenant,input);
    }
}
