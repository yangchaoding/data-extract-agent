package com.cb.agent.capability.document.reader.xiaomi;

import com.cb.agent.capability.document.model.Block;
import com.cb.agent.capability.document.model.BlockKind;
import com.cb.agent.capability.document.model.Document;
import com.cb.agent.capability.document.reader.UnrecognizedFormatException;
import com.cb.agent.core.trace.Granularity;
import com.cb.agent.core.trace.Region;
import com.cb.agent.core.trace.TextOrigin;
import com.cb.agent.testsupport.Golden;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Xiaomi-OCR 读取器的测试。和 Python 版相同的部分由 {@code TextReadersGoldenTest} 逐项比对，
 * 这里测 Java 版多做的事（跨页拼表、开头当标题、读取报告）和各种不规整的输入。
 */
class XiaomiOcrJsonReaderTest {

    /** 项目自带的示例：一份虚构的两页干部任免审批表，由 tools/make_xiaomi_sample.py 生成。 */
    private static final Path SAMPLE = Path.of("samples", "personnel_form_xiaomi.json");

    private final XiaomiOcrJsonReader reader = new XiaomiOcrJsonReader();

    /** 拼一份识别结果：每页一段 content。 */
    private static JsonNode result(String... contents) {
        List<Map<String, Object>> pages = new ArrayList<>();
        for (int i = 0; i < contents.length; i++) {
            pages.add(page(i + 1, contents[i]));
        }
        return Golden.tree(Map.of("fileName", "x.pdf", "status", "success", "totalPages", contents.length,
                "pages", pages));
    }

    private static Map<String, Object> page(int number, String content) {
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("pageNumber", number);
        page.put("width", 1240);
        page.put("height", 1754);
        page.put("status", "success");
        page.put("content", content);
        return page;
    }

    private static String table(String... rows) {
        StringBuilder html = new StringBuilder("<table>");
        for (String row : rows) {
            html.append("<tr>");
            for (String cell : row.split(",", -1)) {
                html.append("<td>").append(cell).append("</td>");
            }
            html.append("</tr>");
        }
        return html.append("</table>").toString();
    }

    @Test
    void 示例任免表读成两页_标题和一张跨页的表() {
        Document doc = reader.read(SAMPLE).get(0);

        assertEquals("personnel_form_xiaomi", doc.name());
        assertEquals("干部任免审批表", doc.title());
        assertEquals(2, doc.pageCount());
        assertEquals(XiaomiOcrJsonReader.NAME, doc.report().reader());
        assertEquals(List.of(1240, 1240), doc.pages().stream().map(p -> p.width()).toList());
        assertEquals("personnel_form_xiaomi.json", doc.pages().get(0).file());
        assertEquals(List.of(0, 1, 2), doc.blocks().stream().map(Block::id).toList(), "拼表之后序号不留空档");

        Block table = doc.blocks().get(1);
        assertEquals(BlockKind.TABLE, table.kind());
        assertEquals("1-2", table.pages());
        // 和 PaddleOCR-VL 格式的那份示例读出来一样：19 行，第 1 页 10 行，第 2 页 9 行
        assertEquals(19, table.table().rows().size());
        assertEquals(10, IntStream.range(0, 19).filter(i -> table.table().rowSource(i).page() == 1).count());
        assertEquals(BlockKind.TEXT, doc.blocks().get(2).kind());
        assertEquals(2, doc.blocks().get(2).page());
    }

