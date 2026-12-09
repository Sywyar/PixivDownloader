package top.sywyar.pixivdownload.gallery;

import top.sywyar.pixivdownload.core.web.HttpParameterException;
import tools.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import tools.jackson.core.JacksonException;
import top.sywyar.pixivdownload.core.archive.ArchiveExportEntry;
import top.sywyar.pixivdownload.core.archive.ArchiveExportRequest;
import top.sywyar.pixivdownload.core.archive.ArchiveExportResult;
import top.sywyar.pixivdownload.core.archive.ArchiveExportRules;
import top.sywyar.pixivdownload.core.archive.ArchiveExportService;
import top.sywyar.pixivdownload.core.archive.ArchiveWorkDeletion;
import top.sywyar.pixivdownload.core.collection.WorkCollectionMembership;
import top.sywyar.pixivdownload.gallery.web.GalleryWorkQueryFactory;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;
import top.sywyar.pixivdownload.core.work.model.WorkAssetFile;
import top.sywyar.pixivdownload.core.work.service.WorkAssetService;
import top.sywyar.pixivdownload.core.work.service.WorkFileLock;
import top.sywyar.pixivdownload.core.work.model.WorkMetadata;
import top.sywyar.pixivdownload.core.work.service.WorkMetadataRepository;
import top.sywyar.pixivdownload.core.work.model.WorkTag;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.query.WorkQuery;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 插画画廊批量操作：按显式 ID 或筛选快照解析作品集合，支持批量收藏与导出打包。
 * 行数据经 {@link WorkMetadataRepository} 批量补全、文件枚举经 {@link WorkAssetService}，
 * 不再直接依赖底层数据库与下载侧文件定位；打包仍走核心 quota 打包能力。
 * 小说侧的对应逻辑在 {@code novel.NovelBatchService}，两者互不依赖。
 */
@PluginManagedBean
@RequiredArgsConstructor
public class GalleryBatchService {


    private final GalleryService galleryService;
    private final WorkMetadataRepository workMetadataRepository;
    private final WorkAssetService workAssetService;
    private final WorkCollectionMembership collectionMembership;
    private final ArchiveExportService archiveExportService;
    private final ObjectMapper objectMapper;

    public List<Long> resolveArtworkIds(ArtworkBatchRequest request, boolean deleting) {
        if (request != null && request.filterMode()) {
            try {
                WorkQuery query = toGalleryQuery(request.filter());
                if (deleting && !request.confirmsAll()) query.requireSelectionFilter();
                List<Long> ids = galleryService.findArtworkIds(query);
                return ArchiveExportRules.applyExclusions(ids, request.excludeIds());
            } catch (WorkQuery.InvalidField failure) {
                throw new HttpParameterException("body", "/filter/" + failure.field(), "invalid_value");
            }
        }
        return ArchiveExportRules.applyExclusions(request == null ? null : request.ids(),
                request == null ? null : request.excludeIds());
    }

    public int collectArtworks(Collection<Long> artworkIds, long collectionId) {
        int changed = 0;
        for (Long id : ArchiveExportRules.normalizeIds(artworkIds)) {
            if (collectionMembership.addWork(WorkType.ARTWORK, collectionId, id)) {
                changed++;
            }
        }
        return changed;
    }

