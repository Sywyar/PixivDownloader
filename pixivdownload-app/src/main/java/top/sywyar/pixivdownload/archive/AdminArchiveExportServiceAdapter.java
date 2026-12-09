package top.sywyar.pixivdownload.archive;

import org.springframework.stereotype.Component;
import top.sywyar.pixivdownload.core.archive.ArchiveExportRules;
import top.sywyar.pixivdownload.core.appconfig.ArchiveConfig;
import top.sywyar.pixivdownload.archive.AdminArchiveService.ArchivedPath;
import top.sywyar.pixivdownload.core.archive.ArchiveExportRequest;
import top.sywyar.pixivdownload.core.archive.ArchiveExportResult;
import top.sywyar.pixivdownload.core.archive.ArchiveExportService;
import top.sywyar.pixivdownload.core.archive.UnsupportedArchiveFormatException;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.metadata.CoreWorkDeletionService;
import java.util.function.BiConsumer;

import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.core.metadata.novel.NovelMetadataRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.Map;
import java.util.stream.Collectors;
import java.nio.file.Path;
import top.sywyar.pixivdownload.core.work.service.WorkAssetService;

/**
 * 将核心归档导出端口适配到 管理员 ZIP 任务实现。
 */
@Component
public class AdminArchiveExportServiceAdapter implements ArchiveExportService {

    private final AdminArchiveService archiveService;
    private final ArchiveConfig archiveConfig;
    private final CoreWorkDeletionService workDeletionService;
    private final PixivDatabase pixivDatabase;
    private final WorkAssetService workAssetService;
    private final NovelMetadataRepository novelMetadataRepository;

    public AdminArchiveExportServiceAdapter(AdminArchiveService archiveService,
                                            ArchiveConfig archiveConfig,
                                            CoreWorkDeletionService workDeletionService,
                                            PixivDatabase pixivDatabase,
                                            NovelMetadataRepository novelMetadataRepository,
                                            WorkAssetService workAssetService) {
        this.archiveService = archiveService;
        this.archiveConfig = archiveConfig;
        this.workDeletionService = workDeletionService;
        this.pixivDatabase = pixivDatabase;
        this.novelMetadataRepository = novelMetadataRepository;
        this.workAssetService = workAssetService;
    }

    @Override
    public String normalizeFormat(String format) {
        String normalized = ArchiveExportRules.normalizeFormatToken(format);
        if (!ArchiveExportRules.supportsFormat(normalized)) {
            throw new UnsupportedArchiveFormatException(normalized);
        }
        return normalized;
    }

    @Override
    public ArchiveExportResult export(ArchiveExportRequest request) {
        Objects.requireNonNull(request, "request");
        normalizeFormat(request.format());
        if (request.entries().isEmpty() || request.fileCount() <= 0) {
            return ArchiveExportResult.empty(request.workCount());
        }

        WorkType deleteWorkType = resolveDeleteWorkType(request);
        List<Long> deleteWorkIds = request.deleteAfterReady() == null
                ? List.of() : request.deleteAfterReady().workIds().stream().filter(Objects::nonNull).distinct().toList();

        String token = archiveService.queueAdminFileArchive(
                request.entries(), request.exportType(), request.workCount(), deleteWorkIds.size(), deleteWorkType == null
                        ? null
                        : prepareDeletion(deleteWorkType, deleteWorkIds),
                () -> deleteWorkType == null ? () -> {}
                        : top.sywyar.pixivdownload.core.work.service.WorkFileLock.acquireAll(deleteWorkType, deleteWorkIds));
        long expireSeconds = (long) archiveConfig.getExpireMinutes() * 60;
        return new ArchiveExportResult(token, expireSeconds, request.workCount(), request.fileCount());
    }

    /** 排队期间重下载或元数据变化时保留源作品，避免旧导出任务删除新登记。 */
    private BiConsumer<Map<ArchivedPath, String>, Runnable> prepareDeletion(WorkType type, List<Long> ids) {
        var expected = new LinkedHashMap<Long, Object>();
        for (Long id : ids) {
            expected.put(id, record(type, id));
        }
        return (hashes, deleted) -> {
            var externalWorks = new java.util.HashSet<Long>();
            for (var work : expected.entrySet()) {
                if (work.getValue() == null || !work.getValue().equals(record(type, work.getKey()))) {
                    throw new IllegalStateException("Archive source work changed: " + work.getKey());
                }
                if (workAssetService.isReadOnly(type, work.getKey())) externalWorks.add(work.getKey());
            }
            var byWork = new LinkedHashMap<Long, Map<Path, String>>();
            hashes.forEach((source, digest) -> {
                if (!expected.containsKey(source.workId())) return;
                if (source.external() != externalWorks.contains(source.workId()))
                    throw new IllegalStateException("Archive source ownership changed: " + source.workId());
                var paths = byWork.computeIfAbsent(source.workId(), id -> new LinkedHashMap<>());
                if (paths.putIfAbsent(source.path(), digest) != null)
                    throw new IllegalStateException("Conflicting archived sources for work: " + source.workId());
            });
            for (Long id : expected.keySet()) {
                Set<Path> archived = byWork.getOrDefault(id, Map.of()).keySet();
                var required = workAssetService.archiveSources(type, id).stream()
                        .map(file -> file.toAbsolutePath().normalize()).collect(Collectors.toSet());
                if (!workAssetService.hasCompleteFiles(type, id) || required.isEmpty() || !archived.equals(required)) {
                    throw new IllegalStateException("Archive does not contain all work files: " + id);
                }
            }
            for (Long id : expected.keySet()) {
                // 逐项传播失败，ZIP 仍由任务 owner 保留。
                if (!workDeletionService.deleteArchived(type, id, byWork.get(id))) {
                    throw new IllegalStateException("Archive source work was not deleted: " + id);
                }
                deleted.run();
            }
        };
    }

    private Object record(WorkType type, long id) {
        return switch (type) {
            case ARTWORK -> pixivDatabase.getArtwork(id);
            case NOVEL -> novelMetadataRepository.getNovel(id);
        };
    }

    private static WorkType resolveDeleteWorkType(ArchiveExportRequest request) {
        if (request.deleteAfterReady() == null) {
            return null;
        }
        try {
            return WorkType.valueOf(request.deleteAfterReady().workType());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Unsupported archive deletion work type: "
                            + request.deleteAfterReady().workType(), e);
        }
    }
}
