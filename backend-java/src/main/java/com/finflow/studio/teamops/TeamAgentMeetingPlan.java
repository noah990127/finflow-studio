package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.text.Normalizer;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;

import static com.finflow.studio.teamops.TeamAgentMeetings.*;
import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamDirectory.blank;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Resolve text only against this user's manageable projects, eligible devices, unexpired
 * desktop receipts and existing bindings. The browser never supplies a provider ID or a unit. */
@Service
class TeamAgentMeetingPlan {
    private final TeamDirectory directory;
    private final TeamDeviceQueue queue;
    private final TeamSeriesProof proof;
    private final TeamNoticePolicy clock;
    private final JdbcTemplate db;

    TeamAgentMeetingPlan(TeamDirectory directory,TeamDeviceQueue queue,TeamSeriesProof proof,
                         TeamNoticePolicy clock,JdbcTemplate db) {
        this.directory=directory;
        this.queue=queue;
        this.proof=proof;
        this.clock=clock;
        this.db=db;
    }

    static final class Plan {
        final TeamAgentMeetingIntent intent;
        String state="CHOOSE",message="",scope,device="",project="",selected="";
        LocalDate date;
        boolean model,assign,available;
        List<Option> devices=List.of(),projects=List.of();
        List<Candidate> choices=List.of();
        final List<String> summary=new ArrayList<>();
        TeamAgentBinding.Choice choice;

        Plan(TeamAgentMeetingIntent intent) { this.intent=intent; scope=intent.scope(); }
        Plan stop(String state,String message) { this.state=state; this.message=message; return this; }
        Plan ask(String message) { return stop("CHOOSE",message); }
        TeamAgentBinding.Choice choice() { return choice; }
        Card card(String id,String preview,Instant expires) {
            String feedback=intent.sendRequested() && state.equals("CHOOSE")
                    ? message+" 纪要外发需会后另行确认正文和接收对象。" : message;
            return new Card(state,feedback,intent.kind(),intent.title(),scope,date,device,project,selected,
                    devices,projects,choices,model,assign,available,preview,expires,List.copyOf(summary),id);
        }
    }
    private record Project(String id,String name,String unit,String team) {}
    private record Source(String id,String title,String label,boolean series,String job,
                          TeamDeviceBindings.Listed item,TeamDeviceBindings.Binding binding) {}

    private static String normalized(String s) {
        return Normalizer.normalize(blank(s),Normalizer.Form.NFKC).replaceAll("\\s+","").toLowerCase(Locale.ROOT);
    }
    private static <T> T match(List<T> list,Function<T,String> id,String requested,Function<T,String> name,String hint) {
        if (!blank(requested).isEmpty()) return list.stream().filter(o->id.apply(o).equals(requested)).findFirst().orElse(null);
        String wanted=normalized(hint);
        if (wanted.isEmpty()) return list.size()==1?list.getFirst():null;
        var exact=list.stream().filter(o->normalized(name.apply(o)).equals(wanted)).toList();
        if (exact.size()==1) return exact.getFirst();
        var subset=list.stream().filter(o->normalized(name.apply(o)).contains(wanted)).toList();
        return subset.size()==1?subset.getFirst():null;
    }

    private List<Project> projects(String tenant,TeamDirectory.Scope access,Prepare p) {
        String unit=blank(p.unitId()),project=blank(p.projectId());
        if (!project.isEmpty() && !project.equals("~") && !access.inProject(project)
                || !unit.isEmpty() && !unit.equals("~") && !access.knownUnits().contains(unit)) throw denied();
        return db.query("""
                select p.id,p.name,p.unit_id,u.name from team_project p
                left join team_unit u on u.tenant_id=p.tenant_id and u.id=p.unit_id
                where p.tenant_id=? and p.status='ACTIVE' order by p.name,p.id
                """,(r,n)->new Project(r.getString(1),r.getString(2),blank(r.getString(3)),blank(r.getString(4))),tenant)
                .stream().filter(row->access.manages(row.unit(),row.id()) && (project.isEmpty() || project.equals(row.id()))
                        && (unit.isEmpty() || unit.equals(row.unit()))).toList();
    }

