package com.finflow.studio.teamops;

import com.finflow.studio.auth.*;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:team-task;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.storage.root=./target/team-task-storage",
        "finflow.teamops.scan-start-ms=3600000"
})
@AutoConfigureMockMvc
class TeamTaskTest extends TeamDatabaseTest {
    @Autowired MockMvc mvc;
    @Autowired SessionTokenService tokens;
    @Autowired FixedAccountService accounts;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    @Autowired TeamAnalysis analytics;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    String tenant, child, dept, staff, manager, other, project;
    ActorContext.Scope principal;
    Instant due = Instant.now().plus(Duration.ofDays(10)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

    String key() { return UUID.randomUUID().toString(); }

    @BeforeEach void setup() {
        principal = ActorContext.bind("default");
        tenant = org.create(new CreateTenant("产品事业群",key(),true)).id();
        dept = org.unit(tenant,new EditUnit(null,"交付部","","DEPARTMENT",0,key(),true)).id();
        child = org.unit(tenant,new EditUnit(null,"数据组",dept,"TEAM",0,key(),true)).id();
        var second = org.unit(tenant,new EditUnit(null,"市场部","","DEPARTMENT",0,key(),true)).id();
        manager = enroll("主管",dept,"MANAGER");
        staff = enroll("小林",child,"MEMBER");
        other = enroll("其他主管",second,"MANAGER");
        project = org.project(tenant,new EditProject("","数据迁移",child,manager,"迁移记录","ACTIVE",
                List.of(staff),null,due,List.of(),40,0,key(),true)).id();
    }

    @AfterEach void close() { principal.close(); }

    String enroll(String name, String unit, String role) {
        String username = accounts.accept(accounts.invite("u"+key(),false).token(),key());
        org.member(tenant,new EditMember(username,name,role,unit,"工程",List.of("报表"),"",true,List.of(),0,key(),true));
        return username;
    }

    Input input(boolean confirmed, String request) {
        return new Input("报表迁移验收","任务说明",child,project,null,List.of(),staff,manager,List.of(),
                "P1",due,"数据一致",null,null,request,confirmed);
    }

    Command command(Task t, String action, Map<String,Object> fields) {
        var data = new HashMap<String,Object>(Map.of("action",action,"confirmed",true,"version",t.version,"requestId",key()));
        data.putAll(fields);
        return json.convertValue(data,Command.class);
    }

    Task act(Task t, String action, Map<String,Object> fields) {
        return tasks.act(tenant,t.id,command(t,action,fields)).task();
    }

    Page list(String filter) { return tasks.list(tenant,"","","",filter,"",false,1,10); }

    @Test void executionRollsUpVisibleFormalTasksIndependentlyOfAcceptanceAndPagination() {
        var tracked = tasks.create(tenant,input(true,key())).task();
        var standalone = tasks.create(tenant,new Input("项目外核对","",child,"",null,List.of(),staff,manager,
                List.of(),"P2",due,"提交核对记录",null,null,key(),true)).task();
        var obsolete = tasks.create(tenant,input(true,key())).task();
        tasks.create(tenant,input(false,key()));
        tasks.create(tenant,new Input("待确认","",child,project,null,List.of(),staff,manager,
                List.of(),"P2",null,"",null,null,key(),false));
        Task working, cancelled;
        try (var ignored = ActorContext.bind(staff)) {
            act(act(tracked,"CLAIM",Map.of()),"PROGRESS",Map.of("progress",30,"note","梳理字段"));
            working = act(act(standalone,"CLAIM",Map.of()),"PROGRESS",Map.of("progress",50,"note","核对中"));
            cancelled = act(act(obsolete,"CLAIM",Map.of()),"PROGRESS",Map.of("progress",90,"note","待确认"));
        }
        act(cancelled,"CANCEL",Map.of("reason","重复工作"));
        assertThat(list("ALL").groups()).filteredOn(g -> g.unitId().equals(dept)).singleElement()
                .satisfies(g -> assertThat(g.progressSum()).isEqualTo(80));
        Task submitted;
        try (var ignored = ActorContext.bind(staff)) {
            submitted = act(working,"SUBMIT",Map.of("note","已核对","noEvidenceReason","现场查看"));
        }
        var page = tasks.list(tenant,dept,"","","OPEN","",false,1,1);
        assertThat(page.items()).hasSize(1);
        assertThat(page.groups()).filteredOn(g -> !g.dimension().equals("project")).hasSize(3).allSatisfy(g -> {
            assertThat(g.formal()).isEqualTo(2);
            assertThat(g.progressSum()).isEqualTo(130);
            assertThat(g.accepted()).isZero();
        });
        assertThat(page.groups()).filteredOn(g -> g.dimension().equals("project"))
                .extracting(Group::projectId,Group::formal,Group::progressSum)
                .containsExactlyInAnyOrder(tuple(project,1L,30L),tuple("",1L,100L));
        try (var ignored = ActorContext.bind(other)) {
            assertThat(list("ALL").groups()).isEmpty();
        }
        Task returned;
        try (var ignored = ActorContext.bind(manager)) {
            returned = act(submitted,"RETURN",Map.of("reason","请复核"));
            assertThat(list("ALL").groups()).anyMatch(g -> g.unitId().equals(child) && g.progressSum()==80);
        }
        Task retry;
        try (var ignored = ActorContext.bind(staff)) {
            retry = act(returned,"SUBMIT",Map.of("note","复核完毕","noEvidenceReason","现场查看"));
        }
        try (var ignored = ActorContext.bind(manager)) {
            assertThat(act(retry,"ACCEPT",Map.of()).progress).isEqualTo(50);
        }
        assertThat(list("OPEN").groups()).anyMatch(g -> g.unitId().equals(dept) && g.formal()==2
                && g.progressSum()==130 && g.accepted()==1);
    }

    @Test void fullLifecycleRejectsInvalidTransitionsAndCountsOnlyReviewedWork() {
        var in = input(false,key());
        var draft = tasks.create(tenant,in).task();
        assertThat(tasks.create(tenant,in).task().id).isEqualTo(draft.id);
        assertThatThrownBy(() -> tasks.create(tenant,input(true,in.requestId()))).isInstanceOf(IllegalStateException.class);
        assertThat(list("DRAFT").total()).isOne();
        Task pending = act(draft,"CONFIRM",Map.of("draft",input(true,key())));
        assertThat(pending.status).isEqualTo("PENDING_CLAIM");
        assertThatThrownBy(() -> act(pending,"CLAIM",Map.of())).isInstanceOf(AccessDeniedException.class);
        assertThat(list("ALL").counts().get("ACCEPTED")).isZero();
        Task submitted;
        try (var ignored = ActorContext.bind(staff)) {
            assertThatThrownBy(() -> act(pending,"REJECT",Map.of())).isInstanceOf(IllegalArgumentException.class);
            var working = act(pending,"CLAIM",Map.of());
            var stale = command(working,"PROGRESS",Map.of("progress",20,"note","读取中"));
            var progress = act(working,"PROGRESS",Map.of("progress",100,"note","已上线","nextStep","送审"));
            assertThatThrownBy(() -> tasks.act(tenant,working.id,stale)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> act(progress,"SUBMIT",Map.of("note","完成"))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> act(progress,"SUBMIT",Map.of("note","完成","evidenceUrl","javascript:alert(1)")))
                    .isInstanceOf(IllegalArgumentException.class);
            submitted = act(progress,"SUBMIT",Map.of("note","已上线","evidenceUrl","https://example.org/result"));
            assertThatThrownBy(() -> act(submitted,"ACCEPT",Map.of())).isInstanceOf(AccessDeniedException.class);
        }
        assertThat(list("SUBMITTED").total()).isOne();
        assertThat(list("ACCEPTED").total()).isZero();
        assertThatThrownBy(() -> act(submitted,"ACCEPT",Map.of())).isInstanceOf(AccessDeniedException.class);
        Task returned;
        try (var ignored = ActorContext.bind(manager)) {
            assertThat(list("DECISION").total()).isOne();
            assertThatThrownBy(() -> act(submitted,"RETURN",Map.of())).isInstanceOf(IllegalArgumentException.class);
            returned = act(submitted,"RETURN",Map.of("reason","补一份凭据"));
        }
        Task retry;
        try (var ignored = ActorContext.bind(staff)) {
            retry = act(returned,"SUBMIT",Map.of("note","已当面说明","noEvidenceReason","现场验收"));
        }
        try (var ignored = ActorContext.bind(manager)) {
            var accepted = act(retry,"ACCEPT",Map.of("note","确认一致"));
            assertThat(accepted.actions).isEmpty();
            assertThat(tasks.detail(tenant,draft.id).history()).extracting(Activity::action)
                    .containsExactly("ACCEPT","SUBMIT","RETURN","SUBMIT","PROGRESS","CLAIM","ASSIGN","CONFIRM","REVIEW","DRAFT");
        }
        var page = tasks.list(tenant,dept,project,staff,"ACCEPTED","报表",false,1,1);
        assertThat(page.total()).isOne();
        assertThat(page.groups()).anyMatch(g -> g.unitId().equals(dept) && g.formal() == 1 && g.accepted() == 1);
        var brief = analytics.brief(tenant,"数据迁移项目周报","","","",false);
        assertThat(brief.sources()).hasSize(1);
        assertThat(brief.answer()).contains("验收通过 1 项","退回 1 项","提交 1 项");
    }

    @Test void scopesHideCancelledDraftsOtherDepartmentsAndOtherTenants() {
        var t = tasks.create(tenant,input(false,key())).task();
        act(t,"CANCEL",Map.of("reason","更正"));
        var otherTenant = org.create(new CreateTenant("独立组织",key(),true)).id();
        assertThatThrownBy(() -> tasks.detail(otherTenant,t.id)).isInstanceOf(AccessDeniedException.class);
        try (var ignored = ActorContext.bind(staff)) {
            assertThat(list("ALL").total()).isZero();
            assertThat(tasks.visible(tenant,t.id)).isFalse();
        }
        var sent = tasks.create(tenant,input(true,key())).task();
        try (var ignored = ActorContext.bind(other)) {
            assertThat(list("ALL").total()).isZero();
            assertThatThrownBy(() -> tasks.detail(tenant,sent.id)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> tasks.create(tenant,input(true,key()))).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> analytics.suggest(tenant,child,project,"报表")).isInstanceOf(AccessDeniedException.class);
        }
        assertThatThrownBy(() -> tasks.create(tenant,new Input("越权","",child,project,null,null,other,manager,
                null,"P1",due,"验收",null,null,key(),true))).isInstanceOf(AccessDeniedException.class);
    }

