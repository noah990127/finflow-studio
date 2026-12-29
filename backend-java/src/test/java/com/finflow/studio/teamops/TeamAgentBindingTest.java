package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.auth.RateLimitException;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.stream.IntStream;

import static com.finflow.studio.teamops.TeamAgentBinding.*;
import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:agent-binding;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "finflow.auth.enabled=true","finflow.teamops.scan-start-ms=3600000",
        "finflow.teamops.devices-enabled=true","finflow.storage.root=./target/agent-binding"
})
class TeamAgentBindingTest extends TeamDatabaseTest {
    @Autowired TeamAgentBinding agent;
    @Autowired TeamAgentMeetings meetings;
    @Autowired TeamDevices devices;
    @Autowired TeamDeviceBindings bindings;
    @Autowired TeamDeviceQueue queue;
    @Autowired TeamDeviceResults results;
    @Autowired TeamSeriesAutomation automation;
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    ActorContext.Scope actor;
    String tenant,project,other,device,fingerprint,auth,listing;

    @DynamicPropertySource
    static void signing(DynamicPropertyRegistry properties) throws Exception {
        var key=KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic();
        properties.add("finflow.teamops.series-public-key",()->Base64.getEncoder().encodeToString(key.getEncoded()));
    }

    @BeforeEach void setup() {
        actor=ActorContext.bind("default");
        tenant=org.create(new CreateTenant("研发",uuid(),true)).id();
        other=accounts.accept(accounts.invite("u"+uuid(),false).token(),uuid());
        org.member(tenant,new EditMember(other,"员工","MEMBER","","技术",List.of(),"",true,List.of(),0,uuid(),true));
        project=project("上线");
        var code=devices.pairing(tenant,"CLI").code();
        var enrol=new Enrol(code,"工作电脑",hash(uuid()).substring(0,43),List.of("LIST","IMPORT"),List.of(),"CLI",true);
        var paired=devices.pair(enrol);
        device=paired.deviceId();
        fingerprint=paired.fingerprint();
        auth="Bearer "+device+"."+enrol.secret();
        devices.approve(tenant,device,fingerprint,new Grants(true,false,false,0));
        listing=queue.submit(tenant,device,new TeamDeviceQueue.Command(uuid(),true,"LIST","2026-03-20",
                null,null,null,null,false,false,null,null,null));
        var lease=queue.claim(auth).job();
        results.submit(auth,new TeamDeviceResults.Receipt(listing,lease.lease(),"SUCCESS",
                json.valueToTree(Map.of("meetings",List.of(
                        Map.of("id","one","title","项目周会","heldAt","2026-03-20T09:00:00+08:00","seriesId","weekly","joinHash",hash("JOIN\nhttps://corp/opaque?ticket=secret")),
                        Map.of("id","two","title","评审","heldAt","2026-03-20T10:00:00+08:00"))))));
    }
    @AfterEach void close() {
        try {
            // Each case creates a new team but reuses the same employee account.
            if (device!=null && devices.lookup(device,false).fresh()) devices.revoke(PERSONAL,device);
        } finally { actor.close(); }
    }

    String project(String name) {
        return org.project(tenant,new EditProject("",name,"","default","汇总","ACTIVE",List.of(other),
                null,null,List.of(),0,0,uuid(),true)).id();
    }
    Choice bind(String action,String meeting,String scope) {
        return new Choice(action,device,project,"",listing,meeting,scope,null,false,false,0,null,false);
    }
    Choice edit(String action,String id,String scope) {
        return new Choice(action,device,project,"",null,null,scope,id,false,false,0,null,false);
    }
    Snapshot preview() {
        return agent.snapshot(tenant,bind("BIND_ENABLE","one","SERIES"));
    }
    TeamSeriesAutomation.Status rule() {
        return queue.panel(tenant).bindings().getFirst().automation();
    }
    List<String> changes() {
        return db.queryForList("""
                select action from team_event where tenant_id=? and action in
                ('MEETING_BOUND','SERIES_ENABLED','SERIES_PAUSED','MEETING_UNBOUND','')
                """,String.class,tenant);
    }

