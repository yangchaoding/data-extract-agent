package com.cb.agent.capability.document.reader.xiaomi;

import com.cb.agent.capability.document.model.Block;
import com.cb.agent.capability.document.model.Document;
import com.cb.agent.capability.document.model.IngestReport;
import com.cb.agent.capability.document.model.PageInfo;
import com.cb.agent.capability.document.reader.BlockAssembler;
import com.cb.agent.capability.document.reader.BlockAssembler.Draft;
import com.cb.agent.capability.document.reader.DocumentReader;
import com.cb.agent.capability.document.reader.ReaderFiles;
import com.cb.agent.capability.document.reader.TextLayout;
import com.cb.agent.capability.document.reader.UnrecognizedFormatException;
import com.cb.agent.capability.document.text.TextNorm;
import com.cb.agent.core.trace.TextOrigin;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 读取 Xiaomi-OCR 的识别结果 JSON，转成统一的 {@link Document}。适配方法见方案 7.11。
 *
 * <p>认的是服务返回的这种结构（{@code task} 为 {@code document}）：
 * <pre>
 *   {"fileName": "x.pdf", "totalPages": 2,
 *    "pages": [{"pageNumber": 1, "width": 1240, "height": 1754, "status": "success",
 *               "content": "标题\n\n&lt;table&gt;…&lt;/table&gt;", "rawText": "标题\n\n&lt;fcel&gt;…&lt;nl&gt;"}, …]}
 * </pre>
 * 每页取 {@code content}（表格是 HTML）；它是空的时候退而用 {@code rawText}（表格是 OTSL）。
 * {@code upstream}、{@code usage}、最外层的 {@code markdown} 不用。
 *
 * <p>和 PaddleOCR-VL 的输出相比，这种输出少三样东西，读取器补不回来：
 * <ul>
 *   <li><b>没有版面类别。</b>每页只是一段文字，标题、段落靠规则认（见 {@link TextLayout}）；</li>
 *   <li><b>没有坐标。</b>出处只能给到页，页面上的哪一块给不出来；</li>
 *   <li><b>单元格里的换行丢了。</b>简历这种一格多行的内容会连成一片，各段的起止时间对不上。
 *       程序核对的是"是不是原文"，查不出这种结构上的错乱。</li>
 * </ul>
 * 所以要在原件上指出位置的文档，优先用 PaddleOCR-VL 的结果。
 *
 * <p>一个文件是一份文档（所有页都在里面），文档名是文件名去掉扩展名。目录里的每个文件各是一份。
 *
 * <p>上一页以表格结尾、下一页以表格开头、列数相同时，拼成一张，每一行记着自己在第几页。
 * 没有框可以比较宽度，判断的依据比 PaddleOCR-VL 那边少，所以拼了会在读取报告里记一笔。
 */
public final class XiaomiOcrJsonReader implements DocumentReader {

    public static final String NAME = "xiaomi-ocr-json";
    private static final String SUFFIX = ".json";

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean supports(Path path) {
        return Files.isDirectory(path) ? ReaderFiles.anyWithSuffix(path, SUFFIX) : ReaderFiles.hasSuffix(path, SUFFIX);
    }

