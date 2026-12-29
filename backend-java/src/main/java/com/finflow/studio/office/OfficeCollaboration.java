package com.finflow.studio.office;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.office.OfficeModels.CallbackRequest;
import com.finflow.studio.office.OfficeModels.SessionResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** An explicit grant for ONE native document, not the containing personal workspace. */
@RestController
@RequestMapping("/api/office/collaboration")
public class OfficeCollaboration {
    private final JdbcTemplate db;
    private final OfficeSessionService office;
    private final KnowledgeService files;
    private final DeliverableService outputs;
    private final TransactionTemplate tx;
    private final String secret;
    private final WebClient commands=WebClient.create();
    private final java.util.concurrent.atomic.AtomicBoolean draining=new java.util.concurrent.atomic.AtomicBoolean();

    public OfficeCollaboration(JdbcTemplate db,OfficeSessionService office,KnowledgeService files,
                               DeliverableService outputs,TransactionTemplate tx,
                               @Value("${finflow.office.jwt-secret:}") String secret) {
        this.db=db;
        this.office=office;
        this.files=files;
        this.outputs=outputs;
        this.tx=tx;
        this.secret=secret;
    }
    public record Person(String username,String displayName) {}
    public record Room(String id,String kind,String resourceId,String title,String tenant,String project,String projectName,
                       String owner,String ownerName,int version,int generation,Instant expiresAt,Instant updatedAt,
                       String state,boolean mine,List<Person> members) {}
    public record Inbox(boolean enabled,List<Room> rooms) {}
    public record Invite(String kind,String resourceId,int version,String tenant,String project,List<String> recipients,
                         Object confirmed) {}
    public record Close(Object confirmed) {}
    private record Source(String name,int version,long size,String checksum) {}
    private record Edit(String id,String kind,String resource,String title,String owner,String tenant,String project,
                        int version,int base,int generation,Instant expires,Instant updated,String state,long lastSave) {
        String key() {return key(generation);}
        String key(int n) {return "studio-"+id+"-"+n;}
    }
    private static final String MEMBER="""
        select 1 from team_member m join user_account u on u.username=m.username and u.enabled=true
        join team_project p on p.tenant_id=m.tenant_id and p.status='ACTIVE'
        where m.enabled=true and (m.username=p.owner or exists(select 1 from team_project_member pm
          where pm.tenant_id=p.tenant_id and pm.project_id=p.id and pm.username=m.username))
          and not exists(select 1 from team_wetask_binding w where w.tenant_id=p.tenant_id
            and w.project_id=p.id and w.removed)
        """;
    // Revoke the whole editing key if any participant loses access. The editor shares one live stream.
    private static final String VALID="""
        r.live_resource is not null and r.expires_at>current_timestamp and not exists(
         select 1 from office_live_member lm where lm.room_id=r.id and not exists(
        """+MEMBER+"""
          and lm.username=m.username and p.id=r.project_id and p.tenant_id=r.tenant_id))
        and exists(select 1 from project d where d.owner_id=r.owner_id and d.deleted=false and d.status='ACTIVE'
          and ((r.kind='files' and exists(select 1 from file_resource f where f.id=r.resource_id and f.project_id=d.id))
            or (r.kind='deliverables' and exists(select 1 from deliverable_resource f where f.id=r.resource_id and f.project_id=d.id))))
        """;
    public static String desktopCandidates() {
        return """
            select r.id as source_id,r.created_at as occurred from office_live r
            join office_live_member me on me.room_id=r.id and me.username=:actor
            where r.owner_id<>:actor and r.tenant_id in (:tenant) and r.state='ACTIVE' and
            """+VALID;
    }

    private static AccessDeniedException denied() {return new AccessDeniedException("共编已结束或你没有该原件的编辑权限");}
    private static String actor() {
        if (!ActorContext.isBound()) throw denied();
        return ActorContext.current();
    }
    private void enabled() {
        if (!office.readyForSharing()) throw new IllegalStateException("请先启用 ONLYOFFICE 并配置至少 32 位独立随机密钥");
    }
    @ModelAttribute void preventCache(HttpServletResponse response) {
        response.setHeader("Cache-Control","private, no-store");
        response.setHeader("Referrer-Policy","no-referrer");
    }

