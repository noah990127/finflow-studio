package com.finflow.studio.teamops;

import com.finflow.studio.assistant.AssistantCanvasController;
import com.finflow.studio.assistant.AssistantService;
import com.finflow.studio.assistant.CanvasReviews;
import com.finflow.studio.auth.*;
import com.finflow.studio.project.ProjectService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.IntStream;

import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:desktop-notices;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.teamops.scan-start-ms=3600000",
        "finflow.teamops.devices-enabled=true","finflow.storage.root=./target/desktop-notices"
})
@AutoConfigureMockMvc
class DesktopNotificationsTest extends TeamDatabaseTest {
    @Autowired DesktopNotifications push;
    @Autowired TeamDevices devices;
    @Autowired FixedAccountService accounts;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    @Autowired TeamNotices notices;
    @Autowired ProjectService projects;
    @Autowired AssistantService assistant;
    @Autowired AssistantCanvasController canvas;
    @Autowired CanvasReviews reviews;
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired SessionTokenService tokens;
    ActorContext.Scope current;
    String tenant,project,employee;
    Client desktop;

    record Client(String id,String auth,String fingerprint) {
        Map<String,Object> grant(boolean enabled,int version) {
            return Map.of("fingerprint",fingerprint,"version",version,"confirmed",true,"enabled",enabled);
        }
        Map<String,Object> test(int version) {
            return Map.of("fingerprint",fingerprint,"version",version,"confirmed",true);
        }
    }

    @BeforeEach void start() {
        current=ActorContext.bind("default");
        tenant=org.create(new CreateTenant("协同测试",uuid(),true)).id();
        employee=accounts.accept(accounts.invite("u"+uuid(),false).token(),uuid());
        org.member(tenant,new EditMember(employee,"同事","MEMBER","","技术",List.of(),"",true,List.of(),0,uuid(),true));
        project=org.project(tenant,new EditProject("","研发","","default","计划","ACTIVE",List.of(employee),
                null,null,List.of(),0,0,uuid(),true)).id();
        desktop=pair(employee);
    }
    @AfterEach void close() { current.close(); }

    private Client pair(String user) {
        try (var ignored=ActorContext.bind(user)) {
            var secret=hash(uuid()).substring(0,43);
            var d=devices.pair(new Enrol(devices.pairing(tenant,null).code(),"个人电脑",secret,
                    List.of("LIST","IMPORT"),List.of(),"CLI",true));
            devices.approve(tenant,d.deviceId(),d.fingerprint(),new Grants(false,false,false,0));
            return new Client(d.deviceId(),"Bearer "+d.deviceId()+"."+secret,d.fingerprint());
        }
    }

    private void enable(Client device,String actor) {
        try (var ignored=ActorContext.bind(actor)) {
            assertThat(push.settings(tenant,device.id).supported()).isFalse();
            assertThatThrownBy(()->push.configure(tenant,device.id,device.grant(true,0))).isInstanceOf(IllegalArgumentException.class);
            assertThat(push.poll(device.auth).enabled()).isFalse();
            var settings=push.configure(tenant,device.id,device.grant(true,0));
            assertThat(settings.enabled()).isTrue();
            assertThat(settings.version()).isOne();
            assertThat(settings.lastPollAt()).isNotNull();
        }
    }

    private static Map<String,Object> receipt(DesktopNotifications.Notice n,String result) {
        return Map.of("id",n.id(),"lease",n.lease(),"outcome",result);
    }

    private String assign(String recipient) {
        return tasks.create(tenant,new TaskModels.Input("保密的任务标题","保密的说明","",project,null,List.of(),recipient,
                "default",List.of(),"P1",Instant.now().plusSeconds(84600),"整理数据",null,null,uuid(),true)).task().id;
    }

