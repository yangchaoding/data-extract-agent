package com.cb.agent.capability.document.reader;

import com.cb.agent.capability.document.model.BlockKind;
import com.cb.agent.capability.document.model.Table;
import com.cb.agent.capability.document.reader.BlockAssembler.Draft;
import com.cb.agent.capability.document.table.TableParser;
import com.cb.agent.capability.document.text.TextNorm;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 从一段没有版面信息的文字里认出标题、表格和段落。txt 文件和 Xiaomi-OCR 每页的文字都用它。
 *
 * <p>大体对应 Python 版 {@code loader.py} 的 {@code _markdown_page}（Python 版把 txt 当 Markdown 读）：
 * 空行分段，{@code #} 开头的是标题，{@code <table>} 是表格，连续几行都带竖线的是表格。
 *
 * <p>比 Python 版多做的几件事，都是方案 7.9 要求的：
 * <ol>
 *   <li><b>没有 # 的标题按编号样式认</b>（"第一章"、"一、"、"1.1"）。只认单独成行、不长、结尾不是标点的，
 *       而且它前面那句话得是写完了的；</li>
 *   <li><b>用制表符分列的连续几行也当表格</b>；</li>
 *   <li><b>表格不必单独成段</b>：一段里前面是文字、后面连着几行表格时，分开处理。Python 版要求整段都是表格行；</li>
 *   <li><b>开头的一小行当作文档标题</b>，并在读取报告里记一笔；</li>
 *   <li><b>记下每一块在第几行</b>，表格记到每一行。出处靠它给到行号。</li>
 * </ol>
 *
 * <p>没有版面信息，这些都是按规则猜的，精度不如有版面类别的来源。猜错标题只影响章节路径，
 * 文字本身一个字都不会丢。
 */
public final class TextLayout {

    /** 一段文字被认成了什么。 */
    public enum Kind {
        /** 用 # 标出来的标题。 */
        MARKED_HEADING,
        /** 按编号样式认出来的标题。 */
        RULE_HEADING,
        /** 表格：HTML、OTSL、竖线分列或者制表符分列。 */
        TABLE,
        /** 普通的一段文字。 */
        TEXT
    }

    /**
     * 认出来的一块。
     *
     * @param kind      类别
     * @param content   内容。各行去掉了首尾的空白，用换行连起来
     * @param firstLine 在原文的第几行开始，从 1 开始
     * @param lastLine  到第几行为止，包含在内
     * @param lineNos   {@code content} 的每一行在原文里的行号，和 {@code content} 按换行拆开后一一对应
     * @param tabbed    表格是用制表符分列的（其余写法交给 {@link TableParser#fromContent}）
     * @param style     按编号样式认出来的标题的样式；其余为 null
     */
    public record Piece(Kind kind, String content, int firstLine, int lastLine, List<Integer> lineNos,
                        boolean tabbed, String style) {
        public Piece {
            lineNos = List.copyOf(lineNos);
        }
    }

    /** 按编号认标题时，标题最多这么长。再长的多半是一句带编号的正文。 */
    private static final int MAX_HEADING_CHARS = 40;
    /** 标题不会以这些标点结尾。以它们结尾的是一句话，或者是后面还有内容的引导语。 */
    private static final String SENTENCE_ENDERS = "。．.；;，,、：:！!？?";
    /** 一句话写完了的标志：上一行以这些标点结尾时，下一行才可能是一个新的标题。 */
    private static final String LINE_ENDERS = "。．.；;：:！!？?”\"》）)";
    /** 单个数字的编号（"1"）后面必须跟着顿号或者点才算标题，否则"3 人""10 万元"都会被当成标题。 */
    private static final Pattern NUMBER_WITH_DELIMITER = Pattern.compile("^\\d{1,2}[、.．]\\s*\\D");
    /** 点分编号（"1.2"）后面必须有文字，否则单独一行的"3.5"会被当成标题。 */
    private static final Pattern DOTTED_WITH_TEXT = Pattern.compile("^[\\d.]+[、．]?\\s*[^\\d\\s%.．]");
    /** 罗马数字编号后面必须跟着顿号或者点，否则"I think"会被当成标题。 */
    private static final Pattern ROMAN_WITH_DELIMITER = Pattern.compile("^[IVX]+[、.．]");
    /** OTSL 的标记，见 {@link TableParser#parseOtsl}。 */
    private static final Pattern OTSL_TAG = Pattern.compile("<(fcel|ecel|lcel|ucel|xcel|ched|rhed|srow|nl)>");
    /** 竖线表格里表头下面的那条分隔线：{@code | --- | :---: |}。它不是数据行。 */
    private static final Pattern SEPARATOR_LINE =
            Pattern.compile("^\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?$");

    private TextLayout() {
    }

    // ---- 第一步：把文字拆成块 --------------------------------------------------------------

    /** 一行：行号和去掉首尾空白之后的内容。 */
    private record Line(int no, String text) {
    }

    /**
     * 把一段文字拆成标题、表格、段落。
     *
     * @param text 一个 txt 文件的全文，或者识别结果里一页的文字
     * @return 按原文的先后排列；全是空白时是空列表
     */
    public static List<Piece> split(String text) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        List<Piece> out = new ArrayList<>();
        List<Line> para = new ArrayList<>();
        int i = 0;
        while (i < lines.length) {
            String s = TextNorm.strip(lines[i]);
            int no = i + 1;
            String style;
            if (s.toLowerCase(Locale.ROOT).contains("<table")) {
                flush(para, out);
                // HTML 表格可能占好几行，一直收到 </table> 为止
                List<Line> buf = new ArrayList<>(List.of(new Line(no, s)));
                while (!buf.get(buf.size() - 1).text().toLowerCase(Locale.ROOT).contains("</table>")
                        && i + 1 < lines.length) {
                    i++;
                    buf.add(new Line(i + 1, TextNorm.strip(lines[i])));
                }
                out.add(piece(Kind.TABLE, buf, false, null));
            } else if (BlockAssembler.HASHES.matcher(s).find()) {
                flush(para, out);
                out.add(piece(Kind.MARKED_HEADING, List.of(new Line(no, s)), false, null));
            } else if (s.isEmpty()) {
                flush(para, out);
            } else if (!midSentence(para) && (style = ruleHeadingStyle(s)) != null) {
                flush(para, out);
                out.add(piece(Kind.RULE_HEADING, List.of(new Line(no, s)), false, style));
            } else {
                para.add(new Line(no, s));
            }
            i++;
        }
        flush(para, out);
        return mergeText(demoteLists(out));
    }

    /**
     * 正在收的这一段是不是还没写完：上一行不是以句末的标点结尾的。
     *
     * <p>txt 常常是按固定宽度硬换行的，一句话会断成几行。断出来的下一行如果碰巧以数字开头
     * （"…合同金额为 / 12.5万元整"），不能当成编号标题，它是上一句话的后半截。
     */
    private static boolean midSentence(List<Line> para) {
        if (para.isEmpty()) {
            return false;
        }
        String last = para.get(para.size() - 1).text();
        if (columnsOf(last) != Columns.NONE) {
            return false; // 上一行是表格的一行，不是一句没写完的话
        }
        return LINE_ENDERS.indexOf(last.charAt(last.length() - 1)) < 0;
    }

    private static Piece piece(Kind kind, List<Line> lines, boolean tabbed, String style) {
        List<String> texts = new ArrayList<>();
        List<Integer> nos = new ArrayList<>();
        for (Line line : lines) {
            texts.add(line.text());
            nos.add(line.no());
        }
        return new Piece(kind, String.join("\n", texts), nos.get(0), nos.get(nos.size() - 1), nos, tabbed, style);
    }

    /** 一行是怎么分列的。 */
    private enum Columns { NONE, PIPE, TAB }

    private static Columns columnsOf(String line) {
        if (line.contains("|")) {
            return Columns.PIPE;
        }
        return line.contains("\t") ? Columns.TAB : Columns.NONE;
    }

    /**
     * 一段（两个空行之间的几行）收完了：把它拆成表格和文字。
     *
     * <p>连续两行以上用同一种办法分列（都带竖线，或者都带制表符）的算一张表，其余的是文字。
     * 只有一行带竖线不算表格，正文里偶尔也会出现竖线。
     */
    private static void flush(List<Line> para, List<Piece> out) {
        if (para.isEmpty()) {
            return;
        }
        boolean otsl = false;
        for (Line line : para) {
            otsl |= OTSL_TAG.matcher(line.text()).find();
        }
        if (otsl) {
            // OTSL 的一张表常常整个写在一行里，行数不能说明问题，整段交给表格解析
            out.add(piece(Kind.TABLE, para, false, null));
            para.clear();
            return;
        }
        int start = 0;
        while (start < para.size()) {
            Columns columns = columnsOf(para.get(start).text());
            int end = start + 1;
            while (end < para.size() && columnsOf(para.get(end).text()) == columns) {
                end++;
            }
            List<Line> run = List.copyOf(para.subList(start, end));
            boolean table = columns != Columns.NONE && run.size() >= 2;
            out.add(piece(table ? Kind.TABLE : Kind.TEXT, run, table && columns == Columns.TAB, null));
            start = end;
        }
        para.clear();
    }

    /**
     * 这一行是不是按编号样式写的标题。
     *
     * @return 编号样式（见 {@link HeadingLeveler#styleOf}）；不是标题时返回 null
     */
    static String ruleHeadingStyle(String line) {
        if (line.contains("|") || line.contains("\t") || TextNorm.length(line) > MAX_HEADING_CHARS
                || SENTENCE_ENDERS.indexOf(line.charAt(line.length() - 1)) >= 0) {
            return null;
        }
        String style = HeadingLeveler.styleOf(line);
        if (style == null || style.equals("num_paren")) {
            return null; // "（1）""1）"多半是列举的条目，不是标题
        }
        if (style.equals("num1") && !NUMBER_WITH_DELIMITER.matcher(line).find()) {
            return null;
        }
        if (style.startsWith("num") && !style.equals("num1") && !DOTTED_WITH_TEXT.matcher(line).find()) {
            return null;
        }
        if (style.equals("roman") && !ROMAN_WITH_DELIMITER.matcher(line).find()) {
            return null;
        }
        return style;
    }

    /**
     * 紧挨着的几行都是同一种编号，中间什么都没有：这是一个列举（"1. 苹果 / 2. 香蕉"），不是几个标题。改回文字。
     */
    private static List<Piece> demoteLists(List<Piece> pieces) {
        List<Piece> out = new ArrayList<>();
        int i = 0;
        while (i < pieces.size()) {
            Piece p = pieces.get(i);
            int end = i + 1;
            if (p.kind() == Kind.RULE_HEADING) {
                while (end < pieces.size() && pieces.get(end).kind() == Kind.RULE_HEADING
                        && pieces.get(end).style().equals(p.style())
                        && pieces.get(end).firstLine() == pieces.get(end - 1).lastLine() + 1) {
                    end++;
                }
            }
            if (end - i >= 2) {
                out.add(join(pieces.subList(i, end)));
            } else {
                out.add(p);
            }
            i = end;
        }
        return out;
    }

    /** 行号连着的两块文字合成一块（被改回文字的列举，要和它前面的引导语待在一起）。 */
    private static List<Piece> mergeText(List<Piece> pieces) {
        List<Piece> out = new ArrayList<>();
        for (Piece p : pieces) {
            Piece last = out.isEmpty() ? null : out.get(out.size() - 1);
            if (last != null && last.kind() == Kind.TEXT && p.kind() == Kind.TEXT
                    && p.firstLine() == last.lastLine() + 1) {
                out.set(out.size() - 1, join(List.of(last, p)));
            } else {
                out.add(p);
            }
        }
        return out;
    }

    private static Piece join(List<Piece> parts) {
        List<String> texts = new ArrayList<>();
        List<Integer> nos = new ArrayList<>();
        for (Piece part : parts) {
            texts.add(part.content());
            nos.addAll(part.lineNos());
        }
        return new Piece(Kind.TEXT, String.join("\n", texts), nos.get(0), nos.get(nos.size() - 1), nos, false, null);
    }

    // ---- 第二步：把块加进文档 --------------------------------------------------------------

    /**
     * 把一段文字拆开，加进正在读的文档。
     *
     * @param asm      正在读的文档
     * @param text     一个 txt 文件的全文，或者识别结果里一页的文字
     * @param page     这段文字在第几页；没有页的来源（txt）传 null
     * @param byLine   是否把行号记到块上。txt 记；识别结果的一页不记，那里的行号对不上原件
     * @param warnings 读取报告里要注意的情况，这里可能往里加
     * @return 这段文字加进去的块，按先后
     */
    public static List<Draft> feed(BlockAssembler asm, String text, Integer page, boolean byLine,
                                   List<String> warnings) {
        List<Piece> pieces = split(text);
        List<Draft> all = new ArrayList<>();
        for (Piece piece : pieces) {
            List<Draft> added;
            if (isTitle(asm, piece, pieces.size())) {
                String title = TextNorm.oneLine(PlainText.of(piece.content()));
                Draft draft = asm.add(BlockKind.HEADING, "doc_title", title, page, null, null, 0);
                added = draft == null ? List.of() : List.of(draft);
                warnings.add("开头的一行没有标题标记，已按规则当作文档标题：" + TextNorm.oneLine(title, 40));
            } else {
                added = switch (piece.kind()) {
                    case MARKED_HEADING -> asm.addBlock(piece.content().startsWith("# ") ? "doc_title"
                            : "paragraph_title", piece.content(), page, null, warnings);
                    case RULE_HEADING -> asm.addBlock("paragraph_title", piece.content(), page, null, warnings);
                    case TABLE -> addTable(asm, piece, page, warnings);
                    case TEXT -> asm.addBlock("text", piece.content(), page, null, warnings);
                };
            }
            if (byLine) {
                for (Draft draft : added) {
                    draft.lineStart = piece.firstLine();
                    draft.lineEnd = piece.lastLine();
                }
                if (added.size() == 1 && added.get(0).table != null) {
                    markRowLines(added.get(0).table, piece);
                }
            }
            all.addAll(added);
        }
        return all;
    }

    /**
     * 文档最前面的这一块，是不是该当作文档标题：单独的一小行，结尾不是标点，后面还有别的内容。
     */
    private static boolean isTitle(BlockAssembler asm, Piece piece, int pieceCount) {
        if (piece.kind() != Kind.TEXT || !asm.blocks().isEmpty() || asm.title() != null
                || pieceCount < 2 || piece.lineNos().size() != 1) {
            return false;
        }
        String text = TextNorm.oneLine(PlainText.of(piece.content()));
        return BlockAssembler.looksLikeTitle(piece.content())
                && SENTENCE_ENDERS.indexOf(text.charAt(text.length() - 1)) < 0;
    }

    private static List<Draft> addTable(BlockAssembler asm, Piece piece, Integer page, List<String> warnings) {
        if (!piece.tabbed()) {
            return asm.addBlock("table", piece.content(), page, null, warnings);
        }
        Table table = TableParser.parseTabbed(piece.content());
        if (table == null) {
            return asm.addBlock("text", piece.content(), page, null, warnings);
        }
        table.markSource(new Table.RowSource(page, null));
        Draft draft = asm.add(BlockKind.TABLE, "table", table.render(), page, null, table, null);
        return draft == null ? List.of() : List.of(draft);
    }

    /**
     * 给表格的每一行标上它在原文的第几行。
     *
     * <p>竖线和制表符的表格，原文的一行就是表格的一行（表头下面的分隔线除外）。数出来的行数和解析出的行数
     * 对不上时（有空行被丢掉了，或者这是一张 HTML 表格），不标，出处退回到整张表的行号范围。
     */
    private static void markRowLines(Table table, Piece piece) {
        if (piece.content().toLowerCase(Locale.ROOT).contains("<table") || OTSL_TAG.matcher(piece.content()).find()) {
            return; // HTML 和 OTSL 的一行不对应表格的一行
        }
        String[] lines = piece.content().split("\n", -1);
        List<Integer> rowLines = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (!SEPARATOR_LINE.matcher(lines[i]).matches()) {
                rowLines.add(piece.lineNos().get(i));
            }
        }
        if (rowLines.size() != table.rows().size()) {
            return;
        }
        for (int r = 0; r < rowLines.size(); r++) {
            table.markRow(r, new Table.RowSource(null, null, rowLines.get(r)));
        }
    }
}
