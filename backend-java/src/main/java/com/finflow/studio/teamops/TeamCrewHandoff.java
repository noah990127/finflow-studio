package com.finflow.studio.teamops;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.stream.Collectors;

/** Only the task owner may preview. A private draft pins this exact set, never a project-wide grant. */
@Service
public class TeamCrewHandoff {
    public record Entry(String label, String text) {}
    public record Bundle(String revision, List<Entry> entries, boolean omitted) {
        public String text() {
            return entries.stream().map(e -> e.label()+"　"+e.text()).collect(Collectors.joining("\n"));
        }
        public String trace() {
            return entries.stream().map(Entry::label).collect(Collectors.joining("、"));
        }
    }
    private record Source(String policy, String id, String kind, long version, String text) {}
    private final JdbcTemplate db;
    private final TeamDirectory directory;
    private final TeamGovernance governance;
    private final TeamDecisions decisions;
    private final TeamObjectives objectives;
    private final TeamPlaybooks playbooks;
    private final ObjectMapper json;

    TeamCrewHandoff(JdbcTemplate db, TeamDirectory directory, TeamGovernance governance, TeamDecisions decisions,
                    TeamObjectives objectives, TeamPlaybooks playbooks, ObjectMapper json) {
        this.db=db;
        this.directory=directory;
        this.governance=governance;
        this.decisions=decisions;
        this.objectives=objectives;
        this.playbooks=playbooks;
        this.json=json;
    }

