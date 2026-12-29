package com.finflow.studio.worker;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.BodyInserters;

import java.time.Duration;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@Component
public class WorkerClient {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private final WebClient client;
    @Value("${BROWSER_RUNNER_URL:http://127.0.0.1:8002}")
    private String browserRunnerUrl;
    @Value("${BROWSER_RUNNER_TOKEN:}")
    private String browserRunnerToken;

    @Value("${BROWSER_EXECUTION_MODE:desktop}")
    private String browserMode;
    @Value("${BROWSER_AGENT_URL:http://127.0.0.1:8003}")
    private String browserPool;
    @Value("${BROWSER_AGENT_TOKEN:}")
    private String browserPoolToken;

    public Map<String, Object> browser(String operation, Object request) {
        boolean readPage=List.of("crew/read","crew/prepare","crew/complete").contains(operation);
        if (readPage && !"desktop".equals(browserMode)) throw new IllegalStateException("此操作仅允许在本人电脑运行");
        if (!readPage && !List.of("inspect", "run", "explore", "sites", "session/open", "session/observe", "session/act", "session/commit", "session/preview", "session/close", "session/login", "session/restart_login", "session/resume", "session/status").contains(operation)) throw new IllegalArgumentException("Invalid browser operation");
        boolean desktop="desktop".equals(browserMode);
        String token=desktop?browserPoolToken:browserRunnerToken;
        String base=desktop?browserPool.replaceAll("/+$","")+"/desktop-route/runner":browserRunnerUrl;
        if (token == null || token.length() < 32) throw new IllegalStateException("浏览器执行服务未配置授权凭证");
        var result = WebClient.builder().baseUrl(base).codecs(c -> c.defaultCodecs().maxInMemorySize(20 * 1024 * 1024)).build()
                .post().uri("/" + operation).header("Authorization", "Bearer " + token)
                .headers(headers -> { if (desktop) headers.set("X-Finflow-Owner",com.finflow.studio.auth.ActorContext.current()); })
                .contentType(MediaType.APPLICATION_JSON).bodyValue(request).retrieve()
                .onStatus(status -> status.isError(), response -> response.bodyToMono(String.class).defaultIfEmpty("")
                        .map(body -> new IllegalStateException(response.statusCode().value() == 401 || response.statusCode().value() == 403
                                ? "浏览器服务鉴权失败：请确认后端与 Browser Runner 使用相同的 BROWSER_RUNNER_TOKEN，并重启两个服务"
                                : workerError(response.statusCode().value(), body))))
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofSeconds(switch (operation) {
                    case "crew/prepare" -> 108;
                    case "crew/complete" -> 113;
                    case "crew/read" -> 45;
                    default -> 140;
                })).block();
        if (result == null) throw new IllegalStateException("浏览器执行没有返回结果");
        return result;
    }

    public WorkerClient(@Value("${finflow.worker.base-url}") String baseUrl) {
        this.client = WebClient.builder().baseUrl(baseUrl).codecs(configurer ->
                configurer.defaultCodecs().maxInMemorySize(512 * 1024 * 1024)).build();
    }

    public Map<String, Object> health() {
        try {
            return client.get().uri("/health")
                    .retrieve()
                    .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {
                    })
                    .timeout(Duration.ofSeconds(2))
                    .block();
        } catch (RuntimeException ex) {
            return Map.of("status", "offline", "message", "Python 资料服务尚未启动");
        }
    }

    public Map<String, Object> fixedWorkModel(String operation, Object request) {
        return fixedWorkModel(operation, request, Duration.ofMinutes(10));
    }

    public Map<String, Object> fixedWorkModel(String operation, Object request, Duration timeout) {
        if (!List.of("snapshot", "execute").contains(operation)) throw new IllegalArgumentException("Invalid operation");
        var result = client.post().uri("/v1/fixed-work/model-" + operation)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(request).retrieve()
                .onStatus(status -> status.isError(), response -> response.bodyToMono(String.class)
                        .map(body -> new IllegalStateException(workerError(response.statusCode().value(), body))))
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(timeout).block();
        if (result == null) throw new IllegalStateException("固定模型执行无返回结果");
        return result;
    }

    // Heartbeats protect the transport; the worker owns inference idle/total
    // deadlines. The separate absolute limit prevents infinite heartbeat lifetimes.
    @Value("${finflow.fixed-work.model-transport-seconds:330}")
    private long fixedModelTransportSeconds = 330;

    /** Structured signal from the inference worker. Never recover by matching provider error text. */
    public static final class OutputLimit extends IllegalStateException {
        public OutputLimit() { super("模型输出达到上限，未保存不完整结果。请缩小本次范围或调整模型输出额度。"); }
    }

    /** Only locally defined descriptions can reach a task owner. Never include raw provider messages. */
    public static final class InferenceTimeout extends IllegalStateException {
        public InferenceTimeout(String kind) {
            super(switch (kind) {
                case "first_token" -> "等待模型首次输出超时";
                case "idle" -> "模型生成中断，等待后续输出超时";
                case "total" -> "本步模型推理超过总时限";
                default -> "模型连接或执行超时";
            }+"，未保存本步成果。");
        }
    }

    public Map<String, Object> fixedWorkModelStreaming(Object request, Consumer<Map<String, Object>> progress) {
        var result = new AtomicReference<Map<String, Object>>();
        client.post().uri("/v1/fixed-work/model-execute-stream")
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_NDJSON).bodyValue(request)
                .retrieve()
                .bodyToFlux(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofSeconds(60))
                .publishOn(reactor.core.scheduler.Schedulers.boundedElastic())
                .doOnNext(event -> {
                    switch (String.valueOf(event.get("type"))) {
                        case "progress", "model_start", "usage" -> progress.accept(event);
                        case "complete" -> result.set(event);
                        case "error" -> {
                            String category=String.valueOf(event.get("category"));
                            if ("output_limit".equals(category)) throw new OutputLimit();
                            if (List.of("first_token","idle","total").contains(category)) throw new InferenceTimeout(category);
                            throw new IllegalStateException(String.valueOf(event.getOrDefault("message", "固定模型执行失败")));
                        }
                        default -> { /* heartbeat is transport only */ }
                    }
                })
                .then().timeout(Duration.ofSeconds(fixedModelTransportSeconds))
                .onErrorMap(java.util.concurrent.TimeoutException.class, e -> new InferenceTimeout("transport"))
                .block();
        if (result.get() == null || !(result.get().get("content") instanceof String text) || text.isBlank())
            throw new IllegalStateException("固定模型服务未返回完整成果；可继续执行");
        return result.get();
    }

    public static final class TacitUnavailable extends RuntimeException {
        public TacitUnavailable(String message) { super(message); }
    }

    public Map<String, Object> tacitIntent(Map<String, Object> request) {
        return client.post().uri("/tacit/intent").contentType(MediaType.APPLICATION_JSON).bodyValue(request)
                .retrieve().bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofSeconds(30)).block();
    }

    public Map<String, Object> tacitCommand(Object request) {
        var result = client.post().uri("/tacit/command")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(request).retrieve()
                .onStatus(status -> status.is4xxClientError(), response -> response.bodyToMono(String.class)
                        .defaultIfEmpty("").map(body -> new IllegalArgumentException(workerError(response.statusCode().value(), body))))
                .onStatus(status -> status.is5xxServerError(), response -> response.bodyToMono(String.class)
                        .defaultIfEmpty("").map(body -> new TacitUnavailable(workerError(response.statusCode().value(), body))))
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofMinutes(10))
                .onErrorMap(org.springframework.web.reactive.function.client.WebClientRequestException.class,
                        e -> new TacitUnavailable("知识服务连接失败，请检查解析服务后重试"))
                .onErrorMap(java.util.concurrent.TimeoutException.class, e -> new TacitUnavailable("知识服务超时，本次操作尚未提交"))
                .block();
        if (result == null || !(result.get("state") instanceof Map) || !(result.get("result") instanceof Map)) {
            throw new IllegalStateException("知识抽取服务返回的状态不完整");
        }
        return result;
    }

    public record Speech(long sample, String text) {}
    public record AudioBlock(long start, long end, boolean done, List<Speech> segments) {}

    /** JDBC checkpoint callbacks run on the caller thread, never on a Netty event loop. */
    public void transcribe(Path path, String suffix, long offset, Consumer<AudioBlock> checkpoint) {
        var parts = new MultipartBodyBuilder();
        parts.part("file", new FileSystemResource(path)).filename("recording" + suffix);
        parts.part("original_name", "recording" + suffix);
        parts.part("offset", Long.toString(offset));
        try (var blocks = client.post().uri("/v1/meetings/transcribe")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(parts.build())).retrieve()
                .bodyToFlux(AudioBlock.class).timeout(Duration.ofMinutes(15)).toStream(1)) {
            blocks.forEachOrdered(checkpoint);
        }
    }

    public ParsedDocument parse(Path path, String originalName) {
        var parts = new MultipartBodyBuilder();
        parts.part("file", new FileSystemResource(path));
        parts.part("original_name", originalName);
        return client.post().uri("/v1/files/parse")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(parts.build()))
                .retrieve()
                .bodyToMono(ParsedDocument.class)
                .timeout(Duration.ofMinutes(15))
                .block();
    }

    public Map<String, Object> preview(Path path, String originalName) {
        var parts = new MultipartBodyBuilder();
        parts.part("file", new FileSystemResource(path));
        parts.part("original_name", originalName);
        var result = client.post().uri("/v1/files/preview")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(parts.build()))
                .retrieve()
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofMinutes(5))
                .block();
        if (result == null) throw new IllegalStateException("文件预览没有返回结果");
        return result;
    }

    public byte[] renderOfficePreview(Path path, String originalName) {
        var parts = new MultipartBodyBuilder();
        parts.part("file", new FileSystemResource(path)).filename(originalName);
        parts.part("original_name", originalName);
        var result = client.post().uri("/v1/files/render-office-pdf")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(parts.build()))
                .retrieve()
                .bodyToMono(byte[].class)
                .timeout(Duration.ofMinutes(3))
                .block();
        if (result == null || result.length == 0) throw new IllegalStateException("原样预览没有返回内容");
        return result;
    }

    public record DeliverableArtifact(byte[] content, Map<String, Object> quality) { }

    public byte[] generateDeliverable(String format, Object request) {
        return generateDeliverableArtifact(format, request).content();
    }

    public DeliverableArtifact generateDeliverableArtifact(String format, Object request) {
        if (!List.of("pptx", "html_slides", "docx", "pdf", "mermaid", "excalidraw", "financial_report").contains(format)) {
            throw new IllegalArgumentException("不支持的输出格式");
        }
        var response = client.post().uri("/v1/deliverables/" + format)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .retrieve()
                .onStatus(status -> status.isError(), errorResponse -> errorResponse.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(body -> new IllegalStateException(workerError(errorResponse.statusCode().value(), body))))
                .toEntity(byte[].class)
                .timeout(Duration.ofMinutes(5))
                .block();
        var content = response == null ? null : response.getBody();
        if (content == null || content.length == 0) throw new IllegalStateException("输出文件生成失败");
        var quality = new LinkedHashMap<String, Object>();
        quality.put("passed", Boolean.parseBoolean(response.getHeaders().getFirst("X-FinFlow-Quality-Passed")));
        quality.put("issueCount", parseHeaderInt(response.getHeaders().getFirst("X-FinFlow-Quality-Issues")));
        quality.put("validatorVersion", String.valueOf(response.getHeaders().getFirst("X-FinFlow-Validator-Version")));
        quality.put("visualReview", String.valueOf(response.getHeaders().getFirst("X-FinFlow-Visual-Review")));
        return new DeliverableArtifact(content, Map.copyOf(quality));
    }

    private int parseHeaderInt(String value) {
        try { return Integer.parseInt(value); }
        catch (NumberFormatException exception) { return 0; }
    }

    public List<Map<String, Object>> listPptSkills() {
        var result = client.get().uri("/v1/ppt-skills")
                .retrieve()
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<List<Map<String, Object>>>() {})
                .timeout(Duration.ofSeconds(10))
                .block();
        return result == null ? List.of() : result;
    }

    public Map<String, Object> summarize(String text, String sourceName, int maxPoints) {
        var result = client.post().uri("/v1/knowledge/summarize")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("text", text, "source_name", sourceName, "max_points", maxPoints))
                .retrieve()
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofMinutes(5))
                .block();
        if (result == null) throw new IllegalStateException("分析服务没有返回结果");
        return result;
    }

    public Map<String, Object> discoverResearchSources(String topic, int maxSources) {
        var result = client.post().uri("/v1/research/discover")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("topic", topic, "max_sources", maxSources))
                .retrieve()
                .onStatus(status -> status.isError(), response -> response.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(body -> new IllegalStateException(workerError(response.statusCode().value(), body))))
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofSeconds(55))
                .block();
        if (result == null) throw new IllegalStateException("资料搜索没有返回结果");
        return result;
    }

    public Map<String, Object> fetchResearchSource(String url) {
        var result = client.post().uri("/v1/research/fetch")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("url", url, "domain_allowlist", List.of()))
                .retrieve()
                .onStatus(status -> status.isError(), response -> response.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(body -> new IllegalStateException(workerError(response.statusCode().value(), body))))
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofSeconds(40))
                .block();
        if (result == null) throw new IllegalStateException("网页资料没有返回内容");
        return result;
    }

    public Map<String, Object> planAgent(Object request) {
        var result = client.post().uri("/v1/agent/plan")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .retrieve()
                .onStatus(status -> status.isError(), response -> response.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(body -> new IllegalStateException(workerError(response.statusCode().value(), body))))
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofMinutes(4))
                .block();
        if (result == null) throw new IllegalStateException("Agent 没有返回计划");
        return result;
    }

    public Map<String, Object> testAgentModel(Object request) {
        var result = client.post().uri("/v1/agent/model/test").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request).retrieve()
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofSeconds(35)).block();
        if (result == null) throw new IllegalStateException("模型未返回测试结果");
        return result;
    }

    static String workerError(int statusCode, String body) {
        try {
            var detail = OBJECT_MAPPER.readTree(body).path("detail");
            if (detail.isTextual() && !detail.asText().isBlank()) return detail.asText();
            if (detail.isArray()) {
                var messages = new java.util.ArrayList<String>();
                detail.forEach(item -> {
                    var message = item.path("msg").asText("").trim();
                    var location = item.path("loc");
                    var field = location.isArray() && !location.isEmpty()
                            ? location.get(location.size() - 1).asText("") : "";
                    if (!message.isBlank()) messages.add(field.isBlank() ? message : field + "：" + message);
                });
                if (!messages.isEmpty()) return "Worker 参数校验失败（" + String.join("；", messages) + "）";
            }
        } catch (Exception ignored) {
            // Fall through to a compact transport error when the worker did not return JSON.
        }
        return "Agent 服务请求失败（HTTP " + statusCode + "）";
    }

    public Map<String, Object> runAgentTaskStreaming(Object request,
                                                     Consumer<Map<String, Object>> eventConsumer) {
        return runAgentStreaming("/v1/agent/tasks/stream", request, eventConsumer, false);
    }

    public Map<String, Object> runContinuousAgentStreaming(Object request,
                                                            Consumer<Map<String, Object>> eventConsumer) {
        return runAgentStreaming("/v1/agent/runs/stream", request, eventConsumer, true);
    }

    private Map<String, Object> runAgentStreaming(String path, Object request,
                                                   Consumer<Map<String, Object>> eventConsumer,
                                                   boolean allowPause) {
        var finalResult = new AtomicReference<Map<String, Object>>();
        client.post().uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_NDJSON)
                .bodyValue(request)
                .retrieve()
                .bodyToFlux(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                // Personal callbacks persist progress and team callbacks flush the servlet response.
                .publishOn(reactor.core.scheduler.Schedulers.boundedElastic(), 1)
                .doOnNext(event -> {
                    eventConsumer.accept(event);
                    if ("complete".equals(event.get("type")) || "completed".equals(event.get("type"))
                            || (allowPause && "waiting_confirmation".equals(event.get("type")))) finalResult.set(event);
                    if ("error".equals(event.get("type"))) {
                        throw new IllegalStateException(String.valueOf(event.getOrDefault("message", "Agent 任务失败")));
                    }
                })
                .timeout(Duration.ofMinutes(20))
                .blockLast();
        if (finalResult.get() == null) throw new IllegalStateException("Agent 没有返回任务结果");
        return finalResult.get();
    }

    public Map<String, Object> generateContent(String format, String requirements, String sourceText) {
        var result = client.post().uri("/v1/knowledge/generate")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("format", format, "requirements", requirements, "source_text", sourceText))
                .retrieve()
                .onStatus(status -> status.isError(), response -> response.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(body -> new IllegalStateException(workerError(response.statusCode().value(), body))))
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofMinutes(5))
                .block();
        if (result == null) throw new IllegalStateException("成果生成服务没有返回结果");
        return result;
    }

    public Map<String, Object> generateContentStreaming(String format, String requirements, String sourceText,
                                                        Consumer<Map<String, Object>> eventConsumer) {
        return generateContentStreaming(format, requirements, sourceText, "", "", eventConsumer);
    }

    public Map<String, Object> generateContentStreaming(String format, String requirements, String sourceText,
                                                        String skillName, String skillInstructions,
                                                        Consumer<Map<String, Object>> eventConsumer) {
        var finalContent = new AtomicReference<String>();
        var mode = new AtomicReference<String>();
        var requestBody = new LinkedHashMap<String, Object>();
        requestBody.put("format", format);
        requestBody.put("requirements", requirements);
        requestBody.put("source_text", sourceText);
        if (skillName != null && !skillName.isBlank()) requestBody.put("skill_name", skillName);
        if (skillInstructions != null && !skillInstructions.isBlank()) requestBody.put("skill_instructions", skillInstructions);
        client.post().uri("/v1/knowledge/generate/stream")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_NDJSON)
                .bodyValue(requestBody)
                .retrieve()
                .onStatus(status -> status.isError(), response -> response.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(body -> new IllegalStateException(workerError(response.statusCode().value(), body))))
                .bodyToFlux(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .doOnNext(event -> {
                    eventConsumer.accept(event);
                    if ("complete".equals(event.get("type"))) {
                        finalContent.set(String.valueOf(event.getOrDefault("content", "")));
                        mode.set(String.valueOf(event.getOrDefault("mode", "")));
                    }
                    if ("error".equals(event.get("type"))) {
                        throw new IllegalStateException(String.valueOf(event.getOrDefault("message", "大模型生成失败")));
                    }
                })
                .timeout(Duration.ofMinutes(10))
                .blockLast();
        if (finalContent.get() == null || finalContent.get().isBlank()) {
            throw new IllegalStateException("成果生成服务没有返回结果");
        }
        return Map.of("content", finalContent.get(), "mode", mode.get() == null ? "" : mode.get());
    }

    public Map<String, Object> profileSpreadsheet(Path path, String originalName) {
        var parts = new MultipartBodyBuilder();
        parts.part("file", new FileSystemResource(path));
        parts.part("original_name", originalName);
        return client.post().uri("/v1/spreadsheets/profile")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(parts.build()))
                .retrieve()
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofMinutes(5))
                .block();
    }

    public byte[] transformSpreadsheet(Path path, String originalName, Object operations) {
        var parts = new MultipartBodyBuilder();
        parts.part("file", new FileSystemResource(path));
        parts.part("original_name", originalName);
        parts.part("operations", operations).contentType(MediaType.APPLICATION_JSON);
        var result = client.post().uri("/v1/spreadsheets/transform")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(parts.build()))
                .retrieve()
                .bodyToMono(byte[].class)
                .timeout(Duration.ofMinutes(15))
                .block();
        if (result == null || result.length == 0) throw new IllegalStateException("表格加工失败");
        return result;
    }

    public Map<String, Object> profileData(Path path, String originalName, String sheetName) {
        var parts = new MultipartBodyBuilder();
        parts.part("file", new FileSystemResource(path)).filename(originalName);
        parts.part("original_name", originalName);
        parts.part("sheet_name", sheetName == null ? "" : sheetName);
        var result = client.post().uri("/v1/data-transforms/profile")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(parts.build()))
                .retrieve()
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofMinutes(15)).block();
        if (result == null) throw new IllegalStateException("数据结构读取失败");
        return result;
    }

    public Map<String, Object> generateDataTransform(Object request) {
        var result = client.post().uri("/v1/data-transforms/generate")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(request).retrieve()
                .onStatus(status -> status.isError(), response -> response.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(body -> new IllegalStateException(workerError(response.statusCode().value(), body))))
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofSeconds(165)).block();
        if (result == null) throw new IllegalStateException("加工脚本生成失败");
        return result;
    }

    public Map<String, Object> sampleDataTransform(List<DataTransformInput> inputs, String metadataJson, String script) {
        return sampleDataTransform(inputs, metadataJson, script, "");
    }

    public Map<String, Object> sampleDataTransform(List<DataTransformInput> inputs, String metadataJson,
                                                    String script, String planJson) {
        var parts = transformParts(inputs, metadataJson, script, planJson, "parquet");
        var result = client.post().uri("/v1/data-transforms/sample")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(parts.build())).retrieve()
                .onStatus(status -> status.isError(), response -> response.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(body -> new IllegalStateException(workerError(response.statusCode().value(), body))))
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .timeout(Duration.ofMinutes(30)).block();
        if (result == null) throw new IllegalStateException("数据样本试跑失败");
        return result;
    }

    public void runDataTransform(List<DataTransformInput> inputs, String metadataJson, String script, Path target) {
        runDataTransform(inputs, metadataJson, script, "", "csv", target);
    }

    public void runDataTransform(List<DataTransformInput> inputs, String metadataJson, String script,
                                 String planJson, String outputFormat, Path target) {
        var parts = transformParts(inputs, metadataJson, script, planJson, outputFormat);
        var body = client.post().uri("/v1/data-transforms/run")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(parts.build())).retrieve()
                .onStatus(status -> status.isError(), response -> response.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(errorBody -> new IllegalStateException(
                                workerError(response.statusCode().value(), errorBody))))
                .bodyToFlux(org.springframework.core.io.buffer.DataBuffer.class);
        DataBufferUtils.write(body, target, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)
                .timeout(Duration.ofHours(6)).block();
        try {
            if (!java.nio.file.Files.isRegularFile(target) || java.nio.file.Files.size(target) == 0) {
                throw new IllegalStateException("数据全量加工没有产生结果");
            }
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("数据加工结果无法保存", exception);
        }
    }

    private MultipartBodyBuilder transformParts(List<DataTransformInput> inputs, String metadataJson, String script,
                                                String planJson, String outputFormat) {
        var parts = new MultipartBodyBuilder();
        for (var input : inputs) {
            parts.part("files", new FileSystemResource(input.path())).filename(input.name());
        }
        parts.part("metadata", metadataJson);
        parts.part("script", script);
        parts.part("plan", planJson == null ? "" : planJson);
        parts.part("output_format", outputFormat == null ? "parquet" : outputFormat);
        return parts;
    }

    public record DataTransformInput(String alias, String name, String sheetName, Path path) { }

    public record ParsedDocument(@JsonProperty("file_name") String fileName,
                                 @JsonProperty("media_type") String mediaType,
                                 String title,
                                 @JsonProperty("text_length") long textLength,
                                 List<ParsedChunk> chunks, List<String> warnings) { }
    public record ParsedChunk(int index, String text, Map<String, Object> location,
                              @JsonProperty("content_hash") String contentHash) { }
}
