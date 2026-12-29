package com.finflow.studio.knowledge;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.knowledge.KnowledgeModels.FileResourceResponse;
import com.finflow.studio.knowledge.KnowledgeModels.RefResponse;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.storage.BlobStore;
import com.finflow.studio.worker.WorkerClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.TaskExecutor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

@Service
public class KnowledgeService {
    private final JdbcClient jdbc;
    private final ProjectService projects;
    private final WorkerClient worker;
    private final TaskExecutor taskExecutor;
    private final ObjectMapper objectMapper;
    private final BlobStore blobStore;
    private final long maxFileBytes;
    private final long maxDataOutputBytes;
    private final TransactionTemplate parseTx;
    private final Set<String> activeParses=ConcurrentHashMap.newKeySet();
    private final Semaphore parseSlots;
    private static final String LEASE_DEADLINE="current_timestamp + interval '90' second";

    public KnowledgeService(JdbcClient jdbc, ProjectService projects, WorkerClient worker,
                            @Qualifier("applicationTaskExecutor") TaskExecutor taskExecutor,
                            ObjectMapper objectMapper, BlobStore blobStore, PlatformTransactionManager transactions,
                            @Value("${finflow.knowledge.concurrent-parses:8}") int concurrentParses,
                            @Value("${finflow.storage.max-file-bytes}") long maxFileBytes,
                            @Value("${finflow.transform.max-output-bytes:107374182400}") long maxDataOutputBytes) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.worker = worker;
        this.taskExecutor = taskExecutor;
        this.objectMapper = objectMapper;
        this.blobStore = blobStore;
        this.maxFileBytes = maxFileBytes;
        this.maxDataOutputBytes = maxDataOutputBytes;
        this.parseSlots = new Semaphore(Math.max(1,Math.min(32,concurrentParses)));
        this.parseTx = new TransactionTemplate(transactions);
        this.parseTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional
    public FileResourceResponse upload(String projectId, String resourceId, MultipartFile file) {
        projects.get(projectId);
        if (file.isEmpty()) throw new IllegalArgumentException("文件不能为空");
        if (file.getSize() > maxFileBytes) throw new IllegalArgumentException("文件超过允许的大小");
        var originalName = safeName(file.getOriginalFilename());
        var mediaType = file.getContentType() == null ? "application/octet-stream" : file.getContentType();
        var now = Instant.now();
        var newResource = resourceId == null || resourceId.isBlank();
        var resolvedResourceId = newResource ? UUID.randomUUID().toString() : resourceId;
        int version;
        if (newResource) {
            version = 1;
            jdbc.sql("""
                    insert into file_resource(id, project_id, name, media_type, status, current_version, created_at, updated_at)
                    values (:id, :projectId, :name, :mediaType, 'PROCESSING', 1, :now, :now)
                    """).param("id", resolvedResourceId).param("projectId", projectId).param("name", originalName)
                    .param("mediaType", mediaType).param("now", now).update();
        } else {
            var current = jdbc.sql("select current_version from file_resource where id = :id and project_id = :projectId for update")
                    .param("id", resolvedResourceId).param("projectId", projectId).query(Integer.class).optional()
                    .orElseThrow(() -> new IllegalArgumentException("资料不存在或不属于当前项目"));
            version = current + 1;
            jdbc.sql("update file_resource set name = :name, media_type = :mediaType, status = 'PROCESSING', current_version = :version, updated_at = :now where id = :id")
                    .param("name", originalName).param("mediaType", mediaType).param("version", version)
                    .param("now", now).param("id", resolvedResourceId).update();
        }
        var versionId = UUID.randomUUID().toString();
        var stored = store(projectId, resolvedResourceId, version, originalName, file);
        jdbc.sql("""
                insert into file_version(id, resource_id, version_number, original_name, media_type, storage_path,
                    size_bytes, checksum, parse_status, created_at)
                values (:id, :resourceId, :version, :name, :mediaType, :path, :size, :checksum, 'QUEUED', :now)
                """).param("id", versionId).param("resourceId", resolvedResourceId).param("version", version)
                .param("name", originalName).param("mediaType", mediaType).param("path", stored.location())
                .param("size", stored.size()).param("checksum", stored.checksum()).param("now", now).update();
        scheduleParse(versionId);
        return get(resolvedResourceId);
    }

