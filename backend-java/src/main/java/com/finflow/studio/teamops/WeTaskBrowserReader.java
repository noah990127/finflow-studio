package com.finflow.studio.teamops;

import com.finflow.studio.assistant.BrowserAuthorizationService;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.worker.WorkerClient;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.finflow.studio.teamops.TeamDevices.time;
import static com.finflow.studio.teamops.TeamDirectory.denied;

/** A single consented read on the employee's unified desktop. No model-supplied browser actions. */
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
            throw new IllegalArgumentException("请填写固定的 HTTPS 只读页面地址，不含账号、参数或片段");
        }
    }

    private TeamDevices.Device device(String actor,String tenant) {
        return devices.browserDevice(actor,null)
                .filter(d->d.owner().tenant().equals(tenant) && d.owner().actor().equals(actor) && d.grants().browser())
                .orElseThrow(()->new IllegalStateException("请在本组织为本人的桌面助手授权浏览器"));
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
        if (!ActorContext.isBound() || "default".equalsIgnoreCase(ActorContext.current())) throw denied();
        String actor=ActorContext.current(),url=validate(approvedUrl);
        if (url.isEmpty()) throw denied();
        verifyAccess.run();
        var device=device(actor,tenant);
        var eligible=sessions(actor,url);
        var request=Map.of("owner",actor,"tenant",tenant,"device",device.id(),"url",url,"sessions",eligible);
        boolean success=false;
        try {
            verifyAccess.run();
            Map<String,Object> answer;
            try {
                answer=worker.browser("crew/read",request);
            } catch (RuntimeException failure) {
                throw new IllegalStateException("无法读取指定页面，请检查桌面助手版本、连接和本人登录状态");
            }
            verifyAccess.run();
            var current=device(actor,tenant);
            if (!current.id().equals(device.id()) || current.grants().version()!=device.grants().version() ||
                    !answer.keySet().equals(Set.of("device","tenant","url","session","text")) ||
                    !url.equals(answer.get("url")) || !tenant.equals(answer.get("tenant")) ||
                    !current.id().equals(answer.get("device")) || !(answer.get("session") instanceof String sid) ||
                    (!sid.isEmpty() && (!eligible.contains(sid) || !sessions(actor,url).contains(sid)))) throw denied();
            if (!(answer.get("text") instanceof String text) || text.isBlank() || text.length()>4000 ||
                    text.codePoints().anyMatch(c->(Character.isISOControl(c) && c!='\n' && c!='\t')
                            || Character.getType(c)==Character.FORMAT || Character.getType(c)==Character.SURROGATE))
                throw new IllegalStateException("指定页面没有可核对的只读内容");
            success=true;
            return new Page(text,proof(device,url,sid));
        } finally {
            grants.recordOperation("wetask.page.read",device.id()+"\n"+url,success);
        }
    }
}
