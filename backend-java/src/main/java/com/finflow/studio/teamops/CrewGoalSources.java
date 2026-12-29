package com.finflow.studio.teamops;

import tools.jackson.databind.annotation.JsonDeserialize;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.Consumer;

import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Read-only, human-initiated assignments. A saved conversation permission alone never starts a read. */
@Service
public class CrewGoalSources {
    public record Grant(String tenantId,String revision,String keyword,List<String> selected,
                        @JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean confirmed) {
        public Grant {
            // A temporary conversation grant must never be copied into a durable background job.
            if (!Boolean.TRUE.equals(confirmed) || tenantId==null || tenantId.isBlank() || tenantId.length()>64
                    || revision==null || !revision.matches("[a-f0-9]{64}") || selected==null || selected.isEmpty()
                    || selected.size()>4 || selected.stream().anyMatch(id->id==null ||
                        !id.matches("wetask|outlook|notes|device/[A-Za-z0-9_-]{1,64}/[1-9][0-9]{0,9}"))
                    || selected.stream().filter(id->id.startsWith("device/")).count()>1
                    || new HashSet<>(selected).size()!=selected.size()) throw denied();
            if (keyword==null || !keyword.matches("[\\p{L}\\p{N}][\\p{L}\\p{N} _.-]{1,63}") || !keyword.equals(keyword.strip())
                    || keyword.matches("(?i)全部.*|所有.*|全量.*|整个.*|全体.*|all( .*|$)|everything|项目|工作|邮件|工单|纪要|会议|资料")
                    || WeTaskResearch.SENSITIVE.matcher(keyword).find())
                throw new IllegalArgumentException("请核对查询主题，使用具体的项目名或工单号。");
            selected=List.copyOf(selected);
        }
        @Override public String toString() { return "CrewGoalSources.Grant[redacted]"; }
    }

    private static String source(String id) {
        return switch (id) {
            case "wetask" -> "ISSUES";
            case "outlook" -> "MAIL";
            case "notes" -> "MINUTES";
            default -> "DESKTOP_NOTES";
        };
    }
    private static final Map<String,String> LABELS=Map.of("MAIL","Outlook 邮件摘要","ISSUES","WeTask 工单",
            "MINUTES","工作台已发布纪要","DESKTOP_NOTES","WeLink 本机纪要");
    private final AgentConnections connections;
    private final TeamCrewTasks privacy;

    CrewGoalSources(AgentConnections connections,TeamCrewTasks privacy) {
        this.connections=connections;
        this.privacy=privacy;
    }

    private AgentConnections.Scope resolve(Grant grant) {
        connections.requireChatConsent(grant.tenantId(),grant.revision());
        var scope=connections.scope(grant.tenantId(),grant.selected(),grant.revision());
        if (!scope.sources().containsAll(grant.selected().stream().map(CrewGoalSources::source).toList())) throw denied();
        return scope;
    }

    public void check(Grant grant) { resolve(grant); }

    public record Materials(Map<String,String> fields,Runnable check) {
        @Override public String toString() { return "CrewGoalSources.Materials[redacted]"; }
    }

    /** Keep excerpts in memory for this execution only. Never use results to choose subsequent inputs. */
    public Materials collect(Grant grant,Runnable verify,Consumer<String> report) {
        var scope=resolve(grant);
        var fields=new LinkedHashMap<String,String>();
        boolean ready=false;
        Runnable recheck=()->{};
        for (var id:grant.selected()) {
            verify.run();
            var kind=source(id);
            var label=LABELS.get(kind);
            report.accept("正在查询 · "+label);
            var result=connections.invoke(grant.tenantId(),new AgentConnections.State(scope,List.of(),List.of(),""),
                    AgentConnections.READ,Map.of("source",kind,"input",grant.keyword()));
            verify.run();
            connections.verify(grant.tenantId(),scope);
            if (!result.state().plans().isEmpty()) throw denied();
            if ("MINUTES".equals(kind)) {
                String proof=result.minutesProof();
                recheck=()->connections.verifyMinutes(grant.tenantId(),grant.keyword(),proof);
            }
            var key="连接资料 "+(fields.size()+1)+" · "+label;
            if (!"READY".equals(result.readState())) {
                boolean empty="EMPTY".equals(result.readState());
                fields.put(key,empty?"当前范围无匹配，请标注资料缺口。":"未取得有效回执，请标注未核实，不得推断没有记录。");
                report.accept(label+(empty?" · 无匹配":" · 未取得回执"));
                continue;
            }
            var text=new StringBuilder();
            int ordinal=0;
            for (var ref:result.state().refs()) {
                text.append("连接记录").append(++ordinal).append(" · 工单编号 ").append(ref.key())
                    .append(" · 版本 ").append(ref.version()).append('\n');
            }
            // Read-only results are not a menu of actions for the member.
            text.append(result.summary().replaceAll(" 可提议 \\[[A-Z_, ]*\\] "," "));
            String plain=privacy.minimized(grant.tenantId(),com.finflow.studio.assistant.CrewPlan.withoutLinks(text.toString()));
            if (plain.isBlank() || WeTaskResearch.SENSITIVE.matcher(plain).find()) throw denied();
            if (plain.length()>3600) plain=plain.substring(0,Character.isHighSurrogate(plain.charAt(3599))?3599:3600)
                    +"…（摘录已截断，不能作为全量依据）";
            fields.put(key,plain);
            report.accept(label+" · 已取得授权摘录");
            ready=true;
        }
        if (!ready) throw CrewRouting.stop("所选来源均未取得可核对资料，请检查查询主题、设备和授权，重新委派。");
        recheck.run();
        return new Materials(Collections.unmodifiableMap(fields),recheck);
    }
}
