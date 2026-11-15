package com.cb.agent.capability.document.reader.text;

import com.cb.agent.capability.document.model.Block;
import com.cb.agent.capability.document.model.BlockKind;
import com.cb.agent.capability.document.model.Document;
import com.cb.agent.core.trace.Granularity;
import com.cb.agent.core.trace.Region;
import com.cb.agent.core.trace.TextOrigin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * txt 读取器的测试：文件怎么读（编码、目录、空文件），读出来的文档带着什么（行号、来源）。
 * 标题、表格、段落怎么认在 {@code TextLayoutTest} 里。
 */
class PlainTextReaderTest {

    /** 项目自带的示例：一份虚构的干部任免审批表，内容和 PaddleOCR-VL 格式的那份示例相同。 */
    private static final Path SAMPLE = Path.of("samples", "personnel_form.txt");

    private final PlainTextReader reader = new PlainTextReader();

    @Test
    void 示例任免表读成标题_表格和各栏的段落() {
        Document doc = reader.read(SAMPLE).get(0);

        assertEquals("personnel_form", doc.name());
        assertEquals("干部任免审批表", doc.title());
        assertEquals(PlainTextReader.NAME, doc.report().reader());
        assertEquals(List.of("personnel_form.txt"), doc.report().files());
        // 没有页的概念
        assertNull(doc.pageCount());
        assertTrue(doc.pages().isEmpty());
        assertEquals(13, doc.blocks().size());

        Block basics = doc.blocks().get(1);
        assertEquals(BlockKind.TABLE, basics.kind());
        assertEquals(8, basics.table().rows().size());
        assertTrue(basics.text().startsWith("| 姓名 | 林致远 | 性别 | 男 |"), basics.text());

        Block resumeTitle = doc.blocks().get(2);
        assertEquals(BlockKind.HEADING, resumeTitle.kind());
        assertEquals(1, resumeTitle.level());
        Block resume = doc.blocks().get(3);
        assertEquals(List.of("一、简历"), resume.path());
        // 多行的内容保留成多行：txt 里简历的五段经历各占一行
        assertEquals(5, resume.text().split("\n").length);
    }

    @Test
    void 每个块的出处是行号_文字来源是原生() {
        Document doc = reader.read(SAMPLE).get(0);

        for (Block block : doc.blocks()) {
            assertEquals(TextOrigin.NATIVE, block.origin());
            assertNull(block.page());
            assertNull(block.bbox());
            assertEquals(1, block.regions().size());
            Region region = block.regions().get(0);
            assertEquals(Granularity.LINE, region.granularity());
            assertNull(region.page());
            assertNull(region.box());
        }
        assertEquals(1, doc.blocks().get(0).regions().get(0).paragraph());
        Region table = doc.blocks().get(1).regions().get(0);
        assertEquals(3, table.paragraph());
        assertEquals(10, table.lastParagraph());
        // 家庭成员那张表：表头在第 31 行，四个人在第 32 到 35 行
        Block family = doc.blocks().get(11);
        assertEquals(31, family.table().rowSource(0).line());
        assertEquals(35, family.table().rowSource(4).line());
    }

    @Test
    void GBK编码的文件能读_并在读取报告里说明(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("通知.txt");
        Files.write(file, "关于调整办公时间的通知\n\n自下月起办公时间调整为上午九点至下午五点。".getBytes(Charset.forName("GBK")));

        Document doc = reader.read(file).get(0);

        assertEquals("关于调整办公时间的通知", doc.title());
        assertEquals("自下月起办公时间调整为上午九点至下午五点。", doc.blocks().get(1).text());
        assertTrue(doc.report().warnings().stream().anyMatch(w -> w.contains("GB18030")), doc.report().warnings().toString());
    }

    @Test
    void 带BOM的UTF8和UTF16都能读(@TempDir Path dir) throws IOException {
        String text = "会议纪要\n\n会议于上午九点开始。";
        Path utf8 = dir.resolve("a.txt");
        Files.write(utf8, ("\uFEFF" + text).getBytes(StandardCharsets.UTF_8));
        Path utf16 = dir.resolve("b.txt");
        Files.write(utf16, ("\uFEFF" + text).getBytes(StandardCharsets.UTF_16LE));

        Document a = reader.read(utf8).get(0);
        Document b = reader.read(utf16).get(0);

        assertEquals("会议纪要", a.title(), "BOM 不能留在标题里");
        assertTrue(a.report().warnings().stream().noneMatch(w -> w.contains("不是 UTF-8")));
        assertEquals("会议纪要", b.title());
        assertEquals(a.blocks().get(1).text(), b.blocks().get(1).text());
    }

    @Test
    void 二进制文件改了扩展名_报错而不是读出乱码(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("扫描件.txt");
        Files.write(file, new byte[]{'%', 'P', 'D', 'F', 0, 1, 2, (byte) 0xFF, (byte) 0xFE, 0});

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> reader.read(file));
        assertTrue(e.getMessage().contains("不是文本文件"), e.getMessage());
        assertTrue(e.getMessage().contains("扫描件.txt"), e.getMessage());
    }

    @Test
    void 空文件报错(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("empty.txt");
        Files.writeString(file, "  \n\n \n");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> reader.read(file));
        assertTrue(e.getMessage().contains("没有文字"), e.getMessage());
    }

    @Test
    void 目录里每个txt是一份文档_按自然顺序_空的跳过(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("doc_10.txt"), "第十份\n\n第十份的内容。");
        Files.writeString(dir.resolve("doc_2.txt"), "第二份\n\n第二份的内容。");
        Files.writeString(dir.resolve("empty.txt"), "");
        Files.writeString(dir.resolve("别的.json"), "{}");

        assertTrue(reader.supports(dir));
        List<Document> docs = reader.read(dir);

        assertEquals(List.of("doc_2", "doc_10"), docs.stream().map(Document::name).toList());
        assertEquals(List.of("doc_2.txt"), docs.get(0).report().files());
    }

    @Test
    void 只认txt扩展名(@TempDir Path dir) throws IOException {
        Path md = dir.resolve("说明.md");
        Files.writeString(md, "# 标题");
        Path upper = dir.resolve("说明.TXT");
        Files.writeString(upper, "标题\n\n正文一段。");

        assertFalse(reader.supports(md));
        assertTrue(reader.supports(upper), "扩展名不分大小写");
        assertFalse(reader.supports(dir.resolve("不存在.txt")));
    }

    @Test
    void 内存里的文字也能读() {
        Document doc = reader.fromText("# 标题\n\n一段正文。", "文档名", "来源说明");

        assertEquals("文档名", doc.name());
        assertEquals("来源说明", doc.source());
        assertEquals("标题", doc.title());
        assertTrue(doc.report().files().isEmpty());
    }
}
