package top.sywyar.pixivdownload.download.controller;

import top.sywyar.pixivdownload.download.state.BatchPacing;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.AfterEach;
import top.sywyar.pixivdownload.testsupport.TestDirectoryCleanup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import top.sywyar.pixivdownload.download.request.BatchStateRequest;
import top.sywyar.pixivdownload.download.response.status.BatchStateResponse;
import top.sywyar.pixivdownload.download.state.BatchStateFiles;
import top.sywyar.pixivdownload.i18n.MessageResolver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("工作台状态保存与恢复")
class BatchStateControllerTest {
    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults().build();
    private static final String ENDPOINT = "/api/batch/state";
    @TempDir Path directory;

    @AfterEach
    void cleanDirectoryAfterResourcesClose() throws Exception {
        TestDirectoryCleanup.delete(directory);
    }

    @Test
    void pacingReadsDefaultsAppliesPartialUpdatesAndSurvivesRestart() throws Exception {
        var file = directory.resolve("pacing.json");
        var pacing = new BatchPacing(file);
        var messages = mock(MessageResolver.class);
        when(messages.get("error.request.param.invalid")).thenReturn("Invalid request parameters");
        var mvc = MockMvcBuilders.standaloneSetup(new BatchPacingController(pacing, messages)).build();
        String route = "/api/batch/pacing";
        mvc.perform(get(route)).andExpect(status().isOk()).andExpect(jsonPath("$.imageDelayMs").value(0))
                .andExpect(jsonPath("$.pageDelayMs").hasJsonPath());
        assertThat(file).doesNotExist();
        var put = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(route).contentType("application/json");
        mvc.perform(put.content("{\"imageDelayMs\":2147483647,\"pageDelayMs\":100}")).andExpect(status().isNoContent());
        mvc.perform(put.content("{\"imageDelayMs\":4}")).andExpect(status().isNoContent());
        assertThat(pacing.current().pageDelayMs()).isEqualTo(100);
        mvc.perform(put.content("{\"pageDelayMs\":null}")).andExpect(status().isNoContent());
        mvc.perform(put.content("{}")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.reason").value("required"));
        for (String bad : java.util.List.of("-1", "2147483648", "1.5", "\"2\"", "true", "null")) {
            mvc.perform(put.content("{\"imageDelayMs\":" + bad + "}")).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("/imageDelayMs"))
                    .andExpect(jsonPath("$.code").value("INVALID_TOOL_REQUEST"))
                    .andExpect(jsonPath("$.reason").value(bad.equals("-1") || bad.equals("2147483648") ? "out_of_range" : "type"));
        }
        mvc.perform(put.content("{\"pageDelayMs\":-1}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("/pageDelayMs"));
        mvc.perform(put.content("{\"another\":1}")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.reason").value("unknown_field"));
        var restarted = new BatchPacing(file);
        assertThat(restarted.current()).isEqualTo(new BatchPacing.Values(4, null));
    }

    @Test
    @DisplayName("缺失状态为空对象，完整替换后查询和重启均恢复原始 JSON")
    void persistsAndReloadsState() throws Exception {
        Path file = directory.resolve("owner/batch_state.json");
        BatchStateController controller = controller(file);
        controller.loadState();
        assertThat(state(controller)).isEqualTo("{}");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"state\":{\"template\":\"作品😀\",\"queue\":[1,2]}}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk());
        mvc.perform(get(ENDPOINT)).andExpect(status().isOk())
                .andExpect(jsonPath("$.state.template").value("作品😀"))
                .andExpect(jsonPath("$.state.queue[1]").value(2));
        BatchStateController restarted = controller(file);
        restarted.loadState();
        assertThat(state(restarted)).isEqualTo(state(controller));
        controller.saveState(request("{\"fresh\":true}"));
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo("{\"fresh\":true}");
        try (var entries = Files.list(file.getParent())) {
            assertThat(entries.toList()).containsExactly(file);
        }
    }

    @Test
    void migratesOnlyTheObsoleteQueueAndRejectsItOnSubsequentSaves() throws Exception {
        Path file = directory.resolve("batch_state.json");
        Files.writeString(file, "{\"pixiv_batch_queue\":[{\"id\":123}],\"pixiv_mode\":\"user\"}", StandardCharsets.UTF_8);
        var controller = controller(file);
        controller.loadState();
        assertThat(state(controller)).isEqualTo("{\"pixiv_mode\":\"user\"}");
        controller.saveState(request("{\"pixiv_batch_queue\":[],\"pixiv_mode\":\"series\"}"));
        controller.loadState();
        assertThat(state(controller)).isEqualTo("{\"pixiv_mode\":\"series\"}");
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo(state(controller));
    }

    @Test
    void archivedQueueMergesWithExistingEntriesAndUsesSnapshotForRemoval() throws Exception {
        var file = directory.resolve("batch_state.json");
        var legacy = directory.resolve("legacy-queue.json");
        Files.writeString(legacy, "[{\"kind\":\"illust\",\"id\":\"4\",\"status\":\"paused\"}]");
        var source = """
                {"pixiv_batch_queue":{"queue":[{"kind":"illust","id":"4","status":"failed"},
                 {"kind":"novel","id":4,"status":"idle","taskId":"old","imageProgress":2,"title":"saved"},
                 {"kind":"novel","id":7,"taskObserved":true}]}}
                """;
        try (var out = Files.newOutputStream(file)) {
            new top.sywyar.pixivdownload.download.state.BatchStateTransfer().copy("batch_state.json",
                    new java.io.ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)), null, out, false);
        }
        var controller = controller(file);
        controller.loadState();
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String route = "/api/batch/legacy-queue";
        var response = mvc.perform(get(route).param("limit", "1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.items[0].status").value("paused")).andReturn();
        var fp = JSON.readTree(response.getResponse().getContentAsByteArray()).path("fingerprint").asString();
        assertThat(fp).isEqualTo(java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(legacy))));
        controller.loadState();
        mvc.perform(get(route).param("offset", "1")).andExpect(jsonPath("$.fingerprint").value(fp))
                .andExpect(jsonPath("$.items[0].title").value("saved")).andExpect(jsonPath("$.items[0].taskId").doesNotExist())
                .andExpect(jsonPath("$.items[0].imageProgress").doesNotExist());
        mvc.perform(get(route).param("limit", "201")).andExpect(status().isBadRequest());
        String remove = "{\"fingerprint\":\"" + fp + "\",\"keys\":[{\"kind\":\"novel\",\"id\":\"4\"}]}";
        var removed = mvc.perform(post(route + "/remove").contentType(MediaType.APPLICATION_JSON).content(remove))
                .andExpect(jsonPath("$.total").value(1)).andReturn();
        mvc.perform(post(route + "/remove").contentType(MediaType.APPLICATION_JSON).content(remove)).andExpect(status().isConflict());
        var fresh = JSON.readTree(removed.getResponse().getContentAsByteArray()).path("fingerprint").asString();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(route).param("fingerprint", fp))
                .andExpect(status().isConflict());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(route).param("fingerprint", fresh))
                .andExpect(jsonPath("$.total").value(0));
        assertThat(legacy).doesNotExist();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"{\"pixiv_batch_queue\":\"invalid\"}", "[]", "{", ""})
    void invalidLegacyInputSurvivesStartupAndPreferenceWrites(String original) throws Exception {
        var file = directory.resolve("batch_state.json");
        Files.writeString(file, original);
        var controller = controller(file);
        controller.loadState();
        assertThat(controller.legacyQueue(0, 100).getStatusCode().value()).isEqualTo(500);
        assertThat(controller.saveState(request("{}")).getStatusCode().value()).isEqualTo(500);
        assertThat(Files.readString(file)).isEqualTo(original);
    }

    @Test
    @DisplayName("父路径不可写时传播失败，查询不发布未保存的状态")
    void failedDirectoryCreationDoesNotPublishCache() throws Exception {
        Path blocker = directory.resolve("blocked");
        Files.writeString(blocker, "preserved", StandardCharsets.UTF_8);
        BatchStateController controller = controller(blocker.resolve("batch_state.json"));
        assertThatThrownBy(() -> controller.saveState(request("{\"new\":true}")))
                .isInstanceOf(IOException.class);
        assertThat(state(controller)).isEqualTo("{}");
        assertThat(Files.readString(blocker, StandardCharsets.UTF_8)).isEqualTo("preserved");
    }

    @Test
    @DisplayName("目标替换失败保留已加载状态和冲突内容，清理临时文件后可重试")
    void failedReplacementKeepsPreviousState() throws Exception {
        Path file = directory.resolve("batch_state.json");
        Files.writeString(file, "{\"old\":true}", StandardCharsets.UTF_8);
        BatchStateController controller = controller(file);
        controller.loadState();
        Path backup = directory.resolve("previous.json");
        Files.move(file, backup);
        Files.createDirectory(file);
        Path blocker = file.resolve("occupied");
        Files.writeString(blocker, "preserved", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> controller.saveState(request("{\"new\":true}")))
                .isInstanceOf(IOException.class);
        assertThat(state(controller)).isEqualTo("{\"old\":true}");
        assertThat(Files.readString(backup, StandardCharsets.UTF_8)).isEqualTo(state(controller));
        assertThat(Files.readString(blocker, StandardCharsets.UTF_8)).isEqualTo("preserved");
        try (var entries = Files.list(directory)) {
            assertThat(entries.toList()).containsExactlyInAnyOrder(file, backup);
        }
        Files.delete(blocker);
        Files.delete(file);
        controller.saveState(request("{\"new\":true}"));
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo(state(controller));
    }

    @Test
    @DisplayName("并发整份保存后缓存、磁盘和重启读取属于同一份完整快照")
    void concurrentWritersPublishCompleteSnapshots() throws Exception {
        Path file = directory.resolve("batch_state.json");
        BatchStateController controller = controller(file);
        var executor = Executors.newFixedThreadPool(4);
        var start = new CountDownLatch(1);
        var futures = new ArrayList<Future<?>>();
        var snapshots = new ArrayList<String>();
        try {
            for (int i = 0; i < 24; i++) {
                String snapshot = JSON.createObjectNode().put("id", i)
                        .put("value", ("作品" + i).repeat(2048)).toString();
                snapshots.add(snapshot);
                futures.add(executor.submit(() -> {
                    start.await();
                    controller.saveState(request(snapshot));
                    // 活动请求通过状态接口读取；直接打开文件会在 Windows 上阻塞另一写入的替换。
                    assertThat(state(controller)).isIn(snapshots);
                    return null;
                }));
            }
            start.countDown();
            for (var future : futures) future.get(15, TimeUnit.SECONDS);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
        String saved = Files.readString(file, StandardCharsets.UTF_8);
        assertThat(saved).isIn(snapshots);
        assertThat(state(controller)).isEqualTo(saved);
        BatchStateController restarted = controller(file);
        restarted.loadState();
        assertThat(state(restarted)).isEqualTo(saved);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"state\":null}", "{\"state\":[]}", "{\"state\":42}", "{\"state\":\"text\"}"})
    @DisplayName("缺失或非对象状态返回 400，保留已保存内容")
    void rejectsInvalidState(String body) throws Exception {
        Path file = directory.resolve("batch_state.json");
        BatchStateController controller = controller(file);
        controller.saveState(request("{\"old\":true}"));
        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("error.request.param.invalid"));
        assertThat(state(controller)).isEqualTo("{\"old\":true}");
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo(state(controller));
    }


    @Test
    @DisplayName("单人模式在启动时交接已保存的首选 Cookie ID")
    void loadsPreferredCookieForMigration() throws Exception {
        Path file = directory.resolve("batch_state.json");
        Files.writeString(file, JSON.writeValueAsString(java.util.Map.of(
                "pixiv_credential_selection", "[\"preferred\",\"backup\"]")), StandardCharsets.UTF_8);
        BatchStateFiles files = mock(BatchStateFiles.class);
        when(files.stateFile()).thenReturn(file);
        when(files.legacyQueueFile()).thenReturn(file.resolveSibling("legacy-queue.json"));
        var ids = new java.util.ArrayList<String>();
        new BatchStateController(files, mock(MessageResolver.class), ids::add).loadState();
        assertThat(ids).containsExactly("preferred");
    }

    private BatchStateController controller(Path file) {
        BatchStateFiles files = mock(BatchStateFiles.class);
        when(files.stateFile()).thenReturn(file);
        when(files.legacyQueueFile()).thenReturn(file.resolveSibling("legacy-queue.json"));
        MessageResolver messages = mock(MessageResolver.class);
        when(messages.get("batch.legacy-unreadable")).thenReturn("Cannot read legacy queue");
        when(messages.get("batch.legacy-changed")).thenReturn("Snapshot changed");
        when(messages.get("error.request.param.invalid")).thenReturn("Invalid request parameters");
        return new BatchStateController(files, messages, null);
    }

    private static BatchStateRequest request(String state) throws IOException {
        return new BatchStateRequest(JSON.readTree(state));
    }

    private static String state(BatchStateController controller) {
        return ((BatchStateResponse) controller.getState().getBody()).getState();
    }
}
