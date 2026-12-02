package top.sywyar.pixivdownload.core.download;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import top.sywyar.pixivdownload.author.AuthorService;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.db.ArtworkRecord;
import top.sywyar.pixivdownload.core.db.InsertArtworkArgument;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.core.download.request.RecoverMetadataRequest;
import top.sywyar.pixivdownload.i18n.AppMessages;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("ArtworkMetadataRecoveryService 单元测试")
class ArtworkMetadataRecoveryServiceTest {
    private static final AppMessages APP_MESSAGES = TestI18nBeans.appMessages();

    @TempDir
    Path tempDir;

    @Mock
    private DownloadConfig downloadConfig;
    @Mock
    private PixivDatabase pixivDatabase;
    @Mock
    private AuthorService authorService;

    private ArtworkMetadataRecoveryService recoveryService;

    @BeforeEach
    void setUp() {
        var directories = mock(top.sywyar.pixivdownload.core.asset.DownloadDirectories.class);
        lenient().when(directories.recoverArtwork(anyLong(), any(), any())).thenAnswer(invocation ->
                invocation.<java.util.function.BooleanSupplier>getArgument(2).getAsBoolean());
        recoveryService = new ArtworkMetadataRecoveryService(pixivDatabase, authorService, downloadConfig, APP_MESSAGES, directories);
    }

    @Test
    void backfillDoesNotRecreateWorkRemovedDuringMetadataFetch() {
        var bare = mock(ArtworkRecord.class);
        when(pixivDatabase.getArtwork(42L)).thenReturn(bare, (ArtworkRecord) null);
        assertThat(recoveryService.needsMetadata(42L)).isTrue();
        recoveryService.fill(42L, "title", 9L, "author", 0, false, "", 1);
        verify(pixivDatabase, never()).registerRecoveredArtwork(any(), anyList());
        verifyNoInteractions(authorService);
    }

    @Nested
    @DisplayName("recoverMetadata 两阶段恢复")
    class RecoverMetadataTests {

        @Test
        @DisplayName("连续页码缺少末页或未知总页数时不能恢复完整记录")
        void rejectsMissingLastPageOrUnknownPageCount() throws Exception {
            Path dir = Files.createDirectories(tempDir.resolve("33333"));
            Files.write(dir.resolve("33333_p0.jpg"), new byte[]{1});
            for (Integer count : new Integer[]{null, 0, 2}) {
                var request = new RecoverMetadataRequest("title", null, null, 0, false, "", count);
                assertThat(recoveryService.recoverMetadata(33333L, request)).isNull();
            }
            verify(pixivDatabase, never()).registerRecoveredArtwork(any(InsertArtworkArgument.class), anyList());
        }

        @BeforeEach
        void setupRootFolder() {
            lenient().when(downloadConfig.getRootFolder()).thenReturn(tempDir.toString());
            lenient().when(pixivDatabase.getUniqueTime()).thenReturn(1700000300L);
        }

        @Test
        @DisplayName("DB 已有完整记录（title 非空）应返回原记录，不覆盖任何字段")
        void shouldReturnExistingWhenTitlePresent() {
            ArtworkRecord existing = new ArtworkRecord(11111L, "原标题", "/folder",
                    3, "jpg", 1600000000L, false, null, null, 0, false, 999L, "原简介", 1L, null, null, null);
            when(pixivDatabase.getArtwork(11111L)).thenReturn(existing);
            RecoverMetadataRequest req = new RecoverMetadataRequest(
                    "新标题", 1234L, "newauthor", 1, true, "新简介", 2);

            ArtworkRecord result = recoveryService.recoverMetadata(11111L, req);

            assertThat(result).isSameAs(existing);
            verify(pixivDatabase).fillArtworkMetadataIfMissing(11111L, "新标题", 1, true, 1234L, "新简介");
            verify(pixivDatabase, never()).registerRecoveredArtwork(any(InsertArtworkArgument.class), anyList());
            verify(authorService, never()).fillMissing(anyLong(), any());
        }

        @Test
        @DisplayName("DB 有记录但 title 为空时应补齐缺失字段并上报作者")
        void shouldFillMissingFieldsWhenTitleEmpty() {
            ArtworkRecord bareRecord = new ArtworkRecord(22222L, "", "/folder",
                    2, "jpg", 1600000000L, false, null, null, null, null, null, "", 1L, null, null, null);
            ArtworkRecord enriched = new ArtworkRecord(22222L, "新标题", "/folder",
                    2, "jpg", 1600000000L, false, null, null, 1, true, 1234L, "新简介", 1L, null, null, null);
            when(pixivDatabase.getArtwork(22222L)).thenReturn(bareRecord, enriched);
            RecoverMetadataRequest req = new RecoverMetadataRequest(
                    "新标题", 1234L, "newauthor", 1, true, "新简介", 2);

            ArtworkRecord result = recoveryService.recoverMetadata(22222L, req);

            assertThat(result).isSameAs(enriched);
            verify(pixivDatabase).fillArtworkMetadataIfMissing(eq(22222L), eq("新标题"),
                    eq(1), eq(true), eq(1234L), eq("新简介"));
            verify(pixivDatabase, never()).registerRecoveredArtwork(any(InsertArtworkArgument.class), anyList());
            verify(authorService).fillMissing(1234L, "newauthor");
        }

