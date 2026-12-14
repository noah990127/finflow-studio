package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static com.finflow.studio.teamops.TeamDirectory.*;
import static com.finflow.studio.teamops.TeamReportSources.*;

/** Report rights are an intersection, never a way to share previously private records.
 * Only the independent reviewer's explicit approval makes a snapshot visible in recipients' inboxes. */
@RestController
@RequestMapping("/api/teamops/{tenant}/publications")
@Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
public class TeamPublications {
    public record Search(String projectId, String q, int days, Kind kind, int page) {}
    public record Submit(List<Key> keys, String reviewer, List<String> readers, String requestId,
                         @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed) {}
    public enum Action { PUBLISH, REJECT, WITHDRAW, READ }
    public record Command(Action action, String requestId,
                          @JsonDeserialize(using=TeamDecisions.Confirmation.class) boolean confirmed) {}
    public record Receipt(String id) {}
    public record Person(String username, String displayName) {}
    public record Counts(long pending, long unread) {}
    public enum Folder { REVIEW, RECEIVED, SENT }
    public record Entry(String id, String status, Instant createdAt, Instant updatedAt, boolean unread) {}
    public record Page(List<Entry> items, long total) {}
    public record Report(String id, String status, String author, String reviewer, List<String> readers,
                         Instant createdAt, Instant updatedAt, List<Fact> facts, Metrics metrics, List<Action> actions) {}
    private record Change(String id,Command command) {}
    private record Stored(String id,String author,String reviewer,String status,Instant created,Instant updated,
                          List<Fact> facts,List<String> readers) {
        List<Key> keys() { return facts.stream().map(Fact::key).toList(); }
        boolean pending() { return status.equals("PENDING"); }
        boolean published() { return status.equals("PUBLISHED"); }
        boolean participant(String actor) { return actor.equals(author) || actor.equals(reviewer); }
        List<Action> actions(String actor) {
            if (actor.equals(author)) return pending() || published() ? List.of(Action.WITHDRAW) : List.of();
            if (actor.equals(reviewer)) return pending() ? List.of(Action.PUBLISH,Action.REJECT)
                    : published() ? List.of(Action.WITHDRAW) : List.of();
            return published() && readers.contains(actor) ? List.of(Action.READ) : List.of();
        }
    }

    private final JdbcClient db;
    private final TeamDirectory directory;
    private final TeamEvents events;
    private final TeamReportSources sources;
    private final ObjectMapper json;

    public TeamPublications(JdbcClient db, TeamDirectory directory, TeamEvents events, TeamReportSources sources,
                            ObjectMapper json) {
        this.db=db;
        this.directory=directory;
        this.events=events;
        this.sources=sources;
        this.json=json;
    }

    // Search terms stay out of access-log URLs.
    @PostMapping("/search")
    public Result search(@PathVariable String tenant, @RequestBody Search input) {
        return sources.search(directory.scope(tenant),input.projectId,input.q,input.days,input.kind,input.page);
    }

    @PostMapping("/validate")
    public void validate(@PathVariable String tenant, @RequestBody List<Key> keys) {
        var scope=directory.scope(tenant);
        if (keys.isEmpty() || keys.size()>50) throw new IllegalArgumentException("简报引用条数无效");
        // At most 30 selected + four visible sections of 5 rows.
        for (int offset=0;offset<keys.size();offset+=30)
            sources.load(scope,keys.subList(offset,Math.min(offset+30,keys.size())),false,false);
    }

    @PostMapping("/reviewers")
    public List<Person> reviewers(@PathVariable String tenant, @RequestBody List<Key> keys) {
        var scope=directory.scope(tenant);
        var facts=sources.load(scope,keys,false,true);
        // Intersect the managers for each distinct area before evaluating the separate meeting ACL.
        record Area(String unit,String project) {}
        var areas=facts.stream().map(f->new Area(f.unitId(),f.projectId())).distinct().toList();
        Set<String> reviewers=null;
        for (var a:areas) {
            var people=directory.recipients(tenant,a.unit,a.project);
            if (reviewers==null) reviewers=new HashSet<>(people);
            else reviewers.retainAll(people);
        }
        if (reviewers==null || reviewers.isEmpty()) return List.of();
        reviewers.remove(scope.actor());
        var meetings=keys.stream().filter(k -> k.kind()==Kind.MEETING).map(Key::id).toList();
        if (!meetings.isEmpty()) reviewers.retainAll(db.sql("""
                select username from (
                    select username,meeting_id from team_meeting_participant where tenant_id=:tenant and meeting_id in (:ids)
                    union select host,id from team_meeting where tenant_id=:tenant and id in (:ids)
                ) participants group by username having count(*)=:size
                """).param("tenant",tenant).param("ids",meetings).param("size",meetings.size()).query(String.class).set());
        if (reviewers.isEmpty()) return List.of();
        return db.sql("""
                select username,display_name from team_member where tenant_id=:tenant and username in (:ids)
                order by display_name,username
                """).param("tenant",tenant).param("ids",reviewers)
                .query((r,n)->new Person(r.getString(1),r.getString(2))).list();
    }

