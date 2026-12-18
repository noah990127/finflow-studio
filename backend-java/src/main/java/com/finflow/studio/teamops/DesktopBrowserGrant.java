package com.finflow.studio.teamops;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/** Internal browser-pool introspection only. Never accepts cookies or a desktop bearer as authority. */
@RestController
class DesktopBrowserGrant {
    private final TeamDevices devices;
    private final String token;

    DesktopBrowserGrant(TeamDevices devices,@Value("${BROWSER_AGENT_TOKEN:}") String token) {
        this.devices=devices;
        this.token=token;
    }

    record Check(String actor,String digest) {}

    @PostMapping(value="/internal/desktop/browser",consumes="application/json")
    Map<String,Object> verify(@RequestHeader("Authorization") String authorization, @RequestBody Check request,
                              HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if (token.length()<32 || !MessageDigest.isEqual(("Bearer "+token).getBytes(StandardCharsets.UTF_8),
                authorization.getBytes(StandardCharsets.UTF_8))) throw TeamDevices.invalid();
        if (request.digest()!=null && !request.digest().matches("[a-f0-9]{64}")) throw TeamDevices.invalid();
        return devices.browserDevice(request.actor(),request.digest()).<Map<String,Object>>map(d->Map.of(
                "owner",d.owner().actor(),"device",d.id(),"tenant",d.owner().tenant(),
                "expires",d.expiresAt().getEpochSecond())).orElse(Map.of());
    }
}
