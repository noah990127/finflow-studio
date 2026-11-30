package com.finflow.studio.assistant;

import com.finflow.studio.knowledge.KnowledgeService;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.io.*;
import java.util.*;

/** Version-checked workbook updates used by the normal fixed tool executor. */
@Service
public class WorkbookTool {
    private final KnowledgeService files;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    public WorkbookTool(KnowledgeService files,JdbcClient jdbc,TransactionTemplate tx){this.files=files;this.jdbc=jdbc;this.tx=tx;}
    public static String readJson(Path path,ObjectMapper json) throws IOException {
        if(Files.size(path)>10_000_000) throw new IllegalArgumentException("台账超过10MB");
        try(var in=Files.newInputStream(path);var book=new XSSFWorkbook(in)){
            var sheets=new LinkedHashMap<String,Object>();var fmt=new DataFormatter();
            for(var sheet:book){
                if(sheet.getLastRowNum()>2000)throw new IllegalArgumentException("台账超过2000行");
                var header=sheet.getRow(0);if(header==null)continue;
                var rows=new ArrayList<Map<String,String>>();
                for(int i=1;i<=sheet.getLastRowNum();i++){var row=sheet.getRow(i);if(row==null)continue;var values=new LinkedHashMap<String,String>();
                    for(int c=0;c<header.getLastCellNum();c++)values.put(fmt.formatCellValue(header.getCell(c)),fmt.formatCellValue(row.getCell(c)));
                    rows.add(values);
                }
                sheets.put(sheet.getSheetName(),rows);
            }
            return json.writeValueAsString(sheets);
        }
    }
    public FixedWorkService.Bound apply(String project,FixedWorkService.Bound input,Map<String,Object> args,String actor,Runnable check){
        if(input==null || !input.name().toLowerCase(Locale.ROOT).endsWith(".xlsx"))throw new IllegalArgumentException("台账输入必须是已绑定的Excel资源");
        return tx.execute(status -> {
            int version=jdbc.sql("select current_version from file_resource where id=:id and project_id=:project for update")
                    .param("id",input.resourceId()).param("project",project).query(Integer.class).single();
            if(version!=input.version())throw new IllegalStateException("台账已被其他人更新，请重新执行；未覆盖新数据");
            try(var in=Files.newInputStream(files.filePath(input.resourceId(),version));var book=new XSSFWorkbook(in);var out=new ByteArrayOutputStream()){
                var sheet=book.getSheet((String)args.get("sheet"));if(sheet==null || sheet.getRow(0)==null)throw new IllegalArgumentException("目标工作表不存在");
                var fmt=new DataFormatter();var columns=new LinkedHashMap<String,Integer>();
                for(var cell:sheet.getRow(0))columns.put(fmt.formatCellValue(cell),cell.getColumnIndex());
                var key=(String)args.get("keyColumn");var owner=(String)args.get("ownerColumn");
                if(!columns.containsKey(key) || !columns.containsKey(owner))throw new IllegalArgumentException("台账缺少标识列或登记账号列");
                var allowed=new HashSet<>((List<String>)args.get("columns"));
                if(!columns.keySet().containsAll(allowed) || allowed.contains(key) || allowed.contains(owner))throw new IllegalArgumentException("可写列不合法");
                var changes=(List<Map<String,Object>>)args.get("changes");
                boolean changed=false;
                for(var change:changes){
                    String id=Objects.toString(change.get("id"),"");
                    org.apache.poi.ss.usermodel.Row row=null;
                    if(!id.isBlank())for(int i=1;i<=sheet.getLastRowNum();i++)if(sheet.getRow(i)!=null && id.equals(fmt.formatCellValue(sheet.getRow(i).getCell(columns.get(key))))) {row=sheet.getRow(i);break;}
                    if(!id.isBlank() && row==null)throw new IllegalArgumentException("更新的记录不存在："+id);
                    if(row!=null && "OWN".equals(args.get("scope")) && !actor.equals(fmt.formatCellValue(row.getCell(columns.get(owner)))))throw new IllegalArgumentException("不能更改他人登记的记录");
                    if(row==null){changed=true;if(sheet.getLastRowNum()>=2000)throw new IllegalArgumentException("台账超过2000行");row=sheet.createRow(sheet.getLastRowNum()+1);row.createCell(columns.get(key)).setCellValue(UUID.randomUUID().toString());row.createCell(columns.get(owner)).setCellValue(actor);}
                    var values=(Map<String,Object>)change.get("values");
                    if(!allowed.containsAll(values.keySet()))throw new IllegalArgumentException("变更包含未授权的列");
                    for(var entry:values.entrySet()) {
                        var cell=row.getCell(columns.get(entry.getKey()),org.apache.poi.ss.usermodel.Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
                        if(cell.getCellType()==org.apache.poi.ss.usermodel.CellType.STRING && cell.getStringCellValue().equals(entry.getValue())) continue;
                        if(cell.getCellType()==org.apache.poi.ss.usermodel.CellType.BLANK && "".equals(entry.getValue())) continue;
                        changed=true;
                        // Clear inline-string/formula storage before replacing a value from other XLSX writers.
                        cell.setBlank();
                        cell.setCellValue((String)entry.getValue());
                    }
                }
                check.run();
                if(!changed)return input;
                book.write(out);
                var resource=files.createGeneratedVersion(project,input.resourceId(),input.name(),"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",out.toByteArray());
                return new FixedWorkService.Bound(resource.id(),resource.currentVersion(),resource.name(),"FILE");
            }catch(IOException e){throw new IllegalArgumentException("台账无法读取或写入",e);}
        });
    }
}
