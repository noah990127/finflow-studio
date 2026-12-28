package com.finflow.studio.assistant;

import com.finflow.studio.worker.WorkerClient;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Shared CLI selection, request envelope, streaming protocol and health cache.
 * Workspace adapters supply only their own context and server-authorized capabilities. */
@Component
public final class WorkspaceAgentRuntime {
    private final WorkerClient worker;
    private volatile Site cached = new Site(false, "codex-cli", false, false, false);
    private volatile long expires = System.nanoTime();
    public record Site(boolean online, String runtime, boolean scopedGateway, boolean textSelected, boolean workspaceText) {}

    public WorkspaceAgentRuntime(WorkerClient worker) { this.worker=worker; }

    public Site site() {
        if (System.nanoTime() < expires) return cached;
        synchronized (this) {
            if (System.nanoTime() < expires) return cached;
            Map<String,Object> info;
            try { info=worker.health(); }
            catch (RuntimeException offline) { info=Map.of(); }
            if (info==null) info=Map.of();
            String mode=Objects.toString(info.get("agentRuntimeMode"),"");
            boolean online=!Boolean.FALSE.equals(info.get("agentEnabled")) && "online".equals(info.get("status")) && Boolean.TRUE.equals(info.get("continuousAgent"))
                    && Set.of("codex-cli","opencode","deep-agents").contains(mode);
            // Older workers cannot enforce separate catalogs. Never send team data to such a worker.
            boolean scoped=online && Boolean.TRUE.equals(info.get("scopedAgent"))
                    && Set.of("codex-cli","opencode").contains(mode);
            String runtime=online ? ("opencode".equals(mode)?"opencode":"codex-cli") : cached.runtime();
            boolean selected=Boolean.TRUE.equals(info.get("workspaceTextSelected")) || Boolean.TRUE.equals(info.get("workspaceText"));
            // Retain the previous selection during an outage. Never substitute a user key after a failed probe.
            if (!"online".equals(info.get("status"))) selected=cached.textSelected();
            boolean text=online && Boolean.TRUE.equals(info.get("workspaceText"))
                    && Set.of("codex-cli","opencode").contains(mode);
            cached=new Site(online,runtime,scoped,selected,text);
            expires=System.nanoTime()+TimeUnit.SECONDS.toNanos(online?30:5);
            return cached;
        }
    }

    /** Old endpoint pins remain restrictions. With no pin only a matching, tool-free site snapshot is accepted. */
    public boolean textAvailable(String pin) {
        var profile=site();
        return profile.workspaceText() || !profile.textSelected() && !pin.isEmpty();
    }

    public static boolean workspaceSnapshot(Map<String,?> snapshot) {
        if (snapshot==null || !"workspace-text-v1".equals(snapshot.get("executor"))
                || !"workspace".equals(snapshot.get("provider"))
                || !Set.of("codex-cli","opencode").contains(Objects.toString(snapshot.get("runtime"),""))
                || !(snapshot.get("model") instanceof String model) || model.isBlank() || model.length()>160
                || !(snapshot.get("hash") instanceof String hash) || !hash.matches("[0-9a-f]{64}")
                || !(snapshot.get("tools") instanceof List<?> tools) || !tools.isEmpty()
                || !(snapshot.get("baseUrl") instanceof String address)) return false;
        // An isolated CLI can use its approved built-in provider without a configurable endpoint.
        if (address.isEmpty()) return true;
        try {
            var uri=URI.create(address);
            return "https".equals(uri.getScheme()) && uri.getHost()!=null && uri.getUserInfo()==null
                    && uri.getRawQuery()==null && uri.getRawFragment()==null;
        } catch (IllegalArgumentException invalid) { return false; }
    }

    public boolean approvedText(Map<String,?> snapshot,String pin) {
        var profile=site();
        if (snapshot==null || !pin.isEmpty() && !pin.equals(snapshot.get("baseUrl"))) return false;
        if (profile.textSelected())
            return profile.workspaceText() && profile.runtime().equals(snapshot.get("runtime")) && workspaceSnapshot(snapshot);
        return !pin.isEmpty() && "direct-api-v2".equals(snapshot.get("executor"))
                && snapshot.get("tools") instanceof List<?> tools && tools.isEmpty();
    }

    public enum Context { PERSONAL, TEAM }

    public Map<String,Object> prepare(Context context, String session, String goal, String run, String gateway,
                                      String token, String selected, List<?> capabilities, List<?> messages,
                                      int calls, int total, int idle, int toolTimeout) {
        var profile=site();
        if (context==Context.TEAM && (!profile.scopedGateway() || selected!=null))
            throw new IllegalStateException("当前工作服务未提供隔离的团队工具");
        var request=new LinkedHashMap<String,Object>();
        request.put("workspace",context.name());
        request.put("runtime",selected==null?profile.runtime():selected);
        request.put("session_id",session);
        request.put("run_id",run);
        request.put("goal",goal);
        request.put("page",context==Context.TEAM?"team":"project-home");
        request.put("execution_mode","APPROVAL");
        request.put("recent_messages",messages);
        request.put("capabilities",capabilities);
        request.put("gateway_url",gateway);
        request.put("gateway_token",token);
        request.put("max_tool_calls",calls);
        request.put("timeout_seconds",total);
        request.put("idle_timeout_seconds",idle);
        request.put("tool_timeout_seconds",toolTimeout);
        return request;
    }

    public Map<String,Object> execute(Map<String,Object> request, Consumer<Map<String,Object>> events) {
        if (request.containsKey("model_config")) throw new IllegalArgumentException("交互式助手不接受外部模型凭据");
        return worker.runContinuousAgentStreaming(request,events);
    }
}
