package com.finflow.studio.teamops;

import com.finflow.studio.assistant.BrowserAuthorizationService;
import com.finflow.studio.assistant.CrewWebSteps;
import java.util.function.Consumer;
import com.finflow.studio.assistant.BrowserGoalPlanner;
import com.finflow.studio.assistant.WebObjective;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.worker.WorkerClient;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.finflow.studio.teamops.TeamDevices.time;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Consented operations on one paired desktop. No model-supplied destinations, selectors or scripts. */
@Service
public class WeTaskBrowserReader {
    private static final Pattern HOST=Pattern.compile(
            "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]");
    private static final Pattern UNSAFE=Pattern.compile(
            "(?i)(?:^|/)(?:logout|signout|auth|token|callback|password|confirm|submit|approve|delete|remove|revoke)(?:/|\\.|$)");
    private final TeamDevices devices;
    private final WorkerClient worker;
    private final BrowserAuthorizationService grants;
    private final JdbcTemplate db;

    private final BrowserGoalPlanner planner;

    WeTaskBrowserReader(TeamDevices devices,WorkerClient worker,BrowserAuthorizationService grants,JdbcTemplate db,
                        BrowserGoalPlanner planner) {
        this.planner=planner;
        this.devices=devices;
        this.worker=worker;
        this.grants=grants;
        this.db=db;
    }

    public static String validate(String value) { return validate(value,false); }

    private static boolean safePath(String path) {
        return path.matches("/[A-Za-z0-9_./~-]*") && !path.contains("//") && !UNSAFE.matcher(path).find()
                && List.of(path.split("/")).stream().noneMatch(s->s.equals("..") || s.equals("."));
    }

    static String validate(String value,boolean dynamic) {
        if (value==null || value.isBlank()) return "";
        try {
            var uri=URI.create(value.strip());
            String host=uri.getHost().toLowerCase(Locale.ROOT);
            String path=uri.getRawPath().isEmpty()?"/":uri.getRawPath();
            String route=uri.getRawFragment();
            int port=uri.getPort();
            if (value.length()>1024 || !"https".equalsIgnoreCase(uri.getScheme()) ||
                    uri.getRawUserInfo()!=null || uri.getRawQuery()!=null || (route!=null && (!dynamic || !safePath(route))) ||
                    host.length()>253 || !HOST.matcher(host).matches() || port==0 || port>65535 ||
                    uri.getRawAuthority().endsWith(":") || !safePath(path)) throw new IllegalArgumentException();
            return "https://"+host+((port<0 || port==443)?"":":"+port)+path+(route==null?"":"#"+route);
        } catch (IllegalArgumentException | NullPointerException badAddress) {
            throw new IllegalArgumentException("请填写固定的 HTTPS 页面地址，不含账号和参数，只有动态网页可附带 #/ 路由");
        }
    }

    // The desktop transport is paired to an account. Authorize the business context
    // independently on every step. Never turn a transport scope into a team membership.
    private record Browser(TeamDevices.Device scope,String channel) {
        String id(){ return scope.id(); }
        TeamDevices.Owner owner(){ return scope.owner(); }
        TeamDevices.Grants grants(){ return scope.grants(); }
    }

    private Browser device(String actor,String tenant) {
        var physical=devices.browserDevice(actor,null)
                .filter(d->d.owner().actor().equals(actor) && d.grants().browser())
                .orElseThrow(()->new IllegalStateException("请先为本人的桌面助手授权浏览器，并核对当前工作范围"));
        if (physical.owner().tenant().equals(tenant)) return new Browser(physical,tenant);
        if (!TeamDevices.personal(physical.owner().tenant())) throw new IllegalStateException("请核对当前工作范围");
        var business=devices.context(tenant,actor).orElseThrow(TeamDirectory::denied);
        return new Browser(devices.project(physical,business),physical.owner().tenant());
    }

    private static void match(Browser selected,CrewDesktop.Consent consent) {
        if (consent==null || !selected.id().equals(consent.deviceId()) || consent.grantVersion()==null
                || selected.grants().version()!=consent.grantVersion()
                || consent.memberVersion()!=null && selected.owner().member()!=consent.memberVersion())
            throw new com.finflow.studio.auth.AccessDeniedException("桌面设备或权限已变化，请刷新并重新确认本次委派");
    }

