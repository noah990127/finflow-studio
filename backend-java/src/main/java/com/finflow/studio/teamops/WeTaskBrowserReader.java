package com.finflow.studio.teamops;

import com.finflow.studio.assistant.BrowserAuthorizationService;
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

    WeTaskBrowserReader(TeamDevices devices,WorkerClient worker,BrowserAuthorizationService grants,JdbcTemplate db) {
        this.devices=devices;
        this.worker=worker;
        this.grants=grants;
        this.db=db;
    }

    public static String validate(String value) {
        if (value==null || value.isBlank()) return "";
        try {
            var uri=URI.create(value.strip());
            String host=uri.getHost().toLowerCase(Locale.ROOT);
            String path=uri.getRawPath().isEmpty()?"/":uri.getRawPath();
            int port=uri.getPort();
            if (value.length()>1024 || !"https".equalsIgnoreCase(uri.getScheme()) ||
                    uri.getRawUserInfo()!=null || uri.getRawQuery()!=null || uri.getRawFragment()!=null ||
                    host.length()>253 || !HOST.matcher(host).matches() || port==0 || port>65535 ||
                    uri.getRawAuthority().endsWith(":") || !path.matches("/[A-Za-z0-9_./~-]*") ||
                    path.contains("//") || List.of(path.split("/")).stream().anyMatch(s->s.equals("..") || s.equals(".")) ||
                    UNSAFE.matcher(path).find()) throw new IllegalArgumentException();
            return "https://"+host+((port<0 || port==443)?"":":"+port)+path;
        } catch (IllegalArgumentException | NullPointerException badAddress) {
            throw new IllegalArgumentException("请填写固定的 HTTPS 页面地址，不含账号、参数或片段");
        }
    }

    private TeamDevices.Device device(String actor,String tenant) {
        return devices.browserDevice(actor,null)
                .filter(d->d.owner().tenant().equals(tenant) && d.owner().actor().equals(actor) && d.grants().browser())
                .orElseThrow(()->new IllegalStateException("请在本组织为本人的桌面助手授权浏览器"));
    }

    private static void match(TeamDevices.Device selected,CrewDesktop.Consent consent) {
        if (consent==null || !selected.id().equals(consent.deviceId()) || consent.grantVersion()==null
                || selected.grants().version()!=consent.grantVersion())
            throw new com.finflow.studio.auth.AccessDeniedException("桌面设备或权限已变化，请刷新并重新确认本次委派");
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

    private static String proof(TeamDevices.Device device,String url,String session) {
        return "browser:"+TeamDevices.hash(String.join("\n",device.owner().tenant(),device.owner().actor(),
                device.id(),Long.toString(device.grants().version()),url,session));
    }

    /** Discard queued material when the device, website session or page consent changed before model input. */
    void requireProof(String tenant,String approvedUrl,String expected) {
        if (!ActorContext.isBound() || "default".equalsIgnoreCase(ActorContext.current())) throw denied();
        String actor=ActorContext.current(),url=validate(approvedUrl);
        if (url.isEmpty()) throw denied();
        var current=device(actor,tenant);
        if (proof(current,url,"").equals(expected)) return;
        if (sessions(actor,url).stream().noneMatch(sid->proof(current,url,sid).equals(expected))) throw denied();
    }

    Page readWithProof(String tenant,String approvedUrl,Runnable verifyAccess) {
        return actWithProof(tenant,approvedUrl,"BROWSER",null,null,verifyAccess);
    }

    private String verifyReply(String actor,String tenant,String url,TeamDevices.Device device,List<String> eligible,
                               Map<String,Object> answer) {
        var current=device(actor,tenant);
        if (!actor.equals(ActorContext.current()) || !current.id().equals(device.id()) ||
                current.grants().version()!=device.grants().version() || !url.equals(answer.get("url")) ||
                !tenant.equals(answer.get("tenant")) || !current.id().equals(answer.get("device")) ||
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
        Map<String,Object> request=new LinkedHashMap<>(Map.of("owner",actor,"tenant",tenant,"device",device.id(),"url",url,"sessions",eligible));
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
