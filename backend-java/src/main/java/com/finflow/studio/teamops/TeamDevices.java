package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.OidcAccounts;
import com.finflow.studio.auth.RateLimitException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamDirectory.blank;

/** A personal device acts only on jobs queued by the signed-in owner of this exact grant. */
@Service
public class TeamDevices {
    // Only device and private browser APIs understand this route. It cannot be used as
    // an organization credential, project membership or team event owner.
    static final String PERSONAL="personal";
    static boolean personal(String tenant) { return PERSONAL.equals(tenant); }
    static String storageTenant(String tenant) { return personal(tenant)?null:tenant; }
    record Availability(boolean available, boolean paired) {}
    public record Pairing(String code, Instant expiresAt, String meetingSource) {}
    public record Enrol(String code, String name, String secret, List<String> capabilities, List<String> targets,
                        String meetingSource, @tools.jackson.databind.annotation.JsonDeserialize(using=TeamDecisions.Confirmation.class) Boolean unified) {
        public Enrol(String code,String name,String secret,List<String> capabilities,List<String> targets,String source) {
            this(code,name,secret,capabilities,targets,source,false);
        }
    }
    public record Grants(
            @tools.jackson.databind.annotation.JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean meetings,
            @tools.jackson.databind.annotation.JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean send,
            @tools.jackson.databind.annotation.JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean browser,
            int version) {}
    public record Paired(String deviceId, String fingerprint, String actor, String tenantName) {}
    record Summary(String id, String name, String state, String fingerprint, List<String> capabilities,
                   List<String> targets, boolean online, String runtimeMode, Instant lastSeenAt, Instant createdAt, Instant expiresAt,
                   String meetingSource, Grants grants, List<String> available, TeamDeviceUpdate.View update, String updateControl) {}
    record Owner(String tenant, String actor, int member, int session) {}
    record Device(String id, Owner owner, String state, String digest, List<String> capabilities,
                  List<String> targets, Instant expiresAt, String meetingSource, Grants grants, TeamDeviceCheck updateCheck) {
        List<String> allowed() {
            return capabilities.stream().filter(k -> !personal(owner.tenant()) || !"IMPORT".equals(k))
                    .filter(k -> grants==null || ("SEND".equals(k) ? grants.send() : grants.meetings())).toList();
        }
        String fingerprint() { return digest.substring(0, Math.min(12,digest.length())).toUpperCase(Locale.ROOT); }
        boolean fresh() { return expiresAt.isAfter(Instant.now()) && !"REVOKED".equals(state); }
        boolean active() { return fresh() && "ACTIVE".equals(state); }
    }
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TeamDirectory directory;
    private final TeamDeviceSocket socket;
    private final TeamEvents events;
    private final boolean enabled;
    private final OidcAccounts accounts;

