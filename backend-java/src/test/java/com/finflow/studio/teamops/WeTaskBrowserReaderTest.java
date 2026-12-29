package com.finflow.studio.teamops;

import com.finflow.studio.assistant.BrowserAuthorizationService;
import com.finflow.studio.assistant.CrewJobs;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.worker.WorkerClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WeTaskBrowserReaderTest {
    static final String PAGE="https://report.example.org/weekly";
    private final TeamDevices devices=mock(TeamDevices.class);
    private final WorkerClient worker=mock(WorkerClient.class);
    private final JdbcTemplate db=new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DB_CLOSE_DELAY=-1"));
    private final BrowserAuthorizationService grants=new BrowserAuthorizationService(JdbcClient.create(db),worker,new ObjectMapper());
    private final com.finflow.studio.assistant.BrowserGoalPlanner planner=mock(com.finflow.studio.assistant.BrowserGoalPlanner.class);
    private final WeTaskBrowserReader reader=new WeTaskBrowserReader(devices,worker,grants,db,planner);

    @BeforeEach void schema() {
        db.execute("""
                create table browser_user_grant(id varchar,owner_id varchar,scope_key varchar,kind varchar,status varchar,
                  expires_at timestamp with time zone)
                """);
        db.execute("""
                create table browser_authorized_session(session_id varchar,owner_id varchar,grant_id varchar,
                  created_at timestamp with time zone default current_timestamp)
                """);
        db.execute("""
                create table browser_authorization_audit(id varchar,owner_id varchar,grant_id varchar,step_id varchar,
                  event varchar,label varchar,created_at timestamp with time zone)
                """);
    }

    private void grant(String actor,String session,String url) {
        var scope=grants.scope("browser.open",Map.of("url",url));
        db.update("insert into browser_user_grant values(?,?,?,'WEBSITE','ACTIVE',?)",
                session,actor,scope.key(),TeamDevices.time(Instant.now().plusSeconds(120)));
        db.update("insert into browser_authorized_session(session_id,owner_id,grant_id) values(?,?,?)",
                session,actor,session);
    }

    private TeamDevices.Device device(int version) {
        return device("desktop",version);
    }

    private TeamDevices.Device device(String id,int version) {
        return device(id,version,new TeamDevices.Owner("org","alice",1,1));
    }

    private TeamDevices.Device device(String id,int version,TeamDevices.Owner owner) {
        return new TeamDevices.Device(id,owner,"ACTIVE","hash",
                List.of(),List.of(),Instant.now().plusSeconds(300),"EXPORT",new TeamDevices.Grants(false,false,true,version),
                new TeamDeviceCheck(false,null,null));
    }

    private Map<String,Object> answer(String session) {
        return Map.of("device","desktop","tenant","org","session",session,"url",PAGE,"text","January\t280");
    }

    @Test void onlyCanonicalHttpsPagesAndNoServerRunner() {
        assertThat(WeTaskBrowserReader.validate("")).isEmpty();
        assertThat(WeTaskBrowserReader.validate("https://Report.example.org:443/weekly")).isEqualTo(PAGE);
        for (String address:List.of("http://report.example.org",PAGE+"?secret=1",PAGE+"#other",
                "https://alice@report.example.org",PAGE+"/../other",PAGE+"%2Fanything",PAGE+"//index",
                "https://127.0.0.1",PAGE+"/logout","https://intranet:8080/",PAGE+"/submit")) {
            assertThatThrownBy(()->WeTaskBrowserReader.validate(address)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(address);
        }
        var oldRunner=new WorkerClient("http://127.0.0.1:1");
        ReflectionTestUtils.setField(oldRunner,"browserMode","server");
        for (String path:List.of("crew/read","crew/prepare","crew/complete"))
            assertThatThrownBy(()->oldRunner.browser(path,Map.of()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("本人电脑");
    }

    @Test void hashRoutesRequireAnExplicitDynamicGrantAndCannotBeAnotherAddress() {
        String route=PAGE+"#/projects/weekly";
        assertThat(WeTaskBrowserReader.validate(route,true)).isEqualTo(route);
        assertThatThrownBy(()->WeTaskBrowserReader.validate(route)).isInstanceOf(IllegalArgumentException.class);
        for (String suffix:List.of("#","#fragment","#//other.org","#/../other","#/auth","#/approve","#/x?a=1","#/%2fnew"))
            assertThatThrownBy(()->WeTaskBrowserReader.validate(PAGE+suffix,true)).isInstanceOf(IllegalArgumentException.class);
        var grant=new CrewDesktop.Consent("org",route,List.of("BROWSER_INTERACT","BROWSER"),true,"desktop",2L);
        assertThat(grant.plan("下一页\n读取页面")).containsExactly("BROWSER_INTERACT");
        assertThat(grant.plan("动态网页，读取页面")).containsExactly("BROWSER_INTERACT");
        assertThatThrownBy(()->grant.plan("读取网页")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->grant.plan("点击：列表\n"+PAGE+"#/other")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void oneTimeConsentCannotFollowAReplacementDeviceOrChangedGrant() {
        var desktop=new CrewDesktop(mock(TeamDirectory.class),reader,mock(WeTaskResearch.class));
        var once=new CrewDesktop.Consent("org",PAGE,List.of("BROWSER"),true,"desktop",1L);
        try(var ignored=ActorContext.bind("alice")) {
            when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
            desktop.requireCurrent(once);
            var work=new CrewJobs.Work(null,null,"准备",List.of(),null,false,"","",null,null,null,null,null,null,null,once);
            var jobs=new CrewJobs(null,null,null,null,null,null,null,null,desktop);
            for (var changed:List.of(device("replacement",1),device("desktop",2))) {
                when(devices.browserDevice("alice",null)).thenReturn(Optional.of(changed));
                assertThatThrownBy(()->ReflectionTestUtils.invokeMethod(jobs,"prepare","session",work))
                        .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->desktop.requireCurrent(once)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->desktop.collect(once,"work","读取网页",()->{},message->{}))
                        .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(()->reader.actWithProof(once,"BROWSER","work","读取网页",()->{}))
                        .isInstanceOf(AccessDeniedException.class);
            }
            verifyNoInteractions(worker);
            // Automatic assignment remains scoped to the employee's current browser at dispatch.
            when(worker.browser(eq("crew/read"),any())).thenReturn(answer(""));
            assertThat(reader.readWithProof("org",PAGE,()->{}).text()).contains("January");
        }
    }

    @Test void userOrganizationAndConsentMustMatchBeforeDispatch() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        assertThatThrownBy(()->reader.readWithProof("org",PAGE,()->{})).isInstanceOf(AccessDeniedException.class);
        try(var ignored=ActorContext.bind("alice")) {
            assertThatThrownBy(()->reader.readWithProof("other",PAGE,()->{})).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(()->reader.readWithProof("org",PAGE,()->{throw new AccessDeniedException("revoked");}))
                    .isInstanceOf(AccessDeniedException.class);
        }
        verifyNoInteractions(worker);
    }

    @Test void physicalChannelIsSharedButProofRequiresTheExactLiveTeamAndMembershipVersion() {
        var account=new TeamDevices.Owner("personal","alice",0,1);
        var one=new TeamDevices.Owner("org","alice",1,1);
        var two=new TeamDevices.Owner("other","alice",1,1);
        var changed=new TeamDevices.Owner("org","alice",2,1);
        var physical=device("desktop",1,account);
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(physical));
        for (var owner:List.of(one,two,changed))
            when(devices.project(physical,owner)).thenReturn(device("desktop",1,owner));
        when(devices.context("org","alice")).thenReturn(Optional.of(one));
        when(devices.context("other","alice")).thenReturn(Optional.of(two));
        try(var ignored=ActorContext.bind("alice")) {
            var request=Map.of("owner","alice","tenant","personal","device","desktop","url",PAGE,"sessions",List.of());
            when(worker.browser("crew/read",request)).thenReturn(Map.of("device","desktop","tenant","personal",
                    "session","","url",PAGE,"text","summary"));
            var queued=reader.pin(new CrewDesktop.Consent("org",PAGE,List.of("BROWSER"),true,"desktop",1L));
            reader.requireDevice(queued);
            var page=reader.readWithProof("org",PAGE,()->{});
            reader.requireProof("org",PAGE,page.proof());
            assertThatThrownBy(()->reader.requireProof("other",PAGE,page.proof())).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->reader.requireProof("personal",PAGE,page.proof())).isInstanceOf(AccessDeniedException.class);
            when(devices.context("org","alice")).thenReturn(Optional.of(changed));
            assertThatThrownBy(()->reader.requireDevice(queued)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->reader.requireProof("org",PAGE,page.proof())).isInstanceOf(AccessDeniedException.class);
            when(devices.context("org","alice")).thenReturn(Optional.empty());
            assertThatThrownBy(()->reader.readWithProof("org",PAGE,()->{})).isInstanceOf(AccessDeniedException.class);
            verify(worker,times(1)).browser("crew/read",request);
        }
    }

    @Test void onlyCurrentOwnersLiveSessionsOnExactOriginCanBeReused() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        grant("alice","mine",PAGE);
        grant("bob","bob",PAGE);
        grant("alice","other","https://other.example.org/");
        grant("alice","revoked",PAGE);
        db.update("update browser_user_grant set status='REVOKED' where id='revoked'");
        try(var ignored=ActorContext.bind("alice")) {
            var request=Map.of("owner","alice","tenant","org","device","desktop","url",PAGE,"sessions",List.of("mine"));
            when(worker.browser("crew/read",request)).thenReturn(answer("mine"));
            var checks=new AtomicInteger();
            assertThat(reader.readWithProof("org",PAGE,checks::incrementAndGet).text()).isEqualTo("January\t280");
            assertThat(checks.get()).isGreaterThanOrEqualTo(2);
            assertThat(db.queryForObject("select label from browser_authorization_audit",String.class))
                    .contains("wetask.page.read").doesNotContain(PAGE,"January");
            when(worker.browser("crew/read",request)).thenReturn(answer("bob"));
            assertThatThrownBy(()->reader.readWithProof("org",PAGE,()->{})).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void queuedResultsRequireUnchangedDeviceWebsiteGrantAndPageBeforeModelUse() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        grant("alice","remembered",PAGE);
        try(var ignored=ActorContext.bind("alice")) {
            when(worker.browser(eq("crew/read"),any())).thenReturn(answer("remembered")).thenReturn(answer(""));
            var signed=reader.readWithProof("org",PAGE,()->{});
            var plain=reader.readWithProof("org",PAGE,()->{});
            assertThat(signed.proof()).isNotEqualTo(plain.proof()).doesNotContain("remembered",PAGE,"January");
            reader.requireProof("org",PAGE,signed.proof());
            reader.requireProof("org",PAGE,plain.proof());
            assertThatThrownBy(()->reader.requireProof("org",PAGE+"/other",plain.proof()))
                    .isInstanceOf(AccessDeniedException.class);
            db.update("update browser_user_grant set status='REVOKED'");
            assertThatThrownBy(()->reader.requireProof("org",PAGE,signed.proof()))
                    .isInstanceOf(AccessDeniedException.class);
            when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(2)));
            assertThatThrownBy(()->reader.requireProof("org",PAGE,plain.proof()))
                    .isInstanceOf(AccessDeniedException.class);
            verify(worker,times(2)).browser(eq("crew/read"),any());
        }
    }

    private Map<String,Object> operation(String field,String value) {
        return Map.of("tenant","org","device","desktop","session","","url",PAGE,"tool","BROWSER_SUBMIT",
                "operationId","work",field,value);
    }

    private Map<String,Object> stepReply(int index,String session,String name,String content) {
        return Map.of("device","desktop","tenant","org","url",PAGE,"operationId","work","session",session,
                "tool","BROWSER_INTERACT","stepIndex",index,name,content);
    }
    private Map<String,Object> goalReply(int index,String session,String name,String value) {
        var frame=new java.util.LinkedHashMap<>(stepReply(index,session,name,value));
        frame.put("tool","BROWSER_GOAL");
        return frame;
    }

    @Test void goalNeverSendsTheTaskOrPageToTheCommitAndCannotMoveBetweenSessions() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        grant("alice","live",PAGE);
        try(var ignored=ActorContext.bind("alice")) {
            var answer=goalReply(0,"live","text","项目摘录");
            answer.putAll(Map.of("evidence","","actions",List.of(),"files",0,"outcome","ok"));
            when(worker.browser(eq("crew/prepare"),any())).thenReturn(goalReply(0,"live","nonce","e".repeat(43)),
                    goalReply(1,"","nonce","f".repeat(43)));
            when(worker.browser(eq("crew/complete"),any())).thenAnswer(call->{
                Map<String,Object> body=call.getArgument(1);
                assertThat(body).doesNotContainKeys("task","choice","actions","text","permissions","goal","steps");
                assertThat(body.toString()).doesNotContain("星云");
                return answer;
            });
            when(planner.choose(any(),any(),any(),any())).thenReturn(new com.finflow.studio.assistant.BrowserGoalPlanner.Pick(0,"","项目摘录"));
            assertThatThrownBy(()->reader.pursue("org",PAGE,"work","请查星云",List.of("BROWSER_GOAL"),null,()->{},s->{}))
                    .isInstanceOf(AccessDeniedException.class);
            verify(worker,times(1)).browser(eq("crew/complete"),any());
            assertThat(db.queryForObject("select label from browser_authorization_audit",String.class))
                    .doesNotContain("星云","项目摘录",PAGE);
        }
    }
    @Test void goalRevocationBetweenPrepareAndCommitStopsBeforeInference() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        try(var ignored=ActorContext.bind("alice")) {
            when(worker.browser(eq("crew/prepare"),any())).thenAnswer(call->{
                when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(2)));
                return goalReply(0,"","nonce","a".repeat(43));
            });
            assertThatThrownBy(()->reader.pursue("org",PAGE,"work","查星云",List.of("BROWSER_GOAL"),null,()->{},s->{}))
                    .isInstanceOf(AccessDeniedException.class);
            verify(worker,never()).browser(eq("crew/complete"),any());
            verify(planner,never()).choose(any(),any(),any(),any());
        }
    }

    @Test void dynamicStepsStayInOneGrantAndEachCommitNeedsANewChallenge() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        grant("alice","live",PAGE);
        var allowed=List.of("BROWSER_INTERACT","BROWSER","BROWSER_UPLOAD");
        var consent=new CrewDesktop.Consent("org",PAGE,allowed,true,"desktop",1L);
        try(var ignored=ActorContext.bind("alice")) {
            var progress=new java.util.ArrayList<String>();
            var order=new java.util.ArrayList<String>();
            when(worker.browser(anyString(),any())).thenAnswer(call->{
                String op=call.getArgument(0);
                Map<String,Object> body=call.getArgument(1);
                int index=(int)body.get("stepIndex");
                order.add(op+":"+index);
                assertThat(body).containsEntry("owner","alice").containsEntry("sessions",List.of("live")).doesNotContainKey("task");
                String nonce=("N"+index).repeat(22).substring(0,43);
                if (op.equals("crew/prepare")) {
                    assertThat(body.get("steps").toString()).contains("search","read","upload").doesNotContain("内部资料");
                    return stepReply(index,"live","nonce",nonce);
                }
                assertThat(body).containsEntry("nonce",nonce).doesNotContainKey("steps");
                return stepReply(index,"live","text",switch(index) {
                    case 1 -> "查询结果";
                    case 2 -> "本人已在本机确认，文件已交给指定网页。请核对网站接收结果。";
                    default -> "非读取步骤不得提供证据已拦截网页尝试的未授权写入（如自动保存）。";
                });
            });
            var result=reader.interact("org",PAGE,"work","搜索：项目A\n读取页面\n上传文件：附件\n生成一份内部资料",
                    allowed,consent,()->{},progress::add);
            assertThat(order).containsExactly("crew/prepare:0","crew/complete:0","crew/prepare:1","crew/complete:1","crew/prepare:2","crew/complete:2");
            assertThat(progress).hasSize(5);
            assertThat(result.text()).contains("已拦截网页","核对网站接收结果");
            assertThat(result.text()).contains("查询结果").doesNotContain("非读取步骤","内部资料","项目A");
            reader.requireProof("org",PAGE,result.proof());
            assertThat(db.queryForObject("select label from browser_authorization_audit",String.class))
                    .doesNotContain("项目A","查询结果",PAGE);
        }
    }

    @Test void failedStepShowsPositionWithoutExposingInputsOrReplaying() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        try(var ignored=ActorContext.bind("alice")) {
            when(worker.browser(eq("crew/prepare"),any()))
                    .thenReturn(stepReply(0,"","nonce","a".repeat(43)),stepReply(1,"","nonce","b".repeat(43)));
            when(worker.browser(eq("crew/complete"),any())).thenReturn(stepReply(0,"","text","结果A"))
                    .thenThrow(new IllegalStateException("网页响应B"));
            assertThatThrownBy(()->reader.interact("org",PAGE,"work","搜索：项目C\n下一页\n下一页",
                    List.of("BROWSER_INTERACT"),null,()->{},s->{}))
                    .isInstanceOf(CrewDesktop.StepFailure.class).hasMessageContaining("第 2/3 步")
                    .hasMessageContaining("控件名称").hasMessageNotContaining("结果A")
                    .hasMessageNotContaining("网页响应B").hasMessageNotContaining("项目C");
            verify(worker,times(2)).browser(eq("crew/complete"),any());
        }
    }

    @Test void missingCapabilityAndRevokedOrReplayedStepCannotProceed() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        var tools=List.of("BROWSER_INTERACT");
        try(var ignored=ActorContext.bind("alice")) {
            for (String task:List.of("上传文件：附件","搜索：A\n读取页面","勾选：完成","填写 主题：周报","下载文件：明细","提交表单：保存"))
                assertThatThrownBy(()->reader.interact("org",PAGE,"work",task,tools,null,()->{},s->{}))
                        .isInstanceOf(IllegalArgumentException.class);
            verifyNoInteractions(worker);
            String nonce="N".repeat(43);
            when(worker.browser(eq("crew/prepare"),any())).thenReturn(stepReply(0,"","nonce",nonce),
                    stepReply(1,"","nonce",nonce),stepReply(5,"","nonce",nonce));
            when(worker.browser(eq("crew/complete"),any())).thenReturn(stepReply(0,"","text","OK"));
            for (int i=0;i<2;i++) assertThatThrownBy(()->reader.interact("org",PAGE,"work","点击：目录\n下一页",tools,null,()->{},s->{}))
                    .isInstanceOf(AccessDeniedException.class);
            verify(worker,times(1)).browser(eq("crew/complete"),any());
            grant("alice","live",PAGE);
            doAnswer(call->{
                db.update("update browser_user_grant set status='REVOKED'");
                return stepReply(0,"live","nonce",nonce);
            }).when(worker).browser(eq("crew/prepare"),any());
            assertThatThrownBy(()->reader.interact("org",PAGE,"work","点击：目录",tools,null,()->{},s->{}))
                    .isInstanceOf(AccessDeniedException.class);
            verify(worker,times(1)).browser(eq("crew/complete"),any());
        }
    }

    @Test void onlyDesktopApprovalCanMintAChallengeAndCommitHasNoTaskParameters() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        String nonce="N".repeat(43),task="提交表单\n主题：计划";
        try(var ignored=ActorContext.bind("alice")) {
            when(worker.browser(eq("crew/prepare"),any())).thenReturn(operation("nonce",nonce));
            var commit=Map.of("tenant","org","owner","alice","device","desktop","url",PAGE,"sessions",List.of(),
                    "tool","BROWSER_SUBMIT","operationId","work","nonce",nonce);
            when(worker.browser("crew/complete",commit)).thenReturn(operation("text","已提交"));
            var checks=new AtomicInteger();
            assertThat(reader.actWithProof("org",PAGE,"BROWSER_SUBMIT","work",task,checks::incrementAndGet).text())
                    .isEqualTo("已提交");
            verify(worker,times(1)).browser("crew/complete",commit);
            assertThat(checks.get()).isGreaterThanOrEqualTo(4);
            assertThat(db.queryForObject("select label from browser_authorization_audit",String.class))
                    .doesNotContain(task,PAGE,nonce);
        }
    }

    @Test void signedFormRequiresTheSameLiveWebsiteGrantAtAllThreeCheckpoints() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        grant("alice","signed",PAGE);
        grant("bob","another",PAGE);
        var pending=new java.util.HashMap<>(operation("nonce","N".repeat(43)));
        pending.put("session","signed");
        var complete=new java.util.HashMap<>(operation("text","已提交"));
        complete.put("session","signed");
        var foreign=new java.util.HashMap<>(pending);
        foreign.put("session","another");
        try(var ignored=ActorContext.bind("alice")) {
            when(worker.browser(eq("crew/prepare"),any())).thenReturn(foreign).thenReturn(pending);
            when(worker.browser(eq("crew/complete"),any())).thenReturn(complete);
            assertThatThrownBy(()->reader.actWithProof("org",PAGE,"BROWSER_SUBMIT","work","提交表单",()->{}))
                    .isInstanceOf(AccessDeniedException.class);
            verify(worker,never()).browser(eq("crew/complete"),any());
            var page=reader.actWithProof("org",PAGE,"BROWSER_SUBMIT","work","提交表单",()->{});
            assertThat(page.text()).isEqualTo("已提交");
            reader.requireProof("org",PAGE,page.proof());
            when(worker.browser(eq("crew/prepare"),any())).thenAnswer(call->{
                db.update("update browser_user_grant set status='REVOKED' where id='signed'");
                pending.put("operationId","work2");
                return pending;
            });
            assertThatThrownBy(()->reader.actWithProof("org",PAGE,"BROWSER_SUBMIT","work2","提交表单",()->{}))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->reader.requireProof("org",PAGE,page.proof())).isInstanceOf(AccessDeniedException.class);
            verify(worker,times(1)).browser(eq("crew/complete"),any());
        }
    }

    @Test void changedGrantOrSwappedOperationAfterDesktopPromptDoesNotCommit() {
        try(var ignored=ActorContext.bind("alice")) {
            var pending=operation("nonce","N".repeat(43));
            var wrong=new java.util.HashMap<>(pending);
            wrong.put("tool","BROWSER_DOWNLOAD");
            when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)),Optional.of(device(2)),
                    Optional.of(device(1)),Optional.of(device(1)));
            when(worker.browser(eq("crew/prepare"),any())).thenReturn(pending,wrong);
            for (int i=0;i<2;i++) assertThatThrownBy(()->reader.actWithProof(
                    "org",PAGE,"BROWSER_SUBMIT","work","提交表单",()->{})).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->reader.actWithProof("org",PAGE,"script","work","javascript",()->{}))
                    .isInstanceOf(AccessDeniedException.class);
            verify(worker,times(2)).browser(eq("crew/prepare"),any());
            verify(worker,never()).browser(eq("crew/complete"),any());
        }
    }

    @Test void revocationOrNavigationDuringReadDiscardsResult() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        grant("alice","mine",PAGE);
        try(var ignored=ActorContext.bind("alice")) {
            when(worker.browser(eq("crew/read"),any())).thenAnswer(call->{
                db.update("update browser_user_grant set status='REVOKED'");
                return answer("mine");
            });
            assertThatThrownBy(()->reader.readWithProof("org",PAGE,()->{})).isInstanceOf(AccessDeniedException.class);
            var moved=new java.util.HashMap<>(answer(""));
            moved.put("url",PAGE+"/private");
            when(worker.browser(eq("crew/read"),any())).thenReturn(moved);
            assertThatThrownBy(()->reader.readWithProof("org",PAGE,()->{})).isInstanceOf(AccessDeniedException.class);
            when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1))).thenReturn(Optional.of(device(2)));
            when(worker.browser(eq("crew/read"),any())).thenReturn(answer(""));
            assertThatThrownBy(()->reader.readWithProof("org",PAGE,()->{})).isInstanceOf(AccessDeniedException.class);
        }
    }
}