    @Test void rejectionBlockExtensionAndReviewerHandover() {
        var sent = tasks.create(tenant,input(true,key())).task();
        Task rejected;
        try (var ignored = ActorContext.bind(staff)) {
            rejected = act(sent,"REJECT",Map.of("reason","时间冲突"));
        }
        var assigned = act(rejected,"ASSIGN",Map.of("owner",staff,"reason","排期已协调"));
        Task requested;
        try (var ignored = ActorContext.bind(staff)) {
            Task claimed = act(assigned,"CLAIM",Map.of());
            var blocked = act(claimed,"BLOCK",Map.of("reason","上游未提供口径"));
            assertThat(list("RISK").total()).isOne();
            var active = act(blocked,"RESUME",Map.of());
            requested = act(active,"EXTEND",Map.of("dueAt",due.plusSeconds(3600),"reason","重新对账"));
            assertThat(requested.dueAt).isEqualTo(due);
            assertThatThrownBy(() -> act(requested,"APPROVE_EXTENSION",Map.of())).isInstanceOf(AccessDeniedException.class);
        }
        var approved = act(requested,"APPROVE_EXTENSION",Map.of());
        assertThat(approved.dueAt).isEqualTo(due.plusSeconds(3600));
        var transfer = act(approved,"HANDOVER",Map.of("reason","调岗","reviewer","default","collaborators",List.of()));
        assertThat(transfer.reviewer).isEqualTo("default");
    }

