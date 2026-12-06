package top.sywyar.pixivdownload.download.controller;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.download.testsupport.WorkbenchTestMessages;
import top.sywyar.pixivdownload.download.ArtworkDownloadExecutor;
import top.sywyar.pixivdownload.download.request.DownloadRequest;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentity;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentityResolver;

import java.util.List;
import java.util.Locale;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("DownloadTaskController 单元测试")
class DownloadTaskControllerTest {
    private static final MessageResolver MESSAGES = WorkbenchTestMessages.messages();

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = JsonMapper.builderWithJackson2Defaults().build();

    @Mock
    private ArtworkDownloadExecutor artworkDownloadExecutor;
    @Mock
    private RequestOwnerIdentityResolver requestOwnerIdentityResolver;


    @BeforeEach
    void setUp() {
        lenient().when(requestOwnerIdentityResolver.resolve(any()))
                .thenReturn(RequestOwnerIdentity.adminScope());
        DownloadTaskController controller = new DownloadTaskController(
                artworkDownloadExecutor, requestOwnerIdentityResolver, MESSAGES);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    // ========== POST /api/download/pixiv ==========

    @Nested
    @DisplayName("POST /api/download/pixiv")
    class DownloadPixivTests {

        @Test
        @DisplayName("合法请求应成功发起下载")
        void shouldStartDownload() throws Exception {
            var attempt = new top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadAttempt(
                    java.util.UUID.randomUUID(), "artwork", "12345");
            when(artworkDownloadExecutor.submitImages(isNull(), anyLong(), anyString(), anyList(), anyString(),
                    any(), any(), any())).thenReturn(attempt);

            DownloadRequest request = new DownloadRequest();
            request.setArtworkId(12345L);
            request.setTitle("测试作品");
            request.setImageUrls(List.of("https://i.pximg.net/img/12345_p0.jpg"));
            request.getOther().setImageFormats("webp");
            request.getOther().setUgoiraFormats("zip,webp");
            request.getOther().setMediaQuality(73);
            request.getOther().setMediaWebpLossless(true);
            request.getOther().setMediaMaximumEdge(1280);

            mockMvc.perform(post("/api/download/pixiv")
                            .locale(Locale.US)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(request)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.taskId").value(attempt.attemptId().toString()))
                    .andExpect(jsonPath("$.message").value("Download task has started"));
            verify(artworkDownloadExecutor).submitImages(isNull(), anyLong(), anyString(), anyList(), anyString(),
                    argThat(other -> other.isMediaOutputEnabled()
                            && other.resolveMediaOutputSettings().getQuality() == 73
                            && other.resolveMediaOutputSettings().isWebpLossless()
                            && other.resolveMediaOutputSettings().getMaximumEdge() == 1280), any(), any());
        }

        @Test
        @DisplayName("单作提交交给执行器处理")
        void partialHistoryDoesNotSkipDownload() throws Exception {
            mockMvc.perform(post("/api/download/pixiv").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"artworkId\":42,\"title\":\"test\",\"imageUrls\":[\"https://i.pximg.net/a.jpg\"]}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.alreadyDownloaded").doesNotExist());
            verify(artworkDownloadExecutor).submitImages(isNull(), anyLong(), anyString(), anyList(), anyString(), any(), any(), any());
        }

        @Test
        @DisplayName("非法输出参数在进入下载执行器前拒绝")
        void rejectsInvalidMediaOptionsBeforeAdmission() throws Exception {
            for (String option : List.of(
                    "\"mediaQuality\":0", "\"mediaMaximumEdge\":16384", "\"imageFormats\":\"invalid\"",
                    "\"mediaQuality\":1.5", "\"mediaMaximumEdge\":\"100\"", "\"mediaWebpLossless\":\"true\"")) {
                mockMvc.perform(post("/api/download/pixiv").contentType(MediaType.APPLICATION_JSON)
                                .content("{\"artworkId\":42,\"title\":\"test\",\"imageUrls\":[\"https://i.pximg.net/a.jpg\"],\"other\":{" + option + "}}"))
                        .andExpect(status().isBadRequest());
            }
            verify(artworkDownloadExecutor, never()).submitImages(isNull(), anyLong(), anyString(), anyList(), anyString(),
                    any(), any(), any());
        }

        @Test
        @DisplayName("非法 URL（非 pximg.net）应返回 400")
        void shouldReturn400ForInvalidUrl() throws Exception {
            DownloadRequest request = new DownloadRequest();
            request.setArtworkId(12345L);
            request.setTitle("测试");
            request.setImageUrls(List.of("https://evil.com/malicious.jpg"));

            mockMvc.perform(post("/api/download/pixiv")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(request)))
                    .andExpect(status().isBadRequest());
        }


        @Test
        @DisplayName("未认证请求传入 collectionId 时应被清空")
        void shouldStripCollectionIdForNonAdmin() throws Exception {
            when(requestOwnerIdentityResolver.resolve(any()))
                    .thenReturn(RequestOwnerIdentity.owner("owner-a"));

            DownloadRequest request = new DownloadRequest();
            request.setArtworkId(12345L);
            request.setTitle("测试");
            request.setImageUrls(List.of("https://i.pximg.net/img/12345_p0.jpg"));
            request.getOther().setCollectionId(42L);
            request.getOther().setImageFormats("webp");
            request.getOther().setMediaQuality(73);
            request.getOther().setMediaWebpLossless(true);
            request.getOther().setMediaMaximumEdge(1280);

            mockMvc.perform(post("/api/download/pixiv")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(request)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));

            verify(artworkDownloadExecutor).submitImages(isNull(),
                    eq(12345L),
                    eq("测试"),
                    eq(List.of("https://i.pximg.net/img/12345_p0.jpg")),
                    eq("https://www.pixiv.net/"),
                    argThat(other -> other != null && other.getCollectionId() == null && !other.isMediaOutputEnabled()
                            && other.resolveMediaOutputSettings().getImageFormats().equals(
                                    top.sywyar.pixivdownload.download.media.MediaOutputSettings.DEFAULT_IMAGE_FORMATS)
                            && other.resolveMediaOutputSettings().getQuality()
                                    == top.sywyar.pixivdownload.download.media.MediaOutputSettings.DEFAULT_QUALITY),
                    any(),
                    isNull()
            );
        }

        @Test
        @DisplayName("管理员的收藏夹设置传递给执行器")
        void adminKeepsCollectionSelection() throws Exception {
            when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.adminScope());

            DownloadRequest request = new DownloadRequest();
            request.setArtworkId(12345L);
            request.setTitle("测试");
            request.setImageUrls(List.of("https://i.pximg.net/img/12345_p0.jpg"));
            request.getOther().setCollectionId(88L);

            mockMvc.perform(post("/api/download/pixiv")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(request)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));

            verify(artworkDownloadExecutor).submitImages(isNull(),
                    eq(12345L),
                    eq("测试"),
                    eq(List.of("https://i.pximg.net/img/12345_p0.jpg")),
                    eq("https://www.pixiv.net/"),
                    argThat(other -> other != null && Long.valueOf(88L).equals(other.getCollectionId())),
                    any(),
                    isNull()
            );
        }
    }
}