    @Test void opaqueLinkResolvesAcrossDatesAndEnablesOnlyConfirmedAssignments() {
        var destination=project("数据组件开发团队");
        var question="帮我把（https://corp/opaque?ticket=secret）这个周期会议绑定到数据组件开发团队这个项目上，然后每次开完会就发纪要和下发对应任务";
        var input=new TeamAgent.Request(question,List.of(),"","","",false,true);
        var card=meetings.prepare(tenant,TeamAgentMeetings.Prepare.from(input));
        assertThat(card.state()).isEqualTo("READY");
        assertThat(card.date().toString()).isEqualTo("2026-03-20");
        assertThat(card.chosenProjectId()).isEqualTo(destination);
        assertThat(card.autoAssign()).isTrue();
        assertThat(card.allowModel()).isFalse();
        assertThat(card.summary().toString()).contains("不自动外发","自动派发");
        assertThat(json.writeValueAsString(queue.panel(tenant))).doesNotContain("joinHash","secret");
        assertThat(queue.panel(tenant).bindings()).isEmpty();
        var confirm=Map.<String,Object>of("previewId",card.previewId(),"confirmed",true);
        meetings.confirm(tenant,confirm);
        meetings.confirm(tenant,confirm);
        assertThat(queue.panel(tenant).bindings()).hasSize(1);
        assertThat(queue.panel(tenant).bindings().getFirst().projectId()).isEqualTo(destination);
        assertThat(rule().enabled() && rule().autoAssign()).isTrue();
        assertThat(rule().allowModel()).isFalse();
        assertThat(queue.panel(tenant).jobs()).hasSize(1);
    }

    @Test void seriesOptInsAreIndependentAndRoutineScansDoNotInvalidatePause() {
        var preview=preview();
        assertThat(queue.panel(tenant).bindings()).isEmpty();
        assertThat(changes()).isEmpty();
        var id=agent.execute(tenant,json.readValue(json.writeValueAsString(preview),Snapshot.class));
        assertThat(rule().enabled()).isTrue();
        assertThat(rule().allowModel()).isFalse();
        assertThat(rule().autoAssign()).isFalse();
        assertThat(rule().recover()).isFalse();
        var pause=agent.snapshot(tenant,edit("PAUSE",id,"SERIES"));
        assertThat(automation.plan(auth,true).rules()).hasSize(1);
        agent.execute(tenant,pause);
        assertThat(automation.plan(auth,true).rules()).isEmpty();
        var assign=new Choice("ENABLE",device,project,"",null,null,"SERIES",id,false,true,3,"提交验证结果",false);
        agent.execute(tenant,agent.snapshot(tenant,assign));
        assertThat(rule().autoAssign()).isTrue();
        assertThat(rule().allowModel()).isFalse();
        assertThat(rule().days()).isEqualTo(3);
        assertThat(rule().criteria()).isEqualTo("提交验证结果");
        var remove=agent.snapshot(tenant,edit("UNBIND",id,"SERIES"));
        try (var ignored=ActorContext.bind(other)) {
            assertThatThrownBy(()->agent.execute(tenant,remove)).isInstanceOf(AccessDeniedException.class);
        }
        agent.execute(tenant,remove);
        assertThat(queue.panel(tenant).bindings()).isEmpty();
        assertThat(changes()).containsExactlyInAnyOrder("MEETING_BOUND","SERIES_ENABLED","SERIES_PAUSED",
                "SERIES_ENABLED","MEETING_UNBOUND");
    }

