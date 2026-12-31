package com.finflow.studio.teamops;

import com.finflow.studio.assistant.AssistantService;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.AuthController;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.auth.SessionTokenService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:team-inbox-personal;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.storage.root=./target/team-inbox-personal",
        "finflow.teamops.scan-start-ms=3600000", "finflow.teamops.due-days=3"
})
@AutoConfigureMockMvc
class TeamInboxTest extends TeamDatabaseTest {
    @Autowired MockMvc mvc;
    @Autowired FixedAccountService accounts;
    @Autowired SessionTokenService tokens;
    @Autowired TeamInbox inbox;
    @Autowired TeamMorning morning;
    @Autowired TeamMeetings meetings;
    @Autowired TeamTaskDraftLinks links;
    @Autowired ProjectService projects;
    @Autowired AssistantService assistant;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    final Instant late = Instant.now().minus(Duration.ofDays(1));
    final Instant soon = Instant.now().plus(Duration.ofHours(2));
    final Instant later = Instant.now().plus(Duration.ofDays(12));

    String key() { return UUID.randomUUID().toString(); }
    String account() { return accounts.accept(accounts.invite("u" + key(), false).token(), key()); }
    String tenant(String name) { return org.create(new CreateTenant(name, key(), true)).id(); }
    String unit(String tenant, String parent, String name) {
        return org.unit(tenant, new EditUnit(null,name,parent,"DEPARTMENT",0,key(),true)).id();
    }
    void member(String tenant, String user, String unit, String role, List<String> extra, int version, boolean enabled) {
        org.member(tenant, new EditMember(user,user,role,unit,"",List.of(),"",enabled,extra,version,key(),true));
    }
    Task create(String tenant, String unit, String project, String owner, String reviewer, List<String> collaborators,
                Instant deadline, boolean confirmed) {
        return tasks.create(tenant, new Input("项目回顾","内部资料",unit,project,null,List.of(),owner,reviewer,
                collaborators,"P1",deadline,"评审签字",null,null,key(),confirmed)).task();
    }
    Task act(String tenant, Task task, String action, String owner) {
        return tasks.act(tenant, task.id, new Command(action,task.version,key(),true,"工作安排",
                null,"现场验收","",null,"","现场核实",null,owner,null,null,null)).task();
    }
    TeamInbox.Page all() { return inbox.list("ALL",1,100); }

    @Test void morningRequiresCurrentScopeAndSeparatesManagerAndHostFromInvitees() {
        try (var lead=ActorContext.bind("default")) {
            var user=account();
            var manager=account();
            var team=tenant("研发协作");
            var unit=unit(team,"","交付");
            member(team,user,unit,"MEMBER",List.of(),0,true);
            member(team,manager,unit,"MANAGER",List.of(),0,true);
            var task=create(team,unit,"",user,"default",List.of(),later,true);
            var draft=meetings.create(team,new TeamMeetings.Request(key(),unit,"","决策：按周汇报。",false,
                    "Asia/Shanghai","启动会","",List.of(user,manager),false,late),null);
            try (var staff=ActorContext.bind(user)) {
                task=act(team,act(team,task,"CLAIM",""),"BLOCK","");
                assertThat(morning.read().getBody().items()).isEmpty();
            }
            var response=morning.read();
            assertThat(response.getHeaders().getCacheControl()).contains("no-store");
            assertThat(response.getBody().items()).filteredOn(i->team.equals(i.tenantId()))
                    .extracting(TeamMorning.Item::id).containsExactlyInAnyOrder(task.id,draft.id);
            try (var admin=ActorContext.bind(manager)) {
                var panel=morning.read().getBody();
                assertThat(panel.actor()).isEqualTo(manager);
                assertThat(panel.items()).extracting(TeamMorning.Item::reason).containsExactly("NEEDS_HELP");
            }
            member(team,manager,unit,"MEMBER",List.of(),1,true);
            try (var admin=ActorContext.bind(manager)) {
                assertThat(morning.read().getBody().items()).isEmpty();
            }
        }
    }

