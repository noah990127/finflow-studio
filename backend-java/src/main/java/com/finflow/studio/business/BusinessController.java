package com.finflow.studio.business;
import org.springframework.web.bind.annotation.*;
import java.util.*;
@RestController
@RequestMapping("/api/projects/{project}/business")
public class BusinessController {
 private final BusinessService service;private final com.finflow.studio.project.ProjectService projects;
 public BusinessController(BusinessService service,com.finflow.studio.project.ProjectService projects){this.service=service;this.projects=projects;}
 @GetMapping("/components") public Object components(@PathVariable String project){projects.get(project);return BusinessComponents.ALL;}
 @GetMapping("/objects") public Object objects(@PathVariable String project){return service.list(project);}
 @PostMapping("/objects") public Object create(@PathVariable String project,@RequestBody BusinessService.Create body){return service.create(project,body);}
 @GetMapping("/objects/{key}") public Object read(@PathVariable String project,@PathVariable String key,@RequestParam(required=false) Integer version){return service.read(project,key,version);}
 @PostMapping("/objects/{key}/commits") public Object commit(@PathVariable String project,@PathVariable String key,@RequestBody BusinessService.Commit body){return service.commit(project,key,body,"");}
 @GetMapping("/objects/{key}/views/{view}") public Object view(@PathVariable String project,@PathVariable String key,@PathVariable String view,@RequestParam(required=false) Integer version){return service.view(project,key,view,version);}
 @GetMapping("/collections") public Object collections(@PathVariable String project){return service.collections(project);}
 public record NewCollection(String key,String title){}
 @PostMapping("/collections") public Object createCollection(@PathVariable String project,@RequestBody NewCollection body){return service.createCollection(project,body.key(),body.title());}
 @GetMapping("/collections/{key}/revisions") public Object revisions(@PathVariable String project,@PathVariable String key,@RequestParam(required=false) String objectKey,@RequestParam(required=false) String consumerKey){return service.revisions(project,key,objectKey,consumerKey);}
 @PostMapping("/collections/{key}/revisions") public Object append(@PathVariable String project,@PathVariable String key,@RequestBody BusinessService.Append body){return service.append(project,key,body);}
 @GetMapping("/revisions/{id}") public Object revision(@PathVariable String project,@PathVariable String id){return service.revision(project,id);}
}
