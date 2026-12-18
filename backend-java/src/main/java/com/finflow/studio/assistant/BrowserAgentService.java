package com.finflow.studio.assistant;

import com.finflow.studio.auth.ActorContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import tools.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.*;

@Service
public class BrowserAgentService implements FixedInteractionHandler {
    @Override public String interactionProvider() { return "browser"; }
    static String approvalDescription(Map<String, Object> goal) {
        var text = "请批准本次浏览器任务（含目标内的填写和对外提交，不授权其他任务）：\n" + goal.get("goal")
                + "\n网站：" + java.net.URI.create(goal.get("url").toString()).getHost()
                + "\n额外授权域名：" + Objects.toString(goal.get("allowed_domains"), "无");
        if (text.length() > 1000) throw new IllegalArgumentException("浏览器任务授权范围过长，请缩短目标或减少额外域名；不会截断授权内容");
        return text;
    }
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final AssistantEventService events;
    private final WebClient client;
    private final String token;
    private final java.util.concurrent.ConcurrentMap<String,Long> handoffRecoveryAt = new java.util.concurrent.ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired
    private com.finflow.studio.knowledge.KnowledgeService knowledge;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private FixedWorkService fixedWorks;
    @org.springframework.beans.factory.annotation.Autowired
    private BrowserAuthorizationService authorizations;
    @org.springframework.beans.factory.annotation.Autowired
    private TechnicalArtifactService technicalArtifacts;

    private final boolean desktopMode;
    BrowserAgentService(JdbcClient jdbc, ObjectMapper json, AssistantEventService events,String url,String token) {
        this(jdbc,json,events,url,token,"server");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BrowserAgentService(JdbcClient jdbc, ObjectMapper json, AssistantEventService events,
            @Value("${BROWSER_AGENT_URL:http://127.0.0.1:8003}") String url,
            @Value("${BROWSER_AGENT_TOKEN:}") String token,
            @Value("${BROWSER_EXECUTION_MODE:desktop}") String mode) {
        if (!Set.of("server","desktop").contains(mode)) throw new IllegalArgumentException("Invalid BROWSER_EXECUTION_MODE");
        this.desktopMode=mode.equals("desktop");
        if (desktopMode) url = url.replaceAll("/+$","") + "/desktop-route";
        this.jdbc = jdbc; this.json = json; this.events = events;
        this.client = WebClient.builder().baseUrl(url).codecs(c -> c.defaultCodecs().maxInMemorySize(32 * 1024 * 1024)).build(); this.token = token;
    }

    @SuppressWarnings("unchecked")
    public Map<String,Object> desktop(String operation,String code) {
        if (!desktopMode) return Map.of("mode","server");
        if (!ActorContext.isBound() || "default".equalsIgnoreCase(ActorContext.current()))
            throw new IllegalArgumentException("请使用本人企业账号配对浏览器");
        if (!Set.of("status","pair","revoke").contains(operation) || ("pair".equals(operation)
                && (code==null || !code.matches("[a-zA-Z0-9_-]{16}"))))
            throw new IllegalArgumentException("请在电脑上打开浏览器助手，输入 16 位配对码");
        if (token.length()<32) throw new IllegalStateException("浏览器网关尚未配置");
        try {
            return client.post().uri("/desktop/manage").header("Authorization","Bearer "+token)
                    .header("X-Finflow-Owner",ActorContext.current())
                    .bodyValue(Map.of("operation",operation,"code","pair".equals(operation)?code:""))
                    .retrieve().bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String,Object>>() {})
                    .timeout(Duration.ofSeconds(6)).block();
        } catch (org.springframework.web.reactive.function.client.WebClientResponseException.Conflict invalid) {
            throw new IllegalArgumentException("配对码已失效或绑定已改变，请刷新后重试");
        } catch (RuntimeException unavailable) {
            throw new IllegalStateException("本机浏览器网关暂不可用，请检查连接");
        }
    }

    private Map<String, Object> rpc(String method, Map<String, Object> params) {
        if (token.length() < 32) throw new IllegalStateException("独立浏览器 Agent 未配置 BROWSER_AGENT_TOKEN；不会切回旧浏览器实现");
        Map<String, Object> response;
        try {
            response = client.post().uri("/").header("Authorization", "Bearer " + token)
                    .header("X-Finflow-Owner", ActorContext.current())
                    .bodyValue(Map.of("jsonrpc", "2.0", "id", UUID.randomUUID().toString(), "method", method, "params", params))
                    .retrieve().bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                    .timeout(Duration.ofSeconds(20)).block();
        } catch (RuntimeException e) {
            if (desktopMode) throw new IllegalStateException("本机浏览器未连接或响应中断。请在「网站授权」核对本机及任务结果，不会在服务器重试",e);
            throw new IllegalStateException("独立浏览器 Agent 连接失败，请检查浏览器资源池、执行节点与模型配置；不会重新执行或切回旧实现", e);
        }
        if (response != null && response.get("error") instanceof Map<?,?> failure && Objects.toString(failure.get("message"), "").contains("浏览器执行资源已满"))
            throw new IllegalStateException("浏览器执行资源已满，请稍后重试；本次尚未派发，不会自动重跑");
        if (response == null || response.containsKey("error") || !(response.get("result") instanceof Map<?, ?>))
            throw new IllegalStateException("浏览器 Agent 未接受本次请求，请查看独立服务日志；任务不会自动重跑");
        return (Map<String, Object>) response.get("result");
    }

    void requireAttachmentSupport() {
        Map<?,?> health;
        try { health=client.get().uri("/health").retrieve().bodyToMono(Map.class).timeout(Duration.ofSeconds(5)).block(); }
        catch(RuntimeException ex){throw new IllegalStateException("浏览器附件服务暂时不可用，未传输项目文件",ex);}
        if(health==null || !(health.get("capabilities") instanceof List<?> caps) || !caps.contains("attachment-evidence-v2"))
            throw new IllegalStateException("浏览器执行节点尚未升级附件核验机制，未传输项目文件；请更新全部浏览器节点");
    }

    void requireArchivedReplay() {
        Map<?, ?> health;
        try {
            health = client.get().uri("/health").retrieve().bodyToMono(Map.class)
                    .timeout(Duration.ofSeconds(5)).block();
        } catch (RuntimeException error) {
            throw new IllegalStateException("浏览器服务暂时不可用，本次重跑尚未启动；请恢复服务后重试", error);
        }
        if (health == null || !(health.get("capabilities") instanceof List<?> capabilities)
                || !capabilities.contains("archived-replay-v1"))
            throw new IllegalStateException("浏览器服务版本过旧，不支持当前工作重跑；请更新并重启浏览器服务。本次尚未执行");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> procedureRequest(String path, Map<String, Object> body) {
        try {
            var response = client.post().uri(path).header("Authorization", "Bearer " + token)
                    .header("X-Finflow-Owner", ActorContext.current()).bodyValue(body).retrieve()
                    .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String,Object>>() {})
                    .timeout(Duration.ofSeconds(20)).block();
            if (response == null) throw new IllegalStateException("流程校验服务未返回结果");
            return response;
        } catch (org.springframework.web.reactive.function.client.WebClientResponseException error) {
            if (error.getStatusCode().value() == 422) {
                var detail = json.readValue(error.getResponseBodyAsString(), Map.class);
                throw new ProcedureValidationException(Objects.toString(detail.get("error"), "浏览器流程校验失败"));
            }
            throw new IllegalStateException("浏览器流程校验服务不可用，已阻止发布和执行；请检查浏览器资源池及执行节点版本", error);
        }
    }

    static final class ProcedureValidationException extends IllegalArgumentException {
        ProcedureValidationException(String message) { super(message); }
    }

