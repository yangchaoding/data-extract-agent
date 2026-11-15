package com.cb.agent.capability.document.model;

import java.util.List;

/**
 * 读取报告：这份文档是怎么读进来的，过程中有哪些要注意的情况。
 *
 * <p>读取时做的每一处"自作主张"都要记在这里，例如把一个图题当成了文档标题、
 * 把两页的表格拼成了一张。使用者看到结果不对劲时，先看这里。
 *
 * @param reader   用的是哪个读取器，例如 {@code paddle-ocr-vl-json}
 * @param warnings 要注意的情况，每条一句话
 * @param files    这份文档是从哪几个文件读出来的（文件名，不带目录）。有页的来源在每一页上记着文件
 *                 （{@link PageInfo#file()}），这里可以不填；txt 没有页，靠这一项知道它出自哪个文件
 */
public record IngestReport(String reader, List<String> warnings, List<String> files) {

    public IngestReport {
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
        files = files == null ? List.of() : List.copyOf(files);
    }

    public IngestReport(String reader, List<String> warnings) {
        this(reader, warnings, List.of());
    }
}
