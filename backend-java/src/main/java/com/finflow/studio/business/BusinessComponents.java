package com.finflow.studio.business;

import java.util.*;

/** Explicit v1 component contracts, consumed by both planner discovery and fixed execution. */
public final class BusinessComponents {
    private BusinessComponents(){}
    public record Component(String id,int version,String title,String effect,Set<String> parameters,Set<String> fixedParameters,String description){}
    public static final List<Component> ALL=List.of(
        c("catalog.read","读取资料分类","READ_ONLY","","","返回version、categories与rules。分类由当前项目定义，新项目只有UNFILED（未分类）。先读取现有分类，再补充登记，保留其他规则。"),
        c("catalog.configure","配置项目资料分类","WRITE_PROJECT","expectedVersion,categories,rules","categories,rules","categories=[{id,title}]按显示顺序传入，自定义id稳定不随改名变化，UNFILED保留。读取catalog.read后完整保留其他分类与rules。删除分类时将对应rules移至其他分类。分类仅属于当前项目，不预设业务场景。"),
        c("catalog.organize","登记业务资料","WRITE_PROJECT","expectedVersion,rules","rules","rules=[{resourceId或sessionId+stepId,groupKey,title,category:当前项目categories中的id,viewLabel,hidden}]。同一对象的视图用同一groupKey，不按文件名合并。只在建工序或调整资料组织时执行，普通重复运行沿用规则。技术中间产物hidden=true；版本冲突先重新读取。"),
        c("source.pull","从外部空间获取资料","WRITE_PROJECT","key,connectionKey","key,connectionKey","使用已授权的来源连接读取最多100条记录；只有ready=true才追加，成功落库后推进游标。"),
        c("external.read","读取外部记录","READ_ONLY","key,recordId","key","返回id、revision和values；通过明确记录ID定位，不按标题猜测。"),
        c("external.update","更新并核验外部记录","EXTERNAL_WRITE","key,recordId,expectedRevision,operationKey,changes","key","只可修改连接已授权字段，目标必须按预期版本更新。操作编号稳定；结果未知停止，改用external.verify，禁止换编号重提。"),
        c("external.verify","核验外部操作","READ_ONLY","key,operationId","key","从操作历史读取operationId；只读回核验，不重新提交操作。"),
        c("object.define","建立业务对象","WRITE_PROJECT","key,title,schema","key,title,schema","schema={fields:[{key,label,type:text|number|boolean|date,required}],views:[{id,title,type:table|tasks|heatmap,labelField,parentField,groupField,valueField}]}。字段定义固定，视图共用记录。"),
        c("object.read","读取当前业务状态","READ_ONLY","key","key","返回版本、字段、rows和证据；修改必须绑定返回的version。"),
        c("object.merge_file","按文件更新事项","WRITE_PROJECT","key","key","source绑定本轮资料，current绑定当前事项表，delta绑定已校验变更。由系统登记来源和提交版本。"),
        c("project.workload","人员任务热力图","READ_ONLY","data","","data={project,period,asOf,people:[{employeeId,name}],tasks:[{id,title,employeeId,status,stream}]}。也接受上游台账快照。按人统计未完成和并行推进的任务件数，待开始和阻塞单列。"),
        c("project.risk_report","项目风险报告","READ_ONLY","data","","data 同 project.workload，任务可补充 dueDate,priority,blocker,dependsOn,evidence。用已配置模型分析，输出风险矩阵、事实及应对措施。"),
        c("object.progress","进展简报","READ_ONLY","key,version","key","从已保存的事项表版本汇总变更、阻塞、人员工时。"),
        c("object.commit","更新业务对象","WRITE_PROJECT","key,expectedVersion,operationKey,consumerKey,changes,sourceRevisions","key,consumerKey","changes=[{id,values}]按ID合并，不删除未提及记录；sourceRevisions为本轮资料版本ID列表；版本冲突或已消费则停止。操作键需稳定且重试不变。"),
        c("object.view","展示业务对象","READ_ONLY","key,viewId,version","key,viewId","绑定指定对象版本生成table/tasks/heatmap视图；version必须来自本轮object.read/commit，切换不调用模型。"),
        c("source.define","建立来源记录","WRITE_PROJECT","key,title","key,title","用于持续采集和追溯来源，按稳定标识复用。普通项目文件沿用项目分类。"),
        c("source.append","追加资料修订","WRITE_PROJECT","key,record","key","record={itemKey,revision,title,content,sourceUrl,happenedAt:ISO时间}；同一身份与修订重复时去重，内容变化需要新修订。"),
        c("source.pending","读取未处理资料","READ_ONLY","key,objectKey,consumerKey","key,objectKey,consumerKey","返回items和revisionIds。每对象及消费范围独立去重。无新增时停止业务更新；多份修订需结合历史判断，不静默覆盖后续决定。")
    );
    private static Component c(String id,String title,String effect,String params,String fixed,String description){return new Component(id,1,title,effect,params.isEmpty()?Set.of():Set.of(params.split(",")),fixed.isEmpty()?Set.of():Set.of(fixed.split(",")),description);}
    public static Optional<Component> find(String id){return ALL.stream().filter(c->c.id().equals(id)).findFirst();}
    public static String prompt(){return "通用业务组件（固定工具version=1）："+ALL.stream().map(c->c.id()+"("+String.join(",",new TreeSet<>(c.parameters()))+"): "+c.description()+" 固定参数="+c.fixedParameters()).reduce("",(a,b)->a+"\n"+b);}
}
