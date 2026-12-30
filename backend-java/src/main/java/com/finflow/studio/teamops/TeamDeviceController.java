package com.finflow.studio.teamops;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.io.IOException;
import java.util.Map;

import static com.finflow.studio.teamops.TeamDevices.*;

/** Web actions are cookie-authenticated by AuthenticationFilter. Device transport never accepts a web cookie. */
@RestController
@RequestMapping("/api/teamops/{tenant}/devices")
class TeamDeviceController {
    record QuickPair(@JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed,
                     String challenge,String accountCheck) {}
    record PairRequest(@JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed,String meetingSource) {}
    record Approval(@JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed,String fingerprint,Grants grants) {}
    private final TeamDevices devices;
    private final TeamDeviceQueue jobs;
    private final TeamDeviceBindings bindings;
    private final TeamSeriesAutomation series;

    private final DesktopNotifications notifications;
    private final TeamDevicePackages packages;
    TeamDeviceController(TeamDevices devices,TeamDeviceQueue jobs,TeamDeviceBindings bindings,TeamSeriesAutomation series,
                         DesktopNotifications notifications,TeamDevicePackages packages) {
        this.packages=packages;
        this.notifications=notifications;
        this.series=series;
        this.devices=devices;
        this.jobs=jobs;
        this.bindings=bindings;
    }
    @ModelAttribute
    void protect(HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) throw TeamDirectory.denied();
    }
    @GetMapping
    TeamDeviceQueue.Panel list(@PathVariable String tenant) { return jobs.panel(tenant); }

    @GetMapping("/available")
    Availability available(@PathVariable String tenant) {
        if (!personal(tenant)) throw TeamDirectory.denied();
        return devices.availability();
    }

    @GetMapping("/summary")
    java.util.List<Summary> summary(@PathVariable String tenant) {
        return devices.list(devices.panelOwner(tenant));
    }

    @PostMapping(value="/quick-pair",consumes="application/json")
    Map<String,Boolean> quickPair(@PathVariable String tenant,@RequestBody QuickPair body) {
        confirmed(body.confirmed());
        devices.quickPair(tenant,body.challenge(),body.accountCheck());
        return Map.of("ok",true);
    }

    @PostMapping(value="/pairing",consumes="application/json")
    Pairing code(@PathVariable String tenant,@RequestBody PairRequest body) {
        confirmed(body.confirmed());
        return devices.pairing(tenant,body.meetingSource());
    }
    @PostMapping(value="/{id}/approve",consumes="application/json")
    Map<String,Boolean> approve(@PathVariable String tenant,@PathVariable String id,@RequestBody Approval body) {
        confirmed(body.confirmed());
        devices.approve(tenant,id,body.fingerprint(),body.grants());
        return Map.of("ok",true);
    }
    @PostMapping(value="/{id}/permissions",consumes="application/json")
    Map<String,Boolean> permissions(@PathVariable String tenant,@PathVariable String id,@RequestBody Approval body) {
        confirmed(body.confirmed());
        devices.permissions(tenant,id,body.fingerprint(),body.grants());
        return Map.of("ok",true);
    }
    @PostMapping(value="/{id}/update/check",consumes="application/json")
    Map<String,Boolean> checkUpdate(@PathVariable String tenant,@PathVariable String id,@RequestBody Map<String,Object> body) {
        check(body.keySet().equals(java.util.Set.of("confirmed","fingerprint")) && body.get("fingerprint") instanceof String,
                "请重新核对设备");
        confirmed(Boolean.TRUE.equals(body.get("confirmed")));
        devices.requestUpdate(tenant,id,(String)body.get("fingerprint"));
        return Map.of("accepted",true);
    }
    @PostMapping(value="/{id}/update/install",consumes="application/json")
    Map<String,Boolean> install(@PathVariable String tenant,@PathVariable String id,@RequestBody Map<String,Object> body) {
        check(body.keySet().equals(java.util.Set.of("confirmed","fingerprint","offer")) &&
                body.get("fingerprint") instanceof String && body.get("offer") instanceof String,"请核对设备和更新版本");
        confirmed(Boolean.TRUE.equals(body.get("confirmed")));
        devices.requestInstall(tenant,id,(String)body.get("fingerprint"),(String)body.get("offer"),packages.publishedDigest());
        return Map.of("accepted",true);
    }
    @PostMapping(value="/{id}/revoke",consumes="application/json")
    Map<String,Boolean> revoke(@PathVariable String tenant,@PathVariable String id,@RequestBody Approval body) {
        confirmed(body.confirmed());
        devices.revoke(tenant,id);
        return Map.of("ok",true);
    }
    @GetMapping("/{id}/notifications")
    DesktopNotifications.Settings notifications(@PathVariable String tenant,@PathVariable String id) {
        return notifications.settings(tenant,id);
    }
    @PostMapping(value="/{id}/notifications",consumes="application/json")
    DesktopNotifications.Settings notifications(@PathVariable String tenant,@PathVariable String id,
                                                 @RequestBody Map<String,Object> body) {
        return notifications.configure(tenant,id,body);
    }
    @PostMapping(value="/{id}/notifications/test",consumes="application/json")
    Map<String,Boolean> notificationTest(@PathVariable String tenant,@PathVariable String id,
                                         @RequestBody Map<String,Object> body) {
        notifications.test(tenant,id,body);
        return Map.of("accepted",true);
    }

    @GetMapping("/{id}/jobs/{jobId}/listing")
    TeamDeviceQueue.Listing listing(@PathVariable String tenant,@PathVariable String id,@PathVariable String jobId) {
        return jobs.listing(tenant,id,jobId);
    }
    @PostMapping(value="/{id}/jobs",consumes="application/json")
    Map<String,String> submit(@PathVariable String tenant,@PathVariable String id,@RequestBody TeamDeviceQueue.Command command) {
        return Map.of("id",jobs.submit(tenant,id,command));
    }
    @PostMapping(value="/{id}/bindings",consumes="application/json")
    Map<String,String> bind(@PathVariable String tenant,@PathVariable String id,@RequestBody TeamDeviceBindings.Bind body) {
        return Map.of("id",bindings.bind(tenant,id,body));
    }
    @GetMapping("/{id}/bindings/{bindingId}/history")
    TeamSeriesAutomation.History history(@PathVariable String tenant,@PathVariable String id,
                                         @PathVariable String bindingId,@RequestParam(defaultValue="1") int page) {
        return series.history(tenant,id,bindingId,page);
    }
    @GetMapping("/{id}/bindings/{bindingId}/recap")
    TeamSeriesAutomation.Recap recap(@PathVariable String tenant,@PathVariable String id,
                                     @PathVariable String bindingId,@RequestParam(required=false) java.time.Instant before) {
        return series.recap(tenant,id,bindingId,before);
    }
    @PostMapping(value="/{id}/bindings/{bindingId}/automation",consumes="application/json")
    Map<String,Boolean> automate(@PathVariable String tenant,@PathVariable String id,@PathVariable String bindingId,
                                 @RequestBody TeamSeriesAutomation.Edit body) {
        series.edit(tenant,id,bindingId,body);
        return Map.of("ok",true);
    }
    @PostMapping(value="/{id}/bindings/{bindingId}/remove",consumes="application/json")
    Map<String,Boolean> remove(@PathVariable String tenant,@PathVariable String id,@PathVariable String bindingId,
                               @RequestBody TeamDeviceBindings.Remove body) {
        bindings.remove(tenant,id,bindingId,body);
        return Map.of("ok",true);
    }
    @PostMapping(value="/jobs/{id}/cancel",consumes="application/json")
    Map<String,Boolean> cancel(@PathVariable String tenant,@PathVariable String id,@RequestBody Approval body) {
        confirmed(body.confirmed());
        jobs.cancel(tenant,id);
        return Map.of("ok",true);
    }
}

