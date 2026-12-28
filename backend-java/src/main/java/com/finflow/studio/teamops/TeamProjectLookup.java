package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.text.Normalizer;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TaskRules.clean;

/** A project directory is neither the task list nor the tenant's list of possible binding targets. */
@Service
class TeamProjectLookup {
    record Item(String id,String name,boolean connected) {}
    record Result(List<Item> items,boolean personalLookup) {}
    private final JdbcTemplate db;
    private final EnterprisePolicy policy;

    TeamProjectLookup(JdbcTemplate db,EnterprisePolicy policy) {
        this.db=db;
        this.policy=policy;
    }

    static String normalize(String input) {
        return Normalizer.normalize(input,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\p{Z}]+","").replaceAll("we[-_]?tasks?","wetask");
    }

    boolean linkedTasks(String tenant,String q) {
        return policy.enabled(tenant,"wetask") && external(q)
                && q.replace("wetask","").matches(".*(任务|工单|待办|tasks?|issues?).*")
                && !q.matches(".*(他人|别人|同事|工号|他的|她的|发送|提交|修改|删除|取消|创建|新建|分配|编辑|更新|写入|不要|别查|同步|发布|导出|转发|生成|create|delete|update).*");
    }

    static boolean external(String text) { return normalize(text).contains("wetask"); }

    static boolean listing(String q) {
        return q.matches(".*(项目|projects?|空间|参与|加入|负责).*") &&
                !q.matches(".*(任务|工单|待办|汇报|进展|进度|完成率|周报|风险|逾期|会议|阻塞|决策|目标|成员名单|负责人是谁|谁负责|延期).*") &&
                !q.matches(".*(创建|新建|删除|发布|移除|修改|取消|解绑|解散|(?:请|帮我|给我|把|将).*(?:绑定到|关联到)|帮我绑定|帮我关联|不要|不用|不查|别查|别列|无需|如何|怎么|生成|导出|分享|发送|汇总|总结|设计|实现|开发|代码|create|delete|update|donot|don't).*");
    }

    static boolean localListing(String q) {
        return q.matches("(?:请|麻烦)?(?:帮我|给我)?(?:查看|看看|查一下|查查|看一下|列出|显示|查询|找出)?(?:我|本人|团队|当前团队|我们团队)?(?:能看到|能访问|参与|参加|加入|负责|管理|在做|可见)?(?:了|的)?(?:有|还有)?(?:哪些|什么|几个|多少)?(?:个)?项目(?:列表|清单|有哪些|有几个|有多少个|都有哪些)?[呢吗?。!]*");
    }

    TaskModels.Brief read(TeamDirectory.Scope scope,String raw,String unitId,String projectId,String owner,boolean mine) {
        String q=normalize(raw), tenant=scope.tenant(), actor=scope.actor();
        String project=clean(projectId),unit=clean(unitId);
        boolean external=external(q);
        boolean enabled=policy.enabled(tenant,"wetask");
        boolean linked=q.matches(".*(关联|绑定|对接|连接|同步到|linked).*");
        boolean unlinked=q.matches(".*(未绑定|未关联|没有绑定|没绑定|未连接|未对接|没关联).*");
        boolean localOnly=linked || !unit.isEmpty() || !project.isEmpty();
        if (!clean(owner).isEmpty() || q.matches(".*(别人|其他人|同事|他们|她们|他的|她的|他人|工号).*"))
            return guide("只能查本人有权访问的项目。请清除人员筛选后重试。");
        if (!project.isEmpty() && !scope.inProject(project) || !unit.isEmpty() && !scope.knownUnits().contains(unit))
            throw TeamDirectory.denied();
        if (external && !listing(q)) {
            if (policy.workspace(tenant) && q.contains("项目"))
                return guide("打开「项目」可以从 WeTask 接入已有项目或新建。编辑前请确认目标项目，删除前须先归档。");
            if (q.matches(".*(绑定|关联|对接|连接).*"))
                return guide("要连接 WeTask，请打开「项目」中的「项目连接」。查询现有连接可以问“哪些项目已绑定 WeTask”。");
            return guide("你想查 WeTask 的个人项目，还是当前团队已绑定的项目？我还不能从这里直接查询或修改 WeTask 工单。");
        }
        if (external && !enabled) return guide("当前团队还未启用 WeTask。请管理员开通企业连接，或问“我有哪些项目”查看工作台项目。");
        boolean personal=(!external && mine) || ((!external || linked) && q.matches(".*(我有|我的|我参与|我加入|我负责|我参加|本人|我在做).*"));
        boolean owned=(!external || linked) && q.contains("负责");
        var approved=enabled ? policy.wetaskProjects(tenant) : Map.<String,String>of();
        // One query regardless of project count. Never return another project's key, roster or candidate list.
        var items=db.query("""
                select p.id,p.name,p.unit_id,p.owner,m.username,b.project_key,b.remote_version,b.removed from team_project p
                left join team_project_member m on m.tenant_id=p.tenant_id and m.project_id=p.id and m.username=?
                left join team_wetask_binding b on b.tenant_id=p.tenant_id and b.project_id=p.id
                where p.tenant_id=? order by p.name,p.id
                """,(r,i)->{
            String id=r.getString(1),key=r.getString(6);
            if (!scope.inProject(id) || !project.isEmpty() && !project.equals(id)
                    || !unit.isEmpty() && !unit.equals(r.getString(3))) return null;
            if ((owned || personal && r.getString(5)==null) && !actor.equals(r.getString(4))) return null;
            boolean connected=enabled && (r.getObject(7)==null
                    ? policy.fixedProject(tenant,id) || key!=null && approved.containsKey(key)
                    : policy.workspace(tenant) && !r.getBoolean(8) && key!=null &&
                        (policy.fixedProject(tenant,id) ? key.equals(policy.projectKey(tenant,id)) : !policy.reserved(tenant,key)));
            if (external && connected==unlinked) return null;
            return new Item(id,r.getString(2),connected);
        },actor,tenant).stream().filter(Objects::nonNull).toList();
        String prefix=owned ? "我负责且" : personal ? "我参与且" : "当前范围";
        String label=external ? prefix+(unlinked ? "未绑定 WeTask 的团队项目" : "已绑定 WeTask 的团队项目")
                : owned ? "我负责的项目" : personal ? "我参与的工作台项目" : "我可见的工作台项目";
        var summary=new StringBuilder(label+" "+items.size()+" 个。");
        items.stream().limit(6).forEach(p->summary.append("\n· ").append(p.name()));
        if (items.size()>6) summary.append("\n另有 ").append(items.size()-6).append(" 个项目。");
        boolean live=external && !localOnly;
        return new TaskModels.Brief(summary.toString(),Instant.now(),external?"WETASK_PROJECTS":"PROJECTS",List.of(),
                live ? "个人 WeTask 项目仅本人可见，团队项目按当前权限统计" : "仅统计当前团队内有权查看的工作台项目",
                unit,project,"",null,new Result(items,live));
    }

    private static TaskModels.Brief guide(String message) {
        return new TaskModels.Brief(message,Instant.now(),"PROJECT_GUIDE",List.of(),"未执行写入操作","","","");
    }
}
