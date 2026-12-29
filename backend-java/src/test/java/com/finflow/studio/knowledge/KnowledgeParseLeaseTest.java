package com.finflow.studio.knowledge;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.storage.BlobStore;
import com.finflow.studio.teamops.TeamDatabaseTest;
import com.finflow.studio.worker.WorkerClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.task.TaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:parse-lease;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.storage.root=./target/parse-lease","finflow.auth.default-username=parse-owner",
        "finflow.knowledge.scan-start-ms=3600000"})
class KnowledgeParseLeaseTest extends TeamDatabaseTest {
    @Autowired JdbcTemplate db;
    @Autowired JdbcClient jdbc;
    @Autowired ProjectService projects;
    @Autowired BlobStore blobs;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager tx;

    KnowledgeService node(WorkerClient worker, TaskExecutor executor) {
        return new KnowledgeService(jdbc,projects,worker,executor,json,blobs,tx,2,10000,10000);
    }

    // An executor may reject an after-commit dispatch just as the serving node exits.
    String orphan() {
        try (var ignored=ActorContext.bind("parse-owner")) {
            var stopped=node(mock(WorkerClient.class),task->{throw new RejectedExecutionException();});
            var project=projects.create("待解析","").id();
            var id=new TransactionTemplate(tx).execute(status->
                    stopped.importBytes(project,"报告.txt","text/plain","原始记录".getBytes()).id());
            db.update("update file_version set created_at=current_timestamp-interval '1' minute where resource_id=?",id);
            assertThat(stopped.get(id).parseStatus()).isEqualTo("QUEUED");
            return id;
        }
    }

    private WorkerClient.ParsedDocument parsed(String content,boolean duplicate) {
        var chunk=new WorkerClient.ParsedChunk(0,content,Map.of("page",1),"hash");
        return new WorkerClient.ParsedDocument("报告.txt","text/plain","报告",content.length(),
                duplicate?List.of(chunk,chunk):List.of(chunk),List.of());
    }

    @Test void lateResultCannotReplaceCurrentIndexAndLeaseRenewalCannotReviveExpiredWork() throws Exception {
        var id=orphan();
        var oldWorker=mock(WorkerClient.class);
        var newWorker=mock(WorkerClient.class);
        var started=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        when(oldWorker.parse(any(),anyString())).thenAnswer(i->{
            assertThat(ActorContext.isBound()).isTrue();
            assertThat(ActorContext.current()).isEqualTo("parse-owner");
            started.countDown();
            assertThat(release.await(20,TimeUnit.SECONDS)).isTrue();
            return parsed("逾期结果",false);
        });
        when(newWorker.parse(any(),anyString())).thenReturn(parsed("接管结果",false));
        var first=node(oldWorker,Runnable::run);
        var peer=node(newWorker,Runnable::run);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var older=pool.submit(first::resumeParses);
            try {
                assertThat(started.await(10,TimeUnit.SECONDS)).isTrue();
                db.update("update file_version set parse_lease_until=current_timestamp+interval '5' second where resource_id=?",id);
                first.renewParses();
                assertThat(db.queryForObject("select parse_lease_until>current_timestamp+interval '50' second from file_version where resource_id=?",Boolean.class,id)).isTrue();
                peer.resumeParses();
                verifyNoInteractions(newWorker);
                db.update("update file_version set parse_lease_until=current_timestamp-interval '1' second where resource_id=?",id);
                first.renewParses();
                peer.resumeParses();
                verify(newWorker,times(1)).parse(any(),anyString());
            } finally { release.countDown(); }
            older.get(10,TimeUnit.SECONDS);
        }
        try(var ignored=ActorContext.bind("parse-owner")) {
            assertThat(peer.get(id).status()).isEqualTo("READY");
            assertThat(peer.get(id).parseStatus()).isEqualTo("READY");
            assertThat(peer.versionEvidence(id,1)).contains("接管结果").doesNotContain("逾期结果");
        }
        assertThat(db.queryForList("select parse_lease_id from file_version where resource_id=? and parse_lease_id is not null",id)).isEmpty();
    }

    @Test void legacyClaimCanResumeButCannotPublishASplitIndexOrReadADisabledProject() {
        var id=orphan();
        var worker=mock(WorkerClient.class);
        var node=node(worker,Runnable::run);
        db.update("update file_version set parse_status='PROCESSING' where resource_id=?",id);
        String project=db.queryForObject("select project_id from file_resource where id=?",String.class,id);
        db.update("update project set deleted=true where id=?",project);
        node.resumeParses();
        verifyNoInteractions(worker);
        db.update("update project set deleted=false where id=?",project);
        when(worker.parse(any(),anyString())).thenReturn(parsed("不得发布残缺索引",true),parsed("完整结果",false));
        node.resumeParses();
        try(var ignored=ActorContext.bind("parse-owner")) {
            assertThat(node.get(id).parseStatus()).isEqualTo("FAILED");
            assertThat(node.get(id).status()).isEqualTo("FAILED");
            assertThat(node.get(id).parseMessage()).doesNotContain("insert into","不得发布残缺索引");
            assertThat(db.queryForObject("select count(*) from knowledge_ref where resource_id=?",Integer.class,id)).isZero();
            assertThat(node.currentRefs(id,10)).isEmpty();
            node.resumeParses();
            verify(worker,times(1)).parse(any(),anyString());
            node.reparse(id);
            assertThat(node.get(id).status()).isEqualTo("READY");
            assertThat(node.versionEvidence(id,1)).contains("完整结果");
        }
    }
}