    CrewDesktop.Consent pin(CrewDesktop.Consent consent) {
        if (!ActorContext.isBound() || "default".equalsIgnoreCase(ActorContext.current())) throw denied();
        var current=device(ActorContext.current(),consent.tenantId());
        match(current,consent);
        return new CrewDesktop.Consent(consent.tenantId(),consent.url(),consent.tools(),consent.confirmed(),
                consent.deviceId(),consent.grantVersion(),(long)current.owner().member());
    }

    void requireDevice(CrewDesktop.Consent consent) {
        if (!ActorContext.isBound() || "default".equalsIgnoreCase(ActorContext.current())) throw denied();
        match(device(ActorContext.current(),consent.tenantId()),consent);
    }

    // A fresh page opens without any credentials. Reuse is narrower: a remembered, live website
    // grant tied to this owner, origin and session is mandatory, even when the browser is online.
    private List<String> sessions(String actor,String url) {
        var scope=grants.scope("browser.open",Map.of("url",url));
        return db.queryForList("""
                select s.session_id from browser_authorized_session s
                join browser_user_grant g on g.id=s.grant_id and g.owner_id=s.owner_id
                where s.owner_id=? and g.scope_key=? and g.kind='WEBSITE' and g.status='ACTIVE'
                and g.expires_at>? order by s.created_at desc limit 16
                """,String.class,actor,scope.key(),time(Instant.now()));
    }

    record Page(String text,String proof) {
        @Override public String toString() { return "Page[redacted]"; }
    }

    private static String proof(Browser device,String url,String session) {
        return "browser:"+TeamDevices.hash(String.join("\n",device.owner().tenant(),device.owner().actor(),
                Integer.toString(device.owner().member()),Integer.toString(device.owner().session()),
                device.id(),Long.toString(device.grants().version()),url,session));
    }

    /** Discard queued material when the device, website session or page consent changed before model input. */
    void requireProof(String tenant,String approvedUrl,String expected) {
        if (!ActorContext.isBound() || "default".equalsIgnoreCase(ActorContext.current())) throw denied();
        String actor=ActorContext.current(),url=validate(approvedUrl,true);
        if (url.isEmpty()) throw denied();
        var current=device(actor,tenant);
        if (proof(current,url,"").equals(expected)) return;
        if (sessions(actor,url).stream().noneMatch(sid->proof(current,url,sid).equals(expected))) throw denied();
    }

    Page readWithProof(String tenant,String approvedUrl,Runnable verifyAccess) {
        return actWithProof(tenant,approvedUrl,"BROWSER",null,null,verifyAccess);
    }

    private String verifyReply(String actor,String tenant,String url,Browser device,List<String> eligible,
                               Map<String,Object> answer) {
        var current=device(actor,tenant);
        if (!actor.equals(ActorContext.current()) || !current.id().equals(device.id()) ||
                current.grants().version()!=device.grants().version() || !url.equals(answer.get("url")) ||
                !current.owner().equals(device.owner()) || !device.channel().equals(answer.get("tenant")) || !current.id().equals(answer.get("device")) ||
                !(answer.get("session") instanceof String sid) ||
                (!sid.isEmpty() && (!eligible.contains(sid) || !sessions(actor,url).contains(sid)))) throw denied();
        return sid;
    }

    private Map<String,Object> send(String operation,Map<String,Object> request) {
        try {
            return worker.browser(operation,request);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("请核对本人电脑、操作授权及页面结果。提交结果不明时请勿重复提交。");
        }
    }

    Page actWithProof(CrewDesktop.Consent consent,String tool,String operationId,String task,Runnable verifyAccess) {
        if (consent==null || !consent.tools().contains(tool)) throw denied();
        return execute(consent.tenantId(),consent.url(),tool,operationId,task,verifyAccess,consent);
    }

    // The automatic policy is organization-wide for this employee; it resolves the current device per job.
    Page actWithProof(String tenant,String approvedUrl,String tool,String operationId,String task,Runnable verifyAccess) {
        return execute(tenant,approvedUrl,tool,operationId,task,verifyAccess,null);
    }

    private Map<String,Object> sendStep(String operation,Map<String,Object> request,int index,List<CrewWebSteps.Step> steps) {
        try {
            return send(operation,request);
        } catch (IllegalStateException unavailable) {
            throw new CrewDesktop.StepFailure(index,steps.size(),steps.get(index));
        }
    }

    private static final Set<String> OBSERVATION=Set.of("device","tenant","url","session","tool","operationId",
            "stepIndex","text","actions","outcome","evidence","files");

