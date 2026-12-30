package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:workload;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/workload","finflow.storage.provider=local",
        "finflow.teamops.scan-start-ms=3600000"
})
class TeamWorkloadTest extends TeamDatabaseTest {
    @Autowired TeamWorkload view;
    @Autowired TeamAnalysis analytics;
    @Autowired TaskService tasks;
    @Autowired TeamOrgService org;
    @Autowired TeamStaffing staffing;
    @Autowired TeamCrewTasks crew;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    ActorContext.Scope principal;
    String tenant, unit, nearby, other, owner, member, manager, peer, outsider, project;
    Instant due = Instant.now().plus(12,ChronoUnit.DAYS);

    private static String id() { return UUID.randomUUID().toString(); }

    private String enroll(String name, String scope, String role) {
        String user = "u"+id();
        db.update("insert into user_account(username,password_hash,role,created_at) values(?,?,'USER',current_timestamp)",user,id());
        org.member(tenant,new EditMember(user,name,role,scope,"",List.of(),"",true,List.of(),0,id(),true));
        return user;
    }

    @BeforeEach void setup() {
        principal = ActorContext.bind("default");
        tenant = org.create(new CreateTenant("研发",id(),true)).id();
        unit = org.unit(tenant,new EditUnit(null,"平台","","DEPARTMENT",0,id(),true)).id();
        nearby = org.unit(tenant,new EditUnit(null,"引擎",unit,"TEAM",0,id(),true)).id();
        other = org.unit(tenant,new EditUnit(null,"终端","","DEPARTMENT",0,id(),true)).id();
        manager = enroll("主管",unit,"MANAGER");
        owner = enroll("项目负责人",unit,"MEMBER");
        member = enroll("负责人",nearby,"MEMBER");
        peer = enroll("同事",unit,"MEMBER");
        outsider = enroll("另一个部门",other,"MEMBER");
        project = org.project(tenant,new EditProject("","分析平台",unit,owner,"交付","ACTIVE",
                List.of(member,peer),null,due,List.of(),0,0,id(),true)).id();
    }

    @AfterEach void close() { principal.close(); }

    private Task create(String user, String dept, String projectId, Instant deadline, boolean publish) {
        return tasks.create(tenant,new Input("交付任务","核验",dept,projectId,null,List.of(),user,
                "default",List.of(),"P1",deadline,"通过测试",null,null,id(),publish)).task();
    }

    private Task assigned() { return create(member,unit,project,due,true); }

    private Task act(Task task,String action,Map<String,Object> fields) {
        var inputs = new HashMap<String,Object>(Map.of("action",action,"confirmed",true,"version",task.version,"requestId",id()));
        inputs.putAll(fields);
        return tasks.act(tenant,task.id,json.convertValue(inputs,Command.class)).task();
    }

    private TeamWorkload.MemberLoad person(TeamWorkload.Board board,String username) {
        return board.members().stream().filter(m -> m.username.equals(username)).findFirst().orElseThrow();
    }

    private TeamWorkload.Page list(String user, String filter) {
        return view.tasks(tenant,"","",user,"",filter,1,20);
    }

    @Test void liveRosterIncludesZeroWorkAndAvailabilityButNotDraftsOrFinishedTasks() {
        var todo = assigned();
        create(member,unit,project,due,false);
        create("",unit,project,due,true);
        var submitted = assigned();
        var cancelled = assigned();
        act(cancelled,"CANCEL",Map.of("reason","取消"));
        try (var acting = ActorContext.bind(member)) {
            submitted = act(act(submitted,"CLAIM",Map.of()),"SUBMIT",Map.of("note","交接","noEvidenceReason","现场验收"));
        }
        try (var acting = ActorContext.bind(peer)) {
            staffing.change(tenant,new TeamStaffing.Change("LEAVE",Instant.now().minusSeconds(10),due,"","","",0,true,id()));
        }
        var board = view.board(tenant,"",project);
        assertThat(board.members()).extracting(m -> m.username).containsExactlyInAnyOrder(member,owner,peer);
        assertThat(board.summary().open).isEqualTo(3);
        assertThat(board.summary().submitted).isOne();
        assertThat(board.summary().unassigned).isOne();
        assertThat(person(board,peer).open).isZero();
        assertThat(person(board,peer).unavailable).isTrue();
        assertThat(person(board,member).lastProgressAt).isNotNull();
        assertThat(list(member,"SUBMITTED").items()).extracting(t -> t.status).containsExactly("SUBMITTED");
        assertThat(list("","UNASSIGNED").items()).singleElement().satisfies(t -> assertThat(t.actions).contains("ASSIGN"));
        act(submitted,"ACCEPT",Map.of());
        var next = view.board(tenant,"",project);
        assertThat(person(next,member).open).isOne();
        assertThat(person(next,member).lastProgressAt).isNull();
        assertThat(list(member,"OPEN").items()).extracting(t -> t.id).containsExactly(todo.id);
        assertThat(json.writeValueAsString(next)).contains("\"open\":2").doesNotContain("LEAVE","核验","交付任务");
    }

