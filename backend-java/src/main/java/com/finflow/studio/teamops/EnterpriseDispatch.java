package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Rebuild the payload under the authorizing user's permissions at queue and lease time. */
@Component
final class EnterpriseDispatch {
    record Attachment(String name, int size, String sha256) {}
    record Mail(String sender, List<String> recipients, String subject, String body,
                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                Attachment attachment) {
        Mail(String sender, List<String> recipients, String subject, String body) {
            this(sender, recipients, subject, body, null);
        }
    }
    record Assignment(String title, String description, String criteria, String ownerEmployeeId,
                      String projectKey, String dueAt, String priority) {}
    record Plan(long version, String fingerprint, List<String> recipients, String subject, String body,
                String employee, String project, Object payload, String reason, String identity, String actorEmployeeId) {
        static Plan unavailable(String reason) {
            return new Plan(0, "", List.of(), "", "", "", "", null, reason, null, null);
        }
        boolean available() { return payload != null; }
        Attachment attachment() { return payload instanceof Mail mail ? mail.attachment() : null; }
    }

    private final TeamDirectory directory;
    private final TeamMeetings meetings;
    private final TaskQuery tasks;
    private final EnterprisePolicy policy;
    private final EnterpriseProjectBindings bindings;
    private final ObjectMapper json;
    private final WeTaskQueue workspace;

    EnterpriseDispatch(TeamDirectory directory, TeamMeetings meetings, TaskQuery tasks,
                       EnterprisePolicy policy, EnterpriseProjectBindings bindings, ObjectMapper json, WeTaskQueue workspace) {
        this.workspace = workspace;
        this.directory = directory;
        this.meetings = meetings;
        this.tasks = tasks;
        this.policy = policy;
        this.bindings = bindings;
        this.json = json;
    }

    boolean automatic(String tenant) { return policy.workspace(tenant); }

    Plan prepare(String tenant, String provider, String id, boolean automatic) {
        if (!policy.enabled(tenant, provider) || automatic && !policy.workspace(tenant)) return Plan.unavailable("");
        try {
            return switch (provider) {
                case "outlook" -> mail(tenant, id);
                case "wetask" -> {
                    var scope = directory.scope(tenant);
                    yield assignment(scope,tasks.get(scope,id),automatic);
                }
                default -> Plan.unavailable("");
            };
        } catch (AccessDeniedException denied) {
            // A former approver, an unrelated member and an unknown object see the same empty response.
            return Plan.unavailable("");
        }
    }

    private Plan mail(String tenant, String id) {
        var meeting = meetings.minutesForDelivery(tenant, id);
        if (!meeting.canEdit) return Plan.unavailable("");
        if (!"CONFIRMED".equals(meeting.status)) return Plan.unavailable("请先发布纪要");
        var recipients = meeting.participants.stream().filter(p -> !p.equals(meeting.host)).sorted().toList();
        if (recipients.isEmpty()) return Plan.unavailable("没有可接收纪要的参会人");
        if (!directory.eligibleMembers(tenant, meeting.unitId, meeting.projectId).containsAll(recipients))
            return Plan.unavailable("参会人权限已变化，请核对名单");
        var minutes = meeting.minutes;
        var body = new StringBuilder();
        section(body, "议题", minutes.topics());
        section(body, "事实", minutes.facts());
        section(body, "观点", minutes.opinions());
        section(body, "决策", minutes.decisions());
        section(body, "风险", minutes.risks());
        section(body, "待澄清", minutes.questions());
        var items = meetings.actionItems(tenant, meeting, true);
        if (items.size() > 100) return Plan.unavailable("共同行动项超过 100 条，请先整理再发送");
        section(body, "行动项（收件人均参与）", items.stream().map(EnterpriseDispatch::actionLine).toList());
        if (body.isEmpty()) return Plan.unavailable("纪要没有正文，请补充后再发送");
        body.insert(0, "会议时间 " + meeting.heldAt + " · 纪要 v" + meeting.version + "\n\n");
        String subject = "会议纪要 · " + meeting.title.replaceAll("[\\p{Cc}\\p{Zl}\\p{Zp}]+", " ").strip();
        try {
            var addresses = recipients.stream().map(p -> policy.email(tenant, p)).toList();
            String text = body.toString().strip();
            var file = policy.minutesAttachment(tenant) ? new Attachment("minutes-v" + meeting.version + ".txt",
                    text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, TeamDevices.hash(text)) : null;
            var payload = new Mail(policy.email(tenant, meeting.host), addresses, subject, text, file);
            return new Plan(meeting.version, fingerprint(tenant, "outlook", id, meeting.version, payload),
                    addresses, subject, payload.body(), "", "", payload, "", null, null);
        } catch (AccessDeniedException unmapped) {
            return Plan.unavailable("请管理员核对主持人和所有参会人的企业邮箱映射");
        }
    }

