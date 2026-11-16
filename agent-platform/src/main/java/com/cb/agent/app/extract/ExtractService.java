package com.cb.agent.app.extract;

import com.cb.agent.capability.document.model.Block;
import com.cb.agent.capability.document.model.Document;
import com.cb.agent.capability.extract.engine.EngineOptions;
import com.cb.agent.capability.extract.skill.SkillExtraction;
import com.cb.agent.core.llm.LlmClientProvider;
import com.cb.agent.core.skill.Skill;
import com.cb.agent.core.skill.SkillLoader;
import com.cb.agent.core.skill.SkillRouter;

import java.nio.file.Path;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * "抽取数据"这个用例：按一个 skill 的定义，从文档里抽出结构化数据。
 *
 * <p>接入层只调用这里。这里负责把三样东西凑齐：字段定义、引擎参数、模型客户端，
 * 凑齐之后交出一个 {@link ExtractJob}，由调用方拿去逐份文档执行。
 *
 * <p>引擎参数有三层，后面的盖住前面的：引擎的默认值 → skill 清单里写的 → 调用方这一次临时改的。
 *
 * <p>这个类由配置类建出来（{@code ServerConfig}），skill 目录在哪由那边按配置定好了再交进来。
 */
public class ExtractService {

    /** skill 名称的样子。只让这样的名称去 skills 目录里找，带路径分隔符或 {@code ..} 的进不来。 */
    private static final Pattern SKILL_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");

    /** 文档没有标题时，把正文开头这么多字当作标题去匹配。 */
    private static final int TITLE_FALLBACK_CHARS = 200;

    private final LlmClientProvider llms;
    private final Path skillsDir;

    /**
     * @param skillsDir 放 skill 的目录，每个子目录一个 skill
     */
    public ExtractService(LlmClientProvider llms, Path skillsDir) {
        this.llms = llms;
        this.skillsDir = skillsDir.toAbsolutePath().normalize();
    }

    /** skill 目录（绝对路径）。启动时打到日志里，方便确认用的是哪一个。 */
    public Path skillsDir() {
        return skillsDir;
    }

    /** 现有的 skill，按名称排序。 */
    public List<Skill> skills() {
        return SkillLoader.loadAll(skillsDir);
    }

    /**
     * 按规则给一份文档选 skill（方案第 9.4 节的第一级）。只在能用来抽取的 skill 里选，不调用模型。
     *
     * @return 结论和依据。没选出来时 {@link SkillRouter.Decision#routed()} 是 false
     */
    public SkillRouter.Decision route(Document doc) {
        List<Skill> candidates = skills().stream().filter(skill -> skill.schema() != null).toList();
        StringBuilder text = new StringBuilder();
        for (Block block : doc.blocks()) {
            text.append(block.text()).append('\n');
        }
        // 读取器没认出标题时，拿开头的一小段当标题：标题总在最前面
        String title = doc.title() != null ? doc.title()
                : text.substring(0, Math.min(text.length(), TITLE_FALLBACK_CHARS));
        return SkillRouter.route(candidates, title, text.toString());
    }

    /**
     * 准备按 skill 抽取。只认 skills 目录里的名称，模型用配置里的那一个。
     *
     * <p>请求来自网络，所以 skill 的目录和模型接口的地址都不让调用方指定：前者能让服务去读任意目录，
     * 后者能让文档被发到别处。
     *
     * @param name   skill 的名称
     * @param adjust 这一次临时改的引擎参数；不改就传 {@code UnaryOperator.identity()}
     * @throws IllegalArgumentException 名称不对、没有这个 skill、字段定义有问题，或者引擎参数不在范围里
     */
    public ExtractJob bySkillName(String name, UnaryOperator<EngineOptions> adjust) {
        if (name == null || !SKILL_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("skill 的名称不对：" + name + "。名称由字母、数字、横线、下划线组成，"
                    + "现有的 skill 用 GET /api/v1/skills 查看");
        }
        Skill skill = SkillLoader.find(skillsDir, name);
        SkillExtraction extraction = SkillExtraction.of(skill, EngineOptions.DEFAULTS);
        return new ExtractJob(skill.name(), skill.version(), extraction.schema(),
                adjust.apply(extraction.options()), llms.get(null, null));
    }

    /**
     * 确认配置里的模型接口可以用：地址配了，而且在允许的名单里。不会真的去连。
     * 服务启动时调用一次，配置有问题就在启动时报出来，不用等到第一个任务失败。
     *
     * @throws IllegalArgumentException 配置不完整，或者接口地址不在允许的范围里
     */
    public void checkModel() {
        llms.get(null, null);
    }
}
