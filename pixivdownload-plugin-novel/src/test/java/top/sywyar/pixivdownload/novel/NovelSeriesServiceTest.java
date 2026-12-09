package top.sywyar.pixivdownload.novel;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import top.sywyar.pixivdownload.config.DownloadSettings;
import top.sywyar.pixivdownload.core.asset.storage.WorkFileOperations;
import top.sywyar.pixivdownload.core.pixiv.PixivImageDownloader;
import top.sywyar.pixivdownload.novel.testsupport.NovelTestMessages;
import top.sywyar.pixivdownload.novel.db.NovelDatabase;
import top.sywyar.pixivdownload.novel.db.NovelSeries;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("NovelSeriesService 插件所有权")
class NovelSeriesServiceTest {

    @TempDir
    Path tempDir;

    @Mock
    private NovelDatabase novelDatabase;

    @Mock
    private DownloadSettings downloadSettings;

    @Mock
    private PixivImageDownloader imageDownloader;

    @Mock
    private WorkFileOperations workFiles;

    @Test
    @DisplayName("系列封面使用经验证的扩展名更新数据库投影")
    void shouldOwnSeriesCoverPathExtensionAndProjection() throws Exception {
        when(downloadSettings.getRootFolder()).thenReturn(tempDir.toString());
        when(novelDatabase.getSeries(42L)).thenReturn(
                new NovelSeries(42L, "系列", 7L, 1L, null, null, null));
        Path expectedFolder = tempDir.resolve("novel-series-42").toAbsolutePath().normalize();
        when(imageDownloader.downloadImage(any(), any(), any(), eq("PHPSESSID=test"), any())).thenAnswer(call -> {
            Path stem = call.getArgument(2);
            java.nio.file.Files.writeString(stem.resolveSibling("cover.webp"), "image");
            return "webp";
        });
        org.mockito.Mockito.doAnswer(call -> {
            java.util.Map<Path, Path> writes = call.getArgument(0);
            assertThat(writes).containsOnlyKeys(expectedFolder.resolve("cover.webp"));
            assertThat(java.nio.file.Files.readString(writes.values().iterator().next())).isEqualTo("image");
            call.<Runnable>getArgument(3).run();
            return null;
        }).when(workFiles).changeFiles(any(), any(), any(), any(Runnable.class));
        NovelSeriesService service = new NovelSeriesService(
                novelDatabase, downloadSettings, imageDownloader, NovelTestMessages.messageResolver(), () -> true,
                workFiles, new TestRuntimePathProvider(tempDir));

        service.observeWithMetadata(
                42L,
                "系列",
                7L,
                "简介",
                "https://i.pximg.net/series/cover.webp",
                List.of(),
                "PHPSESSID=test");

        ArgumentCaptor<URI> source = ArgumentCaptor.forClass(URI.class);
        ArgumentCaptor<URI> referer = ArgumentCaptor.forClass(URI.class);
        ArgumentCaptor<Path> target = ArgumentCaptor.forClass(Path.class);
        verify(imageDownloader).downloadImage(
                source.capture(), referer.capture(), target.capture(), eq("PHPSESSID=test"), any());
        assertThat(source.getValue()).isEqualTo(URI.create("https://i.pximg.net/series/cover.webp"));
        assertThat(referer.getValue()).isEqualTo(URI.create("https://www.pixiv.net/novel/series/42"));
        assertThat(target.getValue().getParent()).doesNotExist();
        verify(novelDatabase).updateSeriesMetadata(42L, "简介", "webp", expectedFolder.toString());
    }

    @Test
    @DisplayName("系列查询后失去数据库时不开始封面下载或继续写记录")
    void rejectsLostDatabaseAfterSeriesQuery() throws Exception {
        var available = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(novelDatabase.getSeries(42L)).thenAnswer(call -> {
            available.set(false);
            return new NovelSeries(42L, "系列", 7L, 1L, null, null, null);
        });
        var service = new NovelSeriesService(novelDatabase, downloadSettings, imageDownloader,
                NovelTestMessages.messageResolver(), available::get, workFiles, new TestRuntimePathProvider(tempDir));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.observeWithMetadata(42L, "系列", 7L,
                "简介", "https://i.pximg.net/series/cover.webp", List.of(), ""))
                .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class);
        org.mockito.Mockito.verifyNoInteractions(imageDownloader, downloadSettings);
        org.mockito.Mockito.verify(novelDatabase, org.mockito.Mockito.never()).updateSeriesMetadata(
                org.mockito.ArgumentMatchers.anyLong(), any(), any(), any());
    }
}
