package com.finflow.studio.teamops;

import java.net.URI;
import java.util.*;

import static com.finflow.studio.teamops.TaskModels.*;

final class TaskRules {
    static final String RESUMED = "已解除阻塞，继续执行。";
    private static final Set<String> TERMINAL = Set.of("ACCEPTED", "CANCELLED");
    private static final Set<String> EXECUTING = Set.of("IN_PROGRESS", "RETURNED_FOR_REVISION");
    private static final Set<String> DIRECT = Set.of("CLAIM", "PROGRESS", "BLOCK", "RESUME", "REMIND");

    // Keep the owner's blocker and escalation clock intact when a manager replies.
    static boolean ownerMessage(String action) {
        return "REMIND".equals(action) || "GUIDANCE".equals(action);
    }

    static String clean(String value) { return value == null ? "" : value.strip(); }

    static String text(String value, int limit, String field) {
        var result = clean(value);
        if (result.length() > limit || result.indexOf(0) >= 0) {
            throw new IllegalArgumentException(field + "格式不正确或超过 " + limit + " 字");
        }
        return result;
    }

    static String required(String value, int limit, String field) {
        var result = text(value, limit, field);
        if (result.isEmpty()) throw new IllegalArgumentException("请填写" + field);
        return result;
    }

    static List<String> ids(List<String> values) {
        if (values == null) return List.of();
        if (values.size() > 30) throw new IllegalArgumentException("每组最多 30 项");
        return values.stream().map(s -> required(s,64,"标识")).distinct().toList();
    }

    static List<String> actions(Task t, String actor, boolean manages) {
        var actions = new ArrayList<String>();
        if (TERMINAL.contains(t.status)) return actions;
        boolean owner = actor.equals(t.owner);
        boolean draft = t.status.equals("DRAFT") || t.status.equals("PENDING_CONFIRMATION");
        if (manages) {
            if (draft) actions.addAll(List.of("CONFIRM","SAVE_DRAFT"));
            else {
                actions.add("HANDOVER");
                // Events never notify the author. Do not offer a message with no reachable recipient.
                boolean reachable = !owner && !t.owner.isEmpty() && !t.risks.contains("OWNER_INACTIVE");
                if (reachable && t.status.equals("BLOCKED")) actions.add("GUIDANCE");
                if (t.transferPending && !owner) actions.addAll(List.of("APPROVE_TRANSFER","DENY_TRANSFER"));
                if (!t.transferPending && (!Set.of("SUBMITTED","EXTENSION_REQUESTED").contains(t.status)
                        || t.risks.contains("OWNER_INACTIVE"))) actions.add("ASSIGN");
                if (!owner && t.status.equals("EXTENSION_REQUESTED")) actions.addAll(List.of("APPROVE_EXTENSION","DENY_EXTENSION"));
                if (reachable && !Set.of("SUBMITTED","REJECTED_CLAIM").contains(t.status)) actions.add("REMIND");
            }
        }
        if (owner) {
            if (t.status.equals("PENDING_CLAIM")) actions.addAll(List.of("CLAIM","REJECT"));
            if (EXECUTING.contains(t.status)) actions.addAll(List.of("PROGRESS","BLOCK","EXTEND","SUBMIT"));
            if (t.status.equals("BLOCKED")) actions.add("RESUME");
            if (EXECUTING.contains(t.status) || t.status.equals("BLOCKED")) {
                actions.add(t.transferPending ? "WITHDRAW_TRANSFER" : "REQUEST_TRANSFER");
                if (t.transferPending) actions.remove("EXTEND");
            }
        } else if ((actor.equals(t.reviewer) || (manages && t.delegatedReview)) && t.status.equals("SUBMITTED")) {
            actions.addAll(List.of("ACCEPT","RETURN"));
        }
        if (!owner && t.collaborators.contains(actor) && EXECUTING.contains(t.status)) actions.add("PROGRESS");
        if (manages) actions.add("CANCEL");
        return actions;
    }