    void validateBundle(Map<String, Object> bundle) {
        var result = procedureRequest("/procedures/validate", Map.of("bundle", bundle));
        if (!"passed".equals(result.get("status")) || !Set.of("page-sequence-v1", "page-sequence-v2").contains(Objects.toString(result.get("revision"), "")))
            throw new IllegalStateException("浏览器页面依赖未通过校验，不能发布或执行");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> archivedBundle(String source, String hash, String expectedSession) {
        if (!session(source).equals(expectedSession)) throw new IllegalArgumentException("浏览器实现不属于当前工作");
        var revisions = technicalArtifacts.list("BROWSER_REVISION", source + ":" + hash);
        var saved = revisions.isEmpty() ? technicalArtifacts.list("BROWSER", source) : revisions;
        var script = saved.stream().filter(a -> a.part().equals("@script")).findFirst()
                .orElseThrow(() -> new IllegalStateException("浏览器脚本尚未归档，不能发布或执行"));
        var bundle = json.readValue(technicalArtifacts.read(script), Map.class);
        if (!hash.equals(bundle.get("hash"))) throw new IllegalArgumentException("归档浏览器脚本版本不匹配");
        return bundle;
    }

    public void validateAttachmentReference(String source,String hash,String expectedSession,Set<String> expectedAliases) {
        var bundle=archivedBundle(source,hash,expectedSession);
        validateBundle(bundle);
        var aliases=bundle.get("attachmentAliases") instanceof List<?> list?new HashSet<>(list):Set.of();
        if(!aliases.equals(expectedAliases))throw new IllegalArgumentException("固定浏览器附件范围与原始流程清单不一致");
    }

    public void validateReference(String source, String hash, String expectedSession) {
        validateBundle(archivedBundle(source, hash, expectedSession));
    }

    /** A new immutable implementation revision; never submits a browser task. */
    @org.springframework.transaction.annotation.Transactional
    public FixedWorkService.Definition repairPages(String source, String expectedDefinitionId) {
        var sessionId = session(source);
        jdbc.sql("select id from assistant_session where id=:id for update").param("id",sessionId).query(String.class).single();
        var project = jdbc.sql("select project_id from fixed_work_definition where id=:id and session_id=:session")
                .param("id",expectedDefinitionId).param("session",sessionId).query(String.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("工作版本不存在"));
        var current = fixedWorks.state(project,sessionId).definition();
        if (current == null || !current.id().equals(expectedDefinitionId)) throw new IllegalStateException("工作版本已变化，请刷新后修复");
        var changed = new ArrayList<FixedWorkDefinition.Step>();
        boolean found = false;
        for (var step : current.implementation().steps()) {
            if (!"TOOL".equals(step.kind())) { changed.add(step); continue; }
            var call = FixedToolCall.parse(json,step);
            if (!"browser.replay".equals(call.tool()) || !source.equals(call.arguments().get("sourceTask"))) { changed.add(step); continue; }
            var oldHash = Objects.toString(call.arguments().get("hash"));
            var bundle = archivedBundle(source,oldHash,sessionId);
            var repaired = procedureRequest("/procedures/repair",Map.of("taskId",source,"bundle",bundle));
            validateBundle(repaired);
            var hash = Objects.toString(repaired.get("hash"));
            technicalArtifacts.save(project,"BROWSER_REVISION",source+":"+hash,"@script",
                    "浏览器页面修复-"+source.substring(0,8)+".json",json.writeValueAsString(repaired));
            var args = new LinkedHashMap<String,Object>(call.arguments()); args.put("hash",hash);
            var code = json.writeValueAsString(Map.of("tool",call.tool(),"version",call.version(),"arguments",args));
            changed.add(new FixedWorkDefinition.Step(step.id(),step.title(),step.kind(),code,step.outputName(),step.inputs()));
            found = true;
        }
        if (!found) throw new IllegalArgumentException("当前工作未引用该浏览器流程");
        var old = current.implementation();
        var proposal = new FixedWorkDefinition(old.title(),changed,old.modelSnapshot(),old.businessStages(),old.results(),old.inputGuide(),old.checks());
        return fixedWorks.publishDefinition(project,sessionId,Map.of("implementation",proposal,"expected_version",current.version()));
    }

    static boolean requiresExplicitConfirmation(String text) {
        return java.util.regex.Pattern.compile("(?is)(发送|提交|付款|支付|删除|发布|操作)前[^。；;]{0,100}(确认|同意|批准|审批)|(获得|得到|等待|经过|经我|经用户)[^。；;]{0,40}(确认|同意|批准)|(未经|未获)[^。；;]{0,30}(确认|同意|批准)|(不要|禁止|不得)自动(发送|提交|付款|支付|删除|发布)|(ask|wait|obtain|require|get)[^.;]{0,70}(my|user|human|explicit)[^.;]{0,30}(approval|confirmation|consent)|(approval|confirmation|consent)[^.;]{0,35}before[^.;]{0,30}(send|submit|pay|publish|delet)")
                .matcher(text == null ? "" : text).find();
    }

    /** Select a contiguous, unfinished browser segment without touching earlier results. */
    @org.springframework.beans.factory.annotation.Autowired
    private WorkflowCaptureService workflowCaptures;
    @org.springframework.beans.factory.annotation.Autowired
    private TechnicalWorkflowPlanService componentPlans;

    static List<AgentWorkService.Stage> delegatedStages(List<AgentWorkService.Stage> plan, Object requested) {
        if (plan.isEmpty()) {
            if (requested instanceof List<?> ids && !ids.isEmpty()) throw new IllegalArgumentException("请先登记待执行的业务工序");
            return List.of();
        }
        int first = 0;
        while (first < plan.size() && "SUCCEEDED".equals(plan.get(first).status())) first++;
        if (first == plan.size()) throw new IllegalStateException("已有工序均已完成，请先登记新的浏览器业务工序，避免重复提交");
        var unfinished = plan.subList(first, plan.size());
        var available = unfinished.stream().takeWhile(stage -> Set.of("PENDING","RUNNING").contains(stage.status()) && stage.outputs().isEmpty()).toList();
        if (available.isEmpty()) throw new IllegalStateException("当前工序尚未就绪或已有成果，请保留记录并登记明确的待执行工序");
        if (requested instanceof List<?> ids && !ids.isEmpty()) {
            if (ids.size() > available.size() || !available.subList(0, ids.size()).stream().map(AgentWorkService.Stage::id).toList().equals(ids))
                throw new IllegalArgumentException("浏览器工序范围必须是按顺序尚待执行的连续工序，不能包含已完成、未确认或不相关工序");
            return List.copyOf(available.subList(0,ids.size()));
        }
        if (first == 0 && available.size() == plan.size()) return List.copyOf(available); // legacy all-browser work
        if (available.size() == 1) return List.copyOf(available);
        throw new IllegalArgumentException("混合工作流包含多个待处理工序，请通过 stage_ids 明确本次浏览器执行范围");
    }

    static List<AgentWorkService.Stage> boundStages(List<AgentWorkService.Stage> plan, List<String> ids) {
        if (ids.isEmpty()) return plan.size() <= 1 ? List.copyOf(plan) : List.of(); // historical single-stage only
        var selected = plan.stream().filter(s -> ids.contains(s.id())).toList();
        if (!selected.stream().map(AgentWorkService.Stage::id).toList().equals(ids)) return List.of();
        int start=plan.indexOf(selected.getFirst());
        return plan.subList(start,start+selected.size()).equals(selected) ? selected : List.of();
    }

    static boolean requiresProjectAttachments(Map<String,Object> goal,List<AgentWorkService.Stage> selected) {
        var text=Objects.toString(goal.get("goal"),"");
        return java.util.regex.Pattern.compile("(?is)(发送|上传|附上|添加|交付|投递|作为)[^。；;]{0,80}(附件|文件)|(附件|文件)[^。；;]{0,80}(发送|上传|交付|投递)|\\battach\\b|(?:send|upload|add).{0,50}(?:file|attachment)").matcher(text).find();
    }

    public Map<String, Object> start(String stepId, Map<String, Object> goal) {
        authorizations.requireDomains(goal);
        var existing = jdbc.sql("select task_id from browser_agent_task where step_id=:step and owner_id=:owner")
                .param("step", stepId).param("owner", ActorContext.current()).query(String.class).optional();
        if (existing.isPresent()) return status(existing.get());
        var businessPlan = jdbc.sql("select w.stages_json from agent_work w join assistant_run r on r.id=w.run_id join assistant_plan_step s on s.plan_id=r.plan_id where s.id=:step order by r.created_at desc limit 1")
                .param("step", stepId).query(String.class).optional().orElse("[]");
        var plannedStages=Arrays.asList(json.readValue(businessPlan, AgentWorkService.Stage[].class));
        var selected = delegatedStages(plannedStages, goal.get("stage_ids"));
        var stageIds=selected.stream().map(AgentWorkService.Stage::id).toList();
        var attachmentRefs=BrowserAttachmentSupport.parse(goal.get("attachment_refs"),selected);
        if (requiresProjectAttachments(goal,selected) && attachmentRefs.isEmpty())
            throw new IllegalArgumentException("本次交付需要附件，请通过attachment_refs传入已登记的准确文件及版本；未启动浏览器或发送邮件");
        var mode = jdbc.sql("select p.execution_mode from assistant_plan p join assistant_plan_step s on s.plan_id=p.id where s.id=:id")
                .param("id", stepId).query(String.class).single();
        goal = new LinkedHashMap<>(goal);
        goal.remove("stage_ids");
        goal.remove("attachment_refs");
        goal.put("allowed_domains", BrowserAuthorizationService.requestedDomains(goal));
        if (plannedStages.size()>1 || selected.size()>1) goal.put("business_stages",selected.stream().map(s -> Map.of("id",s.id(),"title",s.title())).toList());
        goal.put("approval_mode", "AUTO".equalsIgnoreCase(mode) ? "AUTO" : "CONFIRM");
        var originalGoal = jdbc.sql("select p.goal from assistant_plan p join assistant_plan_step s on s.plan_id=p.id where s.id=:id")
                .param("id",stepId).query(String.class).single();
        goal.put("require_confirmation", Boolean.TRUE.equals(goal.get("require_confirmation")) || requiresExplicitConfirmation(originalGoal));
        var session = jdbc.sql("select r.session_id from assistant_run r join assistant_plan_step s on s.plan_id=r.plan_id where s.id=:id order by r.created_at desc limit 1")
                .param("id", stepId).query(String.class).single();
        var baseDefinition = jdbc.sql("select d.id from fixed_work_definition d join assistant_session s on s.id=d.session_id where d.session_id=:session and s.default_user_id=:owner order by d.version desc limit 1")
                .param("session",session).param("owner",ActorContext.current()).query(String.class).optional().orElse("");
        var metadata=new LinkedHashMap<String,Object>();
        if (!attachmentRefs.isEmpty()) {
            requireAttachmentSupport();
            var sourceRun=jdbc.sql("select r.id from assistant_run r join assistant_plan_step s on s.plan_id=r.plan_id where s.id=:step order by r.created_at desc limit 1").param("step",stepId).query(String.class).single();
            var transfer=BrowserAttachmentSupport.prepare(knowledge,fixedWorks.projectForRun(sourceRun),attachmentRefs);
            goal.put("attachment_manifest",transfer.manifest());
            metadata.put("attachmentPayloads",transfer.payloads());
        }
        metadata.put("approved",true);metadata.put("requestKey",stepId);metadata.put("browserGoal",goal);
        var task = rpc("message/send", Map.of("message", Map.of("kind", "message", "role", "user", "messageId", stepId,
                "parts", List.of(Map.of("kind", "text", "text", goal.get("goal"))),"metadata",metadata)));
        var id = Objects.toString(task.get("id"), "");
        if (id.isBlank()) throw new IllegalStateException("浏览器 Agent 没有返回任务编号");
        task = withBoundStages(task, stageIds);
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result,bound_stage_ids,base_definition_id,attachment_refs_json) values(:task,:step,:owner,:session,:result,:stages,:base,:attachments)")
                .param("task", id).param("step", stepId).param("owner", ActorContext.current())
                .param("session", session).param("result", json.writeValueAsString(task))
                .param("stages",json.writeValueAsString(stageIds)).param("base",baseDefinition).param("attachments",json.writeValueAsString(attachmentRefs)).update();
        events.publish(session, null, "browser.agent.started", Map.of("taskId", id, "message", "已委派 browser-use 浏览器 Agent"));
        return status(id);
    }

