package com.cb.agent.capability.document;

import com.cb.agent.capability.document.model.Block;
import com.cb.agent.capability.document.model.BlockKind;
import com.cb.agent.capability.document.model.Document;
import com.cb.agent.capability.document.reader.paddle.PaddleOcrVlJsonReader;
import com.cb.agent.capability.document.reader.text.PlainTextReader;
import com.cb.agent.capability.document.reader.xiaomi.XiaomiOcrJsonReader;
import com.cb.agent.testsupport.Golden;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 读取入口的测试。
 *
 * <p>前两个测试是把教程（docs/01-read-paddleocr-vl.md 第 7 步）里的代码原样执行一遍，
 * 用的也是教程里的那份示例数据。教程里的代码改了，这里要跟着改；这里挂了，说明教程已经不对了。
 */
class DocumentLoaderTest {

    /** 项目自带的示例：一份虚构的两页干部任免审批表，结构照着真实的 1.6 服务返回。 */
    private static final Path SAMPLE = Path.of("samples", "personnel_form_1.6.json");

    @Test
    void 教程里读文件的写法() {
        DocumentLoader loader = new DocumentLoader(List.of(new PaddleOcrVlJsonReader()));
        List<Document> docs = loader.load(SAMPLE);

        Document doc = docs.get(0);
        assertEquals("干部任免审批表", doc.title());
        assertEquals(2, doc.pageCount());
        assertEquals(3, doc.blocks().size());
        Block table = doc.blocks().get(1);
        assertEquals(BlockKind.TABLE, table.kind());
        assertEquals("1-2", table.pages());
        assertEquals(2, table.regions().size());
        assertTrue(table.text().startsWith("| 姓名 | 林致远 |"), table.text());
        // 教程里写的那几个数：19 行，第 1 页 10 行，第 2 页 9 行
        assertEquals(19, table.table().rows().size());
        long onPage1 = java.util.stream.IntStream.range(0, 19).filter(i -> table.table().rowSource(i).page() == 1).count();
        assertEquals(10, onPage1);
    }

    @Test
    void 教程里读内存中结果的写法() {
        JsonNode result = Golden.read(SAMPLE);
        Document doc = new PaddleOcrVlJsonReader().fromResult(result, "文档名", "来源说明");

        assertEquals("文档名", doc.name());
        assertEquals("来源说明", doc.source());
        assertEquals("干部任免审批表", doc.title());
    }

    @Test
    void 路径不存在时报错() {
        DocumentLoader loader = new DocumentLoader(List.of(new PaddleOcrVlJsonReader()));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> loader.load(Path.of("no_such_file.json")));
        assertTrue(e.getMessage().contains("找不到输入"), e.getMessage());
    }

    @Test
    void 没有读取器能读时报错并列出支持哪些(@TempDir Path dir) throws IOException {
        Path pdf = dir.resolve("扫描件.pdf");
        Files.writeString(pdf, "假装是 PDF", StandardCharsets.UTF_8);
        DocumentLoader loader = new DocumentLoader(List.of(new PaddleOcrVlJsonReader()));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> loader.load(pdf));
        assertTrue(e.getMessage().contains("没有能读这个输入的读取器"), e.getMessage());
        assertTrue(e.getMessage().contains(PaddleOcrVlJsonReader.NAME), "要告诉使用者现在支持什么：" + e.getMessage());
        assertFalse(e.getMessage().isBlank());
    }

    // ---- 几个读取器放在一起时怎么挑 ----------------------------------------------------------

    private static final Path XIAOMI_SAMPLE = Path.of("samples", "personnel_form_xiaomi.json");
    private static final Path TXT_SAMPLE = Path.of("samples", "personnel_form.txt");

    /** 和正式装配（DocumentConfig）一样的三个读取器、一样的顺序。 */
    private static DocumentLoader all() {
        return new DocumentLoader(List.of(new PaddleOcrVlJsonReader(), new XiaomiOcrJsonReader(), new PlainTextReader()));
    }

    @Test
    void 同样是json_按内容分出是哪个引擎的结果() {
        assertEquals(PaddleOcrVlJsonReader.NAME, all().load(SAMPLE).get(0).report().reader());
        assertEquals(XiaomiOcrJsonReader.NAME, all().load(XIAOMI_SAMPLE).get(0).report().reader());
        assertEquals(PlainTextReader.NAME, all().load(TXT_SAMPLE).get(0).report().reader());
    }

    @Test
    void 三种来源读同一张表_标题相同() {
        for (Path sample : List.of(SAMPLE, XIAOMI_SAMPLE, TXT_SAMPLE)) {
            assertEquals("干部任免审批表", all().load(sample).get(0).title(), sample.toString());
        }
    }

    @Test
    void 哪个读取器都不认的json_把各自的理由都说出来(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("config.json");
        Files.writeString(file, "{\"debug\": true}", StandardCharsets.UTF_8);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> all().load(file));
        assertTrue(e.getMessage().contains("不是 PaddleOCR-VL 的识别结果"), e.getMessage());
        assertTrue(e.getMessage().contains("不是 Xiaomi-OCR 的识别结果"), e.getMessage());
    }

    @Test
    void json写坏了直接报错_不再去问下一个读取器(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("broken.json");
        Files.writeString(file, "{\"pages\": [", StandardCharsets.UTF_8);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> all().load(file));
        assertTrue(e.getMessage().contains("不是合法的 JSON"), e.getMessage());
        assertFalse(e.getMessage().contains("Xiaomi-OCR"), e.getMessage());
    }

    @Test
    void 目录里混着几种来源_各读各的_合在一起(@TempDir Path dir) throws IOException {
        Files.copy(SAMPLE, dir.resolve("paddle.json"));
        Files.copy(XIAOMI_SAMPLE, dir.resolve("xiaomi.json"));
        Files.copy(TXT_SAMPLE, dir.resolve("plain.txt"));
        Files.writeString(dir.resolve("config.json"), "{\"debug\": true}", StandardCharsets.UTF_8);

        List<Document> docs = all().load(dir);

        // 按读取器的顺序：PaddleOCR-VL、Xiaomi-OCR、txt。哪个都不认的 config.json 跳过
        assertEquals(List.of(PaddleOcrVlJsonReader.NAME, XiaomiOcrJsonReader.NAME, PlainTextReader.NAME),
                docs.stream().map(d -> d.report().reader()).toList());
        assertEquals(List.of("paddle", "xiaomi", "plain"), docs.stream().map(Document::name).toList());
    }

    @Test
    void 目录里空的txt不妨碍读别的文件(@TempDir Path dir) throws IOException {
        Files.copy(SAMPLE, dir.resolve("paddle.json"));
        Files.writeString(dir.resolve("empty.txt"), "\n\n", StandardCharsets.UTF_8);

        List<Document> docs = all().load(dir);

        assertEquals(List.of("paddle"), docs.stream().map(Document::name).toList());
    }

    @Test
    void 目录里只有一种来源时和以前一样(@TempDir Path dir) throws IOException {
        Files.copy(XIAOMI_SAMPLE, dir.resolve("a.json"));

        List<Document> docs = all().load(dir);

        assertEquals(1, docs.size());
        assertEquals(XiaomiOcrJsonReader.NAME, docs.get(0).report().reader());
    }

    @Test
    void 目录里没有一个认识的文件时报错(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("config.json"), "{\"debug\": true}", StandardCharsets.UTF_8);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> all().load(dir));
        assertTrue(e.getMessage().contains("PaddleOCR-VL") && e.getMessage().contains("Xiaomi-OCR"), e.getMessage());
    }
}
