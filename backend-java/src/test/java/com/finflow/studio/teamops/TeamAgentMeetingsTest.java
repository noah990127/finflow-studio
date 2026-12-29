package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.concurrent.*;

import static com.finflow.studio.teamops.TeamAgentMeetings.*;
import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:agent-ops;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "finflow.auth.enabled=true","finflow.teamops.scan-start-ms=3600000",
        "finflow.teamops.devices-enabled=true","finflow.storage.root=./target/agent-ops"
})
class TeamAgentMeetingsTest extends TeamDatabaseTest {
    static final String REQUEST="把今天的「研发周会」整个系列绑定到「星云」项目并开启自动纪要";
    @Autowired TeamAgentMeetings meetings;
    @Autowired TeamAgent agent;
    @Autowired TeamDevices devices;
    @Autowired TeamDeviceQueue queue;
    @Autowired TeamDeviceResults results;
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired TeamGovernanceController policy;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    ActorContext.Scope actor;
    String tenant,project,other,device,auth;

    @BeforeEach void setup() {
        actor=ActorContext.bind("default");
        tenant=org.create(new CreateTenant("研发",uuid(),true)).id();
        other=accounts.accept(accounts.invite("u"+uuid(),false).token(),uuid());
        org.member(tenant,new EditMember(other,"员工","MEMBER","","技术",List.of(),"",true,List.of(),0,uuid(),true));
        project=org.project(tenant,new EditProject("","星云","","default","汇总","ACTIVE",List.of(other),
                null,null,List.of(),0,0,uuid(),true)).id();
        var enrol=new Enrol(devices.pairing(tenant,"CLI").code(),"工作电脑",hash(uuid()).substring(0,43),
                List.of("LIST","IMPORT"),List.of(),"CLI",true);
        var paired=devices.pair(enrol);
        device=paired.deviceId();
        auth="Bearer "+device+"."+enrol.secret();
        devices.approve(tenant,device,paired.fingerprint(),new Grants(true,false,false,0));
    }
    @AfterEach void close() {
        try {
            // Each case creates a new team but reuses the same employee account.
            if (device!=null && devices.lookup(device,false).fresh()) devices.revoke(PERSONAL,device);
        } finally { actor.close(); }
    }

    TeamAgent.Request request(String question) {
        return new TeamAgent.Request(question,List.of(),project,"","",false,true);
    }
    Card prepare(String question) { return meetings.prepare(tenant,Prepare.from(request(question))); }
    Prepare select(String question,Card c,String choice,Boolean model) {
        return new Prepare(question,project,"","",false,device,c.date(),project,choice,c.scope(),
                model,null,null,c.requestId());
    }
    Card listed(String question,int count) {
        var first=prepare(question);
        assertThat(first.state()).isEqualTo("WAITING");
        var lease=queue.claim(auth).job();
        var poll=select(question,first,null,null);
        assertThat(meetings.prepare(tenant,poll).state()).isEqualTo("WAITING");
        assertThat(queue.panel(tenant).jobs()).hasSize(1);
        var items=new ArrayList<Map<String,String>>();
        for (int i=0;i<count;i++) items.add(Map.of("id","provider-visit-"+i,"title","研发周会",
                "heldAt",first.date()+"T1"+i+":00:00+08:00","seriesId","provider-weekly-"+i));
        results.submit(auth,new TeamDeviceResults.Receipt(lease.id(),lease.lease(),"SUCCESS",
                json.valueToTree(Map.of("meetings",items))));
        var result=meetings.prepare(tenant,poll);
        assertThat(json.writeValueAsString(result)).doesNotContain("provider-",auth,lease.lease());
        return result;
    }
    Map<String,Object> approve(Card c) { return Map.of("previewId",c.previewId(),"confirmed",true); }

    @Test void desktopNotesAreDeviceBoundAndCannotBeReplayed(@Autowired AgentDesktopNotes notes) {
        var first=notes.request(tenant,device,"研发周会");
        var lease=notes.claim(auth,queue.claim(auth)).job();
        assertThat(lease.id()).isEqualTo(first);
        assertThat(lease.input()).isEqualTo(Map.of("keyword","研发周会"));
        assertThat(lease.kind()).isEqualTo("MINUTES");
        var body=json.valueToTree(Map.of("text","核对 abc@example.org 的进展"));
        assertThatThrownBy(()->notes.accept(auth,new TeamDeviceResults.Receipt(first,uuid(),"SUCCESS",body)))
                .isInstanceOf(AccessDeniedException.class);
        var response=new TeamDeviceResults.Receipt(first,lease.lease(),"SUCCESS",body);
        assertThat(notes.accept(auth,response)).isTrue();
        assertThatThrownBy(()->notes.accept(auth,response)).isInstanceOf(AccessDeniedException.class);
        assertThat(notes.answer(tenant,device,first).excerpt()).contains("核对").doesNotContain("abc@example.org");
        devices.revoke(tenant,device);
        assertThatThrownBy(()->notes.answer(tenant,device,first)).isInstanceOf(AccessDeniedException.class);
    }

