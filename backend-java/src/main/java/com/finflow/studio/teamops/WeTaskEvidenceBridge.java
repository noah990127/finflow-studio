package com.finflow.studio.teamops;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

import static com.finflow.studio.teamops.TeamDirectory.denied;

/** A tenant/provider-specific connector can answer a single read lease, never a user-selected recipient. */
@RestController
@RequestMapping(value="/internal/teamops/{tenant}/{provider:outlook|wetask}/evidence",consumes="application/json")
public class WeTaskEvidenceBridge {
    private final WeTaskResearch research;
    private final EnterprisePolicy policy;
    WeTaskEvidenceBridge(WeTaskResearch research,EnterprisePolicy policy) {
        this.research=research;
        this.policy=policy;
    }

    public record Receipt(String leaseId,String state,String verifiedEmployeeId,String projectKey,String excerpt) {}

    @ModelAttribute
    void protect(@PathVariable String tenant,@PathVariable String provider,
                 @RequestHeader(value="Authorization",required=false) String auth,
                 HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if (request.getHeader("Cookie")!=null || request.getHeader("Origin")!=null || request.getQueryString()!=null ||
                "cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) throw denied();
        policy.authorize(tenant,provider,auth);
        if (!policy.workspace(tenant)) throw denied();
    }

    private String kind(String provider) { return "outlook".equals(provider)?"MAIL":"WETASK"; }

    @PostMapping("/claim")
    @Transactional
    public Map<String,String> claim(@PathVariable String tenant,@PathVariable String provider,
                                    @RequestBody Map<String,Object> body) {
        if (!body.isEmpty()) throw denied();
        return research.claim(tenant,kind(provider));
    }

    @PostMapping("/receipt")
    @Transactional
    public Map<String,Boolean> receipt(@PathVariable String tenant,@PathVariable String provider,@RequestBody Receipt receipt) {
        research.receipt(tenant,kind(provider),receipt);
        return Map.of("accepted",true);
    }
}
