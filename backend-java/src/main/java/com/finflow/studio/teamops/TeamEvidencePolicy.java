package com.finflow.studio.teamops;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.StringReader;
import java.util.HashSet;
import java.util.Set;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;

/** Conservative file-format checks for copying an output. These checks are not a content classification system. */
final class TeamEvidencePolicy {
    private TeamEvidencePolicy() {}

    private static final Pattern PRIVATE = Pattern.compile(
            "(?i)密码|口令|令牌|凭证|密钥|私钥|机密|敏感|内部专用|技术归档|secret|password|credential|api[_ -]?key"
                    + "|cookie|authorization|(?:access|refresh|auth)[_ -]?token|\\btoken\\b|private[_ -]?key|\\.env\\b");
    private static final Pattern LABEL = Pattern.compile(
            "(?i)\"(?:role|visibility|classification|source_?kind|resource_?type)\"\\s*:\\s*"
                    + "\"(?:INTERNAL|PRIVATE|SENSITIVE|CONFIDENTIAL|TECHNICAL|DATABASE_CONNECTION|API_CONNECTION|WEB_URL|REFERENCE)\""
                    + "|\"(?:is_?)?(?:private|sensitive|internal|confidential)\"\\s*:\\s*(?:true|1|\"true\")");
    private static final Pattern CREDENTIAL = Pattern.compile(
            "(?i)-----BEGIN [A-Z ]*PRIVATE KEY-----|(?:密码|口令|令牌|密钥|password|api[_-]?key|secret|token|authorization|cookie)\\s*[:=：]\\s*\\S"
                    + "|bearer\\s+[a-z0-9_.~-]{12}|jdbc:[a-z]+:|https?://[^\\s/:]+:[^\\s/]+@");
    private static final Pattern ACTIVE_PDF = Pattern.compile(
            "(?i)/(?:JavaScript|JS|Launch|EmbeddedFiles?|OpenAction|GoToR|SubmitForm|RichMedia|Encrypt)\\b");
    private static final Pattern ACTIVE_OFFICE = Pattern.compile(
            "(?i)TargetMode\\s*=\\s*['\"]External['\"]|macroEnabled|vbaProject|<!DOCTYPE|<!ENTITY|DDEAUTO");

    static boolean shareable(String name, String spec) {
        return name != null && !name.isBlank() && !PRIVATE.matcher(name).find() && !LABEL.matcher(spec).find();
    }

    static String filename(String title, String format) {
        var base = title.replaceAll("[^\\p{L}\\p{N}() _.-]", "_")
                .replaceFirst("(?i)\\." + Pattern.quote(format) + "$", "").replaceFirst("^[. ]+", "");
        if (base.length() > 180) base = base.substring(0, Character.isHighSurrogate(base.charAt(179)) ? 179 : 180);
        return (base.isBlank() ? "成果" : base.strip()) + "." + format;
    }

    static void validate(String format, byte[] bytes) {
        try {
            switch (format) {
                case "csv" -> csv(bytes);
                case "docx", "pptx", "xlsx" -> office(bytes,format);
                case "pdf" -> {
                    var content = new String(bytes, StandardCharsets.ISO_8859_1);
                    if (!content.startsWith("%PDF-") || !content.stripTrailing().endsWith("%%EOF")
                            || ACTIVE_PDF.matcher(content).find() || CREDENTIAL.matcher(content).find()) throw invalid();
                }
                default -> throw invalid();
            }
        } catch (IOException | UncheckedIOException ex) {
            throw invalid();
        }
    }

    private static void csv(byte[] bytes) throws IOException {
        var content = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().replaceFirst("^\ufeff","");
        if (content.isBlank() || content.indexOf(0) >= 0 || CREDENTIAL.matcher(content).find()) throw invalid();
        // Commons CSV materializes an entire record. Guard pathological column counts before parsing.
        boolean quoted = false;
        int columns = 1;
        for (int i = 0; i < content.length(); i++) {
            char ch = content.charAt(i);
            if (ch == '"') {
                if (!quoted && i > 0 && ",\r\n\"".indexOf(content.charAt(i - 1)) < 0) throw invalid();
                quoted = !quoted;
            }
            if (quoted) continue;
            if (ch == '\n' || ch == '\r') columns = 1;
            if (ch == ',' && ++columns > 16_384) throw invalid();
        }
        if (quoted) throw invalid();
        try (var parser = CSVParser.parse(content,CSVFormat.RFC4180)) {
            for (var row : parser) {
                for (var cell : row) {
                    var value = cell.strip();
                    if (row.getRecordNumber() == 1 && PRIVATE.matcher(value).find()) throw invalid();
                    if (value.isEmpty()) continue;
                    if ("=@".indexOf(value.charAt(0)) >= 0 || ("+-".indexOf(value.charAt(0)) >= 0
                            && !value.matches("[+-]\\d+(?:\\.\\d+)?%?"))) throw invalid();
                }
            }
        }
    }

