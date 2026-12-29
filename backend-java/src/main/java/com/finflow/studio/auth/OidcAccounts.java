package com.finflow.studio.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Provision exact issuer + subject bindings. Once assigned, neither end is recyclable. */
@Service
public final class OidcAccounts {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final SessionTokenService sessions;
    private final boolean guard;
    // Configured identity is necessary, but the existing live team and account checks still apply.
    public record Employee(String username,String displayName) {}
    private volatile java.util.Map<String,Employee> numbers=java.util.Map.of();
    private volatile java.util.Map<String,String> assigned=java.util.Map.of();

    public Employee employee(String id) { return numbers.get(id); }
    public String assignedNumber(String username) { return assigned.get(username); }

    private volatile Set<String> employees = Set.of();

    public boolean allowsEmployee(String username) {
        var mapped=employees;
        return mapped==null || mapped.contains(username);
    }

    OidcAccounts(JdbcTemplate db, TransactionTemplate tx, SessionTokenService sessions,
                 @Value("${finflow.auth.sso-guard:${FINFLOW_AUTH_SSO_GUARD:false}}") boolean guard) {
        this.db=db;
        this.tx=tx;
        this.sessions=sessions;
        this.guard=guard;
    }

    private record Binding(String hash,boolean active) {}

    void reconcile(OidcProvider provider) {
        tx.executeWithoutResult(status->{
            var previous=new HashMap<String,Binding>();
            db.query("select username,subject_hash,active from auth_enterprise_identity for update",rs->{
                previous.put(rs.getString(1),new Binding(rs.getString(2),rs.getBoolean(3)));
            });
            // Evaluate against the locked bindings before any provisioning, revocation or session changes.
            if (guard && (provider==null || provider.identities().isEmpty())
                    && previous.values().stream().anyMatch(Binding::active))
                throw new IllegalStateException("已有有效的企业账号映射，但公司登录配置缺失或名单为空。"
                        + "已阻止批量停用。请先停止旧实例流量，恢复配置并核对名单，再重新启动。");
            if (provider!=null) for (var identity : provider.identities()) {
                String name=identity.username();
                String hash=provider.identityHash(identity);
                var old=previous.remove(name);
                if (old!=null) {
                    if (!old.hash().equals(hash)) throw new IllegalStateException("统一登录身份不可替换，请核对账号归属");
                    // A revoked account must be enabled separately by the local administrator.
                    if (!old.active()) db.update("update auth_enterprise_identity set active=true where username=?",name);
                    continue;
                }
                if (Boolean.TRUE.equals(db.queryForObject(
                        "select exists(select 1 from auth_enterprise_identity where subject_hash=?)",Boolean.class,hash)))
                    throw new IllegalStateException("统一登录身份已关联其他账号");
                var existing=db.queryForList("select role from user_account where username=? for update",String.class,name);
                if (existing.isEmpty()) {
                    if (identity.adoptExisting()) throw new IllegalStateException("待迁移的普通账号不存在");
                    db.update("""
                            insert into user_account(username,password_hash,role,enabled,session_version,created_at)
                            values(?,'oidc','USER',true,0,?)
                            """,name,Timestamp.from(Instant.now()));
                } else {
                    if (!identity.adoptExisting() || !"USER".equals(existing.getFirst()))
                        throw new IllegalStateException("账号冲突，仅允许经管理员核对的普通账号迁移");
                    db.update("update user_account set password_hash='oidc',session_version=session_version+1 where username=?",name);
                }
                db.update("update account_invitation set used=true where username=? and used=false",name);
                db.update("insert into auth_enterprise_identity(username,subject_hash,active) values(?,?,true)",name,hash);
            }
            for (var entry : previous.entrySet()) {
                if (entry.getValue().active()) {
                    db.update("update auth_enterprise_identity set active=false where username=?",entry.getKey());
                    db.update("update user_account set enabled=false,session_version=session_version+1 where username=?",entry.getKey());
                }
            }
            // Invalidate legacy codes and grants once. Do not transfer shared data to a new identity.
            if (provider!=null) db.update("""
                    update user_account u set session_version=session_version+1
                    where not exists(select 1 from auth_enterprise_identity i where i.username=u.username and i.active)
                    and (exists(select 1 from team_device d where d.username=u.username
                                and d.state<>'REVOKED' and d.session_version=u.session_version)
                      or exists(select 1 from personal_device_code c where c.username=u.username
                                and c.session_version=u.session_version)
                      or exists(select 1 from team_device_code c where c.username=u.username
                                and c.session_version=u.session_version))
                    """);
        });
        numbers=provider==null ? java.util.Map.of() : provider.identities().stream()
                .filter(i -> i.employeeId()!=null)
                .collect(Collectors.toUnmodifiableMap(OidcProvider.Identity::employeeId,
                        i -> new Employee(i.username(),i.displayName()==null ? i.username() : i.displayName().strip())));
        assigned=numbers.entrySet().stream().collect(Collectors.toUnmodifiableMap(e -> e.getValue().username(),java.util.Map.Entry::getKey));
        employees=provider==null ? null : provider.identities().stream().map(OidcProvider.Identity::username)
                .collect(Collectors.toUnmodifiableSet());
    }

    String issue(OidcProvider.Grant grant) {
        return Objects.requireNonNull(tx.execute(status->{
            var allowed=db.queryForList("""
                    select a.username from user_account a join auth_enterprise_identity i on a.username=i.username
                    where a.enabled and a.role='USER' and i.active and a.username=? and i.subject_hash=? for update
                    """,String.class,grant.username(),grant.identityHash());
            if (allowed.size()!=1) throw new SecurityException();
            return sessions.issueUntil(grant.username(),grant.expiresAt());
        }));
    }
}
