package com.finflow.studio.teamops;

import com.finflow.studio.assistant.BrowserGoalPlanner;
import com.finflow.studio.assistant.WebObjective;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.teamops.CrewSystems.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CrewMemoryTest {
    private final CrewSystems systems=mock(CrewSystems.class);
    private final CrewNativeSources sources=mock(CrewNativeSources.class);
    private final WeTaskBrowserReader browser=mock(WeTaskBrowserReader.class);
    private final TeamCrewTasks privacy=mock(TeamCrewTasks.class);
    private final BrowserGoalPlanner planner=mock(BrowserGoalPlanner.class);
    private final CrewMemory memory=new CrewMemory(systems,sources,new CrewRouting(planner,sources),browser,privacy,new JsonMapper());
    private final Site read=new Site("a",1,"费用台","查询报销","WEB","https://a.example.org/",List.of(WebObjective.GOAL),true);
    private final Site fill=new Site("b",1,"月报台","成本登记","WEB","https://b.example.org/",
            List.of(WebObjective.GOAL,"BROWSER_FORM","BROWSER_SUBMIT"),true);
    private final Scope scope=CrewRoutingTest.scope(fill,read);
    private final String goal="查费用台，在月报台填写表单，保留草稿";
    private ActorContext.Scope user;

    @BeforeEach void login() {
        user=ActorContext.bind("analyst");
        when(systems.require("org",scope.revision(),"device",1L)).thenReturn(scope);
        when(privacy.minimized(eq("org"),anyString())).thenAnswer(a->a.getArgument(1));
    }
    @AfterEach void logout() { user.close(); }

    private CrewMemory.Bundle execute() {
        return memory.execute("org",scope.revision(),"device",1L,"run1",goal,()->{},s->{});
    }

    @Test void onlyFillingGetsBoundedEvidenceAndLearningRequiresAllCurrentProofsAndSuccessfulDelivery() {
        var ids=new HashSet<String>();
        when(browser.visit(eq("org"),any(),any(),eq(goal),any(),any(),any(),any(),any(),any()))
                .thenAnswer(call->{
                    String url=call.getArgument(1);
                    assertThat(ids.add(call.getArgument(2))).isTrue();
                    CrewDesktop.Consent consent=call.getArgument(5);
                    assertThat(consent.deviceId()).isEqualTo("device");
                    assertThat(consent.url()).isEqualTo(url);
                    WebObjective objective=call.getArgument(8);
                    BrowserJourney.Guide guide=call.getArgument(9);
                    if (url.equals(read.url())) {
                        assertThat(guide.facts).isBlank();
                        assertThat(objective.permissions()).doesNotContain("fill","submit");
                        return new WeTaskBrowserReader.Page("报销额 1100 https://other.example.org/", "browser:1");
                    }
                    assertThat(url).isEqualTo(fill.url());
                    assertThat(guide.facts).contains("1100").doesNotContain("example.org");
                    assertThat(objective.permissions()).contains("fill").doesNotContain("submit");
                    return new WeTaskBrowserReader.Page("已填写", "browser:2");
                });
        var result=execute();
        assertThat(result.fields()).hasSize(2);
        assertThat(ids).hasSize(2);
        assertThat(memory.encode(result.manifest())).doesNotContain("1100","org/","月报","报销","填写",goal);
        verify(systems,never()).learn(any(),any(),any(),any(),any());
        memory.verify("org",scope.revision(),"device",1L,goal,result.manifest(),true);
        verify(systems).learn(eq("org"),eq(scope),any(),any(),eq(List.of(new Route("a",List.of()),new Route("b",List.of()))));
        doThrow(TeamDirectory.denied()).when(browser).requireProof("org",read.url(),"browser:1");
        assertThatThrownBy(()->memory.verify("org",scope.revision(),"device",1L,goal,result.manifest(),true))
                .isInstanceOf(AccessDeniedException.class);
        verify(systems,times(1)).learn(any(),any(),any(),any(),any());
    }

    @Test void revocationBetweenSitesStopsBeforeTheSecondBrowserVisitAndLeavesNoSkill() {
        when(browser.visit(any(),any(),any(),any(),any(),any(),any(),any(),any(),any())).thenAnswer(call->{
            doThrow(TeamDirectory.denied()).when(systems).verify("org",scope);
            return new WeTaskBrowserReader.Page("审批记录", "browser:1");
        });
        assertThatThrownBy(this::execute).isInstanceOf(AccessDeniedException.class);
        verify(browser,times(1)).visit(any(),any(),any(),any(),any(),any(),any(),any(),any(),any());
        verify(systems,never()).learn(any(),any(),any(),any(),any());
    }
}
