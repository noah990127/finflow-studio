package com.finflow.studio.knowledge;

import com.finflow.studio.project.ProjectService;
import com.finflow.studio.worker.WorkerClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:parse-recovery;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.storage.root=./target/parse-recovery-storage","finflow.ai.enabled=false"})
class KnowledgeParseRecoveryTest {
    @Autowired KnowledgeService files;
    @Autowired ProjectService projects;
    @Autowired JdbcClient jdbc;
    @MockitoBean WorkerClient worker;

    private WorkerClient.ParsedDocument parsed(){
        return new WorkerClient.ParsedDocument("source.pdf","application/pdf","source",12,
                List.of(new WorkerClient.ParsedChunk(0,"采购业务原文",Map.of("page",1),"hash")),List.of());
    }
    private String upload(String project,String id){
        return files.upload(project,id,new MockMultipartFile("file","source.pdf","application/pdf","%PDF-synthetic".getBytes(StandardCharsets.UTF_8))).id();
    }
    private void awaitStatus(String id,int version,String expected) throws InterruptedException {
        for(int i=0;i<100;i++){
            var state=jdbc.sql("select parse_status from file_version where resource_id=:id and version_number=:v")
                    .param("id",id).param("v",version).query(String.class).single();
            if(expected.equals(state))return;
            Thread.sleep(30);
        }
        fail("parse status did not become "+expected);
    }
    @Test void failedUploadRecoversExactVersionAfterWorkerReturns() throws Exception {
        when(worker.parse(any(),anyString())).thenThrow(new IllegalStateException("Connection refused: localhost/127.0.0.1:8001")).thenReturn(parsed());
        var id=upload(projects.create("parse recovery","").id(),null);
        awaitStatus(id,1,"FAILED");
        var before=files.get(id);
        assertThat(files.versionEvidence(id,1)).contains("采购业务原文");
        awaitStatus(id,1,"READY");
        assertThat(files.get(id).currentVersion()).isEqualTo(before.currentVersion());
        assertThat(files.get(id).checksum()).isEqualTo(before.checksum());
        assertThat(files.versionEvidence(id,1)).contains("采购业务原文");
        verify(worker,times(2)).parse(any(),anyString());
    }
    @Test void genuineParseErrorDoesNotLoopAndHistoricalRecoveryDoesNotChangeCurrentState() throws Exception {
        when(worker.parse(any(),anyString())).thenThrow(new IllegalArgumentException("PDF damaged")).thenReturn(parsed());
        var project=projects.create("old version","").id();var id=upload(project,null);
        awaitStatus(id,1,"FAILED");
        assertThatThrownBy(()->files.versionEvidence(id,1)).hasMessageContaining("PDF damaged");
        verify(worker,times(1)).parse(any(),anyString());
        upload(project,id);awaitStatus(id,2,"READY");
        files.reparseVersion(id,1);awaitStatus(id,1,"READY");
        assertThat(files.get(id).currentVersion()).isEqualTo(2);
        assertThat(files.get(id).status()).isEqualTo("READY");
    }
}
