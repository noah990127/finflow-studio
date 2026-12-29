package com.finflow.studio.assistant;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.io.FilterReader;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.io.Reader;
import java.io.StringReader;
import java.security.DigestInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Read only UTF-8, delimited text. Never evaluate formulas or ask the model to sum a sample. */
final class CrewTable {
    static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final Pattern NUMBER = Pattern.compile("[+-]?(0|[1-9][0-9]{0,29})(\\.[0-9]{1,12})?");
    private CrewTable() {}

    record Stats(String text, Map<String,BigDecimal> totals) {}

    static String summarize(Path path,String checksum,char separator) {
        return read(path,checksum,separator).text();
    }

    static Stats read(Path path,String checksum,char separator) {
        try (var stream = Files.newInputStream(path)) {
            if (Files.size(path)>MAX_BYTES) throw new IllegalArgumentException("表格超过 64 MiB，请分批处理");
            var digest=MessageDigest.getInstance("SHA-256");
            var checked=new DigestInputStream(stream,digest);
            var reader=new PushbackReader(new InputStreamReader(checked,StandardCharsets.UTF_8.newDecoder()));
            int first=reader.read();
            if (first>=0 && first!='\ufeff') reader.unread(first);
            var result=stats(reader,separator);
            if (!("sha256:" + HexFormat.of().formatHex(digest.digest())).equals(checksum))
                throw new IllegalStateException("表格内容与所选版本不一致，请重新上传");
            return result;
        } catch (IOException | UncheckedIOException e) {
            throw new IllegalArgumentException("无法读取表格，请核对 UTF-8 编码和分隔符");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("无法校验表格",e);
        }
    }

    static String analyze(String raw,char separator) throws IOException {
        return stats(raw,separator).text();
    }

    /** Compare parsed columns, never text extracted from a model answer or a free-form summary. */
    static String compare(List<Map<String,BigDecimal>> tables) {
        var lines = new StringBuilder();
        int matched=0;
        var seen = new HashSet<String>();
        for (int i=0;i<tables.size();i++) {
            for (var entry : tables.get(i).entrySet()) {
                String label=entry.getKey();
                if (!seen.add(label) || label.chars().anyMatch(Character::isISOControl)) continue;
                for (int j=i+1;j<tables.size();j++) {
                    var other=tables.get(j).get(label);
                    if (other==null) continue;
                    if (++matched>20) continue;
                    lines.append("\n").append(label).append("　资料 ").append(j+1).append(" 合计 ")
                            .append(other.toPlainString()).append(" 减资料 ").append(i+1).append(" 合计 ")
                            .append(entry.getValue().toPlainString()).append("，差额 ")
                            .append(other.subtract(entry.getValue()).toPlainString());
                }
            }
        }
        if (matched==0) return "";
        return "按同名数值列比较，每列以最先出现的表为基准。请核实单位、期间和能否加总，差额不代表错误。"
                + (matched>20 ? "共 " + matched + " 组，仅列出前 20 组。" : "") + lines;
    }

    static Stats stats(String raw,char separator) throws IOException {
        return stats(new StringReader(raw),separator);
    }

    // Validate records while decoding, before the parser can buffer a huge malformed record.
    // Quoted newlines and escaped quotes count toward the same logical row.
    private static final class CheckedInput extends FilterReader {
        final StringBuilder preview=new StringBuilder();
        final char separator;
        boolean quoted;
        int size,record,cells;
        CheckedInput(Reader reader,char separator) { super(reader); this.separator=separator; }
        private void accept(int c) {
            if (c<0) {
                if (quoted) throw new IllegalArgumentException("表格引号不匹配");
                return;
            }
            if (++size>MAX_BYTES || ++record>262144)
                throw new IllegalArgumentException("表格或单条记录过长，请分批处理");
            if (c==0) throw new IllegalArgumentException("表格中含无效字符");
            if (c=='"') quoted=!quoted;
            if (!quoted && (c=='\n'||c=='\r')) { record=0; cells=0; }
            if (c==separator && ++cells>=1024) throw new IllegalArgumentException("单行分隔符过多，请简化表格");
            if (preview.length()<11000) preview.append((char)c);
        }
        @Override public int read() throws IOException {
            int c=super.read(); accept(c); return c;
        }
        @Override public int read(char[] dst,int off,int length) throws IOException {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            int n=super.read(dst,off,length);
            if (n<0) accept(-1);
            for (int i=0;i<n;i++) accept(dst[off+i]);
            return n;
        }
    }

    private static Stats stats(Reader raw,char separator) throws IOException {
        var input=new CheckedInput(raw,separator);
        var format = CSVFormat.RFC4180.builder().setDelimiter(separator).setIgnoreEmptyLines(true).get();
        try (var parsed = CSVParser.parse(input,format)) {
            var rows = parsed.iterator();
            if (!rows.hasNext()) throw new IllegalArgumentException("表格为空");
            var header = rows.next();
            int width = header.size();
            if (width > 64) throw new IllegalArgumentException("请选择不超过 64 列的表格");
            var names = new HashSet<String>();
            var sums = new BigDecimal[width];
            var counts = new int[width];
            var min=new BigDecimal[width];
            var max=new BigDecimal[width];
            for (int col=0; col<width; col++) {
                String label = header.get(col).strip();
                if (label.isBlank() || label.length()>80 || !names.add(label))
                    throw new IllegalArgumentException("首行应为不重复的列名，每列 1 至 80 字");
                sums[col] = BigDecimal.ZERO;
            }
            int count = 0;
            while (rows.hasNext()) {
                var row = rows.next();
                if (++count > 1000000) throw new IllegalArgumentException("表格超过 100 万行，请分批处理");
                if (row.size()!=width) throw new IllegalArgumentException("第 " + count + " 条数据与表头列数不一致");
                for (int col=0; col<width; col++) {
                    if (sums[col]==null) continue;
                    String field = row.get(col).strip();
                    if (field.isBlank()) continue;
                    if (!NUMBER.matcher(field).matches()) { sums[col] = null; continue; }
                    var value=new BigDecimal(field);
                    sums[col] = sums[col].add(value);
                    min[col]=min[col]==null ? value : min[col].min(value);
                    max[col]=max[col]==null ? value : max[col].max(value);
                    counts[col]++;
                }
            }
            if (count==0) throw new IllegalArgumentException("请提供包含数据行的表格");
            var result = new StringBuilder("按首行表头统计，数据共 ").append(count).append(" 行，")
                    .append(width).append(" 列。仅合计纯十进制列，空值不计，请核对指标含义。");
            var totals = new LinkedHashMap<String,BigDecimal>();
            for (int col=0; col<width; col++) {
                if (counts[col]==0 || sums[col]==null) continue;
                totals.put(header.get(col).strip(),sums[col]);
                result.append('\n').append(header.get(col).strip())
                        .append("　有效 ").append(counts[col]).append(" 行，合计 ").append(sums[col].toPlainString());
                if (width<=24) {
                    var mean=sums[col].divide(BigDecimal.valueOf(counts[col]),6,java.math.RoundingMode.HALF_UP);
                    result.append("，最小 ").append(min[col].toPlainString()).append("，最大 ").append(max[col].toPlainString())
                            .append("，均值约 ").append(mean.stripTrailingZeros().toPlainString());
                }
            }
            String text = result.length()+input.size<11000 ? result + "\n原始表格\n" + input.preview
                    : result + "\n表格较大，仅提供全表统计，未提供明细。列名为 " + String.join("、",header);
            return new Stats(text,totals);
        }
    }
}
