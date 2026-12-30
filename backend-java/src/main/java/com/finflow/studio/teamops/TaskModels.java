package com.finflow.studio.teamops;

import java.time.Instant;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.*;

public final class TaskModels {
    private TaskModels() {}

    public record Input(String title, String description, String unitId, String projectId, String parentId,
                        List<String> dependencyIds, String owner, String reviewer, List<String> collaborators,
                        String priority, Instant dueAt, String criteria, String meetingId, String segmentId,
                        String requestId, Boolean confirmed,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Instant plannedStartAt,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String referenceType,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String referenceId) {
        public Input(String title, String description, String unitId, String projectId, String parentId,
                     List<String> dependencyIds, String owner, String reviewer, List<String> collaborators,
                     String priority, Instant dueAt, String criteria, String meetingId, String segmentId,
                     String requestId, Boolean confirmed) {
            this(title,description,unitId,projectId,parentId,dependencyIds,owner,reviewer,collaborators,
                    priority,dueAt,criteria,meetingId,segmentId,requestId,confirmed,null,null,null);
        }
        public Input { confirmed = Boolean.TRUE.equals(confirmed); }
    }

    public record OutputSelection(String projectId, String resourceId, Integer version, String checksum, Boolean consent,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            String weTaskDestination) {
        public OutputSelection(String projectId,String resourceId,Integer version,String checksum,Boolean consent) {
            this(projectId,resourceId,version,checksum,consent,null);
        }
    }
    public record Attachment(String name, String format, int version, long sizeBytes, String checksum) {}

    public record Command(String action, long version, String requestId, Boolean confirmed, String reason,
                          Integer progress, String note, String nextStep, Instant eta, String evidenceUrl,
                          String noEvidenceReason, Instant dueAt, String owner, Input draft, String reviewer, List<String> collaborators,
                          @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                          OutputSelection output) {
        public Command { confirmed = Boolean.TRUE.equals(confirmed); }
        public Command(String action, long version, String requestId, Boolean confirmed, String reason,
                       Integer progress, String note, String nextStep, Instant eta, String evidenceUrl,
                       String noEvidenceReason, Instant dueAt, String owner, Input draft, String reviewer, List<String> collaborators) {
            this(action, version, requestId, confirmed, reason, progress, note, nextStep, eta, evidenceUrl,
                    noEvidenceReason, dueAt, owner, draft, reviewer, collaborators, null);
        }
    }

    /** Loaded from the database only. HTTP and tool callers cannot bind status, actor or source data. */
    public static final class Task {
        public String id, unitId, projectId, parentId, creator, owner, reviewer, title, description, priority,
                criteria, status, lastNote, meetingId, segmentId, sourceType, sourceId;
        public boolean transferPending, delegatedReview;
        public long version;
        public int progress;
        public Instant createdAt, updatedAt, plannedStartAt, dueAt, requestedDueAt;
        public List<String> dependencyIds = new ArrayList<>(), collaborators = new ArrayList<>(),
                risks = new ArrayList<>(), actions = new ArrayList<>();
    }

    public record Activity(long version, String action, String actor, Instant createdAt, String fromStatus,
                           String toStatus, String reason, String note, Integer progress, String nextStep,
                           Instant eta, String evidenceUrl, String noEvidenceReason, String owner, Instant dueAt,
                           Instant requestedDueAt, Attachment attachment, Instant plannedStartAt, String criteria,
                           List<Attachment> attachments) {
        static List<Attachment> files(Attachment first,List<Attachment> others) {
            if (first==null) return List.of();
            if (others==null || others.isEmpty()) return List.of(first);
            var all=new ArrayList<Attachment>();
            all.add(first);
            all.addAll(others);
            return List.copyOf(all);
        }
    }
    public record Related(String id, String title, String status) {}
    public record Detail(Task task, List<Activity> history, Map<String,Object> source, Related parent,
                         List<Related> dependencies, List<Related> children) {}
    public record Group(String dimension, String unitId, String projectId, String owner,
                        long total, long accepted, long risk, long formal, long progressSum) {}
    public record Page(List<Task> items, long total, Map<String,Long> counts, Instant asOf, List<Group> groups) {}
    public record Suggestion(String username, String reason, long load) {}
    public record Brief(String answer, Instant asOf, String filter, List<Task> sources, String method,
                        String unitId, String projectId, String owner,
                        @JsonInclude(JsonInclude.Include.NON_NULL) TeamMeetingLookup.Result meetings,
                        @JsonInclude(JsonInclude.Include.NON_NULL) TeamProjectLookup.Result projects,
                        @JsonInclude(JsonInclude.Include.NON_NULL) TeamWorkReport report) {
        Brief(String answer, Instant asOf, String filter, List<Task> sources, String method,
              String unitId, String projectId, String owner, TeamMeetingLookup.Result meetings, TeamProjectLookup.Result projects) {
            this(answer,asOf,filter,sources,method,unitId,projectId,owner,meetings,projects,null);
        }
        Brief(String answer, Instant asOf, String filter, List<Task> sources, String method,
              String unitId, String projectId, String owner, TeamMeetingLookup.Result meetings) {
            this(answer,asOf,filter,sources,method,unitId,projectId,owner,meetings,null);
        }
        Brief(String answer, Instant asOf, String filter, List<Task> sources, String method,
              String unitId, String projectId, String owner) {
            this(answer,asOf,filter,sources,method,unitId,projectId,owner,null);
        }
    }
}
