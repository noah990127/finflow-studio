package com.finflow.studio.teamops;

import java.util.*;

import static com.finflow.studio.teamops.TeamDirectory.denied;
import static com.finflow.studio.teamops.TaskRules.text;

/** Proposal only. No task id, confirmation, owner or version ever comes from the model.
 * The signed-in browser reviews each proposal and uses the ordinary versioned task API. */
final class TeamAgentTaskPlan {
    static final String TOOL="task.prepare_action";
    static final List<String> ACTIONS=List.of("CLAIM","PROGRESS","BLOCK","RESUME","SUBMIT","GUIDANCE","REMIND");
    static final int MAX_CARDS=8;
    record Draft(String action,String note,Integer progress,String nextStep) {}
    record Card(String taskId,String title,String owner,String status,long version,int currentProgress,Draft draft) {}

    static Map<String,Object> schema() {
        return Map.of("type","object","additionalProperties",false,"required",List.of("input","action"),
                "properties",Map.of("input",Map.of("type","string","pattern","^[1-9][0-9]?$"),
                "action",Map.of("type","string","enum",ACTIONS),
                "note",Map.of("type","string","maxLength",1200),
                "progress",Map.of("type","integer","minimum",0,"maximum",100),
                "nextStep",Map.of("type","string","maxLength",400)));
    }

    static TeamAgent.Step decode(Map<?,?> args) {
        if (!Set.of("input","action","note","progress","nextStep").containsAll(args.keySet())
                || !(args.get("input") instanceof String index) || !index.matches("[1-9][0-9]?")
                || !(args.get("action") instanceof String action) || !ACTIONS.contains(action)) throw denied();
        String note=field(args,"note",1200), next=field(args,"nextStep",400);
        Integer percent=null;
        if (args.containsKey("progress")) {
            if (!(args.get("progress") instanceof Integer n) || n<0 || n>100) throw denied();
            percent=n;
        }
        if (!action.equals("PROGRESS") && (percent!=null || !next.isEmpty())
                || !note.isEmpty() && !Set.of("PROGRESS","BLOCK","SUBMIT","GUIDANCE").contains(action)) throw denied();
        return new TeamAgent.Step(TeamAgent.Action.PREPARE,index,new Draft(action,note,percent,next));
    }

    private static String field(Map<?,?> args,String key,int limit) {
        if (!args.containsKey(key)) return "";
        if (!(args.get(key) instanceof String s)) throw denied();
        String value=text(s,limit,key);
        if (!value.isEmpty()) TeamIntake.minimize(List.of(new TeamMeetingTranscript.Segment("","","",value)),Map.of());
        return value;
    }

    static String options(TaskModels.Task t) {
        var actions=t.actions.stream().filter(ACTIONS::contains).toList();
        return actions.isEmpty()?"":" 可提议 "+String.join("/",actions);
    }
}