    public TeamDevices(JdbcTemplate db, ObjectMapper json, TeamDirectory directory, TeamDeviceSocket socket,
                       TeamEvents events, @Value("${finflow.teamops.devices-enabled:true}") boolean enabled,
                       OidcAccounts accounts) {
        this.db=db;
        this.json=json;
        this.directory=directory;
        this.socket=socket;
        this.events=events;
        this.enabled=enabled;
        this.accounts=accounts;
    }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    static String uuid() { return UUID.randomUUID().toString(); }
    static Timestamp time(Instant instant) { return Timestamp.from(instant); }
    static void check(boolean ok, String message) { if (!ok) throw new IllegalArgumentException(message); }
    static void confirmed(boolean ok) { check(ok,"请先确认此操作"); }
    static SecurityException invalid() { return new SecurityException("设备凭据无效或授权已失效，请重新配对"); }
    private Owner principal(ResultSet row) throws SQLException {
        String tenant=row.getString("tenant_id"), actor=row.getString("username");
        if (tenant==null && (!actor.equals(row.getString("personal_owner")) || row.getInt("member_version")!=0))
            throw invalid();
        return new Owner(tenant==null?PERSONAL:tenant,actor,row.getInt("member_version"),row.getInt("session_version"));
    }
    private Device device(ResultSet row) throws SQLException {
        return new Device(row.getString("id"),principal(row),row.getString("state"),row.getString("secret_hash"),
                List.of(json.readValue(row.getString("capabilities"),String[].class)),
                List.of(json.readValue(row.getString("targets"),String[].class)),row.getTimestamp("expires_at").toInstant(),
                row.getString("meeting_source"),row.getString("browser_hash")==null ? null :
                new Grants(row.getBoolean("meeting_enabled"),row.getBoolean("send_enabled"),
                        row.getBoolean("browser_enabled"),row.getInt("grant_version")),TeamDeviceCheck.read(row));
    }
    private Optional<Owner> identity(String tenant, String actor) {
        if (!accounts.allowsEmployee(actor)) return Optional.empty();
        if (personal(tenant)) return db.query("""
                select session_version from user_account where username=? and enabled=true
                """,(r,i)->new Owner(PERSONAL,actor,0,r.getInt(1)),actor).stream().findFirst();
        return db.query("""
                select m.tenant_id,m.username,m.version member_version,u.session_version
                from team_member m join user_account u on u.username=m.username
                where m.tenant_id=? and m.username=? and m.enabled=true and u.enabled=true
                """,(r,i)->principal(r),tenant,actor).stream().findFirst();
    }
    // Keep every existing team-only caller on the strict membership boundary.
    Owner owner(String tenant) {
        if (personal(tenant)) throw TeamDirectory.denied();
        return panelOwner(tenant);
    }
    Owner panelOwner(String tenant) {
        if (!enabled) throw new AccessDeniedException("本部署已暂停本地助手");
        if (!accounts.allowsEmployee(directory.actor())) throw new AccessDeniedException("请使用本人公司账号登录后配对");
        return identity(tenant,directory.actor()).orElseThrow(TeamDirectory::denied);
    }
    boolean valid(Owner owner) {
        return enabled && identity(owner.tenant(),owner.actor()).filter(owner::equals).isPresent();
    }
    Optional<Owner> context(String tenant,String actor) {
        return enabled ? identity(tenant,actor) : Optional.empty();
    }
    // A requested tenant is never part of the desktop credential. The caller
    // must resolve it from a checked membership or a server-side work record.
    private static boolean sameAccount(Device d, Owner user) {
        return d!=null && d.fresh() && (d.owner().equals(user) ||
            (personal(d.owner().tenant()) && d.grants()!=null && d.owner().actor().equals(user.actor())
                    && d.owner().session()==user.session()));
    }
    Device project(Device physical,Owner user) {
        if (!sameAccount(physical,user) || !valid(user)) throw TeamDirectory.denied();
        return inContext(physical,user);
    }
    private static Device inContext(Device d,Owner user) {
        return new Device(d.id(),user,d.state(),d.digest(),d.capabilities(),d.targets(),d.expiresAt(),
                d.meetingSource(),d.grants(),d.updateCheck());
    }
    Availability availability() {
        var actor=directory.actor();
        if (!enabled) return new Availability(false,false);
        var user=identity(PERSONAL,actor).orElseThrow(TeamDirectory::denied);
        boolean paired=!db.queryForList("""
                select 1 from team_device where username=? and personal_owner=? and tenant_id is null
                  and state in ('PENDING','ACTIVE') and expires_at>current_timestamp and session_version=? limit 1
                """,actor,actor,user.session()).isEmpty();
        return new Availability(true,paired);
    }
    void lock(String tenant) {
        if (personal(tenant)) { lockAccount(directory.actor()); return; }
        if (db.queryForList("select id from team_tenant where id=? for update",tenant).isEmpty()) throw invalid();
    }
    // Global capability mutations serialize on the account before the device.
    // Never acquire these two locks in opposite orders on personal vs team pages.
    private void lockGrants(String tenant) {
        if (!personal(tenant)) lock(tenant);
        lockAccount(directory.actor());
    }
    private void lockAccount(String actor) {
        if (db.queryForList("select username from user_account where username=? for update",actor).isEmpty()) throw invalid();
    }
    private static boolean supported(String source) {
        return "CLI".equals(source) || "EXPORT".equals(source);
    }
    @Transactional
    public Pairing pairing(String tenant, String meetingSource) {
        // Only an explicit browser choice may authorize a folder as the meeting source.
        String source=meetingSource==null ? "CLI" : meetingSource;
        check(supported(source),"请选择本机 WeLink CLI 或转写文件夹");
        lock(tenant);
        var user=panelOwner(tenant);
        var code=new StringBuilder();
        for (int i=0;i<20;i++) code.append(ALPHABET.charAt(RANDOM.nextInt(32)));
        var until=register(user,hash(code.toString()),source);
        return new Pairing(code.toString(),until,source);
    }

