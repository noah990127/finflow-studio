package com.finflow.studio.teamops;

import com.finflow.studio.auth.ActorContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.finflow.studio.teamops.TeamNoticeMailProvider.*;

/** Optional, administrator-approved delivery of generic unread alerts. No resource data leaves the service. */
@Service
public class TeamNoticeMailer {
    static final String TEMPLATE = "unread-v1";
    private static final Logger log = LoggerFactory.getLogger(TeamNoticeMailer.class);
    private static final int MAX_ATTEMPTS = 5;
    private static final Duration DEDUP_WINDOW = Duration.ofHours(23);
    private final JdbcClient db;
    private final TeamNotices notices;
    private final Policy policy;
    private final TeamNoticeMailProvider provider;
    private final URI gateway;
    private final AtomicBoolean running = new AtomicBoolean();

    record Mailbox(Instant approvedSince, Map<String,String> recipients) {}
    record Policy(String apiKey, String from, String workspaceUrl, Map<String,Mailbox> tenants) {}
    private record Configuration(Policy policy, URI gateway) {}
    record Job(String id, String recipient, int attempts, Instant created, String hash) {}

    public TeamNoticeMailer(JdbcClient db, TeamNotices notices, JsonMapper json,
                            String file,
                            ObjectProvider<TeamNoticeMailProvider> providers) {
        this(db, notices, json, file, providers, false);
    }

    @Autowired
    public TeamNoticeMailer(JdbcClient db, TeamNotices notices, JsonMapper json,
                            @Value("${finflow.teamops.mail-policy:${FINFLOW_TEAMOPS_MAIL_POLICY:}}") String file,
                            ObjectProvider<TeamNoticeMailProvider> providers,
                            @Value("${finflow.teamops.mail-require-internal:${FINFLOW_TEAMOPS_MAIL_REQUIRE_INTERNAL:false}}")
                            boolean requireInternal) {
        this.db = db;
        this.notices = notices;
        var config = file.isBlank() ? new Configuration(null, null) : readPolicy(file);
        this.policy = config.policy();
        this.gateway = config.gateway();
        if (requireInternal && gateway == null)
            throw new IllegalStateException("TeamOps 内网邮件服务必须提供已批准的 v1 配置");
        if (policy == null) provider = null;
        else if (gateway != null) provider = new InternalNoticeGateway(gateway, policy.apiKey());
        else provider = providers.getIfAvailable(() -> new Resend(policy.apiKey(), json));
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException();
    }

