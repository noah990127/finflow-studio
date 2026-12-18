package com.finflow.studio.business;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Map;
import java.util.regex.Pattern;

/** Desktop authentication and the native WeLink adapter never belong to the API service. */
final class ServerProcessPolicy {
    private ServerProcessPolicy() {}
    private static final Pattern DESKTOP = Pattern.compile("(?i)we[-_.]?link|(?:databuddy[-_.]?)?local[-_.]agent");
    private static final Pattern SETTINGS = Pattern.compile(
            "(?i)(?:^|[_.-])(?:we[-_.]?link[_.-]?(?:cli|home|bin|exe|path|profile|session|cookie|login|config|adapter|command)|databuddy[_.-]local[_.-]agent)(?:[_.-]|$)");
    private static final String ERROR = "禁止在服务端配置或执行 WeLink CLI，请使用员工电脑上已配对的桌面助手";

    static void checkServer(Map<String,String> environment) {
        if (environment.keySet().stream().anyMatch(k -> SETTINGS.matcher(k).find()))
            throw new IllegalStateException(ERROR);
        for (String dir:environment.getOrDefault("PATH","").split(Pattern.quote(File.pathSeparator))) {
            if (dir.isBlank()) continue;
            for (String exe:new String[]{"welink","welink-cli","welink_cli","welinkcli","local-agent","databuddy-local-agent"}) {
                if (Files.isExecutable(Path.of(dir,exe)) || Files.isExecutable(Path.of(dir,exe+".exe")))
                    throw new IllegalStateException(ERROR);
            }
        }
    }

    static Path taskExecutable(Path program) throws IOException {
        if (!program.isAbsolute() || !Files.isRegularFile(program,LinkOption.NOFOLLOW_LINKS) || !Files.isExecutable(program))
            throw new IOException();
        Path real=program.toRealPath();
        var name=real.getFileName().toString();
        if (DESKTOP.matcher(name).find() ||
                name.matches("(?i)(?:env|(?:ba|da|z|k)?sh|cmd|pwsh|powershell|python[0-9.]*|node|busybox)(?:\\.exe)?"))
            throw new IOException(ERROR);
        // A normal studio-task-v1 adapter can be a script. Reject desktop wrappers too.
        try (var stream=Files.newInputStream(real)) {
            if (stream.read()=='#' && stream.read()=='!') {
                byte[] script=stream.readNBytes(1_048_577);
                if (script.length>1_048_576 || DESKTOP.matcher(new String(script,StandardCharsets.UTF_8)).find())
                    throw new IOException(ERROR);
            }
        }
        return real;
    }
}
