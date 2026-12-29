package com.finflow.studio.teamops;

import com.finflow.studio.auth.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:team-impact;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.teamops.scan-start-ms=3600000","finflow.storage.root=./target/team-impact"})
class TeamImpactTest extends TeamDatabaseTest {
    @Autowired FixedAccountService accounts;
    @Autowired TeamOrgService org;
    @Autowired TeamImpact impact;
    @Autowired TaskService tasks;
    @Autowired WorkTemplates library;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    String tenant,unit,project,manager,outsider;
    List<String> people;
    ActorContext.Scope principal;
    Instant due=Instant.now().plusSeconds(86400);

    String key() { return UUID.randomUUID().toString(); }
    String add(String unit,String role) {
        String user=accounts.accept(accounts.invite("u"+key(),false).token(),key());
        org.member(tenant,new EditMember(user,"同事"+user.substring(1,5),role,unit,"工程",
                List.of(),"",true,List.of(),0,key(),true));
        return user;
    }
    @BeforeEach void setup() {
        principal=ActorContext.bind("default");
        tenant=org.create(new CreateTenant("交付",key(),true)).id();
        unit=org.unit(tenant,new EditUnit(null,"业务","","DEPARTMENT",0,key(),true)).id();
        String other=org.unit(tenant,new EditUnit(null,"其他","","DEPARTMENT",0,key(),true)).id();
        manager=add(unit,"MANAGER");
        outsider=add(other,"MANAGER");
        people=List.of(add(unit,"MEMBER"),add(unit,"MEMBER"),add(unit,"MEMBER"));
        project=org.project(tenant,new EditProject("","交付项目",unit,manager,"交付","ACTIVE",
                people,null,due,List.of(),40,0,key(),true)).id();
    }
    @AfterEach void close() { principal.close(); }

    Task act(Task task,String action,String actor,boolean ai) {
        var fields=new HashMap<String,Object>(Map.of("action",action,"confirmed",true,"requestId",key(),"version",task.version));
        if ("RETURN".equals(action)) fields.put("reason","待复核");
        if ("SUBMIT".equals(action)) fields.putAll(Map.of("note","aiMemberDelegation","noEvidenceReason","现场查看"));
        var command=json.convertValue(fields,Command.class);
        try (var ignored=ActorContext.bind(actor)) {
            return ai ? tasks.actForMember(tenant,task.id,command,"REVIEW").task() : tasks.act(tenant,task.id,command).task();
        }
    }

    Task deliver(String owner,boolean revised) {
        var created=tasks.create(tenant,new Input("工作", "任务说明",unit,project,null,List.of(),owner,manager,List.of(),
                "P1",due,"验收",null,null,key(),true)).task();
        try (var ignored=ActorContext.bind(owner)) {
            assertThatThrownBy(()->impact.read(tenant,created.id)).isInstanceOf(AccessDeniedException.class);
        }
        var task=act(created,"CLAIM",owner,false);
        if (revised) task=act(act(task,"SUBMIT",owner,true),"RETURN",manager,false);
        return act(act(task,"SUBMIT",owner,!revised),"ACCEPT",manager,false);
    }

