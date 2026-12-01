package com.finflow.studio.business;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.assistant.FixedWorkService;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;

import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

/** Persistent scheduling triggers. The fixed-work queue owns all business execution. */
@Service
public class BusinessAutomation {
    private static final Set<String> ACTIVE = Set.of("QUEUED", "RUNNING", "WAITING_INPUT", "CANCEL_REQUESTED");
    private final JdbcClient jdbc;
    private final ProjectService projects;
    private final FixedWorkService works;
    private final TransactionTemplate tx;

    public BusinessAutomation(JdbcClient jdbc, ProjectService projects, FixedWorkService works,
                              org.springframework.transaction.PlatformTransactionManager manager) {
        this.jdbc = jdbc; this.projects = projects; this.works = works; this.tx = new TransactionTemplate(manager);
    }

    public record Binding(String id, String sessionId, String definitionId, String title, int intervalMinutes,
                          boolean enabled, Instant nextAt, String lastRun, String error,
                          String scheduleType, String cronExpression, String timezone, Instant firstAt) {}
    public record Save(String sessionId, String definitionId, String title, int intervalMinutes, boolean enabled,
                       String scheduleType, String cronExpression, String timezone, Instant firstAt) {
        public Save(String sessionId, String definitionId, String title, int intervalMinutes, boolean enabled) {
            this(sessionId, definitionId, title, intervalMinutes, enabled, "INTERVAL", "", "Asia/Shanghai", null);
        }
    }
    public record Fire(String id, Instant scheduledAt, String status, String firstRunId, String runId,
                       int retryCount, String error, Instant updatedAt) {}
    private record Schedule(String type, int minutes, String cron, String zone, Instant firstAt) {
        Instant next(Instant after) {
            return switch (type) {
                case "ONCE" -> firstAt;
                case "INTERVAL" -> after.plusSeconds(minutes * 60L);
                case "CRON" -> Objects.requireNonNull(CronExpression.parse(cron).next(after.atZone(ZoneId.of(zone))), "无法计算下一次执行时间").toInstant();
                default -> throw new IllegalArgumentException("不支持的调度类型");
            };
        }
        Instant initial(Instant now) {
            if (firstAt != null && firstAt.isAfter(now)) return firstAt;
            if (type.equals("ONCE")) throw new IllegalArgumentException("单次执行时间须晚于当前时间");
            return next(now);
        }
    }
    private static Schedule validate(Save body) {
        String type = Objects.toString(body.scheduleType(), "INTERVAL").toUpperCase(Locale.ROOT);
        if (!Set.of("INTERVAL", "CRON", "ONCE").contains(type)) throw new IllegalArgumentException("不支持的调度类型");
        String zone = Objects.toString(body.timezone(), "Asia/Shanghai");
        ZoneId.of(zone);
        String cron = Objects.toString(body.cronExpression(), "").trim();
        int minutes = body.intervalMinutes();
        if (type.equals("INTERVAL") && (minutes < 1 || minutes > 10080)) throw new IllegalArgumentException("检查间隔需为1至10080分钟");
        if (type.equals("CRON")) {
            // Minute-resolution schedules, not sub-minute polling loops.
            if (cron.isBlank() || !cron.split("\\s+")[0].equals("0")) throw new IllegalArgumentException("日历调度需使用以0秒开头的六字段Cron表达式");
            CronExpression.parse(cron);
        }
        if (type.equals("ONCE") && body.firstAt() == null) throw new IllegalArgumentException("请选择单次执行时间");
        return new Schedule(type, type.equals("INTERVAL") ? minutes : 1, type.equals("CRON") ? cron : "", zone, body.firstAt());
    }
    private Schedule schedule(Binding b) { return new Schedule(b.scheduleType(), b.intervalMinutes(), b.cronExpression(), b.timezone(), b.firstAt()); }

