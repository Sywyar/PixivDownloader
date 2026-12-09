package top.sywyar.pixivdownload.core.download;

import top.sywyar.pixivdownload.core.asset.storage.WorkStorageAccess;
import top.sywyar.pixivdownload.core.asset.ExternalWorkFiles;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;
import org.springframework.stereotype.Service;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.asset.artwork.ArtworkFileLocator;
import top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaDecoder;
import top.sywyar.pixivdownload.core.db.ArtworkRecord;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.WorkFileLock;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * 已下载插画的本地文件定位与缩略图缓存：缩略图 / 原图文件解析、缩略图生成与缓存。
 * 文件层定位委托 {@link ArtworkFileLocator}，DB 行查询走 {@link PixivDatabase}。
 * 图片字节的 HTTP serving 由核心 {@code WorkAssetFileController} 经 {@code WorkAssetService} 承接，
 * 本服务只产出文件（{@link #getThumbnailFile} / {@link #getImageFile}），不构造 HTTP 响应体。
 */
@Service
@Slf4j
public class ArtworkFileService {

    private static final Set<String> IMAGE_EXTENSIONS = Set.of("jpg", "jpeg", "png", "gif", "webp", "apng", "mp4", "webm", "zip");

    private final WorkStorageAccess storage;
    private final PixivDatabase pixivDatabase;
    private final ArtworkFileLocator artworkFileLocator;
    private final ArtworkMediaDecoder mediaDecoder;

    static final int MAX_CONCURRENT_THUMBNAILS = 4;
    private final Semaphore thumbnailGenerationSlots = new Semaphore(MAX_CONCURRENT_THUMBNAILS, true);
    private final ConcurrentHashMap<String, ThumbnailLock> thumbnailCacheLocks = new ConcurrentHashMap<>();

    private static final class ThumbnailLock {
        int users;
    }

    public record ThumbnailFile(Path path, String extension) {
    }

    public ArtworkFileService(PixivDatabase pixivDatabase,
                              ArtworkFileLocator artworkFileLocator,
                              ArtworkMediaDecoder mediaDecoder, WorkStorageAccess storage) {
        this.pixivDatabase = pixivDatabase;
        this.artworkFileLocator = artworkFileLocator;
        this.mediaDecoder = mediaDecoder;
        this.storage = storage;
    }

    public ThumbnailFile getThumbnailFile(Long artworkId, int page) throws IOException {
        return getThumbnailFile(artworkId, page, 512);
    }

    public ThumbnailFile existingThumbnail(Long artworkId, int page) throws IOException {
        var source = thumbnailSource(artworkId, page);
        if (source == null) return null;
        Path path = source.file().toPath();
        if (source.external()) return existingLocalThumbnail(artworkId, page, path);
        var remote = storage.registered(path);
        if (remote.isPresent()) return remoteThumbnail(artworkId, page, 512, false, remote.get(), false);
        return storage.withFile(WorkStorageReference.file(path), local -> existingLocalThumbnail(artworkId, page, local));
    }

    private ThumbnailFile existingLocalThumbnail(long artworkId, int page, Path file) throws IOException {
        Path cache = thumbnailCachePath(artworkId, page, 512, false, file.toFile());
        return isFreshThumbnailCache(cache, Files.getLastModifiedTime(file)) ? new ThumbnailFile(cache, "png") : null;
    }

    public ThumbnailFile getThumbnailFile(Long artworkId, int page, int maximumEdge) throws IOException {
        return getThumbnailFile(artworkId, page, maximumEdge, false);
    }

    public ThumbnailFile getThumbnailFile(Long artworkId, int page, int maximumEdge, boolean cover) throws IOException {
        requireDatabase();
        // 有限尺寸档避免任意请求参数产生无限缓存变体；预览沿用桌面的 1600 像素预算。
        int edge = 128;
        while (edge < maximumEdge && edge < 1600) edge = Math.min(1600, edge * 2);
        var source = thumbnailSource(artworkId, page);
        if (source == null) return null;
        if (source.external()) return generateThumbnail(artworkId, page, edge, cover, source.file());
        var remote = storage.registered(source.file().toPath());
        if (remote.isPresent()) return remoteThumbnail(artworkId, page, edge, cover, remote.get(), true);
        int selectedEdge = edge;
        return storage.withFile(WorkStorageReference.file(source.file().toPath()),
                path -> generateThumbnail(artworkId, page, selectedEdge, cover, path.toFile()));
    }

    private record ThumbnailSource(File file, boolean external) {}

    private ThumbnailSource thumbnailSource(long id, int page) {
        try (var ignored = WorkFileLock.acquire(WorkType.ARTWORK, id)) {
            ArtworkRecord artwork = pixivDatabase.getArtwork(id);
            if (artwork == null || page < 0 || page >= artwork.count()) return null;
            File source = artworkFileLocator.resolveThumbnailSourceFile(artwork, page);
            return source == null ? null : new ThumbnailSource(source, artworkFileLocator.isReadOnly(artwork));
        }
    }

    private ThumbnailFile remoteThumbnail(long id, int page, int edge, boolean cover, WorkStorageReference reference,
                                          boolean generate) throws IOException {
        var metadata = storage.stat(reference);
        if (metadata.isEmpty()) return null;
        String identity = reference.location() + "\n" + reference.key().length() + ":" + reference.key() + metadata.get().version();
        Path cache = thumbnailCachePath(id, page, edge, cover, identity);
        if (Files.isRegularFile(cache) && Files.size(cache) > 0) return new ThumbnailFile(cache, "png");
        if (!generate) return null;
        return storage.withFile(reference, path -> {
            if (!storage.stat(reference).equals(metadata)) throw new IOException("Thumbnail source changed");
            var rendered = generateThumbnail(id, page, edge, cover, path.toFile(), cache);
            if (storage.stat(reference).equals(metadata)) removePreviousSources(cache);
            return rendered;
        });
    }

    private ThumbnailFile generateThumbnail(long artworkId, int page, int edge, boolean cover, File imageFile) throws IOException {
        return generateThumbnail(artworkId, page, edge, cover, imageFile, thumbnailCachePath(artworkId, page, edge, cover, imageFile));
    }

    private ThumbnailFile generateThumbnail(long artworkId, int page, int edge, boolean cover, File imageFile, Path cachePath) throws IOException {
        String writeFormat = "png";
        FileTime sourceTime = Files.getLastModifiedTime(imageFile.toPath());
        if (isFreshThumbnailCache(cachePath, sourceTime)) {
            return new ThumbnailFile(cachePath, writeFormat);
        }
        String lockKey = cachePath.getParent().toString();
        ThumbnailLock lock = thumbnailCacheLocks.compute(lockKey, (key, current) -> {
            ThumbnailLock value = current == null ? new ThumbnailLock() : current;
            value.users++;
            return value;
        });
        try {
            synchronized (lock) {
                requireDatabase();
                sourceTime = Files.getLastModifiedTime(imageFile.toPath());
                if (isFreshThumbnailCache(cachePath, sourceTime)) {
                    return new ThumbnailFile(cachePath, writeFormat);
                }
                try {
                    thumbnailGenerationSlots.acquire();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Thumbnail generation interrupted");
                }
                try {
                    requireDatabase();
                    Files.createDirectories(cachePath.getParent());
                    requireDatabase();
                    BufferedImage thumbnailImage = cover
                            ? mediaDecoder.readCover(imageFile.toPath(), edge)
                            : mediaDecoder.read(imageFile.toPath(), edge);
                    try {
                        requireDatabase();
                        Path tempPath = Files.createTempFile(cachePath.getParent(), "thumb-", "." + writeFormat);
                        try {
                            try (OutputStream out = Files.newOutputStream(tempPath)) {
                                if (!ImageIO.write(thumbnailImage, writeFormat, out)) {
                                    throw new IOException("Unsupported thumbnail format: " + writeFormat);
                                }
                            }
                            requireDatabase();
                            Files.setLastModifiedTime(tempPath, sourceTime);
                            moveReplacing(tempPath, cachePath);
                            var current = pixivDatabase.getArtwork(artworkId);
                            if (current != null && imageFile.equals(artworkFileLocator.resolveThumbnailSourceFile(current, page))) {
                                removePreviousSources(cachePath);
                            }
                        } finally {
                            Files.deleteIfExists(tempPath);
                        }
                    } finally {
                        thumbnailImage.flush();
                    }
                } finally {
                    thumbnailGenerationSlots.release();
                }
            }
        } finally {
            thumbnailCacheLocks.computeIfPresent(lockKey, (key, current) -> --current.users == 0 ? null : current);
        }
        return new ThumbnailFile(cachePath, writeFormat);
    }

    private void requireDatabase() {
        if (pixivDatabase.isUnavailable()) {
            throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
        }
    }

    Path thumbnailCachePath(Long artworkId, int page, int edge, boolean cover, File source) throws IOException {
        return thumbnailCachePath(artworkId, page, edge, cover, source.toPath().toRealPath().toString());
    }

    private Path thumbnailCachePath(long artworkId, int page, int edge, boolean cover, String version) {
        var sourceKey = UUID.nameUUIDFromBytes(version.getBytes(StandardCharsets.UTF_8));
        return RuntimeFiles.galleryThumbnailDirectory()
                .resolve(String.valueOf(artworkId))
                .resolve("p" + page + "-" + edge + (cover ? "-cover" : "-fit") + "-v4")
                .resolve(sourceKey + ".png")
                .toAbsolutePath()
                .normalize();
    }

    private void removePreviousSources(Path current) {
        try (var previous = Files.newDirectoryStream(current.getParent(), "????????-????-????-????-????????????.png")) {
            for (Path path : previous) {
                if (!path.equals(current)) Files.deleteIfExists(path);
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException busy) {
            log.debug("Could not remove an obsolete thumbnail in {}", current.getParent(), busy);
        }
    }

    private boolean isFreshThumbnailCache(Path cachePath, FileTime sourceTime) throws IOException {
        if (!Files.isRegularFile(cachePath) || Files.size(cachePath) <= 0) {
            return false;
        }
        return Files.getLastModifiedTime(cachePath).toMillis() == sourceTime.toMillis();
    }

    private void moveReplacing(Path source, Path target) throws IOException {
        requireDatabase();
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            requireDatabase();
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public File getImageFile(Long artworkId, int page, boolean allowThumbnail) {
        ArtworkRecord artwork = pixivDatabase.getArtwork(artworkId);
        if (artwork == null) return null;

        int count = artwork.count();
        if (count <= page || page < 0) return null;

        return artworkFileLocator.resolveImageFile(artwork, page, allowThumbnail);
    }

    /**
     * 数据库登记的每一页是否都有可读、非空的媒体产物，缩略图不计入。verifyFiles 判重复用此判定，
     * 软删除作品不在此校验（由调用方按 {@code deleted} 短路）。
     */
    public boolean hasArtworkFiles(ArtworkRecord artwork) {
        if (artwork == null || artwork.count() <= 0) return false;
        boolean readOnly = artworkFileLocator.isReadOnly(artwork);
        if (readOnly && !artworkFileLocator.hasCompletePageIdentity(artwork)) return false;
        if (!readOnly) {
            String directory = artworkFileLocator.resolveArtworkDirectory(artwork);
            if (!StringUtils.hasText(directory)) throw new IllegalStateException("Missing artwork directory record");
            Path path = Path.of(directory);
            if (Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                if (!artworkFileLocator.hasRemoteFiles(path)) return false;
            } else try (var entries = Files.newDirectoryStream(path)) {
                entries.iterator().hasNext();
            } catch (IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }
        for (File file : artworkFileLocator.resolveImageFiles(artwork, false)) {
            if (file == null || !IMAGE_EXTENSIONS.contains(getFileExtension(file.getName()).toLowerCase(Locale.ROOT))) {
                return false;
            }
            try {
                if (readOnly) {
                    if (!ExternalWorkFiles.hasReadableContent(file.toPath())) return false;
                } else try (var input = storage.open(WorkStorageReference.file(file.toPath()))) {
                    if (input.read() < 0) return false;
                }
            } catch (IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }
        return true;
    }

    public static File findFileByName(String directoryPath, String fileName) {
        return ArtworkFileLocator.findFileByName(directoryPath, fileName);
    }

    private String getFileExtension(String url) {
        if (!StringUtils.hasText(url)) return "jpg";
        String[] parts = url.split("\\.");
        return parts.length > 1 ? parts[parts.length - 1] : "jpg";
    }
}
