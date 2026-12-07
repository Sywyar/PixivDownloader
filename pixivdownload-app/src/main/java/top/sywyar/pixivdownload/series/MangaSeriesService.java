package top.sywyar.pixivdownload.series;

import tools.jackson.databind.JsonNode;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;
import top.sywyar.pixivdownload.author.AuthorService;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.asset.storage.SeriesCoverFiles;
import top.sywyar.pixivdownload.core.asset.storage.WorkFileOperations;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.WorkFileLock;
import top.sywyar.pixivdownload.core.pixiv.PixivCoverDownloader;
import top.sywyar.pixivdownload.core.pixiv.PixivDescriptionHtml;
import top.sywyar.pixivdownload.common.PixivRequestHeaders;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.db.schema.DatabaseInitializer;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixCodec;
import top.sywyar.pixivdownload.core.db.ArtworkRecord;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.core.database.DatabaseUnavailableException;
import top.sywyar.pixivdownload.i18n.AppMessages;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@Slf4j
public class MangaSeriesService {

    /**
     * {@code artworks.series_id} 的"无系列"哨兵值。
     * <p>三态约定：
     * <ul>
     *   <li>{@code NULL} —— 还没查询过；ALTER TABLE 迁移后旧数据默认值，回填工具应把这类行扫掉。</li>
     *   <li>{@code 0} —— 查询过但 Pixiv 返回的不是系列作品（永久结论，避免重复请求）。</li>
     *   <li>{@code > 0} —— 实际系列 ID。</li>
     * </ul>
     * 所有读取/筛选 series 的查询都必须额外加 {@code series_id > 0}，否则会把哨兵值误当真实 ID。
     */
    public static final long NO_SERIES_SENTINEL = 0L;

    private final MangaSeriesMapper mangaSeriesMapper;
    private final AuthorService authorService;
    private final PixivDatabase pixivDatabase;
    private final RestTemplate downloadRestTemplate;
    private final TaskScheduler taskScheduler;
    private final AppMessages messages;
    private final DownloadConfig downloadConfig;
    private final PixivCoverDownloader coverDownloader;
    private final PathPrefixCodec pathPrefixCodec;
    private final DatabaseInitializer databaseInitializer;
    private final WorkFileOperations workFiles;

    public MangaSeriesService(MangaSeriesMapper mangaSeriesMapper,
                              AuthorService authorService,
                              PixivDatabase pixivDatabase,
                              @Qualifier("downloadRestTemplate") RestTemplate downloadRestTemplate,
                              @Qualifier("taskScheduler") TaskScheduler taskScheduler,
                              AppMessages messages,
                              DownloadConfig downloadConfig,
                              PixivCoverDownloader coverDownloader,
                              PathPrefixCodec pathPrefixCodec,
                              DatabaseInitializer databaseInitializer,
                              @Qualifier(WorkFileOperations.MANAGED) WorkFileOperations workFiles) {
        this.mangaSeriesMapper = mangaSeriesMapper;
        this.authorService = authorService;
        this.pixivDatabase = pixivDatabase;
        this.downloadRestTemplate = downloadRestTemplate;
        this.taskScheduler = taskScheduler;
        this.messages = messages;
        this.downloadConfig = downloadConfig;
        this.coverDownloader = coverDownloader;
        this.pathPrefixCodec = pathPrefixCodec;
        this.databaseInitializer = databaseInitializer;
        this.workFiles = workFiles;
    }

    private MangaSeries resolveSeries(MangaSeries series) {
        if (series == null) return null;
        String resolved = pathPrefixCodec.resolve(series.coverFolder());
        if (java.util.Objects.equals(resolved, series.coverFolder())) return series;
        return new MangaSeries(series.seriesId(), series.title(), series.authorId(),
                series.updatedTime(), series.description(), series.coverExt(), resolved);
    }

    private MangaSeriesDetail resolveDetail(MangaSeriesDetail detail) {
        if (detail == null) return null;
        String resolved = pathPrefixCodec.resolve(detail.coverFolder());
        if (java.util.Objects.equals(resolved, detail.coverFolder())) return detail;
        return new MangaSeriesDetail(detail.seriesId(), detail.title(), detail.authorId(),
                detail.authorName(), detail.artworkCount(), detail.updatedTime(),
                detail.description(), detail.coverExt(), resolved);
    }

    /** 非 DDL 初始化：建表 / 补列已统一由 {@link DatabaseInitializer} 执行，这里只保留幂等数据迁移。 */
    @PostConstruct
    public void init() {
        if (databaseInitializer.isUnavailable()) return;
        mangaSeriesMapper.migrateSeriesTimestampsToMillis();
    }

    public List<MangaSeries> getAllSeries() {
        return mangaSeriesMapper.findAll().stream().map(this::resolveSeries).toList();
    }

