package acceptance;

import top.sywyar.pixivdownload.testsupport.TestDirectoryCleanup;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

@Tag("process")
class AcceptanceProcessTest {
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    @Test
    @DisplayName("命令失败保留阶段和退出码，不泄露传入参数")
    void reportsExitCode() {
        var command = new ProcessBuilder("node", "-e", "process.exit(17)", "private-argument");
        assertThatThrownBy(() -> AcceptanceProcess.run("probe", command, 10))
                .isInstanceOf(AssertionError.class).hasMessageContaining("probe pid=")
                .hasMessageContaining("status 17").hasMessageNotContaining("private-argument");
    }

    @Test
    @DisplayName("进程快照混入当前 JVM 和兄弟进程时只回收本次启动的进程")
    void rejectsUnrelatedProcessesInSnapshot() throws Exception {
        var command = new ProcessBuilder("node", "-e", "setTimeout(() => {}, 30000)");
        var owned = command.start();
        try {
            var sibling = command.start();
            try {
                var snapshot = mock(Process.class, delegatesTo(owned));
                doReturn(Stream.of(sibling.toHandle(), ProcessHandle.current())).when(snapshot).descendants();
                if (WINDOWS) {
                    // 模拟旧 PID 对应的遗留子进程，以及快照中在父进程退出后才创建的进程。
                    var root = mock(ProcessHandle.class, delegatesTo(owned.toHandle()));
                    doReturn(root).when(snapshot).toHandle();
                    doReturn(Stream.of(sibling.toHandle(), orphan(sibling, Instant.EPOCH), orphan(sibling, Instant.MAX)))
                            .when(root).children();
                }
                new AcceptanceProcess("ownership", snapshot).close();
                assertThat(owned.isAlive()).isFalse();
                assertThat(sibling.isAlive()).isTrue();
            } finally {
                sibling.destroyForcibly().waitFor();
            }
        } finally {
            owned.destroyForcibly().waitFor();
        }
    }

    private static ProcessHandle orphan(Process sibling, Instant started) {
        var orphan = mock(ProcessHandle.class, delegatesTo(sibling.toHandle()));
        var info = mock(ProcessHandle.Info.class);
        doReturn(Optional.of(started)).when(info).startInstant();
        doReturn(info).when(orphan).info();
        doReturn(Optional.empty()).when(orphan).parent();
        return orphan;
    }

    static final class Parent {
        public static void main(String[] args) throws Exception {
            spawn("ready");
            System.in.read();
            if (WINDOWS) spawn("late");
            System.exit(17);
        }

        private static void spawn(String signal) throws IOException {
            var child = new ProcessBuilder("node", "-e", "setTimeout(() => {}, 30000)")
                    .directory(Path.of(System.getProperty("java.home")).toFile()).start();
            Files.writeString(Path.of("pid"), Long.toString(child.pid()));
            Files.move(Path.of("pid"), Path.of(signal));
        }
    }

    @Test
    @DisplayName("父进程提前退出后回收已观察后代，Windows 也回收最后一次观察后创建的子进程")
    void cleansUpAfterParentExit(@TempDir Path root) throws Exception {
        var parent = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", Path.of(Parent.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(),
                Parent.class.getName()).directory(root.toFile()).start();
        var children = new ArrayList<ProcessHandle>();
        try {
            try (var probe = new AcceptanceProcess("early exit", parent)) {
                probe.awaitSignal(root.resolve("ready"));
                children.add(readChild(root.resolve("ready")));
                parent.getOutputStream().write(1);
                parent.getOutputStream().flush();
                // 直接等待，确保创建第二个子进程到父进程退出之间没有任何采样。
                assertThat(parent.waitFor(10, TimeUnit.SECONDS)).isTrue();
                assertThat(parent.exitValue()).isEqualTo(17);
                if (WINDOWS) children.add(readChild(root.resolve("late")));
                assertThat(children).allMatch(ProcessHandle::isAlive);
            }
            assertThat(children).noneMatch(ProcessHandle::isAlive);
            assertThatThrownBy(() -> parent.getInputStream().read()).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> parent.getErrorStream().read()).isInstanceOf(IOException.class);
        } finally {
            for (var child : children) if (child.isAlive()) {
                child.destroyForcibly();
                child.onExit().get(10, TimeUnit.SECONDS);
            }
        }
    }

    private static ProcessHandle readChild(Path file) throws IOException {
        return ProcessHandle.of(Long.parseLong(Files.readString(file))).orElseThrow();
    }

    @Test
    @DisplayName("超时不能当成预期失败，释放父子进程及继承的日志句柄")
    void closesTreeAfterTimeout(@TempDir Path root) throws Exception {
        var script = """
                const {spawn} = require('node:child_process');
                const child = `
                    const fs = require('node:fs');
                    fs.writeFileSync('pid', String(process.pid));
                    fs.renameSync('pid', 'ready');
                    setTimeout(() => {}, 30000);
                `;
                spawn(process.execPath, ['-e', child], {stdio: 'inherit'});
                setTimeout(() => {}, 30000);
                """;
        Files.writeString(root.resolve("parent.cjs"), script);
        var command = new ProcessBuilder("node", "parent.cjs").directory(root.toFile())
                .redirectErrorStream(true).redirectOutput(root.resolve("child.log").toFile());
        ProcessHandle descendant;
        var child = new AcceptanceProcess("timeout", command.start());
        try (child) {
            child.awaitSignal(root.resolve("ready"));
            descendant = readChild(root.resolve("ready"));
            assertThat(descendant.isAlive()).isTrue();
            assertThatThrownBy(() -> child.awaitExit(0)).isInstanceOf(AssertionError.class)
                    .hasMessageContaining("timed out");
        }
        assertThat(descendant.isAlive()).isFalse();
        var log = root.resolve("child.log");
        var owner = child.process().toHandle();
        TestDirectoryCleanup.awaitLogRelease(owner, log);
        if (WINDOWS) {
            try (var held = Files.newByteChannel(log, java.nio.file.StandardOpenOption.WRITE,
                    com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
                assertThatThrownBy(() -> TestDirectoryCleanup.awaitLogRelease(owner, log))
                        .isInstanceOf(java.nio.file.FileSystemException.class);
                assertThat(log).isRegularFile();
            }
        }
        Files.delete(log);
    }
}
