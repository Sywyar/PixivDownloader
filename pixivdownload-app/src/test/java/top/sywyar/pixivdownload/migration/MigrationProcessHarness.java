package top.sywyar.pixivdownload.migration;

import acceptance.AcceptanceProcess;
import acceptance.ProcessClasspath;
import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.VMOption;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

/** 隔离进程复用当前编译插件；不读取开发工作树中的运行数据。 */
public final class MigrationProcessHarness {
    private static final int INITIAL_HEAP_MIB = 128;

    private MigrationProcessHarness() {}

    public static int run(Path directory, Class<?> entry, String label, String... arguments) throws Exception {
        String bootJar = System.getProperty("database.migration.test.boot-jar", "");
        // surefire:test may resolve the database plugin from the local Maven repository after install.
        Path testClasses = Path.of(MigrationProcessHarness.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path development = directory.resolve("development");
        if (!Files.exists(development)) {
            Path repository = testClasses.getParent().getParent().getParent();
            for (String module : List.of("pixivdownload-plugin-database-sqlite", "pixivdownload-plugin-database-postgresql",
                    "pixivdownload-plugin-pixiv-batch-downloader-import")) {
                Path compiled = repository.resolve(module).resolve("target/classes");
                Path destination = development.resolve(module).resolve("target/classes");
                if (bootJar.isBlank()) {
                    assertThat(compiled.resolve("plugin.properties")).as("Current compiled plugin required: %s", module).exists();
                    copyClasses(compiled, destination);
                } else {
                    try (var jars = Files.list(compiled.getParent())) {
                        var candidates = jars.filter(path -> path.getFileName().toString().matches(
                                java.util.regex.Pattern.quote(module) + "-[0-9].*\\.jar"))
                                .filter(path -> !path.getFileName().toString().matches(".*-(sources|javadoc|tests)\\.jar")).toList();
                        assertThat(candidates).as("Current processed plugin required: %s", module).hasSize(1);
                        try (var archive = java.nio.file.FileSystems.newFileSystem(candidates.get(0))) {
                            assertThat(archive.getPath("/META-INF/pixivdownload-proguard.properties")).exists();
                            copyClasses(archive.getPath("/"), destination);
                        }
                    }
                }
            }
        }
        Path fixtureClasses = development.resolve("neutral-fixture/target/classes");
        if (!Files.exists(fixtureClasses)) {
            Path packageDirectory = Files.createDirectories(fixtureClasses.resolve("migrationfixture"));
            try (var files = Files.newDirectoryStream(testClasses.resolve("migrationfixture"), "NeutralMigrationPlugin*.class")) {
                for (Path file : files) Files.copy(file, packageDirectory.resolve(file.getFileName()));
            }
            Files.writeString(fixtureClasses.resolve("plugin.properties"), """
                    plugin.id=neutral-migration
                    plugin.version=1.0.0
                    plugin.class=migrationfixture.NeutralMigrationPlugin
                    plugin.provider=Fixture
                    plugin.description=Native row file migration fixture
                    pixiv.display-namespace=neutral-migration
                    pixiv.display-name-key=fixture.name
                    pixiv.description-key=fixture.summary
                    pixiv.icon-key=database
                    pixiv.color-token=blue
                    pixiv.kind=feature
                    pixiv.lifecycle-policy=process-restart
                    pixiv.execution-mode=host-process-full-trust
                    """, StandardCharsets.UTF_8);
        }
        String temp = Files.createTempDirectory(directory, "jvm-").toAbsolutePath().toString();
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.io.tmpdir=" + temp, "-Dfile.encoding=UTF-8", "-Duser.language=en", "-Dpixivdownload.plugin-dev.enabled=true",
                "-Dpixivdownload.plugin-dev.root=" + development));
        for (String root : List.of("config", "state", "data", "instance", "plugins")) {
            command.add("-Dpixivdownload." + root + "-dir=" + directory.resolve(root));
        }
        if (bootJar.isBlank()) {
            if (reduceInitialHeap()) command.add("-XX:InitialHeapSize=" + INITIAL_HEAP_MIB + "m");
            command.addAll(List.of("-cp", ProcessClasspath.current(), entry.getName()));
        } else {
            assertThat(Path.of(bootJar)).isRegularFile();
            String entryPath = entry.getName().replace('.', '/');
            if (Files.isRegularFile(testClasses.resolve(entryPath + ".class"))) {
                // 只增加测试入口，避免 classes 目录遮蔽发行 JAR 中的生产实现。
                Path loader = directory.resolve("test-entry");
                Path entryDirectory = Path.of(entryPath).getParent();
                Path destination = Files.createDirectories(loader.resolve(entryDirectory));
                try (var entries = Files.newDirectoryStream(testClasses.resolve(entryDirectory), entry.getSimpleName() + "*.class")) {
                    for (Path file : entries) Files.copy(file, destination.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                }
                command.add("-Dloader.path=" + loader);
            }
            command.addAll(List.of("-Dloader.main=" + entry.getName(), "-cp", bootJar,
                    "org.springframework.boot.loader.launch.PropertiesLauncher"));
        }
        command.addAll(List.of(arguments));
        var builder = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(directory.resolve(label + ".log").toFile());
        for (String key : List.of("TMP", "TEMP", "TMPDIR")) builder.environment().put(key, temp);
        try (var child = AcceptanceProcess.start("CLI " + label + " (" + entry.getSimpleName() + ")", builder)) {
            int exit = child.awaitExit(60);
            top.sywyar.pixivdownload.testsupport.TestDirectoryCleanup.awaitLogRelease(
                    child.process().toHandle(), directory.resolve(label + ".log"));
            return exit;
        }
    }

    // 短命迁移进程只减少 Windows 上过大的初始提交，保留显式参数和堆上下限。
    private static boolean reduceInitialHeap() {
        if (!System.getProperty("os.name").startsWith("Windows")) return false;
        try {
            var vm = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
            if (vm == null) return false;
            var heap = vm.getVMOption("InitialHeapSize");
            return heap.getOrigin() == VMOption.Origin.ERGONOMIC
                    && Long.parseLong(heap.getValue()) > INITIAL_HEAP_MIB * 1024L * 1024;
        } catch (IllegalArgumentException unsupported) {
            return false;
        }
    }

    private static void copyClasses(Path source, Path destination) throws Exception {
        try (var entries = Files.walk(source)) {
            for (Path entry : entries.toList()) {
                Path copy = destination.resolve(source.relativize(entry).toString()).normalize();
                assertThat(copy.startsWith(destination)).isTrue();
                if (Files.isDirectory(entry)) Files.createDirectories(copy);
                else Files.copy(entry, copy);
            }
        }
    }
}
