package com.finflow.studio.teamops;

import com.finflow.studio.assistant.CrewJobs;
import com.finflow.studio.assistant.WebObjective;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.finflow.studio.teamops.TeamDevices.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:private-desktops;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.teamops.scan-start-ms=3600000",
        "finflow.teamops.devices-enabled=true","finflow.storage.root=./target/personal-devices"
})
class PersonalDevicesTest extends TeamDatabaseTest {
    @Autowired TeamDevices devices;
    @Autowired TeamDeviceBindings bindings;
    @Autowired AgentDesktopNotes notes;
    @Autowired TeamDeviceQueue queue;
    @Autowired TeamDeviceResults results;
    @Autowired TeamDeviceController controller;
    @Autowired TeamDevicePackages packages;
    @Autowired TeamSeriesAutomation series;
    @Autowired DesktopNotifications notifications;
    @Autowired TeamDirectory directory;
    @Autowired TeamInbox inbox;
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired CrewDesktop browser;
    @Autowired CrewSystems systems;
    @Autowired TeamGovernance governance;
    @Autowired TeamCrewTasks tasks;
    @Autowired WeTaskAccounts wetask;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;

    ActorContext.Scope user;
    String me,other,team;
    record Desktop(String id,String fingerprint,String auth,String secret) {}

    @BeforeEach void setup() {
        try (var ignored=ActorContext.bind("default")) {
            me=accounts.accept(accounts.invite("a"+uuid(),false).token(),uuid());
            other=accounts.accept(accounts.invite("b"+uuid(),false).token(),uuid());
            team=org.create(new TeamOrgService.CreateTenant("工作组",uuid(),true)).id();
        }
        user=ActorContext.bind(me);
    }
    @AfterEach void close() { user.close(); }

    private Desktop enroll(String code) {
        var secret=hash(uuid()).substring(0,43);
        var request=new Enrol(code,"我的电脑",secret,List.of("LIST","IMPORT","SEND"),List.of("peers"),"CLI",true);
        var device=devices.pair(request);
        assertThat(device.tenantName()).isEqualTo("个人工作台");
        assertThatThrownBy(()->devices.pair(request)).isInstanceOf(SecurityException.class);
        return new Desktop(device.deviceId(),device.fingerprint(),"Bearer "+device.deviceId()+"."+secret,secret);
    }

    private Desktop activate() {
        var device=enroll(devices.pairing(PERSONAL,"CLI").code());
        assertThat(controller.available(PERSONAL)).isEqualTo(new Availability(true,true));
        assertThat(queue.claim(device.auth()).state()).isEqualTo("PENDING");
        devices.approve(PERSONAL,device.id(),device.fingerprint(),new Grants(true,true,true,0));
        return device;
    }

    private void join() {
        try (var ignored=ActorContext.bind("default")) {
            org.member(team,new TeamOrgService.EditMember(me,"新成员","MEMBER","","研发",
                    List.of(),"",true,List.of(),0,uuid(),true));
        }
    }

