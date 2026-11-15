package com.cb.agent.capability.document.reader;

import com.cb.agent.capability.document.model.Block;
import com.cb.agent.capability.document.model.BlockKind;
import com.cb.agent.capability.document.model.LeadIn;
import com.cb.agent.capability.document.model.PageInfo;
import com.cb.agent.capability.document.model.PixelBox;
import com.cb.agent.capability.document.model.Table;
import com.cb.agent.capability.document.table.TableParser;
import com.cb.agent.capability.document.text.TextNorm;
import com.cb.agent.core.trace.Box;
import com.cb.agent.core.trace.Granularity;
import com.cb.agent.core.trace.Region;
import com.cb.agent.core.trace.TextOrigin;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 按阅读顺序把版面块一个一个收进来，同时维护标题的层级、章节路径和题注。
 * 对应 Python 版 {@code loader.py} 的 {@code _Builder} 和 {@code _add_block}。
 *
 * <p>各个读取器共用它：读取器负责从自己的格式里认出"这是一个标题、一张表、一段正文"，
 * 这里负责把它们变成统一的 {@link Block}。这样不管来源是什么，标题怎么定层级、表格怎么解析、
 * 题注归谁，规则都只有一份。
 *
 * <p>一个实例只用来读一份文档，不能在线程之间共用。
 */
public final class BlockAssembler {

    // ---- 版面类别（沿用 PaddleOCR-VL 的叫法）→ 归一化的类别 ------------------------------------

    public static final Set<String> HEADING_LABELS =
            Set.of("doc_title", "paragraph_title", "abstract_title", "reference_title", "content_title");
    public static final Set<String> CAPTION_LABELS = Set.of("table_title", "figure_title", "chart_title");
    public static final Set<String> FOOTNOTE_LABELS = Set.of("footnote", "vision_footnote");
    public static final Set<String> FORMULA_LABELS = Set.of("formula", "display_formula", "inline_formula");

