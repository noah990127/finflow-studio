package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.AuthController;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.auth.SessionTokenService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDirectory.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static com.finflow.studio.teamops.TaskModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:team-planning;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.storage.root=./target/team-planning-storage",
        "finflow.teamops.scan-start-ms=3600000"
})
@AutoConfigureMockMvc
class TeamPlanningTest extends TeamDatabaseTest {
    @Autowired TeamOrgService org;
    @Autowired TeamDirectory directory;
    @Autowired TaskService tasks;
    @Autowired FixedAccountService accounts;
    @Autowired SessionTokenService tokens;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate db;

    String tenant, unit, other, worker, manager;
    ActorContext.Scope principal;
    Instant start = Instant.parse("2030-05-07T03:00:00Z");
    Instant end = Instant.parse("2030-05-08T03:00:00Z");

    static String key() { return UUID.randomUUID().toString(); }

    @BeforeEach void setup() {
        principal = ActorContext.bind("default");
        tenant = org.create(new CreateTenant("小组",key(),true)).id();
        unit = org.unit(tenant,new EditUnit(null,"物流","","DEPARTMENT",0,key(),true)).id();
        other = org.unit(tenant,new EditUnit(null,"销售","","DEPARTMENT",0,key(),true)).id();
        worker = join("MEMBER",other);
        manager = join("MANAGER",unit);
    }
    @AfterEach void cleanup() { principal.close(); }

    String join(String role, String dept) {
        var name = accounts.accept(accounts.invite("u"+key(),false).token(),key());
        org.member(tenant,new EditMember(name,"李先生",role,dept,"",List.of(),"",true,List.of(),0,key(),true));
        return name;
    }

    Input input(String title,String criteria,String type,String reference,Instant from) {
        return new Input(title,"","","",null,List.of(),worker,null,List.of(),
                "P1",end,criteria,null,null,key(),false,from,type,reference);
    }
    Command edit(Task task, Input draft) {
        return json.convertValue(Map.of("action","SAVE_DRAFT","version",task.version,"requestId",key(),
                "confirmed",false,"draft",draft),Command.class);
    }

    @Test void repeatedSavesKeepTheSameTaskAndDoNotPublishDraftCriteriaOrSendNotifications() {
        Task first = tasks.create(tenant,input("核查","备选标准","email","msg:seed-11",start)).task();
        var revise = edit(first,input("核查订单","",null,null,start));
        var second = tasks.act(tenant,first.id,revise).task();
        assertThat(second.status).isEqualTo("PENDING_CONFIRMATION");
        assertThat(tasks.act(tenant,first.id,revise).task().version).isEqualTo(second.version);
        assertThatThrownBy(() -> tasks.act(tenant,first.id,edit(first,input("重复","",null,null,start))))
                .isInstanceOf(IllegalStateException.class);
        var third = tasks.act(tenant,first.id,edit(second,input("订单抽查","抽查全部订单",null,null,start.plusSeconds(60))));
        assertThat(third.task().id).isEqualTo(first.id);
        assertThat(third.task().plannedStartAt).isEqualTo(start.plusSeconds(60));
        assertThat(third.task().title).isEqualTo("订单抽查");
        assertThat(third.task().sourceType).isEqualTo("email");
        assertThat(third.task().sourceId).isEqualTo("msg:seed-11");
        assertThat(third.history()).extracting(Activity::action).containsExactly("SAVE_DRAFT","SAVE_DRAFT","DRAFT");
        assertThat(third.history().getLast().criteria()).isEqualTo("备选标准");
        assertThat(db.queryForObject("""
                select count(*) from team_notice n join team_event e on n.event_id=e.id
                where e.tenant_id=? and e.aggregate_id=?
                """,Integer.class,tenant,first.id)).isZero();
        try (var ignored = ActorContext.bind(worker)) {
            assertThatThrownBy(() -> tasks.detail(tenant,first.id)).isInstanceOf(AccessDeniedException.class);
        }
        var sent = tasks.act(tenant,first.id,json.convertValue(Map.of("action","CONFIRM","confirmed",true,
                "version",third.task().version,"requestId",key()),Command.class));
        assertThat(sent.task().status).isEqualTo("PENDING_CLAIM");
        assertThatThrownBy(() -> tasks.act(tenant,first.id,edit(sent.task(),input("不可改","",null,null,start))))
                .isInstanceOf(AccessDeniedException.class);
        try (var ignored = ActorContext.bind(worker)) {
            var published = tasks.detail(tenant,first.id);
            assertThat(published.task().criteria).isEqualTo("抽查全部订单");
            assertThat(published.history()).extracting(Activity::action).containsExactly("ASSIGN","CONFIRM");
        }
    }

