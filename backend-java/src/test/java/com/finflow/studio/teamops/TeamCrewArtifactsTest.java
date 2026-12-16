package com.finflow.studio.teamops;

import com.finflow.studio.assistant.AssistantService;
import com.finflow.studio.assistant.CrewArtifacts;
import com.finflow.studio.assistant.CrewArtifacts.Source;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.project.ProjectService;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/** Run with FINFLOW_CREW_TEST_WORKER_PORT set to the local Python Worker port. Never contacts a model. */
@EnabledIfEnvironmentVariable(named="FINFLOW_CREW_TEST_WORKER_PORT", matches="[1-9][0-9]{3,4}")
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:crew-files;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/crew-file-storage","finflow.teamops.scan-start-ms=3600000",
        "finflow.worker.base-url=http://127.0.0.1:${FINFLOW_CREW_TEST_WORKER_PORT:1}"})
class TeamCrewArtifactsTest extends TeamDatabaseTest {
    @Autowired CrewArtifacts tools;
    @Autowired ProjectService projects;
    @Autowired AssistantService assistant;
    @Autowired KnowledgeService files;
    @Autowired DeliverableService deliverables;
    @Autowired JdbcTemplate db;
    @Autowired PlatformTransactionManager transactions;

    @Test void readsOnlyExplicitCurrentPersonalInputs() {
        try (var ignored = ActorContext.bind("default")) {
            String p = projects.create("核对","").id();
            String other = projects.create("隔离","").id();
            String id = files.importBytes(p,"预算.csv","text/csv","分类,金额\nA,20.10\nB,22.65".getBytes(UTF_8)).id();
            String doc = files.importBytes(p,"说明.txt","text/plain","税率待核对".getBytes(UTF_8)).id();
            await().atMost(Duration.ofSeconds(30)).pollInSameThread().until(() -> tools.choices(p).size()==2);
            assertThat(tools.read(p,new Source(id,1)).text()).contains("预算.csv","第 1 版","合计 42.75");
            assertThat(tools.read(p,new Source(doc,1)).text()).contains("税率待核对");
            assertThatThrownBy(() -> tools.read(other,new Source(id,1))).isInstanceOf(IllegalStateException.class);
            try (var second = ActorContext.bind("someone_else")) {
                assertThatThrownBy(() -> tools.choices(p)).isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> tools.read(p,new Source(doc,1))).isInstanceOf(IllegalArgumentException.class);
            }
            db.update("""
                    insert into technical_artifact(owner_kind,owner_id,part_key,project_id,resource_id,
                    resource_version,content_hash,created_at) values('fixed',?,'part',?,?,1,'digest',current_timestamp)
                    """,id,p,id);
            assertThatThrownBy(() -> tools.read(p,new Source(id,1))).isInstanceOf(IllegalStateException.class);
            assertThat(tools.choices(p)).extracting("id").containsExactly(doc);
            files.createTextVersion(doc,1,"新版已核对".getBytes(UTF_8));
            assertThatThrownBy(() -> tools.verify(p,new Source(doc,1))).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void crossChecksOnlyThePinnedInputsAndInvalidatesTheWholeSetOnChange() {
        try (var ignored=ActorContext.bind("default")) {
            String project=projects.create("交叉核对","").id();
            var supplied=files.importBytes(project,"供应商.csv","text/csv","品类,金额\n甲,2.10\n乙,1.50".getBytes(UTF_8));
            var actual=files.importBytes(project,"实收.csv","text/csv","品类,金额\n甲,2.10\n乙,1.45".getBytes(UTF_8));
            var note=files.importBytes(project,"待核对.txt","text/plain","核实含税口径".getBytes(UTF_8));
            var excluded=files.importBytes(project,"私有.txt","text/plain","排除这条私有内容".getBytes(UTF_8));
            await().atMost(Duration.ofSeconds(30)).pollInSameThread().until(()->tools.choices(project).size()==4);
            var refs=List.of(new Source(supplied.id(),1),new Source(actual.id(),1),new Source(note.id(),1));
            var saved=tools.readBatch(project,refs);
            assertThat(saved.inputs()).extracting(CrewArtifacts.Input::name)
                    .containsExactly("供应商.csv","实收.csv","待核对.txt");
            assertThat(saved.comparison()).contains("资料 2 合计 3.55 减资料 1 合计 3.60，差额 -0.05");
            assertThat(saved.inputs().getLast().text()).contains("核实含税口径");
            assertThat(saved.toString()).doesNotContain(excluded.id(),"排除这条私有内容");
            for (var input : saved.inputs()) assertThat(input.checksum()).startsWith("sha256:");
            tools.verifyBatch(project,saved);
            try (var denied=ActorContext.bind("stranger")) {
                assertThatThrownBy(()->tools.verifyBatch(project,saved)).isInstanceOf(IllegalArgumentException.class);
            }
            files.createTextVersion(note.id(),1,"新版本".getBytes(UTF_8));
            assertThatThrownBy(()->tools.verifyBatch(project,saved)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(()->tools.readBatch(project,refs)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void aCheckpointPinsSingleAndMultipleFilesAgainstWritersOnAnotherConnection() {
        try (var ignored=ActorContext.bind("default")) {
            String p=projects.create("资料锁检查","").id();
            var one=new Source(files.importBytes(p,"甲.txt","text/plain","材料一".getBytes(UTF_8)).id(),1);
            var two=new Source(files.importBytes(p,"乙.txt","text/plain","材料二".getBytes(UTF_8)).id(),1);
            await().atMost(Duration.ofSeconds(30)).pollInSameThread().until(()->tools.choices(p).size()==2);
            var batch=tools.readBatch(p,List.of(two,one));
            var checkpoint=new TransactionTemplate(transactions);
            var peer=new TransactionTemplate(transactions);
            peer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            String edit="select id from file_resource where id=? for update nowait";
            for (boolean multi : List.of(false,true)) {
                checkpoint.executeWithoutResult(status->{
                    tools.lockInputs(p,multi ? null : one,multi ? batch : null);
                    for (var ref : multi ? batch.sources() : List.of(one))
                        assertThatThrownBy(()->peer.executeWithoutResult(other->
                                db.queryForObject(edit,String.class,ref.id()))).isInstanceOf(DataAccessException.class);
                    if (!multi) peer.executeWithoutResult(other->db.queryForObject(edit,String.class,two.id()));
                });
                // Opposite order: a writer already holds the file. Never wait for its project FK.
                checkpoint.executeWithoutResult(status->{
                    db.queryForObject(edit,String.class,one.id());
                    assertThatThrownBy(()->peer.executeWithoutResult(other->
                            tools.lockInputs(p,multi ? null : one,multi ? batch : null)))
                            .isInstanceOf(DataAccessException.class);
                });
            }
            files.delete(two.id());
            assertThatThrownBy(()->checkpoint.executeWithoutResult(s->tools.lockInputs(p,null,batch)))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void nativeDocxIsReadableAndAcceptableAsTeamEvidenceAndDiscardNeverDeletesEdits() throws Exception {
        try (var ignored = ActorContext.bind("default")) {
            String p = projects.create("交付","").id();
            String session = assistant.createSession(p,"委派").id();
            String run = UUID.randomUUID().toString();
            db.update("""
                    insert into assistant_crew_run(id,session_id,owner_id,request_id,request_hash,name,title,members_json,
                    crew_json,input_text,outputs_json,completed,total,status,created_at,work_json)
                    values(?,?,'default',?,'hash','校验','核查','[]','{}','检查','[]',0,1,'RUNNING',current_timestamp,'{}')
                    """,run,session,run);
            var out = tools.publish(p,run,"核对报告","# 本期预算\n## 汇总\n本期合计 42.75 元。\n## 下一步\n核对票据。\nhttps://example.org/details");
            var bytes = Files.readAllBytes(deliverables.path(out.resourceId(),out.version()));
            var current = deliverables.get(out.resourceId());
            assertThat(current.checksum()).isEqualTo(out.checksum());
            assertThat(out.version()).isOne();
            TeamEvidencePolicy.validate("docx",bytes);
            try (var word = new XWPFDocument(new ByteArrayInputStream(bytes))) {
                assertThat(word.getParagraphs().stream().map(v -> v.getText()).toList())
                        .containsSubsequence("核对报告","本期预算","汇总","本期合计 42.75 元。","下一步","核对票据。","https://example.org/details");
                assertThat(word.getHyperlinks()).isEmpty();
            }
            deliverables.createEditedVersion(out.resourceId(),1,bytes);
            tools.discard(out);
            assertThat(deliverables.get(out.resourceId()).currentVersion()).isEqualTo(2);
            var canceled = tools.publish(p,run,"取消的成果","取消前生成的数据。");
            tools.discard(canceled);
            assertThat(deliverables.list(p)).extracting("id").containsExactly(out.resourceId());
            var committed = tools.publish(p,run,"已交付成果","已提交的核对结果。");
            db.update("update assistant_crew_run set work_json=? where id=?",
                    "{\"output\":{\"resourceId\":\""+committed.resourceId()+"\"}}",run);
            tools.discard(committed);
            assertThat(deliverables.list(p)).extracting("id").contains(committed.resourceId());
        }
    }
}
