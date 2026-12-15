package top.sywyar.pixivdownload.core.download;

import top.sywyar.pixivdownload.core.asset.storage.WorkStorageTestFixture;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.asset.artwork.ArtworkFileLocator;
import top.sywyar.pixivdownload.core.asset.ImageThumbnailScaler;
import top.sywyar.pixivdownload.core.db.ArtworkRecord;
import top.sywyar.pixivdownload.core.db.PixivDatabase;

import java.io.File;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutionException;
import top.sywyar.pixivdownload.core.database.DatabaseUnavailableException;
import javax.imageio.ImageIO;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ArtworkFileService 单元测试")
@org.junit.jupiter.api.Tag("process")
class ArtworkFileServiceTest {

    @TempDir
    Path tempDir;

    @org.junit.jupiter.api.AfterEach
    void cleanDirectory() throws IOException {
        top.sywyar.pixivdownload.testsupport.TestDirectoryCleanup.delete(tempDir);
    }

    @Test
    @DisplayName("大图生成画廊缓存且保留原文件")
    void cachesLargeThumbnailWithoutChangingSource() throws Exception {
        Path source = tempDir.resolve("large.png");
        ImageIO.write(new BufferedImage(6192, 5929, BufferedImage.TYPE_BYTE_GRAY), "png", source.toFile());
        byte[] original = Files.readAllBytes(source);
        var database = mock(PixivDatabase.class);
        var locator = mock(ArtworkFileLocator.class);
        var artwork = mock(ArtworkRecord.class);
        when(database.getArtwork(119L)).thenReturn(artwork);
        when(artwork.count()).thenReturn(1);
        when(locator.resolveThumbnailSourceFile(artwork, 0)).thenReturn(source.toFile());

        try (var runtime = mockStatic(RuntimeFiles.class)) {
            runtime.when(RuntimeFiles::galleryThumbnailDirectory).thenReturn(tempDir.resolve("thumbnails"));
            var service = new ArtworkFileService(database, locator,
                    new top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaDecoder(
                            mock(top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner.class), JsonMapper.builderWithJackson2Defaults().build()), WorkStorageTestFixture.local());
            assertThat(service.existingThumbnail(119L, 0)).isNull();
            assertThat(Files.exists(tempDir.resolve("thumbnails"))).isFalse();
            var result = service.getThumbnailFile(119L, 0);
            assertThat(service.existingThumbnail(119L, 0)).isEqualTo(result);
            BufferedImage thumbnail = ImageIO.read(result.path().toFile());
            assertThat(thumbnail.getWidth()).isEqualTo(512);
            assertThat(thumbnail.getHeight()).isEqualTo(490);
            assertThat(service.getThumbnailFile(119L, 0)).isEqualTo(result);
            assertThat(Files.getLastModifiedTime(result.path())).isEqualTo(Files.getLastModifiedTime(source));
            var small = service.getThumbnailFile(119L, 0, 150);
            assertThat(ImageIO.read(small.path().toFile()).getWidth()).isEqualTo(256);
            assertThat(service.getThumbnailFile(119L, 0, 200)).isEqualTo(small);
            var large = service.getThumbnailFile(119L, 0, Integer.MAX_VALUE);
            assertThat(ImageIO.read(large.path().toFile()).getWidth()).isEqualTo(1600);
            assertThat(small.path()).isNotEqualTo(large.path());
            Files.setLastModifiedTime(result.path(), java.nio.file.attribute.FileTime.fromMillis(0));
            assertThat(service.existingThumbnail(119L, 0)).isNull();
        }
        assertThat(Files.readAllBytes(source)).containsExactly(original);
    }

    @Test
    @DisplayName("四张透明大图并发生成预览时仍能在有界堆中完成")
    void boundsConcurrentLargePreviewMemory() throws Exception {
        Path source = tempDir.resolve("large-alpha.png");
        BufferedImage original = new BufferedImage(6192, 5929, BufferedImage.TYPE_4BYTE_ABGR);
        ImageIO.write(original, "png", source.toFile());
        original.flush();
        Path log = tempDir.resolve("preview-memory.log");
        Path javaExecutable = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        Process process = new ProcessBuilder(javaExecutable.toString(), "-Xmx256m", "-cp",
                System.getProperty("java.class.path"), PreviewMemoryProbe.class.getName(), source.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).withFailMessage(Files.readString(log, java.nio.charset.StandardCharsets.UTF_8)).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }

