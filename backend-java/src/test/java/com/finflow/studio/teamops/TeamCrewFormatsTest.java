package com.finflow.studio.teamops;

import com.finflow.studio.assistant.CrewArtifacts;
import com.finflow.studio.assistant.CrewPlan;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.deliverable.DeliverableModels.CreateRequest;
import com.finflow.studio.deliverable.DeliverableModels.SectionRequest;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.project.ProjectService;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

/** Real storage, POI, and when explicitly supplied the local rendering Worker. No model or corporate services. */
@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:crew-formats;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.storage.root=./target/crew-format-storage",
        "finflow.teamops.scan-start-ms=3600000","finflow.worker.base-url=http://127.0.0.1:${FINFLOW_CREW_TEST_WORKER_PORT:1}"})
class TeamCrewFormatsTest extends TeamDatabaseTest {
    @Autowired CrewArtifacts artifacts;
    @Autowired DeliverableService outputs;
    @Autowired ProjectService projects;
    @Autowired JsonMapper json;

    private CrewArtifacts.Output generate(String project,String format,String content) {
        var result=artifacts.publish(project,UUID.randomUUID().toString(),"月度复盘",content,format);
        assertThat(result.format()).isEqualTo(format);
        assertThat(outputs.get(result.resourceId()).format()).isEqualTo(format);
        assertThat(outputs.get(result.resourceId()).checksum()).isEqualTo(result.checksum());
        return result;
    }

    private byte[] bytes(CrewArtifacts.Output result) throws Exception {
        var data=Files.readAllBytes(outputs.path(result.resourceId(),result.version()));
        TeamEvidencePolicy.validate(result.format(),data);
        return data;
    }

    @Test void excelPreservesSheetsTypesLabelsAndPinnedVersions() throws Exception {
        try (var ignored=ActorContext.bind("default")) {
            String p=projects.create("交付","").id();
            var result=generate(p,"xlsx","""
                    # 月度复盘
                    ## 项目 / 预算
                    | 工号 | 金额 | 达成率 | 日期 | 备注 |
                    | :--- | ---: | ---: | --- | --- |
                    | 0017 | 1,234.50 | 86.2% | 2026-03-17 | =SUM(B1:B5) |
                    | 0550 | -111 | 100% | 2026-04-18 | 待核对 |
                    ## 项目 / 预算
                    事项\t负责人\t数量
                    复核\t李工\t23
                    """);
            byte[] data=bytes(result);
            try (var workbook=new XSSFWorkbook(new ByteArrayInputStream(data))) {
                assertThat(workbook.getNumberOfSheets()).isEqualTo(2);
                assertThat(workbook.getSheetName(0)).doesNotContain("/");
                assertThat(workbook.getSheetName(1)).isNotEqualTo(workbook.getSheetName(0));
                var sheet=workbook.getSheetAt(0);
                assertThat(sheet.getPaneInformation().isFreezePane()).isTrue();
                assertThat(sheet.getCTWorksheet().isSetAutoFilter()).isTrue();
                assertThat(sheet.getRow(1).getCell(1).getStringCellValue()).isEqualTo("金额");
                var first=sheet.getRow(2);
                assertThat(first.getCell(0).getStringCellValue()).isEqualTo("0017");
                assertThat(first.getCell(1).getNumericCellValue()).isEqualTo(1234.5);
                assertThat(first.getCell(2).getNumericCellValue()).isEqualTo(.862);
                assertThat(first.getCell(3).getLocalDateTimeCellValue().toLocalDate()).hasToString("2026-03-17");
                assertThat(first.getCell(4).getCellType()).isEqualTo(CellType.STRING);
                assertThat(first.getCell(4).getStringCellValue()).isEqualTo("=SUM(B1:B5)");
                assertThat(workbook.getSheetAt(1).getRow(2).getCell(2).getNumericCellValue()).isEqualTo(23);
            }
            var clean=artifacts.publish(p,UUID.randomUUID().toString(),"月度复盘.docx.XLSX","预算：500","xlsx");
            assertThat(clean.name()).isEqualTo("月度复盘");
            assertThat(outputs.rerender(result.resourceId()).currentVersion()).isEqualTo(2);
            assertThat(bytes(result)).isEqualTo(data);
        }
    }