    @Test void sourceAndTimeAreValidatedAndNotSpoofable() {
        for (var type : List.of("meeting","agent","welink_auto","project","unknown"))
            assertThatThrownBy(() -> tasks.create(tenant,input("检查","",type,null,start)))
                    .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tasks.create(tenant,input("检查","","integration","https://host/id",start)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tasks.create(tenant,input("检查","",null,null,end.plusSeconds(1))))
                .isInstanceOf(IllegalArgumentException.class);
        var task = tasks.create(tenant,input("检查","","manager",null,start)).task();
        assertThat(task.sourceId).isEqualTo("default");
        assertThatThrownBy(() -> tasks.act(tenant,task.id,edit(task,input("检查","修改","email","1",start))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(tasks.detail(tenant,task.id).task().version).isEqualTo(task.version);
        var previous = new Input("旧版本","",unit,"",null,null,null,null,null,null,null,null,null,null,key(),false);
        assertThat(json.writeValueAsString(previous)).doesNotContain("referenceId","referenceType","plannedStartAt");
    }

    EditProject project(String id,int version, List<String> units) {
        return new EditProject(id,"客户回访",unit,manager,"提高满意度","ACTIVE",List.of(),
                start,end,List.of(),20,version,key(),true,
                new ProjectPlan("覆盖区域","服务","P1","档期","回访样本全覆盖",units));
    }

    @Test void planningMetadataConfersNoDepartmentOrProjectRightsAndScopedEditsPreserveIt() {
        var request = project("",0,List.of(other,other,unit));
        var p = org.project(tenant,request);
        assertThat(org.project(tenant,request)).isEqualTo(p);
        assertThat(p.plan().unitIds()).containsExactly(other);
        assertThat(p.plan().priority()).isEqualTo("P1");
        try (var ignored = ActorContext.bind(worker)) {
            assertThat(directory.directory(tenant).projects()).isEmpty();
        }
        try (var ignored = ActorContext.bind(manager)) {
            var d = directory.directory(tenant);
            assertThat(d.projects().getFirst().plan().unitIds()).isEmpty();
            assertThat(d.units()).extracting(Unit::id).doesNotContain(other);
            assertThatThrownBy(() -> org.project(tenant,project(p.id(),1,List.of(other))))
                    .isInstanceOf(AccessDeniedException.class);
            assertThat(org.project(tenant,project(p.id(),1,List.of())).plan().unitIds()).isEmpty();
        }
        assertThat(directory.directory(tenant).projects().getFirst().plan()).isEqualTo(p.plan());
        assertThatThrownBy(() -> org.project(tenant,project("",0,List.of("other-tenant"))))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test void adminCanInspectExactEffectiveIntervalsButMembersCannotReadHistory() throws Exception {
        var first = org.timeline(tenant,"member",worker,null,0).items().getFirst();
        org.member(tenant,new EditMember(worker,"李先生","MEMBER",unit,"调岗",List.of(),manager,true,List.of(other),1,key(),true));
        var timeline = org.timeline(tenant,"member",worker,null,0);
        assertThat(timeline.items()).extracting(Revision::version).containsExactly(2,1);
        assertThat(timeline.items().getLast().until()).isEqualTo(timeline.items().getFirst().effectiveAt());
        assertThat(timeline.items().getFirst().until()).isNull();
        assertThat(org.timeline(tenant,"member",worker,null,2).items()).extracting(Revision::version).containsExactly(1);
        assertThat(org.timeline(tenant,"member",worker,first.effectiveAt().minusSeconds(1),0).items()).isEmpty();
        String api = "/api/teamops/"+tenant+"/org-history";
        mvc.perform(get(api).param("kind","member").param("key",worker).param("at",first.effectiveAt().toString())
                .cookie(new Cookie(AuthController.COOKIE_NAME,tokens.issue("default"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].snapshot.unitId").value(other))
                .andExpect(jsonPath("$.items[0].actor").value("default"));
        mvc.perform(get(api).param("kind","member").param("key",worker)
                .cookie(new Cookie(AuthController.COOKIE_NAME,tokens.issue(manager))))
                .andExpect(status().isForbidden());
    }
}
