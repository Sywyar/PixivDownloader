package top.sywyar.pixivdownload.archive;

import top.sywyar.pixivdownload.core.asset.storage.WorkStorage;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageMetadata;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageTestFixture;
import org.junit.jupiter.api.BeforeEach;
import top.sywyar.pixivdownload.core.archive.ArchiveExportEntry;
import top.sywyar.pixivdownload.core.archive.ArchiveExportRequest;
import org.junit.jupiter.api.AfterEach;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.metadata.novel.NovelMetadataRepository;
import top.sywyar.pixivdownload.core.metadata.CoreWorkDeletionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.core.task.TaskExecutor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.appconfig.ArchiveConfig;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("AdminArchiveService 单元测试")
class AdminArchiveServiceTest {
    private static final TaskExecutor DIRECT_EXECUTOR = Runnable::run;

    @TempDir
    Path tempDir;

    @Mock
    private DownloadConfig downloadConfig;
    @Mock
    private PixivDatabase pixivDatabase;

    @Mock private NovelMetadataRepository novelMetadataRepository;
    @Mock private CoreWorkDeletionService workDeletionService;
    @Mock private top.sywyar.pixivdownload.core.work.service.WorkAssetService workAssetService;
    private ArchiveConfig archiveConfig;
    private AdminArchiveService archiveService;

