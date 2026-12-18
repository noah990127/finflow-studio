package com.finflow.studio.business;

import com.finflow.studio.auth.ActorContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** Optional trusted adapter. No executable, flags, environment or workspace come from a model. */
@Component
public final class TaskCliConnector {
    static final String PREFIX = "task-cli://";
    private static final int LIMIT = 1_048_576;
    private final ObjectMapper json;
    private final Config config;
    private final Semaphore permits = new Semaphore(4);

    record Binding(String alias, String workspaceId, List<String> writeFields) {}
    record Config(String executable, Map<String, Binding> projects) {}
    record Reply(String protocol, String workspaceId, int code, Map<String,Object> body) {}

    public TaskCliConnector(ObjectMapper json, @Value("${FINFLOW_TASK_CLI_CONFIG:}") String configFile) {
        ServerProcessPolicy.checkServer(System.getenv());
        this.json = json;
        if (configFile.isBlank()) {
            config = null;
            return;
        }
        try {
            var path = Path.of(configFile);
            if (!path.isAbsolute() || !Files.isRegularFile(path) || Files.size(path) > LIMIT)
                throw new IOException();
            config = json.readValue(Files.readAllBytes(path), Config.class);
            ServerProcessPolicy.taskExecutable(Path.of(config.executable()));
            for (var entry : config.projects().entrySet()) {
                var binding = entry.getValue();
                BusinessService.text(entry.getKey(), "项目", 100);
                if (!binding.alias().matches("[a-z][a-z0-9-]{0,62}")) throw new IOException();
                BusinessService.text(binding.workspaceId(), "任务空间", 200);
                binding.writeFields().forEach(BusinessService::key);
            }
        } catch (Exception invalid) {
            throw new IllegalArgumentException("任务 CLI 配置无效，请检查配置文件、项目映射和适配器执行权限");
        }
    }

    Binding authorize(String project, String target, Collection<String> fields) {
        var binding = config == null ? null : config.projects().get(project);
        if (binding == null || !(PREFIX + binding.alias()).equals(target))
            throw new IllegalArgumentException("当前项目未配置此任务连接，请联系管理员");
        if (!binding.writeFields().containsAll(fields))
            throw new IllegalArgumentException("修改字段超出任务连接的服务端授权范围");
        return binding;
    }

    Map<String,Object> read(String project, String target, String id) {
        return requireOk(invoke(project,target,"read",Map.of("recordId",id),Set.of()));
    }

    Map<String,Object> list(String project, String target, String cursor) {
        return requireOk(invoke(project,target,"list",Map.of("cursor",cursor,"limit",100),Set.of()));
    }

    int update(String project, String target, BusinessConnections.Update update) {
        return invoke(project,target,"update",update,update.changes().keySet()).code();
    }

    private Map<String,Object> requireOk(Reply reply) {
        if (reply.code()!=200 || reply.body()==null) throw new IllegalStateException("任务连接读取失败，请检查授权和适配器");
        return reply.body();
    }

    private Reply invoke(String project, String target, String action, Object payload, Set<String> fields) {
        var binding = authorize(project,target,fields);
        var input = json.writeValueAsBytes(Map.of("protocol","studio-task-v1","projectId",project,
                "actorId",ActorContext.current(),"workspaceId",binding.workspaceId(),"action",action,"payload",payload));
        if (input.length>LIMIT || !permits.tryAcquire()) throw new IllegalStateException("任务请求过大或服务繁忙");
        try {
            var reply = json.readerFor(Reply.class).with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .<Reply>readValue(exchange(input));
            if (!"studio-task-v1".equals(reply.protocol()) || !binding.workspaceId().equals(reply.workspaceId())
                    || reply.code()<100 || reply.code()>599) throw new IOException();
            return reply;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            // Never put adapter output, secrets or command-line details into user-visible errors.
            throw new IllegalStateException("任务 CLI 未返回可信结果，请检查任务连接");
        } finally {
            permits.release();
        }
    }

    private byte[] exchange(byte[] input) throws Exception {
        var builder = new ProcessBuilder(ServerProcessPolicy.taskExecutable(Path.of(config.executable())).toString()).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().clear();
        builder.environment().put("DATABUDDY_SERVER","java-api");
        builder.environment().put("PATH","/usr/bin:/bin");
        builder.environment().put("LANG","C.UTF-8");
        var child = builder.start();
        // Drain stdout concurrently so a blocked input pipe cannot defeat the deadline.
        var writer = new FutureTask<Void>(() -> {
            try (var stream = child.getOutputStream()) { stream.write(input); }
            return null;
        });
        var reader = new FutureTask<byte[]>(() -> {
            try (var stream = child.getInputStream()) { return stream.readNBytes(LIMIT+1); }
        });
        try {
            Thread.startVirtualThread(reader);
            Thread.startVirtualThread(writer);
            long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
            byte[] result = reader.get(30,TimeUnit.SECONDS);
            if (result.length>LIMIT) throw new IOException();
            writer.get(deadline-System.nanoTime(),TimeUnit.NANOSECONDS);
            if (!child.waitFor(deadline-System.nanoTime(),TimeUnit.NANOSECONDS) || child.exitValue()!=0)
                throw new IOException();
            return result;
        } finally {
            if (child.isAlive()) {
                child.descendants().forEach(ProcessHandle::destroyForcibly);
                child.destroyForcibly();
            }
            reader.cancel(true);
            writer.cancel(true);
        }
    }
}
