package com.finflow.studio.assistant;

import com.finflow.studio.business.BusinessService;
import com.finflow.studio.knowledge.KnowledgeService;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
class ObjectProjection {
    private final JdbcClient jdbc;
    private final KnowledgeService knowledge;
    private final BusinessService business;
    private final ObjectMapper json;

    ObjectProjection(JdbcClient jdbc, KnowledgeService knowledge, BusinessService business, ObjectMapper json) {
        this.jdbc=jdbc; this.knowledge=knowledge; this.business=business; this.json=json;
    }

    private record Saved(int sourceVersion,String file,int version) {}

    @Transactional
    public FixedWorkService.Bound save(String project,String key,int version,String view,String name) {
        var current=business.read(project,key,version);
        jdbc.sql("select id from business_object where id=:id for update").param("id",current.id()).query(String.class).single();
        var saved=jdbc.sql("select object_version,file_id,file_version from business_projection_file where object_id=:o and view_key=:k")
                .param("o",current.id()).param("k",view).query((r,i)->new Saved(r.getInt(1),r.getString(2),r.getInt(3))).optional().orElse(null);
        if(saved!=null && saved.sourceVersion()>version) throw new IllegalStateException("已有更新的台账成果，不能覆盖");
        boolean hasFile=saved!=null && jdbc.sql("select count(*) from file_resource where id=:f and project_id=:p")
                .param("f",saved.file()).param("p",project).query(Integer.class).single()==1;
        if(hasFile && saved.sourceVersion()==version)
            return new FixedWorkService.Bound(saved.file(),saved.version(),name,"FILE");
        var doc=view.equals("@progress")?ProgressReport.render(current,business.read(project,key,Math.max(0,version-1)))
                :business.view(project,key,view,version);
        PresentationDocument.validate(json.convertValue(doc,Map.class));
        var bytes=json.writeValueAsString(doc).getBytes(StandardCharsets.UTF_8);
        if(bytes.length>2_000_000) throw new IllegalStateException("成果过大，请缩小展示范围");
        var file=hasFile?knowledge.createTextVersion(saved.file(),saved.version(),bytes)
                :knowledge.importBytes(project,name,"application/json",bytes);
        if(saved!=null) jdbc.sql("delete from business_projection_file where object_id=:o and view_key=:k")
                .param("o",current.id()).param("k",view).update();
        jdbc.sql("insert into business_projection_file(object_id,view_key,object_version,file_id,file_version) values(:o,:k,:v,:f,:n)")
                .param("o",current.id()).param("k",view).param("v",version).param("f",file.id()).param("n",file.currentVersion()).update();
        return new FixedWorkService.Bound(file.id(),file.currentVersion(),name,"FILE");
    }
}
