package top.sywyar.pixivdownload.core.asset.storage;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/**
 * 单个位置内的发布意图。源是本次调用期间有效的暂存文件，键由目标引擎解析。
 * @param writes 目标键及暂存源
 * @param deletes 需要删除的键
 * @param createOnly 只允许创建的写入目标
 * @param expectedHashes 覆盖或删除前必须匹配的 SHA-256
 * @param paths 展开后的作品路径，以斜杠分隔
 */
public record WorkStorageChanges(Map<String, Path> writes, Set<String> deletes,
                                 Set<String> createOnly, Map<String, String> expectedHashes, Map<String, String> paths) {
    /**
     * 使用存储键表示目标，不另行指定作品路径。
     * @param writes 目标键与暂存源
     * @param deletes 需要删除的键
     * @param createOnly 仅限新建的目标
     * @param expectedHashes 覆盖或删除前校验的 SHA-256
     */
    public WorkStorageChanges(Map<String, Path> writes, Set<String> deletes, Set<String> createOnly,
                              Map<String, String> expectedHashes) {
        this(writes, deletes, createOnly, expectedHashes, Map.of());
    }

    /**
     * 校验本次发布的目标键和作品路径。
     * @param writes 目标键及暂存源
     * @param deletes 需要删除的键
     * @param createOnly 只允许创建的写入目标
     * @param expectedHashes 覆盖或删除前必须匹配的 SHA-256
     * @param paths 展开后的作品路径
     */
    public WorkStorageChanges {
        for (var entry : writes.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isEmpty() || entry.getValue() == null)
                throw new IllegalArgumentException("Invalid work storage write");
        }
        writes = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(writes));
        deletes = Set.copyOf(deletes);
        createOnly = Set.copyOf(createOnly);
        expectedHashes = Map.copyOf(expectedHashes);
        paths = Map.copyOf(paths);
        if (!writes.keySet().containsAll(paths.keySet())) throw new IllegalArgumentException("Unknown storage path");
        if (!java.util.Collections.disjoint(writes.keySet(), deletes) || !writes.keySet().containsAll(createOnly)
                || !java.util.Collections.disjoint(createOnly, expectedHashes.keySet()))
            throw new IllegalArgumentException("Conflicting work storage changes");
        for (String key : expectedHashes.keySet())
            if (!writes.containsKey(key) && !deletes.contains(key)) throw new IllegalArgumentException("Unknown verified target");
    }
}