    Plan resolve(String tenant,Owner owner,Prepare p,TeamAgentMeetingIntent intent,boolean offer) {
        var plan=new Plan(intent);
        var access=directory.scope(tenant);
        String kind=intent.kind();
        boolean enable=kind.equals("ENABLE") || kind.equals("BIND_ENABLE");
        boolean bind=kind.equals("BIND") || kind.equals("BIND_ENABLE");
        plan.date=p.date()!=null?p.date():intent.date()!=null?intent.date():LocalDate.now(clock.zone());
        if (plan.date.getYear()<1970 || plan.date.getYear()>9999) throw denied();
        plan.available=proof.enabled();
        plan.model=enable && (p.allowModel()!=null?p.allowModel():intent.allowModel());
        plan.assign=enable && (p.autoAssign()!=null?p.autoAssign():intent.autoAssign());
        if (!blank(p.scope()).isEmpty()) plan.scope=p.scope();
        if (!Set.of("","SERIES","OCCURRENCE").contains(plan.scope)
                || (enable || kind.equals("PAUSE")) && !"SERIES".equals(plan.scope)) throw denied();
        if (!blank(p.owner()).isEmpty() && !owner.actor().equals(p.owner()))
            return plan.stop("BLOCKED","只能管理本人的会议，请先清除其他负责人的筛选。");
        var projects=projects(tenant,access,p);
        if (projects.isEmpty()) return plan.stop("BLOCKED","当前范围没有你可管理的启用项目，请检查项目归属和筛选。");
        plan.projects=projects.stream().map(x->new Option(x.id(),x.name()+(x.team().isEmpty()?"":" · "+x.team()))).toList();
        var project=match(projects,Project::id,p.chosenProjectId(),Project::name,intent.project());
        if (intent.project().isEmpty() && blank(p.chosenProjectId()).isEmpty() && projects.size()>1) {
            String question=normalized(TeamMeetingReference.redact(p.question()));
            var mentioned=projects.stream().filter(x->question.contains(normalized(x.name()))).toList();
            if (mentioned.size()==1) project=mentioned.getFirst();
        }
        if (project!=null) plan.project=project.id();
        var panel=queue.panel(tenant);
        var eligible=panel.devices().stream().filter(d->"ACTIVE".equals(d.state()) && "CLI".equals(d.meetingSource())
                && d.capabilities().containsAll(List.of("LIST","IMPORT"))).toList();
        plan.devices=eligible.stream().map(d->new Option(d.id(),d.name()+(d.online()?"":" · 等待连接"))).toList();
        if (eligible.isEmpty()) return plan.stop("BLOCKED","请先在本人的电脑配对桌面助手，授权 WeLink 会议读取与导入。");
        var device=match(eligible,Summary::id,p.deviceId(),Summary::name,"");
        if (device==null) return plan.ask("请选择负责处理会议的本人电脑。");
        plan.device=device.id();
        if (offer) return plan.ask(bind?"请核对项目和日期，点击查询本机会议。":"请核对项目，选择要管理的已有绑定。");
        if (project==null && (!blank(p.chosenProjectId()).isEmpty() || !intent.project().isEmpty()))
            return plan.ask("项目名称不唯一或不在当前范围，请核对项目。");
        var sources=new ArrayList<Source>();
        var ref=intent.reference();
        String referencedBinding=ref==null || ref.identifier()==null ? "" : db.queryForList("""
                select id from team_device_binding where tenant_id=? and device_id=? and binding_scope='SERIES' and match_hash=?
                """,String.class,tenant,device.id(),ref.identifier()).stream().findFirst().orElse("");
        // A series binding outlives LIST receipts. Reuse an exact verified series when
        // enabling automation, without requiring another occurrence on today's calendar.
        boolean initial=p.date()==null && intent.date()==null;
        if (bind && enable && project!=null && (initial || !blank(p.choiceId()).isEmpty()) && !Boolean.TRUE.equals(p.load())) {
            String targetId=project.id();
            var prior=panel.bindings().stream().filter(b->device.id().equals(b.deviceId())
                    && targetId.equals(b.projectId()) && "SERIES".equals(b.scope())
                    && (ref!=null?referencedBinding.equals(b.id()):!intent.title().isBlank() && normalized(b.title()).equals(normalized(intent.title())))).toList();
            if (prior.size()==1 && (blank(p.choiceId()).isEmpty() || hash(prior.getFirst().id()).equals(p.choiceId()))) {
                var b=prior.getFirst();
                plan.selected=hash(b.id());
                var label=describe(b.title(),b.heldAt(),true);
                plan.choices=List.of(new Candidate(plan.selected,label,true));
                return finish(plan,new Source(plan.selected,b.title(),label,true,"",null,b),device,project,panel,p);
            }
        }
        if (bind) {
            var job=listing(panel,device,plan,p);
            if (job==null || Boolean.TRUE.equals(p.load()) && !"QUEUED".equals(job.state()) && !"RUNNING".equals(job.state())) {
                if (!blank(p.choiceId()).isEmpty()) return plan.ask("列表已过期，请重新查询会议。");
                queue.submit(tenant,device.id(),new TeamDeviceQueue.Command(uuid(),true,"LIST",plan.date.toString(),
                        null,null,null,null,false,false,null,null,null));
                return plan.stop("WAITING","已请求本人电脑查询会议，等待桌面助手返回。");
            }
            if ("QUEUED".equals(job.state()) || "RUNNING".equals(job.state()))
                return plan.stop("WAITING","正在等本人电脑返回会议列表，请保持桌面助手在线。");
            if (!"SUCCEEDED".equals(job.state())) return plan.ask("查询没有完成，请检查本机 WeLink 登录后重新查询。");
            var seen=new HashSet<String>();
            var items=new ArrayList<>(job.meetings());
            // If the link points to the second occurrence, keep that occurrence as
            // the representative of the series before deduplicating it.
            if (ref!=null) items.sort(Comparator.comparing(item->!ref.matches(item)));
            for (var item:items) {
                boolean series=item.seriesId()!=null;
                if ("SERIES".equals(plan.scope) && (!series || !seen.add(item.seriesId()))) continue;
                String key=hash(job.id()+"\n"+item.id());
                sources.add(new Source(key,item.title(),describe(item.title(),item.heldAt(),series),series,job.id(),item,null));
            }
        } else {
            for (var b:panel.bindings()) {
                if (!device.id().equals(b.deviceId()) || project!=null && !project.id().equals(b.projectId())
                        || !plan.scope.isEmpty() && !plan.scope.equals(b.scope())) continue;
                var target=projects.stream().filter(x->x.id().equals(b.projectId())).findFirst().orElse(null);
                if (target==null) continue;
                boolean series="SERIES".equals(b.scope());
                sources.add(new Source(hash(b.id()),b.title(),describe(b.title(),b.heldAt(),series)+" · "+target.name(),
                        series,"",null,b));
            }
        }
        if (sources.isEmpty()) return plan.ask(bind?"当天没有匹配的会议，请换一天查询。周期绑定需要 WeLink 返回系列编号。":
                "当前范围没有符合条件的绑定，请核对项目或先绑定例会。");
        plan.choices=sources.stream().map(s->new Candidate(s.id(),s.label(),s.series())).toList();
        Source source;
        if (ref!=null && blank(p.choiceId()).isEmpty()) {
            var exact=sources.stream().filter(s->s.item()!=null?ref.matches(s.item()):referencedBinding.equals(s.binding().id())).toList();
            if (exact.size()!=1) return plan.ask(exact.isEmpty()?
                    "未能从链接或会议号核实场次。请选择下方会议，或换到开会当天查询。项目和会后设置已保留。":
                    "该链接对应多场会议，请选择要处理的场次。");
            source=exact.getFirst();
        } else source=match(sources,Source::id,p.choiceId(),Source::title,intent.title());
        if (source==null) return plan.ask("请从本人电脑已核实的会议中选择一项。");
        plan.selected=source.id();
        if (!bind) {
            var binding=source.binding();
            plan.project=binding.projectId();
            plan.scope=binding.scope();
            project=projects.stream().filter(x->x.id().equals(binding.projectId())).findFirst().orElseThrow(TeamDirectory::denied);
        }
        if (project==null) return plan.ask("请选择会议归属的项目。");
        if (!source.series()) {
            if ("SERIES".equals(plan.scope)) return plan.ask("该场会议没有周期编号，请重新选择。");
            plan.scope="OCCURRENCE";
        }
        if (plan.scope.isEmpty()) return plan.ask("这是一场周期会议。只绑定本场，还是整个系列？");
        return finish(plan,source,device,project,panel,p);
    }