    @Test void noMembershipCreatedAndOneDeviceFollowsTheEmployeeOnJoining() {
        assertThat(controller.available(PERSONAL)).isEqualTo(new Availability(true,false));
        assertThat(packages.packages(PERSONAL)).containsKey("items");
        var device=activate();
        devices.expire();
        var panel=controller.list(PERSONAL);
        assertThat(panel.devices()).hasSize(1);
        assertThat(panel.devices().getFirst().capabilities()).containsExactly("LIST","SEND");
        assertThat(panel.bindings()).isEmpty();
        assertThat(directory.tenants()).isEmpty();
        assertThat(inbox.list("ALL",1,100).hasTeams()).isFalse();
        assertThatThrownBy(()->directory.scope(PERSONAL)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->devices.owner(PERSONAL)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->controller.list(team)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->packages.packages(team)).isInstanceOf(AccessDeniedException.class);
        assertThat(wetask.checkAccount(PERSONAL,device.id(),Map.of())).isEqualTo(new WeTaskAccounts.Status("DISABLED"));
        assertThat(series.plan(device.auth(),true).rules()).isEmpty();
        try (var ignored=ActorContext.bind(other)) {
            assertThat(controller.summary(PERSONAL)).isEmpty();
            assertThatThrownBy(()->devices.revoke(PERSONAL,device.id())).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->notifications.settings(PERSONAL,device.id())).isInstanceOf(AccessDeniedException.class);
        }
        join();
        assertThat(directory.tenants()).extracting(TeamDirectory.Tenant::id).containsExactly(team);
        assertThat(controller.available(PERSONAL)).isEqualTo(new Availability(true,true));
        assertThat(controller.summary(team)).extracting(Summary::id).containsExactly(device.id());
        assertThat(controller.summary(team).getFirst().capabilities()).contains("IMPORT");
        assertThat(devices.pairing(PERSONAL,"CLI").code()).hasSize(20);
        devices.revoke(team,device.id());
        assertThat(controller.available(PERSONAL)).isEqualTo(new Availability(true,false));
        assertThatThrownBy(()->queue.claim(device.auth())).isInstanceOf(SecurityException.class);
        assertThat(devices.pairing(team,"CLI").code()).hasSize(20);
    }

    private String newTeam() {
        try (var ignored=ActorContext.bind("default")) {
            var id=org.create(new TeamOrgService.CreateTenant("第二组",uuid(),true)).id();
            org.member(id,new TeamOrgService.EditMember(me,"新成员","MEMBER","","技术",
                    List.of(),"",true,List.of(),0,uuid(),true));
            return id;
        }
    }
    private void membership(String id,boolean enabled) {
        db.update("update team_member set version=version+1,enabled=? where tenant_id=? and username=?",enabled,id,me);
    }
    private String project(String id) {
        try (var ignored=ActorContext.bind("default")) {
            return org.project(id,new TeamOrgService.EditProject("","周会项目","",me,"项目进度","ACTIVE",
                    List.of(me),null,null,List.of(),0,0,uuid(),true)).id();
        }
    }
    private String list(String tenant,Desktop d) {
        return queue.submit(tenant,d.id(),new TeamDeviceQueue.Command(uuid(),true,"LIST","2026-03-20",
                null,null,null,null,false,false,null,null,null));
    }
    private void finishList(Desktop d,TeamDeviceQueue.Lease job) {
        var rows=List.of(Map.of("id","one","seriesId","weekly","title","开发周会","heldAt","2026-03-20T10:00:00+08:00"));
        results.submit(d.auth(),new TeamDeviceResults.Receipt(job.id(),job.lease(),"SUCCESS",
                json.valueToTree(Map.of("meetings",rows))));
    }
    @Test void oneAccountRevokesOnlyDepartedWorkAndCannotRouteJobsAcrossTeams() {
        var d=activate();
        join();
        var second=newTeam();
        var firstJob=list(team,d);
        var claim=queue.claim(d.auth()).job();
        assertThat(claim.id()).isEqualTo(firstJob);
        var stale=list(team,d);
        var live=list(second,d);
        assertThatThrownBy(()->queue.cancel(second,stale)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->queue.listing(PERSONAL,d.id(),firstJob)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->queue.listing(team,d.id(),live)).isInstanceOf(AccessDeniedException.class);
        membership(team,false);
        finishList(d,claim);
        queue.cleanup();
        assertThat(db.queryForObject("select state from team_device_job where id=?",String.class,stale)).isEqualTo("CANCELLED");
        assertThatThrownBy(()->controller.summary(team)).isInstanceOf(AccessDeniedException.class);
        devices.expire();
        var next=queue.claim(d.auth()).job();
        assertThat(next.id()).isEqualTo(live);
        finishList(d,next);
        assertThat(queue.listing(second,d.id(),live).items()).hasSize(1);
        assertThat(queue.panel(PERSONAL).jobs()).isEmpty();
        assertThat(db.queryForList("select state from team_device_job where id in (?,?)",String.class,firstJob,stale))
                .containsExactly("CANCELLED","CANCELLED");
        membership(team,true);
        assertThat(queue.panel(team).jobs()).isEmpty();
        assertThat(controller.summary(team)).extracting(Summary::id).containsExactly(d.id());
        var id=list(team,d);
        assertThat(queue.claim(d.auth()).job().id()).isEqualTo(id);
        devices.permissions(second,d.id(),d.fingerprint(),new Grants(false,false,false,1));
        assertThat(controller.summary(team).getFirst().capabilities()).isEmpty();
        assertThat(queue.claim(d.auth()).job()).isNull();
        devices.revoke(PERSONAL,d.id());
        assertThat(controller.summary(second).getFirst().state()).isEqualTo("REVOKED");
    }
    private String schedule(Desktop d,String tenant,String project,String source) {
        var rule=bindings.bind(tenant,d.id(),new TeamDeviceBindings.Bind(uuid(),true,source,"one","SERIES",project,""));
        series.edit(tenant,d.id(),rule,new TeamSeriesAutomation.Edit(uuid(),true,0,true,false,false,7,"提交进度"));
        db.update("update team_device_binding set auto_since=? where id=?",time(Instant.now().minusSeconds(1800)),rule);
        return rule;
    }
    @Test void identicalSeriesInTwoTeamsRotateAndNeverCrossPost() {
        var d=activate();
        join();
        var second=newTeam();
        var projectA=project(team);
        var projectB=project(second);
        var a=list(team,d);
        finishList(d,queue.claim(d.auth()).job());
        assertThatThrownBy(()->schedule(d,second,projectB,a)).isInstanceOf(IllegalStateException.class);
        var b=list(second,d);
        finishList(d,queue.claim(d.auth()).job());
        var first=schedule(d,team,projectA,a);
        var otherRule=schedule(d,second,projectB,b);
        var firstPass=series.plan(d.auth(),true);
        var secondPass=series.plan(d.auth(),true);
        assertThat(firstPass.rules()).hasSize(1);
        assertThat(secondPass.rules()).hasSize(1);
        assertThat(List.of(firstPass.rules().getFirst().id(),secondPass.rules().getFirst().id()))
                .containsExactlyInAnyOrder(first,otherRule);
        var at=Instant.now().minusSeconds(600);
        var ready=new TeamSeriesAutomation.Ready(first,1,"two","weekly","第二期周会",at,at.plusSeconds(90));
        series.ready(d.auth(),ready);
        assertThat(queue.panel(team).jobs()).extracting(TeamDeviceQueue.Job::kind).contains("IMPORT");
        assertThat(queue.panel(second).jobs()).extracting(TeamDeviceQueue.Job::kind).containsExactly("LIST");
        assertThatThrownBy(()->bindings.remove(second,d.id(),first,new TeamDeviceBindings.Remove(uuid(),true)))
                .isInstanceOf(AccessDeniedException.class);
        membership(team,false);
        assertThatThrownBy(()->series.ready(d.auth(),ready)).isInstanceOf(AccessDeniedException.class);
        assertThat(queue.claim(d.auth()).job()).isNull();
        assertThat(series.plan(d.auth(),true).rules()).extracting(TeamSeriesAutomation.Rule::id).containsExactly(otherRule);
        membership(team,true);
        assertThat(series.plan(d.auth(),true).rules()).extracting(TeamSeriesAutomation.Rule::id).containsExactly(otherRule);
    }
    @Test void minutesWorkerSelectsTheApprovedContextAndRejectsAnObsoleteLease() {
        var d=activate();
        join();
        var second=newTeam();
        String old=notes.request(team,d.id(),"季度进展");
        membership(team,false);
        String id=notes.request(second,d.id(),"周会纪要");
        var job=notes.claim(d.auth(),queue.claim(d.auth())).job();
        assertThat(job.id()).isEqualTo(id).isNotEqualTo(old);
        membership(second,false);
        var receipt=new TeamDeviceResults.Receipt(id,job.lease(),"SUCCESS",json.valueToTree(Map.of("text","待核对")));
        assertThatThrownBy(()->notes.accept(d.auth(),receipt)).isInstanceOf(AccessDeniedException.class);
        assertThat(controller.summary(PERSONAL).getFirst().state()).isEqualTo("ACTIVE");
    }

    @Test void schemaIsReplayableAndNeverAllowsAmbiguousOwners() {
        var d=activate();
        join();
        var enrolled=devices.pair(new Enrol(devices.pairing(team,"CLI").code(),"公司电脑",
                hash(uuid()).substring(0,43),List.of("LIST","IMPORT"),List.of(),"CLI",true));
        // Reproduce an existing standard helper paired under the previous schema.
        db.update("update team_device set personal_owner=null, tenant_id=?,member_version=? where id=?",
                team,devices.owner(team).member(),d.id());
        var migration=new ResourceDatabasePopulator(new ClassPathResource("team-devices.sql"));
        migration.execute(db.getDataSource());
        migration.execute(db.getDataSource());
        assertThat(queue.claim(d.auth()).grants()).isEqualTo(new Grants(true,true,true,1));
        assertThat(controller.summary(PERSONAL)).extracting(Summary::id).containsExactlyInAnyOrder(d.id(),enrolled.deviceId());
        assertThat(controller.summary(team)).extracting(Summary::id).containsExactlyInAnyOrder(d.id(),enrolled.deviceId());
        assertThat(devices.lookup(d.id(),false).owner().tenant()).isEqualTo(PERSONAL);
        assertThatThrownBy(()->db.update("update team_device set personal_owner=null where id=?",d.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->db.update("update team_device set personal_owner=? where id=?",other,d.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->db.update("update team_device set tenant_id=? where id=?",team,enrolled.deviceId()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void challengeProofForeclosesReplayAndSessionRotationDisablesAccess() {
        String code="ABCDEFGHIJKLMNOPQRST",digest=hash(code);
        assertThatThrownBy(()->devices.quickPair(PERSONAL,digest,hash(digest+":user:"+other)))
                .isInstanceOf(IllegalArgumentException.class);
        devices.quickPair(PERSONAL,digest,hash(digest+":user:"+me));
        var device=enroll(code);
        devices.approve(PERSONAL,device.id(),device.fingerprint(),new Grants(false,false,true,0));
        assertThat(devices.browserDevice(null,hash(browserKey(device.secret())))).isPresent();
        assertThat(notifications.poll(device.auth()).enabled()).isFalse();
        var settings=notifications.configure(PERSONAL,device.id(),Map.of("confirmed",true,
                "enabled",true,"fingerprint",device.fingerprint(),"version",0));
        assertThat(settings.enabled()).isTrue();
        assertThat(notifications.poll(device.auth()).notice()).isNull();
        notifications.test(PERSONAL,device.id(),Map.of("confirmed",true,"fingerprint",device.fingerprint(),"version",1));
        assertThat(notifications.poll(device.auth()).notice().kind()).isEqualTo("TEST");
        db.update("update user_account set session_version=session_version+1 where username=?",me);
        assertThat(devices.browserDevice(null,hash(browserKey(device.secret())))).isEmpty();
        assertThatThrownBy(()->notifications.poll(device.auth())).isInstanceOf(SecurityException.class);
        devices.expire();
        assertThat(controller.available(PERSONAL).paired()).isFalse();
        assertThat(db.queryForList("select 1 from team_desktop_notice where device_id=?",device.id())).isEmpty();
    }

    @Test void personalQueuePreservesRequestIdentityAndCannotImportIntoAnyOrganization() {
        var d=activate();
        var read=new TeamDeviceQueue.Command(uuid(),true,"LIST","2026-03-20",null,null,null,null,false,false,null,null,null);
        var job=queue.submit(PERSONAL,d.id(),read);
        assertThat(queue.submit(PERSONAL,d.id(),read)).isEqualTo(job);
        var claim=queue.claim(d.auth(),true,true).job();
        var rows=List.of(Map.of("id","mtg-1","title","私人会议","heldAt","2026-03-20T10:00:00+08:00"));
        results.submit(d.auth(),new TeamDeviceResults.Receipt(job,claim.lease(),"SUCCESS",
                json.valueToTree(Map.of("meetings",rows))));
        assertThat(queue.panel(PERSONAL).jobs().getFirst().meetings().getFirst().title()).isEqualTo("私人会议");
        assertThat(queue.listing(PERSONAL,d.id(),job).items()).hasSize(1);
        var send=new TeamDeviceQueue.Command(uuid(),true,"SEND",null,null,null,null,null,false,false,"peers","机密内容",null);
        var sendJob=queue.submit(PERSONAL,d.id(),send);
        assertThat(queue.submit(PERSONAL,d.id(),send)).isEqualTo(sendJob);
        assertThatThrownBy(()->queue.submit(PERSONAL,d.id(),new TeamDeviceQueue.Command(send.requestId(),true,
                "SEND",null,null,null,null,null,false,false,"peers","修改后的内容",null))).isInstanceOf(IllegalStateException.class);
        try (var ignored=ActorContext.bind(other)) {
            assertThatThrownBy(()->queue.listing(PERSONAL,d.id(),job)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->queue.cancel(PERSONAL,sendJob)).isInstanceOf(AccessDeniedException.class);
        }
        queue.cancel(PERSONAL,sendJob);
        assertThat(queue.claim(d.auth()).job()).isNull();
        assertThatThrownBy(()->queue.submit(PERSONAL,d.id(),new TeamDeviceQueue.Command(
                uuid(),true,"IMPORT",null,job,"mtg-1","p","",true,false,null,null,null)))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(db.queryForList("select * from personal_device_event where username=?",me).toString())
                .contains("QUEUE_SEND","DEVICE_CANCELLED").doesNotContain("机密内容","私人会议",d.secret());
        assertThat(db.queryForList("select 1 from team_event where actor=?",me)).isEmpty();
    }

    @Test void personalBrowserConsentAndLearnedSystemsArePrivateAndPinned() {
        assertThatThrownBy(()->governance.startBrowser(PERSONAL,TeamGovernance.EXECUTION,"browser_goal_next"))
                .isInstanceOf(AccessDeniedException.class);
        var d=activate();
        var url="https://ledger.example.org/reports";
        var once=new CrewDesktop.Consent(PERSONAL,url,List.of("BROWSER"),true,d.id(),1L);
        browser.requireCurrent(once);
        var catalog=systems.list(PERSONAL);
        assertThatThrownBy(()->systems.save(PERSONAL,new CrewSystems.Save(catalog.revision(),true,d.id(),1L,
                "企业工单","查待办","WETASK","",List.of("WETASK"),null))).isInstanceOf(AccessDeniedException.class);
        var saved=systems.save(PERSONAL,new CrewSystems.Save(catalog.revision(),true,d.id(),1L,
                "报表","汇总月度明细","WEB",url,List.of("BROWSER_GOAL"),null));
        var site=saved.systems().getFirst();
        assertThat(site.active()).isTrue();
        var scope=systems.require(PERSONAL,saved.revision(),d.id(),1L);
        systems.learn(PERSONAL,scope,hash("report"),"查询",List.of(new CrewSystems.Route(site.id(),List.of("click:"+hash("enter")))));
        assertThat(systems.list(PERSONAL).skills()).hasSize(1);
        try (var call=governance.startBrowser(PERSONAL,TeamGovernance.EXECUTION,"browser_goal_next")) {
            call.success();
        }
        assertThat(db.queryForObject("select outcome from personal_browser_call where username=?",String.class,me)).isEqualTo("OK");
        var memory=new CrewDesktop.Consent(PERSONAL,saved.revision(),List.of(WebObjective.MEMORY),true,d.id(),1L);
        browser.requireCurrent(memory);
        Map<String,Object> model=Map.of("executor","direct-api-v2","tools",List.of());
        try (var permit=tasks.authorizeBrowserSystems(memory,model)) { permit.success(); }
        assertThatThrownBy(()->tasks.authorizeSystems(PERSONAL,model)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->governance.startBrowser(PERSONAL,TeamGovernance.CHAT,"chat")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->governance.start(PERSONAL,TeamGovernance.CHAT,"chat")).isInstanceOf(AccessDeniedException.class);
        try (var ignored=ActorContext.bind(other)) {
            assertThat(systems.list(PERSONAL).systems()).isEmpty();
            assertThatThrownBy(()->browser.requireCurrent(once)).isInstanceOf(IllegalStateException.class).hasMessageContaining("授权浏览器");
        }
        join();
        var target=new TeamCrewTasks.Target(team,uuid(),1,"REVIEW");
        var report=new TeamCrewReports.Grant(team,uuid(),1,"MEMBER","team.get_overview");
        assertThatThrownBy(()->new CrewJobs.Request(null,target,null,null,null,once)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new CrewJobs.Request(null,null,report,null,null,memory)).isInstanceOf(IllegalArgumentException.class);
        assertThat(systems.list(team).systems()).isEmpty();
        assertThat(systems.list(PERSONAL).skills()).hasSize(1);
        devices.permissions(PERSONAL,d.id(),d.fingerprint(),new Grants(true,false,false,1));
        assertThat(systems.list(PERSONAL).systems().getFirst().active()).isFalse();
        assertThatThrownBy(()->browser.requireCurrent(once)).isInstanceOf(IllegalStateException.class).hasMessageContaining("授权浏览器");
        assertThatThrownBy(()->governance.startBrowser(PERSONAL,TeamGovernance.EXECUTION,"browser_goal_next"))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(db.queryForObject("select count(*) from personal_browser_call where username=?",Integer.class,me)).isEqualTo(2);
    }

    @Autowired PersonalAgenda agenda;
    @Autowired TeamMeetings meetings;

    @Test void privateCalendarUsesLiveMembershipAndDoesNotReadATranscriptOrStartADeviceJob() {
        var question=new PersonalAgenda.Query("2026-03-20有哪些会议");
        assertThat(agenda.read(question).days()).containsExactly("2026-03-20");
        assertThat(agenda.read(new PersonalAgenda.Query("下周的会议")).days()).hasSize(7);
        assertThatThrownBy(()->agenda.read(new PersonalAgenda.Query("2026-02-30会议")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(agenda.read(question).result().items()).isEmpty();
        join();
        var second=newTeam();
        for (var id:List.of(team,second)) {
            var project=project(id);
            meetings.create(id,new TeamMeetings.Request(uuid(),"",project,"观点：只保留在原会议",false,"Asia/Shanghai",
                    "项目进展会","",List.of(me),false,Instant.parse("2026-03-20T02:00:00Z")),null);
        }
        var rows=agenda.read(question).result().items();
        assertThat(rows).hasSize(2).allMatch(row->row.meetingId().isEmpty() && row.title().equals("项目进展会"));
        assertThat(agenda.read(new PersonalAgenda.Query("2026-03-20关于评审的会议")).result().items()).isEmpty();
        assertThat(queue.panel(PERSONAL).jobs()).isEmpty();
        membership(team,false);
        assertThat(agenda.read(question).result().items()).hasSize(1);
        try (var ignored=ActorContext.bind(other)) {
            assertThat(agenda.read(question).result().items()).isEmpty();
        }
    }

    @Test void privateReadsCoalesceAcrossTabsAndCannotReuseRevokedOrTeamReceipts() {
        var d=activate();
        var day=new PersonalAgenda.Day(uuid(),true,"2026-03-20",d.id(),d.fingerprint(),1,false);
        var refresh=new PersonalAgenda.Day(uuid(),true,day.date(),d.id(),d.fingerprint(),1,true);
        assertThatThrownBy(()->agenda.day(new PersonalAgenda.Day(uuid(),false,day.date(),d.id(),d.fingerprint(),1,false)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->agenda.day(new PersonalAgenda.Day(uuid(),true,day.date(),d.id(),"wrong",1,false)))
                .isInstanceOf(AccessDeniedException.class);
        var id=agenda.day(day).get("id");
        assertThat(agenda.day(refresh)).containsEntry("id",id);
        var active=queue.claim(d.auth()).job();
        assertThat(active.id()).isEqualTo(id);
        assertThat(agenda.day(refresh)).containsEntry("id",id);
        finishList(d,active);
        assertThat(agenda.day(new PersonalAgenda.Day(uuid(),true,day.date(),d.id(),d.fingerprint(),1,false)))
                .containsEntry("id",id);
        assertThat(queue.listing(PERSONAL,d.id(),id).items()).hasSize(1);
        try (var ignored=ActorContext.bind(other)) {
            assertThatThrownBy(()->agenda.day(day)).isInstanceOf(AccessDeniedException.class);
        }
        join();
        var teamJob=list(team,d);
        finishList(d,queue.claim(d.auth()).job());
        assertThat(queue.listing(team,d.id(),teamJob).items()).hasSize(1);
        assertThat(queue.panel(PERSONAL).jobs()).hasSize(1);
        devices.permissions(team,d.id(),d.fingerprint(),new Grants(false,false,false,1));
        assertThatThrownBy(()->agenda.day(refresh)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->queue.listing(PERSONAL,d.id(),id)).isInstanceOf(AccessDeniedException.class);
        devices.permissions(PERSONAL,d.id(),d.fingerprint(),new Grants(true,false,false,2));
        assertThatThrownBy(()->queue.listing(team,d.id(),teamJob)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->agenda.day(day)).isInstanceOf(AccessDeniedException.class);
        var fresh=agenda.day(new PersonalAgenda.Day(uuid(),true,day.date(),d.id(),d.fingerprint(),3,false));
        assertThat(fresh.get("id")).isNotIn(id,teamJob);
    }
}
