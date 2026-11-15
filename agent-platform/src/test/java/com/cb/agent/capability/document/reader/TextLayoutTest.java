package com.cb.agent.capability.document.reader;

import com.cb.agent.capability.document.model.BlockKind;
import com.cb.agent.capability.document.reader.BlockAssembler.Draft;
import com.cb.agent.capability.document.reader.TextLayout.Kind;
import com.cb.agent.capability.document.reader.TextLayout.Piece;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 从没有版面信息的文字里认标题、表格、段落。这里测的是 Java 版比 Python 版多做的那些事，
 * 和 Python 版相同的部分由 {@link TextReadersGoldenTest} 逐项比对。
 */
class TextLayoutTest {

    private static List<Kind> kinds(List<Piece> pieces) {
        return pieces.stream().map(Piece::kind).toList();
    }

    // ---- 按编号认标题 ----------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"第一章 总则", "一、基本情况", "（二）主要指标", "1.2 适用范围", "1.1总则", "3. 工作要求",
            "Chapter 2 Scope", "II. 范围"})
    void 单独成行的编号标题认得出来(String line) {
        assertNotNull(TextLayout.ruleHeadingStyle(line), line);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "第一条 为了规范干部任免工作，制定本办法。",       // 以句号结尾：是一条正文
            "一、任免事项如下：",                               // 以冒号结尾：是引导语
            "（1）做好交接",                                    // 带括号的数字：多半是列举
            "3 人",                                             // 单个数字后面没有顿号或点
            "10 万元",
            "3.5",                                              // 只有数字，没有标题文字
            "I think so",                                       // 罗马数字后面没有顿号或点
            "一、这一行虽然有编号但是实在太长了已经超过了四十个字所以它应该是一句正文而不是一个标题才对",
            "1. 张三\t30",                                      // 带制表符：是表格的一行
            "普通的一行文字"})
    void 不该当成标题的不当(String line) {
        assertNull(TextLayout.ruleHeadingStyle(line), line);
    }

    @Test
    void 编号标题把前后的文字隔成两段_不需要空行() {
        List<Piece> pieces = TextLayout.split("前言里的一句话。\n一、会议时间\n2024年6月18日上午九点。\n二、会议地点\n三楼会议室。");

        assertEquals(List.of(Kind.TEXT, Kind.RULE_HEADING, Kind.TEXT, Kind.RULE_HEADING, Kind.TEXT), kinds(pieces));
        assertEquals("一、会议时间", pieces.get(1).content());
        assertEquals(2, pieces.get(1).firstLine());
        assertEquals("2024年6月18日上午九点。", pieces.get(2).content());
    }

    @Test
    void 紧挨着的几行同一种编号是列举_不是标题() {
        List<Piece> pieces = TextLayout.split("需要携带的材料：\n1. 身份证\n2. 户口本\n3. 学历证书\n\n以上材料均需原件。");

        // 列举改回文字，并且和它前面的引导语合成一段
        assertEquals(List.of(Kind.TEXT, Kind.TEXT), kinds(pieces));
        assertEquals("需要携带的材料：\n1. 身份证\n2. 户口本\n3. 学历证书", pieces.get(0).content());
        assertEquals(List.of(1, 2, 3, 4), pieces.get(0).lineNos());
    }

    @Test
    void 硬换行断出来的半句话即使以数字开头也不是标题() {
        // txt 常按固定宽度换行。第二行是上一句话的后半截，"12.5" 不是编号
        List<Piece> pieces = TextLayout.split("经双方协商，本合同的总金额为人民币\n12.5万元整\n其中首期支付四成。");

        assertEquals(List.of(Kind.TEXT), kinds(pieces));
        assertEquals(List.of(1, 2, 3), pieces.get(0).lineNos());
    }

    @Test
    void 表格后面紧跟着的编号标题认得出来() {
        List<Piece> pieces = TextLayout.split("姓名\t年龄\n周明远\t41\n二、工作经历\n2015年起在综合科工作。");

        assertEquals(List.of(Kind.TABLE, Kind.RULE_HEADING, Kind.TEXT), kinds(pieces));
    }

    @Test
    void 中间隔着内容的同一种编号仍然是标题() {
        List<Piece> pieces = TextLayout.split("1. 项目背景\n本项目于去年启动。\n2. 项目目标\n完成全部建设内容。");

        assertEquals(List.of(Kind.RULE_HEADING, Kind.TEXT, Kind.RULE_HEADING, Kind.TEXT), kinds(pieces));
    }

    // ---- 表格 ------------------------------------------------------------------------------

    @Test
    void 制表符分列的连续几行是表格() {
        List<Piece> pieces = TextLayout.split("姓名\t年龄\t部门\n周明远\t41\t综合科\n何静\t38\t财务科");

        assertEquals(1, pieces.size());
        assertEquals(Kind.TABLE, pieces.get(0).kind());
        assertTrue(pieces.get(0).tabbed());
    }

    @Test
    void 一段里文字后面紧跟着的表格分开处理() {
        List<Piece> pieces = TextLayout.split("人员名单如下：\n| 姓名 | 年龄 |\n| 周明远 | 41 |\n| 何静 | 38 |\n名单到此为止。");

        assertEquals(List.of(Kind.TEXT, Kind.TABLE, Kind.TEXT), kinds(pieces));
        assertEquals(List.of(2, 3, 4), pieces.get(1).lineNos());
    }

    @Test
    void 只有一行带竖线或制表符的不算表格() {
        List<Piece> pieces = TextLayout.split("第一行是普通文字\n这一行带一个竖线 a | b\n第三行又是普通文字");

        assertEquals(List.of(Kind.TEXT), kinds(pieces));
        assertEquals(List.of(1, 2, 3), pieces.get(0).lineNos());
    }

    @Test
    void OTSL写在一行里也是表格() {
        List<Piece> pieces = TextLayout.split("人员登记表\n\n<fcel>姓名<fcel>周明远<nl><fcel>性别<fcel>男<nl>");

        assertEquals(List.of(Kind.TEXT, Kind.TABLE), kinds(pieces));
    }

    // ---- 加进文档 --------------------------------------------------------------------------

    private static List<Draft> feed(String text, boolean byLine, List<String> warnings) {
        return TextLayout.feed(new BlockAssembler(), text, null, byLine, warnings);
    }

    @Test
    void 开头的一小行当作文档标题_并记进读取报告() {
        List<String> warnings = new ArrayList<>();
        BlockAssembler asm = new BlockAssembler();
        TextLayout.feed(asm, "关于调整办公时间的通知\n\n各部门：\n自下月起办公时间调整如下。", null, true, warnings);

        assertEquals("关于调整办公时间的通知", asm.title());
        assertEquals(BlockKind.HEADING, asm.blocks().get(0).kind);
        assertEquals(0, asm.blocks().get(0).level);
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("已按规则当作文档标题"), warnings.get(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "各部门：\n\n自下月起办公时间调整如下。",          // 以冒号结尾：是称呼
            "单位：万元\n\n| 项目 | 金额 |\n| 厂房 | 100 |",    // 单位说明
            "表1 项目投资一览\n\n| 项目 | 金额 |\n| 厂房 | 100 |", // 表号
            "只有这一行，后面什么都没有"})                       // 整个文件只有一行：是正文
    void 开头不像标题的不当标题(String text) {
        List<String> warnings = new ArrayList<>();
        BlockAssembler asm = new BlockAssembler();
        TextLayout.feed(asm, text, null, true, warnings);

        assertNull(asm.title());
        assertTrue(warnings.isEmpty(), warnings.toString());
    }

    @Test
    void 记下每一块的行号_表格记到每一行() {
        List<Draft> drafts = feed("# 名单\n\n说明文字，\n占了两行。\n\n姓名\t年龄\n周明远\t41\n何静\t38\n", true, new ArrayList<>());

        assertEquals(3, drafts.size());
        assertEquals(List.of(1, 1), List.of(drafts.get(0).lineStart, drafts.get(0).lineEnd));
        assertEquals(List.of(3, 4), List.of(drafts.get(1).lineStart, drafts.get(1).lineEnd));
        Draft table = drafts.get(2);
        assertEquals(List.of(6, 8), List.of(table.lineStart, table.lineEnd));
        assertEquals(6, table.table.rowSource(0).line());
        assertEquals(8, table.table.rowSource(2).line());
        assertEquals("| 姓名 | 年龄 |\n| --- | --- |\n| 周明远 | 41 |\n| 何静 | 38 |", table.text);
    }

    @Test
    void 竖线表格的分隔线不占表格的行() {
        List<Draft> drafts = feed("| 姓名 | 年龄 |\n| --- | --- |\n| 周明远 | 41 |\n| 何静 | 38 |", true, new ArrayList<>());

        Draft table = drafts.get(0);
        assertEquals(3, table.table.rows().size());
        // 第 2 行是分隔线，数据从第 3 行开始
        assertEquals(List.of(1, 3, 4), List.of(table.table.rowSource(0).line(), table.table.rowSource(1).line(),
                table.table.rowSource(2).line()));
    }

    @Test
    void 不按行记的时候块上没有行号() {
        List<Draft> drafts = feed("# 名单\n\n姓名\t年龄\n周明远\t41", false, new ArrayList<>());

        assertNull(drafts.get(0).lineStart);
        assertNull(drafts.get(1).table.rowSource(0).line());
    }

    @Test
    void Windows的换行不影响分段和行号() {
        // 不靠测试数据文件：文件的换行符可能在检出代码时被改掉
        List<Piece> pieces = TextLayout.split("# 标题\r\n\r\n第一段的第一行，\r\n第一段的第二行。\r\n\r\n\r\n第二段。\r\n");

        assertEquals(List.of(Kind.MARKED_HEADING, Kind.TEXT, Kind.TEXT), kinds(pieces));
        assertEquals("第一段的第一行，\n第一段的第二行。", pieces.get(1).content());
        assertEquals(List.of(3, 4), pieces.get(1).lineNos());
        assertEquals(7, pieces.get(2).firstLine());
    }

    @Test
    void 制表符表格里连着两个制表符是一个空单元格() {
        List<Draft> drafts = feed("栏目\t内容\t备注\n专业技术职务\t\t无\n健康状况\t健康\t", true, new ArrayList<>());

        assertEquals(List.of("专业技术职务", "", "无"), drafts.get(0).table.rows().get(1));
        assertEquals(List.of("健康状况", "健康", ""), drafts.get(0).table.rows().get(2));
    }
}