    // The installed helper keeps the random pairing code. The browser can
    // register only its digest. This never grants access or creates a job.
    @Transactional
    public void quickPair(String tenant,String challenge,String accountCheck) {
        check(challenge!=null && challenge.matches("[a-f0-9]{64}"),"助手连接请求已失效");
        lock(tenant);
        var user=panelOwner(tenant);
        check(hash(challenge+":user:"+user.actor()).equals(accountCheck),"请确认本机 WeLink 和工作台使用同一工号");
        register(user,challenge,"CLI");
    }

    private Instant register(Owner user,String digest,String source) {
        var until=Instant.now().plusSeconds(300);
        // One outstanding pairing challenge per account, even across different entry points.
        lockAccount(user.actor());
        db.update("delete from personal_device_code where username=?",user.actor());
        db.update("delete from team_device_code where username=?",user.actor());
        if (personal(user.tenant())) {
            db.update("""
                    insert into personal_device_code(username,session_version,token_hash,expires_at,meeting_source)
                    values (?,?,?,?,?)
                    """,user.actor(),user.session(),digest,time(until),source);
            return until;
        }
        db.update("""
                insert into team_device_code(tenant_id,username,member_version,session_version,token_hash,expires_at,meeting_source)
                values (?,?,?,?,?,?,?)
                """,user.tenant(),user.actor(),user.member(),user.session(),digest,time(until),source);
        return until;
    }
    @Transactional
    public Paired pair(Enrol request) {
        String code=blank(request.code()), name=blank(request.name());
        if (!enabled || !code.matches("[A-Z2-7]{20}")) throw invalid();
        if (!supported(request.meetingSource())) throw invalid();
        var caps=request.capabilities();
        var targets=request.targets()==null ? List.<String>of() : request.targets();
        check(!name.isEmpty() && name.length()<=60 && name.chars().noneMatch(Character::isISOControl),"请填写设备名");
        check(request.secret()!=null && request.secret().matches("[A-Za-z0-9_-]{43}"),"设备密钥格式无效");
        check(caps!=null && caps.size()<=3 && caps.containsAll(List.of("LIST","IMPORT"))
                && caps.stream().allMatch(s->s!=null && Set.of("LIST","IMPORT","SEND").contains(s))
                && new HashSet<>(caps).size()==caps.size(),"不支持该设备能力");
        check(targets.size()<=20 && targets.stream().allMatch(s->s!=null && s.matches("[A-Za-z0-9_-]{1,40}"))
                && new HashSet<>(targets).size()==targets.size() && caps.contains("SEND")==!targets.isEmpty(),"请核对发送目标");
        var digest=hash(code);
        var candidates=db.query("select * from team_device_code where token_hash=?",(r,i)->principal(r),digest);
        candidates.addAll(db.query("select username,session_version from personal_device_code where token_hash=?",
                (r,i)->new Owner(PERSONAL,r.getString(1),0,r.getInt(2)),digest));
        if (candidates.size()!=1) throw invalid();
        var user=candidates.getFirst();
        boolean privateScope=personal(user.tenant());
        boolean unified=Boolean.TRUE.equals(request.unified());
        if (privateScope && !unified) throw invalid();
        if (!privateScope) lock(user.tenant());
        lockAccount(user.actor());
        var now=Instant.now();
        // Consume the one-time code only when the local helper uses the source selected on the web.
        if (!valid(user)) throw invalid();
        int consumed=privateScope ? db.update("""
                delete from personal_device_code where token_hash=? and expires_at>? and meeting_source=?
                  and username=? and session_version=?
                """,digest,time(now),request.meetingSource(),user.actor(),user.session()) : db.update("""
                delete from team_device_code where token_hash=? and expires_at>? and meeting_source=?
                  and tenant_id=? and username=? and session_version=? and member_version=?
                """,digest,time(now),request.meetingSource(),user.tenant(),user.actor(),user.session(),user.member());
        if (consumed!=1) throw invalid();
        // tenantName remains on the wire for compatibility with installed clients.
        // The standard helper is always owned by the employee, regardless of entry point.
        if (unified) user=new Owner(PERSONAL,user.actor(),0,user.session());
        if (db.queryForObject("""
                select count(*) from team_device where tenant_id is not distinct from ? and username=? and state<>'REVOKED' and expires_at>?
                and member_version=? and session_version=?
                """,Long.class,storageTenant(user.tenant()),user.actor(),time(now),user.member(),user.session())>=5)
            throw new RateLimitException("已有五台设备，请先解除旧设备");
        String id=uuid(), secret=hash(request.secret());
        db.update("""
                insert into team_device(id,tenant_id,username,member_version,session_version,device_name,secret_hash,
                  capabilities,targets,state,created_at,expires_at,meeting_source,personal_owner)
                  values(?,?,?,?,?,?,?,?,?,'PENDING',?,?,?,?)
                """,id,storageTenant(user.tenant()),user.actor(),user.member(),user.session(),name,secret,
                json.writeValueAsString(caps),json.writeValueAsString(targets),time(now),time(now.plusSeconds(300)),
                request.meetingSource(),unified?user.actor():null);
        if (Boolean.TRUE.equals(request.unified())) db.update("""
                update team_device set browser_hash=?,meeting_enabled=false,send_enabled=false where id=?
                """,hash(browserKey(request.secret())),id);
        return new Paired(id,secret.substring(0,12).toUpperCase(Locale.ROOT),user.actor(),
                unified?"个人工作台":db.queryForObject("select name from team_tenant where id=?",String.class,user.tenant()));
    }
    List<Summary> list(Owner owner) {
        if (!valid(owner)) throw TeamDirectory.denied();
        return db.query("""
                select * from team_device where username=? and (tenant_id is null or tenant_id=?)
                order by case when state<>'REVOKED' and expires_at>? and (tenant_id is null or member_version=?) and session_version=?
                    then 0 else 1 end, created_at desc limit 20
                """,(r,i)->{
            var physical=device(r);
            String state=sameAccount(physical,owner) ? physical.state() : "REVOKED";
            var d=inContext(physical,owner);
            var seen=r.getTimestamp("last_seen");
            boolean removed="REVOKED".equals(state);
            String mode=r.getString("runtime_mode");
            boolean online=!removed && mode!=null && seen!=null && seen.toInstant().isAfter(Instant.now().minusSeconds(60));
            var report="ACTIVE".equals(state) && r.getString("update_status")!=null ?
                    json.readValue(r.getString("update_status"),TeamDeviceUpdate.class).view():null;
            String control=online && "LOGIN".equals(mode) && d.grants()!=null ?
                    d.updateCheck().control(report,Instant.now()):null;
            return new Summary(d.id(),r.getString("device_name"),state,removed ? "" : d.fingerprint(),
                    removed ? List.of() : d.allowed(), removed ? List.of() : d.targets(),
                    online,online ? mode : null,
                    seen==null ? null : seen.toInstant(),r.getTimestamp("created_at").toInstant(),d.expiresAt(),d.meetingSource(),removed ? null : d.grants(),removed ? List.of() : d.capabilities(),
                    report,control);
        },owner.actor(),owner.tenant(),time(Instant.now()),owner.member(),owner.session());
    }
    Device lookup(String id, boolean lock) {
        return db.query("select * from team_device where id=?"+(lock?" for update":""),(r,i)->device(r),id)
                .stream().findFirst().orElse(null);
    }
    Device owned(Owner owner, String id) {
        return project(lookup(id,true),owner);
    }
    Device authenticate(String header,boolean lock) {
        if (!enabled || header==null || !header.matches("Bearer [a-f0-9-]{36}\\.[A-Za-z0-9_-]{43}")) throw invalid();
        var d=lookup(header.substring(7,43),false);
        if (d==null || !d.fresh() || !MessageDigest.isEqual(d.digest().getBytes(StandardCharsets.US_ASCII),
                hash(header.substring(44)).getBytes(StandardCharsets.US_ASCII))) throw invalid();
        if (lock) d=lookup(d.id(),true);
        if (d==null || !d.fresh() || !valid(d.owner())) throw invalid();
        return d;
    }
    @Transactional
    public void requestUpdate(String tenant,String id,String fingerprint) {
        var device=owned(panelOwner(tenant),id);
        if (!device.fingerprint().equals(fingerprint)) throw TeamDirectory.denied();
        requestUpdate(device,null,null);
    }

