package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

import static com.finflow.studio.teamops.TaskModels.*;

@RestController
@RequestMapping("/api/teamops/{tenant}")
public class TeamTaskController {
    private final TaskService tasks;
    private final TaskWriteAdmission writes;
    private final TeamAnalysis analysis;
    private final TeamExecutionModel model;
    private final JdbcTemplate db;
    private final TeamDirectory directory;

    public TeamTaskController(TaskService tasks, TeamAnalysis analysis, JdbcTemplate db, TeamDirectory directory, TaskWriteAdmission writes, TeamExecutionModel model) {
        this.model=model;
        this.writes = writes;
        this.tasks = tasks;
        this.analysis = analysis;
        this.db = db;
        this.directory = directory;
    }

    @GetMapping("/revision")
    Map<String,Long> revision(@PathVariable String tenant) {
        var revisions = db.query("""
                select t.revision,t.directory_revision from team_tenant t join team_member m on m.tenant_id=t.id
                where t.id=? and m.username=? and m.enabled=true
                """, (rs,n) -> Map.of("revision",rs.getLong(1),"directoryRevision",rs.getLong(2)), tenant,directory.actor());
        if (revisions.isEmpty()) throw new AccessDeniedException("当前账号未加入该组织");
        return revisions.getFirst();
    }

    @GetMapping("/tasks")
    Page list(@PathVariable String tenant, @RequestParam(defaultValue="") String unitId,
              @RequestParam(defaultValue="") String projectId, @RequestParam(defaultValue="") String owner,
              @RequestParam(defaultValue="ALL") String filter, @RequestParam(defaultValue="") String q,
              @RequestParam(defaultValue="false") boolean mine, @RequestParam(defaultValue="1") int page,
              @RequestParam(defaultValue="30") int size) {
        return tasks.list(tenant,unitId,projectId,owner,filter,q,mine,page,size);
    }

    @GetMapping("/tasks/{id}")
    Detail detail(@PathVariable String tenant, @PathVariable String id) { return tasks.detail(tenant,id); }

    @PostMapping("/tasks")
    Detail create(@PathVariable String tenant, @RequestBody Input request) { return writes.call(tenant,false,() -> tasks.create(tenant,request)); }

    @PostMapping("/tasks/{id}/actions")
    Detail act(@PathVariable String tenant, @PathVariable String id, @RequestBody Command request) {
        return writes.call(tenant,TaskService.independentAction(request),() -> tasks.act(tenant,id,request));
    }

    @GetMapping("/suggest")
    List<Suggestion> suggest(@PathVariable String tenant, @RequestParam(defaultValue="") String unitId,
                             @RequestParam(defaultValue="") String projectId, @RequestParam(defaultValue="") String q) {
        return analysis.suggest(tenant,unitId,projectId,q);
    }

    public record Question(String q, String unitId, String projectId, String owner, Boolean mine,
                           @tools.jackson.databind.annotation.JsonDeserialize(using=TeamDecisions.Confirmation.class) Boolean useModel) {}

    @PostMapping("/brief")
    Brief ask(@PathVariable String tenant, @RequestBody Question request) {
        boolean mine=Boolean.TRUE.equals(request.mine());
        var answer=analysis.brief(tenant,request.q(),request.unitId(),request.projectId(),request.owner(),mine);
        if (!Boolean.TRUE.equals(request.useModel()) || !"ASK_AI".equals(answer.filter())) return answer;
        // No database transaction held while waiting for inference. Never give a model the meeting data.
        var choice=model.route(tenant,request.q(),() -> directory.scope(tenant));
        if (choice==TeamExecutionModel.Route.MEETINGS)
            return analysis.meetings(tenant,request.q(),request.unitId(),request.projectId(),request.owner());
        String question=switch (choice) {
            case WETASK_PROJECTS -> "我有哪些 WeTask 项目";
            case PROJECTS -> "我有哪些项目";
            case FOCUS -> "今日重点";
            case OBJECTIVES -> "目标偏差";
            case OVERDUE -> "逾期任务";
            case BLOCKED -> "阻塞任务";
            case REVIEW -> "待验收";
            case WEEKLY -> "周报";
            default -> "";
        };
        if (question.isEmpty()) return new Brief("现有只读工具无法可靠回答这个问题。请补充具体对象或想要的结果。",
                java.time.Instant.now(),"GUIDE",List.of(),"未执行其他操作","","","");
        return analysis.brief(tenant,question,request.unitId(),request.projectId(),request.owner(),mine);
    }

    @GetMapping("/brief")
    Brief brief(@PathVariable String tenant, @RequestParam(defaultValue="工作进展") String q,
                @RequestParam(defaultValue="") String unitId, @RequestParam(defaultValue="") String projectId,
                @RequestParam(defaultValue="") String owner, @RequestParam(defaultValue="false") boolean mine) {
        return analysis.brief(tenant,q,unitId,projectId,owner,mine);
    }
}
