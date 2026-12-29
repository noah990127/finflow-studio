package com.finflow.studio.teamops;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.RateLimitException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.*;
import java.util.*;

import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamDeviceQueue.*;

/** A receipt cannot select a host, tenant, project, recipient or meeting to publish. */
@Service
class TeamDeviceResults {
    record Receipt(String id,String lease,String outcome,JsonNode result) {}
    private record Import(Device device, Work work, TeamMeetings.Request request,TeamSeriesProof.Proof proof) {}
    private final TeamDevices devices;
    private final TeamDeviceQueue queue;
    private final TeamMeetings meetings;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final String zone;
    private final TeamSeriesAutomation series;
    private final EnterpriseAutoAssign assignments;

    TeamDeviceResults(TeamDevices devices,TeamDeviceQueue queue,TeamMeetings meetings,JdbcTemplate db,
                      ObjectMapper json,TransactionTemplate tx,TeamSeriesAutomation series,EnterpriseAutoAssign assignments,
                      @Value("${finflow.teamops.zone:Asia/Shanghai}") String zone) {
        this.series=series;
        this.assignments=assignments;
        this.devices=devices;
        this.queue=queue;
        this.meetings=meetings;
        this.db=db;
        this.json=json;
        this.tx=tx;
        this.zone=zone;
    }