    /** Select only the newest terminal original task; never re-open a prior
     * unrelated task or spawn another verification after one was started. */
    Optional<String> recoveryCandidate(String sessionId) {
        var latest=jdbc.sql("""
                select b.task_id,coalesce(s.tool_name,case when exists(select 1 from fixed_work_run r where r.session_id=b.session_id and b.step_id like concat(r.id,':%')) then 'browser.replay' else '' end) from browser_agent_task b
                left join assistant_plan_step s on s.id=b.step_id
                where b.session_id=:session and b.owner_id=:owner
                order by b.created_at desc,b.task_id desc limit 1
                """).param("session",sessionId).param("owner",ActorContext.current())
                .query((rs,n)->List.of(rs.getString(1),rs.getString(2))).optional();
        if(latest.isEmpty())return Optional.empty();
        String id=latest.get().getFirst();
        String kind=latest.get().get(1);
        if("browser.verify_source".equals(kind)){
            var last=rawStatus(id);
            if(!(last.get("status") instanceof Map<?,?> state) || !Set.of("failed","canceled","rejected").contains(state.get("state")))return Optional.empty();
            var raw=jdbc.sql("select s.arguments_json from browser_agent_task b join assistant_plan_step s on s.id=b.step_id where b.task_id=:id and b.owner_id=:owner")
                    .param("id",id).param("owner",ActorContext.current()).query(String.class).optional();
            if(raw.isEmpty())return Optional.empty();
            var parsed=json.readValue(raw.get(),Map.class);
            String original=Objects.toString(parsed.get("task_id"),"");
            if(original.isBlank()||!sessionId.equals(session(original)))return Optional.empty();
            // A failed read-only inspection may be explicitly resumed once.
            // Never let verification become an unbounded autonomous loop.
            var attempts=jdbc.sql("select s.arguments_json from browser_agent_task b join assistant_plan_step s on s.id=b.step_id where b.session_id=:session and b.owner_id=:owner and s.tool_name='browser.verify_source'")
                    .param("session",sessionId).param("owner",ActorContext.current()).query(String.class).list().stream()
                    .filter(x->original.equals(json.readValue(x,Map.class).get("task_id"))).count();
            if(attempts>=2)return Optional.empty();
            id=original;
        }else if(!Set.of("browser.delegate","browser.replay").contains(kind))return Optional.empty();
        var task=rawStatus(id);
        if(!(task.get("status") instanceof Map<?,?> state) || !Set.of("failed","canceled","rejected").contains(state.get("state")))return Optional.empty();
        var meta=task.get("metadata") instanceof Map<?,?> m?m:Map.of();
        if("NOT_STARTED".equals(BrowserBusinessAttempt.submission(meta)))return Optional.empty();
        return Optional.of(id);
    }

    /** Read-only recovery is a separate task, bound to the original authorized site.
     * It never repeats the original form, uploads, submissions or publishes a definition. */
    public Map<String,Object> startVerification(String stepId, String source) {
        var currentSession = jdbc.sql("select r.session_id from assistant_run r join assistant_plan_step s on s.plan_id=r.plan_id where s.id=:step order by r.created_at desc limit 1")
                .param("step",stepId).query(String.class).single();
        if (!currentSession.equals(session(source))) throw new IllegalArgumentException("只能核对当前对话的原浏览器任务");
        var prior = rawStatus(source);
        if (!(prior.get("status") instanceof Map<?,?> state) || !Set.of("failed","canceled","rejected").contains(state.get("state")))
            throw new IllegalStateException("原任务未处于需要恢复核验的终止状态");
        var existing = jdbc.sql("select task_id from browser_agent_task where step_id=:step and owner_id=:owner")
                .param("step",stepId).param("owner",ActorContext.current()).query(String.class).optional();
        if (existing.isPresent()) return status(existing.get());
        // The same coordinator may call a tool repeatedly. Reuse its already
        // delegated verification rather than opening multiple browser sessions.
        var samePlan = jdbc.sql("""
                select b.task_id,s.arguments_json from browser_agent_task b
                join assistant_plan_step s on s.id=b.step_id
                where b.owner_id=:owner and b.session_id=:session and s.tool_name='browser.verify_source'
                and s.plan_id=(select plan_id from assistant_plan_step where id=:step)
                """).param("owner",ActorContext.current()).param("session",currentSession).param("step",stepId)
                .query((rs,n)->List.of(rs.getString(1),rs.getString(2))).list();
        for(var priorVerification:samePlan) {
            var verificationArgs=json.readValue(priorVerification.get(1),Map.class);
            if(source.equals(verificationArgs.get("task_id")))return status(priorVerification.getFirst());
        }
        var original = jdbc.sql("select s.arguments_json from browser_agent_task b join assistant_plan_step s on s.id=b.step_id where b.task_id=:id and b.owner_id=:owner and s.tool_name='browser.delegate'")
                .param("id",source).param("owner",ActorContext.current()).query(String.class).optional();
        List<BrowserAttachmentSupport.Ref> replayRefs=List.of();
        Map<String,Object> args;
        Map<String,String> replayContext=new LinkedHashMap<>();
        if(original.isPresent()){
            args=json.readValue(original.get(),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
        }else{
            // Resolve from the exact fixed run, not the latest definition or
            // from the first exploration run's attachment versions.
            var replayRow=jdbc.sql("""
                select b.step_id,r.stages_json,d.definition_json
                from browser_agent_task b join fixed_work_run r on r.session_id=b.session_id and b.step_id like concat(r.id,':%')
                join fixed_work_definition d on d.id=r.definition_id
                where b.task_id=:id and b.owner_id=:owner
                """).param("id",source).param("owner",ActorContext.current())
                    .query((rs,n)->List.of(rs.getString(1),rs.getString(2),rs.getString(3))).optional()
                    .orElseThrow(()->new IllegalArgumentException("缺少原业务授权范围，不能启动核对任务"));
            String stageId=replayRow.getFirst().substring(replayRow.getFirst().indexOf(':')+1);
            var definition=json.readValue(replayRow.get(2),FixedWorkDefinition.class);
            var step=definition.steps().stream().filter(x->stageId.equals(x.id())).findFirst().orElseThrow();
            var call=FixedToolCall.parse(json,step);
            if(!"browser.replay".equals(call.tool()))throw new IllegalArgumentException("仅支持原浏览器工序核验");
            var stages=json.readValue(replayRow.get(1),new tools.jackson.core.type.TypeReference<List<FixedWorkService.StageResult>>(){});
            var executed=stages.stream().filter(x->stageId.equals(x.id())).findFirst().orElseThrow();
            if(executed.inputs().size()!=step.inputs().size())throw new IllegalStateException("原执行输入绑定不完整");
            var actual=new LinkedHashMap<String,FixedWorkService.Bound>();
            for(int i=0;i<step.inputs().size();i++)actual.put(step.inputs().get(i).alias(),executed.inputs().get(i));
            var bundle=archivedBundle(call.arguments().get("sourceTask").toString(),call.arguments().get("hash").toString(),currentSession);
            args=new LinkedHashMap<>();
            args.put("url",bundle.get("url"));args.put("goal",bundle.get("goal"));args.put("allowed_domains",bundle.get("allowed_domains"));
            var boundRefs=new ArrayList<BrowserAttachmentSupport.Ref>();
            for(var entry:FixedToolCall.attachmentBindings(call.arguments()).entrySet()){
                var file=Objects.requireNonNull(actual.get(entry.getValue()),"原本轮附件绑定缺失");
                boundRefs.add(new BrowserAttachmentSupport.Ref(entry.getKey(),file.resourceId(),file.version()));
            }
            replayRefs=List.copyOf(boundRefs);
            // Parameters are referenced by current-run input, not the old
            // browser bundle. Do not pass storage paths or credentials.
            if(call.arguments().get("parameters") instanceof Map<?,?> param && param.get("$input") instanceof String alias){
                var bound=actual.get(alias);
                if(bound!=null){
                    try{
                        Map<?,?> values=json.readValue(java.nio.file.Files.readString(knowledge.filePath(bound.resourceId(),bound.version())),Map.class);
                        for(var e:values.entrySet())if(e.getKey() instanceof String k && e.getValue() instanceof String v && v.length()<=10000 && !k.toLowerCase(java.util.Locale.ROOT).matches(".*(password|token|secret|credential|cookie).*"))
                            replayContext.put("bound_"+k,v);
                    }catch(java.io.IOException failure){throw new IllegalStateException("原执行输入无法核对",failure);}
                }
            }
        }
        var goal = verificationGoal(args);
        var sourceContext=jdbc.sql("select created_at,attachment_refs_json from browser_agent_task where task_id=:id and owner_id=:owner")
                .param("id",source).param("owner",ActorContext.current())
                .query((rs,n)->List.of(rs.getTimestamp(1).toInstant().toString(),rs.getString(2))).single();
        var context=new LinkedHashMap<String,String>(replayContext);
        context.put("original_attempt_started_at",sourceContext.getFirst());
        if(prior.get("status") instanceof Map<?,?> priorState && priorState.get("timestamp") instanceof String timestamp)
            context.put("original_attempt_ended_at",timestamp);
        var refs=replayRefs.isEmpty()?json.readValue(sourceContext.get(1),new tools.jackson.core.type.TypeReference<List<BrowserAttachmentSupport.Ref>>(){}):replayRefs;
        var manifest=new ArrayList<Map<String,Object>>();
        for(var ref:refs){
            try {
                var file=knowledge.get(ref.resourceId());
                var size=java.nio.file.Files.size(knowledge.filePath(ref.resourceId(),ref.version()));
                manifest.add(Map.of("name",file.name(),"sizeBytes",size,"version",ref.version()));
            } catch(java.io.IOException failure){throw new IllegalStateException("原任务附件版本无法核对，保留原任务状态",failure);}
        }
        if(!manifest.isEmpty()){
            context.put("original_attachment_versions",json.writeValueAsString(manifest));
            // The actual upload receipt belongs to this original task. A
            // version is a platform-side identity, not a website UI field.
            var originalMeta=prior.get("metadata") instanceof Map<?,?> m?m:Map.of();
            if(originalMeta.get("attachmentCheckpoint") instanceof Map<?,?> checkpoint
                    && Set.of("DISPATCHED","BUSINESS_VERIFIED").contains(Objects.toString(checkpoint.get("submissionState"),""))
                    && checkpoint.get("files") instanceof List<?> uploaded){
                var expectedAliases=new HashSet<String>();
                refs.forEach(ref->expectedAliases.add(ref.alias()));
                var verifiedAliases=new HashSet<String>();
                for(var value:uploaded)if(value instanceof Map<?,?> file && "DRAFT_VERIFIED".equals(file.get("state")))
                    verifiedAliases.add(Objects.toString(file.get("alias"),""));
                if(expectedAliases.equals(verifiedAliases) && uploaded.size()==expectedAliases.size())
                    context.put("original_upload_receipt","平台已在原执行中按绑定版本读取实际附件字节、核验全量文件并派发最终提交；"+
                            "外部网站只需核对本次记录中的文件名称、数量、合理舍入后的大小及交付结果，不要求显示平台版本号或文件哈希。");
            }
        }
        goal.put("parameters",context);
        authorizations.requireDomains(goal);
        Map<?,?> health;
        try { health=client.get().uri("/health").retrieve().bodyToMono(Map.class).timeout(Duration.ofSeconds(5)).block(); }
        catch(RuntimeException failure){throw new IllegalStateException("只读核验服务暂时不可用，未启动任何网页操作",failure);}
        if(health==null || !(health.get("capabilities") instanceof List<?> caps) || !caps.contains("read-only-verification-v1"))
            throw new IllegalStateException("浏览器资源池尚未全部升级只读核验能力，本轮未派发");
        var metadata=Map.of("approved",true,"requestKey",stepId,"browserGoal",goal);
        var task=rpc("message/send",Map.of("message",Map.of("kind","message","role","user","messageId",stepId,
                "parts",List.of(Map.of("kind","text","text",goal.get("goal"))),"metadata",metadata)));
        var id=Objects.toString(task.get("id"),"");
        if(id.isBlank())throw new IllegalStateException("核对任务未返回编号");
        task=withBoundStages(task,List.of());
        jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result,bound_stage_ids,base_definition_id,attachment_refs_json) values(:task,:step,:owner,:session,:result,'[]','','[]')")
                .param("task",id).param("step",stepId).param("owner",ActorContext.current()).param("session",currentSession)
                .param("result",json.writeValueAsString(task)).update();
        events.publish(currentSession,null,"browser.agent.started",Map.of("taskId",id,"message","已启动只读结果核验；不会重新提交或上传"));
        return status(id);
    }

