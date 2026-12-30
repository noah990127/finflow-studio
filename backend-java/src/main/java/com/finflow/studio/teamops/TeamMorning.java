package com.finflow.studio.teamops;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Bounded supplement to personal assignments. No model, external service or device calls. */
@RestController
public class TeamMorning {
    public record Item(String kind, String tenantId, String tenantName, String id, String title,
                       String reason, Instant at, long version, String owner) {}
    public record Panel(String actor, Instant asOf, List<Item> items, boolean more) {}
    private static final Set<String> COORDINATION = Set.of("NEEDS_HELP", "MY_APPROVAL", "REASSIGN",
            "DELEGATED_RISK", "OVERDUE", "WAITING_REPLY");

    private final TeamDirectory directory;
    private final TaskQuery tasks;
    private final TeamMeetings meetings;

    TeamMorning(TeamDirectory directory, TaskQuery tasks, TeamMeetings meetings) {
        this.directory=directory;
        this.tasks=tasks;
        this.meetings=meetings;
    }

    @GetMapping("/api/teamops/inbox/morning")
    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public ResponseEntity<Panel> read() {
        var actor=directory.actor();
        var now=Instant.now();
        var items=new ArrayList<Item>();
        boolean more=false;
        for (var team: directory.tenants()) {
            var scope=directory.scope(team.id());
            if (scope.managedProjects().isEmpty() && scope.managedUnits().isEmpty()) continue;
            var drafts=meetings.pendingMinutes(scope,team.name(),now);
            items.addAll(drafts.stream().limit(5).toList());
            var queue=tasks.focus(scope,now,1);
            more |= drafts.size()>5 || queue.total()>queue.items().size();
            for (var task: queue.items()) {
                if (actor.equals(task.owner()) || !COORDINATION.contains(task.reason())) continue;
                items.add(new Item("SUPPORT",team.id(),team.name(),task.id(),task.title(),
                        task.reason(),task.dueAt(),task.version(),task.owner()));
            }
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Panel(actor,now,List.copyOf(items),more));
    }
}
