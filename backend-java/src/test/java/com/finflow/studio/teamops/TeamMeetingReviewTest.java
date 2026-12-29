package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamMeetingReview.*;
import static com.finflow.studio.teamops.TeamMeetings.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:team-meeting-review;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.teamops.meeting-model-enabled=false",
        "finflow.storage.root=./target/team-meeting-review-storage", "finflow.teamops.scan-start-ms=3600000"
})
class TeamMeetingReviewTest extends TeamDatabaseTest {
    @Autowired TeamMeetings meetings;
    @Autowired TeamMeetingReview review;
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired TaskService tasks;
    @Autowired JdbcTemplate db;

    private static String key() { return UUID.randomUUID().toString(); }
    private String member(String tenant, String name, String role) {
        String user = accounts.accept(accounts.invite("u"+key(),false).token(),"secure-testing-pass");
        org.member(tenant,new EditMember(user,name,role,"","",List.of(),"",true,List.of(),0,key(),true));
        return user;
    }

    private Meeting capture(String tenant, String project, String text, String... users) {
        return meetings.create(tenant,new Request(key(),"",project,text,false,"Asia/Shanghai","项目周会","",
                List.of(users),false,Instant.now()),null);
    }
    private Meeting publish(String tenant, Meeting m) {
        return meetings.confirm(tenant,m.id,new Confirmation(key(),m.version,m.minutes,true));
    }
    private TaskModels.Input input(Meeting m) {
        var item = m.items.getFirst();
        return new TaskModels.Input(item.title(),item.description(),"",m.projectId,null,List.of(),item.owner(),
                "default",List.of(),"P2",Instant.now().plusSeconds(30000),"提交报告",m.id,item.segmentId(),key(),true);
    }

    @Test void previousMinutesRequireCurrentMembershipAndUseLiteralTitles(@Autowired TeamMeetingLookup lookup) {
        try (var actor=ActorContext.bind("default")) {
            String tenant=org.create(new CreateTenant("会议检索",key(),true)).id();
            String invited=member(tenant,"王红","MEMBER"), outsider=member(tenant,"李强","MEMBER");
            var draft=meetings.create(tenant,new Request(key(),"","","决策：下周三交付。\n发言人：非纪要内容",
                    false,"Asia/Shanghai","研发%_例会","",List.of(invited),false,Instant.now().minusSeconds(20)),null);
            String ask="上次研发%_例会讨论了什么？";
            assertThat(lookup.read(tenant,ask,"","","").answer()).doesNotContain("下周三交付");
            publish(tenant,draft);
            try (var visitor=ActorContext.bind(outsider)) {
                assertThat(lookup.read(tenant,ask,"","","").answer()).doesNotContain("下周三交付");
            }
            try (var participant=ActorContext.bind(invited)) {
                assertThat(lookup.read(tenant,ask,"","","").answer()).contains("下周三交付","已发布纪要");
                assertThat(lookup.read(tenant,"上次研%_例会讨论了什么？","","","").answer()).doesNotContain("下周三交付");
                assertThat(lookup.read(tenant,"今天关于不存在的会议","","","").meetings().items()).isEmpty();
            }
        }
    }

    @Test void oneUtteranceSplitsOnlyAtSeparateResponsibilitiesAndKeepsLineProvenance() {
        var people = Map.of("alice","王红","bob","李强");
        var lines = new ArrayList<Integer>();
        String text = "[00:01:20] 主持人：王红周三提交报告，验收标准：含预算，李强明天跟进客户。\n\n李强准备会议室";
        var transcript = TeamMeetingTranscript.parse(text,false,lines).splitDirectives(people,lines);
        assertThat(transcript.raw()).isEqualTo(text);
        assertThat(lines).containsExactly(1,1,3);
        assertThat(transcript.segments().getFirst().text()).isEqualTo("王红周三提交报告，验收标准：含预算");
        var second = transcript.segments().get(1);
        assertThat(second.id()).isNotEqualTo(transcript.segments().getFirst().id());
        assertThat(second.speaker()).isEqualTo("主持人");
        assertThat(second.at()).isEqualTo("00:01:20");
        assertThat(second.text()).isEqualTo("李强明天跟进客户。");
        for (String unsure : List.of("王红提供报价，李强是否跟进客户？","王红整理，发给李强确认","如果王红负责，李强跟进客户"))
            assertThat(TeamMeetingTranscript.parse(unsure,false).splitDirectives(people,null).segments()).hasSize(1);
    }

