package top.sywyar.pixivdownload.download.controller;

import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;

import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import top.sywyar.pixivdownload.download.ArtworkDownloadExecutor;
import top.sywyar.pixivdownload.download.DownloadProgressEvent;
import top.sywyar.pixivdownload.download.DownloadStatus;
import top.sywyar.pixivdownload.download.response.status.DownloadResponse;
import top.sywyar.pixivdownload.download.response.status.SseStatusData;
import top.sywyar.pixivdownload.download.testsupport.WorkbenchTestMessages;
import top.sywyar.pixivdownload.plugin.api.stream.PluginStream;
import top.sywyar.pixivdownload.plugin.api.stream.PluginStreamRegistrar;
import top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTask;
import top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTaskRegistrar;
import top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTaskRejectedException;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentity;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentityResolver;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("SSEController 单元测试")
class SSEControllerTest {

    @Mock
    private TaskScheduler taskScheduler;
    @Mock
    private RequestOwnerIdentityResolver requestOwnerIdentityResolver;
    @Mock
    private ScheduledFuture<?> heartbeatFuture;

    @Mock
    private ArtworkDownloadExecutor artworkDownloadExecutor;

    private SSEController controller;
    private AggregatedSseCloseTokenCodec closeTokenCodec;
    private FakePluginStreamRegistrar pluginStreamRegistrar;
    private FakePluginRuntimeTaskRegistrar pluginRuntimeTaskRegistrar;

    @BeforeEach
    void setUp() {
        pluginStreamRegistrar = new FakePluginStreamRegistrar();
        pluginRuntimeTaskRegistrar = new FakePluginRuntimeTaskRegistrar();
        closeTokenCodec = new AggregatedSseCloseTokenCodec();
        controller = new SSEController(taskScheduler, requestOwnerIdentityResolver, WorkbenchTestMessages.messages(), (ns, locale, key) -> java.util.Optional.of(key),
                pluginStreamRegistrar, pluginRuntimeTaskRegistrar, closeTokenCodec, artworkDownloadExecutor);
        lenient().when(requestOwnerIdentityResolver.resolve(any()))
                .thenReturn(RequestOwnerIdentity.adminScope());
        lenient().when(taskScheduler.scheduleAtFixedRate(any(Runnable.class), eq(Duration.ofSeconds(30))))
                .thenAnswer(invocation -> heartbeatFuture);
    }

    @AfterEach
    void tearDown() {
        if (controller != null) {
            controller.shutdownProgressExecutor();
        }
        LocaleContextHolder.resetLocaleContext();
    }

    @Test
    @DisplayName("createSSEConnection 应按请求语言注册作品级连接并安排心跳")
    void shouldRegisterArtworkEmitterWithCurrentLocale() throws Exception {
        LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
        String ownerUuid = "123e4567-e89b-12d3-a456-426614174000";
        when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.owner(ownerUuid));
        MockHttpServletRequest request = requestWithUuid(ownerUuid);

        SseEmitter emitter = controller.createSSEConnection(12345L, request);

