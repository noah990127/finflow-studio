package com.finflow.studio.assistant;

import com.finflow.studio.business.BusinessCatalog;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.project.ProjectService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;
import java.time.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

@RestController
@RequestMapping("/api/projects/{project}/business/meetings")
public class MeetingWorkflow {
    private final ProjectService projects;
    private final KnowledgeService files;
    private final BusinessCatalog catalog;
    private final MeetingAnalysis model;
    private final ObjectMapper json;
    private final JdbcClient db;
    private final TransactionTemplate tx;
    MeetingWorkflow(ProjectService projects,KnowledgeService files,BusinessCatalog catalog,MeetingAnalysis model,
                    ObjectMapper json,JdbcClient db,TransactionTemplate tx){
        this.projects=projects;this.files=files;this.catalog=catalog;this.model=model;this.json=json;this.db=db;this.tx=tx;
    }
    record Batch(String category,List<String> urls) {}
    record Analyze(int version,String date,String sessionId) {
        Analyze(int version,String date){this(version,date,null);}
    }

    @GetMapping
    public MeetingHistory.Board board(@PathVariable String project){
        projects.get(project);
        return MeetingHistory.board(MeetingHistory.read(db,json,project));
    }
    private void lock(String project){
        projects.get(project);
        db.sql("select id from project where id=:p for update").param("p",project).query(String.class).single();
    }
    private BusinessCatalog.Catalog category(String project,String category){
        var c=catalog.read(project);
        if(c.categories().stream().noneMatch(item->item.id().equals(category)))
            throw new IllegalArgumentException("请先在项目资料中选择有效分类");
        return c;
    }
    static String link(String url){
        if(url==null || url.length()>4096)throw new IllegalArgumentException("会议链接无效");
        URI uri;
        try {uri=URI.create(url.strip());}catch(IllegalArgumentException invalid){throw new IllegalArgumentException("会议链接格式不正确");}
        var decoded=URLDecoder.decode(url,StandardCharsets.UTF_8).toLowerCase(Locale.ROOT).replace('-','_');
        if(uri.getHost()==null || uri.getUserInfo()!=null || !Set.of("http","https").contains(uri.getScheme())
                || decoded.matches("(?s).*[?&#](sid|token|passwd|passcode|apikey|access_token|session[_-]?id|session_token|refresh_token|password|authorization|api_key|id_token|client_secret)=.*"))
            throw new IllegalArgumentException("请粘贴会议的分享链接，去掉登录凭证");
        return uri.toString();
    }
    private String reserve(String project,String category,String key,String url){
        var old=db.sql("select id from meeting_input where project_id=:p and source_key=:k")
            .param("p",project).param("k",key).query(String.class).optional();
        if(old.isPresent())return old.get();
        var id=UUID.randomUUID().toString();
        db.sql("insert into meeting_input(id,project_id,category_id,source_key,source_url,updated_at) values(:i,:p,:c,:k,:u,:t)")
            .param("i",id).param("p",project).param("c",category).param("k",key).param("u",url).param("t",Instant.now()).update();
        return id;
    }
    @PostMapping("/queue")
    public List<String> queue(@PathVariable String project,@RequestBody Batch batch){
        if(batch.urls()==null || batch.urls().isEmpty() || batch.urls().size()>50)throw new IllegalArgumentException("每批可添加 1 至 50 场会议");
        return tx.execute(status->{
            lock(project);category(project,batch.category());
            return batch.urls().stream().map(MeetingWorkflow::link).distinct()
                .map(url->reserve(project,batch.category(),HashSupport.sha256(url),url)).toList();
        });
    }
    private MeetingHistory.Entry item(String project,String id){
        return MeetingHistory.read(db,json,project).stream().filter(m->m.id().equals(id)).findFirst()
            .orElseThrow(()->new IllegalArgumentException("会议不在当前项目中"));
    }