    private TeamDeviceQueue.Job listing(TeamDeviceQueue.Panel panel,Summary device,Plan plan,Prepare p) {
        var jobs=panel.jobs().stream().filter(j->j.deviceId().equals(device.id()) && j.kind().equals("LIST")
                && j.expiresAt().isAfter(Instant.now())).toList();
        if (p.date()==null && plan.intent.date()==null && plan.intent.reference()!=null && !Boolean.TRUE.equals(p.load())) {
            for (var j:jobs) if ("SUCCEEDED".equals(j.state()) && j.meetings().stream().anyMatch(m->
                    (!"SERIES".equals(plan.scope) || m.seriesId()!=null) && plan.intent.reference().matches(m))) {
                plan.date=LocalDate.parse(j.date());
                break;
            }
        } else if (p.date()==null && plan.intent.date()==null && !plan.intent.title().isEmpty()
                && "SERIES".equals(plan.scope) && !Boolean.TRUE.equals(p.load())) {
            for (var j:jobs) if ("SUCCEEDED".equals(j.state()) && j.meetings().stream().anyMatch(m->
                    m.seriesId()!=null && normalized(m.title()).equals(normalized(plan.intent.title())))) {
                plan.date=LocalDate.parse(j.date());
                break;
            }
        }
        return jobs.stream().filter(j->plan.date.toString().equals(j.date())).findFirst().orElse(null);
    }