    @Test void actualSubmissionsAreNotPrivateAttemptsOrEditedNotes() {
        var first=deliver(people.getFirst(),true);
        deliver(people.get(1),false);
        String published=key();
        for (String state:List.of("PUBLISHED","PENDING","SUPERSEDED")) {
            db.update("""
                    insert into team_flow_edition(id,tenant_id,project_id,draft_id,draft_version,version,
                      title,instructions,author,state,created_at,uses,forks)
                      values(?,?,?,?,1,1,?,'private instructions',?,?,current_timestamp,7,2)
                    """,key(),tenant,project,key(),state.equals("PUBLISHED")?published:"unpublished",manager,state);
        }
        for (var person:people)
            db.update("""
                    insert into team_tool_call(id,tenant_id,actor,tool_name,outcome,elapsed_ms,created_at)
                    values(?,?,?,?,?,200,current_timestamp)
                    """,key(),tenant,person,TeamGovernance.PROGRESS,person.equals(people.getFirst())?"FAILED":"OK");
        var result=impact.overview(tenant);
        assertThat(result.getHeaders().getCacheControl()).isEqualTo("no-store");
        var view=result.getBody();
        assertThat(view.deliveries()).containsExactly(new TeamImpact.Deliveries("DIRECT",3,2,1,1));
        assertThat(view.templates()).containsExactly(new TeamImpact.Reuse("FLOW",published,"交付项目",1,7,2));
        var returned=impact.returns(tenant,"DIRECT",1).getBody();
        assertThat(returned.more()).isFalse();
        assertThat(returned.items()).singleElement().satisfies(item->{
            assertThat(item.id()).isEqualTo(first.id);
            assertThat(item.returns()).isOne();
            assertThat(item.status()).isEqualTo("ACCEPTED");
        });
        assertThat(impact.returns(tenant,"MEETING",1).getBody().items()).isEmpty();
        assertThatThrownBy(()->impact.returns(tenant,"DIRECT",0)).isInstanceOf(IllegalArgumentException.class);
        assertThat(view.incidents()).hasSize(1);
        assertThat(view.incidents().getFirst().failures()).isOne();
        assertThat(view.toString()).doesNotContain("unpublished","private instructions",first.id,manager,people.getFirst());
        try (var ignored=ActorContext.bind(manager)) {
            assertThat(impact.overview(tenant).getBody().incidents()).isEmpty();
            assertThat(impact.overview(tenant).getBody().deliveries()).isEqualTo(view.deliveries());
            assertThatThrownBy(()->impact.read(tenant,first.id)).isInstanceOf(AccessDeniedException.class);
        }
        try (var ignored=ActorContext.bind(outsider)) {
            var hidden=impact.overview(tenant).getBody();
            assertThat(hidden.deliveries()).isEmpty();
            assertThat(hidden.templates()).isEmpty();
            assertThat(impact.returns(tenant,"DIRECT",1).getBody().items()).isEmpty();
        }
        try (var ignored=ActorContext.bind(people.getFirst())) {
            assertThatThrownBy(()->impact.returns(tenant,"DIRECT",1)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->impact.moreFlows(tenant,1)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->impact.overview(tenant)).isInstanceOf(AccessDeniedException.class);
        }
        db.update("update team_event set created_at=current_timestamp-interval '31' day where tenant_id=?",tenant);
        assertThat(impact.overview(tenant).getBody().deliveries()).isEmpty();
    }

    String flow(String action,String id) {
        var c=new WorkTemplates.Action(ActorContext.current(),key(),tenant,project,action,id,1,"",true);
        var result=library.act(c).getBody().id();
        if ("USE".equals(action)) library.act(c); // replay must count once
        return result;
    }

    @Test void editionMetricsRequireRealUseBeforeSubmissionAndOwnerOptIn() {
        String edition;
        try (var ignored=ActorContext.bind(people.getFirst())) {
            var draft=library.personal(new WorkTemplates.Personal(ActorContext.current(),key(),"SAVE","",0,
                    "审阅流程","私密的步骤内容",true)).getBody().id();
            edition=flow("SUBMIT",draft);
        }
        flow("APPROVE",edition);
        var sample=new TeamImpact.Update(0,"STANDARD",40,10,"MINOR",false,true,edition);
        var old=deliver(people.getFirst(),false);
        try (var ignored=ActorContext.bind(people.getFirst())) {
            flow("USE",edition);
            assertThat(impact.read(tenant,old.id).getBody().editions()).isEmpty();
            assertThatThrownBy(()->impact.save(tenant,old.id,sample)).isInstanceOf(IllegalStateException.class);
        }
        var ids=new ArrayList<String>();
        for (int n:List.of(0,0,1,2)) {
            var actor=people.get(n);
            var created=tasks.create(tenant,new Input("审阅","说明",unit,project,null,List.of(),actor,manager,List.of(),
                    "P1",due,"核实",null,null,key(),true)).task();
            var claimed=act(created,"CLAIM",actor,false);
            try(var ignored=ActorContext.bind(actor)) {
                flow("USE",edition);
                if (n==1) flow("FORK",edition);
            }
            var task=act(act(claimed,"SUBMIT",actor,true),"ACCEPT",manager,false);
            ids.add(task.id);
            assertThat(impact.overview(tenant).getBody().flows().items().getFirst().comparison()).isNull();
            try (var ignored=ActorContext.bind(actor)) {
                assertThat(impact.read(tenant,task.id).getBody().editions()).containsExactly(new TeamImpact.Edition(edition,"审阅流程",1));
                assertThatThrownBy(()->impact.save(tenant,task.id,new TeamImpact.Update(0,"REPORT",40,10,"MINOR",false,true,edition)))
                        .isInstanceOf(IllegalArgumentException.class);
                assertThat(impact.save(tenant,task.id,sample).getBody().editionId()).isEqualTo(edition);
                assertThat(impact.save(tenant,task.id,sample).getBody().version()).isOne();
            }
        }
        var results=impact.overview(tenant).getBody();
        assertThat(results.comparisons()).isEmpty();
        assertThat(results.flows().items()).singleElement().satisfies(row->{
            assertThat(row.uses()).isEqualTo(5);
            assertThat(row.forks()).isOne();
            assertThat(row.comparison()).isEqualTo(new TeamImpact.Comparison("STANDARD",4,4,0,160,40));
        });
        assertThat(results.flows().toString()).doesNotContain("私密的步骤内容",people.getFirst(),ids.getFirst());
        try(var ignored=ActorContext.bind(outsider)) {
            assertThat(impact.moreFlows(tenant,1).getBody().items()).isEmpty();
        }
        try(var ignored=ActorContext.bind(people.getLast())) {
            impact.save(tenant,ids.getLast(),new TeamImpact.Update(1,null,null,null,null,true,true));
        }
        assertThat(impact.moreFlows(tenant,1).getBody().items().getFirst().comparison()).isNull();
        flow("WITHDRAW",edition);
        assertThat(impact.moreFlows(tenant,1).getBody().items()).isEmpty();
        try(var ignored=ActorContext.bind(people.getFirst())) {
            assertThat(impact.read(tenant,ids.getFirst()).getBody().editions()).isEmpty();
            assertThatThrownBy(()->impact.save(tenant,ids.getFirst(),sample)).isInstanceOf(IllegalStateException.class);
            impact.save(tenant,ids.getFirst(),new TeamImpact.Update(1,null,null,null,null,true,true));
        }
    }

