package com.finflow.studio.assistant;

import com.finflow.studio.assistant.AgentCrewCatalog.Crew;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/assistant/crews")
public class AgentCrewController {
    private final AgentCrewCatalog catalog;

    public AgentCrewController(AgentCrewCatalog catalog) {
        this.catalog = catalog;
    }

    @GetMapping
    public ResponseEntity<List<Crew>> list() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(catalog.list());
    }

    @PostMapping
    public ResponseEntity<Crew> save(@RequestBody Crew crew) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(catalog.save(crew));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id, @RequestParam int version) {
        catalog.delete(id, version);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class})
    ResponseEntity<Map<String,String>> malformed() {
        return ResponseEntity.badRequest().body(Map.of("code", "INVALID_REQUEST", "message", "请检查 AI 成员的版本和输入格式"));
    }
}