    @Transactional
    public FileResourceResponse createGeneratedVersion(String projectId, String resourceId, String name,
                                                       String mediaType, byte[] content) {
        return createContentVersion(projectId, resourceId, name, mediaType, content, false);
    }

    @Transactional
    public FileResourceResponse createTextVersion(String resourceId, int expectedVersion, byte[] content) {
        var current = get(resourceId);
        var version = jdbc.sql("select current_version from file_resource where id = :id for update")
                .param("id", resourceId).query(Integer.class).single();
        if (version != expectedVersion) throw new IllegalStateException("文档已有新版本，你的修改未覆盖它；请对照最新版本后再保存");
        return createContentVersion(current.projectId(), resourceId, current.name(), current.mediaType(), content, true);
    }

    private FileResourceResponse createContentVersion(String projectId, String resourceId, String name,
                                                       String mediaType, byte[] content, boolean allowEmpty) {
        projects.get(projectId);
        if (content == null || (!allowEmpty && content.length == 0)) throw new IllegalArgumentException("加工结果为空");
        if (content.length > maxFileBytes) throw new IllegalArgumentException("加工结果超过允许的大小");
        var originalName = safeName(name);
        var current = jdbc.sql("select current_version from file_resource where id = :id and project_id = :projectId for update")
                .param("id", resourceId).param("projectId", projectId).query(Integer.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("表格不存在或不属于当前项目"));
        var version = current + 1;
        var now = Instant.now();
        jdbc.sql("update file_resource set name = :name, media_type = :mediaType, status = 'PROCESSING', current_version = :version, updated_at = :now where id = :id")
                .param("name", originalName).param("mediaType", mediaType).param("version", version)
                .param("now", now).param("id", resourceId).update();
        var stored = storeBytes(projectId, resourceId, version, originalName, content);
        var versionId = UUID.randomUUID().toString();
        jdbc.sql("""
                insert into file_version(id, resource_id, version_number, original_name, media_type, storage_path,
                    size_bytes, checksum, parse_status, created_at)
                values (:id, :resourceId, :version, :name, :mediaType, :path, :size, :checksum, 'QUEUED', :now)
                """).param("id", versionId).param("resourceId", resourceId).param("version", version)
                .param("name", originalName).param("mediaType", mediaType).param("path", stored.location())
                .param("size", stored.size()).param("checksum", stored.checksum()).param("now", now).update();
        scheduleParse(versionId);
        return get(resourceId);
    }

    @Transactional
    public FileResourceResponse importFile(String projectId, String name, String mediaType, Path source) {
        return importFile(projectId, name, mediaType, source, maxFileBytes);
    }

    @Transactional
    public FileResourceResponse importDataFile(String projectId, String name, String mediaType, Path source) {
        return importFile(projectId, name, mediaType, source, maxDataOutputBytes);
    }

    @Transactional
    public FileResourceResponse importBytes(String projectId, String name, String mediaType, byte[] content) {
        projects.get(projectId);
        if (content == null || content.length == 0) throw new IllegalArgumentException("资料内容为空");
        if (content.length > maxFileBytes) throw new IllegalArgumentException("资料超过允许的大小");
        var resourceId = UUID.randomUUID().toString();
        var originalName = safeName(name);
        var now = Instant.now();
        jdbc.sql("""
                insert into file_resource(id, project_id, name, media_type, status, current_version, created_at, updated_at)
                values (:id, :projectId, :name, :mediaType, 'PROCESSING', 1, :now, :now)
                """).param("id", resourceId).param("projectId", projectId).param("name", originalName)
                .param("mediaType", mediaType).param("now", now).update();
        var stored = storeBytes(projectId, resourceId, 1, originalName, content);
        var versionId = UUID.randomUUID().toString();
        jdbc.sql("""
                insert into file_version(id, resource_id, version_number, original_name, media_type, storage_path,
                    size_bytes, checksum, parse_status, created_at)
                values (:id, :resourceId, 1, :name, :mediaType, :path, :size, :checksum, 'QUEUED', :now)
                """).param("id", versionId).param("resourceId", resourceId).param("name", originalName)
                .param("mediaType", mediaType).param("path", stored.location()).param("size", stored.size())
                .param("checksum", stored.checksum()).param("now", now).update();
        scheduleParse(versionId);
        return get(resourceId);
    }