    static void validateDelivery(Command c) {
        if (c.output() != null) {
            if (!Set.of("PROGRESS", "SUBMIT").contains(c.action()) || !c.confirmed()
                    || !Boolean.TRUE.equals(c.output().consent()))
                throw new IllegalArgumentException("仅在更新进展或提交验收时，可经确认复制个人输出件");
            if (!clean(c.noEvidenceReason()).isBlank()) throw new IllegalArgumentException("已附输出件，无需填写免交理由");
        }
        var link = text(c.evidenceUrl(), 1800, "交付链接");
        if (!link.isEmpty()) {
            try {
                var uri = URI.create(link);
                if (uri.getHost() == null || uri.getUserInfo() != null ||
                        !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme())))
                    throw new IllegalArgumentException();
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("请填写完整的 HTTP 或 HTTPS 成果链接");
            }
        } else if ("SUBMIT".equals(c.action()) && c.output() == null) required(c.noEvidenceReason(), 2000, "无需交付物的原因");
        text(c.noEvidenceReason(), 2000, "无需交付物的原因");
    }

    // Only an explicit current task percentage is evidence of a contradiction. Do not
    // treat a metric, a range, or a quoted entry from another version as task progress.
    private static final java.util.regex.Pattern STATED_PROGRESS = java.util.regex.Pattern.compile(
            "(?U)(?:^|[，,。；;\\s])(?:当前|目前)?(?:进展|进度|任务进度|完成度|已完成|已经完成)"
            + "(?:为|达到)?\\s*[：:]?\\s*(100|[0-9]{1,2})\\s*[%％](?!\\s*(?:[-~–到至]|以下|以上|左右))");

    private static void checkProgress(Command c) {
        var note = clean(c.note());
        if (note.isEmpty()) throw new IllegalArgumentException("请填写进展说明");
        if (c.progress() == null || c.progress() < 0 || c.progress() > 100)
            throw new IllegalArgumentException("进度应在 0 到 100 之间");
        for (var line : note.split("\\R")) {
            if (line.startsWith("〔v") && line.contains(" · 第")) continue;
            var stated = STATED_PROGRESS.matcher(line);
            while (stated.find()) {
                if (Integer.parseInt(stated.group(1)) != c.progress())
                    throw new IllegalArgumentException("说明与填写的进度不一致，请核对后再提交");
            }
        }
    }

    /** Called only after authorization and an optimistic version check under the tenant lock. */
    static void apply(Task task, Command c) {
        var action = c.action();
        if (action == null || !task.actions.contains(action)) {
            throw new com.finflow.studio.auth.AccessDeniedException("当前状态或身份不允许此操作，请刷新任务");
        }
        if ("SAVE_DRAFT".equals(action)) {
            if (c.draft() == null || c.confirmed() || c.draft().confirmed() || c.output() != null
                    || !clean(c.evidenceUrl()).isEmpty() || !clean(c.noEvidenceReason()).isEmpty())
                throw new IllegalArgumentException("暂存仅允许保存未确认的任务草稿");
            return;
        }
        if (!DIRECT.contains(action) && !c.confirmed()) throw new IllegalArgumentException("请先确认本次操作");
        if (Set.of("BLOCK","REJECT","RETURN","CANCEL","EXTEND","DENY_EXTENSION","REQUEST_TRANSFER","DENY_TRANSFER").contains(action)
                || ("ASSIGN".equals(action) && !task.owner.isEmpty())) required(c.reason(),2000,"原因");
        text(c.reason(),2000,"原因");
        text(c.note(),2000,"说明");
        text(c.nextStep(),2000,"下一步");
        validateDelivery(c);
        switch (action) {
            case "CONFIRM", "REMIND" -> { } // Validated and handled by TaskService.
            case "GUIDANCE" -> {
                required(c.note(),2000,"协调意见");
                if (!clean(c.evidenceUrl()).isEmpty() || !clean(c.noEvidenceReason()).isEmpty())
                    throw new IllegalArgumentException("协调意见不能附带交付物");
            }
            case "HANDOVER" -> {
                required(c.reason(),2000,"交接原因");
                if (c.collaborators() == null) throw new IllegalArgumentException("请确认交接后的协作人列表");
                task.reviewer = required(c.reviewer(),64,"验收人");
                task.collaborators = ids(c.collaborators());
            }
            case "REQUEST_TRANSFER" -> task.transferPending = true;
            case "WITHDRAW_TRANSFER", "DENY_TRANSFER" -> task.transferPending = false;
            case "ASSIGN", "APPROVE_TRANSFER" -> {
                task.transferPending = false;
                task.requestedDueAt = null;
                var person = required(c.owner(),64,"负责人");
                if (person.equals(task.owner) && !task.status.equals("REJECTED_CLAIM"))
                    throw new IllegalArgumentException("请更换负责人");
                task.owner = person;
                // Preserve the former owner's note only on its original activity.
                task.lastNote = "";
                task.status = "PENDING_CLAIM";
            }
            case "CLAIM", "RESUME" -> task.status = "IN_PROGRESS";
            case "REJECT" -> task.status = "REJECTED_CLAIM";
            case "PROGRESS" -> {
                checkProgress(c);
                if (c.progress() < task.progress) {
                    if (!c.confirmed()) throw new IllegalArgumentException("请确认进度下调");
                    required(c.reason(),2000,"下调原因");
                }
                task.progress = c.progress();
            }
            case "BLOCK" -> task.status = "BLOCKED";
            case "EXTEND" -> {
                if (c.dueAt() == null || !c.dueAt().isAfter(task.dueAt))
                    throw new IllegalArgumentException("新期限须晚于原期限");
                task.requestedDueAt = c.dueAt();
                task.status = "EXTENSION_REQUESTED";
            }
            case "APPROVE_EXTENSION", "DENY_EXTENSION" -> {
                if (action.equals("APPROVE_EXTENSION")) task.dueAt = task.requestedDueAt;
                task.requestedDueAt = null;
                task.status = "IN_PROGRESS";
            }
            case "SUBMIT" -> {
                required(c.note(),2000,"提交说明");
                task.transferPending = false;
                task.status = "SUBMITTED";
            }
            case "RETURN" -> task.status = "RETURNED_FOR_REVISION";
            case "ACCEPT" -> task.status = "ACCEPTED";
            case "CANCEL" -> {
                task.requestedDueAt = null;
                task.transferPending = false;
                task.status = "CANCELLED";
            }
            default -> throw new IllegalArgumentException("未知任务操作");
        }
        if (!ownerMessage(action) && !action.endsWith("_TRANSFER")) {
            var message = clean(c.note()).isEmpty() ? clean(c.reason()) : clean(c.note());
            if (!message.isEmpty()) task.lastNote = message;
            else if ("RESUME".equals(action)) task.lastNote = RESUMED;
        }
    }

    private TaskRules() {}
}