    @Test void projectLeadCannotBroadenTheirScopeByAlsoBeingATaskOwner() {
        assigned();
        var outside = create(owner,unit,"",due,true);
        create(outsider,other,"",due,true);
        var otherTeam = org.create(new CreateTenant("外部组织",id(),true)).id();
        try (var acting = ActorContext.bind(owner)) {
            assertThat(tasks.detail(tenant,outside.id).task().owner).isEqualTo(owner);
            var board = view.board(tenant,"","");
            assertThat(board.members()).extracting(m -> m.username).containsExactlyInAnyOrder(member,owner,peer);
            assertThat(board.summary().open).isOne();
            assertThat(list("","OPEN").total()).isOne();
            assertThat(list(owner,"OPEN").total()).isZero();
            assertThatThrownBy(() -> view.board(tenant,other,"")).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> view.board(tenant,"",id())).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> view.board(otherTeam,"","")).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> view.tasks(tenant,"","~","","","OPEN",1,1)).isInstanceOf(AccessDeniedException.class);
        }
        try (var acting = ActorContext.bind(member)) {
            assertThatThrownBy(() -> view.board(tenant,"","")).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> list(member,"OPEN")).isInstanceOf(AccessDeniedException.class);
        }
        try (var acting = ActorContext.bind(manager)) {
            assertThat(view.board(tenant,unit,"").summary().open).isEqualTo(2);
            assertThat(view.board(tenant,unit,"").members()).extracting(m -> m.username).doesNotContain(outsider);
            assertThat(view.board(tenant,nearby,"").members()).extracting(m -> m.username).containsExactly(member);
            assertThatThrownBy(() -> view.board(tenant,nearby,project)).isInstanceOf(AccessDeniedException.class);
            db.update("update team_member set enabled=false where tenant_id=? and username=?",tenant,manager);
            assertThatThrownBy(() -> list(member,"OPEN")).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void overlappingRisksCountOnceAndManagerActionsNeverBecomeAnOwnerProgressSignal() {
        var task = assigned();
        create(member,unit,project,Instant.now().plusSeconds(3600),true);
        try (var acting = ActorContext.bind(member)) {
            task = act(act(task,"CLAIM",Map.of()),"BLOCK",Map.of("reason","缺少测试环境"));
        }
        var past = java.sql.Timestamp.from(Instant.now().minus(25,ChronoUnit.DAYS));
        db.update("update team_task set due_at=?,updated_at=? where tenant_id=? and id=?",past,past,tenant,task.id);
        try (var acting = ActorContext.bind(manager)) {
            var first = view.board(tenant,"","");
            var row = person(first,member);
            assertThat(row.overdue).isOne();
            assertThat(row.stale).isOne();
            assertThat(row.blocked).isOne();
            assertThat(row.feedback).isOne();
            assertThat(row.due).isOne();
            assertThat(row.risk).isEqualTo(2);
            assertThat(row.risk).isEqualTo(list(member,"RISK").total());
            var item = list(member,"NEEDS_HELP").items().getFirst();
            assertThat(item.actions).contains("GUIDANCE","REMIND");
            assertThat(item.lastNote).isEqualTo("缺少测试环境");
            task = act(task,"GUIDANCE",Map.of("note","环境已开通，请复核"));
            act(task,"REMIND",Map.of("note","请反馈结果"));
            var latest = person(view.board(tenant,"",""),member);
            assertThat(latest.feedback).isZero();
            assertThat(latest.blocked).isOne();
            assertThat(latest.lastProgressAt).isNotNull().isEqualTo(row.lastProgressAt);
            assertThat(list(member,"NEEDS_HELP").total()).isZero();
        }
    }

    @Test void resumingClearsStaleAppealsAcrossNewAndPreviouslyStoredTasks() {
        var task = assigned();
        try (var acting = ActorContext.bind(member)) {
            task = act(act(task,"CLAIM",Map.of()),"BLOCK",Map.of("reason","缺少测试环境"));
            task = act(task,"RESUME",Map.of());
            assertThat(task.lastNote).isEqualTo("已解除阻塞，继续执行。");
        }
        // Simulate an old persisted task, including a reminder after the employee resumed work.
        task = act(task,"REMIND",Map.of("note","请反馈结果"));
        db.update("update team_task set last_note=? where tenant_id=? and id=?","缺少测试环境",tenant,task.id);
        assertThat(list(member,"OPEN").items().getFirst().lastNote).isEqualTo(TaskRules.RESUMED);
        var report=analytics.brief(tenant,"生成周报","",project,"",false).report();
        assertThat(report.sections().getFirst().items().getFirst().note()).isEqualTo(TaskRules.RESUMED);
        assertThat(tasks.detail(tenant,task.id).history()).anyMatch(e -> e.reason().equals("缺少测试环境"));
        try (var acting = ActorContext.bind(member)) {
            task = act(task,"PROGRESS",Map.of("progress",50,"note","已完成校验"));
            assertThat(tasks.detail(tenant,task.id).task().lastNote).isEqualTo("已完成校验");
            task = act(task,"BLOCK",Map.of("reason","复查权限"));
            task = act(task,"RESUME",Map.of("note","已恢复权限"));
            assertThat(tasks.detail(tenant,task.id).task().lastNote).isEqualTo("已恢复权限");
        }
    }

    @Test void onlyServerAttestedPublicDelegationsBelongToCurrentAssignee() {
        var real = assigned();
        var fake = assigned();
        var names = "资料员 → 评审员";
        try (var acting = ActorContext.bind(member)) {
            var target = new TeamCrewTasks.Target(tenant,real.id,real.version,"REVIEW");
            crew.claim(target,id(),names);
            act(fake,"CLAIM",Map.of("requestId","crew:"+id()+":claim","note","AI 成员「冒用」受负责人委托，已代为认领任务。"));
        }
        var board = view.board(tenant,"","");
        assertThat(board.summary().open).isEqualTo(2);
        assertThat(board.summary().ai).isOne();
        assertThat(person(board,member).ai).isOne();
        assertThat(board.agents()).singleElement().satisfies(agent -> {
            assertThat(agent.username).isEqualTo(member);
            assertThat(agent.name).isEqualTo(names);
            assertThat(agent.open).isOne();
            assertThat(agent.lastProgressAt).isNotNull();
        });
        assertThat(view.tasks(tenant,"","",member,names,"OPEN",1,10).items()).extracting(t -> t.id).containsExactly(real.id);
        assertThat(view.tasks(tenant,"","",peer,names,"OPEN",1,10).items()).isEmpty();
        assertThat(list("","AI").total()).isOne();
        assertThatThrownBy(() -> view.tasks(tenant,"","","",names,"AI",1,10)).isInstanceOf(IllegalArgumentException.class);
        var moved = act(tasks.detail(tenant,real.id).task(),"ASSIGN",Map.of("owner",peer,"reason","轮转"));
        act(moved,"ASSIGN",Map.of("owner",member,"reason","回归"));
        assertThat(view.board(tenant,"","").agents()).isEmpty();
        assertThat(list("","AI").total()).isZero();
    }

    @Test void aiReviewIsAnIntersectionWithVisibleSubmissionsAndKeepsTheHumanReviewer() {
        var first = assigned();
        var second = assigned();
        var open = assigned();
        var human = assigned();
        try (var acting = ActorContext.bind(member)) {
            for (var task : List.of(first,second,open)) {
                crew.claim(new TeamCrewTasks.Target(tenant,task.id,task.version,"REVIEW"),id(),"核对员");
                if (task != open) act(tasks.detail(tenant,task.id).task(),"SUBMIT",Map.of("note","本人核对","noEvidenceReason","现场验收"));
            }
            act(act(human,"CLAIM",Map.of()),"SUBMIT",Map.of("note","本人整理","noEvidenceReason","现场验收"));
            assertThatThrownBy(() -> list("","AI_REVIEW")).isInstanceOf(AccessDeniedException.class);
        }
        var summary = view.board(tenant,"",project).summary();
        assertThat(summary.submitted).isEqualTo(3);
        assertThat(summary.ai).isEqualTo(3);
        assertThat(summary.aiReview).isEqualTo(2);
        var one = view.tasks(tenant,"",project,"","","AI_REVIEW",1,1);
        var two = view.tasks(tenant,"",project,"","","AI_REVIEW",2,1);
        var row = one.items().getFirst();
        assertThat(one.total()).isEqualTo(2);
        assertThat(row.actions).contains("ACCEPT");
        assertThat(one.participants()).isEqualTo(Map.of(row.id,"核对员"));
        assertThat(List.of(row.id,two.items().getFirst().id)).containsExactlyInAnyOrder(first.id,second.id);
        assertThat(list("","SUBMITTED").participants()).isEqualTo(Map.of(first.id,"核对员",second.id,"核对员"));
        assertThat(list(peer,"AI_REVIEW").items()).isEmpty();
        try (var acting = ActorContext.bind(owner)) {
            assertThat(list("","AI_REVIEW").items()).allSatisfy(t -> assertThat(t.actions).doesNotContain("ACCEPT"));
        }
        act(row,"ACCEPT",Map.of());
        assertThat(list("","AI_REVIEW").total()).isOne();
        assertThat(view.board(tenant,"",project).summary().aiReview).isOne();
    }

    @Test void inactiveOwnerStaysVisibleForRecoveryAndDrilldownsAreBounded() {
        assigned();
        assigned();
        db.update("update user_account set enabled=false where username=?",member);
        var row = person(view.board(tenant,"",""),member);
        assertThat(row.inactive).isTrue();
        assertThat(row.risk).isEqualTo(2);
        var a = view.tasks(tenant,"",project,member,"","RISK",1,1);
        var b = view.tasks(tenant,"",project,member,"","RISK",2,1);
        assertThat(a.total()).isEqualTo(2);
        assertThat(a.items().getFirst().id).isNotEqualTo(b.items().getFirst().id);
        assertThat(view.tasks(tenant,"",project,member,"","RISK",3,1).items()).isEmpty();
        assertThatThrownBy(() -> view.tasks(tenant,"","","","","OPEN",1,101)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> list("","DRAFT")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void thousandPersonDirectoryIsNeverTruncatedToTheFirstTaskPage() {
        var people = new ArrayList<String>();
        for (int i=0;i<994;i++) people.add("load-"+id());
        db.batchUpdate("insert into user_account(username,password_hash,role,created_at) values(?,?,'USER',current_timestamp)",
                people,100,(ps,user) -> { ps.setString(1,user); ps.setString(2,id()); });
        db.batchUpdate("""
                insert into team_member(tenant_id,username,display_name,role,unit_id,position_name,enabled,version)
                values(?,?,?,'MEMBER',?,'',true,1)
                """,people,100,(ps,user) -> {
            ps.setString(1,tenant); ps.setString(2,user); ps.setString(3,user); ps.setString(4,unit);
        });
        create(people.getLast(),unit,"",due,true);
        var board = view.board(tenant,"","");
        assertThat(board.members()).hasSize(1000);
        assertThat(board.summary().open).isOne();
        assertThat(person(board,people.getLast()).open).isOne();
        assertThat(board.members().stream().filter(m -> m.open == 0)).hasSize(999);
    }
    @Test void agentReadsBoundedRealLoadAndCannotEscapeItsRoleOrSelectedScope(@Autowired TeamAgent agent, @Autowired TeamTools tools) {
        assigned();
        create(outsider, other, "", due, true);
        var ask = new TeamAgent.Request("分析分工，哪些人可以接手",List.of(),project,"","",false,true);
        try (var ignored=ActorContext.bind(manager)) {
            var turn=agent.new Turn(tenant,ask);
            assertThat(turn.catalog().toString()).contains("team.get_workload");
            turn.read(new TeamAgent.Step(TeamAgent.Action.WORKLOAD,"FEWER"));
            assertThat(turn.evidence().getFirst().summary()).contains("在手 1 项",member,peer,"数量不等于工时")
                    .doesNotContain(outsider);
            var page=(TeamLoadPage)tools.invoke(tenant,"team.get_workload",Map.of("filter","MORE","projectId",project),"").get("data");
            assertThat(page.total()).isEqualTo(3);
            assertThat(page.items().getFirst().account()).isEqualTo(member);
            assertThat(page.items().getFirst().open()).isEqualTo(1);
            var scope=agent.new Turn(tenant,new TeamAgent.Request("我的任务",List.of(),project,"","",true,true));
            assertThat(scope.catalog().toString()).doesNotContain("team.get_workload");
            assertThatThrownBy(()->scope.read(new TeamAgent.Step(TeamAgent.Action.WORKLOAD,"MORE")))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->tools.invoke(tenant,"team.get_workload",Map.of("unitId",other),""))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->tools.invoke(tenant,"team.get_workload",Map.of("projectId",project,"filter","PRIVATE"),""))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        try (var ignored=ActorContext.bind(member)) {
            var turn=agent.new Turn(tenant,ask);
            assertThat(turn.catalog().toString()).doesNotContain("team.get_workload");
            assertThatThrownBy(()->tools.invoke(tenant,"team.get_workload",Map.of(),"")).isInstanceOf(AccessDeniedException.class);
        }
    }
}
