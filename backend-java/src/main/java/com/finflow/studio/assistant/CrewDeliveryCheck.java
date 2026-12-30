package com.finflow.studio.assistant;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.finflow.studio.assistant.WeTaskCrewSessions.Reviewed;

/** Private decision on one immutable, ordered set of rendered artifacts. Never accepted from a Start request. */
public record CrewDeliveryCheck(State state, List<Reviewed> files, List<String> issues,
                                @JsonInclude(JsonInclude.Include.NON_NULL) String note,
                                @JsonInclude(JsonInclude.Include.NON_NULL) Instant verifiedAt) {
    public enum State { CLEAR, CHECK, BLOCKED, VERIFIED }

    public CrewDeliveryCheck {
        files = List.copyOf(files);
        issues = List.copyOf(issues);
        if (state == null || files.isEmpty() || files.size() > 4 || (state == State.CLEAR) != issues.isEmpty()
                || (state == State.VERIFIED ? verifiedAt == null || note == null || note.isBlank()
                                            : verifiedAt != null || note != null))
            throw new IllegalStateException("核验记录不完整，请重新生成成果。");
    }

    static List<Reviewed> manifest(List<CrewArtifacts.Output> artifacts) {
        return artifacts.stream().map(f -> new Reviewed(f.resourceId(),f.version(),f.checksum())).toList();
    }

    static CrewDeliveryCheck inspect(List<CrewArtifacts.Output> artifacts, List<CrewDeliveryReview.Finding> reviews) {
        if (artifacts.size()!=reviews.size()) throw new IllegalStateException("缺少成果核验记录");
        var issues = new java.util.ArrayList<String>();
        boolean blocked=false;
        for (int i=0;i<reviews.size();i++) {
            var review=reviews.get(i);
            if (!review.issue().isEmpty()) issues.add(CrewPlan.label(artifacts.get(i).format())+" · "+review.issue());
            blocked |= review.blocked();
        }
        return new CrewDeliveryCheck(blocked ? State.BLOCKED : issues.isEmpty() ? State.CLEAR : State.CHECK,
                manifest(artifacts), issues, null, null);
    }

    static void requireReady(CrewJobs.Work work, boolean automatic) {
        var review=work.deliveryCheck();
        if (review==null || !review.files().equals(manifest(work.artifacts())))
            throw new IllegalStateException("这版文件没有完整核验记录，请按原要求重新生成后提交。");
        if (review.state()==State.BLOCKED)
            throw new IllegalStateException("本版存在未解决的内容问题，不能提交。请补正依据并重新生成。");
        if (review.state()!=State.CLEAR && (automatic || review.state()!=State.VERIFIED))
            throw new IllegalStateException("请先打开协作记录，逐份核实文件并填写依据，再确认提交。");
    }

    // Reject stock sign-offs and repeated placeholders, without claiming to verify a human's assertions.
    static boolean specific(String note) {
        if (note.length()>500) return false;
        var text=java.text.Normalizer.normalize(note,java.text.Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]","");
        if (text.codePointCount(0,text.length())<6 || text.matches("(.{1,20})\\1+")
                || text.matches(".*(?:待核实|尚未核对|未确认|未经核实|待确认|待补充|未核对|未核实|todo|tbd).*")) return false;
        var detail=text.replaceAll("已核对|已核实|已确认|核验|核对|核实|确认|完成|逐份|本人|全部|无误|没问题|没有问题|可以|通过|同意|好的|提交|正确|无异常|测试|test|ok","");
        return detail.codePoints().filter(Character::isLetter).distinct().limit(3).count()>=3;
    }

    CrewDeliveryCheck verify(List<Reviewed> selected, String evidence) {
        if (!files.equals(selected)) throw new IllegalStateException("成果版本不一致，请重新打开并核对每份文件。");
        var clean=evidence==null ? "" : evidence.strip();
        if (state==State.VERIFIED && clean.equals(note)) return this;
        if (state!=State.CHECK)
            throw new IllegalStateException("当前成果不可直接核验放行。请刷新记录，按提示修订。");
        if (!specific(clean))
            throw new IllegalArgumentException("请写明核验来源与具体结论（6 至 500 字），不能仅填写“已核对”或重复内容。");
        return new CrewDeliveryCheck(State.VERIFIED,files,issues,clean,Instant.now());
    }
}