    @Transactional
    public void requestLocalUpdate(String auth) {
        requestUpdate(authenticate(auth,true),null,null);
    }

    @Transactional
    public void requestInstall(String tenant,String id,String fingerprint,String offer,String published) {
        var device=owned(panelOwner(tenant),id);
        if (!device.fingerprint().equals(fingerprint)) throw TeamDirectory.denied();
        requestUpdate(device,Objects.requireNonNull(offer),published);
    }

    @Transactional
    public void requestLocalInstall(String auth,String offer,String published) {
        requestUpdate(authenticate(auth,true),Objects.requireNonNull(offer),published);
    }

    private TeamDeviceUpdate updateState(String id,Instant now,boolean requireOnline) {
        return db.queryForObject("select runtime_mode,last_seen,update_status from team_device where id=?",(r,n)->{
            var seen=r.getTimestamp("last_seen");
            if (requireOnline)
                check("LOGIN".equals(r.getString("runtime_mode")) && seen!=null && seen.toInstant().plusSeconds(60).isAfter(now),
                        "请先让这台电脑上的企业助手在后台联网运行。");
            String status=r.getString("update_status");
            return status==null?null:json.readValue(status,TeamDeviceUpdate.class);
        },id);
    }

    // Both requests signal the same worker, but only an explicit, digest-bound
    // install action writes consent. A recent check never delays confirmation.
    private void requestUpdate(Device d,String offer,String published) {
        if (!d.active() || d.grants()==null) throw TeamDirectory.denied();
        var now=Instant.now();
        var state=updateState(d.id(),now,true);
        var control=d.updateCheck().control(state==null?null:state.view(),now);
        check(control!=null,"此助手暂不支持立即检查，请确认已安装新版企业助手并开启登录自启。");
        if (offer!=null) {
            check(offer.equals(published) && !"PENDING".equals(control),"版本已变化或请求正在处理中，请刷新更新状态。");
            var approved=state.approve(offer,now);
            db.update("update team_device set update_status=? where id=?",json.writeValueAsString(approved),d.id());
        } else {
            if ("PENDING".equals(control)) return;
            check(!"BUSY".equals(control),"助手正在检查或安装更新，请等待本轮结束。");
            if ("COOLDOWN".equals(control)) throw new RateLimitException("刚刚已发起检查，请稍后重试。");
        }
        db.update("update team_device set update_check_id=?,update_check_at=? where id=?",uuid(),time(now),d.id());
        signal(d.id(),false);
    }

