package top.sywyar.pixivdownload.download.controller;

import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.download.testsupport.WorkbenchTestMessages;
import top.sywyar.pixivdownload.download.ArtworkDownloadExecutor;
import top.sywyar.pixivdownload.download.DownloadStatus;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentity;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentityResolver;

import java.util.List;
import java.util.Locale;

import static org.hamcrest.Matchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("DownloadStatusController 单元测试")
class DownloadStatusControllerTest {
    private static final MessageResolver MESSAGES = WorkbenchTestMessages.messages();

    private MockMvc mockMvc;

    @Mock
    private ArtworkDownloadExecutor artworkDownloadExecutor;
    @Mock
    private RequestOwnerIdentityResolver requestOwnerIdentityResolver;

    @BeforeEach
    void setUp() {
        DownloadStatusController controller = new DownloadStatusController(
                artworkDownloadExecutor, requestOwnerIdentityResolver, MESSAGES, (ns, locale, key) -> java.util.Optional.of(key));
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    // ========== GET /api/download/status ==========



    // ========== GET /api/download/status/{artworkId} ==========

    @Nested
    @DisplayName("GET /api/download/status/{artworkId}")
    class GetDownloadStatusTests {

        @Test
        void keyedProgressDoesNotFallBackToAnUnrelatedDownload() throws Exception {
            when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.adminScope());
            var task = new DownloadStatus(5L, "exact run", 2);
            when(artworkDownloadExecutor.getScheduleStatus(5L, "9223372036854775800")).thenReturn(task);
            mockMvc.perform(get("/api/download/status/5").param("scheduleRunIdentity", "9223372036854775800"))
                    .andExpect(jsonPath("$.title").value("exact run"));
            mockMvc.perform(get("/api/download/status/5").param("scheduleRunIdentity", "1"))
                    .andExpect(jsonPath("$.success").value(false));
            when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.owner("another"));
            mockMvc.perform(get("/api/download/status/5").param("scheduleRunIdentity", "9223372036854775800"))
                    .andExpect(jsonPath("$.success").value(false));
        }

        @Test @DisplayName("目录错误在轮询请求语言下展开，保留稳定错误码")
        void directoryErrorUsesRequestLocale() throws Exception {
            var task = new DownloadStatus(12345L, "title", 1);
            task.setFailed(true);
            task.setCompleted(true);
            task.setErrorCode("directory-template.missing-variable");
            task.setErrorMessageKey(task.getErrorCode());
            task.setErrorMessageArgs(new Object[]{"username"});
            when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.adminScope());
            when(artworkDownloadExecutor.getDownloadStatus(12345L)).thenReturn(task);
            for (Locale locale : List.of(Locale.US, Locale.JAPAN)) {
                String reason = MESSAGES.get(locale, task.getErrorCode(), "username");
                mockMvc.perform(get("/api/download/status/12345").locale(locale))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.errorCode").value(task.getErrorCode()))
                        .andExpect(jsonPath("$.message").value(containsString(reason)));
            }
        }

        @Test
        @DisplayName("已存在的下载任务应返回状态")
        void shouldReturnDownloadStatus() throws Exception {
            DownloadStatus status = new DownloadStatus(12345L, "测试作品", 5);
            status.setDownloadedCount(3);
            status.setCurrentImageIndex(2);
            status.setDownloadPath("/path/to/download");
            when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.adminScope());
            when(artworkDownloadExecutor.getDownloadStatus(12345L)).thenReturn(status);

            mockMvc.perform(get("/api/download/status/12345"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.artworkId").value(12345))
                    .andExpect(jsonPath("$.totalImages").value(5))
                    .andExpect(jsonPath("$.downloadedCount").value(3));
        }

        @Test
        @DisplayName("不存在的下载任务应返回未找到")
        void shouldReturnNotFoundStatus() throws Exception {
            when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.adminScope());
            when(artworkDownloadExecutor.getDownloadStatus(99999L)).thenReturn(null);

            mockMvc.perform(get("/api/download/status/99999").locale(Locale.US))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.message").value("Download status for this artwork was not found"));
        }
    }

    @Test
    @DisplayName("轮询返回本身份的媒体等待状态，不调用管理员查询")
    void mediaProgressUsesOwnerQuery() throws Exception {
        var progress = top.sywyar.pixivdownload.download.ImageDownloadProgress.builder()
                .phase("ffmpeg-waiting").status("running").outputFormat("png")
                .outputIndex(1).outputCount(2).build();
        var download = new DownloadStatus(123L, "test", 1, "owner-a");
        download.setImageProgress(progress);
        download.setUploadProgress(new WorkUploadProgress(3, 10));
        when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.owner("owner-a"));
        when(artworkDownloadExecutor.getDownloadStatus(123L, "owner-a", false)).thenReturn(download);
        mockMvc.perform(get("/api/download/status/123"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.completed").value(false))
                .andExpect(jsonPath("$.uploadProgress.uploadedBytes").value(3))
                .andExpect(jsonPath("$.uploadProgress.totalBytes").value(10))
                .andExpect(jsonPath("$.imageProgress.phase").value("ffmpeg-waiting"))
                .andExpect(jsonPath("$.imageProgress.outputFormat").value("png"))
                .andExpect(jsonPath("$.imageProgress.progress").doesNotExist())
                .andExpect(jsonPath("$.imageProgress.command").doesNotExist())
                .andExpect(jsonPath("$.imageProgress.path").doesNotExist());
        mockMvc.perform(get("/api/download/status/456"))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.imageProgress").doesNotExist());
        verify(artworkDownloadExecutor, never()).getDownloadStatus(anyLong());
    }

    // ========== GET /api/download/status/active ==========

    @Test
    @DisplayName("GET /api/download/status/active 应返回活跃下载列表")
    void shouldReturnActiveDownloads() throws Exception {
        when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.adminScope());
        when(artworkDownloadExecutor.getDownloadStatus()).thenReturn(List.of(1L, 2L, 3L));

        mockMvc.perform(get("/api/download/status/active"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.artworkIds", hasSize(3)))
                .andExpect(jsonPath("$.artworkIds[0]").value(1))
                .andExpect(jsonPath("$.artworkIds[1]").value(2))
                .andExpect(jsonPath("$.artworkIds[2]").value(3));
    }
}