@RestController
@RequestMapping(value="/device/teamops",consumes="application/json")
class TeamDeviceTransport {
    private final TeamDevices devices;
    private final TeamDeviceQueue jobs;
    private final TeamDeviceResults results;
    private final TeamSeriesAutomation series;
    private final ObjectMapper json;
    private final TeamDevicePackages packages;
    private final AgentDesktopNotes notes;
    private final WeTaskResearch research;
    private final DesktopNotifications notifications;
    TeamDeviceTransport(TeamDevices devices,TeamDeviceQueue jobs,TeamDeviceResults results,ObjectMapper json,
                        DesktopNotifications notifications,
                        TeamSeriesAutomation series,TeamDevicePackages packages,WeTaskResearch research,AgentDesktopNotes notes) {
        this.notifications=notifications;
        this.notes=notes;
        this.research=research;
        this.packages=packages;
        this.series=series;
        this.devices=devices;
        this.jobs=jobs;
        this.results=results;
        this.json=json;
    }

    @ModelAttribute
    void protect(HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if (request.getHeader("Origin")!=null || request.getHeader("Cookie")!=null
                || request.getQueryString()!=null || request.getHeader("Content-Encoding")!=null) throw invalid();
    }
    private String bearer(HttpServletRequest request) {
        var headers=request.getHeaders("Authorization");
        if (!headers.hasMoreElements()) throw invalid();
        String header=headers.nextElement();
        if (headers.hasMoreElements() || header.length()>160) throw invalid();
        return header;
    }
    private <T> T read(HttpServletRequest request,Class<T> type,int limit) {
        try {
            if (request.getContentLengthLong()>limit) throw new IllegalArgumentException();
            var data=request.getInputStream().readNBytes(limit+1);
            if (data.length<=limit) {
                var reader=json.readerFor(type).with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
                if (type==Enrol.class || type==TeamSeriesAutomation.Ready.class || type==TeamSeriesAutomation.Checked.class) reader=reader.with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
                T result=reader.readValue(data);
                if (result!=null) return result;
            }
        } catch(IOException | RuntimeException ignored) {
            // Never reflect invalid fragments, user names, codes or secrets to the peer or logs.
        }
        throw new IllegalArgumentException("设备请求过大或格式不正确");
    }
    private boolean requestedMode(HttpServletRequest request,String allowed) {
        var body=read(request,Map.class,1024);
        if (body.isEmpty()) return false;
        check(Map.of("mode",allowed).equals(body),"设备运行模式或请求参数不正确");
        return true;
    }
    @PostMapping("/pair")
    Paired pair(HttpServletRequest request) {
        return devices.pair(read(request,Enrol.class,4096));
    }
    @PostMapping("/status")
    Map<String,String> status(HttpServletRequest request) {
        var auth=bearer(request);
        return Map.of("state",devices.status(auth,requestedMode(request,"STOPPED")));
    }
    @PostMapping("/notifications/poll")
    DesktopNotifications.Poll pollNotifications(HttpServletRequest request) {
        if (!read(request,Map.class,128).isEmpty()) throw invalid();
        return notifications.poll(bearer(request));
    }