    static Map<String,Object> verificationGoal(Map<String,Object> original) {
        var originalGoal=Objects.toString(original.get("goal"),"");
        var prefix="仅只读核对原任务的实际业务结果，查找当前网站内可靠的完成记录并生成核验报告。禁止上传、填写、发送、提交、修改，不重新执行原业务。核验必须匹配原执行时间范围及本轮附件大小等凭据；历史同名记录不是本次成功。只在原执行时间窗口内计算提交次数，其他批次同名记录不算重复；保留本次记录详情页面直至核验结束。平台版本号不要求网站显示。没有证据不代表未提交，无法确定时明确标注未知。原任务：";
        if (prefix.length()+originalGoal.length()>1000)
            throw new IllegalArgumentException("原任务目标过长，无法完整绑定只读核对范围；未启动核对");
        var goal=new LinkedHashMap<String,Object>();
        goal.put("url",original.get("url"));goal.put("allowed_domains",BrowserAuthorizationService.requestedDomains(original));
        goal.put("goal",prefix+originalGoal);goal.put("human_login",true);
        goal.put("approval_mode","CONFIRM");goal.put("read_only_recovery",true);goal.put("verification_only",true);
        return goal;
    }

    private String session(String id) {
        return jdbc.sql("select session_id from browser_agent_task where task_id=:id and owner_id=:owner")
                .param("id", id).param("owner", ActorContext.current()).query(String.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("浏览器任务不存在"));
    }

    public Map<String, Object> status(String id) {
        var result = new LinkedHashMap<>(rawStatus(id));
        result.put("stepId", jdbc.sql("select step_id from browser_agent_task where task_id=:id and owner_id=:owner")
                .param("id", id).param("owner", ActorContext.current()).query(String.class).single());
        result.put("conversationTraceIds", jdbc.sql("""
                select s.plan_id as trace_id from browser_agent_task b
                join assistant_plan_step s on s.id=b.step_id
                where b.task_id=:id and b.owner_id=:owner
                union
                select r.id as trace_id from browser_agent_task b
                join assistant_plan_step s on s.id=b.step_id
                join assistant_run r on r.plan_id=s.plan_id and r.session_id=b.session_id
                where b.task_id=:id and b.owner_id=:owner
                """).param("id", id).param("owner", ActorContext.current()).query(String.class).list());
        if (knowledge != null) {
            try { result.put("archivedResources", archiveTaskFiles(id, result)); }
            catch (RuntimeException error) { result.put("archiveIssue", "附件仍可下载，但项目资源归档失败：" + error.getMessage()); }
        }
        if (technicalArtifacts != null) {
            try { recoverComponentDelivery(id, result); archiveComponentDelivery(id, result); }
            catch (RuntimeException error) { result.put("componentDeliveryIssue", "浏览器执行记录暂未归档，原业务状态不变；无需重做网页操作。"); }
        }
        if (knowledge != null) adoptHistory(id, result);
        if (knowledge != null && result.get("metadata") instanceof Map<?, ?> meta && meta.get("procedure") instanceof Map<?, ?> procedure) {
            var blocked = jdbc.sql("select reconciliation_error from browser_agent_task where task_id=:id and owner_id=:owner and reconciled=true")
                    .param("id", id).param("owner", ActorContext.current()).query(String.class).optional().orElse("");
            if (blocked.startsWith("STATIC_VALIDATION: ")) {
                result.put("procedureError", blocked.substring("STATIC_VALIDATION: ".length()));
                result.put("procedureValidationBlocked", true);
            } else {
                try { result.put("savedProcedure", retain(id, result, procedure)); }
                catch (ProcedureValidationException error) {
                    result.put("procedureError", error.getMessage());
                    result.put("procedureValidationBlocked", true);
                }
                catch (RuntimeException error) {
                    result.put("procedureError", Objects.toString(error.getMessage(), "工序归档待重试"));
                    result.put("procedureRetryable", true);
                }
            }
        }
        var files = new ArrayList<Map<String, String>>();
        if (result.remove("artifacts") instanceof List<?> artifacts) {
            for (int i = 0; i < artifacts.size(); i++) {
                if (!(artifacts.get(i) instanceof Map<?, ?> artifact) || !(artifact.get("parts") instanceof List<?> parts)) continue;
                for (int j = 0; j < parts.size(); j++) {
                    if (parts.get(j) instanceof Map<?, ?> part && part.get("file") instanceof Map<?, ?> file && file.get("bytes") instanceof String)
                        files.add(Map.of("name", Objects.toString(file.get("name"), "下载文件"), "url", "/api/browser/agent-tasks/" + id + "/files/" + i + "/" + j));
                }
            }
        }
        result.put("files", files);
        projectProcedureStatus(result);
        if(componentPlans!=null)componentPlans.reconcileBrowser(id,result);
        if(workflowCaptures!=null)workflowCaptures.refreshBrowser(id);
        return result;
    }

    private synchronized List<AgentWorkService.ResourceRef> archiveTaskFiles(String id, Map<String, Object> task) {
        if (!(task.get("status") instanceof Map<?, ?> state)) return List.of();
        boolean partial = Set.of("failed", "canceled").contains(state.get("state")) && task.get("metadata") instanceof Map<?, ?> meta
                && Boolean.TRUE.equals(meta.get("partialResults"));
        if (!"completed".equals(state.get("state")) && !partial) return List.of();
        var project = taskProject(id);
        if (project == null) return List.of();
        var refs = new ArrayList<AgentWorkService.ResourceRef>();
        if (!(task.get("artifacts") instanceof List<?> artifacts)) return refs;
        for (int i = 0; i < artifacts.size(); i++) {
            if (!(artifacts.get(i) instanceof Map<?, ?> artifact) || !(artifact.get("parts") instanceof List<?> parts)) continue;
            for (int j = 0; j < parts.size(); j++) {
                if (!(parts.get(j) instanceof Map<?, ?> part) || !(part.get("file") instanceof Map<?, ?> file)
                        || !(file.get("bytes") instanceof String bytes)) continue;
                var name = Objects.toString(file.get("name"), "浏览器附件.txt");
                // Published executable bundles have their own versioned archive; candidates stay technical downloads.
                if (name.startsWith("browser-procedure")) continue;
                var key = i + ":" + j;
                var saved = jdbc.sql("select resource_id,resource_version from browser_task_artifact where task_id=:id and part_key=:key")
                        .param("id", id).param("key", key).query((rs, row) -> new AgentWorkService.ResourceRef(rs.getString(1), rs.getInt(2), "PRIMARY")).optional();
                if (saved.isPresent()) { refs.add(saved.get()); continue; }
                var resource = knowledge.importBytes(project, name,
                        Objects.toString(file.get("mimeType"), "application/octet-stream"), Base64.getDecoder().decode(bytes));
                jdbc.sql("insert into browser_task_artifact(task_id,part_key,resource_id,resource_version) values(:id,:key,:resource,:version)")
                        .param("id", id).param("key", key).param("resource", resource.id()).param("version", resource.currentVersion()).update();
                refs.add(new AgentWorkService.ResourceRef(resource.id(), resource.currentVersion(), "PRIMARY"));
            }
        }
        return refs;
    }

    private String taskProject(String id) {
        var run = jdbc.sql("select r.id from browser_agent_task b join assistant_plan_step s on s.id=b.step_id join assistant_run r on r.plan_id=s.plan_id and r.session_id=b.session_id where b.task_id=:id and b.owner_id=:owner order by r.created_at desc limit 1")
                .param("id", id).param("owner", ActorContext.current()).query(String.class).optional();
        return run.map(fixedWorks::projectForRun).orElseGet(() -> jdbc.sql("select d.project_id from browser_agent_task b join fixed_work_run r on b.step_id like concat(r.id, ':%') and b.session_id=r.session_id join fixed_work_definition d on d.id=r.definition_id where b.task_id=:id and b.owner_id=:owner")
                .param("id", id).param("owner", ActorContext.current()).query(String.class).optional().orElseGet(() ->
                        jdbc.sql("select p.id from browser_agent_task b join assistant_session s on s.id=b.session_id join project p on p.id=s.project_id where b.task_id=:id and b.owner_id=:owner and p.deleted=false")
                                .param("id",id).param("owner",ActorContext.current()).query(String.class).optional().orElse(null)));
    }

    /** The worker owns its recorded trace. Archive the exact A2A artifact even for failed runs,
     * without granting it replay permission or changing the actual business outcome. */
    private void archiveComponentDelivery(String id, Map<String,Object> task) {
        var content = componentDeliveryContent(id,task,json);
        if (content.isEmpty()) return;
        var project = taskProject(id);
        if (project == null) return;
        var artifact = technicalArtifacts.save(project,"BROWSER_HANDOFF",id,"@delivery","浏览器组件交付-"+id.substring(0,8)+".json",content.get());
        task.put("componentDeliveryArchive", Map.of("resourceId",artifact.resourceId(),"version",artifact.version(),"hash",artifact.hash()));
    }

