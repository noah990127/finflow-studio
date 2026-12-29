package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;

import static com.finflow.studio.teamops.TeamDevices.uuid;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:agent-integrations;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.default-username=host","finflow.auth.default-password=connection-test-password",
        "finflow.teamops.scan-start-ms=3600000","finflow.storage.root=./target/agent-integrations"})
class AgentConnectionsTest extends TeamDatabaseTest {
    private static final String SECRET=uuid(), ORG="north";
    @Autowired TeamAgent agent;
    @Autowired AgentConnections connections;
    @Autowired AgentExchange exchange;
    @Autowired WeTaskInbox inbox;
    @Autowired JdbcTemplate db;
    private ActorContext.Scope login;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        var path=Files.createTempFile("agent-connections",".json");
        path.toFile().deleteOnExit();
        Files.writeString(path,"""
                {"tenants":{"north":{"wetaskToken":"%s","outlookToken":"%s","wetaskWorkspace":true,
                "people":{"host":{"employeeId":"001","email":"host@example.org"}}}}}
                """.formatted(SECRET,uuid()));
        registry.add("finflow.teamops.connectors",path::toString);
    }

    @BeforeEach void init() {
        login=ActorContext.bind("host");
        if (!db.queryForList("select id from team_tenant where id=?",ORG).isEmpty()) return;
        db.update("insert into team_tenant(id,name,created_by,created_at,bootstrap_request) values(?,?,?,current_timestamp,?)",
                ORG,"测试","host",uuid());
        db.update("""
                insert into team_member(tenant_id,username,display_name,role,position_name,enabled,version)
                values(?,'host','员工','MEMBER','',true,1)
                """,ORG);
    }
    @AfterEach void close() {
        login.close();
        db.update("delete from team_agent_consent where tenant_id=?",ORG);
        db.update("delete from team_agent_policy where tenant_id=?",ORG);
        db.update("delete from team_agent_exchange where tenant_id=?",ORG);
    }

    TeamAgent.Turn turn(String... choices) {
        return agent.new Turn(ORG,new TeamAgent.Request("核对采购",List.of(),"","","",true,true,null,List.of(choices)));
    }

    AgentPermissions.View save(AgentPermissions.View old,String mode,String... selected) {
        return connections.change(ORG,new AgentPermissions.Change(true,old.revision(),mode,List.of(selected),old.catalog()));
    }

    @Test void savedScopeIsACeilingAndRevokeInvalidatesTurnsAndCardsEvenAfterRegrant() {
        var first=connections.permissions(ORG);
        assertThat(first.remembered()).isFalse();
        var before=turn();
        var saved=save(first,"REMEMBER","outlook");
        assertThat(saved.remembered()).isTrue();
        assertThat(connections.permissions(ORG).active()).containsExactly("outlook");
        assertThatThrownBy(()->before.answer("旧的模型结果")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->save(first,"REMEMBER","wetask")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->turn("wetask")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->connections.scope(ORG,List.of("wetask"),saved.revision())).isInstanceOf(AccessDeniedException.class);
        var scope=connections.scope(ORG,saved.active(),saved.revision());
        var proposal=connections.invoke(ORG,new AgentConnections.State(scope,List.of(),List.of(),""),
                "workspace.prepare",Map.of("action","SEND_MAIL","subject","核对","text","请核对"));
        var card=connections.publish(ORG,proposal.state()).getFirst();
        var ongoing=agent.new Turn(ORG,new TeamAgent.Request("查邮件",List.of(),"","","",true,true,null,
                saved.active(),null,saved.revision()));
        String run="team-"+uuid(), token=uuid();
        ongoing.register(run,token);
        exchange.enqueue(ORG,"host","outlook","SEARCH",new AgentExchange.Payload("采购",null,null,0,null,null,null,null));
        var revoked=save(saved,"REVOKE");
        assertThat(revoked.remembered()).isFalse();
        assertThat(exchange.claim(ORG,"outlook",Map.of())).isEmpty();
        assertThatThrownBy(()->agent.call(run,token,Map.of("tool","workspace.search","arguments",
                Map.of("source","MAIL","input","采购")))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->ongoing.answer("旧回答")).isInstanceOf(AccessDeniedException.class);
        var restored=save(revoked,"REMEMBER","outlook");
        assertThat(restored.revision()).isNotEqualTo(saved.revision());
        assertThatThrownBy(()->connections.confirm(ORG,card.id(),
                new AgentConnections.Approval(true,"qa@example.org","核对","正文",null))).isInstanceOf(AccessDeniedException.class);
        assertThat(exchange.claim(ORG,"outlook",Map.of())).isEmpty();
    }

    @Test void rememberModelOnlyAndResetOnMembershipChange() {
        var first=connections.permissions(ORG);
        assertThatThrownBy(()->connections.change(ORG,new AgentPermissions.Change(false,first.revision(),"REMEMBER",
                List.of("wetask"),first.catalog()))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->save(first,"REMEMBER","device/stale/1")).isInstanceOf(AccessDeniedException.class);
        var saved=save(first,"REMEMBER");
        assertThat(saved.remembered()).isTrue();
        assertThat(saved.active()).isEmpty();
        assertThatThrownBy(()->connections.scope(ORG,List.of("notes"),saved.revision())).isInstanceOf(AccessDeniedException.class);
        var scope=connections.scope(ORG,List.of(),saved.revision());
        connections.verify(ORG,scope);
        db.update("update team_member set version=version+1 where tenant_id=?",ORG);
        assertThat(connections.permissions(ORG).remembered()).isFalse();
        assertThatThrownBy(()->connections.verify(ORG,scope)).isInstanceOf(AccessDeniedException.class);
    }

    @Test void policyChangesCannotExpandSavedSourcesAndOfflineGrantsCanBeRemoved() {
        db.update("""
                insert into team_agent_policy(tenant_id,agent,enabled,daily_limit,version)
                values(?,'project.list_mine',false,10,1)
                """,ORG);
        var saved=save(connections.permissions(ORG),"REMEMBER","wetask","notes");
        assertThat(saved.active()).containsExactly("wetask","notes");
        db.update("update team_agent_policy set enabled=true where tenant_id=?",ORG);
        var expanded=connections.permissions(ORG);
        assertThat(expanded.active()).containsExactly("notes");
        assertThat(expanded.changed()).containsExactly("wetask");
        assertThatThrownBy(()->connections.scope(ORG,saved.active(),saved.revision())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->save(saved,"REMEMBER","wetask")).isInstanceOf(AccessDeniedException.class);
        db.update("update team_agent_policy set agent='assistant.connections',enabled=false where tenant_id=?",ORG);
        var paused=connections.permissions(ORG);
        assertThat(paused.active()).isEmpty();
        assertThat(paused.inactive()).containsExactly("wetask","notes");
        save(paused,"REMEMBER","notes");
        db.update("update team_agent_policy set enabled=true where tenant_id=?",ORG);
        assertThat(connections.permissions(ORG).active()).containsExactly("notes");
        assertThat(connections.permissions(ORG).changed()).isEmpty();
    }

    @Test void lookupAloneDoesNotAuthorizeAChatAndTemporarySelectionsAreBoundToOneTurnSeries() {
        var first=connections.permissions(ORG);
        assertThatThrownBy(()->connections.requireChatConsent(ORG,null)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->connections.requireChatConsent(ORG,first.revision())).isInstanceOf(AccessDeniedException.class);
        var once=save(first,"ONCE","outlook");
        assertThat(once.remembered()).isFalse();
        assertThat(connections.permissions(ORG)).isEqualTo(first);
        connections.requireChatConsent(ORG,once.revision());
        var scope=connections.scope(ORG,once.active(),once.revision());
        assertThat(scope.sources()).containsExactly("MAIL");
        assertThatThrownBy(()->connections.scope(ORG,List.of("notes"),once.revision())).isInstanceOf(AccessDeniedException.class);
        var other=save(first,"ONCE","notes");
        connections.release(ORG,Map.of("revision",once.revision()));
        assertThatThrownBy(()->connections.verify(ORG,scope)).isInstanceOf(AccessDeniedException.class);
        connections.requireChatConsent(ORG,other.revision());
        var expired=save(first,"ONCE");
        db.update("update team_agent_context set expires_at=current_timestamp where run_id=?",expired.revision());
        assertThatThrownBy(()->connections.requireChatConsent(ORG,expired.revision())).isInstanceOf(AccessDeniedException.class);
        var revoke=save(first,"REVOKE");
        assertThatThrownBy(()->connections.requireChatConsent(ORG,other.revision())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->connections.requireChatConsent(ORG,revoke.revision())).isInstanceOf(AccessDeniedException.class);
        var saved=save(revoke,"REMEMBER","notes");
        connections.requireChatConsent(ORG,saved.revision());
        assertThatThrownBy(()->save(saved,"ONCE","outlook")).isInstanceOf(AccessDeniedException.class);
    }

    @Test void simultaneousEditsCanOnlySaveOnce() throws Exception {
        var initial=connections.permissions(ORG);
        try (var pool=Executors.newFixedThreadPool(2)) {
            Callable<Boolean> act=()->{
                try (var ignored=ActorContext.bind("host")) {
                    save(initial,"REMEMBER","notes");
                    return true;
                } catch (AccessDeniedException stale) { return false; }
            };
            var results=pool.invokeAll(List.of(act,act));
            assertThat(List.of(results.get(0).get(),results.get(1).get())).containsExactlyInAnyOrder(true,false);
        }
    }

    @Test void explicitGrantAndScopedGatewayAreRequired() {
        var empty=turn();
        assertThat(empty.catalog()).noneMatch(t->t.get("id").toString().startsWith("workspace."));
        String id="team-"+uuid(), token=uuid();
        empty.register(id,token);
        var request=Map.<String,Object>of("tool","workspace.search","arguments",Map.of("source","MAIL","input","采购"));
        assertThatThrownBy(()->agent.call(id,token,request)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->turn("device/unowned/1")).isInstanceOf(AccessDeniedException.class);
        var privateTurn=turn("wetask");
        String run="team-"+uuid();
        privateTurn.register(run,token);
        assertThat(agent.call(run,token,request).get("output").toString()).contains("未取得新资料");
        assertThat(db.queryForList("select id from team_agent_exchange where tenant_id=?",ORG)).isEmpty();
        assertThatThrownBy(()->agent.call(run,uuid(),request)).isInstanceOf(AccessDeniedException.class);
        db.update("update team_member set version=version+1 where tenant_id=?",ORG);
        assertThatThrownBy(()->agent.call(run,token,request)).isInstanceOf(AccessDeniedException.class);
    }

    @Test void concurrentConfirmationClaimsOnceAndLeaseLossIsNotRetried() throws Exception {
        var scope=connections.scope(ORG,List.of("outlook"));
        var state=new AgentConnections.State(scope,List.of(),List.of(),"");
        assertThatThrownBy(()->connections.invoke(ORG,state,"workspace.prepare",Map.of(
                "action","SEND_MAIL","recipient","other@example.org","confirmed",true))).isInstanceOf(AccessDeniedException.class);
        var plan=connections.invoke(ORG,state,"workspace.prepare",Map.of(
                "action","SEND_MAIL","subject","核对","text","请核对"));
        var card=connections.publish(ORG,plan.state()).getFirst();
        assertThat(exchange.claim(ORG,"outlook",Map.of())).isEmpty();
        var approval=new AgentConnections.Approval(true,"qa@example.org","核对","最终正文",null);
        try (var pool=Executors.newFixedThreadPool(2)) {
            Callable<String> act=()->{
                try (var ignored=ActorContext.bind("host")) {
                    return connections.confirm(ORG,card.id(),approval).state();
                }
            };
            for (var response:pool.invokeAll(List.of(act,act))) assertThat(response.get()).isEqualTo("QUEUED");
        }
        assertThat(exchange.claim(ORG,"wetask",Map.of())).isEmpty();
        var mail=exchange.claim(ORG,"outlook",Map.of());
        assertThat(((AgentExchange.Payload)mail.get("payload")).text()).isEqualTo("最终正文");
        assertThat(exchange.claim(ORG,"outlook",Map.of())).isEmpty();
        var fake=new AgentExchange.Receipt((String)mail.get("lease"),"SENT","other",null,"id");
        assertThatThrownBy(()->exchange.receipt(ORG,"outlook",fake)).isInstanceOf(AccessDeniedException.class);
        db.update("update team_agent_exchange set deadline=current_timestamp-interval '1' minute where tenant_id=?",ORG);
        assertThat(connections.status(ORG,card.id()).state()).isEqualTo("UNCERTAIN");
        assertThat(connections.confirm(ORG,card.id(),approval).state()).isEqualTo("UNCERTAIN");
        assertThat(exchange.claim(ORG,"outlook",Map.of())).isEmpty();
    }

    @Test void verifiedReceiptCannotBeReplacedByClaimedSuccessOrAChangedGrant() {
        var scope=connections.scope(ORG,List.of("outlook"));
        var state=new AgentConnections.State(scope,List.of(),List.of(),"");
        var prepared=connections.invoke(ORG,state,"workspace.prepare",
                Map.of("action","SEND_MAIL","subject","采购","text","请查收","after","CONTINUE"));
        var card=connections.publish(ORG,prepared.state()).getFirst();
        assertThat(card.resume()).isTrue();
        assertThatThrownBy(()->connections.verified(ORG,scope,List.of(card.id()))).isInstanceOf(AccessDeniedException.class);
        connections.confirm(ORG,card.id(),new AgentConnections.Approval(true,"qa@example.org","采购","核对",null));
        var lease=(String)exchange.claim(ORG,"outlook",Map.of()).get("lease");
        assertThatThrownBy(()->connections.verified(ORG,scope,List.of(card.id()))).isInstanceOf(AccessDeniedException.class);
        exchange.receipt(ORG,"outlook",new AgentExchange.Receipt(lease,"SENT","001",null,"private-message-id"));
        assertThat(connections.verified(ORG,scope,List.of(card.id())).toString())
                .contains("SEND_MAIL","已成功").doesNotContain("qa@example.org","private-message-id");
        assertThatThrownBy(()->connections.verified(ORG,AgentConnections.Scope.NONE,List.of(card.id())))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test void unrelatedProjectNeedsCurrentImmutableEvidence() {
        inbox.inbox(Map.of());
        String auth="Bearer "+SECRET;
        var read=(WeTaskInbox.Claim)inbox.claim(ORG,auth);
        inbox.receipt(ORG,auth,new WeTaskInbox.Receipt(read.leaseId(),"READY","001",1,List.of(
                new WeTaskInbox.Todo("external-9","OTHER","001","外部项目","采购核对","进行中","",0,null,7L,
                        "核对 a@example.org",List.of("PROGRESS")))));
        var s=new AgentConnections.State(connections.scope(ORG,List.of("wetask")),List.of(),List.of(),"");
        var found=connections.invoke(ORG,s,"workspace.search",Map.of("source","TODOS","input","采购"));
        assertThat(found.summary()).contains("采购核对").doesNotContain("external-9","a@example.org");
        assertThatThrownBy(()->connections.invoke(ORG,found.state(),"workspace.prepare",Map.of("action","SUBMIT","input","1")))
                .isInstanceOf(AccessDeniedException.class);
        var proposed=connections.invoke(ORG,found.state(),"workspace.prepare",Map.of("action","PROGRESS","input","1","progress",50));
        var card=connections.publish(ORG,proposed.state()).getFirst();
        assertThat(db.queryForList("select id from team_wetask_personal_action where tenant_id=?",ORG)).isEmpty();
        db.update("update team_member set version=version+1 where tenant_id=?",ORG);
        assertThatThrownBy(()->connections.confirm(ORG,card.id(),new AgentConnections.Approval(true,null,null,"进展",60)))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(db.queryForList("select id from team_wetask_personal_action where tenant_id=?",ORG)).isEmpty();
    }
}