    public List<Binding> list(String project) {
        projects.get(project);
        return jdbc.sql("select * from business_automation where project_id=:p and owner_id=:owner order by updated_at desc")
                .param("p", project).param("owner", ActorContext.current()).query((r,n) -> new Binding(r.getString("id"), r.getString("session_id"),
                        r.getString("definition_id"), r.getString("title"), r.getInt("interval_minutes"), r.getBoolean("enabled"),
                        r.getTimestamp("next_at").toInstant(), r.getString("last_run"), r.getString("last_error"),
                        r.getString("schedule_type"), r.getString("cron_expression"), r.getString("timezone"),
                        r.getTimestamp("first_at") == null ? null : r.getTimestamp("first_at").toInstant())).list();
    }
    private Binding get(String project, String id) { return list(project).stream().filter(b -> b.id().equals(id)).findFirst().orElseThrow(() -> new IllegalArgumentException("调度不存在或不属于当前用户")); }
    public List<Fire> history(String project, String id) {
        get(project, id);
        return jdbc.sql("select * from business_automation_fire where automation_id=:id order by scheduled_at desc limit 50")
                .param("id", id).query((r,n) -> new Fire(r.getString("id"), r.getTimestamp("scheduled_at").toInstant(), r.getString("status"),
                        r.getString("first_run_id"), r.getString("run_id"), r.getInt("retry_count"), r.getString("error"), r.getTimestamp("updated_at").toInstant())).list();
    }
    public Map<String,Object> status(String project, String session) {
        var binding = list(project).stream().filter(b -> b.sessionId().equals(session)).findFirst();
        return binding.<Map<String,Object>>map(b -> Map.of("binding", b, "history", history(project, b.id()))).orElseGet(() -> Map.of("history", List.of()));
    }
    public Binding save(String project, Save body) {
        projects.get(project); BusinessService.text(body.title(), "名称", 200);
        var config = validate(body); var now = Instant.now(); var next = config.initial(now);
        var state = works.state(project, body.sessionId());
        if (state.definition() == null || !state.definition().id().equals(body.definitionId())) throw new IllegalStateException("请选择当前已发布工序版本");
        if (body.enabled() && !state.definition().verified()) throw new IllegalStateException("请先成功执行并验证当前工序版本，再启用调度");
        if (state.runs().stream().anyMatch(r -> ACTIVE.contains(r.status()))) throw new IllegalStateException("工序正在执行，请完成后修改绑定；暂停可单独操作");
        return tx.execute(status -> {
            jdbc.sql("select id from project where id=:p for update").param("p",project).query(String.class).single();
            var old = list(project).stream().filter(b -> b.sessionId().equals(body.sessionId())).findFirst();
            String id = old.map(Binding::id).orElseGet(() -> UUID.randomUUID().toString());
            if (old.isPresent()) {
                lock(id);
                String pending = text(id,"pending_request"), fire = text(id,"active_fire");
                if (!fire.isBlank() && pending.isBlank()) {
                    var f=fire(fire); var previousRun=findRun(state,f.runId());
                    if (previousRun!=null && !ACTIVE.contains(previousRun.status())) {
                        finishFire(old.get(),f,previousRun.status(),Objects.toString(previousRun.error(),""),!previousRun.status().equals("SUCCEEDED"));
                        fire="";
                    }
                }
                if ((!pending.isBlank() || !fire.isBlank()) && !old.get().definitionId().equals(body.definitionId())) throw new IllegalStateException("上次派发尚未核对，不能切换版本");
                String acknowledged = old.get().lastRun();
                if (body.enabled() && pending.isBlank() && fire.isBlank() && !acknowledged.isBlank()) {
                    var previous = findRun(state, acknowledged);
                    if (previous == null || !previous.status().equals("SUCCEEDED")) {
                        var latest = state.runs().isEmpty() ? null : state.runs().getFirst();
                        if (latest == null || !latest.status().equals("SUCCEEDED") || !latest.definitionId().equals(body.definitionId()) || latest.id().equals(acknowledged))
                            throw new IllegalStateException("请先核对上次执行结果，并手动验证当前工序成功后再启用自动执行");
                        acknowledged = latest.id();
                    }
                }
                jdbc.sql("update business_automation set definition_id=:d,title=:t,interval_minutes=:i,enabled=:e,next_at=:next,last_run=:r,last_error='',updated_at=:now,schedule_type=:kind,cron_expression=:cron,timezone=:zone,first_at=:first where id=:id")
                        .param("d",body.definitionId()).param("t",body.title()).param("i",config.minutes()).param("e",body.enabled()).param("next",next).param("r",acknowledged).param("now",now).param("kind",config.type()).param("cron",config.cron()).param("zone",config.zone()).param("first",config.firstAt()).param("id",id).update();
            } else {
                jdbc.sql("insert into business_automation(id,project_id,session_id,definition_id,owner_id,title,interval_minutes,enabled,next_at,updated_at,schedule_type,cron_expression,timezone,first_at) values(:id,:p,:s,:d,:a,:t,:i,:e,:next,:now,:kind,:cron,:zone,:first)")
                        .param("id",id).param("p",project).param("s",body.sessionId()).param("d",body.definitionId()).param("a",ActorContext.current()).param("t",body.title()).param("i",config.minutes()).param("e",body.enabled()).param("next",next).param("now",now).param("kind",config.type()).param("cron",config.cron()).param("zone",config.zone()).param("first",config.firstAt()).update();
            }
            return get(project,id);
        });
    }
    public void pause(String project, String id) {
        get(project,id);
        tx.executeWithoutResult(status -> {
            lock(id); var b=get(project,id);
            String pending=text(id,"pending_request"), active=text(id,"active_fire");
            if (!pending.isBlank() && !active.isBlank()) {
                var f=fire(active);
                var delivered=works.state(project,b.sessionId()).runs().stream().filter(r->pending.equals(r.requestId())).findFirst().orElse(null);
                if (delivered==null) {
                    finishFire(b,f,f.runId().isBlank()?"SKIPPED":"FAILED",f.runId().isBlank()?"派发前已暂停":f.error(),true);
                } else {
                    jdbc.sql("update business_automation_fire set first_run_id=:first,run_id=:run,status=:s,updated_at=:now where id=:id")
                            .param("first",f.firstRunId().isBlank()?delivered.id():f.firstRunId()).param("run",delivered.id()).param("s",delivered.status()).param("now",Instant.now()).param("id",f.id()).update();
                    jdbc.sql("update business_automation set pending_request='',last_run=:run where id=:id").param("run",delivered.id()).param("id",id).update();
                }
            }
            jdbc.sql("update business_automation set enabled=false,updated_at=:now where id=:id and project_id=:p and owner_id=:owner")
                    .param("id",id).param("p",project).param("owner",ActorContext.current()).param("now",Instant.now()).update();
        });
    }
    private void lock(String id) { jdbc.sql("select id from business_automation where id=:id for update").param("id",id).query(String.class).single(); }
    private String text(String id,String column) {
        if (!Set.of("pending_request","active_fire").contains(column)) throw new IllegalArgumentException("Invalid internal column");
        return jdbc.sql("select "+column+" from business_automation where id=:id").param("id",id).query(String.class).single();
    }
    private static FixedWorkService.Run findRun(FixedWorkService.State state,String id) { return state.runs().stream().filter(r -> r.id().equals(id)).findFirst().orElse(null); }
    private record Due(String id, String project, String owner) {}
    @Scheduled(fixedDelayString="${finflow.business.scheduler-poll-ms:5000}")
    public void tick() {
        var due = jdbc.sql("select a.id,a.project_id,a.owner_id from business_automation a join project p on p.id=a.project_id where p.deleted=false and (a.active_fire<>'' or (a.enabled=true and (a.pending_request<>'' or a.next_at<=:now))) order by a.next_at limit 50")
                .param("now",Instant.now()).query((r,n)->new Due(r.getString(1),r.getString(2),r.getString(3))).list();
        for (var item : due) ActorContext.runAs(item.owner(), () -> dispatch(item));
    }
    private Fire fire(String id) {
        return jdbc.sql("select * from business_automation_fire where id=:id").param("id",id).query((r,n) -> new Fire(r.getString("id"),r.getTimestamp("scheduled_at").toInstant(),r.getString("status"),r.getString("first_run_id"),r.getString("run_id"),r.getInt("retry_count"),r.getString("error"),r.getTimestamp("updated_at").toInstant())).single();
    }
    private boolean agentActive(String session) {
        return jdbc.sql("select count(*) from assistant_run where session_id=:s and status in ('QUEUED','RUNNING','WAITING_CONFIRMATION')").param("s",session).query(Integer.class).single()>0;
    }
    private static boolean transientFailure(String error) {
        return error != null && error.matches("(?is).*(超时|时限|timeout|连接失败|连接中断|网络异常|服务暂时|服务重启|暂不可用|connection reset|stream disconnected).*" );
    }
    private static String message(Exception e) { var m=Objects.toString(e.getMessage(),"调度派发失败，请检查服务日志"); return m.substring(0,Math.min(1000,m.length())); }
    private void finishFire(Binding b, Fire f, String status, String error, boolean pause) {
        jdbc.sql("update business_automation_fire set status=:s,error=:e,updated_at=:now where id=:id").param("s",status).param("e",error).param("now",Instant.now()).param("id",f.id()).update();
        var now=Instant.now(); boolean enabled=b.enabled()&&!pause&&!b.scheduleType().equals("ONCE");
        var next=enabled&&!b.nextAt().isAfter(now)?schedule(b).next(now):b.nextAt();
        jdbc.sql("update business_automation set active_fire='',pending_request='',enabled=:enabled,last_error=:e,next_at=:next,updated_at=:now where id=:id")
                .param("enabled",enabled).param("e",error).param("next",next).param("now",now).param("id",b.id()).update();
    }
    private void claim(Due item) {
        lock(item.id()); var binding=get(item.project(),item.id()); var now=Instant.now();
        var state=works.state(item.project(),binding.sessionId());
        String active=text(item.id(),"active_fire"), pending=text(item.id(),"pending_request");
        if (!active.isBlank()) {
            var f=fire(active);
            if (!pending.isBlank()) return; // A durable dispatch or retry is already claimed.
            var run=findRun(state,f.runId());
            if (run==null) { finishFire(binding,f,"FAILED","执行记录不可核对，已暂停",true); return; }
            if (ACTIVE.contains(run.status())) {
                if (!f.status().equals(run.status())) jdbc.sql("update business_automation_fire set status=:s,updated_at=:now where id=:id").param("s",run.status()).param("now",now).param("id",active).update();
                return;
            }
            if (run.status().equals("SUCCEEDED")) { finishFire(binding,f,"SUCCEEDED","",false); return; }
            if (binding.enabled() && run.status().equals("FAILED") && run.canResume() && f.retryCount()==0 && transientFailure(run.error()) && !agentActive(binding.sessionId())
                    && state.definition()!=null && state.definition().id().equals(binding.definitionId()) && state.runs().stream().noneMatch(r->ACTIVE.contains(r.status()))) {
                String retry=UUID.nameUUIDFromBytes((f.id()+":retry").getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
                jdbc.sql("update business_automation_fire set status='RETRYING',retry_count=1,error=:e,updated_at=:now where id=:id").param("e",Objects.toString(run.error(),"")).param("now",now).param("id",active).update();
                jdbc.sql("update business_automation set pending_request=:r where id=:id").param("r",retry).param("id",item.id()).update();
                return;
            }
            finishFire(binding,f,run.status(),Objects.toString(run.error(),"本次未完成"),true); return;
        }
        if (!binding.enabled()) return;
        if (state.definition()==null || !state.definition().id().equals(binding.definitionId())) throw new IllegalStateException("工序已发布新版本，自动执行已暂停，请核对并更新绑定");
        if (!state.definition().verified()) throw new IllegalStateException("当前工序尚未验证成功，自动执行已暂停");
        if (pending.isBlank()) {
            if (binding.nextAt().isAfter(now)) return;
            if (!binding.lastRun().isBlank()) {
                var previous=findRun(state,binding.lastRun());
                if (previous==null || !previous.status().equals("SUCCEEDED")) throw new IllegalStateException("上次自动执行未成功，已暂停；请核对结果后重新启用");
            }
            if (agentActive(binding.sessionId()) || state.runs().stream().anyMatch(r->ACTIVE.contains(r.status()))) {
                // One-time triggers wait for the current work; recurring triggers skip the occupied slot.
                if (!binding.scheduleType().equals("ONCE")) {
                    String fireId=UUID.randomUUID().toString();
                    jdbc.sql("insert into business_automation_fire(id,automation_id,scheduled_at,status,error,updated_at) values(:id,:a,:at,'SKIPPED','已有执行或Agent正在修改，本次不重复启动',:now)").param("id",fireId).param("a",binding.id()).param("at",binding.nextAt()).param("now",now).update();
                    jdbc.sql("update business_automation set next_at=:next,updated_at=:now where id=:id").param("next",schedule(binding).next(now)).param("now",now).param("id",binding.id()).update();
                }
                return;
            }
            pending=UUID.randomUUID().toString();
        }
        String fireId=UUID.randomUUID().toString();
        jdbc.sql("insert into business_automation_fire(id,automation_id,scheduled_at,status,updated_at) values(:id,:a,:at,'DISPATCHING',:now)").param("id",fireId).param("a",binding.id()).param("at",binding.nextAt()).param("now",now).update();
        jdbc.sql("update business_automation set active_fire=:f,pending_request=:r,next_at=:next,updated_at=:now where id=:id")
                .param("f",fireId).param("r",pending).param("next",schedule(binding).next(now)).param("now",now).param("id",binding.id()).update();
    }
    private void dispatch(Due item) {
        try {
            tx.executeWithoutResult(status -> claim(item));
            // A committed claim survives a restart. Stable request IDs make enqueue/resume idempotent.
            tx.executeWithoutResult(status -> {
                lock(item.id()); var b=get(item.project(),item.id()); String pending=text(item.id(),"pending_request"), active=text(item.id(),"active_fire");
                if (!b.enabled() || pending.isBlank() || active.isBlank()) return;
                var f=fire(active); var state=works.state(item.project(),b.sessionId());
                if (state.definition()==null || !state.definition().id().equals(b.definitionId())) throw new IllegalStateException("工序已发布新版本，自动执行已暂停，请核对并更新绑定");
                // Reconcile a previously delivered request before attempting a new dispatch.
                var delivered=state.runs().stream().filter(r->pending.equals(r.requestId())).findFirst().orElse(null);
                if (delivered==null && (agentActive(b.sessionId()) || state.runs().stream().anyMatch(r->ACTIVE.contains(r.status())))) return;
                var run=delivered!=null ? delivered : f.retryCount()>0
                        ? works.resume(item.project(),b.sessionId(),f.runId(),new FixedWorkService.Resume(pending))
                        : works.startAutomation(item.project(),b.sessionId(),new FixedWorkService.Start(b.definitionId(),pending));
                jdbc.sql("update business_automation_fire set first_run_id=:first,run_id=:run,status=:s,updated_at=:now where id=:id")
                        .param("first",f.firstRunId().isBlank()?run.id():f.firstRunId()).param("run",run.id()).param("s",run.status()).param("now",Instant.now()).param("id",f.id()).update();
                jdbc.sql("update business_automation set pending_request='',last_run=:run,last_error='',updated_at=:now where id=:id")
                        .param("run",run.id()).param("now",Instant.now()).param("id",b.id()).update();
            });
        } catch (Exception e) {
            String error=message(e);
            if (error.contains("原执行仍在收尾") || error.contains("Agent正在修改") || error.contains("等待当前队列")) return;
            jdbc.sql("update business_automation set enabled=false,last_error=:error,updated_at=:now where id=:id").param("error",error).param("now",Instant.now()).param("id",item.id()).update();
            String active=text(item.id(),"active_fire");
            if(!active.isBlank() && !text(item.id(),"pending_request").isBlank()) jdbc.sql("update business_automation_fire set status='DISPATCH_FAILED',error=:error,updated_at=:now where id=:id").param("error",error).param("now",Instant.now()).param("id",active).update();
        }
    }

    @RestController @RequestMapping("/api/projects/{project}/business/automations")
    public static class Controller {
        private final BusinessAutomation automation;
        public Controller(BusinessAutomation automation) { this.automation=automation; }
        @GetMapping public Object list(@PathVariable String project) { return automation.list(project); }
        @GetMapping("/work/{session}") public Object status(@PathVariable String project,@PathVariable String session) { return automation.status(project,session); }
        @GetMapping("/{id}/history") public Object history(@PathVariable String project,@PathVariable String id) { return automation.history(project,id); }
        @PostMapping public Object save(@PathVariable String project,@RequestBody Save body) { return automation.save(project,body); }
        @PostMapping("/{id}/pause") public void pause(@PathVariable String project,@PathVariable String id) { automation.pause(project,id); }
    }
}
