package com.finflow.studio.teamops;

import com.finflow.studio.assistant.BrowserGoalPlanner;
import com.finflow.studio.assistant.WebObjective;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.teamops.CrewSystems.*;
import org.junit.jupiter.api.*;

import java.time.Instant;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CrewRoutingTest {
    static final List<String> READ=List.of(WebObjective.GOAL);
    static final List<String> ALL=List.of(WebObjective.GOAL,"BROWSER_DOWNLOAD","BROWSER_FORM","BROWSER_UPLOAD","BROWSER_SUBMIT");
    private static final String REV="b".repeat(64);
    private final BrowserGoalPlanner planner=mock(BrowserGoalPlanner.class);
    private final CrewNativeSources nativeSources=mock(CrewNativeSources.class);
    private final CrewRouting routing=new CrewRouting(planner,nativeSources);
    private ActorContext.Scope user;

    @BeforeEach void login() { user=ActorContext.bind("analyst"); }
    @AfterEach void logout() { user.close(); }

    private static Site site(String id,List<String> tools) {
        return new Site(id,1,id.equals("a")?"甲系统":"乙系统",id.equals("a")?"交付明细":"项目预算",
                "WEB","https://"+id+".example.org/",tools,true);
    }
    static Scope scope(Site... sites) { return new Scope(REV,"device",1,List.of(sites),List.of()); }
    private CrewRouting.Plan plan(Scope scope,String goal) {
        return routing.plan("org",scope,goal,()->{},Set.of());
    }

    @Test void explicitWriteTargetIsNotRedirectedToTheOnlyPermittedButWrongWebsite() {
        var both=scope(site("a",ALL),site("b",READ));
        for (String request:List.of("查询甲系统，再到乙系统填写表单","查甲系统，再到丙系统填表","查甲系统后，在乙系统上传两份文件",
                "从乙系统下载明细，给甲系统填写", "查甲系统，在乙系统提交表单")) {
            assertThatThrownBy(()->plan(both,request)).isInstanceOf(CrewDesktop.GoalFailure.class);
        }
        var stale=new Scope(REV,"device",1,List.of(site("a",ALL)),List.of(),List.of(site("b",READ)));
        assertThatThrownBy(()->plan(stale,"在乙系统填写")).isInstanceOf(CrewDesktop.GoalFailure.class);
        verifyNoInteractions(planner);
    }

    @Test void readDownloadAndWritePermissionsArePartitionedBeforeOpeningAnyTab() {
        var both=scope(site("b",ALL),site("a",ALL));
        var plan=plan(both,"从甲系统下载两份明细，再到乙系统填写表单，上传两份附件并提交。");
        assertThat(plan.legs()).extracting(l->l.site().id()).containsExactly("a","b");
        var first=plan.legs().getFirst().objective();
        assertThat(first.permissions()).contains("download").doesNotContain("upload","fill","submit");
        assertThat(first.downloadLimit()).isEqualTo(2);
        var second=plan.legs().getLast().objective();
        assertThat(second.permissions()).contains("fill","submit","upload").doesNotContain("download");
        assertThat(second.uploadLimit()).isEqualTo(2);
        assertThatThrownBy(()->plan(both,"核对甲系统和乙系统，填写表单")).isInstanceOf(CrewDesktop.GoalFailure.class);
        assertThat(plan(both,"核对交付明细和项目预算，不要下载、填表或提交").legs())
                .allSatisfy(l->assertThat(l.objective().permissions()).doesNotContain("submit","fill","download","upload"));
        verifyNoInteractions(planner);
    }

    @Test void implicitModelRecommendationsAreBoundToLiveSystemsAndDatesReuseOnlyAnOpaqueHint() {
        var scope=scope(site("a",READ),site("b",READ));
        when(planner.route(eq("org"),argThat(m->!m.toString().contains("example.org")),eq(2),any())).thenReturn(List.of(2,1));
        String goal="核对2026年12月28日实际支出和出货量";
        var cold=plan(scope,goal);
        assertThat(cold.legs()).extracting(l->l.site().id()).containsExactly("b","a");
        String path="click:"+"f".repeat(64);
        var saved=new Learned("s","核对",cold.signature(),List.of(new Route("b",List.of(path)),new Route("a",List.of())),1,Instant.now());
        var warm=plan(new Scope(REV,"device",1,scope.systems(),List.of(saved)),goal.replace("28日","29日"));
        assertThat(warm.signature()).isEqualTo(cold.signature()).matches("[a-f0-9]{64}");
        assertThat(warm.legs().getFirst().hint()).containsExactly(path);
        verify(planner,times(1)).route(any(),any(),anyInt(),any());
        assertThat(CrewRouting.signature("org",goal+"，不要查甲系统")).isNotEqualTo(cold.signature());
        try (var other=ActorContext.bind("other")) {
            assertThat(CrewRouting.signature("org",goal)).isNotEqualTo(cold.signature());
        }
    }

    @Test void foreignLinksExcludedSystemsAndLookupWithoutEvidenceDoNotFallBackToOtherSites() {
        var both=scope(site("a",ALL),site("b",READ));
        assertThatThrownBy(()->plan(both,"打开 https://a.example.org/secret")).isInstanceOf(CrewDesktop.GoalFailure.class);
        assertThat(plan(both,"仅用以下资料写总结").legs()).isEmpty();
        assertThat(plan(both,"不要查甲系统，查询乙系统").legs()).singleElement().satisfies(l->assertThat(l.site().id()).isEqualTo("b"));
        verifyNoInteractions(planner);
        when(planner.route(any(),any(),anyInt(),any())).thenReturn(List.of());
        assertThatThrownBy(()->plan(both,"查询最新库存")).isInstanceOf(CrewDesktop.GoalFailure.class);
        assertThat(plan(both,"写一份迎新致辞").legs()).isEmpty();
    }

    @Test void duplicateSourceNeverReopensPrivateInboxWhenSeparateMaterialAlreadyAvailable() {
        var inbox=new Site("todo",1,"我的工单","跨项目待办","WETASK","",List.of("WETASK"),true);
        String goal="查看我的待办";
        when(nativeSources.applicable("WETASK",goal)).thenReturn(true);
        assertThat(plan(scope(inbox),goal).legs()).singleElement().satisfies(l->assertThat(l.objective()).isNull());
        assertThat(routing.plan("org",scope(inbox),goal,()->{},Set.of("WETASK")).legs()).isEmpty();
        verifyNoInteractions(planner);
    }

    @Test void catalogDigestNeverAuthorizesAnUnpinnedOrMixedLegacyGrant() {
        assertThatThrownBy(()->new CrewDesktop.Consent("org",REV,List.of(WebObjective.MEMORY),true)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->new CrewDesktop.Consent("org",REV,List.of(WebObjective.MEMORY,WebObjective.GOAL),true,"dev",1L))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->new CrewDesktop.Consent("org","https://a.example.org/",List.of(WebObjective.MEMORY),true,"dev",1L))
                .isInstanceOf(RuntimeException.class);
    }
}