    private static String actionLine(TeamMeetings.ActionItem item) {
        String status = switch (item.status()) {
            case "UNASSIGNED" -> "待分派";
            case "PENDING_CLAIM" -> "待领取";
            case "REJECTED_CLAIM" -> "已拒领";
            case "EXTENSION_REQUESTED" -> "申请延期";
            case "IN_PROGRESS" -> "进行中";
            case "BLOCKED" -> "受阻";
            case "SUBMITTED" -> "待验收";
            case "RETURNED_FOR_REVISION" -> "已退回";
            case "ACCEPTED" -> "已验收";
            default -> item.status();
        };
        return item.title() + " · " + (item.owner().isBlank() ? "待分派" : item.owner())
                + " · " + status + " " + item.progress() + "% · 截止 "
                + (item.dueAt() == null ? "待定" : item.dueAt()) + " · v" + item.version();
    }

    private static void section(StringBuilder body, String label, List<String> lines) {
        if (lines.isEmpty()) return;
        body.append(label).append("\n");
        lines.forEach(line -> body.append("• ").append(line).append("\n"));
        body.append("\n");
    }

    Plan assignment(TeamDirectory.Scope scope, TaskModels.Task task, boolean automatic) {
        String tenant = scope.tenant();
        if (!scope.manages(task.unitId, task.projectId)) return Plan.unavailable("");
        // Only the authorizing host may disclose the excerpt recorded before minutes were released.
        boolean directive = "welink_auto".equals(task.sourceType);
        if (directive && !automatic && !scope.actor().equals(task.creator))
            return Plan.unavailable("会后自动派发的任务仅限主持人核对并发布到 WeTask");
        // The assignee may already have submitted work while the adapter was offline.
        boolean valid = Set.of("PENDING_CLAIM","IN_PROGRESS","BLOCKED","RETURNED_FOR_REVISION").contains(task.status)
                || automatic && Set.of("SUBMITTED","ACCEPTED","EXTENSION_REQUESTED").contains(task.status);
        if (!valid || task.dueAt == null || task.owner.isBlank()) return Plan.unavailable("仅可发布已指派的执行中任务");
        if (task.projectId.isBlank()) return Plan.unavailable("需要已映射的团队项目");
        if (!directory.eligible(tenant, task.owner, task.unitId, task.projectId))
            return Plan.unavailable("负责人已不在项目范围内");
        var project = bindings.projectKey(tenant, task.projectId);
        if (project.isEmpty()) return Plan.unavailable("请先在团队项目中绑定已授权的 WeTask 项目");
        String employee = "", identity = null, actorEmployee = null;
        try {
            employee = policy.weTaskEmployee(tenant, task.owner);
            if (automatic) {
                actorEmployee = policy.weTaskEmployee(tenant,scope.actor());
                identity = TeamDevices.hash(workspace.identity(tenant,scope.actor()) + "\n"
                        + workspace.identity(tenant,task.owner));
            }
        } catch (AccessDeniedException unmapped) {
            if (!automatic) return Plan.unavailable("请管理员核对负责人的 WeTask 人员映射");
            return new Plan(task.version,"",List.of(),"","",employee,project,null,
                    "请管理员核对派单人和负责人的 WeTask 工号映射与账号权限，修复后重试","",null);
        }
        // Titles and criteria of unreviewed directives, as well as descriptions, can be verbatim speech.
        var data = automatic && directive
                ? new Assignment("会议行动项 · " + task.id.substring(0,8), "请在团队工作台查看任务 " + task.id,
                        "请按团队工作台中的验收标准提交",employee,project,task.dueAt.toString(),task.priority)
                : new Assignment(task.title, task.description, task.criteria, employee, project,
                        task.dueAt.toString(), task.priority);
        String body = "任务说明\n" + data.description() + "\n\n验收标准\n" + data.criteria() +
                "\n\n截止时间 " + data.dueAt() + "\n优先级 " + task.priority;
        // Local progress has a separate versioned outbox. It cannot change the external creation key.
        var digest = fingerprint(tenant,"wetask",task.id,automatic ? 0 : task.version,data);
        return new Plan(task.version,digest,List.of(task.owner + " (" + employee + ")"),
                data.title(),body,employee,project,data,"",identity,actorEmployee);
    }

    private String fingerprint(String tenant, String provider, String id, long version, Object payload) {
        try {
            var encoded = json.writeValueAsBytes(List.of(tenant, provider, id, version, payload));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