    /** The model sees an ephemeral menu. It never receives the WSS payload or a reusable capability. */
    Page pursue(String tenant,String approvedUrl,String id,String goal,List<String> allowed,CrewDesktop.Consent once,
                Runnable verify,Consumer<String> progress) {
        return visit(tenant,approvedUrl,id,goal,allowed,once,verify,progress,WebObjective.forTask(goal,allowed),null);
    }

    Page visit(String tenant,String approvedUrl,String id,String goal,List<String> allowed,CrewDesktop.Consent once,
               Runnable verify,Consumer<String> progress,WebObjective objective,BrowserJourney.Guide guide) {
        if (!ActorContext.isBound() || "default".equalsIgnoreCase(ActorContext.current()) || id==null ||
                !id.matches("[a-zA-Z0-9_-]{1,96}") || goal==null || WeTaskResearch.SENSITIVE.matcher(goal).find()) throw denied();
        String actor=ActorContext.current(),url=validate(approvedUrl,true);
        if (url.isBlank() || once!=null && (!tenant.equals(once.tenantId()) || !url.equals(once.url())
                || !once.tools().equals(allowed))) throw denied();
        var links=WeTaskResearch.URL.matcher(goal);
        while (links.find()) if (!url.equals(validate(links.group(),true))) throw denied();
        verify.run();
        var selected=device(actor,tenant);
        if (once!=null) match(selected,once);
        var eligible=sessions(actor,url);
        class Channel implements BrowserJourney.Transport {
            final Set<String> used=new java.util.HashSet<>();
            String session;
            void current() {
                verify.run();
                if (!actor.equals(ActorContext.current())) throw denied();
                if (session!=null) requireProof(tenant,url,proof(selected,url,session));
                else {
                    var live=device(actor,tenant);
                    if (!live.owner().equals(selected.owner()) || !live.id().equals(selected.id()) || live.grants().version()!=selected.grants().version()) throw denied();
                }
            }
            void validateFrame(Map<String,Object> frame,Set<String> keys,int index) {
                if (!frame.keySet().equals(keys) || !WebObjective.GOAL.equals(frame.get("tool"))
                        || !id.equals(frame.get("operationId")) || !Integer.valueOf(index).equals(frame.get("stepIndex")))
                    throw denied();
                String actual=verifyReply(actor,tenant,url,selected,eligible,frame);
                if (session!=null && !session.equals(actual)) throw denied();
                session=actual;
            }
            @Override public Map<String,Object> exchange(int index,Map<String,Object> choice) {
                current();
                Map<String,Object> base=Map.of("owner",actor,"tenant",selected.channel(),"device",selected.id(),"url",url,
                        "sessions",eligible,"tool",WebObjective.GOAL,"operationId",id,"stepIndex",index);
                var prepare=new LinkedHashMap<>(base);
                prepare.put("permissions",objective.permissions());
                prepare.put("choice",choice);
                var pending=send("crew/prepare",prepare);
                validateFrame(pending,PREPARED,index);
                if (!(pending.get("nonce") instanceof String nonce) || !nonce.matches("[a-zA-Z0-9_-]{43}") ||
                        !used.add(nonce)) throw denied();
                var commit=new LinkedHashMap<>(base);
                commit.put("nonce",nonce);
                current();
                var result=send("crew/complete",commit);
                current();
                validateFrame(result,OBSERVATION,index);
                return result;
            }
        }
        Channel channel=new Channel();
        boolean done=false;
        try {
            var text=new BrowserJourney(planner,objective,tenant,goal,channel::current,progress,channel,guide).run();
            channel.current();
            done=true;
            return new Page(text,proof(selected,url,channel.session));
        } catch (BrowserJourney.Stop stopped) {
            throw new CrewDesktop.GoalFailure(stopped);
        } finally {
            grants.recordOperation("crew.goal",selected.id()+"\n"+url+"\n"+id,done);
        }
    }

    private static final String DYNAMIC=CrewWebSteps.INTERACT;
    private static final String BLOCKED_WRITE="已拦截网页尝试的未授权写入（如自动保存）。";
    private static final String PREVIEW="仅预填，未提交。本机可核对 30 秒。";
    private static final String FILE_OFFERED="本人已在本机确认，文件已交给指定网页。请核对网站接收结果。";
    private static final String POST_CONFIRMED="本人已在本机确认提交表单，目标网站已返回成功回执。";
    private static final Set<String> PREPARED=Set.of("device","tenant","url","session","tool","operationId","stepIndex","nonce");
    private static final Set<String> EXECUTED=Set.of("device","tenant","url","session","tool","operationId","stepIndex","text");

