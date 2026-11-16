package com.cb.agent;

import com.cb.agent.app.document.DocumentReadService;
import com.cb.agent.app.extract.ExtractionTaskService;
import com.cb.agent.infra.store.FileJobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 整个应用能不能装配起来，而且装配起来就是一个 HTTP 服务。
 *
 * <p>别的测试大多是直接 new 出对象来测的。这里按真实的方式启动应用：不给任何命令，只用启动参数改四样，
 * 都是为了让测试不碰外面的东西：只在本机监听（默认是所有网卡，Windows 上那样做会弹出防火墙的询问）；
 * 端口用随机的；任务存到临时目录，不写进默认的真实任务目录；
 * 模型接口指到本机一个不会有人监听的地址（启动时只检查配置，不会去连。不写的话用的是环境变量里的地址，
 * 换一台机器结果就可能不一样）。
 */
class AgentPlatformApplicationTests {

    @TempDir
    Path store;

    @Test
    void 不给任何命令_启动之后就是HTTP服务_各层都接上了() throws Exception {
        SpringApplication app = new SpringApplication(AgentPlatformApplication.class);
        app.setRegisterShutdownHook(false); // 测试自己关闭
        try (ConfigurableApplicationContext context = app.run("--server.address=127.0.0.1", "--server.port=0",
                "--agent.store.dir=" + store, "--agent.llm.base-url=http://127.0.0.1:9/v1", "--agent.llm.model=test")) {
            // 是带着 Web 容器的应用，端口已经在监听
            WebServerApplicationContext web = assertInstanceOf(WebServerApplicationContext.class, context);
            int port = web.getWebServer().getPort();
            assertTrue(port > 0, "端口 " + port);

            // 配置类建出了三个读取器，应用层的服务拿到了它们
            assertEquals(List.of("paddle-ocr-vl-json", "xiaomi-ocr-json", "plain-text"),
                    context.getBean(DocumentReadService.class).formats());
            // 任务服务起来了，存储用的是指定的目录
            context.getBean(ExtractionTaskService.class);
            assertEquals(store.toAbsolutePath().normalize(), context.getBean(FileJobStore.class).root());

            // 接口直接能调：请求里什么头都不用带
            HttpResponse<String> skills = get(port, "/api/v1/skills");
            assertEquals(200, skills.statusCode(), skills.body());
            assertTrue(skills.body().contains("\"personnel-appointment\""), skills.body());
            HttpResponse<String> health = get(port, "/actuator/health");
            assertEquals(200, health.statusCode(), health.body());
            assertTrue(health.body().contains("\"status\":\"UP\""), health.body());
        }
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).GET().build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
