package top.sywyar.pixivdownload.quota;

import org.junit.jupiter.api.BeforeEach;
import top.sywyar.pixivdownload.core.archive.ArchiveExportEntry;
import top.sywyar.pixivdownload.core.archive.ArchiveExportRequest;
import top.sywyar.pixivdownload.core.quota.VisitorDownloadQuotaReservation;
import org.junit.jupiter.api.AfterEach;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.asset.StagedFileDeletion;
import top.sywyar.pixivdownload.core.asset.ArtworkMediaStore;
import top.sywyar.pixivdownload.core.asset.ExternalWorkFiles;
import top.sywyar.pixivdownload.core.asset.artwork.ArtworkFileLocator;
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
import top.sywyar.pixivdownload.core.appconfig.MultiModeConfig;
import top.sywyar.pixivdownload.core.db.ArtworkRecord;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("UserQuotaService 单元测试")
class UserQuotaServiceTest {
    @org.junit.jupiter.api.AfterEach
    void closeFileOperationTestDatabases() { top.sywyar.pixivdownload.core.asset.FileOperationTestSupport.close(); }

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
    private ArtworkFileLocator locator;
    private MultiModeConfig multiModeConfig;
    private UserQuotaService userQuotaService;

    @BeforeEach
    void setUp() {
        System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, tempDir.resolve("data").toString());
        locator = new ArtworkFileLocator(pixivDatabase, downloadConfig, TestI18nBeans.appMessages(),
                new StagedFileDeletion(TestI18nBeans.appMessages(), top.sywyar.pixivdownload.core.asset.FileOperationTestSupport.journal()), mock(ArtworkMediaStore.class), mock(ExternalWorkFiles.class), org.mockito.Mockito.mock(top.sywyar.pixivdownload.core.asset.DownloadDirectories.class));
        multiModeConfig = new MultiModeConfig();
        multiModeConfig.getQuota().setEnabled(true);
        multiModeConfig.getQuota().setMaxArtworks(3);
        multiModeConfig.getQuota().setResetPeriodHours(24);
        multiModeConfig.getQuota().setArchiveExpireMinutes(60);
        multiModeConfig.getQuota().setMaxProxyRequests(3);

