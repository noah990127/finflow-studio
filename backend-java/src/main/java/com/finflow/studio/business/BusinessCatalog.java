package com.finflow.studio.business;

import com.finflow.studio.project.ProjectService;
import com.finflow.studio.workspace.WorkspaceResourceService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;
import java.util.*;

/** Presentation metadata only. Resource identity, contents and execution definitions stay intact. */
@Service
public class BusinessCatalog {
    public record Rule(String resourceId, String sessionId, String stepId, String groupKey,
                       String title, String category, String viewLabel, boolean hidden) { }
    public record Category(String id, String title) { }
    public static final Category UNFILED = new Category("UNFILED", "未分类");
    public record Catalog(int version, List<Rule> rules, List<Category> categories) { }
    public record Save(int expectedVersion, List<Rule> rules, List<Category> categories) {
        public Save(int expectedVersion, List<Rule> rules) { this(expectedVersion, rules, null); }
    }
    private List<Category> categories(List<Category> input) {
        if(input.size()>50)throw new IllegalArgumentException("分类最多50个");
        var result=new ArrayList<Category>();var ids=new HashSet<String>();var titles=new HashSet<String>();
        for(var c:input){
            if(c==null||c.id()==null||!c.id().matches("[A-Za-z0-9_-]{1,64}"))throw new IllegalArgumentException("分类标识无效");
            BusinessService.text(c.title(),"分类名称",40);
            var title=c.title().trim();
            if(!ids.add(c.id())||!titles.add(title))throw new IllegalArgumentException("分类名称和标识不能重复");
            if(c.id().equals("UNFILED")){if(!title.equals(UNFILED.title()))throw new IllegalArgumentException("未分类为保留分类");}
            else {if(title.equals(UNFILED.title()))throw new IllegalArgumentException("未分类为保留分类");result.add(new Category(c.id(),title));}
        }
        result.add(UNFILED);return List.copyOf(result);
    }
    private final JdbcClient jdbc;
    private final ProjectService projects;
    private final WorkspaceResourceService workspace;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    public BusinessCatalog(JdbcClient jdbc, ProjectService projects, WorkspaceResourceService workspace,
                           ObjectMapper json, org.springframework.transaction.PlatformTransactionManager manager) {
        this.jdbc=jdbc;this.projects=projects;this.workspace=workspace;this.json=json;this.tx=new TransactionTemplate(manager);
    }
    public Catalog read(String project) {
        projects.get(project);
        return jdbc.sql("select version,rules_json,categories_json from business_catalog where project_id=:p").param("p",project)
                .query((r,n)->new Catalog(r.getInt(1),List.of(json.readValue(r.getString(2),Rule[].class)),categories(List.of(json.readValue(r.getString(3),Category[].class)))))
                .optional().orElse(new Catalog(0,List.of(),List.of(UNFILED)));
    }
    public record Output(String resourceId,String sessionId,String stepId,String runId,String runStatus,
                         java.time.Instant date,String title,String category,boolean visible) { }
    public List<Output> outputs(String project) {
        projects.get(project);
        var output=new ArrayList<Output>();
        // Read lightweight provenance for every run: the execution panel's 30-run window
        // must never make older files reappear as unrelated duplicate library entries.
        jdbc.sql("select r.id,r.session_id,r.status,r.created_at,r.stages_json,d.definition_json from fixed_work_run r join fixed_work_definition d on d.id=r.definition_id where d.project_id=:p order by r.created_at")
            .param("p",project).query((rs,n)->{
                var definition=json.readTree(rs.getString("definition_json"));
                var titles=new HashMap<String,String>();var scopes=new HashMap<String,String>();var visible=new HashSet<String>();
                for(var result:definition.path("results")){var step=result.path("stepId").asText();visible.add(step);titles.put(step,result.path("title").asText());scopes.put(step,result.path("scope").asText());}
                boolean declared=!visible.isEmpty();
                for(var stage:definition.path("businessStages"))for(var item:stage.path("outcomes")){declared=true;if(!item.path("role").asText().equals("INTERNAL"))visible.add(item.path("stepId").asText());}
                for(var stage:json.readTree(rs.getString("stages_json"))){
                    var resource=stage.path("output");if(resource.isMissingNode()||resource.isNull())continue;
                    var step=stage.path("id").asText();var name=resource.path("name").asText();
                    var category="UNFILED";
                    output.add(new Output(resource.path("resourceId").asText(),rs.getString("session_id"),step,rs.getString("id"),rs.getString("status"),rs.getTimestamp("created_at").toInstant(),titles.getOrDefault(step,name),category,!declared||visible.contains(step)));
                }
                return true;
            }).list();
        return output;
    }
    public Catalog save(String project, Save body) {
        projects.get(project);
        if(body==null||body.rules()==null||body.rules().size()>500)throw new IllegalArgumentException("资料分类最多500条");
        return tx.execute(status->{
            jdbc.sql("select id from project where id=:p for update").param("p",project).query(String.class).single();
            var current=read(project);
            if(current.version()!=body.expectedVersion())throw new IllegalStateException("资料分类已更新，请刷新后再整理");
            var configured=body.categories()==null?current.categories():categories(body.categories());
            var categoryIds=new HashSet<String>();configured.forEach(c->categoryIds.add(c.id()));
            var ids=new HashSet<String>();workspace.get(project).resources().forEach(r->ids.add(r.id()));
            var targets=new HashSet<String>();var groups=new HashMap<String,String>();
            for(var rule:body.rules()) {
                if(rule==null)throw new IllegalArgumentException("分类不能为空");
                BusinessService.text(rule.groupKey(),"资料身份",200);BusinessService.text(rule.title(),"显示名称",120);
                BusinessService.text(rule.viewLabel(),"视图名称",120);
                if(!categoryIds.contains(rule.category()))throw new IllegalArgumentException("请选择当前项目的分类；移除分类前请将资料移至其他分类");
                boolean nativeGroup=rule.groupKey().startsWith("object:")||rule.groupKey().startsWith("collection:");
                if(nativeGroup){
                    boolean object=rule.groupKey().startsWith("object:");
                    var count=jdbc.sql(object?"select count(*) from business_object where project_id=:p and object_key=:k":"select count(*) from business_source_collection where project_id=:p and collection_key=:k")
                        .param("p",project).param("k",rule.groupKey().substring(rule.groupKey().indexOf(':')+1)).query(Integer.class).single();
                    if(count!=1)throw new IllegalArgumentException("资料不在当前项目");
                    if(rule.hidden())throw new IllegalArgumentException("业务资料不能隐藏为技术文件");
                }
                var identity=rule.category()+"\n"+rule.title();
                if(groups.putIfAbsent(rule.groupKey(),identity)!=null&&!groups.get(rule.groupKey()).equals(identity))throw new IllegalArgumentException("同一资料系列的名称和分类必须一致");
                boolean resource=rule.resourceId()!=null&&!rule.resourceId().isBlank();
                String target;
                if(resource) {
                    if(!ids.contains(rule.resourceId()))throw new IllegalArgumentException("资料不在当前项目");
                    if(rule.sessionId()!=null&&!rule.sessionId().isBlank()||rule.stepId()!=null&&!rule.stepId().isBlank())throw new IllegalArgumentException("请选择文件或工序成果之一");
                    target="resource:"+rule.resourceId();
                } else if(nativeGroup&&(rule.sessionId()==null||rule.sessionId().isBlank())&&(rule.stepId()==null||rule.stepId().isBlank())) {
                    target=rule.groupKey();
                } else {
                    BusinessService.text(rule.sessionId(),"工作",64);BusinessService.text(rule.stepId(),"成果步骤",100);
                    var definitions=jdbc.sql("select definition_json from fixed_work_definition where project_id=:p and session_id=:s order by version desc")
                            .param("p",project).param("s",rule.sessionId()).query(String.class).list();
                    boolean found=definitions.stream().anyMatch(d->{for(var step:json.readTree(d).path("steps"))if(step.path("id").asText().equals(rule.stepId()))return true;return false;});
                    if(!found)throw new IllegalArgumentException("成果步骤不在当前项目");
                    target="step:"+rule.sessionId()+":"+rule.stepId();
                }
                if(!targets.add(target))throw new IllegalArgumentException("同一资料只能登记一次分类");
            }
            var assignments=new HashMap<String,String>();
            for(var rule:body.rules())if(rule.resourceId()!=null)assignments.put(rule.resourceId(),rule.category());
            jdbc.sql("select id,resource_id,category_id from meeting_input where project_id=:p")
                .param("p",project).query((rs,i)->{
                    var resource=rs.getString("resource_id");
                    var old=rs.getString("category_id");
                    var next=resource==null&&categoryIds.contains(old)?old:assignments.getOrDefault(resource,UNFILED.id());
                    if(!old.equals(next))jdbc.sql("update meeting_input set category_id=:c where id=:i")
                        .param("c",next).param("i",rs.getString("id")).update();
                    return true;
                }).list();
            var data=json.writeValueAsString(body.rules());var categoryData=json.writeValueAsString(configured);
            if(current.version()==0)jdbc.sql("insert into business_catalog(project_id,version,rules_json,categories_json) values(:p,1,:r,:c)").param("p",project).param("r",data).param("c",categoryData).update();
            else jdbc.sql("update business_catalog set version=version+1,rules_json=:r,categories_json=:c where project_id=:p").param("p",project).param("r",data).param("c",categoryData).update();
            return read(project);
        });
    }
    @RestController @RequestMapping("/api/projects/{project}/business/catalog")
    public static class Controller {
        private final BusinessCatalog service;
        public Controller(BusinessCatalog service){this.service=service;}
        @GetMapping("/outputs") public List<Output> outputs(@PathVariable String project){return service.outputs(project);}
        @GetMapping public Catalog read(@PathVariable String project){return service.read(project);}
        @PutMapping public Catalog save(@PathVariable String project,@RequestBody Save body){return service.save(project,body);}
    }
}
