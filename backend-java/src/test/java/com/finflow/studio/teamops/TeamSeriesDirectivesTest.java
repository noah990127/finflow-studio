package com.finflow.studio.teamops;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:series-directives;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.teamops.connectors=","finflow.storage.root=./target/series-directives",
        "finflow.teamops.scan-start-ms=3600000"})
class TeamSeriesDirectivesTest extends TeamDatabaseTest {
    @Autowired TeamMeetings meetings;
    @Autowired EnterpriseAutoAssign assignments;
    @Autowired FixedAccountService accounts;
    @Autowired TaskService tasks;
    @Autowired TeamOrgService org;
    @Autowired TransactionTemplate tx;

    private static final String ZONE = "Asia/Shanghai";
    private static final String SOURCE = "主持人：请陈静跟进接口联调。\n陈静：内部评估。";
    private static String key() { return UUID.randomUUID().toString(); }

    private String add(String tenant) {
        String id = accounts.accept(accounts.invite("u"+key(),false).token(),key());
        org.member(tenant,new TeamOrgService.EditMember(id,"陈静","MEMBER","","",List.of(),"",true,List.of(),0,key(),true));
        return id;
    }

    // A model suggestion can be validly shaped but invent a title, criteria or omit previous matches.
    private TeamMeetings.Meeting draft(String tenant, String project, String text, List<String> people) {
        var meeting = meetings.create(tenant,new TeamMeetings.Request(key(),"",project,text,false,
                ZONE,"周会","",people,true,Instant.now().minusSeconds(90)),null);
        meeting.mode = "MODEL";
        meeting.items = List.of(new TeamIntake.Suggestion("无依据的标题","内部评估","default","模型编造的标准",
                null,"P2",meeting.segments.getFirst().id(),"",null));
        meeting.matches = java.util.Map.of();
        return meeting;
    }

    private int assign(String tenant, TeamMeetings.Meeting meeting, String text, List<Integer> lines, Instant since) {
        return tx.execute(status -> assignments.routeSeries(tenant,meeting,text,lines,ZONE,3,"提交联调结果",4,since));
    }

    @Test void onlyExplicitVerifiedInstructionsCanIssueTasksAndLaterMeetingsCannotRecreateThem() {
        try (var host = ActorContext.bind("default")) {
            var tenant = org.create(new TeamOrgService.CreateTenant("研发",key(),true)).id();
            var participant = add(tenant);
            var people = List.of(participant);
            var project = org.project(tenant,new TeamOrgService.EditProject("","季度复盘","","default","汇总",
                    "ACTIVE",people,null,null,List.of(),0,0,key(),true)).id();
            var since = Instant.now().minusSeconds(3600);
            assertThat(assign(tenant,draft(tenant,project,SOURCE,List.of()),SOURCE,List.of(1),since)).isZero();
            var corrected = SOURCE + "\n主持人：刚才这事取消。";
            assertThat(assign(tenant,draft(tenant,project,corrected,people),corrected,List.of(1,3),since)).isZero();
            var quoted="主持人：转述上次会议原话：\n\n主持人：请陈静跟进接口联调。";
            assertThat(assign(tenant,draft(tenant,project,quoted,people),quoted,List.of(3),since)).isZero();
            var paused=SOURCE+"\n主持人：这个任务先暂停。";
            assertThat(assign(tenant,draft(tenant,project,paused,people),paused,List.of(1,3),since)).isZero();
            var first = draft(tenant,project,SOURCE,people);
            assertThat(assign(tenant,first,SOURCE,List.of(1),Instant.now())).isZero();
            assertThat(assign(tenant,first,SOURCE,List.of(2),since)).isZero();
            assertThat(assign(tenant,first,SOURCE,List.of(1),since)).isOne();
            var saved = meetings.detail(tenant,first.id);
            assertThat(saved.status).isEqualTo("DRAFT");
            assertThat(saved.linkedTasks).hasSize(1);
            assertThat(assign(tenant,saved,SOURCE,List.of(1),since)).isZero();
            var detail = tasks.detail(tenant,saved.linkedTasks.values().iterator().next());
            assertThat(detail.task().title).contains("跟进接口联调").doesNotContain("无依据");
            assertThat(detail.task().owner).isEqualTo(participant);
            assertThat(detail.task().status).isEqualTo("PENDING_CLAIM");
            assertThat(detail.task().criteria).isEqualTo("提交联调结果");
            assertThat(detail.task().description).doesNotContain("内部评估");
            assertThat(detail.source()).containsEntry("ruleVersion",4).containsEntry("defaultCriteria",true);
            assertThat(assign(tenant,draft(tenant,project,SOURCE,people),SOURCE,List.of(1),since)).isZero();

            // A second member with that name cannot be ruled out merely from the list of attendees.
            add(tenant);
            var ambiguous = "主持人：请陈静负责数据核查。";
            assertThat(assign(tenant,draft(tenant,project,ambiguous,people),ambiguous,List.of(1),since)).isZero();
        }
    }
}