    @Test
    void 没有坐标_出处只到页_并在读取报告里说明() {
        Document doc = reader.read(SAMPLE).get(0);

        for (Block block : doc.blocks()) {
            assertEquals(TextOrigin.OCR, block.origin());
            assertNull(block.bbox());
            for (Region region : block.regions()) {
                assertEquals(Granularity.PAGE, region.granularity());
                assertNull(region.box());
            }
        }
        assertEquals(List.of(1, 2), doc.blocks().get(1).regions().stream().map(Region::page).toList());
        List<String> warnings = doc.report().warnings();
        assertTrue(warnings.stream().anyMatch(w -> w.contains("没有坐标")), warnings.toString());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("已拼成一张")), warnings.toString());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("已按规则当作文档标题")), warnings.toString());
    }

    @Test
    void 单元格里的换行丢了_简历连成一片() {
        // 这是这种输出的固有问题（方案 7.11 的问题 2），读取器补不回来。这个测试把现状钉住，
        // 免得以后有人以为读取器能把各段经历分开
        Document doc = reader.read(SAMPLE).get(0);
        String resume = doc.blocks().get(1).table().rows().get(9).get(1);

        assertFalse(resume.contains("\n"));
        assertTrue(resume.contains("经济学专业学习1997.07-2003.05"), resume);
    }

    @Test
    void 列数不同的两页表格不拼() {
        Document doc = reader.fromResult(result("# 登记表\n\n" + table("姓名,性别,民族", "周明远,男,汉族"),
                table("称谓,姓名", "妻子,何静")), "doc", "test");

        assertEquals(3, doc.blocks().size());
        assertEquals("1", doc.blocks().get(1).pages());
        assertEquals("2", doc.blocks().get(2).pages());
        assertTrue(doc.report().warnings().stream().noneMatch(w -> w.contains("已拼成一张")));
    }

    @Test
    void 中间隔着文字的两页表格不拼() {
        String t = table("姓名,性别", "周明远,男");
        Document doc = reader.fromResult(result("# 登记表\n\n" + t + "\n\n第一页表格后面还有一段说明文字。", t), "doc", "test");

        assertEquals(4, doc.blocks().size());
        assertTrue(doc.report().warnings().stream().noneMatch(w -> w.contains("已拼成一张")));
    }

    @Test
    void 连着三页的表格拼成一张() {
        Document doc = reader.fromResult(result("# 名单\n\n" + table("姓名,年龄", "甲,30"), table("乙,31"),
                table("丙,32") + "\n\n名单结束。"), "doc", "test");

        Block table = doc.blocks().get(1);
        assertEquals("1-3", table.pages());
        assertEquals(4, table.table().rows().size());
        assertEquals(List.of(1, 1, 2, 3), IntStream.range(0, 4).mapToObj(i -> table.table().rowSource(i).page()).toList());
        assertEquals(3, table.regions().size());
        assertEquals(3, doc.blocks().size());
    }

    @Test
    void content是空的时候用rawText() {
        Map<String, Object> page = page(1, "");
        page.put("rawText", "人员登记表\n\n<fcel>姓名<fcel>周明远<nl><fcel>性别<fcel>男<nl>");
        Document doc = reader.fromResult(Golden.tree(Map.of("pages", List.of(page))), "doc", "test");

        assertEquals("人员登记表", doc.title());
        assertEquals(List.of(List.of("姓名", "周明远"), List.of("性别", "男")), doc.blocks().get(1).table().rows());
    }

    @Test
    void 页的顺序按pageNumber_没有页码的按位置() {
        Map<String, Object> second = page(2, "第二页的内容，写在前面。");
        Map<String, Object> first = page(1, "# 标题\n\n第一页的内容，写在后面。");
        Document doc = reader.fromResult(Golden.tree(Map.of("pages", List.of(second, first))), "doc", "test");

        assertEquals(List.of(1, 1, 2), doc.blocks().stream().map(Block::page).toList());

        Map<String, Object> unnumbered = page(1, "# 标题\n\n只有一页，没有写页码。");
        unnumbered.remove("pageNumber");
        Document one = reader.fromResult(Golden.tree(Map.of("pages", List.of(unnumbered))), "doc", "test");
        assertEquals(1, one.pageCount());
        assertEquals(1, one.blocks().get(0).page());
    }

    @Test
    void 识别有问题的页记进读取报告() {
        Map<String, Object> failed = page(2, "");
        failed.put("status", "failed");
        failed.put("error", "upstream timeout");
        Map<String, Object> truncated = page(3, "这一页被截断了，内容不全");
        truncated.put("finishReason", "length");
        truncated.put("warnings", List.of("low confidence"));
        Document doc = reader.fromResult(Golden.tree(Map.of("totalPages", 4, "status", "partial",
                "pages", List.of(page(1, "# 标题\n\n第一页的内容。"), failed, truncated))), "doc", "test");

        List<String> warnings = doc.report().warnings();
        assertTrue(warnings.stream().anyMatch(w -> w.contains("状态是 partial")), warnings.toString());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("第 2 页识别有问题") && w.contains("upstream timeout")),
                warnings.toString());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("第 2 页没有内容")), warnings.toString());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("第 3 页") && w.contains("截断")), warnings.toString());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("low confidence")), warnings.toString());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("声明有 4 页，实际给出了 3 页")), warnings.toString());
        assertEquals(4, doc.pageCount(), "页数以声明的为准，缺的那一页在报告里说了");
    }

    @Test
    void 不是XiaomiOCR的结果时说明认不出来() {
        for (JsonNode data : List.of(Golden.tree(Map.of("parsing_res_list", List.of())), Golden.tree(List.of()),
                Golden.tree(Map.of("pages", List.of(Map.of("pageNumber", 1)))), Golden.tree(Map.of("pages", "x")))) {
            UnrecognizedFormatException e = assertThrows(UnrecognizedFormatException.class,
                    () -> reader.fromResult(data, "doc", "test"), data.toString());
            assertTrue(e.getMessage().contains("不是 Xiaomi-OCR 的识别结果"), e.getMessage());
        }
    }

    @Test
    void 目录里每个文件是一份文档_别的JSON跳过(@TempDir Path dir) throws IOException {
        Files.copy(SAMPLE, dir.resolve("b.json"));
        Files.copy(SAMPLE, dir.resolve("a.json"));
        Files.writeString(dir.resolve("config.json"), "{\"debug\": true}");
        Files.writeString(dir.resolve("broken.json"), "{");

        List<Document> docs = reader.read(dir);

        assertEquals(List.of("a", "b"), docs.stream().map(Document::name).toList());
        assertEquals("a.json", docs.get(0).pages().get(0).file());
    }

    @Test
    void 目录里没有XiaomiOCR的结果时说明认不出来(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("config.json"), "{\"debug\": true}");

        assertThrows(UnrecognizedFormatException.class, () -> reader.read(dir));
    }

    @Test
    void JSON写坏了是另一种错_不说成认不出格式(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("broken.json");
        Files.writeString(file, "{\"pages\": [");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> reader.read(file));
        assertFalse(e instanceof UnrecognizedFormatException);
        assertTrue(e.getMessage().contains("不是合法的 JSON"), e.getMessage());
    }
}
