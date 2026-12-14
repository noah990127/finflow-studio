package com.finflow.studio.business;

import com.finflow.studio.assistant.ModelSecretStore;
import com.finflow.studio.project.ProjectService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:taskcli;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=false","finflow.ai.enabled=false","finflow.storage.root=./target/task-cli",
        "finflow.agent.key-file=./target/task-cli.key","finflow.business.scheduler-poll-ms=3600000"})
@EnabledOnOs({OS.LINUX, OS.MAC})
class TaskCliConnectorTest {
    @Autowired ProjectService projects;
    @Autowired ObjectMapper json;
    @Autowired ModelSecretStore secrets;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager tx;
    @TempDir Path dir;
    String project;
    BusinessConnections connections;
    static final String TARGET = "task-cli://wetask";

    @BeforeEach void setup() throws Exception {
        project = projects.create("项目周报","").id();
        // A real process with no shell interpolation of request data. Only fixtures, no external access.
        var executable = dir.resolve("fake task adapter");
        Files.writeString(executable, """
            #!/bin/sh
            set -eu
            cd "$(dirname "$0")"
            [ "$#" = 0 ]
            cat > request
            case "$(cat request)" in
              *'"action":"list"'*) echo '{"protocol":"studio-task-v1","workspaceId":"W1","code":200,"body":{"items":[],"nextCursor":"page2"}}' ;;
              *'"action":"read"'*)
                if [ -f bad ]; then
                  echo '{"protocol":"studio-task-v1","workspaceId":"W2","code":200,"body":{"id":"A","revision":"1","values":{}}}'
                elif [ -f writes ]; then
                  echo '{"protocol":"studio-task-v1","workspaceId":"W1","code":200,"body":{"id":"A","revision":"2","values":{"status":"done"}}}'
                else
                  echo '{"protocol":"studio-task-v1","workspaceId":"W1","code":200,"body":{"id":"A","revision":"1","values":{"status":"open"}}}'
                fi ;;
              *'"action":"update"'*)
                cat request >> writes
                echo >> writes
                if [ -f lost ]; then echo 'private diagnostic' >&2; exit 1; fi
                echo '{"protocol":"studio-task-v1","workspaceId":"W1","code":200}' ;;
              *) exit 2 ;;
            esac
            """);
        assertThat(executable.toFile().setExecutable(true,true)).isTrue();
        var config = dir.resolve("config.json");
        json.writeValue(config.toFile(),Map.of("executable",executable.toString(),"projects",Map.of(project,
                Map.of("alias","wetask","workspaceId","W1","writeFields",List.of("status")))));
        connections = new BusinessConnections(new TaskCliConnector(json,config.toString()),jdbc,projects,json,secrets,tx,"");
        connections.configure(project,new BusinessConnections.Configure("tasks","任务",TARGET,"",List.of("status")));
    }

    BusinessConnections.Update change(String revision, String operation) {
        return new BusinessConnections.Update("A",revision,operation,Map.of("status","done"));
    }

    @Test void actualProcessReadsPagesAndVerifiesOneCasUpdate() throws Exception {
        assertThat(connections.sourcePage(project,"tasks","page1")).containsEntry("nextCursor","page2");
        var page = json.readTree(Files.readString(dir.resolve("request")));
        assertThat(page.at("/payload/cursor").asString()).isEqualTo("page1");
        assertThat(connections.update(project,"tasks",change("0","conflict")).status()).isEqualTo("CONFLICT");
        assertThat(dir.resolve("writes")).doesNotExist();
        var result = connections.update(project,"tasks",change("1","action1"));
        assertThat(result.status()).isEqualTo("VERIFIED");
        assertThat(connections.update(project,"tasks",change("1","action1")).id()).isEqualTo(result.id());
        var writes = Files.readAllLines(dir.resolve("writes"));
        assertThat(writes).hasSize(1);
        var request = json.readTree(writes.getFirst());
        assertThat(request.path("projectId").asString()).isEqualTo(project);
        assertThat(request.path("workspaceId").asString()).isEqualTo("W1");
        assertThat(request.at("/payload/expectedRevision").asString()).isEqualTo("1");
        assertThat(request.at("/payload/operationKey").asString()).isEqualTo("action1");
        assertThat(request.at("/payload/changes/status").asString()).isEqualTo("done");
    }

    @Test void lostReceiptRequiresReadOnlyVerification() throws Exception {
        Files.createFile(dir.resolve("lost"));
        var operation = connections.update(project,"tasks",change("1","lost"));
        assertThat(operation.status()).isEqualTo("UNKNOWN");
        assertThat(operation.error()).doesNotContain("diagnostic");
        assertThat(connections.update(project,"tasks",change("1","lost")).status()).isEqualTo("UNKNOWN");
        assertThat(connections.verify(project,"tasks",operation.id()).status()).isEqualTo("VERIFIED");
        assertThat(Files.readAllLines(dir.resolve("writes"))).hasSize(1);
    }

    @Test void noImplicitAccessOrCommandsAndNoCrossWorkspaceResponses() throws Exception {
        assertThatThrownBy(()->new TaskCliConnector(json,"").read(project,TARGET,"A")).isInstanceOf(IllegalArgumentException.class);
        var other=projects.create("其他项目","").id();
        assertThatThrownBy(()->connections.configure(other,new BusinessConnections.Configure("alt","任务",TARGET,"",List.of())))
                .hasMessageContaining("未配置");
        assertThatThrownBy(()->connections.configure(project,new BusinessConnections.Configure("alt","任务",TARGET,"",List.of("owner"))))
                .hasMessageContaining("服务端授权");
        assertThatThrownBy(()->connections.configure(project,new BusinessConnections.Configure("alt","任务",TARGET+"/bin","",List.of())))
                .hasMessageContaining("未配置");
        assertThatThrownBy(()->connections.rotate(project,"tasks","private")).hasMessageContaining("服务器管理");
        assertThat(dir.resolve("request")).doesNotExist();
        Files.createFile(dir.resolve("bad"));
        assertThatThrownBy(()->connections.read(project,"tasks","A")).hasMessageContaining("可信结果");
        connections.enabled(project,"tasks",false);
        assertThatThrownBy(()->connections.sourcePage(project,"tasks","")).hasMessageContaining("停用");
    }
}
