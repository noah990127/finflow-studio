package com.finflow.studio.deliverable;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.WorkbookUtil;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;

/** Native, editable worksheets from the same bounded section payload as other deliverables.
 * Only explicit literal values are emitted. Input cannot specify formulas, styles, URLs or file paths. */
final class StaticWorkbook {
    private static final int MAX_COLUMNS=48;
    private static final int MAX_LINES=12_000;
    private static final int MAX_CELLS=40_000;
    // Notes span every column and POI checks each merged region against earlier ones.
    private static final int MAX_NOTES=64;
    private static final Pattern NUMBER=Pattern.compile("[-+]?(?:0|[1-9]\\d*|[1-9]\\d{0,2}(?:,\\d{3})+)(?:\\.\\d{1,10})?%?");
    private static final Pattern CODE=Pattern.compile("(?i)编号|编码|代码|工号|序号|证件|电话|手机|账号|邮编|单号|订单号|\\b(?:id|code|phone|zip|account)\\b");
    private static final Pattern RULE=Pattern.compile(":?-{2,}:?");
    private record Table(String title,List<String> header,List<List<String>> rows,List<String> notes) {}
    private record Style(String fill,String ink,int points,boolean bold,String data) {}
    private final XSSFWorkbook workbook;
    private final Map<Style,XSSFCellStyle> styles=new HashMap<>();

    private StaticWorkbook(XSSFWorkbook workbook) { this.workbook=workbook; }

