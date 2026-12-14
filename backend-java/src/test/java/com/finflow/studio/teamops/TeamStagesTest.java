package com.finflow.studio.teamops;

import com.finflow.studio.auth.*;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.project.ProjectService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:team-stages;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.provider=local","finflow.storage.root=./target/stage-test",
        "finflow.teamops.scan-start-ms=3600000"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TeamStagesTest extends TeamDatabaseTest {
    @Autowired TeamOrgService org;
    @Autowired FixedAccountService accounts;
    @Autowired SessionTokenService tokens;
    @Autowired TaskService tasks;
    @Autowired TeamStages stages;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired MockMvc mvc;
    @Autowired ProjectService projects;
    @Autowired DeliverableService deliverables;
    private String tenant, other, path;
    private Task task;
    private static final List<TeamStages.Step> PLAN = List.of(
            new TeamStages.Step("核对范围",35),new TeamStages.Step("交付报告",65));

    static String id() { return UUID.randomUUID().toString(); }

    @BeforeAll void directory() {
        try (var ignored = ActorContext.bind("default")) {
            tenant = org.create(new CreateTenant("报告小组",id(),true)).id();
            other = org.create(new CreateTenant("隔离组织",id(),true)).id();
            for (var name : List.of("worker","reviewer","peer")) {
                accounts.accept(accounts.invite(name,false).token(),id());
                org.member(tenant,new EditMember(name,name,"MEMBER","","",List.of(),"",true,List.of(),0,id(),true));
            }
        }
    }

    Task create(String title,String parent,String reviewer,List<String> dependencies) {
        try (var ignored = ActorContext.bind("default")) {
            return tasks.create(tenant,new Input(title,"","","",parent,dependencies,"worker",reviewer,List.of(),
                    "P2", Instant.now().plusSeconds(86400),"核对记录；提交差异报告",null,null,id(),true)).task();
        }
    }

    Task act(Task t,String actor,String action,Map<String,Object> fields) {
        try (var ignored = ActorContext.bind(actor)) {
            var command = new HashMap<String,Object>(Map.of("action",action,"version",t.version,
                    "requestId",id(),"confirmed",true));
            command.putAll(fields);
            return tasks.act(tenant,t.id,json.convertValue(command,Command.class)).task();
        }
    }

    @BeforeEach void setup() {
        task = act(create("主任务",null,"reviewer",List.of()),"worker","CLAIM",Map.of());
        path = "/api/teamops/"+tenant+"/tasks/"+task.id+"/stages";
    }

    private TeamStages.Plan read(String user) {
        try (var ignored = ActorContext.bind(user)) { return stages.read(tenant,task.id); }
    }

    private TeamStages.Plan apply(String user, TeamStages.Command command) {
        try (var ignored = ActorContext.bind(user)) { return stages.act(tenant,task.id,command); }
    }

    private TeamStages.Command cmd(String action,long version,Integer step,String evidence,String reason) {
        return new TeamStages.Command(action,task.version,version,true,id(),action.equals("PLAN") ? PLAN : null,
                step,evidence,reason);
    }

    private TeamStages.Plan confirm() {
        return apply("worker",cmd("PLAN",0,null,null,null));
    }

    private Cookie login(String user) { return new Cookie(AuthController.COOKIE_NAME,tokens.issue(user)); }

    @Test void planUsesRealVisibleInputsAndRejectsBadWeightsPermissionsAndCrossTenant() throws Exception {
        var prior = create("确认口径",null,"default",List.of());
        task = create("下一项",null,"reviewer",List.of(prior.id));
        create("子任务甲",task.id,"default",List.of());
        var draft = read("worker");
        assertThat(draft.draft()).extracting(TeamStages.Step::title)
                .containsExactly("核对前置任务「确认口径」","完成子任务「子任务甲」","核对记录","提交差异报告");
        assertThat(draft.draft().stream().mapToInt(TeamStages.Step::weight).sum()).isEqualTo(100);
        assertThat(draft.version()).isZero();
        assertThat(read("reviewer").draft()).isEmpty();
        var change = cmd("PLAN",0,null,null,null);
        for (String user : List.of("default","reviewer","peer"))
            assertThatThrownBy(() -> apply(user,change)).isInstanceOf(AccessDeniedException.class);
        try (var ignored = ActorContext.bind("default")) {
            assertThatThrownBy(() -> stages.read(other,task.id)).isInstanceOf(AccessDeniedException.class);
        }
        var route = "/api/teamops/"+tenant+"/tasks/"+task.id+"/stages";
        mvc.perform(get(route)).andExpect(status().isUnauthorized());
        mvc.perform(get(route).cookie(login("peer"))).andExpect(status().isForbidden());
        for (var steps : List.of(List.of(),List.of(new TeamStages.Step("内容",99)),
                List.of(new TeamStages.Step("内容",50),new TeamStages.Step(" 内容 ",50)),
                List.of(Map.of("title","测试","weight",100.5)))) {
            var invalid = Map.of("action","PLAN","taskVersion",task.version,"version",0,"confirmed",true,
                    "requestId",id(),"stages",steps);
            mvc.perform(post(route).cookie(login("worker")).contentType("application/json").content(json.writeValueAsBytes(invalid)))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post(route).cookie(login("worker")).contentType("application/json").content(json.writeValueAsBytes(
                Map.of("action","PLAN","taskVersion",task.version,"version",0,"confirmed",true,"requestId",id(),"stages",PLAN))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.stages[0].weight").value(35));
        assertThat(read("worker").canPlan()).isFalse();
        assertThat(read("worker").history()).hasSize(1);
    }

    @Test void realSharedOutputAndProgressRequireReviewAndNeverAcceptTheTask() throws Exception {
        confirm();
        var fake = cmd("SUBMIT",1,1,"unknown/77",null);
        assertThatThrownBy(() -> apply("worker",fake)).isInstanceOf(IllegalArgumentException.class);
        String privateProject, resource, checksum;
        byte[] csv = "region,total\nEast,42\n".getBytes(StandardCharsets.UTF_8);
        try (var ignored = ActorContext.bind("worker")) {
            privateProject = projects.create("个人资料","").id();
            var file = deliverables.importArtifact(privateProject,null,"复核明细","csv","{}",
                    new MockMultipartFile("file","audit.csv","text/csv",csv));
            checksum = file.checksum();
            resource = file.id();
            assertThat(stages.read(tenant,task.id).evidence()).isEmpty();
            var selection = new OutputSelection(privateProject,resource,file.currentVersion(),checksum,true);
            task = act(task,"worker","PROGRESS",Map.of("note","范围确认","progress",80,"output",selection));
        }
        var proof = read("worker").evidence().getFirst();
        assertThat(proof.attachment().checksum()).isEqualTo(checksum);
        var pending = apply("worker",cmd("SUBMIT",1,1,proof.id(),null));
        assertThat(pending.verifiedProgress()).isZero();
        assertThat(json.writeValueAsString(pending)).doesNotContain(resource,privateProject,"个人资料");
        var approve = cmd("VERIFY",2,1,null,null);
        for (String user : List.of("worker","default"))
            assertThatThrownBy(() -> apply(user,approve)).isInstanceOf(AccessDeniedException.class);
        var verified = apply("reviewer",approve);
        assertThat(verified.verifiedProgress()).isEqualTo(35);
        assertThat(apply("reviewer",approve).version()).isEqualTo(3);
        mvc.perform(get("/api/teamops/"+tenant+"/tasks/"+task.id+"/evidence/"+proof.version()).cookie(login("reviewer")))
                .andExpect(status().isOk()).andExpect(content().bytes(csv));
        task = act(task,"worker","PROGRESS",Map.of("note","已交付","progress",90));
        String latest = read("worker").evidence().getFirst().id();
        apply("worker",cmd("SUBMIT",3,2,latest,null));
        assertThatThrownBy(() -> apply("reviewer",cmd("RETURN",4,2,null," "))).isInstanceOf(IllegalArgumentException.class);
        var returned = apply("reviewer",cmd("RETURN",4,2,null,"请补差异表"));
        assertThat(returned.verifiedProgress()).isEqualTo(35);
        assertThat(returned.stages().getLast().reason()).isEqualTo("请补差异表");
        task = act(task,"worker","PROGRESS",Map.of("note","差异已核对","progress",92,"evidenceUrl","https://example.org/audit"));
        apply("worker",cmd("SUBMIT",5,2,read("worker").evidence().getFirst().id(),null));
        var complete = apply("reviewer",cmd("VERIFY",6,2,null,null));
        assertThat(complete.verifiedProgress()).isEqualTo(100);
        assertThat(complete.history()).extracting(TeamStages.History::action)
                .containsExactly("VERIFY","SUBMIT","RETURN","SUBMIT","VERIFY","SUBMIT","PLAN");
        assertThat(complete.history().get(2).evidenceId()).isEqualTo(latest);
        try (var ignored = ActorContext.bind("worker")) {
            var unchanged = tasks.detail(tenant,task.id).task();
            assertThat(unchanged.progress).isEqualTo(92);
            assertThat(unchanged.status).isEqualTo("IN_PROGRESS");
            assertThat(unchanged.version).isEqualTo(task.version);
        }
        assertThat(db.queryForObject("""
                select count(*) from team_event where tenant_id=? and aggregate_id=? and action like 'STAGE_%'
                """,Integer.class,tenant,task.id)).isEqualTo(7);
    }

    @Test void inaccessibleChildDoesNotLeakOrCountAndOnlyAuthorizedReviewerCanReturn() {
        var child = create("受限交付",task.id,"default",List.of());
        confirm();
        assertThat(read("worker").evidence()).isEmpty();
        child = act(child,"worker","CLAIM",Map.of());
        child = act(child,"worker","SUBMIT",Map.of("note","完成","noEvidenceReason","现场核实"));
        child = act(child,"default","ACCEPT",Map.of());
        var proof = read("worker").evidence().getFirst();
        assertThat(proof.taskId()).isEqualTo(child.id);
        apply("worker",cmd("SUBMIT",1,1,proof.id(),null));
        var reviewer = read("reviewer");
        assertThat(json.writeValueAsString(reviewer)).doesNotContain("受限交付",child.id);
        assertThat(reviewer.stages().getFirst().canVerify()).isFalse();
        assertThatThrownBy(() -> apply("reviewer",cmd("VERIFY",2,1,null,null))).isInstanceOf(AccessDeniedException.class);
        apply("reviewer",cmd("RETURN",2,1,null,"请改用共同可见的成果"));
        task = act(task,"default","HANDOVER",Map.of("reason","由项目负责人核验","reviewer","default","collaborators",List.of()));
        apply("worker",cmd("SUBMIT",3,1,proof.id(),null));
        assertThat(apply("default",cmd("VERIFY",4,1,null,null)).verifiedProgress()).isEqualTo(35);
    }

    @Test void checksBothVersionsAndConcurrentReplayAndStopsAfterClosure() throws Exception {
        var command = cmd("PLAN",0,null,null,null);
        Callable<Long> call = () -> apply("worker",command).version();
        try (var pool = Executors.newFixedThreadPool(3)) {
            for (var result : pool.invokeAll(List.of(call,call,call))) assertThat(result.get()).isOne();
        }
        assertThat(read("worker").history()).hasSize(1);
        var staleTask = cmd("SUBMIT",1,1,task.id+"/"+(task.version+1),null);
        task = act(task,"worker","PROGRESS",Map.of("progress",42,"note","补充"));
        assertThatThrownBy(() -> apply("worker",staleTask)).isInstanceOf(IllegalStateException.class);
        var duplicate = cmd("SUBMIT",1,1,staleTask.evidenceId(),null);
        apply("worker",duplicate);
        assertThatThrownBy(() -> apply("worker",cmd("SUBMIT",1,2,duplicate.evidenceId(),null)))
                .isInstanceOf(IllegalStateException.class);
        task = act(task,"default","CANCEL",Map.of("reason","终止"));
        assertThatThrownBy(() -> apply("reviewer",cmd("VERIFY",2,1,null,null))).isInstanceOf(AccessDeniedException.class);
        assertThat(read("worker").verifiedProgress()).isZero();
    }
}