    public ArchiveExportResult exportArtworks(Collection<Long> artworkIds, String groupBy, String format,
                                              boolean deleteAfter) {
        String normalizedFormat = archiveExportService.normalizeFormat(format);
        boolean groupById = ArchiveExportRules.groupById(groupBy);
        List<Long> ids = ArchiveExportRules.normalizeIds(artworkIds);
        if (ids.isEmpty()) {
            return archiveExportService.export(new ArchiveExportRequest(
                    List.of(), "artworks", 0, 0, normalizedFormat, null));
        }

        List<WorkMetadata> metas = workMetadataRepository.findAll(WorkType.ARTWORK, ids);
        List<ArchiveExportEntry> entries = new ArrayList<>();
        List<Map<String, Object>> manifest = new ArrayList<>();
        int fileCount = 0;
        var entryNames = new ArchiveExportRules.EntryNames();

        for (WorkMetadata meta : metas) {
            String baseDir = groupById
                    ? String.valueOf(meta.workId())
                    : "artworks/" + ArchiveExportRules.authorSegment(meta.authorId(), meta.authorName())
                            + "/" + ArchiveExportRules.workSegment(meta.workId(), meta.title());
            List<Map<String, Object>> fileEntries = new ArrayList<>();
            List<Path> files;
            boolean external;
            try (var ignored = WorkFileLock.acquire(WorkType.ARTWORK, meta.workId())) {
                external = workAssetService.isReadOnly(WorkType.ARTWORK, meta.workId());
                files = deleteAfter ? workAssetService.archiveSources(WorkType.ARTWORK, meta.workId())
                        : workAssetService.findAsset(WorkType.ARTWORK, meta.workId()).stream()
                                .flatMap(asset -> asset.files().stream()).map(WorkAssetFile::path).toList();
            }
            for (Path file : files) {
                String entryName = entryNames.reserve(baseDir + "/" + ArchiveExportRules.safeFileName(file.getFileName().toString()));
                entries.add(external ? ArchiveExportEntry.externalFile(file, entryName, meta.workId())
                        : ArchiveExportEntry.file(file, entryName, meta.workId()));
                fileEntries.add(fileManifest(entryName, file));
                fileCount++;
            }
            manifest.add(artworkManifest(meta, fileEntries));
        }

        if (fileCount == 0) {
            return archiveExportService.export(new ArchiveExportRequest(
                    List.of(), "artworks", ids.size(), 0, normalizedFormat, null));
        }

        entries.add(ArchiveExportEntry.bytes("manifest.json", jsonBytes(manifest)));
        return archiveExportService.export(new ArchiveExportRequest(
                entries, "artworks", ids.size(), fileCount, normalizedFormat,
                deleteAfter ? new ArchiveWorkDeletion(WorkType.ARTWORK.name(), ids) : null));
    }

    private WorkQuery toGalleryQuery(ArtworkBatchRequest.Filter filter) {
        List<Long> authorIds = new ArrayList<>(ArchiveExportRules.normalizeIds(filter.authorIds()));
        if (filter.authorId() != null && filter.authorId() > 0 && !authorIds.contains(filter.authorId())) {
            authorIds.add(filter.authorId());
        }
        List<Long> seriesIds = new ArrayList<>(ArchiveExportRules.normalizeIds(filter.seriesIds()));
        if (filter.seriesId() != null && filter.seriesId() > 0 && !seriesIds.contains(filter.seriesId())) {
            seriesIds.add(filter.seriesId());
        }
        return GalleryWorkQueryFactory.create(
                0,
                200,
                filter.sort(),
                filter.order(),
                filter.search(),
                filter.searchType(),
                filter.r18(),
                filter.ai(),
                filter.formats(),
                filter.collectionIds(),
                filter.tagIds(),
                filter.notTagIds(),
                filter.orTagIds(),
                authorIds,
                filter.notAuthorIds(),
                filter.orAuthorIds(),
                seriesIds,
                filter.notSeriesIds(),
                null).withUploadTimeRange(filter.uploadedFrom(), filter.uploadedBefore())
                .withDownloadTimeRange(filter.downloadedFrom(), filter.downloadedBefore()).withSourceTimeField(filter.sourceTimeField())
                .withSourceTimeRanges(filter.createdFrom(), filter.createdBefore(), filter.updatedFrom(), filter.updatedBefore(), filter.reuploadedFrom(), filter.reuploadedBefore())
                .withFileManagement(filter.fileManagement());
    }

    private Map<String, Object> artworkManifest(WorkMetadata meta, List<Map<String, Object>> files) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "artwork");
        out.put("id", meta.workId());
        out.put("title", meta.title());
        out.put("authorId", meta.authorId());
        out.put("authorName", meta.authorName());
        out.put("seriesId", meta.seriesId());
        out.put("seriesOrder", meta.seriesOrder());
        out.put("xRestrict", meta.xRestrict());
        out.put("isAi", meta.isAi());
        out.put("time", meta.downloadTime());
        out.put("uploadTime", meta.uploadTime());
        out.put("createTime", meta.createTime());
        out.put("updateTime", meta.updateTime());
        out.put("reuploadTime", meta.reuploadTime());
        out.put("tags", tagManifest(meta.tags()));
        out.put("files", files);
        return out;
    }

    private static List<Map<String, Object>> tagManifest(List<WorkTag> tags) {
        if (tags == null || tags.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(tags.size());
        for (WorkTag tag : tags) {
            if (tag == null) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", tag.tagId());
            item.put("name", tag.name());
            item.put("translatedName", tag.translatedName());
            out.add(item);
        }
        return out;
    }

    private static Map<String, Object> fileManifest(String archivePath, Path originalPath) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("archivePath", archivePath);
        out.put("originalPath", originalPath == null
                ? null : originalPath.toAbsolutePath().normalize().toString());
        return out;
    }

    private byte[] jsonBytes(Object value) {
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(value);
        } catch (JacksonException e) {
            return "[]\n".getBytes(StandardCharsets.UTF_8);
        }
    }
}