    @Test void excelRejectsExecutableAndPrivateInputsBeforeExternalDelivery() throws Exception {
        for (String value:new String[]{"formula","private","named"}) {
            try (var book=new XSSFWorkbook();var stream=new ByteArrayOutputStream()) {
                var cell=book.createSheet("Sheet1").createRow(0).createCell(0);
                if (value.equals("formula")) cell.setCellFormula("1+2");
                if (value.equals("private")) cell.setCellValue("密码");
                if (value.equals("named")) {
                    var name=book.createName();
                    name.setNameName("SectionA");
                    name.setRefersToFormula("Sheet1!$A$1");
                }
                book.write(stream);
                assertThatThrownBy(()->TeamEvidencePolicy.validate("xlsx",stream.toByteArray()))
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test void excelBoundsMergedNotesAndTotalCellCountBeforePublication() {
        try (var ignored=ActorContext.bind("default")) {
            String p=projects.create("核对","").id();
            String source="|事项|金额|\n|---|---|\n|验收|22|\n";
            assertThatThrownBy(()->generate(p,"xlsx",source+"备注\n".repeat(65)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("附注");
            // Empty cells still cost POI memory. Enforce the workbook cap even for sparse input.
            var table="|x".repeat(48)+"|\n";
            var sparse=table+("|".repeat(49)+"\n").repeat(840);
            var request=new CreateRequest(p,null,"清单",null,"xlsx",null,false,null,
                    List.of(new SectionRequest("明细",List.of(sparse),List.of(),List.of(),List.of())));
            assertThatThrownBy(()->outputs.create(request)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("单元格");
            assertThat(outputs.list(p)).isEmpty();
        }
    }

    @Test void legacyOutputDefaultsToWordAndUnknownFormatsFailClosed() {
        var result=json.readValue("{\"projectId\":\"p\",\"resourceId\":\"i\",\"version\":1,\"name\":\"报告\"}",
                CrewArtifacts.Output.class);
        assertThat(result.format()).isEqualTo("docx");
        assertThatThrownBy(()->new CrewArtifacts.Output("p","i",1,"sha","name","xlsm"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void inconsistentRowsCannotSilentlyDropCellsOrFallBackToWord() {
        try (var ignored=ActorContext.bind("default")) {
            String p=projects.create("核对","").id();
            assertThatThrownBy(()->generate(p,"xlsx","|事项|金额|\n|---|---|\n|验收|22|无对应列|"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(outputs.list(p)).isEmpty();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named="FINFLOW_CREW_TEST_WORKER_PORT", matches="[1-9][0-9]{3,4}")
    void aProgressReportAndItsTwoCompanionsOpenInTheirNativeFormats() throws Exception {
        try (var ignored=ActorContext.bind("default")) {
            String p=projects.create("周会材料","").id();
            var formats=CrewPlan.formatsForWork("","交付领导汇报 PPT、Excel 任务明细、需要领导决策的问题清单");
            var content=Map.of("pptx","## 本周进展\n- 接口联调已完成\n- 测试窗口待协调\n## 主要风险\n- 延期会影响下周上线",
                    "xlsx","## 任务明细\n| 编号 | 进度 | 状态 |\n|---|---|---|\n| WT-27 | 80% | 联调完成 |",
                    "docx","## 待决策事项\n是否增设测试窗口？依据为工单 WT-27。建议增加一个晚间时段。");
            var files=formats.stream().map(type->generate(p,type,content.get(type))).toList();
            assertThat(files).extracting(CrewArtifacts.Output::format).containsExactly("pptx","xlsx","docx");
            try (var slides=new XMLSlideShow(new ByteArrayInputStream(bytes(files.get(0))));
                 var book=new XSSFWorkbook(new ByteArrayInputStream(bytes(files.get(1))));
                 var doc=new XWPFDocument(new ByteArrayInputStream(bytes(files.get(2))))) {
                assertThat(slides.getSlides()).hasSizeGreaterThanOrEqualTo(3);
                var detail=book.getSheetAt(0).getRow(2);
                assertThat(detail.getCell(0).getStringCellValue()).isEqualTo("WT-27");
                assertThat(detail.getCell(1).getNumericCellValue()).isEqualTo(.8);
                assertThat(doc.getParagraphs()).anySatisfy(row->assertThat(row.getText()).contains("增设测试窗口","WT-27"));
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named="FINFLOW_CREW_TEST_WORKER_PORT", matches="[1-9][0-9]{3,4}")
    void slidesAreNativeAndThePdfIsReadyForDelivery() throws Exception {
        try (var ignored=ActorContext.bind("default")) {
            String p=projects.create("验收","").id();
            String source="""
                    # 项目月度复盘.pptx
                    ## 交付情况
                    - 本月交付 4 项需求
                    - 其中 3 项已通过验收
                    ## 下月计划
                    - 第一周复核预算差异
                    - 第三周召开培训会
                    """;
            var deck=generate(p,"pptx",source);
            assertThat(deck.name()).isEqualTo("项目月度复盘");
            try (var slides=new XMLSlideShow(new ByteArrayInputStream(bytes(deck)))) {
                assertThat(slides.getSlides()).hasSizeGreaterThanOrEqualTo(3);
                var text=slides.getSlides().stream().flatMap(slide->slide.getShapes().stream())
                        .filter(XSLFTextShape.class::isInstance).map(v->((XSLFTextShape)v).getText()).toList();
                assertThat(String.join(" ",text)).contains("项目月度复盘","交付情况","下月计划","培训会");
            }
            assertThat(bytes(generate(p,"pdf",source))).startsWith((byte)'%',(byte)'P',(byte)'D',(byte)'F');
        }
    }
}
