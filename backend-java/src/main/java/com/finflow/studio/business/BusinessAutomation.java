package com.finflow.studio.business;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.assistant.FixedWorkService;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import java.time.Instant;
import java.util.*;

/** Durable fixed-work dispatch. A persisted request survives process interruption and is retried by identity. */
@Service
public class BusinessAutomation {
 private final JdbcClient jdbc;private final ProjectService projects;private final FixedWorkService works;private final TransactionTemplate tx;
 public BusinessAutomation(JdbcClient jdbc,ProjectService projects,FixedWorkService works,org.springframework.transaction.PlatformTransactionManager manager){this.jdbc=jdbc;this.projects=projects;this.works=works;this.tx=new TransactionTemplate(manager);}
 public record Binding(String id,String sessionId,String definitionId,String title,int intervalMinutes,boolean enabled,Instant nextAt,String lastRun,String error){}
 public record Save(String sessionId,String definitionId,String title,int intervalMinutes,boolean enabled){}
 public List<Binding> list(String project){projects.get(project);return jdbc.sql("select * from business_automation where project_id=:p order by updated_at desc").param("p",project).query((r,n)->new Binding(r.getString("id"),r.getString("session_id"),r.getString("definition_id"),r.getString("title"),r.getInt("interval_minutes"),r.getBoolean("enabled"),r.getTimestamp("next_at").toInstant(),r.getString("last_run"),r.getString("last_error"))).list();}
 public Binding save(String project,Save body){
  projects.get(project);BusinessService.text(body.title(),"名称",200);if(body.intervalMinutes()<1||body.intervalMinutes()>10080)throw new IllegalArgumentException("检查间隔需为1至10080分钟");
  var state=works.state(project,body.sessionId());if(state.definition()==null||!state.definition().id().equals(body.definitionId()))throw new IllegalStateException("请选择当前已发布工序版本");
  if(state.runs().stream().anyMatch(r->Set.of("QUEUED","RUNNING","CANCEL_REQUESTED").contains(r.status())))throw new IllegalStateException("工序正在执行，请完成后修改绑定；暂停可单独操作");
  return tx.execute(status->{
   jdbc.sql("select id from project where id=:p for update").param("p",project).query(String.class).single();
   var old=list(project).stream().filter(b->b.sessionId().equals(body.sessionId())).findFirst();String id=old.map(Binding::id).orElseGet(()->UUID.randomUUID().toString());
   if(old.isPresent()){
    // Never silently replace a possibly delivered operation with a different definition.
    var pending=jdbc.sql("select pending_request from business_automation where id=:id").param("id",id).query(String.class).single();
    if(!pending.isEmpty()&&!old.get().definitionId().equals(body.definitionId()))throw new IllegalStateException("上次派发尚未核对，不能切换版本");
    String acknowledgedRun=old.get().lastRun();
    if(body.enabled()&&pending.isEmpty()&&!acknowledgedRun.isEmpty()){
     var previous=state.runs().stream().filter(r->r.id().equals(old.get().lastRun())).findFirst();
     if(previous.isEmpty()||!previous.get().status().equals("SUCCEEDED")){
      var latest=state.runs().isEmpty()?null:state.runs().getFirst();
      if(latest==null||!latest.status().equals("SUCCEEDED")||!latest.definitionId().equals(body.definitionId())||latest.id().equals(acknowledgedRun))throw new IllegalStateException("请先核对上次执行结果，并手动验证当前工序成功后再启用自动执行");
      acknowledgedRun=latest.id();
     }
    }
    jdbc.sql("update business_automation set last_run=:r where id=:id").param("r",acknowledgedRun).param("id",id).update();
    jdbc.sql("update business_automation set definition_id=:d,title=:t,interval_minutes=:i,enabled=:e,next_at=:now,last_error='',updated_at=:now where id=:id").param("d",body.definitionId()).param("t",body.title()).param("i",body.intervalMinutes()).param("e",body.enabled()).param("now",Instant.now()).param("id",id).update();
   } else jdbc.sql("insert into business_automation(id,project_id,session_id,definition_id,owner_id,title,interval_minutes,enabled,next_at,updated_at) values(:id,:p,:s,:d,:a,:t,:i,:e,:now,:now)").param("id",id).param("p",project).param("s",body.sessionId()).param("d",body.definitionId()).param("a",ActorContext.current()).param("t",body.title()).param("i",body.intervalMinutes()).param("e",body.enabled()).param("now",Instant.now()).update();
   return list(project).stream().filter(b->b.id().equals(id)).findFirst().orElseThrow();
  });
 }
 public void pause(String project,String id){projects.get(project);jdbc.sql("update business_automation set enabled=false,updated_at=:now where id=:id and project_id=:p").param("id",id).param("p",project).param("now",Instant.now()).update();}
 record Due(String id,String project,String owner){}
 @Scheduled(fixedDelayString="${finflow.business.scheduler-poll-ms:30000}") public void tick(){
  var due=jdbc.sql("select a.id,a.project_id,a.owner_id from business_automation a join project p on p.id=a.project_id where a.enabled=true and p.deleted=false and (a.pending_request<>'' or a.next_at<=:now) order by a.next_at limit 20").param("now",Instant.now()).query((r,n)->new Due(r.getString(1),r.getString(2),r.getString(3))).list();
  for(var item:due)ActorContext.runAs(item.owner(),()->dispatch(item));
 }
 private void dispatch(Due item){
  try {tx.executeWithoutResult(status->{
   projects.get(item.project());jdbc.sql("select id from business_automation where id=:id for update").param("id",item.id()).query(String.class).single();
   var binding=list(item.project()).stream().filter(b->b.id().equals(item.id())).findFirst().orElseThrow();if(!binding.enabled())return;
   var state=works.state(item.project(),binding.sessionId());
   if(state.definition()==null||!state.definition().id().equals(binding.definitionId()))throw new IllegalStateException("工序已发布新版本，自动执行已暂停，请核对并更新绑定");
   String pending=jdbc.sql("select pending_request from business_automation where id=:id").param("id",item.id()).query(String.class).single();
   if(pending.isBlank()){
    if(state.runs().stream().anyMatch(r->Set.of("QUEUED","RUNNING","CANCEL_REQUESTED").contains(r.status())))return;
    if(!binding.lastRun().isEmpty()){
     var last=state.runs().stream().filter(r->r.id().equals(binding.lastRun())).findFirst();
     if(last.isEmpty()||!last.get().status().equals("SUCCEEDED"))throw new IllegalStateException("上次自动执行未成功，已暂停；请核对结果后重新启用");
    }
    if(binding.nextAt().isAfter(Instant.now()))return;
    pending=UUID.randomUUID().toString();
    jdbc.sql("update business_automation set pending_request=:r where id=:id").param("r",pending).param("id",item.id()).update();
   }
  });
  // Claim is committed before attempting dispatch. Recovery reuses the same request ID.
  tx.executeWithoutResult(status->{
   jdbc.sql("select id from business_automation where id=:id for update").param("id",item.id()).query(String.class).single();
   var binding=list(item.project()).stream().filter(b->b.id().equals(item.id())).findFirst().orElseThrow();
   var pending=jdbc.sql("select pending_request from business_automation where id=:id").param("id",item.id()).query(String.class).single();
   if(!binding.enabled()||pending.isEmpty())return;
   var run=works.startAutomation(item.project(),binding.sessionId(),new FixedWorkService.Start(binding.definitionId(),pending));
   jdbc.sql("update business_automation set pending_request='',last_run=:run,next_at=:next,last_error='',updated_at=:now where id=:id").param("run",run.id()).param("next",Instant.now().plusSeconds(binding.intervalMinutes()*60L)).param("now",Instant.now()).param("id",item.id()).update();
  });
  }catch(Exception e){jdbc.sql("update business_automation set enabled=false,last_error=:error,updated_at=:now where id=:id").param("error",Objects.toString(e.getMessage(),"派发失败，请检查服务日志").substring(0,Math.min(1000,Objects.toString(e.getMessage(),"派发失败，请检查服务日志").length()))).param("now",Instant.now()).param("id",item.id()).update();}
 }
 @RestController @RequestMapping("/api/projects/{project}/business/automations")
 public static class Controller {
  private final BusinessAutomation automation;public Controller(BusinessAutomation automation){this.automation=automation;}
  @GetMapping public Object list(@PathVariable String project){return automation.list(project);}
  @PostMapping public Object save(@PathVariable String project,@RequestBody Save body){return automation.save(project,body);}
  @PostMapping("/{id}/pause") public void pause(@PathVariable String project,@PathVariable String id){automation.pause(project,id);}
 }
}
