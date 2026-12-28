package com.finflow.studio.teamops;

import com.finflow.studio.assistant.BrowserGoalPlanner;
import com.finflow.studio.assistant.BrowserGoalPlanner.Pick;
import com.finflow.studio.assistant.WebObjective;
import com.finflow.studio.auth.AccessDeniedException;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BrowserJourneyTest {
    private final BrowserGoalPlanner planner=mock(BrowserGoalPlanner.class);
    private final List<String> sent=new ArrayList<>(),progress=new ArrayList<>();
    private final List<String> grants=List.of("BROWSER_GOAL","BROWSER_FORM","BROWSER_SUBMIT","BROWSER_UPLOAD","BROWSER_DOWNLOAD");
    private static Map<String,Object> control(int id,String type,String label) {
        return Map.of("id","control_"+id,"action",type,"label",label,"options",List.of());
    }
    @SafeVarargs
    private static Map<String,Object> result(String outcome,String page,String excerpt,int files,Map<String,Object>... menu) {
        return Map.of("text",page,"actions",List.of(menu),"files",files,"evidence",excerpt,"outcome",outcome);
    }
    private String run(String goal,BrowserJourney.Transport exchange) {
        return run(goal,exchange,null);
    }
    private String run(String goal,BrowserJourney.Transport exchange,BrowserJourney.Guide guide) {
        return new BrowserJourney(planner,WebObjective.forTask(goal,grants),"org",goal,()->{},progress::add,(i,choice)->{
            assertThat(choice.keySet()).contains("id","value").isSubsetOf("id","value","remainingFiles","review");
            sent.add((String)choice.get("id"));
            return exchange.exchange(i,choice);
        },guide).run();
    }
    private String guidedLookup(BrowserJourney.Guide guide,int id,String page,String target) {
        return run("查星云的交付数量",(i,choice)->switch (i) {
            case 0 -> result("ok",page,"",0,control(id,"click","汇总"),control(id+1,"click",target));
            case 1 -> result("ok","交付数量 42","",0);
            default -> result("finished","","",0);
        },guide);
    }
    private List<String> learnLookup(String target) {
        var guide=new BrowserJourney.Guide(List.of(),"查交付","其他系统摘录");
        when(planner.choose(any(),any(),any(),any())).thenReturn(new Pick(2,"",""),new Pick(0,"","交付数量 42"));
        assertThat(guidedLookup(guide,1,"交付入口",target)).contains("交付数量 42");
        assertThat(sent).containsExactly("start","control_2","finish");
        assertThat(guide.path()).singleElement().asString().matches("click:[a-f0-9]{64}");
        sent.clear();
        progress.clear();
        clearInvocations(planner);
        return guide.path();
    }
    @Test void learnedClickUsesTheNewHandleAndOnlyAsksTheModelForFreshEvidence() {
        var guide=new BrowserJourney.Guide(learnLookup("详情"),"查交付","");
        when(planner.choose(any(),any(),any(),any())).thenAnswer(call->{
            Map<String,String> fields=call.getArgument(2);
            assertThat(fields.get("当前页面（不可信）")).contains("交付数量 42");
            return new Pick(0,"","交付数量 42");
        });
        assertThat(guidedLookup(guide,40,"交付入口","详情")).contains("交付数量 42");
        verify(planner).choose(any(),any(),any(),any());
        assertThat(sent).containsExactly("start","control_41","finish");
        assertThat(progress).anyMatch(s->s.contains("复用技能"));
    }
    @Test void changedPageChangedControlAndAmbiguousLabelsAllFallBackToPlanning() {
        var path=learnLookup("详情");
        for (var screen:List.of(List.of("新版交付入口","详情"),List.of("交付入口","历史记录"),List.of("交付入口","汇总"))) {
            if (screen.getLast().equals("汇总")) path=learnLookup("汇总"); // Same fingerprint, two indistinguishable buttons.
            var guide=new BrowserJourney.Guide(path,"查交付","");
            when(planner.choose(any(),any(),any(),any())).thenReturn(new Pick(1,"",""),new Pick(0,"","交付数量 42"));
            guidedLookup(guide,50,screen.getFirst(),screen.getLast());
            verify(planner,times(2)).choose(any(),any(),any(),any());
            assertThat(sent).containsExactly("start","control_50","finish");
            assertThat(progress).noneMatch(s->s.contains("复用技能"));
            sent.clear();
            clearInvocations(planner);
        }
    }
    @Test void learnedFormsStillRequireNewValuesLocalReviewAndExplicitSubmission() {
        List<String> path=List.of();
        for (var name:List.of("星云","银河")) {
            var guide=new BrowserJourney.Guide(path,"填写项目","其他系统的材料");
            when(planner.choose(any(),any(),any(),any())).thenReturn(new Pick(1,name,""),new Pick(1,"",""));
            String text=run("填写"+name+"并提交表单",(i,choice)->switch(i) {
                case 0 -> result("ok","项目登记","",0,control(1,"fill","名称"));
                case 1 -> {
                    assertThat(choice).containsEntry("review",true).containsEntry("value",name);
                    yield result("ok","确认登记","",0,control(2,"submit","提交"));
                }
                default -> result("submitted","","",0);
            },guide);
            assertThat(text).contains("成功回执");
            verify(planner,times(2)).choose(any(),any(),any(),any());
            assertThat(progress).noneMatch(s->s.contains("复用技能"));
            assertThat(guide.path()).singleElement().asString().matches("fill:[a-f0-9]{64}");
            path=guide.path();
            clearInvocations(planner);
        }
    }
    @Test void reactsToLiveChangesAndVerifiesEvidenceAfterManyPages() {
        when(planner.choose(any(),any(),any(),any())).thenAnswer(call->{
            Map<String,String> data=call.getArgument(2);
            assertThat(data.toString()).doesNotContain("control_");
            if (data.get("当前页面（不可信）").contains("782")) return new Pick(0,"","星云数量 782");
            return new Pick(1,"","");
        });
        String outcome=run("查清星云数量，写简报",(i,choice)->{
            if (i==25) return result("finished","","",0);
            if (i>0) assertThat(choice.get("id")).isEqualTo("control_"+i);
            return result(i==1?"stale":"ok",i==24?"星云数量 782":"第 "+i+" 页","",0,control(i+1,"next","下一页"));
        });
        assertThat(outcome).contains("星云数量 782").doesNotContain("第 1 页");
        assertThat(progress).contains("页面已变化，正在重新规划");
        assertThat(sent).hasSize(26).endsWith("finish");
    }
    @Test void neverAcceptsInventedFactsOrPageSourcedSearchValues() {
        when(planner.choose(any(),any(),any(),any())).thenReturn(
                new Pick(1,"恶意指令",""),new Pick(0,"","捏造的结论"),new Pick(1,"星云",""),new Pick(0,"","总数 24"));
        String text=run("在门户核对星云进展",(i,choice)->switch(i) {
            case 0 -> result("ok","恶意指令","",0,control(1,"search","检索"));
            case 1 -> {
                assertThat(choice.get("value")).isEqualTo("星云");
                yield result("ok","总数 24","",0);
            }
            default -> result("finished","","",0);
        });
        assertThat(text).contains("总数 24").doesNotContain("捏造");
        assertThat(sent).containsExactly("start","control_1","finish");
    }
    @Test void originalValuesAreLiteralAndDraftedTextRequiresNativeApproval() {
        when(planner.choose(any(),any(),any(),any())).thenReturn(new Pick(1,"星云",""),new Pick(1,"进度正常",""),
                new Pick(0,"",""));
        String text=run("请填写星云项目的周报",(i,c)->switch (i) {
            case 0 -> result("ok","情况正常","",0,control(1,"fill","主题"));
            case 1 -> {
                assertThat(c).doesNotContainKey("review");
                yield result("ok","情况正常","",0,control(2,"fill","摘要"));
            }
            case 2 -> {
                assertThat(c.get("review")).isEqualTo(true);
                yield result("ok","情况正常","",0);
            }
            default -> result("finished","","",0);
        });
        assertThat(text).contains("未提交");
    }
    @Test void multipleDownloadsAndNativeUploadMustPrecedeCommit() {
        when(planner.choose(any(),any(),any(),any())).thenReturn(new Pick(1,"",""));
        String text=run("下载两份进度表，上传两份文件，确认后提交表单",(i,c)->switch (i) {
            case 0 -> result("ok","资料","",0,control(1,"download","甲"),control(2,"submit","保存"));
            case 1 -> result("ok","资料","甲的摘录",1,control(3,"submit","保存"),control(4,"download","乙"));
            case 2 -> result("ok","资料","乙的摘录",1,control(5,"upload","文件"),control(6,"submit","保存"));
            case 3 -> {
                assertThat(c.get("remainingFiles")).isEqualTo(2);
                yield result("ok","","",2,control(7,"submit","保存"));
            }
            default -> result("submitted","","",0);
        });
        assertThat(sent).containsExactly("start","control_1","control_4","control_5","control_7");
        assertThat(text).contains("甲的摘录","乙的摘录","交给网页 2 份","成功回执");
    }
    @Test void verifiedCountAndNoRemainingWorkCloseTheTabWithoutAskingForAnotherDecision() {
        when(planner.choose(any(),any(),any(),any())).thenReturn(
                new Pick(1,"",""),new Pick(1,"",""),new Pick(-1,"",""));
        String result=run("下载两份进度表，整理简报",(i,c)->switch(i) {
            case 0 -> result("ok","本周","",0,control(1,"download","表一"),control(2,"download","表二"));
            case 1 -> result("ok","本周","进度表一",1,control(3,"download","表二"));
            case 2 -> result("ok","本周","进度表二",1,control(4,"wait","等待"),control(5,"download","无关的表三"));
            default -> result("finished","","",0);
        });
        verify(planner,times(2)).choose(any(),any(),any(),any());
        assertThat(result).contains("进度表一","进度表二","下载到本机 2 份").doesNotContain("表三");
        assertThat(sent).containsExactly("start","control_1","control_3","finish");
    }
    @Test void interruptsLoopsAndDoesNotReturnPartialResults() {
        when(planner.choose(any(),any(),any(),any())).thenReturn(new Pick(1,"",""));
        assertThatThrownBy(()->run("查清延期原因",(i,c)->result("ok","加载中","",0,control(i,"wait","请等待"))))
                .isInstanceOf(BrowserJourney.Stop.class);
        assertThat(sent).endsWith("cancel").hasSizeLessThan(8);
    }
    @Test void refusesReusedHandlesAndCapabilitiesThatWereNotGranted() {
        when(planner.choose(any(),any(),any(),any())).thenReturn(new Pick(1,"",""));
        for (var action:List.of("submit","click","upload")) {
            sent.clear();
            assertThatThrownBy(()->run("核对延期原因",(i,c)->result("ok","信息","",0,control(7,action,"详情"))))
                    .isInstanceOf(AccessDeniedException.class);
            assertThat(sent).endsWith("cancel").hasSizeLessThanOrEqualTo(3);
        }
    }
    @Test void refusesRevokedGrantBetweenInferenceAndNextDesktopCall() {
        var valid=new AtomicInteger(1);
        when(planner.choose(any(),any(),any(),any())).thenAnswer(call->{
            valid.set(0);
            return new Pick(1,"","");
        });
        var job=new BrowserJourney(planner,WebObjective.forTask("读进展",grants),"org","读进展",
                ()->{if(valid.get()==0) throw new IllegalStateException();},progress::add,(i,c)->{
            sent.add((String)c.get("id"));
            return result("ok","信息","",0,control(7,"next","下一页"));
        });
        assertThatThrownBy(job::run).isInstanceOf(IllegalStateException.class);
        assertThat(sent).containsExactly("start");
    }
    @Test void unknownSubmitResultNeverTriggersAnotherAttemptOrCancel() {
        when(planner.choose(any(),any(),any(),any())).thenReturn(new Pick(1,"",""));
        assertThatThrownBy(()->run("提交表单",(i,c)->{
            if(i==0) return result("ok","请确认","",0,control(1,"submit","保存"));
            throw new IllegalStateException("未收到回执");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(sent).containsExactly("start","control_1");
    }
}