    @Test void groupedAlertsDoNotMarkReadAndCannotCrossDevicesOrSurviveRevocation() throws Exception {
        assign(employee);
        enable(desktop,employee);
        assertThat(push.poll(desktop.auth).notice()).isNull();
        var second=pair(employee);
        enable(second,employee);
        var other=pair("default");
        enable(other,"default");
        String task=assign(employee);
        assign(employee);
        assertThat(push.poll(other.auth).notice()).isNull();
        assertThatThrownBy(()->push.settings(tenant,desktop.id)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->push.configure(tenant,desktop.id,desktop.grant(false,1))).isInstanceOf(AccessDeniedException.class);
        DesktopNotifications.Notice notice;
        try (var pool=Executors.newFixedThreadPool(6)) {
            var futures=IntStream.range(0,6).mapToObj(i->pool.submit(()->push.poll(desktop.auth).notice())).toList();
            var received=new ArrayList<DesktopNotifications.Notice>();
            for (var future:futures) {
                var item=future.get(20,TimeUnit.SECONDS);
                if (item!=null) received.add(item);
            }
            assertThat(received).hasSize(1);
            notice=received.getFirst();
        }
        assertThat(notice.kind()).isEqualTo("TEAM");
        assertThat(json.writeValueAsString(notice)).doesNotContain(task,"保密",employee,tenant,project);
        assertThat(db.queryForObject("select count(*) from team_desktop_notice_item where device_id=?",Integer.class,desktop.id)).isEqualTo(2);
        var seen=receipt(notice,"SHOWN");
        assertThatThrownBy(()->push.receipt(second.auth,seen)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(()->push.receipt(desktop.auth,receipt(notice,"VIEWED"))).isInstanceOf(SecurityException.class);
        push.receipt(desktop.auth,seen);
        push.receipt(desktop.auth,seen);
        assertThatThrownBy(()->push.receipt(desktop.auth,receipt(notice,"FAILED"))).isInstanceOf(SecurityException.class);
        assertThat(push.poll(desktop.auth).notice()).isNull();
        var otherNotice=push.poll(second.auth).notice();
        assertThat(otherNotice.id()).isNotEqualTo(notice.id());
        try (var ignored=ActorContext.bind(employee)) {
            assertThat(notices.inbox(tenant,1,15,true).unread()).isGreaterThanOrEqualTo(3);
            var settings=push.settings(tenant,desktop.id);
            assertThat(settings.lastOutcome()).isEqualTo("SHOWN");
            assertThat(settings.lastKind()).isEqualTo("WORK");
            assertThat(settings.lastReceiptAt()).isNotNull();
            assertThatThrownBy(()->push.configure(tenant,second.id,second.grant(false,0))).isInstanceOf(IllegalArgumentException.class);
            push.configure(tenant,second.id,second.grant(false,1));
            assertThatThrownBy(()->push.receipt(second.auth,receipt(otherNotice,"SHOWN"))).isInstanceOf(SecurityException.class);
            assertThat(push.poll(second.auth).notice()).isNull();
            assertThat(db.queryForList("select * from team_desktop_notice_item where device_id=?",second.id)).isEmpty();
            push.configure(tenant,second.id,second.grant(true,2));
            assertThat(push.poll(second.auth).notice()).isNull();
            devices.revoke(tenant,desktop.id);
        }
        assertThatThrownBy(()->push.poll(desktop.auth)).isInstanceOf(SecurityException.class);
        assertThat(db.queryForList("select * from team_desktop_notice where device_id=?",desktop.id)).isEmpty();
        assertThat(db.queryForList("select * from team_desktop_delivery where device_id=?",desktop.id)).isEmpty();
    }

    @Test void lostReceiptKeepsStableIdButRenewsLeaseAndRechecksUnreadAndMembership() {
        enable(desktop,employee);
        assign(employee);
        var first=push.poll(desktop.auth).notice();
        expireLease(first);
        assertThatThrownBy(()->push.receipt(desktop.auth,receipt(first,"SHOWN"))).isInstanceOf(SecurityException.class);
        var retry=push.poll(desktop.auth).notice();
        assertThat(retry.id()).isEqualTo(first.id());
        assertThat(retry.lease()).isNotEqualTo(first.lease());
        assertThatThrownBy(()->push.receipt(desktop.auth,receipt(first,"SHOWN"))).isInstanceOf(SecurityException.class);
        push.receipt(desktop.auth,receipt(retry,"FAILED"));
        assertThat(push.poll(desktop.auth).notice()).isNull();
        expireLease(first);
        var third=push.poll(desktop.auth).notice();
        assertThat(third.id()).isEqualTo(first.id());
        try(var ignored=ActorContext.bind(employee)) {
            notices.read(tenant,new TeamNotices.Read(null,uuid()));
        }
        expireLease(third);
        assertThat(push.poll(desktop.auth).notice()).isNull();
        assign(employee);
        db.update("update team_member set version=version+1,enabled=false where tenant_id=? and username=?",tenant,employee);
        assertThat(push.poll(desktop.auth).notice()).isNull();
        run(employee,false,"SUCCEEDED",0);
        assertThat(push.poll(desktop.auth).notice().kind()).isEqualTo("DRAFT");
    }

    @Test void oneDesktopReceivesOtherTeamsAndRechecksMembershipBeforeRetry() {
        var first=tenant;
        var firstProject=project;
        tenant=org.create(new CreateTenant("新团队",uuid(),true)).id();
        org.member(tenant,new EditMember(employee,"同事","MEMBER","","技术",List.of(),"",true,List.of(),0,uuid(),true));
        project=org.project(tenant,new EditProject("","实验","","default","目标","ACTIVE",List.of(employee),
                null,null,List.of(),0,0,uuid(),true)).id();
        enable(desktop,employee);
        assign(employee);
        var notice=push.poll(desktop.auth).notice();
        assertThat(notice.kind()).isEqualTo("TEAM");
        expireLease(notice);
        db.update("update team_member set version=version+1,enabled=false where tenant_id=? and username=?",tenant,employee);
        assertThat(push.poll(desktop.auth).notice()).isNull();
        try (var ignored=ActorContext.bind(employee)) {
            assertThatThrownBy(()->push.settings(tenant,desktop.id)).isInstanceOf(AccessDeniedException.class);
            assertThat(push.settings(first,desktop.id).enabled()).isTrue();
            assertThat(push.settings(PERSONAL,desktop.id).enabled()).isTrue();
        }
        tenant=first;
        project=firstProject;
        assign(employee);
        var next=push.poll(desktop.auth).notice();
        assertThat(next.kind()).isEqualTo("TEAM");
        assertThat(next.id()).isNotEqualTo(notice.id());
    }

    private void expireLease(DesktopNotifications.Notice notice) {
        db.update("update team_desktop_delivery set due_at=current_timestamp-interval '1' second where id=?",notice.id());
    }

    private String run(String actor,Boolean daily,String state,int days) {
        try(var ignored=ActorContext.bind(actor)) {
            var session=assistant.createSession(projects.create("个人项目","").id(),"总结").id();
            var id=uuid();
            db.update("""
                    insert into assistant_crew_run(id,session_id,owner_id,request_id,request_hash,name,title,members_json,
                        crew_json,input_text,outputs_json,completed,total,status,created_at,daily_seen,notice_ready_at)
                    values(?,?,?,?,?,'组员','私人标题','[]','{}','私人内容','[]',1,1,?,current_timestamp,?,?)
                    """,id,session,actor,uuid(),uuid(),state,daily,time(Instant.now().minusSeconds(86400L*days)));
            return id;
        }
    }

    @Test void employeeHashFromOneWorkspaceCannotQualifyAnotherWorkspacesAlert(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        var other=org.create(new CreateTenant("其他工作组",uuid(),true)).id();
        org.member(other,new EditMember(employee,"同事","MEMBER","","技术",List.of(),"",true,List.of(),0,uuid(),true));
        var file=tmp.resolve("policy.json");
        java.nio.file.Files.writeString(file,json.writeValueAsString(Map.of("tenants",Map.of(
                tenant,Map.of("wetaskToken",uuid(),"wetaskWorkspace",true,"people",Map.of(employee,Map.of("employeeId","north7"))),
                other,Map.of("wetaskToken",uuid(),"wetaskWorkspace",true,"people",Map.of(employee,Map.of("employeeId","south9")))))));
        var identity=new WeTaskInbox(new EnterprisePolicy(file.toString(),json),db,null,null);
        var service=new DesktopNotifications(db,devices,notices,identity);
        enable(desktop,employee);
        var id=run(employee,null,"SUCCEEDED",0);
        db.update("""
                insert into assistant_crew_wetask_session(session_id,project_id,owner_id,tenant_id,employee_hash,project_key,external_id)
                select s.id,s.project_id,r.owner_id,?,?,'project','ticket' from assistant_crew_run r
                  join assistant_session s on s.id=r.session_id where r.id=?
                """,other,hash("north7"),id);
        assertThat(service.poll(desktop.auth).notice()).isNull();
        db.update("update assistant_crew_wetask_session set employee_hash=? where owner_id=?",hash("south9"),employee);
        var alert=service.poll(desktop.auth).notice();
        assertThat(alert.kind()).isEqualTo("AI");
        expireLease(alert);
        db.update("update team_member set enabled=false where tenant_id=? and username=?",other,employee);
        assertThat(service.poll(desktop.auth).notice()).isNull();
    }

    @Test void closedBrowserStillReceivesUnseenResultsAndExpiryIsEnforced() {
        enable(desktop,employee);
        db.update("update team_desktop_notice set enabled_since=current_timestamp-interval '10' day where device_id=?",desktop.id);
        db.update("update team_notice set read_at=current_timestamp where tenant_id=?",tenant);
        run(employee,false,"SUCCEEDED",8);
        run("default",false,"SUCCEEDED",0);
        run(employee,true,"SUCCEEDED",0);
        run(employee,false,"CANCELED",0);
        assertThat(push.poll(desktop.auth).notice()).isNull();
        var draft=run(employee,false,"FAILED",6);
        var first=push.poll(desktop.auth).notice();
        assertThat(first.kind()).isEqualTo("DRAFT");
        db.update("update assistant_crew_run set daily_seen=true where id=?",draft);
        expireLease(first);
        assertThat(push.poll(desktop.auth).notice()).isNull();
        run(employee,null,"SUCCEEDED",0);
        var ai=push.poll(desktop.auth).notice();
        assertThat(ai.kind()).isEqualTo("AI");
        push.receipt(desktop.auth,receipt(ai,"SHOWN"));
        assertThat(push.poll(desktop.auth).notice()).isNull();
        db.update("update team_desktop_delivery set expires_at=current_timestamp where device_id=?",desktop.id);
        push.purge();
        assertThat(db.queryForList("select * from team_desktop_notice_item where device_id=?",desktop.id)).isEmpty();
    }

    @Test void sharedExcerptsAreOnlyAlertedToReviewParticipants() throws Exception {
        var owner=pair("default");
        enable(desktop,employee);
        var session=assistant.createSession(projects.create("本人草稿","").id(),"评审").id();
        var runId=uuid();
        var open=new AssistantCanvasController.Open(session,uuid(),null,null);
        db.update("""
                insert into assistant_run(id,session_id,plan_id,idempotency_key,trace_id,status,created_at)
                values(?,?,?,?,?,'SUCCEEDED',current_timestamp)
                """,runId,session,uuid(),uuid(),uuid());
        db.update("""
                insert into assistant_message(id,session_id,role,content,trace_id,created_at)
                values(?,?,'ASSISTANT',?,?,current_timestamp)
                """,open.messageId(),session,"正文内容",runId);
        var doc=canvas.open(open);
        var share=reviews.share(doc.resourceId(),new CanvasReviews.Request(uuid(),1,0,"正文","核对",tenant,project,employee,null,true));
        var alert=push.poll(desktop.auth).notice();
        assertThat(alert.kind()).isEqualTo("REVIEW");
        push.receipt(desktop.auth,receipt(alert,"SHOWN"));
        enable(owner,"default");
        assertThat(push.poll(owner.auth).notice()).isNull();
        try (var ignored=ActorContext.bind(employee)) {
            reviews.decide(share.id(),new CanvasReviews.Decision("REPLY","一致",true));
        }
        var feedback=push.poll(owner.auth).notice();
        assertThat(feedback.kind()).isEqualTo("REVIEW");
        reviews.decide(share.id(),new CanvasReviews.Decision("CLOSE",null,true));
        expireLease(feedback);
        assertThat(push.poll(owner.auth).notice()).isNull();
    }

    @Test void officeInviteIsAGenericTeamHintFencedByLiveRoom() {
        enable(desktop,employee);
        var owner=pair("default");
        enable(owner,"default");
        var mine=projects.create("个人项目","").id();
        String file=uuid(),room=uuid();
        db.update("""
                insert into file_resource(id,project_id,name,media_type,status,current_version,created_at,updated_at)
                values(?,?,'敏感文件.docx','application/octet-stream','READY',1,current_timestamp,current_timestamp)
                """,file,mine);
        db.update("""
                insert into office_live(id,kind,resource_id,live_resource,title,owner_id,tenant_id,project_id,version,
                    base_version,generation,state,expires_at)
                values(?,'files',?,?,'敏感文件.docx','default',?,?,1,1,1,'ACTIVE',current_timestamp+interval '1' hour)
                """,room,file,"files/"+file,tenant,project);
        for (var user:List.of("default",employee))
            db.update("insert into office_live_member(room_id,username) values(?,?)",room,user);
        assertThat(push.poll(owner.auth).notice()).isNull();
        var invite=push.poll(desktop.auth).notice();
        assertThat(invite.kind()).isEqualTo("TEAM");
        assertThat(invite.toString()).doesNotContain(file,room,"敏感文件");
        expireLease(invite);
        db.update("update office_live set state='CLOSED',live_resource=null where id=?",room);
        assertThat(push.poll(desktop.auth).notice()).isNull();
    }

    @Test void onlyAnAuthenticatedDeviceCanPollAndOnlyWebCanGrantAndTest() throws Exception {
        var url="/api/teamops/"+tenant+"/devices/"+desktop.id+"/notifications";
        var poll="/device/teamops/notifications/poll";
        var cookie=new Cookie(AuthController.COOKIE_NAME,tokens.issue(employee));
        mvc.perform(post(url).contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
        for (String body:List.of("{\"other\":true}","{} {}","null"))
            mvc.perform(post(poll).header("Authorization",desktop.auth).contentType("application/json").content(body))
                    .andExpect(status().is4xxClientError());
        mvc.perform(post(poll).cookie(cookie).header("Cookie","irrelevant").header("Authorization",desktop.auth)
                .contentType("application/json").content("{}")).andExpect(status().is4xxClientError());
        mvc.perform(post(poll).header("Origin","https://example.invalid").header("Authorization",desktop.auth)
                .contentType("application/json").content("{}")).andExpect(status().is4xxClientError());
        mvc.perform(post(poll).header("Authorization",desktop.auth).contentType("application/json").content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
        mvc.perform(get(url).cookie(cookie)).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.supported").value(true));
        mvc.perform(post(url).cookie(cookie).contentType("application/json").content(json.writeValueAsString(desktop.grant(true,0))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true));
        mvc.perform(post(url+"/test").cookie(cookie).contentType("application/json").content(json.writeValueAsString(desktop.test(1))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(true));
        try (var ignored=ActorContext.bind(employee)) {
            assertThatThrownBy(()->push.test(tenant,desktop.id,desktop.test(1))).isInstanceOf(RateLimitException.class);
        }
        var item=push.poll(desktop.auth).notice();
        assertThat(item.kind()).isEqualTo("TEST");
        mvc.perform(post("/device/teamops/notifications/receipt").header("Authorization",desktop.auth)
                .contentType("application/json").content(json.writeValueAsString(receipt(item,"SHOWN"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(true));
        mvc.perform(get(url).cookie(cookie)).andExpect(status().isOk()).andExpect(jsonPath("$.lastKind").value("TEST"))
                .andExpect(jsonPath("$.lastOutcome").value("SHOWN"));
    }
}
