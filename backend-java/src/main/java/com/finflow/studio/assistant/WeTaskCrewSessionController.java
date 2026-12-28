package com.finflow.studio.assistant;

import com.finflow.studio.auth.AccessDeniedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

@RestController
@RequestMapping("/api/assistant/wetask-crew-session")
public class WeTaskCrewSessionController {
    // Never coerce a string or a fractional revision into authorization for another snapshot.
    static class Version extends ValueDeserializer<Long> {
        @Override public Long deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.currentToken()!=JsonToken.VALUE_NUMBER_INT)
                throw new IllegalArgumentException("请核对当前 WeTask 工单版本");
            return parser.getLongValue();
        }
    }
    public record Open(String tenantId,String projectKey,String externalId,
                       @JsonDeserialize(using=Version.class) long version,String projectId) {}
    private final WeTaskCrewSessions sessions;

    public WeTaskCrewSessionController(WeTaskCrewSessions sessions) { this.sessions=sessions; }

    @ModelAttribute
    void protect(HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site")))
            throw new AccessDeniedException("请从个人待办打开 WeTask 委派");
    }

    @GetMapping
    public ResponseEntity<WeTaskCrewSessions.Session> lookup(@RequestParam String tenantId,@RequestParam String projectKey,
                                                            @RequestParam String externalId,@RequestParam long version) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(sessions.lookup(tenantId,projectKey,externalId,version));
    }

    @PostMapping(consumes="application/json")
    public ResponseEntity<WeTaskCrewSessions.Session> open(@RequestBody Open request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(sessions.open(request.tenantId(),request.projectKey(),request.externalId(),request.version(),request.projectId()));
    }
}