    private static void office(byte[] bytes, String format) throws IOException {
        boolean workbook=format.equals("xlsx");
        String required = workbook ? "xl/workbook.xml" : format.equals("pptx") ? "ppt/presentation.xml" : "word/document.xml";
        boolean main = false, types = false, worksheet=false;
        var names=new HashSet<String>();
        var factory=workbook?sheetParser():null;
        int remaining = 40 * 1024 * 1024, entries = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            for (var part = zip.getNextEntry(); part != null; part = zip.getNextEntry()) {
                var name = part.getName().toLowerCase(Locale.ROOT);
                if (++entries > 4096 || name.startsWith("/") || name.contains("..") || name.contains("\\")
                        || name.contains("vbaproject") || name.contains("/activex/") || name.contains("/embeddings/")
                        || name.endsWith(".exe") || name.endsWith(".js")) throw invalid();
                if (workbook && (!names.add(name) || name.contains("%") || name.endsWith(".bin")
                        || name.contains("externallinks/") || name.contains("macrosheets/") || name.contains("querytables/")
                        || name.contains("connections.xml") || name.contains("customui/"))) throw invalid();
                main |= name.equals(required);
                types |= name.equals("[content_types].xml");
                var content = zip.readNBytes(Math.min(remaining, 10 * 1024 * 1024) + 1);
                if ((remaining -= content.length) < 0 || content.length > 10 * 1024 * 1024) throw invalid();
                if (name.endsWith(".xml") || name.endsWith(".rels")) {
                    var xml = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content));
                    if (ACTIVE_OFFICE.matcher(xml).find() || CREDENTIAL.matcher(xml).find()) throw invalid();
                    if (workbook) worksheet |= sheetPart(factory,name,xml.toString());
                }
            }
        }
        if (!main || !types || workbook && !worksheet) throw invalid();
    }

    private static final Set<String> COMPUTED=Set.of("f","formula","formula1","formula2","calculatedColumnFormula",
            "totalsRowFormula","externalReference","externalLink","ddeLink","oleLink","oleObject",
            "hyperlink","dataConnection","connection","queryTable","webPr","oleObj","embeddedObject");
    private static final Pattern FILTER_RANGE=Pattern.compile(
            "(?:'(?:[^']|'')+'|[\\p{L}\\p{N}_.]+)!\\$[A-Z]{1,3}\\$[0-9]+:\\$[A-Z]{1,3}\\$[0-9]+");

    private static XMLInputFactory sheetParser() {
        var factory=XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD,false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES,false);
        return factory;
    }

    // Inspect decoded XML, including prefixed elements and escaped attributes. Never execute formulas.
    // Excel and POI represent a standard column filter by a hidden range name. Only allow a local range.
    private static boolean sheetPart(XMLInputFactory factory,String name,String xml) {
        boolean worksheet=false,first=true;
        try {
            var reader=factory.createXMLStreamReader(new StringReader(xml));
            try {
                while (reader.hasNext()) {
                    int event=reader.next();
                    if (event==XMLStreamConstants.DTD || event==XMLStreamConstants.ENTITY_REFERENCE) throw invalid();
                    if (event!=XMLStreamConstants.START_ELEMENT) continue;
                    String element=reader.getLocalName();
                    if (first) {
                        if (name.equals("xl/workbook.xml") && !element.equals("workbook")) throw invalid();
                        worksheet=name.startsWith("xl/worksheets/") && element.equals("worksheet");
                        first=false;
                    }
                    if (COMPUTED.contains(element)) throw invalid();
                    for (int n=0;n<reader.getAttributeCount();n++) {
                        String attr=reader.getAttributeLocalName(n),value=reader.getAttributeValue(n);
                        if (attr.equalsIgnoreCase("TargetMode") && !value.equalsIgnoreCase("Internal")) throw invalid();
                        if (attr.equalsIgnoreCase("Target") && (value.contains(":") || value.startsWith("//")
                                || value.contains("\\"))) throw invalid();
                        if ((attr.equalsIgnoreCase("ContentType") || attr.equalsIgnoreCase("Type"))
                                && ACTIVE_OFFICE.matcher(value).find()) throw invalid();
                    }
                    if (element.equals("definedName")) {
                        if (!"_xlnm._FilterDatabase".equals(reader.getAttributeValue(null,"name"))
                                || !FILTER_RANGE.matcher(reader.getElementText()).matches()) throw invalid();
                    } else if (element.equals("t")) {
                        var text=reader.getElementText();
                        if (PRIVATE.matcher(text).find() || CREDENTIAL.matcher(text).find()) throw invalid();
                    }
                }
            } finally { reader.close(); }
        } catch (XMLStreamException invalidXml) { throw invalid(); }
        return worksheet;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("输出件格式不符，或含敏感字段、公式、外部引用等不支持的内容。请核对后提交静态文档");
    }
}