    @Test void pairedVoluntarySamplesUseDistinctOwnersAndSupportWithdrawalAndRetries() {
        var baseline=new TeamImpact.Update(0,"REPORT",30,40,"MAJOR",false,true);
        String last="";
        for (int index:List.of(0,0,1,2)) {
            String actor=people.get(index);
            Task task=deliver(actor,false);
            assertThat(impact.overview(tenant).getBody().comparisons()).isEmpty();
            try (var ignored=ActorContext.bind(actor)) {
                assertThat(impact.read(tenant,task.id).getBody().version()).isZero();
                assertThatThrownBy(()->impact.save(tenant,task.id,new TeamImpact.Update(0,"REPORT",0,10,"NONE",false,true)))
                        .isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(()->impact.save(tenant,task.id,new TeamImpact.Update(0,"REPORT",30,10,"NONE",false,false)))
                        .isInstanceOf(AccessDeniedException.class);
                assertThat(impact.save(tenant,task.id,baseline).getBody().version()).isOne();
                assertThat(impact.save(tenant,task.id,baseline).getBody().version()).isOne();
            }
            last=task.id;
        }
        assertThat(impact.overview(tenant).getBody().comparisons())
                .containsExactly(new TeamImpact.Comparison("REPORT",4,4,0,120,160));
        final String id=last;
        try (var ignored=ActorContext.bind(people.getFirst())) {
            assertThatThrownBy(()->impact.read(tenant,id)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->impact.save(tenant,id,baseline)).isInstanceOf(AccessDeniedException.class);
        }
        try (var ignored=ActorContext.bind(people.getLast())) {
            var edit=new TeamImpact.Update(1,"REPORT",60,0,"NONE",false,true);
            assertThat(impact.save(tenant,id,edit).getBody().version()).isEqualTo(2);
            assertThatThrownBy(()->impact.save(tenant,id,baseline)).isInstanceOf(IllegalStateException.class);
        }
        assertThat(impact.overview(tenant).getBody().comparisons())
                .containsExactly(new TeamImpact.Comparison("REPORT",4,3,0,150,120));
        try (var ignored=ActorContext.bind(people.getLast())) {
            var remove=new TeamImpact.Update(2,null,null,null,null,true,true);
            assertThat(impact.save(tenant,id,remove).getBody()).isEqualTo(new TeamImpact.Sample(3,null,null,null,null));
            assertThat(impact.save(tenant,id,remove).getBody().version()).isEqualTo(3);
            assertThatThrownBy(()->impact.save(tenant,id,baseline)).isInstanceOf(IllegalStateException.class);
        }
        assertThat(impact.overview(tenant).getBody().comparisons()).isEmpty();
    }
}
