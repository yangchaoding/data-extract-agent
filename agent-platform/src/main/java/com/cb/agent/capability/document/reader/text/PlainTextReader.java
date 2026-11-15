package com.cb.agent.capability.document.reader.text;

import com.cb.agent.capability.document.model.Block;
import com.cb.agent.capability.document.model.Document;
import com.cb.agent.capability.document.model.IngestReport;
import com.cb.agent.capability.document.reader.BlockAssembler;
import com.cb.agent.capability.document.reader.DocumentReader;
import com.cb.agent.capability.document.reader.ReaderFiles;
import com.cb.agent.capability.document.reader.TextLayout;
import com.cb.agent.capability.document.reader.UnrecognizedFormatException;
import com.cb.agent.core.trace.TextOrigin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 读取纯文本（{@code .txt}），转成统一的 {@link Document}。对应方案 7.9。
 *
 * <p>纯文本没有版面信息，标题、表格、段落都是按规则认的（见 {@link TextLayout}），精度低于有版面信息的来源：
 * <ul>
 *   <li>标题：{@code #} 开头的，或者按编号样式（第一章、一、1.1）认出来的；开头的一小行当作文档标题；</li>
 *   <li>段落：空行分段；</li>
 *   <li>表格：连续两行以上都带竖线或者制表符的；</li>
 *   <li>出处：没有页码和坐标，给到行号。表格给到每一行所在的那一行。</li>
 * </ul>
 *
 * <p>一个文件是一份文档，文档名是文件名去掉扩展名。目录里的每个 {@code .txt} 各是一份。
 * 编码自己判断：UTF-8（带不带 BOM 都行）、UTF-16（要带 BOM）、GB18030（包括 GBK）。
 *
 * <p>文字是文件里原本就有的，所以来源记作 {@link TextOrigin#NATIVE}。
 * 如果这个 txt 其实是别的工具从扫描件识别出来再存成的文本，平台无从知道，这一项会偏乐观。
 */
public final class PlainTextReader implements DocumentReader {

    public static final String NAME = "plain-text";
    private static final String SUFFIX = ".txt";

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
                Document doc = readFile(file);
                if (!doc.blocks().isEmpty()) {
                    docs.add(doc); // 目录里空的文件跳过，不让它变成一份没有内容的文档
                }
            }
            if (docs.isEmpty()) {
                // 用"认不出"这一种异常：目录里还可能有别的读取器认识的文件，不能因为几个空的 txt 就整个读不了
                throw new UnrecognizedFormatException("目录里没有找到有内容的 txt 文件: " + path);
            }
            return docs;
        }
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("找不到输入: " + path);
        }
        Document doc = readFile(path);
        if (doc.blocks().isEmpty()) {
            throw new IllegalArgumentException("文件里没有文字: " + path);
        }
        return List.of(doc);
    }

    private Document readFile(Path path) {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(path);
        } catch (IOException e) {
            throw new IllegalArgumentException("读不了文件 " + path + "：" + e.getMessage(), e);
        }
        ReaderFiles.Decoded decoded;
        try {
            decoded = ReaderFiles.decode(bytes);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(path + " " + e.getMessage(), e);
        }
        String fileName = path.getFileName().toString();
        List<String> warnings = new ArrayList<>();
        if (!decoded.charset().equals(StandardCharsets.UTF_8)) {
            // 编码是猜的。猜错了读出来是乱码，所以说一声
            warnings.add("文件不是 UTF-8，按 " + decoded.charset().name() + " 读的");
        }
        return build(decoded.text(), ReaderFiles.stem(fileName), path.toString(), fileName, warnings);
    }

    /**
     * 从已经在内存里的文字建文档，不用先存成文件。
     *
     * @param text   全文
     * @param name   文档名
     * @param source 来源的说明，写进 {@link Document#source()}
     */
    public Document fromText(String text, String name, String source) {
        return build(text, name, source, null, new ArrayList<>());
    }

    private static Document build(String text, String name, String source, String fileName, List<String> warnings) {
        BlockAssembler asm = new BlockAssembler();
        TextLayout.feed(asm, text, null, true, warnings);
        List<Block> blocks = new ArrayList<>();
        for (BlockAssembler.Draft draft : asm.blocks()) {
            blocks.add(draft.toBlock(Map.of(), TextOrigin.NATIVE));
        }
        // 没有页的概念：页数和各页的信息都空着
        return new Document(name, source, blocks, asm.title(), null, List.of(),
                new IngestReport(NAME, warnings, fileName == null ? List.of() : List.of(fileName)));
    }
}