    @Test void occurrenceDoesNotGrantAutomationOrPermitMissingSeries() {
        assertThatThrownBy(()->agent.snapshot(tenant,bind("BIND_ENABLE","two","SERIES")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->agent.snapshot(tenant,bind("BIND_ENABLE","one","OCCURRENCE")))
                .isInstanceOf(IllegalArgumentException.class);
        var id=agent.execute(tenant,agent.snapshot(tenant,bind("BIND","two","OCCURRENCE")));
        assertThat(rule()).isNull();
        assertThatThrownBy(()->agent.snapshot(tenant,edit("ENABLE",id,"SERIES")))
                .isInstanceOf(AccessDeniedException.class);
        agent.execute(tenant,agent.snapshot(tenant,edit("UNBIND",id,"OCCURRENCE")));
        assertThat(changes()).containsExactlyInAnyOrder("MEETING_BOUND","MEETING_UNBOUND");
    }

    @Test void projectRosterAndEvenRestoredDevicePermissionNeedNewConfirmation() {
        var first=preview();
        db.update("update team_project set version=version+1 where tenant_id=? and id=?",tenant,project);
        assertThatThrownBy(()->agent.execute(tenant,first)).isInstanceOf(IllegalStateException.class);
        var second=preview();
        db.update("update team_member set version=version+1 where tenant_id=? and username=?",tenant,other);
        assertThatThrownBy(()->agent.execute(tenant,second)).isInstanceOf(IllegalStateException.class);
        var third=preview();
        devices.permissions(tenant,device,fingerprint,new Grants(false,false,false,1));
        assertThatThrownBy(()->agent.execute(tenant,third)).isInstanceOf(AccessDeniedException.class);
        devices.permissions(tenant,device,fingerprint,new Grants(true,false,false,2));
        assertThatThrownBy(()->agent.execute(tenant,third)).isInstanceOf(IllegalStateException.class);
        var fourth=preview();
        db.update("update team_member set version=version+1 where tenant_id=? and username='default'",tenant);
        assertThatThrownBy(()->agent.execute(tenant,fourth)).isInstanceOf(AccessDeniedException.class);
        assertThat(changes()).isEmpty();
    }

    @Test void refusesChangedSelectionModelOptInAndExpiredListing() {
        var before=preview();
        var modified=new Choice("BIND_ENABLE",device,project,"",listing,"one","SERIES",null,true,false,0,null,false);
        assertThatThrownBy(()->agent.execute(tenant,new Snapshot(modified,before.fingerprint())))
                .isInstanceOf(IllegalStateException.class);
        db.update("update team_device_job set listing=replace(listing,'weekly','other') where id=?",listing);
        assertThatThrownBy(()->agent.execute(tenant,before)).isInstanceOf(IllegalStateException.class);
        var current=preview();
        db.update("update team_device_job set expires_at=? where id=?",time(Instant.now().minusSeconds(1)),listing);
        assertThatThrownBy(()->agent.execute(tenant,current)).isInstanceOf(IllegalStateException.class);
        assertThat(changes()).isEmpty();
    }

    @Test void neverReplacesAnInaccessibleException() {
        var before=preview();
        String previous=project("原项目");
        var id=bindings.bind(tenant,device,new TeamDeviceBindings.Bind(uuid(),true,listing,"one","OCCURRENCE",previous,""));
        db.update("update team_project set status='PAUSED' where tenant_id=? and id=?",tenant,previous);
        assertThatThrownBy(()->agent.execute(tenant,before)).isInstanceOf(IllegalStateException.class).hasMessageContaining("已有");
        assertThatThrownBy(()->agent.snapshot(tenant,bind("BIND","one","OCCURRENCE")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(db.queryForList("select id from team_device_binding where device_id=?",String.class,device))
                .containsExactly(id);
    }

    @Test void staleAutomationCannotRemoveANewerRule() {
        var id=agent.execute(tenant,preview());
        var before=agent.snapshot(tenant,edit("UNBIND",id,"SERIES"));
        automation.edit(tenant,device,id,new TeamSeriesAutomation.Edit(uuid(),true,1,true,true,false,7,"验收"));
        assertThatThrownBy(()->agent.execute(tenant,before)).isInstanceOf(IllegalStateException.class);
        assertThat(rule().version()).isEqualTo(2);
        assertThat(rule().allowModel()).isTrue();
    }

    @Test void concurrentConfirmationsSerializeBeforeCheckingForAnExistingBinding() throws Exception {
        var preview=preview();
        Callable<Boolean> confirm=()->{
            try (var ignored=ActorContext.bind("default")) {
                agent.execute(tenant,preview);
                return true;
            } catch (IllegalStateException conflict) {
                assertThat(conflict).hasMessageContaining("已有");
                return false;
            }
        };
        assertThat(TeamTaskConcurrencyTest.race(List.of(confirm,confirm))).containsExactlyInAnyOrder(true,false);
        assertThat(changes()).containsExactlyInAnyOrder("MEETING_BOUND","SERIES_ENABLED");
    }

    @Test void failedActivationRollsBackBindingAndBothEvents() {
        var preview=preview();
        var now=time(Instant.now());
        db.batchUpdate("""
                insert into team_device_binding(id,tenant_id,device_id,binding_scope,source_hash,project_id,
                  unit_id,title,held_at,created_at,auto_enabled,auto_since,match_hash,member_version)
                values(?,?,?,'SERIES',?,?,'','周会',?,?,true,?,?,1)
                """,IntStream.range(0,100).mapToObj(i->new Object[]{uuid(),tenant,device,hash("seed"+i),
                project,now,now,now,hash("seed"+i)}).toList());
        assertThatThrownBy(()->agent.execute(tenant,preview)).isInstanceOf(RateLimitException.class);
        assertThat(db.queryForObject("select count(*) from team_device_binding where device_id=?",Integer.class,device))
                .isEqualTo(100);
        assertThat(changes()).isEmpty();
    }
}
