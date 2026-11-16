package com.cb.agent.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cb.agent.app.extract.ExtractService;
import com.cb.agent.core.llm.LlmClientProvider;
import com.cb.agent.infra.store.FileJobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.server.WebServer;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.boot.web.server.servlet.context.ServletWebServerInitializedEvent;
import org.springframework.context.ApplicationListener;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 服务的装配：监听在哪、谁能连，启动时说得对不对；任务和 skill 的目录按哪个目录算。
 *
 * <p>接口不核对调用方的身份，所以"别的机器能不能连进来"是部署的人必须知道的事。这里不真的在所有网卡上监听
 * （Windows 上那样做会弹出防火墙的询问），直接拿装配出来的那个监听器，给它一个"端口已经起来"的事件，看它写了什么。
 */
class ServerConfigTest {

    /** 这里的用例都用不到模型。 */
    private static final LlmClientProvider NO_MODEL = (model, baseUrl) -> {
        throw new AssertionError("这里用不到模型");
    };

    @TempDir
    Path store;

    @Test
    void 分得清是不是本机地址() {
        for (String local : new String[]{"127.0.0.1", "127.0.0.5", "localhost", "::1", " 127.0.0.1 "}) {
            assertTrue(ServerConfig.isLoopback(local), local);
        }
        // 空的表示所有网卡
        for (String open : new String[]{"", "  ", "0.0.0.0", "192.168.1.20", "10.10.10.5"}) {
            assertFalse(ServerConfig.isLoopback(open), "[" + open + "]");
        }
        assertFalse(ServerConfig.isLoopback(null));
    }

    @Test
    void 只在本机监听时写明只有本机能连() {
        String notice = notice("127.0.0.1", 8080);
        assertTrue(notice.startsWith("服务已启动：http://127.0.0.1:8080（只有本机能连）。"), notice);
        assertTrue(notice.contains("任务存在 " + store.toAbsolutePath().normalize()), notice);
    }

    @Test
    void 对别的机器开放时照常启动_并写明接口不核对身份() {
        // 以前这种配置没有令牌就拒绝启动；现在没有令牌这回事，照常启动，但要把话说明白
        for (String address : new String[]{"0.0.0.0", "", "192.168.1.20"}) {
            String notice = notice(address, 9000);
            String host = address.isEmpty() ? "0.0.0.0" : address;
            assertTrue(notice.startsWith("服务已启动：http://" + host + ":9000（别的机器可以连；接口不核对调用方的身份，"
                    + "谁能连过来由网络或网关来管）。"), notice);
        }
    }

    @Test
    void 配置里的相对路径按程序目录算_不按当前目录算() throws IOException {
        // 程序目录给的是一个临时目录，和测试的当前目录（项目目录）不是一处
        AppHome home = new AppHome(store);
        Path skills = Files.createDirectories(store.resolve("skills"));
        ServerConfig config = new ServerConfig();

        assertEquals(store.resolve("data").resolve("tasks"), config.jobStore(home, "data/tasks").root());
        assertTrue(Files.isDirectory(store.resolve("data/tasks")), "任务目录建在程序目录下面");
        assertEquals(skills, config.extractService(NO_MODEL, home, " skills ").skillsDir());

        // 写了绝对路径就用写的
        Path elsewhere = Files.createDirectories(store.resolve("elsewhere/my-skills"));
        assertEquals(elsewhere, config.extractService(NO_MODEL, home, elsewhere.toString()).skillsDir());
        assertEquals(store.resolve("elsewhere/tasks"),
                config.jobStore(home, store.resolve("elsewhere/tasks").toString()).root());
    }

    @Test
    void skill目录不存在时_说明找的是哪_是按哪个目录算的() {
        AppHome home = new AppHome(store);
        ServerConfig config = new ServerConfig();

        ConfigProblem relative = assertThrows(ConfigProblem.class, () -> config.extractService(NO_MODEL, home, "skills"));
        assertEquals("skill 目录不存在：" + store.resolve("skills") + "（配置 agent.skills.dir 写的是 skills，"
                + "相对路径按程序目录 " + store + " 算。把项目里的 skills 目录和 jar 放在一起，"
                + "或者用 agent.skills.dir 写明它在哪）", relative.getMessage());

        Path absolute = store.resolve("nowhere");
        ConfigProblem missing = assertThrows(ConfigProblem.class,
                () -> config.extractService(NO_MODEL, home, absolute.toString()));
        assertEquals("skill 目录不存在：" + absolute + "（配置 agent.skills.dir 写的是 " + absolute + "）",
                missing.getMessage());

        ConfigProblem blank = assertThrows(ConfigProblem.class, () -> config.extractService(NO_MODEL, home, " "));
        assertTrue(blank.getMessage().startsWith("agent.skills.dir 是空的"), blank.getMessage());
    }

    @Test
    void 程序目录配置错了时拒绝启动() {
        Path missing = store.resolve("no-such-home");
        ConfigProblem problem = assertThrows(ConfigProblem.class, () -> new ServerConfig().appHome(missing.toString()));
        assertEquals("agent.home 指向的目录不存在：" + missing, problem.getMessage());
        assertEquals(store, new ServerConfig().appHome(store.toString()).dir());
    }

    /** 按给的监听地址装配出启动提示，让它以为端口起来了，返回它写的那一行日志。 */
    private String notice(String address, int port) {
        ExtractService extraction = new ExtractService(NO_MODEL, Path.of("skills"));
        ApplicationListener<WebServerInitializedEvent> listener =
                new ServerConfig().startupNotice(extraction, new FileJobStore(store), address);

        Logger logger = (Logger) LoggerFactory.getLogger(ServerConfig.class);
        Level before = logger.getLevel();
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);
        logger.setLevel(Level.INFO);
        try {
            listener.onApplicationEvent(new ServletWebServerInitializedEvent(new StubServer(port),
                    new ServletWebServerApplicationContext()));
        } finally {
            logger.detachAppender(captured);
            logger.setLevel(before);
        }
        assertEquals(1, captured.list.size(), "启动提示应该正好是一行");
        return captured.list.get(0).getFormattedMessage();
    }

    /** 一个什么都不做、只报得出端口的 Web 容器。 */
    private record StubServer(int port) implements WebServer {

        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }

        @Override
        public int getPort() {
            return port;
        }
    }
}
