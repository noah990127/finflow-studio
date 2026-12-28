package com.finflow.studio.assistant;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.web.util.HtmlUtils;

/** Offline reports with no remote assets, scripts or model-generated markup. */
final class ProjectReport {
    private ProjectReport(){}
    static final String LOAD="project.workload", RISK="project.risk_report";
    static boolean supports(String tool) {return LOAD.equals(tool)||RISK.equals(tool);}
    static String esc(Object text){return HtmlUtils.htmlEscape(Objects.toString(text,""));}
    static String stat(Object value,String label,String tone){
        return "<div><strong class='"+tone+"'>"+esc(value)+"</strong><span>"+esc(label)+"</span></div>";
    }
    static String head(ProjectTasks data,String type) {
        return "<main class='ux-surface'><style>"+Styles.CSS+"</style><header><div><b>"+esc(data.project())+"</b>　/　"+type+
            "</div><time>"+(data.period().isBlank()?"":esc(data.period())+" · ")+"截至 "+data.asOf()+"</time></header>";
    }
    static Map<String,Object> document(String title,String html){
        String content=html+"</main>";
        if(content.getBytes(StandardCharsets.UTF_8).length>1_850_000)
            throw new IllegalArgumentException("报告过大，请按项目或周期拆分任务");
        return Map.of("type","html","title",title,"version",1,"content",content);
    }
    private static class Styles {
        static final String CSS;
        static {
            try(var in=ProjectReport.class.getResourceAsStream("/project-reports.css")){
                CSS=new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
            }catch(java.io.IOException e){throw new ExceptionInInitializerError(e);}
        }
    }
}
