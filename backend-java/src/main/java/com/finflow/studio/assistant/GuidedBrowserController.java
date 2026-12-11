package com.finflow.studio.assistant;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/guided-browser/{task}")
public class GuidedBrowserController {
    private final GuidedBrowserService browser;
    GuidedBrowserController(GuidedBrowserService browser){this.browser=browser;}
    @GetMapping GuidedBrowserService.Prompt describe(@PathVariable String task){return browser.describe(task);}
    @PostMapping(value="/downloads/{download}",consumes="multipart/form-data")
    com.finflow.studio.knowledge.KnowledgeModels.FileResourceResponse saveDownload(@PathVariable String task,
            @PathVariable java.util.UUID download,@RequestPart org.springframework.web.multipart.MultipartFile file){
        return browser.saveDownload(task,download,file);
    }
    @PostMapping void decide(@PathVariable String task,@RequestBody GuidedBrowserService.Decision answer){browser.decide(task,answer);}
}
