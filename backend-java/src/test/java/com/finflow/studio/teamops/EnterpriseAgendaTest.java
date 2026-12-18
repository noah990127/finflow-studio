package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.AuthController;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.auth.SessionTokenService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:enterprise-agenda;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.auth.default-username=default",
        "finflow.auth.default-password=agenda-test-password", "finflow.storage.root=./target/agenda-test-storage",
        "finflow.teamops.scan-start-ms=3600000"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EnterpriseAgendaTest extends TeamDatabaseTest {
    private static final String WELINK = UUID.randomUUID().toString();
    private static final String OUTLOOK = UUID.randomUUID().toString();
    private static final String OTHER = UUID.randomUUID().toString();
    private static final String MEETINGS = "/internal/teamops/dept/welink/meetings";
    private static final String CALENDAR = "/internal/teamops/dept/outlook/calendar";
    private static final String TRANSCRIPT = """
            {"externalId":"wl-1","hostEmployeeId":"001","participantEmployeeIds":["002"],
             "title":"例会","transcript":"行动项：明天16:30前提交周报","heldAt":"2026-12-14T20:00:00Z",
             "timeZone":"Asia/Shanghai","consent":true}
            """;
    private static final String EVENT = """
            {"externalId":"cal-A","organizerEmployeeId":"001","version":1,"cancelled":false,
             "title":"日程标题","startsAt":"2099-01-02T09:00:00Z","endsAt":"2099-01-02T10:00:00Z",
             "timeZone":"Asia/Shanghai"}
            """;

    @DynamicPropertySource
    static void connectors(DynamicPropertyRegistry registry) throws IOException {
        var file = Files.createTempFile("agenda", ".json");
        file.toFile().deleteOnExit();
        Files.writeString(file, """
                {"tenants":{
                  "dept":{"welinkToken":"%s","outlookToken":"%s","people":{
                    "default":{"employeeId":"001","email":"host@example.test"},
                    "peer":{"employeeId":"002","email":"peer@example.test"},
                    "scheduler":{"employeeId":"004","email":"scheduler@example.test"},
                    "leader":{"employeeId":"005","email":"leader@example.test"},
                    "former":{"employeeId":"003","email":"former@example.test"}}},
                  "other":{"welinkToken":"%s","people":{"default":{"employeeId":"001"}}}
                }}
                """.formatted(WELINK, OUTLOOK, OTHER));
        registry.add("finflow.teamops.connectors", file::toString);
    }

    @Autowired JdbcClient jdbc;
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired SessionTokenService tokens;
    @Autowired TeamMeetings meetings;
    @Autowired TaskService tasks;
    @Autowired TeamStaffing staffing;
    @Autowired ObjectMapper json;
    @Value("${local.server.port}") int port;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeAll void seed() {
        try (var ignored = ActorContext.bind("default")) {
            for (String tenant : List.of("dept", "other")) {
                jdbc.sql("""
                        insert into team_tenant(id,name,created_by,created_at,bootstrap_request)
                        values(?,?,'default',current_timestamp,?)
                        """).params(tenant, tenant, tenant).update();
                jdbc.sql("""
                        insert into team_member(tenant_id,username,display_name,role,position_name,enabled,version)
                        values(?,'default','主持人','ADMIN','',true,1)
                        """).param(tenant).update();
            }
            for (String user : List.of("peer", "former", "unmapped", "leader")) {
                accounts.accept(accounts.invite(user, false).token(), "Agenda-test-password");
                org.member("dept", new TeamOrgService.EditMember(user, user, "LEADER", "", "", List.of(), "",
                        true, List.of(), 0, "add-" + user, true));
            }
        }
    }

    @AfterAll void close() { client.close(); }

    private JsonNode send(HttpRequest.Builder request, int status) throws IOException, InterruptedException {
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return json.readTree(response.body());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
    }

    private JsonNode post(String path, String token, String body, int status) throws Exception {
        var request = request(path).header("Content-Type", "application/json");
        if (token != null) request.header("Authorization", "Bearer " + token);
        return send(request.POST(HttpRequest.BodyPublishers.ofString(body)), status);
    }

    private JsonNode agenda(String user) throws Exception {
        return send(request("/api/teamops/dept/agenda").header("Cookie",
                AuthController.COOKIE_NAME + "=" + tokens.issue(user)), 200);
    }

    private JsonNode ask(String actor, String q, String project) throws Exception {
        return send(request("/api/teamops/dept/brief").header("Cookie",
                AuthController.COOKIE_NAME+"="+tokens.issue(actor)).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(java.util.Map.of(
                        "q",q,"projectId",project,"mine",true)))),200);
    }

    @Test void personalAssistantReadsCurrentCalendarAndHonorsCancellationAndScope() throws Exception {
        var now=Instant.now();
        var event=EVENT.replace("cal-A","personal-assistant").replace("日程标题","跨部门预算讨论")
                .replace("2099-01-02T09:00:00Z",now.minusSeconds(1200).toString())
                .replace("2099-01-02T10:00:00Z",now.plusSeconds(1200).toString());
        post(CALENDAR,OUTLOOK,event,200);
        var q="看一下我现在有哪些会议";
        var answer=ask("default",q,"");
        assertThat(answer.path("filter").asString()).isEqualTo("MEETINGS");
        assertThat(answer.path("answer").asString()).contains("跨部门预算讨论","Outlook");
        assertThat(answer.toString()).doesNotContain("personal-assistant","host@example");
        assertThat(ask("peer",q,"").toString()).doesNotContain("跨部门预算讨论");
        assertThat(ask("unmapped",q,"").toString()).contains("未接入").doesNotContain("跨部门预算讨论");
        var id=project("","default","");
        var scoped=ask("default",q,id);
        assertThat(scoped.toString()).doesNotContain("跨部门预算讨论");
        assertThat(scoped.at("/meetings/deviceDay").asString()).isEmpty();
        bindAs("default",binding("personal-assistant","INSTANCE",id,0),200);
        assertThat(ask("default",q,id).toString()).contains("跨部门预算讨论");
        post(CALENDAR,OUTLOOK,"""
                {"externalId":"personal-assistant","organizerEmployeeId":"001","version":2,"cancelled":true}
                """,200);
        assertThat(ask("default",q,"").toString()).doesNotContain("跨部门预算讨论");
    }

    private JsonNode bindAs(String actor, String body, int status) throws Exception {
        return send(request("/api/teamops/dept/calendar-binding").header("Cookie",
                AuthController.COOKIE_NAME + "=" + tokens.issue(actor)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)), status);
    }

    private String binding(String externalId, String kind, String project, long version) {
        return """
                {"externalId":"%s","calendarVersion":1,"kind":"%s","projectId":"%s",
                 "version":%d,"requestId":"%s","confirmed":true}
                """.formatted(externalId, kind, project, version, UUID.randomUUID());
    }

    private JsonNode slot(String actor, String externalId) throws Exception {
        for (var row : agenda(actor).get("upcoming"))
            if (row.get("externalId").asString().equals(externalId)) return row;
        throw new AssertionError("Missing occurrence " + externalId);
    }

    private String project(String unit, String owner, String existing) {
        try (var ignored = ActorContext.bind("default")) {
            return org.project("dept", new TeamOrgService.EditProject(existing, "日程项目", unit, owner, "",
                    "ACTIVE", List.of("peer"), null, null, List.of(), 0, existing.isEmpty() ? 0 : 1,
                    UUID.randomUUID().toString(), true)).id();
        }
    }

    private JsonNode calendarProject(String user, String project, String suffix, String body, int status) throws Exception {
        var req = request("/api/teamops/dept/projects/" + project + "/calendar-bindings" + suffix)
                .header("Cookie",AuthController.COOKIE_NAME + "=" + tokens.issue(user));
        if (body != null) req.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        return send(req,status);
    }

    @Test void projectCalendarRetainsOverriddenSeriesAndCanWithdrawAfterCancellation() throws Exception {
        String project = project("", "default", ""), special = project("", "default", "");
        var appointment = EVENT.replace("cal-A","pcl-only").replace("日程标题","站会99%")
                .replace("{","{\"seriesId\":\"pcl-cycle\",");
        post(CALENDAR,OUTLOOK,appointment,200);
        var options = calendarProject("default",project,"/options?search=99%25",null,200);
        assertThat(options.at("/items/0/event/externalId").asString()).isEqualTo("pcl-only");
        assertThat(options.at("/items/0/seriesBound").asBoolean()).isFalse();
        assertThat(calendarProject("peer",project,"/options",null,200).toString()).doesNotContain("pcl-only");
        calendarProject("default",project,"?page=0",null,400);
        calendarProject("default","missing","",null,403);
        bindAs("default",binding("pcl-only","SERIES",project,0),200);
        assertThat(calendarProject("default",project,"",null,200).at("/items/0/nextAt").isTextual()).isTrue();
        bindAs("default",binding("pcl-only","INSTANCE",special,0),200);
        var options2 = calendarProject("default",project,"/options?search=99%25",null,200);
        assertThat(options2.at("/items/0/seriesBound").asBoolean()).isTrue();
        assertThat(options2.at("/items/0/instanceBound").asBoolean()).isTrue();
        assertThat(calendarProject("default",project,"",null,200).at("/items/0/nextAt").isNull()).isTrue();
        assertThat(calendarProject("peer",project,"",null,200).get("items").size()).isZero();
        post(CALENDAR,OUTLOOK,"""
                {"externalId":"pcl-only","organizerEmployeeId":"001","version":2,"cancelled":true}
                """,200);
        var clearedTitle = calendarProject("default",project,"",null,200).at("/items/0");
        assertThat(clearedTitle.get("title").isNull()).isTrue();
        String payload = """
            {"targetId":"pcl-cycle","kind":"SERIES","confirmed":true,"version":1,"requestId":"clear-pcl"}
            """;
        calendarProject("peer",project,"/clear",payload,409);
        calendarProject("default",special,"/clear",payload,409);
        calendarProject("default",project,"/clear",payload.replace("true","false"),400);
        calendarProject("default",project,"/clear",payload,200);
        calendarProject("default",project,"/clear",payload,200);
        calendarProject("default",project,"/clear",payload.replace("clear-pcl","stale-pcl"),409);
        assertThat(calendarProject("default",project,"",null,200).get("items").size()).isZero();
        assertThat(calendarProject("default",special,"",null,200).get("items").size()).isOne();
    }

    @Test void instanceOverridesSeriesAndImportedTasksStayInTheirOriginalProject(
            @Autowired EnterpriseAutoAssign assignments) throws Exception {
        String group;
        try (var host = ActorContext.bind("default")) {
            group = org.unit("dept", new TeamOrgService.EditUnit(null, "日程组", "", "TEAM",
                    0, "calendar-unit", true)).id();
        }
        String regular = project("", "default", ""), special = project(group, "default", "");
        var first = EVENT.replace("cal-A", "regular-1").replace("日程标题", "项目周会")
                .replace("{", "{\"seriesId\":\"weekly\",");
        post(CALENDAR, OUTLOOK, first.replace("weekly", " weekly "), 400);
        post(CALENDAR, OUTLOOK, first, 200);
        var edit = binding("regular-1", "SERIES", regular, 0);
        bindAs("peer", edit, 403);
        bindAs("default", edit.replace("true", "false"), 400);
        bindAs("default", edit.replace("\"calendarVersion\":1", "\"calendarVersion\":2"), 409);
        assertThat(bindAs("default", edit, 200).get("seriesVersion").asLong()).isOne();
        assertThat(bindAs("default", edit, 200).get("seriesVersion").asLong()).isOne();
        post(CALENDAR, OUTLOOK, first.replace("regular-1", "regular-2"), 200);
        var sibling = slot("default", "regular-2");
        assertThat(sibling.get("seriesId").asString()).isEqualTo("weekly");
        assertThat(sibling.get("projectId").asString()).isEqualTo(regular);
        assertThat(sibling.get("binding").asString()).isEqualTo("SERIES");
        assertThat(sibling.get("instanceVersion").asLong()).isZero();
        bindAs("default", binding("regular-2","SERIES",special,0), 409);
        var override = bindAs("default", binding("regular-2","INSTANCE",special,0), 200);
        assertThat(override.get("binding").asString()).isEqualTo("INSTANCE");
        assertThat(override.get("projectId").asString()).isEqualTo(special);
        assertThat(slot("default","regular-1").get("projectId").asString()).isEqualTo(regular);
        try (var host = ActorContext.bind("default")) {
            assignments.edit("dept", new EnterpriseAutoAssign.Edit(group, special, true, 2, "提交结果", 0,
                    "calendar-rule", true));
        }
        var payload = """
                {"externalId":"wl-special","calendarId":"regular-2","hostEmployeeId":"001",
                 "participantEmployeeIds":["002"],"title":"例会","transcript":"请@peer 跟进接口联调。",
                 "verifiedHostLines":[1],"heldAt":"%s","timeZone":"Asia/Shanghai","consent":true}
                """.formatted(Instant.now());
        post(MEETINGS, WELINK, payload.replace("{", "{\"projectId\":\"" + regular + "\","), 409);
        post(MEETINGS, WELINK, payload.replace("{", "{\"unitId\":\"invalid\","), 409);
        var imported = post(MEETINGS, WELINK, payload, 200);
        assertThat(imported.get("assignedCount").asInt()).isOne();
        var reverted = bindAs("default", binding("regular-2","INSTANCE","",1), 200);
        assertThat(reverted.get("binding").asString()).isEqualTo("SERIES");
        assertThat(reverted.get("instanceVersion").asLong()).isEqualTo(2L);
        bindAs("default", binding("regular-2","INSTANCE",special,0), 409);
        var replayed = post(MEETINGS, WELINK, payload, 200);
        assertThat(replayed.get("meetingId")).isEqualTo(imported.get("meetingId"));
        assertThat(replayed.get("assignedCount").asInt()).isOne();
        var series = post(MEETINGS, WELINK, payload.replace("regular-2","regular-1")
                .replace("wl-special","wl-regular"), 200);
        try (var host = ActorContext.bind("default")) {
            var draft = meetings.detail("dept", imported.get("meetingId").asString());
            assertThat(draft.projectId).isEqualTo(special);
            assertThat(draft.unitId).isEqualTo(group);
            assertThat(meetings.detail("dept",series.get("meetingId").asString()).projectId).isEqualTo(regular);
        }
        var update = first.replace(":1,",":2,");
        post(CALENDAR, OUTLOOK, update.replace("weekly","different"), 409);
        post(CALENDAR, OUTLOOK, update.replace("\"seriesId\":\"weekly\",",""), 200);
        assertThat(slot("default","regular-1").get("seriesId").asString()).isEqualTo("weekly");
        bindAs("default", binding("regular-1","SERIES","",1), 409);
        var cleared = bindAs("default", binding("regular-2","SERIES","",1), 200);
        assertThat(cleared.get("binding").asString()).isEmpty();
        assertThat(cleared.get("seriesVersion").asLong()).isEqualTo(2L);
    }

    @Test void oneOffHostCanClearLostProjectButCannotImportOrSeeTheOldTarget() throws Exception {
        try (var ignored = ActorContext.bind("default")) {
            accounts.accept(accounts.invite("scheduler", false).token(), "Agenda-test-password");
            org.member("dept", new TeamOrgService.EditMember("scheduler", "主持人二", "MEMBER", "", "",
                    List.of(), "", true, List.of(), 0, "add-scheduler", true));
        }
        var own = project("", "scheduler", "");
        var denied = project("", "default", "");
        post(CALENDAR, OUTLOOK, EVENT.replace("cal-A","once").replace("001","004"), 200);
        assertThat(slot("scheduler","once").get("seriesId").asString()).isEmpty();
        bindAs("scheduler", binding("once","SERIES",own,0), 400);
        bindAs("scheduler", binding("once","INSTANCE",denied,0), 403);
        var edit = binding("once","INSTANCE",own,0);
        bindAs("default", edit, 403);
        assertThat(bindAs("scheduler", edit, 200).get("projectId").asString()).isEqualTo(own);
        project("", "default", own);
        var hidden = slot("scheduler","once");
        assertThat(hidden.get("projectId").asString()).isEmpty();
        assertThat(hidden.get("binding").asString()).isEqualTo("INSTANCE");
        var linked = TRANSCRIPT.replace("wl-1","wl-once").replace("001","004")
                .replace("{","{\"calendarId\":\"once\",");
        post(MEETINGS, WELINK, linked, 403);
        bindAs("scheduler", edit, 403);
        var cleared = bindAs("scheduler", binding("once","INSTANCE","",1), 200);
        assertThat(cleared.get("binding").asString()).isEmpty();
        assertThat(cleared.get("instanceVersion").asLong()).isEqualTo(2L);
    }

    private void setRule(String unit, boolean enabled, int version) throws Exception {
        var body = """
                {"unitId":"%s","enabled":%s,"days":3,"criteria":"提交联调结果","version":%d,
                 "requestId":"rule-%d","confirmed":true}
                """.formatted(unit, enabled, version, version);
        var response = send(request("/api/teamops/dept/meeting-rule").header("Cookie",
                AuthController.COOKIE_NAME + "=" + tokens.issue("default")).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)), 200);
        assertThat(response.get("enabled").asBoolean()).isEqualTo(enabled);
    }

    @Test void directRequestsOnly() {
        var people = java.util.Map.of("peer","陈静","other","李铭");
        for (String line : List.of("请陈静跟进这个事","陈静，这个事你来跟进一下。","这个问题，陈静来跟进","预算复核由陈静负责。"))
            assertThat(EnterpriseAutoAssign.explicit(line,"peer",people)).as(line).isTrue();
        for (String line : List.of("陈静跟进了吗","陈静跟进预算怎么样","陈静负责的预算","陈静跟进预算。李铭负责核对",
                "陈静负责预算。还有其他事项","陈静跟进那个项目吧","陈静跟进过这个事","陈静负责预算还是李铭负责","陈静跟进的结果","陈静整理周报，未入组同事负责提交",
                "陈静整理周报，林强准备会议纪要"))
            assertThat(EnterpriseAutoAssign.explicit(line,"peer",people)).as(line).isFalse();
        assertThat(EnterpriseAutoAssign.explicit("陈静跟进预算","peer",java.util.Map.of("peer","陈静","other","陈静"))).isFalse();
    }

    private TeamSpeakerGrants.Edit speakerEdit(String action,int version) {
        return new TeamSpeakerGrants.Edit("default","leader",action,7,version,UUID.randomUUID().toString(),true);
    }

    private String spoken(String project,Instant held,String text) {
        return """
                {"externalId":"%s","hostEmployeeId":"001","participantEmployeeIds":["002","005"],
                 "projectId":"%s","title":"专项会议","heldAt":"%s","timeZone":"Asia/Shanghai","consent":true,
                 "transcript":"%s","verifiedHostLines":[],"verifiedSpeakerLines":{"005":[1]}}
                """.formatted(UUID.randomUUID(),project,held,text);
    }

    @Test void projectGrantRequiresCurrentHostConsentAndVerifiedAttendingSpeaker(
            @Autowired TeamSpeakerGrants grants,@Autowired EnterpriseAutoAssign rules) throws Exception {
        String p=project("","default",""),other=project("","default","");
        String text="leader：请@peer 跟进产能评估。";
        try (var ignored=ActorContext.bind("peer")) {
            assertThatThrownBy(()->grants.edit("dept",p,speakerEdit("NOMINATE",0))).isInstanceOf(AccessDeniedException.class);
        }
        Instant before;
        try (var ignored=ActorContext.bind("default")) {
            assertThat(grants.read("dept",p).speakers()).contains("leader").doesNotContain("unmapped","default");
            for (String id:List.of(p,other))
                rules.edit("dept",new EnterpriseAutoAssign.Edit("",id,true,2,"提交评估",0,UUID.randomUUID().toString(),true));
            var nomination=speakerEdit("NOMINATE",0);
            grants.edit("dept",p,nomination);
            grants.edit("dept",p,nomination);
            assertThat(grants.read("dept",p).grants().getFirst().state()).isEqualTo("PENDING");
            before=Instant.now();
        }
        String pending=spoken(p,before,text);
        assertThat(post(MEETINGS,WELINK,pending,200).get("assignedCount").asInt()).isZero();
        try (var ignored=ActorContext.bind("leader")) {
            assertThatThrownBy(()->grants.edit("dept",p,speakerEdit("ACCEPT",1))).isInstanceOf(AccessDeniedException.class);
        }
        try (var ignored=ActorContext.bind("default")) {
            grants.edit("dept",p,speakerEdit("ACCEPT",1));
            assertThat(grants.read("dept",p).grants().getFirst().state()).isEqualTo("ACTIVE");
            assertThatThrownBy(()->grants.edit("dept",p,speakerEdit("REVOKE",1))).isInstanceOf(IllegalStateException.class);
        }
        var now=Instant.now();
        for (String check:List.of(pending,spoken(p,before,text),spoken(other,now,text),
                spoken(p,now,text).replace(",\"005\"]","]"),
                spoken(p,now,text).replace("\"005\":[1]","\"005\":[true]"),
                spoken(p,now,text).replace("\"005\":[1]","\"005\":[1,1]"),
                spoken(p,now,text).replace("Lines\":[]","Lines\":[1]"),
                spoken(p,now,text.replace("leader","主持人")),spoken(p,now,text+"\\n更正，刚才说错了。"),
                spoken(p,now,text.replace("leader：","据说由")),spoken(p,now,"转述如下\\n"+text).replace("[1]","[2]"),
                spoken(p,now,"leader：请@leader 跟进预算。"))) {
            assertThat(post(MEETINGS,WELINK,check,200).get("assignedCount").asInt()).as(check).isZero();
        }
        Instant slot=Instant.now();
        String valid=spoken(p,slot,text+"\\n内部评估细节");
        post(MEETINGS,WELINK,valid.replace("\"005\":[1]","\"005\":[2],\"005\":[1]"),400);
        post(MEETINGS,WELINK,valid.replace("\"verifiedHostLines\":[]","\"verifiedHostLines\":[1],\"verifiedHostLines\":[]"),400);
        var receipt=post(MEETINGS,WELINK,valid,200);
        assertThat(receipt.get("assignedCount").asInt()).isOne();
        assertThat(post(MEETINGS,WELINK,valid,200).get("replayed").asBoolean()).isTrue();
        assertThat(post(MEETINGS,WELINK,spoken(p,slot,"请@peer 整理用户访谈。"),200).get("assignedCount").asInt()).isZero();
        var id=receipt.get("meetingId").asString();
        String taskId;
        try (var ignored=ActorContext.bind("default")) {
            taskId=meetings.detail("dept",id).linkedTasks.values().iterator().next();
            grants.edit("dept",p,speakerEdit("REVOKE",2));
            assertThat(grants.read("dept",p).grants().getFirst().state()).isEqualTo("REVOKED");
        }
        try (var ignored=ActorContext.bind("peer")) {
            var detail=tasks.detail("dept",taskId);
            assertThat(detail.task().reviewer).isEqualTo("default");
            assertThat(detail.task().owner).isEqualTo("peer");
            assertThat(detail.source()).containsEntry("verifiedSpeaker","leader").containsEntry("grantVersion",2)
                    .containsEntry("authorizingHost","default").containsEntry("speakerLine",1);
            assertThat(detail.source().toString()).doesNotContain("内部评估细节","employeeId");
        }
        String next="请@peer 整理用户访谈。";
        assertThat(post(MEETINGS,WELINK,spoken(p,Instant.now(),next),200).get("assignedCount").asInt()).isZero();
        try (var ignored=ActorContext.bind("default")) {
            grants.edit("dept",p,speakerEdit("NOMINATE",3));
            grants.edit("dept",p,speakerEdit("ACCEPT",4));
            rules.edit("dept",new EnterpriseAutoAssign.Edit("",p,false,2,"提交评估",1,UUID.randomUUID().toString(),true));
        }
        assertThat(post(MEETINGS,WELINK,spoken(p,Instant.now(),next),200).get("assignedCount").asInt()).isZero();
        try (var ignored=ActorContext.bind("default")) {
            rules.edit("dept",new EnterpriseAutoAssign.Edit("",p,true,2,"提交评估",2,UUID.randomUUID().toString(),true));
            jdbc.sql("update team_speaker_grant set expires_at=current_timestamp where project_id=?").param(p).update();
            assertThat(grants.read("dept",p).grants().getFirst().state()).isEqualTo("EXPIRED");
        }
        assertThat(post(MEETINGS,WELINK,spoken(p,Instant.now(),next),200).get("assignedCount").asInt()).isZero();
    }

    @Test void onlyVerifiedDirectivesAfterOptInAssignOnceWithoutPublishingPrivateMinutes() throws Exception {
        String unit;
        try (var host = ActorContext.bind("default")) {
            unit = org.unit("dept", new TeamOrgService.EditUnit(null, "研发", "", "DEPARTMENT",
                    0, "unit-for-rule", true)).id();
        }
        setRule(unit, true, 0);
        var held = Instant.now();
        var input = """
                {"externalId":"wl-directive","hostEmployeeId":"001","participantEmployeeIds":["002"],
                 "unitId":"%s","title":"例会","heldAt":"%s","timeZone":"Asia/Shanghai","consent":true,
                 "transcript":"事实：内部评估。\\r\\n\\r\\n主持人：请@peer 跟进其他事项。\\r\\n请@peer 跟进接口联调。\\n请@peer 跟进接口联调。\\n请@peer 暂缓整理文件。",
                 "verifiedHostLines":[4,5,6]}
                """.formatted(unit, held);
        var old = input.replace("wl-directive", "wl-past").replace(held.toString(), held.minusSeconds(60).toString());
        var unverified = input.replace("wl-directive", "wl-no-speaker").replace("[4,5,6]", "[]");
        var differentScope = input.replace("wl-directive", "wl-root").replace(unit, "");
        var corrected = input.replace("wl-directive", "wl-correction").replace("请@peer 暂缓整理文件。","刚才说错了，换人跟进。");
        var cancelled = input.replace("wl-directive", "wl-cancelled").replace("请@peer 暂缓整理文件。","这件事取消。");
        for (var skipped : List.of(old, unverified, differentScope, corrected, cancelled))
            assertThat(post(MEETINGS, WELINK, skipped, 200).get("assignedCount").asInt()).isZero();
        int sample = 0;
        for (String risky : List.of("例如：请@peer 跟进预算", "请@peer 跟进预算；这项先取消", "某人：请@peer 跟进预算",
                "请@peer 跟进预算。这里有无关内部消息", "请@peer 跟进预算。任务：请@peer 另做检查")) {
            var reviewOnly = input.replace("wl-directive","wl-review-"+(++sample)).replace("请@peer 跟进接口联调。",risky);
            assertThat(post(MEETINGS, WELINK, reviewOnly, 200).get("assignedCount").asInt()).as(risky).isZero();
        }
        try (var peer = ActorContext.bind("peer")) {
            staffing.change("dept", new TeamStaffing.Change("LEAVE",held.minusSeconds(60),held.plusSeconds(3600),
                    "","","",0,true,"busy-peer"));
        }
        var leave = input.replace("wl-directive","wl-person-away");
        assertThat(post(MEETINGS,WELINK,leave,200).get("assignedCount").asInt()).isZero();
        try (var peer = ActorContext.bind("peer")) {
            staffing.change("dept",new TeamStaffing.Change("AVAILABLE",null,null,"","","",1,true,"back-peer"));
        }
        var receipt = post(MEETINGS, WELINK, input, 200);
        var id = receipt.get("meetingId").asString();
        assertThat(receipt.get("assignedCount").asInt()).isOne();
        assertThat(receipt.get("status").asString()).isEqualTo("DRAFT");
        // A different occurrence with a changed due date still refers to the same open task.
        var followup = input.replace("wl-directive", "wl-followup").replace("跟进接口联调", "明天推进接口联调");
        var reviewed = post(MEETINGS, WELINK, followup, 200);
        assertThat(reviewed.get("assignedCount").asInt()).isZero();
        try (var host = ActorContext.bind("default")) {
            var next = meetings.detail("dept", reviewed.get("meetingId").asString());
            assertThat(next.matches).hasSize(2);
            assertThat(next.linkedTasks).isEmpty();
        }
        assertThat(agenda("default").get("imports").toString()).contains("wl-directive", "\"assignedCount\":1");
        jdbc.sql("update team_host_rule set employee_hash=? where tenant_id='dept' and unit_id=?")
                .params(EnterpriseAgenda.digest("previous-employee"), unit).update();
        var rebound = input.replace("wl-directive","wl-rebound");
        assertThat(post(MEETINGS, WELINK, rebound, 200).get("assignedCount").asInt()).isZero();
        setRule(unit, false, 1);
        var replay = post(MEETINGS, WELINK, input, 200);
        assertThat(replay.get("replayed").asBoolean()).isTrue();
        assertThat(replay.get("assignedCount").asInt()).isOne();
        var disabled = input.replace("wl-directive", "wl-off").replace(held.toString(), Instant.now().toString());
        assertThat(post(MEETINGS, WELINK, disabled, 200).get("assignedCount").asInt()).isZero();
        String taskId;
        try (var host = ActorContext.bind("default")) {
            var draft = meetings.detail("dept", id);
            assertThat(draft.linkedTasks).hasSize(1);
            taskId = draft.linkedTasks.values().iterator().next();
        }
        try (var participant = ActorContext.bind("peer")) {
            assertThatThrownBy(() -> meetings.detail("dept", id)).isInstanceOf(AccessDeniedException.class);
            var detail = tasks.detail("dept", taskId);
            assertThat(detail.task().sourceType).isEqualTo("welink_auto");
            assertThat(detail.task().owner).isEqualTo("peer");
            assertThat(detail.task().status).isEqualTo("PENDING_CLAIM");
            assertThat(detail.task().criteria).isEqualTo("提交联调结果");
            var zone = ZoneId.of("Asia/Shanghai");
            assertThat(detail.task().dueAt).isEqualTo(held.atZone(zone).toLocalDate().plusDays(3).atTime(18,0)
                    .atZone(zone).toInstant());
            assertThat(detail.source()).containsEntry("meetingId", id).containsEntry("ruleVersion", 1)
                    .containsEntry("defaultDue", true).containsEntry("defaultCriteria", true);
            assertThat(json.writeValueAsString(detail)).contains("接口联调").doesNotContain("内部评估", "其他事项");
        }
    }

    @Test void requiresProviderTenantConsentAndMappedEmployees() throws Exception {
        send(request("/api/teamops/dept/agenda"), 401);
        post(MEETINGS, null, TRANSCRIPT, 403);
        post(MEETINGS, OUTLOOK, TRANSCRIPT, 403);
        post(MEETINGS, OTHER, TRANSCRIPT, 403);
        post(CALENDAR, WELINK, EVENT, 403);
        post(MEETINGS, WELINK, TRANSCRIPT.replace("true", "false"), 400);
        post(MEETINGS, WELINK, TRANSCRIPT.replace("true", "1"), 400);
        post(CALENDAR, OUTLOOK, EVENT.replace(":1,", ":1.5,"), 400);
        post(MEETINGS, WELINK, TRANSCRIPT.replace("002", "peer"), 403);
        post(MEETINGS, WELINK, TRANSCRIPT.replace("001", "default"), 403);
        post(MEETINGS, WELINK, TRANSCRIPT.replace("Asia/Shanghai", "invalid"), 400);
        assertThat(agenda("unmapped").get("imports").size()).isZero();
    }

    @Test void hostLinesAreExplicitValidatedProvenanceAndAloneCannotEnableAssignment() throws Exception {
        var raw = TRANSCRIPT.replace("wl-1", "wl-lines").replace("行动项", "参会人发言\\r\\n\\r\\n行动项");
        var input = raw.replace("{", "{\"verifiedHostLines\":[3],");
        for (String invalid : List.of("0", "2", "4", "3,3", "null", "3.5", "\"3\""))
            post(MEETINGS, WELINK, input.replace("[3]", "[" + invalid + "]"), 400);
        var receipt = post(MEETINGS, WELINK, input, 200);
        assertThat(receipt.get("assignedCount").asInt()).isZero();
        assertThat(receipt.get("status").asString()).isEqualTo("DRAFT");
        assertThat(post(MEETINGS, WELINK, input, 200).get("replayed").asBoolean()).isTrue();
        post(MEETINGS, WELINK, input.replace("[3]", "[1]"), 409);
        post(MEETINGS, WELINK, raw, 409);
        assertThat(agenda("default").get("imports").toString()).contains("wl-lines", "\"assignedCount\":0")
                .doesNotContain("verifiedHostLines");
    }

    @Test void concurrentRetriesCommitOnePrivateDraftAndNeverPublish() throws Exception {
        String id;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> post(MEETINGS, WELINK, TRANSCRIPT, 200));
            var b = pool.submit(() -> post(MEETINGS, WELINK, TRANSCRIPT, 200));
            id = a.get().get("meetingId").asString();
            assertThat(b.get().get("meetingId").asString()).isEqualTo(id);
            assertThat(a.get().get("replayed")).isNotEqualTo(b.get().get("replayed"));
            assertThat(a.get().get("status").asString()).isEqualTo("DRAFT");
        }
        post(MEETINGS, WELINK, TRANSCRIPT.replace("例会", "另一场例会"), 409);
        post(MEETINGS, WELINK, TRANSCRIPT.replace("001", "002"), 409);
        var other = post(MEETINGS.replace("dept","other"), OTHER, TRANSCRIPT.replace("\"002\"", ""), 200);
        assertThat(other.get("meetingId").asString()).isNotEqualTo(id);
        assertThat(ask("default","2026-12-15 有哪些会议","").toString()).contains(id).doesNotContain("提交周报");
        assertThat(ask("peer","2026-12-15 有哪些会议","").toString()).doesNotContain(id);
        assertThat(agenda("peer").toString()).doesNotContain("wl-1");
        assertThat(agenda("default").toString()).contains("wl-1", id, "Asia/Shanghai")
                .doesNotContain("提交周报", "peer", "\"002\"", other.get("meetingId").asString());
        try (var ignored = ActorContext.bind("peer")) {
            assertThatThrownBy(() -> meetings.detail("dept", id)).isInstanceOf(AccessDeniedException.class);
        }
        try (var ignored = ActorContext.bind("default")) {
            var draft = meetings.detail("dept", id);
            assertThat(draft.mode).isEqualTo("RULES");
            assertThat(draft.warning).isEmpty();
            assertThat(draft.heldAt).isEqualTo(Instant.parse("2026-12-14T20:00:00Z"));
            assertThat(draft.items.getFirst().dueAt()).isEqualTo(Instant.parse("2026-12-16T08:30:00Z"));
            assertThat(draft.participants).containsExactly("peer");
            assertThat(jdbc.sql("""
                    select count(*) from team_event e join team_notice n on n.event_id=e.id where e.aggregate_id=?
                    """).param(id).query(Integer.class).single()).isZero();
            meetings.confirm("dept", id, new TeamMeetings.Confirmation("publish", 1, draft.minutes, true));
        }
        assertThat(post(MEETINGS, WELINK, TRANSCRIPT, 200).get("status").asString()).isEqualTo("CONFIRMED");
        assertThat(agenda("peer").toString()).doesNotContain("wl-1");
    }

    @Test void versionsCancellationsAndExplicitOneToOneLinksRespectOwnership() throws Exception {
        var linked = TRANSCRIPT.replace("wl-1","wl-A").replace("{", "{\"calendarId\":\"cal-A\",");
        post(MEETINGS, WELINK, linked, 403);
        post(CALENDAR, OUTLOOK, EVENT, 200);
        assertThat(post(CALENDAR, OUTLOOK, EVENT, 200).get("replayed").asBoolean()).isTrue();
        post(CALENDAR, OUTLOOK, EVENT.replace("日程标题", "修改"), 409);
        var updated = EVENT.replace(":1,", ":2,").replace("日程标题", "新标题");
        post(CALENDAR, OUTLOOK, updated.replace("001", "002"), 403);
        post(CALENDAR, OUTLOOK, updated, 200);
        post(CALENDAR, OUTLOOK, EVENT, 409);
        assertThat(agenda("default").get("upcoming").toString()).contains("新标题").doesNotContain("日程标题");
        assertThat(agenda("peer").get("upcoming").size()).isZero();
        post(MEETINGS, WELINK, linked.replace("001", "002"), 403);
        post(MEETINGS, WELINK, linked, 200);
        post(MEETINGS, WELINK, linked.replace("wl-A", "wl-B"), 409);
        assertThat(agenda("default").get("imports").toString()).contains("cal-A");
        var cancel = """
                {"externalId":"cal-A","organizerEmployeeId":"001","version":3,"cancelled":true}
                """;
        post(CALENDAR, OUTLOOK, cancel, 200);
        post(CALENDAR, OUTLOOK, updated, 409);
        assertThat(agenda("default").get("upcoming").toString()).doesNotContain("cal-A");
        post(MEETINGS, WELINK, linked.replace("wl-A", "wl-B"), 403);
        assertThat(post(MEETINGS, WELINK, linked, 200).get("replayed").asBoolean()).isTrue();
        post(CALENDAR, OUTLOOK, cancel.replace("cal-A", "cal-B"), 200);
        post(CALENDAR, OUTLOOK, EVENT.replace("cal-A", "cal-B"), 409);
    }

    @Test void revocationBlocksEvenCompletedDeliveries() throws Exception {
        var host = TRANSCRIPT.replace("wl-1", "wl-former").replace("001", "003");
        var member = TRANSCRIPT.replace("wl-1", "wl-attendee").replace("002", "003");
        var event = EVENT.replace("cal-A", "cal-former").replace("001", "003");
        post(MEETINGS, WELINK, host, 200);
        post(MEETINGS, WELINK, member, 200);
        post(CALENDAR, OUTLOOK, event, 200);
        assertThat(agenda("former").toString()).contains("wl-former", "cal-former");
        try (var ignored = ActorContext.bind("default")) {
            org.member("dept", new TeamOrgService.EditMember("former", "former", "LEADER", "", "", List.of(),
                    "", false, List.of(), 1, "revoke", true));
        }
        post(MEETINGS, WELINK, host, 403);
        post(MEETINGS, WELINK, member, 403);
        post(CALENDAR, OUTLOOK, event, 403);
        send(request("/api/teamops/dept/agenda").header("Cookie",
                AuthController.COOKIE_NAME + "=" + tokens.issue("former")), 403);
    }
}
