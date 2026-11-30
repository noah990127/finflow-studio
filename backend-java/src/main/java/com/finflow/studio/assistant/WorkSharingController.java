package com.finflow.studio.assistant;

import com.finflow.studio.knowledge.*;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.preview.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;
import org.springframework.core.io.FileSystemResource;
import java.nio.charset.StandardCharsets;
import java.util.*;

@RestController
@RequestMapping("/api")
public class WorkSharingController {
    @ExceptionHandler(WorkSharingService.Denied.class)
    public ResponseEntity<Map<String,String>> denied(WorkSharingService.Denied error){return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code","FORBIDDEN","message",error.getMessage()));}
    private final WorkSharingService shares;private final KnowledgeService files;private final NativeDocumentController documents;
    private final SpreadsheetPreviewService spreadsheets;private final DeliverableService deliverables;
    public WorkSharingController(WorkSharingService shares,KnowledgeService files,NativeDocumentController documents,SpreadsheetPreviewService spreadsheets,DeliverableService deliverables){this.shares=shares;this.files=files;this.documents=documents;this.spreadsheets=spreadsheets;this.deliverables=deliverables;}
    @org.springframework.beans.factory.annotation.Autowired
    private com.finflow.studio.office.OfficeSessionService office;
    @PostMapping("/work-shares/{id}/resources/{resource}/office")
    public com.finflow.studio.office.OfficeModels.SessionResponse office(@PathVariable String id,@PathVariable String resource,@RequestParam(required=false) Integer version) {
        boolean output = shares.state(id).resources().stream().anyMatch(r -> r.id().equals(resource) && "DELIVERABLE".equals(r.resourceType()));
        return shares.resource(id,resource,()-> output ? office.createDeliverableSession(resource,"view",version) : office.createFileSession(resource,"view",version));
    }
    @PostMapping("/projects/{project}/works/{session}/application") public WorkSharingService.State application(@PathVariable String project,@PathVariable String session){return shares.application(project,session);}
    @GetMapping("/work-shares") public List<WorkSharingService.Link> list(){return shares.list();}
    @PutMapping("/projects/{project}/works/{session}/share") public WorkSharingService.State publish(@PathVariable String project,@PathVariable String session,@RequestBody WorkSharingService.Publish request){return shares.publish(project,session,request);}
    @GetMapping("/work-shares/{id}") public WorkSharingService.State state(@PathVariable String id){return shares.state(id);}
    @PostMapping("/work-shares/{id}/runs/repeat") public FixedWorkService.Run repeat(@PathVariable String id,@RequestBody WorkSharingService.Submission request){return shares.repeat(id,request);}
    @PostMapping("/work-shares/{id}/runs") public FixedWorkService.Run submit(@PathVariable String id,@RequestBody WorkSharingService.Submission request){return shares.submit(id,request);}
    @PostMapping("/work-shares/{id}/runs/{run}/cancel") public void cancel(@PathVariable String id,@PathVariable String run){shares.cancel(id,run);}
    @PostMapping("/work-shares/{id}/runs/{run}/resume") public FixedWorkService.Run resume(@PathVariable String id,@PathVariable String run,@RequestBody FixedWorkService.Resume request){return shares.resume(id,run,request);}
    @GetMapping("/work-shares/{id}/runs/{run}/details") public Map<String,Object> details(@PathVariable String id,@PathVariable String run){return shares.details(id,run);}
    @GetMapping("/work-shares/{id}/resources/{resource}/native") public NativeDocumentController.Document document(@PathVariable String id,@PathVariable String resource,@RequestParam(required=false) Integer version){
        boolean output = shares.state(id).resources().stream().anyMatch(r -> r.id().equals(resource) && "DELIVERABLE".equals(r.resourceType()));
        return shares.resource(id,resource,()->{try{return documents.readVersion(output ? "deliverables" : "files",resource,version);}catch(java.io.IOException e){throw new IllegalStateException("读取文档失败",e);}});
    }
    @GetMapping("/work-shares/{id}/resources/{resource}/spreadsheet") public PreviewModels.SpreadsheetPreview spreadsheet(@PathVariable String id,@PathVariable String resource,@RequestParam(required=false) String sheet,@RequestParam(required=false) String cursor,@RequestParam(required=false) Integer version){
        return shares.resource(id,resource,()->spreadsheets.preview(files.filePath(resource,version),sheet,cursor,100));
    }
    @GetMapping("/work-shares/{id}/resources/{resource}/download") public ResponseEntity<FileSystemResource> download(@PathVariable String id,@PathVariable String resource,@RequestParam(required=false) Integer version){
        boolean output = shares.state(id).resources().stream().anyMatch(r -> r.id().equals(resource) && "DELIVERABLE".equals(r.resourceType()));
        if (output) return shares.resource(id,resource,()-> ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(deliverables.get(resource).name(),StandardCharsets.UTF_8).build().toString()).contentType(MediaType.APPLICATION_OCTET_STREAM).body(new FileSystemResource(deliverables.path(resource,version))));
        return shares.resource(id,resource,()->{var file=files.get(resource);return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(file.name(),StandardCharsets.UTF_8).build().toString()).contentType(MediaType.APPLICATION_OCTET_STREAM).body(new FileSystemResource(files.filePath(resource,version)));});
    }
}
