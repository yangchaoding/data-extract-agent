package com.cb.agent.capability.extract.engine;

import com.cb.agent.capability.document.model.Document;
import com.cb.agent.capability.document.reader.text.PlainTextReader;
import com.cb.agent.capability.document.reader.xiaomi.XiaomiOcrJsonReader;
import com.cb.agent.capability.extract.schema.Schema;
import com.cb.agent.capability.extract.schema.SchemaLoader;
import com.cb.agent.core.trace.Granularity;
import com.cb.agent.core.trace.Locator;
import com.cb.agent.core.trace.Region;
import com.cb.agent.core.trace.TextOrigin;
import com.cb.agent.testsupport.Golden;
import com.cb.agent.testsupport.PersonnelFormRules;
import com.cb.agent.testsupport.RuleLlm;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * txt 和 Xiaomi-OCR 读进来的文档，抽取出来的值带着什么出处。
 *
 * <p>抽取引擎不关心文档是哪来的，这里验证的是来源不同造成的那一点差别：
 * txt 的出处是行号，Xiaomi-OCR 的出处只到页。用的是项目自带的两份示例，内容是同一张虚构的任免表。
 */
class OtherSourcesProvenanceTest {

    private static final Path TXT = Path.of("samples", "personnel_form.txt");
    private static final Path XIAOMI = Path.of("samples", "personnel_form_xiaomi.json");

    private static final Schema TXT_SCHEMA = SchemaLoader.fromMap(Golden.plain(Golden.JSON.readTree("""
            {"fields": [{"name": "name"}, {"name": "reason"}, {"name": "members", "type": "list", "fields": [
                {"name": "title"}, {"name": "name"}, {"name": "age", "type": "number"}]}]}
            """)));

    private static ExtractionResult runTxt() {
        Map<String, RuleLlm.Rule> rules = new LinkedHashMap<>();
        rules.put("name", RuleLlm.Rule.value("\\| 姓名 \\| (\\S+) \\| 性别"));
        rules.put("reason", RuleLlm.Rule.value("(工作需要)"));
        rules.put("members", RuleLlm.Rule.items("\\| (\\S+) \\| (\\S+) \\| (\\d+) \\| \\S+ \\| \\S+ \\|",
                "title", "name", "age"));
        Document doc = new PlainTextReader().read(TXT).get(0);
        return new ExtractionEngine(new RuleLlm(rules), EngineOptions.DEFAULTS).run(doc, TXT_SCHEMA);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fieldMap(ExtractionResult result, String name) {
        return (Map<String, Object>) ((Map<String, Object>) result.toMap().get("fields")).get(name);
    }

    @Test
    void txt里表格的值给出它所在的那一行() {
        FieldResult members = runTxt().fields().get("members");

        assertEquals(FieldResult.OK, members.status());
        assertEquals(4, members.items().size());
        // 家庭成员那张表：表头在第 31 行，四个人依次在第 32 到 35 行
        for (int i = 0; i < 4; i++) {
            Item item = members.items().get(i);
            Locator locator = item.locator();
            assertEquals(TextOrigin.NATIVE, locator.origin(), "文字是文件里原本就有的");
            assertEquals(1, locator.evidenceRegions().size());
            Region region = locator.evidenceRegions().get(0);
            assertEquals(Granularity.LINE, region.granularity());
            assertEquals(32 + i, region.paragraph());
            assertEquals(32 + i, region.lastParagraph());
            assertNull(region.page());
            assertNull(region.box());

            Map<String, Object> map = item.toMap();
            assertEquals(String.valueOf(32 + i), map.get("lines"));
            assertFalse(map.containsKey("pages"), "txt 没有页");
            assertFalse(map.containsKey("bbox"), "txt 没有坐标");
        }
    }

    @Test
    void txt里段落的值给出这一段占的那几行() {
        ExtractionResult result = runTxt();

        Map<String, Object> reason = fieldMap(result, "reason");
        assertEquals("工作需要", reason.get("value"));
        assertEquals("28", reason.get("lines"));
        assertEquals("四、任免理由", reason.get("section"));
        // 第一张表的第一行（姓名那一行）在文件的第 3 行
        assertEquals("3", fieldMap(result, "name").get("lines"));
    }

    @Test
    void txt导出的出处里是行号() {
        @SuppressWarnings("unchecked")
        Map<String, Object> locator = (Map<String, Object>) fieldMap(runTxt(), "reason").get("locator");

        assertEquals("NATIVE", locator.get("origin"));
        Map<String, Object> region = new LinkedHashMap<>();
        region.put("page", null);
        region.put("box", null);
        region.put("line", 28);
        region.put("line_end", 28);
        region.put("granularity", "LINE");
        assertEquals(List.of(region), locator.get("evidence_regions"));
    }

    @Test
    void XiaomiOCR的示例抽出来的结果和PaddleOCRVL的那份一样多_出处只到页() {
        Document doc = new XiaomiOcrJsonReader().read(XIAOMI).get(0);
        Schema schema = SchemaLoader.load(Golden.FIXTURES.resolve("schemas").resolve("personnel_appointment.yaml"));
        ExtractionResult result = new ExtractionEngine(new RuleLlm(PersonnelFormRules.rules()),
                EngineOptions.DEFAULTS).run(doc, schema);

        // 和 PaddleOCR-VL 格式的那份示例一样：22 个找到并通过核对，4 个没找到（表里空着或者没有的栏）
        assertEquals(22, result.count(FieldResult.OK));
        assertEquals(4, result.count(FieldResult.MISSING));
        assertEquals("林致远", result.data().get("姓名"));
        // 全角的括号被识别成了半角的，值照原文给
        assertEquals("1975.03(49岁)", result.data().get("出生年月（岁）"));

        // 姓名在第 1 页，家庭成员在第 2 页：跨页拼起来的表仍然分得清每一行在哪一页
        Map<String, Object> name = fieldMap(result, "姓名");
        assertEquals("1", name.get("pages"));
        assertFalse(name.containsKey("bbox"), "没有坐标");
        Item member = result.fields().get("家庭成员及主要社会关系").items().get(0);
        assertEquals("2", member.toMap().get("pages"));
        Region region = member.locator().evidenceRegions().get(0);
        assertEquals(Granularity.PAGE, region.granularity());
        assertEquals(2, region.page());
        assertNull(region.box());
        assertEquals(TextOrigin.OCR, member.locator().origin());
    }

    @Test
    void XiaomiOCR丢了单元格里的换行_简历的值是连成一片的一行() {
        // 程序核对的是"是不是原文"，所以状态是 ok；各段经历已经分不开了，这要靠人看（方案 7.11 的问题 2）
        Document doc = new XiaomiOcrJsonReader().read(XIAOMI).get(0);
        Schema schema = SchemaLoader.load(Golden.FIXTURES.resolve("schemas").resolve("personnel_appointment.yaml"));
        ExtractionResult result = new ExtractionEngine(new RuleLlm(PersonnelFormRules.rules()),
                EngineOptions.DEFAULTS).run(doc, schema);

        FieldResult resume = result.fields().get("简历");
        assertEquals(FieldResult.OK, resume.status());
        assertTrue(String.valueOf(resume.value()).contains("经济学专业学习1997.07-2003.05"), String.valueOf(resume.value()));
    }
}