    @BeforeEach
    void setUp() {
        System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, tempDir.resolve("data").toString());
        archiveConfig = new ArchiveConfig();
        archiveService = new AdminArchiveService(
                archiveConfig,
                downloadConfig,
                pixivDatabase,
                TestI18nBeans.appMessages(),
                DIRECT_EXECUTOR, WorkStorageTestFixture.local()
        );
    }

    @Test
    void archiveLogsUseIndependentRunIdAndKeepSourcePathsAndTokensPrivate() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AdminArchiveService.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            Path folder = Files.createDirectory(tempDir.resolve("private-source-name"));
            Files.writeString(folder.resolve("private-work.txt"), "fixture");
            String ready = archiveService.triggerAdminArchive(List.of(folder));
            String failed = archiveService.triggerAdminArchive(List.of(folder.resolve("missing-private-folder")));
            assertThat(archiveService.getArchive(ready).getStatus()).isEqualTo("ready");
            assertThat(archiveService.getArchive(failed).getStatus()).isEqualTo("error");
            var messages = events.list.stream().map(event -> event.getFormattedMessage()).toList();
            assertThat(messages).anyMatch(line -> line.contains("runId=") && line.contains("state=ready") && line.contains("files=1"));
            assertThat(messages).anyMatch(line -> line.contains("state=error") && line.contains("errorType=IOException"));
            assertThat(messages).allMatch(line -> !line.contains(ready) && !line.contains(failed) && !line.contains(tempDir.toString()));
            assertThat(events.list).allMatch(event -> event.getThrowableProxy() == null);
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void packsRegisteredFilesWithoutALocalArtworkDirectory() throws Exception {
        Path folder = tempDir.resolve("42");
        Path file = folder.resolve("page.jpg");
        var ref = new WorkStorageReference(java.net.URI.create("test://bucket"), "object");
        var storage = mock(WorkStorage.class);
        when(storage.hasRegisteredBelow(folder)).thenReturn(true);
        doAnswer(call -> {
            call.<java.util.function.Consumer<Path>>getArgument(1).accept(file);
            return null;
        }).when(storage).forEachRegisteredBelow(eq(folder), any());
        when(storage.registered(file)).thenReturn(java.util.Optional.of(ref));
        when(storage.stat(ref)).thenReturn(java.util.Optional.of(new WorkStorageMetadata(3, "version")));
        when(storage.open(ref)).thenReturn(new java.io.ByteArrayInputStream(new byte[]{1, 2, 3}));
        var service = new AdminArchiveService(archiveConfig, downloadConfig, pixivDatabase,
                TestI18nBeans.appMessages(), DIRECT_EXECUTOR, storage);

        assertThat(service.hasArchiveFolder(folder)).isTrue();
        var archive = service.getArchive(service.triggerAdminArchive(List.of(folder)));
        assertThat(archive.getStatus()).isEqualTo("ready");
        try (var zip = new ZipInputStream(Files.newInputStream(archive.getArchivePath()))) {
            assertThat(zip.getNextEntry().getName()).isEqualTo("42/page.jpg");
            assertThat(zip.readAllBytes()).containsExactly(1, 2, 3);
            assertThat(zip.getNextEntry()).isNull();
        }
    }

    @AfterEach
    void restoreDataDirectory() {
        System.clearProperty(RuntimeFiles.DATA_DIR_PROPERTY);
    }

    @Nested
    @DisplayName("目录打包")
    class TriggerArchiveTests {

        @Test
        @DisplayName("管理员打包应创建不关联 UUID 的压缩包记录")
        void shouldCreateAdminArchiveWithoutUserUuid() {
            String token = archiveService.triggerAdminArchive(java.util.List.of());

            AdminArchiveService.ArchiveEntry entry = archiveService.getArchive(token);
            assertThat(entry).isNotNull();
            assertThat(entry.getToken()).isEqualTo(token);
            assertThat(entry.getStatus()).isEqualTo("empty");
        }

        @Test
        @DisplayName("管理员打包排除现存元数据和媒体记录文件")
        void adminArchiveExcludesSidecar() throws Exception {
            Path folder = Files.createDirectories(tempDir.resolve("100"));
            Files.writeString(folder.resolve("100_p0.jpg"), "image");
            Files.writeString(folder.resolve("100.meta.json"), "{\"schemaVersion\":1}");
            Files.writeString(folder.resolve("100_p0.media.properties"), "original=jpg");

            String token = archiveService.triggerAdminArchive(List.of(folder));
            AdminArchiveService.ArchiveEntry entry = archiveService.getArchive(token);
            assertThat(entry.getStatus()).isEqualTo("ready");
            assertThat(entry.getArchivePath()).exists();

            List<String> names = new ArrayList<>();
            try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(entry.getArchivePath()))) {
                ZipEntry e;
                while ((e = zis.getNextEntry()) != null) {
                    names.add(e.getName());
                }
            }
            assertThat(names).contains("100/100_p0.jpg");
            assertThat(names).noneMatch(n -> n.endsWith(".meta.json"));
            assertThat(names).noneMatch(n -> n.endsWith(".media.properties"));
        }
    }

    // ========== deleteArchive ==========

    @Nested
    @DisplayName("归档准入与排队失败")
    class ArchiveAdmissionTests {
        private final List<Runnable> submitted = new ArrayList<>();
        private final java.util.concurrent.atomic.AtomicInteger leases = new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.atomic.AtomicBoolean afterReady = new java.util.concurrent.atomic.AtomicBoolean();

        @BeforeEach
        void useQueue() {
            useExecutor(submitted::add);
        }

        private void useExecutor(TaskExecutor executor) {
            archiveService = new AdminArchiveService(archiveConfig, downloadConfig, pixivDatabase,
                    TestI18nBeans.appMessages(), executor, WorkStorageTestFixture.local());
        }

        private String trigger(String kind) {
            return switch (kind) {
                case "folders" -> archiveService.triggerAdminArchive(List.of());
                case "files" -> archiveService.triggerAdminFileArchive(List.of(
                        ArchiveExportEntry.bytes("a.txt", new byte[]{1})), "artworks", 1,
                        () -> afterReady.set(true), () -> {
                            leases.incrementAndGet();
                            return leases::decrementAndGet;
                        });
                default -> throw new AssertionError(kind);
            };
        }

        @ParameterizedTest
        @ValueSource(strings = {"folders", "files"})
        @DisplayName("登记后数据库失效应撤回未接纳的任务")
        void databaseFailureBeforeAdmissionRemovesRegistration(String kind) {
            when(pixivDatabase.isUnavailable()).thenAnswer(call ->
                    !archiveService.listAdminArchives().isEmpty());

            assertThatThrownBy(() -> trigger(kind))
                    .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class);

            assertThat(submitted).isEmpty();
            assertThat(archiveService.listAdminArchives()).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"folders", "files"})
        @DisplayName("执行器拒绝时撤回任务并传播原异常")
        void rejectionRemovesRegistration(String kind) {
            var rejection = new java.util.concurrent.RejectedExecutionException("closed");
            useExecutor(task -> { throw rejection; });

            assertThatThrownBy(() -> trigger(kind)).isSameAs(rejection);

            assertThat(archiveService.listAdminArchives()).isEmpty();
            assertThat(afterReady).isFalse();
        }

        @Test
        @DisplayName("旧任务迟到的接纳失败不撤回其后登记的新任务")
        void oldRejectionKeepsNewArchive() {
            var rejection = new java.util.concurrent.RejectedExecutionException("closed");
            var newest = new java.util.concurrent.atomic.AtomicReference<String>();
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            useExecutor(task -> {
                if (calls.getAndIncrement() == 0) {
                    newest.set(trigger("folders"));
                    throw rejection;
                }
                submitted.add(task);
            });

            assertThatThrownBy(() -> trigger("folders")).isSameAs(rejection);

            assertThat(archiveService.listAdminArchives()).extracting(AdminArchiveService.ArchiveEntry::getToken).containsExactly(newest.get());
            assertThat(submitted).hasSize(1);
            submitted.get(0).run();
            assertThat(archiveService.getArchive(newest.get()).getStatus()).isEqualTo("empty");
        }

        @Test
        @DisplayName("资源租约关闭失败仍释放租约并交付归档失败")
        void checkedLeaseFailureCompletesTask() {
            String token = archiveService.triggerAdminFileArchive(List.of(), "artworks", 0, null, () -> {
                leases.incrementAndGet();
                return () -> {
                    leases.decrementAndGet();
                    throw new java.io.IOException("lease close failed");
                };
            });

            assertThatCode(() -> submitted.get(0).run()).doesNotThrowAnyException();

            assertThat(archiveService.getArchive(token).getStatus()).isEqualTo("error");
            assertThat(leases).hasValue(0);
        }

        @ParameterizedTest
        @ValueSource(strings = {"folders", "files"})
        @DisplayName("排队后数据库失效应交付失败且不执行归档与删源")
        void databaseFailureAfterAdmissionCompletesTask(String kind) {
            String token = trigger(kind);
            when(pixivDatabase.isUnavailable()).thenReturn(true);

            assertThatCode(() -> submitted.get(0).run()).doesNotThrowAnyException();

            assertThat(archiveService.getArchive(token).getStatus()).isEqualTo("error");
            assertThat(archiveService.getArchive(token).getArchivePath()).isNull();
            assertThat(afterReady).isFalse();
            assertThat(leases).hasValue(0);
            verifyNoInteractions(downloadConfig, workDeletionService, workAssetService);
        }

        @ParameterizedTest
        @ValueSource(strings = {"folders", "files"})
        @DisplayName("排队任务取消后发生数据库失败仍保留取消终态")
        void cancelledTaskKeepsTerminalState(String kind) {
            String token = trigger(kind);
            var entry = archiveService.getArchive(token);
            archiveService.deleteArchive(token);
            when(pixivDatabase.isUnavailable()).thenReturn(true);

            assertThatCode(() -> submitted.get(0).run()).doesNotThrowAnyException();

            assertThat(archiveService.getArchive(token)).isNull();
            assertThat(entry.getStatus()).isEqualTo("cancelled");
            assertThat(afterReady).isFalse();
            assertThat(leases).hasValue(0);
        }
    }

    @Test
    @DisplayName("删除不存在的 token 应无异常")
    void shouldHandleDeleteNonExistentArchive() {
        assertThatCode(() -> archiveService.deleteArchive("nonexistent"))
                .doesNotThrowAnyException();
    }
    @Test
    @DisplayName("部分源文件缺失时不能因其它文件打包成功而删源")
    void partialArchiveDoesNotDeleteSources() throws Exception {
        Path source = Files.writeString(tempDir.resolve("present.txt"), "keep");
        var called = new java.util.concurrent.atomic.AtomicBoolean();
        String token = archiveService.triggerAdminFileArchive(List.of(
                ArchiveExportEntry.file(source, "present.txt"),
                ArchiveExportEntry.file(tempDir.resolve("missing.txt"), "missing.txt")),
                "artworks", 2, () -> called.set(true));
        assertThat(archiveService.getArchive(token).getStatus()).isEqualTo("error");
        assertThat(called).isFalse();
        assertThat(source).hasContent("keep");
        assertThat(RuntimeFiles.archiveDirectory().resolve(token + ".zip")).doesNotExist();
    }

    @Test
    @DisplayName("归档创建中数据库失效时不调用删源或发布成功")
    void databaseFailureStopsArchiveAfterPreparation() throws Exception {
        when(pixivDatabase.isUnavailable()).thenAnswer(call -> {
            if (!Files.isDirectory(RuntimeFiles.archiveDirectory())) return false;
            try (var files = Files.list(RuntimeFiles.archiveDirectory())) {
                return files.findAny().isPresent();
            }
        });
        Path source = Files.writeString(tempDir.resolve("source.txt"), "keep");
        var afterReady = new java.util.concurrent.atomic.AtomicBoolean();
        String token = archiveService.triggerAdminFileArchive(List.of(
                ArchiveExportEntry.file(source, "source.txt")), "artworks", 1,
                () -> afterReady.set(true));
        assertThat(archiveService.getArchive(token).getStatus()).isEqualTo("error");
        assertThat(afterReady).isFalse();
        assertThat(source).hasContent("keep");
        assertThat(RuntimeFiles.archiveDirectory().resolve(token + ".zip")).doesNotExist();
    }

    @Test
    @DisplayName("内容发生等长替换且修改时间被保留时，完整 ZIP 可用并保留新版源文件")
    void changedSourceContentsPreventDeletionEvenWithTheSameAttributes() throws Exception {
        Path source = Files.writeString(tempDir.resolve("animation.frames.properties"), "0.jpg=25");
        var modified = Files.getLastModifiedTime(source);
        var replacement = new java.util.concurrent.atomic.AtomicBoolean();
        var deleted = new java.util.concurrent.atomic.AtomicBoolean();
        var pending = new ArrayList<Runnable>();
        var queued = new AdminArchiveService(archiveConfig, downloadConfig, pixivDatabase,
                TestI18nBeans.appMessages(), pending::add, WorkStorageTestFixture.local());
        String token = queued.triggerAdminFileArchive(List.of(ArchiveExportEntry.file(source, "timing")),
                "artworks", 1, () -> deleted.set(true));
        Path zipPath = RuntimeFiles.archiveDirectory().resolve(token + ".zip");
        when(pixivDatabase.isUnavailable()).thenAnswer(call -> {
            if (!replacement.get() && Files.exists(zipPath)) {
                try (var complete = new java.util.zip.ZipFile(zipPath.toFile())) {
                    if (complete.getEntry("timing") != null) {
                        Files.writeString(source, "0.jpg=75");
                        Files.setLastModifiedTime(source, modified);
                        replacement.set(true);
                    }
                } catch (java.util.zip.ZipException creating) {
                    // The ZIP central directory has not been written yet.
                }
            }
            return false;
        });
        pending.getFirst().run();
        assertThat(replacement).isTrue();
        assertThat(deleted).isFalse();
        assertThat(source).hasContent("0.jpg=75");
        assertThat(queued.getArchive(token).getStatus()).isEqualTo("ready");
        try (var zip = new java.util.zip.ZipFile(zipPath.toFile()); var bytes = zip.getInputStream(zip.getEntry("timing"))) {
            assertThat(new String(bytes.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("0.jpg=25");
        }
    }

    @Test
    @DisplayName("按已提交事务上报删源进度；中断后 ZIP 可下载且进度停在部分完成")
    void publishesOnlyConfirmedSourceDeletions() throws Exception {
        Path source = Files.writeString(tempDir.resolve("source.txt"), "zip");
        var tasks = new ArrayList<Runnable>();
        var available = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(pixivDatabase.isUnavailable()).thenAnswer(call -> !available.get());
        var queued = new AdminArchiveService(archiveConfig, downloadConfig, pixivDatabase, TestI18nBeans.appMessages(),
                tasks::add, WorkStorageTestFixture.local());
        var observed = new ArrayList<top.sywyar.pixivdownload.quota.response.ArchiveStatusResponse.SourceDeletion>();
        String token = queued.queueAdminFileArchive(List.of(ArchiveExportEntry.file(source, "body")), "artworks", 2, 2,
                (hashes, committed) -> {
                    var entry = queued.listAdminArchives().getFirst();
                    observed.add(entry.getSourceDeletion());
                    committed.run();
                    observed.add(entry.getSourceDeletion());
                    available.set(false);
                    throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
                }, () -> () -> {});
        tasks.getFirst().run();
        assertThat(observed).extracting(result -> result.status()).containsExactly("running", "running");
        assertThat(observed).extracting(result -> result.deletedWorks()).containsExactly(0, 1);
        var entry = queued.getArchive(token);
        assertThat(entry.getStatus()).isEqualTo("ready");
        assertThat(entry.getSourceDeletion().status()).isEqualTo("partial");
        assertThat(entry.getSourceDeletion().deletedWorks()).isEqualTo(1);
    }

    @Test
    @DisplayName("删源中数据库失效时保留完整 ZIP 并明确失败")
    void failureDuringSourceDeletionPreservesCompleteArchive() throws Exception {
        var available = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(pixivDatabase.isUnavailable()).thenAnswer(call -> !available.get());
        Path source = Files.writeString(tempDir.resolve("source.txt"), "keep in zip");
        String token = archiveService.triggerAdminFileArchive(List.of(
                ArchiveExportEntry.file(source, "source.txt")), "artworks", 1, () -> {
                    try { Files.delete(source); } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                    available.set(false);
                    throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
                });
        assertThat(archiveService.getArchive(token).getStatus()).isEqualTo("error");
        Path archive = RuntimeFiles.archiveDirectory().resolve(token + ".zip");
        assertThat(archive).exists();
        try (var zip = new java.util.zip.ZipFile(archive.toFile()); var input = zip.getInputStream(zip.getEntry("source.txt"))) {
            assertThat(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("keep in zip");
        }
    }

    @Test
    @DisplayName("创建中的归档取消后不执行删源并清理迟到产物")
    void cancelledBuildCannotDeleteSources() throws Exception {
        List<Runnable> submitted = new ArrayList<>();
        archiveService = new AdminArchiveService(archiveConfig, downloadConfig, pixivDatabase,
                TestI18nBeans.appMessages(), submitted::add, WorkStorageTestFixture.local());
        var called = new java.util.concurrent.atomic.AtomicBoolean();
        String token = archiveService.triggerAdminFileArchive(List.of(
                ArchiveExportEntry.bytes("a.txt", new byte[]{1})), "artworks", 1, () -> called.set(true));
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        when(pixivDatabase.isUnavailable()).thenAnswer(call -> {
            var entry = archiveService.getArchive(token);
            if (entry != null && "creating".equals(entry.getStatus()) && cancelled.compareAndSet(false, true)) {
                archiveService.deleteArchive(token);
            }
            return false;
        });
        submitted.get(0).run();
        assertThat(called).isFalse();
        assertThat(archiveService.getArchive(token)).isNull();
        assertThat(RuntimeFiles.archiveDirectory().resolve(token + ".zip")).doesNotExist();
    }

    @Test
    @DisplayName("已过期的排队归档不执行删源")
    void expiredBuildCannotDeleteSources() {
        List<Runnable> submitted = new ArrayList<>();
        archiveConfig.setExpireMinutes(-1);
        archiveService = new AdminArchiveService(archiveConfig, downloadConfig, pixivDatabase,
                TestI18nBeans.appMessages(), submitted::add, WorkStorageTestFixture.local());
        var called = new java.util.concurrent.atomic.AtomicBoolean();
        String token = archiveService.triggerAdminFileArchive(List.of(
                ArchiveExportEntry.bytes("a.txt", new byte[]{1})), "artworks", 1, () -> called.set(true));
        archiveService.cleanupExpiredArchives();
        submitted.get(0).run();
        assertThat(called).isFalse();
        assertThat(archiveService.getArchive(token)).isNull();
    }

    @Test
    @DisplayName("目录归档保留子目录结构和同名文件内容")
    void directoryArchivePreservesRelativePaths() throws Exception {
        Path folder = Files.createDirectories(tempDir.resolve("novel-1"));
        Files.writeString(Files.createDirectories(folder.resolve("a")).resolve("image.png"), "first");
        Files.writeString(Files.createDirectories(folder.resolve("b")).resolve("image.png"), "second");
        String token = archiveService.triggerAdminArchive(List.of(folder));
        assertThat(archiveService.getArchive(token).getStatus()).isEqualTo("ready");
        var content = new java.util.HashMap<String, String>();
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archiveService.getArchive(token).getArchivePath()))) {
            ZipEntry item;
            while ((item = zip.getNextEntry()) != null) {
                content.put(item.getName(), new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        assertThat(content).containsEntry("novel-1/a/image.png", "first").containsEntry("novel-1/b/image.png", "second");
    }

    @Test
    @DisplayName("归档排队后修改请求列表和字节副本不改变实际 ZIP")
    void queuedExportKeepsEntrySnapshot() throws Exception {
        List<Runnable> submitted = new ArrayList<>();
        AdminArchiveService queued = new AdminArchiveService(archiveConfig, downloadConfig, pixivDatabase,
                TestI18nBeans.appMessages(), submitted::add, WorkStorageTestFixture.local());
        var settings = mock(top.sywyar.pixivdownload.core.appconfig.ArchiveConfig.class);
        when(settings.getExpireMinutes()).thenReturn(60);
        var adapter = new AdminArchiveExportServiceAdapter(queued, settings, workDeletionService,
                pixivDatabase, novelMetadataRepository, workAssetService);
        byte[] manifest = "original".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var entry = new ArchiveExportEntry(
                tempDir.resolve("unused.txt"), "manifest.json", manifest, 7L);
        var entries = new ArrayList<ArchiveExportEntry>();
        entries.add(entry);
        entries.add(ArchiveExportEntry.bytes("empty.txt", new byte[0]));
        var result = adapter.export(new ArchiveExportRequest(
                entries, "artworks", 1, 1, "zip", null));

        entries.clear();
        manifest[0] = '!';
        entry.bytes()[1] = '?';
        assertThat(submitted).hasSize(1);
        assertThat(queued.getArchive(result.archiveToken()).getStatus()).isEqualTo("pending");
        submitted.get(0).run();

        var archive = queued.getArchive(result.archiveToken());
        assertThat(archive.getStatus()).isEqualTo("ready");
        assertThat(archive.getFileCount()).isEqualTo(2);
        assertThat(archive.getProcessedWorks()).isEqualTo(1);
        try (var zip = new java.util.zip.ZipFile(archive.getArchivePath().toFile());
             var input = zip.getInputStream(zip.getEntry("manifest.json"))) {
            assertThat(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
                    .isEqualTo("original");
            assertThat(zip.getEntry("empty.txt").getSize()).isZero();
        }
    }

    @Test
    void startupCleanupRemovesOnlyOwnedOrphansAndIsRepeatable() throws Exception {
        when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
        Path legacy = Files.createDirectories(tempDir.resolve("_archives"));
        Path owned = Files.writeString(legacy.resolve(java.util.UUID.randomUUID() + ".zip"), "old");
        Path current = Files.createDirectories(RuntimeFiles.archiveDirectory());
        Path partial = Files.writeString(current.resolve(java.util.UUID.randomUUID() + ".zip.part"), "partial");
        Path unrelated = Files.writeString(legacy.resolve("family.zip"), "keep");
        Path otherVersion = Files.writeString(legacy.resolve("018f1370-e270-7000-8000-0123456789ab.zip"), "keep");
        Path otherVariant = Files.writeString(current.resolve("018f1370-e270-4000-c000-0123456789ab.zip.part"), "keep");
        Path artwork = Files.writeString(tempDir.resolve("10.jpg"), "keep");
        archiveService.cleanupOrphanArchivesOnStartup();
        archiveService.cleanupOrphanArchivesOnStartup();
        assertThat(owned).doesNotExist();
        assertThat(partial).doesNotExist();
        assertThat(unrelated).hasContent("keep");
        assertThat(otherVersion).hasContent("keep");
        assertThat(otherVariant).hasContent("keep");
        assertThat(artwork).hasContent("keep");
    }


    @Nested
    @DisplayName("triggerAdminFileArchive / listAdminArchives - 管理员压缩任务")
    class AdminFileArchiveTests {

        @Test
        @DisplayName("应打包文件与字节条目，记录元数据并在成功后执行回调")
        void shouldArchiveItemsAndRunAfterReady() throws Exception {
            Path src = Files.writeString(tempDir.resolve("a.txt"), "hello");
            java.util.concurrent.atomic.AtomicBoolean ran = new java.util.concurrent.atomic.AtomicBoolean(false);

            String token = archiveService.triggerAdminFileArchive(List.of(
                    ArchiveExportEntry.file(src, "works/a.txt", 11L),
                    ArchiveExportEntry.bytes("manifest.json", "[]".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            ), "artworks", 1, () -> ran.set(true));

            AdminArchiveService.ArchiveEntry entry = archiveService.getArchive(token);
            assertThat(entry.getStatus()).isEqualTo("ready");
            assertThat(entry.getExportType()).isEqualTo("artworks");
            assertThat(entry.getWorkCount()).isEqualTo(1);
            assertThat(entry.getProcessedWorks()).isEqualTo(1);
            assertThat(entry.getFileCount()).isEqualTo(2);
            assertThat(entry.getArchivePath()).exists();
            assertThat(ran).isTrue();
        }

        @Test
        @DisplayName("打包进度应按不同作品 ID 去重累计")
        void shouldTrackProcessedWorksByDistinctWorkId() throws Exception {
            Path a = Files.writeString(tempDir.resolve("a.txt"), "a");
            Path b = Files.writeString(tempDir.resolve("b.txt"), "b");
            Path c = Files.writeString(tempDir.resolve("c.txt"), "c");

            String token = archiveService.triggerAdminFileArchive(List.of(
                    ArchiveExportEntry.file(a, "w1/a.txt", 1L),
                    ArchiveExportEntry.file(b, "w1/b.txt", 1L),
                    ArchiveExportEntry.file(c, "w2/c.txt", 2L),
                    ArchiveExportEntry.bytes("manifest.json", "[]".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            ), "artworks", 2, null);

            AdminArchiveService.ArchiveEntry entry = archiveService.getArchive(token);
            assertThat(entry.getStatus()).isEqualTo("ready");
            assertThat(entry.getProcessedWorks()).isEqualTo(2);
        }

        @Test
        @DisplayName("请求文件缺失时应报告失败且不执行回调")
        void shouldMarkEmptyWhenNothingWritten() {
            java.util.concurrent.atomic.AtomicBoolean ran = new java.util.concurrent.atomic.AtomicBoolean(false);

            String token = archiveService.triggerAdminFileArchive(List.of(
                    ArchiveExportEntry.file(tempDir.resolve("missing.png"), "x/missing.png")
            ), "artworks", 1, () -> ran.set(true));

            assertThat(archiveService.getArchive(token).getStatus()).isEqualTo("error");
            assertThat(ran).isFalse();
        }

        @Test
        @DisplayName("listAdminArchives 应仅包含管理员任务")
        void shouldListOnlyAdminArchives() {
            String adminToken = archiveService.triggerAdminFileArchive(List.of(
                    ArchiveExportEntry.bytes("manifest.json", "[]".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            ), "novels", 2, null);

            List<String> tokens = archiveService.listAdminArchives().stream()
                    .map(AdminArchiveService.ArchiveEntry::getToken)
                    .toList();
            assertThat(tokens).containsExactly(adminToken);
        }
    }
}
