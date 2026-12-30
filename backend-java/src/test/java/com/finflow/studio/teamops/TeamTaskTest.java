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

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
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
    @Autowired TeamToday today;
    @Autowired TeamDecisionBrief decisionBrief;
    @Autowired TeamNotices notices;
    @Autowired TeamTools tools;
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

    @Test void agentTurnsPagesWithoutChangingScopeOrSkippingDecisions(@Autowired TeamAgent agent,
            @Autowired TeamDecisions decisions) {
        for (int n=1;n<=9;n++) {
            var task=tasks.create(tenant,input(true,key())).task();
            if (n<=7) try (var ignored=ActorContext.bind(staff)) {
                decisions.create(tenant,new TeamDecisions.Create(task.id,manager,"确认上线批次 "+n,
                        List.of(new TeamDecisions.Option("分批","优先验证"),new TeamDecisions.Option("同步","统一部署")),
                        "建议分批",due.minusSeconds(3600),key(),true));
            }
        }
        try (var ignored=ActorContext.bind(manager)) {
            var turn=agent.new Turn(tenant,new TeamAgent.Request("核对本项目",List.of(),project,"","",false,true));
            var run="team-"+key();
            var token=key();
            turn.register(run,token);
            var first=Map.<String,Object>of("tool","task.search","arguments",Map.of());
            assertThat(agent.call(run,token,first).get("output").toString()).contains("共 9 项","本页 8 项","还有下一页");
            assertThatThrownBy(()->agent.call(run,token,Map.of("tool","task.search","arguments",Map.of("page",1))))
                    .isInstanceOf(AccessDeniedException.class);
            var second=Map.<String,Object>of("tool","task.search","arguments",Map.of("page",2));
            assertThat(agent.call(run,token,second).get("output").toString()).contains("第 2 页","本页 1 项","任务9","已到末页");
            assertThat(agent.call(run,token,Map.of("tool","task.get","arguments",Map.of("input","9"))).get("output").toString())
                    .contains("数据一致");
            turn.read(turn.decode(Map.of("tool","task.search_by_keyword","arguments",Map.of("input","报表","page",2))));
            assertThat(turn.evidence().getFirst().sources()).hasSize(1);
            for (int page=1;page<=2;page++)
                turn.read(turn.decode(Map.of("tool","decision.search","arguments",Map.of("page",page))));
            assertThat(turn.evidence().get(1).summary()).contains("共 7 项","本页 6 项","还有下一页");
            assertThat(turn.evidence().getLast().summary()).contains("本页 1 项","已到末页");
            assertThat(turn.evidence().stream().skip(1).flatMap(e->e.sources().stream()).map(TeamAgent.Source::id).distinct().count())
                    .isEqualTo(7);
            for (var invalid:List.of(0,-1,1.5,1_000_001,true,"2"))
                assertThatThrownBy(()->turn.decode(Map.of("tool","task.search","arguments",Map.of("page",invalid))))
                        .isInstanceOf(AccessDeniedException.class);
            for (var tool:List.of("task.get","task.search_by_keyword","decision.search"))
                assertThatThrownBy(()->turn.decode(Map.of("tool",tool,"arguments",Map.of("page",2,"owner",other))))
                        .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->turn.decode(Map.of("tool","task.get","arguments",Map.of("page",2,"input","1"))))
                    .isInstanceOf(AccessDeniedException.class);
            db.update("update team_member set version=version+1 where tenant_id=? and username=?",tenant,manager);
            assertThatThrownBy(()->agent.call(run,token,Map.of("tool","task.search","arguments",Map.of("page",3))))
                    .isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void agentPlansOnlyRealActionsAndRevalidatesPriorReferences(@Autowired TeamAgent agent) {
        var task=tasks.create(tenant,input(true,key())).task();
        var ask=new TeamAgent.Request("查一下我负责的任务",List.of(),project,"","",true,true);
        String refs;
        try (var ignored=ActorContext.bind(staff)) {
            var turn=agent.new Turn(tenant,ask);
            turn.read(new TeamAgent.Step(TeamAgent.Action.TASKS,"OPEN"));
            refs=turn.answer("已找到").continuation();
            var narrowed=agent.new Turn(tenant,new TeamAgent.Request("我的任务",List.of(),project,"","",false,true));
            narrowed.read(new TeamAgent.Step(TeamAgent.Action.TASKS,"OPEN"));
            var narrowedRef=narrowed.answer("已找到").continuation();
            var implicit=agent.new Turn(tenant,new TeamAgent.Request("第一项呢",List.of(),project,"","",false,true,narrowedRef));
            implicit.read(new TeamAgent.Step(TeamAgent.Action.RECALL,"1"));
            assertThat(implicit.evidence().getFirst().sources().getFirst().id()).isEqualTo(task.id);
            assertThat(agent.new Turn(tenant,new TeamAgent.Request("查",List.of(),project,"","",true,true,narrowedRef)).catalog())
                    .noneMatch(tool->"task.recall".equals(tool.get("id")));
            var follow=new TeamAgent.Request("认领第一项",List.of(),project,"","",true,true,refs);
            var next=agent.new Turn(tenant,follow);
            String run="team-"+key(),token=key();
            next.register(run,token);
            for (var invalid:List.of(Map.of("action","CLAIM","input","1","confirmed",true),
                    Map.of("action","CLAIM","input",task.id),Map.of("action","ACCEPT","input","1"),
                    Map.of("action","PROGRESS","input","1","progress",101),Map.of("action","CLAIM","input","1","taskId",task.id))) {
                assertThatThrownBy(()->agent.call(run,token,Map.of("tool","task.prepare_action","arguments",invalid)))
                        .isInstanceOf(AccessDeniedException.class);
            }
            var recall=Map.<String,Object>of("tool","task.recall","arguments",Map.of("input","1"));
            var proposal=Map.<String,Object>of("tool","task.prepare_action","arguments",Map.of("input","1","action","CLAIM"));
            assertThatThrownBy(()->agent.call(run,token,proposal)).isInstanceOf(IllegalArgumentException.class);
            assertThat(agent.call(run,token,recall).toString()).contains("CLAIM").doesNotContain(task.id);
            assertThat(agent.call(run,token,proposal).toString()).contains("尚未提交").doesNotContain(task.id);
            next.read(next.decode(recall));
            next.read(next.decode(proposal));
            var result=next.answer("请核对");
            var card=result.proposals().getFirst();
            assertThat(card.taskId()).isEqualTo(task.id);
            assertThat(card.version()).isEqualTo(task.version);
            assertThat(tasks.detail(tenant,task.id).task().status).isEqualTo("PENDING_CLAIM");
            var claimed=act(task,"CLAIM",Map.of());
            assertThat(claimed.status).isEqualTo("IN_PROGRESS");
            var edit=agent.new Turn(tenant,follow);
            edit.read(edit.decode(recall));
            edit.read(edit.decode(Map.of("tool","task.prepare_action","arguments",
                    Map.of("input","1","action","PROGRESS","progress",60,"note","完成两项校验","nextStep","核对结果"))));
            var prepared=edit.answer("核对").proposals().getFirst();
            assertThat(prepared.version()).isEqualTo(claimed.version);
            assertThat(prepared.draft().progress()).isEqualTo(60);
            assertThat(tasks.detail(tenant,task.id).task().progress).isZero();
            assertThat(agent.new Turn(tenant,new TeamAgent.Request("查",List.of(),"","","",true,true,refs)).catalog())
                    .noneMatch(tool->"task.recall".equals(tool.get("id")));
        }
        assertThat(agent.new Turn(tenant,new TeamAgent.Request("查",List.of(),project,"","",true,true,refs)).catalog())
                .noneMatch(tool->"task.recall".equals(tool.get("id")));
    }

    @Test void agentUsesAuthorizedToolsAndLocalReferences(@Autowired TeamAgent agent) {
        var created=tasks.create(tenant,input(true,key())).task();
        assertThat(TeamAnalysis.initialTaskFilter("查一下当前还没完成的任务，给我一份简短的建议。")).isEqualTo("OPEN");
        assertThat(TeamAnalysis.initialTaskFilter("不要查询逾期任务，写一个模板")).isEmpty();
        var question=new TeamAgent.Request("按任务拆解工作",List.of(new TeamAgent.Exchange("先做什么","查风险")),project,"","",false,true);
        var turn=agent.new Turn(tenant,question);
        turn.read(new TeamAgent.Step(TeamAgent.Action.TASKS,"OPEN"));
        turn.read(new TeamAgent.Step(TeamAgent.Action.DETAIL,"1"));
        turn.read(new TeamAgent.Step(TeamAgent.Action.STAGES,"1"));
        assertThat(turn.evidence()).hasSize(3);
        assertThat(turn.evidence().getFirst().sources().getFirst().id()).isEqualTo(created.id);
        assertThat(turn.evidence().get(1).summary()).contains("数据一致").doesNotContain(staff,manager,created.id);
        assertThatThrownBy(()->turn.read(new TeamAgent.Step(TeamAgent.Action.TASKS,"OPEN"))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->agent.new Turn(tenant,question).read(new TeamAgent.Step(TeamAgent.Action.DETAIL,created.id)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->agent.new Turn(tenant,question).read(new TeamAgent.Step(TeamAgent.Action.GOALS,"")))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->agent.new Turn(tenant,new TeamAgent.Request("查询",null,"","","",false,false)))
                .isInstanceOf(AccessDeniedException.class);
        var revoked=agent.new Turn(tenant,question);
        db.update("update team_member set version=version+1 where tenant_id=? and username='default'",tenant);
        assertThatThrownBy(()->revoked.read(new TeamAgent.Step(TeamAgent.Action.TASKS,"ALL"))).isInstanceOf(AccessDeniedException.class);
        try(var ignored=ActorContext.bind(other)) {
            assertThatThrownBy(()->agent.new Turn(tenant,question)).isInstanceOf(AccessDeniedException.class);
        }
        assertThat(list("ALL").total()).isEqualTo(1);
        assertThat(agent.capability(tenant)).containsEntry("available",false);
    }

    @Test void teamCallbacksAreBoundToOneAuthorizedTurn(@Autowired TeamAgent agent) throws Exception {
        tasks.create(tenant,input(true,key()));
        String run="team-"+key(),token=key();
        var turn=agent.new Turn(tenant,new TeamAgent.Request("隐私问题",List.of(),project,"","",false,true));
        turn.register(run,token);
        assertThat(db.queryForMap("select * from team_agent_context where run_id=?",run).toString())
                .doesNotContain(token,"隐私问题");
        String path="/internal/assistant/runs/"+run+"/tools/call";
        var search=Map.<String,Object>of("tool","task.search","arguments",Map.of("filter","OPEN"));
        assertThatThrownBy(()->agent.call(run,key(),search)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->agent.call(run,token,Map.of("tool","task.search","arguments",Map.of("projectId","x"))))
                .isInstanceOf(AccessDeniedException.class);
        mvc.perform(post(path).header("X-Agent-Gateway-Token",token).contentType("application/json")
                .content(json.writeValueAsString(search))).andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        assertThatThrownBy(()->agent.call(run,token,search)).isInstanceOf(AccessDeniedException.class);
        assertThat(agent.call(run,token,Map.of("tool","task.get","arguments",Map.of("input","1"))).get("output").toString())
                .contains("数据一致").doesNotContain(staff,manager);
        db.update("update team_member set version=version+1 where tenant_id=? and username='default'",tenant);
        assertThatThrownBy(()->agent.call(run,token,Map.of("tool","task.get_stages","arguments",Map.of("input","1"))))
                .isInstanceOf(AccessDeniedException.class);
        db.update("update team_agent_context set expires_at=? where run_id=?",java.sql.Timestamp.from(Instant.EPOCH),run);
        agent.expire();
        assertThat(db.queryForObject("select count(*) from team_agent_context where run_id=?",Integer.class,run)).isZero();
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="STUDIO_TEST_PYTHON",matches=".+")
    void realStdioBridgeCallsScopedHttpGateway(@Autowired TeamAgent agent,
            @org.springframework.beans.factory.annotation.Value("${local.server.port}") int port,
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        tasks.create(tenant,input(true,key()));
        var turn=agent.new Turn(tenant,new TeamAgent.Request("读取",List.of(),project,"","",false,true));
        String run="team-"+key(),token=key();
        turn.register(run,token);
        var file=tmp.resolve("gateway.json");
        java.nio.file.Files.writeString(file,json.writeValueAsString(Map.of(
                "workspace","TEAM","gateway_token",token,"gateway_url","http://127.0.0.1:"+port,
                "run_id",run,"max_tool_calls",8,"capabilities",turn.catalog())));
        var process=new ProcessBuilder(System.getenv("STUDIO_TEST_PYTHON"),"-I","-B",
                "../worker-python/app/agent/opencode_bridge.py",file.toString()).start();
        try {
            try (var input=process.outputWriter()) {
                for (var query:List.of(Map.of("name","task_search","arguments",Map.of("filter","OPEN")),
                        Map.of("name","task_get","arguments",Map.of("input","1")),
                        Map.of("name","task_create_draft","arguments",Map.of()))) {
                    input.write(json.writeValueAsString(Map.of("jsonrpc","2.0","id",key(),"method","tools/call","params",query)));
                    input.newLine();
                }
            }
            assertThat(process.waitFor(20,TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
            var lines=process.inputReader(java.nio.charset.StandardCharsets.UTF_8).lines().toList();
            assertThat(lines).hasSize(3);
            assertThat(lines.getFirst()).contains("报表迁移验收").doesNotContain(token,staff);
            assertThat(lines.get(1)).contains("数据一致").doesNotContain(token,staff);
            assertThat(json.readTree(lines.get(2)).path("result").path("isError").asBoolean()).isTrue();
            assertThat(list("ALL").total()).isOne();
        } finally {
            process.destroyForcibly();
            java.nio.file.Files.deleteIfExists(file);
        }
    }

    @Test void agentOnlyAcceptsBoundedReadActionsAndUsesExistingTools(@Autowired TeamAgent agent) {
        var question=new TeamAgent.Request("帮我分析",List.of(),"","","",false,true);
        for (var blocked:List.of("task.create_draft","browser.delegate","task.search","team.get_today")) {
            assertThatThrownBy(()->agent.new Turn(tenant,question).decode(Map.of("tool",blocked,"arguments",Map.of("owner",staff))))
                    .isInstanceOf(AccessDeniedException.class);
        }
        for (var name:List.of("WEEK","TODAY","GOALS","MEETINGS","DECISIONS","PROJECTS","METHODS","SEARCH")) {
            var turn=agent.new Turn(tenant,question);
            var step=turn.decode(Map.of("tool",TeamAgent.Action.valueOf(name).tool,"arguments",
                    name.equals("MEETINGS")?Map.of("input","今天"):name.equals("SEARCH")?Map.of("input","报表"):Map.of()));
            turn.read(step);
            assertThat(turn.evidence()).hasSize(1);
            assertThat(turn.evidence().getFirst().reportFilter()).isEqualTo(name.equals("WEEK")?"WEEK":null);
            assertThatThrownBy(()->turn.read(step)).isInstanceOf(AccessDeniedException.class);
        }
        assertThat(list("ALL").total()).isZero();
    }

    @Test void projectQueriesKeepLocalRolesSeparateFromVerifiedPersonalProjects(@Autowired TeamDirectory directory,
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        var path=tmp.resolve("policy.json");
        var token=key();
        java.nio.file.Files.writeString(path,json.writeValueAsString(Map.of("tenants",Map.of(tenant,Map.of(
                "wetaskToken",token,"people",Map.of(staff,Map.of("employeeId","employee-a"),other,Map.of("employeeId","employee-b")),
                "projects",Map.of(project,"MIGRATE"),"wetaskProjects",Map.of("UNBOUND","内部候选"))))));
        var policy=new EnterprisePolicy(path.toString(),json);
        var lookup=new TeamProjectLookup(db,policy);
        var remote=new WeTaskProjects(directory,policy,db,json);
        String auth="Bearer "+token;
        try(var ignored=ActorContext.bind(staff)) {
            for(String q:List.of("我有哪些wetask项目","查一下 We Task 里我参与的项目","我的ＷｅＴａｓｋ项目呢？","list my WeTask projects")) {
                assertThat(analytics.brief(tenant,q,"","","",false).answer()).contains("未启用 WeTask");
                var result=lookup.read(directory.scope(tenant),q,"","","",true);
                assertThat(result.projects().personalLookup()).isTrue();
                assertThat(result.answer()).contains("数据迁移").doesNotContain("内部候选","MIGRATE");
            }
            assertThat(analytics.brief(tenant,"我有哪些项目","","","",true).answer()).contains("数据迁移");
            assertThat(tools.invoke(tenant,"project.list_mine",Map.of(),"")).containsEntry("success",true);
            assertThat(lookup.read(directory.scope(tenant),"哪些项目已绑定 WeTask","","","",false).projects().personalLookup()).isFalse();
            for(String q:List.of("帮我删除 WeTask 项目","我的wetask任务","别人的wetask项目","WeTask项目进度",
                    "别列出我的 WeTask 项目","不要查询 WeTask 项目","将这个项目绑定到 WeTask","导出我的wetask项目"))
                assertThat(analytics.brief(tenant,q,"","","",false).projects()).isNull();
            assertThatThrownBy(()->remote.begin(tenant,Map.of("owner",other))).isInstanceOf(IllegalArgumentException.class);
            var first=remote.begin(tenant,Map.of());
            assertThat(remote.begin(tenant,Map.of()).id()).isEqualTo(first.id());
            assertThatThrownBy(()->remote.claim(tenant,"Bearer "+key())).isInstanceOf(AccessDeniedException.class);
            var job=remote.claim(tenant,auth);
            assertThat(job.employeeId()).isEqualTo("employee-a");
            assertThat(remote.claim(tenant,auth).leaseId()).isNull();
            var item=new WeTaskProjects.Project("P1","真实授权范围");
            var receipt=new WeTaskProjects.Receipt(job.leaseId(),"READY","employee-b",List.of(item));
            remote.finish(tenant,auth,receipt);
            assertThat(remote.read(tenant,first.id()).state()).isEqualTo("MISMATCH");
            assertThat(remote.read(tenant,first.id()).items()).isEmpty();
            assertThatThrownBy(()->remote.finish(tenant,auth,receipt)).isInstanceOf(AccessDeniedException.class);
            db.update("update team_wetask_project_read set expires_at=? where id=?",java.sql.Timestamp.from(Instant.now().minusSeconds(2)),first.id());
            var next=remote.begin(tenant,Map.of());
            var lease=remote.claim(tenant,auth).leaseId();
            assertThatThrownBy(()->remote.finish(tenant,auth,new WeTaskProjects.Receipt(lease,"READY","employee-a",List.of(item,item))))
                    .isInstanceOf(IllegalArgumentException.class);
            remote.finish(tenant,auth,new WeTaskProjects.Receipt(lease,"READY","employee-a",List.of(item)));
            assertThat(remote.read(tenant,next.id()).items()).containsExactly(item);
            try(var someone=ActorContext.bind(other)) {
                assertThat(lookup.read(directory.scope(tenant),"我的 WeTask 项目","","","",false).projects().items()).isEmpty();
                assertThatThrownBy(()->remote.read(tenant,next.id())).isInstanceOf(AccessDeniedException.class);
            }
            db.update("update team_member set version=version+1 where tenant_id=? and username=?",tenant,staff);
            assertThatThrownBy(()->remote.read(tenant,next.id())).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void assistantSelectsRealReadToolsAndNeverTreatsCommandsAsAListing() {
        for (String q:List.of("看一下我现在有哪些会议","明天下午有会吗","接下来有什么会","今天的日程","下周一有哪些会议","my meetings today")) {
            var result=analytics.brief(tenant,q,"","","",true);
            assertThat(result.filter()).as(q).isEqualTo("MEETINGS");
            assertThat(result.meetings().deviceDay()).isNotBlank();
        }
        assertThat(analytics.brief(tenant,"帮我取消明天的会议","","","",true).filter()).isEqualTo("GUIDE");
        assertThat(analytics.brief(tenant,"今天先做什么","","","",false).filter()).isEqualTo("FOCUS");
        assertThat(analytics.brief(tenant,"哪些目标落后了","","","",false).filter()).isEqualTo("FOCUS");
        assertThat(analytics.brief(tenant,"会议上的任务进展","","","",false).meetings()).isNull();
        assertThat(analytics.brief(tenant,"今天有哪些会议和待办","","","",true).meetings().related()).contains("优先事项");
        assertThat(analytics.brief(tenant,"帮我找一下预算的会议纪要","","","",false).filter()).isEqualTo("SEARCH");
        assertThat(analytics.brief(tenant,"你好","","","",false).answer()).contains("会议");
        assertThatThrownBy(()->analytics.brief(tenant,"查看会议","","",other,false)).isInstanceOf(IllegalArgumentException.class);
        assertThat(tools.invoke(tenant,"meeting.list_mine",Map.of("q","明天"),"")).containsEntry("success",true);
        assertThatThrownBy(()->tools.invoke(tenant,"meeting.list_mine",Map.of("owner",other),""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void structuredWorkReportsRankAllVisibleTasksAndKeepHistoricalRiskSeparate() {
        var blocked=tasks.create(tenant,input(true,key())).task();
        var near=tasks.create(tenant,input(true,key())).task();
        var fresh=tasks.create(tenant,input(true,key())).task();
        var draft=tasks.create(tenant,input(false,key())).task();
        for (int i=0;i<9;i++) tasks.create(tenant,input(true,key()));
        try (var ignored=ActorContext.bind(staff)) {
            act(act(blocked,"CLAIM",Map.of()),"BLOCK",Map.of("reason","请协调授权"));
            act(act(fresh,"CLAIM",Map.of()),"PROGRESS",Map.of("progress",42,"note","已核对源数据","nextStep","明日复核"));
        }
        var old=java.sql.Timestamp.from(Instant.now().minus(Duration.ofDays(12)));
        db.update("update team_task set updated_at=?,due_at=? where id=?",old,old,blocked.id);
        db.update("update team_activity set created_at=? where task_id=?",old,blocked.id);
        db.update("update team_task set due_at=? where id=?",java.sql.Timestamp.from(Instant.now().plusSeconds(3600)),near.id);
        var report=analytics.brief(tenant,"生成周报","",project,"",false).report();
        assertThat(report.scope()).contains("数据迁移","我可见的团队任务");
        assertThat(report.added()).isEqualTo(11);
        assertThat(report.open()).isEqualTo(12);
        assertThat(report.overdue()).isOne();
        assertThat(report.updated()).isEqualTo(11);
        assertThat(report.progressed()).isOne();
        assertThat(report.highlight()).contains("协调","阻塞");
        assertThat(report.sections()).extracting(TeamWorkReport.Section::kind).containsExactly("HELP","DUE","ADVANCED");
        assertThat(report.sections().getFirst().items().getFirst().id()).isEqualTo(blocked.id);
        assertThat(report.sections().get(1).items().getFirst().id()).isEqualTo(near.id);
        var active=report.sections().getLast();
        assertThat(active.total()).isEqualTo(10);
        assertThat(active.items()).hasSize(TeamWorkReport.LIMIT);
        assertThat(active.items()).anyMatch(r -> r.id().equals(fresh.id) && r.note().equals("已核对源数据")
                && r.next().equals("明日复核") && r.progress()==42 && r.owner().equals("小林"));
        assertThat(report.sections().stream().flatMap(s->s.items().stream()).map(TeamWorkReport.Item::id))
                .doesNotHaveDuplicates().doesNotContain(draft.id);
        try (var ignored=ActorContext.bind(other)) {
            var denied=analytics.brief(tenant,"周报","","","",false);
            assertThat(denied.report().sections()).isEmpty();
            assertThat(denied.report().open()).isZero();
            assertThat(denied.report().highlight()).contains("没有可见");
            assertThat(denied.answer()).doesNotContain("报表迁移","小林","源数据");
        }
        assertThat(analytics.brief(tenant,"待办任务","","","",false).report()).isNull();
    }

    @Test void currentWeekUpdatesUseMondayForTasksAndEventsWhileRollingReportsKeepSevenDays(@Autowired TeamNoticePolicy policy) {
        var monday = LocalDate.now(policy.zone()).with(DayOfWeek.MONDAY).atStartOfDay(policy.zone());
        var inside = tasks.create(tenant,input(true,key())).task();
        var prior = tasks.create(tenant,input(true,key())).task();
        for (var task : List.of(inside,prior)) {
            var at = java.sql.Timestamp.from((task == inside ? monday : monday.minusSeconds(1)).toInstant());
            db.update("update team_task set updated_at=? where id=?",at,task.id);
            db.update("update team_activity set created_at=? where task_id=?",at,task.id);
        }
        try (var ignored = ActorContext.bind(staff)) {
            for (var q : List.of("本周进展","这周进展","本周更新","这周更新","生成本周周报")) {
                var brief = analytics.brief(tenant,q,"","","",true);
                assertThat(brief.filter()).isEqualTo("THIS_WEEK");
                assertThat(brief.answer()).contains("本周更新（周一至今） 1 项",monday.toLocalDate()+" 至 ", "新增 1 项");
                assertThat(brief.sources()).extracting(t -> t.id).containsExactly(inside.id);
                assertThat(list(brief.filter()).items()).extracting(t -> t.id).containsExactly(inside.id);
            }
            var rolling = analytics.brief(tenant,"生成周报","","","",true);
            boolean sunday = rolling.asOf().atZone(policy.zone()).getDayOfWeek() == DayOfWeek.SUNDAY;
            assertThat(rolling.filter()).isEqualTo("WEEK");
            assertThat(rolling.sources()).hasSize(sunday ? 1 : 2);
            assertThat(rolling.answer()).contains("最近七天更新", "新增 " + (sunday ? 1 : 2) + " 项");
        }
        try (var ignored = ActorContext.bind(other)) {
            assertThat(list("THIS_WEEK").total()).isZero();
        }
        var mondayMorning = ZonedDateTime.parse("2026-06-01T00:10:00+08:00[Asia/Shanghai]");
        assertThat(TaskQuery.reportStart("THIS_WEEK",mondayMorning).toInstant()).isEqualTo(Instant.parse("2026-05-31T16:00:00Z"));
        assertThat(TaskQuery.reportStart("WEEK",mondayMorning).toInstant()).isEqualTo(Instant.parse("2026-05-25T16:00:00Z"));
    }

    @Test void briefSeparatesAcceptanceDatesFromDeadlinesAndOpenWork(@Autowired TeamNoticePolicy policy) {
        var midnight = LocalDate.now(policy.zone()).atStartOfDay(policy.zone());
        var open = tasks.create(tenant,input(true,key())).task();
        var dueToday = tasks.create(tenant,input(true,key())).task();
        db.update("update team_task set due_at=? where id=?",java.sql.Timestamp.from(midnight.toInstant()),dueToday.id);
        var accepted = new ArrayList<String>();
        for (var at : List.of(midnight,midnight.minusSeconds(1),midnight.minusDays(7))) {
            var task = tasks.create(tenant,input(true,key())).task();
            try (var ignored = ActorContext.bind(staff)) {
                task = act(act(task,"CLAIM",Map.of()),"SUBMIT",Map.of("note","核对完毕","noEvidenceReason","现场核对"));
            }
            try (var ignored = ActorContext.bind(manager)) {
                act(task,"ACCEPT",Map.of());
            }
            // Leave all updated_at values at today, varying only the acceptance event.
            db.update("update team_activity set created_at=? where task_id=? and action='ACCEPT'",java.sql.Timestamp.from(at.toInstant()),task.id);
            accepted.add(task.id);
        }
        try (var ignored = ActorContext.bind(staff)) {
            var done = analytics.brief(tenant,"今天有哪些已完成任务？","","","",true);
            assertThat(done.sources()).extracting(t -> t.id).containsExactly(accepted.getFirst());
            assertThat(list(done.filter()).items()).extracting(t -> t.id).containsExactly(accepted.getFirst());
            assertThat(analytics.brief(tenant,"数据迁移昨天完成了哪些？","","","",true).sources())
                    .extracting(t -> t.id).containsExactly(accepted.get(1));
            var week = analytics.brief(tenant,"小林本周已验收的任务","","","",true);
            int expected = midnight.getDayOfWeek() == DayOfWeek.MONDAY ? 1 : 2;
            assertThat(week.sources()).extracting(t -> t.id).containsExactlyInAnyOrderElementsOf(accepted.subList(0,expected));
            assertThat(analytics.brief(tenant,"今天有哪些待办？","","","",true).sources())
                    .extracting(t -> t.id).containsExactlyInAnyOrder(open.id,dueToday.id);
            assertThat(analytics.brief(tenant,"今天有哪些待办到期？","","","",true).sources())
                    .extracting(t -> t.id).containsExactly(dueToday.id);
            assertThat(analytics.brief(tenant,"今天未完成的任务","","","",true).filter()).isEqualTo("OPEN");
            assertThat(analytics.brief(tenant,"今天需要完成哪些任务？","","","",true).filter()).isEqualTo("TODAY");
            assertThat(analytics.brief(tenant,"即将到期的任务","","","",true).filter()).isEqualTo("DUE");
            assertThat(analytics.brief(tenant,"生成日报","","","",true).filter()).isEqualTo("DAILY");
            assertThat(list("DECISION_ELIGIBLE").total()).isEqualTo(2);
            assertThatThrownBy(() -> analytics.brief(tenant,"今天截止且已完成的任务？","","","",true))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("分别查询");
            assertThatThrownBy(() -> analytics.brief(tenant,"昨天有哪些待办？","","","",true))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("昨天已完成");
        }
        try (var ignored = ActorContext.bind(other)) {
            assertThat(analytics.brief(tenant,"今日已完成任务","","","",false).sources()).isEmpty();
            assertThat(list("ACCEPTED_THIS_WEEK").total()).isZero();
        }
    }

    @Test void overdueFocusIncludesManagedWorkWithoutCountingItAsDelegated() {
        var helper = enroll("协作人",child,"MEMBER");
        var t = tasks.create(tenant,new Input("核对进度","",child,"",null,List.of(),staff,manager,
                List.of(helper),"P1",due,"核对完成",null,null,key(),true)).task();
        try (var ignored = ActorContext.bind(staff)) {
            act(t,"CLAIM",Map.of());
            assertThat(list("DECISION_ELIGIBLE").total()).isOne();
        }
        db.update("update team_task set due_at=? where id=?",java.sql.Timestamp.from(Instant.now().minusSeconds(60)),t.id);
        try (var ignored = ActorContext.bind(manager)) {
            assertThat(list("DECISION").total()).isOne();
            assertThat(list("DECISION_ELIGIBLE").total()).isOne();
            var queue = today.today(tenant).queue();
            assertThat(queue.items()).extracting(TeamToday.Focus::reason).containsExactly("OVERDUE");
            assertThat(queue.assigned()).isZero();
            assertThat(queue.risks()).isZero();
        }
        try (var ignored = ActorContext.bind(helper)) {
            assertThat(list("OVERDUE").total()).isOne();
            assertThat(list("DECISION_ELIGIBLE").total()).isZero();
            assertThat(today.today(tenant).queue().total()).isZero();
        }
        assertThat(today.today(tenant).queue().items()).extracting(TeamToday.Focus::reason).containsExactly("DELEGATED_RISK");
    }

    @Test void inferenceIsOffByDefaultAndOnlyAllowsMinimalInputsAndDraftFields() {
        var t = tasks.create(tenant,input(true,key())).task();
        assertThat(decisionBrief.config(tenant)).containsEntry("enabled",false);
        assertThatThrownBy(() -> decisionBrief.draft(tenant,t.id,new TeamDecisionBrief.Request(key(),t.version,"选择哪个时点",true)))
                .isInstanceOf(AccessDeniedException.class);
        t.title = "给小林复核报表";
        t.lastNote = "私人讨论";
        var inputs = TeamDecisionBrief.input("咨询 alice@example.org 或 https://internal.org",t,Map.of(staff,"小林"));
        assertThat(inputs).containsOnlyKeys("title","question","criteria");
        assertThat(inputs.toString()).doesNotContain("小林","internal.org","example.org","私人讨论","任务说明",staff);
        for (var unsafe : List.of("Authorization: Bearer private-value","api_key=private-value",
                "Basic opaque","token: Bearer opaque","密码是保密内容","-----BEGIN PRIVATE KEY-----")) {
            assertThatThrownBy(() -> TeamDecisionBrief.input(unsafe,t,Map.of()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("停止");
        }
        var content = """
                {"options":[{"title":"分批","impact":"先验证口径"},{"title":"一次完成","impact":"需冻结数据"}],
                 "recommendation":"建议分批，先核对源表"}
                """;
        assertThat(decisionBrief.validate(content,"a").options()).hasSize(2);
        for (var bad : List.of(content.replace("分批","一次完成"),content.replace("先验证口径","https://invalid.org"),
                content.replace("\"options\"","\"choice\":0,\"options\""),content.replace("\"需冻结数据\"","true")))
            assertThatThrownBy(() -> decisionBrief.validate(bad,"a")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void todayPaginatesManagedRisksWithoutSamplingTheFirstTwoThousandOrLeakingOtherUnits(@Autowired TeamAgent agent) {
        // A later disabled owner must outrank the earlier busy day, even in a large team.
        var rows=new ArrayList<Object[]>();
        for (int i=0;i<2011;i++) rows.add(new Object[]{
                key(),tenant,child,project,"任务"+i,i<2000 ? staff : "departed",manager,
                java.sql.Timestamp.from(due.plusSeconds(i<2000 ? 0 : i))});
        db.batchUpdate("""
                insert into team_task(id,tenant_id,unit_id,project_id,title,owner,reviewer,due_at,source_json,
                    description,creator,priority,criteria,status,progress,last_note,version,created_at,updated_at)
                values(?,?,?,?,?,?,?,?,'[]','','default','P2','交付','IN_PROGRESS',0,'',1,current_timestamp,current_timestamp)
                """,rows);
        var first=today.today(tenant);
        assertThat(first.signalsTruncated()).isFalse();
        assertThat(first.signalCount()).isEqualTo(12);
        assertThat(first.signals()).hasSize(10).allMatch(s->s.priority()==0);
        assertThat(first.queue().total()).isEqualTo(11);
        assertThat(first.queue().items()).hasSize(10).allMatch(s->s.reason().equals("REASSIGN"));
        var signals=today.followUp(tenant,"SIGNALS",2);
        assertThat(signals.total()).isEqualTo(12);
        assertThat(signals.items()).hasSize(2);
        assertThat(((TeamFollowThrough.Signal)signals.items().getFirst()).title()).isEqualTo("任务2010");
        assertThat(((TeamFollowThrough.Signal)signals.items().getLast()).reason()).contains("2000 项交付");
        var turn=agent.new Turn(tenant,new TeamAgent.Request("跨项目风险",List.of(),"","","",false,true));
        turn.read(turn.decode(Map.of("tool","team.follow_up_risks","arguments",Map.of("page",2))));
        assertThat(turn.evidence().getFirst().summary()).contains("共 12 项","第 2 页","2000 项交付","任务2010","末页");
        turn.read(turn.decode(Map.of("tool","team.follow_up_tasks","arguments",Map.of("page",2))));
        assertThat(turn.evidence().getLast().summary()).contains("共 11 项","任务2010");
        var scoped=agent.new Turn(tenant,new TeamAgent.Request("项目风险",List.of(),project,"","",false,true));
        assertThatThrownBy(()->scoped.decode(Map.of("tool","team.follow_up_risks","arguments",Map.of())))
                .isInstanceOf(AccessDeniedException.class);
        var queue=today.followUp(tenant,"TASKS",2);
        assertThat(queue.total()).isEqualTo(11);
        assertThat(queue.items()).hasSize(1);
        assertThat(((TeamToday.Focus)queue.items().getFirst()).title()).isEqualTo("任务2010");
        assertThatThrownBy(()->today.followUp(tenant,"SIGNALS",0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->today.followUp(tenant,"ALL",1)).isInstanceOf(IllegalArgumentException.class);
        try (var ignored=ActorContext.bind(other)) {
            assertThat(today.followUp(tenant,"SIGNALS",2).items()).isEmpty();
            assertThat(today.followUp(tenant,"TASKS",1).items()).isEmpty();
        }
    }

    @Test void reviewDoesNotSwallowConcurrentUpdatesExposeUnrelatedTasksOrMoveBack() {
        var mark = new TeamToday.Mark(today.today(tenant).revision(),key(),true);
        today.mark(tenant,mark);
        var t = tasks.create(tenant,input(true,key())).task();
        assertThat(today.today(tenant).queue().assigned()).isOne();
        assertThat(analytics.brief(tenant,"我交办的","","","",false).sources()).hasSize(1);
        TeamToday.Digest before;
        try (var ignored = ActorContext.bind(staff)) {
            var view = today.today(tenant);
            assertThat(view.queue().items().getFirst().reason()).isEqualTo("MY_NEXT");
            assertThat(view.lastReview()).isNull();
            today.mark(tenant,new TeamToday.Mark(view.revision(),key(),true));
            t = act(t,"CLAIM",Map.of());
        }
        before = today.today(tenant);
        assertThat(before.changes().items().getFirst().action()).isEqualTo("CLAIM");
        try (var ignored = ActorContext.bind(staff)) {
            t = act(t,"BLOCK",Map.of("reason","请确认缺口"));
        }
        today.mark(tenant,new TeamToday.Mark(before.revision(),key(),true));
        today.mark(tenant,mark);
        today.mark(tenant,new TeamToday.Mark(mark.revision(),key(),true));
        var after = today.today(tenant);
        assertThat(after.changes().items()).singleElement().satisfies(c -> assertThat(c.action()).isEqualTo("BLOCK"));
        assertThat(after.queue().items().getFirst().reason()).isEqualTo("NEEDS_HELP");
        assertThat(after.queue().risks()).isOne();
        assertThat(today.changes(tenant,after.since(),after.revision(),1)).isEqualTo(after.changes());
        assertThatThrownBy(() -> today.mark(tenant,new TeamToday.Mark(after.revision()+1,key(),true)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> today.changes(tenant,0,after.revision(),1)).isInstanceOf(IllegalStateException.class);
        for (var tool : List.of("team.get_today","project.get_objective_risks","playbook.search","decision.search","task.get_stages"))
            assertThat(tools.invoke(tenant,tool,tool.equals("task.get_stages") ? Map.of("id",t.id) : Map.of(),""))
                    .containsEntry("success",true);
        try (var ignored = ActorContext.bind(other)) {
            assertThat(today.today(tenant).queue().total()).isZero();
            assertThatThrownBy(() -> tools.invoke(tenant,"task.get_stages",Map.of("id",after.queue().items().getFirst().id()),""))
                    .isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void lastAcceptanceNotifiesDownstreamOwnerOnceWithoutExposingPrerequisites() {
        var upstream = new ArrayList<Task>();
        for (int i=0;i<2;i++) {
            var source = tasks.create(tenant,new Input("仅上游可见","",child,"",null,List.of(),manager,"default",
                    List.of(),"P1",due,"核验记录",null,null,key(),true)).task();
            try (var ignored = ActorContext.bind(manager)) {
                upstream.add(act(act(source,"CLAIM",Map.of()),"SUBMIT",Map.of("note","完成","noEvidenceReason","现场查看")));
            }
        }
        var t = tasks.create(tenant,new Input("整理结论","",child,"",null,upstream.stream().map(p -> p.id).toList(),
                staff,manager,List.of(),"P2",due,"提交记录",null,null,key(),true)).task();
        act(upstream.getFirst(),"ACCEPT",Map.of());
        try (var ignored = ActorContext.bind(staff)) {
            assertThat(tasks.detail(tenant,t.id).dependencies()).isEmpty();
            assertThat(notices.inbox(tenant,1,50,true).items()).noneMatch(n -> n.action().equals("DEPENDENCY_READY"));
            act(t,"CLAIM",Map.of());
            assertThat(list("MY_NEXT").total()).isZero();
            today.mark(tenant,new TeamToday.Mark(today.today(tenant).revision(),key(),true));
        }
        var accept = command(upstream.getLast(),"ACCEPT",Map.of());
        for (int i=0;i<2;i++) tasks.act(tenant,upstream.getLast().id,accept);
        try (var ignored = ActorContext.bind(staff)) {
            assertThat(list("MY_NEXT").total()).isOne();
            assertThat(today.today(tenant).changes().items()).singleElement().satisfies(change -> {
                assertThat(change.id()).isEqualTo(t.id);
                assertThat(change.action()).isEqualTo("DEPENDENCY_READY");
            });
            assertThat(notices.inbox(tenant,1,50,true).items()).filteredOn(n -> n.action().equals("DEPENDENCY_READY"))
                    .singleElement().satisfies(n -> {
                        assertThat(n.aggregateId()).isEqualTo(t.id);
                        assertThat(n.title()).doesNotContain("仅上游可见");
                    });
        }
    }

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
            assertThat(analytics.brief(tenant,"哪些任务待跟进？","","","",false).answer())
                    .contains("待跟进任务 1 项","从「今日」查看决策记录").doesNotContain("待决策 1 项","决策中心");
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
        var report=brief.report();
        assertThat(report.accepted()).isOne();
        assertThat(report.returned()).isOne();
        assertThat(report.submitted()).isOne();
        assertThat(report.sections()).singleElement().satisfies(section->{
            assertThat(section.kind()).isEqualTo("DONE");
            assertThat(section.items().getFirst().note()).isEqualTo("已当面说明");
        });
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
            assertThat(today.today(tenant).queue().items().getFirst().reason()).isEqualTo("MY_RESPONSE");
            var resumed = act(guided,"RESUME",Map.of());
            assertThat(resumed.status).isEqualTo("IN_PROGRESS");
            act(resumed,"BLOCK",Map.of("reason","再次缺少字段映射"));
            assertThat(list("MY_RESPONSE").total()).isZero();
        }
        try (var ignored = ActorContext.bind(manager)) {
            assertThat(list("NEEDS_HELP").total()).isOne();
            assertThat(list("WAITING_REPLY").total()).isZero();
        }
    }
}