        String key = artworkEmitters().keySet().iterator().next();
        assertThat(key).startsWith("user:" + ownerUuid + ":12345#");
        assertThat(emitter.getTimeout()).isEqualTo(300000L);
        assertThat(artworkEmitters()).containsKey(key);
        assertThat(subscriptionLocale(artworkEmitters().get(key))).isEqualTo(Locale.SIMPLIFIED_CHINESE);
        assertThat(heartbeatTasks()).containsKey(key);
        verify(taskScheduler).scheduleAtFixedRate(any(Runnable.class), eq(Duration.ofSeconds(30)));
    }

    @Test
    @DisplayName("心跳调度明确拒绝时终结未提交的宿主包装器")
    void rejectedHeartbeatSchedulingDiscardsUnsubmittedWrapper() {
        when(taskScheduler.scheduleAtFixedRate(any(Runnable.class), eq(Duration.ofSeconds(30))))
                .thenThrow(new RejectedExecutionException("scheduler rejected"));

        assertThatThrownBy(() -> controller.createSSEConnection(
                12345L, new MockHttpServletRequest()))
                .isInstanceOf(RejectedExecutionException.class)
                .hasMessageContaining("scheduler rejected");

        assertThat(pluginRuntimeTaskRegistrar.tasks).hasSize(1);
        assertThat(pluginRuntimeTaskRegistrar.tasks.get(0).cancelled).isTrue();
        assertThat(pluginRuntimeTaskRegistrar.tasks.get(0).discarded).isTrue();
        assertThat(heartbeatTasks()).isEmpty();
        assertThat(artworkEmitters()).isEmpty();
    }

    @Test
    @DisplayName("sendStatusUpdate 应发送本地化的建连事件")
    void shouldSendLocalizedConnectionEstablishedPayload() throws Exception {
        RecordingSseEmitter emitter = new RecordingSseEmitter();
        putArtworkSubscription(12345L, emitter, Locale.US);

        controller.sendStatusUpdate(12345L);

        assertThat(emitter.events).hasSize(1);
        SentEvent event = emitter.events.get(0);
        assertThat(event.raw).contains("event:download-status");
        assertThat(event.payload).isInstanceOf(SseStatusData.class);

        SseStatusData payload = (SseStatusData) event.payload;
        assertThat(payload.getArtworkId()).isEqualTo(12345L);
        assertThat(payload.getStatus()).isEqualTo("Connecting");
        assertThat(payload.getMessage()).isEqualTo("SSE connection established");
        assertThat(JsonMapper.shared().valueToTree(payload).has("progress")).isFalse();
        assertThat(payload.isSuccess()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"3, 1, 1, 33", "50, 29, 29, 58", "3, 0, 0, 0", "0, -1, 0,"})
    @DisplayName("handleDownloadProgressEvent 应向作品级连接发送本地化进度")
    void shouldSendLocalizedProgressToArtworkEmitter(int total, int index, int downloaded, Integer percent) throws Exception {
        RecordingSseEmitter emitter = new RecordingSseEmitter();
        putArtworkSubscription(777L, emitter, Locale.SIMPLIFIED_CHINESE);

        DownloadStatus status = new DownloadStatus(777L, "test", total);
        status.setCurrentImageIndex(index);
        status.setDownloadedCount(downloaded);
        status.setFolderName("777");
        status.setUploadProgress(new WorkUploadProgress(4, 10));
        status.setPresentationAttributes(Map.of("xRestrict", "1", "ai", "true", "illustType", "1"));

        controller.handleDownloadProgressEvent(new DownloadProgressEvent(this, 777L, status, "user-1"));

        waitUntil(() -> emitter.events.size() == 1);
        assertThat(emitter.events).hasSize(1);
        SentEvent event = emitter.events.get(0);
        assertThat(event.raw).contains("event:download-status");

        SseStatusData payload = (SseStatusData) event.payload;
        assertThat(payload.getArtworkId()).isEqualTo(777L);
        assertThat(payload.getUploadProgress()).isEqualTo(new WorkUploadProgress(4, 10));
        assertThat(payload.getStatus()).isEqualTo("进度更新");
        assertThat(payload.getMessage()).isEqualTo("下载进度已更新");
        assertThat(payload.getCurrentImageIndex()).isEqualTo(index);
        assertThat(payload.getTotalImages()).isEqualTo(total);
        assertThat(payload.getDownloadedCount()).isEqualTo(downloaded);
        assertThat(payload.getProgress()).isEqualTo(percent);
        assertThat(JsonMapper.shared().valueToTree(payload).has("progress")).isEqualTo(percent != null);
        assertThat(payload.getFolderName()).isEqualTo("777");
        assertThat(payload.getTitle()).isEqualTo("test");
        assertThat(payload.getPresentationAttributes()).isEqualTo(status.getPresentationAttributes());
    }

    @Test
    @DisplayName("handleDownloadProgressEvent 应按 owner UUID 过滤聚合连接，并保留各自语言")
    void shouldFilterAggregatedSubscribersByOwnerAndLocale() throws Exception {
        RecordingSseEmitter matchingEmitter = new RecordingSseEmitter();
        RecordingSseEmitter otherEmitter = new RecordingSseEmitter();
        RecordingSseEmitter adminEmitter = new RecordingSseEmitter();

        putAggregatedSubscription("match", matchingEmitter, "user-1", false, Locale.US);
        putAggregatedSubscription("other", otherEmitter, "user-2", false, Locale.SIMPLIFIED_CHINESE);
        putAggregatedSubscription("admin", adminEmitter, null, true, Locale.SIMPLIFIED_CHINESE);

        DownloadStatus status = new DownloadStatus(888L, "test", 5);
        status.setCurrentImageIndex(0);
        status.setDownloadedCount(1);

        controller.handleDownloadProgressEvent(new DownloadProgressEvent(this, 888L, status, "user-1"));

        waitUntil(() -> matchingEmitter.events.size() == 1 && adminEmitter.events.size() == 1);
        assertThat(matchingEmitter.events).hasSize(1);
        assertThat(otherEmitter.events).isEmpty();
        assertThat(adminEmitter.events).hasSize(1);

        SseStatusData matchingPayload = (SseStatusData) matchingEmitter.events.get(0).payload;
        assertThat(matchingPayload.getStatus()).isEqualTo("Progress updated");
        assertThat(matchingPayload.getMessage()).isEqualTo("Download progress updated");

        SseStatusData adminPayload = (SseStatusData) adminEmitter.events.get(0).payload;
        assertThat(adminPayload.getStatus()).isEqualTo("进度更新");
        assertThat(adminPayload.getMessage()).isEqualTo("下载进度已更新");
    }

    @Test
    @DisplayName("媒体处理终态使用对应状态文案，取消和失败优先于完成")
    void mediaTerminalEventsUseStatusMessages() throws Exception {
        var emitter = new RecordingSseEmitter();
        putAggregatedSubscription("terminal", emitter, "owner-a", false, Locale.US);
        var messages = WorkbenchTestMessages.messages();

        for (String outcome : List.of("failed", "cancelled", "completed")) {
            var status = new DownloadStatus(123L, "media", 2, "owner-a");
            status.setCompleted(true);
            status.setFailed(!"completed".equals(outcome));
            status.setCancelled("cancelled".equals(outcome));
            status.setErrorMessage("conversion failed");
            status.setSuccessCount(1);
            int expectedEvents = emitter.events.size() + 1;

            controller.handleDownloadProgressEvent(new DownloadProgressEvent(this, 123L, status, "owner-a"));

            waitUntil(() -> emitter.events.size() == expectedEvents);
            var payload = (SseStatusData) emitter.events.get(expectedEvents - 1).payload;
            Object[] args = switch (outcome) {
                case "failed" -> new Object[]{"conversion failed"};
                case "completed" -> new Object[]{"1", "2"};
                default -> new Object[0];
            };
            assertThat(payload.getMessage()).isEqualTo(messages.get(Locale.US, "download.status." + outcome, args));
            assertThat(payload.isSuccess()).isTrue();
            assertThat(payload.getCancelled()).isEqualTo(status.isCancelled());
            assertThat(payload.getFailed()).isEqualTo(status.isFailed());
        }
    }

    @Test
    @DisplayName("聚合连接建立与既有心跳均恢复本身份活跃任务")
    void connectionAndHeartbeatReplayActiveMedia() {
        when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.owner("owner-a"));
        controller.createAggregatedSSEConnection(new MockHttpServletRequest());
        verify(artworkDownloadExecutor).activeStatuses("owner-a", false);
        var heartbeat = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(taskScheduler).scheduleAtFixedRate(heartbeat.capture(), eq(Duration.ofSeconds(30)));
        heartbeat.getValue().run();
        verify(artworkDownloadExecutor, times(2)).activeStatuses("owner-a", false);
    }

    @Test
    @DisplayName("媒体进度恢复仅推送可见 owner，空进度显式清除旧格式")
    void replaysMediaSnapshotsWithinOwnerScope() throws Exception {
        var emitter = new RecordingSseEmitter();
        putAggregatedSubscription("media", emitter, "owner-a", false, Locale.US);
        var own = new DownloadStatus(123L, "own", 1, "owner-a");
        own.setPresentationAttributes(Map.of("xRestrict", "2", "ai", "false", "illustType", "2"));
        own.setImageProgress(top.sywyar.pixivdownload.download.ImageDownloadProgress.builder()
                .phase("ffmpeg-waiting").status("running").outputFormat("png")
                .outputIndex(1).outputCount(2).build());
        var other = new DownloadStatus(456L, "private", 1, "owner-b");
        when(artworkDownloadExecutor.activeStatuses("owner-a", false)).thenReturn(List.of(own, other));
        Object subscription = aggregatedEmitters().get("media");
        assertThat((Boolean) ReflectionTestUtils.invokeMethod(controller, "sendActiveStatuses", subscription)).isTrue();
        assertThat(emitter.events).hasSize(1);
        var payload = (SseStatusData) emitter.events.get(0).payload;
        assertThat(payload.getArtworkId()).isEqualTo(123L);
        assertThat(payload.getImageProgress().getPhase()).isEqualTo("ffmpeg-waiting");
        assertThat(payload.getImageProgress().getProgress()).isNull();
        own.setImageProgress(null);
        ReflectionTestUtils.invokeMethod(controller, "sendActiveStatuses", subscription);
        var json = JsonMapper.builderWithJackson2Defaults().build().valueToTree(emitter.events.get(1).payload);
        assertThat(json.get("title").asString()).isEqualTo("own");
        assertThat(json.get("presentationAttributes").get("xRestrict").asString()).isEqualTo("2");
        assertThat(json.get("presentationAttributes").get("illustType").asString()).isEqualTo("2");
        assertThat(json.has("imageProgress")).isTrue();
        assertThat(json.get("imageProgress").isNull()).isTrue();
        assertThat(json.has("ugoiraProgress")).isTrue();
        assertThat(json.get("ugoiraProgress").isNull()).isTrue();
    }

    @Test
    @DisplayName("createAggregatedSSEConnection 应记录 owner UUID 和语言")
    void shouldRegisterAggregatedEmitterWithOwnerAndLocale() throws Exception {
        LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
        when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.owner(
                "123e4567-e89b-12d3-a456-426614174000"));

        MockHttpServletRequest request = requestWithUuid("123e4567-e89b-12d3-a456-426614174000");

        SseEmitter emitter = controller.createAggregatedSSEConnection(request);

        assertThat(emitter.getTimeout()).isEqualTo(86_400_000L);
        assertThat(aggregatedEmitters()).hasSize(1);

        Object subscription = aggregatedEmitters().values().iterator().next();
        assertThat(subscriptionLocale(subscription)).isEqualTo(Locale.SIMPLIFIED_CHINESE);
        assertThat(subscriptionOwnerUuid(subscription)).isEqualTo("123e4567-e89b-12d3-a456-426614174000");
        assertThat(subscriptionAdmin(subscription)).isFalse();
        assertThat(aggregatedHeartbeatTasks()).hasSize(1);
        verify(taskScheduler).scheduleAtFixedRate(any(Runnable.class), eq(Duration.ofSeconds(30)));
    }

    @Test
    @DisplayName("closeSSEConnection 应返回本地化响应并移除连接")
    void shouldCloseConnectionAndReturnLocalizedMessage() throws Exception {
        LocaleContextHolder.setLocale(Locale.US);
        when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.adminScope());

        RecordingSseEmitter emitter = new RecordingSseEmitter();
        putArtworkSubscription(999L, emitter, Locale.US);

        var response = controller.closeSSEConnection(999L, new MockHttpServletRequest());

        assertThat(response.getBody()).isNotNull();
        DownloadResponse body = response.getBody();
        assertThat(body.isSuccess()).isTrue();
        assertThat(body.getMessage()).isEqualTo("SSE connection has been closed safely");
        assertThat(artworkEmitters()).doesNotContainKey("admin:999");
        assertThat(emitter.completed).isTrue();
    }

    @Test
    @DisplayName("closeAggregatedSSEConnection 应取消心跳并完成聚合连接")
    void shouldCloseAggregatedConnectionAndCancelHeartbeat() throws Exception {
        String ownerUuid = "123e4567-e89b-12d3-a456-426614174000";
        RecordingSseEmitter emitter = new RecordingSseEmitter();
        putAggregatedSubscription("conn-1", emitter, ownerUuid, false, Locale.US);
        aggregatedHeartbeatTasks().put("conn-1", heartbeatTask(heartbeatFuture));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-User-UUID", ownerUuid);
        when(requestOwnerIdentityResolver.resolve(request)).thenReturn(RequestOwnerIdentity.owner(ownerUuid));
        String closeToken = createAggregatedCloseToken("conn-1", ownerUuid, false);

        var response = controller.closeAggregatedSSEConnection(closeToken, request);

        assertThat(response.getBody()).isInstanceOfSatisfying(DownloadResponse.class,
                body -> assertThat(body.isSuccess()).isTrue());
        assertThat(aggregatedEmitters()).doesNotContainKey("conn-1");
        assertThat(aggregatedHeartbeatTasks()).doesNotContainKey("conn-1");
        assertThat(emitter.events).hasSize(1);
        assertThat(emitter.events.get(0).raw).contains("event:sse-closing");
        assertThat(emitter.completed).isTrue();
        verify(heartbeatFuture).cancel(false);
    }

    @Test
    @DisplayName("closeAggregatedSSEConnection 应拒绝关闭不属于当前用户的聚合连接")
    void shouldRejectClosingAggregatedConnectionOwnedByAnotherUser() throws Exception {
        String ownerUuid = "123e4567-e89b-12d3-a456-426614174000";
        RecordingSseEmitter emitter = new RecordingSseEmitter();
        putAggregatedSubscription("conn-1", emitter, ownerUuid, false, Locale.US);
        aggregatedHeartbeatTasks().put("conn-1", heartbeatTask(heartbeatFuture));
        MockHttpServletRequest request = new MockHttpServletRequest();
        String otherOwnerUuid = "223e4567-e89b-12d3-a456-426614174000";
        request.addHeader("X-User-UUID", otherOwnerUuid);
        when(requestOwnerIdentityResolver.resolve(request)).thenReturn(RequestOwnerIdentity.owner(otherOwnerUuid));
        String closeToken = createAggregatedCloseToken("conn-1", ownerUuid, false);

        var response = controller.closeAggregatedSSEConnection(closeToken, request);

        assertThat(response.getStatusCode().value()).isEqualTo(403);
        assertThat(response.getBody()).isInstanceOfSatisfying(ApiErrorResponse.class,
                body -> assertThat(body.code()).isEqualTo("auth.unauthorized"));
        assertThat(aggregatedEmitters()).containsKey("conn-1");
        assertThat(aggregatedHeartbeatTasks()).containsKey("conn-1");
        assertThat(emitter.events).isEmpty();
        assertThat(emitter.completed).isFalse();
    }

    @Test
    @DisplayName("solo 管理员作用域但未认证时不得关闭管理员聚合连接")
    void shouldRejectAdminScopeWithoutAuthenticatedSession() throws Exception {
        RecordingSseEmitter emitter = new RecordingSseEmitter();
        putAggregatedSubscription("admin-conn", emitter, null, true, Locale.US);
        aggregatedHeartbeatTasks().put("admin-conn", heartbeatTask(heartbeatFuture));
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(requestOwnerIdentityResolver.isAdminAuthenticated(request)).thenReturn(false);
        String closeToken = createAggregatedCloseToken("admin-conn", null, true);

        var response = controller.closeAggregatedSSEConnection(closeToken, request);

        assertThat(response.getStatusCode().value()).isEqualTo(403);
        assertThat(aggregatedEmitters()).containsKey("admin-conn");
        assertThat(aggregatedHeartbeatTasks()).containsKey("admin-conn");
        assertThat(emitter.completed).isFalse();
    }

    @Test
    @DisplayName("真实管理员认证可关闭管理员聚合连接")
    void shouldAllowAuthenticatedAdminToCloseAdminSubscription() throws Exception {
        RecordingSseEmitter emitter = new RecordingSseEmitter();
        putAggregatedSubscription("admin-conn", emitter, null, true, Locale.US);
        aggregatedHeartbeatTasks().put("admin-conn", heartbeatTask(heartbeatFuture));
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(requestOwnerIdentityResolver.isAdminAuthenticated(request)).thenReturn(true);
        String closeToken = createAggregatedCloseToken("admin-conn", null, true);

        var response = controller.closeAggregatedSSEConnection(closeToken, request);

        assertThat(response.getBody()).isInstanceOfSatisfying(DownloadResponse.class,
                body -> assertThat(body.isSuccess()).isTrue());
        assertThat(aggregatedEmitters()).doesNotContainKey("admin-conn");
        assertThat(aggregatedHeartbeatTasks()).doesNotContainKey("admin-conn");
        assertThat(emitter.completed).isTrue();
    }

    @Test
    @DisplayName("进度发送失败时应清理并 complete 聚合连接以释放异步请求")
    void shouldCleanupAndCompleteAggregatedConnectionAfterSendFailure() throws Exception {
        FailingSseEmitter emitter = new FailingSseEmitter();
        putAggregatedSubscription("broken", emitter, "user-1", false, Locale.US);
        aggregatedHeartbeatTasks().put("broken", heartbeatTask(heartbeatFuture));

        DownloadStatus status = new DownloadStatus(123L, "test", 1);
        status.setDownloadedCount(1);

        controller.handleDownloadProgressEvent(new DownloadProgressEvent(this, 123L, status, "user-1"));

        waitUntil(() -> !aggregatedEmitters().containsKey("broken"));
        assertThat(aggregatedEmitters()).doesNotContainKey("broken");
        assertThat(aggregatedHeartbeatTasks()).doesNotContainKey("broken");
        assertThat(emitter.completed).isTrue();
        verify(heartbeatFuture).cancel(false);
    }

    @Test
    @DisplayName("正常关闭事件发送失败时作品级与聚合连接仍 complete")
    void normalCloseSendFailureStillCompletesBothConnectionKinds() throws Exception {
        when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.adminScope());
        FailingSseEmitter artwork = new FailingSseEmitter();
        putArtworkSubscription(781L, artwork, Locale.US);
        heartbeatTasks().put("admin:781", heartbeatTask(heartbeatFuture));

        controller.closeSSEConnection(781L, new MockHttpServletRequest());

        FailingSseEmitter aggregated = new FailingSseEmitter();
        putAggregatedSubscription("close-failed", aggregated, null, true, Locale.US);
        aggregatedHeartbeatTasks().put("close-failed", heartbeatTask(heartbeatFuture));
        when(requestOwnerIdentityResolver.isAdminAuthenticated(any())).thenReturn(true);
        String token = createAggregatedCloseToken("close-failed", null, true);
        controller.closeAggregatedSSEConnection(token, new MockHttpServletRequest());

        assertThat(artwork.completed).isTrue();
        assertThat(aggregated.completed).isTrue();
        assertThat(artworkEmitters()).isEmpty();
        assertThat(aggregatedEmitters()).isEmpty();
        verify(heartbeatFuture, times(2)).cancel(false);
    }

    @Test
    @DisplayName("作品级 / 聚合连接注册进 owner-scoped 推流端口；宿主关闭时全部清理")
    void registersStreamsUnderOwningPluginAndClosesThemOnTeardown() {
        when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.adminScope());

        controller.createSSEConnection(111L, new MockHttpServletRequest());
        controller.createAggregatedSSEConnection(new MockHttpServletRequest());
        assertThat(pluginStreamRegistrar.activeStreamCount()).isEqualTo(2);

        // 拥有它的插件 quiesce / 卸载 → 宿主关闭 owner-scoped registrar → 关闭全部连接并释放引用
        int closed = pluginStreamRegistrar.closeAll();

        assertThat(closed).isEqualTo(2);
        assertThat(pluginStreamRegistrar.activeStreamCount()).isZero();
        simulateEmitterCompletionCleanup();
        assertThat(artworkEmitters()).isEmpty();
        assertThat(aggregatedEmitters()).isEmpty();
    }

    @Test
    @DisplayName("宿主关闭作品级连接时客户端收到 plugin-unavailable 事件并被 complete")
    void hostCloseSendsUnavailableEventToArtworkClient() throws Exception {
        RecordingSseEmitter emitter = new RecordingSseEmitter();
        putArtworkSubscription(777L, emitter, Locale.US);
        pluginStreamRegistrar.register("artwork:777",
                unavailableStream(emitter, "temporarily unavailable"));

        pluginStreamRegistrar.closeAll();
        ReflectionTestUtils.invokeMethod(controller, "cleanupArtworkEmitter", "admin:777");

        assertThat(emitter.events).hasSize(1);
        assertThat(emitter.events.get(0).raw)
                .contains("event:plugin-unavailable")
                .contains("temporarily unavailable");
        assertThat(emitter.completed).isTrue();
        assertThat(artworkEmitters()).doesNotContainKey("admin:777");
    }

    @Test
    @DisplayName("同一作品的两个连接使用精确 stream token，quiesce 会同时关闭")
    void duplicateArtworkConnectionsAreBothClosedOnQuiesce() {
        when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.adminScope());
        controller.createSSEConnection(779L, new MockHttpServletRequest());
        controller.createSSEConnection(779L, new MockHttpServletRequest());

        assertThat(artworkEmitters()).hasSize(2);
        assertThat(pluginStreamRegistrar.activeStreamCount()).isEqualTo(2);

        assertThat(pluginStreamRegistrar.closeAll()).isEqualTo(2);
        simulateEmitterCompletionCleanup();
        assertThat(artworkEmitters()).isEmpty();
        assertThat(heartbeatTasks()).isEmpty();
        assertThat(pluginStreamRegistrar.activeStreamCount()).isZero();
    }

    @Test
    @DisplayName("旧连接 completion 只注销自己的 token，不会移除同作品新连接")
    void oldArtworkCompletionDoesNotRemoveNewConnection() throws Exception {
        when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.adminScope());
        SseEmitter oldEmitter = controller.createSSEConnection(780L, new MockHttpServletRequest());
        SseEmitter newEmitter = controller.createSSEConnection(780L, new MockHttpServletRequest());
        var oldEntry = artworkEmitters().entrySet().stream()
                .filter(entry -> subscriptionEmitter(entry.getValue()) == oldEmitter)
                .findFirst().orElseThrow();

        ReflectionTestUtils.invokeMethod(
                controller, "cleanupArtworkEmitter", oldEntry.getKey(), oldEntry.getValue());

        assertThat(artworkEmitters()).hasSize(1);
        assertThat(subscriptionEmitter(artworkEmitters().values().iterator().next()))
                .isSameAs(newEmitter);
        assertThat(pluginStreamRegistrar.activeStreamCount()).isEqualTo(1);

        assertThat(pluginStreamRegistrar.closeAll()).isEqualTo(1);
        simulateEmitterCompletionCleanup();
        assertThat(artworkEmitters()).isEmpty();
    }

    @Test
    @DisplayName("context 关闭的兜底清理会中断阻塞中的进度 flush 并等待执行器退出")
    void contextCloseFallbackInterruptsBlockingProgressFlush() throws Exception {
        BlockingSseEmitter emitter = new BlockingSseEmitter();
        putAggregatedSubscription("blocking-progress", emitter, "user-1", false, Locale.US);
        DownloadStatus status = new DownloadStatus(782L, "title", 1);
        status.setDownloadedCount(1);
        controller.handleDownloadProgressEvent(
                new DownloadProgressEvent(this, 782L, status, "user-1"));
        assertThat(emitter.sendEntered.await(5, TimeUnit.SECONDS)).isTrue();

        AtomicReference<Throwable> closeFailure = new AtomicReference<>();
        Thread close = new Thread(() -> {
            try {
                controller.shutdownProgressExecutor();
            } catch (Throwable failure) {
                closeFailure.set(failure);
            }
        }, "sse-progress-context-close");
        close.start();
        close.join(5000);

        assertThat(close.isAlive()).isFalse();
        assertThat(closeFailure.get()).isNull();
        emitter.releaseSend.countDown();
        ReflectionTestUtils.invokeMethod(controller, "cleanupAggregatedEmitter", "blocking-progress");
    }

    @Test
    @DisplayName("context 关闭的兜底清理会撤销并移除所有 heartbeat 包装器")
    void contextCloseFallbackCancelsHeartbeatWrappers() {
        heartbeatTasks().put("artwork-heartbeat", heartbeatTask(heartbeatFuture));
        aggregatedHeartbeatTasks().put("aggregated-heartbeat", heartbeatTask(heartbeatFuture));

        controller.shutdownProgressExecutor();

        assertThat(heartbeatTasks()).isEmpty();
        assertThat(aggregatedHeartbeatTasks()).isEmpty();
        verify(heartbeatFuture, times(2)).cancel(false);
    }

    @Test
    @DisplayName("插件不可用事件发送失败时作品级与聚合连接仍 complete 并清理心跳")
    void unavailableSendFailureStillCompletesEmittersAndCancelsHeartbeats() throws Exception {
        FailingSseEmitter artwork = new FailingSseEmitter();
        FailingSseEmitter aggregated = new FailingSseEmitter();
        putArtworkSubscription(778L, artwork, Locale.US);
        putAggregatedSubscription("broken-aggregate", aggregated, "user-1", false, Locale.US);
        heartbeatTasks().put("admin:778", heartbeatTask(heartbeatFuture));
        aggregatedHeartbeatTasks().put("broken-aggregate", heartbeatTask(heartbeatFuture));
        pluginStreamRegistrar.register("artwork:778",
                unavailableStream(artwork, "temporarily unavailable"));
        pluginStreamRegistrar.register("aggregated:broken",
                unavailableStream(aggregated, "temporarily unavailable"));

        assertThat(pluginStreamRegistrar.closeAll()).isEqualTo(2);
        ReflectionTestUtils.invokeMethod(controller, "cleanupArtworkEmitter", "admin:778");
        ReflectionTestUtils.invokeMethod(controller, "cleanupAggregatedEmitter", "broken-aggregate");

        assertThat(artwork.completed).isTrue();
        assertThat(aggregated.completed).isTrue();
        assertThat(artworkEmitters()).doesNotContainKey("admin:778");
        assertThat(aggregatedEmitters()).doesNotContainKey("broken-aggregate");
        assertThat(heartbeatTasks()).doesNotContainKey("admin:778");
        assertThat(aggregatedHeartbeatTasks()).doesNotContainKey("broken-aggregate");
        verify(heartbeatFuture, times(2)).cancel(false);
    }

    @Test
    @DisplayName("作品级连接正常关闭后不在宿主登记端口残留 token")
    void normalCloseUnregistersStream() {
        when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.adminScope());
        controller.createSSEConnection(222L, new MockHttpServletRequest());
        assertThat(pluginStreamRegistrar.activeStreamCount()).isEqualTo(1);

        controller.closeSSEConnection(222L, new MockHttpServletRequest());

        assertThat(pluginStreamRegistrar.activeStreamCount()).isZero();
    }

    @Test
    @DisplayName("宿主持有的关闭回调只弱引用 emitter 并捕获预解析文案")
    void registeredCloseCallbacksDoNotCapturePluginBeansOrContext() throws Exception {
        when(requestOwnerIdentityResolver.resolve(any())).thenReturn(RequestOwnerIdentity.adminScope());
        controller.createSSEConnection(223L, new MockHttpServletRequest());
        controller.createAggregatedSSEConnection(new MockHttpServletRequest());

        assertThat(pluginStreamRegistrar.registeredStreams()).hasSize(2);
        for (PluginStream stream : pluginStreamRegistrar.registeredStreams()) {
            List<Object> captured = new ArrayList<>();
            for (Field field : stream.getClass().getDeclaredFields()) {
                field.setAccessible(true);
                captured.add(field.get(stream));
            }
            assertThat(captured)
                    .hasSize(2)
                    .allMatch(value -> value instanceof WeakReference<?> || value instanceof String);
            assertThat(captured).filteredOn(WeakReference.class::isInstance).singleElement()
                    .satisfies(reference -> assertThat(((WeakReference<?>) reference).get())
                            .isInstanceOf(SseEmitter.class));
            assertThat(captured).filteredOn(String.class::isInstance).hasSize(1);
            assertThat(captured).noneMatch(value -> value instanceof SSEController);
        }
    }

    private PluginStream unavailableStream(SseEmitter emitter, String unavailableMessage) {
        return ReflectionTestUtils.invokeMethod(
                controller,
                "unavailableStream",
                emitter,
                unavailableMessage);
    }

    private void simulateEmitterCompletionCleanup() {
        for (String subscriptionKey : List.copyOf(artworkEmitters().keySet())) {
            ReflectionTestUtils.invokeMethod(controller, "cleanupArtworkEmitter", subscriptionKey);
        }
        for (String connectionId : List.copyOf(aggregatedEmitters().keySet())) {
            ReflectionTestUtils.invokeMethod(controller, "cleanupAggregatedEmitter", connectionId);
        }
    }

    @SuppressWarnings("unchecked")
    private ConcurrentHashMap<String, Object> artworkEmitters() {
        return (ConcurrentHashMap<String, Object>) ReflectionTestUtils.getField(controller, "emitters");
    }

    @SuppressWarnings("unchecked")
    private ConcurrentHashMap<String, PluginRuntimeTask> heartbeatTasks() {
        return (ConcurrentHashMap<String, PluginRuntimeTask>) ReflectionTestUtils.getField(controller, "heartbeatTasks");
    }

    @SuppressWarnings("unchecked")
    private ConcurrentHashMap<String, Object> aggregatedEmitters() {
        return (ConcurrentHashMap<String, Object>) ReflectionTestUtils.getField(controller, "aggregatedEmitters");
    }

    @SuppressWarnings("unchecked")
    private ConcurrentHashMap<String, PluginRuntimeTask> aggregatedHeartbeatTasks() {
        return (ConcurrentHashMap<String, PluginRuntimeTask>) ReflectionTestUtils.getField(
                controller, "aggregatedHeartbeats");
    }

    private PluginRuntimeTask heartbeatTask(ScheduledFuture<?> cancellation) {
        PluginRuntimeTask task = pluginRuntimeTaskRegistrar.registerPeriodic(() -> {
        });
        task.bindCancellation(cancellation);
        return task;
    }

    private void putArtworkSubscription(Long artworkId, SseEmitter emitter, Locale locale) throws Exception {
        artworkEmitters().put("admin:" + artworkId,
                instantiateInnerRecord("ArtworkSubscription", emitter, artworkId, null, true, locale));
    }

    private void putAggregatedSubscription(
            String connectionId,
            SseEmitter emitter,
            String ownerUuid,
            boolean admin,
            Locale locale) throws Exception {
        aggregatedEmitters().put(connectionId,
                instantiateInnerRecord("AggregatedSubscription", emitter, ownerUuid, admin, locale));
    }

    private Object instantiateInnerRecord(String simpleName, Object... args) throws Exception {
        Class<?> recordClass = Arrays.stream(SSEController.class.getDeclaredClasses())
                .filter(candidate -> candidate.getSimpleName().equals(simpleName))
                .findFirst()
                .orElseThrow();
        Constructor<?> constructor = Arrays.stream(recordClass.getDeclaredConstructors())
                .filter(candidate -> candidate.getParameterCount() == args.length)
                .findFirst()
                .orElseThrow();
        constructor.setAccessible(true);
        return constructor.newInstance(args);
    }

    private Locale subscriptionLocale(Object subscription) throws Exception {
        Method accessor = subscription.getClass().getDeclaredMethod("locale");
        accessor.setAccessible(true);
        return (Locale) accessor.invoke(subscription);
    }

    private SseEmitter subscriptionEmitter(Object subscription) {
        return ReflectionTestUtils.invokeMethod(subscription, "emitter");
    }

    private String subscriptionOwnerUuid(Object subscription) throws Exception {
        Method accessor = subscription.getClass().getDeclaredMethod("ownerUuid");
        accessor.setAccessible(true);
        return (String) accessor.invoke(subscription);
    }

    private boolean subscriptionAdmin(Object subscription) throws Exception {
        Method accessor = subscription.getClass().getDeclaredMethod("admin");
        accessor.setAccessible(true);
        return (boolean) accessor.invoke(subscription);
    }

    private void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    private MockHttpServletRequest requestWithUuid(String ownerUuid) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("User-Agent", "JUnit");
        request.addHeader("X-User-UUID", ownerUuid);
        return request;
    }

    private String createAggregatedCloseToken(String connectionId, String ownerUuid, boolean admin) {
        return closeTokenCodec.create(connectionId, ownerUuid, admin, System.currentTimeMillis());
    }

    private static final class FakePluginRuntimeTaskRegistrar implements PluginRuntimeTaskRegistrar {
        private final List<FakePluginRuntimeTask> tasks = new CopyOnWriteArrayList<>();
        private volatile boolean accepting = true;

        @Override
        public PluginRuntimeTask registerOneShot(Runnable delegate) {
            return register(delegate, false);
        }

        @Override
        public PluginRuntimeTask registerPeriodic(Runnable delegate) {
            return register(delegate, true);
        }

        @Override
        public boolean acceptsNewTasks() {
            return accepting;
        }

        private PluginRuntimeTask register(Runnable delegate, boolean periodic) {
            if (!accepting) {
                throw new PluginRuntimeTaskRejectedException();
            }
            FakePluginRuntimeTask task = new FakePluginRuntimeTask(delegate, periodic);
            tasks.add(task);
            return task;
        }
    }

    private static final class FakePluginRuntimeTask implements PluginRuntimeTask {
        private Runnable delegate;
        private final boolean periodic;
        private Future<?> cancellation;
        private boolean cancelled;
        private boolean discarded;

        private FakePluginRuntimeTask(Runnable delegate, boolean periodic) {
            this.delegate = delegate;
            this.periodic = periodic;
        }

        @Override
        public void bindCancellation(Future<?> cancellation) {
            boolean cancelImmediately;
            synchronized (this) {
                this.cancellation = cancellation;
                cancelImmediately = cancelled;
            }
            if (cancelImmediately) {
                cancellation.cancel(false);
            }
        }

        @Override
        public void cancel() {
            Future<?> currentCancellation;
            synchronized (this) {
                cancelled = true;
                delegate = null;
                currentCancellation = cancellation;
            }
            if (currentCancellation != null) {
                currentCancellation.cancel(false);
            }
        }

        @Override
        public synchronized void discardUnsubmitted() {
            if (cancellation != null) {
                throw new IllegalStateException("task already submitted");
            }
            discarded = true;
            cancelled = true;
            delegate = null;
        }

        @Override
        public void run() {
            Runnable currentDelegate;
            synchronized (this) {
                currentDelegate = cancelled ? null : delegate;
            }
            if (currentDelegate == null) {
                return;
            }
            try {
                currentDelegate.run();
            } finally {
                if (!periodic) {
                    synchronized (this) {
                        delegate = null;
                    }
                }
            }
        }
    }

    private static final class FakePluginStreamRegistrar implements PluginStreamRegistrar {
        private final Map<String, PluginStream> streams = new LinkedHashMap<>();
        private boolean accepting = true;

        @Override
        public void register(String streamToken, PluginStream stream) {
            if (streamToken == null || streamToken.isBlank() || stream == null) {
                return;
            }
            synchronized (this) {
                PluginStream existing = streams.get(streamToken);
                if (existing != null && existing != stream) {
                    throw new IllegalStateException("duplicate plugin stream token: " + streamToken);
                }
                if (accepting) {
                    streams.putIfAbsent(streamToken, stream);
                    return;
                }
            }
            try {
                stream.closeUnavailable();
            } catch (Throwable failure) {
                synchronized (this) {
                    streams.putIfAbsent(streamToken, stream);
                }
                rethrow(failure);
            }
        }

        @Override
        public synchronized void unregister(String streamToken) {
            if (streamToken != null) {
                streams.remove(streamToken);
            }
        }

        @Override
        public synchronized boolean acceptsNewStreams() {
            return accepting;
        }

        int closeAll() {
            List<Map.Entry<String, PluginStream>> snapshot;
            synchronized (this) {
                accepting = false;
                snapshot = new ArrayList<>(streams.entrySet());
            }
            int closed = 0;
            Throwable failure = null;
            for (Map.Entry<String, PluginStream> entry : snapshot) {
                try {
                    entry.getValue().closeUnavailable();
                    synchronized (this) {
                        streams.remove(entry.getKey(), entry.getValue());
                    }
                    closed++;
                } catch (Throwable closeFailure) {
                    failure = mergeFailure(failure, closeFailure);
                }
            }
            rethrow(failure);
            return closed;
        }

        synchronized int activeStreamCount() {
            return streams.size();
        }

        synchronized List<PluginStream> registeredStreams() {
            return List.copyOf(streams.values());
        }

        private static Throwable mergeFailure(Throwable current, Throwable failure) {
            if (current == null) {
                return failure;
            }
            if (current != failure) {
                current.addSuppressed(failure);
            }
            return current;
        }

        private static void rethrow(Throwable failure) {
            if (failure instanceof RuntimeException runtimeFailure) {
                throw runtimeFailure;
            }
            if (failure instanceof Error error) {
                throw error;
            }
            if (failure != null) {
                throw new IllegalStateException("plugin stream close failed", failure);
            }
        }
    }

    private static final class RecordingSseEmitter extends SseEmitter {
        private final List<SentEvent> events = new CopyOnWriteArrayList<>();
        private boolean completed;

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            StringBuilder raw = new StringBuilder();
            Object payload = null;
            for (ResponseBodyEmitter.DataWithMediaType item : builder.build()) {
                Object data = item.getData();
                if (data instanceof String text) {
                    raw.append(text);
                } else {
                    payload = data;
                }
            }
            events.add(new SentEvent(raw.toString(), payload));
        }

        @Override
        public void complete() {
            completed = true;
            super.complete();
        }
    }

    private static final class FailingSseEmitter extends SseEmitter {
        private boolean completed;

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            throw new IOException("client disconnected");
        }

        @Override
        public void complete() {
            completed = true;
            super.complete();
        }
    }

    private static final class BlockingSseEmitter extends SseEmitter {
        private final CountDownLatch sendEntered = new CountDownLatch(1);
        private final CountDownLatch releaseSend = new CountDownLatch(1);

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            sendEntered.countDown();
            try {
                if (!releaseSend.await(5, TimeUnit.SECONDS)) {
                    throw new IOException("timed out waiting to release send");
                }
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IOException("blocking send interrupted", failure);
            }
        }
    }

    private record SentEvent(String raw, Object payload) {
    }
}
