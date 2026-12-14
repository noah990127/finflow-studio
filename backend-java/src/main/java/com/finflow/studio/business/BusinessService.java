package com.finflow.studio.business;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.project.ProjectService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Versioned business records and append-only sources. No filesystem or external network side effects. */
@Service
public class BusinessService {
    private final JdbcClient jdbc; private final ProjectService projects; private final ObjectMapper json;
    public BusinessService(JdbcClient jdbc, ProjectService projects, ObjectMapper json) { this.jdbc=jdbc;this.projects=projects;this.json=json; }
    public record Field(String key,String label,String type,boolean required){}
    public record View(String id,String title,String type,String labelField,String parentField,String groupField,String valueField){}
    public record Schema(List<Field> fields,List<View> views){}
    public record Create(String key,String title,Schema schema){}
    public record Snapshot(String id,String key,String title,Schema schema,int version,List<Map<String,Object>> rows,List<String> evidence,String actor,String runId,Instant updatedAt){}
    public record Change(String id,Map<String,Object> values){}
    public record Commit(int expectedVersion,String operationKey,String consumerKey,List<Change> changes,List<String> sourceRevisions){}
    public record Revision(String id,String itemKey,String revision,String title,String content,String sourceUrl,Instant happenedAt,Instant receivedAt){}
    public record Append(String itemKey,String revision,String title,String content,String sourceUrl,Instant happenedAt){}
    public record Collection(String key,String title,int count){}
    public static String text(String s,String name,int limit){if(s==null||s.isBlank()||s.length()>limit)throw new IllegalArgumentException(name+"为空或过长");return s;}
    public static String key(String s){if(s==null||!s.matches("[A-Za-z0-9_-]{1,100}"))throw new IllegalArgumentException("标识应为1到100位字母、数字、下划线或短横线");return s;}
    static String hash(String s){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
    private String encode(Object v){return json.writeValueAsString(v);}
    // Serialize mutation per project. Access is checked before locking and all writes are transactional.
    private void lock(String project){projects.get(project);jdbc.sql("select id from project where id=:p for update").param("p",project).query(String.class).single();}
    private String id(String project,String key){projects.get(project);return jdbc.sql("select id from business_object where project_id=:p and object_key=:k").param("p",project).param("k",key).query(String.class).optional().orElseThrow(()->new IllegalArgumentException("业务对象不存在"));}
    private String collectionId(String project,String key){projects.get(project);return jdbc.sql("select id from business_source_collection where project_id=:p and collection_key=:k").param("p",project).param("k",key).query(String.class).optional().orElseThrow(()->new IllegalArgumentException("资料系列不存在"));}
    public List<Snapshot> list(String project){projects.get(project);return jdbc.sql("select object_key from business_object where project_id=:p order by updated_at desc").param("p",project).query(String.class).list().stream().map(k->read(project,k,null)).toList();}
    @Transactional public Snapshot create(String project,Create request){
        lock(project);key(request.key());text(request.title(),"名称",200);validateSchema(request.schema());
        var existing=jdbc.sql("select object_key from business_object where project_id=:p and object_key=:k").param("p",project).param("k",request.key()).query(String.class).optional();
        if(existing.isPresent()){var value=read(project,request.key(),null);if(!value.title().equals(request.title())||!value.schema().equals(request.schema()))throw new IllegalStateException("同一对象标识已有不同定义");return value;}
        jdbc.sql("insert into business_object(id,project_id,object_key,title,schema_json,current_version,updated_at) values(:id,:p,:k,:t,:s,0,:now)")
            .param("id",UUID.randomUUID().toString()).param("p",project).param("k",request.key()).param("t",request.title()).param("s",encode(request.schema())).param("now",Instant.now()).update();
        return read(project,request.key(),null);
    }
    private static void validateSchema(Schema schema){
        if(schema==null||schema.fields()==null||schema.fields().isEmpty()||schema.fields().size()>50||schema.views()==null||schema.views().size()>10)throw new IllegalArgumentException("请声明1到50个字段及最多10个视图");
        var keys=new HashSet<String>();for(var f:schema.fields()){if(f==null)throw new IllegalArgumentException("字段定义不能为空");key(f.key());text(f.label(),"字段名称",100);if(f.key().equals("id")||!keys.add(f.key())||!Set.of("text","number","boolean","date").contains(f.type()))throw new IllegalArgumentException("字段重复、保留名称或类型无效");}
        var views=new HashSet<String>();for(var v:schema.views()){
            if(v==null)throw new IllegalArgumentException("视图定义不能为空");key(v.id());text(v.title(),"视图名称",100);if(!views.add(v.id())||!Set.of("table","tasks","heatmap").contains(v.type()))throw new IllegalArgumentException("视图类型或编号无效");
            for(var field:Arrays.asList(v.labelField(),v.parentField(),v.groupField(),v.valueField()))if(field!=null&&!field.isBlank()&&!keys.contains(field))throw new IllegalArgumentException("视图字段不存在");
            if(!v.type().equals("table")&&(v.labelField()==null||!keys.contains(v.labelField())))throw new IllegalArgumentException("视图缺少名称字段");
            if(v.type().equals("heatmap")&&(v.groupField()==null||!keys.contains(v.groupField())||schema.fields().stream().noneMatch(f->f.key().equals(v.valueField())&&f.type().equals("number"))))throw new IllegalArgumentException("热力图需要分组及数值字段");
        }
    }
    @SuppressWarnings("unchecked") public Snapshot read(String project,String key,Integer version){
        String id=id(project,key);
        var meta=jdbc.sql("select * from business_object where id=:id").param("id",id).query((r,n)->new Snapshot(id,key,r.getString("title"),json.readValue(r.getString("schema_json"),Schema.class),r.getInt("current_version"),List.of(),List.of(),"","",r.getTimestamp("updated_at").toInstant())).single();
        int v=version==null?meta.version():version;if(v<0||v>meta.version())throw new IllegalArgumentException("对象版本不存在");if(v==0)return new Snapshot(id,key,meta.title(),meta.schema(),0,List.of(),List.of(),"","",meta.updatedAt());
        return jdbc.sql("select * from business_object_version where object_id=:id and version=:v").param("id",id).param("v",v).query((r,n)->new Snapshot(id,key,meta.title(),meta.schema(),v,json.readValue(r.getString("rows_json"),List.class),json.readValue(r.getString("evidence_json"),List.class),r.getString("actor_id"),r.getString("run_id"),r.getTimestamp("created_at").toInstant())).single();
    }
    /** Check content identity under the project lock, before creating a source revision. */
    @Transactional public Snapshot mergeFile(String project,String key,int expected,String file,int version,
            String name,String content,List<Change> changes,String run) {
        lock(project);
        var current=read(project,key,null);
        if(processed(project,key,content)) return current;
        if(current.version()!=expected)throw new IllegalStateException("任务表已更新，请读取最新版本后合并");
        String collection="files_"+current.id();
        if(collections(project).stream().noneMatch(c->c.key().equals(collection)))
            createCollection(project,collection,"原始记录 · "+current.title().replace(" · 任务台账",""));
        var previous=new HashMap<String,Map<String,Object>>();
        current.rows().forEach(row->previous.put(row.get("id").toString(),row));
        var updates=new ArrayList<Change>();
        for(var change:changes) {
            var values=new LinkedHashMap<>(change.values());
            var old=previous.get(change.id());
            if(old!=null) {
                values.put("title",old.get("title"));
                if("待确认".equals(values.get("owner"))) values.put("owner",old.get("owner"));
            }
            updates.add(new Change(change.id(),values));
        }
        var stamp=jdbc.sql("select v.created_at from file_version v join file_resource f on f.id=v.resource_id where f.project_id=:p and f.id=:f and v.version_number=:v")
                .param("p",project).param("f",file).param("v",version).query((r,i)->r.getTimestamp(1).toInstant()).single();
        var revision=append(project,collection,new Append(file,String.valueOf(version),name,content,"",stamp));
        return commit(project,key,new Commit(expected,"file-"+hash(content),"documents",updates,List.of(revision.id())),run);
    }
    public boolean processed(String project,String key,String content){
        return jdbc.sql("select count(*) from business_object_version where object_id=:o and operation_key=:k")
            .param("o",id(project,key)).param("k","file-"+hash(content)).query(Integer.class).single()>0;
    }
    @Transactional public Snapshot commit(String project,String key,Commit request,String run){
        lock(project);var current=read(project,key,null);text(request.operationKey(),"操作编号",200);key(request.consumerKey());
        if(request.changes()==null||request.changes().size()>5000||request.sourceRevisions()==null||request.sourceRevisions().size()>500||new HashSet<>(request.sourceRevisions()).size()!=request.sourceRevisions().size())throw new IllegalArgumentException("变更或来源列表无效");
        if(request.changes().isEmpty()&&request.sourceRevisions().isEmpty())return current;
        var fingerprint=hash(encode(request));
        var prior=jdbc.sql("select version,request_hash from business_object_version where object_id=:id and operation_key=:k").param("id",current.id()).param("k",request.operationKey()).query((r,n)->Map.entry(r.getInt(1),r.getString(2))).optional();
        if(prior.isPresent()){if(!prior.get().getValue().equals(fingerprint))throw new IllegalStateException("操作编号已被不同内容使用");return read(project,key,prior.get().getKey());}
        if(current.version()!=request.expectedVersion())throw new IllegalStateException("对象已被更新，请核对最新版本后重新处理");
        for(var revision:request.sourceRevisions()){
            if(jdbc.sql("select count(*) from business_source_revision r join business_source_collection c on c.id=r.collection_id where r.id=:r and c.project_id=:p").param("r",revision).param("p",project).query(Integer.class).single()!=1)throw new IllegalArgumentException("引用资料不存在或不在当前项目");
            if(jdbc.sql("select count(*) from business_source_consumption where object_id=:o and consumer_key=:c and revision_id=:r").param("o",current.id()).param("c",request.consumerKey()).param("r",revision).query(Integer.class).single()>0)throw new IllegalStateException("该资料版本已被此工序处理，不会重复应用");
        }
        var rows=new LinkedHashMap<String,Map<String,Object>>();for(var row:current.rows())rows.put((String)row.get("id"),new LinkedHashMap<>(row));
        var changed=new HashSet<String>();for(var change:request.changes()){
            text(change.id(),"记录编号",100);if(!changed.add(change.id())||change.values()==null||change.values().containsKey("id"))throw new IllegalArgumentException("记录编号重复或尝试修改身份");
            var row=rows.computeIfAbsent(change.id(),k->new LinkedHashMap<>(Map.of("id",k)));row.putAll(change.values());validateRow(current.schema(),row);
        }
        if(rows.size()>5000||encode(rows.values()).length()>2000000)throw new IllegalArgumentException("对象最多5000条记录、2MB，请按业务范围拆分");
        // Validate hierarchy/shape before publishing; view failure cannot publish inconsistent state.
        var candidate=new Snapshot(current.id(),key,current.title(),current.schema(),current.version()+1,new ArrayList<>(rows.values()),request.sourceRevisions(),ActorContext.current(),run,Instant.now());
        for(var view:current.schema().views())if(!view.type().equals("table"))view(candidate,view.id());
        int next=candidate.version();
        jdbc.sql("insert into business_object_version(object_id,version,rows_json,evidence_json,operation_key,request_hash,actor_id,run_id,created_at) values(:o,:v,:rows,:e,:k,:h,:a,:run,:now)")
            .param("o",current.id()).param("v",next).param("rows",encode(candidate.rows())).param("e",encode(request.sourceRevisions())).param("k",request.operationKey()).param("h",fingerprint).param("a",ActorContext.current()).param("run",run==null?"":run).param("now",candidate.updatedAt()).update();
        for(var revision:request.sourceRevisions())jdbc.sql("insert into business_source_consumption(object_id,consumer_key,revision_id,object_version) values(:o,:c,:r,:v)").param("o",current.id()).param("c",request.consumerKey()).param("r",revision).param("v",next).update();
        jdbc.sql("update business_object set current_version=:v,updated_at=:now where id=:id").param("v",next).param("now",candidate.updatedAt()).param("id",current.id()).update();return read(project,key,next);
    }
    private static void validateRow(Schema schema,Map<String,Object> row){
        var allowed=new HashSet<String>();allowed.add("id");schema.fields().forEach(f->allowed.add(f.key()));if(!allowed.containsAll(row.keySet()))throw new IllegalArgumentException("写入包含未声明字段");
        for(var f:schema.fields()){
            var value=row.get(f.key());if(value==null||f.type().equals("text")&&value instanceof String s&&s.isBlank()){if(f.required())throw new IllegalArgumentException(f.label()+"不能为空");continue;}
            boolean valid=switch(f.type()){case "text"->value instanceof String s&&s.length()<=30000;case "number"->value instanceof Number n&&Double.isFinite(n.doubleValue());case "boolean"->value instanceof Boolean;case "date"->{try{java.time.LocalDate.parse((String)value);yield true;}catch(Exception e){yield false;}}default->false;};
            if(!valid)throw new IllegalArgumentException(f.label()+"类型或数值无效");
        }
    }
    public Map<String,Object> view(String project,String key,String viewId,Integer version){return view(read(project,key,version),viewId);}
    private Map<String,Object> view(Snapshot snapshot,String viewId){
        var v=snapshot.schema().views().stream().filter(x->x.id().equals(viewId)).findFirst().orElseThrow(()->new IllegalArgumentException("视图不存在"));
        if(v.type().equals("table"))return Map.of("version",1,"type","table","title",v.title(),"fields",snapshot.schema().fields(),"rows",snapshot.rows());
        var result=new LinkedHashMap<String,Object>();result.put("version",1);result.put("type",v.type());result.put("title",v.title());
        if(v.type().equals("tasks")) {
            var tasks=new ArrayList<Map<String,Object>>();var groups=new LinkedHashMap<String,String>();
            for(var r:snapshot.rows()) {
                var m=new LinkedHashMap<String,Object>();m.put("id",r.get("id"));m.put("title",Objects.toString(r.get(v.labelField()),"未命名"));
                if(v.parentField()!=null&&r.get(v.parentField())!=null)m.put("parentId",r.get(v.parentField()));
                else if(v.groupField()!=null) {
                    String group=Objects.toString(r.get(v.groupField()),"未分组");
                    String gid=groups.computeIfAbsent(group,g->"group-"+hash(g));
                    if(snapshot.rows().stream().anyMatch(row->gid.equals(row.get("id"))))throw new IllegalArgumentException("记录ID与视图分组冲突");
                    m.put("parentId",gid);
                }
                for(var field:List.of("owner","status","start","end","progress"))if(r.get(field)!=null)m.put(field,r.get(field));
                tasks.add(m);
            }
            groups.forEach((title,id)->tasks.addFirst(Map.of("id",id,"title",title)));
            result.put("tasks",tasks);
        }
        else {
            var labels=new LinkedHashSet<String>();var groups=new LinkedHashSet<String>();var cells=new HashMap<String,Double>();var missing=new HashSet<String>();
            for(var row:snapshot.rows()){var label=Objects.toString(row.get(v.labelField()),"未填写");var group=Objects.toString(row.get(v.groupField()),"未填写");labels.add(label);groups.add(group);var pair=encode(List.of(label,group));if(row.get(v.valueField()) instanceof Number n)cells.merge(pair,n.doubleValue(),Double::sum);else missing.add(pair);}
            result.put("matrix",Map.of("rows",new ArrayList<>(labels),"columns",new ArrayList<>(groups),"values",labels.stream().map(l->groups.stream().map(g->{var pair=encode(List.of(l,g));return missing.contains(pair)?null:cells.get(pair);}).toList()).toList()));
        }
        com.finflow.studio.assistant.PresentationDocument.validate(result);return result;
    }
    public List<Collection> collections(String project){projects.get(project);return jdbc.sql("select c.collection_key,c.title,(select count(*) from business_source_revision r where r.collection_id=c.id) as n from business_source_collection c where c.project_id=:p order by c.created_at").param("p",project).query((r,n)->new Collection(r.getString(1),r.getString(2),r.getInt(3))).list();}
    @Transactional public Collection createCollection(String project,String key,String title){lock(project);key(key);text(title,"系列名称",200);var found=collections(project).stream().filter(c->c.key().equals(key)).findFirst();if(found.isPresent()){if(!found.get().title().equals(title))throw new IllegalStateException("系列标识已有不同名称");return found.get();}jdbc.sql("insert into business_source_collection(id,project_id,collection_key,title,created_at) values(:id,:p,:k,:t,:now)").param("id",UUID.randomUUID().toString()).param("p",project).param("k",key).param("t",title).param("now",Instant.now()).update();return new Collection(key,title,0);}
    @Transactional public Revision append(String project,String key,Append request){
        lock(project);String cid=collectionId(project,key);text(request.itemKey(),"资料身份",200);text(request.revision(),"修订编号",100);text(request.title(),"资料标题",200);text(request.content(),"资料内容",200000);if(request.happenedAt()==null)throw new IllegalArgumentException("缺少发生时间");
        String url=request.sourceUrl()==null?"":request.sourceUrl();if(url.length()>2000||!url.isBlank()&&!url.matches("https?://[^\\s]+"))throw new IllegalArgumentException("来源链接无效");
        var found=jdbc.sql("select id from business_source_revision where collection_id=:c and item_key=:k and revision=:v").param("c",cid).param("k",request.itemKey()).param("v",request.revision()).query(String.class).optional();
        if(found.isPresent()){var old=revision(project,found.get());if(!old.content().equals(request.content())||!old.title().equals(request.title())||!old.sourceUrl().equals(url)||!old.happenedAt().equals(request.happenedAt()))throw new IllegalStateException("同一修订编号内容不同，请提供新修订编号");return old;}
        var id=UUID.randomUUID().toString();jdbc.sql("insert into business_source_revision(id,collection_id,item_key,revision,title,content,content_hash,source_url,happened_at,received_at) values(:id,:c,:k,:v,:t,:body,:hash,:url,:at,:now)").param("id",id).param("c",cid).param("k",request.itemKey()).param("v",request.revision()).param("t",request.title()).param("body",request.content()).param("hash",hash(request.content())).param("url",url).param("at",request.happenedAt()).param("now",Instant.now()).update();return revision(project,id);
    }
    private Revision mapRevision(java.sql.ResultSet r,int n)throws java.sql.SQLException{return new Revision(r.getString("id"),r.getString("item_key"),r.getString("revision"),r.getString("title"),r.getString("content"),r.getString("source_url"),r.getTimestamp("happened_at").toInstant(),r.getTimestamp("received_at").toInstant());}
    public Revision revision(String project,String id){projects.get(project);return jdbc.sql("select r.* from business_source_revision r join business_source_collection c on c.id=r.collection_id where c.project_id=:p and r.id=:id").param("p",project).param("id",id).query(this::mapRevision).optional().orElseThrow(()->new IllegalArgumentException("资料版本不存在"));}
    public List<Revision> revisions(String project,String key,String objectKey,String consumer){
        String cid=collectionId(project,key);if(objectKey==null)return jdbc.sql("select * from business_source_revision where collection_id=:c order by received_at desc,id limit 500").param("c",cid).query(this::mapRevision).list();
        var oid=id(project,objectKey);key(consumer);return jdbc.sql("select r.* from business_source_revision r where r.collection_id=:c and not exists(select 1 from business_source_consumption x where x.revision_id=r.id and x.object_id=:o and x.consumer_key=:k) order by r.received_at,r.id limit 100").param("c",cid).param("o",oid).param("k",consumer).query(this::mapRevision).list();
    }
}