    // A preview binds the identities of sources as well as the sanitized, visible projection.
    // The task version is checked separately because the owner's approved claim increments it.
    private String revision(Object data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(json.writeValueAsString(data).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static final class Selection {
        final List<Source> rows=new ArrayList<>();
        boolean omitted;
        void add(String policy,String id,String kind,long version,String text) {
            if (text==null || text.isBlank()) return;
            // Do not cut a condition in half or expose a fragment of a token while shortening a row.
            if (text.length()>650 || TeamIntake.containsCredential(text) || TeamPlaybooks.PRIVATE.matcher(text).find()) {
                omitted=true;
                return;
            }
            rows.add(new Source(policy,id,kind,version,text.replaceAll("[\\p{Cntrl}\\p{Cf}\\p{Z}]+"," ").strip()));
        }
    }

    private void progress(TeamCrewTasks.Target target,TaskModels.Task task,Selection selected) {
        db.query("""
                select a.action,a.version,a.note,a.progress,a.next_step
                from team_activity a where a.tenant_id=? and a.task_id=? and a.owner=? and a.actor=a.owner
                  and a.action in ('PROGRESS','RESUME') and not exists(
                    select 1 from team_activity b where b.tenant_id=a.tenant_id and b.task_id=a.task_id
                      and b.version>a.version and b.action in ('ASSIGN','APPROVE_TRANSFER','BLOCK','SUBMIT'))
                order by a.version desc limit 1
                """, r -> {
            boolean resume="RESUME".equals(r.getString(1));
            String next=r.getString(5);
            String text=(resume?"已解除阻塞。":"上报进度 "+r.getInt(4)+"%。")+r.getString(3)
                    +(next.isBlank()?"":"；计划 "+next);
            selected.add("task.get",task.id,"执行进展",r.getLong(2),text);
        },target.tenantId(),task.id,task.owner);
    }

    private void project(String tenant,TaskModels.Task task,Set<String> paused,Selection selected) {
        String id=task.projectId;
        if (id.isBlank() || !directory.scope(tenant).inProject(id)) return;
        if (!paused.contains("project.list_mine")) {
            db.query("select goal,acceptance,version from team_project where tenant_id=? and id=?", r -> {
                String acceptance=r.getString("acceptance");
                selected.add("project.list_mine",id,"项目目标",r.getLong("version"),r.getString("goal")
                        +(acceptance.isBlank()?"":"；项目验收 "+acceptance));
            },tenant,id);
        }
        if (!paused.contains("project.get_objective_risks")) {
            int n=0;
            for (var o:objectives.list(tenant,id).items()) {
                if ("ARCHIVED".equals(o.state())) continue;
                if (++n>3) { selected.omitted=true; break; }
                selected.add("project.get_objective_risks",o.id(),"量化目标",o.version(),
                        o.name()+" 目标 "+o.target().stripTrailingZeros().toPlainString()+o.unit()
                        +(o.hasReport()?"，最近实际 "+o.actual().stripTrailingZeros().toPlainString()+o.unit():"，尚未填报")
                        +"，目标截止 "+o.dueAt());
            }
        }
        if (!paused.contains("playbook.search")) {
            var known=playbooks.knowledge(tenant,id,"");
            selected.omitted |= known.more();
            for (var method:known.items()) {
                // Exclude executable workflow instructions. A handbook is guidance, not authority to act.
                if (!"method".equals(method.kind())) continue;
                if (method.excerpt().endsWith("…")) { selected.omitted=true; continue; }
                selected.add("playbook.search",method.id(),"方法参考",method.version(),
                        method.title()+" · "+method.excerpt());
            }
        }
    }

    Bundle load(TeamCrewTasks.Target target,TaskModels.Task task,boolean modelInput) {
        String tenant=target.tenantId();
        var paused=governance.paused(tenant);
        var selected=new Selection();
        if (!paused.contains("task.get")) progress(target,task,selected);
        if (!paused.contains("decision.search")) {
            // Decision access is stricter than access to the underlying task.
            var page=decisions.list(tenant,"ALL","",task.id,1,3);
            selected.omitted |= page.total()>3;
            for (var d:page.items()) {
                if ("CANCELLED".equals(d.status())) continue;
                boolean settled=Set.of("DECIDED","IN_REVIEW","CLOSED").contains(d.status())
                        && d.choice()!=null && d.choice()>=0 && d.choice()<d.options().size();
                selected.add("decision.search",d.id(),settled?"已拍板":"尚待拍板",d.version(),
                        d.question()+(settled?" 选定 "+d.options().get(d.choice()).title()+"。"+d.reason():" 未决，不能当作结论。"));
            }
        }
        project(tenant,task,paused,selected);
        var segments=selected.rows.stream().map(s->new TeamMeetingTranscript.Segment("","","",s.text())).toList();
        var masked=TeamIntake.minimize(segments,governance.maskingNames(tenant));
        var rows=new ArrayList<Entry>();
        for (var s:selected.rows) {
            int n=rows.size()+1;
            rows.add(new Entry("[依据"+n+"] "+s.kind()+" v"+s.version(),masked.get(String.valueOf(n))));
        }
        var keys=selected.rows.stream().map(s->List.of(s.policy(),s.id())).toList();
        String stamp=revision(List.of("handoff-v1",tenant,task.owner,task.id,task.projectId,keys,rows,selected.omitted));
        if (target.handoff()!=null && (rows.isEmpty() || !target.handoff().equals(stamp)))
            throw new IllegalStateException("项目依据或权限已变化，请重新读取并核对本次委派");
        if (modelInput) {
            if (target.handoff()==null) throw TeamDirectory.denied();
            for (var policy:selected.rows.stream().map(Source::policy).distinct().toList()) {
                try (var call=governance.start(tenant,policy,"crew_handoff")) { call.success(); }
            }
        }
        return new Bundle(stamp,List.copyOf(rows),selected.omitted);
    }
}

@RestController
class TeamCrewHandoffController {
    private final TeamCrewTasks tasks;
    TeamCrewHandoffController(TeamCrewTasks tasks) { this.tasks=tasks; }

    @GetMapping("/api/teamops/{tenant}/tasks/{id}/crew-handoff")
    public ResponseEntity<TeamCrewHandoff.Bundle> preview(@PathVariable String tenant,@PathVariable String id,
            @RequestParam long version,@RequestHeader(value="Sec-Fetch-Site",required=false) String site) {
        if ("cross-site".equalsIgnoreCase(site)) throw TeamDirectory.denied();
        var target=new TeamCrewTasks.Target(tenant,id,version,"REVIEW");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(tasks.handoff(target));
    }
}
