package com.finflow.studio.teamops;

import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.finflow.studio.teamops.EnterpriseDelivery.*;

/** Browser sessions approve jobs. Per-tenant, provider-specific bridge credentials only deliver them. */
@RestController
public class EnterpriseController {
    private static final String CONNECTORS = "/api/teamops/{tenant}/connectors";
    private static final String PREVIEW = CONNECTORS + "/{provider}/{object}";
    private static final String BRIDGE = "/internal/teamops/{tenant}/{provider}";
    private final EnterprisePolicy policy;
    private final EnterpriseDelivery delivery;
    private final TeamDirectory directory;

    EnterpriseController(EnterprisePolicy policy, EnterpriseDelivery delivery, TeamDirectory directory) {
        this.policy = policy;
        this.delivery = delivery;
        this.directory = directory;
    }

    @GetMapping(CONNECTORS)
    public Map<String,Boolean> capabilities(@PathVariable String tenant) {
        directory.scope(tenant);
        var flags = new java.util.LinkedHashMap<String,Boolean>();
        for (var provider : List.of("welink","wetask","outlook")) flags.put(provider,policy.enabled(tenant,provider));
        if (policy.chatEnabled(tenant)) flags.put("chat",true);
        return flags;
    }

    @GetMapping(PREVIEW)
    public Preview preview(@PathVariable String tenant, @PathVariable String provider, @PathVariable String object) {
        return delivery.preview(tenant,provider,object);
    }

    @PostMapping(PREVIEW)
    public Preview approve(@PathVariable String tenant, @PathVariable String provider, @PathVariable String object,
                           @RequestBody Approval approval) {
        return delivery.approve(tenant,provider,object,approval);
    }

    @GetMapping(BRIDGE + "/ready")
    public Map<String,Object> ready(@PathVariable String tenant, @PathVariable String provider,
                                   @RequestHeader(value="Authorization",required=false) String auth) {
        if ("wetask".equals(provider)) policy.authorizeWeTaskRead(tenant,auth);
        else policy.authorize(tenant,provider,auth);
        return Map.of("ready",true,"provider",provider);
    }

    private void authorize(String tenant, String provider, String auth) {
        policy.authorize(tenant,provider,auth);
        if (!Set.of("outlook","wetask").contains(provider)) throw TeamDirectory.denied();
    }

    public record Claim(Job job) {}

    @PostMapping(BRIDGE + "/claim")
    public Claim claim(@PathVariable String tenant, @PathVariable String provider,
                       @RequestHeader(value="Authorization",required=false) String auth) {
        authorize(tenant,provider,auth);
        return new Claim(delivery.claim(tenant,provider));
    }

    @PostMapping(BRIDGE + "/receipt")
    public Result receipt(@PathVariable String tenant, @PathVariable String provider,
                          @RequestHeader(value="Authorization",required=false) String auth,
                          @RequestBody Receipt receipt) {
        authorize(tenant,provider,auth);
        return delivery.complete(tenant,provider,receipt,false);
    }

    @GetMapping(BRIDGE + "/uncertain")
    public Page uncertain(@PathVariable String tenant, @PathVariable String provider,
                          @RequestHeader(value="Authorization",required=false) String auth,
                          @RequestParam(defaultValue="") String after, @RequestParam(defaultValue="100") int size) {
        authorize(tenant,provider,auth);
        return delivery.uncertain(tenant,provider,after,size);
    }

    @PostMapping(BRIDGE + "/reconcile")
    public Result reconcile(@PathVariable String tenant, @PathVariable String provider,
                            @RequestHeader(value="Authorization",required=false) String auth,
                            @RequestBody Receipt receipt) {
        authorize(tenant,provider,auth);
        return delivery.complete(tenant,provider,receipt,true);
    }
}
