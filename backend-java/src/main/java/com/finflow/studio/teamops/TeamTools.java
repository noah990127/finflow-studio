package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.util.*;

import static com.finflow.studio.teamops.TaskRules.*;

/** Scoped extensions of the Studio MCP facade. No confirmation field grants elevated capabilities. */
@Service
public class TeamTools {
    public record Tool(String name, String description, String risk, List<String> required, Map<String,Object> inputSchema) {}
    private final TeamDirectory directory;
    private final TaskService tasks;
    private final TeamAnalysis analysis;
    private final TeamGovernance governance;
    private final TeamToday today;
    private final TeamStages stages;
    private final TeamDecisions decisions;
    private final TeamPlaybooks playbooks;
    private final TeamObjectives objectives;
    private final TeamWorkload workload;

    public TeamTools(TeamDirectory directory, TaskService tasks, TeamAnalysis analysis, TeamGovernance governance,
                     TeamToday today, TeamStages stages, TeamDecisions decisions, TeamPlaybooks playbooks,
                     TeamObjectives objectives, TeamWorkload workload) {
        this.workload = workload;
        this.today = today;
        this.stages = stages;
        this.decisions = decisions;
        this.playbooks = playbooks;
        this.objectives = objectives;
        this.directory = directory;
        this.tasks = tasks;
        this.analysis = analysis;
        this.governance = governance;
    }

    private static final Map<String,Integer> LIMITS = Map.of("unitId",64,"projectId",64,"owner",64,"filter",40,
            "q",200,"id",64,"title",240,"description",8000,"criteria",2000);
    private static Tool tool(String name, String label, List<String> required, String... fields) {
        var props = new LinkedHashMap<String,Object>();
        for (String key : fields) props.put(key, switch (key) {
            case "page","size" -> Map.of("type","integer","minimum",1,"maximum",key.equals("page") ? 1000000 : 50);
            case "mine" -> Map.of("type","boolean");
            default -> Map.of("type","string","minLength", required.contains(key) ? 1 : 0,"maxLength",LIMITS.get(key));
        });
        return new Tool(name,label,name.equals("task.create_draft") ? "DRAFT_ONLY" : "READ_ONLY",required,
                Map.of("type","object","properties",props,"additionalProperties",false,"required",required));
    }

    public static final List<Tool> TOOLS = List.of(
            tool("meeting.list_mine","查询本人可见的会议记录和本人组织的已同步日历。q 支持今天、明天、本周、下一场或具体日期。不读取转写或操作设备",List.of(),"q","projectId","unitId"),
            tool("team.get_workload","限管理范围，按成员查看在手和风险。filter 为 FOCUS、MORE、FEWER 或 AI，每页八项。任务数不代表工时",List.of(),"unitId","projectId","filter","page"),
            tool("team.get_today","按当前身份读取优先事项、变化、待决策、依赖和目标偏差。filter 为 SIGNALS、BLOCKERS 或 TASKS 时按页返回风险、前置影响或优先任务",List.of(),"filter","page"),
            tool("task.get_stages","读取可见任务的核验计划与证据索引",List.of("id"),"id"),
            tool("decision.search","查询决策，filter 为 TODO、MINE、HISTORY 或 ALL，id 为关联任务",List.of(),"id","projectId","filter","q","page","size"),
            tool("project.list_mine","查询本人参与的工作台项目及其 WeTask 连接状态，不读取企业项目目录",List.of(),"projectId","unitId"),
            tool("project.get_objective_risks","读取可见目标偏差及待填报项，待填报项没有实测值，不能判断是否达标",List.of()),
            tool("playbook.search","查询已发布的项目方法",List.of(),"projectId","q","page"),
            tool("team.get_overview","按授权范围查看团队进展",List.of(),"unitId","projectId","owner","mine","q"),
            tool("team.get_weekly_report","生成可溯源的七日任务简报",List.of(),"unitId","projectId","owner","mine"),
            tool("task.get","读取可见任务及历史",List.of("id"),"id"),
            tool("task.search","分页查询可见任务，filter 为 WETASK 时仅查已关联 WeTask 的工作台任务",List.of(),"unitId","projectId","owner","mine","q","filter","page","size"),
            tool("task.suggest_owners","依据技能和可见负荷推荐负责人",List.of("q"),"unitId","projectId","q"),
            tool("task.create_draft","只保存草稿，须通过团队工作台确认",List.of("title"),"title","description","criteria","unitId","projectId")
    );

    public Map<String,Object> invoke(String tenant, String name, Map<String,Object> args, String key) {
        return invoke(tenant,name,args,key,false);
    }

