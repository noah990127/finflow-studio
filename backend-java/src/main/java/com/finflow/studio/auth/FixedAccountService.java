package com.finflow.studio.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.time.Instant;
import java.util.*;
import java.util.stream.IntStream;

@Service
@DependsOnDatabaseInitialization
public class FixedAccountService {
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final SecureRandom random = new SecureRandom();
    private final String dummyHash;
    public FixedAccountService(JdbcClient jdbc, TransactionTemplate tx,
            @Value("${finflow.auth.default-username:default}") String defaultUsername,
            @Value("${finflow.auth.default-password:Pr0d1234}") String defaultPassword,
            @Value("${finflow.auth.accounts-file:}") String accountsFile) {
        this.jdbc=jdbc;this.tx=tx;
        var configured=new LinkedHashMap<String,String>();configured.put(defaultUsername,defaultPassword);
        if (accountsFile!=null && !accountsFile.isBlank()) loadTestAccounts(configured,Path.of(accountsFile));
        configured.forEach((name,password)->{
            if (jdbc.sql("select count(*) from user_account where username=:name").param("name",name).query(Integer.class).single()==0)
                jdbc.sql("insert into user_account(username,password_hash,role,enabled,session_version,created_at) values(:name,:hash,:role,true,0,:now)")
                    .param("name",name).param("hash",hash(password)).param("role",name.equals(defaultUsername)?"ADMIN":"USER").param("now",Instant.now()).update();
        });
        dummyHash=hash(UUID.randomUUID().toString());
    }
    public record Account(String username, String role, boolean enabled, Instant createdAt, boolean enterprise) { }
    public record Invitation(String token, Instant expiresAt) { }
    public boolean authenticate(String username,String password) {
        var hashes=jdbc.sql("select password_hash from user_account where username=:name and enabled=true and password_hash<>'oidc'").param("name",Objects.toString(username,"").trim()).query(String.class).list();
        var valid=matches(hashes.isEmpty()?dummyHash:hashes.getFirst(),password);
        return !hashes.isEmpty() && valid;
    }
    public boolean exists(String username) {
        return username!=null && jdbc.sql("select count(*) from user_account where username=:name and enabled=true").param("name",username).query(Integer.class).single()==1;
    }
    public int count() { return jdbc.sql("select count(*) from user_account").query(Integer.class).single(); }
    public boolean enterprise(String username) {
        return jdbc.sql("select exists(select 1 from auth_enterprise_identity where username=:name)")
                .param("name",username).query(Boolean.class).single();
    }
    public int version(String username) {
        return jdbc.sql("select session_version from user_account where username=:name and enabled=true").param("name",username).query(Integer.class).optional().orElse(-1);
    }
    public boolean admin(String username) {
        return jdbc.sql("select count(*) from user_account where username=:name and enabled=true and role='ADMIN'").param("name",username).query(Integer.class).single()==1;
    }
    public void requireAdmin() { if (!admin(ActorContext.current())) throw new AccessDeniedException("此操作仅管理员可用"); }
    public List<Account> list() {
        requireAdmin();
        return jdbc.sql("select username,role,enabled,created_at,password_hash='oidc' from user_account order by created_at,username").query((rs,i)->new Account(rs.getString(1),rs.getString(2),rs.getBoolean(3),rs.getTimestamp(4).toInstant(),rs.getBoolean(5))).list();
    }
    public Invitation invite(String username, boolean reset) {
        requireAdmin();
        if (username==null || !username.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{2,63}")) throw new IllegalArgumentException("账号需为 3 至 64 位字母、数字、下划线、点或短横线");
        return tx.execute(status->{
            // Serialize invitations with account administration; never overwrite a password on restart.
            jdbc.sql("select username from user_account where username=:name for update").param("name",ActorContext.current()).query(String.class).single();
            boolean present=jdbc.sql("select count(*) from user_account where username=:name").param("name",username).query(Integer.class).single()>0;
            if (enterprise(username)) throw new IllegalArgumentException("企业账号请使用公司统一登录，无法设置本地密码");
            if (reset && !exists(username)) throw new IllegalArgumentException("账号不存在或已停用");
            if (!reset && present) throw new IllegalArgumentException("账号已存在，请使用重置密码");
            jdbc.sql("update account_invitation set used=true where username=:name and used=false").param("name",username).update();
            var bytes=new byte[32];random.nextBytes(bytes);var token=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            var expiry=Instant.now().plusSeconds(reset?3600:7*86400);
            jdbc.sql("insert into account_invitation(token_hash,username,kind,expires_at,used,created_by) values(:hash,:name,:kind,:expiry,false,:actor)")
                .param("hash",digest(token)).param("name",username).param("kind",reset?"RESET":"INVITE").param("expiry",expiry).param("actor",ActorContext.current()).update();
            return new Invitation(token,expiry);
        });
    }
    public String accept(String token,String password) {
        validatePassword(password);
        if(token==null || token.length()!=43) throw new IllegalArgumentException("邀请链接无效或已过期");
        return tx.execute(status->{
            var rows=jdbc.sql("select username,kind from account_invitation where token_hash=:hash and used=false and expires_at>:now for update")
                .param("hash",digest(token)).param("now",Instant.now()).query((rs,i)->List.of(rs.getString(1),rs.getString(2))).list();
            if(rows.isEmpty()) throw new IllegalArgumentException("邀请链接无效、已使用或已过期");
            var username=rows.getFirst().get(0);var kind=rows.getFirst().get(1);
            if (enterprise(username)) throw new IllegalArgumentException("请使用公司账号登录");
            if(kind.equals("RESET")) {
                if(jdbc.sql("update user_account set password_hash=:hash,session_version=session_version+1 where username=:name and enabled=true and password_hash<>'oidc'")
                    .param("hash",hash(password)).param("name",username).update()!=1) throw new IllegalStateException("账号已停用，请联系管理员");
            } else {
                if(jdbc.sql("select count(*) from user_account where username=:name").param("name",username).query(Integer.class).single()>0) throw new IllegalStateException("账号已存在，请申请重置密码链接");
                jdbc.sql("insert into user_account(username,password_hash,role,enabled,session_version,created_at) values(:name,:hash,'USER',true,0,:now)")
                    .param("name",username).param("hash",hash(password)).param("now",Instant.now()).update();
            }
            jdbc.sql("update account_invitation set used=true where token_hash=:hash").param("hash",digest(token)).update();
            return username;
        });
    }
    public void changePassword(String oldPassword,String password) {
        validatePassword(password);
        tx.executeWithoutResult(status->{
            var user=ActorContext.current();
            jdbc.sql("select username from user_account where username=:name for update").param("name",user).query(String.class).single();
            if(!authenticate(user,oldPassword)) throw new IllegalArgumentException("当前密码不正确");
            jdbc.sql("update user_account set password_hash=:hash,session_version=session_version+1 where username=:name")
                .param("hash",hash(password)).param("name",user).update();
            jdbc.sql("update account_invitation set used=true where username=:name and used=false").param("name",user).update();
        });
    }
    public void setEnabled(String username,boolean enabled) {
        requireAdmin();
        if(ActorContext.current().equals(username)) throw new IllegalArgumentException("不能停用当前管理账号");
        tx.executeWithoutResult(status->{
            if(enabled && jdbc.sql("select exists(select 1 from auth_enterprise_identity where username=:name and active=false)")
                    .param("name",username).query(Boolean.class).single()) throw new IllegalArgumentException("请先恢复该账号的企业身份映射");
            if(jdbc.sql("update user_account set enabled=:enabled,session_version=session_version+1 where username=:name")
                .param("enabled",enabled).param("name",username).update()!=1) throw new IllegalArgumentException("账号不存在");
            jdbc.sql("update account_invitation set used=true where username=:name and used=false").param("name",username).update();
        });
    }
    private void validatePassword(String password) {
        if(password==null || password.length()<12 || password.length()>128) throw new IllegalArgumentException("密码需为 12 至 128 位");
    }
    private String hash(String password) {
        var salt=new byte[16];random.nextBytes(salt);
        return "pbkdf2-sha256$600000$"+Base64.getEncoder().encodeToString(salt)+"$"+Base64.getEncoder().encodeToString(derive(password,salt,600000));
    }
    private byte[] derive(String password,byte[] salt,int rounds) {
        var spec=new PBEKeySpec(password.toCharArray(),salt,rounds,256);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        catch(GeneralSecurityException e){throw new IllegalStateException("密码处理暂不可用",e);}
        finally {spec.clearPassword();}
    }
    private boolean matches(String stored,String password) {
        if(password==null || password.length()>128) return false;
        var parts=stored.split("\\$");
        return MessageDigest.isEqual(Base64.getDecoder().decode(parts[3]),derive(password,Base64.getDecoder().decode(parts[2]),Integer.parseInt(parts[1])));
    }
    private String digest(String token) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));}
        catch(GeneralSecurityException e){throw new IllegalStateException(e);}
    }
    private void loadTestAccounts(Map<String, String> target, Path path) {
        try {
            var loaded = new LinkedHashMap<String, String>();
            for (var raw : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                var line = raw.trim();
                if (line.isBlank() || line.startsWith("#")) continue;
                var separator = line.indexOf('=');
                if (separator < 1 || separator == line.length() - 1) {
                    throw new IllegalStateException("测试账号文件格式错误：" + path);
                }
                var username = line.substring(0, separator).trim();
                var password = line.substring(separator + 1).trim();
                if (!username.matches("test(?:[1-9]|[1-9][0-9]|100)")) {
                    throw new IllegalStateException("测试账号必须为 test1 至 test100：" + username);
                }
                if (password.length() < 16) throw new IllegalStateException("测试账号密码至少需要 16 位：" + username);
                if (loaded.putIfAbsent(username, password) != null) {
                    throw new IllegalStateException("测试账号重复：" + username);
                }
            }
            var expected = IntStream.rangeClosed(1, 100).mapToObj(index -> "test" + index).toList();
            if (loaded.size() != 100 || !loaded.keySet().containsAll(expected)) {
                throw new IllegalStateException("测试账号文件必须完整包含 test1 至 test100");
            }
            target.putAll(loaded);
        } catch (IOException exception) {
            throw new IllegalStateException("无法读取测试账号文件：" + path, exception);
        }
    }

}
