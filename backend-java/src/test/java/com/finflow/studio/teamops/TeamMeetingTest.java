package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.worker.WorkerClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.springframework.beans.factory.annotation.Value;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.finflow.studio.teamops.TeamMeetings.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:team-meetings;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.teamops.meeting-model-enabled=false",
        "finflow.auth.default-username=default", "finflow.auth.default-password=team-meetings-pass",
        "finflow.storage.root=./target/team-meeting-storage", "finflow.teamops.scan-start-ms=3600000"
})
class TeamMeetingTest extends TeamDatabaseTest {
    @Autowired TeamMeetings meetings;
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired TeamIntake intake;
    @Autowired TeamAnalysis analysis;
    @Autowired TaskService tasks;
    @Autowired JdbcClient jdbc;

    private static String key() { return UUID.randomUUID().toString(); }

    private static Request request(String text, String unit, String... participants) {
        return new Request(key(), unit, "", text, true, "Asia/Shanghai",
                "周例会", "核对计划", List.of(participants), false, Instant.parse("2026-12-14T02:00:00Z"));
    }

    private String addMember(String tenant, String unit, String displayName) {
        var id = accounts.accept(accounts.invite("u" + key(), false).token(), "A-secure-password");
        org.member(tenant, new EditMember(id, displayName, "MEMBER", unit, "", List.of(), "",
                true, List.of(), 0, key(), true));
        return id;
    }

