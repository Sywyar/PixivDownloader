package top.sywyar.pixivdownload.novelgallery.controller;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.http.converter.ResourceHttpMessageConverter;
import org.springframework.mock.http.MockHttpOutputMessage;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageAccess;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;
import top.sywyar.pixivdownload.core.work.model.WorkAssetFile;
import top.sywyar.pixivdownload.core.web.HttpParameterException;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.novel.NovelSeriesService;
import top.sywyar.pixivdownload.novel.db.NovelDatabase;
import top.sywyar.pixivdownload.novel.db.NovelRecord;
import top.sywyar.pixivdownload.novel.db.NovelDownloadedStatusRow;
import top.sywyar.pixivdownload.novelgallery.NovelBatchService;
import top.sywyar.pixivdownload.novelgallery.NovelGalleryService;
import top.sywyar.pixivdownload.novelgallery.NovelTagOption;
import top.sywyar.pixivdownload.core.work.model.WorkRestriction;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.model.WorkVisibilityScope;
import top.sywyar.pixivdownload.core.work.service.WorkAssetService;
import top.sywyar.pixivdownload.core.work.service.WorkVisibilityService;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("小说画廊可见性与批量下载状态")
class NovelGalleryControllerDownloadedBatchTest {

    private WorkAssetService assets;
    private WorkStorageAccess storage;
    private NovelDatabase novelDatabase;
    private NovelGalleryService novelGalleryService;
    private WorkVisibilityService workVisibilityService;
    private NovelGalleryController controller;

    @BeforeEach
    void setUp() {
        assets = mock(WorkAssetService.class);
        storage = mock(WorkStorageAccess.class);
        when(assets.hasCompleteFiles(WorkType.NOVEL, 1L)).thenReturn(true);
        novelDatabase = mock(NovelDatabase.class);
        novelGalleryService = mock(NovelGalleryService.class);
        workVisibilityService = mock(WorkVisibilityService.class);
        controller = new NovelGalleryController(
                novelGalleryService,
                mock(NovelBatchService.class),
                mock(NovelSeriesService.class),
                novelDatabase,
                assets,
                workVisibilityService, mock(top.sywyar.pixivdownload.i18n.MessageResolver.class), storage);
    }

    @Test
    void novelCoverStreamsStorageBytesAndClosesTheInput() throws Exception {
        Path cover = Path.of("fixture.jpg");
        byte[] image = {1, 2, 3};
        var closed = new AtomicBoolean();
        when(novelDatabase.hasActiveNovel(77L)).thenReturn(true);
        when(assets.thumbnail(WorkType.NOVEL, 77L, 0)).thenReturn(Optional.of(new WorkAssetFile(0, cover, "jpg")));
        when(storage.open(WorkStorageReference.file(cover))).thenReturn(new ByteArrayInputStream(image) {
            @Override public byte[] readAllBytes() {
                throw new AssertionError("Image read must be streamed");
            }

            @Override public void close() {
                closed.set(true);
            }
        });

        var response = controller.getNovelCover(77L, WorkVisibilityScope.unrestricted());
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("max-age=604800, public");
        assertThat(closed).isFalse();
        var message = new MockHttpOutputMessage();
        new ResourceHttpMessageConverter().write(response.getBody(), response.getHeaders().getContentType(), message);
        assertThat(message.getBodyAsBytes()).containsExactly(image);
        assertThat(closed).isTrue();
    }

    @Test
    void deletedNovelDoesNotServeStoredContentTranslationsOrImages() throws Exception {
        var record = mock(NovelRecord.class);
        when(record.deleted()).thenReturn(true);
        when(novelDatabase.getNovel(77L)).thenReturn(record);
        var scope = WorkVisibilityScope.unrestricted();
        assertThat(controller.getNovelContent(77L, null, null, scope).getStatusCode().value()).isEqualTo(404);
        assertThat(controller.getNovelContent(77L, "en", null, scope).getStatusCode().value()).isEqualTo(404);
        assertThat(controller.getNovelEmbeddedImage(77L, "picture", scope).getStatusCode().value()).isEqualTo(404);
        assertThat(controller.getNovelCover(77L, scope).getStatusCode().value()).isEqualTo(404);
        verifyNoInteractions(assets);
    }

    @Test
    void rejectsMalformedTranslationLookupBeforeCheckingAnyWork() {
        assertThatThrownBy(() -> controller.translatedTitles("ja", null, "9,no-id", WorkVisibilityScope.unrestricted()))
                .isInstanceOfSatisfying(HttpParameterException.class, failure -> {
                    assertThat(failure.in()).isEqualTo("query");
                    assertThat(failure.field()).isEqualTo("ids");
                });
        verifyNoInteractions(workVisibilityService, novelDatabase);
    }