    @Test void morningFocusSurfacesAManagersReplyBeforeLimitingTheQueueAndForgetsItAfterResume() {
        try (var lead = ActorContext.bind("default")) {
            var user = account();
            var team = tenant("现场支持");
            member(team,user,"","MEMBER",List.of(),0,true);
            var task = create(team,"","",user,"default",List.of(),later,true);
            for (int i=0;i<10;i++) create(team,"","",user,"default",List.of(),soon,true);
            String revision;
            try (var staff = ActorContext.bind(user)) {
                task=act(team,act(team,task,"CLAIM",""),"BLOCK","");
                var page=inbox.focus(true,all().revision()).orElseThrow();
                assertThat(page.total()).isEqualTo(11);
                assertThat(page.items()).hasSize(8);
                assertThat(page.counts()).isEqualTo(all().counts());
                revision=page.revision();
                assertThat(inbox.focus(true,revision)).isEmpty();
            }
            task=tasks.act(team,task.id,new Command("GUIDANCE",task.version,key(),true,"",null,
                    "请按已确认的口径继续","",null,"","",null,"",null,null,null)).task();
            try (var staff = ActorContext.bind(user)) {
                var page=inbox.focus(true,revision).orElseThrow();
                var first=page.items().getFirst();
                assertThat(first.id()).isEqualTo(task.id);
                assertThat(first.signal()).isEqualTo("GUIDANCE");
                assertThat(first.version()).isEqualTo(task.version);
                assertThat(inbox.focus(true,page.revision())).isEmpty();
                task=act(team,task,"RESUME","");
                assertThat(inbox.focus(true,page.revision()).orElseThrow().items())
                        .allMatch(item -> item.signal().isEmpty());
            }
            task=tasks.act(team,task.id,new Command("REMIND",task.version,key(),true,"",null,
                    "请更新进展","",null,"","",null,"",null,null,null)).task();
            try (var staff = ActorContext.bind(user)) {
                var first=inbox.focus(true,"").orElseThrow().items().getFirst();
                assertThat(first.signal()).isEqualTo("REMIND");
                assertThat(first.version()).isEqualTo(task.version);
            }
            member(team,user,"","MEMBER",List.of(),1,false);
            try (var staff = ActorContext.bind(user)) {
                assertThat(inbox.focus(true,"").orElseThrow().items()).isEmpty();
            }
        }
    }

    @Test void membershipChangeIsVisibleToTheBadgeWithoutAnyTask() {
        try (var ignored = ActorContext.bind("default")) {
            var user = account();
            var org = tenant("空项目");
            String before, joined;
            try (var staff = ActorContext.bind(user)) {
                var badge = inbox.read("ALL",1,10,0,true,true,"").orElseThrow();
                assertThat(badge.hasTeams()).isFalse();
                before = badge.revision();
            }
            member(org,user,"","MEMBER",List.of(),0,true);
            try (var staff = ActorContext.bind(user)) {
                var badge = inbox.read("ALL",1,10,0,true,true,before).orElseThrow();
                assertThat(badge.hasTeams()).isTrue();
                assertThat(badge.total()).isZero();
                assertThat(all().hasTeams()).isTrue();
                assertThat(inbox.search("ALL",1,10,1,"","周报").orElseThrow().hasTeams()).isTrue();
                joined = badge.revision();
            }
            member(org,user,"","MEMBER",List.of(),1,false);
            try (var staff = ActorContext.bind(user)) {
                assertThat(inbox.read("ALL",1,10,0,true,true,joined).orElseThrow().hasTeams()).isFalse();
            }
        }
    }

