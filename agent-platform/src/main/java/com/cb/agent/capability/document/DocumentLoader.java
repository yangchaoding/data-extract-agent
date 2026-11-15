package com.cb.agent.capability.document;

import com.cb.agent.capability.document.model.Document;
import com.cb.agent.capability.document.reader.DocumentReader;
import com.cb.agent.capability.document.reader.UnrecognizedFormatException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 读取文档的统一入口：给一个路径，挑一个能读它的读取器，读成 {@link Document}。
 *
 * <p>调用方不需要知道文件是什么格式、该用哪个读取器。以后每支持一种新的来源，
 * 只要把它的读取器加进构造函数的列表里，这里和调用方都不用改。
 *
 * <p>怎么挑读取器：
 * <ul>
 *   <li><b>一个文件</b>：先按扩展名问谁能读（{@link DocumentReader#supports}）。几个读取器都说能读时
 *       （PaddleOCR-VL 和 Xiaomi-OCR 的结果都是 {@code .json}），按列表的顺序让它们试，
 *       谁认得这个文件的内容就用谁的结果；</li>
 *   <li><b>一个目录</b>：目录里可以混着几种来源的文件。每个读取器各读自己认得的那些，结果合在一起，
 *       按读取器在列表里的顺序排。</li>
 * </ul>
 */
public final class DocumentLoader {

    private final List<DocumentReader> readers;

    /**
     * @param readers 可用的读取器。按顺序询问，所以更具体的读取器要排在前面
     */
    public DocumentLoader(List<? extends DocumentReader> readers) {
        this.readers = List.copyOf(readers);
    }

    /** 现有读取器的名字，按询问的顺序。 */
    public List<String> readerNames() {
        return readers.stream().map(DocumentReader::name).toList();
    }

    /**
     * 读一个文件或一个目录。
     *
     * @param path 文件，或者放着多个文件的目录
     * @return 读出的文档。一个目录里可以有多份文档
     * @throws IllegalArgumentException 路径不存在；没有读取器能读；或者内容不是认识的格式
     */
    public List<Document> load(Path path) {
        if (!Files.exists(path)) {
            throw new IllegalArgumentException("找不到输入: " + path);
        }
        List<DocumentReader> candidates = readers.stream().filter(r -> r.supports(path)).toList();
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("没有能读这个输入的读取器: " + path + "。目前支持的读取器：" + readerNames());
        }
        boolean directory = Files.isDirectory(path);
        List<Document> docs = new ArrayList<>();
        List<String> refusals = new ArrayList<>(); // 每个读取器说它为什么不认
        for (DocumentReader reader : candidates) {
            try {
                docs.addAll(reader.read(path));
                if (!directory) {
                    return docs; // 一个文件只归一个读取器
                }
            } catch (UnrecognizedFormatException e) {
                refusals.add(e.getMessage());
            }
        }
        if (docs.isEmpty()) {
            // 只有一个读取器试过时，它的话已经够清楚；几个都不认时把它们的理由都列出来
            throw new UnrecognizedFormatException(refusals.size() == 1 ? refusals.get(0)
                    : "认不出这个输入的格式（" + String.join("；", refusals) + "）");
        }
        return docs;
    }
}
