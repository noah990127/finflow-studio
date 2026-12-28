package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.*;

import static com.finflow.studio.teamops.EnterpriseAgenda.digest;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Local selections are valid only while the deployment still delegates the exact destination. */
@RestController
public class EnterpriseProjectBindings {
    private static final String UI = "/api/teamops/{tenant}/projects/{projectId}/wetask-binding";
    public record Option(String projectKey, String projectName) {}
    public record State(boolean enabled, boolean editable, String source, String projectKey, String projectName,
                        long version, List<Option> options, String reason) {}
    public record Edit(String projectKey, @JsonDeserialize(using = EnterpriseAgenda.Version.class) Long version,
                       String requestId, @JsonDeserialize(using = EnterpriseAgenda.Flag.class) Boolean confirmed) {}
    private record Command(String projectId, Edit edit) {}
    private record Selection(String key, long version) {}

    private final JdbcTemplate db;
    private final EnterprisePolicy policy;
    private final TeamDirectory directory;
    private final TeamEvents events;

    public EnterpriseProjectBindings(JdbcTemplate db, EnterprisePolicy policy, TeamDirectory directory, TeamEvents events) {
        this.db = db;
        this.policy = policy;
        this.directory = directory;
        this.events = events;
    }

    private Selection selection(String tenant, String projectId) {
        return db.query("""
                select coalesce(project_key,''),version from team_wetask_binding where tenant_id=? and project_id=?
                """, (r,i) -> new Selection(r.getString(1), r.getLong(2)), tenant, projectId)
                .stream().findFirst().orElse(new Selection("", 0));
    }

    // Both the approving session and the adapter recheck this mapping under their own access rules.
    String projectKey(String tenant, String projectId) {
        if (!policy.enabled(tenant, "wetask") || projectId == null || projectId.isEmpty()) return "";
        var managed = db.query("select project_key,removed from team_wetask_binding where tenant_id=? and project_id=? and remote_version is not null",
                (rs,i)-> rs.getBoolean(2) ? "" : rs.getString(1), tenant, projectId);
        if (!managed.isEmpty()) {
            String key = managed.getFirst();
            if (!policy.workspace(tenant) || key.isEmpty()) return "";
            if (policy.fixedProject(tenant,projectId)) return policy.projectKey(tenant,projectId).equals(key) ? key : "";
            return policy.reserved(tenant,key) ? "" : key;
        }
        if (policy.fixedProject(tenant, projectId)) return policy.projectKey(tenant, projectId);
        var approved = policy.wetaskProjects(tenant);
        if (approved.isEmpty()) return "";
        String key = selection(tenant, projectId).key();
        return approved.containsKey(key) ? key : "";
    }

    private boolean inUse(String tenant, String projectId) {
        return !db.queryForList("""
                select 1 from team_task t where t.tenant_id=? and t.project_id=? and (
                    exists (select 1 from team_connector_job j where j.tenant_id=t.tenant_id
                        and j.object_id=t.id and j.provider='wetask' and j.state in ('QUEUED','LEASED','UNCERTAIN'))
                    or (t.status not in ('ACCEPTED','CANCELLED') and exists (
                        select 1 from team_connector_link l where l.tenant_id=t.tenant_id and l.task_id=t.id)))
                limit 1
                """, tenant, projectId).isEmpty();
    }

