package top.sywyar.pixivdownload.core.download;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkDownloadCompletion;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkDownloadHistory;
import top.sywyar.pixivdownload.core.db.ArtworkRecord;
import top.sywyar.pixivdownload.core.db.InsertArtworkArgument;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.core.db.TagDto;
import top.sywyar.pixivdownload.core.metadata.ArtworkMetadataQuality;

import java.util.List;

/**
 * 将插画下载历史端口适配到宿主数据库。
 */
@Component
public class ArtworkDownloadHistoryAdapter implements ArtworkDownloadHistory {

    private final PixivDatabase pixivDatabase;

    public ArtworkDownloadHistoryAdapter(PixivDatabase pixivDatabase) {
        this.pixivDatabase = pixivDatabase;
    }

    @Override
    public top.sywyar.pixivdownload.core.artwork.download.PartialArtwork partial(long artworkId) {
        return pixivDatabase.partialArtwork(artworkId);
    }

    @Override
    public boolean startPartial(top.sywyar.pixivdownload.core.artwork.download.PartialArtwork layout) {
        return pixivDatabase.startPartialArtwork(layout);
    }

    @Override
    @Transactional
    public void completePartial(ArtworkDownloadCompletion completion) {
        pixivDatabase.promotePartialArtwork(completion.artworkId(), completion.imageCount());
        record(completion);
    }

    @Override
    public long allocateRecordTime(long preferredTime) {
        return preferredTime > 0
                ? pixivDatabase.getUniqueTime(preferredTime)
                : pixivDatabase.getUniqueTime();
    }

    @Override
    @Transactional
    public void record(ArtworkDownloadCompletion completion) {
        ArtworkRecord previous = pixivDatabase.getArtwork(completion.artworkId());
        boolean titleIsMeaningful = ArtworkMetadataQuality.isMeaningfulTitle(
                completion.artworkId(), completion.title());
        String newTitle = titleIsMeaningful ? completion.title().trim() : null;
        Integer newRestriction = titleIsMeaningful
                && completion.restriction() >= 0 && completion.restriction() <= 2
                ? completion.restriction() : null;
        Boolean newAiGenerated = titleIsMeaningful ? completion.aiGenerated() : null;
        Long newAuthorId = positiveOrNull(completion.authorId());
        String newDescription = completion.description();
        // 不完整的重下请求可能只带空白，不用它清掉已有简介。
        if (newDescription != null && newDescription.isBlank()) {
            newDescription = previous != null && previous.description() != null ? null : "";
        }
        boolean hasNewSeries = completion.seriesId() != null && completion.seriesId() > 0;
        Long newSeriesId = hasNewSeries ? completion.seriesId() : null;
        Long newSeriesOrder = hasNewSeries ? nonNegativeOrNull(completion.seriesOrder()) : null;
        String title = valueOrPrevious(newTitle, previous == null ? "" : previous.title());
        Integer restriction = valueOrPrevious(newRestriction, previous == null ? null : previous.xRestrict());
        Boolean aiGenerated = valueOrPrevious(newAiGenerated, previous == null ? null : previous.isAi());
        Long authorId = valueOrPrevious(newAuthorId, previous == null ? null : previous.authorId());
        String description = valueOrPrevious(newDescription, previous == null ? null : previous.description());
        Long seriesId = valueOrPrevious(newSeriesId, previous == null ? null : previous.seriesId());
        Long seriesOrder = valueOrPrevious(newSeriesOrder, previous == null ? null : previous.seriesOrder());
        long fileNameTemplateId = pixivDatabase.getOrCreateFileNameTemplateId(
                completion.fileNameTemplate());
        long resolvedFileAuthorNameId = completion.normalizedAuthorName() == null
                ? 0L
                : pixivDatabase.getOrCreateFileAuthorNameId(completion.normalizedAuthorName());
        Long fileAuthorNameId = previous == null ? null : previous.fileAuthorNameId();
        if (resolvedFileAuthorNameId > 0) {
            fileAuthorNameId = resolvedFileAuthorNameId;
        }
        pixivDatabase.recordDownloadedArtwork(
                InsertArtworkArgument.builder()
                        .artworkId(completion.artworkId())
                        .title(title)
                        .folder(completion.folder().toAbsolutePath().toString())
                        .count(completion.imageCount())
                        .extensions(String.join(",", completion.extensions()))
                        .time(completion.recordTime())
                        .xRestrict(restriction)
                        .isAi(aiGenerated)
                        .authorId(authorId)
                        .description(description)
                        .fileName(fileNameTemplateId)
                        .fileAuthorNameId(fileAuthorNameId)
                        .seriesId(seriesId)
                        .seriesOrder(seriesOrder)
                        .build()
        );
        pixivDatabase.refreshArtworkMetadataAfterDownload(
                completion.artworkId(),
                newTitle,
                newRestriction,
                newAiGenerated,
                newAuthorId,
                newDescription,
                fileNameTemplateId,
                resolvedFileAuthorNameId > 0 ? resolvedFileAuthorNameId : null,
                newSeriesId,
                newSeriesOrder
        );
        List<TagDto> tags = completion.tags() == null ? List.of() : completion.tags().stream()
                .filter(tag -> tag != null)
                .map(tag -> new TagDto(tag.tagId(), tag.name(), tag.translatedName()))
                .toList();
        pixivDatabase.replaceArtworkTagsAfterDownload(completion.artworkId(), tags);
        pixivDatabase.updateFileNameMaxLength(completion.artworkId(), completion.fileNameMaxLength());
        pixivDatabase.replaceArtworkFileNames(completion.artworkId(), completion.fileNames());
    }

    private static <T> T valueOrPrevious(T value, T previous) {
        return value == null ? previous : value;
    }

    private static Long positiveOrNull(Long value) {
        return value != null && value > 0 ? value : null;
    }

    private static Long nonNegativeOrNull(Long value) {
        return value != null && value >= 0 ? value : null;
    }
}
