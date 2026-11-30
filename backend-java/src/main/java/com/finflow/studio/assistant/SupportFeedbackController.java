package com.finflow.studio.assistant;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import java.time.*;
@RestController
@RequestMapping("/api/support/feedback")
public class SupportFeedbackController {
 private final FixedAccountService accounts;private final JdbcClient jdbc;
 public SupportFeedbackController(FixedAccountService accounts,JdbcClient jdbc){this.accounts=accounts;this.jdbc=jdbc;}
 public record Feedback(String id,String runId,String projectId,String actor,String note,Instant createdAt,String status,String resolution,int revision){}
 public record Update(String status,String resolution,int expectedRevision){}
 @GetMapping public List<Feedback> list(){
  accounts.requireAdmin();
  return jdbc.sql("select * from execution_review where kind='FEEDBACK' order by created_at desc limit 100")
    .query((rs,i)->new Feedback(rs.getString("id"),rs.getString("run_id"),rs.getString("project_id"),rs.getString("actor_id"),rs.getString("note"),rs.getTimestamp("created_at").toInstant(),rs.getString("support_status"),rs.getString("resolution"),rs.getInt("revision"))).list();
 }
 @PatchMapping("/{id}") public void update(@PathVariable String id,@RequestBody Update request){
  accounts.requireAdmin();
  if(!Set.of("OPEN","IN_PROGRESS","RESOLVED").contains(Objects.toString(request.status(),"")))throw new IllegalArgumentException("反馈状态无效");
  String resolution=Objects.toString(request.resolution(),"").trim();
  if(resolution.length()>2000 || request.status().equals("RESOLVED")&&resolution.length()<5)throw new IllegalArgumentException("处理说明最多2000字，解决问题时至少填写5字");
  int changed=jdbc.sql("update execution_review set support_status=:status,resolution=:note,revision=revision+1,handled_by=:actor,handled_at=:now where id=:id and kind='FEEDBACK' and revision=:revision")
    .param("id",id).param("status",request.status()).param("note",resolution).param("revision",request.expectedRevision()).param("actor",ActorContext.current()).param("now",Instant.now()).update();
  if(changed!=1)throw new IllegalStateException("反馈已更新或不存在，请刷新后再处理");
 }
}