    public List<MangaSeries> getSeriesByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return Collections.emptyList();
        return mangaSeriesMapper.findByIds(ids).stream().map(this::resolveSeries).toList();
    }

    public Map<Long, String> titlesForArtworks(Collection<ArtworkRecord> artworks) {
        Set<Long> ids = new HashSet<>();
        for (var artwork : artworks) {
            if (artwork.seriesId() != null && artwork.seriesId() > 0) ids.add(artwork.seriesId());
        }
        Map<Long, String> titles = new HashMap<>();
        for (var series : getSeriesByIds(ids)) titles.put(series.seriesId(), series.title());
        return titles;
    }

    public List<MangaSeries> getAllSeries(Set<Long> filterIds) {
        if (filterIds == null) return getAllSeries();
        if (filterIds.isEmpty()) return Collections.emptyList();
        return mangaSeriesMapper.findAll().stream()
                .filter(s -> filterIds.contains(s.seriesId()))
                .map(this::resolveSeries)
                .toList();
    }

    public PagedSeries getPagedSeriesWithArtworks(int page, int size, String search, String sort) {
        return getPagedSeriesWithArtworks(page, size, search, sort, null);
    }

    public PagedSeries getPagedSeriesWithArtworks(int page, int size, String search, String sort,
                                                  Set<Long> filterIds) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 200);
        String normalizedSearch = StringUtils.hasText(search) ? "%" + search.trim().replace("!", "!!") + "%" : "%";
        String normalizedSort = "artworks".equals(sort) || "seriesId".equals(sort) ? sort : "title";
        if (filterIds == null) {
            long total = mangaSeriesMapper.countSeriesWithArtworks(normalizedSearch);
            List<MangaSeriesSummary> rows = total == 0
                    ? Collections.emptyList()
                    : mangaSeriesMapper.findSeriesWithArtworks(
                            normalizedSearch, normalizedSort, safeSize, (long) safePage * safeSize);
            int totalPages = (int) Math.ceil((double) total / safeSize);
            return new PagedSeries(rows, total, safePage, safeSize, totalPages);
        }
        if (filterIds.isEmpty()) {
            return new PagedSeries(Collections.emptyList(), 0, safePage, safeSize, 0);
        }
        List<MangaSeriesSummary> all = mangaSeriesMapper.findSeriesWithArtworks(
                normalizedSearch, normalizedSort, Integer.MAX_VALUE, 0);
        List<MangaSeriesSummary> filtered = all.stream()
                .filter(s -> filterIds.contains(s.seriesId()))
                .toList();
        long total = filtered.size();
        int totalPages = (int) Math.ceil((double) total / safeSize);
        int from = (int) Math.min((long) safePage * safeSize, filtered.size());
        int to = (int) Math.min((long) from + safeSize, filtered.size());
        return new PagedSeries(filtered.subList(from, to), total, safePage, safeSize, totalPages);
    }

    public record PagedSeries(List<MangaSeriesSummary> content, long totalElements,
                              int page, int size, int totalPages) {}

    public MangaSeries getSeries(long seriesId) {
        return resolveSeries(mangaSeriesMapper.findById(seriesId));
    }

    public MangaSeriesDetail getSeriesDetail(long seriesId) {
        if (seriesId <= 0) return null;
        return resolveDetail(mangaSeriesMapper.findSeriesDetailById(seriesId));
    }

    public void observe(long seriesId, String title, Long authorId) {
        requireDatabase();
        if (seriesId <= 0) return;
        String normalizedTitle = StringUtils.hasText(title) ? title.trim() : null;
        long now = System.currentTimeMillis();

        // 先尝试插入；返回 1 = 新行已建（首次观测），返回 0 = 行已存在（落入合并分支）。
        // 这样并发的两次 observe 不会都看到 existing == null 然后都走 INSERT OR IGNORE 而漏掉 update。
        String initialTitle = normalizedTitle != null ? normalizedTitle : String.valueOf(seriesId);
        int inserted = mangaSeriesMapper.insertIfAbsent(seriesId, initialTitle, authorId, now);
        if (inserted > 0) {
            log.info(messages.getForLog("series.log.observe.first-record", seriesId, initialTitle));
            if (authorId != null && authorId > 0) {
                authorService.observe(authorId, null);
            }
            return;
        }

        MangaSeries existing = resolveSeries(mangaSeriesMapper.findById(seriesId));
        if (existing == null) return; // 极端竞态：被并发删除，放弃 update

        // 仅在 title 或 author 真正发生变化时才写库；空 hint 保留原值。
        String desiredTitle = normalizedTitle != null ? normalizedTitle : existing.title();
        Long desiredAuthorId = authorId != null && authorId > 0 ? authorId : existing.authorId();
        if (!desiredTitle.equals(existing.title())
                || (desiredAuthorId != null && !desiredAuthorId.equals(existing.authorId()))) {
            mangaSeriesMapper.updateInfo(seriesId, desiredTitle, desiredAuthorId, now);
            if (authorId != null && authorId > 0
                    && (existing.authorId() == null || !authorId.equals(existing.authorId()))) {
                authorService.observe(authorId, null);
            }
        }
    }

    /**
     * 下载流程内的"系列元数据持久化"：调用方（ArtworkDownloadExecutor）从前端/脚本接收 hint，
     * 由本方法负责按需补齐 {@code manga_series} 的 description / cover。语义：
     * <ul>
     *   <li>{@code title} / {@code authorId} 走 {@link #observe(long, String, Long)} 的并发安全 upsert</li>
     *   <li>{@code description} 为非空时 normalize 后覆盖；为 null 保留库内现值</li>
     *   <li>{@code coverUrl} 仅在库内尚无 {@code cover_ext} 时才尝试下载，避免每章下载都重复打 pximg</li>
     * </ul>
     * 全程 best-effort：异常吞掉、不阻塞下载主路径。
     */
    public void observeWithMetadata(long seriesId, String title, Long authorId,
                                    String description, String coverUrl, String cookie) {
        requireDatabase();
        if (seriesId <= 0) return;
        try (var ignored = WorkFileLock.acquireSeries(WorkType.ARTWORK, seriesId)) {
            observe(seriesId, title, authorId);
            MangaSeries existing = resolveSeries(mangaSeriesMapper.findById(seriesId));
            if (existing == null) return;

            String desiredDescription = description != null && !description.isBlank()
                    ? PixivDescriptionHtml.normalizeLinks(description)
                    : existing.description();
            boolean coverPublished = false;
            if ((existing.coverExt() == null || existing.coverExt().isBlank())
                    && coverUrl != null && !coverUrl.isBlank()) {
                Path coverDir = resolveCoverDir(seriesId);
                requireDatabase();
                coverPublished = SeriesCoverFiles.publish(RuntimeFiles.seriesCoverStagingDirectory(), coverDir,
                        stage -> coverDownloader.download(coverUrl, stage, "cover", cookie), workFiles,
                        ext -> mangaSeriesMapper.updateMetadata(seriesId, desiredDescription, ext, pathPrefixCodec.encode(coverDir.toString())));
            }
            if (!coverPublished && !java.util.Objects.equals(desiredDescription, existing.description())) {
                mangaSeriesMapper.updateMetadata(seriesId, desiredDescription, existing.coverExt(),
                        pathPrefixCodec.encode(PathPrefixCodec.stripTrailingSeparators(existing.coverFolder())));
            }
        } catch (DatabaseUnavailableException unavailable) {
            throw unavailable;
        } catch (Exception e) {
            log.warn("{}: errorType={}", messages.getForLog("series.log.refresh.failed.exception", seriesId), e.getClass().getSimpleName());
        }
    }

    /**
     * 漫画系列封面磁盘目录：{@code {rootFolder}/artwork-series-{seriesId}}。
     * 始终返回绝对路径，方便落盘后存入 {@code manga_series.cover_folder}。
     */
    public Path resolveCoverDir(long seriesId) {
        return SeriesCoverFiles.folder(WorkType.ARTWORK, seriesId, null, downloadConfig.getRootFolder());
    }

    public void asyncLookupMissingSeries(long artworkId, String cookie) {
        requireDatabase();
        taskScheduler.schedule(() -> lookupMissingSeries(artworkId, cookie), Instant.now());
    }

    void lookupMissingSeries(long artworkId, String cookie) {
        if (pixivDatabase.isUnavailable()) return;
        try {
            JsonNode root = fetchJson("https://www.pixiv.net/ajax/illust/" + artworkId, cookie);
            if (root == null || root.path("error").asBoolean(false)) {
                log.warn(messages.getForLog("series.log.lookup.failed.response", artworkId, root == null ? "empty" : "upstream-error"));
                return;
            }
            JsonNode body = root.path("body");
            JsonNode nav = body.path("seriesNavData");
            if (nav.isMissingNode() || nav.isNull() || !nav.isObject()) {
                pixivDatabase.updateSeriesInfo(artworkId, NO_SERIES_SENTINEL, NO_SERIES_SENTINEL);
                return;
            }
            long seriesId = nav.path("seriesId").asLong(0);
            long order = nav.path("order").asLong(0);
            String title = nav.path("title").asString("").trim();
            if (seriesId <= 0) {
                pixivDatabase.updateSeriesInfo(artworkId, NO_SERIES_SENTINEL, NO_SERIES_SENTINEL);
                return;
            }
            Long authorId = parsePositiveLong(body.path("userId").asString(null));
            pixivDatabase.updateSeriesInfo(artworkId, seriesId, order);
            observe(seriesId, title, authorId);
        } catch (DatabaseUnavailableException unavailable) {
            throw unavailable;
        } catch (Exception e) {
            log.warn("{}: errorType={}", messages.getForLog("series.log.lookup.failed.exception", artworkId), e.getClass().getSimpleName());
        }
    }

    private static Long parsePositiveLong(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            long n = Long.parseLong(value);
            return n > 0 ? n : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void requireDatabase() {
        if (pixivDatabase.isUnavailable()) throw new DatabaseUnavailableException();
    }

    private JsonNode fetchJson(String url, String cookie) {
        requireDatabase();
        HttpHeaders headers = PixivRequestHeaders.ajax(cookie);
        ResponseEntity<JsonNode> response = downloadRestTemplate.exchange(
                url, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
        return response.getBody();
    }
}
