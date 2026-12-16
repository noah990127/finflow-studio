package com.finflow.studio.workflow;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CancellationException;

@Service
public class WorkflowRunEventService {
    public record RunProgressEvent(long sequence, String runId, String type, String nodeId,
                                   String nodeName, String status, int progress, String message,
                                   String content, Instant createdAt) { }

    private static final class Reader {
        final SseEmitter emitter=new SseEmitter(30*60*1000L);
        volatile long after;
        Reader(long after) { this.after=after; }
    }
    private final Map<String, CopyOnWriteArrayList<Reader>> emitters = new ConcurrentHashMap<>();
    private final JdbcClient jdbc;

    public WorkflowRunEventService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public RunProgressEvent publish(String runId, String type, String nodeId, String nodeName,
                                    String status, int progress, String message, String content) {
        // A review, recovery or worker may publish on a different server. Lock only this run.
        boolean running=jdbc.sql("""
                select status='RUNNING' and lease_until>current_timestamp and execution_deadline>current_timestamp
                from workflow_run where id=:id for update
                """).param("id",runId).query(Boolean.class).single();
        if (!running && !List.of("RUN_STATUS","RUN_COMPLETED","REVIEW_CONFIRMED","REVIEW_REQUIRED").contains(type))
            throw new CancellationException("工作流已停止");
        long sequence=jdbc.sql("select coalesce(max(event_seq),0)+1 from workflow_run_event where run_id=:id")
                .param("id",runId).query(Long.class).single();
        var event = new RunProgressEvent(sequence, runId, type, nodeId, nodeName, status,
                Math.max(0, Math.min(100, progress)), message == null ? "" : message,
                content == null ? "" : content, Instant.now());
        jdbc.sql("""
                insert into workflow_run_event(id, run_id, event_seq, event_type, node_id, node_name,
                    status, progress, message, content, created_at)
                values (:id, :runId, :sequence, :type, :nodeId, :nodeName, :status,
                    :progress, :message, :content, :createdAt)
                """).param("id", java.util.UUID.randomUUID().toString()).param("runId", runId)
                .param("sequence", event.sequence()).param("type", event.type()).param("nodeId", event.nodeId())
                .param("nodeName", event.nodeName()).param("status", event.status()).param("progress", event.progress())
                .param("message", event.message()).param("content", event.content()).param("createdAt", event.createdAt()).update();
        return event;
    }

    public SseEmitter subscribe(String runId, long afterSequence) {
        var reader=new Reader(afterSequence);
        emitters.compute(runId,(id,list)->{
            if (list==null) list=new CopyOnWriteArrayList<>();
            list.add(reader);
            return list;
        });
        reader.emitter.onCompletion(()->remove(runId,reader));
        reader.emitter.onTimeout(()->remove(runId,reader));
        reader.emitter.onError(error->remove(runId,reader));
        send(runId,reader,list(runId,afterSequence));
        return reader.emitter;
    }

    // Only committed events are delivered, including runs owned by a different process.
    @Scheduled(fixedDelay=1000)
    public void relay() {
        emitters.forEach((runId,readers)->{
            var after=readers.stream().mapToLong(r->r.after).min();
            if (after.isEmpty()) return;
            var pending=list(runId,after.getAsLong());
            for (var reader:readers) send(runId,reader,pending);
        });
    }

    private void send(String runId,Reader reader,List<RunProgressEvent> pending) {
        synchronized(reader) {
            try {
                for (var event:pending) {
                    if (event.sequence()<=reader.after) continue;
                    reader.emitter.send(SseEmitter.event().id(Long.toString(event.sequence())).name("progress").data(event));
                    reader.after=event.sequence();
                    if ("RUN_COMPLETED".equals(event.type())) {
                        remove(runId,reader);
                        reader.emitter.complete();
                        return;
                    }
                }
            } catch (IOException | IllegalStateException error) { remove(runId,reader); }
        }
    }

    private void remove(String runId,Reader reader) {
        emitters.computeIfPresent(runId,(id,readers)->{
            readers.remove(reader);
            return readers.isEmpty()?null:readers;
        });
    }

    public List<RunProgressEvent> list(String runId, long afterSequence) {
        return jdbc.sql("""
                select * from workflow_run_event where run_id = :runId and event_seq > :after
                order by event_seq
                """).param("runId", runId).param("after", afterSequence)
                .query((rs, rowNum) -> new RunProgressEvent(rs.getLong("event_seq"), rs.getString("run_id"),
                        rs.getString("event_type"), rs.getString("node_id"), rs.getString("node_name"),
                        rs.getString("status"), rs.getInt("progress"), rs.getString("message"),
                        rs.getString("content"), rs.getTimestamp("created_at").toInstant())).list();
    }
}
