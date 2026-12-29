package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

/** Admission and accounting for server-selected TeamOps capabilities only. Does not grant domain permissions. */
@Service
public class TeamGovernance {
    public static final String CHAT = "assistant.chat", ROUTE = "assistant.route", MEETING = "meeting.summarize", INTAKE = "task.extract",
            DECISION = "decision.propose", EXECUTION = "execution.plan", PROGRESS = "progress.assess";
    static final class Blocked extends IllegalStateException {
        Blocked(String message) { super(message); }
    }
    public record Agent(String name, String label, boolean inference) {}
    public record Policy(boolean enabled, int dailyLimit, BigDecimal inputPrice, BigDecimal outputPrice, int version) {}
    public record Edit(String agent,
                       @JsonDeserialize(using = TeamDecisions.Confirmation.class) Boolean enabled,
                       @JsonDeserialize(using = TeamDecisions.WholeNumber.class) Integer dailyLimit,
                       BigDecimal inputPrice, BigDecimal outputPrice,
                       @JsonDeserialize(using = TeamDecisions.WholeNumber.class) Integer version,
                       @JsonDeserialize(using = TeamDecisions.Confirmation.class) boolean confirmed,
                       String requestId) {}
    public record Usage(long admitted, long blocked, long priced, BigDecimal estimatedCny) {}
    public record Row(Agent agent, Policy policy, Usage today) {}
    public record Overview(String zone, List<Row> rows) {}
    private static final Map<String,Agent> AGENTS;
    static {
        var known = new LinkedHashMap<String, Agent>();
        known.put(MEETING, new Agent(MEETING, "会议纪要与行动建议", true));
        known.put(INTAKE, new Agent(INTAKE, "一句话交办提取", true));
        known.put(DECISION, new Agent(DECISION, "决策草案", true));
        known.put(EXECUTION, new Agent(EXECUTION, "项目规划", true));
        known.put(PROGRESS, new Agent(PROGRESS, "进展评估与成果初稿", true));
        for (var tool : TeamTools.TOOLS) known.put(tool.name(), new Agent(tool.name(), tool.description(), false));
        known.put(TeamAgentMeetings.TOOL, new Agent(TeamAgentMeetings.TOOL, "团队对话 · 会议绑定与自动化", false));
        known.put(AgentConnections.POLICY,new Agent(AgentConnections.POLICY,"对话 · 个人授权连接",false));
        known.put(CHAT, new Agent(CHAT, "团队对话 Agent（按每轮计量）", true));
        known.put(ROUTE, new Agent(ROUTE, "工作助手问题识别", true));
        AGENTS = Collections.unmodifiableMap(known);
    }
    private final TeamDirectory directory;
    private final JdbcTemplate db;
    private final TeamEvents events;
    private final TransactionTemplate independent;
    private final ZoneId zone;

