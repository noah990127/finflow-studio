package com.finflow.studio.assistant;

import com.finflow.studio.assistant.CrewArtifacts.Batch;
import com.finflow.studio.assistant.CrewArtifacts.Input;
import com.finflow.studio.assistant.CrewArtifacts.Source;
import com.finflow.studio.teamops.TeamCrewTasks.Target;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class CrewMaterialsTest {
    private final Source a=new Source("a",1), b=new Source("b",2);

    @Test void largeIntakeResumesByFileAndNeverUsesAPartialSnapshotAsComplete() {
        var refs=java.util.stream.IntStream.range(0,50).mapToObj(i->new Source("file-"+i,i+1)).toList();
        var partial=new Batch(refs,List.of(new Input("one",1,"hash","partial")),"");
        assertThatThrownBy(()->partial.addInputs(new LinkedHashMap<>())).isInstanceOf(IllegalStateException.class);
        var mapper=new JsonMapper();
        assertThat(mapper.readValue(mapper.writeValueAsString(partial),Batch.class)).isEqualTo(partial);
        var all=refs.stream().map(r->new Input("private",r.version(),"hash","fact "+r.version())).toList();
        var fields=new LinkedHashMap<String,String>();
        new Batch(refs,all,"").addInputs(fields);
        assertThat(fields).hasSize(50).containsEntry("资料 50 · 第 50 版","fact 50");
        var excess=new java.util.ArrayList<>(refs);
        excess.add(new Source("another",1));
        assertThatThrownBy(()->new Batch(excess,List.of(),"")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void summariesCoverTheLastPieceAndRejectUnboundedOrEmptyEvidence() {
        var seen=new StringBuilder();
        String original="甲".repeat(9999)+"📎"+"乙".repeat(12600)+"结论";
        String output=DailyEvidence.fit(original,480,(text,max)->{
            seen.append(text);
            assertThat(Character.isLowSurrogate(text.charAt(0))).isFalse();
            return text.endsWith("结论")?"结论":"前文";
        });
        assertThat(seen.toString()).isEqualTo(original);
        assertThat(output).contains("分段摘要","结论").hasSizeLessThanOrEqualTo(480);
        assertThatThrownBy(()->DailyEvidence.fit(original,480,(s,n)->"")).isInstanceOf(DailyEvidence.Invalid.class);
        assertThatThrownBy(()->DailyEvidence.fit(original,480,(s,n)->s)).isInstanceOf(DailyEvidence.Invalid.class);
    }

    @Test void preserveCoverageWhenLongSourceHitsModelLimit() {
        var attempts=new java.util.ArrayList<Integer>();
        var text="以下为已解析的文本片段，相邻片段可能有重叠。\n解析提示　工作表仅读取前 100 行\n\n"+"甲".repeat(1400);
        var digest=DailyEvidence.fit(text,480,(input,size)->{
            attempts.add(size);
            if(attempts.size()==1) throw new com.finflow.studio.worker.WorkerClient.OutputLimit();
            return "模型未提及任何解析提示";
        });
        assertThat(digest).contains("工作表仅读取前 100 行","模型未提及").hasSizeLessThanOrEqualTo(480);
        assertThat(attempts).hasSize(2);
        assertThat(attempts.getLast()).isLessThan(attempts.getFirst());
        assertThatThrownBy(()->DailyEvidence.fit(text,480,(input,size)->{
            throw new com.finflow.studio.worker.WorkerClient.OutputLimit();
        })).isInstanceOf(com.finflow.studio.worker.WorkerClient.OutputLimit.class);
    }

    @Test void explicitVersionedRequestOrLegacySingleFileNeverBoth() {
        var json=new JsonMapper();
        assertThat(json.writeValueAsString(new CrewJobs.Request(a,null))).doesNotContain("sources","report");
        var target=new Target("team","task",1,"SUBMIT");
        assertThatThrownBy(()->new CrewJobs.Request(null,target,null,List.of(a,b)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new CrewJobs.Request(a,null,null,List.of(a,b)))
                .isInstanceOf(IllegalArgumentException.class);
        for (var refs : List.of(List.of(a),List.of(a,b,b),List.of(a,new Source("a",2)),
                List.of(a,new Source("",1)),List.of(a,new Source("b",0)),List.of(a,b,a,b,a)))
            assertThatThrownBy(()->new CrewJobs.Request(null,null,null,refs))
                    .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void typedColumnComparisonPreservesPositionsAndExcludesMixedColumns() throws IOException {
        var one=CrewTable.stats("金额,公式,甲\n9.54,=3,5\n0.46,2,3",',');
        var two=CrewTable.stats("金额\t公式\n10.25\t5",'\t');
        var three=CrewTable.stats("金额,乙\n8.30,7",',');
        assertThat(CrewTable.compare(List.of(one.totals(),Map.of(),two.totals(),three.totals())))
                .contains("资料 3 合计 10.25 减资料 1 合计 10.00，差额 0.25","资料 4 合计 8.30 减资料 1 合计 10.00，差额 -1.70")
                .doesNotContain("公式","甲","乙","资料 2");
    }

    @Test void onlyNumberedEvidenceReachesEveryRoleAndTheReceiptSurvivesResume() {
        var refs=List.of(a,b);
        var batch=new Batch(refs,List.of(new Input("private.csv",1,"checksum-A","版本一事实"),
                new Input("sensitive.txt",2,"checksum-B","版本二事实")),"差额 12");
        var work=CrewJobs.Work.requested(new CrewJobs.Request(null,null,null,refs)).withBatch(batch)
                .prepared(null,"context","").step("完成","已核对");
        var json=new JsonMapper();
        var decoded=json.readValue(json.writeValueAsString(work),CrewJobs.Work.class);
        assertThat(decoded.batch()).isEqualTo(batch);
        var fields=new LinkedHashMap<String,String>();
        decoded.batch().addInputs(fields);
        assertThat(fields).containsEntry("资料 1 · 第 1 版","版本一事实")
                .containsEntry("资料 2 · 第 2 版","版本二事实").containsEntry("同名列核对结果","差额 12");
        assertThat(fields.toString()).doesNotContain("private.csv","sensitive.txt","checksum");
    }

    @Test void largeInputsFailWithoutTrimmingSourcesOrDifferences() {
        var x=new Input("a",1,"x","x".repeat(12000));
        var y=new Input("b",2,"y","y".repeat(12000));
        assertThat(new Batch(List.of(a,b),List.of(x,y),"").inputs()).hasSize(2);
        assertThatThrownBy(()->new Batch(List.of(a,b),List.of(x,y),"1"))
                .isInstanceOf(CrewArtifacts.MaterialLimit.class);
        assertThatThrownBy(()->new Batch(List.of(a,b),List.of(new Input("a",1,"x","A".repeat(12001)),
                new Input("b",2,"y","Y")),"")).isInstanceOf(CrewArtifacts.MaterialLimit.class);
    }
}
