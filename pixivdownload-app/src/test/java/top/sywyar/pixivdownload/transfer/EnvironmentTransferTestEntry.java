package top.sywyar.pixivdownload.transfer;

import org.assertj.core.api.AbstractIntegerAssert;
import top.sywyar.pixivdownload.plugin.api.gui.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/** 真正退出准备进程，再由持有实例锁的新进程执行导入。 */
public final class EnvironmentTransferTestEntry {
    public static void main(String[] args) throws Exception {
        top.sywyar.pixivdownload.common.Utf8ConsoleStreams.install();
        try (var instance = top.sywyar.pixivdownload.gui.SingleInstanceManager.acquire()) {
            if (instance == null) throw new IllegalStateException("INSTANCE_BUSY");
            if (args[0].equals("run")) EnvironmentTransferService.runPending();
            else prepare(args[0], Path.of(args[1]));
        }
        System.out.println("Transfer verified " + args[0] + " pid=" + ProcessHandle.current().pid());
    }

    private static void prepare(String action, Path archive) throws Exception {
        var transfer = new EnvironmentTransferService(DatabaseTransferTestEntry.configurationHost(),
                List::of, () -> !action.equals("restart-fails"));
        var preview = transfer.previewConfiguration(archive, null);
        if (action.equals("preview")) {
            assertThat(preview.changes()).containsExactly(new DesktopEnvironmentTransfer.Change(
                    new DesktopEnvironmentTransfer.FieldKey("host", "server.port"), false, false, "7001", "8123"));
            return;
        }
        transfer.importConfiguration(preview.token(),
                action.equals("invalid-selection") ? Set.of(new DesktopEnvironmentTransfer.FieldKey("host", "unknown"))
                        : preview.changes().stream().map(DesktopEnvironmentTransfer.Change::field).collect(java.util.stream.Collectors.toSet()),
                Map.of(), null, false, Set.of(), Map.of());
    }

    public static ProcessBuilder command(Path root, Class<?> entry, String... arguments) throws java.io.IOException {
        var temp = Files.createTempDirectory(root, "jvm-").toString();
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dfile.encoding=UTF-8", "-Djava.io.tmpdir=" + temp));
        if (entry == EnvironmentExportTestEntry.class) command.add("-Dpixivdownload.plugin-dev.enabled=false");
        for (String name : List.of("config", "state", "data", "instance", "plugins"))
            command.add("-Dpixivdownload." + name + "-dir=" + root.resolve(name));
        command.addAll(List.of("-cp", acceptance.ProcessClasspath.current(), entry.getName()));
        command.addAll(List.of(arguments));
        var builder = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true);
        for (String key : List.of("TMP", "TEMP", "TMPDIR")) builder.environment().put(key, temp);
        return builder;
    }

    static AbstractIntegerAssert<?> assertExit(Path root, String label, Class<?> entry, String... arguments) throws Exception {
        Path log = root.resolve(label + ".log");
        var builder = command(root, entry, arguments).redirectOutput(log.toFile());
        try (var child = acceptance.AcceptanceProcess.start(entry.getSimpleName() + " " + label, builder)) {
            int exit = child.awaitExit(60);
            top.sywyar.pixivdownload.testsupport.TestDirectoryCleanup.awaitLogRelease(child.process().toHandle(), log);
            String output = Files.readString(log, StandardCharsets.UTF_8);
            if (exit == 0) assertThat(output.lines()).contains("Transfer verified " + label + " pid=" + child.process().pid());
            return assertThat(exit).as("%s%n%s", label, output);
        }
    }
}