    public TeamGovernance(TeamDirectory directory, JdbcTemplate db, TeamEvents events, TeamNoticePolicy policy,
                          PlatformTransactionManager manager) {
        this.directory = directory;
        this.db = db;
        this.events = events;
        this.zone = policy.zone();
        this.independent = new TransactionTemplate(manager);
        this.independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    static Agent agent(String name) {
        var agent = AGENTS.get(name);
        if (agent == null) throw new IllegalArgumentException("未知团队能力");
        return agent;
    }

    void admin(String tenant) {
        if (!directory.scope(tenant).admin()) throw TeamDirectory.denied();
    }

    private Map<String,Policy> policies(String tenant) {
        var rules = new HashMap<String,Policy>();
        db.query("""
                select agent,enabled,daily_limit,input_price,output_price,version
                from team_agent_policy where tenant_id=?
                """, r -> {
            rules.put(r.getString(1),new Policy(r.getBoolean(2),r.getInt(3),r.getBigDecimal(4),
                    r.getBigDecimal(5),r.getInt(6)));
        },tenant);
        return rules;
    }

    // A previously captured private snapshot cannot be reused in a new inference after a policy pause.
    Set<String> paused(String tenant) {
        return Set.copyOf(db.queryForList("select agent from team_agent_policy where tenant_id=? and enabled=false",
                String.class,tenant));
    }

    void requireEnabled(String tenant, String name) {
        if (Boolean.FALSE.equals(db.queryForList(
                "select enabled from team_agent_policy where tenant_id=? and agent=?",Boolean.class,tenant,name)
                .stream().findFirst().orElse(true))) throw new Blocked("组织已暂停此能力");
    }

    private static final Policy DEFAULT = new Policy(true,0,null,null,0);
    private Timestamp startOfDay(Instant now) {
        return Timestamp.from(now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant());
    }

    Overview overview(String tenant) {
        admin(tenant);
        var rules = policies(tenant);
        var usage = new HashMap<String,Usage>();
        db.query("""
                select tool_name,count(*),sum(case when outcome in ('PAUSED','LIMIT') then 1 else 0 end),
                       count(estimated_cny),sum(estimated_cny)
                from team_tool_call where tenant_id=? and created_at>=? group by tool_name
                """, r -> {
            usage.put(r.getString(1),new Usage(r.getLong(2)-r.getLong(3),r.getLong(3),r.getLong(4),r.getBigDecimal(5)));
        },tenant,startOfDay(Instant.now()));
        return new Overview(zone.getId(),AGENTS.values().stream().map(a -> new Row(a,
                rules.getOrDefault(a.name,DEFAULT),usage.getOrDefault(a.name,new Usage(0,0,0,null)))).toList());
    }

    private static boolean validPrice(BigDecimal price) {
        return price != null && price.signum() >= 0 && price.scale() >= -7 && price.scale() <= 6
                && price.compareTo(BigDecimal.valueOf(100_000_000)) < 0;
    }

    // Called from the controller's write transaction. TeamEvents serializes policy edits with admission.
    Overview save(String tenant, Edit edit) {
        admin(tenant);
        var agent = agent(edit.agent);
        if (!edit.confirmed || edit.enabled == null || edit.version == null || edit.version < 0
                || edit.dailyLimit == null || edit.dailyLimit < 0 || edit.dailyLimit > 1_000_000)
            throw new IllegalArgumentException("请确认开关和有效日限额");
        if ((edit.inputPrice != null || edit.outputPrice != null)
                && (!agent.inference || !validPrice(edit.inputPrice) || !validPrice(edit.outputPrice)))
            throw new IllegalArgumentException("请同时填写每百万输入和输出 Token 的非负单价，最多六位小数，或全部留空");
        var prior = events.begin(tenant,edit.requestId,edit);
        admin(tenant);
        if (prior == null) {
            var old = policies(tenant).getOrDefault(edit.agent,DEFAULT);
            if (old.version != edit.version) throw new IllegalStateException("策略已更新，请刷新后再试");
            var next = new Policy(edit.enabled,edit.dailyLimit,edit.inputPrice,edit.outputPrice,old.version+1);
            if (old.version == 0) db.update("""
                    insert into team_agent_policy(enabled,daily_limit,input_price,output_price,version,tenant_id,agent)
                    values(?,?,?,?,?,?,?)
                    """,next.enabled,next.dailyLimit,next.inputPrice,next.outputPrice,next.version,tenant,edit.agent);
            else db.update("""
                    update team_agent_policy set enabled=?,daily_limit=?,input_price=?,output_price=?,version=?
                    where tenant_id=? and agent=?
                    """,next.enabled,next.dailyLimit,next.inputPrice,next.outputPrice,next.version,tenant,edit.agent);
            events.emit(tenant,edit.requestId,"agent_policy",edit.agent,edit.enabled?"ALLOW":"PAUSE",
                    Map.of("before",old,"after",next),List.of());
        }
        return overview(tenant);
    }

    /** Called by the browser planner and results writer after checking a pinned consent. Team policy
     * cannot be bypassed by passing a personal device for a team job (CrewJobs.Request). */
    public Run startBrowser(String tenant, String name, String operation) {
        if (!TeamDevices.personal(tenant)) return start(tenant,name,operation);
        if (!(ROUTE.equals(name) && "crew_system_route".equals(operation))
                && !(PROGRESS.equals(name) && "browser_systems".equals(operation))
                && !(EXECUTION.equals(name) && "browser_goal_next".equals(operation))) throw TeamDirectory.denied();
        var actor=directory.actor();
        if ("default".equalsIgnoreCase(actor)) throw TeamDirectory.denied();
        return independent.execute(status->{
            var id=UUID.randomUUID().toString();
            if (db.update("""
                    insert into personal_browser_call(id,username,operation,outcome)
                    select ?,username,?,'RUNNING' from user_account a where a.username=? and a.enabled=true
                    and exists(select 1 from team_device d where d.tenant_id is null and d.personal_owner=a.username
                        and d.username=a.username and d.member_version=0 and d.state='ACTIVE' and d.browser_enabled=true
                        and d.browser_hash is not null and d.grant_version>0
                        and d.session_version=a.session_version and d.expires_at>current_timestamp)
                    """,id,operation,actor)!=1) throw TeamDirectory.denied();
            return new Run(id,null,agent(name),DEFAULT,"FAILED");
        });
    }

    /** Reserve before executing even a read-only operation. Never keep locks while running it. */
    public Run start(String tenant, String name, String structure) {
        var capability = agent(name);
        String actor = directory.actor();
        var run = independent.execute(status -> {
            if (db.queryForList("select id from team_tenant where id=? for update",tenant).isEmpty()
                    || db.queryForList("select 1 from team_member where tenant_id=? and username=? and enabled=true",
                    tenant,actor).isEmpty()) throw TeamDirectory.denied();
            var rule = policies(tenant).getOrDefault(name,DEFAULT);
            Instant now = Instant.now();
            String outcome = rule.enabled ? "RUNNING" : "PAUSED";
            if (rule.enabled && rule.dailyLimit > 0 && db.queryForObject("""
                    select count(*) from team_tool_call where tenant_id=? and tool_name=? and created_at>=?
                      and outcome not in ('PAUSED','LIMIT')
                    """,Long.class,tenant,name,startOfDay(now)) >= rule.dailyLimit) outcome = "LIMIT";
            String id = UUID.randomUUID().toString();
            // Only shape/count metadata produced by the service is permitted here. No user input or prompts.
            String summary = structure != null && structure.matches("[a-zA-Z0-9_., =:-]{0,160}") ? structure : "";
            db.update("""
                    insert into team_tool_call(id,tenant_id,actor,tool_name,outcome,elapsed_ms,created_at,
                        policy_version,input_summary,input_price,output_price,finished_at)
                    values(?,?,?,?,?,0,?,?,?,?,?,?)
                    """,id,tenant,actor,name,outcome,Timestamp.from(now),rule.version,summary,
                    rule.inputPrice,rule.outputPrice,outcome.equals("RUNNING") ? null : Timestamp.from(now));
            return new Run(id,tenant,capability,rule,outcome);
        });
        if ("PAUSED".equals(run.outcome)) throw new Blocked("组织已暂停此能力");
        if ("LIMIT".equals(run.outcome)) throw new Blocked("此能力已达到组织日限额");
        run.outcome = "FAILED";
        return run;
    }

    /** These names only redact model inputs. Never pass this dictionary to assignment or to a client. */
    Map<String,String> maskingNames(String tenant) {
        var names = new HashMap<String,String>();
        db.query("select username,display_name from team_member where tenant_id=?",
                rs -> { names.put(rs.getString(1),rs.getString(2)); },tenant);
        return names;
    }

    public final class Run implements AutoCloseable {
        private final String id, tenant;
        private final Agent capability;
        private final Policy rule;
        private final long started = System.nanoTime();
        private String outcome, model, hash;
        private Long input, output, cached;

        private Run(String id, String tenant, Agent agent, Policy rule, String outcome) {
            this.id=id;
            this.tenant=tenant;
            this.capability=agent;
            this.rule=rule;
            this.outcome=outcome;
        }
        String id() { return id; }
        public void success() { outcome = "OK"; }
        void forbidden() { outcome = "FORBIDDEN"; }
        void invalid() { outcome = "INVALID_REQUEST"; }
        public void model(Map<String,?> snapshot) {
            if (!capability.inference) return;
            if (snapshot.get("model") instanceof String m && m.matches("[A-Za-z0-9._:/-]{1,160}")
                    && !m.contains("://") && !m.matches("(?i).*(?:sk-|gh[pousr]_|github_pat_)[A-Za-z0-9_-]{10,}.*"))
                model = m;
            if (snapshot.get("hash") instanceof String h && h.matches("[a-f0-9]{64}")) hash = h;
        }
        private Long tokens(Object value) {
            if (!(value instanceof Integer || value instanceof Long)) return null;
            long n = ((Number)value).longValue();
            return n >= 0 && n <= 1_000_000_000L ? n : null;
        }
        public void receipt(Map<String,?> response) {
            if (!capability.inference || !(response.get("usage") instanceof Map<?,?> usage)) return;
            input = tokens(usage.get("inputTokens"));
            output = tokens(usage.get("outputTokens"));
            cached = tokens(usage.get("cachedInputTokens"));
            if (cached != null && (input == null || cached > input)) cached = null;
        }
        @Override public void close() {
            if (tenant==null) {
                independent.executeWithoutResult(status->db.update("""
                        update personal_browser_call set outcome=?,elapsed_ms=?,finished_at=?,model_name=?,model_hash=?,
                            input_tokens=?,output_tokens=?,cached_tokens=? where id=? and outcome='RUNNING'
                        """,outcome,(System.nanoTime()-started)/1_000_000,Timestamp.from(Instant.now()),
                        model,hash,input,output,cached,id));
                return;
            }
            var estimate = input == null || output == null || rule.inputPrice == null || rule.outputPrice == null ? null :
                    rule.inputPrice.multiply(BigDecimal.valueOf(input)).add(rule.outputPrice.multiply(BigDecimal.valueOf(output)))
                            .movePointLeft(6).setScale(10,RoundingMode.HALF_UP);
            independent.executeWithoutResult(status -> db.update("""
                    update team_tool_call set outcome=?,elapsed_ms=?,finished_at=?,model_name=?,model_hash=?,
                        input_tokens=?,output_tokens=?,cached_tokens=?,estimated_cny=?
                    where tenant_id=? and id=? and outcome='RUNNING'
                    """,outcome,(System.nanoTime()-started)/1_000_000,Timestamp.from(Instant.now()),model,hash,
                    input,output,cached,estimate,tenant,id));
        }
    }
}
