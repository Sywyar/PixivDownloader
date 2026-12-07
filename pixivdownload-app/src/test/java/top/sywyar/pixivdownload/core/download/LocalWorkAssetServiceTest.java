package top.sywyar.pixivdownload.core.download;

import top.sywyar.pixivdownload.core.asset.storage.WorkFileOperations;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageTestFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.asset.StagedFileDeletion;
import top.sywyar.pixivdownload.core.asset.StagedFileDeletion.UnsafeDeletionPathException;
import top.sywyar.pixivdownload.core.asset.artwork.ArtworkFileLocator;
import top.sywyar.pixivdownload.core.db.ArtworkRecord;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.core.metadata.novel.NovelMetadataRepository;
import top.sywyar.pixivdownload.core.metadata.novel.NovelMetadataRow;
import top.sywyar.pixivdownload.core.work.model.LocalWorkAsset;
import top.sywyar.pixivdownload.core.work.model.WorkAssetFile;
import top.sywyar.pixivdownload.core.work.model.WorkType;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LocalWorkAssetServiceTest {
    @org.junit.jupiter.api.AfterEach
    void closeFileOperationTestDatabases() { top.sywyar.pixivdownload.core.asset.FileOperationTestSupport.close(); }


    @TempDir
    Path tempDir;

    private ArtworkFileService artworkFileService;
    private ArtworkFileLocator artworkFileLocator;
    private PixivDatabase pixivDatabase;
    private NovelMetadataRepository novelMetadataRepository;
    private DownloadConfig downloadConfig;
    private top.sywyar.pixivdownload.core.asset.DownloadDirectories directories;
    private LocalWorkAssetService service;

    @BeforeEach
    void setUp() {
        // 小说删除经真实 StagedFileDeletion 走原子删除，暂存目录指向临时 data 目录避免污染工作目录
        System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, tempDir.resolve("rt-data").toString());
        artworkFileService = mock(ArtworkFileService.class);
        artworkFileLocator = mock(ArtworkFileLocator.class);
        pixivDatabase = mock(PixivDatabase.class);
        novelMetadataRepository = mock(NovelMetadataRepository.class);
        downloadConfig = mock(DownloadConfig.class);
        directories = mock(top.sywyar.pixivdownload.core.asset.DownloadDirectories.class);
        service = new LocalWorkAssetService(artworkFileService, artworkFileLocator, pixivDatabase,
                novelMetadataRepository, downloadConfig, TestI18nBeans.appMessages(),
                new StagedFileDeletion(TestI18nBeans.appMessages(), top.sywyar.pixivdownload.core.asset.FileOperationTestSupport.journal()), org.mockito.Mockito.mock(top.sywyar.pixivdownload.core.asset.ExternalWorkFiles.class),
                directories, WorkStorageTestFixture.local());
    }

    @AfterEach
    void clearStagingDirectoryProperty() {
        System.clearProperty(RuntimeFiles.DATA_DIR_PROPERTY);
    }

    private static ArtworkRecord artwork(long artworkId, int count) {
        return new ArtworkRecord(artworkId, "title", "folder/" + artworkId, count, "jpg",
                1000L, false, null, null, 0, false, 1L, null);
    }

    @Test
    @DisplayName("thumbnail 委托 ArtworkFileService 缩略图缓存并映射为 WorkAssetFile")
    void thumbnailDelegatesToThumbnailCache() throws Exception {
        Path cachePath = Path.of("data", "gallery_thumbs", "42", "p1.jpg");
        when(artworkFileService.getThumbnailFile(42L, 1))
                .thenReturn(new ArtworkFileService.ThumbnailFile(cachePath, "jpg"));

        Optional<WorkAssetFile> thumbnail = service.thumbnail(WorkType.ARTWORK, 42L, 1);

        assertTrue(thumbnail.isPresent());
        assertEquals(new WorkAssetFile(1, cachePath, "jpg"), thumbnail.get());
    }

    @Test
    @DisplayName("thumbnail 将预览尺寸传给缓存实现")
    void thumbnailPassesRequestedSize() throws Exception {
        Path cachePath = tempDir.resolve("p0-256.jpg");
        when(artworkFileService.getThumbnailFile(42L, 0, 200))
                .thenReturn(new ArtworkFileService.ThumbnailFile(cachePath, "jpg"));
        assertEquals(new WorkAssetFile(0, cachePath, "jpg"),
                service.thumbnail(WorkType.ARTWORK, 42L, 0, 200).orElseThrow());
    }

    @Test
    @DisplayName("thumbnail 缩略图不可得时返回 empty")
    void thumbnailReturnsEmptyWhenUnavailable() throws Exception {
        when(artworkFileService.getThumbnailFile(42L, 0)).thenReturn(null);

        assertTrue(service.thumbnail(WorkType.ARTWORK, 42L, 0).isEmpty());
    }

    @Test
    @DisplayName("rawFile 委托原图定位并从文件名导出小写扩展名")
    void rawFileDelegatesToImageFile() {
        File imageFile = new File("folder/42", "42_p0.PNG");
        when(artworkFileService.getImageFile(42L, 0, false)).thenReturn(imageFile);

        Optional<WorkAssetFile> raw = service.rawFile(WorkType.ARTWORK, 42L, 0);

        assertTrue(raw.isPresent());
        assertEquals(new WorkAssetFile(0, imageFile.toPath(), "png"), raw.get());
    }

    @Test
    @DisplayName("rawFile 原图缺失时返回 empty")
    void rawFileReturnsEmptyWhenMissing() {
        assertTrue(service.rawFile(WorkType.ARTWORK, 42L, 3).isEmpty());
    }

    @Test
    @DisplayName("deleteLocalFiles 透传 ArtworkFileLocator 的文件层清理结果")
    void deleteLocalFilesDelegatesFileCleanupResult() {
        ArtworkRecord record = artwork(42L, 2);
        when(pixivDatabase.getArtwork(42L)).thenReturn(record);
        when(artworkFileLocator.deleteArtworkFiles(org.mockito.ArgumentMatchers.eq(record), org.mockito.ArgumentMatchers.any())).thenReturn(true);

        assertTrue(service.deleteLocalFiles(WorkType.ARTWORK, 42L));

        when(artworkFileLocator.deleteArtworkFiles(org.mockito.ArgumentMatchers.eq(record), org.mockito.ArgumentMatchers.any())).thenReturn(false);

        assertFalse(service.deleteLocalFiles(WorkType.ARTWORK, 42L));
    }

    @Test
    @DisplayName("deleteLocalFiles 无下载记录时视为无事可做（透传 locator 对 null 的语义）")
    void deleteLocalFilesTreatsMissingRecordAsNoOp() {
        when(pixivDatabase.getArtwork(404L)).thenReturn(null);
        when(artworkFileLocator.deleteArtworkFiles(org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.any())).thenReturn(true);

        assertTrue(service.deleteLocalFiles(WorkType.ARTWORK, 404L));
    }

    @Test
    @DisplayName("findAsset 作品无下载记录时返回 empty")
    void findAssetReturnsEmptyWhenRecordMissing() {
        when(pixivDatabase.getArtwork(404L)).thenReturn(null);

        assertTrue(service.findAsset(WorkType.ARTWORK, 404L).isEmpty());
    }

    @Test
    @DisplayName("findAsset 汇总作品目录、声明页数与磁盘上存在的页文件（缺页跳过）")
    void findAssetCollectsDirectoryAndExistingPages() {
        ArtworkRecord record = artwork(42L, 3);
        File page0 = new File("folder/42", "42_p0.jpg");
        File page2 = new File("folder/42", "42_p2.webp");
        when(pixivDatabase.getArtwork(42L)).thenReturn(record);
        when(artworkFileLocator.resolveArtworkDirectory(record)).thenReturn("folder/42");
        when(artworkFileLocator.resolveImageFiles(record, false)).thenReturn(java.util.Arrays.asList(page0, null, page2));

        Optional<LocalWorkAsset> asset = service.findAsset(WorkType.ARTWORK, 42L);

        assertTrue(asset.isPresent());
        assertEquals(WorkType.ARTWORK, asset.get().workType());
        assertEquals(42L, asset.get().workId());
        assertEquals(Path.of("folder", "42"), asset.get().directory());
        assertEquals(3, asset.get().pageCount());
        assertEquals(List.of(
                new WorkAssetFile(0, page0.toPath(), "jpg"),
                new WorkAssetFile(2, page2.toPath(), "webp")), asset.get().files());
    }

    @Test
    @DisplayName("findAsset 下载记录目录为空（污染行）时 directory 为 null、页文件为空")
    void findAssetHandlesBlankDirectory() {
        ArtworkRecord record = artwork(42L, 1);
        when(pixivDatabase.getArtwork(42L)).thenReturn(record);
        when(artworkFileLocator.resolveArtworkDirectory(record)).thenReturn(" ");
        when(artworkFileLocator.resolveImageFiles(record, false)).thenReturn(java.util.Arrays.asList((File) null));

        Optional<LocalWorkAsset> asset = service.findAsset(WorkType.ARTWORK, 42L);

        assertTrue(asset.isPresent());
        assertNull(asset.get().directory());
        assertEquals(1, asset.get().pageCount());
        assertTrue(asset.get().files().isEmpty());
    }

    @Nested
    @DisplayName("小说侧（novel-{id} 独占目录语义）")
    class NovelAssetTests {

        @Test
        void refusedDeletionLogsOnlyNovelIdAndControlledReason() throws Exception {
            Path dir = Files.createDirectory(tempDir.resolve("private-directory"));
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), null, null));
            var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(LocalWorkAssetService.class);
            var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
            events.start();
            logger.addAppender(events);
            try {
                assertThrows(UnsafeDeletionPathException.class, () -> service.deleteLocalFiles(WorkType.NOVEL, 7L));
                org.assertj.core.api.Assertions.assertThat(events.list).singleElement().satisfies(event -> {
                    org.assertj.core.api.Assertions.assertThat(event.getFormattedMessage())
                            .contains("novel 7", "DIRECTORY_NOT_EXCLUSIVE")
                            .doesNotContain(dir.toString(), dir.getFileName().toString());
                    assertNull(event.getThrowableProxy());
                });
            } finally {
                logger.detachAppender(events);
                events.stop();
            }
        }

        @Test
        void remoteOnlyNovelWithInventoryUsesAnExistenceCheckBeforeDeletion() {
            Path dir = tempDir.resolve("novel-7");
            var files = List.of(dir.resolve("saved.txt"), dir.resolve("embed_9.png"));
            var workFiles = mock(WorkFileOperations.class);
            var remoteService = new LocalWorkAssetService(artworkFileService, artworkFileLocator, pixivDatabase,
                    novelMetadataRepository, downloadConfig, TestI18nBeans.appMessages(), workFiles,
                    mock(top.sywyar.pixivdownload.core.asset.ExternalWorkFiles.class), directories, WorkStorageTestFixture.local());
            Runnable commit = mock(Runnable.class);
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), null, null));
            when(novelMetadataRepository.storageFiles(7L, dir)).thenReturn(files);
            when(workFiles.hasRegisteredBelow(dir)).thenReturn(true);
            when(workFiles.deleteAtomically(files, commit)).thenReturn(true);

            assertTrue(remoteService.deleteLocalFiles(WorkType.NOVEL, 7L, commit));

            verify(workFiles).deleteAtomically(files, commit);
            verify(workFiles, never()).registeredBelow(dir);
        }

        @Test
        void migratedNovelOwnsItsSidecarWithoutExposingItOrConsumingNeighbours() throws Exception {
            Path dir = novelDir(7L);
            Path body = Files.writeString(dir.resolve("saved.txt"), "body");
            Path sidecar = Files.writeString(dir.resolve("7.meta.json"), "{}");
            Path notes = Files.writeString(dir.resolve("notes.txt"), "user notes");
            Path empty = Files.createDirectory(dir.resolve("user-directory"));
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
            when(novelMetadataRepository.getFileBaseName(7L)).thenReturn("saved");
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), null, null));
            var files = List.of(body, sidecar);
            assertEquals(java.util.Set.copyOf(files), java.util.Set.copyOf(service.migrationSources(WorkType.NOVEL, 7)));
            service.recordNovelMigration(7, files);
            org.mockito.Mockito.verify(novelMetadataRepository).replaceStorageFiles(7, dir, files);
            when(novelMetadataRepository.storageFiles(7, dir)).thenReturn(files);
            assertEquals(List.of(new WorkAssetFile(0, body, "txt")), service.findAsset(WorkType.NOVEL, 7).orElseThrow().files());
            assertEquals(files, service.archiveSources(WorkType.NOVEL, 7));
            assertTrue(service.deleteLocalFiles(WorkType.NOVEL, 7));
            assertFalse(Files.exists(sidecar));
            assertFalse(Files.exists(body));
            assertTrue(Files.isDirectory(empty));
            assertEquals("user notes", Files.readString(notes));
        }

        @Test
        void newAndRepeatedNovelPublicationsKeepTheActualOutputNames() throws Exception {
            Path dir = novelDir(7L);
            Path body = dir.resolve("saved.txt");
            Path epub = dir.resolve("saved.epub");
            Path staging = Files.createDirectories(tempDir.resolve("staging"));
            var record = novel(7L, dir.toString(), null, null);
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
            service.publishFiles(WorkType.NOVEL, 7, java.util.Map.of(body, Files.writeString(staging.resolve("body"), "text")),
                    () -> when(novelMetadataRepository.getNovel(7)).thenReturn(record));
            org.mockito.Mockito.verify(novelMetadataRepository).replaceStorageFiles(7, dir, java.util.Set.of(body));
            when(novelMetadataRepository.storageFiles(7, dir)).thenReturn(List.of(body));
            Files.writeString(dir.resolve("notes.txt"), "user notes");
            service.publishFiles(WorkType.NOVEL, 7, java.util.Map.of(epub, Files.writeString(staging.resolve("epub"), "book")), () -> {});
            org.mockito.Mockito.verify(novelMetadataRepository).replaceStorageFiles(7, dir, java.util.Set.of(body, epub));
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
        void publishingToAnotherDirectoryRetiresOnlyOwnedRemoteObjects(boolean hasInventory) throws Exception {
            Path oldDir = novelDir(7);
            Path remoteBody = oldDir.resolve("old.txt");
            Path otherObject = oldDir.resolve("unowned.txt");
            Path local = Files.writeString(oldDir.resolve("local.txt"), "local");
            Path newDir = Files.createDirectories(tempDir.resolve("other/novel-7"));
            Path newFile = newDir.resolve("new.txt");
            var writes = java.util.Map.of(newFile, Files.writeString(tempDir.resolve("staged"), "new text"));
            var operations = mock(top.sywyar.pixivdownload.core.asset.storage.WorkFileOperations.class);
            when(operations.registeredBelow(oldDir)).thenReturn(List.of(remoteBody, otherObject));
            when(operations.registered(remoteBody)).thenReturn(true);
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
            var current = new java.util.concurrent.atomic.AtomicReference<>(novel(7, oldDir.toString(), null, null));
            when(novelMetadataRepository.getNovel(7)).thenAnswer(ignored -> current.get());
            when(novelMetadataRepository.storageFiles(7, oldDir)).thenReturn(hasInventory ? List.of(remoteBody, local) : List.of());
            var scoped = new LocalWorkAssetService(artworkFileService, artworkFileLocator, pixivDatabase,
                    novelMetadataRepository, downloadConfig, TestI18nBeans.appMessages(), operations,
                    mock(top.sywyar.pixivdownload.core.asset.ExternalWorkFiles.class), directories, WorkStorageTestFixture.local());
            var retired = hasInventory ? java.util.Set.of(remoteBody) : java.util.Set.of(remoteBody, otherObject);
            org.mockito.Mockito.doAnswer(call -> { call.<Runnable>getArgument(2).run(); return null; })
                    .when(operations).changeFiles(org.mockito.Mockito.eq(writes), org.mockito.Mockito.argThat(paths -> java.util.Set.copyOf(paths).equals(retired)),
                            org.mockito.Mockito.any());
            scoped.publishFiles(WorkType.NOVEL, 7, writes, () -> current.set(novel(7, newDir.toString(), null, null)));
            org.mockito.Mockito.verify(novelMetadataRepository).replaceStorageFiles(7, newDir, java.util.Set.of(newFile));
            org.mockito.Mockito.verify(directories).reserveNovelDeletion(7, oldDir);
            assertEquals("local", Files.readString(local));
        }

        @Test
        @DisplayName("小说完整性检查正文和登记图片，沿用下载时名称，不以封面或旧产物代替正文")
        void checksBodyAndRegisteredResources() throws Exception {
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
            Path dir = novelDir(7L);
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), null, "jpg"));
            when(novelMetadataRepository.getFileBaseName(7L)).thenReturn("saved-name");
            when(novelMetadataRepository.getImageFileNames(7L)).thenReturn(List.of("embed_1.png"));
            Files.writeString(dir.resolve("saved-name_thumb.jpg"), "cover");
            assertFalse(service.hasCompleteFiles(WorkType.NOVEL, 7L));
            Files.writeString(dir.resolve("saved-name.txt"), "body");
            assertFalse(service.hasCompleteFiles(WorkType.NOVEL, 7L));
            Files.writeString(dir.resolve("embed_1.png"), "embedded image");
            assertTrue(service.hasCompleteFiles(WorkType.NOVEL, 7L));
            Files.writeString(dir.resolve("saved-name.txt"), "");
            assertFalse(service.hasCompleteFiles(WorkType.NOVEL, 7L));
        }

        private NovelMetadataRow novel(long novelId, String folder, Long fileName, String coverExt) {
            return new NovelMetadataRow(novelId, "小说标题", folder, 1, "txt", 1000L, 0, false, 88L,
                    null, fileName, null, null, null, null, coverExt, false, null);
        }

        private Path novelDir(long novelId) throws Exception {
            return Files.createDirectories(tempDir.resolve("novel-" + novelId));
        }

        @Test
        @DisplayName("findAsset 无下载记录时返回 empty")
        void findAssetReturnsEmptyWhenNovelMissing() {
            when(novelMetadataRepository.getNovel(404L)).thenReturn(null);

            assertTrue(service.findAsset(WorkType.NOVEL, 404L).isEmpty());
        }

        @Test
        @DisplayName("findAsset 按路径字典序枚举目录全部常规文件，页号为枚举序号、pageCount 为文件数")
        void findAssetEnumeratesNovelFilesInOrder() throws Exception {
            Path dir = novelDir(7L);
            Path a = Files.writeString(dir.resolve("7_p0.txt"), "text");
            Path b = Files.writeString(dir.resolve("7_p0_thumb.jpg"), "cover");
            Path c = Files.writeString(dir.resolve("embed_x.png"), "img");
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), null, "jpg"));
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());

            Optional<LocalWorkAsset> asset = service.findAsset(WorkType.NOVEL, 7L);

            assertTrue(asset.isPresent());
            assertEquals(WorkType.NOVEL, asset.get().workType());
            assertEquals(dir.toAbsolutePath().normalize(), asset.get().directory());
            assertEquals(3, asset.get().pageCount());
            assertEquals(List.of(
                    new WorkAssetFile(0, a.toAbsolutePath().normalize(), "txt"),
                    new WorkAssetFile(1, b.toAbsolutePath().normalize(), "jpg"),
                    new WorkAssetFile(2, c.toAbsolutePath().normalize(), "png")), asset.get().files());
        }

        @Test @DisplayName("遍历期间迁入的作品在最终归属快照中保护，空子目录同样阻止删源")
        void rechecksOwnershipAtTheEndOfNovelEnumeration() throws Exception {
            Path dir = novelDir(7L);
            Path nested = Files.createDirectory(dir.resolve("illustrations"));
            Path body = Files.writeString(dir.resolve("body.txt"), "novel");
            Files.writeString(nested.resolve("foreign.png"), "artwork");
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), null, null));
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
            when(directories.foreignNovelDirectories(7L, dir))
                    .thenReturn(java.util.Set.of(), java.util.Set.of(nested), java.util.Set.of(), java.util.Set.of(nested));
            assertEquals(List.of(body), service.findAsset(WorkType.NOVEL, 7L).orElseThrow().files().stream()
                    .map(WorkAssetFile::path).toList());
            assertThrows(top.sywyar.pixivdownload.core.work.service.WorkDeletionException.class,
                    () -> service.archiveSources(WorkType.NOVEL, 7L));
        }

        @Test @DisplayName("自定义小说目录须有持久归属，枚举和删除仍使用登记路径")
        void customNovelDirectoryUsesOwnershipAndRecordedPath() throws Exception {
            Path dir = Files.createDirectories(tempDir.resolve("books/7/text"));
            Path file = Files.writeString(dir.resolve("novel.txt"), "original");
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), null, null));
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.resolve("changed-root").toString());
            assertTrue(service.findAsset(WorkType.NOVEL, 7L).orElseThrow().files().isEmpty());
            assertThrows(UnsafeDeletionPathException.class, () -> service.deleteLocalFiles(WorkType.NOVEL, 7L));
            assertTrue(Files.exists(file));
            when(directories.hasDirectoryClaim(WorkType.NOVEL, 7L, dir)).thenReturn(true);
            assertEquals(List.of(new WorkAssetFile(0, file, "txt")), service.findAsset(WorkType.NOVEL, 7L).orElseThrow().files());
            assertTrue(service.deleteLocalFiles(WorkType.NOVEL, 7L));
            assertFalse(Files.exists(dir));
        }

        @Test
        @DisplayName("findAsset 枚举层真过滤 meta sidecar（{id}.meta.json 不入导出枚举）")
        void findAssetExcludesNovelSidecar() throws Exception {
            Path dir = novelDir(7L);
            Path txt = Files.writeString(dir.resolve("7_p0.txt"), "text");
            Path sidecar = Files.writeString(dir.resolve("7.meta.json"), "{\"schemaVersion\":1}");
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), null, "jpg"));
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());

            Optional<LocalWorkAsset> asset = service.findAsset(WorkType.NOVEL, 7L);

            assertTrue(asset.isPresent());
            assertEquals(1, asset.get().pageCount());
            assertEquals(List.of(new WorkAssetFile(0, txt.toAbsolutePath().normalize(), "txt")),
                    asset.get().files());
            assertEquals(java.util.Set.of(txt, sidecar), java.util.Set.copyOf(service.archiveSources(WorkType.NOVEL, 7L)));
            var archived = new java.util.LinkedHashMap<Path, String>();
            for (Path path : List.of(txt, sidecar)) {
                byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path));
                archived.put(path, java.util.HexFormat.of().formatHex(digest));
            }
            var committed = new java.util.concurrent.atomic.AtomicBoolean();
            assertTrue(service.deleteArchivedFiles(WorkType.NOVEL, 7L, archived, () -> committed.set(true)));
            assertTrue(committed.get());
            assertFalse(Files.exists(dir));
        }

        @Test
        @DisplayName("findAsset 目录名不是 novel-{id} 独占目录时（污染行）directory 为 null、文件为空")
        void findAssetRefusesNonExclusiveDirectory() throws Exception {
            Path shared = Files.createDirectories(tempDir.resolve("shared"));
            Files.writeString(shared.resolve("other.txt"), "x");
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, shared.toString(), null, "jpg"));
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());

            Optional<LocalWorkAsset> asset = service.findAsset(WorkType.NOVEL, 7L);

            assertTrue(asset.isPresent());
            assertNull(asset.get().directory());
            assertEquals(0, asset.get().pageCount());
            assertTrue(asset.get().files().isEmpty());
        }

        @Test
        @DisplayName("thumbnail 恒解析封面 {存储基名}_thumb.{coverExt}，page 参数被忽略、返回页号 0")
        void thumbnailResolvesCoverFile() throws Exception {
            Path dir = novelDir(7L);
            Path cover = Files.writeString(dir.resolve("7_thumb.jpg"), "cover");
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), 5L, "jpg"));
            when(pixivDatabase.getFileNameTemplate(5L)).thenReturn("{artwork_id}");

            Optional<WorkAssetFile> thumbnail = service.thumbnail(WorkType.NOVEL, 7L, 3);

            assertTrue(thumbnail.isPresent());
            assertEquals(0, thumbnail.get().page());
            assertEquals(cover, thumbnail.get().path());
            assertEquals("jpg", thumbnail.get().extension());
        }

        @Test
        @DisplayName("thumbnail 模板缺省时按默认文件名模板解析封面基名")
        void thumbnailFallsBackToDefaultTemplate() throws Exception {
            Path dir = novelDir(7L);
            Path cover = Files.writeString(dir.resolve("7_p0_thumb.jpg"), "cover");
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), null, "jpg"));

            Optional<WorkAssetFile> thumbnail = service.thumbnail(WorkType.NOVEL, 7L, 0);

            assertTrue(thumbnail.isPresent());
            assertEquals(cover, thumbnail.get().path());
        }

        @Test
        @DisplayName("thumbnail 无封面记录或封面文件缺失时返回 empty")
        void thumbnailReturnsEmptyWithoutCover() throws Exception {
            Path dir = novelDir(7L);
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), null, null));
            assertTrue(service.thumbnail(WorkType.NOVEL, 7L, 0).isEmpty());

            when(novelMetadataRepository.getNovel(8L)).thenReturn(novel(8L, dir.toString(), null, "jpg"));
            assertTrue(service.thumbnail(WorkType.NOVEL, 8L, 0).isEmpty());
        }

        @Test
        @DisplayName("rawFile 按 findAsset 同一枚举序号取文件，序号越界返回 empty")
        void rawFileUsesEnumerationOrdinal() throws Exception {
            Path dir = novelDir(7L);
            Path a = Files.writeString(dir.resolve("7_p0.txt"), "text");
            Path b = Files.writeString(dir.resolve("embed_x.png"), "img");
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), null, "jpg"));
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());

            assertEquals(a.toAbsolutePath().normalize(),
                    service.rawFile(WorkType.NOVEL, 7L, 0).orElseThrow().path());
            assertEquals(b.toAbsolutePath().normalize(),
                    service.rawFile(WorkType.NOVEL, 7L, 1).orElseThrow().path());
            assertTrue(service.rawFile(WorkType.NOVEL, 7L, 2).isEmpty());
            assertTrue(service.rawFile(WorkType.NOVEL, 7L, -1).isEmpty());
        }

        @Test
        @DisplayName("deleteLocalFiles 递归删除独占目录（含子目录与目录本身）")
        void deleteLocalFilesRemovesExclusiveDirectory() throws Exception {
            Path dir = novelDir(7L);
            Files.writeString(dir.resolve("7_p0.txt"), "text");
            Path sub = Files.createDirectories(dir.resolve("extra"));
            Files.writeString(sub.resolve("note.txt"), "x");
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), null, "jpg"));
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());

            assertTrue(service.deleteLocalFiles(WorkType.NOVEL, 7L));
            assertFalse(Files.exists(dir));
        }

        @Test
        @DisplayName("deleteLocalFiles 边界守卫：现存非独占目录 / 下载根明确失败且不触碰磁盘")
        void deleteLocalFilesRefusesGuardedDirectories() throws Exception {
            Path shared = Files.createDirectories(tempDir.resolve("shared"));
            Path keep = Files.writeString(shared.resolve("keep.txt"), "x");
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, shared.toString(), null, "jpg"));
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());

            assertThrows(UnsafeDeletionPathException.class,
                    () -> service.deleteLocalFiles(WorkType.NOVEL, 7L));
            assertTrue(Files.exists(keep));

            when(novelMetadataRepository.getNovel(8L)).thenReturn(novel(8L, tempDir.toString(), null, "jpg"));
            assertThrows(UnsafeDeletionPathException.class,
                    () -> service.deleteLocalFiles(WorkType.NOVEL, 8L));
            assertTrue(Files.exists(keep));
        }

        @Test
        @DisplayName("deleteLocalFiles 无下载记录时视为无事可做")
        void deleteLocalFilesTreatsMissingNovelAsNoOp() {
            when(novelMetadataRepository.getNovel(404L)).thenReturn(null);

            assertTrue(service.deleteLocalFiles(WorkType.NOVEL, 404L));
        }

        @Test
        @DisplayName("deleteLocalFiles 某文件删除失败时原子回滚：小说目录与全部文件复原、返回 false")
        void deleteLocalFilesRollsBackWhenDeletionFails() throws Exception {
            Path dir = novelDir(7L);
            Path txt = Files.writeString(dir.resolve("7_p0.txt"), "text");
            Path sidecar = Files.writeString(dir.resolve("7.meta.json"), "{\"schemaVersion\":1}");
            when(novelMetadataRepository.getNovel(7L)).thenReturn(novel(7L, dir.toString(), null, "jpg"));
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());

            LocalWorkAssetService failingService = new LocalWorkAssetService(
                    artworkFileService, artworkFileLocator, pixivDatabase, novelMetadataRepository,
                    downloadConfig, TestI18nBeans.appMessages(),
                    failOn(dir.resolve("7.meta.json")), org.mockito.Mockito.mock(top.sywyar.pixivdownload.core.asset.ExternalWorkFiles.class),
                    mock(top.sywyar.pixivdownload.core.asset.DownloadDirectories.class), WorkStorageTestFixture.local());

            assertFalse(failingService.deleteLocalFiles(WorkType.NOVEL, 7L), "删除失败应返回 false");
            assertTrue(Files.exists(txt), "正文文件应被回滚复原");
            assertTrue(Files.exists(sidecar), "sidecar 应保留");
            assertTrue(Files.isDirectory(dir), "回滚后小说目录不应被移除");
        }
    }

    /** 删除指定路径时抛 IOException 的 StagedFileDeletion，用于确定性模拟删除失败。 */
    private static StagedFileDeletion failOn(Path poison) {
        Path normalizedPoison = poison.toAbsolutePath().normalize();
        return new StagedFileDeletion(TestI18nBeans.appMessages(), top.sywyar.pixivdownload.core.asset.FileOperationTestSupport.journal()) {
            @Override
            protected void deleteFile(Path original) throws java.io.IOException {
                if (original.toAbsolutePath().normalize().equals(normalizedPoison)) {
                    throw new java.io.IOException("simulated lock on " + original);
                }
                super.deleteFile(original);
            }
        };
    }
}
