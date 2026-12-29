package com.finflow.studio.office;

import com.finflow.studio.auth.ActorContext;
import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.finflow.studio.data.ExtractJobService;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.office.OfficeModels.CallbackRequest;
import com.finflow.studio.office.OfficeModels.SessionResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class OfficeSessionService {
    private static final String TOKEN_ISSUER = "finflow-office";
    private static final String CONTENT_AUDIENCE = "onlyoffice-content";
    private static final String CALLBACK_AUDIENCE = "onlyoffice-callback";
    private final JdbcClient jdbc;
    private final KnowledgeService knowledge;
    private final ExtractJobService extracts;
    private final DeliverableService deliverables;
    private final WebClient webClient;
    private final boolean enabled;
    private final String documentServerUrl;
    private final String apiBaseUrl;
    private final String internalDocumentServerUrl;
    private final String jwtSecret;
    private final long maxEditorFileBytes;

    public OfficeSessionService(JdbcClient jdbc, KnowledgeService knowledge, ExtractJobService extracts,
                                DeliverableService deliverables,
                                @Value("${finflow.office.enabled:false}") boolean enabled,
                                @Value("${finflow.office.document-server-url:http://localhost:8082}") String documentServerUrl,
                                @Value("${finflow.office.api-base-url:http://java-api:8080}") String apiBaseUrl,
                                @Value("${finflow.office.internal-document-server-url:http://onlyoffice-documentserver}") String internalDocumentServerUrl,
                                @Value("${finflow.office.jwt-secret:}") String jwtSecret,
                                @Value("${finflow.office.max-editor-file-bytes:314572800}") long maxEditorFileBytes) {
        this.jdbc = jdbc;
        this.knowledge = knowledge;
        this.extracts = extracts;
        this.deliverables = deliverables;
        this.webClient = WebClient.builder().codecs(configurer ->
                configurer.defaultCodecs().maxInMemorySize(512 * 1024 * 1024)).build();
        this.enabled = enabled;
        this.documentServerUrl = stripSlash(documentServerUrl);
        this.apiBaseUrl = stripSlash(apiBaseUrl);
        this.internalDocumentServerUrl = stripSlash(internalDocumentServerUrl);
        this.jwtSecret = jwtSecret;
        this.maxEditorFileBytes = maxEditorFileBytes;
    }

    public SessionResponse createFileSession(String resourceId) {
        return createFileSession(resourceId, "edit");
    }

    public SessionResponse createFileSession(String resourceId, String mode) {
        return createFileSession(resourceId, mode, null);
    }

    public SessionResponse createFileSession(String resourceId, String mode, Integer requestedVersion) {
        var file = knowledge.get(resourceId);
        if (requestedVersion==null && "edit".equals(normalizeMode(mode))) requireSolo("files",resourceId);
        if (file.sizeBytes() > maxEditorFileBytes) return fileTooLarge(resourceId, file.sizeBytes());
        var version = requestedVersion == null ? file.currentVersion() : requestedVersion;
        if (requestedVersion != null) { knowledge.filePath(resourceId, version); mode = "view"; }
        return createSession(resourceId, file.name(), version,
                contentUrl("files", resourceId, version),
                callbackUrl("files", resourceId, version),
                resourceId, mode);
    }

    @Transactional
    public SessionResponse createExtractSession(String extractJobId) {
        return createExtractSession(extractJobId, "edit");
    }

    @Transactional
    public SessionResponse createExtractSession(String extractJobId, String mode) {
        if (!enabled) return unavailable(extractJobId);
        var job = extracts.get(extractJobId);
        if (!"SUCCEEDED".equals(job.status())) throw new IllegalStateException("数据采集完成后才能在线编辑");
        var workingId = jdbc.sql("select resource_id from office_working_copy where source_kind = 'EXTRACT' and source_id = :id")
                .param("id", extractJobId).query(String.class).optional().orElse(null);
        if (workingId == null) {
            var copy = knowledge.importFile(job.projectId(), job.outputName(), "text/csv", extracts.outputPath(extractJobId));
            workingId = copy.id();
            jdbc.sql("""
                    insert into office_working_copy(source_kind, source_id, resource_id, created_at)
                    values ('EXTRACT', :sourceId, :resourceId, :now)
                    """).param("sourceId", extractJobId).param("resourceId", workingId)
                    .param("now", Instant.now()).update();
        }
        return createFileSession(workingId, mode);
    }

    public SessionResponse createDeliverableSession(String resourceId) {
        return createDeliverableSession(resourceId, "edit");
    }

    public SessionResponse createDeliverableSession(String resourceId, String mode) {
        return createDeliverableSession(resourceId, mode, null);
    }

    public SessionResponse createDeliverableSession(String resourceId, String mode, Integer requestedVersion) {
        var item = deliverables.get(resourceId);
        if (requestedVersion==null && "edit".equals(normalizeMode(mode))) requireSolo("deliverables",resourceId);
        var extension = item.format().equalsIgnoreCase("mermaid") ? "mmd" : item.format().toLowerCase(Locale.ROOT);
        if (extension.equals("mmd")) throw new IllegalArgumentException("Mermaid 请使用文本编辑器，不通过 ONLYOFFICE 编辑");
        var version = requestedVersion == null ? item.currentVersion() : requestedVersion;
        if (requestedVersion != null) { deliverables.path(resourceId, version); mode = "view"; }
        return createSession(resourceId, item.name() + "." + extension, version,
                contentUrl("deliverables", resourceId, version),
                callbackUrl("deliverables", resourceId, version),
                resourceId, mode);
    }

    private String contentUrl(String kind, String id, int version) {
        var token = issueAccessToken(CONTENT_AUDIENCE, kind, id, version);
        return apiBaseUrl + "/api/office/" + kind + "/" + id + "/content?version=" + version + "&token=" + token;
    }

    private String callbackUrl(String kind, String id, int version) {
        var token = issueAccessToken(CALLBACK_AUDIENCE, kind, id, version);
        return apiBaseUrl + "/api/office/" + kind + "/" + id + "/callback?version=" + version + "&accessToken=" + token;
    }

    private String issueAccessToken(String audience, String kind, String id, int version) {
        var now = Instant.now();
        return JWT.create().withIssuer(TOKEN_ISSUER).withAudience(audience)
                .withSubject(ActorContext.current()).withClaim("kind", kind).withClaim("resourceId", id)
                .withClaim("version", version).withIssuedAt(Date.from(now))
                .withExpiresAt(Date.from(now.plus(1, ChronoUnit.HOURS))).sign(Algorithm.HMAC256(jwtSecret));
    }

    private SessionResponse createSession(String id, String name, int version, String downloadUrl,
                                          String callbackUrl, String workingResourceId, String requestedMode) {
        return editor(name,downloadUrl,callbackUrl,workingResourceId,requestedMode,id+"-v"+version,null,ActorContext.current());
    }

    boolean readyForSharing() { return enabled && !jwtSecret.isBlank() && jwtSecret.length()>=32; }
    long limit() { return maxEditorFileBytes; }
    String apiBase() { return apiBaseUrl; }
    String internalBase() { return internalDocumentServerUrl; }

    private void requireSolo(String kind,String id) {
        if (jdbc.sql("select count(*) from office_live where live_resource=:ref and expires_at>current_timestamp")
                .param("ref",kind+"/"+id).query(Integer.class).single()>0)
            throw new IllegalStateException("原件已开启共编，请点「进入协同」加入，或先结束共编。");
    }

    SessionResponse editor(String name,String downloadUrl,String callbackUrl,String workingResourceId,
                           String requestedMode,String key,Integer generation,String displayName) {
        if (!enabled) return unavailable(workingResourceId);
        if (jwtSecret.isBlank()) throw new IllegalStateException("ONLYOFFICE JWT 密钥尚未配置");
        var mode = normalizeMode(requestedMode);
        var readOnly = mode.equals("view");
        var extension = extension(name);
        var document = new LinkedHashMap<String, Object>();
        document.put("fileType", extension);
        document.put("key", key);
        document.put("title", name);
        document.put("url", downloadUrl);
        document.put("permissions", Map.of("edit", !readOnly, "download", true, "print", true,
                "comment", !readOnly, "fillForms", !readOnly, "modifyFilter", !readOnly));
        var editor = new LinkedHashMap<String, Object>();
        if (!readOnly) editor.put("callbackUrl", callbackUrl);
        editor.put("lang", "zh-CN");
        editor.put("mode", mode);
        editor.put("user", Map.of("id", ActorContext.current(), "name", displayName));
        if (generation!=null) editor.put("coEditing",Map.of("mode","fast","change",false));
        editor.put("customization", readOnly
                ? Map.of("compactHeader", true, "hideRightMenu", true, "toolbarNoTabs", false)
                : Map.of("autosave", true, "compactHeader", true, "forcesave", true));
        var config = new LinkedHashMap<String, Object>();
        config.put("documentType", documentType(extension));
        config.put("document", document);
        config.put("editorConfig", editor);
        config.put("height", "100%");
        config.put("width", "100%");
        config.put("token", JWT.create().withIssuer(TOKEN_ISSUER).withSubject(ActorContext.current())
                .withClaim("purpose", "onlyoffice-editor").withPayload(config).withIssuedAt(Instant.now())
                .withExpiresAt(Instant.now().plusSeconds(generation==null?3600:120))
                .sign(Algorithm.HMAC256(jwtSecret)));
        return new SessionResponse(true, documentServerUrl, workingResourceId, "", config, generation);
    }

    public ContentResource fileContent(String resourceId, int version, String token) {
        var actor = verifyAccessToken(token, CONTENT_AUDIENCE, "files", resourceId, version);
        try (var ignored = ActorContext.bind(actor)) {
            var file = knowledge.get(resourceId);
            return new ContentResource(knowledge.filePath(resourceId, version), file.name(), file.mediaType());
        }
    }

    public ContentResource deliverableContent(String resourceId, int version, String token) {
        var actor = verifyAccessToken(token, CONTENT_AUDIENCE, "deliverables", resourceId, version);
        try (var ignored = ActorContext.bind(actor)) {
            var item = deliverables.get(resourceId);
            var extension = item.format().equalsIgnoreCase("mermaid") ? "mmd" : item.format().toLowerCase(Locale.ROOT);
            return new ContentResource(deliverables.path(resourceId, version), item.name() + "." + extension,
                    deliverableMediaType(item.format()));
        }
    }

    private String verifyAccessToken(String token, String audience, String kind, String resourceId, int version) {
        if (token == null || token.isBlank()) throw new IllegalArgumentException("Office 文件地址缺少签名");
        try {
            var decoded = JWT.require(Algorithm.HMAC256(jwtSecret)).withIssuer(TOKEN_ISSUER)
                    .withAudience(audience).build().verify(token);
            if (!kind.equals(decoded.getClaim("kind").asString())
                    || !resourceId.equals(decoded.getClaim("resourceId").asString())
                    || !Integer.valueOf(version).equals(decoded.getClaim("version").asInt())) {
                throw new IllegalArgumentException("Office 文件签名与请求不匹配");
            }
            return decoded.getSubject();
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalArgumentException("Office 文件签名无效或已过期");
        }
    }

    private String normalizeMode(String value) {
        var mode = value == null ? "edit" : value.trim().toLowerCase(Locale.ROOT);
        if (!List.of("view", "edit").contains(mode)) throw new IllegalArgumentException("Office 打开模式只支持查看或编辑");
        return mode;
    }

    private SessionResponse unavailable(String resourceId) {
        return new SessionResponse(false, documentServerUrl, resourceId,
                "ONLYOFFICE Document Server 尚未启动", Map.of());
    }

    private SessionResponse fileTooLarge(String resourceId, long sizeBytes) {
        return new SessionResponse(false, documentServerUrl, resourceId,
                "文件大小 " + humanSize(sizeBytes) + "，超过在线 Office 编辑上限 "
                        + humanSize(maxEditorFileBytes) + "，请使用大型表格模式", Map.of());
    }

    private String humanSize(long bytes) {
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1024d / 1024d);
    }

    public Map<String, Integer> fileCallback(String resourceId, int editingVersion, String accessToken, CallbackRequest request,
                                             String authorization) {
        verifyProof(request,authorization,resourceId+"-v"+editingVersion,false);
        var actor = verifyAccessToken(accessToken, CALLBACK_AUDIENCE, "files", resourceId, editingVersion);
        try (var ignored = ActorContext.bind(actor)) {
            if (!shouldSave(request)) return Map.of("error", 0);
            requireSolo("files",resourceId);
            var file = knowledge.get(resourceId);
            if (file.currentVersion() != editingVersion) throw new IllegalStateException("文件已有更新版本，本次编辑未覆盖最新内容");
            knowledge.createTextVersion(resourceId,editingVersion,downloadEdited(request.url()));
            return Map.of("error", 0);
        }
    }

    public Map<String, Integer> deliverableCallback(String resourceId, int editingVersion, String accessToken,
                                                    CallbackRequest request,
                                                    String authorization) {
        verifyProof(request,authorization,resourceId+"-v"+editingVersion,false);
        var actor = verifyAccessToken(accessToken, CALLBACK_AUDIENCE, "deliverables", resourceId, editingVersion);
        try (var ignored = ActorContext.bind(actor)) {
            if (!shouldSave(request)) return Map.of("error", 0);
            requireSolo("deliverables",resourceId);
            deliverables.createEditedVersion(resourceId, editingVersion, downloadEdited(request.url()));
            return Map.of("error", 0);
        }
    }

    private boolean shouldSave(CallbackRequest request) {
        return request.status() != null && List.of(2, 6).contains(request.status());
    }

    byte[] downloadEdited(String url) {
        if (url == null || url.isBlank()) throw new IllegalArgumentException("ONLYOFFICE 回调缺少保存地址");
        var downloadUri = URI.create(url);
        var local=URI.create(internalDocumentServerUrl);
        var browser=URI.create(documentServerUrl);
        // In the same-origin install Nginx publishes the editor below /office/. The signed
        // URL's authority is never used for I/O. Only its cache path is resolved internally.
        boolean proxied=documentServerUrl.startsWith("/") && downloadUri.getHost()!=null
                && downloadUri.getRawPath().startsWith(documentServerUrl+"/cache/files/");
        if (!sameOrigin(local,downloadUri) && !sameOrigin(browser,downloadUri) && !proxied) {
            throw new IllegalArgumentException("ONLYOFFICE 返回了不受信任的文件地址");
        }
        // Reverse proxies can publish a different host. Fetch bytes only from the configured internal origin.
        String path=downloadUri.getRawPath();
        int marker=path.indexOf("/cache/files/");
        if (marker<0 || downloadUri.getPath().contains("..") || downloadUri.getFragment()!=null
                || downloadUri.getRawPath().toLowerCase(Locale.ROOT).matches(".*%(25|2f|5c|00).*"))
            throw new IllegalArgumentException("ONLYOFFICE 文件地址不正确");
        var target=URI.create(internalDocumentServerUrl+path.substring(marker)
                +(downloadUri.getRawQuery()==null?"":"?"+downloadUri.getRawQuery()));
        byte[] bytes;
        try {
            bytes=webClient.get().uri(target).retrieve().bodyToMono(byte[].class).block(java.time.Duration.ofSeconds(60));
        } catch (RuntimeException failure) {
            throw new IllegalStateException("无法从在线编辑器获取已保存版本，请重试保存");
        }
        if (bytes!=null && bytes.length>maxEditorFileBytes) throw new IllegalArgumentException("编辑结果超过上限");
        if (bytes == null || bytes.length == 0) throw new IllegalStateException("ONLYOFFICE 没有返回保存内容");
        return bytes;
    }

    private static boolean sameOrigin(URI base,URI actual) {
        return base.getHost()!=null && base.getPort()==actual.getPort() && actual.getUserInfo()==null
                && base.getHost().equalsIgnoreCase(actual.getHost()) && base.getScheme().equalsIgnoreCase(actual.getScheme());
    }

    // An editor configuration JWT or an unsigned callback URL alone must never authorize a write.
    long verifyProof(CallbackRequest request,String authorization,String key,boolean shared) {
        if (!enabled || jwtSecret.isBlank() || request==null || !key.equals(request.key()) || request.status()==null)
            throw new IllegalArgumentException("ONLYOFFICE 文档标识不匹配");
        var token=request.token();
        if ((token==null || token.isBlank()) && authorization!=null && authorization.startsWith("Bearer "))
            token=authorization.substring(7);
        if (token==null || token.isBlank()) throw new IllegalArgumentException("ONLYOFFICE 回调缺少签名");
        try {
            var jwt=JWT.require(Algorithm.HMAC256(jwtSecret)).build().verify(token);
            var claims=jwt.getClaim("payload").asMap();
            String signedKey=claims==null?jwt.getClaim("key").asString():(String)claims.get("key");
            Number status=claims==null?jwt.getClaim("status").asInt():(Number)claims.get("status");
            String url=claims==null?jwt.getClaim("url").asString():(String)claims.get("url");
            if (!key.equals(signedKey) || (shared || shouldSave(request) || status!=null) &&
                    (status==null || status.intValue()!=request.status() || shouldSave(request)
                        && (url==null || !url.equals(request.url())))) throw new IllegalArgumentException();
            var time=claims==null?jwt.getClaim("lastsave").asString():claims.get("lastsave");
            if (time instanceof String stamp) {
                try { return Instant.parse(stamp).toEpochMilli(); }
                catch (java.time.format.DateTimeParseException ignored) { }
            }
            return 0;
        } catch (Exception exception) { throw new IllegalArgumentException("ONLYOFFICE 回调签名或内容无效"); }
    }

    private String deliverableMediaType(String format) {
        return switch (format.toLowerCase(Locale.ROOT)) {
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "pdf" -> "application/pdf";
            case "csv" -> "text/csv; charset=UTF-8";
            default -> "application/octet-stream";
        };
    }

    public record ContentResource(Path path, String name, String mediaType) { }

    private String extension(String name) {
        var dot = name.lastIndexOf('.');
        if (dot < 0) throw new IllegalArgumentException("文件格式不支持在线编辑");
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private String documentType(String extension) {
        if (List.of("doc", "docx", "odt", "rtf", "txt").contains(extension)) return "word";
        if (List.of("xls", "xlsx", "xlsm", "ods", "csv").contains(extension)) return "cell";
        if (List.of("ppt", "pptx", "odp").contains(extension)) return "slide";
        if (extension.equals("pdf")) return "pdf";
        throw new IllegalArgumentException("当前文件格式不支持 ONLYOFFICE 在线编辑");
    }

    private String stripSlash(String value) { return value.endsWith("/") ? value.substring(0, value.length() - 1) : value; }
}
