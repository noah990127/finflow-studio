package com.finflow.studio.assistant;

import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/projects/{projectId}/works/{sessionId}/implementation/runs/{runId}/reviews")
public class ExecutionReviewController {
    private final FixedWorkService works;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    public ExecutionReviewController(FixedWorkService works, JdbcClient jdbc, TransactionTemplate tx) {
        this.works=works; this.jdbc=jdbc; this.tx=tx;
    }
    public record Request(String requestId, String kind, String outcome, String note) { }
    public record Review(String id, String kind, String outcome, String note, String actor, Instant createdAt, String supportStatus, String resolution) { }
    @GetMapping
    public List<Review> list(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String runId) {
        works.authorizedRun(projectId,sessionId,runId);
        return read(runId);
    }
    private List<Review> read(String runId) {
        return jdbc.sql("select * from execution_review where run_id=:run order by created_at desc, id desc limit 100")
            .param("run",runId).query((rs,i)->new Review(rs.getString("id"),rs.getString("kind"),rs.getString("outcome"),
                rs.getString("note"),rs.getString("actor_id"),rs.getTimestamp("created_at").toInstant(),rs.getString("support_status"),rs.getString("resolution"))).list();
    }
    @PostMapping
    public Review save(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String runId, @RequestBody Request request) {
        works.authorizedRun(projectId,sessionId,runId);
        if (request.requestId()==null || !request.requestId().matches("[a-zA-Z0-9-]{16,64}")) throw new IllegalArgumentException("缺少有效的提交标识，请刷新后重试");
        if (!Set.of("VERIFICATION","FEEDBACK").contains(Objects.toString(request.kind(),""))) throw new IllegalArgumentException("记录类型不正确");
        var note=Objects.toString(request.note(),"").trim();
        if (note.length()<5 || note.length()>2000) throw new IllegalArgumentException("请填写 5 至 2000 字的说明，不要包含密码或验证码");
        var outcome=Objects.toString(request.outcome(),"");
        if (request.kind().equals("VERIFICATION") && !Set.of("CONFIRMED","NOT_CONFIRMED","UNKNOWN").contains(outcome)) throw new IllegalArgumentException("请选择核验结果");
        if (request.kind().equals("FEEDBACK")) outcome="RECEIVED";
        final var savedOutcome=outcome;
        return tx.execute(status->{
            jdbc.sql("select id from fixed_work_run where id=:id for update").param("id",runId).query(String.class).single();
            var old=jdbc.sql("select id from execution_review where run_id=:run and request_id=:request")
                .param("run",runId).param("request",request.requestId()).query(String.class).optional();
            if (old.isPresent()) {
                var saved=jdbc.sql("select * from execution_review where id=:id").param("id",old.get()).query((rs,i)->new Review(rs.getString("id"),rs.getString("kind"),rs.getString("outcome"),rs.getString("note"),rs.getString("actor_id"),rs.getTimestamp("created_at").toInstant(),rs.getString("support_status"),rs.getString("resolution"))).single();
                if (!saved.kind().equals(request.kind()) || !saved.outcome().equals(savedOutcome) || !saved.note().equals(note)) throw new IllegalArgumentException("同一提交标识的内容不一致，请重新填写");
                return saved;
            }
            var run=works.authorizedRun(projectId,sessionId,runId);
            if (request.kind().equals("VERIFICATION") && !Set.of("SUCCEEDED","FAILED","CANCELLED","CANCELED").contains(run.status()))
                throw new IllegalStateException("请等待本轮执行结束后再记录核验结果");
            var id=UUID.randomUUID().toString();var now=Instant.now();var actor=ActorContext.current();
            jdbc.sql("insert into execution_review(id,run_id,definition_id,project_id,actor_id,request_id,kind,outcome,note,created_at) values(:id,:run,:definition,:project,:actor,:request,:kind,:outcome,:note,:now)")
                .param("id",id).param("run",runId).param("definition",run.definitionId()).param("project",projectId).param("actor",actor)
                .param("request",request.requestId()).param("kind",request.kind()).param("outcome",savedOutcome).param("note",note).param("now",now).update();
            return new Review(id,request.kind(),savedOutcome,note,actor,now,"OPEN","");
        });
    }
}
