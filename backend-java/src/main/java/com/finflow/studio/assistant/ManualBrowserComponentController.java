package com.finflow.studio.assistant;
import org.springframework.web.bind.annotation.*;
import java.util.List;
@RestController
@RequestMapping("/api/projects/{projectId}/works/{sessionId}/stages/{stageId}/manual-browser")
public class ManualBrowserComponentController {
    private final ManualBrowserComponentService components;
    public ManualBrowserComponentController(ManualBrowserComponentService components){this.components=components;}
    @GetMapping
    List<ManualBrowserComponentService.Version> list(@PathVariable String projectId,@PathVariable String sessionId,@PathVariable String stageId){
        return components.list(projectId,sessionId,stageId);
    }
    @PostMapping
    ManualBrowserComponentService.Version save(@PathVariable String projectId,@PathVariable String sessionId,@PathVariable String stageId,@RequestBody ManualBrowserComponentService.Save body){
        return components.save(projectId,sessionId,stageId,body);
    }
    @GetMapping("/{componentId}")
    ManualBrowserComponentService.Detail detail(@PathVariable String projectId,@PathVariable String sessionId,@PathVariable String stageId,@PathVariable String componentId){
        return components.detail(projectId,sessionId,stageId,componentId);
    }
}
