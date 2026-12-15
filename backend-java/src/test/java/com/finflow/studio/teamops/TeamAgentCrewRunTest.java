package com.finflow.studio.teamops;

import com.finflow.studio.assistant.AgentCrewCatalog;
import com.finflow.studio.assistant.AgentCrewCatalog.Crew;
import com.finflow.studio.assistant.AgentCrewCatalog.Role;
import com.finflow.studio.assistant.AgentCrewRunController.Member;
import com.finflow.studio.assistant.AgentCrewRunController.Start;
import com.finflow.studio.assistant.AgentCrewRuns;
import com.finflow.studio.assistant.AssistantService;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.project.ProjectService;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:crew-run;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/crew-run-storage","finflow.teamops.scan-start-ms=3600000",
        "finflow.crew.model-base-url=http://127.0.0.1:17493/v1","finflow.worker.base-url=http://127.0.0.1:1"})
class TeamAgentCrewRunTest extends TeamDatabaseTest {
    @Autowired AgentCrewCatalog catalog;
    @Autowired AgentCrewRuns runs;
    @Autowired FixedAccountService accounts;
    @Autowired ProjectService projects;
    @Autowired AssistantService assistant;
    @Autowired JdbcTemplate jdbc;

    private String key() { return UUID.randomUUID().toString(); }

    private Member member(String name) {
        var crew = catalog.save(new Crew(null, name, 0, List.of(new Role(name,"仅参考用户提供的文本"))));
        return new Member(crew.id(),crew.version());
    }

    private String session() {
        return assistant.createSession(projects.create("个人空间","").id(), "私有工作").id();
    }

    private AgentCrewRuns.Run start(String session, Start request) {
        return runs.submit(session,request.requestId(),request,null);
    }

    @Test void checkOwnershipAndRejectUnreviewedConfigurations() {
        try (var admin = ActorContext.bind("default")) {
            String other = accounts.accept(accounts.invite("u"+key(), false).token(),key());
            var session = session();
            var reviewer = member("复核");
            assertThatThrownBy(() -> start(session,new Start(List.of(reviewer,reviewer),"采购",key())))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> start(session,new Start(List.of(reviewer)," ",key())))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> start(session,new Start(List.of(reviewer),"A".repeat(12001),key())))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(runs.recent(session)).isEmpty();
            try (var user = ActorContext.bind(other)) {
                var privateSession = session();
                assertThatThrownBy(() -> runs.recent(session)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> start(privateSession,new Start(List.of(reviewer),"核对",key())))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(runs.recent(privateSession)).isEmpty();
            }
        }
    }

    @Test void failureIsPrivateRecoverableAndIdempotent() {
        try (var admin = ActorContext.bind("default")) {
            var session = session();
            var a = member("检查");
            var b = member("整理");
            var request = new Start(List.of(a,b),"整理清单",key());
            var run = start(session,request);
            await().pollInSameThread().until(() -> runs.get(session,run.id()).status().equals("FAILED"));
            var failed = runs.get(session,run.id());
            assertThat(failed.error()).contains("Worker").doesNotContain("127.0.0.1");
            assertThat(failed.outputs()).isEmpty();
            assertThat(failed.name()).isEqualTo("检查 → 整理");
            assertThat(start(session,request).id()).isEqualTo(run.id());
            assertThatThrownBy(() -> start(session,new Start(List.of(b,a),"整理清单",request.requestId())))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(runs.recent(session)).hasSize(1);
            assertThat(jdbc.queryForObject("select count(*) from assistant_message where session_id=?",Integer.class,session)).isZero();
            var elsewhere = session();
            assertThatThrownBy(() -> runs.get(elsewhere,run.id())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> runs.cancel(elsewhere,run.id())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> runs.delete(elsewhere,run.id())).isInstanceOf(IllegalStateException.class);

            // A completed checkpoint survives restart. A new request resumes only the remaining member.
            jdbc.update("update assistant_crew_run set status='RUNNING',completed=1,outputs_json=? where id=?",
                    "[\"已核对\"]",run.id());
            assertThatThrownBy(() -> runs.delete(session,run.id())).isInstanceOf(IllegalStateException.class);
            jdbc.update("update assistant_crew_run set status='FAILED' where id=?",run.id());
            var retry = runs.submit(session,key(),null,run.id());
            assertThat(retry.id()).isNotEqualTo(run.id());
            assertThat(retry.outputs()).containsExactly("已核对");
            await().pollInSameThread().until(() -> runs.get(session,retry.id()).status().equals("FAILED"));
            catalog.delete(b.id(),b.version());
            assertThatThrownBy(() -> runs.submit(session,key(),null,run.id())).isInstanceOf(IllegalStateException.class);
            assertThat(runs.get(session,run.id()).crew().roles().getLast().name()).isEqualTo("整理");
            jdbc.update("update assistant_crew_run set status='RUNNING' where id=?",retry.id());
            assertThat(runs.cancel(session,retry.id()).status()).isEqualTo("CANCELED");
            assertThatThrownBy(() -> runs.submit(session,key(),null,retry.id())).isInstanceOf(IllegalStateException.class);
            runs.delete(session,run.id());
            assertThat(runs.recent(session)).extracting("id").containsExactly(retry.id());
        }
    }
}