    record Existing(String resourceId,int version,String category) {}
    @PostMapping("/existing")
    public List<String> existing(@PathVariable String project,@RequestBody List<Existing> selected){
        if(selected.isEmpty() || selected.size()>50)throw new IllegalArgumentException("每批可选 1 至 50 份原稿");
        return tx.execute(status->{
            lock(project);
            var result=new ArrayList<String>();
            for(var input:selected){
                var file=files.get(input.resourceId());
                if(!project.equals(file.projectId()) || file.currentVersion()!=input.version())
                    throw new IllegalStateException("项目资料已变化，请刷新后再试");
                validateFile(file.name(),file.sizeBytes());
                var c=category(project,input.category());
                var rule=c.rules().stream().filter(r->file.id().equals(r.resourceId())).findFirst();
                var cat=rule.map(BusinessCatalog.Rule::category).orElse(input.category());
                var id=db.sql("select id from meeting_input where project_id=:p and resource_id=:r")
                    .param("p",project).param("r",file.id()).query(String.class).optional()
                    .orElseGet(()->reserve(project,cat,"resource:"+file.id(),""));
                db.sql("update meeting_input set resource_id=:r,file_version=:v where project_id=:p and id=:i")
                    .param("r",file.id()).param("v",file.currentVersion()).param("p",project).param("i",id).update();
                if(rule.isEmpty() && !cat.equals("UNFILED"))fileRule(project,c,file.id(),file.name(),cat);
                result.add(id);
            }
            return result;
        });
    }
    private void fileRule(String project,BusinessCatalog.Catalog c,String id,String filename,String category){
        var rules=new ArrayList<>(c.rules());
        var name=filename.substring(0,Math.min(filename.length(),120));
        rules.add(new BusinessCatalog.Rule(id,null,null,"resource:"+id,name,category,name,false));
        catalog.save(project,new BusinessCatalog.Save(c.version(),rules));
    }
    private void validateFile(String filename,long size){
        if(!filename.toLowerCase(Locale.ROOT).matches(".+\\.(md|txt|markdown|docx|pdf|vtt|srt)") || size<=0 || size>10485760)
            throw new IllegalArgumentException("请使用 10 MB 以内的文本、字幕、Word (.docx) 或 PDF 原稿");
    }
    @PostMapping("/files")
    public String attach(@PathVariable String project,@RequestParam String category,
            @RequestParam(defaultValue="") String meeting,@RequestParam(defaultValue="0") int expected,
            @RequestParam MultipartFile file) throws java.io.IOException {
        projects.get(project);
        var filename=Objects.toString(file.getOriginalFilename(),"");
        validateFile(filename,file.getSize());
        String digest;
        try{digest="sha256:"+HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(file.getBytes()));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
        return tx.execute(status->{
            lock(project);
            var matches=db.sql("""
                select m.id from meeting_input m join file_version v on v.resource_id=m.resource_id
                and v.version_number=m.file_version where m.project_id=:p and v.checksum=:h
                """).param("p",project).param("h",digest).query(String.class).list();
            if(!matches.isEmpty()){
                if(meeting.isBlank()||matches.contains(meeting))return matches.getFirst();
                throw new IllegalStateException("这份原稿与另一场完全一致，请核对会议链接和下载内容");
            }
            var id=meeting.isBlank()?reserve(project,category,"file:"+UUID.randomUUID(),""):meeting;
            var row=item(project,id);
            if(row.resourceId()!=null){
                var previous=files.get(row.resourceId());

                if(expected!=row.version() || previous.currentVersion()!=expected)
                    throw new IllegalStateException("原稿已更新，请刷新后再操作");
            }
            var c=category(project,row.category());
            var saved=files.upload(project,row.resourceId(),file);
            db.sql("update meeting_input set resource_id=:r,file_version=:v where project_id=:p and id=:id")
                .param("r",saved.id()).param("v",saved.currentVersion()).param("id",id).param("p",project).update();
            if(row.resourceId()==null)fileRule(project,c,saved.id(),saved.name(),row.category());
            return id;
        });
    }
    private String text(MeetingHistory.Entry e){
        if(e.filename().toLowerCase(Locale.ROOT).matches(".+\\.(md|txt|markdown|vtt|srt)")){
            try { return java.nio.file.Files.readString(files.filePath(e.resourceId(),e.version())); }
            catch(java.io.IOException bad){throw new IllegalArgumentException("无法读取口水稿，请使用 UTF-8 文本");}
        }
        var chunks=json.readTree(files.versionEvidence(e.resourceId(),e.version())).path("chunks");
        var buf=new StringBuilder();
        for(var chunk:chunks)buf.append(chunk.path("text").asString()).append("\n");
        return buf.toString();
    }
    @PostMapping("/{id}/analyze")
    public void analyze(@PathVariable String project,@PathVariable String id,@RequestBody Analyze request){
        projects.get(project);
        var e=item(project,id);
        if(e.version()==0 || e.version()!=request.version())throw new IllegalStateException("请先保存本场会议的最新口水稿");
        if(e.version()==e.analyzedVersion())return;
        var source=text(e);
        if(source.isBlank() || source.length()>200000)throw new IllegalArgumentException("原稿为空或超过 20 万字，请检查原稿");
        var names=MeetingHistory.tasks(MeetingHistory.read(db,json,project)).stream()
            .map(row->row.get("id")+" "+row.get("title")).limit(100).toList();
        var session=request.sessionId();
        if(session!=null&&!session.isBlank()&&db.sql("select count(*) from assistant_session where project_id=:p and id=:s")
                .param("p",project).param("s",session).query(Integer.class).single()!=1)
            throw new IllegalArgumentException("请切换至当前项目的对话");
        var note=model.extract(source,e.filename(),json.writeValueAsString(names),session);
        boolean supplied=request.date()!=null&&!request.date().isBlank();
        LocalDate day;
        try {day=LocalDate.parse(Objects.toString(supplied?request.date():note.date(),""));}
        catch(DateTimeException bad){throw new IllegalArgumentException("未识别会议日期，请填写实际开会日期后继续");}
        if(!supplied && !java.util.regex.Pattern.compile(day.getYear()+"[-年./ ]0?"+day.getMonthValue()+"[-月./ ]0?"+day.getDayOfMonth()+"(?![0-9])")
                .matcher(e.filename()+"\n"+source).find())throw new IllegalArgumentException("原稿没有可核对的会议日期，请补充日期");
        tx.executeWithoutResult(status->{
            lock(project);
            var current=item(project,id);
            if(current.version()!=e.version())throw new IllegalStateException("原稿已有新版本，请重新分析");
            if(current.analyzedVersion()==e.version())return;
            db.sql("insert into meeting_revision(meeting_id,file_version,meeting_day,analysis_json) values(:i,:v,:d,:result)")
                .param("i",id).param("v",e.version()).param("d",day.toString()).param("result",json.writeValueAsString(note)).update();
        });
    }
    @DeleteMapping("/{id}")
    public void discard(@PathVariable String project,@PathVariable String id){
        projects.get(project);
        db.sql("delete from meeting_input where project_id=:p and id=:i and resource_id is null")
            .param("p",project).param("i",id).update();
    }
}