    // One transaction consumes the download on exactly one replica. The
    // installer can recheck that same release even after the worker stops.
    @Transactional
    public boolean permitUpdate(String auth,String published,String expected,boolean commit) {
        var d=authenticate(auth,true);
        if (!d.active()) throw invalid();
        if (published==null || d.grants()==null || (expected!=null && !expected.equals(published))) return false;
        var now=Instant.now();
        var state=updateState(d.id(),now,false);
        if (state==null || state.consent()==null || !state.consent().permits(published,now,commit)) return false;
        if (!commit && !d.updateCheck().supported()) return false;
        if (expected!=null) {
            if (commit) return false;
            db.update("update team_device set update_status=? where id=?",json.writeValueAsString(state.downloaded(now)),d.id());
        }
        return true;
    }

    record UpdatePoll(String updateCheck) {}

    // A long-running desktop command cannot claim another job. Keep only
    // its existing LOGIN session current; never revive STOPPED or lease work.
    @Transactional
    public UpdatePoll pollUpdate(String auth) {
        var d=authenticate(auth,true);
        if (!d.active() || d.grants()==null) throw invalid();
        var now=Instant.now();
        int updated=db.update("""
                update team_device set last_seen=?,update_check_supported=true
                where id=? and runtime_mode='LOGIN'
                """,time(now),d.id());
        return updated==1?new UpdatePoll(d.updateCheck().pending(now)):null;
    }

    // Only a paired, approved standard helper can read its own public status.
    // Neither this read nor a report counts as a heartbeat or consumes a request.
    @Transactional
    public TeamDeviceUpdate.Snapshot localUpdate(String auth) {
        var device=authenticate(auth,true);
        if (!device.active() || device.grants()==null) throw invalid();
        return db.queryForObject("select update_status,runtime_mode,last_seen from team_device where id=?",(r,n)->{
            var value=r.getString("update_status");
            var view=value==null?null:json.readValue(value,TeamDeviceUpdate.class).view();
            var seen=r.getTimestamp("last_seen");
            var now=Instant.now();
            boolean online="LOGIN".equals(r.getString("runtime_mode")) && seen!=null && seen.toInstant().plusSeconds(60).isAfter(now);
            return new TeamDeviceUpdate.Snapshot(view,online?device.updateCheck().control(view,now):null,online);
        },device.id());
    }