    private static void stepIdentity(Map<String,Object> result,String id,int index,Set<String> keys) {
        if (!result.keySet().equals(keys) || !DYNAMIC.equals(result.get("tool"))
                || !id.equals(result.get("operationId")) || !Integer.valueOf(index).equals(result.get("stepIndex")))
            throw denied();
    }

    // A nonce is minted on the employee's device for exactly one step. Between prepare and
    // complete, revalidate the originating ticket, account, device, website session and lease.
    // Never send the rest of the ticket or any original file to the desktop.
    Page interact(String tenant,String approvedUrl,String id,String task,List<String> grants,CrewDesktop.Consent once,
                  Runnable verify,Consumer<String> progress) {
        if (!ActorContext.isBound() || "default".equalsIgnoreCase(ActorContext.current()) || id==null
                || !id.matches("[a-zA-Z0-9_-]{1,96}") || task==null || WeTaskResearch.SENSITIVE.matcher(task).find()) throw denied();
        var plan=CrewWebSteps.from(task).orElseThrow(TeamDirectory::denied);
        plan.require(grants);
        String actor=ActorContext.current(),url=validate(approvedUrl,true);
        if (url.isBlank()) throw denied();
        if (once!=null) {
            if (!once.tenantId().equals(tenant) || !once.url().equals(url)) throw denied();
            plan.require(once.tools());
        }
        verify.run();
        var device=device(actor,tenant);
        if (once!=null) match(device,once);
        var eligible=sessions(actor,url);
        var wire=plan.steps().stream().map(CrewWebSteps.Step::wire).toList();
        var evidence=new StringBuilder();
        var used=new java.util.HashSet<String>();
        var notices=new java.util.LinkedHashSet<String>();
        String session=null;
        boolean done=false;
        try {
            for (int i=0;i<wire.size();i++) {
                var step=plan.steps().get(i);
                progress.accept("本机网页 "+(i+1)+"/"+wire.size()+" · "+step.label());
                verify.run();
                if (session!=null) requireProof(tenant,url,proof(device,url,session));
                Map<String,Object> base=Map.of("owner",actor,"tenant",device.channel(),"device",device.id(),"url",url,
                        "sessions",eligible,"tool",DYNAMIC,"operationId",id,"stepIndex",i);
                var prepare=new LinkedHashMap<>(base);
                prepare.put("steps",wire);
                var pending=sendStep("crew/prepare",prepare,i,plan.steps());
                stepIdentity(pending,id,i,PREPARED);
                String selected=verifyReply(actor,tenant,url,device,eligible,pending);
                if (session!=null && !session.equals(selected)) throw denied();
                session=selected;
                if (!(pending.get("nonce") instanceof String nonce) || !nonce.matches("[a-zA-Z0-9_-]{43}") || !used.add(nonce)) throw denied();
                var commit=new LinkedHashMap<>(base);
                commit.put("nonce",nonce);
                verify.run();
                requireProof(tenant,url,proof(device,url,session));
                var result=sendStep("crew/complete",commit,i,plan.steps());
                verify.run();
                stepIdentity(result,id,i,EXECUTED);
                if (!session.equals(verifyReply(actor,tenant,url,device,eligible,result))) throw denied();
                if (!(result.get("text") instanceof String text) || text.isBlank() || text.length()>4000 ||
                        text.codePoints().anyMatch(c->(Character.isISOControl(c) && c!='\n' && c!='\t')
                                || Character.getType(c)==Character.FORMAT || Character.getType(c)==Character.SURROGATE)) throw denied();
                if (text.endsWith(BLOCKED_WRITE)) {
                    if (notices.add(BLOCKED_WRITE)) progress.accept(BLOCKED_WRITE);
                    text=text.substring(0,text.length()-BLOCKED_WRITE.length()).strip();
                }
                String expected=switch (step.action()) {
                    case "submit" -> POST_CONFIRMED;
                    case "upload" -> FILE_OFFERED;
                    default -> null;
                };
                if (expected!=null) {
                    if (!text.equals(expected)) throw denied();
                    progress.accept(expected);
                    notices.add(expected);
                } else if (PREVIEW.equals(text)) {
                    progress.accept(PREVIEW);
                    notices.add("仅预填，未提交。");
                }
                // Only read and download can contribute untrusted content. A click cannot grant a read.
                if (Set.of("read","download").contains(step.action())) {
                    if (WeTaskResearch.SENSITIVE.matcher(text).find()) throw denied();
                    evidence.append("\n步骤 ").append(i+1).append(" · ").append(step.label()).append("\n").append(text);
                }
            }
            done=true;
            String status="本机已完成 "+wire.size()+" 步："+String.join("、",plan.steps().stream()
                    .map(s->switch (s.action()) {
                        case "upload" -> "已选择并提供文件给页面";
                        case "submit" -> "已确认提交";
                        default -> s.label();
                    }).toList());
            status+=String.join("",notices);
            int limit=2950-status.length();
            if (evidence.length()>limit) {
                evidence.setLength(Character.isHighSurrogate(evidence.charAt(limit-1))?limit-1:limit);
                evidence.append("\n摘录已截断，不能作为全量统计。");
            }
            return new Page(status+evidence,proof(device,url,session));
        } finally {
            this.grants.recordOperation("crew.dynamic",device.id()+"\n"+url+"\n"+id,done);
        }
    }

