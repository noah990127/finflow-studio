package com.finflow.studio.teamops;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;

/** Personal one-shot relay. The private key and authenticated decryption stay in the receiving browser. */
@RestController
public class EnterpriseChat {
    private static final String PERSONAL = "/api/teamops/{tenant}/chat-transfer";
    private static final String BRIDGE = "/internal/teamops/{tenant}/welink";
    private static final String ACTIVE = """
            where tenant_id=? and username=? and employee_id=? and transfer_id=? and expires_at>?
            """;
    private final JdbcTemplate db;
    private final EnterprisePolicy policy;
    private final TeamDirectory directory;
    private final EnterpriseGroups groups;

    EnterpriseChat(JdbcTemplate db, EnterprisePolicy policy, TeamDirectory directory, EnterpriseGroups groups) {
        this.db = db;
        this.policy = policy;
        this.directory = directory;
        this.groups = groups;
    }

    public record Slot(String id, Instant expiresAt) {}
    public record Key(String id, byte[] publicKey, Instant expiresAt) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Status(String state, byte[] wrappedKey, byte[] iv, byte[] ciphertext, String projectId) {
        Status(String state) { this(state,null,null,null,null); }
    }

    private static <T> ResponseEntity<T> privateResponse(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }

    private void lock(String tenant) {
        if (db.queryForList("select id from team_tenant where id=? for update",tenant).isEmpty())
            throw TeamDirectory.denied();
    }

    private void requireActive(String tenant, String user) {
        if (!policy.chatEnabled(tenant) || db.queryForList("""
                select 1 from team_member m join user_account u on u.username=m.username
                where m.tenant_id=? and m.username=? and m.enabled=true and u.enabled=true
                """,tenant,user).isEmpty()) throw TeamDirectory.denied();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("请检查接收公钥、加密格式与分享确认");
    }

    private static void fields(JsonNode body, Set<String> names) {
        if (!body.isObject() || !body.propertyNames().equals(names)) throw invalid();
    }

    private static byte[] decode(JsonNode field, int min, int max) {
        if (!field.isString() || field.stringValue().length() > ((max+2)/3)*4) throw invalid();
        String value = field.stringValue();
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
        if (bytes.length < min || bytes.length > max || !Base64.getEncoder().encodeToString(bytes).equals(value))
            throw invalid();
        return bytes;
    }

    private static byte[] publicKey(JsonNode field) {
        var der = decode(field,1,512);
        try {
            var key = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
            if (key.getModulus().bitLength() != 2048 || !key.getModulus().testBit(0)
                    || !key.getPublicExponent().equals(RSAKeyGenParameterSpec.F4)
                    || !Arrays.equals(der,key.getEncoded())) throw invalid();
            return der;
        } catch (GeneralSecurityException badKey) {
            throw invalid();
        }
    }

    @PostMapping(PERSONAL)
    @Transactional
    public ResponseEntity<Slot> start(@PathVariable String tenant, @RequestBody JsonNode body) {
        String user = directory.actor();
        String employee = policy.employeeId(tenant,user);
        fields(body,Set.of("publicKey"));
        var der = publicKey(body.get("publicKey"));
        lock(tenant);
        requireActive(tenant,user);
        var slot = new Slot(UUID.randomUUID().toString(),Instant.now().plusSeconds(300).truncatedTo(ChronoUnit.MILLIS));
        db.update("delete from team_chat_transfer where tenant_id=? and username=?",tenant,user);
        db.update("""
                insert into team_chat_transfer(tenant_id,username,employee_id,transfer_id,public_key,expires_at)
                values(?,?,?,?,?,?)
                """,tenant,user,employee,slot.id,der,Timestamp.from(slot.expiresAt));
        return privateResponse(slot);
    }

