package com.finflow.studio.knowledge;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.storage.BlobStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.TaskExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

@Service
public class SpreadsheetConversionService {
    private static final String READY = """
            (status='QUEUED' or (status='RUNNING' and (lease_until is null or lease_until<=current_timestamp)))
            """;
    private static final String DEADLINE = "current_timestamp + interval '90' second";
    private static final String LIVE = """
            where resource_id=:id and version_number=:version and status='RUNNING'
              and lease_owner=:attempt and lease_until>current_timestamp
            """;
    private final Set<String> active = ConcurrentHashMap.newKeySet();
    private final TransactionTemplate tx;
    private final JdbcClient jdbc;
    private final KnowledgeService knowledge;
    private final BlobStore blobStore;
    private final TaskExecutor executor;
    private final long maxOutputBytes;
    private final Semaphore conversionSlots;
    private final SpreadsheetCsvConverter converter = new SpreadsheetCsvConverter();

    public SpreadsheetConversionService(TransactionTemplate tx, JdbcClient jdbc, KnowledgeService knowledge, BlobStore blobStore,
                                        @Qualifier("applicationTaskExecutor") TaskExecutor executor,
                                        @Value("${finflow.transform.max-output-bytes:107374182400}") long maxOutputBytes,
                                        @Value("${finflow.spreadsheet.max-concurrent-conversions:2}") int maxConcurrentConversions) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.knowledge = knowledge;
        this.blobStore = blobStore;
        this.executor = executor;
        this.maxOutputBytes = maxOutputBytes;
        this.conversionSlots = new Semaphore(Math.max(1, Math.min(maxConcurrentConversions, 8)));
    }

    public ConversionStatus start(String resourceId, int requestedRowsPerFile) {
        var resource = knowledge.get(resourceId);
        ensureExcel(resource.name());
        var rowsPerFile = Math.max(10_000, Math.min(requestedRowsPerFile, 1_000_000));
        var pending = tx.execute(status -> {
            // Serialize create/retry with source version changes. Never hold this lock while converting.
            var version = lockSource(resourceId);
            if (resource.currentVersion() != version) throw new IllegalArgumentException("资料版本已变更，请刷新");
            var existing = find(resourceId);
            if (existing != null && existing.versionNumber() == version && !"FAILED".equals(existing.status()))
                return false;
            jdbc.sql("delete from spreadsheet_conversion_job where resource_id=:id").param("id",resourceId).update();
            jdbc.sql("""
                    insert into spreadsheet_conversion_job(resource_id,version_number,status,rows_per_file,updated_at)
                    values(:id,:version,'QUEUED',:rows,current_timestamp)
                    """).param("id",resourceId).param("version",version).param("rows",rowsPerFile).update();
            return true;
        });
        if (Boolean.TRUE.equals(pending))
            submit(new PendingJob(resourceId,resource.currentVersion(),rowsPerFile,resource.projectId(),resource.name(),ActorContext.current()));
        return require(resourceId);
    }

    private int lockSource(String id) {
        return jdbc.sql("select current_version from file_resource where id=:id for update")
                .param("id",id).query(Integer.class).single();
    }

    @Scheduled(initialDelay=2000,fixedDelay=10000)
    void resumeInterruptedJobs() {
        if (conversionSlots.availablePermits()==0) return;
        // Reconstruct ownership from persisted project data, never from the scheduler thread.
        var jobs = jdbc.sql("""
                select j.resource_id,j.version_number,j.rows_per_file,r.project_id,r.name,p.owner_id
                from spreadsheet_conversion_job j join file_resource r on r.id=j.resource_id
                join project p on p.id=r.project_id
                where j.resource_id in (select resource_id from spreadsheet_conversion_job where
                """ + READY + ") order by j.updated_at,j.resource_id limit 32")
                .query((rs,row) -> new PendingJob(rs.getString(1),rs.getInt(2),rs.getInt(3),
                        rs.getString(4),rs.getString(5),rs.getString(6))).list();
        for (var job : jobs) if (!submit(job)) break;
    }

    @Scheduled(scheduler="leaseScheduler",initialDelay=15000,fixedDelay=15000)
    void renew() {
        var owners = List.copyOf(active);
        if (!owners.isEmpty()) jdbc.sql("update spreadsheet_conversion_job set lease_until=" + DEADLINE +
                " where status='RUNNING' and lease_owner in (:owners) and lease_until>current_timestamp")
                .param("owners",owners).update();
    }

    public ConversionStatus status(String resourceId) {
        knowledge.get(resourceId);
        var status = find(resourceId);
        return status == null ? new ConversionStatus(resourceId, 0, "NOT_STARTED", 0, 0, 0, "", List.of()) : status;
    }

    public List<java.nio.file.Path> convertedPaths(String resourceId) {
        var status = require(resourceId);
        if (!"SUCCEEDED".equals(status.status())) return List.of();
        return jdbc.sql("""
                select storage_path from spreadsheet_conversion_part
                where resource_id = :id and version_number = :version order by sequence_number
                """).param("id", resourceId).param("version", status.versionNumber())
                .query(String.class).list().stream().map(blobStore::materialize).toList();
    }

    public java.nio.file.Path convertedPath(String resourceId, int sequenceNumber) {
        var status = require(resourceId);
        if (!"SUCCEEDED".equals(status.status())) {
            throw new IllegalArgumentException("Excel 还没有完成转换");
        }
        if (sequenceNumber < 1) throw new IllegalArgumentException("转换分片编号无效");
        var location = jdbc.sql("""
                select storage_path from spreadsheet_conversion_part
                where resource_id = :id and version_number = :version and sequence_number = :sequence
                """).param("id", resourceId).param("version", status.versionNumber())
                .param("sequence", sequenceNumber).query(String.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("转换分片不存在，请重新转换"));
        return blobStore.materialize(location);
    }

    private boolean submit(PendingJob job) {
        if (!conversionSlots.tryAcquire()) return false;
        try {
            executor.execute(() -> {
                try (var ignored = ActorContext.bind(job.actor())) { claim(job); }
                finally { conversionSlots.release(); }
            });
            return true;
        } catch (RuntimeException rejected) {
            conversionSlots.release();
            throw rejected;
        }
    }

    private void claim(PendingJob job) {
        var attempt = UUID.randomUUID().toString();
        int changed = jdbc.sql("""
                update spreadsheet_conversion_job set status='RUNNING',started_at=current_timestamp,
                    updated_at=current_timestamp,processed_rows=0,part_count=0,error_message='',lease_owner=:attempt,
                    lease_until=
                """ + DEADLINE + " where resource_id=:id and version_number=:version and rows_per_file=:rows and " + READY)
                .param("id",job.resourceId()).param("version",job.versionNumber()).param("rows",job.rowsPerFile())
                .param("attempt",attempt).update();
        if (changed==0) return;
        active.add(attempt);
        var staged = new ArrayList<Output>();
        try {
            requireOwner(job);
            if (knowledge.get(job.resourceId()).currentVersion()!=job.versionNumber())
                throw new IllegalArgumentException("文件已有新版本，请重新发起转换");
            try (var result = converter.convert(knowledge.filePath(job.resourceId(),job.versionNumber()),job.name(),
                    job.rowsPerFile(),rows -> progress(job,attempt,rows))) {
                for (var part : result.parts()) {
                    // No attempt writes another attempt's path, even after a long JVM pause.
                    var key = job.projectId()+"/knowledge/"+job.resourceId()+"/derived/v"+job.versionNumber()
                            +"/"+attempt+"/"+part.name();
                    try (var input = Files.newInputStream(part.path())) {
                        staged.add(new Output(part,blobStore.put(key,input,maxOutputBytes)));
                    }
                }
            }
            var previous = tx.execute(status -> publish(job,attempt,staged));
            if (previous!=null) previous.forEach(this::deleteQuietly);
        } catch (Exception failure) {
            update(job,attempt,"status='FAILED',lease_owner=null,lease_until=null,finished_at=current_timestamp,error_message=:message")
                    .param("message",readableMessage(failure)).update();
            // Even a lost commit acknowledgement must not remove published files.
            for (var output : staged) {
                var location=output.blob().location();
                if (jdbc.sql("select count(*) from spreadsheet_conversion_part where resource_id=:id and storage_path=:path")
                        .param("id",job.resourceId()).param("path",location).query(Integer.class).single()==0)
                    deleteQuietly(location);
            }
        } finally {
            active.remove(attempt);
        }
    }

    private JdbcClient.StatementSpec update(PendingJob job,String attempt,String values) {
        return jdbc.sql("update spreadsheet_conversion_job set updated_at=current_timestamp,"+values+" "+LIVE)
                .param("id",job.resourceId()).param("version",job.versionNumber()).param("attempt",attempt);
    }

    private void requireOwner(PendingJob job) {
        if (!jdbc.sql("""
                select exists(select 1 from project p join user_account a on a.username=p.owner_id
                    where p.id=:project and not p.deleted and a.username=:actor and a.enabled)
                """).param("project",job.projectId()).param("actor",job.actor()).query(Boolean.class).single())
            throw new IllegalArgumentException("资料所属账号或项目已停用");
    }

    private void progress(PendingJob job,String attempt,long rows) {
        if (update(job,attempt,"processed_rows=:rows").param("rows",rows).update()!=1)
            throw new IllegalStateException("转换授权已失效");
    }

    private List<String> publish(PendingJob job,String attempt,List<Output> outputs) {
        String id=job.resourceId();
        if (lockSource(id)!=job.versionNumber()) throw new IllegalArgumentException("文件已有新版本，请重新发起转换");
        requireOwner(job);
        long rows=outputs.stream().mapToLong(o->o.part().rowCount()).sum();
        if (update(job,attempt,"status='SUCCEEDED',processed_rows=:rows,part_count=:count,finished_at=current_timestamp,"
                +"lease_until=null,lease_owner=null").param("rows",rows).param("count",outputs.size()).update()!=1)
            throw new IllegalStateException("转换授权已失效");
        var previous=jdbc.sql("select storage_path from spreadsheet_conversion_part where resource_id=:id")
                .param("id",id).query(String.class).list();
        jdbc.sql("delete from spreadsheet_conversion_part where resource_id=:id").param("id",id).update();
        int sequence=0;
        for (var output : outputs) {
            var part=output.part();
            var stored=output.blob();
            jdbc.sql("""
                    insert into spreadsheet_conversion_part(id,resource_id,version_number,sequence_number,
                        sheet_name,part_number,row_count,name,storage_path,size_bytes,checksum,created_at)
                    values (:partId,:resourceId,:version,:sequence,:sheet,:partNumber,:rows,:name,:path,:size,:checksum,current_timestamp)
                    """).param("partId",UUID.randomUUID().toString()).param("resourceId",id)
                    .param("version",job.versionNumber()).param("sequence",++sequence).param("sheet",part.sheetName())
                    .param("partNumber",part.partNumber()).param("rows",part.rowCount()).param("name",part.name())
                    .param("path",stored.location()).param("size",stored.size()).param("checksum",stored.checksum()).update();
        }
        return previous;
    }

    private ConversionStatus find(String resourceId) {
        var state = jdbc.sql("select * from spreadsheet_conversion_job where resource_id = :id")
                .param("id", resourceId).query((rs, row) -> new ConversionStatus(resourceId,
                        rs.getInt("version_number"), rs.getString("status"), rs.getInt("rows_per_file"),
                        rs.getLong("processed_rows"), rs.getInt("part_count"), rs.getString("error_message"),
                        List.of())).optional().orElse(null);
        if (state==null || !"SUCCEEDED".equals(state.status())) return state;
        return new ConversionStatus(resourceId,state.versionNumber(),state.status(),state.rowsPerFile(),
                state.processedRows(),state.partCount(),state.errorMessage(),parts(resourceId,state.versionNumber()));
    }

    private ConversionStatus require(String resourceId) {
        var result = find(resourceId);
        if (result == null) throw new IllegalArgumentException("转换任务不存在");
        return result;
    }

    private List<ConversionPart> parts(String resourceId, int version) {
        return jdbc.sql("""
                select * from spreadsheet_conversion_part where resource_id = :id and version_number = :version
                order by sequence_number
                """).param("id", resourceId).param("version", version).query((rs, row) -> new ConversionPart(
                        rs.getInt("sequence_number"), rs.getString("name"), rs.getString("sheet_name"), rs.getInt("part_number"),
                        rs.getLong("row_count"), rs.getLong("size_bytes"))).list();
    }

    private void ensureExcel(String name) {
        var lower = name.toLowerCase();
        if (!(lower.endsWith(".xlsx") || lower.endsWith(".xlsm"))) {
            throw new IllegalArgumentException("只有 XLSX 或 XLSM 工作簿可以转换为 CSV");
        }
    }

    private String readableMessage(Exception exception) {
        var message = exception.getMessage();
        return message == null || message.isBlank() ? "Excel 转换失败，请确认文件完整且未加密" : message.substring(0, Math.min(1900, message.length()));
    }

    private void deleteQuietly(String location) {
        try { blobStore.delete(location); } catch (Exception ignored) { }
    }

    public record ConversionPart(int sequenceNumber, String name, String sheetName, int partNumber,
                                 long rowCount, long sizeBytes) { }
    public record ConversionStatus(String sourceId, int versionNumber, String status, int rowsPerFile,
                                   long processedRows, int partCount, String errorMessage,
                                   List<ConversionPart> parts) { }
    private record PendingJob(String resourceId, int versionNumber, int rowsPerFile, String projectId,
                              String name, String actor) { }
    private record Output(SpreadsheetCsvConverter.CsvPart part, BlobStore.StoredObject blob) { }
}
