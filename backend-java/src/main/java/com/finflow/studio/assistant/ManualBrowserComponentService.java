package com.finflow.studio.assistant;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.project.ProjectService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;

@Service
public class ManualBrowserComponentService {
    private static final String KIND = "MANUAL_BROWSER";
    private final JdbcClient jdbc;
    private final ProjectService projects;
    private final AgentWorkService works;
    private final TechnicalArtifactService artifacts;
    private final ObjectMapper json;
    public ManualBrowserComponentService(JdbcClient jdbc, ProjectService projects, AgentWorkService works, TechnicalArtifactService artifacts, ObjectMapper json) {
        this.jdbc=jdbc; this.projects=projects; this.works=works; this.artifacts=artifacts; this.json=json;
    }
    public record Version(String id,String title,String programHash,String recorderId,String status,int stepCount,Instant createdAt,List<TechnicalArtifactService.Artifact> artifacts) {}
    public record Save(String recordId, Map<String,Object> program, String script, boolean verified) {}
    public record Detail(Version version,Map<String,Object> program) {}
    private void requireStage(String project,String session,String stage) {
        projects.get(project);
        if(stage==null || stage.isBlank() || stage.length()>160 || works.list(project).stream()
                .filter(w->session.equals(w.sessionId())).noneMatch(w->w.stages().stream().anyMatch(s->stage.equals(s.id()))))
            throw new IllegalArgumentException("业务工序不存在或不属于当前工作");
    }
    private List<Version> versions(String project,String session,String stage) {
        return jdbc.sql("""
                select id,title,program_hash,recorder_id,status,step_count,created_at
                from manual_browser_component where project_id=:project and session_id=:session and stage_id=:stage
                and owner_id=:owner order by updated_at desc,created_at desc
                """).param("project",project).param("session",session).param("stage",stage).param("owner",ActorContext.current())
                .query((rs,n)->new Version(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getInt(6),
                        rs.getTimestamp(7).toInstant(),artifacts.list(KIND,rs.getString(1)))).list();
    }
    public List<Version> list(String project,String session,String stage) {
        requireStage(project,session,stage);return versions(project,session,stage);
    }
    @Transactional
    public synchronized Version save(String project,String session,String stage,Save payload) {
        requireStage(project,session,stage);
        var p=payload.program();String script=payload.script();
        // Persist only native parameterized source and manifest; never execute them in Java.
        if(p==null || !(p.get("version") instanceof Number v) || v.intValue()!=3
                || !(p.get("hash") instanceof String hash) || !hash.matches("[a-f0-9]{64}")
                || !(p.get("nativeBody") instanceof String body) || body.isBlank() || body.length()>200000
                || !(p.get("nativeSource") instanceof String source) || source.isBlank() || source.length()>300000
                || !(p.get("steps") instanceof List<?> steps) || steps.isEmpty() || steps.size()>200
                || !(p.get("parameters") instanceof List<?>)
                || payload.recordId()==null || !payload.recordId().matches("[a-f0-9-]{36}")
                || script==null || script.length()>350000 || !script.endsWith(source))
            throw new IllegalArgumentException("只接受已整理的原生 Playwright 技术组件");
        var encoded=json.writeValueAsString(p);
        if(encoded.length()>2_000_000) throw new IllegalArgumentException("技术组件过大");
        var title=Objects.toString(p.get("title"),"网页操作");
        if(title.isBlank()||title.length()>120)throw new IllegalArgumentException("组件名称不合法");
        var prior=versions(project,session,stage).stream().filter(x->x.programHash().equals(hash)).findFirst();
        var id=prior.map(Version::id).orElseGet(()->UUID.randomUUID().toString());
        var prefix="网页脚本-"+id.substring(0,8);
        artifacts.save(project,KIND,id,"manifest",prefix+".json",encoded);
        artifacts.save(project,KIND,id,"script",prefix+".py",script);
        var state=payload.verified()||prior.map(x->"VERIFIED".equals(x.status())).orElse(false)?"VERIFIED":"RECORDED";
        if(prior.isEmpty())jdbc.sql("""
                insert into manual_browser_component(id,project_id,session_id,stage_id,owner_id,title,program_hash,recorder_id,status,step_count,created_at,updated_at)
                values(:id,:project,:session,:stage,:owner,:title,:hash,:recorder,:status,:steps,:now,:now)
                """).param("id",id).param("project",project).param("session",session).param("stage",stage).param("owner",ActorContext.current())
                .param("title",title).param("hash",hash).param("recorder",payload.recordId()).param("status",state).param("steps",steps.size()).param("now",Instant.now()).update();
        else jdbc.sql("update manual_browser_component set status=:status,recorder_id=:recorder,updated_at=:now where id=:id")
                .param("status",state).param("recorder",payload.recordId()).param("now",Instant.now()).param("id",id).update();
        return versions(project,session,stage).stream().filter(x->x.id().equals(id)).findFirst().orElseThrow();
    }
    @SuppressWarnings("unchecked")
    public Detail detail(String project,String session,String stage,String id) {
        var version=list(project,session,stage).stream().filter(x->id.equals(x.id())).findFirst()
                .orElseThrow(()->new IllegalArgumentException("技术组件不存在"));
        var manifest=version.artifacts().stream().filter(a->"manifest".equals(a.part())).findFirst().orElseThrow();
        var p=(Map<String,Object>)json.readValue(artifacts.read(manifest),Map.class);
        return new Detail(version,p);
    }
}