    @Test void repeatChecksKeepTicketNumbersAndDistinctWeeklyReportsSeparate() {
        var a = TeamMeetingMatches.signature("请陈静明天跟进A124客户登录问题", "alice","陈静");
        var b = TeamMeetingMatches.signature("陈静周五推进A125客户登录问题","alice","陈静");
        var c = TeamMeetingMatches.signature("陈静周一继续推进A124客户登录故障","alice","陈静");
        assertThat(TeamMeetingMatches.similarity(a,b)).isZero();
        assertThat(TeamMeetingMatches.similarity(a,c)).isEqualTo(1);
        var original=TeamMeetingMatches.signature("陈静跟进原任务 A124客户登录问题","alice","陈静");
        assertThat(TeamMeetingMatches.similarity(a,original)).isEqualTo(1);
        assertThat(TeamMeetingMatches.signature("陈静明天提交周报","alice","陈静").text()).isEqualTo("提交周报");
        var people = Map.of("a","赵强","b","王红");
        var split = TeamMeetingTranscript.parse("赵强核对订单，王红，你来更新价格",false).splitDirectives(people,null);
        assertThat(split.segments()).hasSize(2);
        assertThat(TeamIntakeRules.extract(split.segments(),true).items()).hasSize(2);
    }

    @Test void referencesAreScopedReversibleAndIdempotentAndCannotBecomeNewAssignments() {
        try (var actor = ActorContext.bind("default")) {
            var t = org.create(new CreateTenant("售后",key(),true)).id();
            String alice = member(t,"王红","MEMBER"), bob = member(t,"李强","MEMBER");
            String project = org.project(t,new EditProject(null,"售后系统","","default","","ACTIVE",List.of(alice,bob),
                    null,null,List.of(),0,0,key(),true)).id();
            var old = publish(t,capture(t,project,"请王红本周三跟进客户登录故障",alice));
            var task = tasks.create(t,input(old)).task();
            var another = capture(t,"","王红跟进客户登录故障",alice);
            assertThat(another.matches).isEmpty();
            var next = publish(t,capture(t,project,"王红下周五继续推进客户登录问题，李强明天提交方案",alice,bob));
            assertThat(next.items).extracting(TeamIntake.Suggestion::owner).containsExactly(alice,bob);
            var first = next.items.getFirst().segmentId();
            assertThat(next.matches).containsOnlyKeys(first);
            assertThat(next.reviewReasons.get(first)).contains("关联原任务");
            assertThat(next.matches.get(first).getFirst().id()).isEqualTo(task.id);
            var cmd = new Reference(key(),2,first,task.id,task.version,null,true);
            try (var attendee = ActorContext.bind(alice)) {
                assertThat(meetings.detail(t,next.id).matches).isEmpty();
                assertThat(meetings.detail(t,next.id).reviewReasons).isEmpty();
                assertThatThrownBy(() -> review.reference(t,next.id,cmd)).isInstanceOf(AccessDeniedException.class);
            }
            assertThatThrownBy(() -> review.reference(t,next.id,new Reference(key(),2,first,task.id,
                    task.version+1,null,true))).isInstanceOf(IllegalStateException.class);
            var linked = review.reference(t,next.id,cmd);
            assertThat(review.reference(t,next.id,cmd).referenceIds).isEqualTo(linked.referenceIds);
            assertThat(linked.linkedTasks).containsEntry(first,task.id);
            assertThat(linked.matches).isEmpty();
            assertThatThrownBy(() -> tasks.create(t,input(next))).isInstanceOf(IllegalStateException.class);
            assertThat(tasks.detail(t,task.id).source()).containsEntry("meetingId",old.id);
            assertThat(tasks.detail(t,task.id).task().version).isEqualTo(task.version);
            assertThat(db.queryForObject("select count(*) from team_task where tenant_id=?",Integer.class,t)).isOne();
            var undo = new Reference(key(),2,first,task.id,0,linked.referenceIds.get(first),true);
            assertThat(review.reference(t,next.id,undo).linkedTasks).isEmpty();
            var created = tasks.create(t,input(next));
            assertThat(created.task().id).isNotEqualTo(task.id);
            assertThatThrownBy(() -> review.reference(t,next.id,new Reference(key(),2,first,task.id,task.version,
                    null,true))).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void delegateIsScopedToAManagerAlreadyOnTheListAndCannotImpersonateTheHost() {
        try (var actor = ActorContext.bind("default")) {
            String t = org.create(new CreateTenant("工程",key(),true)).id();
            String lead = member(t,"赵强","LEADER"), peer = member(t,"王红","MEMBER"), outsider = member(t,"李强","LEADER");
            var draft = capture(t,"","王红准备会议资料",lead,peer);
            for (String denied : List.of(peer,outsider))
                assertThatThrownBy(() -> review.access(t,draft.id,new Access(key(),1,0,"DEPUTY",denied,null,true)))
                        .isInstanceOf(AccessDeniedException.class);
            var approve = new Access(key(),1,0,"DEPUTY",lead,null,true);
            assertThat(review.access(t,draft.id,approve).deputy).isEqualTo(lead);
            assertThat(review.access(t,draft.id,approve).accessVersion).isOne();
            assertThatThrownBy(() -> review.access(t,draft.id,new Access(key(),1,0,"DEPUTY","",null,true)))
                    .isInstanceOf(IllegalStateException.class);
            try (var deputy = ActorContext.bind(lead)) {
                assertThat(meetings.list(t,1).items()).extracting(m -> m.id).contains(draft.id);
                assertThat(meetings.detail(t,draft.id).canEdit).isTrue();
                var published = publish(t,draft);
                assertThat(published.host).isEqualTo("default");
                assertThat(meetings.revision(t,draft.id,2).actor()).isEqualTo(lead);
                assertThat(meetings.minutesForDelivery(t,draft.id).canEdit).isFalse();
                assertThatThrownBy(() -> meetings.recording(t,draft.id)).isInstanceOf(AccessDeniedException.class);
            }
            review.access(t,draft.id,new Access(key(),2,1,"DEPUTY","",null,true));
            try (var former = ActorContext.bind(lead)) {
                assertThat(meetings.detail(t,draft.id).canEdit).isFalse();
                assertThatThrownBy(() -> review.access(t,draft.id,new Access(key(),2,2,"TAKE_OVER","",null,true)))
                        .isInstanceOf(AccessDeniedException.class);
            }
        }
    }

    @Test void onlyAnExistingManagingAttendeeCanTakeOverPublishedOrphanAndPruneRevokedPeople() {
        try (var actor = ActorContext.bind("default")) {
            String t = org.create(new CreateTenant("运营",key(),true)).id();
            String host = member(t,"项目经理","LEADER"), peer = member(t,"王红","MEMBER");
            Meeting draft, published;
            try (var original = ActorContext.bind(host)) {
                draft = capture(t,"","未公开的草稿","default",peer);
                published = publish(t,capture(t,"","提交计划","default",peer));
            }
            for (String user : List.of(host,peer))
                org.member(t,new EditMember(user,"已离岗","MEMBER","","",List.of(),"",false,List.of(),1,key(),true));
            assertThatThrownBy(() -> meetings.detail(t,draft.id)).isInstanceOf(AccessDeniedException.class);
            assertThat(meetings.detail(t,published.id).canTakeOver).isTrue();
            var next = review.access(t,published.id,new Access(key(),2,0,"TAKE_OVER","",null,true));
            assertThat(next.canEdit).isTrue();
            assertThatThrownBy(() -> meetings.revision(t,published.id,1)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> publish(t,next)).isInstanceOf(IllegalStateException.class);
            assertThat(next.inactiveParticipants).containsExactly(peer);
            var fixed = review.access(t,published.id,new Access(key(),2,1,"PRUNE","",List.of(peer),true));
            assertThat(fixed.participants).containsExactly("default");
            assertThat(publish(t,fixed).version).isEqualTo(3);
        }
    }
}