    private static final int FLAGS = Pattern.UNICODE_CHARACTER_CLASS | Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    /** "续表"字样：下一页表格上方常见的提示。 */
    public static final Pattern CONTINUED = Pattern.compile("续上?表|[（(]\\s*续\\s*[)）]|^续$|continued|cont['’‘]d", FLAGS);
    /** Markdown 的标题写法：开头的一到六个 #。 */
    public static final Pattern HASHES = Pattern.compile("^\\s*(#{1,6})\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    /** 字面的反斜杠加 n：PaddleOCR-VL 在表格单元格里用它表示换行。 */
    private static final String LITERAL_NEWLINE = "\\n";

    /** 一个块在某一页上的那一部分。跨页的表格每页一个。 */
    public record Fragment(int page, PixelBox box) {
    }

    /**
     * 还在读取过程中的块。读取时块的内容会变（拼接跨页表格时要改文字和页码），所以先用可变的对象，
     * 全部读完再变成不可变的 {@link Block}。字段直接公开，读取器在读取过程中改它们。
     */
    public static final class Draft {
        public int id;
        public BlockKind kind;
        public String label;
        public String text;
        public Integer page;
        public Integer pageEnd;
        public PixelBox bbox;
        public Table table;
        public Integer level;
        public List<String> path;
        public List<String> lead;
        public int tokens;
        /** 按页定位的来源：这个块在各页上的部分。 */
        public final List<Fragment> fragments = new ArrayList<>();
        /** 按行定位的来源（txt）：这个块从文件的第几行到第几行，从 1 开始，两头都包含。其余来源为 null。 */
        public Integer lineStart;
        public Integer lineEnd;

        /**
         * 变成不可变的块。
         *
         * @param pageInfos 各页的尺寸，用来把像素框换算成相对比例；没有时传空的
         * @param origin    文字是怎么来的
         */
        public Block toBlock(Map<Integer, PageInfo> pageInfos, TextOrigin origin) {
            Set<Region> regions = new LinkedHashSet<>();
            // 每页一个位置。知道框和页面尺寸就给出相对比例的框，否则只给页码
            for (Fragment f : fragments) {
                Box box = f.box() == null ? null : f.box().toBox(pageInfos.get(f.page()));
                regions.add(box == null ? Region.ofPage(f.page()) : Region.ofBox(f.page(), box, Granularity.BLOCK));
            }
            if (lineStart != null) {
                regions.add(Region.ofLines(lineStart, lineEnd == null ? lineStart : lineEnd));
            }
            return new Block(id, kind, label, text, page, pageEnd, bbox, table, level, path, lead, tokens,
                    List.copyOf(regions), origin);
        }
    }

    private final List<Draft> blocks = new ArrayList<>();
    private String title;
    private int nextId = 0;
    private final HeadingLeveler leveler = new HeadingLeveler();
    /** 当前所在的各级标题，从外到内。每一项是 {层级, 标题}。 */
    private final List<Map.Entry<Integer, String>> stack = new ArrayList<>();
    /** 紧挨在下一个块前面的题注和单位说明。 */
    private List<String> lead = new ArrayList<>();

    /** 文档标题；还没有遇到时为 null。 */
    public String title() {
        return title;
    }

    /** 已经收进来的块，按阅读顺序。返回的就是内部的列表，读取器只读不改。 */
    public List<Draft> blocks() {
        return blocks;
    }

    /**
     * 加一个块。对应 {@code _Builder.add}。
     *
     * @param level 标题的层级；0 表示文档标题；null 表示按编号样式推断。不是标题时忽略
     * @return 加进去的块；文字为空时不加，返回 null
     */
    public Draft add(BlockKind kind, String label, String text, Integer page, PixelBox bbox, Table table, Integer level) {
        text = TextNorm.strip(text);
        if (text.isEmpty()) {
            return null;
        }
        if (kind == BlockKind.HEADING) {
            String heading = TextNorm.oneLine(text, 80);
            boolean isDocTitle = label.equals("doc_title") || (level != null && level == 0);
            if (isDocTitle && title == null && stack.isEmpty()) {
                level = 0;
                title = heading;
            } else {
                if (isDocTitle) {
                    level = 1; // 文档中途再出现的"文档标题"（附件、分册）按一级标题处理
                } else if (level == null) {
                    level = leveler.level(heading);
                }
                level = Math.max(1, Math.min(level, 6));
                // 新标题的层级不比栈顶低时，栈顶的那些章节到此结束
                while (!stack.isEmpty() && stack.get(stack.size() - 1).getKey() >= level) {
                    stack.remove(stack.size() - 1);
                }
                stack.add(Map.entry(level, heading));
            }
        } else {
            level = null;
        }
        Draft block = new Draft();
        block.id = nextId++;
        block.kind = kind;
        block.label = label;
        block.text = text;
        block.page = page;
        block.bbox = bbox;
        block.table = table;
        block.level = level;
        block.path = stack.stream().map(Map.Entry::getValue).toList();
        block.lead = List.copyOf(lead);
        block.tokens = TextNorm.estimateTokens(text);
        if (page != null) {
            block.fragments.add(new Fragment(page, bbox));
        }
        blocks.add(block);
        // 题注和单位说明攒起来，交给它后面的那个块；遇到别的内容就清空
        if (isLeadIn(block)) {
            List<String> next = new ArrayList<>(lead);
            next.add(text);
            lead = next;
        } else {
            lead = new ArrayList<>();
        }
        return block;
    }

    /** 去掉一个已经加进去的块（续表上方重复的题注）。对应 {@code _Builder.remove}。 */
    public void remove(Draft block) {
        blocks.removeIf(b -> b == block);
        lead = new ArrayList<>();
    }

    /**
     * 按版面类别把一段原始内容加进文档。对应 {@code _add_block}。
     *
     * @param label    版面类别，PaddleOCR-VL 的叫法。别的来源没有类别，由读取器按规则给一个
     * @param content  原始内容，可以带着 HTML 标签、Markdown 的 # 号
     * @param warnings 读取报告里要注意的情况，这里可能往里加
     * @return 加进去的块。一段内容里解析出几张表时会有几个；内容为空时是空列表
     */
    public List<Draft> addBlock(String label, String content, Integer page, PixelBox bbox, List<String> warnings) {
        List<Draft> added = new ArrayList<>();
        if (HEADING_LABELS.contains(label)) {
            Integer level = null;
            Matcher m = HASHES.matcher(content);
            if (m.find()) {
                // 开了 format_block_content 时标题前面带着 #，层级已经写明了，不用再猜
                level = m.group(1).length() - 1;
                content = content.substring(m.end());
            }
            addIfPresent(added, add(BlockKind.HEADING, label, TextNorm.oneLine(PlainText.of(content)),
                    page, bbox, null, level));
        } else if (label.equals("table") || label.equals("chart")) {
            List<Table> tables = TableParser.fromContent(tableContent(content, warnings));
            for (Table table : tables) {
                table.markSource(new Table.RowSource(page, bbox));
                addIfPresent(added, add(BlockKind.TABLE, label, table.render(), page, bbox, table, null));
            }
            if (tables.isEmpty()) {
                // 解析不出表格就按文字留下来，不能整块丢掉
                addIfPresent(added, add(BlockKind.TEXT, label, PlainText.of(content), page, bbox, null, null));
            }
        } else {
            BlockKind kind;
            if (CAPTION_LABELS.contains(label)) {
                kind = BlockKind.CAPTION;
            } else if (FOOTNOTE_LABELS.contains(label)) {
                kind = BlockKind.FOOTNOTE;
            } else if (FORMULA_LABELS.contains(label)) {
                kind = BlockKind.FORMULA;
            } else if (label.equals("seal")) {
                kind = BlockKind.SEAL;
            } else if (label.equals("content")) {
                kind = BlockKind.TOC; // PaddleOCR-VL 里 content 这个类别指的是目录
            } else {
                kind = BlockKind.TEXT;
            }
            addIfPresent(added, add(kind, label, PlainText.of(content), page, bbox, null, null));
        }
        return added;
    }

    private static void addIfPresent(List<Draft> list, Draft draft) {
        if (draft != null) {
            list.add(draft);
        }
    }

    /**
     * 解析表格之前先处理内容：HTML 表格里字面的 {@code \n} 换成 {@code <br>}，这样解析出来是真正的换行。
     *
     * <p>只处理 HTML 表格。OTSL 和管道文本里 {@code <br>} 不会被当成换行，换了反而多出一串字符。
     */
    public static String tableContent(String content, List<String> warnings) {
        if (content.contains(LITERAL_NEWLINE) && content.toLowerCase(Locale.ROOT).contains("<table")) {
            String note = "表格单元格里字面的 \\n 已按换行处理";
            if (!warnings.contains(note)) {
                warnings.add(note);
            }
            return content.replace(LITERAL_NEWLINE, "<br>");
        }
        return content;
    }

    /**
     * 文档最前面的这一小段，看起来像不像文档标题。
     *
     * <p>真正的表题、图题一般带着表号（"表1 …"），或者是单位说明、"续表"字样，这些不能当标题。
     * 标题一般不长。
     */
    public static boolean looksLikeTitle(String content) {
        String text = TextNorm.oneLine(PlainText.of(content));
        return !text.isEmpty() && TextNorm.length(text) <= 60
                && !LeadIn.TABLE_NO.matcher(text).find()
                && !LeadIn.UNIT_LINE.matcher(text).find()
                && !CONTINUED.matcher(text).find();
    }

    /**
     * 是不是"引子"：题注，或者单独成行的单位说明、表号。对应 {@code is_lead_in}。
     * 它们说的是紧跟在后面的那个块，要和后面的内容放在一起。
     */
    public static boolean isLeadIn(Draft block) {
        return LeadIn.is(block.kind, block.tokens, block.text);
    }
}