    @PostMapping("/notifications/receipt")
    Map<String,Boolean> notificationReceipt(HttpServletRequest request) {
        notifications.receipt(bearer(request),read(request,Map.class,512));
        return Map.of("accepted",true);
    }

    @PostMapping("/update/check")
    Map<String,Boolean> localCheck(HttpServletRequest request) {
        if (!Map.of("confirmed",true).equals(read(request,Map.class,128))) throw invalid();
        devices.requestLocalUpdate(bearer(request));
        return Map.of("accepted",true);
    }
    @PostMapping("/update/install")
    Map<String,Boolean> localInstall(HttpServletRequest request) {
        var body=read(request,Map.class,192);
        if (!(body.get("offer") instanceof String offer) ||
                !Map.of("confirmed",true,"offer",offer).equals(body)) throw invalid();
        devices.requestLocalInstall(bearer(request),offer,packages.publishedDigest());
        return Map.of("accepted",true);
    }
    @PostMapping("/update/poll")
    ResponseEntity<?> pollUpdate(HttpServletRequest request) {
        if (!read(request,Map.class,128).isEmpty()) throw invalid();
        var poll=devices.pollUpdate(bearer(request));
        return poll==null ? ResponseEntity.status(409).build() : ResponseEntity.ok(poll);
    }
    @PostMapping("/update/status")
    Object updateStatus(HttpServletRequest request) {
        var auth=bearer(request);
        var body=read(request,Map.class,512);
        if (Map.of("read",true).equals(body)) return devices.localUpdate(auth);
        var view=devices.reportUpdate(auth,body,packages.publishedDigest());
        // New clients negotiate detailed samples from this acknowledgement.
        // Old helpers only inspect accepted and keep reporting whole percentages.
        return Map.of("accepted",true,"details",true,"update",view);
    }
    @PostMapping("/update")
    ResponseEntity<?> update(HttpServletRequest request) throws IOException {
        var auth=bearer(request);
        var body=read(request,Map.class,512);
        if (!(body.get("target") instanceof String target) || !"windows-amd64".equals(target) ||
                (body.size()!=1 && (body.size()!=2 || !(body.get("sha256") instanceof String hash) ||
                        !hash.matches("[0-9a-f]{64}")))) throw invalid();
        var expected=(String)body.get("sha256");
        String protocol=request.getHeader("X-Databuddy-Update-Consent");
        boolean commit="commit".equals(protocol);
        if (protocol!=null && !"1".equals(protocol) && !commit) throw invalid();
        var digest=packages.publishedDigest();
        boolean permitted=devices.permitUpdate(auth,digest,expected,commit);
        // Previous clients interpret every nonempty offer as an instruction
        // to download. Only consent-aware clients may see unapproved offers.
        if (expected==null && protocol==null && !permitted) return ResponseEntity.ok(Map.of());
        return packages.update(target,expected,permitted);
    }
    @PostMapping("/claim")
    TeamDeviceQueue.Claim claim(HttpServletRequest request) {
        var auth=bearer(request);
        var ordinary=jobs.claim(auth,requestedMode(request,"LOGIN"),"1".equals(request.getHeader("X-Databuddy-Update-Check")));
        if (ordinary.job()==null && "ACTIVE".equals(ordinary.state()) &&
                "1".equals(request.getHeader("X-Databuddy-Minutes"))) {
            var next=notes.claim(auth,ordinary);
            return next.job()==null?research.minutes(auth,ordinary):next;
        }
        return ordinary;
    }
    @PostMapping("/series")
    TeamSeriesAutomation.Plan plan(HttpServletRequest request) {
        check(read(request,Map.class,1024).isEmpty(),"周期请求不接收其他参数");
        return series.plan(bearer(request),"2".equals(request.getHeader("X-Databuddy-Series")));
    }
    @PostMapping("/series/checked")
    Map<String,Boolean> checked(HttpServletRequest request) {
        series.checked(bearer(request),read(request,TeamSeriesAutomation.Checked.class,1024));
        return Map.of("accepted",true);
    }
    @PostMapping("/series/ready")
    Map<String,Boolean> ready(HttpServletRequest request) {
        series.ready(bearer(request),read(request,TeamSeriesAutomation.Ready.class,4096));
        return Map.of("accepted",true);
    }
    @PostMapping("/receipt")
    Map<String,Boolean> receipt(HttpServletRequest request) {
        var auth=bearer(request);
        devices.authenticate(auth,false);
        var receipt=read(request,TeamDeviceResults.Receipt.class,512*1024);
        try {
            if (!notes.accept(auth,receipt) && !research.minutesReceipt(auth,receipt)) results.submit(auth,receipt);
        } catch (com.finflow.studio.auth.AccessDeniedException stale) {
            // A revoked read lease must not invalidate the authenticated desktop pairing.
            throw new IllegalStateException("设备操作已失效或结果不一致");
        }
        return Map.of("accepted",true);
    }
}
