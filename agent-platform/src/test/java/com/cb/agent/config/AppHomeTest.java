package com.cb.agent.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 程序目录定在哪。配置里的相对路径（任务存在哪、skill 在哪）都按它算，所以它定错了，文件就会落到项目外面去。
 *
 * <p>要守住的是这一条：在 IDE 里直接运行（当前目录是仓库的根目录）和用 {@code java -jar} 运行，
 * 程序目录都是项目目录，和当前目录无关。
 */
class AppHomeTest {

    @TempDir
    Path tmp;

    @Test
    void 在IDE里直接运行时_类在target的classes下_程序目录是项目目录() throws IOException {
        Path project = project();
        Path classes = Files.createDirectories(project.resolve("target/classes"));

        // 当前目录给的是仓库的根目录（IDE 默认这样），不是项目目录：不能按它算
        assertEquals(project, AppHome.fromSource(classes.toFile(), tmp));
    }

    @Test
    void 运行构建出来的jar时_程序目录也是项目目录_和在哪执行命令无关() throws IOException {
        Path project = project();
        Path jar = Files.createFile(Files.createDirectories(project.resolve("target"))
                .resolve("agent-platform-0.1.0-SNAPSHOT.jar"));

        assertEquals(project, AppHome.fromSource(jar.toFile(), tmp));
        assertEquals(project, AppHome.fromSource(jar.toFile(), project));
        assertEquals(project, AppHome.fromSource(jar.toFile(), project.resolve("target")));
    }

    @Test
    void jar拿到别处运行时_程序目录是jar所在的目录() throws IOException {
        Path deploy = Files.createDirectories(tmp.resolve("opt/agent"));
        Path jar = Files.createFile(deploy.resolve("agent-platform.jar"));
        assertEquals(deploy, AppHome.fromSource(jar.toFile(), tmp));

        // 目录正好叫 target、旁边却没有 pom.xml 的，不是构建输出
        Path target = Files.createDirectories(tmp.resolve("srv/target"));
        Path other = Files.createFile(target.resolve("app.jar"));
        assertEquals(target, AppHome.fromSource(other.toFile(), tmp));
    }

    @Test
    void 看不出程序在哪时用当前目录() {
        assertEquals(tmp, AppHome.fromSource(null, tmp));
    }

    @Test
    void 配置里写了就用写的_目录不存在时报错() {
        assertEquals(tmp, AppHome.locate(" " + tmp + " ").dir());

        Path missing = tmp.resolve("nowhere");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> AppHome.locate(missing.toString()));
        assertEquals("agent.home 指向的目录不存在：" + missing, e.getMessage());
    }

    @Test
    void 没配置时_测试里的程序目录就是项目目录() {
        // 测试的当前目录是项目目录。任务和 skill 默认都落在它下面
        AppHome home = AppHome.locate("");

        assertEquals(Path.of("").toAbsolutePath().normalize(), home.dir());
        assertTrue(Files.isRegularFile(home.dir().resolve("pom.xml")), "项目目录里应该有 pom.xml：" + home.dir());
        assertTrue(Files.isDirectory(home.resolve("skills")), "项目自带的 skill 在项目目录下：" + home.resolve("skills"));
    }

    @Test
    void 相对路径按程序目录算_绝对路径原样用() {
        AppHome home = new AppHome(tmp.resolve("x/../home"));

        assertEquals(tmp.resolve("home"), home.dir(), "程序目录存下来的是整理过的绝对路径");
        assertEquals(tmp.resolve("home").resolve("data").resolve("tasks"), home.resolve("data/tasks"));
        assertEquals(tmp.resolve("home").resolve("skills"), home.resolve(" skills "));
        Path elsewhere = tmp.resolve("elsewhere");
        assertEquals(elsewhere, home.resolve(elsewhere.toString()));
    }

    /** 建一个 Maven 项目的样子：一个目录，里面有 pom.xml。 */
    private Path project() throws IOException {
        Path project = Files.createDirectories(tmp.resolve("repo/agent-platform"));
        Files.createFile(project.resolve("pom.xml"));
        return project;
    }
}
