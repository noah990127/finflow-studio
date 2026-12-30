package com.finflow.studio.teamops;

import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.workspace.ResourceVisibilityService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TeamDirectory.*;
import static com.finflow.studio.teamops.TaskRules.*;

/** A task can receive a bounded, independently readable copy of each selected personal output. */
@Service
public class TeamEvidence {
    // Private picker only. No DTO returned to the task audience includes either source identifier.
    public record Output(String projectId, String projectName, String resourceId, String name,
                         String format, int version, long sizeBytes, String checksum) {}
    public record Outputs(List<Output> items, boolean hasMore) {}
    record Snapshot(Output source, byte[] bytes, boolean delegated) {}
    record Download(Attachment attachment, byte[] bytes) {}

    private final JdbcClient jdbc;
    private final TeamDirectory directory;
    private final TaskQuery tasks;
    private final ProjectService projects;
    private final DeliverableService deliverables;
    private final ResourceVisibilityService visibility;

    public TeamEvidence(JdbcClient jdbc, TeamDirectory directory, TaskQuery tasks, ProjectService projects,
                        DeliverableService deliverables, ResourceVisibilityService visibility) {
        this.jdbc = jdbc;
        this.directory = directory;
        this.tasks = tasks;
        this.projects = projects;
        this.deliverables = deliverables;
        this.visibility = visibility;
    }

    // The OUTPUT projection in WorkspaceResourceService comes solely from deliverable_resource.
    // Do not follow URLs, knowledge files, workflow bindings, or shared-work grants.
    private static final String SELECT = """
            select p.id as project_id,p.name as project_name,r.id,r.name,r.format,r.current_version,
                   v.size_bytes,v.checksum,v.source_spec_json
            from project p join deliverable_resource r on p.id=r.project_id
            join deliverable_version v on v.resource_id=r.id and v.version_number=r.current_version
            where p.id=:project and p.owner_id=:actor and p.deleted=false and p.status='ACTIVE' and r.status='READY'
              and r.format in ('pdf','docx','pptx','xlsx','csv') and v.size_bytes between 1 and 10485760
              and not exists (select 1 from technical_artifact a where a.project_id=p.id and a.resource_id=r.id)
            """;

    // A task-bound file can only leave via the authorized delegation. Enforce this against
    // raw command submissions and exact reimports, not just the picker.
    private static final String GENERIC = """
            and not exists (select 1 from assistant_crew_delivery d
                where d.owner_id=p.owner_id and d.checksum=v.checksum
                and (d.bound_task=true or d.state not in ('CLEAR','VERIFIED')))
            """;
    private static final String DELEGATED = """
            and not exists (select 1 from assistant_crew_delivery d
                where d.owner_id=p.owner_id and d.checksum=v.checksum and d.state not in ('CLEAR','VERIFIED'))
            """;

    private static Optional<Output> candidate(ResultSet rs, int n) throws SQLException {
        var name = rs.getString("name");
        if (!TeamEvidencePolicy.shareable(name, rs.getString("source_spec_json"))) return Optional.empty();
        return Optional.of(new Output(rs.getString("project_id"),rs.getString("project_name"),rs.getString("id"),
                name,rs.getString("format"),rs.getInt("current_version"),rs.getLong("size_bytes"),rs.getString("checksum")));
    }

    @Transactional(readOnly = true)
    public Outputs outputs(String tenant, String taskId, String projectId, String search, int page) {
        var scope = directory.scope(tenant);
        var task = tasks.get(scope,taskId);
        if (!task.actions.contains("PROGRESS") && !task.actions.contains("SUBMIT")) throw denied();
        if (page < 1 || page > 100_000) throw new IllegalArgumentException("无效的页码");
        var project = projects.get(required(projectId,64,"个人项目"));
        var hidden = visibility.internalIds(project.id());
        var term = text(search, 120, "关键词").toLowerCase(Locale.ROOT)
                .replace("!", "!!").replace("%", "!%").replace("_", "!_");
        var pageRows = jdbc.sql(SELECT + GENERIC + """
                and lower(r.name) like :q escape '!' order by r.updated_at desc,r.id limit 21 offset :offset
                """).param("project", project.id()).param("actor", scope.actor()).param("q","%" + term + "%")
                .param("offset", (page-1)*20).query(TeamEvidence::candidate).list();
        return new Outputs(pageRows.stream().limit(20).flatMap(Optional::stream)
                .filter(row -> !hidden.contains(row.resourceId())).toList(), pageRows.size() > 20);
    }

    private Output current(Scope scope, String projectId, String resourceId, boolean lock, boolean delegated) {
        var row = jdbc.sql(SELECT + (delegated ? DELEGATED : GENERIC) + " and r.id=:id" + (lock ? " for update" : ""))
                .param("project", projectId).param("actor", scope.actor()).param("id",resourceId)
                .query(TeamEvidence::candidate).optional().flatMap(value -> value).orElseThrow(TeamDirectory::denied);
        if (visibility.internalIds(projectId).contains(resourceId)) throw denied();
        return row;
    }

