package com.cb.agent.capability.document.reader;

import com.cb.agent.capability.document.DocumentDump;
import com.cb.agent.capability.document.model.Document;
import com.cb.agent.capability.document.reader.text.PlainTextReader;
import com.cb.agent.capability.document.reader.xiaomi.XiaomiOcrJsonReader;
import com.cb.agent.testsupport.Golden;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * txt 和 Xiaomi-OCR 读取器的差分测试：Python 版能读的那一部分，Java 版读出来必须逐项相同。
 *
 * <p>Python 版没有这两种读取器，它把 txt 和 Xiaomi-OCR 每页的 {@code content} 都当 Markdown 读
 * （{@code loader.py} 的 {@code _from_markdown}）。输入在 {@code fixtures/text}、{@code fixtures/xiaomi} 下，
 * Python 版读出的结果在 {@code golden/text}、{@code golden/xiaomi} 下，都由 {@code tools/make_golden.py} 生成。
 *
 * <p>Java 版比 Python 版多做的事（没有 # 的编号标题、开头的一小行当标题、制表符表格、跨页拼表、行号）
 * Python 版没有，用例都避开了它们，在 {@link TextLayoutTest} 和两个读取器各自的测试里单独验证。
 */
class TextReadersGoldenTest {

    static Stream<String> textCases() throws IOException {
        return cases("text", ".txt", 5);
    }

    static Stream<String> xiaomiCases() throws IOException {
        return cases("xiaomi", ".json", 3);
    }

    private static Stream<String> cases(String dir, String suffix, int atLeast) throws IOException {
        try (Stream<Path> files = Files.list(Golden.FIXTURES.resolve(dir))) {
            List<String> names = files.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(suffix))
                    .map(n -> n.substring(0, n.length() - suffix.length()))
                    .sorted()
                    .toList();
            assertTrue(names.size() >= atLeast, "用例太少，可能没有运行 tools/make_golden.py");
            return names.stream();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("textCases")
    void txt读出的文档和Python版逐项相同(String name) {
        Document doc = new PlainTextReader().read(Golden.FIXTURES.resolve("text").resolve(name + ".txt")).get(0);
        assertSameAsPython(Golden.read(Golden.GOLDEN.resolve("text").resolve(name + ".json")), doc, name);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("xiaomiCases")
    void XiaomiOCR读出的文档和Python版逐项相同(String name) {
        Document doc = new XiaomiOcrJsonReader().read(Golden.FIXTURES.resolve("xiaomi").resolve(name + ".json")).get(0);
        assertSameAsPython(Golden.read(Golden.GOLDEN.resolve("xiaomi").resolve(name + ".json")), doc, name);
    }

    /** 逐项比较 Python 版有的那些字段。哪一个块的哪一个字段不一样，失败信息里会说清楚。 */
    private static void assertSameAsPython(JsonNode expected, Document doc, String label) {
        JsonNode actual = Golden.tree(DocumentDump.toMap(doc));
        for (String field : List.of("name", "title", "page_count")) {
            assertEquals(expected.get(field), actual.get(field), label + "：文档的 " + field + " 不一致");
        }
        JsonNode expectedBlocks = expected.get("blocks");
        JsonNode actualBlocks = actual.get("blocks");
        assertEquals(expectedBlocks.size(), actualBlocks.size(), label + "：版面块的个数不一致");
        for (int i = 0; i < expectedBlocks.size(); i++) {
            JsonNode e = expectedBlocks.get(i);
            JsonNode a = actualBlocks.get(i);
            String where = label + "：第 " + i + " 个块（" + e.get("label").stringValue() + "）的 ";
            for (Map.Entry<String, JsonNode> field : e.properties()) {
                if (field.getKey().equals("table")) {
                    continue; // 表格下面单独比
                }
                assertEquals(field.getValue(), a.get(field.getKey()), where + field.getKey() + " 不一致");
            }
            JsonNode et = e.get("table");
            JsonNode at = a.get("table");
            assertEquals(et.isNull(), at.isNull(), where + "有没有表格不一致");
            if (!et.isNull()) {
                assertNotNull(at);
                for (String field : List.of("rows", "header_rows", "explicit_header")) {
                    assertEquals(et.get(field), at.get(field), where + "表格的 " + field + " 不一致");
                }
            }
        }
    }
}