    @Transactional
    public TeamDeviceUpdate.View reportUpdate(String auth,Map<?,?> body,String published) {
        var device=authenticate(auth,true);
        if (!device.active() || device.grants()==null) throw invalid();
        var next=db.queryForObject("select update_status,runtime_mode,last_seen from team_device where id=?",(r,n)->{
            String previous=r.getString("update_status");
            var seen=r.getTimestamp("last_seen");
            return TeamDeviceUpdate.accept(previous==null?null:json.readValue(previous,TeamDeviceUpdate.class),
                    body,published,Instant.now(),seen!=null && "LOGIN".equals(r.getString("runtime_mode"))?seen.toInstant():null);
        },device.id());
        // An ordinary startup announcement must not acknowledge a queued check.
        if (Set.of("STARTED","UPDATED","RETAINED").contains(next.view().phase()))
            db.update("update team_device set update_status=? where id=?",json.writeValueAsString(next),device.id());
        else db.update("update team_device set update_status=?,update_check_id=null where id=?",
                json.writeValueAsString(next),device.id());
        return next.view();
    }

    /** Checking a grant must never refresh a heartbeat or take work from the queue. */
    @Transactional
    public String status(String authorization,boolean stopped) {
        var d=authenticate(authorization,stopped);
        if (stopped) {
            var state=updateState(d.id(),Instant.now(),false);
            // A pause cancels a pending request. Preserve only a downloaded
            // release during the installer's stop -> final recheck window.
            if (state!=null && state.consent()!=null && state.consent().downloadedAt()==null)
                db.update("update team_device set update_status=? where id=?",json.writeValueAsString(
                        new TeamDeviceUpdate(state.view(),state.pending(),null)),d.id());
            db.update("update team_device set runtime_mode=null,update_check_supported=false,update_check_id=null where id=?",d.id());
        }
        return d.state();
    }
    public String socketId(String header) { return authenticate(header,false).id(); }
    void signal(String id, boolean close) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                if (close) socket.closeDevice(id); else socket.wake(id);
            }
        });
    }
    void personalEvent(String key,String digest,String action,String device,String aggregate) {
        db.update("""
                insert into personal_device_event(username,request_id,request_hash,action,device_id,aggregate_id)
                values(?,?,?,?,?,?)
                """,directory.actor(),key,digest,action,device,aggregate);
    }
    void audit(String tenant,String id,String action) {
        var key=uuid();
        if (personal(tenant)) {
            personalEvent(key,"",action,id,id);
            return;
        }
        var detail=Map.of("device",id,"action",action);
        events.begin(tenant,key,detail);
        events.emit(tenant,key,"device",id,action,detail,List.of());
    }
    @Transactional
    public void approve(String tenant,String id,String fingerprint) {
        approve(tenant,id,fingerprint,null);
    }
    @Transactional
    public void approve(String tenant,String id,String fingerprint, Grants grants) {
        lockGrants(tenant);
        var d=owned(panelOwner(tenant),id);
        check(supported(d.meetingSource()),
                "旧版设备未标明会议来源，请拒绝并使用新版助手重新配对");
        check("PENDING".equals(d.state()) && d.fingerprint().equals(fingerprint),"请核对本机配对指纹和有效期");
        if (d.grants()!=null || grants!=null) saveGrants(d,grants);
        db.update("update team_device set state='ACTIVE',expires_at=? where id=?",time(Instant.now().plusSeconds(90L*86400)),id);
        audit(tenant,id,"DEVICE_APPROVED");
        signal(id,false);
    }
    // Separate secret domains. The browser never receives the device bearer.
    static String browserKey(String secret) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(("databuddy-browser-v1:"+secret).getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    Optional<Device> browserDevice(String actor,String digest) {
        if ((actor==null)==(digest==null)) throw invalid();
        return db.query("select * from team_device where browser_enabled=true and state='ACTIVE' and "
                        +(actor==null?"browser_hash=?":"username=?"),(r,i)->device(r),actor==null?digest:actor)
                .stream().filter(d->d.active() && d.grants()!=null && !"default".equalsIgnoreCase(d.owner().actor())
                        && valid(d.owner())).findFirst();
    }
    @Transactional
    public void permissions(String tenant,String id,String fingerprint,Grants grants) {
        lockGrants(tenant);
        var d=owned(panelOwner(tenant),id);
        check(d.active() && d.fingerprint().equals(fingerprint),"请刷新并核对设备");
        saveGrants(d,grants);
        signal(id,false);
    }
    private void saveGrants(Device d, Grants next) {
        var old=d.grants();
        check(old!=null && next!=null && next.version()==old.version(),"授权已变化，请刷新后重新选择");
        check(!next.send() || d.capabilities().contains("SEND"),"该设备未配置发送目标");
        if (next.browser()) {
            String actor=d.owner().actor();
            check(!"default".equalsIgnoreCase(actor),"请使用本人账号授权浏览器");
            check(browserDevice(actor,null).filter(x->!x.id().equals(d.id())).isEmpty(),
                    "本人已有其他电脑获准操作网页，请先在原设备关闭网页操作");
        }
        if (old.meetings() && !next.meetings()) {
            // A successful list is a short-lived capability. Turning meetings off
            // also invalidates old choices, even if the employee later opts back in.
            db.update("""
                    update team_device_job set listing='[]',payload='{}',expires_at=current_timestamp
                    where device_id=? and kind='LIST' and state='SUCCEEDED' and expires_at>current_timestamp
                    """,d.id());
            db.update("""
                    update team_device_binding set auto_enabled=false,auto_version=auto_version+1,scan_id=null
                    where device_id=? and auto_enabled=true
                    """,d.id());
        }
        for (var kind:d.capabilities()) {
            if ("SEND".equals(kind) ? next.send() : next.meetings()) continue;
            db.update("""
                    update team_device_job set state=case when kind='SEND' and state='RUNNING'
                    then 'UNCERTAIN' else 'CANCELLED' end,source_hash=null,payload='{}',lease_until=null
                    where device_id=? and kind=? and state in ('QUEUED','RUNNING')
                    """,d.id(),kind);
        }
        db.update("""
                update team_device set browser_enabled=?,meeting_enabled=?,send_enabled=?,grant_version=grant_version+1
                where id=?
                """,next.browser(),next.meetings(),next.send(),d.id());
        audit(d.owner().tenant(),d.id(),"DEVICE_GRANTS_"+(next.meetings()?"M":"")+(next.send()?"S":"")+(next.browser()?"B":""));
    }
    @Transactional
    public void revoke(String tenant,String id) {
        lock(tenant);
        owned(panelOwner(tenant),id);
        invalidate(id);
        audit(tenant,id,"DEVICE_REVOKED");
        signal(id,true);
    }
    private void invalidate(String id) {
        db.update("update team_device set state='REVOKED',secret_hash='',targets='[]',browser_hash=null,browser_enabled=false where id=?",id);
        db.update("delete from team_device_binding where device_id=?",id);
        db.update("delete from team_wetask_account where device_id=?",id);
        db.update("delete from team_wetask_device_account where device_id=?",id);
        db.update("delete from team_desktop_notice where device_id=?",id);
        db.update("""
                update team_device_job set state=case when kind='SEND' and state='RUNNING' then 'UNCERTAIN'
                  when state in ('RUNNING','QUEUED') then 'CANCELLED' else state end,
                  source_hash=case when state='SUCCEEDED' then source_hash else null end,
                  payload='{}',listing='[]',send_target='',receipt=''
                where device_id=?
                """,id);
    }
    @Scheduled(fixedDelay=60000)
    @Transactional
    public void expire() {
        var now=time(Instant.now());
        db.update("delete from team_device_code where expires_at<=?",now);
        db.update("delete from personal_device_code where expires_at<=?",now);
        var stale=db.queryForList("""
                select id from team_device d where d.state<>'REVOKED' and (d.expires_at<=? or not exists
                    (select 1 from user_account a where a.username=d.username and a.enabled=true
                    and a.session_version=d.session_version and (
                      (d.tenant_id is null and d.personal_owner=a.username and d.member_version=0)
                      or exists(select 1 from team_member m where m.username=a.username and m.tenant_id=d.tenant_id
                                and m.version=d.member_version and m.enabled=true))))
                order by d.id limit 100 for update
                """,String.class,now);
        for (var id:stale) { invalidate(id); signal(id,true); }
        db.update("delete from team_wetask_account where expires_at<=?",now);
        db.update("delete from team_wetask_device_account where expires_at<=?",now);
    }
}
