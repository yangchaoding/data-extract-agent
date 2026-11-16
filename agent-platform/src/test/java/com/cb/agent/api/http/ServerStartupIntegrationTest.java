package com.cb.agent.api.http;

import com.cb.agent.AgentPlatformApplication;
import com.cb.agent.app.extract.ExtractService;
import com.cb.agent.config.ConfigProblem;
import com.cb.agent.core.skill.Skill;
import com.cb.agent.infra.store.FileJobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 服务启动时的表现：按默认的配置起得来、日志里写明了服务在哪；配置写错了的在启动时就报出来，
 * 不等到提交任务才暴露。
 *
 * <p>用的是真实应用的配置和随机端口。除了专门测模型接口配置的那一个用例，模型装配沿用 HTTP 验收的假模型，
 * 这样测试不受这台机器上环境变量的影响。所有用例都不会向网络上的模型发请求。
 */
@ExtendWith(OutputCaptureExtension.class)
class ServerStartupIntegrationTest {

    @TempDir
    Path store;

    @Test
    void 不写skill目录也能启动_日志里写明服务在哪和用的是哪两个目录(CapturedOutput output) throws Exception {
        // 没有 --agent.skills.dir：用的是项目目录下的 skills
        try (ConfigurableApplicationContext context = application().run(arguments())) {
            String port = context.getEnvironment().getRequiredProperty("local.server.port");
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/skills"))
                    .timeout(Duration.ofSeconds(10)).GET().build();
            assertEquals(200, HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode());

            String skills = Path.of("skills").toAbsolutePath().normalize().toString();
            String notice = output.getOut().lines().filter(line -> line.contains("服务已启动")).findFirst()
                    .orElseThrow(() -> new AssertionError("启动日志里没有“服务已启动”这一行：" + output.getOut()));
            assertTrue(notice.contains("http://127.0.0.1:" + port + "（只有本机能连）"), notice);
            assertTrue(notice.contains("skill 目录 " + skills), notice);
            assertTrue(notice.contains("任务存在 " + store.toAbsolutePath().normalize()), notice);
        }
    }

    @Test
    void skill目录不存在时拒绝启动并说明找的是哪() {
        Path missing = store.resolve("no-skills-here");
        ConfigProblem problem = startupProblem(arguments("--agent.skills.dir=" + missing));
        assertTrue(problem.getMessage().contains("skill 目录不存在：" + missing.toAbsolutePath().normalize()),
                problem.getMessage());
    }

    @Test
    void 程序目录换到别处时_任务和skill都跟着到那里_不落在当前目录() throws Exception {
        // 相当于把 jar 拿到别处运行：那里有自己的 skills 目录，任务也存在那里
        Path home = Files.createDirectories(store.resolve("deploy"));
        Path skill = Files.createDirectories(home.resolve("skills/weekly-report"));
        Files.writeString(skill.resolve("skill.yaml"), "name: weekly-report\ndescription: 写周报\n");
        Files.writeString(skill.resolve("SKILL.md"), "# 写周报\n");

        try (ConfigurableApplicationContext context = application().run("--server.address=127.0.0.1",
                "--server.port=0", "--agent.home=" + home, "--agent.tasks.workers=1")) {
            assertEquals(home.resolve("skills"), context.getBean(ExtractService.class).skillsDir());
            assertEquals(home.resolve("data").resolve("tasks"), context.getBean(FileJobStore.class).root());
            assertEquals(List.of("weekly-report"),
                    context.getBean(ExtractService.class).skills().stream().map(Skill::name).toList());
        }
    }

    @Test
    void 模型并发上限写成零时拒绝启动并说明配置项() {
        ConfigProblem problem = startupProblem(arguments("--agent.llm.max-concurrency=0"));
        assertTrue(problem.getMessage().contains("agent.llm.max-concurrency 要大于 0"), problem.getMessage());
    }

    @Test
    void 模型接口的主机不在名单里时拒绝启动_文档不会被发到没登记的地址() {
        // 这一个用例不用假模型：要测的就是真的模型配置在启动时有没有被检查
        SpringApplication app = new SpringApplication(AgentPlatformApplication.class);
        app.setRegisterShutdownHook(false);
        RuntimeException failure = assertThrows(RuntimeException.class, () -> app.run(arguments(
                "--agent.llm.base-url=http://llm.example.com/v1", "--agent.llm.model=test",
                "--agent.llm.allowed-hosts=10.10.10.123")));
        ConfigProblem problem = configurationProblem(failure);
        assertTrue(problem.getMessage().contains("主机 llm.example.com 不在允许的名单里"), problem.getMessage());
        assertTrue(problem.getMessage().contains("agent.llm.allowed-hosts"), problem.getMessage());
    }

    private static SpringApplication application() {
        SpringApplication app = new SpringApplication(AgentPlatformApplication.class, HttpApiIntegrationTest.FakeModel.class);
        app.setRegisterShutdownHook(false); // 测试自己关闭上下文，不为每个配置用例积累进程退出钩子
        return app;
    }

    private String[] arguments(String... overrides) {
        List<String> arguments = new ArrayList<>(List.of("--server.address=127.0.0.1", "--server.port=0",
                "--agent.store.dir=" + store, "--agent.tasks.workers=1", "--agent.tasks.retention-days=0"));
        arguments.addAll(Arrays.asList(overrides));
        return arguments.toArray(String[]::new);
    }

    /** 用假模型按给的参数启动，应该因为配置有问题而起不来；返回那个配置问题。 */
    private static ConfigProblem startupProblem(String[] arguments) {
        return configurationProblem(assertThrows(RuntimeException.class, () -> application().run(arguments)));
    }

    /** Spring 在 bean 创建异常外面还有包装，检查实际的配置错误，不依赖包装层数。 */
    private static ConfigProblem configurationProblem(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof ConfigProblem problem) {
                return problem;
            }
            current = current.getCause();
        }
        throw new AssertionError("启动失败却没有明确的配置错误", failure);
    }
}