    /** Compatibility: older stored tasks may have private worker histories but no
     * A2A handoff. A read-only tasks/get can export them without reopening the site.
     * Keep prior cached artifacts and outcome; never initiate or repeat execution. */
    private void recoverComponentDelivery(String id, Map<String,Object> task) {
        if (!id.matches("[a-f0-9-]{36}") || !(task.get("status") instanceof Map<?,?> state)
                || !Set.of("completed","failed","canceled","rejected").contains(state.get("state"))) return;
        var metadata = task.get("metadata") instanceof Map<?,?> m ? m : Map.of();
        if (metadata.containsKey("componentDelivery")) return;
        long now=System.currentTimeMillis();
        if(handoffRecoveryAt.size()>1000)handoffRecoveryAt.entrySet().removeIf(e->now-e.getValue()>300_000);
        var claimed=new java.util.concurrent.atomic.AtomicBoolean();
        handoffRecoveryAt.compute(id,(key,prior)->{if(prior!=null&&prior>now)return prior;claimed.set(true);return now+300_000;});
        if(!claimed.get())return;
        try {
            var remote=rpc("tasks/get",Map.of("id",id));
            if (!id.equals(remote.get("id")) || !(remote.get("status") instanceof Map<?,?> remoteState)
                    || !Objects.equals(state.get("state"),remoteState.get("state")) || componentDeliveryContent(id,remote,json).isEmpty()) return;
            var mergedMeta=new LinkedHashMap<String,Object>();metadata.forEach((k,v)->mergedMeta.put(k.toString(),v));
            mergedMeta.put("componentDelivery",((Map<?,?>)remote.get("metadata")).get("componentDelivery"));
            mergedMeta.remove("componentDeliveryError");
            var returned=(List<?>)remote.get("artifacts");
            var artifacts=new ArrayList<Object>();if(task.get("artifacts") instanceof List<?> existing)artifacts.addAll(existing);
            returned.stream().filter(a->a instanceof Map<?,?> artifact&&"component-delivery".equals(artifact.get("artifactId"))).forEach(artifacts::add);
            task.put("metadata",mergedMeta);task.put("artifacts",artifacts);
            // Only write the immutable handoff into the prior cached task, not
            // derived UI fields or a remote change in business outcome.
            var stored=jdbc.sql("select last_result from browser_agent_task where task_id=:id and owner_id=:owner")
                    .param("id",id).param("owner",ActorContext.current()).query(String.class).single();
            var cached=json.readValue(stored,new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
            cached.put("metadata",mergedMeta);cached.put("artifacts",artifacts);
            jdbc.sql("update browser_agent_task set last_result=:result where task_id=:id and owner_id=:owner and last_result=:previous")
                    .param("result",json.writeValueAsString(cached)).param("id",id).param("owner",ActorContext.current()).param("previous",stored).update();
        } catch(RuntimeException ignored) { /* Older/offline nodes retain cached results. */ }
    }

    static Optional<String> componentDeliveryContent(String id, Map<String,Object> task, ObjectMapper mapper) {
        if (!(task.get("metadata") instanceof Map<?,?> meta) || !(meta.get("componentDelivery") instanceof Map<?,?> receipt)) return Optional.empty();
        if (!(task.get("status") instanceof Map<?,?> status) || !Set.of("completed","failed","canceled","rejected").contains(status.get("state"))) return Optional.empty();
        if (!"browser-component-delivery-v1".equals(receipt.get("format")) || !"browser-procedure-handoff.json".equals(receipt.get("artifact")))
            throw new IllegalArgumentException("浏览器组件交付协议无效");
        if (task.get("artifacts") instanceof List<?> artifacts) for (var raw : artifacts) {
            if (!(raw instanceof Map<?,?> artifact) || !"component-delivery".equals(artifact.get("artifactId")) || !(artifact.get("parts") instanceof List<?> parts)) continue;
            for (var value : parts) {
                if (!(value instanceof Map<?,?> part) || !(part.get("file") instanceof Map<?,?> file) || !receipt.get("artifact").equals(file.get("name")) || !(file.get("bytes") instanceof String bytes)) continue;
                if (bytes.length()>4_000_000) throw new IllegalArgumentException("浏览器组件交付记录过长");
                var content = new String(Base64.getDecoder().decode(bytes),java.nio.charset.StandardCharsets.UTF_8);
                if (!HashSupport.sha256(content).equals(receipt.get("hash"))) throw new IllegalArgumentException("浏览器组件交付哈希不匹配");
                var data = mapper.readValue(content,Map.class);
                if (!id.equals(data.get("taskId")) || !receipt.get("format").equals(data.get("format"))
                        || !(data.get("execution") instanceof Map<?,?> execution) || !Objects.equals(status.get("state"),execution.get("state"))
                        || !(data.get("script") instanceof Map<?,?> script) || !Objects.equals(receipt.get("scriptState"),script.get("state"))
                        || (!("completed".equals(status.get("state"))) && Boolean.TRUE.equals(script.get("executable"))))
                    throw new IllegalArgumentException("浏览器组件交付与实际任务状态不匹配");
                return Optional.of(content);
            }
        }
        throw new IllegalArgumentException("浏览器组件交付缺少原始产物");
    }

    static void projectProcedureStatus(Map<String, Object> task) {
        var meta = task.get("metadata") instanceof Map<?, ?> value ? value : Map.of();
        if (Boolean.TRUE.equals(meta.get("verificationOnly"))) {
            task.put("procedureState","VERIFICATION_ONLY");
            task.remove("procedureIssue");
            return;
        }
        var saved = task.get("savedProcedure") instanceof Map<?, ?> value ? value : Map.of();
        var issue = Objects.toString(task.getOrDefault("procedureError", meta.getOrDefault("procedureError", null)), "");
        var state = Objects.toString(meta.get("procedureState"), "");
        if (!issue.isBlank()) state = Boolean.TRUE.equals(task.get("procedureRetryable")) ? "ARCHIVE_PENDING" : "NEEDS_REVIEW";
        else if ("REPLAY_SUCCEEDED".equals(state)) { /* Keep actual replay evidence. */ }
        else if (saved.containsKey("definitionId")) state = "PUBLISHED";
        else if (saved.get("notice") != null) state = "NEEDS_REVIEW";
        else if (meta.containsKey("procedure")) state = "READY";
        else if (state.isBlank() && task.get("status") instanceof Map<?, ?> status && "completed".equals(status.get("state")))
            state = "NOT_GENERATED";
        if (state.isBlank() && task.get("status") instanceof Map<?, ?> status && "failed".equals(status.get("state")))
            state = "NOT_GENERATED";
        if (!state.isBlank()) task.put("procedureState", state);
        task.remove("procedureIssue");
        if (!issue.isBlank()) task.put("procedureIssue", issue);
        else if (saved.get("notice") != null) task.put("procedureIssue", saved.get("notice"));
        if (!meta.containsKey("procedure") && !saved.containsKey("definitionId")
                && task.get("status") instanceof Map<?, ?> status
                && Set.of("failed", "canceled", "rejected").contains(status.get("state")))
            describeFinalizationBlocker(task);
    }

    static void describeFinalizationBlocker(Map<String, Object> task) {
        var status = task.get("status") instanceof Map<?, ?> m ? m : Map.of();
        var meta = task.get("metadata") instanceof Map<?, ?> m ? m : Map.of();
        boolean partial = Boolean.TRUE.equals(meta.get("partialResults"));
        var state = Objects.toString(status.get("state"), "unknown");
        boolean terminal = Set.of("failed", "canceled", "rejected").contains(state);
        var reason = partial ? "原任务部分完成，已有成果保留；尚未取得完整业务结果，不能发布完整工序。"
                : terminal ? "原任务未成功完成，现有记录不能证明完整流程可用。"
                : "原任务尚未结束，请等待执行结果后再整理工序。";
        var assessment = new LinkedHashMap<String, Object>();
        assessment.put("code", partial ? "SOURCE_PARTIAL" : terminal ? "SOURCE_UNSUCCESSFUL" : "SOURCE_PENDING");
        assessment.put("canFinalize", false);
        assessment.put("retryable", false);
        assessment.put("businessState", partial ? "PARTIAL" : state);
        assessment.put("reason", reason);
        assessment.put("nextAction", terminal
                ? "从原任务结果说明缺失内容。仅整理历史记录无法补齐未取得的结果；停止重复固化，保留现有成果。补齐业务结果需另行获得执行授权。"
                : "等待原任务结束；不要重复启动任务。");
        if (status.get("message") != null) assessment.put("sourceResult", status.get("message"));
        task.put("repairAssessment", assessment);
        task.put("procedureState", terminal ? "NEEDS_REVIEW" : "NOT_GENERATED");
        task.put("procedureIssue", reason);
        task.put("procedureRetryable", false);
    }

    @SuppressWarnings("unchecked")
    private synchronized void adoptHistory(String id, Map<String,Object> task) {
        adoptHistory(id, task, false);
    }

    @SuppressWarnings("unchecked")
    private synchronized void adoptHistory(String id, Map<String,Object> task, boolean retry) {
        if (!(task.get("status") instanceof Map<?,?> state) || !"completed".equals(state.get("state"))
                || !(task.get("metadata") instanceof Map<?,?> metadata) || metadata.containsKey("procedure")
                || Boolean.TRUE.equals(metadata.get("verificationOnly"))
                || !retry && "final-flow-v5".equals(metadata.get("procedureArchiveRevision"))) return;
        var args = jdbc.sql("select s.arguments_json from browser_agent_task b join assistant_plan_step s on s.id=b.step_id where b.task_id=:id and b.owner_id=:owner")
                .param("id",id).param("owner",ActorContext.current()).query(String.class).optional();
        if (args.isEmpty()) return; // Replays do not create another implementation.
        var meta = new LinkedHashMap<String,Object>(); metadata.forEach((k,v)->meta.put(k.toString(),v));
        try {
            var bundle = client.post().uri("/procedures/export").header("Authorization", "Bearer " + token).header("X-Finflow-Owner",ActorContext.current())
                    .bodyValue(Map.of("taskId",id,"goal",json.readValue(args.get(),Map.class),"retry",retry)).retrieve()
                    .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String,Object>>(){}).timeout(Duration.ofSeconds(20)).block();
            if (bundle == null) return;
            if ("finalizing".equals(bundle.get("status"))) {
                meta.remove("procedureError");
                meta.remove("procedureArchiveRevision");
                task.remove("procedureError");
                task.remove("procedureIssue");
                meta.put("procedureState", "FINALIZING");
                task.put("metadata", meta);
                jdbc.sql("update browser_agent_task set last_result=:result where task_id=:id and owner_id=:owner")
                        .param("result", json.writeValueAsString(task)).param("id", id).param("owner", ActorContext.current()).update();
                return;
            }
            meta.put("procedureArchiveRevision", "final-flow-v5");
            meta.put("procedureCompilerRevision", "final-flow-v5");
            meta.remove("procedureError");
            meta.put("procedureState", "READY");
            task.remove("procedureError");
            task.remove("procedureIssue");
            meta.put("procedure",Map.of("hash",bundle.get("hash"),"parameters",bundle.get("parameters"),"engine",bundle.get("engine"), "allowed_domains", bundle.getOrDefault("allowed_domains", List.of()),
                    "validation", bundle.getOrDefault("validation", Map.of())));
            var artifacts = new ArrayList<Object>((List<?>)task.getOrDefault("artifacts",List.of()));
            artifacts.add(Map.of("artifactId","procedure","name","固定浏览器脚本","parts",List.of(Map.of("kind","file","file",Map.of("name","browser-procedure.json","mimeType","application/json","bytes",Base64.getEncoder().encodeToString(json.writeValueAsString(bundle).getBytes(java.nio.charset.StandardCharsets.UTF_8)))))));
            task.put("artifacts",artifacts);
        } catch (org.springframework.web.reactive.function.client.WebClientResponseException error) {
            if (error.getStatusCode().value() != 422) {
                task.put("procedureRetryable", true);
                task.put("procedureError", "脚本暂未归档，独立浏览器服务恢复后重试");
                return;
            }
            meta.put("procedureArchiveRevision", "final-flow-v5");
            meta.put("procedureCompilerRevision", "final-flow-v5");
            meta.put("procedureState", "NEEDS_REVIEW");
            task.remove("procedureError");
            var detail = json.readValue(error.getResponseBodyAsString(), Map.class);
            meta.put("procedureError", Objects.toString(detail.get("error"), "最终流程自动整理未通过校验"));
        } catch (RuntimeException error) { task.put("procedureRetryable", true); task.put("procedureError","脚本暂未归档，独立浏览器服务恢复后重试"); return; }
        task.put("metadata",meta);
        jdbc.sql("update browser_agent_task set last_result=:result where task_id=:id and owner_id=:owner")
                .param("result",json.writeValueAsString(task)).param("id",id).param("owner",ActorContext.current()).update();
    }