    @GetMapping("/people")
    public List<Person> people(@RequestParam String tenant,@RequestParam String project,
                               @RequestParam(defaultValue="") String q) {
        enabled();
        if (q.length()>100 || !eligible(tenant,project,actor())) throw denied();
        String query=q.strip().toLowerCase(Locale.ROOT);
        return db.query(MEMBER.replace("select 1 from team_member","select m.username,m.display_name from team_member")
                +" and p.tenant_id=? and p.id=? and m.username<>? order by m.display_name,m.username",
                (r,i)->new Person(r.getString(1),r.getString(2)),tenant,project,actor()).stream()
                .filter(p->(p.username()+" "+p.displayName()).toLowerCase(Locale.ROOT).contains(query)).toList();
    }
    private boolean eligible(String tenant,String project,String username) {
        return !db.queryForList(MEMBER+" and p.tenant_id=? and p.id=? and m.username=?",tenant,project,username).isEmpty();
    }

    private static final String SELECT="select r.* from office_live r where ";
    private Edit read(java.sql.ResultSet r,int row) throws java.sql.SQLException {
        return new Edit(r.getString("id"),r.getString("kind"),r.getString("resource_id"),r.getString("title"),
                r.getString("owner_id"),r.getString("tenant_id"),r.getString("project_id"),r.getInt("version"),
                r.getInt("base_version"),r.getInt("generation"),r.getTimestamp("expires_at").toInstant(),
                r.getTimestamp("updated_at").toInstant(),r.getString("state"),r.getLong("last_save"));
    }
    private Edit access(String id,String user,boolean lock) {
        enabled();
        return db.query(SELECT+" r.id=? and "+VALID+
                " and exists(select 1 from office_live_member me where me.room_id=r.id and me.username=?)"
                +(lock?" for update":""),this::read,id,user).stream().findFirst().orElseThrow(OfficeCollaboration::denied);
    }

    private Room describe(Edit e) {
        String name=db.queryForObject("select name from team_project where tenant_id=? and id=?",String.class,e.tenant,e.project);
        var members=db.query("""
            select m.username,m.display_name from office_live_member lm join team_member m
              on m.username=lm.username and m.tenant_id=? where lm.room_id=? order by m.username
            """,(r,i)->new Person(r.getString(1),r.getString(2)),e.tenant,e.id);
        String ownerName=members.stream().filter(p->p.username.equals(e.owner)).findFirst().orElseThrow(OfficeCollaboration::denied).displayName;
        return new Room(e.id,e.kind,e.resource,e.title,e.tenant,e.project,name,e.owner,ownerName,e.version,e.generation,
                e.expires,e.updated,e.state,e.owner.equals(actor()),members);
    }
    @GetMapping public Inbox list() {
        if (!office.readyForSharing()) return new Inbox(false,List.of());
        var rows=db.query(SELECT+"""
             r.id in (select room_id from office_live_member where username=?) and
             """+VALID+" order by r.updated_at desc,r.id",this::read,actor());
        return new Inbox(true,rows.stream().map(this::describe).toList());
    }
    @GetMapping("/{id}") public Room room(@PathVariable String id) {
        return describe(access(id,actor(),false));
    }

