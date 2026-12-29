package com.finflow.studio.assistant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.*;

class CrewTableTest {
    @Test void sumsAllDecimalRowsWithoutRoundingOrTreatingFormulasAsNumbers() throws IOException {
        var result = CrewTable.analyze("""
                编号,金额,说明,公式
                001,20.10,"原始,含税",=5+3
                002,22.65,"跨行
                单元格",8
                003,,,
                """,',');
        assertThat(result).contains("数据共 3 行","金额　有效 2 行，合计 42.75","原始,含税")
                .doesNotContain("编号　有效","公式　有效");
        assertThat(CrewTable.analyze("金额\t浮动\n-2.40\t0.1\n1.3\t0.2",'\t')).contains("合计 -1.10","合计 0.3");
    }

    @Test void noSilentSamplingOrAmbiguousColumns() throws IOException {
        var result = CrewTable.analyze("编号,结余\n" + "0001,2\n".repeat(5000) + "0002,1\n",',');
        assertThat(result).contains("5001 行","合计 10001","未提供明细").doesNotContain("0001,2");
        for (String invalid : new String[] {"", "M,M\n1,2", "M,\n1,2", "M,N\n1", "M\n\"2", "M\n", ",".repeat(5000)})
            assertThatThrownBy(() -> CrewTable.analyze(invalid,',')).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void requiresExactBytesAndStrictUtf8(@TempDir Path dir) throws Exception {
        var file = Files.writeString(dir.resolve("report.csv"),"\ufeff数量\n3");
        String hash = checksum(file);
        assertThat(CrewTable.summarize(file,hash,',')).contains("数量　有效 1 行，合计 3");
        Files.writeString(file,"数量\n4");
        assertThatThrownBy(() -> CrewTable.summarize(file,hash,',')).isInstanceOf(IllegalStateException.class);
        Files.write(file,new byte[]{-1,0,1});
        assertThatThrownBy(() -> CrewTable.summarize(file,checksum(file),',')).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void largeTableSumsAllRowsWithQuotedNewlinesAndVerifiesTheLastByte(@TempDir Path dir) throws Exception {
        var file=dir.resolve("large.csv");
        try (var out=Files.newBufferedWriter(file)) {
            out.write("业务记录,金额\n");
            for (int i=0;i<120000;i++) out.write("\"记录\"\",数据\n行\",0.25\n");
            out.write("尾行,-5.00");
        }
        assertThat(Files.size(file)).isGreaterThan(2*1024*1024);
        var hash=checksum(file);
        assertThat(CrewTable.summarize(file,hash,',')).contains("120001 行","合计 29995.00","最小 -5.00",
                "最大 0.25","仅提供全表统计").doesNotContain("尾行");
        Files.writeString(file,"1",java.nio.file.StandardOpenOption.APPEND);
        assertThatThrownBy(()->CrewTable.summarize(file,hash,',')).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->CrewTable.analyze("字段\n\""+"x\n".repeat(135000)+"\"",','))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("单条记录");
    }

    private static String checksum(Path file) throws Exception {
        return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }
}
