package top.sywyar.pixivdownload.core.artwork.download;

/** 补齐库中仍处于活动状态的插画记录缺失的元数据。 */
public interface ArtworkMetadataBackfill {

    /**
     * 在请求元数据前检查已有插画是否需要补齐。
     * @param artworkId 插画 ID
     * @return 活动记录缺少标题时为 {@code true}
     */
    boolean needsMetadata(long artworkId);

    /**
     * 在作品锁内重新检查记录，并写入取得的 Pixiv 元数据。
     * @param artworkId 插画 ID
     * @param title 插画标题
     * @param authorId 作者 ID，可为空
     * @param authorName 作者显示名称
     * @param xRestrict Pixiv 年龄限制
     * @param ai 是否为 AI 生成作品
     * @param description 作品说明
     * @param pageCount 原作页数
     */
    void fill(long artworkId, String title, Long authorId, String authorName,
              int xRestrict, boolean ai, String description, int pageCount);
}
