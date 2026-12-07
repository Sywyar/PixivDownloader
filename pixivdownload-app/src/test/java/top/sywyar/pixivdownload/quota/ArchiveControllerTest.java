package top.sywyar.pixivdownload.quota;

import top.sywyar.pixivdownload.archive.AdminArchiveService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatcher;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import top.sywyar.pixivdownload.GlobalExceptionHandler;
import top.sywyar.pixivdownload.core.appconfig.ArchiveConfig;
import top.sywyar.pixivdownload.core.db.ArtworkRecord;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.setup.SetupService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
@DisplayName("ArchiveController 单元测试")
class ArchiveControllerTest {

    @TempDir
    Path tempDir;

    @Mock
    private AdminArchiveService archiveService;
    @Mock
    private SetupService setupService;
    @Mock
    private PixivDatabase pixivDatabase;

    private MockMvc mockMvc;
    private ArchiveConfig archiveConfig;

    @BeforeEach
    void setUp() {
        archiveConfig = new ArchiveConfig();
        archiveConfig.setExpireMinutes(60);

        ArchiveController controller = new ArchiveController(
                archiveService, archiveConfig, setupService, pixivDatabase, TestI18nBeans.appMessages());
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler(TestI18nBeans.appMessages()))
                .build();
    }

    @Test
    void emptyAndFailedArchivesStopAskingClientsToRetry() throws Exception {
        var token = java.util.UUID.randomUUID().toString();
        var entry = new AdminArchiveService.ArchiveEntry(token, Long.MAX_VALUE);
        when(archiveService.getArchive(token)).thenReturn(entry);
        var download = "/api/archive/download/" + token;
        mockMvc.perform(get(download)).andExpect(status().isAccepted());
        entry.setStatus("empty");
        mockMvc.perform(get(download)).andExpect(status().isNoContent());
        entry.setStatus("error");
        mockMvc.perform(get(download)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("archive.download.failed"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"/api/quota/init", "/api/quota/pack"})
    void removedQuotaEndpointsReturnNotFound(String path) throws Exception {
        mockMvc.perform(post(path)).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("未登录时管理员打包接口应返回 401")
    void shouldRejectAdminPackWhenNotLoggedIn() throws Exception {
        when(setupService.isAdminLoggedIn(any())).thenReturn(false);

                mockMvc.perform(post("/api/archive/pack-artworks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"artworkIds\":[1,2]}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("Unauthorized"));

        verify(archiveService, never()).triggerAdminArchive(any());
    }

    @Test
    @DisplayName("空作品列表应返回 400")
    void shouldReturn400ForEmptyArtworkIds() throws Exception {
                mockMvc.perform(post("/api/archive/pack-artworks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"artworkIds\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(containsString("no artworks to pack")));
    }

    @Test
    @DisplayName("没有可用文件夹时应返回 204")
    void shouldReturn204WhenNoValidFoldersFound() throws Exception {
        when(setupService.isAdminLoggedIn(any())).thenReturn(true);
        when(pixivDatabase.getArtwork(1L)).thenReturn(new ArtworkRecord(
                1L, "测试", tempDir.resolve("missing").toString(),
                1, "jpg", 100L, false, null, null, 0, null, null, null
        ));

        mockMvc.perform(post("/api/archive/pack-artworks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"artworkIds\":[1]}"))
                .andExpect(status().isNoContent());

        verify(archiveService, never()).triggerAdminArchive(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("会话及获准程序打包均优先使用 moveFolder")
    void shouldTriggerAdminArchiveWithResolvedFolders(boolean program) throws Exception {
        if (!program) when(setupService.isAdminLoggedIn(any())).thenReturn(true);
        when(archiveService.triggerAdminArchive(any())).thenReturn("archive-token");

        Path movedFolder = Files.createDirectories(tempDir.resolve("12345-moved"));
        when(archiveService.hasArchiveFolder(movedFolder)).thenReturn(true);
        when(pixivDatabase.getArtwork(12345L)).thenReturn(new ArtworkRecord(
                12345L, "测试", tempDir.resolve("12345").toString(),
                2, "jpg", 100L, true, movedFolder.toString(), 200L, 0, null, null, null
        ));

        when(pixivDatabase.getArtwork(12346L)).thenReturn(new ArtworkRecord(
                12346L, "second work", movedFolder.resolve(".").toString(),
                1, "jpg", 104L, false, null, null, 0, null, null, null
        ));

        var request = post("/api/archive/pack-artworks");
        if (program) request.requestAttr(top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity.REQUEST_ATTRIBUTE,
                new top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity(java.util.UUID.randomUUID(), java.util.Set.of("core:archives.create")));
        mockMvc.perform(request
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"artworkIds\":[12345,12346]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.archiveToken").value("archive-token"))
                .andExpect(jsonPath("$.archiveExpireSeconds").value(3600));

        verify(archiveService).hasArchiveFolder(movedFolder);
        verify(archiveService).triggerAdminArchive(argThat(pathListContains(movedFolder)));
        if (program) verify(setupService, never()).isAdminLoggedIn(any());
    }

    @Test
    void unavailableDatabaseUsesTheDocumentedServiceError() throws Exception {
        when(setupService.isAdminLoggedIn(any())).thenReturn(true);
        when(pixivDatabase.getArtwork(1L)).thenThrow(
                new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException());

        mockMvc.perform(post("/api/archive/pack-artworks").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"artworkIds\":[1]}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DATABASE_UNAVAILABLE"));

        verify(archiveService, never()).triggerAdminArchive(any());
    }

    private ArgumentMatcher<List<Path>> pathListContains(Path expected) {
        return paths -> paths != null && paths.size() == 1 && expected.equals(paths.get(0));
    }
    @Test
    @DisplayName("未登录时压缩任务列表接口应返回 401")
    void shouldRejectArchiveListWhenNotLoggedIn() throws Exception {
        when(setupService.isAdminLoggedIn(any())).thenReturn(false);

        mockMvc.perform(get("/api/archive/list"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("管理员应能获取未过期压缩任务列表及元数据")
    void shouldListAdminArchivesForAdmin() throws Exception {
        when(setupService.isAdminLoggedIn(any())).thenReturn(true);
        AdminArchiveService.ArchiveEntry entry = new AdminArchiveService.ArchiveEntry(
                "token-9", System.currentTimeMillis() + 60_000);
        entry.setStatus("ready");
        entry.setExportType("artworks");
        entry.setWorkCount(3);
        entry.setProcessedWorks(2);
        entry.setFileCount(8);
        when(archiveService.listAdminArchives()).thenReturn(List.of(entry));

        mockMvc.perform(get("/api/archive/list"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tasks[0].token").value("token-9"))
                .andExpect(jsonPath("$.tasks[0].status").value("ready"))
                .andExpect(jsonPath("$.tasks[0].exportType").value("artworks"))
                .andExpect(jsonPath("$.tasks[0].workCount").value(3))
                .andExpect(jsonPath("$.tasks[0].processedWorks").value(2))
                .andExpect(jsonPath("$.tasks[0].fileCount").value(8))
                .andExpect(jsonPath("$.tasks[0].sourceDeletion.status").value("not_requested"));
    }
}