    // Re-evaluate access as each target. Only read checks are performed under this temporary binding.
    private void requireAccess(String tenant, String user, List<Key> keys, boolean reviewer) {
        try (var ignored=ActorContext.bind(user)) {
            sources.load(directory.scope(tenant),keys,reviewer,false);
        } catch (AccessDeniedException denied) {
            throw new AccessDeniedException(reviewer ? "审核人须有全部来源的管理权和阅读权" : "有人无权查看全部来源，请调整人员或减少引用");
        }
    }

    private void checkAudience(Scope scope, List<Key> keys, String reviewer, List<String> readers) {
        if (scope.actor().equals(reviewer) || readers.contains(scope.actor()))
            throw new IllegalArgumentException("不能自行审核或给自己发简报");
        var visible=directory.directory(scope).members().stream().filter(Member::enabled)
                .map(Member::username).collect(Collectors.toSet());
        if (readers.stream().anyMatch(u -> !u.equals(reviewer) && !visible.contains(u))) throw denied();
        requireAccess(scope.tenant(),reviewer,keys,true);
        for (var user:readers) if (!user.equals(reviewer)) requireAccess(scope.tenant(),user,keys,false);
    }

    @PostMapping
    @Transactional
    public Receipt submit(@PathVariable String tenant, @RequestBody Submit input) {
        if (!input.confirmed) throw new IllegalArgumentException("请确认审核人、收件人和简报内容");
        var prior=events.begin(tenant,input.requestId,input);
        var scope=directory.scope(tenant);
        if (prior!=null) return new Receipt(prior);
        String reviewer=TaskRules.required(input.reviewer,64,"审核人");
        var readers=TaskRules.ids(input.readers);
        if (readers.isEmpty() || readers.size()>20 || readers.size()!=input.readers.size())
            throw new IllegalArgumentException("请选择 1 至 20 位不同的收件人");
        var facts=sources.load(scope,input.keys,false,true);
        checkAudience(scope,input.keys,reviewer,readers);
        String id=UUID.randomUUID().toString();
        var now=Timestamp.from(Instant.now());
        db.sql("""
            insert into team_publication(tenant_id,id,author,reviewer,status,facts_json,created_at,updated_at)
            values (?,?,?,?,'PENDING',?,?,?)
            """).params(tenant,id,scope.actor(),reviewer,json.writeValueAsString(facts),now,now).update();
        for (var user:readers) db.sql("insert into team_publication_reader(tenant_id,publication_id,username) values(?,?,?)")
                .params(tenant,id,user).update();
        events.emit(tenant,input.requestId,"publication",id,"SUBMIT",Map.of("references",facts.size(),"readers",readers.size()),List.of());
        return new Receipt(id);
    }

    private Stored stored(Scope scope, String id) {
        var readers=db.sql("""
                select username from team_publication_reader where tenant_id=? and publication_id=? order by username
                """).params(scope.tenant(),id).query(String.class).list();
        var p=db.sql("select * from team_publication where tenant_id=? and id=?")
                .params(scope.tenant(),id).query((r,n)->new Stored(id,r.getString("author"),r.getString("reviewer"),
                        r.getString("status"),r.getTimestamp("created_at").toInstant(),r.getTimestamp("updated_at").toInstant(),
                        Arrays.asList(json.readValue(r.getString("facts_json"),Fact[].class)),readers))
                .optional().orElseThrow(TeamDirectory::denied);
        if (!p.participant(scope.actor()) && !(p.published() && p.readers.contains(scope.actor()))) throw denied();
        return p;
    }

    @GetMapping("/{id}")
    public Report detail(@PathVariable String tenant, @PathVariable String id) {
        var scope=directory.scope(tenant);
        var p=stored(scope,id);
        sources.load(scope,p.keys(),p.reviewer.equals(scope.actor()),false);
        return new Report(id,p.status,p.author,p.reviewer,p.participant(scope.actor()) ? p.readers : List.of(),
                p.created,p.updated,p.facts,sources.metrics(p.facts,p.created),p.actions(scope.actor()));
    }