    private static Configuration readPolicy(String file) {
        try (var input = Files.newInputStream(Path.of(file))) {
            int limit = 4 * 1024 * 1024;
            byte[] bytes = input.readNBytes(limit + 1);
            require(bytes.length <= limit);
            JsonNode root = InternalNoticeGateway.JSON.readTree(bytes);
            require(root.isObject());
            // Only the exact original shape opts in to the legacy provider. Never downgrade
            // an invalid, incomplete or future gateway configuration to a public service.
            boolean legacy = root.propertyNames().equals(Set.of("apiKey", "from", "workspaceUrl", "tenants"));
            String apiKey = root.required("apiKey").stringValue();
            String from = root.required("from").stringValue();
            String workspace = root.required("workspaceUrl").stringValue();
            URI link = URI.create(workspace);
            require(!apiKey.isBlank() && "https".equals(link.getScheme()) && link.getHost() != null
                    && link.getUserInfo() == null && address(from));
            URI endpoint = null;
            if (!legacy) {
                require(root.propertyNames().equals(Set.of("version", "provider", "endpoint",
                        "apiKey", "from", "workspaceUrl", "tenants")));
                require(root.path("version").isInt() && root.path("version").intValue() == 1
                        && "internal-https".equals(root.path("provider").stringValue())
                        && apiKey.matches("[A-Za-z0-9_-]{32,512}") && link.getRawQuery() == null
                        && (link.getRawFragment() == null || "/team".equals(link.getRawFragment())));
                endpoint = InternalNoticeGateway.endpoint(root.required("endpoint").stringValue());
            }
            var tenants = new HashMap<String, Mailbox>();
            for (var entry : root.required("tenants").asObject().properties()) {
                var mailbox = entry.getValue();
                if (!legacy) require(entry.getKey().matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}"));
                require(!entry.getKey().isBlank() && mailbox.isObject()
                        && mailbox.propertyNames().equals(Set.of("approvedSince", "recipients")));
                var recipients = new HashMap<String, String>();
                for (var row : mailbox.required("recipients").asObject().properties()) {
                    String email = row.getValue().stringValue();
                    if (!legacy) require(row.getKey().matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{2,63}"));
                    require(!row.getKey().isBlank() && address(email));
                    recipients.put(row.getKey(), email);
                }
                require(!recipients.isEmpty());
                Instant since = Instant.parse(mailbox.required("approvedSince").stringValue());
                tenants.put(entry.getKey(), new Mailbox(since, Map.copyOf(recipients)));
            }
            require(!tenants.isEmpty());
            return new Configuration(new Policy(apiKey, from, workspace, Map.copyOf(tenants)), endpoint);
        } catch (Exception invalid) {
            // Parser errors may contain the API key or recipients. Do not include the cause.
            throw new IllegalStateException("TeamOps 邮件审批配置无效，请检查文件权限、批准时间、地址和凭据");
        }
    }

    private static boolean address(String value) {
        return value != null && value.length() <= 254 && value.matches("[A-Za-z0-9_.+%-]+@[A-Za-z0-9.-]+[.][A-Za-z]{2,}");
    }

    @Async
    @Scheduled(initialDelayString = "${finflow.teamops.mail-start-ms:30000}",
               fixedDelayString = "${finflow.teamops.mail-ms:15000}")
    public void run() {
        if (policy == null || !running.compareAndSet(false, true)) return;
        try {
            policy.tenants().forEach((tenant, mailbox) -> {
                try {
                    Instant now = Instant.now();
                    enqueue(tenant, mailbox, now);
                    for (var job : due(tenant, now)) {
                        deliver(tenant, mailbox, job, Instant.now());
                        if (Thread.currentThread().isInterrupted()) return;
                    }
                } catch (RuntimeException ex) {
                    log.error("TeamOps mail worker failed for tenant {} ({})", tenant, ex.getClass().getSimpleName());
                }
            });
        } finally {
            running.set(false);
        }
    }

    private Message message(Mailbox mailbox, String recipient) {
        String address = mailbox.recipients().get(recipient);
        if (address == null) return null;
        return new Message(policy.from(), address, "团队工作台有新消息", "请登录团队工作台查看未读通知。\n" + policy.workspaceUrl());
    }

    private String hash(Mailbox mailbox, Message message) {
        try {
            String data = String.join("\n", TEMPLATE, mailbox.approvedSince().toString(),
                    message.from(), message.to(), message.subject(), message.text());
            // Preserve legacy hashes. A route change must not replay an uncertain delivery
            // against a different service that may not share the same idempotency store.
            if (gateway != null) data += "\ninternal-https/v1\n" + gateway;
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(data.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    // An interrupted pass starts from outstanding notices. A distinct tenant/notice key handles a second node.
    void enqueue(String tenant, Mailbox mailbox, Instant now) {
        var rows = db.sql("""
                select n.id,n.recipient from team_notice n where n.tenant_id=:tenant and n.recipient in (:approved)
                and n.read_at is null and n.created_at>=:since and not exists (
                  select 1 from team_mail_delivery d where d.tenant_id=n.tenant_id and d.notice_id=n.id
                ) order by n.created_at,n.id limit 100
                """).param("tenant", tenant).param("approved", mailbox.recipients().keySet())
                .param("since", mailbox.approvedSince()).query((r, i) -> Map.entry(r.getString(1), r.getString(2))).list();
        for (var row : rows) {
            try {
                db.sql("""
                        insert into team_mail_delivery(tenant_id,notice_id,recipient,template_version,payload_hash,
                        state,attempts,next_attempt_at,result_code,provider_id,created_at,updated_at)
                        values(?,?,?,?,?,'PENDING',0,?,'','',?,?)
                        """).params(tenant, row.getKey(), row.getValue(), TEMPLATE,
                        hash(mailbox, message(mailbox, row.getValue())), Timestamp.from(now), Timestamp.from(now), Timestamp.from(now)).update();
            } catch (DuplicateKeyException concurrentPass) {
                // The other worker already enqueued this receipt.
            }
        }
    }

    List<Job> due(String tenant, Instant now) {
        return db.sql("""
                select notice_id,recipient,attempts,created_at,payload_hash from team_mail_delivery
                where tenant_id=? and state in ('PENDING','RETRY','SENDING') and next_attempt_at<=?
                order by next_attempt_at,notice_id limit 25
                """).params(tenant, Timestamp.from(now)).query((r, i) -> new Job(r.getString(1), r.getString(2), r.getInt(3),
                r.getTimestamp(4).toInstant(), r.getString(5))).list();
    }

    // Claim commits before network I/O. A crashed worker's lease expires after two minutes.
    boolean claim(String tenant, Job job, Instant now) {
        return db.sql("""
                update team_mail_delivery set state='SENDING',attempts=attempts+1,next_attempt_at=?,updated_at=?
                where tenant_id=? and notice_id=? and attempts=? and state in ('PENDING','RETRY','SENDING')
                and next_attempt_at<=?
                """).params(Timestamp.from(now.plusSeconds(120)), Timestamp.from(now), tenant, job.id(), job.attempts(), Timestamp.from(now)).update() == 1;
    }

    void deliver(String tenant, Mailbox mailbox, Job job, Instant now) {
        if (!claim(tenant, job, now)) return;
        Result result;
        try {
            result = send(tenant, mailbox, job, now);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            result = new Result("RETRY", "INTERRUPTED", "");
        } catch (Exception failure) {
            result = new Result("RETRY", "DELIVERY_ERROR", "");
        }
        if (result.state().equals("RETRY") && job.attempts() + 1 >= MAX_ATTEMPTS) {
            result = new Result("UNCERTAIN", result.code(), "");
        }
        var next = now.plusSeconds(60L << Math.min(5, job.attempts()));
        db.sql("""
                update team_mail_delivery set state=?,result_code=?,provider_id=?,updated_at=?,next_attempt_at=?
                where tenant_id=? and notice_id=? and attempts=? and state='SENDING'
                """).params(result.state(), result.code(), result.providerId(), Timestamp.from(Instant.now()), Timestamp.from(next),
                tenant, job.id(), job.attempts() + 1).update();
        if (Set.of("FAILED","UNCERTAIN").contains(result.state())) {
            log.error("TeamOps mail needs review tenant={} notice={} code={}", tenant, job.id(), result.code());
        }
    }

    private Result send(String tenant, Mailbox mailbox, Job job, Instant now) throws Exception {
        if (job.attempts() >= MAX_ATTEMPTS || now.isAfter(job.created().plus(DEDUP_WINDOW))) {
            return new Result("UNCERTAIN", "REPLAY_LIMIT", "");
        }
        var message = message(mailbox, job.recipient());
        if (message == null || !hash(mailbox, message).equals(job.hash())) {
            return new Result("SUPPRESSED", "POLICY_CHANGED", "");
        }
        try (var ignored = ActorContext.bind(job.recipient())) {
            if (!notices.canDeliver(tenant, job.id())) return new Result("SUPPRESSED", "NO_LONGER_VISIBLE", "");
        }
        return provider.send("teamops/" + job.id(), message);
    }
}