        userQuotaService = new UserQuotaService(
                multiModeConfig,
                downloadConfig,
                pixivDatabase,
                TestI18nBeans.appMessages(),
                DIRECT_EXECUTOR, locator, novelMetadataRepository, workDeletionService, workAssetService
        );
    }

    @AfterEach
    void restoreDataDirectory() {
        System.clearProperty(RuntimeFiles.DATA_DIR_PROPERTY);
    }

    // ========== checkAndReserve ==========

    @Nested
    @DisplayName("checkAndReserve - 配额检查与预留")
    class CheckAndReserveTests {

        @Test
        @DisplayName("首次请求应允许")
        void shouldAllowFirstRequest() {
            VisitorDownloadQuotaReservation result = userQuotaService.checkAndReserve("user1", 1);

            assertThat(result.allowed()).isTrue();
            assertThat(result.quotaUnitsUsed()).isEqualTo(1);
            assertThat(result.maxQuotaUnits()).isEqualTo(3);
        }

        @Test
        @DisplayName("达到配额上限后应拒绝")
        void shouldRejectWhenQuotaExceeded() {
            userQuotaService.checkAndReserve("user1", 1);
            userQuotaService.checkAndReserve("user1", 1);
            userQuotaService.checkAndReserve("user1", 1);

            VisitorDownloadQuotaReservation result = userQuotaService.checkAndReserve("user1", 1);
            assertThat(result.allowed()).isFalse();
            assertThat(result.quotaUnitsUsed()).isEqualTo(3);
        }

        @Test
        @DisplayName("不同用户应有独立配额")
        void shouldHaveIndependentQuotaPerUser() {
            userQuotaService.checkAndReserve("user1", 1);
            userQuotaService.checkAndReserve("user1", 1);
            userQuotaService.checkAndReserve("user1", 1);

            // user2 应有独立的配额
            VisitorDownloadQuotaReservation result = userQuotaService.checkAndReserve("user2", 1);
            assertThat(result.allowed()).isTrue();
            assertThat(result.quotaUnitsUsed()).isEqualTo(1);
        }
    }

    // ========== checkAndReserve - limit-image 权重 ==========

    @Nested
    @DisplayName("checkAndReserve - limit-image 多作品权重")
    class LimitImageTests {

        @BeforeEach
        void setLimitImage() {
            multiModeConfig.getQuota().setLimitImage(3);
            multiModeConfig.getQuota().setMaxArtworks(5);
            userQuotaService = new UserQuotaService(
                    multiModeConfig,
                    downloadConfig,
                    pixivDatabase,
                    TestI18nBeans.appMessages(),
                    DIRECT_EXECUTOR, locator, novelMetadataRepository, workDeletionService, workAssetService
            );
        }

        @Test
        @DisplayName("图片数未超限时权重为 1")
        void shouldWeightOneWhenUnderLimit() {
            VisitorDownloadQuotaReservation result = userQuotaService.checkAndReserve("u1", 3);
            assertThat(result.allowed()).isTrue();
            assertThat(result.quotaUnitsUsed()).isEqualTo(1);
        }

        @Test
        @DisplayName("图片数超限时权重为 ceil(count/limit)")
        void shouldWeightMultipleWhenOverLimit() {
            // 7张图 / 3 = ceil(2.33) = 3 个作品
            VisitorDownloadQuotaReservation result = userQuotaService.checkAndReserve("u1", 7);
            assertThat(result.allowed()).isTrue();
            assertThat(result.quotaUnitsUsed()).isEqualTo(3);
        }

        @Test
        @DisplayName("权重超出剩余配额时应拒绝且不消耗剩余配额")
        void shouldRejectWhenWeightExceedsRemainingAndNotConsumeQuota() {
            // ceil(4/3)=2，used=2
            userQuotaService.checkAndReserve("u1", 4);
            // weight=1，used=3
            userQuotaService.checkAndReserve("u1", 3);
            // ceil(9/3)=3，used+3=6 > 5，应拒绝
            VisitorDownloadQuotaReservation rejected = userQuotaService.checkAndReserve("u1", 9);
            assertThat(rejected.allowed()).isFalse();
            // 拒绝后剩余 2 个配额应未被消耗，单张图片仍可下载
            VisitorDownloadQuotaReservation next = userQuotaService.checkAndReserve("u1", 1);
            assertThat(next.allowed()).isTrue();
            assertThat(next.quotaUnitsUsed()).isEqualTo(4); // 3 + 1，未加上被拒绝的 3
        }

        @Test
        @DisplayName("剩余1个配额时权重>1的作品应拒绝且不消耗该配额")
        void shouldNotConsumeLastSlotWhenWeightExceedsIt() {
            // max=5，先消耗4个：weight=ceil(4/3)=2 → used=2，再 weight=1 两次 → used=4
            userQuotaService.checkAndReserve("u1", 4); // used=2
            userQuotaService.checkAndReserve("u1", 1); // used=3
            userQuotaService.checkAndReserve("u1", 1); // used=4，剩余1个
            // 权重=2的作品：4+2=6 > 5，应拒绝
            VisitorDownloadQuotaReservation rejected = userQuotaService.checkAndReserve("u1", 4);
            assertThat(rejected.allowed()).isFalse();
            assertThat(rejected.quotaUnitsUsed()).isEqualTo(4); // 未变化
            // 剩余的1个配额仍可被单张图片使用
            VisitorDownloadQuotaReservation last = userQuotaService.checkAndReserve("u1", 1);
            assertThat(last.allowed()).isTrue();
            assertThat(last.quotaUnitsUsed()).isEqualTo(5);
        }

        @Test
        @DisplayName("limitImage=0 时始终权重为 1")
        void shouldAlwaysWeightOneWhenLimitDisabled() {
            multiModeConfig.getQuota().setLimitImage(0);
            VisitorDownloadQuotaReservation result = userQuotaService.checkAndReserve("u1", 100);
            assertThat(result.allowed()).isTrue();
            assertThat(result.quotaUnitsUsed()).isEqualTo(1);
        }
    }

    // ========== recordFolder ==========

    @Nested
    @DisplayName("recordFolder - 记录下载文件夹")
    class RecordFolderTests {

        @Test
        @DisplayName("记录文件夹后应可在配额中查到")
        void shouldRecordFolder() {
            userQuotaService.checkAndReserve("user1", 1); // 创建用户配额
            userQuotaService.recordFolder("user1", Path.of("/path/to/folder"));

            UserQuotaService.UserQuota quota = userQuotaService.getQuotaForUser("user1");
            assertThat(quota).isNotNull();
            assertThat(quota.getDownloadedFolders()).contains(Path.of("/path/to/folder"));
        }

        @Test
        @DisplayName("null uuid/folder 应不抛异常")
        void shouldHandleNullInputs() {
            assertThatCode(() -> userQuotaService.recordFolder(null, Path.of("/path")))
                    .doesNotThrowAnyException();
            assertThatCode(() -> userQuotaService.recordFolder("user1", null))
                    .doesNotThrowAnyException();
        }
    }

    // ========== getQuotaStatus ==========

    @Nested
    @DisplayName("getQuotaStatus - 配额状态查询")
    class GetQuotaStatusTests {

        @Test
        @DisplayName("无配额记录的用户应返回默认值")
        void shouldReturnDefaultForNewUser() {
            UserQuotaService.QuotaStatusResult status = userQuotaService.getQuotaStatus("newuser");

            assertThat(status.artworksUsed()).isZero();
            assertThat(status.maxArtworks()).isEqualTo(3);
            assertThat(status.archive()).isNull();
        }

        @Test
        @DisplayName("已使用配额的用户应返回正确数值")
        void shouldReturnCorrectUsageForExistingUser() {
            userQuotaService.checkAndReserve("user1", 1);
            userQuotaService.checkAndReserve("user1", 1);

            UserQuotaService.QuotaStatusResult status = userQuotaService.getQuotaStatus("user1");
            assertThat(status.artworksUsed()).isEqualTo(2);
        }
    }

    // ========== checkAndReserveProxy ==========

    @Nested
    @DisplayName("checkAndReserveProxy - 代理请求限流")
    class CheckAndReserveProxyTests {

        @Test
        @DisplayName("首次代理请求应允许")
        void shouldAllowFirstProxyRequest() {
            assertThat(userQuotaService.checkAndReserveProxy("user1")).isTrue();
        }

        @Test
        @DisplayName("达到上限后应拒绝")
        void shouldRejectWhenProxyLimitReached() {
            for (int i = 0; i < 3; i++) {
                userQuotaService.checkAndReserveProxy("user1");
            }
            assertThat(userQuotaService.checkAndReserveProxy("user1")).isFalse();
        }
    }

    // ========== checkAndReservePack ==========

    @Nested
    @DisplayName("checkAndReservePack - 打包频率限流")
    class CheckAndReservePackTests {

        @Test
        @DisplayName("首次打包请求应允许")
        void shouldAllowFirstPackRequest() {
            assertThat(userQuotaService.checkAndReservePack("user1")).isTrue();
        }

        @Test
        @DisplayName("达到上限后应拒绝")
        void shouldRejectWhenPackLimitReached() {
            for (int i = 0; i < 3; i++) {
                userQuotaService.checkAndReservePack("user1");
            }
            assertThat(userQuotaService.checkAndReservePack("user1")).isFalse();
        }
    }

    // ========== triggerArchive ==========

    @Nested
    @DisplayName("triggerArchive - 触发打包")
    class TriggerArchiveTests {

        @Test
        @DisplayName("应返回有效的 token")
        void shouldReturnValidToken() {
            userQuotaService.checkAndReserve("user1", 1);
            String token = userQuotaService.triggerArchive("user1");

            assertThat(token).isNotNull().isNotBlank();
        }

        @Test
        @DisplayName("应能通过 token 查到压缩包信息")
        void shouldFindArchiveByToken() {
            userQuotaService.checkAndReserve("user1", 1);
            String token = userQuotaService.triggerArchive("user1");

            UserQuotaService.ArchiveEntry entry = userQuotaService.getArchive(token);
            assertThat(entry).isNotNull();
            assertThat(entry.getToken()).isEqualTo(token);
            assertThat(entry.getUserUuid()).isEqualTo("user1");
        }

        @Test
        @DisplayName("压缩任务应提交到执行器")
        void shouldSubmitArchiveBuildToExecutor() {
            List<Runnable> submitted = new ArrayList<>();
            UserQuotaService queuedService = new UserQuotaService(
                    multiModeConfig,
                    downloadConfig,
                    pixivDatabase,
                    TestI18nBeans.appMessages(),
                    submitted::add, locator, novelMetadataRepository, workDeletionService, workAssetService
            );
            queuedService.checkAndReserve("user1", 1);

            String token = queuedService.triggerArchive("user1");
            UserQuotaService.ArchiveEntry entry = queuedService.getArchive(token);

            assertThat(submitted).hasSize(1);
            assertThat(entry).isNotNull();
            assertThat(entry.getStatus()).isEqualTo("pending");

            submitted.get(0).run();
            assertThat(entry.getStatus()).isEqualTo("empty");
        }

        @Test
        @DisplayName("管理员打包应创建不关联 UUID 的压缩包记录")
        void shouldCreateAdminArchiveWithoutUserUuid() {
            String token = userQuotaService.triggerAdminArchive(java.util.List.of());

            UserQuotaService.ArchiveEntry entry = userQuotaService.getArchive(token);
            assertThat(entry).isNotNull();
            assertThat(entry.getToken()).isEqualTo(token);
            assertThat(entry.getUserUuid()).isNull();
            assertThat(entry.getStatus()).isEqualTo("empty");
        }

        @Test
        @DisplayName("管理员打包排除现存元数据和媒体记录文件")
        void adminArchiveExcludesSidecar() throws Exception {
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
            Path folder = Files.createDirectories(tempDir.resolve("100"));
            Files.writeString(folder.resolve("100_p0.jpg"), "image");
            Files.writeString(folder.resolve("100.meta.json"), "{\"schemaVersion\":1}");
            Files.writeString(folder.resolve("100_p0.media.properties"), "original=jpg");

            String token = userQuotaService.triggerAdminArchive(List.of(folder));
            UserQuotaService.ArchiveEntry entry = userQuotaService.getArchive(token);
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
            userQuotaService = new UserQuotaService(multiModeConfig, downloadConfig, pixivDatabase,
                    TestI18nBeans.appMessages(), executor, locator, novelMetadataRepository, workDeletionService, workAssetService);
            userQuotaService.checkAndReserve("visitor", 1);
        }

        private String trigger(String kind) {
            return switch (kind) {
                case "visitor" -> userQuotaService.triggerArchive("visitor");
                case "folders" -> userQuotaService.triggerAdminArchive(List.of());
                case "files" -> userQuotaService.triggerAdminFileArchive(List.of(
                        ArchiveExportEntry.bytes("a.txt", new byte[]{1})), "artworks", 1,
                        () -> afterReady.set(true), () -> {
                            leases.incrementAndGet();
                            return leases::decrementAndGet;
                        });
                default -> throw new AssertionError(kind);
            };
        }

        @ParameterizedTest
        @ValueSource(strings = {"visitor", "folders", "files"})
        @DisplayName("登记后数据库失效应撤回未接纳的任务与配额关联")
        void databaseFailureBeforeAdmissionRemovesRegistration(String kind) {
            when(pixivDatabase.isUnavailable()).thenAnswer(call ->
                    userQuotaService.getQuotaForUser("visitor").getArchiveToken() != null
                            || !userQuotaService.listAdminArchives().isEmpty());

            assertThatThrownBy(() -> trigger(kind))
                    .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class);

            assertThat(submitted).isEmpty();
            assertThat(userQuotaService.listAdminArchives()).isEmpty();
            assertThat(userQuotaService.getQuotaStatus("visitor").archive()).isNull();
            assertThat(userQuotaService.getQuotaForUser("visitor").getArchiveToken()).isNull();
        }

        @ParameterizedTest
        @ValueSource(strings = {"visitor", "folders", "files"})
        @DisplayName("执行器拒绝时撤回任务并传播原异常")
        void rejectionRemovesRegistration(String kind) {
            var rejection = new java.util.concurrent.RejectedExecutionException("closed");
            useExecutor(task -> { throw rejection; });

            assertThatThrownBy(() -> trigger(kind)).isSameAs(rejection);

            assertThat(userQuotaService.listAdminArchives()).isEmpty();
            assertThat(userQuotaService.getQuotaForUser("visitor").getArchiveToken()).isNull();
            assertThat(afterReady).isFalse();
        }

        @Test
        @DisplayName("旧任务迟到的接纳失败不撤回同一游客的新任务")
        void oldRejectionKeepsNewArchive() {
            var rejection = new java.util.concurrent.RejectedExecutionException("closed");
            var newest = new java.util.concurrent.atomic.AtomicReference<String>();
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            useExecutor(task -> {
                if (calls.getAndIncrement() == 0) {
                    newest.set(trigger("visitor"));
                    throw rejection;
                }
                submitted.add(task);
            });

            assertThatThrownBy(() -> trigger("visitor")).isSameAs(rejection);

            assertThat(userQuotaService.getQuotaForUser("visitor").getArchiveToken()).isEqualTo(newest.get());
            assertThat(submitted).hasSize(1);
            submitted.get(0).run();
            assertThat(userQuotaService.getArchive(newest.get()).getStatus()).isEqualTo("empty");
        }

        @Test
        @DisplayName("资源租约关闭失败仍释放租约并交付归档失败")
        void checkedLeaseFailureCompletesTask() {
            String token = userQuotaService.triggerAdminFileArchive(List.of(), "artworks", 0, null, () -> {
                leases.incrementAndGet();
                return () -> {
                    leases.decrementAndGet();
                    throw new java.io.IOException("lease close failed");
                };
            });

            assertThatCode(() -> submitted.get(0).run()).doesNotThrowAnyException();

            assertThat(userQuotaService.getArchive(token).getStatus()).isEqualTo("error");
            assertThat(leases).hasValue(0);
        }

        @ParameterizedTest
        @ValueSource(strings = {"visitor", "folders", "files"})
        @DisplayName("排队后数据库失效应交付失败且不执行归档与删源")
        void databaseFailureAfterAdmissionCompletesTask(String kind) {
            String token = trigger(kind);
            when(pixivDatabase.isUnavailable()).thenReturn(true);

            assertThatCode(() -> submitted.get(0).run()).doesNotThrowAnyException();

            assertThat(userQuotaService.getArchive(token).getStatus()).isEqualTo("error");
            assertThat(userQuotaService.getArchive(token).getArchivePath()).isNull();
            assertThat(afterReady).isFalse();
            assertThat(leases).hasValue(0);
            verifyNoInteractions(downloadConfig, workDeletionService, workAssetService);
        }

        @ParameterizedTest
        @ValueSource(strings = {"visitor", "folders", "files"})
        @DisplayName("排队任务取消后发生数据库失败仍保留取消终态")
        void cancelledTaskKeepsTerminalState(String kind) {
            String token = trigger(kind);
            var entry = userQuotaService.getArchive(token);
            userQuotaService.deleteArchive(token);
            when(pixivDatabase.isUnavailable()).thenReturn(true);

            assertThatCode(() -> submitted.get(0).run()).doesNotThrowAnyException();

            assertThat(userQuotaService.getArchive(token)).isNull();
            assertThat(entry.getStatus()).isEqualTo("cancelled");
            assertThat(afterReady).isFalse();
            assertThat(leases).hasValue(0);
        }
    }

    @Test
    @DisplayName("删除不存在的 token 应无异常")
    void shouldHandleDeleteNonExistentArchive() {
        assertThatCode(() -> userQuotaService.deleteArchive("nonexistent"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("timed-delete 应优先删除 moveFolder 并按 artworkId 删库")
    void shouldDeleteMovedFolderAndRecordDuringTimedCleanup() throws Exception {
        multiModeConfig.setPostDownloadMode("timed-delete");
        multiModeConfig.setDeleteAfterHours(1);

        Path originalFolder = Files.createDirectories(tempDir.resolve("12345"));
        Files.writeString(originalFolder.resolve("12345_p0.jpg"), "original");
        Path movedFolder = Files.createDirectories(tempDir.resolve("moved-folder"));
        Files.writeString(movedFolder.resolve("12345_p0.jpg"), "moved");

        ArtworkRecord artwork = new ArtworkRecord(
                12345L,
                "测试",
                originalFolder.toString(),
                1,
                "jpg",
                100L,
                true,
                movedFolder.toString(),
                200L,
                0,
                null,
                null,
                null
        );
        when(pixivDatabase.getArtworksOlderThan(anyLong())).thenReturn(List.of(artwork));
        when(pixivDatabase.getArtwork(12345L)).thenReturn(artwork);
        when(pixivDatabase.getFileNameTemplate(anyLong())).thenReturn("{artwork_id}_p{page}");
        when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());

        userQuotaService.cleanupTimedDeleteArtworks();

        assertThat(movedFolder.resolve("12345_p0.jpg")).doesNotExist();
        assertThat(movedFolder).isDirectory();
        assertThat(Files.exists(originalFolder)).isTrue();
        verify(pixivDatabase).deleteArtwork(12345L);
    }

    @Test
    @DisplayName("部分源文件缺失时不能因其它文件打包成功而删源")
    void partialArchiveDoesNotDeleteSources() throws Exception {
        when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
        Path source = Files.writeString(tempDir.resolve("present.txt"), "keep");
        var called = new java.util.concurrent.atomic.AtomicBoolean();
        String token = userQuotaService.triggerAdminFileArchive(List.of(
                ArchiveExportEntry.file(source, "present.txt"),
                ArchiveExportEntry.file(tempDir.resolve("missing.txt"), "missing.txt")),
                "artworks", 2, () -> called.set(true));
        assertThat(userQuotaService.getArchive(token).getStatus()).isEqualTo("error");
        assertThat(called).isFalse();
        assertThat(source).hasContent("keep");
        assertThat(tempDir.resolve("_archives").resolve(token + ".zip")).doesNotExist();
    }

    @Test
    @DisplayName("归档创建中数据库失效时不调用删源或发布成功")
    void databaseFailureStopsArchiveAfterPreparation() throws Exception {
        var available = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(pixivDatabase.isUnavailable()).thenAnswer(call -> !available.get());
        when(downloadConfig.getRootFolder()).thenAnswer(call -> {
            available.set(false);
            return tempDir.toString();
        });
        Path source = Files.writeString(tempDir.resolve("source.txt"), "keep");
        var afterReady = new java.util.concurrent.atomic.AtomicBoolean();
        String token = userQuotaService.triggerAdminFileArchive(List.of(
                ArchiveExportEntry.file(source, "source.txt")), "artworks", 1,
                () -> afterReady.set(true));
        assertThat(userQuotaService.getArchive(token).getStatus()).isEqualTo("error");
        assertThat(afterReady).isFalse();
        assertThat(source).hasContent("keep");
        assertThat(tempDir.resolve("_archives").resolve(token + ".zip")).doesNotExist();
    }

    @Test
    @DisplayName("内容发生等长替换且修改时间被保留时，完整 ZIP 可用并保留新版源文件")
    void changedSourceContentsPreventDeletionEvenWithTheSameAttributes() throws Exception {
        when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
        Path source = Files.writeString(tempDir.resolve("animation.frames.properties"), "0.jpg=25");
        var modified = Files.getLastModifiedTime(source);
        var replacement = new java.util.concurrent.atomic.AtomicBoolean();
        var deleted = new java.util.concurrent.atomic.AtomicBoolean();
        var pending = new ArrayList<Runnable>();
        var queued = new UserQuotaService(multiModeConfig, downloadConfig, pixivDatabase,
                TestI18nBeans.appMessages(), pending::add, locator, novelMetadataRepository, workDeletionService, workAssetService);
        String token = queued.triggerAdminFileArchive(List.of(ArchiveExportEntry.file(source, "timing")),
                "artworks", 1, () -> deleted.set(true));
        Path zipPath = tempDir.resolve("_archives").resolve(token + ".zip");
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
        when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
        Path source = Files.writeString(tempDir.resolve("source.txt"), "zip");
        var tasks = new ArrayList<Runnable>();
        var available = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(pixivDatabase.isUnavailable()).thenAnswer(call -> !available.get());
        var queued = new UserQuotaService(multiModeConfig, downloadConfig, pixivDatabase, TestI18nBeans.appMessages(),
                tasks::add, locator, novelMetadataRepository, workDeletionService, workAssetService);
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
        when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
        Path source = Files.writeString(tempDir.resolve("source.txt"), "keep in zip");
        String token = userQuotaService.triggerAdminFileArchive(List.of(
                ArchiveExportEntry.file(source, "source.txt")), "artworks", 1, () -> {
                    try { Files.delete(source); } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                    available.set(false);
                    throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
                });
        assertThat(userQuotaService.getArchive(token).getStatus()).isEqualTo("error");
        Path archive = tempDir.resolve("_archives").resolve(token + ".zip");
        assertThat(archive).exists();
        try (var zip = new java.util.zip.ZipFile(archive.toFile()); var input = zip.getInputStream(zip.getEntry("source.txt"))) {
            assertThat(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("keep in zip");
        }
    }

    @Test
    @DisplayName("创建中的归档取消后不执行删源并清理迟到产物")
    void cancelledBuildCannotDeleteSources() throws Exception {
        List<Runnable> submitted = new ArrayList<>();
        userQuotaService = new UserQuotaService(multiModeConfig, downloadConfig, pixivDatabase,
                TestI18nBeans.appMessages(), submitted::add, locator, novelMetadataRepository, workDeletionService, workAssetService);
        var called = new java.util.concurrent.atomic.AtomicBoolean();
        String token = userQuotaService.triggerAdminFileArchive(List.of(
                ArchiveExportEntry.bytes("a.txt", new byte[]{1})), "artworks", 1, () -> called.set(true));
        when(downloadConfig.getRootFolder()).thenAnswer(call -> {
            assertThat(userQuotaService.getArchive(token).getStatus()).isEqualTo("creating");
            userQuotaService.deleteArchive(token);
            return tempDir.toString();
        });
        submitted.get(0).run();
        assertThat(called).isFalse();
        assertThat(userQuotaService.getArchive(token)).isNull();
        assertThat(tempDir.resolve("_archives").resolve(token + ".zip")).doesNotExist();
    }

    @Test
    @DisplayName("已过期的排队归档不执行删源")
    void expiredBuildCannotDeleteSources() {
        List<Runnable> submitted = new ArrayList<>();
        multiModeConfig.getQuota().setArchiveExpireMinutes(-1);
        userQuotaService = new UserQuotaService(multiModeConfig, downloadConfig, pixivDatabase,
                TestI18nBeans.appMessages(), submitted::add, locator, novelMetadataRepository, workDeletionService, workAssetService);
        var called = new java.util.concurrent.atomic.AtomicBoolean();
        String token = userQuotaService.triggerAdminFileArchive(List.of(
                ArchiveExportEntry.bytes("a.txt", new byte[]{1})), "artworks", 1, () -> called.set(true));
        userQuotaService.cleanupExpiredArchives();
        submitted.get(0).run();
        assertThat(called).isFalse();
        assertThat(userQuotaService.getArchive(token)).isNull();
    }

    @Test
    @DisplayName("目录归档保留子目录结构和同名文件内容")
    void directoryArchivePreservesRelativePaths() throws Exception {
        when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
        Path folder = Files.createDirectories(tempDir.resolve("novel-1"));
        Files.writeString(Files.createDirectories(folder.resolve("a")).resolve("image.png"), "first");
        Files.writeString(Files.createDirectories(folder.resolve("b")).resolve("image.png"), "second");
        String token = userQuotaService.triggerAdminArchive(List.of(folder));
        assertThat(userQuotaService.getArchive(token).getStatus()).isEqualTo("ready");
        var content = new java.util.HashMap<String, String>();
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(userQuotaService.getArchive(token).getArchivePath()))) {
            ZipEntry item;
            while ((item = zip.getNextEntry()) != null) {
                content.put(item.getName(), new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        assertThat(content).containsEntry("novel-1/a/image.png", "first").containsEntry("novel-1/b/image.png", "second");
    }

    @Test
    @DisplayName("自动删除数据库失败时恢复作品并保留目录内无关文件")
    void timedDeleteRollsBackDatabaseFailure() throws Exception {
        multiModeConfig.setPostDownloadMode("timed-delete");
        when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
        Path folder = Files.createDirectories(tempDir.resolve("42"));
        Path image = Files.writeString(folder.resolve("42_p0.jpg"), "original");
        Path unrelated = Files.writeString(folder.resolve("notes.txt"), "user notes");
        ArtworkRecord record = new ArtworkRecord(42L, "title", folder.toString(), 1, "jpg", 1L,
                false, null, null, 0, false, null, null);
        when(pixivDatabase.getArtwork(42L)).thenReturn(record);
        when(pixivDatabase.getArtworksOlderThan(anyLong())).thenReturn(List.of(record));
        when(pixivDatabase.getFileNameTemplate(anyLong())).thenReturn("{artwork_id}_p{page}");
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("database unavailable"))
                .when(pixivDatabase).deleteArtwork(42L);
        userQuotaService.cleanupTimedDeleteArtworks();
        verify(pixivDatabase).deleteArtwork(42L);
        assertThat(image).hasContent("original");
        assertThat(unrelated).hasContent("user notes");
    }

    @Test
    @DisplayName("只有数字目录名但与登记路径不符时不能删除作品或记录")
    void numericDirectoryNameDoesNotAuthorizeDeletion() throws Exception {
        when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
        Path folder = Files.createDirectories(tempDir.resolve("42"));
        Path source = Files.writeString(folder.resolve("keep.txt"), "keep");
        when(pixivDatabase.getArtwork(42L)).thenReturn(new ArtworkRecord(42L, "title", "elsewhere", 1,
                "jpg", 1L, false, null, null, 0, false, null, null));
        userQuotaService.checkAndReserve("visitor", 1);
        userQuotaService.recordFolder("visitor", folder);
        String token = userQuotaService.triggerArchive("visitor");
        assertThat(userQuotaService.getArchive(token).getStatus()).isEqualTo("ready");
        assertThat(source).hasContent("keep");
        assertThat(userQuotaService.getQuotaForUser("visitor").getDownloadedFolders()).contains(folder);
        verify(pixivDatabase, never()).deleteArtwork(anyLong());
    }

    @Test
    @DisplayName("归档排队后修改请求列表和字节副本不改变实际 ZIP")
    void queuedExportKeepsEntrySnapshot() throws Exception {
        when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
        List<Runnable> submitted = new ArrayList<>();
        UserQuotaService queued = new UserQuotaService(multiModeConfig, downloadConfig, pixivDatabase,
                TestI18nBeans.appMessages(), submitted::add, locator, novelMetadataRepository,
                workDeletionService, workAssetService);
        var settings = mock(top.sywyar.pixivdownload.core.appconfig.MultiModeConfig.class);
        when(settings.getArchiveExpireMinutes()).thenReturn(60);
        var adapter = new QuotaArchiveExportServiceAdapter(queued, settings, workDeletionService,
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

    // ========== UserQuota inner class ==========

    @Nested
    @DisplayName("UserQuota - 用户配额对象")
    class UserQuotaTests {

        @Test
        @DisplayName("reset 应重置所有计数器")
        void shouldResetAllCounters() {
            UserQuotaService.UserQuota quota = new UserQuotaService.UserQuota("testuser");
            quota.getArtworksUsed().set(5);
            quota.getProxyCount().set(10);
            quota.getDownloadedFolders().add(Path.of("/test"));
            quota.setArchiveToken("some-token");

            quota.reset();

            assertThat(quota.getArtworksUsed().get()).isZero();
            assertThat(quota.getProxyCount().get()).isZero();
            assertThat(quota.getDownloadedFolders()).isEmpty();
            assertThat(quota.getArchiveToken()).isNull();
        }

        @Test
        @DisplayName("resetPackWindow 应仅重置打包计数")
        void shouldResetPackCountOnly() {
            UserQuotaService.UserQuota quota = new UserQuotaService.UserQuota("testuser");
            quota.getPackCount().set(5);
            quota.getArtworksUsed().set(3);

            quota.resetPackWindow();

            assertThat(quota.getPackCount().get()).isZero();
            assertThat(quota.getArtworksUsed().get()).isEqualTo(3); // 不受影响
        }
    }
    // ========== triggerAdminFileArchive / listAdminArchives ==========

    @Nested
    @DisplayName("triggerAdminFileArchive / listAdminArchives - 管理员压缩任务")
    class AdminFileArchiveTests {

        @Test
        @DisplayName("应打包文件与字节条目，记录元数据并在成功后执行回调")
        void shouldArchiveItemsAndRunAfterReady() throws Exception {
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
            Path src = Files.writeString(tempDir.resolve("a.txt"), "hello");
            java.util.concurrent.atomic.AtomicBoolean ran = new java.util.concurrent.atomic.AtomicBoolean(false);

            String token = userQuotaService.triggerAdminFileArchive(List.of(
                    ArchiveExportEntry.file(src, "works/a.txt", 11L),
                    ArchiveExportEntry.bytes("manifest.json", "[]".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            ), "artworks", 1, () -> ran.set(true));

            UserQuotaService.ArchiveEntry entry = userQuotaService.getArchive(token);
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
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
            Path a = Files.writeString(tempDir.resolve("a.txt"), "a");
            Path b = Files.writeString(tempDir.resolve("b.txt"), "b");
            Path c = Files.writeString(tempDir.resolve("c.txt"), "c");

            String token = userQuotaService.triggerAdminFileArchive(List.of(
                    ArchiveExportEntry.file(a, "w1/a.txt", 1L),
                    ArchiveExportEntry.file(b, "w1/b.txt", 1L),
                    ArchiveExportEntry.file(c, "w2/c.txt", 2L),
                    ArchiveExportEntry.bytes("manifest.json", "[]".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            ), "artworks", 2, null);

            UserQuotaService.ArchiveEntry entry = userQuotaService.getArchive(token);
            assertThat(entry.getStatus()).isEqualTo("ready");
            assertThat(entry.getProcessedWorks()).isEqualTo(2);
        }

        @Test
        @DisplayName("请求文件缺失时应报告失败且不执行回调")
        void shouldMarkEmptyWhenNothingWritten() {
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
            java.util.concurrent.atomic.AtomicBoolean ran = new java.util.concurrent.atomic.AtomicBoolean(false);

            String token = userQuotaService.triggerAdminFileArchive(List.of(
                    ArchiveExportEntry.file(tempDir.resolve("missing.png"), "x/missing.png")
            ), "artworks", 1, () -> ran.set(true));

            assertThat(userQuotaService.getArchive(token).getStatus()).isEqualTo("error");
            assertThat(ran).isFalse();
        }

        @Test
        @DisplayName("listAdminArchives 应仅包含管理员任务，不包含访客压缩包")
        void shouldListOnlyAdminArchives() {
            String userToken = userQuotaService.triggerArchive("user1");
            when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
            String adminToken = userQuotaService.triggerAdminFileArchive(List.of(
                    ArchiveExportEntry.bytes("manifest.json", "[]".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            ), "novels", 2, null);

            List<String> tokens = userQuotaService.listAdminArchives().stream()
                    .map(UserQuotaService.ArchiveEntry::getToken)
                    .toList();
            assertThat(tokens).contains(adminToken).doesNotContain(userToken);
        }
    }
}