    @PostMapping("/{id}")
    @Transactional
    public Receipt act(@PathVariable String tenant, @PathVariable String id, @RequestBody Command input) {
        if (input.action==null || !input.confirmed) throw new IllegalArgumentException("请明确确认操作");
        var prior=events.begin(tenant,input.requestId,new Change(id,input));
        var scope=directory.scope(tenant);
        var p=stored(scope,id);
        if (prior!=null) return new Receipt(prior);
        if (!p.actions(scope.actor()).contains(input.action)) throw denied();
        var now=Timestamp.from(Instant.now());
        if (input.action==Action.READ) {
            // A revoked reader can dismiss the opaque envelope, never access the snapshot.
            db.sql("""
                    update team_publication_reader set read_at=? where tenant_id=? and publication_id=? and username=? and read_at is null
                    """).params(now,tenant,id,scope.actor()).update();
        } else {
            if (input.action==Action.PUBLISH) {
                var fresh=sources.load(scope,p.keys(),true,true);
                if (!fresh.equals(p.facts)) throw new IllegalStateException("引用内容已变化，请退回重新生成");
                try (var ignored=ActorContext.bind(p.author)) {
                    var author=directory.scope(tenant);
                    sources.load(author,p.keys(),false,false);
                    checkAudience(author,p.keys(),p.reviewer,p.readers);
                }
            }
            String status=switch (input.action) {
                case PUBLISH -> "PUBLISHED";
                case REJECT -> "REJECTED";
                case WITHDRAW -> "WITHDRAWN";
                default -> throw new IllegalStateException("操作无效");
            };
            db.sql("update team_publication set status=?,updated_at=? where tenant_id=? and id=?")
                    .params(status,now,tenant,id).update();
            if (input.action==Action.PUBLISH && p.readers.contains(scope.actor()))
                db.sql("update team_publication_reader set read_at=? where tenant_id=? and publication_id=? and username=?")
                        .params(now,tenant,id,scope.actor()).update();
        }
        // The recipient table doubles as the inbox. Never enqueue report text, links or names for email.
        events.emit(tenant,input.requestId,input.action==Action.READ?"notice":"publication",id,
                input.action.name(),Map.of(),List.of());
        return new Receipt(id);
    }

    private static final String RECEIVED="""
            from team_publication p join team_publication_reader r on p.tenant_id=r.tenant_id and p.id=r.publication_id
            where p.tenant_id=:tenant and r.username=:actor and p.status='PUBLISHED'
            """;

    @GetMapping("/counts")
    public Counts counts(@PathVariable String tenant) {
        var actor=directory.scope(tenant).actor();
        long pending=db.sql("select count(*) from team_publication where tenant_id=? and reviewer=? and status='PENDING'")
                .params(tenant,actor).query(Long.class).single();
        long unread=db.sql("select count(*) "+RECEIVED+" and r.read_at is null")
                .param("tenant",tenant).param("actor",actor).query(Long.class).single();
        return new Counts(pending,unread);
    }

    // Only opaque envelope metadata is paginated. The full source ACL is checked again on every open.
    @GetMapping
    public Page list(@PathVariable String tenant, @RequestParam Folder folder, @RequestParam int page) {
        var actor=directory.scope(tenant).actor();
        if (page<1) throw new IllegalArgumentException("请检查页码");
        String from=switch (folder) {
            case RECEIVED -> RECEIVED;
            case REVIEW -> "from team_publication p where p.tenant_id=:tenant and p.reviewer=:actor";
            case SENT -> "from team_publication p where p.tenant_id=:tenant and p.author=:actor";
        };
        long total=db.sql("select count(*) "+from).param("tenant",tenant).param("actor",actor).query(Long.class).single();
        String unread=folder==Folder.RECEIVED?"r.read_at is null":"false";
        String priority=folder==Folder.REVIEW?"p.status='PENDING'":unread;
        var rows=db.sql("select p.id,p.status,p.created_at,p.updated_at,"+unread+" as unread "+from+
                " order by case when "+priority+" then 0 else 1 end,p.updated_at desc,p.id limit 10 offset :offset")
                .param("tenant",tenant).param("actor",actor).param("offset",(page-1L)*10)
                .query((r,n)->new Entry(r.getString(1),r.getString(2),r.getTimestamp(3).toInstant(),
                        r.getTimestamp(4).toInstant(),r.getBoolean(5))).list();
        return new Page(rows,total);
    }
}
