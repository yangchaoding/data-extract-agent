package com.cb.agent.config;

import org.springframework.boot.system.ApplicationHome;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 程序目录：配置里写的相对路径（任务存在哪、skill 在哪）都按它算，不按启动时的当前目录算。
 *
 * <p>为什么不用当前目录：同一个程序，在 IDE 里直接运行时当前目录一般是仓库的根目录，用 {@code java -jar}
 * 时是执行命令的那个目录。按当前目录算的话，两种启动方式用的不是同一处，任务还会存到项目外面去。
 * 按程序自己所在的位置算，从哪启动都一样，项目用到的文件都留在项目目录里。
 *
 * <p>程序目录这样定：
 * <ol>
 *   <li>配置了 {@code agent.home}（环境变量 {@code AGENT_HOME}）就用它；</li>
 *   <li>从构建输出运行时（IDE 里直接运行，类在 {@code 项目/target/classes} 下；或者
 *       {@code java -jar target/xxx.jar}），是项目目录，也就是 {@code pom.xml} 所在的那个目录；</li>
 *   <li>jar 被拿到别处运行时（部署），是 jar 所在的目录；</li>
 *   <li>看不出程序在哪时（测试里），是当前目录。</li>
 * </ol>
 *
 * @param dir 程序目录，绝对路径
 */
public record AppHome(Path dir) {

    /** Maven 放构建输出的目录名。 */
    private static final String BUILD_DIR = "target";

    public AppHome {
        dir = dir.toAbsolutePath().normalize();
    }

    /**
     * 定下程序目录。
     *
     * @param configured 配置里写的 {@code agent.home}；null 或者空的表示没写，按程序所在的位置定
     * @throws IllegalArgumentException 配置里写了，但那个目录不存在
     */
    public static AppHome locate(String configured) {
        Path workingDir = Path.of("");
        if (configured != null && !configured.isBlank()) {
            // 自己写的相对路径按当前目录算：这是在命令行里写路径时通常的意思
            Path dir = workingDir.toAbsolutePath().resolve(configured.strip()).normalize();
            if (!Files.isDirectory(dir)) {
                throw new IllegalArgumentException("agent.home 指向的目录不存在：" + dir);
            }
            return new AppHome(dir);
        }
        // ApplicationHome 认得各种运行方式：打包后的 jar（包括 Spring Boot 把类放在 jar 里面一层的那种）、
        // 直接运行的类目录；在测试里运行时它给不出位置，返回 null
        return new AppHome(fromSource(new ApplicationHome(AppHome.class).getSource(), workingDir));
    }

    /**
     * 按程序所在的位置定程序目录。
     *
     * @param source     程序的位置：jar 文件，或者放着类的目录；看不出来时为 null
     * @param workingDir 当前目录，看不出程序在哪时用它
     */
    static Path fromSource(File source, Path workingDir) {
        if (source == null) {
            return workingDir.toAbsolutePath().normalize();
        }
        Path location = source.toPath().toAbsolutePath().normalize();
        Path dir = Files.isRegularFile(location) ? location.getParent() : location;
        // 从构建输出运行：jar 就在 target 下，类在 target/classes 下。往上找到 target，它旁边有 pom.xml 的就是项目目录
        for (Path build : new Path[]{dir, dir.getParent()}) {
            if (build != null && build.getFileName() != null && build.getFileName().toString().equals(BUILD_DIR)
                    && Files.isRegularFile(build.resolveSibling("pom.xml"))) {
                return build.getParent();
            }
        }
        return dir;
    }

    /**
     * 把配置里写的一个路径算成绝对路径：相对路径按程序目录算，绝对路径原样用。
     *
     * @param path 配置里写的路径，不能是空的
     */
    public Path resolve(String path) {
        return dir.resolve(path.strip()).normalize();
    }
}