    @GetMapping(BRIDGE + "/chat-key")
    @Transactional(readOnly = true)
    public ResponseEntity<Key> key(@PathVariable String tenant, @RequestParam String employeeId,
                                   @RequestHeader(value="Authorization",required=false) String auth) {
        policy.authorize(tenant,"welink",auth);
        String user = policy.username(tenant,employeeId);
        requireActive(tenant,user);
        var key = db.query("""
                select transfer_id,public_key,expires_at from team_chat_transfer
                where tenant_id=? and username=? and employee_id=? and expires_at>? and ciphertext is null
                """,(r,i) -> new Key(r.getString(1),r.getBytes(2),r.getTimestamp(3).toInstant()),
                tenant,user,employeeId,Timestamp.from(Instant.now())).stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("请先在自己的浏览器中开始接收"));
        return privateResponse(key);
    }

    @PostMapping(BRIDGE + "/chat-transfer")
    @Transactional
    public ResponseEntity<Status> deliver(@PathVariable String tenant, @RequestBody JsonNode body,
                                         @RequestHeader(value="Authorization",required=false) String auth) {
        policy.authorize(tenant,"welink",auth);
        boolean fromGroup = body.has("groupId");
        fields(body,fromGroup ? Set.of("id","employeeId","explicitShare","wrappedKey","iv","ciphertext","groupId")
                : Set.of("id","employeeId","explicitShare","wrappedKey","iv","ciphertext"));
        if (fromGroup && !body.get("groupId").isString()) throw invalid();
        if (!body.get("explicitShare").isBoolean() || !body.get("explicitShare").booleanValue()
                || !body.get("employeeId").isString() || !body.get("id").isString()) throw invalid();
        String id = body.get("id").stringValue();
        if (!id.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) throw invalid();
        String employee = body.get("employeeId").stringValue();
        String user = policy.username(tenant,employee);
        byte[] wrapped = decode(body.get("wrappedKey"),256,256);
        byte[] iv = decode(body.get("iv"),12,12);
        byte[] ciphertext = decode(body.get("ciphertext"),17,8208);
        lock(tenant);
        requireActive(tenant,user);
        var binding = fromGroup ? groups.resolve(tenant,user,body.get("groupId").stringValue()) : null;
        String bindingId = fromGroup ? binding.id() : null;
        var now = Timestamp.from(Instant.now());
        // Bind the original sender to the current slot. An identical retry never extends the deadline.
        int changed = db.update("update team_chat_transfer set wrapped_key=?,iv=?,ciphertext=?,binding_id=? " +
                ACTIVE + " and ciphertext is null",wrapped,iv,ciphertext,bindingId,tenant,user,employee,id,now);
        if (changed == 0 && db.queryForList("select 1 from team_chat_transfer " + ACTIVE +
                " and wrapped_key=? and iv=? and ciphertext=? and coalesce(binding_id,'')=?",
                tenant,user,employee,id,now,wrapped,iv,ciphertext,fromGroup ? bindingId : "").isEmpty())
            throw new IllegalStateException("接收已结束或已有其他片段，请重新发起接收");
        return privateResponse(new Status("READY",null,null,null,fromGroup ? binding.projectId() : null));
    }

    @GetMapping(PERSONAL + "/{id}")
    @Transactional(readOnly = true)
    public ResponseEntity<Status> poll(@PathVariable String tenant, @PathVariable String id) {
        String user = directory.actor();
        requireActive(tenant,user);
        String employee = policy.employeeId(tenant,user);
        record Envelope(byte[] wrappedKey, byte[] iv, byte[] ciphertext, String bindingId) {}
        var rows = db.query("select wrapped_key,iv,ciphertext,binding_id from team_chat_transfer " + ACTIVE,
                (r,i) -> new Envelope(r.getBytes(1),r.getBytes(2),r.getBytes(3),r.getString(4)),
                tenant,user,employee,id,Timestamp.from(Instant.now()));
        if (rows.isEmpty()) return privateResponse(new Status("EXPIRED"));
        var item = rows.getFirst();
        if (item.wrappedKey == null) return privateResponse(new Status("WAITING"));
        String project = null;
        if (item.bindingId != null) {
            project = groups.readableProject(tenant,item.bindingId);
            if (project == null) return privateResponse(new Status("EXPIRED"));
        }
        return privateResponse(new Status("READY",item.wrappedKey,item.iv,item.ciphertext,project));
    }

    @PostMapping(PERSONAL + "/{id}/close")
    @Transactional
    public ResponseEntity<Status> close(@PathVariable String tenant, @PathVariable String id, @RequestBody JsonNode body) {
        fields(body,Set.of());
        String user = directory.actor();
        // Allow a user to discard their own envelope even after the connector has been disabled.
        db.update("delete from team_chat_transfer where tenant_id=? and username=? and transfer_id=?",tenant,user,id);
        return privateResponse(new Status("EXPIRED"));
    }

    @Scheduled(initialDelay=30000,fixedDelay=30000)
    public void purge() {
        var now = Timestamp.from(Instant.now());
        db.update("delete from team_chat_transfer where expires_at<=?",now);
        db.update("delete from team_chat_pair where expires_at<=?",now);
    }
}
