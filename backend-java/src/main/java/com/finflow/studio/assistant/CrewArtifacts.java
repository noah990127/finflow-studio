package com.finflow.studio.assistant;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.deliverable.DeliverableModels.CreateRequest;
import com.finflow.studio.deliverable.DeliverableModels.SectionRequest;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.workspace.ResourceVisibilityService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Explicit, version-pinned personal file input and fresh, versioned office outputs. */
@Service
public class CrewArtifacts {
    public record Source(String id, int version) {}
    public record Choice(String id, int version, String name) {}
    public record Material(String name, String text) {}
    public record Output(String projectId, String resourceId, int version, String checksum, String name, String format) {
        public Output {
            // Jobs created before format-aware delivery always published a DOCX.
            format = format == null ? "docx" : format;
            requireFormat(format);
        }
        public Output(String projectId, String resourceId, int version, String checksum, String name) {
            this(projectId,resourceId,version,checksum,name,"docx");
        }
    }

    private static void requireFormat(String format) {
        if (!List.of("docx","xlsx","pptx","pdf").contains(Objects.toString(format,"")))
            throw new IllegalArgumentException("请选择 Word、Excel、PowerPoint 或 PDF 成果");
    }
    private record File(Choice choice, String checksum) {}
    private record Content(String name, String text, Map<String,BigDecimal> totals, String checksum) {}
    public record Input(String name, int version, String checksum, String text) {}
    public record Batch(List<Source> sources, List<Input> inputs, String comparison) {
        public Batch {
            validate(sources);
            sources = List.copyOf(sources);
            inputs = List.copyOf(inputs);
            if (inputs.size()>sources.size()) throw unavailable();
            int size = comparison.length();
            for (var item : inputs) {
                if (item.text().length()>12000) throw new MaterialLimit();
                size+=item.text().length();
            }
            if (size>24000) throw new MaterialLimit();
        }

        static void validate(List<Source> sources) {
            if (sources==null || sources.size()<2 || sources.size()>DailyEvidence.MAX_FILES)
                throw new IllegalArgumentException("批量整理需要 2 到 50 份资料");
            var ids = new HashSet<String>();
            for (var source : sources) {
                if (source==null || source.id()==null || source.id().isBlank() || source.id().length()>64
                        || source.version()<1 || !ids.add(source.id()))
                    throw new IllegalArgumentException("请选择互不重复的资料和有效版本");
            }
        }

        void addInputs(Map<String,String> fields) { addInputs(fields,false); }

        void addInputs(Map<String,String> fields,boolean daily) {
            if (inputs.size()!=sources.size()) throw unavailable();
            if (daily && inputs.size()>4) DailyEvidence.addReports(inputs,fields);
            else for (int i=0;i<inputs.size();i++) {
                var item=inputs.get(i);
                fields.put("资料 " + (i+1) + " · 第 " + item.version() + " 版",item.text());
            }
            if (!comparison.isBlank()) fields.put("同名列核对结果",comparison);
        }
    }

    static final class MaterialLimit extends IllegalArgumentException {
        MaterialLimit() { super("每份资料的解析内容限 12000 字，多份共限 24000 字。请精简资料后新建协作。"); }
    }

    private final JdbcClient jdbc;
    private final ProjectService projects;
    private final KnowledgeService files;
    private final ResourceVisibilityService visibility;
    private final DeliverableService deliverables;
    private final JsonMapper json;