    @Test void privateTaskBookmarkRechecksOwnershipProjectAndLiveTaskAccess() throws Exception {
        mvc.perform(get("/api/teamops/inbox/draft-link")).andExpect(status().isUnauthorized());
        try (var ignored = ActorContext.bind("default")) {
            var user = account();
            var tenant = tenant("草稿关联");
            member(tenant,user,"","MEMBER",List.of(),0,true);
            var first = create(tenant,"","",user,"default",List.of(),later,true);
            var second = create(tenant,"","",user,"default",List.of(),later,true);
            var colleague = account();
            member(tenant,colleague,"","MEMBER",List.of(),0,true);
            var hidden = create(tenant,"","",colleague,"default",List.of(),later,true);
            var target = new TeamTaskDraftLinks.Target(tenant,first.id);
            String session, personal, replacement;
            TeamTaskDraftLinks.Bind link;
            try (var staff = ActorContext.bind(user)) {
                personal = projects.create("工作草稿","").id();
                session = assistant.createSession(personal,"私人草稿").id();
                replacement = projects.create("另一个项目","").id();
                assertThat(links.read(personal,session).getBody()).isNull();
                var stale = new TeamTaskDraftLinks.Bind(personal,session,tenant,first.id,first.version);
                var active = act(tenant,first,"CLAIM","");
                assertThatThrownBy(() -> links.bind(stale)).isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> links.bind(new TeamTaskDraftLinks.Bind(personal,session,tenant,hidden.id,hidden.version)))
                        .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> links.bind(new TeamTaskDraftLinks.Bind(replacement,session,tenant,first.id,active.version)))
                        .isInstanceOf(AccessDeniedException.class);
                link = new TeamTaskDraftLinks.Bind(personal,session,tenant,first.id,active.version);
                assertThat(links.bind(link).getBody()).isEqualTo(target);
                assertThat(links.bind(link).getBody()).isEqualTo(target);
                assertThatThrownBy(() -> links.bind(new TeamTaskDraftLinks.Bind(personal,session,tenant,second.id,second.version)))
                        .isInstanceOf(IllegalArgumentException.class);
                assertThat(links.read(replacement,session).getBody()).isNull();
                assertThat(links.read(personal,session).getBody()).isEqualTo(target);
                assertThat(links.latest(tenant,first.id).getBody())
                        .isEqualTo(new TeamTaskDraftLinks.PersonalWork(personal,session));
                assertThat(links.latest(tenant,second.id).getBody()).isNull();
                assertThat(assistant.listMessages(session)).isEmpty();
                var disposable = assistant.createSession(replacement,"临时草稿").id();
                links.bind(new TeamTaskDraftLinks.Bind(replacement,disposable,tenant,first.id,active.version));
                projects.delete(replacement);
                assertThat(links.read(replacement,disposable).getBody()).isNull();
                assertThat(links.latest(tenant,first.id).getBody()).isEqualTo(new TeamTaskDraftLinks.PersonalWork(personal,session));
            }
            // A team administrator can see the task, but never someone else's private session link.
            assertThat(links.read(personal,session).getBody()).isNull();
            assertThat(links.latest(tenant,first.id).getBody()).isNull();
            assertThatThrownBy(() -> links.bind(link)).isInstanceOf(AccessDeniedException.class);
            member(tenant,user,"","MEMBER",List.of(),1,false);
            try (var staff = ActorContext.bind(user)) {
                assertThat(links.read(personal,session).getBody()).isNull();
                assertThatThrownBy(() -> links.bind(link)).isInstanceOf(AccessDeniedException.class);
                assertThat(links.latest(tenant,first.id).getBody()).isNull();
                assertThat(assistant.getSession(session).projectId()).isEqualTo(personal);
            }
        }
    }

    @Test void requiresTheCurrentSessionAndCombinesOnlyItsOrganizations() throws Exception {
        mvc.perform(get("/api/teamops/inbox")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/teamops/inbox/revision")).andExpect(status().isUnauthorized());
        assertThatThrownBy(this::all).isInstanceOf(AccessDeniedException.class);
        String staff, first, second;
        try (var ignored = ActorContext.bind("default")) {
            staff = account();
            first = tenant("北区");
            second = tenant("南区");
            var outsider = account();
            var third = tenant("无权查看");
            member(third, outsider, "", "MEMBER", List.of(), 0, true);
            create(third, "", "", outsider, "default", List.of(), late, true);
            for (String t : List.of(first, second)) member(t,staff,"","MEMBER",List.of(),0,true);
            create(first,"","",staff,"default",List.of(),late,true);
            create(second,"","",staff,"default",List.of(),soon,true);
        }
        var cookie = new Cookie(AuthController.COOKIE_NAME, tokens.issue(staff));
        var search="/api/teamops/inbox/search";
        String body="""
                {"keyword":"南区","filter":"ALL","page":1,"size":1,"decisionPage":1}
                """;
        mvc.perform(post(search).cookie(cookie).contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.counts.ALL").value(1))
                .andExpect(jsonPath("$.allCounts.ALL").value(2)).andExpect(jsonPath("$.items[0].tenantId").value(second));
        mvc.perform(post(search).cookie(cookie).contentType("application/json").content(body.replace("南区","无权查看")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(post(search).cookie(cookie).contentType("application/json").content(body.replace("南区","%")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(post(search).cookie(cookie).contentType("application/json").content(body.replace("南区","x".repeat(101))))
                .andExpect(status().isBadRequest());
        try (var ignored=ActorContext.bind(staff)) {
            var page=inbox.search("ALL",1,1,1,"","北区").orElseThrow();
            assertThat(inbox.search("ALL",1,1,1,page.revision(),"南区").orElseThrow().items())
                    .extracting(TeamInbox.Item::tenantId).containsExactly(second);
            assertThat(inbox.search("ALL",2,1,1,page.revision(),"项目回顾").orElseThrow().items())
                    .extracting(TeamInbox.Item::tenantId).containsExactly(second);
        }
        mvc.perform(get("/api/teamops/inbox").cookie(cookie).param("countsOnly","true").param("decisionPage","1"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.counts.ALL").value(2))
                .andExpect(jsonPath("$.items.length()").value(0)).andExpect(jsonPath("$.decisions.items.length()").value(0));
        mvc.perform(get("/api/teamops/inbox").cookie(cookie).param("size","1").param("username","default"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].tenantName").value("北区"))
                .andExpect(jsonPath("$.items[0].description").doesNotExist())
                .andExpect(jsonPath("$.counts.CLAIM").value(2)).andExpect(jsonPath("$.counts.DUE").value(1))
                .andExpect(jsonPath("$.counts.OVERDUE").value(1));
        mvc.perform(get("/api/teamops/inbox/revision").cookie(cookie))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revision").isString());
        mvc.perform(get("/api/teamops/inbox").cookie(cookie).param("page","2").param("size","1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].tenantId").value(second));
        mvc.perform(get("/api/teamops/inbox").cookie(cookie).param("size","101")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/teamops/inbox").cookie(cookie).param("filter","OTHER")).andExpect(status().isBadRequest());
        try (var ignored = ActorContext.bind("default")) { accounts.setEnabled(staff, false); }
        mvc.perform(get("/api/teamops/inbox/revision").cookie(cookie)).andExpect(status().isUnauthorized());
        try (var ignored = ActorContext.bind(staff)) { assertThatThrownBy(this::all).isInstanceOf(AccessDeniedException.class); }
    }

    @Test void onlyTheCurrentReviewerGetsTheReviewAndTerminalWorkDisappears() {
        try (var ignored = ActorContext.bind("default")) {
            var t = tenant("审查组");
            var user = account();
            var other = account();
            member(t,user,"","MEMBER",List.of(),0,true);
            member(t,other,"","MEMBER",List.of(),0,true);
            var own = create(t,"","",user,"default",List.of(),soon,true);
            var collab = create(t,"","",other,"default",List.of(user),late,true);
            var review = create(t,"","",other,user,List.of(),later,true);
            var draft = create(t,"","",user,"default",List.of(),late,false);
            try (var staff = ActorContext.bind(user)) {
                assertThat(all().items()).extracting(TeamInbox.Item::id).containsExactly(own.id,collab.id);
                assertThat(all().counts()).containsEntry("COLLABORATING",1L).containsEntry("OWNED",1L)
                        .containsEntry("REVIEW",0L).containsEntry("DRAFT",0L);
            }
            act(t,draft,"CANCEL","");
            Task submitted;
            try (var worker = ActorContext.bind(other)) {
                submitted = act(t, act(t, review, "CLAIM", ""), "SUBMIT", "");
            }
            try (var staff = ActorContext.bind(user)) {
                assertThat(all().items()).extracting(TeamInbox.Item::role)
                        .containsExactly("REVIEWER","OWNER","COLLABORATOR");
                assertThat(inbox.list("REVIEW",1,5).items()).extracting(TeamInbox.Item::id).containsExactly(review.id);
                act(t,submitted,"ACCEPT","");
                assertThat(inbox.list("REVIEW",1,5).total()).isZero();
            }
            act(t,own,"ASSIGN",other);
            act(t,collab,"CANCEL","");
            try (var staff = ActorContext.bind(user)) {
                assertThat(all().total()).isZero();
                assertThat(all().counts().values()).containsOnly(0L);
            }
        }
    }

    @Test void conditionalRefreshSkipsUnrelatedActivityAndRechecksSessionAndScope() throws Exception {
        String user, other, tenant;
        Task mine;
        try (var leader = ActorContext.bind("default")) {
            tenant = tenant("个人刷新");
            user = account();
            other = account();
            member(tenant,user,"","MEMBER",List.of(),0,true);
            member(tenant,other,"","MEMBER",List.of(),0,true);
            mine = create(tenant,"","",user,"default",List.of(),soon,true);
        }
        var cookie = new Cookie(AuthController.COOKIE_NAME, tokens.issue(user));
        String watch;
        try (var staff = ActorContext.bind(user)) {
            watch = inbox.read("ALL",1,10,0,false,true,"").orElseThrow().revision();
        }
        try (var leader = ActorContext.bind("default")) {
            create(tenant,"","",other,"default",List.of(),late,true);
        }
        var url = "/api/teamops/inbox";
        mvc.perform(get(url).cookie(cookie).param("watch","true").param("since",watch))
                .andExpect(status().isNoContent()).andExpect(header().string("Cache-Control","no-store"));
        mvc.perform(get(url).cookie(cookie).param("since",watch))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        try (var staff = ActorContext.bind(user)) { act(tenant,mine,"CLAIM",""); }
        mvc.perform(get(url).cookie(cookie).param("watch","true").param("since",watch))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].status").value("IN_PROGRESS"));
        try (var staff = ActorContext.bind(user)) {
            watch = inbox.read("ALL",1,10,0,true,true,"").orElseThrow().revision();
        }
        try (var leader = ActorContext.bind("default")) { member(tenant,user,"","MEMBER",List.of(),1,false); }
        mvc.perform(get(url).cookie(cookie).param("watch","true").param("since",watch))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        try (var leader = ActorContext.bind("default")) { accounts.accept(accounts.invite(user,true).token(),key()); }
        mvc.perform(get(url).cookie(cookie).param("watch","true").param("since",watch))
                .andExpect(status().isUnauthorized());
    }

    @Test void personalFiltersReflectTheSameTaskAsWorkMovesForward() {
        try (var ignored = ActorContext.bind("default")) {
            var user = account();
            var tenant = tenant("执行组");
            member(tenant,user,"","MEMBER",List.of(),0,true);
            var work = create(tenant,"","",user,"default",List.of(),Instant.now(),true);
            try (var staff = ActorContext.bind(user)) {
                assertThat(inbox.list("TODAY",1,5).items()).extracting(TeamInbox.Item::id).containsExactly(work.id);
                work = act(tenant,work,"CLAIM","");
                assertThat(inbox.list("IN_PROGRESS",1,5).total()).isOne();
                work = act(tenant,work,"BLOCK","");
                assertThat(inbox.list("BLOCKED",1,5).total()).isOne();
                assertThat(inbox.list("IN_PROGRESS",1,5).total()).isZero();
                work = act(tenant,work,"RESUME","");
                act(tenant,work,"SUBMIT","");
                assertThat(inbox.list("SUBMITTED",1,5).total()).isOne();
                assertThat(inbox.list("REVIEW",1,5).total()).isZero();
            }
        }
    }

    @Test void returnedWorkIsCountedSeparatelyUntilResubmittedOrAccessEnds() {
        try (var lead = ActorContext.bind("default")) {
            var owner = account();
            var collaborator = account();
            var team = tenant("修订组");
            var other = tenant("其他团队");
            member(team,owner,"","MEMBER",List.of(),0,true);
            member(team,collaborator,"","MEMBER",List.of(),0,true);
            member(other,owner,"","MEMBER",List.of(),0,true);
            var task = create(team,"","",owner,"default",List.of(collaborator),later,true);
            var work = create(other,"","",owner,"default",List.of(),later,true);
            String before;
            try (var staff = ActorContext.bind(owner)) {
                act(other,work,"CLAIM","");
                task = act(team,act(team,task,"CLAIM",""),"SUBMIT","");
                before = inbox.focus(true,"").orElseThrow().revision();
            }
            task = act(team,task,"RETURN","");
            var filter = "RETURNED_FOR_REVISION";
            // Reviewing a result is not itself a personal responsibility after returning it.
            assertThat(inbox.list(filter,1,100).items()).extracting(TeamInbox.Item::id).doesNotContain(task.id);
            try (var peer = ActorContext.bind(collaborator)) {
                assertThat(inbox.list(filter,1,6).items()).extracting(TeamInbox.Item::role).containsExactly("COLLABORATOR");
            }
            member(team,collaborator,"","MEMBER",List.of(),1,false);
            try (var peer = ActorContext.bind(collaborator)) {
                assertThat(inbox.list(filter,1,6).total()).isZero();
                assertThat(all().counts()).containsEntry(filter,0L);
            }
            member(team,collaborator,"","MEMBER",List.of(),2,true);
            try (var staff = ActorContext.bind(owner)) {
                var focus = inbox.focus(true,before).orElseThrow();
                assertThat(focus.counts()).containsEntry(filter,1L).containsEntry("IN_PROGRESS",1L)
                        .containsEntry("SUBMITTED",0L).containsEntry("ALL",2L);
                var returned = inbox.list(filter,1,6);
                assertThat(returned.counts()).isEqualTo(focus.counts());
                assertThat(returned.items()).extracting(TeamInbox.Item::id).containsExactly(task.id);
                assertThat(returned.items().getFirst().version()).isEqualTo(task.version);
                assertThat(inbox.search(filter,1,6,0,"","其他团队").orElseThrow().total()).isZero();
                act(team,task,"SUBMIT","");
                assertThat(inbox.list(filter,1,6).total()).isZero();
                assertThat(inbox.focus(true,focus.revision()).orElseThrow().counts())
                        .containsEntry(filter,0L).containsEntry("SUBMITTED",1L);
            }
        }
    }

    @Test void departmentMoveSecondaryAffiliationAndTenantRemovalRefreshTheInbox() {
        try (var ignored = ActorContext.bind("default")) {
            var user = account();
            String empty;
            try (var staff = ActorContext.bind(user)) { empty = inbox.revision(); }
            var t = tenant("团队");
            var first = unit(t,"","研发");
            var child = unit(t,first,"数据");
            var second = unit(t,"","销售");
            member(t,user,child,"MEMBER",List.of(),0,true);
            var work = create(t,first,"",user,"default",List.of(),later,true);
            try (var staff = ActorContext.bind(user)) {
                assertThat(inbox.revision()).isNotEqualTo(empty);
                assertThat(all().items()).extracting(TeamInbox.Item::id).containsExactly(work.id);
                assertThat(all().items().getFirst().unitName()).isEqualTo("研发");
            }
            member(t,user,second,"MEMBER",List.of(),1,true);
            try (var staff = ActorContext.bind(user)) { assertThat(all().items()).isEmpty(); }
            member(t,user,second,"MEMBER",List.of(child),2,true);
            String revision;
            try (var staff = ActorContext.bind(user)) {
                var page = all();
                assertThat(page.items()).hasSize(1);
                revision = page.revision();
            }
            member(t,user,second,"MEMBER",List.of(child),3,false);
            try (var staff = ActorContext.bind(user)) {
                assertThat(all().items()).isEmpty();
                assertThat(inbox.revision()).isNotEqualTo(revision);
            }
        }
    }

    @Test void draftsRequireBothAuthorshipAndCurrentManagementAndProjectMembershipIsRechecked() {
        try (var ignored = ActorContext.bind("default")) {
            var t = tenant("组织");
            var lead = account();
            var staff = account();
            var first = unit(t,"","研发");
            var child = unit(t,first,"数据");
            var second = unit(t,"","市场");
            member(t,lead,first,"MANAGER",List.of(),0,true);
            member(t,staff,second,"MEMBER",List.of(),0,true);
            String project = org.project(t,new EditProject(null,"联动项目",child,"default","目标","ACTIVE",
                    List.of(staff),null,null,List.of(),0,0,key(),true)).id();
            var assigned = create(t,child,project,staff,"default",List.of(),later,true);
            create(t,child,project,staff,"default",List.of(),soon,false);
            try (var manager = ActorContext.bind(lead)) {
                assertThat(all().items()).isEmpty();
                var draft = create(t,child,project,staff,lead,List.of(),late,false);
                var page = all();
                assertThat(page.items()).extracting(TeamInbox.Item::id).containsExactly(draft.id);
                assertThat(page.items().getFirst().role()).isEqualTo("CREATOR");
                assertThat(page.counts()).containsEntry("DRAFT",1L).containsEntry("OVERDUE",0L);
            }
            try (var worker = ActorContext.bind(staff)) {
                var page = all();
                assertThat(page.items()).extracting(TeamInbox.Item::id).containsExactly(assigned.id);
                assertThat(page.items().getFirst().projectName()).isEqualTo("联动项目");
            }
            member(t,lead,first,"MEMBER",List.of(),1,true);
            try (var manager = ActorContext.bind(lead)) { assertThat(all().items()).isEmpty(); }
            org.project(t,new EditProject(project,"联动项目",child,"default","目标","ACTIVE",
                    List.of(),null,null,List.of(),0,1,key(),true));
            try (var worker = ActorContext.bind(staff)) { assertThat(all().items()).isEmpty(); }
        }
    }
}