    private Source source(String kind,String id,boolean lock) {
        if (!"files".equals(kind) && !"deliverables".equals(kind)) throw denied();
        if (lock) {
            String table="files".equals(kind)?"file_resource":"deliverable_resource";
            if (db.queryForList("select id from "+table+" where id=? for update",id).isEmpty()) throw denied();
        }
        if ("files".equals(kind)) {
            var f=files.get(id);
            if (Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from technical_artifact where resource_id=?)",
                    Boolean.class,id))) throw denied();
            return new Source(f.name(),f.currentVersion(),f.sizeBytes(),f.checksum());
        }
        var d=outputs.get(id);
        return new Source(d.name()+"."+d.format().toLowerCase(Locale.ROOT),d.currentVersion(),d.sizeBytes(),d.checksum());
    }

    @PostMapping public Room open(@RequestBody Invite input) {
        enabled();
        String owner=actor();
        if (input==null || !Boolean.TRUE.equals(input.confirmed) || input.resourceId==null || input.version<1 ||
                input.recipients==null || input.recipients.isEmpty() || input.recipients.size()>20 ||
                input.recipients.stream().anyMatch(n->n==null || n.isBlank() || n.equals(owner))
                || input.recipients.stream().distinct().count()!=input.recipients.size())
            throw new IllegalArgumentException("请核对原件和 1 至 20 位受邀同事后确认");
        return tx.execute(s->{
            if (!eligible(input.tenant,input.project,owner)) throw denied();
            Source original=source(input.kind,input.resourceId,true);
            if (!original.name.toLowerCase(Locale.ROOT).matches(".*[.](docx|xlsx|pptx)") || original.size>office.limit())
                throw new IllegalArgumentException("请使用在线编辑范围内的 DOCX、XLSX 或 PPTX 原件");
            if (original.version!=input.version) throw new IllegalStateException("文档已有新版，请重新核对后邀请");
            String ref=input.kind+"/"+input.resourceId;
            var live=db.query(SELECT+" r.live_resource=?",this::read,ref);
            var participants=new ArrayList<>(input.recipients);
            participants.add(owner);
            for (String member:input.recipients) if (!eligible(input.tenant,input.project,member)) throw denied();
            if (!live.isEmpty()) {
                var old=live.getFirst();
                if (old.owner.equals(owner) && old.project.equals(input.project) && old.tenant.equals(input.tenant)
                        && new HashSet<>(db.queryForList("select username from office_live_member where room_id=?",String.class,old.id))
                        .equals(new HashSet<>(participants))) return room(old.id);
                throw new IllegalStateException("已有共编，请先核对并结束原共编");
            }
            String id=UUID.randomUUID().toString();
            db.update("""
                insert into office_live(id,kind,resource_id,live_resource,title,owner_id,tenant_id,project_id,
                    version,base_version,generation,state,expires_at)
                values(?,?,?,?,?,?,?,?,?,?,1,'ACTIVE',current_timestamp+interval '8' hour)
                """,id,input.kind,input.resourceId,ref,original.name,owner,input.tenant,input.project,original.version,original.version);
            for (String username:participants)
                db.update("insert into office_live_member(room_id,username) values(?,?)",id,username);
            return room(id);
        });
    }

    private String ticket(Edit e,String purpose) {
        return JWT.create().withIssuer("studio-office-live").withAudience(purpose).withSubject(actor())
                .withClaim("room",e.id).withClaim("generation",e.generation)
                .withExpiresAt(e.expires).sign(Algorithm.HMAC256(secret));
    }
    private record Claim(String user,int generation) {}
    private Claim verify(String id,String ticket,String purpose) {
        enabled();
        try {
            var jwt=JWT.require(Algorithm.HMAC256(secret)).withIssuer("studio-office-live").withAudience(purpose)
                    .withClaim("room",id).build().verify(ticket);
            return new Claim(jwt.getSubject(),jwt.getClaim("generation").asInt());
        } catch (Exception invalid) { throw denied(); }
    }

    @PostMapping("/{id}/session")
    public SessionResponse join(@PathVariable String id) {
        var e=access(id,actor(),false);
        if ("CONFLICT".equals(e.state)) throw new IllegalStateException("原件已被其他工作更新，请结束共编并核对新版");
        if (!"ACTIVE".equals(e.state)) throw new IllegalStateException("保存状态异常，请核对已保存版本并结束共编");
        String name=describe(e).members.stream().filter(m->m.username.equals(actor())).findFirst()
                .orElseThrow(OfficeCollaboration::denied).displayName;
        try (var ignored=ActorContext.bind(e.owner)) {
            if (source(e.kind,e.resource,false).version!=e.version)
                throw new IllegalStateException("原件已更新，请结束共编并核对新版");
        }
        String root=office.apiBase()+"/api/office/collaboration/"+id;
        return office.editor(e.title,root+"/content?ticket="+ticket(e,"content"),
                root+"/callback?ticket="+ticket(e,"callback"),e.resource,"edit",e.key(),e.generation,name);
    }

    @GetMapping("/{id}/content")
    public void content(@PathVariable String id,@RequestParam String ticket,HttpServletResponse response) throws IOException {
        var claim=verify(id,ticket,"content");
        var e=access(id,claim.user,false);
        if (claim.generation!=e.generation || "CONFLICT".equals(e.state)) throw denied();
        try (var ignored=ActorContext.bind(e.owner)) {
            if (source(e.kind,e.resource,false).version!=e.version) throw denied();
            var path="files".equals(e.kind)?files.filePath(e.resource,e.base):outputs.path(e.resource,e.base);
            OfficeController.writeContent(new OfficeSessionService.ContentResource(path,e.title,"application/octet-stream"),response);
        }
    }
    private static String sha(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException failure) {throw new IllegalStateException("文件摘要不可用");}
    }

    @PostMapping("/{id}/callback")
    public Map<String,Integer> callback(@PathVariable String id,@RequestParam String ticket,
                                        @RequestBody CallbackRequest request,HttpServletRequest headers) {
        return receive(id,ticket,request,OfficeController.authorization(headers));
    }

    private boolean received(String id,int generation,String receipt) {
        return !db.queryForList("select 1 from office_live_receipt where room_id=? and generation=? and receipt=?",
                id,generation,receipt).isEmpty();
    }

    Map<String,Integer> receive(String id,String ticket,CallbackRequest request,String authorization) {
        var claim=verify(id,ticket,"callback");
        var e=access(id,claim.user,false);
        var stamp=office.verifyProof(request,authorization,e.key(claim.generation),true);
        int status=request.status();
        var ok=Map.of("error",0);
        // The document server retries on transport loss. Record successful transitions atomically
        // with the original's version, so retries need neither a valid download URL nor a new version.
        String fingerprint=sha((request.key()+"\n"+status+"\n"+Objects.toString(request.url(),"")).getBytes(StandardCharsets.UTF_8));
        if (received(id,claim.generation,fingerprint)) return ok;
        if (e.generation!=claim.generation || "CONFLICT".equals(e.state)) throw denied();
        if (status==1) return ok;
        if (status==3 || status==7) { failed(e); return ok; }
        if (status!=2 && status!=4 && status!=6) throw new IllegalArgumentException("未知编辑状态");
        // Do not hold a database lock while the document server streams the attachment.
        try {
            byte[] bytes=status==4?null:office.downloadEdited(request.url());
            String hash=bytes==null?"":"sha256:"+sha(bytes);
            if (bytes!=null) validatePackage(bytes,e.title);
            var accepted=tx.execute(s->{
                var live=access(id,claim.user,true);
                if (received(id,claim.generation,fingerprint)) return true;
                if (live.generation!=claim.generation || "CONFLICT".equals(live.state)) throw denied();
                try (var ignored=ActorContext.bind(live.owner)) {
                    var f=source(live.kind,live.resource,true);
                    if (f.version!=live.version) {
                        db.update("update office_live set state='CONFLICT',drop_pending=true,updated_at=current_timestamp where id=?",id);
                        return false;
                    }
                    if (stamp>0 && stamp<live.lastSave) {
                        if (status==6) return true;
                        failed(live);
                        return false;
                    }
                    int version=f.version;
                    if (bytes!=null && !hash.equals(f.checksum)) {
                        version="files".equals(live.kind)?files.createTextVersion(live.resource,version,bytes).currentVersion()
                                :outputs.createEditedVersion(live.resource,version,bytes).currentVersion();
                    }
                    boolean last=status==2 || status==4;
                    db.update("""
                        update office_live set version=?,base_version=?,generation=?,last_save=?,state='ACTIVE',
                            updated_at=current_timestamp where id=?
                        """,version,last?version:live.base,last?live.generation+1:live.generation,
                            last?0:Math.max(stamp,live.lastSave),id);
                    db.update("insert into office_live_receipt(room_id,generation,receipt,version) values(?,?,?,?)",
                            id,claim.generation,fingerprint,version);
                    return true;
                }
            });
            return Boolean.TRUE.equals(accepted)?ok:Map.of("error",1);
        } catch (AccessDeniedException denied) { throw denied; }
        catch (RuntimeException saveFailure) {
            failed(e);
            return Map.of("error",1);
        }
    }

    private void failed(Edit e) {
        db.update("""
                update office_live set state='ERROR',updated_at=current_timestamp
                where id=? and generation=? and version=? and state='ACTIVE'
                """,e.id,e.generation,e.version);
    }

    // Reject server error pages, wrong formats and truncated packages before publishing a version.
    private static void validatePackage(byte[] bytes,String title) {
        String entry=switch(title.substring(title.lastIndexOf('.')+1).toLowerCase(Locale.ROOT)) {
            case "docx" -> "word/document.xml";
            case "xlsx" -> "xl/workbook.xml";
            case "pptx" -> "ppt/presentation.xml";
            default -> throw denied();
        };
        // ZipInputStream stops after local entries even if the entire central directory is missing.
        boolean complete=false;
        for (int i=bytes.length-22;i>=Math.max(0,bytes.length-65557);i--) {
            if (bytes[i]==0x50 && bytes[i+1]==0x4b && bytes[i+2]==5 && bytes[i+3]==6
                    && i+22+(bytes[i+20]&255)+((bytes[i+21]&255)<<8)==bytes.length) {
                complete=true;
                break;
            }
        }
        if (!complete) throw new IllegalArgumentException("编辑器返回的 Office 文件不完整");
        boolean types=false,main=false;
        try (var zip=new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(bytes))) {
            byte[] buffer=new byte[8192];
            long total=0;
            int entries=0;
            for (var item=zip.getNextEntry();item!=null;item=zip.getNextEntry()) {
                if (++entries>100000) throw new IOException();
                int n;long length=0;
                while ((n=zip.read(buffer))!=-1) {
                    length+=n;
                    if ((total+=n)>2147483648L) throw new IOException();
                }
                if (length>0 && entry.equals(item.getName())) main=true;
                if (length>0 && "[Content_Types].xml".equals(item.getName())) types=true;
            }
            if (!types || !main) throw new IOException();
        } catch (IOException invalid) { throw new IllegalArgumentException("编辑器未返回完整的 Office 文件"); }
    }

    @PostMapping("/{id}/close")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void close(@PathVariable String id,@RequestBody Close input) {
        if (input==null || !Boolean.TRUE.equals(input.confirmed)) throw new IllegalArgumentException("请确认结束共编");
        int n=db.update("""
                update office_live set state='CLOSED',live_resource=null,drop_pending=true,updated_at=current_timestamp
                where id=? and owner_id=? and live_resource is not null
                """,id,actor());
        if (n==0 && db.queryForList("select 1 from office_live where id=? and owner_id=? and state='CLOSED'",id,actor()).isEmpty())
            throw denied();
        if (n>0) drop(id);
    }

    // Invalidate before contacting the engine. Retry pending disconnects after outages.
    @Scheduled(fixedDelay=10000,initialDelay=12000)
    void expire() {
        db.update("""
            update office_live set state='CLOSED',live_resource=null,drop_pending=true,updated_at=current_timestamp
            where live_resource is not null and id not in (select r.id from office_live r where
            """+VALID+")");
        // A slow/offline Document Server must not block the scheduler used by other work.
        if (office.readyForSharing() && !draining.get()) {
            var pending=db.queryForList("select id from office_live where drop_pending=true order by updated_at limit 16",String.class);
            if (!pending.isEmpty() && draining.compareAndSet(false,true)) Thread.startVirtualThread(()->{
                try { pending.forEach(this::drop); }
                finally { draining.set(false); }
            });
        }
        db.update("delete from office_live where state='CLOSED' and updated_at<current_timestamp-interval '30' day");
    }
    public record Save(int generation) {}
    @PostMapping("/{id}/save")
    public Map<String,String> forceSave(@PathVariable String id,@RequestBody Save input) {
        var e=access(id,actor(),false);
        if (input==null || input.generation!=e.generation || !"ACTIVE".equals(e.state))
            throw new IllegalStateException("编辑会话已变化，请先查看当前版本");
        int claimed=db.update("""
            update office_live set save_requested_at=current_timestamp where id=? and generation=?
              and state='ACTIVE' and expires_at>current_timestamp and
              (save_requested_at is null or save_requested_at<current_timestamp-interval '3' second)
            """,id,e.generation);
        if (claimed!=1) throw new IllegalStateException("刚请求过保存，请稍后刷新状态");
        int code=command(Map.of("c","forcesave","key",e.key()));
        return switch(code) {
            case 0 -> Map.of("status","QUEUED");
            case 4 -> Map.of("status","NO_CHANGE");
            default -> throw new IllegalStateException("编辑器未接受保存请求，请保持页面打开并核对连接");
        };
    }

    private int command(Map<String,Object> body) {
        var token=JWT.create().withPayload(body).withExpiresAt(Instant.now().plusSeconds(60))
                .sign(Algorithm.HMAC256(secret));
        var payload=new LinkedHashMap<>(body);
        payload.put("token",token);
        try {
            var result=commands.post().uri(office.internalBase()+"/coauthoring/CommandService.ashx")
                    .bodyValue(payload).retrieve().bodyToMono(Map.class).block(Duration.ofSeconds(5));
            if (result!=null && result.get("error") instanceof Number n) return n.intValue();
        } catch (RuntimeException ignored) { }
        return -1;
    }

    private void drop(String id) {
        var pending=db.query(SELECT+" r.id=? and r.drop_pending=true",this::read,id);
        if (pending.isEmpty() || !office.readyForSharing()) return;
        var e=pending.getFirst();
        try {
            var users=db.queryForList("select username from office_live_member where room_id=?",String.class,id);
            Map<String,Object> body=Map.of("c","drop","key",e.key(),"users",users);
            if (Set.of(0,1).contains(command(body)))
                db.update("update office_live set drop_pending=false where id=? and generation=?",id,e.generation);
        } catch (RuntimeException unavailable) {
            // No authorization is restored. Leave the durable disconnection request pending.
        }
    }
}