    public static class PreviewMemoryProbe {
        public static void main(String[] args) throws Exception {
            top.sywyar.pixivdownload.common.Utf8ConsoleStreams.install();
            var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
            var start = new java.util.concurrent.CountDownLatch(1);
            try {
                var jobs = new java.util.ArrayList<java.util.concurrent.Future<?>>();
                for (int index = 0; index < 4; index++) jobs.add(pool.submit(() -> {
                    try {
                        start.await();
                        BufferedImage image = ImageThumbnailScaler.scale(Path.of(args[0]), 1600, 1600);
                        if (image.getWidth() != 1600 || image.getHeight() != 1532
                                || image.getRGB(0, 0) != 0xffffffff) throw new AssertionError("Invalid preview");
                        image.flush();
                    } catch (Exception e) { throw new RuntimeException(e); }
                }));
                start.countDown();
                for (var job : jobs) job.get();
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void directoryCorrectionReplacesEqualTimestampThumbnailInEveryRequestedSize() throws Exception {
        Path first = Files.createDirectory(tempDir.resolve("first")).resolve("p0.jpg");
        Path second = Files.createDirectory(tempDir.resolve("second")).resolve("p0.jpg");
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "jpeg", first.toFile());
        ImageIO.write(new BufferedImage(12, 10, BufferedImage.TYPE_INT_RGB), "jpeg", second.toFile());
        Files.setLastModifiedTime(second, Files.getLastModifiedTime(first));
        var db = mock(PixivDatabase.class);
        var locator = mock(ArtworkFileLocator.class);
        var artwork = mock(ArtworkRecord.class);
        when(db.getArtwork(42L)).thenReturn(artwork);
        when(artwork.count()).thenReturn(1);
        when(locator.resolveThumbnailSourceFile(artwork, 0)).thenReturn(first.toFile());
        var decoder = new top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaDecoder(
                mock(top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner.class), JsonMapper.shared());
        var service = new ArtworkFileService(db, locator, decoder, WorkStorageTestFixture.local());
        try (var runtime = mockStatic(RuntimeFiles.class)) {
            runtime.when(RuntimeFiles::galleryThumbnailDirectory).thenReturn(tempDir.resolve("cache"));
            var old = service.getThumbnailFile(42L, 0);
            var cover = service.getThumbnailFile(42L, 0, 256, true);
            when(locator.resolveThumbnailSourceFile(artwork, 0)).thenReturn(second.toFile());
            assertThat(service.existingThumbnail(42L, 0)).isNull();
            var updated = service.getThumbnailFile(42L, 0);
            var updatedCover = service.getThumbnailFile(42L, 0, 256, true);
            assertThat(ImageIO.read(updated.path().toFile()).getWidth()).isEqualTo(12);
            assertThat(ImageIO.read(updatedCover.path().toFile()).getWidth()).isEqualTo(10);
            assertThat(service.existingThumbnail(42L, 0)).isEqualTo(updated);
            assertThat(old.path()).doesNotExist();
            assertThat(cover.path()).doesNotExist();
        }
    }

    @Test void doesNotReuseRemoteThumbnailsAcrossObjectsWithTheSameVersion() throws Exception {
        var db = mock(PixivDatabase.class);
        var locator = mock(ArtworkFileLocator.class);
        var artwork = mock(ArtworkRecord.class);
        var storage = mock(top.sywyar.pixivdownload.core.asset.storage.WorkStorageAccess.class);
        var logical = tempDir.resolve("page.jpg");
        when(db.getArtwork(42L)).thenReturn(artwork);
        when(artwork.count()).thenReturn(1);
        when(locator.resolveThumbnailSourceFile(artwork, 0)).thenReturn(logical.toFile());
        var service = new ArtworkFileService(db, locator, new top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaDecoder(
                mock(top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner.class), JsonMapper.shared()), storage);
        try (var runtime = mockStatic(RuntimeFiles.class)) {
            runtime.when(RuntimeFiles::galleryThumbnailDirectory).thenReturn(tempDir.resolve("cache"));
            for (int i = 0; i < 3; i++) {
                var ref = new top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference(
                        java.net.URI.create(i < 2 ? "test://first" : "test://second"), i == 0 ? "a.jpg" : "b.jpg");
                var local = tempDir.resolve("render-" + i + ".jpg");
                int width = 16 + i;
                ImageIO.write(new BufferedImage(width, 12, BufferedImage.TYPE_INT_RGB), "jpeg", local.toFile());
                when(storage.registered(logical)).thenReturn(java.util.Optional.of(ref));
                when(storage.stat(ref)).thenReturn(java.util.Optional.of(
                        new top.sywyar.pixivdownload.core.asset.storage.WorkStorageMetadata(Files.size(local), "1")));
                when(storage.withFile(org.mockito.ArgumentMatchers.eq(ref), org.mockito.ArgumentMatchers.any()))
                        .thenAnswer(call -> call.<top.sywyar.pixivdownload.core.asset.storage.WorkStorageRead.FileAction<?>>getArgument(1).apply(local));
                if (i > 0) assertThat(service.existingThumbnail(42L, 0)).isNull();
                var thumbnail = service.getThumbnailFile(42L, 0);
                assertThat(ImageIO.read(thumbnail.path().toFile()).getWidth()).isEqualTo(width);
                assertThat(service.existingThumbnail(42L, 0)).isEqualTo(thumbnail);
            }
        }
    }

    // ========== findFileByName ==========

    @Test
    @DisplayName("旧缓存不复用，JPEG 源不重复有损压缩，方形封面与完整预览各自缓存")
    void refreshesLegacyCacheWithoutRecompressingJpeg() throws Exception {
        Path source = tempDir.resolve("source.jpg");
        BufferedImage original = new BufferedImage(80, 240, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 240; y++) {
            for (int x = 0; x < 80; x++) original.setRGB(x, y, (x * 3 << 16) | y << 8 | (x + y) % 256);
        }
        ImageIO.write(original, "jpg", source.toFile());
        var database = mock(PixivDatabase.class);
        var locator = mock(ArtworkFileLocator.class);
        var artwork = mock(ArtworkRecord.class);
        when(database.getArtwork(42L)).thenReturn(artwork);
        when(artwork.count()).thenReturn(1);
        when(locator.resolveThumbnailSourceFile(artwork, 0)).thenReturn(source.toFile());
        Path directory = tempDir.resolve("thumbnails");
        Path legacy = directory.resolve("42/p0-512.jpg");
        Files.createDirectories(legacy.getParent());
        Files.writeString(legacy, "old thumbnail", java.nio.charset.StandardCharsets.UTF_8);
        try (var runtime = mockStatic(RuntimeFiles.class)) {
            runtime.when(RuntimeFiles::galleryThumbnailDirectory).thenReturn(directory);
            var service = new ArtworkFileService(database, locator,
                    new top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaDecoder(
                            mock(top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner.class), JsonMapper.builderWithJackson2Defaults().build()), WorkStorageTestFixture.local());
            assertThat(service.existingThumbnail(42L, 0)).isNull();
            var fit = service.getThumbnailFile(42L, 0);
            assertThat(fit.path()).isNotEqualTo(legacy);
            assertThat(fit.extension()).isEqualTo("png");
            BufferedImage decoded = ImageIO.read(source.toFile());
            BufferedImage preview = ImageIO.read(fit.path().toFile());
            assertThat(preview.getRGB(0, 0, 80, 240, null, 0, 80))
                    .containsExactly(decoded.getRGB(0, 0, 80, 240, null, 0, 80));
            var cover = service.getThumbnailFile(42L, 0, 512, true);
            assertThat(cover.path()).isNotEqualTo(fit.path());
            assertThat(ImageIO.read(cover.path().toFile()).getHeight()).isEqualTo(80);
            assertThat(service.getThumbnailFile(42L, 0, 512, true)).isEqualTo(cover);
            assertThat(service.existingThumbnail(42L, 0)).isEqualTo(fit);
        }
        assertThat(Files.readString(legacy, java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("old thumbnail");
    }

    @Test
    @DisplayName("WebP 封面读取原媒体首帧，不复用旧 JPEG 伴随图")
    void decodesOriginalWebpInsteadOfLegacyCompanion() throws Exception {
        Path source = tempDir.resolve("animation.webp");
        try (var input = getClass().getResourceAsStream("/images/gradient-animated.webp")) {
            Files.copy(input, source);
        }
        Path companion = tempDir.resolve("animation_thumb.jpg");
        ImageIO.write(new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB), "jpg", companion.toFile());
        var database = mock(PixivDatabase.class);
        var locator = mock(ArtworkFileLocator.class);
        var artwork = mock(ArtworkRecord.class);
        when(database.getArtwork(42L)).thenReturn(artwork);
        when(artwork.count()).thenReturn(1);
        when(locator.resolveThumbnailSourceFile(artwork, 0)).thenReturn(source.toFile());
        try (var runtime = mockStatic(RuntimeFiles.class)) {
            runtime.when(RuntimeFiles::galleryThumbnailDirectory).thenReturn(tempDir.resolve("thumbs"));
            var service = new ArtworkFileService(database, locator,
                    new top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaDecoder(
                            mock(top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner.class), JsonMapper.builderWithJackson2Defaults().build()), WorkStorageTestFixture.local());
            var file = service.getThumbnailFile(42L, 0, 256, true);
            BufferedImage cover = ImageIO.read(file.path().toFile());
            assertThat(cover.getWidth()).isEqualTo(256);
            assertThat(cover.getHeight()).isEqualTo(256);
            assertThat(cover.getRGB(128, 128) & 255).isBetween(115, 140);
        }
    }

    @Test
    @DisplayName("冷缓存生成共用并发预算，命中不排队，中断与失败释放等待资源")
    void boundsColdGenerationWithoutBlockingCacheHits() throws Exception {
        Path source = tempDir.resolve("source.png");
        ImageIO.write(new BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB), "png", source.toFile());
        var database = mock(PixivDatabase.class);
        var locator = mock(ArtworkFileLocator.class);
        var artwork = mock(ArtworkRecord.class);
        when(database.getArtwork(anyLong())).thenReturn(artwork);
        when(artwork.count()).thenReturn(1);
        when(locator.resolveThumbnailSourceFile(artwork, 0)).thenReturn(source.toFile());
        var runner = mock(top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner.class);
        org.mockito.Mockito.doThrow(new IOException("fixture fallback")).when(runner).run(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), anyLong(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        var service = new ArtworkFileService(database, locator,
                new top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaDecoder(runner, JsonMapper.builderWithJackson2Defaults().build()), WorkStorageTestFixture.local());
        Path cache = tempDir.resolve("thumbnails");
        int capacity = ArtworkFileService.MAX_CONCURRENT_THUMBNAILS;
        var started = new CountDownLatch(capacity);
        var release = new CountDownLatch(1);
        var waiting = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var entered = new AtomicInteger();
        var pool = Executors.newFixedThreadPool(capacity + 2);
        try (var runtime = mockStatic(RuntimeFiles.class)) {
            runtime.when(RuntimeFiles::galleryThumbnailDirectory).thenReturn(cache);
            var warm = service.getThumbnailFile(99L, 0);
            var jobs = new ArrayList<Future<?>>();
            for (long id = 0; id < capacity; id++) {
                long artworkId = id;
                jobs.add(pool.submit(() -> {
                    try (var files = mockStatic(RuntimeFiles.class);
                         var decoder = mockStatic(ImageThumbnailScaler.class, CALLS_REAL_METHODS)) {
                        files.when(RuntimeFiles::galleryThumbnailDirectory).thenReturn(cache);
                        decoder.when(() -> ImageThumbnailScaler.scale(source, 512, 512)).thenAnswer(call -> {
                            entered.incrementAndGet();
                            started.countDown();
                            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                            return call.callRealMethod();
                        });
                        return service.getThumbnailFile(artworkId, 0);
                    }
                }));
            }
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            jobs.add(pool.submit(() -> {
                try (var files = mockStatic(RuntimeFiles.class);
                     var decoder = mockStatic(ImageThumbnailScaler.class)) {
                    files.when(RuntimeFiles::galleryThumbnailDirectory).thenReturn(cache);
                    var result = service.getThumbnailFile(0L, 0);
                    decoder.verifyNoInteractions();
                    return result;
                }
            }));
            Future<?> cancelled = pool.submit(() -> {
                try (var files = mockStatic(RuntimeFiles.class)) {
                    // 等作品文件锁释放后再取消，避免提前中断源文件查询。
                    files.when(RuntimeFiles::galleryThumbnailDirectory).thenAnswer(call -> {
                        waiting.countDown();
                        return cache;
                    });
                    try {
                        service.getThumbnailFile(50L, 0);
                        throw new AssertionError("Cancelled request generated a thumbnail");
                    } catch (InterruptedIOException expected) {
                        assertThat(Thread.currentThread().isInterrupted()).isTrue();
                        interrupted.countDown();
                    }
                }
                return null;
            });
            assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(service.getThumbnailFile(99L, 0)).isEqualTo(warm);
            cancelled.cancel(true);
            assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(entered.get()).isEqualTo(capacity);
            release.countDown();
            for (var job : jobs) job.get(10, TimeUnit.SECONDS);
            try (var decoder = mockStatic(ImageThumbnailScaler.class)) {
                decoder.when(() -> ImageThumbnailScaler.scale(source, 512, 512)).thenThrow(new IOException("fixture"));
                for (long id = 100; id < 100 + capacity; id++) {
                    long artworkId = id;
                    assertThatThrownBy(() -> service.getThumbnailFile(artworkId, 0)).isInstanceOf(IOException.class);
                }
            }
            Future<?> recovered = pool.submit(() -> {
                try (var files = mockStatic(RuntimeFiles.class)) {
                    files.when(RuntimeFiles::galleryThumbnailDirectory).thenReturn(cache);
                    return service.getThumbnailFile(50L, 0);
                }
            });
            assertThat(recovered.get(5, TimeUnit.SECONDS)).isNotNull();
            try (var paths = Files.walk(cache)) {
                assertThat(paths.noneMatch(file -> file.getFileName().toString().startsWith("thumb-"))).isTrue();
            }
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    @DisplayName("缩略图等待锁或并发额度时失去数据库：不继续解码或替换原缓存")
    void stopsWaitingThumbnailsWhenDatabaseIsLost(boolean sameArtwork) throws Exception {
        Path source = Files.writeString(tempDir.resolve("source.png"), "original image");
        Path cache = tempDir.resolve("thumbnails");
        var database = mock(PixivDatabase.class);
        var locator = mock(ArtworkFileLocator.class);
        var artwork = mock(ArtworkRecord.class);
        var decoder = mock(top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaDecoder.class);
        AtomicBoolean unavailable = new AtomicBoolean();
        when(database.isUnavailable()).thenAnswer(ignored -> unavailable.get());
        when(database.getArtwork(anyLong())).thenReturn(artwork);
        when(artwork.count()).thenReturn(1);
        int active = sameArtwork ? 1 : ArtworkFileService.MAX_CONCURRENT_THUMBNAILS;
        var decoding = new CountDownLatch(active);
        var release = new CountDownLatch(1);
        var waiting = new CountDownLatch(1);
        var lookups = new AtomicInteger();
        when(locator.resolveThumbnailSourceFile(artwork, 0)).thenAnswer(ignored -> {
            if (lookups.incrementAndGet() > active) waiting.countDown();
            return source.toFile();
        });
        when(decoder.read(source, 512)).thenAnswer(ignored -> {
            decoding.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        });
        var service = new ArtworkFileService(database, locator, decoder, WorkStorageTestFixture.local());
        var pool = Executors.newFixedThreadPool(active + 1);
        var jobs = new ArrayList<Future<?>>();
        var existing = new ArrayList<Path>();
        try {
            for (int index = 0; index <= active; index++) {
                long id = sameArtwork ? 0L : index;
                Path prior;
                try (var runtime = mockStatic(RuntimeFiles.class)) {
                    runtime.when(RuntimeFiles::galleryThumbnailDirectory).thenReturn(cache);
                    prior = service.thumbnailCachePath(id, 0, 512, false, source.toFile());
                }
                Files.createDirectories(prior.getParent());
                Files.writeString(prior, "prior thumbnail");
                Files.setLastModifiedTime(prior, java.nio.file.attribute.FileTime.fromMillis(0));
                existing.add(prior);
                jobs.add(pool.submit(() -> {
                    try (var files = mockStatic(RuntimeFiles.class)) {
                        files.when(RuntimeFiles::galleryThumbnailDirectory).thenReturn(cache);
                        return service.getThumbnailFile(id, 0);
                    }
                }));
                if (index == active - 1) assertThat(decoding.await(10, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(waiting.await(10, TimeUnit.SECONDS)).isTrue();
            unavailable.set(true);
            release.countDown();
            for (var job : jobs) {
                assertThatThrownBy(() -> job.get(10, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(DatabaseUnavailableException.class);
            }
            org.mockito.Mockito.verify(decoder, org.mockito.Mockito.times(active)).read(source, 512);
            assertThat(Files.readString(source)).isEqualTo("original image");
            for (Path prior : existing) assertThat(Files.readString(prior)).isEqualTo("prior thumbnail");
            try (var files = Files.walk(cache)) {
                assertThat(files.noneMatch(path -> path.getFileName().toString().startsWith("thumb-"))).isTrue();
            }
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Nested
    @DisplayName("findFileByName")
    class FindFileByNameTests {

        @Test
        @DisplayName("目录不存在时应返回 null")
        void shouldReturnNullWhenDirectoryNotExists() {
            File result = ArtworkFileService.findFileByName("/non/existent/path", "test");
            assertThat(result).isNull();
        }
    }
}