    @Test void rejectsCyclesThatTraverseBothSubtasksAndDependencies() {
        var root = tasks.create(tenant,input(true,key())).task();
        var dependent = tasks.create(tenant,new Input("下游","",child,project,null,List.of(root.id),staff,
                manager,List.of(),"P1",due,"对账",null,null,key(),true)).task();
        assertThat(dependent.risks).contains("DEPENDENCY");
        assertThatThrownBy(() -> tasks.create(tenant,new Input("子任务","",child,project,root.id,List.of(dependent.id),
                staff,manager,List.of(),"P1",due,"核对结果",null,null,key(),true)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("循环");
        assertThat(list("ALL").total()).isEqualTo(2);
    }

    @Test void duplicateConcurrentCommandsCommitOnce() throws Exception {
        var in = input(true,key());
        Callable<String> write = () -> {
            try (var ignored = ActorContext.bind("default")) { return tasks.create(tenant,in).task().id; }
        };
        try (var exec = Executors.newFixedThreadPool(4)) {
            var ids = new HashSet<String>();
            for (var reply : exec.invokeAll(List.of(write,write,write,write))) ids.add(reply.get());
            assertThat(ids).hasSize(1);
        }
        assertThat(list("ALL").total()).isOne();
        assertThat(db.queryForObject("select count(*) from team_event where tenant_id=? and kind='task'",Integer.class,tenant)).isOne();
    }

    @Test void mcpBindsSessionAuthorizesScopeValidatesSchemaAndOnlyWritesDrafts() throws Exception {
        var cookie = new Cookie(AuthController.COOKIE_NAME,tokens.issue("default"));
        String request = key();
        var tool = Map.of("name","task.create_draft","arguments",Map.of("title","确认字段"),"idempotencyKey",request);
        for (int i=0; i<2; i++) {
            mvc.perform(post("/api/mcp/call").cookie(cookie).header("X-TeamOps-Tenant",tenant)
                            .contentType("application/json").content(json.writeValueAsString(tool)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.content.data.task.status").value("PENDING_CONFIRMATION"))
                    .andExpect(jsonPath("$.content.data.task.sourceType").value("agent"));
        }
        assertThat(list("DRAFT").total()).isOne();
        assertThat(list("OPEN").total()).isZero();
        mvc.perform(post("/api/mcp/call").cookie(cookie).header("X-TeamOps-Tenant",tenant)
                        .contentType("application/json").content("""
                                {"name":"task.search","arguments":{"actor_id":"default","tenant_id":"wrong"}}
                                """)).andExpect(status().isBadRequest());
        mvc.perform(post("/api/mcp/call").cookie(new Cookie(AuthController.COOKIE_NAME,tokens.issue(staff)))
                        .header("X-TeamOps-Tenant",tenant).contentType("application/json").content(json.writeValueAsString(tool)))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/mcp/call").cookie(cookie).contentType("application/json").content(json.writeValueAsString(tool)))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/teamops/"+tenant+"/tasks")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/teamops/"+tenant+"/tasks?size=101").cookie(cookie)).andExpect(status().isBadRequest());
        assertThat(db.queryForObject("select count(*) from team_tool_call where tenant_id=?",Integer.class,tenant)).isEqualTo(4);
    }

    @Test void managerGuidanceNotifiesOnlyOwnerAndKeepsBlockerUntilOwnerResumes(@Autowired TeamNotices notices) {
        var pending = tasks.create(tenant,input(true,key())).task();
        String note = "请联系数据组核对字段，下午三点前反馈结果";
        var guidance = Map.<String,Object>of("note",note);
        assertThatThrownBy(() -> act(pending,"GUIDANCE",guidance)).isInstanceOf(AccessDeniedException.class);
        Task blocked;
        try (var ignored = ActorContext.bind(staff)) {
            var claimed = act(pending,"CLAIM",Map.of());
            var started = act(claimed,"PROGRESS",Map.of("progress",40,"note","已导入部分数据"));
            blocked = act(started,"BLOCK",Map.of("reason","缺少字段映射"));
            assertThat(blocked.actions).contains("RESUME").doesNotContain("GUIDANCE");
            assertThat(TaskRules.actions(blocked,staff,true)).doesNotContain("GUIDANCE");
            assertThatThrownBy(() -> act(blocked,"GUIDANCE",guidance)).isInstanceOf(AccessDeniedException.class);
        }
        try (var ignored = ActorContext.bind(other)) {
            assertThatThrownBy(() -> act(blocked,"GUIDANCE",guidance)).isInstanceOf(AccessDeniedException.class);
        }
        Task guided;
        try (var ignored = ActorContext.bind(manager)) {
            assertThat(tasks.detail(tenant,blocked.id).task().actions).contains("GUIDANCE").doesNotContain("RESUME");
            for (var bad : List.<Map<String,Object>>of(Map.of("reason","缺少正文"), Map.of("note","  "),
                    Map.of("note","甲".repeat(2001)), Map.of("note",note,"confirmed",false),
                    Map.of("note",note,"evidenceUrl","https://example.test"))) {
                assertThatThrownBy(() -> act(blocked,"GUIDANCE",bad)).isInstanceOf(IllegalArgumentException.class);
            }
            assertThat(list("NEEDS_HELP").total()).isOne();
            assertThat(list("PRIORITY").total()).isOne();
            assertThat(list("WAITING_REPLY").total()).isZero();
            var request = command(blocked,"GUIDANCE",guidance);
            var result = tasks.act(tenant,blocked.id,request);
            guided = result.task();
            assertThat(guided.version).isEqualTo(blocked.version + 1);
            assertThat(tasks.act(tenant,blocked.id,request).task().version).isEqualTo(guided.version);
            assertThatThrownBy(() -> act(blocked,"GUIDANCE",guidance)).isInstanceOf(IllegalStateException.class);
            assertThat(list("NEEDS_HELP").total()).isZero();
            assertThat(list("WAITING_REPLY").total()).isOne();
            assertThat(list("PRIORITY").total()).isZero();
            assertThat(guided.status).isEqualTo("BLOCKED");
            assertThat(guided.lastNote).isEqualTo("缺少字段映射");
            assertThat(guided.updatedAt).isEqualTo(blocked.updatedAt);
            assertThat(guided.progress).isEqualTo(40);
            assertThat(guided.owner).isEqualTo(staff);
            assertThat(guided.reviewer).isEqualTo(manager);
            assertThat(result.history()).filteredOn(h -> h.action().equals("GUIDANCE")).singleElement().satisfies(h -> {
                assertThat(h.actor()).isEqualTo(manager);
                assertThat(h.note()).isEqualTo(note);
                assertThat(h.fromStatus()).isEqualTo("BLOCKED");
                assertThat(h.toStatus()).isEqualTo("BLOCKED");
            });
            assertThatThrownBy(() -> act(guided,"RESUME",Map.of())).isInstanceOf(AccessDeniedException.class);
        }
        assertThat(db.queryForList("""
                select n.recipient from team_notice n join team_event e on n.tenant_id=e.tenant_id and n.event_id=e.id
                where e.tenant_id=? and e.aggregate_id=? and e.action='GUIDANCE'
                """,String.class,tenant,guided.id)).containsExactly(staff);
        try (var ignored = ActorContext.bind(staff)) {
            assertThat(notices.inbox(tenant,1,50,true).items()).filteredOn(n -> n.action().equals("GUIDANCE"))
                    .singleElement().satisfies(n -> {
                        assertThat(n.title()).contains("协调意见",guided.title);
                        assertThat(n.aggregateId()).isEqualTo(guided.id);
                        assertThat(notices.canDeliver(tenant,n.id())).isFalse();
                    });
            assertThat(tasks.detail(tenant,guided.id).history().getFirst().note()).isEqualTo(note);
            var resumed = act(guided,"RESUME",Map.of());
            assertThat(resumed.status).isEqualTo("IN_PROGRESS");
            act(resumed,"BLOCK",Map.of("reason","再次缺少字段映射"));
        }
        try (var ignored = ActorContext.bind(manager)) {
            assertThat(list("NEEDS_HELP").total()).isOne();
            assertThat(list("WAITING_REPLY").total()).isZero();
        }
    }
}
