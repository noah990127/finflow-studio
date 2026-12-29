package com.finflow.studio.office;

import com.finflow.studio.worker.WorkerClient;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.reactive.function.client.WebClientException;
import reactor.core.Exceptions;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeoutException;

/** Fallback page inside the read-only preview frame. Resolve the caller's version and ACL first. */
public final class OfficePreview {
    private OfficePreview() {}

    public static void write(WorkerClient worker, Path path, String name, HttpServletResponse response) throws IOException {
        byte[] bytes;
        try {
            bytes = worker.renderOfficePreview(path, name);
        } catch (RuntimeException failure) {
            if (!(failure instanceof WebClientException || failure instanceof IllegalStateException
                    || Exceptions.unwrap(failure) instanceof TimeoutException)) throw failure;
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            response.setHeader("Retry-After", "30");
            bytes = """
                    <!doctype html><html lang="zh-CN"><meta charset="utf-8"><title>预览暂不可用</title>
                    <main><h2>暂时无法预览这份文件</h2>
                    <p>请稍后重新打开，或下载原件查看。若问题持续，请检查文档服务和预览服务。</p></main></html>
                    """.getBytes(StandardCharsets.UTF_8);
        }
        response.setContentType("text/html; charset=UTF-8");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Cache-Control", "private, no-store");
        response.setContentLength(bytes.length);
        response.setHeader("Content-Disposition", "inline; filename=preview.html");
        response.getOutputStream().write(bytes);
    }
}
