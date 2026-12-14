package com.finflow.studio.teamops;

import com.finflow.studio.auth.ActorContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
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
    private final AtomicBoolean running = new AtomicBoolean();

    record Mailbox(Instant approvedSince, Map<String,String> recipients) {}
    record Policy(String apiKey, String from, String workspaceUrl, Map<String,Mailbox> tenants) {}
    record Job(String id, String recipient, int attempts, Instant created, String hash) {}

    public TeamNoticeMailer(JdbcClient db, TeamNotices notices, JsonMapper json,
                            @Value("${finflow.teamops.mail-policy:}") String file,
                            ObjectProvider<TeamNoticeMailProvider> providers) {
        this.db = db;
        this.notices = notices;
        this.policy = file.isBlank() ? null : readPolicy(json, file);
        this.provider = policy == null ? null : providers.getIfAvailable(() -> new Resend(policy.apiKey(), json));
    }

    private static Policy readPolicy(JsonMapper json, String file) {
        try {
            var value = json.readValue(Path.of(file).toFile(), Policy.class);
            var link = URI.create(value.workspaceUrl());
            if (value.apiKey().isBlank() || !"https".equals(link.getScheme()) || link.getHost() == null
                    || link.getUserInfo() != null || !address(value.from()) || value.tenants().isEmpty()) {
                throw new IllegalArgumentException();
            }
            value.tenants().forEach((tenant, mailbox) -> {
                if (tenant.isBlank() || mailbox.approvedSince() == null || mailbox.recipients().isEmpty()
                        || !mailbox.recipients().values().stream().allMatch(TeamNoticeMailer::address)) {
                    throw new IllegalArgumentException();
                }
            });
            return value;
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

    private static String hash(Mailbox mailbox, Message message) {
        try {
            String data = String.join("\n", TEMPLATE, mailbox.approvedSince().toString(),
                    message.from(), message.to(), message.subject(), message.text());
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