    private FileResourceResponse importFile(String projectId, String name, String mediaType, Path source,
                                            long sizeLimit) {
        projects.get(projectId);
        try {
            var size = Files.size(source);
            if (size <= 0) throw new IllegalArgumentException("文件内容为空");
            if (size > sizeLimit) throw new IllegalArgumentException("数据加工结果超过允许的大小");
            var resourceId = UUID.randomUUID().toString();
            var originalName = safeName(name);
            var now = Instant.now();
            jdbc.sql("""
                    insert into file_resource(id, project_id, name, media_type, status, current_version, created_at, updated_at)
                    values (:id, :projectId, :name, :mediaType, 'PROCESSING', 1, :now, :now)
                    """).param("id", resourceId).param("projectId", projectId).param("name", originalName)
                    .param("mediaType", mediaType).param("now", now).update();
            BlobStore.StoredObject stored;
            try (var input = Files.newInputStream(source)) {
                stored = blobStore.put(objectKey(projectId, resourceId, 1, originalName), input, sizeLimit);
            }
            var versionId = UUID.randomUUID().toString();
            jdbc.sql("""
                    insert into file_version(id, resource_id, version_number, original_name, media_type, storage_path,
                        size_bytes, checksum, parse_status, created_at)
                    values (:id, :resourceId, 1, :name, :mediaType, :path, :size, :checksum, 'QUEUED', :now)
                    """).param("id", versionId).param("resourceId", resourceId).param("name", originalName)
                    .param("mediaType", mediaType).param("path", stored.location()).param("size", stored.size())
                    .param("checksum", stored.checksum()).param("now", now).update();
            scheduleParse(versionId);
            return get(resourceId);
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("可编辑副本创建失败", exception);
        }
    }

    public List<FileResourceResponse> list(String projectId) {
        projects.get(projectId);
        return jdbc.sql(latestFileSql() + " where r.project_id = :projectId order by r.updated_at desc")
                .param("projectId", projectId).query(this::mapFile).list();
    }

    public FileResourceResponse get(String resourceId) {
        var response = jdbc.sql(latestFileSql() + " where r.id = :id").param("id", resourceId).query(this::mapFile).optional()
                .orElseThrow(() -> new IllegalArgumentException("资料不存在"));
        projects.get(response.projectId());
        return response;
    }

    @Transactional
    public void delete(String resourceId) {
        get(resourceId);
        // Same lock order as spreadsheet publication. Do not delete the source under a new manifest.
        jdbc.sql("select id from file_resource where id=:id for update")
                .param("id",resourceId).query(String.class).single();
        var locations = jdbc.sql("select storage_path from file_version where resource_id = :id")
                .param("id", resourceId).query(String.class).list();
        var derivedLocations = jdbc.sql("select storage_path from spreadsheet_conversion_part where resource_id = :id")
                .param("id", resourceId).query(String.class).list();
        jdbc.sql("delete from office_working_copy where resource_id = :id or (source_kind = 'files' and source_id = :id)")
                .param("id", resourceId).update();
        jdbc.sql("delete from pasted_import_provenance where resource_id = :id").param("id", resourceId).update();
        jdbc.sql("delete from knowledge_ref where resource_id = :id").param("id", resourceId).update();
        jdbc.sql("delete from spreadsheet_conversion_part where resource_id = :id").param("id", resourceId).update();
        jdbc.sql("delete from spreadsheet_conversion_job where resource_id = :id").param("id", resourceId).update();
        jdbc.sql("delete from file_version where resource_id = :id").param("id", resourceId).update();
        jdbc.sql("delete from file_resource where id = :id").param("id", resourceId).update();
        afterCommit(() -> { locations.forEach(blobStore::delete); derivedLocations.forEach(blobStore::delete); });
    }

    public Path filePath(String resourceId, Integer version) {
        get(resourceId);
        var sql = version == null
                ? "select v.storage_path from file_resource r join file_version v on v.resource_id = r.id and v.version_number = r.current_version where r.id = :id"
                : "select storage_path from file_version where resource_id = :id and version_number = :version";
        var client = jdbc.sql(sql).param("id", resourceId);
        if (version != null) client.param("version", version);
        var value = client.query(String.class).optional().orElseThrow(() -> new IllegalArgumentException("文件版本不存在"));
        return blobStore.materialize(value);
    }

