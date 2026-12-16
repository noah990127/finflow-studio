package com.finflow.studio.assistant;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.finflow.studio.assistant.AssistantModels.AssistantEvent;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class AssistantEventService {

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private static final class Subscriber {
        final SseEmitter emitter=new SseEmitter(30 * 60 * 1000L);
        volatile long cursor;
        Subscriber(long cursor) { this.cursor=Math.max(0,cursor); }
    }
    private final Map<String, CopyOnWriteArrayList<Subscriber>> emitters = new ConcurrentHashMap<>();
    private final AtomicBoolean polling=new AtomicBoolean();

    public AssistantEventService(JdbcClient jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public AssistantEvent publish(String sessionId, String runId, String type, Map<String, Object> payload) {
        // Serialize allocation through commit, even when a callback lands on another backend.
        jdbc.sql("select id from assistant_session where id=:id for update").param("id",sessionId).query(String.class).optional();
        long sequence=jdbc.sql("select coalesce(max(event_seq),0)+1 from assistant_event where session_id=:id")
                .param("id",sessionId).query(Long.class).single();
        var event = new AssistantEvent(UUID.randomUUID().toString(), sequence, sessionId, runId,
                type, payload, Instant.now());
        jdbc.sql("""
                insert into assistant_event(id, session_id, run_id, event_seq, event_type, payload_json, created_at)
                values (:id, :sessionId, :runId, :eventSeq, :eventType, :payload, :createdAt)
                """)
                .param("id", event.eventId())
                .param("sessionId", sessionId)
                .param("runId", runId)
                .param("eventSeq", sequence)
                .param("eventType", type)
                .param("payload", writeJson(payload))
                .param("createdAt", event.createdAt())
                .update();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { notifyLocal(sessionId,event); }
            });
        } else notifyLocal(sessionId,event);
        return event;
    }

    public SseEmitter subscribe(String sessionId, long afterSequence) {
        var subscriber=new Subscriber(afterSequence);
        var emitter=subscriber.emitter;
        try {
            emitter.send(SseEmitter.event().comment("connected"));
        } catch (IOException | IllegalStateException ex) {
            emitter.completeWithError(ex);
            return emitter;
        }
        emitter.onCompletion(() -> remove(sessionId,subscriber));
        emitter.onTimeout(() -> remove(sessionId,subscriber));
        emitter.onError(error -> remove(sessionId,subscriber));
        emitters.compute(sessionId,(id,list)->{
            if (list==null) list=new CopyOnWriteArrayList<>();
            list.add(subscriber);
            return list;
        });
        // Register first so the replay and a concurrent local commit cannot leave a gap.
        try { list(sessionId,subscriber.cursor).forEach(event->deliver(sessionId,subscriber,event,true)); }
        catch (RuntimeException unavailable) { remove(sessionId,subscriber); throw unavailable; }
        return emitter;
    }

    private void notifyLocal(String session, AssistantEvent event) {
        var group=emitters.get(session);
        if (group!=null) group.forEach(subscriber->deliver(session,subscriber,event,false));
    }

    private void deliver(String session, Subscriber subscriber, AssistantEvent event, boolean orderedReplay) {
        synchronized (subscriber) {
            // A later local event may arrive before the missing remote event. The poller fills the gap.
            // Historical streams may contain sequence gaps from rolled-back pre-upgrade events.
            if (subscriber.cursor>=event.eventSeq() || (!orderedReplay && subscriber.cursor+1!=event.eventSeq())) return;
            if (send(subscriber.emitter,event)) subscriber.cursor=event.eventSeq();
            else remove(session,subscriber);
        }
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString="${finflow.assistant.event-poll-ms:1500}")
    void pollSubscribers() {
        if (emitters.isEmpty() || !polling.compareAndSet(false,true)) return;
        Thread.ofVirtual().name("assistant-event-replay").start(()->{
            try { replayPending(); }
            finally { polling.set(false); }
        });
    }

    void replayPending() {
        var sessions=List.copyOf(emitters.keySet());
        if (sessions.isEmpty()) return;
        // One indexed lookup per subscribed conversation, independent of the number of open tabs.
        var latest=jdbc.sql("""
                select s.id,(select max(event_seq) from assistant_event e where e.session_id=s.id)
                from assistant_session s where s.id in (:sessions)
                """).param("sessions",sessions).query((rs,i)->Map.entry(rs.getString(1),rs.getLong(2))).list();
        for (var row:latest) {
            var group=emitters.get(row.getKey());
            if (group==null) continue;
            var subscribers=List.copyOf(group);
            long after=subscribers.stream().mapToLong(sub->sub.cursor).min().orElse(Long.MAX_VALUE);
            if (after<row.getValue()) list(row.getKey(),after).forEach(event->
                    subscribers.forEach(sub->deliver(row.getKey(),sub,event,true)));
        }
    }

    public List<AssistantEvent> list(String sessionId, long afterSequence) {
        return jdbc.sql("""
                        select * from assistant_event
                        where session_id = :sessionId and event_seq > :afterSequence
                        order by event_seq
                        """)
                .param("sessionId", sessionId)
                .param("afterSequence", afterSequence)
                .query((rs, rowNum) -> new AssistantEvent(
                        rs.getString("id"),
                        rs.getLong("event_seq"),
                        rs.getString("session_id"),
                        rs.getString("run_id"),
                        rs.getString("event_type"),
                        readJson(rs.getString("payload_json")),
                        rs.getTimestamp("created_at").toInstant()
                ))
                .list();
    }

    private boolean send(SseEmitter emitter, AssistantEvent event) {
        try {
            emitter.send(SseEmitter.event()
                    .id(Long.toString(event.eventSeq()))
                    .name(event.type())
                    .data(event));
            return true;
        } catch (IOException | IllegalStateException ex) {
            return false;
        }
    }

    private void remove(String sessionId, Subscriber subscriber) {
        emitters.computeIfPresent(sessionId,(id,group)->{
            group.remove(subscriber);
            return group.isEmpty()?null:group;
        });
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("无法保存助手事件", ex);
        }
    }

    private Map<String, Object> readJson(String value) {
        try {
            return objectMapper.readValue(value, new TypeReference<>() {
            });
        } catch (JacksonException ex) {
            return Map.of("message", "事件内容无法解析");
        }
    }
}
