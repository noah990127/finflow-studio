package com.finflow.studio.teamops;

import com.finflow.studio.office.OfficePreview;
import com.finflow.studio.preview.CsvPreviewService;
import com.finflow.studio.worker.WorkerClient;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.util.HtmlUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

@RestController
@RequestMapping("/api/teamops/{tenant}/tasks/{id}")
public class TeamEvidenceController {
    private final TeamEvidence evidence;

    private final WorkerClient worker;
    private final CsvPreviewService csv;

    public TeamEvidenceController(TeamEvidence evidence, WorkerClient worker, CsvPreviewService csv) {
        this.evidence = evidence;
        this.worker = worker;
        this.csv = csv;
    }

    @GetMapping("/outputs")
    ResponseEntity<TeamEvidence.Outputs> outputs(@PathVariable String tenant, @PathVariable String id,
            @RequestParam String projectId, @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "1") int page) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(evidence.outputs(tenant,id,projectId,q,page));
    }

    @GetMapping("/evidence/{version}")
    ResponseEntity<byte[]> download(@PathVariable String tenant, @PathVariable String id, @PathVariable long version,
                                    @RequestParam(defaultValue="0") int index) {
        var file = evidence.download(tenant,id,version,index);
        var disposition = ContentDisposition.attachment().filename(file.attachment().name(), StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION,disposition.toString())
                .header("X-Content-Type-Options","nosniff")
                .header("Content-Security-Policy","default-src 'none'; sandbox")
                .contentType(MediaType.APPLICATION_OCTET_STREAM).body(file.bytes());
    }

    // Resolve the immutable, shared copy through the same ACL, per-file audit and
    // integrity check as the download. Never look up the author's private file.
    @GetMapping("/evidence/{version}/rendered-preview")
    void preview(@PathVariable String tenant, @PathVariable String id, @PathVariable long version,
                 @RequestParam(defaultValue="0") int index, HttpServletResponse response) throws IOException {
        var file = evidence.download(tenant, id, version, index);
        var format = file.attachment().format().toLowerCase(java.util.Locale.ROOT);
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        if (format.equals("pdf")) {
            response.setContentType("application/pdf");
            response.setHeader("Content-Security-Policy", "default-src 'none'; frame-ancestors 'self'; object-src 'self' blob:");
            response.setHeader("Content-Disposition", "inline; filename=preview.pdf");
            response.getOutputStream().write(file.bytes());
            return;
        }
        if (!List.of("docx", "xlsx", "pptx", "csv").contains(format)) {
            throw new IllegalArgumentException("该成果格式不支持预览");
        }
        response.setHeader("Content-Security-Policy",
                "default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:; frame-ancestors 'self'; sandbox");
        var temp = Files.createTempFile("studio-evidence-", "." + format);
        try {
            Files.write(temp, file.bytes());
            if (!format.equals("csv")) {
                OfficePreview.write(worker, temp, "result." + format, response);
                return;
            }
            var data = csv.preview(temp, null, 60);
            var html = new StringBuilder("""
                    <!doctype html><html lang="zh-CN"><meta charset="utf-8"><title>成果预览</title>
                    <style>body{font:14px/1.5 sans-serif;color:#21364d}table{border-collapse:collapse}
                    td,th{border:1px solid #dfe7ef;padding:6px;white-space:pre-wrap;overflow-wrap:anywhere}
                    th{position:sticky;top:0;background:#f3f6fa}</style>
                    <p>预览前 60 行、30 列，每格最多 256 字。请下载原件核对全部数据。</p><table>
                    """);
            row(html, data.columns(), "th");
            for (var values : data.rows()) row(html, values, "td");
            response.setContentType("text/html; charset=UTF-8");
            response.getWriter().write(html.append("</table></html>").toString());
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void row(StringBuilder html, List<String> values, String tag) {
        html.append("<tr>");
        for (var cell : values.stream().limit(30).toList()) {
            var value = cell.length() <= 256 ? cell : cell.substring(0, 255) + "…";
            html.append('<').append(tag).append('>').append(HtmlUtils.htmlEscape(value, "UTF-8"))
                    .append("</").append(tag).append('>');
        }
        html.append("</tr>");
    }
}
