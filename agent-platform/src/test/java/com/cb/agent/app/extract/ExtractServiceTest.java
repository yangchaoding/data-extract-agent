package com.cb.agent.app.extract;

import com.cb.agent.core.skill.Skill;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * skill 目录：项目自带的 skill 在项目目录下的 {@code skills} 里，一个 skill 用到的文件都在它自己的目录里。
 *
 * <p>目录在哪由配置类按配置定好了交进来（相对路径按程序目录算，见 {@code AppHomeTest}、{@code ServerConfigTest}），
 * 这里只看交进来之后的事。
 */
class ExtractServiceTest {

    /** 项目自带的 skill 目录。测试的当前目录就是项目目录。 */
    private static final Path SKILLS = Path.of("skills");

    @Test
    void 项目自带的skill在项目目录下的skills里() {
        ExtractService service = service(SKILLS);

        assertEquals(SKILLS.toAbsolutePath().normalize(), service.skillsDir());
        assertEquals(List.of("personnel-appointment"), service.skills().stream().map(Skill::name).toList());
    }

    @Test
    void 一个skill用到的文件都在它自己的目录里_不指向项目外面() {
        for (Skill skill : service(SKILLS).skills()) {
            assertTrue(skill.directory().startsWith(SKILLS.toAbsolutePath().normalize()), skill.directory().toString());
            assertTrue(skill.instructions().startsWith(skill.directory()),
                    skill.name() + " 的做法说明在别处：" + skill.instructions());
            assertTrue(skill.schema() == null || skill.schema().startsWith(skill.directory()),
                    skill.name() + " 的字段定义在别处：" + skill.schema());
        }
    }

    @Test
    void 目录不存在时_报错里说明找的是哪(@TempDir Path tmp) {
        Path missing = tmp.resolve("no-skills-here");
        ExtractService service = service(missing);

        assertEquals(missing.toAbsolutePath().normalize(), service.skillsDir());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, service::skills);
        assertTrue(e.getMessage().contains("skill 目录不存在：" + missing.toAbsolutePath().normalize()), e.getMessage());
    }

    @Test
    void 任免表的字段定义和Python版那一份内容相同() throws IOException {
        // 字段定义原来只有一份，两边共用；项目用到的文件都收进项目目录之后，这里有了自己的一份。
        // 拿来比的是测试输入里的那一份：它由 tools/make_golden.py 从 Python 版的 examples/schemas 复制来。
        // 这个测试失败，说明 Python 版的字段定义改了而这边没有跟上（或者反过来）：
        // 两边要保持一致时把改动抄过来；确实要分开时，删掉这个测试，并在 README 里写明
        Path own = SKILLS.resolve("personnel-appointment").resolve("schema.yaml");
        Path reference = Path.of("src/test/resources/fixtures/schemas/personnel_appointment.yaml");

        assertEquals(text(reference), text(own), own + " 和 " + reference + " 的内容不一样了");
    }

    /** 文件的文字。换行统一成一种，免得因为检出时换行符不同而比不上。 */
    private static String text(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private static ExtractService service(Path skills) {
        return new ExtractService((model, baseUrl) -> {
            throw new AssertionError("列 skill 用不到模型");
        }, skills);
    }
}
