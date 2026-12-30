package com.finflow.studio.assistant;

import com.finflow.studio.assistant.AgentCrewRuns.Run;
import com.finflow.studio.assistant.AgentCrewRuns.Summary;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/assistant/sessions/{sessionId}/crew-runs")
public class AgentCrewRunController {
    public record Member(String id, int version) {}
    public record Start(List<Member> members, String input, String requestId,CrewJobs.Request work,
                        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                        List<String> dailyFormats) {
        public Start(List<Member> members,String input,String requestId,CrewJobs.Request work) {
            this(members,input,requestId,work,null);
        }
        public Start {
            if (dailyFormats!=null) {
                if (dailyFormats.isEmpty() || dailyFormats.size()>4 || dailyFormats.stream().distinct().count()!=dailyFormats.size()
                        || dailyFormats.stream().anyMatch(f->f==null || !CrewPlan.FORMATS.contains(f)))
                    throw new IllegalArgumentException("请选择不重复的 Word、Excel、PPT 或 PDF");
                dailyFormats=List.copyOf(dailyFormats);
            }
        }
        public Start(List<Member> members, String input, String requestId) { this(members,input,requestId,null); }
    }
    public record Retry(String requestId) {}

    private final AgentCrewRuns runs;

    private final CrewArtifacts files;

    public AgentCrewRunController(AgentCrewRuns runs,CrewArtifacts files) {
        this.runs = runs;
        this.files = files;
    }

    private static <T> ResponseEntity<T> privateResponse(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @GetMapping
    public ResponseEntity<List<Summary>> recent(@PathVariable String sessionId) {
        return privateResponse(runs.recent(sessionId));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Run> detail(@PathVariable String sessionId, @PathVariable String id) {
        return privateResponse(runs.get(sessionId, id));
    }

    @PostMapping
    public ResponseEntity<Run> start(@PathVariable String sessionId, @RequestBody Start input) {
        return privateResponse(runs.submit(sessionId, input.requestId(), input, null));
    }

    @PostMapping("/{id}/retry")
    public ResponseEntity<Run> retry(@PathVariable String sessionId, @PathVariable String id, @RequestBody Retry input) {
        return privateResponse(runs.submit(sessionId, input.requestId(), null, id));
    }

    @PostMapping("/{id}/cancel")
    public ResponseEntity<Run> cancel(@PathVariable String sessionId, @PathVariable String id) {
        return privateResponse(runs.cancel(sessionId, id));
    }

    @GetMapping("/project-tools")
    public ResponseEntity<com.finflow.studio.teamops.TeamCrewReports.Options> projectTools(@PathVariable String sessionId) {
        return privateResponse(runs.projectTools(sessionId));
    }

    @GetMapping("/sources")
    public ResponseEntity<List<CrewArtifacts.Choice>> sources(@PathVariable String sessionId) {
        return privateResponse(runs.sources(sessionId,files));
    }

    @GetMapping("/{id}/artifact")
    public ResponseEntity<Void> artifact(@PathVariable String sessionId,@PathVariable String id,
                                         @RequestParam(defaultValue="0") int index) {
        var work=runs.get(sessionId,id).work();
        if (work==null || work.output()==null) throw new IllegalArgumentException("暂时没有可下载的成果");
        if (index<0 || index>=work.artifacts().size()) throw new IllegalArgumentException("请选择清单中的成果");
        var file=work.artifacts().get(index);
        return ResponseEntity.status(HttpStatus.SEE_OTHER).cacheControl(CacheControl.noStore())
                .location(java.net.URI.create("/api/deliverables/" + file.resourceId() + "/download?version=" + file.version()))
                .build();
    }

    @GetMapping("/{id}/artifacts.zip")
    public ResponseEntity<byte[]> archive(@PathVariable String sessionId,@PathVariable String id) {
        var row=runs.get(sessionId,id);
        if (row.work()==null || !"SUCCEEDED".equals(row.status()))
            throw new IllegalStateException("请等待全部成果生成");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("Content-Type","application/zip")
                .header("X-Content-Type-Options","nosniff")
                .header("Content-Disposition","attachment; filename=\"crew-results.zip\"")
                .body(files.archive(row.work().artifacts()));
    }

    private static String destination(java.util.Map<String,Object> command) {
        if (!command.containsKey("weTaskDestination")) return null;
        if (command.get("weTaskDestination") instanceof String value && value.matches("[a-f0-9]{64}")) return value;
        throw new IllegalArgumentException("请重新核对 WeTask 目标");
    }

    public record VerifyDelivery(List<WeTaskCrewSessions.Reviewed> files,String note) {}

    @PostMapping("/{id}/verify-delivery")
    public ResponseEntity<Run> verifyDelivery(@PathVariable String sessionId,@PathVariable String id,
                                              @RequestBody VerifyDelivery command) {
        return privateResponse(runs.verifyDelivery(sessionId,id,command.files(),command.note()));
    }

    @PostMapping("/{id}/submit")
    public ResponseEntity<Run> submit(@PathVariable String sessionId,@PathVariable String id,
                                      @RequestBody java.util.Map<String,Object> command) {
        if (!Boolean.TRUE.equals(command.get("confirmed")))
            throw new IllegalArgumentException("请确认将此版本成果副本提交到团队验收");
        return privateResponse(runs.deliver(sessionId,id,null,destination(command)));
    }

    @PostMapping("/{id}/submit-files")
    public ResponseEntity<Run> submitFiles(@PathVariable String sessionId,@PathVariable String id,
                                           @RequestBody java.util.Map<String,Object> command) {
        if (!Boolean.TRUE.equals(command.get("confirmed")) || !(command.get("reviewedArtifacts") instanceof List<?> reviewed)
                || reviewed.size()<2 || reviewed.size()>4)
            throw new IllegalArgumentException("请逐份核对文件并确认提交整组成果");
        return privateResponse(runs.deliver(sessionId,id,reviewed,destination(command)));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String sessionId, @PathVariable String id) {
        runs.delete(sessionId, id);
    }
}