    private synchronized Map<String, Object> retain(String id, Map<String, Object> task, Map<?, ?> procedure) {
        session(id);
        if (!(task.get("status") instanceof Map<?, ?> state) || !"completed".equals(state.get("state")))
            throw new IllegalStateException("浏览器任务未完成，不能发布固定实现");
        var sourceRun = jdbc.sql("select r.id from browser_agent_task b join assistant_plan_step s on s.id=b.step_id join assistant_run r on r.plan_id=s.plan_id where b.task_id=:id order by r.created_at desc limit 1")
                .param("id", id).query(String.class).single();
        var project = fixedWorks.projectForRun(sourceRun);
        var saved = jdbc.sql("select * from browser_procedure_artifact where task_id=:id").param("id", id)
                .query((rs, row) -> Map.<String,Object>of("scriptResourceId", rs.getString("script_resource_id"), "parametersResourceId", rs.getString("parameters_resource_id"), "resultResourceId", rs.getString("result_resource_id"))).optional();
        if (saved.isPresent()) {
            var archived = technicalArtifacts.list("BROWSER", id);
            if (!archived.isEmpty()) validateReference(id, procedure.get("hash").toString(), session(id));
            else {
                try { validateBundle(json.readValue(java.nio.file.Files.readString(knowledge.filePath(saved.get().get("scriptResourceId").toString(), 1)), Map.class)); }
                catch (java.io.IOException error) { throw new IllegalStateException("已归档脚本不可读取", error); }
            }
        }
        Map<String, Object> refs;
        if (saved.isPresent()) refs = saved.get();
        else {
            Map<?, ?> script = null;
            if (task.get("artifacts") instanceof List<?> artifacts) for (var value : artifacts)
                if (value instanceof Map<?, ?> artifact && artifact.get("parts") instanceof List<?> parts) for (var part : parts)
                    if (part instanceof Map<?, ?> p && p.get("file") instanceof Map<?, ?> f && "browser-procedure.json".equals(f.get("name"))) script = f;
            if (script == null) throw new IllegalStateException("浏览器任务缺少脚本产物");
            var candidate = json.readValue(Base64.getDecoder().decode(script.get("bytes").toString()), Map.class);
            if (!procedure.get("hash").equals(candidate.get("hash"))) throw new IllegalStateException("脚本与任务版本不匹配");
            validateBundle(candidate);
            var code = knowledge.importBytes(project, "浏览器固定脚本-" + id.substring(0, 8) + ".json", "application/json", Base64.getDecoder().decode(script.get("bytes").toString()));
            var params = knowledge.importBytes(project, "浏览器执行输入-" + id.substring(0, 8) + ".json", "application/json", json.writeValueAsString(procedure.get("parameters")).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var report = knowledge.importBytes(project, "浏览器操作结果-" + id.substring(0, 8) + ".md", "text/markdown", retainedSummary(summary(task)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jdbc.sql("insert into browser_procedure_artifact(task_id,script_resource_id,parameters_resource_id,result_resource_id,content_hash) values(:id,:script,:parameters,:result,:hash)")
                    .param("id", id).param("script", code.id()).param("parameters", params.id()).param("result", report.id()).param("hash", procedure.get("hash")).update();
            refs = Map.of("scriptResourceId", code.id(), "parametersResourceId", params.id(), "resultResourceId", report.id());
        }
        // Refresh only the platform-generated first report. Keep its old version
        // and never overwrite a report subsequently edited by the user.
        var reportId = refs.get("resultResourceId").toString();
        var report = knowledge.get(reportId);
        var reportStages = json.readValue(jdbc.sql("select stages_json from agent_work where run_id=:run")
                .param("run", sourceRun).query(String.class).optional().orElse("[]"), AgentWorkService.Stage[].class);
        int reportVersion = Arrays.stream(reportStages).flatMap(stage -> stage.outputs().stream())
                .filter(ref -> ref.resourceId().equals(reportId)).mapToInt(AgentWorkService.ResourceRef::version).findFirst().orElse(1);
        if (reportVersion == 1 && report.currentVersion() == 1) {
            try {
                var text = java.nio.file.Files.readString(knowledge.filePath(reportId, 1));
                var updated = retainedSummary(text);
                if (!updated.equals(text)) reportVersion = knowledge.createTextVersion(reportId, 1, updated.getBytes(java.nio.charset.StandardCharsets.UTF_8)).currentVersion();
            } catch (java.io.IOException error) { throw new IllegalStateException("工序已整理，成果状态更新待恢复", error); }
        }
        refs = new LinkedHashMap<>(refs);
        refs.put("resultResourceVersion", reportVersion);
        var groupedIds=browserStageIds(task);
        attachRetainedResults(sourceRun, refs, groupedIds);
        technicalArtifacts.pin(project, "BROWSER", id, "@script", refs.get("scriptResourceId").toString(), 1);
        var result = new LinkedHashMap<>(refs);
        try { result.put("definitionId", fixedWorks.retainBrowser(sourceRun, id, procedure.get("hash").toString(), refs.get("parametersResourceId").toString(),groupedIds, jdbc.sql("select base_definition_id from browser_agent_task where task_id=:id").param("id",id).query(String.class).single(),
                json.readValue(jdbc.sql("select attachment_refs_json from browser_agent_task where task_id=:id").param("id",id).query(String.class).single(),new tools.jackson.core.type.TypeReference<List<BrowserAttachmentSupport.Ref>>(){})).id()); }
        catch (IllegalStateException error) { result.put("notice", error.getMessage()); }
        return result;
    }

    static List<String> browserStageIds(Map<String,Object> task) {
        var meta=task.get("metadata") instanceof Map<?,?> m?m:Map.of();
        return meta.get("businessStageIds") instanceof List<?> ids?ids.stream().map(String::valueOf).toList():List.of();
    }
    private void attachRetainedResults(String sourceRun, Map<String, Object> refs,List<String> groupedIds) {
        var raw = jdbc.sql("select stages_json from agent_work where run_id=:run").param("run",sourceRun).query(String.class).optional().orElse("[]");
        var stages = new ArrayList<>(Arrays.asList(json.readValue(raw, AgentWorkService.Stage[].class)));
        var selected=boundStages(stages,groupedIds);
        if (!stages.isEmpty() && selected.isEmpty()) return;
        var previous=selected.isEmpty()?new AgentWorkService.Stage("browser","浏览器操作结果","PENDING","","",List.of(),List.of()):selected.getLast();
        var outputs = new ArrayList<>(previous.outputs());
        for (var ref : List.of(new AgentWorkService.ResourceRef(refs.get("scriptResourceId").toString(), 1, "INTERNAL"),
                new AgentWorkService.ResourceRef(refs.get("resultResourceId").toString(), ((Number) refs.getOrDefault("resultResourceVersion", 1)).intValue(), "INTERNAL"))) {
            outputs.removeIf(r -> r.resourceId().equals(ref.resourceId()));
            outputs.add(ref);
        }
        var inputs = new ArrayList<>(previous.inputs());
        var parameters = refs.get("parametersResourceId").toString();
        if (inputs.stream().noneMatch(r -> r.resourceId().equals(parameters))) inputs.add(new AgentWorkService.ResourceRef(parameters, 1));
        var updatedStages = new ArrayList<AgentWorkService.Stage>();
        if (stages.isEmpty()) updatedStages.add(new AgentWorkService.Stage(previous.id(),previous.title(),"SUCCEEDED",
                "本次网页操作已完成，固定脚本已保存；是否发布和重跑验证以技术状态为准。","",inputs,outputs));
        else for (var stage:stages) {
            if (stage.id().equals(previous.id())) updatedStages.add(new AgentWorkService.Stage(stage.id(),stage.title(),"SUCCEEDED",
                    "本次网页操作已完成，固定脚本已保存；是否发布和重跑验证以技术状态为准。","",inputs,outputs));
            else if (selected.contains(stage)) updatedStages.add(new AgentWorkService.Stage(stage.id(),stage.title(),"SUCCEEDED",
                    "依据同一次浏览器整体完成凭据；阶段之间共享执行上下文。","",stage.inputs(),stage.outputs()));
            else updatedStages.add(stage);
        }
        var updated = jdbc.sql("update agent_work set stages_json=:stages where run_id=:run")
                .param("run",sourceRun).param("stages",json.writeValueAsString(updatedStages)).update();
        if (updated == 0) jdbc.sql("insert into agent_work(run_id,stages_json) values(:run,:stages)")
                .param("run",sourceRun).param("stages",json.writeValueAsString(updatedStages)).update();
    }

    /** Explicitly reconcile an old, unbound plan to its single recorded browser execution. No replay. */
    @org.springframework.transaction.annotation.Transactional
    public void reconcile(String id, List<String> expectedStageIds) {
        var sessionId = session(id); // Checks current owner before reading or modifying anything.
        var task = json.readValue(jdbc.sql("select last_result from browser_agent_task where task_id=:id and owner_id=:owner")
                .param("id",id).param("owner",ActorContext.current()).query(String.class).single(), Map.class);
        if (task.get("metadata") instanceof Map<?,?> meta && Boolean.TRUE.equals(meta.get("verificationOnly")))
            throw new IllegalStateException("只读核验不能关联为原业务完成");
        if (!(task.get("status") instanceof Map<?, ?> state) || !"completed".equals(state.get("state")))
            throw new IllegalStateException("浏览器任务尚未成功完成，不能关联为完成工序");
        var run = jdbc.sql("select r.id from browser_agent_task b join assistant_plan_step s on s.id=b.step_id join assistant_run r on r.plan_id=s.plan_id and r.session_id=b.session_id where b.task_id=:id order by r.created_at desc limit 1")
                .param("id",id).query(String.class).single();
        var effects = new LinkedHashMap<String,Object>(json.readValue(jdbc.sql("select effects_json from assistant_run where id=:id for update")
                .param("id",run).query(String.class).single(),Map.class));
        if (!(effects.get("browserAgentTask") instanceof Map<?,?> reference) || !id.equals(reference.get("id")))
            throw new IllegalStateException("任务与原执行不匹配，不能合并工序");
        if (effects.containsKey("browserOriginalStages")) return; // Idempotent repair.
        if (fixedWorks.state(fixedWorks.projectForRun(run),sessionId).definition() != null)
            throw new IllegalStateException("已有固定实现，不能改写其业务工序");
        var raw = jdbc.sql("select stages_json from agent_work where run_id=:run").param("run",run).query(String.class).single();
        var original = Arrays.asList(json.readValue(raw,AgentWorkService.Stage[].class));
        var title = jdbc.sql("select title from agent_work_title where session_id=:session").param("session",sessionId)
                .query(String.class).optional().orElse("浏览器任务");
        var merged = reconcileStages(original,expectedStageIds,title);
        effects.put("browserOriginalStages", original);
        effects.put("browserStageReconciliation", Map.of("taskId",id,"actor",ActorContext.current(),"at",java.time.Instant.now().toString(),"mode","single-recorded-execution"));
        jdbc.sql("update assistant_run set effects_json=:effects where id=:run").param("run",run).param("effects",json.writeValueAsString(effects)).update();
        jdbc.sql("update agent_work set stages_json=:stages where run_id=:run").param("run",run).param("stages",json.writeValueAsString(merged)).update();
    }

    static List<AgentWorkService.Stage> reconcileStages(List<AgentWorkService.Stage> original, List<String> expected, String title) {
        if (expected == null || !original.stream().map(AgentWorkService.Stage::id).toList().equals(expected) || original.size() < 2)
            throw new IllegalArgumentException("原工序已变化，请重新核对后关联");
        if (original.stream().anyMatch(s -> !Set.of("PENDING","RUNNING").contains(s.status()) || !s.outputs().isEmpty()))
            throw new IllegalStateException("原工序含独立执行结果或待处理事项，不能自动合并");
        var inputs = original.stream().flatMap(s -> s.inputs().stream()).distinct().toList();
        return List.of(new AgentWorkService.Stage("browser",title,"SUCCEEDED",
                "已关联原浏览器任务的整体完成记录；原计划保留在执行历史中，未逐项推断完成，也未重新执行。", "", inputs,List.of()));
    }

    static String retainedSummary(String text) {
        String obsolete = "【平台核验】本次网页操作已完成，但可重放工序尚未固化：";
        if (!text.startsWith(obsolete)) return text;
        int body = text.indexOf("\n\n");
        if (body < 0) return text;
        return "本次网页操作已完成，固定工序已保存；尚未验证重跑。\n\n" + text.substring(body + 2);
    }

    private String summary(Map<String, Object> task) {
        if (task.get("status") instanceof Map<?, ?> status && status.get("message") instanceof Map<?, ?> message && message.get("parts") instanceof List<?> parts)
            return parts.stream().filter(Map.class::isInstance).map(p -> Objects.toString(((Map<?, ?>)p).get("text"), "")).collect(java.util.stream.Collectors.joining("\n"));
        return "浏览器任务结果待核验";
    }

    public String replay(String source, String hash, Map<String, Object> parameters, String sessionId, String requestId, Runnable check) {
        return replay(source, hash, parameters, sessionId, requestId, check, task -> { });
    }
    public String replay(String source, String hash, Map<String, Object> parameters, String sessionId, String requestId,
                         Runnable check, java.util.function.Consumer<Map<String, Object>> observer) {
        return replayResult(source, hash, parameters, sessionId, requestId, check, observer).summary();
    }

    public record ReplayResult(String summary, List<FixedWorkService.Bound> files) { }

    /** Reads only the saved task and archives its files; never starts or retries browser actions. */
    public List<FixedWorkService.Bound> archivedTaskFiles(String id) {
        session(id);
        Map<String, Object> task = json.readValue(jdbc.sql("select last_result from browser_agent_task where task_id=:id and owner_id=:owner")
                .param("id", id).param("owner", ActorContext.current()).query(String.class).single(), Map.class);
        return archiveTaskFiles(id, task).stream().map(ref -> {
            var file = knowledge.get(ref.resourceId());
            return new FixedWorkService.Bound(file.id(), ref.version(), file.name(), "FILE");
        }).toList();
    }

    public ReplayResult replayResult(String source, String hash, Map<String, Object> parameters, String sessionId, String requestId,
                         Runnable check, java.util.function.Consumer<Map<String, Object>> observer) {
        return replayResult(source,hash,parameters,sessionId,requestId,check,observer,new BrowserAttachmentSupport.Transfer(List.of(),Map.of()));
    }

    public ReplayResult replayResult(String source, String hash, Map<String,Object> parameters,String sessionId,String requestId,
                                     Runnable check,java.util.function.Consumer<Map<String,Object>> observer,BrowserAttachmentSupport.Transfer attachments) {
        var bundle = archivedBundle(source,hash,sessionId);
        validateBundle(bundle); // Also checks pre-upgrade archives before any browser launch.
        var access = new LinkedHashMap<String, Object>();
        access.put("url", bundle.get("url"));
        Object domains = bundle.get("allowed_domains");
        if (!(domains instanceof List<?>)) throw new IllegalStateException("工序缺少网站范围，不能绕过网站授权执行；请检查技术产物");
        access.put("allowed_domains", domains);
        authorizations.requireDomains(access);
        requireArchivedReplay();
        var required=bundle.get("attachmentAliases") instanceof List<?> list?new HashSet<>(list):Set.of();
        if (!required.equals(attachments.payloads().keySet())) throw new IllegalStateException("固定工序缺少本轮附件绑定，未启动浏览器");
        var goal = new LinkedHashMap<String,Object>(Map.of("url", bundle.get("url"), "goal", "执行已固化的浏览器操作", "replay_source", source, "replay_hash", hash, "parameters", parameters, "replay_bundle", bundle));
        var metadata=new LinkedHashMap<String,Object>(Map.of("approved",true,"requestKey",requestId,"browserGoal",goal));
        if (!attachments.manifest().isEmpty()) {
            requireAttachmentSupport();
            goal.put("attachment_manifest",attachments.manifest());
            metadata.put("attachmentPayloads",attachments.payloads());
        }
        var task = rpc("message/send", Map.of("message", Map.of("kind", "message", "role", "user", "messageId", requestId,
                "parts", List.of(Map.of("kind", "text", "text", "执行固定浏览器脚本")),"metadata",metadata)));
        var id = task.get("id").toString();
        if (jdbc.sql("select count(*) from browser_agent_task where task_id=:id").param("id", id).query(Integer.class).single() == 0)
            jdbc.sql("insert into browser_agent_task(task_id,step_id,owner_id,session_id,last_result) values(:id,:step,:owner,:session,:result)")
                    .param("id", id).param("step", requestId).param("owner", ActorContext.current()).param("session", sessionId).param("result", json.writeValueAsString(task)).update();
        try {
            while (true) {
                check.run(); task = rawStatus(id);
                observer.accept(task);
                var state = ((Map<?, ?>)task.get("status")).get("state");
                if ("completed".equals(state)) return new ReplayResult(summary(task), knowledge == null ? List.of() : archivedTaskFiles(id));
                if (Set.of("failed", "canceled", "rejected").contains(state)) throw new IllegalStateException(summary(task));
                Thread.sleep(1500);
            }
        } catch (InterruptedException error) {
            Thread.interrupted();
            try { stopReplay(id, "工序执行线程被中断"); }
            finally { Thread.currentThread().interrupt(); }
            throw new java.util.concurrent.CancellationException("浏览器执行已中止");
        } catch (RuntimeException error) {
            var state = ((Map<?, ?>)task.get("status")).get("state");
            if (!Set.of("completed", "failed", "canceled", "rejected").contains(state)) {
                try { stopReplay(id, "执行协调异常：" + error.getClass().getSimpleName()); } catch (RuntimeException ignored) { }
            }
            throw error;
        }
    }

    private void stopReplay(String id, String reason) {
        var stopped = rpc("tasks/cancel", Map.of("id", id));
        jdbc.sql("update browser_agent_task set last_result=:result where task_id=:id and owner_id=:owner")
                .param("result", json.writeValueAsString(stopped)).param("id", id).param("owner", ActorContext.current()).update();
        events.publish(session(id), null, "browser.agent.interrupted", Map.of("taskId", id, "message", reason));
    }

    private Map<String,Object> withBoundStages(Map<String,Object> task,List<String> ids) {
        if (ids.isEmpty()) return task;
        var copy=new LinkedHashMap<>(task);
        var metadata=new LinkedHashMap<String,Object>();
        if (task.get("metadata") instanceof Map<?,?> meta) meta.forEach((key,value)->metadata.put(String.valueOf(key),value));
        metadata.put("businessStageIds",ids);
        copy.put("metadata",metadata);
        return copy;
    }

    private Map<String, Object> rawStatus(String id) {
        session(id);
        var saved = jdbc.sql("select last_result,bound_stage_ids from browser_agent_task where task_id=:id and owner_id=:owner")
                .param("id", id).param("owner", ActorContext.current()).query((rs,row)->List.of(rs.getString(1),rs.getString(2))).single();
        var bound=json.readValue(saved.get(1),new tools.jackson.core.type.TypeReference<List<String>>(){});
        var cached = withBoundStages(json.readValue(saved.getFirst(), new tools.jackson.core.type.TypeReference<Map<String, Object>>() {}),bound);
        if (cached.get("status") instanceof Map<?, ?> status
                && Set.of("completed", "failed", "canceled", "rejected").contains(status.get("state"))) return cached;
        var task = rpc("tasks/get", Map.of("id", id));
        task=withBoundStages(task,bound);
        jdbc.sql("update browser_agent_task set last_result=:result where task_id=:id and owner_id=:owner")
                .param("result", json.writeValueAsString(task)).param("id", id).param("owner", ActorContext.current()).update();
        return task;
    }

    public record Download(String name, byte[] bytes) { }
    public Download download(String id, int artifactIndex, int partIndex) {
        var task = rawStatus(id);
        if (!(task.get("artifacts") instanceof List<?> artifacts) || artifactIndex < 0 || artifactIndex >= artifacts.size())
            throw new IllegalArgumentException("文件不存在");
        var artifact = (Map<?, ?>) artifacts.get(artifactIndex);
        var parts = (List<?>) artifact.get("parts");
        if (partIndex < 0 || partIndex >= parts.size()) throw new IllegalArgumentException("文件不存在");
        var part = (Map<?, ?>) parts.get(partIndex);
        if (!(part.get("file") instanceof Map<?, ?> file) || !(file.get("bytes") instanceof String bytes))
            throw new IllegalArgumentException("文件不存在");
        return new Download(Objects.toString(file.get("name"), "download"), Base64.getDecoder().decode(bytes));
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> executionProgress(String sessionId, String runId) {
        // Read the exact execution, never the newest task in a conversation. Unlike
        // status(), this path does not compile, publish or replay browser procedures.
        return jdbc.sql("select task_id,step_id,last_result from browser_agent_task where session_id=:session and owner_id=:owner and step_id like :prefix order by created_at")
                .param("session", sessionId).param("owner", ActorContext.current()).param("prefix", runId + ":%")
                .query((rs, row) -> {
                    var id = rs.getString("task_id");
                    var saved = rs.getString("last_result");
                    var task = json.readValue(saved, new tools.jackson.core.type.TypeReference<Map<String,Object>>() {});
                    var meta = task.get("metadata") instanceof Map<?,?> m ? m : Map.of();
                    var snapshot = meta.get("executionProgress") instanceof Map<?,?> p ? (Map<String,Object>)p : Map.<String,Object>of();
                    if (snapshot.isEmpty()) {
                        var state = task.get("status") instanceof Map<?,?> st ? Objects.toString(st.get("state"), "") : "";
                        var bundle = Map.<String,Object>of();
                        if (task.get("history") instanceof List<?> history) for (var item : history) {
                            if (item instanceof Map<?,?> message && message.get("metadata") instanceof Map<?,?> metadata
                                    && metadata.get("browserGoal") instanceof Map<?,?> goal && goal.get("replay_bundle") instanceof Map<?,?> b) {
                                bundle = (Map<String,Object>) b; break;
                            }
                        }
                        try {
                            snapshot = client.post().uri("/procedures/progress").header("Authorization", "Bearer " + token)
                                    .header("X-Finflow-Owner", ActorContext.current())
                                    .bodyValue(Map.of("taskId", id, "state", state, "bundle", bundle)).retrieve()
                                    .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String,Object>>() {})
                                    .timeout(Duration.ofSeconds(3)).block();
                            if (snapshot != null && !snapshot.isEmpty() && Set.of("completed", "failed", "canceled", "rejected").contains(state)) {
                                var updated = new LinkedHashMap<String,Object>(); meta.forEach((k,v) -> updated.put(k.toString(),v));
                                updated.put("executionProgress", snapshot); task.put("metadata", updated);
                                jdbc.sql("update browser_agent_task set last_result=:result where task_id=:id and owner_id=:owner and last_result=:previous")
                                        .param("result", json.writeValueAsString(task)).param("id", id).param("owner", ActorContext.current()).param("previous", saved).update();
                            }
                        } catch (RuntimeException unavailable) { snapshot = Map.of(); }
                    }
                    var result = new LinkedHashMap<String,Object>(snapshot == null ? Map.of() : snapshot);
                    result.put("taskId", id); result.put("stepId", rs.getString("step_id").substring(runId.length() + 1));
                    if (meta.get("remoteViewer") instanceof Map<?,?> viewer) result.put("remoteViewer", viewer);
                    if (!result.containsKey("phases")) {
                        result.put("phases", List.of()); result.put("summary", "暂无可用的分阶段执行记录，请查看对话中的原始记录");
                    }
                    return (Map<String,Object>)result;
                }).list();
    }

    String sourceSubmissionState(String id, String expectedSession) {
        if (!session(id).equals(expectedSession)) throw new IllegalArgumentException("浏览器任务不属于当前工作");
        try {
            var result = client.post().uri("/procedures/source-assessment").header("Authorization", "Bearer " + token)
                    .header("X-Finflow-Owner", ActorContext.current()).bodyValue(Map.of("taskId",id))
                    .retrieve().bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String,Object>>(){}).timeout(Duration.ofSeconds(10)).block();
            return result == null ? "UNKNOWN" : Objects.toString(result.get("submissionState"),"UNKNOWN");
        } catch (RuntimeException unavailable) { return "UNKNOWN"; }
    }

    public List<Map<String, Object>> conversationTasks(String sessionId) {
        // Only supply persisted task references. The agent explicitly refreshes status when needed.
        return jdbc.sql("select task_id,last_result from browser_agent_task where session_id=:session and owner_id=:owner order by created_at desc limit 20")
                .param("session", sessionId).param("owner", ActorContext.current()).query((rs, row) -> {
                    var cached = json.readValue(rs.getString("last_result"), Map.class);
                    var metadata = cached.get("metadata") instanceof Map<?, ?> m ? m : Map.of();
                    var value = new LinkedHashMap<String, Object>();
                    value.put("task_id", rs.getString("task_id"));
                    value.put("status", cached.getOrDefault("status", Map.of()));
                    value.put("procedureState", metadata.get("procedureState"));
                    value.put("procedureError", metadata.get("procedureError"));
                    value.put("sourceSubmissionState",BrowserBusinessAttempt.submission(metadata));
                    value.put("failureCode",Objects.toString(metadata.get("failureCode"),""));
                    value.put("verificationOnly",Boolean.TRUE.equals(metadata.get("verificationOnly")));
                    value.put("attachmentCheckpoint",metadata.get("attachmentCheckpoint"));
                    value.put("cached", true);
                    return (Map<String, Object>) value;
                }).list();
    }

    public List<Map<String, Object>> list(String sessionId) {
        var ids = jdbc.sql("select task_id from browser_agent_task where session_id=:session and owner_id=:owner order by created_at desc")
                .param("session", sessionId).param("owner", ActorContext.current()).query(String.class).list();
        return ids.stream().map(this::status).toList();
    }

    /** The browser view is an owner-scoped extension of the existing task, never an arbitrary host. */
    public Map<String, Object> viewer(String id, String mode, boolean connect) {
        session(id); // Validate the durable account/task mapping before asking the pool.
        if (connect && (mode == null || !Set.of("view", "control").contains(mode))) throw new IllegalArgumentException("无效的浏览器查看方式");
        try {
            var result = client.post().uri(connect ? "/viewer/ticket" : "/viewer/status")
                    .header("Authorization", "Bearer " + token).header("X-Finflow-Owner", ActorContext.current())
                    .bodyValue(connect ? Map.of("taskId", id, "mode", mode) : Map.of("taskId", id))
                    .retrieve().bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String,Object>>() {}).timeout(Duration.ofSeconds(10)).block();
            if (result == null) throw new IllegalStateException("浏览器画面服务未响应");
            if (connect && (!(result.get("path") instanceof String path) || !path.matches("/browser-view/socket\\?ticket=[A-Za-z0-9_-]{32,100}")))
                throw new IllegalStateException("浏览器画面服务返回无效连接");
            return result;
        } catch (org.springframework.web.reactive.function.client.WebClientResponseException error) {
            if (!connect && error.getStatusCode().value() == 404) return Map.of("available", false);
            throw new IllegalStateException("当前浏览器画面暂不可用或没有接管权限，请刷新状态", error);
        }
    }

    public Map<String, Object> control(String id, String action, int promptId) {
        var session = session(id);
        if ("finalize".equals(action)) {
            var current = new LinkedHashMap<>(rawStatus(id));
            if(current.get("metadata") instanceof Map<?,?> meta && Boolean.TRUE.equals(meta.get("verificationOnly")))
                throw new IllegalStateException("只读核验任务不能发布原业务工序");
            if (!(current.get("status") instanceof Map<?,?> state) || !"completed".equals(state.get("state"))) {
                describeFinalizationBlocker(current);
                return current;
            }
            jdbc.sql("update browser_agent_task set reconciled=false,reconciliation_error='' where task_id=:id and owner_id=:owner")
                    .param("id", id).param("owner", ActorContext.current()).update();
            adoptHistory(id, current, true);
            events.publish(session, null, "browser.agent.finalizing", Map.of("taskId",id,"message","正在重新整理固定工序，不会重复执行网页操作"));
            return status(id);
        }
        Map<String, Object> result;
        String kind = "INPUT";
        if (Set.of("resume", "approve", "focus", "takeover").contains(action)) {
            var current = rawStatus(id);
            var metadata = current.get("metadata") instanceof Map<?, ?> m ? m : Map.of();
            if (metadata.get("interaction") instanceof Map<?, ?> pending) kind = Objects.toString(pending.get("kind"), "INPUT");
            if (!Set.of("focus", "takeover").contains(action) && "APPROVAL".equals(kind) != "approve".equals(action))
                throw new IllegalStateException("请使用当前待办对应的确认按钮，普通继续不能代替提交审批");
            result = rpc("message/send", Map.of("message", Map.of("kind", "message", "role", "user",
                    "messageId", UUID.randomUUID().toString(), "taskId", id,
                    "parts", List.of(Map.of("kind", "text", "text", "takeover".equals(action) ? "请求在安全步骤边界暂停" : "人工操作已完成，继续原任务")),
                    "metadata", Map.of("promptId", promptId, "command", action))));
        } else if ("cancel".equals(action)) result = rpc("tasks/cancel", Map.of("id", id));
        else throw new IllegalArgumentException("不支持的浏览器任务操作");
        var message = "approve".equals(action) ? "用户已确认本次提交内容" : "resume".equals(action) ? "用户已完成当前人工操作" : "focus".equals(action) ? "用户已打开操作窗口" : "takeover".equals(action) ? "用户已请求安全接管" : "用户已中止浏览器任务";
        events.publish(session, null, "browser.agent." + action, Map.of("taskId", id, "promptId", promptId, "interactionKind", kind, "message", message));
        jdbc.sql("insert into browser_authorization_audit(id,owner_id,grant_id,step_id,event,label,created_at) values(:id,:owner,'',:task,:event,:label,:now)")
                .param("id", UUID.randomUUID().toString()).param("owner", ActorContext.current()).param("task", id)
                .param("event", "approve".equals(action) ? "SUBMISSION_APPROVED" : "BROWSER_HUMAN_CONTROL")
                .param("label", message + " · " + kind + " · 待办 " + promptId).param("now", java.time.Instant.now()).update();
        return result;
    }
}
