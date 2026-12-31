package com.finflow.studio.project;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.teamops.TeamDatabaseTest;
import com.finflow.studio.workspace.WorkspaceResourceService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:finflow-project-creation-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.storage.root=${java.io.tmpdir}/finflow-project-creation-test"
})
class ProjectCreationFlowTest extends TeamDatabaseTest {
    @Autowired FixedAccountService accounts;
    @Autowired ProjectController controller;
    @Autowired ProjectService projects;
    @Autowired ProjectCreationService creation;
    @Autowired WorkspaceResourceService workspace;

    private String newOwner() {
        var invitation = accounts.invite("u" + UUID.randomUUID(), false);
        return accounts.accept(invitation.token(), UUID.randomUUID().toString());
    }

    @Test
    void concurrentFirstUseSharesOneSpaceAndLeavesUserCreatedNamesakesAlone() throws Exception {
        String owner = newOwner();
        var gate = new CyclicBarrier(2);
        try (var actor = ActorContext.bind(owner); var pool = Executors.newSingleThreadExecutor()) {
            var manual = creation.create("个人空间", "手动项目");
            assertThat(manual.personalSpace()).isFalse();
            var tab = pool.submit(() -> {
                try (var ignored = ActorContext.bind(owner)) {
                    gate.await(10, TimeUnit.SECONDS);
                    return controller.personalSpace();
                }
            });
            gate.await(10, TimeUnit.SECONDS);
            var space = projects.ensurePersonalSpace();
            assertThat(tab.get(10, TimeUnit.SECONDS).id()).isEqualTo(space.id());
            assertThat(space.personalSpace()).isTrue();
            assertThat(space.name()).isEqualTo("个人空间");
            assertThat(space.status()).isEqualTo("ACTIVE");
            assertThat(projects.list()).containsExactlyInAnyOrder(manual, space);
            assertThat(projects.get(manual.id()).description()).isEqualTo("手动项目");
        }
    }

    @Test
    void personalSpaceFollowsItsOwnerAndMarkerThroughRenameAndRecreation() {
        String owner = newOwner();
        String other = newOwner();
        Project replacement;
        try (var actor = ActorContext.bind(owner)) {
            var first = controller.personalSpace();
            var renamed = projects.update(first.id(), "我的草稿", "");
            assertThat(renamed.personalSpace()).isTrue();
            assertThat(controller.personalSpace()).isEqualTo(renamed);
            projects.delete(first.id());
            replacement = controller.personalSpace();
            assertThat(replacement.id()).isNotEqualTo(first.id());
            assertThat(replacement.personalSpace()).isTrue();
            assertThat(projects.list()).containsExactly(replacement);
        }
        try (var actor = ActorContext.bind(other)) {
            var own = controller.personalSpace();
            assertThat(own.id()).isNotEqualTo(replacement.id());
            assertThat(projects.list()).containsExactly(own);
        }
        accounts.setEnabled(owner, false);
        try (var actor = ActorContext.bind(owner)) {
            assertThatThrownBy(controller::personalSpace).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test
    void createsProjectWithoutInventingAnEmptyWorkflow() {
        var project = creation.create("新项目", "工作流按用户任务创建");
        var result = workspace.get(project.id());

        assertThat(result.workflow()).isNull();
        assertThat(result.workflows()).isEmpty();
    }
}