    @GetMapping(UI)
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public State state(@PathVariable String tenant, @PathVariable String projectId) {
        if (!directory.scope(tenant).managedProjects().contains(projectId)) throw denied();
        if (!policy.enabled(tenant, "wetask"))
            return new State(false, false, "NONE", "", "", 0, List.of(), "请管理员为本组织启用 WeTask 连接并授权可选项目。");
        if (policy.workspace(tenant) || !db.queryForList("select 1 from team_wetask_binding where tenant_id=? and project_id=? and remote_version is not null",tenant,projectId).isEmpty()) {
            String key=projectKey(tenant,projectId);
            return new State(true,false,key.isEmpty()?"NONE":"STATIC",key,"",0,List.of(),
                    key.isEmpty()?"请从项目页核对 WeTask 来源。":"项目由 WeTask 管理，无需另外绑定。");
        }
        if (policy.fixedProject(tenant, projectId))
            return new State(true, false, "STATIC", policy.projectKey(tenant, projectId), "", 0, List.of(),
                    "管理员已固定此映射，如需调整请联系管理员。");

        var selected = selection(tenant, projectId);
        var approved = policy.wetaskProjects(tenant);
        boolean bound = !selected.key().isEmpty();
        String key = approved.containsKey(selected.key()) ? selected.key() : "";
        var used = new HashSet<>(db.queryForList("""
                select project_key from team_wetask_binding where tenant_id=? and project_id<>? and project_key is not null
                """, String.class, tenant, projectId));
        var options = approved.entrySet().stream().filter(e -> !used.contains(e.getKey()))
                .map(e -> new Option(e.getKey(), e.getValue()))
                .sorted(Comparator.comparing(Option::projectName).thenComparing(Option::projectKey)).toList();
        boolean editable = bound || !options.isEmpty();
        String reason = "";
        if (!editable) {
            reason = approved.isEmpty() ? "请管理员为本组织配置可选的 WeTask 项目。"
                    : "已授权的 WeTask 项目均已绑定，请联系管理员。";
        } else if (inUse(tenant, projectId)) {
            editable = false;
            reason = "请先处理待回执的派单并完成已关联的 WeTask 任务，再调整绑定。";
        } else if (bound && key.isEmpty()) {
            reason = "原项目已不在授权范围，请重新选择或解除绑定。";
        }
        return new State(true, editable, bound ? "SELECTED" : "NONE", key, approved.getOrDefault(key, ""),
                selected.version(), options, reason);
    }

    @PostMapping(UI)
    @Transactional
    public State bind(@PathVariable String tenant, @PathVariable String projectId, @RequestBody Edit edit) {
        if (!Boolean.TRUE.equals(edit.confirmed()) || edit.projectKey() == null || edit.version() == null
                || edit.version() < 0) throw new IllegalArgumentException("请核对并确认 WeTask 项目和绑定版本");
        // Same tenant lock as dispatch, receipt and manual linking. Check authority again even on replay.
        String prior = events.begin(tenant, edit.requestId(), new Command(projectId, edit));
        var current = state(tenant, projectId);
        if (!current.enabled() || current.source().equals("STATIC")) throw denied();
        if (prior != null) return current;
        String key = edit.projectKey();
        if (!key.isEmpty() && !policy.wetaskProjects(tenant).containsKey(key)) throw denied();
        if (current.version() != edit.version())
            throw new IllegalStateException("项目绑定已变化，请刷新后重新核对");
        if (!current.editable()) throw new IllegalStateException(current.reason());
        if (!key.isEmpty() && current.options().stream().noneMatch(option -> option.projectKey().equals(key)))
            throw new IllegalStateException("该 WeTask 项目已被绑定，请重新选择");
        if (key.isEmpty() ? current.source().equals("NONE") : key.equals(current.projectKey()))
            throw new IllegalStateException("项目绑定未变化，请刷新后核对");

        if (current.version() == 0) {
            db.update("insert into team_wetask_binding(tenant_id,project_id,project_key,version) values(?,?,?,1)",
                    tenant, projectId, key);
        } else {
            db.update("""
                    update team_wetask_binding set project_key=nullif(?,''),version=version+1
                    where tenant_id=? and project_id=?
                    """, key, tenant, projectId);
        }
        events.emit(tenant, edit.requestId(), "wetask_binding", projectId, key.isEmpty() ? "CLEAR" : "BIND",
                Map.of("version", current.version() + 1, "projectHash", digest(key)), List.of());
        return state(tenant, projectId);
    }
}