    void submit(String auth,Receipt receipt) {
        check(receipt.id()!=null && receipt.id().length()==36 && receipt.lease()!=null && receipt.lease().length()==36
                && receipt.result()!=null && receipt.result().isObject() && receipt.outcome()!=null
                && Set.of("SUCCESS","FAILED","UNCERTAIN").contains(receipt.outcome()),"设备回执不完整");
        var digest=hash(json.writeValueAsString(receipt));
        var task=tx.execute(status->reserve(auth,receipt,digest));
        if (task==null) return;
        // Never hold a database lock while extracting a transcript or contacting an approved model.
        try (var actor=ActorContext.bind(task.device().owner().actor())) {
            try {
                meetings.fromDevice(task.device().owner().tenant(),task.request(),meetingId->{
                    var physical=devices.authenticate(auth,true);
                    var w=locked(physical,receipt);
                    requireLease(w,digest);
                    var device=queue.authorized(physical,w);
                    if (device==null || !device.owner().equals(task.device().owner())) throw stale();
                    if (w.automatic()) {
                        var rule=series.current(device,w);
                        int assigned=0;
                        String tenant=device.owner().tenant();
                        var suggestions=meetings.deviceSuggestions(tenant,meetingId);
                        boolean recent=series.recent(task.request().heldAt(),Instant.now());
                        if (rule.autoAssign() && recent && task.proof()!=null) {
                            assigned=assignments.routeSeries(tenant,meetings.detail(tenant,meetingId),task.request().text(),
                                    task.proof().lines(),task.proof().speakers(),zone,rule.days(),rule.criteria(),rule.version(),rule.since());
                        }
                        // Count the original suggestions still needing review by segment, not
                        // suggestions minus assignments. Model suggestions can differ from the original.
                        var issued=assigned==0 ? Set.<String>of() : new HashSet<>(db.queryForList(
                                "select segment_id from team_task where tenant_id=? and meeting_id=?",
                                String.class,tenant,meetingId));
                        long pending=suggestions.stream().map(TeamIntake.Suggestion::segmentId)
                                .distinct().filter(id->!issued.contains(id)).count();
                        String review=!rule.autoAssign() ? "" : !recent ? "HISTORY"
                                : task.proof()==null ? "UNVERIFIED" : assigned==0 ? "CHECK" : "";
                        db.update("""
                                update team_device_job set auto_result=?,assigned=?,auto_review=?,auto_pending=? where id=?
                                """,assigned>0 ? "ASSIGNED" : rule.autoAssign() ? "REVIEW" : "DRAFT",
                                assigned,review,pending,w.id());
                    }
                    finish(w,"SUCCEEDED",digest,"[]","",meetingId);
                });
            } catch (RuntimeException error) {
                // No error message containing transcript text may be echoed to the device.
                tx.executeWithoutResult(status->{
                    var d=devices.authenticate(auth,true);
                    var w=locked(d,receipt);
                    if ("RUNNING".equals(w.state()) && digest.equals(w.resultHash())) {
                        if (error instanceof RateLimitException) {
                            db.update("update team_device_job set result_hash='',lease_until=? where id=?",
                                    time(Instant.now().plusSeconds(180)),w.id());
                        } else finish(w,"FAILED",digest,"[]","","");
                    }
                });
                if (error instanceof RateLimitException limited) throw limited;
                if (error instanceof SecurityException) throw invalid();
                throw new IllegalStateException("未保存会议，请检查授权、来源内容与设备状态");
            }
        }
    }
    private Work locked(Device d,Receipt r) {
        if (!d.active()) throw invalid();
        var w=db.query("select * from team_device_job where device_id=? and id=? for update",
                (rs,i)->work(rs),d.id(),r.id()).stream().findFirst().orElseThrow(TeamDeviceResults::stale);
        if (!r.lease().equals(w.lease())) throw stale();
        return w;
    }
    private static IllegalStateException stale() { return new IllegalStateException("设备操作已失效或结果不一致"); }
    private static void requireLease(Work w,String digest) {
        if (!"RUNNING".equals(w.state()) || w.leaseUntil()==null || !w.leaseUntil().isAfter(Instant.now())
                || !digest.equals(w.resultHash())) throw stale();
    }
    private Import reserve(String auth,Receipt receipt,String digest) {
        var physical=devices.authenticate(auth,true);
        var w=locked(physical,receipt);
        if (digest.equals(w.resultHash()) && !"RUNNING".equals(w.state())) return null;
        requireLease(w,"");
        try (var actor=ActorContext.bind(physical.owner().actor())) {
            var device=queue.authorized(physical,w);
            if (device==null) {
                finish(w,"SEND".equals(w.kind()) ? "UNCERTAIN" : "CANCELLED",digest,"[]","","");
                return null;
            }
            var node=receipt.result();
            if (!"SUCCESS".equals(receipt.outcome())) {
                check(node.isEmpty() && ("FAILED".equals(receipt.outcome()) || "SEND".equals(w.kind())),"请检查回执类型");
                finish(w,receipt.outcome(),digest,"[]","","");
                return null;
            }
            boolean withProof=w.automatic() && "IMPORT".equals(w.kind()) && node.path("attestation").isString();
            check(node.size()==(withProof ? 2 : 1),"回执字段不受支持");
            switch (w.kind()) {
                case "LIST" -> {
                    var date=LocalDate.parse(json.readValue(w.payload(),Info.class).date());
                    finish(w,"SUCCEEDED",digest,listing(node.path("meetings"),date),"","");
                }
                case "SEND" -> {
                    String ref=field(node,"receipt",128);
                    check(identifier(ref),"无法识别发送回执");
                    finish(w,"SUCCEEDED",digest,"[]",ref,"");
                }
                case "IMPORT" -> {
                    var info=json.readValue(w.payload(),Info.class);
                    String text=field(node,"text",60000);
                    var verified=withProof ? series.evidence(device,w,info.source(),text,node.get("attestation").asString()) : null;
                    var request=new TeamMeetings.Request("device-import:"+w.id(),w.unit(),w.project(),text,
                            info.allowModel(),zone,info.source().title(),"",verified==null ? List.of() : verified.participants(),
                            true,info.source().heldAt());
                    db.update("update team_device_job set result_hash=?,lease_until=? where id=?",
                            digest,time(Instant.now().plusSeconds(600)),w.id());
                    return new Import(device,w,request,verified);
                }
                default -> throw stale();
            }
            return null;
        }
    }
    private void finish(Work work,String state,String digest,String listing,String receipt,String meeting) {
        db.update("""
                update team_device_job set state=?,listing=?,receipt=?,result_hash=?,meeting_id=?,lease_until=null,
                  payload=case when kind='LIST' then payload else '{}' end,
                  source_hash=case when ?='SUCCEEDED' then source_hash else null end where id=?
                """,state,listing,receipt,digest,meeting,state,work.id());
    }
    private static boolean identifier(String id) {
        return id.matches("[A-Za-z0-9_.:@-]{1,128}") && !id.equals(".") && !id.equals("..");
    }
    private static String field(JsonNode node,String key,int max) {
        var value=node.path(key);
        check(value.isString() && value.asString().length()<=max && !value.asString().isBlank()
                && value.asString().indexOf(0)<0,"设备返回字段无效");
        return value.asString();
    }
    private String listing(JsonNode rows,LocalDate date) {
        check(rows.isArray() && rows.size()<=100,"会议数量超过限制或列表格式不正确");
        var ids=new HashSet<String>();
        var result=new ArrayList<Item>();
        for (var row:rows) {
            String id=field(row,"id",128), title=field(row,"title",200);
            String series=row.has("seriesId") ? field(row,"seriesId",128) : null;
            String join=row.has("joinHash")?field(row,"joinHash",64):null;
            check(row.size()==3+(series==null?0:1)+(join==null?0:1)
                    && (series==null || identifier(series)) && (join==null || join.matches("[0-9a-f]{64}"))
                    && identifier(id) && ids.add(id) && title.chars().noneMatch(Character::isISOControl),
                    "请检查会议编号与标题");
            try {
                var held=OffsetDateTime.parse(field(row,"heldAt",50));
                // The exporting machine may be in another time zone.
                check(Math.abs(held.toLocalDate().toEpochDay()-date.toEpochDay())<=1,"会议时间与所选日期不符");
                result.add(new Item(id,title,held.toInstant(),series,join));
            } catch (DateTimeException ex) { throw new IllegalArgumentException("请检查会议时间"); }
        }
        return json.writeValueAsString(result);
    }
}
