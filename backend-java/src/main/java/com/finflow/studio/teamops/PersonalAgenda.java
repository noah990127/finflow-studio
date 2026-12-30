package com.finflow.studio.teamops;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.*;

import static com.finflow.studio.teamops.TeamDevices.*;

/** A private calendar, never a team and never a source of project permissions.
 * Opening a calendar reads Studio only. The separate, explicit day request
 * accepts one operation (LIST) on the currently selected employee computer. */
@RestController
@RequestMapping("/api/teamops/personal/agenda")
class PersonalAgenda {
    private final TeamDirectory directory;
    private final TeamMeetingLookup meetings;
    private final TeamNoticePolicy time;
    private final TeamDevices devices;
    private final TeamDeviceQueue queue;

    PersonalAgenda(TeamDirectory directory,TeamMeetingLookup meetings,TeamNoticePolicy time,
                   TeamDevices devices,TeamDeviceQueue queue) {
        this.directory=directory;
        this.meetings=meetings;
        this.time=time;
        this.devices=devices;
        this.queue=queue;
    }

    record Query(String q) {}
    record Schedule(TeamMeetingLookup.Result result,List<String> days) {}
    record Day(String requestId,@JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed,
               String date,String deviceId,String fingerprint,int grantVersion,
               @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean refresh) {}

    @ModelAttribute
    void protect(HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) throw TeamDirectory.denied();
    }

    @Transactional(readOnly=true)
    @PostMapping(consumes="application/json")
    public Schedule read(@RequestBody Query query) {
        if ("default".equalsIgnoreCase(directory.actor())) throw TeamDirectory.denied();
        String q=query.q();
        check(q!=null && !q.isBlank() && q.length()<=160,"请核对日程查询范围");
        var zone=time.zone();
        var window=TeamMeetingLookup.window(q,ZonedDateTime.now(zone));
        String keyword=TeamMeetingLookup.topic(q);
        var from=window.start().atZone(zone).toLocalDate();
        var last=window.end().minusNanos(1).atZone(zone).toLocalDate();
        var days=from.datesUntil(last.plusDays(1)).map(Object::toString).toList();
        check(!days.isEmpty() && days.size()<=7,"一次可查一天或一周");
        var rows=new ArrayList<TeamMeetingLookup.Entry>();
        boolean truncated=false;
        for (var team:directory.tenants()) {
            var scoped=new ArrayList<TeamMeetingLookup.Entry>();
            meetings.append(directory.scope(team.id()),window,"","",keyword,scoped);
            truncated|=scoped.size()>50;
            for (var item:scoped) {
                // Keep the provenance visible. Never expose unqualified meeting
                // identifiers or use the private answer to open another tenant.
                rows.add(new TeamMeetingLookup.Entry(item.title(),item.start(),item.end(),"",team.name()+" · "+item.source()));
            }
        }
        rows.sort(Comparator.comparing(TeamMeetingLookup.Entry::start));
        var label=window.label()+(keyword.isEmpty()?"":" · 标题包含“"+keyword+"”");
        var result=new TeamMeetingLookup.Result(label,zone.getId(),window.start(),window.end(),days.getFirst(),
                window.next(),rows.stream().limit(200).toList(),truncated||rows.size()>200,"",keyword);
        return new Schedule(result,days);
    }

    @Transactional
    @PostMapping(value="/day",consumes="application/json")
    public Map<String,String> day(@RequestBody Day day) {
        confirmed(day.confirmed());
        check(day.requestId()!=null && !day.requestId().isBlank() && day.requestId().length()<=128,"缺少有效的请求编号");
        // The same user can have several tabs or server instances. Serialize
        // the lookup with queue.submit, and only reuse a job in personal scope.
        devices.lock(PERSONAL);
        var device=devices.owned(devices.panelOwner(PERSONAL),day.deviceId());
        if (!device.active() || !device.fingerprint().equals(day.fingerprint()) || device.grants()==null
                || !device.grants().meetings() || device.grants().version()!=day.grantVersion()
                || !device.allowed().contains("LIST")) throw TeamDirectory.denied();
        var panel=queue.panel(PERSONAL);
        if (panel.devices().stream().noneMatch(d->d.id().equals(device.id())&&d.online()))
            throw new IllegalStateException("所选电脑离线，请在助手上线后刷新");
        var now=Instant.now();
        for (var job:panel.jobs()) {
            if (!job.deviceId().equals(device.id()) || !"LIST".equals(job.kind()) || !job.date().equals(day.date())
                    || !job.expiresAt().isAfter(now)) continue;
            if ("QUEUED".equals(job.state()) || "RUNNING".equals(job.state())
                    || ("SUCCEEDED".equals(job.state()) && job.createdAt().isAfter(now.minusSeconds(day.refresh()?3:120))))
                return Map.of("id",job.id());
        }
        return Map.of("id",queue.submit(PERSONAL,device.id(),new TeamDeviceQueue.Command(
                day.requestId(),true,"LIST",day.date(),null,null,null,null,false,false,null,null,null)));
    }
}