    private Page execute(String tenant,String approvedUrl,String tool,String operationId,String task,Runnable verifyAccess,
                         CrewDesktop.Consent singleRun) {
        boolean read="BROWSER".equals(tool);
        if (!read && (!Set.of("BROWSER_FORM","BROWSER_SUBMIT","BROWSER_DOWNLOAD").contains(tool)
                || operationId==null || !operationId.matches("[a-zA-Z0-9_-]{1,96}")
                || task==null || task.isBlank() || task.length()>4500)) throw denied();
        if (!ActorContext.isBound() || "default".equalsIgnoreCase(ActorContext.current())) throw denied();
        String actor=ActorContext.current(),url=validate(approvedUrl);
        if (url.isEmpty()) throw denied();
        verifyAccess.run();
        var device=device(actor,tenant);
        // Compare the actual object used to build the outgoing command, not just an earlier lookup.
        if (singleRun!=null) match(device,singleRun);
        var eligible=sessions(actor,url);
        Map<String,Object> request=new LinkedHashMap<>(Map.of("owner",actor,"tenant",device.channel(),"device",device.id(),"url",url,"sessions",eligible));
        boolean success=false;
        try {
            verifyAccess.run();
            String staged=null;
            if (!read) {
                request.put("tool",tool);
                request.put("operationId",operationId);
                var preparation=new LinkedHashMap<>(request);
                preparation.put("task",task.replace("\r\n","\n").replace('\r','\n'));
                var pending=send("crew/prepare",preparation);
                verifyAccess.run();
                staged=verifyReply(actor,tenant,url,device,eligible,pending);
                if (!pending.keySet().equals(Set.of("device","tenant","url","session","tool","operationId","nonce")) ||
                        !tool.equals(pending.get("tool")) || !operationId.equals(pending.get("operationId")) ||
                        !(pending.get("nonce") instanceof String nonce) || !nonce.matches("[a-zA-Z0-9_-]{43}")) throw denied();
                // Only the live desktop can mint this short-lived nonce after reviewing the actual DOM.
                request.put("nonce",nonce);
                verifyAccess.run();
                requireProof(tenant,url,proof(device,url,staged));
            }
            var answer=send(read?"crew/read":"crew/complete",request);
            verifyAccess.run();
            String sid=verifyReply(actor,tenant,url,device,eligible,answer);
            if (read) {
                if (!answer.keySet().equals(Set.of("device","tenant","url","session","text"))) throw denied();
            } else if (!answer.keySet().equals(Set.of("device","tenant","url","session","text","operationId","tool"))
                    || !tool.equals(answer.get("tool")) || !operationId.equals(answer.get("operationId"))
                    || !sid.equals(staged)) throw denied();
            if (!(answer.get("text") instanceof String text) || text.isBlank() || text.length()>4000 ||
                    text.codePoints().anyMatch(c->(Character.isISOControl(c) && c!='\n' && c!='\t')
                            || Character.getType(c)==Character.FORMAT || Character.getType(c)==Character.SURROGATE))
                throw new IllegalStateException("指定页面没有可核对的只读内容");
            success=true;
            return new Page(text,proof(device,url,sid));
        } finally {
            grants.recordOperation(read?"wetask.page.read":"wetask."+tool.toLowerCase(Locale.ROOT),
                    device.id()+"\n"+url+"\n"+operationId,success);
        }
    }
}
