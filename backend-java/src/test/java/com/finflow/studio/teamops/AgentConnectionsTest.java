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
    @Autowired CrewGoalSources crewSources;
    @Autowired AgentExchange exchange;
    @Autowired AgentDeliveries deliveries;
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
        db.update("delete from team_agent_delivery where tenant_id=?",ORG);
    }

    TeamAgent.Turn turn(String... choices) {
        return agent.new Turn(ORG,new TeamAgent.Request("核对采购",List.of(),"","","",true,true,null,List.of(choices)));
    }

    AgentPermissions.View save(AgentPermissions.View old,String mode,String... selected) {
        return connections.change(ORG,new AgentPermissions.Change(true,old.revision(),mode,List.of(selected),old.catalog()));
    }

    @Test void oneOffCrewSearchRequiresCurrentRememberedScopeAndUsesRealReadReceipts() throws Exception {
        var view=save(connections.permissions(ORG),"REMEMBER","wetask","outlook");
        var grant=new CrewGoalSources.Grant(ORG,view.revision(),"采购核对",List.of("wetask","outlook"),true);
        var unselected=new CrewGoalSources.Grant(ORG,view.revision(),"采购核对",List.of("notes"),true);
        assertThatThrownBy(()->crewSources.check(unselected)).isInstanceOf(AccessDeniedException.class);
        var logs=new ArrayList<String>();
        try (var pool=Executors.newSingleThreadExecutor()) {
            var job=pool.submit(()->{
                try (var ignored=ActorContext.bind("host")) {
                    return crewSources.collect(grant,()->{},logs::add);
                }
            });
            for (var provider:List.of("wetask","outlook")) {
                Map<String,Object> request=Map.of();
                for (int i=0; i<200 && request.isEmpty() && !job.isDone(); i++) {
                    Thread.sleep(20);
                    request=exchange.claim(ORG,provider,Map.of());
                }
                if (job.isDone()) job.get();
                assertThat(request).containsEntry("operation","SEARCH").containsEntry("employeeId","001");
                assertThat(((AgentExchange.Payload)request.get("payload")).keyword()).isEqualTo("采购核对");
                List<AgentExchange.Match> matches="wetask".equals(provider)
                        ? List.of(new AgentExchange.Match("project","WT-42",7,"采购核对","已完成 host@example.org",List.of()))
                        : List.of();
                exchange.receipt(ORG,provider,new AgentExchange.Receipt((String)request.get("lease"),"READY","001",matches,null));
            }
            var result=job.get(10,TimeUnit.SECONDS).fields();
            assertThat(result).hasSize(2);
            assertThat(String.join(" ",result.values())).contains("WT-42","版本 7","已完成","无匹配").doesNotContain("host@example.org");
            assertThat(String.join(" ",logs)).doesNotContain("采购核对","WT-42","已完成");
        }
        save(view,"REVOKE");
        assertThatThrownBy(()->crewSources.check(grant)).isInstanceOf(AccessDeniedException.class);
        assertThat(exchange.claim(ORG,"outlook",Map.of())).isEmpty();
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

    @Test void independentChatsRaceAndCancellationCannotUndoAClaim() throws Exception {
        var scope=connections.scope(ORG,List.of("outlook"));
        var plan=connections.invoke(ORG,new AgentConnections.State(scope,List.of(),List.of(),""),"workspace.prepare",
                Map.of("action","SEND_MAIL","subject","核对","text","请核对"));
        var input=new AgentConnections.Approval(true,"qa@example.org","核对","确认内容",null);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var gate=new CyclicBarrier(2);
            var attempts=new ArrayList<Callable<String>>();
            for(int i=0;i<2;i++) {
                var id=connections.publish(ORG,plan.state()).getFirst().id();
                attempts.add(()->{
                    try (var ignored=ActorContext.bind("host")) {
                        gate.await(10,TimeUnit.SECONDS);
                        return connections.confirm(ORG,id,input).state();
                    } catch (IllegalStateException duplicate) {
                        assertThat(duplicate).hasMessageContaining("未重复提交");
                        return "DUPLICATE";
                    }
                });
            }
            var results=pool.invokeAll(attempts);
            assertThat(List.of(results.get(0).get(),results.get(1).get())).containsExactlyInAnyOrder("QUEUED","DUPLICATE");
            var entries=deliveries.list(ORG,"").items();
            assertThat(entries).hasSize(1);
            var cancel=pool.submit(()->{
                try (var ignored=ActorContext.bind("host")) {
                    gate.await(10,TimeUnit.SECONDS);
                    return deliveries.cancel(entries.getFirst().id(),new AgentDeliveries.Cancel(true)).state();
                } catch (IllegalStateException claimed) {
                    assertThat(claimed).hasMessageContaining("无法取消");
                    return "LEASED";
                }
            });
            gate.await(10,TimeUnit.SECONDS);
            var claimed=exchange.claim(ORG,"outlook",Map.of());
            String expected=claimed.isEmpty()?"CANCELLED":"LEASED";
            assertThat(cancel.get(10,TimeUnit.SECONDS)).isEqualTo(expected);
            assertThat(deliveries.list(ORG,"").items().getFirst().state()).isEqualTo(expected);
            assertThat(exchange.claim(ORG,"outlook",Map.of())).isEmpty();
        }
    }

    @Test void privateLedgerSurvivesContextExpiryAndDeduplicatesAcrossCards() {
        var scope=connections.scope(ORG,List.of("outlook"));
        var plan=connections.invoke(ORG,new AgentConnections.State(scope,List.of(),List.of(),""),"workspace.prepare",
                Map.of("action","SEND_MAIL","subject","采购","text","请查收"));
        String first=connections.publish(ORG,plan.state()).getFirst().id();
        String second=connections.publish(ORG,plan.state()).getFirst().id();
        var input=new AgentConnections.Approval(true,"qa@example.org","主题","最终正文",null);
        assertThat(deliveries.list("","").items()).isEmpty();
        connections.confirm(ORG,first,input);
        var entry=deliveries.list(ORG,"").items().getFirst();
        assertThat(entry.cancellable()).isTrue();
        String summary=connections.invoke(ORG,plan.state(),"workspace.search",Map.of("source","RECEIPTS","input","MAIL")).summary();
        assertThat(summary).contains("SEND_MAIL","QUEUED").doesNotContain(first,second,"qa@example.org","主题","采购","最终正文");
        assertThatThrownBy(()->connections.invoke(ORG,plan.state(),"workspace.search",Map.of("source","RECEIPTS","input","WETASK")))
                .isInstanceOf(AccessDeniedException.class);
        var other=new AgentConnections.State(connections.scope(ORG,List.of("wetask")),List.of(),List.of(),"");
        assertThat(connections.invoke(ORG,other,"workspace.search",Map.of("source","RECEIPTS")).summary())
                .doesNotContain("SEND_MAIL");
        assertThat(entry.toString()).doesNotContain("qa@example.org","主题","最终正文","采购");
        assertThatThrownBy(()->connections.confirm(ORG,first,
                new AgentConnections.Approval(true,"other@example.org","主题","最终正文",null)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->connections.confirm(ORG,second,input)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->deliveries.cancel(first,new AgentDeliveries.Cancel(false))).isInstanceOf(AccessDeniedException.class);
        assertThat(deliveries.cancel(first,new AgentDeliveries.Cancel(true)).state()).isEqualTo("CANCELLED");
        assertThat(exchange.claim(ORG,"outlook",Map.of())).isEmpty();
        assertThat(deliveries.cancel(first,new AgentDeliveries.Cancel(true)).state()).isEqualTo("CANCELLED");
        connections.confirm(ORG,second,input);
        String lease=(String)exchange.claim(ORG,"outlook",Map.of()).get("lease");
        assertThatThrownBy(()->deliveries.cancel(second,new AgentDeliveries.Cancel(true))).isInstanceOf(IllegalStateException.class);
        db.update("delete from team_agent_context where run_id in (?,?)",first,second);
        db.update("update team_agent_exchange set deadline=current_timestamp-interval '1' minute where lease=?",lease);
        assertThat(deliveries.list("","").items()).extracting(AgentDeliveries.Item::state)
                .containsExactlyInAnyOrder("CANCELLED","UNCERTAIN");
        var ack=new AgentExchange.Receipt(lease,"SENT","001",null,"mail-ref");
        assertThat(exchange.receipt(ORG,"outlook",ack)).containsEntry("accepted",true);
        assertThat(exchange.receipt(ORG,"outlook",ack)).containsEntry("accepted",true);
        assertThatThrownBy(()->exchange.receipt(ORG,"outlook",new AgentExchange.Receipt(lease,"SENT","001",null,"changed")))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(deliveries.list("","").items()).extracting(AgentDeliveries.Item::state)
                .containsExactlyInAnyOrder("CANCELLED","SENT");
        db.update("update team_member set version=version+1 where tenant_id=?",ORG);
        assertThat(deliveries.list(ORG,"").items()).isEmpty();
    }

    @Test void unknownWriteSurvivesHistoryExpiryButOnlyOriginalLeaseCanSettleIt() {
        var scope=connections.scope(ORG,List.of("outlook"));
        var plan=connections.invoke(ORG,new AgentConnections.State(scope,List.of(),List.of(),""),"workspace.prepare",
                Map.of("action","SEND_MAIL","subject","复核","text","已确认"));
        var card=connections.publish(ORG,plan.state()).getFirst();
        var approved=new AgentConnections.Approval(true,"qa@example.org","复核","已确认",null);
        connections.confirm(ORG,card.id(),approved);
        var lease=(String)exchange.claim(ORG,"outlook",Map.of()).get("lease");
        exchange.receipt(ORG,"outlook",new AgentExchange.Receipt(lease,"UNCERTAIN","001",null,null));
        db.update("update team_agent_delivery set created_at=current_timestamp-interval '2' day where card_id=?",card.id());
        db.update("update team_agent_exchange set created_at=current_timestamp-interval '2' day,deadline=current_timestamp-interval '2' day where lease=?",lease);
        exchange.expire();
        deliveries.expire();
        assertThat(exchange.claim(ORG,"outlook",Map.of())).isEmpty();
        assertThat(deliveries.list(ORG,"").items()).isEmpty();
        var fresh=connections.publish(ORG,plan.state()).getFirst();
        assertThatThrownBy(()->connections.confirm(ORG,fresh.id(),approved)).hasMessageContaining("未重复提交");
        assertThatThrownBy(()->exchange.receipt(ORG,"outlook",new AgentExchange.Receipt(uuid(),"SENT","001",null,"late")))
                .isInstanceOf(AccessDeniedException.class);
        var late=new AgentExchange.Receipt(lease,"SENT","001",null,"late");
        assertThat(exchange.receipt(ORG,"outlook",late)).containsEntry("accepted",true);
        assertThat(exchange.receipt(ORG,"outlook",late)).containsEntry("accepted",true);
        assertThatThrownBy(()->exchange.receipt(ORG,"outlook",new AgentExchange.Receipt(lease,"FAILED","001",null,null)))
                .isInstanceOf(AccessDeniedException.class);
        deliveries.expire();
        assertThat(db.queryForList("select card_id from team_agent_delivery where card_id=?",card.id())).isEmpty();
    }

    @Test void privateLedgerPaginatesTiedTimestampsAndExpires() {
        var plan=new AgentConnections.Plan(new AgentConnections.Ref("SEND_WELINK","","",0,"",List.of()),
                "SEND_WELINK","","",null,false);
        for(int i=0;i<23;i++) deliveries.record(ORG,"review-"+uuid(),uuid(),uuid(),plan,null);
        db.update("update team_agent_delivery set created_at=current_timestamp where tenant_id=?",ORG);
        var first=deliveries.list("","");
        assertThat(first.items()).hasSize(20);
        var remaining=deliveries.list("",first.next());
        assertThat(remaining.items()).hasSize(3).doesNotContainAnyElementsOf(first.items());
        assertThat(remaining.next()).isEmpty();
        db.update("update team_agent_delivery set created_at=current_timestamp-interval '2' day where tenant_id=?",ORG);
        assertThat(deliveries.list("","").items()).isEmpty();
        deliveries.expire();
        assertThat(db.queryForList("select card_id from team_agent_delivery where tenant_id=?",ORG)).isEmpty();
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