    Object knowledge(String tenant,Map<String,Object> args) {
        return invoke(tenant,"playbook.search",args,"",true).get("data");
    }

    void verifyKnowledge(TeamDirectory.Scope scope,String project,List<TeamAgent.Evidence> evidence) {
        playbooks.verifyKnowledge(scope,project,evidence);
    }

    private Map<String,Object> invoke(String tenant,String name,Map<String,Object> args,String key,boolean agent) {
        if (clean(tenant).isEmpty()) throw new AccessDeniedException("请先选择组织");
        directory.scope(tenant);
        Tool tool = TOOLS.stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow(TeamDirectory::denied);
        var run = governance.start(tenant, name, "fields=" + args.size());
        try (run) {
            try {
                validate(tool,args);
                var unit = (String) args.getOrDefault("unitId","");
                var project = (String) args.getOrDefault("projectId","");
                var owner = (String) args.getOrDefault("owner","");
                var mine = Boolean.TRUE.equals(args.get("mine"));
                var q = (String) args.getOrDefault("q","");
                Object data = switch (name) {
                    case "meeting.list_mine" -> analysis.meetings(tenant,q,unit,project,"");
                    case "team.get_workload" -> TeamLoadPage.from(workload.board(tenant,unit,project),
                            (String)args.getOrDefault("filter","FOCUS"),(int)args.getOrDefault("page",1));
                    case "team.get_today" -> args.containsKey("filter")
                            ? today.followUp(tenant,(String)args.get("filter"),(int)args.getOrDefault("page",1))
                            : today.today(tenant);
                    case "task.get_stages" -> stages.read(tenant,(String) args.get("id"));
                    case "decision.search" -> decisions.list(tenant,(String) args.getOrDefault("filter","TODO"),q,
                            (String) args.getOrDefault("id",""),project,(int) args.getOrDefault("page",1),(int) args.getOrDefault("size",20));
                    case "project.list_mine" -> analysis.brief(tenant,"我有哪些项目",unit,project,"",true);
                    case "project.get_objective_risks" -> objectives.risks(tenant);
                    case "playbook.search" -> agent ? playbooks.knowledge(tenant,project,q,(int)args.getOrDefault("page",1)) : playbooks.list(tenant,project,"LIBRARY",q,(int) args.getOrDefault("page",1)).getBody();
                    case "task.get" -> tasks.detail(tenant,(String) args.get("id"));
                    case "task.search" -> tasks.list(tenant,unit,project,owner,(String) args.getOrDefault("filter","ALL"),
                            q,mine,(int) args.getOrDefault("page",1),(int) args.getOrDefault("size",20));
                    case "task.suggest_owners" -> analysis.suggest(tenant,unit,project,q);
                    case "team.get_overview" -> analysis.brief(tenant,q.isBlank() ? "进展" : q,unit,project,owner,mine);
                    case "team.get_weekly_report" -> analysis.brief(tenant,"周报",unit,project,owner,mine);
                    case "task.create_draft" -> tasks.agentDraft(tenant,new TaskModels.Input((String) args.get("title"),
                            (String) args.get("description"),unit,project,null,null,null,null,null,null,null,
                            (String) args.get("criteria"),null,null,required(key,128,"幂等键"),false));
                    default -> throw TeamDirectory.denied();
                };
                run.success();
                return Map.of("success",true,"correlation_id",run.id(),"warnings",List.of(),"data",data);
            } catch (AccessDeniedException e) {
                run.forbidden();
                throw e;
            } catch (IllegalArgumentException e) {
                run.invalid();
                throw e;
            }
        }
    }

    private static void validate(Tool tool, Map<String,Object> args) {
        if (tool.name().equals("team.get_today") && args.containsKey("page") && !args.containsKey("filter"))
            throw new IllegalArgumentException("翻页需指定 SIGNALS、BLOCKERS 或 TASKS");
        var fields = (Map<?,?>) tool.inputSchema().get("properties");
        if (!fields.keySet().containsAll(args.keySet()) || !args.keySet().containsAll(tool.required()))
            throw new IllegalArgumentException("工具参数与契约不符");
        args.forEach((k,v) -> {
            boolean valid = switch (k) {
                case "size","page" -> v instanceof Integer i && i >= 1 && i <= ("size".equals(k) ? 50 : 1_000_000);
                case "mine" -> v instanceof Boolean;
                default -> v instanceof String s && s.length() <= LIMITS.get(k) && !s.contains("\0")
                        && (!tool.required().contains(k) || !s.isBlank());
            };
            if (!valid) throw new IllegalArgumentException("工具参数不合法 " + k);
        });
    }
}
