package com.finflow.studio.business;

import java.io.IOException;
import java.nio.file.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.*;
import static org.assertj.core.api.Assertions.*;

class ServerProcessPolicyTest {
    @Test void rejectsServiceSettingsWithoutEchoingCredentials() {
        for (String key:new String[]{"WELINK_CLI_PATH","FINFLOW_WELINK_CLI","WeLinkCli","WELINK_SESSION"}) {
            assertThatThrownBy(()->ServerProcessPolicy.checkServer(Map.of(key,"private-credential")))
                    .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("private-credential");
        }
        ServerProcessPolicy.checkServer(Map.of("TEAMOPS_BRIDGE_PROVIDER","welink","FINFLOW_TASK_CLI_CONFIG","/opt/studio/tasks.json"));
    }

    @Test @EnabledOnOs({OS.LINUX,OS.MAC})
    void rejectsDirectRenamedSymlinkAndWrapper(@TempDir Path dir) throws Exception {
        Path tool=Files.writeString(dir.resolve("welink-cli"),"#!/bin/sh\nexit 0\n");
        assertThat(tool.toFile().setExecutable(true)).isTrue();
        assertThatThrownBy(()->ServerProcessPolicy.checkServer(Map.of("PATH",dir.toString()))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->ServerProcessPolicy.taskExecutable(tool)).isInstanceOf(IOException.class);
        var link=Files.createSymbolicLink(dir.resolve("task"),tool);
        assertThatThrownBy(()->ServerProcessPolicy.taskExecutable(link)).isInstanceOf(IOException.class);
        Path wrapper=Files.writeString(dir.resolve("task-adapter"),"#!/bin/sh\nexec /opt/WeLink.exe\n");
        assertThat(wrapper.toFile().setExecutable(true)).isTrue();
        assertThatThrownBy(()->ServerProcessPolicy.taskExecutable(wrapper)).isInstanceOf(IOException.class);
    }
}
