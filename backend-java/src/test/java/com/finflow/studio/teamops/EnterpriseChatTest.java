package com.finflow.studio.teamops;

import com.finflow.studio.auth.*;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.*;
import javax.crypto.spec.*;
import java.io.IOException;
import java.nio.file.Files;
import java.security.*;
import java.security.spec.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:enterprise-chat;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.storage.root=./target/enterprise-chat-storage",
        "finflow.teamops.scan-start-ms=3600000"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EnterpriseChatTest extends TeamDatabaseTest {
    private static final String PERSONAL = "/api/teamops/chat/chat-transfer";
    private static final String PROVIDER = "/internal/teamops/chat/welink/";
    private static final String TOKEN = token(), OTHER = token(), DISABLED = token(), WETASK = token();
    private static final OAEPParameterSpec OAEP = new OAEPParameterSpec(
            "SHA-256","MGF1",MGF1ParameterSpec.SHA256,PSource.PSpecified.DEFAULT);
    private static String token() { return UUID.randomUUID().toString(); }

    @DynamicPropertySource
    static void policy(DynamicPropertyRegistry registry) throws IOException {
        var file = Files.createTempFile("team-chat-test-", ".json");
        file.toFile().deleteOnExit();
        Files.writeString(file,"""
                {"tenants":{"chat":{"welinkToken":"%s","wetaskToken":"%s","chatEnabled":true,
                 "people":{"default":{"employeeId":"E1"},"owner":{"employeeId":"E2"}}},
                 "other":{"welinkToken":"%s","chatEnabled":true,"people":{"owner":{"employeeId":"E2"}}},
                 "off":{"welinkToken":"%s","people":{"owner":{"employeeId":"E2"}}}}}
                """.formatted(TOKEN,WETASK,OTHER,DISABLED));
        registry.add("finflow.teamops.connectors",file::toString);
    }

    @Autowired MockMvc mvc;
    @Autowired SessionTokenService tokens;
    @Autowired FixedAccountService accounts;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired EnterpriseChat relay;
    private KeyPair receiver;

    @BeforeAll void seed() {
        try (var ignored = ActorContext.bind("default")) {
            for (String name : List.of("owner","unmapped")) accounts.accept(accounts.invite(name,false).token(),token());
            for (String tenant : List.of("chat","other","off")) {
                db.update("""
                        insert into team_tenant(id,name,created_by,created_at,bootstrap_request)
                        values(?,?,'default',current_timestamp,?)
                        """,tenant,tenant,token());
                for (String name : List.of("default","owner","unmapped")) {
                    db.update("""
                            insert into team_member(tenant_id,username,display_name,role,position_name,enabled,version)
                            values(?,?,?,?,'',true,1)
                            """,tenant,name,name,name.equals("default") ? "ADMIN" : "MEMBER");
                }
            }
        }
    }

    @BeforeEach void keyPair() throws Exception {
        var rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(2048);
        receiver = rsa.generateKeyPair();
    }

    private Cookie login(String user) { return new Cookie(AuthController.COOKIE_NAME,tokens.issue(user)); }
    private MockHttpServletRequestBuilder send(String path, Object data) {
        return post(path).contentType("application/json").content(json.writeValueAsBytes(data));
    }

    private JsonNode check(MockHttpServletRequestBuilder request,int status) throws Exception {
        var response = mvc.perform(request).andExpect(status().is(status)).andReturn().getResponse();
        if (status == 200) assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        return json.readTree(response.getContentAsByteArray());
    }

    private String start() throws Exception {
        var before = Instant.now().minusSeconds(1);
        var reply = check(send(PERSONAL,Map.of("publicKey",receiver.getPublic().getEncoded())).cookie(login("owner")),200);
        assertThat(Instant.parse(reply.get("expiresAt").stringValue())).isBetween(before.plusSeconds(300),Instant.now().plusSeconds(300));
        return reply.get("id").stringValue();
    }

    private JsonNode read(String id, String user) throws Exception {
        return check(get(PERSONAL+"/"+id).cookie(login(user)),200);
    }

    private void close(String id, String user) throws Exception {
        check(send(PERSONAL+"/"+id+"/close",Map.of()).cookie(login(user)),200);
    }

    private MockHttpServletRequestBuilder key(String employee) {
        return get(PROVIDER+"chat-key").param("employeeId",employee).header("Authorization","Bearer "+TOKEN);
    }

    private MockHttpServletRequestBuilder deliver(Map<String,Object> envelope) {
        return send(PROVIDER+"chat-transfer",envelope).header("Authorization","Bearer "+TOKEN);
    }

    private Map<String,Object> encrypt(String id, String text) throws Exception {
        var result = check(key("E2"),200);
        assertThat(result.get("id").stringValue()).isEqualTo(id);
        var pub = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(bytes(result,"publicKey")));
        var generator = KeyGenerator.getInstance("AES");
        generator.init(256);
        var secret = generator.generateKey();
        var aes = Cipher.getInstance("AES/GCM/NoPadding");
        var iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        aes.init(Cipher.ENCRYPT_MODE,secret,new GCMParameterSpec(128,iv));
        aes.updateAAD(id.getBytes(UTF_8));
        var rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
        rsa.init(Cipher.ENCRYPT_MODE,pub,OAEP);
        return new HashMap<>(Map.of("id",id,"employeeId","E2","explicitShare",true,"iv",iv,
                "wrappedKey",rsa.doFinal(secret.getEncoded()),"ciphertext",aes.doFinal(text.getBytes(UTF_8))));
    }

    private static byte[] bytes(JsonNode result, String field) {
        return Base64.getDecoder().decode(result.get(field).stringValue());
    }

    private String decrypt(String id, JsonNode result) throws Exception {
        var rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
        rsa.init(Cipher.DECRYPT_MODE,receiver.getPrivate(),OAEP);
        var secret = new SecretKeySpec(rsa.doFinal(bytes(result,"wrappedKey")),"AES");
        var aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.DECRYPT_MODE,secret,new GCMParameterSpec(128,bytes(result,"iv")));
        aes.updateAAD(id.getBytes(UTF_8));
        return new String(aes.doFinal(bytes(result,"ciphertext")),UTF_8);
    }

    @Test void onlyPersonalBrowserReceivesCiphertextWithAuthenticatedTransferId() throws Exception {
        var id = start();
        assertThat(read(id,"owner").get("state").stringValue()).isEqualTo("WAITING");
        var previous = db.queryForObject("select count(*) from team_event where tenant_id='chat'",Integer.class);
        var snippet = "仅本人可读的进展片段";
        var submission = encrypt(id,snippet);
        assertThat(json.writeValueAsString(submission)).doesNotContain(snippet);
        for (int attempt=0; attempt<2; attempt++) {
            var ack = check(deliver(submission),200);
            assertThat(ack.get("state").stringValue()).isEqualTo("READY");
            assertThat(ack.size()).isOne();
        }
        check(key("E2"),409);
        assertThat(read(id,"default").toString()).isEqualTo("{\"state\":\"EXPIRED\"}");
        close(id,"default");
        var result = read(id,"owner");
        assertThat(result.get("state").stringValue()).isEqualTo("READY");
        assertThat(result.toString()).doesNotContain(snippet);
        assertThat(decrypt(id,result)).isEqualTo(snippet);
        assertThatThrownBy(() -> decrypt(token(),result)).isInstanceOf(AEADBadTagException.class);
        assertThat(db.queryForObject("select ciphertext from team_chat_transfer where transfer_id=?",byte[].class,id))
                .isEqualTo(bytes(result,"ciphertext"));
        assertThat(db.queryForObject("select count(*) from team_event where tenant_id='chat'",Integer.class)).isEqualTo(previous);
        close(id,"owner");
        assertThat(db.queryForObject("select count(*) from team_chat_transfer where transfer_id=?",Integer.class,id)).isZero();
        check(deliver(submission),409);
    }

    @Test void disabledUnmappedCrossTenantWrongProviderAndCookieOnlyCallsCannotRelay() throws Exception {
        var id = start();
        var request = Map.of("publicKey",receiver.getPublic().getEncoded());
        check(send(PERSONAL,request).cookie(login("unmapped")),403);
        check(send("/api/teamops/off/chat-transfer",request).cookie(login("owner")),403);
        check(get("/internal/teamops/off/welink/chat-key").param("employeeId","E2")
                .header("Authorization","Bearer "+DISABLED),403);
        check(get(PROVIDER+"chat-key").param("employeeId","E2").cookie(login("owner")),403);
        check(get(PERSONAL+"/"+id).header("Authorization","Bearer "+TOKEN),401);
        var other = check(get("/api/teamops/other/chat-transfer/"+id).cookie(login("owner")),200);
        assertThat(other.get("state").stringValue()).isEqualTo("EXPIRED");
        var input = encrypt(id,"更新");
        for (String credential : List.of(OTHER,WETASK))
            check(send(PROVIDER+"chat-transfer",input).header("Authorization","Bearer "+credential),403);
        check(send("/internal/teamops/other/welink/chat-transfer",input).header("Authorization","Bearer "+OTHER),409);
        input.put("employeeId","E1");
        check(deliver(input),409);
        input.put("employeeId","E2");
        try {
            db.update("update team_member set enabled=false where tenant_id='chat' and username='owner'");
            check(key("E2"),403);
            check(deliver(input),403);
            check(get(PERSONAL+"/"+id).cookie(login("owner")),403);
        } finally {
            db.update("update team_member set enabled=true where tenant_id='chat' and username='owner'");
        }
    }

    @Test void rejectsExtraFieldsBadPublicKeysMissingConsentAndMalformedEnvelope() throws Exception {
        var wrong = KeyPairGenerator.getInstance("RSA");
        wrong.initialize(1024);
        for (byte[] key : List.of(receiver.getPrivate().getEncoded(),wrong.generateKeyPair().getPublic().getEncoded(),
                new byte[]{1,2,3}))
            check(send(PERSONAL,Map.of("publicKey",key)).cookie(login("owner")),400);
        var id = start();
        var input = encrypt(id,"x".repeat(8192));
        Map<String,Object> invalid = Map.of("recipient","default","plaintext","refuse","explicitShare","true",
                "iv",new byte[11],"wrappedKey",new byte[255],"ciphertext",new byte[8209],"id","wrong");
        for (var field : invalid.entrySet()) {
            var malformed = new HashMap<>(input);
            malformed.put(field.getKey(),field.getValue());
            check(deliver(malformed),400);
        }
        var noConsent = new HashMap<>(input);
        noConsent.put("explicitShare",false);
        check(deliver(noConsent),400);
        noConsent.remove("explicitShare");
        check(deliver(noConsent),400);
        var bad = new HashMap<>(input);
        bad.put("ciphertext","not+base64!");
        check(deliver(bad),400);
        bad.put("ciphertext",new byte[16]);
        check(deliver(bad),400);
        assertThat(read(id,"owner").get("state").stringValue()).isEqualTo("WAITING");
        check(deliver(input),200);
        assertThat(decrypt(id,read(id,"owner"))).hasSize(8192);
    }

    @Test void concurrentEnvelopesCannotOverwriteTheFirst() throws Exception {
        String id = start();
        var a = encrypt(id,"甲");
        var b = encrypt(id,"乙");
        Callable<Integer> first = () -> mvc.perform(deliver(a)).andReturn().getResponse().getStatus();
        Callable<Integer> second = () -> mvc.perform(deliver(b)).andReturn().getResponse().getStatus();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var responses = pool.invokeAll(List.of(first,second));
            int one = responses.getFirst().get(), two = responses.getLast().get();
            assertThat(List.of(one,two)).containsExactlyInAnyOrder(200,409);
            assertThat(decrypt(id,read(id,"owner"))).isEqualTo(one == 200 ? "甲" : "乙");
            check(deliver(a),one);
            check(deliver(b),two);
        }
    }

    @Test void latestSlotWinsAndExpiryIsEnforcedBeforeScheduledPurge() throws Exception {
        String old = start();
        var oldMessage = encrypt(old,"上一条");
        check(deliver(oldMessage),200);
        String current = start();
        var latest = encrypt(current,"下一条");
        close(old,"owner");
        assertThat(read(old,"owner").get("state").stringValue()).isEqualTo("EXPIRED");
        check(deliver(oldMessage),409);
        check(deliver(latest),200);
        db.update("update team_chat_transfer set expires_at=? where transfer_id=?",
                Timestamp.from(Instant.now().minusSeconds(1)),current);
        assertThat(read(current,"owner").get("state").stringValue()).isEqualTo("EXPIRED");
        check(key("E2"),409);
        check(deliver(latest),409);
        relay.purge();
        assertThat(db.queryForObject("select count(*) from team_chat_transfer where tenant_id='chat'",Integer.class)).isZero();
    }

    @Test void userCanEraseAnExistingSlotAfterChatIsDisabled() throws Exception {
        String id = token();
        db.update("""
                insert into team_chat_transfer(tenant_id,username,employee_id,transfer_id,public_key,expires_at)
                values('off','owner','E2',?,?,?)
                """,id,receiver.getPublic().getEncoded(),Timestamp.from(Instant.now().plusSeconds(120)));
        check(send("/api/teamops/off/chat-transfer/"+id+"/close",Map.of()).cookie(login("owner")),200);
        assertThat(db.queryForObject("select count(*) from team_chat_transfer where transfer_id=?",Integer.class,id)).isZero();
    }

    private String project(String manager) {
        String id = token();
        db.update("""
                insert into team_project(tenant_id,id,name,owner,goal,status,planned_progress,version)
                values('chat',?,'项目',?,'交付','ACTIVE',0,1)
                """,id,manager);
        member(id,true);
        return id;
    }

    private void member(String project, boolean active) {
        if (active) db.update("insert into team_project_member values('chat',?,'owner')",project);
        else db.update("delete from team_project_member where tenant_id='chat' and project_id=? and username='owner'",project);
    }

    private String path(String project) { return "/api/teamops/chat/projects/"+project+"/chat-groups"; }

    private String issue(String project, String manager, String label) throws Exception {
        var command = Map.of("label",label,"requestId",token(),"confirmed",true);
        Instant before = Instant.now().minusSeconds(1);
        var issued = check(send(path(project),command).cookie(login(manager)),200);
        check(send(path(project),command).cookie(login(manager)),409);
        String code = issued.get("code").stringValue();
        assertThat(code).matches("[a-zA-Z0-9_-]{32}");
        assertThat(Instant.parse(issued.get("expiresAt").stringValue()))
                .isBetween(before.plusSeconds(600),Instant.now().plusSeconds(600));
        assertThat(db.queryForObject("select code_hash from team_chat_pair where tenant_id='chat' and project_id=?",
                String.class,project)).matches("[a-f0-9]{64}").doesNotContain(code);
        return code;
    }

    private MockHttpServletRequestBuilder pair(String code, String employee, String group) {
        return send(PROVIDER+"pair",Map.of("code",code,"employeeId",employee,"groupId",group,"verifiedAdmin",true))
                .header("Authorization","Bearer "+TOKEN);
    }

    private String bind(String project, String group) throws Exception {
        String code = issue(project,"default","项目周会");
        assertThat(check(pair(code,"E1",group),200).get("projectId").stringValue()).isEqualTo(project);
        var list = check(get(path(project)).cookie(login("default")),200);
        var row = list.get("items").get(0);
        assertThat(row.get("label").stringValue()).isEqualTo("项目周会");
        assertThat(row.propertyNames()).containsExactlyInAnyOrder("label","id");
        assertThat(list.toString()).doesNotContain(group,code);
        return row.get("id").stringValue();
    }

    @Test void pairingIsTenantScopedExclusiveAndRequiresTheSameVerifiedManager() throws Exception {
        String project = project("default"), otherProject = project("default"), group = token();
        var issue = Map.of("label","群备注","requestId",token(),"confirmed",true);
        check(get(path(project)).cookie(login("owner")),403);
        check(send(path(project),issue).cookie(login("owner")),403);
        check(send(path(project),Map.of("label","群备注","requestId",token(),"confirmed",false))
                .cookie(login("default")),400);
        String old = issue(project,"default","第一次");
        String code = issue(project,"default","第二次");
        check(pair(old,"E1",group),403);
        check(pair(code,"E2",group),403);
        check(pair(code,"E1","bad group"),400);
        var body = new HashMap<String,Object>(Map.of("code",code,"employeeId","E1","groupId",group,"verifiedAdmin",true));
        check(send(PROVIDER+"pair",body).cookie(login("default")),403);
        for (var token : List.of(WETASK,OTHER)) check(send(PROVIDER+"pair",body).header("Authorization","Bearer "+token),403);
        body.put("verifiedAdmin",false);
        check(send(PROVIDER+"pair",body).header("Authorization","Bearer "+TOKEN),400);
        assertThat(check(pair(code,"E1",group),200).get("projectId").stringValue()).isEqualTo(project);
        check(pair(code,"E1",token()),403);
        check(send(path(project),Map.of("label","第二次","requestId",token(),"confirmed",true))
                .cookie(login("default")),409);
        check(pair(issue(otherProject,"default","另一个项目"),"E1",group),409);
        assertThat(db.queryForObject("select group_hash from team_chat_group where tenant_id='chat' and project_id=?",
                String.class,project)).matches("[a-f0-9]{64}").doesNotContain(group);
        assertThat(db.queryForList("select details from team_event where tenant_id='chat' and kind='chat_group'",
                String.class)).allMatch(value -> !value.contains(group) && !value.contains(code));
    }

    @Test void permissionChangesAndExpiryPreventRedemption() throws Exception {
        String project = project("owner");
        String code = issue(project,"owner","计划沟通");
        db.update("update team_project set owner='default' where tenant_id='chat' and id=?",project);
        check(pair(code,"E2",token()),403);
        db.update("update team_chat_pair set expires_at=? where tenant_id='chat' and project_id=?",
                Timestamp.from(Instant.now().minusSeconds(1)),project);
        db.update("update team_project set owner='owner' where tenant_id='chat' and id=?",project);
        check(pair(code,"E2",token()),403);
        relay.purge();
        assertThat(db.queryForObject("select count(*) from team_chat_pair where tenant_id='chat' and project_id=?",
                Integer.class,project)).isZero();
    }

    @Test void concurrentRedemptionOnlyBindsOneGroup() throws Exception {
        String project = project("default");
        String code = issue(project,"default","单次配对");
        Callable<Integer> redeem = () -> mvc.perform(pair(code,"E1",token())).andReturn().getResponse().getStatus();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var replies = pool.invokeAll(List.of(redeem,redeem));
            assertThat(List.of(replies.getFirst().get(),replies.getLast().get())).containsExactlyInAnyOrder(200,403);
        }
        assertThat(check(get(path(project)).cookie(login("default")),200).get("items").size()).isOne();
    }

    @Test void groupSharingRechecksMembershipAtDeliveryAndReadAndUnlinkClearsPendingCiphertext() throws Exception {
        String project = project("default"), other = project("default"), group = token();
        String binding = bind(project,group);
        String id = start();
        var input = encrypt(id,"核对本周交付");
        input.put("groupId",token());
        check(deliver(input),403);
        input.put("groupId",group);
        member(project,false);
        check(deliver(input),403);
        member(project,true);
        assertThat(check(deliver(input),200).get("projectId").stringValue()).isEqualTo(project);
        check(deliver(input),200);
        input.remove("groupId");
        check(deliver(input),409);
        var received = read(id,"owner");
        assertThat(received.get("projectId").stringValue()).isEqualTo(project);
        assertThat(decrypt(id,received)).isEqualTo("核对本周交付");
        member(project,false);
        assertThat(read(id,"owner").toString()).isEqualTo("{\"state\":\"EXPIRED\"}");
        member(project,true);
        String unlink = "/"+binding+"/unlink";
        var request = Map.of("requestId",token(),"confirmed",true);
        check(send(path(project)+unlink,request).cookie(login("owner")),403);
        check(send(path(other)+unlink,request).cookie(login("default")),403);
        for (int i=0; i<2; i++)
            assertThat(check(send(path(project)+unlink,request).cookie(login("default")),200).get("items").size()).isZero();
        assertThat(db.queryForObject("select count(*) from team_chat_transfer where transfer_id=?",Integer.class,id)).isZero();
        bind(other,group);
        assertThat(read(id,"owner").get("state").stringValue()).isEqualTo("EXPIRED");
    }
}