    @Test void linksResolveOnlyAgainstVerifiedDesktopDataAndPreserveRequestedActions() {
        var q="帮我把（https://inside/j/provider-visit-1?pwd=do-not-log）这个周期会议绑定到星云这个项目上，然后每次开完会就发纪要和下发对应任务";
        var first=listed(q,2);
        assertThat(first.choiceId()).isNotEmpty();
        assertThat(first.chosenProjectId()).isEqualTo(project);
        assertThat(first.autoAssign()).isTrue();
        assertThat(first.message()).contains("签名");
        assertThat(first.previewId()).isEmpty();
        var review=meetings.prepare(tenant,new Prepare(q,project,"","",false,device,first.date(),project,first.choiceId(),
                first.scope(),false,false,null,first.requestId()));
        assertThat(review.state()).isEqualTo("READY");
        assertThat(review.summary().toString()).contains("不自动外发","不自动派发").doesNotContain("inside","do-not-log");
        assertThat(queue.panel(tenant).bindings()).isEmpty();
        meetings.confirm(tenant,approve(review));
        var again=prepare("把https://inside/?seriesId=provider-weekly-1这个周期会议绑定到星云项目，并开启自动纪要");
        assertThat(again.message()).contains("无需重复开启");
        assertThat(again.previewId()).isEmpty();
        assertThat(queue.panel(tenant).bindings()).hasSize(1);
    }

    @Test void unknownLinkDoesNotGuessEvenWithOnlyOneCandidate() {
        var q="把https://inside/abc?pwd=private这个周期会议绑定到星云项目";
        var choice=listed(q,1);
        assertThat(choice.state()).isEqualTo("CHOOSE");
        assertThat(choice.choiceId()).isEmpty();
        assertThat(choice.message()).contains("会议号");
        assertThat(json.writeValueAsString(choice)).doesNotContain("private","inside");
        var ready=meetings.prepare(tenant,select(q,choice,choice.choices().getFirst().id(),null));
        assertThat(ready.state()).isEqualTo("READY");
    }