    public CrewArtifacts(JdbcClient jdbc, ProjectService projects, KnowledgeService files,
                         ResourceVisibilityService visibility, DeliverableService deliverables, JsonMapper json) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.files = files;
        this.visibility = visibility;
        this.deliverables = deliverables;
        this.json = json;
    }

    private void requireProject(String projectId) {
        if (!ActorContext.isBound() || projectId == null || projectId.isBlank())
            throw new AccessDeniedException("请先打开自己的工作项目");
        if (!"ACTIVE".equals(projects.get(projectId).status()))
            throw new AccessDeniedException("当前项目不可用");
    }

    private static final String PARSED = """
            select f.id,v.version_number,case when v.version_number=f.current_version then f.name else v.original_name end,
                   v.checksum from file_resource f
            join file_version v on v.resource_id=f.id
            where f.project_id=:project and f.status='READY' and v.parse_status='READY'
              and exists (select 1 from knowledge_ref k where k.file_version_id=v.id and k.project_id=f.project_id)
              and not exists (select 1 from technical_artifact a where a.project_id=f.project_id and a.resource_id=f.id)
              and (lower(case when v.version_number=f.current_version then f.name else v.original_name end) not like '%.csv'
               and lower(case when v.version_number=f.current_version then f.name else v.original_name end) not like '%.tsv'
               or v.size_bytes<=%d)
            """.replace("%d",Integer.toString(CrewTable.MAX_BYTES));
    private static final String AVAILABLE=PARSED+" and v.version_number=f.current_version";

    List<Choice> canvasChoices(String projectId,List<Source> original) {
        var choices=new ArrayList<>(choices(projectId));
        if (original.isEmpty()) return choices;
        var hidden=visibility.internalIds(projectId);
        var ids=original.stream().map(Source::id).toList();
        jdbc.sql(PARSED+" and f.id in (:ids) and v.version_number<f.current_version")
                .param("project",projectId).param("ids",ids)
                .query((r,n)->new Choice(r.getString(1),r.getInt(2),r.getString(3))).list().stream()
                .filter(c->!hidden.contains(c.id()) && original.contains(new Source(c.id(),c.version())))
                .forEach(choices::add);
        return choices;
    }

    public List<Choice> choices(String projectId) {
        requireProject(projectId);
        var hidden = visibility.internalIds(projectId);
        return jdbc.sql(AVAILABLE + " order by f.updated_at desc,f.id").param("project",projectId)
                .query((rs,n) -> new Choice(rs.getString(1),rs.getInt(2),rs.getString(3))).list()
                .stream().filter(item -> !hidden.contains(item.id())).toList();
    }

    private File current(String projectId, Source source) {
        return lookup(projectId,source,false);
    }

    private File lookup(String projectId,Source source,boolean original) {
        requireProject(projectId);
        if (source == null || source.id() == null || source.id().isBlank() || source.id().length() > 64
                || source.version() < 1) throw new IllegalArgumentException("请选择资料和版本");
        if (visibility.internalIds(projectId).contains(source.id())) throw unavailable();
        return jdbc.sql((original?PARSED:AVAILABLE) + " and f.id=:id and v.version_number=:version and v.version_number<=f.current_version")
                .param("project",projectId).param("id",source.id()).param("version",source.version())
                .query((rs,n) -> new File(new Choice(rs.getString(1),rs.getInt(2),rs.getString(3)),rs.getString(4)))
                .optional().orElseThrow(CrewArtifacts::unavailable);
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("资料不可用、尚未解析或已更新，请重新核对文件版本");
    }

    public void verify(String projectId, Source source) {
        current(projectId,source);
    }

    /**
     * Hold these locks only for the checkpoint transaction, never across inference or rendering.
     * Project first, then files in stable order. A writer that already holds a file could need a
     * project FK lock, so fail closed instead of waiting in reverse order. Re-read after locking.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockInputs(String projectId, Source source, Batch batch) {
        if (!ActorContext.isBound() || (source == null) == (batch == null)) throw unavailable();
        if (jdbc.sql("""
                select id from project where id=:project and owner_id=:actor
                    and status='ACTIVE' and not deleted for update
                """).param("project",projectId).param("actor",ActorContext.current())
                .query(String.class).optional().isEmpty()) throw unavailable();
        var ids = batch==null ? List.of(source.id()) : batch.sources().stream().map(Source::id).sorted().toList();
        var locked = jdbc.sql("""
                select id from file_resource where project_id=:project and id in (:ids)
                order by id for update nowait
                """).param("project",projectId).param("ids",ids).query(String.class).list();
        if (locked.size()!=ids.size()) throw unavailable();
        if (batch==null) verify(projectId,source);
        else verifyBatch(projectId,batch);
    }

    // Preflight for private drafts only. The parse workers commit metadata before publishing
    // evidence. Do not read any content or reserve an inference slot until all files are ready.
    int pendingDaily(String projectId, List<Source> sources) {
        requireProject(projectId);
        var ids=sources.stream().map(Source::id).toList();
        if (ids.isEmpty() || !java.util.Collections.disjoint(visibility.internalIds(projectId),ids))
            throw unavailable();
        var states=jdbc.sql("""
                select f.id,f.current_version,f.status,v.parse_status from file_resource f
                  join file_version v on v.resource_id=f.id and v.version_number=f.current_version
                where f.project_id=:project and f.id in (:ids)
                  and not exists (select 1 from technical_artifact a where a.project_id=f.project_id and a.resource_id=f.id)
                """).param("ids",ids).param("project",projectId)
                .query((r,n)->Map.entry(new Source(r.getString(1),r.getInt(2)),r.getString(3)+"/"+r.getString(4)))
                .list().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,Map.Entry::getValue));
        int pending=0;
        for (int i=0;i<sources.size();i++) {
            var state=states.get(sources.get(i));
            if ("PROCESSING/QUEUED".equals(state) || "PROCESSING/PROCESSING".equals(state)
                    || "PROCESSING/READY".equals(state)) pending++;
            else if (!"READY/READY".equals(state)) throw new DailyEvidence.Invalid(
                    "资料 "+(i+1)+" 解析失败、不可用或已换版，请检查原件并重试。");
        }
        return pending;
    }

    public void verifyBatch(String projectId, Batch batch) {
        requireProject(projectId);
        var ids=batch.sources().stream().map(Source::id).toList();
        if (!java.util.Collections.disjoint(visibility.internalIds(projectId),ids)) throw unavailable();
        var rows=jdbc.sql(AVAILABLE+" and f.id in (:ids)").param("project",projectId).param("ids",ids)
                .query((r,n)->new File(new Choice(r.getString(1),r.getInt(2),r.getString(3)),r.getString(4)))
                .list().stream().collect(java.util.stream.Collectors.toMap(f->f.choice().id(),f->f));
        for (int i=0;i<batch.sources().size();i++) {
            var source=batch.sources().get(i);
            var file=rows.get(source.id());
            if (file==null || source.version()!=file.choice().version()) throw unavailable();
            if (i<batch.inputs().size()) {
                var saved=batch.inputs().get(i);
                if (saved.version()!=source.version() || !file.checksum().equals(saved.checksum())
                        || !file.choice().name().equals(saved.name())) throw unavailable();
            }
        }
    }

    public Batch readBatch(String projectId, List<Source> sources) {
        Batch.validate(sources);
        var inputs = new ArrayList<Input>();
        var tables = new ArrayList<Map<String,BigDecimal>>();
        int length = 0;
        for (var source : sources) {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            var file = content(projectId,source);
            length += file.text().length();
            if (file.text().length()>12000 || length>24000) throw new MaterialLimit();
            inputs.add(new Input(file.name(),source.version(),file.checksum(),file.text()));
            tables.add(file.totals());
        }
        var result = new Batch(sources,inputs,CrewTable.compare(tables));
        verifyBatch(projectId,result);
        return result;
    }

    Input daily(String projectId,Source source,int limit,java.util.function.BiFunction<String,Integer,String> reduce) {
        var file=content(projectId,source);
        return new Input(file.name(),source.version(),file.checksum(),DailyEvidence.fit(file.text(),limit,reduce));
    }

    public Material read(String projectId, Source source) {
        var file=content(projectId,source);
        String material="资料　" + file.name() + "　第 " + source.version() + " 版\n" + file.text();
        if (material.length()>12000) throw new MaterialLimit();
        return new Material(file.name(),material);
    }

    private Content content(String projectId, Source source) {
        var result=content(source,current(projectId,source));
        verify(projectId,source);
        return result;
    }

    // A saved canvas can revisit the exact original version. A newly selected source must still be current.
    Material canvasRead(String projectId,Source source,List<Source> original,String keyword) {
        boolean pinned=original.contains(source);
        var before=lookup(projectId,source,pinned);
        var data=content(source,before);
        if (!before.equals(lookup(projectId,source,pinned))) throw unavailable();
        String header="资料　"+data.name()+"　第 "+source.version()+" 版\n";
        String text=data.text();
        if (keyword!=null && !keyword.isBlank()) {
            var needle=keyword.strip();
            if (needle.length()>100 || needle.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("定位词限 100 字，不能换行");
            int hit=text.indexOf(needle);
            if (hit<0) throw new IllegalArgumentException("已解析片段中没有该定位词，请核对原件或更换关键词");
            int start=Math.max(0,hit-4800), end=Math.min(text.length(),hit+5000);
            if (start>0 && Character.isLowSurrogate(text.charAt(start))) start--;
            if (end<text.length() && Character.isLowSurrogate(text.charAt(end))) end++;
            header+="仅核对首个匹配位置附近的解析片段，不代表全文。\n";
            text=text.substring(start,end);
        }
        if (header.length()+text.length()>12000)
            throw new IllegalArgumentException("资料超过 12000 字，请填写定位词，按首个匹配位置附近的片段核对");
        return new Material(data.name(),header+text);
    }

    private Content content(Source source,File file) {
        String name = file.choice().name();
        String lower = name.toLowerCase(Locale.ROOT);
        String content;
        Map<String,BigDecimal> totals = Map.of();
        if (lower.endsWith(".csv") || lower.endsWith(".tsv")) {
            var table = CrewTable.read(files.filePath(source.id(),source.version()),file.checksum(),
                    lower.endsWith(".tsv") ? '\t' : ',');
            totals = table.totals();
            content = table.text();
        } else {
            var data = json.readTree(files.versionEvidence(source.id(),source.version()));
            var text = new StringBuilder("以下为已解析的文本片段，相邻片段可能有重叠。");
            String warnings = data.path("parseWarnings").asText("");
            if (!warnings.isBlank()) text.append("\n解析提示　").append(warnings);
            for (var chunk : data.path("chunks")) {
                var location = chunk.path("location");
                text.append("\n\n");
                for (var key : List.of("page","sheet","slide","paragraph","table","rows","start_seconds","end_seconds")) {
                    if (location.has(key)) text.append(key).append(' ').append(location.path(key).asText()).append(' ');
                }
                text.append(chunk.path("text").asText());
            }
            content = text.toString();
        }
        return new Content(name,content,totals,file.checksum());
    }

    public Output publish(String projectId, String runId, String title, String text) {
        return save(render(projectId, runId, title, text));
    }

    public Output publish(String projectId, String runId, String title, String text, String format) {
        return save(render(projectId,runId,title,text,format));
    }

    DeliverableService.Rendered render(String projectId, String runId, String title, String text) {
        return render(projectId,runId,title,text,"docx");
    }

    DeliverableService.Rendered render(String projectId, String runId, String title, String text, String format) {
        requireProject(projectId);
        requireFormat(format);
        if (runId == null || runId.isBlank() || runId.length() > 64)
            throw new IllegalArgumentException("缺少协作记录");
        if (text == null || text.isBlank() || text.length() > 16000)
            throw new IllegalArgumentException("请检查交付内容，正文支持 1 至 16000 字");
        String name = title;
        String subtitle = "由 AI 成员生成 · " + Instant.now().truncatedTo(ChronoUnit.SECONDS) + " · 请对照原始材料核对";
        var body=sections(text);
        if ("pptx".equals(format)) {
            // The native slide renderer treats leading JSON in paragraphs as a deck definition.
            // Send only fixed headings and plain bullet text, never a model-defined layout.
            if (body.size()>1 && body.getFirst().paragraphs().isEmpty()) {
                name=body.removeFirst().heading();
            }
            body=body.stream().map(CrewArtifacts::slide).toList();
        }
        // Storage and attachment APIs append the chosen extension once.
        name = Objects.toString(name,"").replaceAll("[\\p{Cntrl}/\\\\]+"," ").strip();
        if (name.length() > 120) name = name.substring(0, Character.isHighSurrogate(name.charAt(119)) ? 119 : 120);
        name=name.strip().replaceFirst("(?i)(?:\\.(?:docx?|xlsx?|pptx?|pdf|csv)\\s*)+$","").strip();
        if (name.isBlank()) name = "工作成果";
        return deliverables.render(new CreateRequest(projectId,null,name,subtitle,
                format,null,false,"IEEE",body,"fixed",Map.of("crewRun",runId)));
    }

    byte[] exportCanvas(String projectId,int version,String text,String format) {
        requireProject(projectId);
        if (!"docx".equals(format) && !"pdf".equals(format)) throw new IllegalArgumentException("请选择 Word 或 PDF");
        if (text.isBlank() || text.length()>16000) throw new IllegalArgumentException("排版导出支持 1 至 16000 字，请精简或下载原稿");
        return deliverables.renderDownload(new CreateRequest(projectId,null,"成果画布 · 第 "+version+" 版","",
                format,null,false,"IEEE",sections(text),"fixed",Map.of()));
    }

    Output save(DeliverableService.Rendered rendered) {
        var result = deliverables.saveRendered(rendered);
        return new Output(result.projectId(),result.id(),result.currentVersion(),result.checksum(),result.name(),result.format());
    }

    /** Assemble only the pinned, owned versions. Never start an HTTP response with half a bundle. */
    byte[] archive(List<Output> outputs) {
        if (outputs.size()<2 || outputs.size()>4) throw new IllegalArgumentException("请选择一组已完成的成果");
        var bytes=new ByteArrayOutputStream();
        long remaining=40L*1024*1024;
        try (var archive=new ZipOutputStream(bytes)) {
            archive.setLevel(0);
            byte[] buffer=new byte[32*1024];
            int index=0;
            for (var file:outputs) {
                var resource=deliverables.get(file.resourceId());
                if (!resource.projectId().equals(file.projectId()) || !resource.format().equals(file.format())
                        || !file.projectId().equals(outputs.getFirst().projectId()))
                    throw new AccessDeniedException("请重新核对成果权限");
                var title=file.name().replaceAll("[^\\p{L}\\p{N} _.-]","_").replace("..","_");
                archive.putNextEntry(new ZipEntry((++index)+"-"+title+"."+file.format()));
                var digest=MessageDigest.getInstance("SHA-256");
                long size=0;
                try (var input=Files.newInputStream(deliverables.path(file.resourceId(),file.version()))) {
                    for (int n;(n=input.read(buffer))!=-1;) {
                        size+=n;
                        remaining-=n;
                        if (size>20L*1024*1024 || remaining<0)
                            throw new IllegalStateException("打包超过大小限制，请逐份下载");
                        digest.update(buffer,0,n);
                        archive.write(buffer,0,n);
                    }
                }
                if (size==0 || !file.checksum().equals("sha256:"+HexFormat.of().formatHex(digest.digest())))
                    throw new IllegalStateException("成果校验失败，请核对文件");
                archive.closeEntry();
            }
        } catch (IOException | NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("暂时无法打包，请重新核对文件");
        }
        return bytes.toByteArray();
    }

    private static SectionRequest slide(SectionRequest section) {
        List<String> points=section.paragraphs().isEmpty() ? List.of(section.heading()) : section.paragraphs();
        var bullets=points.stream().map(line->line.replaceFirst("^[-*•]\\s+","").strip())
                .filter(s->!s.isEmpty())
                .map(s->s.codePoints().filter(Character::isLetterOrDigit).count()<4 ? "要点说明　"+s : s)
                .toList();
        return new SectionRequest(section.heading(),List.of(),bullets,List.of(),List.of());
    }

    // Only headings and plain paragraphs. The response cannot set links, charts or template options.
    private static List<SectionRequest> sections(String body) {
        var sections = new ArrayList<SectionRequest>();
        var lines = new ArrayList<String>();
        String heading = null;
        for (var line : body.lines().map(String::strip).filter(s -> !s.isEmpty()).toList()) {
            if (line.matches("#{1,4}\\s+.{1,100}") && sections.size() < 90) {
                if (!lines.isEmpty() || heading != null) {
                    sections.add(section(heading,lines));
                    lines.clear();
                }
                heading = line.replaceFirst("^#+\\s+","");
            } else lines.add(line);
        }
        if (!lines.isEmpty() || heading != null) sections.add(section(heading,lines));
        if (sections.isEmpty()) throw new IllegalArgumentException("请补充交付正文");
        return sections;
    }

    private static SectionRequest section(String heading,List<String> paragraphs) {
        var copy = new ArrayList<>(paragraphs);
        // Block automatic JSON report reinterpretation in the native renderer.
        if (!copy.isEmpty() && (copy.getFirst().startsWith("{") || copy.getFirst().startsWith("```")))
            copy.set(0,"\u200B" + copy.getFirst());
        return new SectionRequest(Objects.toString(heading,"工作成果"),copy,List.of(),List.of(),List.of());
    }

    /** Only an unedited, unpublished result produced by this path can be compensated. */
    @Transactional
    public void discard(Output output) {
        if (output == null || output.version() != 1) return;
        requireProject(output.projectId());
        var spec = jdbc.sql("""
                select v.source_spec_json from deliverable_resource r join deliverable_version v
                    on v.resource_id=r.id and v.version_number=r.current_version
                where r.id=:id and r.project_id=:project and r.format=:format and r.name=:name
                      and r.current_version=1 and v.checksum=:checksum for update
                """).param("id",output.resourceId()).param("project",output.projectId()).param("name",output.name())
                .param("format",output.format()).param("checksum",output.checksum()).query(String.class).optional();
        if (spec.isEmpty()) return;
        var runId = json.readTree(spec.get()).path("presentation_brief").path("crewRun").asText("");
        if (runId.isBlank()) return;
        var work = jdbc.sql("""
                select c.work_json from assistant_crew_run c join assistant_session s on c.session_id=s.id
                where c.id=? and c.owner_id=? and s.project_id=?
                """).params(runId,ActorContext.current(),output.projectId()).query(String.class).optional();
        if (work.isPresent() && !work.get().contains(output.resourceId())) deliverables.delete(output.resourceId());
    }
}