    private String describe(String title,Instant start,boolean series) {
        return title+" · "+DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(clock.zone()).format(start)
                +(series?" · 周期会议":" · 单场");
    }

    private Plan finish(Plan plan,Source source,Summary device,Project project,TeamDeviceQueue.Panel panel,Prepare p) {
        String action=plan.intent.kind();
        var existing=source.binding();
        if (source.item()!=null) {
            var item=source.item();
            if (Boolean.TRUE.equals(item.bindingUnavailable())) return plan.ask("已有绑定不可访问，请核对项目管理权限。");
            String id="SERIES".equals(plan.scope)?item.seriesBindingId():item.bindingId();
            if ("SERIES".equals(plan.scope) && id==null && item.bindingId()!=null)
                return plan.ask("该场有单独的项目绑定，请选择同周期的其他场次。");
            if (id!=null) {
                var prior=panel.bindings().stream().filter(b->b.id().equals(id)).findFirst().orElseThrow(TeamDirectory::denied);
                if (!prior.projectId().equals(project.id()) || !prior.scope().equals(plan.scope))
                    return plan.ask("已存在其他绑定，不会覆盖。请先核对或解除原绑定。");
                if ("BIND".equals(action)) return plan.stop("BLOCKED","此会议已绑定到该项目，无需重复绑定。");
                existing=prior;
                action="ENABLE";
            }
        }
        if (existing!=null && action.equals("BIND_ENABLE")) action="ENABLE";
        boolean enable=action.equals("ENABLE") || action.equals("BIND_ENABLE");
        var rule=existing==null?null:existing.automation();
        if (action.equals("PAUSE") && (rule==null || !rule.enabled())) return plan.ask("该周期已暂停自动处理。");
        if (enable && rule!=null && rule.enabled()) {
            // A generic "enable" on an active rule must not revoke either existing consent.
            if (p.allowModel()==null) plan.model|=rule.allowModel();
            if (p.autoAssign()==null) plan.assign|=rule.autoAssign();
        }
        if (plan.assign && !plan.available) return plan.ask("组织尚未配置可信会议签名。可取消自动派单后改为仅开启自动纪要。");
        if (enable && rule!=null && rule.enabled()) {
            if (rule.allowModel()==plan.model && rule.autoAssign()==plan.assign)
                return plan.ask("此周期已按当前设置开启自动处理，无需重复开启。");
            plan.summary.add("会更新现有规则并取消未完成的自动处理。请核对下方完整授权。");
        }
        plan.choice=new TeamAgentBinding.Choice(action,device.id(),project.id(),project.unit(),
                existing==null?source.job():"",existing==null?source.item().id():"",plan.scope,
                existing==null?"":existing.id(),plan.model,plan.assign,
                enable && rule!=null?rule.days():0,enable && rule!=null?rule.criteria():"",enable && rule!=null && rule.recover());
        plan.summary.add(("SERIES".equals(plan.scope)?"整个系列":"仅本场")+" · "+source.label());
        plan.summary.add("项目「"+project.name()+"」 · 本人电脑「"+device.name()+"」");
        if (enable) {
            plan.summary.add((existing==null?"绑定并开启":"使用已有绑定开启")+"自动处理。仅处理授权后召开的会议，单独绑定的场次除外。");
            plan.summary.add("确认已获转写处理授权。本机自动导入并生成私密纪要草稿，发布仍需确认。补查 "+(plan.choice.recover()?30:3)+" 天。");
            if (plan.intent.sendRequested()) plan.summary.add("你还要求发送纪要。此规则不自动外发，全文和接收对象需在会后另行确认。");
            plan.summary.add(plan.model?"允许组织模型整理纪要。":"不授权组织模型整理纪要。");
            plan.summary.add(plan.assign?"自动派发经签名核验的明确交办，已启用 WeTask 联动的项目会自动建单。默认期限 "+
                    plan.choice.days()+" 天，验收标准为「"+plan.choice.criteria()+"」。":"只生成行动项，不自动派发任务。");
        } else if (action.equals("BIND")) plan.summary.add("只建立项目关联，不开启自动处理。");
        else if (action.equals("PAUSE")) plan.summary.add("保留绑定，停止会后自动处理并取消未完成的自动任务。已有草稿会保留。");
        else plan.summary.add("解除绑定并保留已导入的草稿。"+("SERIES".equals(plan.scope)?
                "停止该周期的自动处理，保留单独绑定的场次。":"本场可能恢复沿用已有周期绑定和自动化。"));
        return plan.stop("READY","请核对以下操作，确认后才会生效。");
    }
}