    public List<RefResponse> search(String projectId, String query, int limit) {
        projects.get(projectId);
        var terms = tokens(query);
        if (terms.isEmpty()) return List.of();
        return jdbc.sql("""
                        select k.* from knowledge_ref k
                        join file_resource r on r.id = k.resource_id and r.current_version = k.version_number and r.status='READY'
                        where k.project_id = :projectId order by k.created_at desc limit 5000
                        """).param("projectId", projectId)
                .query((rs, rowNum) -> {
                    var text = rs.getString("text_content");
                    var score = score(terms, text);
                    return new RefResponse(rs.getString("id"), rs.getString("project_id"), rs.getString("resource_id"),
                            rs.getInt("version_number"), rs.getString("source_name"), text,
                            readMap(rs.getString("location_json")), rs.getString("content_hash"), score);
                }).list().stream().filter(item -> item.score() > 0).sorted(Comparator.comparingDouble(RefResponse::score).reversed())
                .limit(Math.max(1, Math.min(limit, 20))).toList();
    }

    /** Immutable parsed evidence for a specific input version, not a search/sample.
     * Include parser coverage warnings; never silently truncate the source. */
    public String versionEvidence(String resourceId,int version) {
        get(resourceId);
        var metadata=versionParseMetadata(resourceId,version);
        // The source bytes and version remain immutable. A service outage at
        // upload must not permanently poison every later generation attempt.
        // Claim exactly the requested version, not the latest version.
        if ("FAILED".equals(metadata.get(1)) && retryableParseFailure(metadata.get(2))) {
            if (queueVersion(resourceId,version,metadata.get(3),"FAILED")) parse(metadata.get(3));
            metadata=versionParseMetadata(resourceId,version);
        } else if ("QUEUED".equals(metadata.get(1))) {
            parse(metadata.get(3)); // CAS claim: an already scheduled parser cannot duplicate it
            metadata=versionParseMetadata(resourceId,version);
        }
        // The ordinary upload parser may already hold the version claim. Wait
        // briefly for the same parse instead of duplicating it or racing a new task.
        for(int attempt=0; attempt<20 && Set.of("QUEUED","PROCESSING").contains(metadata.get(1)); attempt++) {
            try { Thread.sleep(250); }
            catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new java.util.concurrent.CancellationException("资料解析等待已中断"); }
            metadata=versionParseMetadata(resourceId,version);
        }
        if(!"READY".equals(metadata.get(1)))throw new IllegalArgumentException("该版本尚未成功解析："+metadata.getFirst()+
                ("PROCESSING".equals(metadata.get(1)) || "QUEUED".equals(metadata.get(1)) ? "；解析正在进行，请稍后继续" : metadata.get(2).isBlank()?"":"；"+metadata.get(2)));
        var chunks=jdbc.sql("""
                select id,text_content,location_json from knowledge_ref
                where resource_id=:id and version_number=:version order by chunk_index limit 5001
                """).param("id",resourceId).param("version",version)
                .query((rs,n)->Map.<String,Object>of("refId",rs.getString(1),"text",rs.getString(2),"location",readMap(rs.getString(3)))).list();
        if(chunks.isEmpty())throw new IllegalArgumentException("该版本没有可引用的文本证据："+metadata.getFirst());
        if(chunks.size()>5000)throw new IllegalArgumentException("资料片段超过5000条，需明确拆分范围，不会截断");
        var result=writeJson(Map.of("resourceId",resourceId,"version",version,"sourceName",metadata.getFirst(),"parseWarnings",metadata.get(2),"chunks",chunks));
        if(result.length()>500000)throw new IllegalArgumentException("解析文本超过固定推理上限，请拆分资料范围，不会截断");
        return result;
    }

    private List<String> versionParseMetadata(String resourceId,int version) {
        return jdbc.sql("select original_name,parse_status,parse_message,id from file_version where resource_id=:id and version_number=:version")
                .param("id",resourceId).param("version",version)
                .query((rs,n)->List.of(rs.getString(1),rs.getString(2),Objects.toString(rs.getString(3),""),rs.getString(4))).optional()
                .orElseThrow(()->new IllegalArgumentException("文件版本不存在"));
    }

    static boolean retryableParseFailure(String message) {
        var detail=Objects.toString(message,"").toLowerCase(Locale.ROOT);
        return List.of("connection refused","connection reset","connect timeout","connection timed out","read timeout",
                "premature close","temporarily unavailable","service unavailable","502 bad gateway","503 service unavailable","504 gateway timeout")
                .stream().anyMatch(detail::contains);
    }

    private boolean queueVersion(String resourceId,int version,String versionId,String expectedStatus) {
        return Boolean.TRUE.equals(parseTx.execute(status->{
            if (!lockResource(resourceId)) return false;
            var changed=jdbc.sql("""
                    update file_version set parse_status='QUEUED',parse_message='',parse_lease_id=null,parse_lease_until=null
                    where id=:id and resource_id=:resource and version_number=:version and parse_status=:status
                    """).param("id",versionId).param("resource",resourceId).param("version",version)
                    .param("status",expectedStatus).update();
            if(changed==0)return false;
            jdbc.sql("update file_resource set status='PROCESSING',updated_at=current_timestamp where id=:id and current_version=:version")
                    .param("id",resourceId).param("version",version).update();
            return true;
        }));
    }

    public List<RefResponse> currentRefs(String resourceId, int limit) {
        get(resourceId);
        return jdbc.sql("""
                        select k.* from knowledge_ref k
                        join file_resource r on r.id = k.resource_id and r.current_version = k.version_number and r.status='READY'
                        where k.resource_id = :resourceId order by k.chunk_index limit :limit
                        """).param("resourceId", resourceId).param("limit", Math.max(1, Math.min(limit, 50)))
                .query((rs, rowNum) -> new RefResponse(rs.getString("id"), rs.getString("project_id"),
                        rs.getString("resource_id"), rs.getInt("version_number"), rs.getString("source_name"),
                        rs.getString("text_content"), readMap(rs.getString("location_json")),
                        rs.getString("content_hash"), 1.0)).list();
    }

    public List<RefResponse> sampledCurrentRefs(String resourceId, int limit) {
        get(resourceId);
        var refs = jdbc.sql("""
                        select k.* from knowledge_ref k
                        join file_resource r on r.id = k.resource_id and r.current_version = k.version_number and r.status='READY'
                        where k.resource_id = :resourceId order by k.chunk_index limit 5000
                        """).param("resourceId", resourceId)
                .query((rs, rowNum) -> new RefResponse(rs.getString("id"), rs.getString("project_id"),
                        rs.getString("resource_id"), rs.getInt("version_number"), rs.getString("source_name"),
                        rs.getString("text_content"), readMap(rs.getString("location_json")),
                        rs.getString("content_hash"), 1.0)).list();
        return evenlySample(refs, Math.max(1, Math.min(limit, 500)));
    }

    static <T> List<T> evenlySample(List<T> items, int limit) {
        if (items.size() <= limit) return List.copyOf(items);
        if (limit == 1) return List.of(items.getFirst());
        var sampled = new ArrayList<T>(limit);
        for (int index = 0; index < limit; index++) {
            var sourceIndex = (int) Math.round(index * (items.size() - 1.0) / (limit - 1.0));
            sampled.add(items.get(sourceIndex));
        }
        return List.copyOf(sampled);
    }

    public FileResourceResponse reparse(String resourceId) {
        return reparseVersion(resourceId,get(resourceId).currentVersion());
    }

    public FileResourceResponse reparseVersion(String resourceId,int version) {
        get(resourceId); // project ownership check
        var metadata=versionParseMetadata(resourceId,version);
        if (Set.of("FAILED","READY").contains(metadata.get(1)) && queueVersion(resourceId,version,metadata.get(3),metadata.get(1)))
            scheduleParse(metadata.get(3));
        return get(resourceId);
    }

    private boolean lockResource(String resourceId) {
        return jdbc.sql("select id from file_resource where id=:id for update")
                .param("id",resourceId).query(String.class).optional().isPresent();
    }

    // The persisted file version is the queue. Reclaim only immutable document parsing, never
    // downstream inference or external actions. A fresh token fences every attempt, even on one JVM.
    private static final String CLAIMABLE="""
            (parse_status='QUEUED' or (parse_status='PROCESSING'
                and (parse_lease_until is null or parse_lease_until<=current_timestamp)))
            """;
    private static final String VISIBLE="""
            from file_resource r join project p on p.id=r.project_id and p.status='ACTIVE' and not p.deleted
            join user_account u on u.username=p.owner_id and u.enabled
            """;

    @Scheduled(initialDelayString="${finflow.knowledge.scan-start-ms:6000}",fixedDelay=2500)
    void resumeParses() {
        if (parseSlots.availablePermits()==0) return;
        // Give just-committed uploads a chance to dispatch locally first.
        var jobs=jdbc.sql("select v.id,u.username "+VISIBLE+"""
                join file_version v on v.resource_id=r.id where
                """+CLAIMABLE+"""
                and v.created_at<=current_timestamp-interval '5' second
                order by v.created_at,v.id limit 32
                """).query((r,n)->Map.entry(r.getString(1),r.getString(2))).list();
        for (var job:jobs) if (!submitParse(job.getKey(),job.getValue())) break;
    }

    @Scheduled(scheduler="leaseScheduler",initialDelay=15000,fixedDelay=15000)
    void renewParses() {
        var tokens=List.copyOf(activeParses);
        if (!tokens.isEmpty()) jdbc.sql("update file_version set parse_lease_until="+LEASE_DEADLINE+"""
                 where parse_status='PROCESSING' and parse_lease_id in (:tokens) and parse_lease_until>current_timestamp
                """).param("tokens",tokens).update();
    }

    private boolean submitParse(String versionId,String actor) {
        if (!parseSlots.tryAcquire()) return false;
        try {
            taskExecutor.execute(()->{
                try { ActorContext.runAs(actor,()->parse(versionId)); }
                finally { parseSlots.release(); }
            });
            return true;
        } catch (RejectedExecutionException busy) {
            // Upload has already committed. The durable queue is picked up by the next scan.
            parseSlots.release();
            return false;
        }
    }

    private void parse(String versionId) {
        String token=UUID.randomUUID().toString(), actor=ActorContext.current();
        var version=parseTx.execute(status->{
            int claimed=jdbc.sql("update file_version set parse_status='PROCESSING',parse_lease_id=:token,parse_lease_until="
                    +LEASE_DEADLINE+" where id=:id and "+CLAIMABLE+" and exists(select 1 "+VISIBLE+
                    " where r.id=file_version.resource_id and u.username=:actor)")
                    .param("token",token).param("id",versionId).param("actor",actor).update();
            if (claimed!=1) return null;
            return jdbc.sql("""
                    select v.id,v.resource_id,r.project_id,v.version_number,v.original_name,v.storage_path
                    from file_version v join file_resource r on r.id=v.resource_id where v.id=:id
                    """).param("id",versionId).query((rs,n)->new VersionRow(rs.getString(1),rs.getString(2),
                    rs.getString(3),rs.getInt(4),rs.getString(5),rs.getString(6))).single();
        });
        if (version==null) return;
        activeParses.add(token);
        try {
            var result=Objects.requireNonNull(worker.parse(blobStore.materialize(version.location()),version.originalName()));
            var warnings=result.warnings()==null ? "" : String.join("；",result.warnings());
            publish(version,token,result,warnings);
        } catch (RuntimeException failure) {
            // A failed insert rolls back the entire new index. Never expose SQL or partial content.
            String message=failure instanceof DataAccessException ? "资料索引未能保存，请重新解析"
                    : Objects.toString(failure.getMessage(),"资料解析失败");
            publish(version,token,null,message);
        } finally {
            activeParses.remove(token);
        }
    }

    private void publish(VersionRow version,String token,WorkerClient.ParsedDocument result,String message) {
        String state=result==null ? "FAILED" : "READY";
        parseTx.executeWithoutResult(status->{
            // Resource -> version, the same order as deletion, requeue and replacement.
            if (!lockResource(version.resourceId())) return;
            int changed=jdbc.sql("""
                    update file_version set parse_status=:status,parse_message=:message,parsed_at=:parsed,
                        parse_lease_id=null,parse_lease_until=null
                    where id=:id and parse_status='PROCESSING' and parse_lease_id=:token
                      and parse_lease_until>current_timestamp and exists(select 1
                    """+VISIBLE+" where r.id=file_version.resource_id and u.username=:actor)")
                    .param("status",state).param("message",message.substring(0,Math.min(1800,message.length())))
                    .param("parsed",result==null?null:Instant.now()).param("id",version.id()).param("token",token)
                    .param("actor",ActorContext.current()).update();
            if (changed!=1) return;
            if (result!=null) {
                jdbc.sql("delete from knowledge_ref where file_version_id=:id").param("id",version.id()).update();
                for (var chunk:result.chunks()) {
                    var refId=version.resourceId()+":v"+version.version()+":"+chunk.index();
                    jdbc.sql("""
                            insert into knowledge_ref(id,project_id,resource_id,file_version_id,version_number,
                                chunk_index,source_name,text_content,location_json,content_hash,created_at)
                            values (:id,:projectId,:resourceId,:versionId,:version,:chunkIndex,:sourceName,
                                :text,:location,:contentHash,current_timestamp)
                            """).param("id",refId).param("projectId",version.projectId()).param("resourceId",version.resourceId())
                            .param("versionId",version.id()).param("version",version.version()).param("chunkIndex",chunk.index())
                            .param("sourceName",version.originalName()).param("text",chunk.text())
                            .param("location",writeJson(chunk.location())).param("contentHash",chunk.contentHash()).update();
                }
            }
            jdbc.sql("update file_resource set status=:status,updated_at=current_timestamp where id=:id and current_version=:version")
                    .param("status",state).param("id",version.resourceId()).param("version",version.version()).update();
        });
    }

    private BlobStore.StoredObject store(String projectId, String resourceId, int version, String name, MultipartFile file) {
        try {
            return blobStore.put(objectKey(projectId, resourceId, version, name), file.getInputStream(), maxFileBytes);
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("文件保存失败", exception);
        }
    }

    private BlobStore.StoredObject storeBytes(String projectId, String resourceId, int version, String name, byte[] content) {
        return blobStore.putBytes(objectKey(projectId, resourceId, version, name), content, maxFileBytes);
    }

    private String objectKey(String projectId, String resourceId, int version, String name) {
        return projectId + "/knowledge/" + resourceId + "/v" + version + "/" + name;
    }

    private void scheduleParse(String versionId) {
        var actor=ActorContext.current();
        afterCommit(()->submitParse(versionId,actor));
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { action.run(); }
            });
        } else action.run();
    }

    private Set<String> tokens(String text) {
        var result = new LinkedHashSet<String>();
        if (text == null) return result;
        for (var word : text.toLowerCase().split("[^a-z0-9_\\u4e00-\\u9fff]+")) {
            if (word.isBlank()) continue;
            if (word.matches("[\\u4e00-\\u9fff]+")) {
                for (var i = 0; i < Math.max(1, word.length() - 1); i++) result.add(word.substring(i, Math.min(word.length(), i + 2)));
            } else if (word.length() > 1) result.add(word);
        }
        return result;
    }

    private double score(Set<String> terms, String text) {
        var lower = text.toLowerCase();
        long matches = terms.stream().filter(lower::contains).count();
        return (double) matches / Math.sqrt(terms.size() * Math.max(1, lower.length() / 20.0));
    }

    private String latestFileSql() {
        return """
                select r.*, v.size_bytes, v.checksum, v.parse_status, v.parse_message
                from file_resource r join file_version v on v.resource_id = r.id and v.version_number = r.current_version
                """;
    }

    private FileResourceResponse mapFile(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new FileResourceResponse(rs.getString("id"), rs.getString("project_id"), rs.getString("name"),
                rs.getString("media_type"), rs.getString("status"), rs.getInt("current_version"),
                rs.getLong("size_bytes"), rs.getString("checksum"), rs.getString("parse_status"),
                rs.getString("parse_message"), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());
    }

    private String safeName(String value) {
        var name = value == null ? "未命名文件" : Path.of(value).getFileName().toString();
        name = name.replaceAll("[\\p{Cntrl}/\\\\]", "_").trim();
        if (name.isBlank() || name.length() > 240) throw new IllegalArgumentException("文件名不正确");
        return name;
    }

    private String writeJson(Object value) {
        try { return objectMapper.writeValueAsString(value); }
        catch (JacksonException exception) { throw new IllegalArgumentException("Ref 位置无法保存", exception); }
    }

    private Map<String, Object> readMap(String value) {
        try { return objectMapper.readValue(value, new TypeReference<>() {}); }
        catch (JacksonException exception) { return Map.of(); }
    }

    private record VersionRow(String id, String resourceId, String projectId, int version, String originalName, String location) { }
}