    static byte[] render(Map<String,Object> source) {
        if (!(source.get("sections") instanceof List<?> sections) || sections.size()>100) throw invalid();
        try (var book=new XSSFWorkbook();var bytes=new ByteArrayOutputStream()) {
            var renderer=new StaticWorkbook(book);
            var sheets=new ArrayList<Table>();
            int total=0, lineCount=0, cellCount=0;
            for (var part:sections) {
                if (!(part instanceof Map<?,?> section)) throw invalid();
                var title=Objects.toString(section.get("heading"),"").strip();
                if (title.length()>200) throw invalid();
                var lines=new ArrayList<String>();
                for (var key:List.of("paragraphs","bullets")) {
                    if (!(section.get(key) instanceof List<?> values)) continue;
                    if (values.size()>4000) throw invalid();
                    for (var value:values) {
                        if (!(value instanceof String text) || (total+=text.length())>80000) throw invalid();
                        text.lines().map(String::strip).filter(s->!s.isBlank() && !s.matches("(?i)\\x{200b}?```(?:csv|tsv|markdown|md)?"))
                                .forEach(lines::add);
                    }
                }
                if ((lineCount+=lines.size())>MAX_LINES) throw new IllegalArgumentException("每个 Excel 文件最多支持 12000 行文本");
                if (!lines.isEmpty()) for (var table:tables(title,lines)) {
                    if (sheets.size()>=32 || table.rows().size()>4000) throw invalid();
                    if (table.notes().size()>MAX_NOTES)
                        throw new IllegalArgumentException("每张 Excel 表最多支持 64 行附注，请将较长的说明放到单独的章节");
                    cellCount+=table.header().size()*(table.rows().size()+table.notes().size()+2);
                    if (cellCount>MAX_CELLS) throw new IllegalArgumentException("每个 Excel 文件最多支持 40000 个单元格");
                    sheets.add(table);
                }
            }
            if (sheets.isEmpty()) throw invalid();
            sheets.forEach(renderer::write);
            book.write(bytes);
            return bytes.toByteArray();
        } catch (IOException failure) {
            throw new IllegalStateException("Excel 文件生成失败",failure);
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("请提供带表头、行列对齐的表格，最多 32 张表，每表 4000 行、48 列");
    }

    private static List<Table> tables(String title,List<String> lines) throws IOException {
        var result=new ArrayList<Table>();
        var notes=new ArrayList<String>();
        for (int i=0;i<lines.size();) {
            String line=lines.get(i);
            char sep=delimiter(line);
            if (sep==0 || i+1>=lines.size() || delimiter(lines.get(i+1))!=sep) {
                notes.add(line);
                i++;
                continue;
            }
            var header=columns(line,sep);
            var second=columns(lines.get(i+1),sep);
            if (header.size()<2 || (sep==',' && second.size()!=header.size())) {
                notes.add(line);
                i++;
                continue;
            }
            var rows=new ArrayList<List<String>>();
            i++;
            if (sep=='|' && second.stream().allMatch(s->RULE.matcher(s).matches())) i++;
            while (i<lines.size() && delimiter(lines.get(i))==sep) {
                if (sep=='|' && i+1<lines.size() && delimiter(lines.get(i+1))==sep &&
                        columns(lines.get(i+1),sep).stream().allMatch(s->RULE.matcher(s).matches())) break;
                var row=columns(lines.get(i++),sep);
                if (row.size()!=header.size() || rows.size()>=4000) throw invalid();
                rows.add(row);
            }
            if (rows.isEmpty()) throw invalid();
            result.add(new Table(title,header,rows,new ArrayList<>(notes)));
            notes.clear();
        }
        if (!result.isEmpty()) {
            result.getLast().notes().addAll(notes);
            return result;
        }
        // Checklists and labelled figures can be useful spreadsheet outputs without pipe notation.
        var rows=new ArrayList<List<String>>();
        boolean labelled=lines.stream().allMatch(s->s.matches("^.{1,60}(?:：|:\\s+).+$"));
        for (var line:lines) {
            var value=line.replaceFirst("^[-*•]\\s+","");
            rows.add(labelled ? List.of(value.split("：|:\\s+",2)) : List.of(String.valueOf(rows.size()+1),value));
        }
        return List.of(new Table(title,labelled ? List.of("项目","内容") : List.of("序号","内容"),rows,List.of()));
    }

    private static char delimiter(String line) {
        if (line.contains("\t")) return '\t';
        if (line.contains("|")) return '|';
        if (line.indexOf(',')>=0) return ',';
        return 0;
    }

    private static List<String> columns(String line,char sep) throws IOException {
        List<String> values;
        if (sep==',') {
            if (line.chars().filter(c->c==',').count()>256) throw invalid();
            try (var csv=CSVParser.parse(line,CSVFormat.DEFAULT)) {
                var records=csv.getRecords();
                if (records.size()!=1) throw invalid();
                values=records.getFirst().toList();
            }
        } else {
            if (sep=='|') line=line.replaceFirst("^\\|","").replaceFirst("(?<!\\\\)\\|$","");
            values=Arrays.asList(line.split(sep=='|'?"(?<!\\\\)\\|":"\t",MAX_COLUMNS+1));
        }
        if (values.size()>MAX_COLUMNS) throw invalid();
        return values.stream().map(s->s.strip().replace("\\|","|").replaceFirst("^\\*\\*(.+)\\*\\*$","$1")).toList();
    }

    private static int width(String s) {
        return s.codePoints().map(c->c>255?2:1).sum();
    }

    private String sheetName(String title) {
        String base=WorkbookUtil.createSafeSheetName(title.isBlank()?"工作明细":title,' ').strip();
        if (base.isEmpty()) base="工作明细";
        for (int n=1;;n++) {
            String suffix=n==1?"":" ("+n+")";
            int end=Math.min(base.length(),31-suffix.length());
            if (Character.isHighSurrogate(base.charAt(end-1))) end--;
            var candidate=base.substring(0,end)+suffix;
            if (workbook.getSheet(candidate)==null) return candidate;
        }
    }

    private void write(Table table) {
        var sheet=workbook.createSheet(sheetName(table.title()));
        sheet.setDisplayGridlines(false);
        sheet.setFitToPage(true);
        sheet.getPrintSetup().setLandscape(true);
        sheet.getPrintSetup().setFitWidth((short)1);
        sheet.getPrintSetup().setFitHeight((short)0);
        var columns=table.header().size();
        int[] widths=new int[columns];
        for (int i=0;i<columns;i++) {
            widths[i]=Math.max(14,width(table.header().get(i))+6);
            for (var row:table.rows()) widths[i]=Math.max(widths[i],width(row.get(i))+4);
            widths[i]=Math.min(columns<=2?72:42,widths[i]);
            sheet.setColumnWidth(i,widths[i]*256);
        }
        var title=table.title().isBlank()?sheet.getSheetName():table.title();
        spanning(sheet,0,columns,title,new Style("133350","FFFFFF",15,true,""),widths);
        var header=sheet.createRow(1);
        header.setHeightInPoints(30);
        for (int c=0;c<columns;c++) {
            var cell=header.createCell(c);
            var text=table.header().get(c);
            cell.setCellValue(text);
            style(cell,new Style("126D73","FFFFFF",11,true,""));
            header.setHeightInPoints(Math.max(header.getHeightInPoints(),height(width(text),widths[c]-3)));
        }
        for (int n=0;n<table.rows().size();n++) {
            var row=sheet.createRow(n+2);
            row.setHeightInPoints(24);
            var values=table.rows().get(n);
            for (int c=0;c<columns;c++) {
                var cell=row.createCell(c);
                String text=values.get(c);
                var data=literal(cell,table.header().get(c),text);
                style(cell,new Style(n%2==0?"EDF5F8":"FFFFFF","16354C",11,false,data));
                row.setHeightInPoints(Math.max(row.getHeightInPoints(),height(width(text),widths[c])));
            }
        }
        sheet.createFreezePane(0,2);
        sheet.setAutoFilter(new CellRangeAddress(1,table.rows().size()+1,0,columns-1));
        int tail=table.rows().size()+3;
        for (var note:table.notes()) spanning(sheet,tail++,columns,note,new Style("F2F6FA","405668",10,false,""),widths);
    }

    private static float height(int size,int cells) {
        return Math.min(400,8+18*(float)Math.ceil((double)size/Math.max(1,cells-2)));
    }

    private void spanning(Sheet sheet,int index,int columns,String text,Style spec,int[] widths) {
        var row=sheet.createRow(index);
        int width=Arrays.stream(widths).sum();
        row.setHeightInPoints(Math.max(32,height(width(text),spec.bold()?width*2/3:width)));
        for (int c=0;c<columns;c++) style(row.createCell(c),spec);
        row.getCell(0).setCellValue(text);
        sheet.addMergedRegion(new CellRangeAddress(index,index,0,columns-1));
    }

    private static String literal(Cell cell,String header,String value) {
        if (value.length()>32767) throw invalid();
        if (!CODE.matcher(header).find()) {
            if (value.matches("\\d{4}-\\d{2}-\\d{2}")) {
                try {
                    var date=LocalDate.parse(value);
                    if (date.getYear()>=1900) {
                        cell.setCellValue(date);
                        return "yyyy-mm-dd";
                    }
                } catch (DateTimeParseException invalid) { /* Preserve the exact input as text. */ }
            }
            if (value.length()<=32 && NUMBER.matcher(value).matches()) {
                boolean percent=value.endsWith("%");
                var n=new BigDecimal(value.replace(",","").replace("%",""));
                if (n.precision()<=15) {
                    cell.setCellValue((percent?n.movePointLeft(2):n).doubleValue());
                    return "#,##0"+(n.scale()>0?"."+"0".repeat(n.scale()):"")+(percent?"%":"");
                }
            }
        }
        // setCellValue(String) always creates a shared string, including input such as "=A1".
        cell.setCellValue(value);
        return "";
    }

    private void style(Cell cell,Style spec) {
        cell.setCellStyle(styles.computeIfAbsent(spec,s->{
            var font=workbook.createFont();
            font.setFontName("Microsoft YaHei");
            font.setFontHeightInPoints((short)s.points());
            font.setBold(s.bold());
            font.setColor(new XSSFColor(HexFormat.of().parseHex(s.ink()),null));
            var style=workbook.createCellStyle();
            style.setFont(font);
            style.setWrapText(true);
            style.setVerticalAlignment(VerticalAlignment.CENTER);
            style.setFillForegroundColor(new XSSFColor(HexFormat.of().parseHex(s.fill()),null));
            style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            if (!s.data().isEmpty()) style.setDataFormat(workbook.createDataFormat().getFormat(s.data()));
            return style;
        }));
    }
}
