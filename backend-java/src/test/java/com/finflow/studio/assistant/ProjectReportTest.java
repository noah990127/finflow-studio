package com.finflow.studio.assistant;

import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;

class ProjectReportTest {
    final ObjectMapper json=new ObjectMapper();
    final String data="""
        {"project":"采购","asOf":"2026-12-04","people":[{"employeeId":"01","name":"小杨","capacityHours":20},{"employeeId":"02","name":"小杨","capacityHours":0}],
        "tasks":[{"id":"T1","employeeId":"01","title":"<iframe>","status":"阻塞","hours":25,"dueDate":"2026-12-01"},
        {"id":"T2","employeeId":"02","title":"完工","status":"已完成","hours":6}]}
        """;
    final String answer="""
        {"risks":[{"taskId":"T1","likelihood":4,"impact":5,"reason":"依赖阻塞","event":"延期","action":"<script>"}],"gaps":""}
        """;
    ProjectTasks read(String text){return ProjectTasks.read(json.readTree(text));}
    @Test void workloadCountsBlockedButNotClosedAndSeparatesEmployees(){
        var html=WorkloadReport.render(read(data)).get("content").toString();
        assertThat(html).contains("&lt;iframe&gt;","0 件","1 件","01","02").doesNotContain("<iframe>","工时","125%","完工");
        assertThat(ProjectTasks.State.of("进行中","")).isEqualTo(ProjectTasks.State.DOING);
        assertThat(ProjectTasks.State.of("进行中","账号未开通")).isEqualTo(ProjectTasks.State.BLOCKED);
        assertThat(ProjectTasks.State.of("已取消","账号未开通")).isEqualTo(ProjectTasks.State.CLOSED);
        assertThat(ProjectTasks.State.of("待开始","")).isEqualTo(ProjectTasks.State.PENDING);
        assertThat(ProjectTasks.State.of("待确认","")).isEqualTo(ProjectTasks.State.OTHER);
    }
    @Test void rejectsAmbiguousData() {
        for(String value:List.of(data.replace("T2","T1"),data.replace("12-01","13-01"),
                data.replace("\"id\":\"T1\",\"employeeId\":\"01\"","\"id\":\"T1\",\"owner\":\"小杨\"")))
            assertThatThrownBy(()->read(value)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void riskChecksModelOutputBeforeRendering(){
        var attempts=new ArrayList<Map<String,Object>>();
        var report=ProjectRiskReport.render(read(data),json,req->{
            attempts.add(req);
            return attempts.size()==1?answer.replace("T1","T2"):answer;
        });
        assertThat(attempts).hasSize(2);
        assertThat(attempts.getFirst().toString()).contains("GAO-16-89G","Orange Book","jsonOutput=true").doesNotContain("小杨","employeeId","capacityHours");
        assertThat(report.get("content").toString()).contains("20 分","&lt;script&gt;","风险矩阵").doesNotContain("<script>");
        for(var invalid:List.of(answer.replace("T1","404"),answer.replace(":5",":6"),"{\"risks\":[]}"))
            assertThatThrownBy(()->ProjectRiskReport.render(read(data),json,r->invalid)).isInstanceOf(IllegalStateException.class);
    }
    @Test void snapshotAndEmptyDataAreSafe(){
        var rows=read("{\"rows\":[{\"id\":\"A\",\"title\":\"测试\",\"owner\":\"小陈\",\"status\":\"进行中\",\"hours\":2}]}");
        assertThat(WorkloadReport.render(rows).get("content").toString()).contains("小陈","1 件","并行中").doesNotContain("工时","容量");
        assertThat(ProjectRiskReport.render(read("{\"tasks\":[]}"),json,req->{throw new AssertionError();})
                .get("content").toString()).contains("未调用模型");
    }
}