    @Override
    public List<Document> read(Path path) {
        if (Files.isDirectory(path)) {
            List<Document> docs = new ArrayList<>();
            for (Path file : ReaderFiles.list(path, SUFFIX)) {
                try {
                    docs.add(readFile(file, path.toString()));
                } catch (IllegalArgumentException e) {
                    // 不是 Xiaomi-OCR 的结果（目录里别的 JSON），跳过
                }
            }
            if (docs.isEmpty()) {
                throw new UnrecognizedFormatException("目录里没有找到 Xiaomi-OCR 的 JSON 结果: " + path);
            }
            return docs;
        }
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("找不到输入: " + path);
        }
        return List.of(readFile(path, path.toString()));
    }

    private Document readFile(Path file, String source) {
        String text = ReaderFiles.readUtf8(file);
        JsonNode data;
        try {
            data = mapper.readTree(text);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("不是合法的 JSON：" + file + "（" + e.getMessage() + "）", e);
        }
        String fileName = file.getFileName().toString();
        return build(data, ReaderFiles.stem(fileName), source, fileName);
    }

    /**
     * 从已经解析好的识别结果建文档。识别结果已经在内存里（比如刚从服务接口拿到）时用它。
     *
     * @param data   识别结果：最外层的那个对象
     * @param name   文档名
     * @param source 来源的说明，写进 {@link Document#source()}
     * @throws UnrecognizedFormatException 不是 Xiaomi-OCR 的识别结果
     */
    public Document fromResult(JsonNode data, String name, String source) {
        return build(data, name, source, null);
    }

    /** 识别结果里的一页。 */
    private record Page(int number, JsonNode node) {
    }

    /**
     * @param file 识别结果是从哪个文件读出来的；不是从文件来的时候为 null
     */
    private Document build(JsonNode data, String name, String source, String file) {
        List<Page> pages = pages(data);
        List<String> warnings = new ArrayList<>();
        String status = str(data.get("status"));
        if (status != null && !status.equals("success")) {
            warnings.add("识别结果的状态是 " + status + "，不是 success");
        }

        BlockAssembler asm = new BlockAssembler();
        Map<Integer, PageInfo> pageInfos = new TreeMap<>();
        Draft prevTail = null; // 上一页的最后一个块
        int lastPage = 0;
        for (Page page : pages) {
            int no = page.number();
            JsonNode node = page.node();
            lastPage = Math.max(lastPage, no);
            pageInfos.put(no, new PageInfo(no, integer(node.get("width")), integer(node.get("height")), file));
            pageWarnings(node, no, warnings);

            String content = str(node.get("content"));
            if (content == null || TextNorm.strip(content).isEmpty()) {
                content = str(node.get("rawText")); // 后备：表格是 OTSL 的那一份
            }
            if (content == null || TextNorm.strip(content).isEmpty()) {
                warnings.add("第 " + no + " 页没有内容");
                prevTail = null;
                continue;
            }
            List<Draft> added = TextLayout.feed(asm, content, no, false, warnings);
            if (added.isEmpty()) {
                prevTail = null;
                continue;
            }
            Draft head = added.get(0);
            Draft tail = added.get(added.size() - 1);
            if (prevTail != null && prevTail.table != null && head.table != null
                    && prevTail.table.absorb(head.table)) {
                // 上一页以表格结尾，这一页以表格开头，列数相同：当作同一张表。各行的页码跟着行走
                prevTail.text = prevTail.table.render();
                prevTail.tokens = TextNorm.estimateTokens(prevTail.text);
                prevTail.pageEnd = no;
                prevTail.fragments.add(new BlockAssembler.Fragment(no, null));
                asm.remove(head);
                warnings.add("第 " + prevTail.page + " 页末尾和第 " + no + " 页开头的表格列数相同，已拼成一张");
                if (added.size() == 1) {
                    tail = prevTail; // 这一页只有这张续表，下一页还可能接着续
                }
            }
            prevTail = tail;
        }

        Integer declared = integer(data.get("totalPages"));
        if (declared != null && declared != pages.size()) {
            warnings.add("识别结果声明有 " + declared + " 页，实际给出了 " + pages.size() + " 页");
        }
        warnings.add("Xiaomi-OCR 的这种输出没有坐标，出处只能给到页");

        List<Block> blocks = new ArrayList<>();
        for (Draft draft : asm.blocks()) {
            draft.id = blocks.size(); // 拼表时去掉了续表那一块，序号重新排，不留空档
            blocks.add(draft.toBlock(pageInfos, TextOrigin.OCR));
        }
        int pageCount = Math.max(lastPage, declared == null ? 0 : declared);
        return new Document(name, source, blocks, asm.title(), pageCount > 0 ? Integer.valueOf(pageCount) : null,
                List.copyOf(pageInfos.values()), new IngestReport(NAME, warnings));
    }

    /**
     * 取出各页，按页码排好。
     *
     * @throws UnrecognizedFormatException 没有 {@code pages}，或者里面没有一页带着 {@code content}、{@code rawText}
     */
    private static List<Page> pages(JsonNode data) {
        JsonNode list = data != null && data.isObject() ? data.get("pages") : null;
        List<Page> pages = new ArrayList<>();
        boolean recognized = false;
        if (list != null && list.isArray()) {
            int index = 0;
            for (JsonNode node : list.values()) {
                index++;
                if (!node.isObject()) {
                    continue;
                }
                recognized |= node.get("content") != null || node.get("rawText") != null;
                Integer number = integer(node.get("pageNumber"));
                pages.add(new Page(number != null && number > 0 ? number : index, node));
            }
        }
        if (!recognized) {
            throw new UnrecognizedFormatException("不是 Xiaomi-OCR 的识别结果：找不到 pages[].content");
        }
        pages.sort(Comparator.comparingInt(Page::number)); // 稳定排序：页码相同的保持原来的先后
        return pages;
    }

    /** 把这一页自己带的状态和提示记进读取报告。 */
    private static void pageWarnings(JsonNode node, int no, List<String> warnings) {
        String status = str(node.get("status"));
        String error = str(node.get("error"));
        if ((status != null && !status.equals("success")) || (error != null && !error.isBlank())) {
            warnings.add("第 " + no + " 页识别有问题：状态 " + status
                    + (error == null || error.isBlank() ? "" : "，" + TextNorm.oneLine(error, 80)));
        }
        if ("length".equals(str(node.get("finishReason")))) {
            warnings.add("第 " + no + " 页的识别被长度上限截断了（finishReason 是 length），这一页的内容可能不全");
        }
        JsonNode own = node.get("warnings");
        if (own != null && own.isArray()) {
            for (JsonNode w : own.values()) {
                warnings.add("第 " + no + " 页：" + TextNorm.oneLine(w.isString() ? w.stringValue() : w.toString(), 120));
            }
        }
    }

    /** 是字符串就返回它，否则返回 null。 */
    private static String str(JsonNode node) {
        return node != null && node.isString() ? node.stringValue() : null;
    }

    /** 是整数就返回它，否则返回 null。 */
    private static Integer integer(JsonNode node) {
        return node != null && node.isIntegralNumber() ? Integer.valueOf(node.intValue()) : null;
    }
}