    @Test
    @DisplayName("小说列表 HTTP 同时传递来源上传与创建日期")
    void forwardsMultipleDateRanges() throws Exception {
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
                .setCustomArgumentResolvers(new org.springframework.web.method.support.HandlerMethodArgumentResolver() {
                    public boolean supportsParameter(org.springframework.core.MethodParameter parameter) {
                        return parameter.getParameterType() == WorkVisibilityScope.class;
                    }
                    public Object resolveArgument(org.springframework.core.MethodParameter parameter,
                            org.springframework.web.method.support.ModelAndViewContainer container,
                            org.springframework.web.context.request.NativeWebRequest request,
                            org.springframework.web.bind.support.WebDataBinderFactory binder) {
                        return WorkVisibilityScope.unrestricted();
                    }
                }).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/gallery/novels")
                .param("uploadedFrom", "100").param("createdBefore", "200")
                .param("updatedFrom", "300").param("reuploadedBefore", "400"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        var captor = org.mockito.ArgumentCaptor.forClass(NovelGalleryService.NovelGalleryQuery.class);
        verify(novelGalleryService).query(captor.capture());
        assertThat(captor.getValue().uploadedFrom()).isEqualTo(100L);
        assertThat(captor.getValue().createdBefore()).isEqualTo(200L);
        assertThat(captor.getValue().updatedFrom()).isEqualTo(300L);
        assertThat(captor.getValue().reuploadedBefore()).isEqualTo(400L);
    }

    @Test
    @DisplayName("已登记但文件不完整的小说不进入已下载 ID 集合")
    void incompleteNovelIsNotDownloaded() {
        when(novelDatabase.getDownloadedStatuses(List.of(1L))).thenReturn(List.of(new NovelDownloadedStatusRow(1L, false)));
        when(assets.hasCompleteFiles(WorkType.NOVEL, 1L)).thenReturn(false);
        var response = controller.downloadedBatch(new NovelGalleryController.NovelDownloadedBatchRequest(List.of(1L)), WorkVisibilityScope.unrestricted());
        assertThat(response.getBody().novelIds()).isEmpty();
    }

    @Test
    @DisplayName("读取单本小说前应通过中性可见性端口校验")
    void findNovelRequiresVisibility() {
        WorkVisibilityScope scope = WorkVisibilityScope.unrestricted();

        var response = controller.findNovel(77L, scope);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        verify(workVisibilityService).requireVisible(scope, WorkType.NOVEL, 77L);
        verify(novelGalleryService).find(77L);
    }

    @Test
    @DisplayName("小说标签目录响应保留 tags 字段与标签投影")
    void tagListKeepsResponseShape() {
        when(novelGalleryService.listTags(null, 500, null)).thenReturn(List.of(
                new NovelTagOption(12L, "tag", "translated", 4L)));

        var response = controller.listNovelTags(null, 500, WorkVisibilityScope.unrestricted());
        var json = JsonMapper.builderWithJackson2Defaults().build().valueToTree(response);

        assertThat(json.path("tags").get(0).path("tagId").longValue()).isEqualTo(12L);
        assertThat(json.path("tags").get(0).path("name").textValue()).isEqualTo("tag");
        assertThat(json.path("tags").get(0).path("translatedName").textValue()).isEqualTo("translated");
        assertThat(json.path("tags").get(0).path("novelCount").longValue()).isEqualTo(4L);
    }

    @Test
    @DisplayName("管理员可同时取得有效记录与独立的软删除 ID")
    void adminCanRequestDeletedIdsSeparately() {
        List<Long> ids = List.of(1L, 2L, 3L);
        when(novelDatabase.getDownloadedStatuses(ids)).thenReturn(List.of(
                new NovelDownloadedStatusRow(1L, false),
                new NovelDownloadedStatusRow(2L, true)));

        var response = controller.downloadedBatch(
                new NovelGalleryController.NovelDownloadedBatchRequest(ids, true),
                WorkVisibilityScope.unrestricted());

        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().novelIds()).containsExactly(1L);
        assertThat(response.getBody().deletedNovelIds()).containsExactly(2L);
        verifyNoInteractions(workVisibilityService);
    }

    @Test
    @DisplayName("受邀访客即使请求软删除状态也只得到有效记录")
    void guestCannotRequestDeletedIds() {
        List<Long> ids = List.of(1L, 2L);
        when(novelDatabase.getDownloadedStatuses(ids)).thenReturn(List.of(
                new NovelDownloadedStatusRow(1L, false),
                new NovelDownloadedStatusRow(2L, true)));
        WorkRestriction restriction = guestRestriction();
        WorkVisibilityScope scope = WorkVisibilityScope.restricted(restriction, restriction);

        var response = controller.downloadedBatch(
                new NovelGalleryController.NovelDownloadedBatchRequest(ids, true), scope);

        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().novelIds()).containsExactly(1L);
        assertThat(response.getBody().deletedNovelIds()).isEmpty();
        verify(novelDatabase).getDownloadedStatuses(ids);
        verifyNoInteractions(workVisibilityService);
    }

    @Test
    @DisplayName("旧请求省略 includeDeleted 时默认不返回软删除 ID")
    void omittedIncludeDeletedDefaultsToFalse() throws Exception {
        var request = JsonMapper.builderWithJackson2Defaults().build().readValue(
                "{\"novelIds\":[1,2]}",
                NovelGalleryController.NovelDownloadedBatchRequest.class);
        when(novelDatabase.getDownloadedStatuses(request.novelIds())).thenReturn(List.of(
                new NovelDownloadedStatusRow(1L, false),
                new NovelDownloadedStatusRow(2L, true)));

        var response = controller.downloadedBatch(request, WorkVisibilityScope.unrestricted());

        assertThat(request.includeDeleted()).isFalse();
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().novelIds()).containsExactly(1L);
        assertThat(response.getBody().deletedNovelIds()).isEmpty();
    }

    @Test
    @DisplayName("空 ID 请求返回两个空列表")
    void emptyIdsReturnEmptyLists() {
        var response = controller.downloadedBatch(
                new NovelGalleryController.NovelDownloadedBatchRequest(List.of(), true),
                WorkVisibilityScope.unrestricted());

        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().novelIds()).isEmpty();
        assertThat(response.getBody().deletedNovelIds()).isEmpty();
        verify(novelDatabase).getDownloadedStatuses(List.of());
    }

    private static WorkRestriction guestRestriction() {
        return new WorkRestriction(Set.of(0), true, List.of(), true, List.of());
    }
}
