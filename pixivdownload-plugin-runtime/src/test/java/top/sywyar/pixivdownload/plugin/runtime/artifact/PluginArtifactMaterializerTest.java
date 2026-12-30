package top.sywyar.pixivdownload.plugin.runtime.artifact;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.sywyar.pixivdownload.plugin.runtime.install.model.PluginPackageInspection;
import top.sywyar.pixivdownload.plugin.runtime.install.model.PluginPackageFormat;
import top.sywyar.pixivdownload.plugin.runtime.install.model.PluginPackageLimits;
import top.sywyar.pixivdownload.plugin.runtime.install.verify.PluginPackageException;
import top.sywyar.pixivdownload.plugin.runtime.install.verify.PluginPackageFixtures;
import top.sywyar.pixivdownload.plugin.runtime.install.verify.PluginPackageIntegrity;
import top.sywyar.pixivdownload.plugin.runtime.install.verify.PluginPackageReader;
import top.sywyar.pixivdownload.plugin.runtime.install.verify.PluginPackageVerifier;
import top.sywyar.pixivdownload.plugin.runtime.lifecycle.PluginRuntimeOperationException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("生产插件 artifact 从冻结 snapshot 物化")
class PluginArtifactMaterializerTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("原路径在冻结后被替换时私有依赖目录仍只来自冻结字节")
    void materializesPrivateLibraryJarOnlyFromFrozenSnapshot() throws IOException {
        Path plugins = tempDir.resolve("plugins");
        Files.createDirectory(plugins);
        Path artifact = plugins.resolve("probe.jar");
        byte[] privateLibrary = PluginPackageFixtures.zipBytes(
                Map.of("private/Marker.txt", "first".getBytes(StandardCharsets.UTF_8)));
        Files.write(artifact, PluginPackageFixtures.pluginJarBytes(
                "probe", "1.0.0", "1.0", "com.example.Probe",
                Map.of("lib/private-lib.jar", privateLibrary)));
        PluginRuntimeLayout layout = new PluginRuntimeLayout(plugins);
        PluginArtifactSnapshot snapshot = PluginArtifactSnapshot.create(
                layout, artifact, PluginPackageLimits.DEFAULT_MAX_ARCHIVE_BYTES);
        Path workspace = snapshot.snapshotArtifact().getParent();
        PluginPackageInspection inspection = PluginPackageReader.inspect(
                snapshot.snapshotArtifact(), PluginPackageLimits.defaults());
        String verifiedSha256 = PluginPackageIntegrity.sha256Hex(snapshot.snapshotArtifact());
        Files.write(artifact, PluginPackageFixtures.pluginJarBytes(
                "replaced", "9.9.9", "1.0", "com.example.Replaced"));

        PluginArtifactMaterializer.MaterializedPluginArtifact materialized =
                new PluginArtifactMaterializer(layout).materialize(snapshot, inspection, verifiedSha256);

        assertThat(materialized.originalArtifactPath()).isEqualTo(artifact.toAbsolutePath().normalize());
        assertThat(materialized.materialized()).isTrue();
        assertThat(materialized.pf4jLoadPath().getParent()).isEqualTo(workspace);
        assertThat(Files.readString(materialized.pf4jLoadPath().resolve("plugin.properties"),
                StandardCharsets.UTF_8)).contains("plugin.id=probe").doesNotContain("plugin.id=replaced");
        assertThat(materialized.pf4jLoadPath().resolve("lib/private-lib.jar"))
                .hasBinaryContent(privateLibrary);

        snapshot.close();
        assertThat(workspace).doesNotExist();
    }

    @Test
    @DisplayName("无需展开的裸 JAR 仍拒绝验签后被改写的冻结字节")
    void rejectsThinSnapshotMutation() throws IOException {
        Path plugins = Files.createDirectory(tempDir.resolve("thin-plugins"));
        Path artifact = PluginPackageFixtures.bareJar(plugins.resolve("probe.jar"),
                "probe", "1.0.0", "1.0", "com.example.Probe");
        var layout = new PluginRuntimeLayout(plugins);
        try (var snapshot = PluginArtifactSnapshot.create(layout, artifact, PluginPackageLimits.DEFAULT_MAX_ARCHIVE_BYTES)) {
            var inspection = PluginPackageReader.inspect(snapshot.snapshotArtifact());
            String verified = PluginPackageIntegrity.sha256Hex(snapshot.snapshotArtifact());
            Files.write(snapshot.snapshotArtifact(), new byte[]{1, 2, 3});
            assertThatThrownBy(() -> new PluginArtifactMaterializer(layout).materialize(snapshot, inspection, verified))
                    .isInstanceOf(PluginRuntimeOperationException.class)
                    .rootCause().isInstanceOf(IOException.class).hasMessageContaining("snapshot changed");
        }
    }

    @Test
    @DisplayName("物化器复用归档唯一名称规则并拒绝重复 entry")
    void rejectsDuplicateEntriesDuringMaterialization() throws IOException {
        Path plugins = tempDir.resolve("duplicate-plugins");
        Files.createDirectory(plugins);
        Path reference = PluginPackageFixtures.bareJar(tempDir.resolve("reference.jar"),
                "probe", "1.0.0", "1.0", "com.example.Probe");
        PluginPackageInspection referenceInspection = PluginPackageReader.inspect(reference);
        Path artifact = plugins.resolve("probe.jar");
        PluginPackageFixtures.writeDuplicateEntryZip(artifact, "plugin.properties",
                "plugin.id=first\n".getBytes(StandardCharsets.UTF_8),
                "plugin.id=second\n".getBytes(StandardCharsets.UTF_8));
        PluginRuntimeLayout layout = new PluginRuntimeLayout(plugins);
        PluginArtifactSnapshot snapshot = PluginArtifactSnapshot.create(
                layout, artifact, PluginPackageLimits.DEFAULT_MAX_ARCHIVE_BYTES);
        PluginPackageInspection inspection = new PluginPackageInspection(
                PluginPackageFormat.SINGLE_JAR, referenceInspection.descriptor(), null, true);

        try {
            assertThatThrownBy(() -> new PluginArtifactMaterializer(layout).materialize(
                    snapshot, inspection, PluginPackageIntegrity.sha256Hex(snapshot.snapshotArtifact())))
                    .isInstanceOfSatisfying(PluginPackageException.class,
                            failure -> assertThat(failure.reason())
                                    .isEqualTo(PluginPackageException.Reason.UNSAFE));
        } finally {
            snapshot.close();
        }
    }

    @Test
    @DisplayName("PF4J 准入前拒绝物化树中新增的文件")
    void rejectsMaterializedTreeMutationBeforePf4jAdmission() throws IOException {
        Path plugins = tempDir.resolve("manifest-plugins");
        Files.createDirectory(plugins);
        Path artifact = plugins.resolve("probe.jar");
        Files.write(artifact, PluginPackageFixtures.pluginJarBytes(
                "probe", "1.0.0", "1.0", "com.example.Probe",
                Map.of("lib/private-lib.jar", PluginPackageFixtures.zipBytes(
                        Map.of("private/Marker.txt", "first".getBytes(StandardCharsets.UTF_8))))));
        PluginRuntimeLayout layout = new PluginRuntimeLayout(plugins);
        PluginArtifactSnapshot snapshot = PluginArtifactSnapshot.create(
                layout, artifact, PluginPackageLimits.DEFAULT_MAX_ARCHIVE_BYTES);
        Path workspace = snapshot.snapshotArtifact().getParent();
        try {
            PluginPackageInspection inspection = PluginPackageReader.inspect(
                    snapshot.snapshotArtifact(), PluginPackageLimits.defaults());
            PluginArtifactMaterializer.MaterializedPluginArtifact materialized =
                    new PluginArtifactMaterializer(layout).materialize(snapshot, inspection,
                            PluginPackageIntegrity.sha256Hex(snapshot.snapshotArtifact()));
            snapshot.verifyLoadPath(materialized.pf4jLoadPath());

            PluginRuntimeFileSecurity.secureWritableDirectory(
                    materialized.pf4jLoadPath(), PluginRuntimeFileSecurity.owner(workspace));
            Files.writeString(materialized.pf4jLoadPath().resolve("injected.class"),
                    "unverified", StandardCharsets.UTF_8);

            assertThatThrownBy(() -> snapshot.verifyLoadPath(materialized.pf4jLoadPath()))
                    .isInstanceOf(PluginRuntimeOperationException.class)
                    .hasMessageContaining("load tree changed");
        } finally {
            snapshot.close();
        }
    }

    @Test
    @DisplayName("包条目预算内的隐式目录仍受实际物化路径预算约束")
    void rejectsImplicitDirectoriesBeyondWorkspaceEntryBudget() throws IOException {
        Path plugins = Files.createDirectory(tempDir.resolve("entry-budget-plugins"));
        Path artifact = plugins.resolve("probe.zip");
        int fileEntryCount = 1_000;
        int directoriesPerFile = 25;
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put(PluginPackageFixtures.PLUGIN_PROPERTIES, PluginPackageFixtures.bytes(
                PluginPackageFixtures.pluginProperties(
                        "probe", "1.0.0", "1.0", "com.example.Probe")));
        entries.put("classes/", new byte[0]);
        // 使用真实归档和默认预算，超限判断必须先于写入。
        for (int index = 0; index < fileEntryCount; index++) {
            entries.put("classes/group-" + index + "/" + "d/".repeat(directoriesPerFile - 1) + "Marker.class",
                    new byte[]{1});
        }
        PluginPackageFixtures.writeZip(artifact, entries);
        PluginPackageLimits limits = PluginPackageLimits.defaults();
        PluginPackageVerifier.VerificationUsage usage =
                PluginPackageVerifier.verifyAndMeasure(artifact, limits);
        PluginPackageInspection inspection = PluginPackageReader.inspect(artifact, limits);
        PluginRuntimeLayout layout = new PluginRuntimeLayout(plugins);
        PluginArtifactSnapshot snapshot = PluginArtifactSnapshot.create(
                layout, artifact, limits.maxArchiveBytes());
        Path workspace = snapshot.snapshotArtifact().getParent();
        Path loadPath = workspace.resolve("load");

        try {
            assertThat(usage.entryCount()).isEqualTo(fileEntryCount + 2).isLessThan(limits.maxEntries());
            assertThatThrownBy(() -> new PluginArtifactMaterializer(layout).materialize(
                    snapshot, inspection, PluginPackageIntegrity.sha256Hex(snapshot.snapshotArtifact())))
                    .isInstanceOf(PluginRuntimeOperationException.class)
                    .hasRootCauseMessage("plugin artifact load tree exceeds the supported entry count");
            assertThat((long) usage.entryCount() + (long) fileEntryCount * directoriesPerFile + 1L)
                    .isGreaterThan(PluginArtifactSnapshot.MAX_WORKSPACE_ENTRIES);
            assertThat(loadPath).isEmptyDirectory();
        } finally {
            snapshot.close();
        }
        assertThat(workspace).doesNotExist();
        assertThat(artifact).isRegularFile();
    }

    @Test
    @DisplayName("共享父目录只计算一次，加载根也占预算，恰好到上限时允许物化计划")
    void countsSharedParentsAtTheActualLoadTreeLimit() throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("classes/", new byte[0]);
        int remaining = PluginArtifactSnapshot.MAX_WORKSPACE_ENTRIES - 2;
        int group = 0;
        while (remaining > 0) {
            int depth = Math.min(remaining, 25);
            entries.put("classes/group-" + group++ + "/d".repeat(depth - 1), new byte[0]);
            remaining -= depth;
        }
        Path archive = tempDir.resolve("boundary.zip");
        PluginPackageFixtures.writeZip(archive, entries);
        try (var zip = new ZipFile(archive.toFile())) {
            PluginArtifactMaterializer.checkLoadTreeBudget(zip, tempDir, true);
            // JAR 的内容还会置于 classes 下，恰好多出一级。
            assertThatThrownBy(() -> PluginArtifactMaterializer.checkLoadTreeBudget(zip, tempDir, false))
                    .isInstanceOf(IOException.class)
                    .hasMessage("plugin artifact load tree exceeds the supported entry count");
        }
        // 用真实 ZIP 文件系统单独覆盖封存阶段的遍历，包含没有单独创建条目的父目录。
        try (var tree = FileSystems.newFileSystem(archive)) {
            assertThat(PluginArtifactSnapshot.collectLoadTreePaths(tree.getPath("/")))
                    .hasSize(PluginArtifactSnapshot.MAX_WORKSPACE_ENTRIES);
        }
        entries.put("classes/overflow", new byte[0]);
        PluginPackageFixtures.writeZip(archive, entries);
        try (var zip = new ZipFile(archive.toFile())) {
            assertThatThrownBy(() -> PluginArtifactMaterializer.checkLoadTreeBudget(zip, tempDir, true))
                    .isInstanceOf(IOException.class)
                    .hasMessage("plugin artifact load tree exceeds the supported entry count");
        }
        try (var tree = FileSystems.newFileSystem(archive)) {
            assertThatThrownBy(() -> PluginArtifactSnapshot.collectLoadTreePaths(tree.getPath("/")))
                    .isInstanceOf(IOException.class)
                    .hasMessage("plugin artifact load tree exceeds the supported entry count");
        }
    }
}