        @Test
        @DisplayName("DB 无记录但磁盘有匹配文件时应写完整记录")
        void shouldWriteCompleteRecordWhenDbEmptyAndDiskMatches() throws Exception {
            long artworkId = 33333L;
            Path dir = Files.createDirectories(tempDir.resolve(String.valueOf(artworkId)));
            Files.write(dir.resolve("33333_p0.jpg"), new byte[]{1});
            Files.write(dir.resolve("33333_p1.jpg"), new byte[]{1});
            String absolute = dir.toAbsolutePath().toString();
            ArtworkRecord inserted = new ArtworkRecord(artworkId, "Pixiv 标题", absolute,
                    2, "jpg", 1700000300L, false, null, null, 1, true, 5678L, "简介", 1L, null, null, null);
            when(pixivDatabase.getArtwork(artworkId)).thenReturn(null, inserted);
            when(pixivDatabase.registerRecoveredArtwork(any(), anyList())).thenReturn(true);
            RecoverMetadataRequest req = new RecoverMetadataRequest(
                    "Pixiv 标题", 5678L, "auth", 1, true, "简介", 2);

            ArtworkRecord result = recoveryService.recoverMetadata(artworkId, req);

            assertThat(result).isSameAs(inserted);
            verify(pixivDatabase).registerRecoveredArtwork(eq(InsertArtworkArgument.builder()
                    .artworkId(artworkId)
                    .title("Pixiv 标题")
                    .folder(absolute)
                    .count(2)
                    .extensions("jpg")
                    .time(1700000300L)
                    .xRestrict(1)
                    .isAi(true)
                    .authorId(5678L)
                    .description("简介")
                    .build()), eq(java.util.List.of("jpg", "jpg")));
            verify(authorService).fillMissing(5678L, "auth");
        }

        @Test
        @DisplayName("DB 无记录且磁盘文件缺第 0 页时应返回 null 视为未下载")
        void shouldReturnNullWhenDiskFilesIncomplete() throws Exception {
            long artworkId = 66667L;
            Path dir = Files.createDirectories(tempDir.resolve(String.valueOf(artworkId)));
            Files.write(dir.resolve("66667_p1.jpg"), new byte[]{1});
            when(pixivDatabase.getArtwork(artworkId)).thenReturn(null);
            RecoverMetadataRequest req = new RecoverMetadataRequest(
                    "标题", 1234L, "auth", 0, false, "简介", 2);

            assertThat(recoveryService.recoverMetadata(artworkId, req)).isNull();
            verify(pixivDatabase, never()).registerRecoveredArtwork(any(InsertArtworkArgument.class), anyList());
            verify(authorService, never()).fillMissing(anyLong(), any());
        }

        @Test
        void acceptsCaseVariantsOnlyWhenTheRecordedNameResolvesToTheSameFile() throws Exception {
            long id = 45678L;
            Path folder = Files.createDirectory(tempDir.resolve(Long.toString(id)));
            Path upper = Files.writeString(folder.resolve(id + "_p0.JPG"), "image");
            recoveryService.recoverMetadata(id, new RecoverMetadataRequest(null, null, null, null, null, null, 1));
            boolean addressable = Files.exists(folder.resolve(id + "_p0.jpg"))
                    && Files.isSameFile(upper, folder.resolve(id + "_p0.jpg"));
            verify(pixivDatabase, times(addressable ? 1 : 0)).registerRecoveredArtwork(any(), eq(java.util.List.of("jpg")));
        }

        @Test
        void cannotClaimAPageWithALeadingZeroAlias() throws Exception {
            long id = 45679L;
            Path folder = Files.createDirectory(tempDir.resolve(Long.toString(id)));
            Path alias = Files.writeString(folder.resolve(id + "_p00.jpg"), "image");
            assertThat(recoveryService.recoverMetadata(id, new RecoverMetadataRequest(null, null, null, null, null, null, 1))).isNull();
            verify(pixivDatabase, never()).registerRecoveredArtwork(any(), anyList());
            assertThat(alias).exists();
        }

        @Test
        @DisplayName("DB 无记录且磁盘也无匹配文件时应返回 null")
        void shouldReturnNullWhenDbEmptyAndDiskEmpty() {
            when(pixivDatabase.getArtwork(44444L)).thenReturn(null);
            RecoverMetadataRequest req = new RecoverMetadataRequest(
                    "标题", 1234L, "auth", 0, false, "简介", 2);

            assertThat(recoveryService.recoverMetadata(44444L, req)).isNull();
            verify(pixivDatabase, never()).registerRecoveredArtwork(any(InsertArtworkArgument.class), anyList());
            verify(authorService, never()).fillMissing(anyLong(), any());
        }

        @Test
        @DisplayName("meta 为 null 时按空 meta 处理，不应抛异常")
        void shouldHandleNullMetaGracefully() throws Exception {
            long artworkId = 55555L;
            Path dir = Files.createDirectories(tempDir.resolve(String.valueOf(artworkId)));
            Files.write(dir.resolve("55555_p0.jpg"), new byte[]{1});
            when(pixivDatabase.getArtwork(artworkId)).thenReturn(null);

            ArtworkRecord result = recoveryService.recoverMetadata(artworkId, null);

            assertThat(result).isNull();
            verify(pixivDatabase, never()).registerRecoveredArtwork(any(InsertArtworkArgument.class), anyList());
        }
    }
}