    @Test void userSelectionIsPinnedAndOnlyCurrentPreviewCanRun() {
        var ambiguous=listed(REQUEST,2);
        assertThat(ambiguous.state()).isEqualTo("CHOOSE");
        assertThat(ambiguous.previewId()).isEmpty();
        assertThat(ambiguous.choices()).hasSize(2);
        var first=meetings.prepare(tenant,select(REQUEST,ambiguous,ambiguous.choices().getLast().id(),null));
        assertThat(first.state()).isEqualTo("READY");
        assertThat(first.allowModel()).isFalse();
        var edited=meetings.prepare(tenant,select(REQUEST,first,first.choiceId(),true));
        assertThat(edited.previewId()).isNotEmpty().isNotEqualTo(first.previewId());
        assertThatThrownBy(()->meetings.confirm(tenant,approve(first))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->meetings.prepare(tenant,select("解绑例会",edited,null,null))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->meetings.confirm(tenant,Map.of("previewId",edited.previewId(),"confirmed","true")))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->meetings.confirm(tenant,Map.of("previewId",edited.previewId(),"confirmed",true,"autoAssign",true)))
                .isInstanceOf(AccessDeniedException.class);
        try (var ignored=ActorContext.bind(other)) {
            assertThat(prepare(REQUEST).state()).isEqualTo("BLOCKED");
            assertThatThrownBy(()->meetings.confirm(tenant,approve(edited))).isInstanceOf(IllegalStateException.class);
        }
        assertThat(queue.panel(tenant).bindings()).isEmpty();
        var done=meetings.confirm(tenant,approve(edited));
        assertThat(meetings.confirm(tenant,approve(edited))).isEqualTo(done);
        var rule=queue.panel(tenant).bindings().getFirst().automation();
        assertThat(rule.enabled() && rule.allowModel()).isTrue();
        assertThat(rule.autoAssign()).isFalse();
        var already=prepare("给研发周会开自动化");
        assertThat(already.allowModel()).isTrue();
        assertThat(already.previewId()).isEmpty();
    }

    @Test void cancelExpiryAndDeviceRevocationPreventExecution() {
        var first=listed(REQUEST,1);
        meetings.cancel(tenant,approve(first));
        assertThatThrownBy(()->meetings.confirm(tenant,approve(first))).isInstanceOf(AccessDeniedException.class);
        var second=prepare(REQUEST);
        db.update("update team_agent_meeting_turn set expires_at=? where preview_id=?",new java.sql.Timestamp(0),second.previewId());
        assertThatThrownBy(()->meetings.confirm(tenant,approve(second))).isInstanceOf(AccessDeniedException.class);
        meetings.expire();
        assertThatThrownBy(()->meetings.confirm(tenant,approve(second))).isInstanceOf(IllegalStateException.class);
        var third=prepare(REQUEST);
        devices.revoke(tenant,device);
        assertThatThrownBy(()->meetings.confirm(tenant,approve(third))).isInstanceOf(AccessDeniedException.class);
        assertThat(queue.panel(tenant).bindings()).isEmpty();
    }

    @Test void proofAndGovernanceAreRechecked() {
        var blocked=listed(REQUEST+"和自动派单",1);
        assertThat(blocked.assignmentAvailable()).isFalse();
        assertThat(blocked.previewId()).isEmpty();
        var ready=prepare(REQUEST);
        policy.save(tenant,new TeamGovernance.Edit(TOOL,false,0,null,null,0,true,uuid()));
        assertThatThrownBy(()->meetings.confirm(tenant,approve(ready))).isInstanceOf(TeamGovernance.Blocked.class);
        assertThatThrownBy(()->prepare(REQUEST)).isInstanceOf(TeamGovernance.Blocked.class);
        assertThat(queue.panel(tenant).bindings()).isEmpty();
    }

    @Test void twoConfirmationsProduceOneBindingAndOneRule() throws Exception {
        var ready=listed(REQUEST,1);
        Callable<Done> confirm=()->{
            try (var ignored=ActorContext.bind("default")) {
                return meetings.confirm(tenant,approve(ready));
            }
        };
        try (var pool=Executors.newFixedThreadPool(2)) {
            var calls=pool.invokeAll(List.of(confirm,confirm));
            assertThat(calls.getFirst().get()).isEqualTo(calls.getLast().get());
        }
        assertThat(queue.panel(tenant).bindings()).hasSize(1);
        assertThat(db.queryForList("select action from team_event where tenant_id=? and action in ('MEETING_BOUND','SERIES_ENABLED')",
                String.class,tenant)).containsExactlyInAnyOrder("MEETING_BOUND","SERIES_ENABLED");
    }

    @Test void modelMayInterpretARecurringGoalWithoutExactVerbsButCannotPreauthorizeIt() {
        var goal=request("以后把https://inside/j/weekly?pwd=private这场会的跟进项都落实到人，算在星云项目里");
        assertThat(prepare(goal.question()).state()).isEqualTo("NONE");
        assertThat(agent.new Turn(tenant,goal).catalog()).anyMatch(tool->TOOL.equals(tool.get("id")));
        var proposal=meetings.propose(tenant,Prepare.from(goal),"BIND_ENABLE");
        assertThat(proposal.state()).isEqualTo("CHOOSE");
        assertThat(proposal.autoAssign() || proposal.allowModel()).isFalse();
        assertThat(proposal.previewId()).isEmpty();
        assertThat(queue.panel(tenant).jobs()).isEmpty();
        assertThat(json.writeValueAsString(proposal)).doesNotContain("private","weekly");
    }

    @Test void suggestionsAreTerminalAndCannotReadTheDesktopOrGrantConsent() {
        var ordinary=request("为什么不能绑定例会");
        assertThat(prepare(ordinary.question()).state()).isEqualTo("NONE");
        assertThatThrownBy(()->meetings.propose(tenant,Prepare.from(ordinary),"BIND")).isInstanceOf(AccessDeniedException.class);
        assertThat(agent.new Turn(tenant,ordinary).catalog()).noneMatch(t->TOOL.equals(t.get("id")));
        var ask=request("把「研发周会」归入星云项目");
        var turn=agent.new Turn(tenant,ask);
        assertThat(turn.catalog()).anyMatch(t->TOOL.equals(t.get("id")) && "PROPOSE".equals(t.get("mode")));
        String run="team-"+uuid(),token=uuid();
        turn.register(run,token);
        for (var invalid:List.of(Map.of("input","BIND","confirmed",true), Map.of("input","EXECUTE"),
                Map.of("input","BIND","deviceId",device))) {
            assertThatThrownBy(()->agent.call(run,token,Map.of("tool",TOOL,"arguments",invalid)))
                    .isInstanceOf(AccessDeniedException.class);
        }
        var call=Map.<String,Object>of("tool",TOOL,"arguments",Map.of("input","BIND"));
        assertThat(agent.call(run,token,call).get("output").toString()).doesNotContain("研发周会","星云",device);
        assertThatThrownBy(()->agent.call(run,token,call)).isInstanceOf(AccessDeniedException.class);
        var suggested=meetings.propose(tenant,Prepare.from(ask),"BIND");
        assertThat(suggested.state()).isEqualTo("CHOOSE");
        assertThat(suggested.previewId()).isEmpty();
        assertThat(queue.panel(tenant).jobs()).isEmpty();
        assertThat(meetings.prepare(tenant,select(ask.question(),suggested,null,null)).state()).isEqualTo("WAITING");
    }
}
