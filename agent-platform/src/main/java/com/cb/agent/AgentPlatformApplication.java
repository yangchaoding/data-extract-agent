package com.cb.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 应用入口。启动之后是一个 HTTP 服务，一直运行到被停掉；所有功能都通过 REST 接口提供（见 {@code api.http}）。
 *
 * <p>启动不需要参数：在 IDE 里直接运行这个类，或者 {@code java -jar agent-platform-版本号.jar}。
 * 端口、任务存在哪、模型接口等在 application.yml 里配置，也可以用环境变量或者 {@code --配置项=值} 临时改。
 *
 * <p>整个平台是一个 Spring Boot 应用，按包分层：
 * <pre>
 *   api  →  app  →  core、capability  ←  infra
 * </pre>
 * <ul>
 *   <li>{@code api}：接入层。REST 接口在这里，只负责接收请求和回出结果。</li>
 *   <li>{@code app}：应用层。一个用例一个服务，负责编排。</li>
 *   <li>{@code core}：通用 agent 的核心接口（模型、工具、skill、出处）。不依赖 Spring，不依赖其他包。</li>
 *   <li>{@code capability}：能力。每个能力一个包（文档读取、抽取、问答、报告），不依赖 Spring。</li>
 *   <li>{@code infra}：基础设施。实现 core 和 capability 里定义的接口（模型客户端、存储等）。</li>
 * </ul>
 * 依赖方向由 {@code LayerRulesTest} 在测试里检查。
 */
@SpringBootApplication
public class AgentPlatformApplication {

    public static void main(String[] args) {
        // 启动失败时 Spring Boot 会打印原因（配置写错了的见 ConfigProblemAnalyzer），进程以非 0 的退出码结束
        SpringApplication.run(AgentPlatformApplication.class, args);
    }
}
