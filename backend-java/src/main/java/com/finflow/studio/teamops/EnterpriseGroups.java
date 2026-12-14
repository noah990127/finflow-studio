package com.finflow.studio.teamops;

import com.finflow.studio.auth.ActorContext;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** A verified WeLink group names a project. Binding grants no permission to read or collect messages. */
@RestController
public class EnterpriseGroups {
    private static final String GROUPS = "/api/teamops/{tenant}/projects/{projectId}/chat-groups";
    private final JdbcTemplate db;
    private final EnterprisePolicy policy;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final SecureRandom random = new SecureRandom();

    EnterpriseGroups(JdbcTemplate db, EnterprisePolicy policy, TeamDirectory directory, TeamEvents events) {
        this.db = db;
        this.policy = policy;
        this.directory = directory;
        this.events = events;
    }

    public record Group(String id, String label) {}
    public record Groups(List<Group> items) {}
    public record Code(String code, Instant expiresAt) {}
    public record Project(String projectId) {}
    private record Issue(String projectId, String label) {}
    private record Unlink(String projectId, String id) {}
    record Binding(String id, String projectId) {}

    private static <T> ResponseEntity<T> reply(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }

    private static String digest(String tenant, String type, String value) {
        try {
            var input = tenant + "\0" + type + "\0" + value;
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String groupHash(String tenant, String groupId) {
        if (groupId == null || groupId.isEmpty() || groupId.length() > 256 || groupId.codePoints().anyMatch(c ->
                Character.isSpaceChar(c) || Character.isWhitespace(c) || Character.isISOControl(c) || Character.getType(c)==Character.SURROGATE))
            throw new IllegalArgumentException("请检查 WeLink 群标识");
        return digest(tenant,"group",groupId);
    }

    private String manager(String tenant, String projectId) {
        if (!policy.chatEnabled(tenant)) throw TeamDirectory.denied();
        var scope = directory.scope(tenant);
        if (!scope.managedProjects().contains(projectId)) throw TeamDirectory.denied();
        return scope.actor();
    }

    private static void confirmed(JsonNode body, Set<String> fields, String flag) {
        if (!body.isObject() || !body.propertyNames().equals(fields) || !body.get(flag).isBoolean()
                || !body.get(flag).booleanValue()
                || fields.stream().anyMatch(f -> !f.equals(flag) && !body.get(f).isString()))
            throw new IllegalArgumentException("请核对绑定信息和权限后确认");
    }

    @GetMapping(GROUPS)
    @Transactional(readOnly=true)
    public ResponseEntity<Groups> list(@PathVariable String tenant, @PathVariable String projectId) {
        manager(tenant,projectId);
        return reply(new Groups(db.query("""
                select id,label from team_chat_group where tenant_id=? and project_id=? order by linked_at,id
                """,(r,i) -> new Group(r.getString(1),r.getString(2)),tenant,projectId)));
    }

    @PostMapping(GROUPS)
    @Transactional
    public ResponseEntity<Code> issue(@PathVariable String tenant, @PathVariable String projectId,
                                      @RequestBody JsonNode body) {
        confirmed(body,Set.of("label","requestId","confirmed"),"confirmed");
        String label = TaskRules.required(body.get("label").stringValue(),80,"群别名");
        if (label.codePoints().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("请检查群别名");
        String request = body.get("requestId").stringValue();
        String replay = events.begin(tenant,request,new Issue(projectId,label));
        String user = manager(tenant,projectId);
        String employee = policy.employeeId(tenant,user);
        if (replay != null) throw new IllegalStateException("配对码仅显示一次，请重新申请");
        if (!db.queryForList("""
                select 1 from team_chat_group where tenant_id=? and project_id=? and label=?
                union all
                select 1 from team_chat_pair where tenant_id=? and project_id=? and label=? and username<>? and expires_at>?
                """,tenant,projectId,label,tenant,projectId,label,user,Timestamp.from(Instant.now())).isEmpty())
            throw new IllegalStateException("该群备注已在使用，请换一个名称");
        byte[] nonce = new byte[24];
        random.nextBytes(nonce);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
        Instant expiry = Instant.now().plusSeconds(600).truncatedTo(ChronoUnit.MILLIS);
        db.update("delete from team_chat_pair where tenant_id=? and project_id=? and username=?",tenant,projectId,user);
        db.update("""
                insert into team_chat_pair(tenant_id,project_id,username,employee_id,label,code_hash,expires_at)
                values(?,?,?,?,?,?,?)
                """,tenant,projectId,user,employee,label,digest(tenant,"code",code),Timestamp.from(expiry));
        events.emit(tenant,request,"chat_group",projectId,"ISSUE_CODE",Map.of(),List.of());
        return reply(new Code(code,expiry));
    }

    @PostMapping("/internal/teamops/{tenant}/welink/pair")
    @Transactional
    public ResponseEntity<Project> pair(@PathVariable String tenant, @RequestBody JsonNode body,
                                         @RequestHeader(value="Authorization",required=false) String auth) {
        policy.authorize(tenant,"welink",auth);
        if (!policy.chatEnabled(tenant)) throw TeamDirectory.denied();
        confirmed(body,Set.of("code","employeeId","groupId","verifiedAdmin"),"verifiedAdmin");
        String code = body.get("code").stringValue();
        if (!code.matches("[a-zA-Z0-9_-]{32}")) throw new IllegalArgumentException("请检查配对码格式");
        String groupHash = groupHash(tenant,body.get("groupId").stringValue());
        String codeHash = digest(tenant,"code",code);
        String employee = body.get("employeeId").stringValue();
        String user = policy.username(tenant,employee);
        try (var ignored = ActorContext.bind(user)) {
            String request = "welink-pair:" + UUID.randomUUID();
            // The tenant lock serializes redemption, permission changes, unlink and encrypted delivery.
            events.begin(tenant,request,List.of(codeHash,groupHash));
            var pending = db.query("""
                    select project_id,label from team_chat_pair
                    where tenant_id=? and code_hash=? and username=? and employee_id=? and expires_at>?
                    """,(r,i) -> new Issue(r.getString(1),r.getString(2)),tenant,codeHash,user,employee,
                    Timestamp.from(Instant.now())).stream().findFirst().orElseThrow(TeamDirectory::denied);
            manager(tenant,pending.projectId);
            if (!db.queryForList("select 1 from team_chat_group where tenant_id=? and group_hash=?",tenant,groupHash).isEmpty())
                throw new IllegalStateException("该群已绑定，请先核对原关联");
            if (db.update("delete from team_chat_pair where tenant_id=? and code_hash=? and expires_at>?",
                    tenant,codeHash,Timestamp.from(Instant.now())) != 1) throw TeamDirectory.denied();
            String id = UUID.randomUUID().toString();
            db.update("""
                    insert into team_chat_group(id,tenant_id,project_id,label,group_hash,linked_by,linked_at)
                    values(?,?,?,?,?,?,?)
                    """,id,tenant,pending.projectId,pending.label,groupHash,user,Timestamp.from(Instant.now()));
            events.emit(tenant,request,"chat_group",id,"PAIR",Map.of("projectId",pending.projectId),List.of());
            return reply(new Project(pending.projectId));
        }
    }

    @PostMapping(GROUPS + "/{id}/unlink")
    @Transactional
    public ResponseEntity<Groups> unlink(@PathVariable String tenant, @PathVariable String projectId,
                                         @PathVariable String id, @RequestBody JsonNode body) {
        confirmed(body,Set.of("requestId","confirmed"),"confirmed");
        String request = body.get("requestId").stringValue();
        String replay = events.begin(tenant,request,new Unlink(projectId,id));
        manager(tenant,projectId);
        if (replay == null) {
            if (db.update("delete from team_chat_group where tenant_id=? and project_id=? and id=?",tenant,projectId,id)!=1)
                throw TeamDirectory.denied();
            events.emit(tenant,request,"chat_group",id,"UNLINK",Map.of("projectId",projectId),List.of());
        }
        return list(tenant,projectId);
    }

    Binding resolve(String tenant, String user, String groupId) {
        var binding = db.query("select id,project_id from team_chat_group where tenant_id=? and group_hash=?",
                (r,i) -> new Binding(r.getString(1),r.getString(2)),tenant,groupHash(tenant,groupId))
                .stream().findFirst().orElseThrow(TeamDirectory::denied);
        try (var ignored = ActorContext.bind(user)) {
            if (!directory.scope(tenant).inProject(binding.projectId)) throw TeamDirectory.denied();
        }
        return binding;
    }

    String readableProject(String tenant, String bindingId) {
        var scope = directory.scope(tenant);
        return db.queryForList("select project_id from team_chat_group where tenant_id=? and id=?",
                String.class,tenant,bindingId).stream().filter(scope::inProject).findFirst().orElse(null);
    }
}
