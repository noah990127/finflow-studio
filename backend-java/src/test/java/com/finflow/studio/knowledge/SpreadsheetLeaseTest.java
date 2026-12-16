package com.finflow.studio.knowledge;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.storage.BlobStore;
import com.finflow.studio.teamops.TeamDatabaseTest;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:sheet-lease;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.storage.root=./target/sheet-lease","finflow.auth.default-username=sheet-owner"})
class SpreadsheetLeaseTest extends TeamDatabaseTest {
    @Autowired SpreadsheetConversionService conversions;
    @Autowired ProjectService projects;
    @Autowired BlobStore blobs;
    @Autowired JdbcTemplate db;
    @Autowired @Qualifier("taskScheduler") TaskScheduler scans;
    @Autowired @Qualifier("leaseScheduler") TaskScheduler leases;

    @Test void renewalsRunWhileOrdinarySchedulerThreadsAreBlocked() throws Exception {
        var busy = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        var renewed = new CountDownLatch(1);
        try {
            for (int i=0;i<4;i++) scans.schedule(() -> {
                busy.countDown();
                try { release.await(15,TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            },Instant.now());
            assertThat(busy.await(5,TimeUnit.SECONDS)).isTrue();
            leases.schedule(renewed::countDown,Instant.now());
            assertThat(renewed.await(5,TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test void onlyExpiredConversionIsReclaimedWithItsOwnProjectIdentity() throws Exception {
        var id = UUID.randomUUID().toString();
        try (var ignored = ActorContext.bind("sheet-owner");
             var book = new XSSFWorkbook(); var stream = new ByteArrayOutputStream()) {
            var project = projects.create("工作簿","").id();
            book.createSheet("检查").createRow(0).createCell(0).setCellValue("保留原始数据");
            book.write(stream);
            var blob = blobs.putBytes(project+"/source.xlsx",stream.toByteArray(),100000);
            db.update("""
                insert into file_resource(id,project_id,name,media_type,status,current_version,created_at,updated_at)
                values(?,?,'source.xlsx','application/octet-stream','READY',1,current_timestamp,current_timestamp)
                """,id,project);
            db.update("""
                insert into file_version(id,resource_id,version_number,original_name,media_type,storage_path,size_bytes,
                    checksum,parse_status,created_at)
                values(?,?,1,'source.xlsx','application/octet-stream',?,?,?,'READY',current_timestamp)
                """,UUID.randomUUID().toString(),id,blob.location(),blob.size(),blob.checksum());
            db.update("""
                insert into spreadsheet_conversion_job(resource_id,version_number,status,rows_per_file,updated_at,
                    lease_owner,lease_until)
                values(?,1,'RUNNING',10000,current_timestamp,'peer',current_timestamp+interval '90' second)
                """,id);
            conversions.resumeInterruptedJobs();
            assertThat(conversions.start(id,10000).status()).isEqualTo("RUNNING");
            assertThat(db.queryForObject("select lease_owner from spreadsheet_conversion_job where resource_id=?",
                    String.class,id)).isEqualTo("peer");
            db.update("update spreadsheet_conversion_job set lease_until=current_timestamp-interval '1' second where resource_id=?",id);
        }
        // No actor is bound to a recovery scan. Ownership must be restored from the database.
        conversions.resumeInterruptedJobs();
        try (var ignored = ActorContext.bind("sheet-owner")) {
            var deadline=Instant.now().plusSeconds(30);
            while ("RUNNING".equals(conversions.status(id).status()) && Instant.now().isBefore(deadline))
                Thread.sleep(100);
            assertThat(conversions.status(id).status()).isEqualTo("SUCCEEDED");
            assertThat(conversions.status(id).parts()).hasSize(1);
            assertThat(Files.readString(conversions.convertedPath(id,1))).contains("保留原始数据");
        }
    }
}
