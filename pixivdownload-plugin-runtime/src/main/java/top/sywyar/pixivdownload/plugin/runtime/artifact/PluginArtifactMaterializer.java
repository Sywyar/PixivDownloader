package top.sywyar.pixivdownload.plugin.runtime.artifact;

import top.sywyar.pixivdownload.plugin.runtime.install.model.PluginPackageFormat;
import top.sywyar.pixivdownload.plugin.runtime.install.model.PluginPackageInspection;
import top.sywyar.pixivdownload.plugin.runtime.install.verify.PluginPackageIntegrity;
import top.sywyar.pixivdownload.plugin.runtime.install.verify.ZipSafety;
import top.sywyar.pixivdownload.plugin.runtime.lifecycle.PluginRuntimeOperationException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 从已冻结并完成验签的私有 snapshot 生成 PF4J 加载路径。
 *
 * <p>每个 snapshot 自带唯一 runtime workspace；本类不读取原始安装路径、不复用旧 marker cache，
 * 也不把任何确定性共享目录作为加载来源。
 */
public final class PluginArtifactMaterializer {

    public PluginArtifactMaterializer(PluginRuntimeLayout layout) {
        Objects.requireNonNull(layout, "layout");
    }

    public MaterializedPluginArtifact materialize(PluginArtifactSnapshot snapshot,
                                                   PluginPackageInspection inspection,
                                                   String verifiedSha256) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(inspection, "inspection");
        String expectedSha256 = Objects.requireNonNull(verifiedSha256, "verifiedSha256")
                .toLowerCase(Locale.ROOT);
        if (!expectedSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("verifiedSha256 is not a SHA-256 digest");
        }
        Path original = snapshot.originalArtifact().toAbsolutePath().normalize();
        Path frozen = snapshot.snapshotArtifact().toAbsolutePath().normalize();
        if (inspection.innerJarEntry() != null) {
            throw new PluginRuntimeOperationException(
                    "installed plugin package must be canonical and cannot contain an inner plugin jar: "
                            + original);
        }

        try {
            Path restored = snapshot.restoredLoadPath();
            // 只有实际展开归档才需要前后各验一次；复用路径仍在封存前核对当前摘要。
            if (restored == null && (inspection.format() == PluginPackageFormat.EXPLODED_DIRECTORY
                    || inspection.containsPrivateLibraries())) {
                requireVerifiedSnapshotHash(frozen, expectedSha256, "after verification");
            }
            Path loadPath;
            boolean materialized;
            if (restored != null) {
                loadPath = restored;
                materialized = !loadPath.equals(frozen);
            } else if (inspection.format() == PluginPackageFormat.EXPLODED_DIRECTORY
                    || inspection.containsPrivateLibraries()) {
                loadPath = snapshot.createLoadDirectory();
                extract(snapshot, frozen, loadPath, inspection.format() == PluginPackageFormat.EXPLODED_DIRECTORY);
                materialized = true;
            } else {
                loadPath = frozen;
                materialized = false;
            }
            requireVerifiedSnapshotHash(frozen, expectedSha256, "during materialization");
            snapshot.sealLoadPath(loadPath);
            snapshot.rememberPreparation();
            return new MaterializedPluginArtifact(original, loadPath, materialized);
        } catch (IOException e) {
            throw new PluginRuntimeOperationException("failed to materialize plugin artifact " + original, e);
        }
    }

    private static void requireVerifiedSnapshotHash(Path snapshot, String expectedSha256, String phase)
            throws IOException {
        if (!expectedSha256.equals(PluginPackageIntegrity.sha256Hex(snapshot))) {
            throw new IOException("plugin artifact snapshot changed " + phase);
        }
    }

    private static void extract(PluginArtifactSnapshot snapshot, Path frozen, Path target, boolean exploded)
            throws IOException {
        try (ZipFile zip = new ZipFile(frozen.toFile())) {
            checkLoadTreeBudget(zip, target, exploded);
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!exploded && entry.isDirectory()) continue;
                Path output = outputPath(target, ZipSafety.requireSafeEntryName(entry.getName()), exploded);
                if (entry.isDirectory()) {
                    snapshot.createMaterializedDirectory(output);
                } else {
                    try (InputStream in = zip.getInputStream(entry)) {
                        snapshot.copyMaterializedEntry(in, output);
                    }
                }
            }
        }
    }

    private record Child(int parent, Path name) {}

    // 写入前计入隐式目录。仅保留路径分量，不持有每个 ZipEntry 的扩展字段和注释。
    // 封存仍独立核对实际文件系统，包括归档路径和本机文件名语义存在差异的情形。
    static void checkLoadTreeBudget(ZipFile zip, Path target, boolean exploded) throws IOException {
        Map<Child, Integer> nodes = new HashMap<>();
        Set<String> names = new HashSet<>();
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            String name = ZipSafety.requireUniqueEntryName(entry.getName(), names);
            if (!exploded && entry.isDirectory()) continue;
            int parent = 0;
            for (Path component : target.relativize(outputPath(target, name, exploded))) {
                parent = nodes.computeIfAbsent(new Child(parent, component), ignored -> nodes.size() + 1);
                // 节点 0 是 load 根目录，也占用一项。
                if (nodes.size() >= PluginArtifactSnapshot.MAX_WORKSPACE_ENTRIES) {
                    throw new IOException("plugin artifact load tree exceeds the supported entry count");
                }
            }
        }
    }

    private static Path outputPath(Path target, String name, boolean exploded) {
        Path base = exploded || "plugin.properties".equals(name) || isLibEntry(name)
                ? target : target.resolve("classes");
        return safeResolve(base, name);
    }

    private static boolean isLibEntry(String entryName) {
        if (!entryName.startsWith("lib/")) {
            return false;
        }
        return entryName.toLowerCase(Locale.ROOT).endsWith(".jar")
                && entryName.indexOf('/', "lib/".length()) < 0;
    }

    private static Path safeResolve(Path root, String entryName) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path output = normalizedRoot.resolve(entryName).normalize();
        if (!output.startsWith(normalizedRoot)) {
            throw new PluginRuntimeOperationException("unsafe plugin archive entry: " + entryName);
        }
        return output;
    }

    public record MaterializedPluginArtifact(Path originalArtifactPath, Path pf4jLoadPath, boolean materialized) {
    }
}