    @Test void confirmationIsScopedVersionedAndTraceableThroughAnAssignedTask() {
        try (var ignored = ActorContext.bind("default")) {
            String tenant = org.create(new CreateTenant("事业部", key(), true)).id();
            String other = org.create(new CreateTenant("第二组织", key(), true)).id();
            String unit = org.unit(tenant, new EditUnit(null, "研发", "", "DEPARTMENT", 0, key(), true)).id();
            var member = addMember(tenant, unit, "张明");
            var outsider = addMember(tenant, unit, "王明");
            var create = request("""
                    [00:10:15] 主持人：待办：张明本周五下午3点前提交报告，验收标准：含每日趋势。
                    观点：建议按周回顾。
                    决策：每月发布一次。
                    风险：数据延迟。
                    """, unit, member);
            var draft = meetings.create(tenant, create, null);
            assertThat(meetings.create(tenant, create, null).id).isEqualTo(draft.id);
            assertThat(draft.status).isEqualTo("DRAFT");
            assertThat(meetings.publishedForCrew(tenant,"周例会")).isEmpty();
            assertThat(draft.mode).isEqualTo("RULES");
            assertThat(draft.minutes.opinions()).hasSize(1);
            assertThat(draft.minutes.decisions()).containsExactly("决策：每月发布一次。");
            assertThat(draft.minutes.risks()).hasSize(1);
            assertThat(draft.items).hasSize(1);
            var item = draft.items.getFirst();
            assertThat(item.owner()).isEqualTo(member);
            assertThat(item.dueAt()).isEqualTo(Instant.parse("2026-12-18T07:00:00Z"));
            assertThat(item.criteria()).isEqualTo("含每日趋势");
            assertThat(item.title()).isEqualTo("张明本周五下午3点前提交报告");
            assertThat(item.description()).contains("验收标准：含每日趋势");
            assertThatThrownBy(() -> meetings.source(tenant, draft.id, item.segmentId(), unit, ""))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(meetings.visible(other,draft.id)).isFalse();
            var publish = new Confirmation(key(), draft.version, draft.minutes, true);
            try (var user = ActorContext.bind(member)) {
                assertThat(meetings.list(tenant, 1).total()).isZero();
                assertThatThrownBy(() -> meetings.confirm(tenant, draft.id, publish)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> meetings.detail(tenant, draft.id)).isInstanceOf(AccessDeniedException.class);
            }
            assertThat(meetings.confirm(tenant, draft.id, publish).version).isEqualTo(2);
            assertThat(meetings.confirm(tenant, draft.id, publish).version).isEqualTo(2);
            assertThatThrownBy(() -> meetings.confirm(tenant, draft.id, new Confirmation(key(),1,draft.minutes,true)))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> meetings.source(tenant, draft.id, item.segmentId(), "", ""))
                    .isInstanceOf(AccessDeniedException.class);
            assertThat(jdbc.sql("""
                    select count(*) from team_notice n join team_event e on n.tenant_id=e.tenant_id and n.event_id=e.id
                    where n.tenant_id=? and n.recipient=? and e.aggregate_id=?
                    """).params(tenant, member, draft.id).query(Long.class).single()).isEqualTo(1L);
            var source = meetings.source(tenant, draft.id, item.segmentId(), unit, "");
            assertThat(source).containsEntry("speaker", "主持人").containsEntry("at", "00:10:15");
            var task = tasks.create(tenant, taskInput(draft, item));
            assertThat(task.source()).isEqualTo(source);
            assertThat(meetings.detail(tenant, draft.id).linkedTasks).containsEntry(item.segmentId(), task.task().id);
            assertThatThrownBy(() -> tasks.create(tenant, taskInput(draft, item))).isInstanceOf(IllegalStateException.class);
            var updated = new TeamIntake.Minutes(List.of(), List.of(), List.of(), List.of("每季度发布"), List.of(), List.of());
            assertThat(meetings.confirm(tenant, draft.id, new Confirmation(key(),2,updated,true)).version).isEqualTo(3);
            try (var user = ActorContext.bind(member)) {
                assertThat(meetings.revision(tenant, draft.id, 2).minutes()).isEqualTo(draft.minutes);
                assertThat(meetings.publishedForCrew(tenant,"周例会")).singleElement()
                        .asString().contains("每季度发布").doesNotContain("每月发布","主持人","00:10:15");
                assertThat(meetings.publishedForCrew(tenant,"周_会")).isEmpty();
                assertThatThrownBy(() -> meetings.revision(tenant, draft.id, 1)).isInstanceOf(AccessDeniedException.class);
                assertThat(meetings.list(tenant, 1).total()).isEqualTo(1);
                assertThat(meetings.visibleIds(tenant, List.of(draft.id))).containsExactly(draft.id);
                assertThat(meetings.detail(tenant, draft.id).items).isEmpty();
                assertThat(tasks.detail(tenant, task.task().id).source()).isEqualTo(source);
                assertThatThrownBy(() -> meetings.source(tenant, draft.id, item.segmentId(), unit, ""))
                        .isInstanceOf(AccessDeniedException.class);
            }
            try (var user = ActorContext.bind(outsider)) {
                assertThat(meetings.visible(tenant, draft.id)).isFalse();
                assertThat(meetings.publishedForCrew(tenant,"周例会")).isEmpty();
                assertThat(meetings.list(tenant, 1).total()).isZero();
            }
            org.member(tenant, new EditMember(member, "张明", "MEMBER", "", "", List.of(), "",
                    true, List.of(), 1, key(), true));
            try (var user = ActorContext.bind(member)) {
                assertThat(meetings.visible(tenant, draft.id)).isFalse();
                assertThat(meetings.publishedForCrew(tenant,"周例会")).isEmpty();
                assertThat(meetings.list(tenant, 1).total()).isZero();
                assertThatThrownBy(() -> tasks.detail(tenant, task.task().id)).isInstanceOf(AccessDeniedException.class);
            }
        }
    }

    private static TaskModels.Input taskInput(Meeting m, TeamIntake.Suggestion item) {
        return new TaskModels.Input(item.title(), item.description(), m.unitId, m.projectId, null, List.of(),
                item.owner(), null, List.of(), item.priority(), Instant.now().plusSeconds(86400),
                item.criteria(), m.id, item.segmentId(), key(), true);
    }

    @Test void textUploadHandlesSubtitlesAndRejectsChangedReplaysOrUnconsentedMedia() {
        try (var ignored = ActorContext.bind("default")) {
            var tenant = org.create(new CreateTenant("研究院", key(), true)).id();
            var request = request("", "");
            var transcript = "1\n00:00:13,123 --> 00:00:16,300\n小李：行动项：确认预算\n\n";
            var file = new MockMultipartFile("file","minutes.srt","text/plain",transcript.getBytes(StandardCharsets.UTF_8));
            var meeting = meetings.create(tenant, request, file);
            assertThat(meeting.segments).hasSize(1);
            assertThat(meeting.segments.getFirst().at()).isEqualTo("00:00:13.123");
            assertThat(meeting.segments.getFirst().speaker()).isEqualTo("小李");
            assertThat(meeting.recordingAvailable).isFalse();
            var changed = new MockMultipartFile("file","minutes.srt","text/plain","改变".getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> meetings.create(tenant, request, changed)).isInstanceOf(IllegalStateException.class);
            var audio = new MockMultipartFile("file","speech.wav","audio/wav",new byte[]{1,2,3});
            assertThatThrownBy(() -> meetings.create(tenant, request, audio)).hasMessageContaining("同意");
            assertThatThrownBy(() -> meetings.recording(tenant,meeting.id)).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void intakeDoesNotInventResponsibilitiesOrWriteOfficialTasks() {
        try (var ignored = ActorContext.bind("default")) {
            var tenant = org.create(new CreateTenant("事业部", key(), true)).id();
            addMember(tenant, "", "张明");
            addMember(tenant, "", "张明");
            var request = request("张明负责准备材料", "");
            var output = meetings.suggest(tenant,request);
            assertThat(meetings.suggest(tenant,request)).isEqualTo(output);
            assertThat(output.items().getFirst().owner()).isEmpty();
            assertThat(output.items().getFirst().dueAt()).isNull();
            assertThat(jdbc.sql("select count(*) from team_task where tenant_id=?").param(tenant).query(Long.class).single()).isZero();
        }
    }

    @Test void draftSeparatesDeliverablesAndAsksForAnEligibleColleagueRatherThanAssigningByRole() {
        try (var ignored = ActorContext.bind("default")) {
            var tenant = org.create(new CreateTenant("产品",key(),true)).id();
            var unit = org.unit(tenant,new EditUnit(null,"研发","","DEPARTMENT",0,key(),true)).id();
            var developer = addMember(tenant,unit,"张明");
            var expert = addMember(tenant,unit,"张明");
            var tester = addMember(tenant,unit,"王宁");
            var outside = addMember(tenant,unit,"刘青");
            for (var user:List.of(developer,expert,outside)) {
                org.member(tenant,new EditMember(user,"张明","MEMBER",unit,
                        user.equals(expert) ? "平台工程师" : "接口开发工程师",
                        user.equals(expert) ? List.of("接口开发") : List.of(),"",true,List.of(),1,key(),true));
            }
            var project = org.project(tenant,new EditProject("","研发交付",unit,"default","上线","ACTIVE",
                    List.of(developer,expert,tester),null,null,List.of(),0,0,key(),true)).id();
            var text = "让项目中负责接口开发的同事下周三前完成接口联调，周五前提交测试报告，存在资源问题及时向我反馈";
            var req = new Request(key(),unit,project,text,false,"Asia/Shanghai","","",List.of(),false,null);
            var result = meetings.suggest(tenant,req);
            assertThat(meetings.suggest(tenant,req)).isEqualTo(result);
            assertThat(result.items()).hasSize(2).allSatisfy(item -> {
                assertThat(item.owner()).isEmpty();
                assertThat(item.duty()).isEqualTo("接口开发");
                assertThat(item.dueAt()).isNotNull();
            });
            var first = result.items().getFirst();
            var next = result.items().getLast();
            assertThat(first.title()).contains("接口联调").doesNotContain("测试报告");
            assertThat(next.title()).contains("测试报告","资源问题");
            assertThat(next.segmentId()).isNotEqualTo(first.segmentId());
            assertThat(next.dueAt()).isEqualTo(first.dueAt().plusSeconds(2*86400L));
            assertThat(next.reason()).contains("沿用前一项的周次");
            var matching = analysis.suggest(tenant,unit,project,"负责接口开发的同事");
            assertThat(matching).extracting(TaskModels.Suggestion::username).containsExactlyInAnyOrder(developer,expert);
            assertThat(matching).extracting(TaskModels.Suggestion::reason).anyMatch(reason -> reason.contains("岗位匹配"))
                    .anyMatch(reason -> reason.contains("匹配技能"));
            assertThat(analysis.suggest(tenant,unit,project,"负责财务核算的成员")).isEmpty();
            assertThat(jdbc.sql("select count(*) from team_task where tenant_id=?").param(tenant).query(Long.class).single()).isZero();
            try (var member = ActorContext.bind(tester)) {
                assertThatThrownBy(() -> analysis.suggest(tenant,unit,project,text)).isInstanceOf(AccessDeniedException.class);
            }
        }
    }

    @Test void manualDeadlinesAreScopedToOneSentenceAndAmbiguousDatesStayOpen() {
        var base = ZonedDateTime.parse("2026-12-14T22:00+08:00[Asia/Shanghai]");
        var words = "请熟悉财务核算的成员下周三下午3点前完成对账，并在周五前提交明细";
        var source = TeamMeetingTranscript.parse(words,false).segments();
        var cards = intake.generate(source,false,false,Map.of(),base,"").draft().items();
        assertThat(cards).extracting(TeamIntake.Suggestion::dueAt)
                .containsExactly(Instant.parse("2026-12-23T07:00:00Z"),Instant.parse("2026-12-25T10:00:00Z"));
        assertThat(cards).allMatch(item -> "财务核算".equals(item.duty()));
        var longer=TeamMeetingTranscript.parse("下周一前准备预算，周三上午9点前提交方案，然后在周五前完成评审，下下周二前发布结论",false).segments();
        var four=intake.generate(longer,false,false,Map.of(),base,"").draft().items();
        assertThat(four).extracting(TeamIntake.Suggestion::dueAt).containsExactly(
                Instant.parse("2026-12-21T10:00:00Z"),Instant.parse("2026-12-23T01:00:00Z"),
                Instant.parse("2026-12-25T10:00:00Z"),Instant.parse("2026-12-29T10:00:00Z"));
        assertThat(four).extracting(TeamIntake.Suggestion::segmentId).doesNotHaveDuplicates();
        var changed=TeamMeetingTranscript.parse(words+"，第三项改到下周六完成",false).segments();
        assertThat(intake.generate(changed,false,false,Map.of(),base,"").draft().items()).hasSize(1);
        var meeting = intake.generate(source,true,false,Map.of(),base,"").draft().items();
        assertThat(meeting).hasSize(1);
        assertThat(meeting.getFirst().dueAt()).isNull();
        assertThat(meeting.getFirst().duty()).isNull();
        var reversed = TeamMeetingTranscript.parse(words.replace("周五","周一"),false).segments();
        var conflict = intake.generate(reversed,false,false,Map.of(),base,"").draft().items();
        assertThat(conflict).hasSize(2);
        assertThat(conflict.getLast().dueAt()).isNull();
        var ambiguous = TeamMeetingTranscript.parse("周三或周五前提交明细",false).segments();
        var draft = intake.generate(ambiguous,false,false,Map.of(),base,"").draft().items();
        assertThat(draft).hasSize(1);
        assertThat(draft.getFirst().dueAt()).isNull();
    }

    @Test void validationRejectsFabricatedIdsDecisionsAndModelAuthority() {
        var source = Map.of("1","请提供汇报材料");
        String json = """
                {"minutes":{"topics":[],"facts":[],"opinions":[],"decisions":[],"risks":[],"questions":[]},
                "items":[{"segmentNo":1,"title":"汇报","criteria":"提交文档"}]}
                """;
        assertThat(intake.validatedOutput(json,source).items()).hasSize(1);
        assertThatThrownBy(() -> intake.validatedOutput(json.replace(":1,",":2,"),source)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> intake.validatedOutput(json.replace(":1,",":1,\"owner\":\"CEO\","),source))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> intake.validatedOutput(json.replace("\"decisions\":[]","\"decisions\":[\"同意\"]"),source))
                .isInstanceOf(IllegalArgumentException.class);
        var transcript = TeamMeetingTranscript.parse("张明：请点击 https://example.test/abc 发给 alice@site.test 或 12345678901", false);
        assertThat(TeamIntake.minimize(transcript.segments(),Map.of("alice","张明")).get("1"))
                .doesNotContain("张明","alice","12345678901","example.test");
    }

    @Test void relativeTimesAndWhisperLocationsRemainAnchoredToInput() {
        var base = ZonedDateTime.parse("2026-12-14T22:00+08:00[Asia/Shanghai]");
        assertThat(TeamIntakeRules.dueAt("下周三交付", base).at()).isEqualTo(Instant.parse("2026-12-23T10:00:00Z"));
        assertThat(TeamIntakeRules.dueAt("明天16:30前交付", base).at()).isEqualTo(Instant.parse("2026-12-15T08:30:00Z"));
        assertThat(TeamIntakeRules.dueAt("明天或后天", base)).isNull();
        assertThat(TeamIntakeRules.dueAt("2026-02-31",base)).isNull();
        var explicit = TeamMeetingTranscript.parse("张明明天16:30前提交周报；验收标准：分部门汇总", false);
        assertThat(explicit.segments()).hasSize(1);
        assertThat(explicit.segments().getFirst().speaker()).isEmpty();
        assertThat(TeamIntakeRules.owner("发给张明", Map.of("zhang","张明"))).isEmpty();
        assertThat(TeamIntakeRules.owner("张明发给李总", Map.of("zhang","张明","li","李总"))).isEqualTo("zhang");
        var chunk = new WorkerClient.ParsedChunk(0,"请跟进",Map.of("start_seconds", 123.456), "hash");
        var source = TeamMeetingTranscript.media(new WorkerClient.ParsedDocument("file.wav","audio/wav","",3,List.of(chunk),List.of()));
        assertThat(source.segments().getFirst().at()).isEqualTo("00:02:03");
        assertThat(source.segments().getFirst().speaker()).isEmpty();
    }

    @Value("${local.server.port}") int port;

    @Test void authenticatedHttpAcceptsTextAndMultipartWithOptionalFlagsOmitted() throws Exception {
        String tenant;
        try (var ignored = ActorContext.bind("default")) {
            tenant = org.create(new CreateTenant("API 验收", key(), true)).id();
        }
        String base = "http://127.0.0.1:" + port + "/api/";
        try (var client = HttpClient.newHttpClient()) {
            var login = client.send(HttpRequest.newBuilder(URI.create(base + "auth/login"))
                    .header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {"username":"default","password":"team-meetings-pass"}
                            """)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(login.statusCode()).isEqualTo(200);
            String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
            var response = client.send(HttpRequest.newBuilder(URI.create(base + "teamops/" + tenant + "/intake"))
                    .header("Content-Type","application/json").header("Cookie",cookie)
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {"requestId":"%s","text":"明天整理周报","timeZone":"Asia/Shanghai"}
                            """.formatted(key()))).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(response.body()).contains("RULES","明天整理周报");
            String boundary = "test-" + key();
            String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"notes.txt\"\r\n"
                    + "Content-Type: text/plain\r\n\r\n行动项：更新方案\r\n--" + boundary
                    + "\r\nContent-Disposition: form-data; name=\"request\"\r\n\r\n"
                    + "{\"requestId\":\"" + key() + "\",\"title\":\"周例会\"}\r\n--" + boundary + "--\r\n";
            var multipart = client.send(HttpRequest.newBuilder(URI.create(base + "teamops/" + tenant + "/meetings/upload"))
                    .header("Content-Type","multipart/form-data; boundary=" + boundary).header("Cookie",cookie)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(multipart.statusCode()).as(multipart.body()).isEqualTo(200);
            assertThat(multipart.body()).contains("DRAFT","周例会","更新方案");
        }
    }
}