    Snapshot prepare(Scope scope, String taskId, Command command, boolean delegated) {
        // An earlier successful command remains replayable even after deleting the source.
        var request = command.requestId();
        if (request == null || request.isBlank() || request.length() > 128) throw new IllegalArgumentException("缺少有效的请求编号");
        if (jdbc.sql("select count(*) from team_event where tenant_id=? and actor=? and request_id=?")
                .params(scope.tenant(),scope.actor(),request).query(Long.class).single() > 0) return null;
        var task = tasks.get(scope,taskId);
        if (command.version() != task.version) throw new IllegalStateException("任务已更新，请刷新后重试");
        apply(task,command); // policy and state validation on an unsaved copy, before touching personal storage
        return snapshot(scope,command.output(),delegated);
    }

    Snapshot snapshot(Scope scope,OutputSelection selection,boolean delegated) {
        if (!Boolean.TRUE.equals(selection.consent())) throw denied();
        var row = current(scope, required(selection.projectId(),64,"个人项目"),
                required(selection.resourceId(),64,"个人输出件"),false,delegated);
        if (!Objects.equals(selection.version(),row.version()) || !row.checksum().equals(selection.checksum()))
            throw stale();
        try (var stream = Files.newInputStream(deliverables.path(row.resourceId(),row.version()))) {
            var bytes = stream.readNBytes(Math.toIntExact(row.sizeBytes()) + 1);
            verify(bytes, row.sizeBytes(), row.checksum());
            TeamEvidencePolicy.validate(row.format(), bytes);
            return new Snapshot(row, bytes,delegated);
        } catch (IOException ex) {
            throw new IllegalStateException("个人输出件读取失败，请重新选择");
        }
    }

    void attach(Scope scope, Task task, Snapshot snapshot) {
        attach(scope,task,snapshot,0);
    }

    void attach(Scope scope, Task task, Snapshot snapshot,int index) {
        if (snapshot == null) throw stale();
        var source = snapshot.source();
        if (!source.equals(current(scope,source.projectId(),source.resourceId(),true,snapshot.delegated()))) throw stale();
        if (index>0) {
            jdbc.sql("""
                    insert into team_output_evidence_file(tenant_id,task_id,version,file_index,file_name,file_format,
                        output_version,size_bytes,checksum,content) values(?,?,?,?,?,?,?,?,?,?)
                    """).params(scope.tenant(),task.id,task.version,index,
                    TeamEvidencePolicy.filename(source.name(),source.format()),source.format(),source.version(),
                    source.sizeBytes(),source.checksum(),snapshot.bytes()).update();
            return;
        }
        jdbc.sql("""
                insert into team_output_evidence(tenant_id,task_id,version,file_name,file_format,
                                                    output_version,size_bytes,checksum,content)
                values(?,?,?,?,?,?,?,?,?)
                """).params(scope.tenant(),task.id,task.version,TeamEvidencePolicy.filename(source.name(),source.format()),
                source.format(),source.version(),source.sizeBytes(),source.checksum(),snapshot.bytes()).update();
    }

    static Attachment attachment(ResultSet rs) throws SQLException {
        return rs.getString("file_name") == null ? null : new Attachment(rs.getString("file_name"),
                rs.getString("file_format"),rs.getInt("output_version"),rs.getLong("size_bytes"),rs.getString("checksum"));
    }

    Map<Long,List<Attachment>> additional(String tenant,String taskId) {
        var files=new HashMap<Long,List<Attachment>>();
        jdbc.sql("""
                select version,file_name,file_format,output_version,size_bytes,checksum from team_output_evidence_file
                where tenant_id=? and task_id=? order by version,file_index
                """).params(tenant,taskId).query((org.springframework.jdbc.core.RowCallbackHandler)
                rs->files.computeIfAbsent(rs.getLong(1),key->new ArrayList<>()).add(attachment(rs)));
        return files;
    }

    @Transactional
    public Download download(String tenant, String taskId, long version) {
        return download(tenant,taskId,version,0);
    }

    @Transactional
    public Download download(String tenant, String taskId, long version,int index) {
        if (index<0 || index>3) throw denied();
        var scope = directory.scope(tenant);
        tasks.get(scope,taskId);
        var requested = index==0 ? jdbc.sql("""
                select file_name,file_format,output_version,size_bytes,checksum,content from team_output_evidence
                where tenant_id=? and task_id=? and version=?
                """).params(tenant,taskId,version) : jdbc.sql("""
                select file_name,file_format,output_version,size_bytes,checksum,content from team_output_evidence_file
                where tenant_id=? and task_id=? and version=? and file_index=?
                """).params(tenant,taskId,version,index);
        var file = requested
                .query((rs,n) -> new Download(attachment(rs),rs.getBytes("content"))).optional()
                .orElseThrow(TeamDirectory::denied);
        verify(file.bytes(),file.attachment().sizeBytes(),file.attachment().checksum());
        jdbc.sql("""
                insert into team_evidence_access(id,tenant_id,task_id,version,actor,created_at,file_index) values(?,?,?,?,?,?,?)
                """).params(UUID.randomUUID().toString(),tenant,taskId,version,scope.actor(),Timestamp.from(Instant.now()),index).update();
        return file;
    }

    private static void verify(byte[] bytes, long size, String checksum) {
        try {
            String hash = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (size != bytes.length || !hash.equals(checksum)) throw new IllegalStateException("文件完整性校验失败");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static IllegalStateException stale() {
        return new IllegalStateException("个人输出件版本或内容已变化，请重新选择并确认");
    }
}
