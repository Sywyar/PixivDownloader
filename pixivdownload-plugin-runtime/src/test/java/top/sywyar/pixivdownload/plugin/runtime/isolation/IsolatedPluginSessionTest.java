package top.sywyar.pixivdownload.plugin.runtime.isolation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import top.sywyar.pixivdownload.plugin.api.web.AccessPolicy;
import top.sywyar.pixivdownload.plugin.api.web.I18nContribution;
import top.sywyar.pixivdownload.plugin.api.web.NavigationContribution;
import top.sywyar.pixivdownload.plugin.runtime.artifact.PluginArtifactSnapshot;
import top.sywyar.pixivdownload.plugin.runtime.descriptor.PluginDescriptor;
import top.sywyar.pixivdownload.plugin.runtime.lifecycle.PluginRuntimeOperationException;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("隔离插件 worker 会话")
class IsolatedPluginSessionTest {

    private static final int MAX_STRING_BYTES = 128 * 1024;
    private static final int MAX_ITEMS = 256;
    private static final int MAX_SET_ITEMS = 64;

    @TempDir
    Path tempDir;

    @AfterEach
    void clearWorkerProperties() {
        List.of(
                IsolatedPluginSession.INITIALIZE_TIMEOUT_PROPERTY,
                IsolatedPluginSession.COMMAND_TIMEOUT_PROPERTY,
                IsolatedPluginSession.SHUTDOWN_TIMEOUT_PROPERTY,
                IsolatedPluginSession.RESTART_ATTEMPTS_PROPERTY,
                IsolatedPluginSession.RESTART_INITIAL_DELAY_PROPERTY,
                IsolatedPluginSession.RESTART_MAX_DELAY_PROPERTY,
                IsolatedPluginSession.STDERR_MAX_BYTES_PROPERTY,
                SdkWorkerDebug.ID_PROPERTY, SdkWorkerDebug.SHA256_PROPERTY, SdkWorkerDebug.PORT_PROPERTY,
                SdkWorkerDebug.CONNECT_PROPERTY
        ).forEach(System::clearProperty);
    }

    @Test
    @DisplayName("隔离静态插件拒绝不能跨进程传递的脚本写入声明")
    void rejectsScriptWriteOrigins() {
        var route = new top.sywyar.pixivdownload.plugin.api.web.WebRouteContribution("/probe", AccessPolicy.LOCAL,
                Set.of(top.sywyar.pixivdownload.plugin.api.web.HttpMethod.POST), false, Set.of("https://www.pixiv.net"));
        assertThatThrownBy(() -> new IsolatedPluginProtocol.Snapshot(List.of(route), List.of(), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("script writes");
    }

    @Test
    @DisplayName("SDK worker 调试目标必须完整且端口与摘要均合法")
    void validatesExactSdkDebugTarget() {
        assertThat(SdkWorkerDebug.fromSystemProperties()).isNull();
        System.setProperty(SdkWorkerDebug.ID_PROPERTY, "my-plugin");
        assertThatThrownBy(SdkWorkerDebug::fromSystemProperties).isInstanceOf(IllegalArgumentException.class);
        System.setProperty(SdkWorkerDebug.SHA256_PROPERTY, "a".repeat(64));
        System.setProperty(SdkWorkerDebug.PORT_PROPERTY, "1");
        assertThat(SdkWorkerDebug.fromSystemProperties().matches("my-plugin", "a".repeat(64))).isTrue();
        assertThat(SdkWorkerDebug.fromSystemProperties().matches("my-plugin", "b".repeat(64))).isFalse();
        System.setProperty(SdkWorkerDebug.PORT_PROPERTY, "65535");
        assertThat(SdkWorkerDebug.fromSystemProperties().port()).isEqualTo(65535);
        for (String invalid : List.of("0", "65536", "-1", "5005,address=*", "abc", "")) {
            System.setProperty(SdkWorkerDebug.PORT_PROPERTY, invalid);
            assertThatThrownBy(SdkWorkerDebug::fromSystemProperties).isInstanceOf(IllegalArgumentException.class);
        }
        System.setProperty(SdkWorkerDebug.PORT_PROPERTY, "5005");
        System.setProperty(SdkWorkerDebug.CONNECT_PROPERTY, "true");
        assertThat(SdkWorkerDebug.fromSystemProperties().agentArgument()).contains("server=n", "127.0.0.1:5005");
        System.setProperty(SdkWorkerDebug.CONNECT_PROPERTY, "invalid");
        assertThatThrownBy(SdkWorkerDebug::fromSystemProperties).isInstanceOf(IllegalArgumentException.class);
        System.clearProperty(SdkWorkerDebug.CONNECT_PROPERTY);
        System.setProperty(SdkWorkerDebug.SHA256_PROPERTY, "A".repeat(64));
        assertThatThrownBy(SdkWorkerDebug::fromSystemProperties).isInstanceOf(IllegalArgumentException.class);
    }

    @Test @DisplayName("声明式 worker 明确拒绝不能跨进程执行的环境文件复制能力")
    void rejectsEnvironmentFileCallbacks() {
        var plugin = mock(top.sywyar.pixivdownload.plugin.api.plugin.PixivFeaturePlugin.class);
        when(plugin.environmentFiles()).thenReturn(List.of(mock(top.sywyar.pixivdownload.plugin.api.storage.EnvironmentFileContribution.class)));
        assertThatThrownBy(() -> IsolatedPluginProtocol.Snapshot.capture(plugin))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("environmentFiles");
    }

    @Test
    @DisplayName("worker 保留宿主环境并仅覆盖私有临时目录")
    void preservesInheritedEnvironment() {
        ProcessBuilder builder = new ProcessBuilder();
        Map<String, String> environment = builder.environment();
        environment.clear();
        environment.put("PATH", "tools-path");
        environment.put("HTTP_PROXY", "http://proxy.example:8080");
        environment.put("USERPROFILE", "user-profile");
        environment.put("LANG", "zh_CN.UTF-8");

        IsolatedPluginSession.configureEnvironment(builder, tempDir);

        assertThat(environment).containsEntry("PATH", "tools-path")
                .containsEntry("HTTP_PROXY", "http://proxy.example:8080")
                .containsEntry("USERPROFILE", "user-profile")
                .containsEntry("LANG", "zh_CN.UTF-8")
                .containsEntry("TEMP", tempDir.toString())
                .containsEntry("TMP", tempDir.toString())
                .containsEntry("TMPDIR", tempDir.toString());
    }

    @Test
    @DisplayName("worker 超时与指数退避配置有界且非法值失败关闭")
    void validatesWorkerSettingsAndCapsBackoff() {
        System.setProperty(IsolatedPluginSession.RESTART_ATTEMPTS_PROPERTY, "4");
        System.setProperty(IsolatedPluginSession.RESTART_INITIAL_DELAY_PROPERTY, "10");
        System.setProperty(IsolatedPluginSession.RESTART_MAX_DELAY_PROPERTY, "25");

        IsolatedPluginSession.Settings settings = IsolatedPluginSession.Settings.fromSystemProperties();

        assertThat(settings.restartAttempts()).isEqualTo(4);
        assertThat(settings.restartDelay(1)).isEqualTo(Duration.ofMillis(10));
        assertThat(settings.restartDelay(2)).isEqualTo(Duration.ofMillis(20));
        assertThat(settings.restartDelay(3)).isEqualTo(Duration.ofMillis(25));

        System.setProperty(IsolatedPluginSession.RESTART_MAX_DELAY_PROPERTY, "5");
        assertThatThrownBy(IsolatedPluginSession.Settings::fromSystemProperties)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(IsolatedPluginSession.RESTART_MAX_DELAY_PROPERTY);
    }

    @Test
    @DisplayName("worker 命令失败通过有界协议保留异常类型与调用栈")
    void preservesWorkerFailureStackTrace() throws Exception {
        byte[] failure = IsolatedPluginProtocol.failure(new IllegalStateException("probe failure"));

        assertThatThrownBy(() -> IsolatedPluginProtocol.requireSuccess(failure))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("IllegalStateException: probe failure")
                .hasMessageContaining("preservesWorkerFailureStackTrace");
    }

    @Test
    @DisplayName("IPC 帧在字节上限边界内可往返并拒绝越界或截断输入")
    void enforcesFrameByteLimit() throws Exception {
        assertThat(roundTripFrame(IsolatedPluginProtocol.MAX_FRAME_BYTES - 1))
                .hasSize(IsolatedPluginProtocol.MAX_FRAME_BYTES - 1);
        assertThat(roundTripFrame(IsolatedPluginProtocol.MAX_FRAME_BYTES))
                .hasSize(IsolatedPluginProtocol.MAX_FRAME_BYTES);

        assertThatThrownBy(() -> writeFrame(new byte[IsolatedPluginProtocol.MAX_FRAME_BYTES + 1]))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("invalid size");
        assertThatThrownBy(() -> readFrameWithDeclaredLength(
                IsolatedPluginProtocol.MAX_FRAME_BYTES + 1, new byte[0]))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("invalid size");
        assertThatThrownBy(() -> readFrameWithDeclaredLength(3, new byte[]{1, 2}))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("truncated");
    }

    @Test
    @DisplayName("IPC 字符串在 UTF-8 字节上限边界内可往返并拒绝越界输入")
    void enforcesStringByteLimit() throws Exception {
        assertThat(roundTripString("a".repeat(MAX_STRING_BYTES - 1)))
                .hasSize(MAX_STRING_BYTES - 1);
        assertThat(roundTripString("a".repeat(MAX_STRING_BYTES)))
                .hasSize(MAX_STRING_BYTES);

        assertThatThrownBy(() -> writeString("a".repeat(MAX_STRING_BYTES + 1)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("exceeds the byte limit");
        assertThatThrownBy(() -> readStringWithDeclaredLength(MAX_STRING_BYTES + 1))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("invalid size");
    }

    @Test
    @DisplayName("IPC 快照列表在项目数上限边界内可往返并拒绝越界输入")
    void enforcesSnapshotListLimit() throws Exception {
        assertThat(roundTripSnapshot(snapshotWithI18n(MAX_ITEMS - 1)).i18n())
                .hasSize(MAX_ITEMS - 1);
        assertThat(roundTripSnapshot(snapshotWithI18n(MAX_ITEMS)).i18n())
                .hasSize(MAX_ITEMS);

        assertThatThrownBy(() -> encodeSnapshot(snapshotWithI18n(MAX_ITEMS + 1)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("list has an invalid size");
        assertThatThrownBy(() -> decodeSnapshot(snapshotWithOversizedList()))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("list has an invalid size");
    }

    @Test
    @DisplayName("IPC 快照集合在项目数上限边界内可往返并拒绝越界输入")
    void enforcesSnapshotSetLimit() throws Exception {
        assertThat(roundTripSnapshot(snapshotWithPlacements(MAX_SET_ITEMS - 1))
                .navigation().get(0).placements()).hasSize(MAX_SET_ITEMS - 1);
        assertThat(roundTripSnapshot(snapshotWithPlacements(MAX_SET_ITEMS))
                .navigation().get(0).placements()).hasSize(MAX_SET_ITEMS);

        assertThatThrownBy(() -> encodeSnapshot(snapshotWithPlacements(MAX_SET_ITEMS + 1)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("set has an invalid size");
        assertThatThrownBy(() -> decodeSnapshot(snapshotWithOversizedSet()))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("set has an invalid size");
    }

    @Test
    @DisplayName("IPC 快照拒绝未知枚举与尾随字节且响应拒绝未知状态")
    void rejectsUnknownTokensAndTrailingBytes() throws Exception {
        assertThatThrownBy(() -> decodeSnapshot(snapshotWithUnknownAccessPolicy()))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("AccessPolicy.NOT_A_POLICY");

        byte[] valid = encodeSnapshot(emptySnapshot());
        byte[] trailing = new byte[valid.length + 1];
        System.arraycopy(valid, 0, trailing, 0, valid.length);
        assertThatThrownBy(() -> decodeSnapshot(trailing))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("trailing bytes");

        assertThatThrownBy(() -> IsolatedPluginProtocol.requireSuccess(new byte[]{2}))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("unknown response status");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("终止未确认时保留进程清退责任，拒绝释放快照和启动替代进程")
    void retriesUnconfirmedTerminationBeforeReleasingSnapshot(boolean rootSurvives) throws Exception {
        System.setProperty(IsolatedPluginSession.SHUTDOWN_TIMEOUT_PROPERTY, "1");
        Process process = mock(Process.class);
        ProcessHandle root = handle(101, null, 1);
        ProcessHandle child = handle(102, root, 2);
        AtomicBoolean rootAlive = new AtomicBoolean(true);
        AtomicBoolean childAlive = new AtomicBoolean(!rootSurvives);
        when(process.isAlive()).thenAnswer(ignored -> rootAlive.get());
        when(process.toHandle()).thenReturn(root);
        when(root.descendants()).thenAnswer(ignored ->
                rootAlive.get() && childAlive.get() ? Stream.of(child) : Stream.empty());
        when(child.descendants()).thenAnswer(ignored -> Stream.empty());
        when(root.isAlive()).thenAnswer(ignored -> rootAlive.get());
        when(root.destroy()).thenAnswer(ignored -> {
            rootAlive.set(rootSurvives);
            return !rootSurvives;
        });
        when(child.isAlive()).thenAnswer(ignored -> childAlive.get());
        PluginArtifactSnapshot snapshot = mock(PluginArtifactSnapshot.class);
        IsolatedPluginSession session = sessionWithProcess(process, snapshot);

        assertThat(session.close()).isFalse();
        childAlive.set(true);
        assertThat(session.close()).isFalse();
        rootAlive.set(false);
        assertThat(session.close()).isFalse();
        verify(snapshot, never()).close();
        assertThatThrownBy(session::initialize).isInstanceOf(PluginRuntimeOperationException.class);
        verify(snapshot, never()).createWorkerDirectory();

        childAlive.set(false);
        assertThat(session.close()).isTrue();
        assertThat(session.close()).isTrue();
        verify(snapshot).close();
    }

    @Test
    @DisplayName("系统查不到 PID 但原始进程尚未退出时不可释放快照或替换 worker")
    void waitsForTheOriginalProcessAfterItsPidDisappears() throws Exception {
        System.setProperty(IsolatedPluginSession.SHUTDOWN_TIMEOUT_PROPERTY, "1");
        var process = mock(Process.class);
        var root = handle(101, null, 1);
        when(process.toHandle()).thenReturn(root);
        when(process.isAlive()).thenReturn(true);
        when(root.isAlive()).thenReturn(false);
        var snapshot = mock(PluginArtifactSnapshot.class);
        var session = sessionWithProcess(process, snapshot);

        assertThat(session.close()).isFalse();
        assertThatThrownBy(session::initialize).isInstanceOf(PluginRuntimeOperationException.class);
        verify(snapshot, never()).createWorkerDirectory();
        verify(snapshot, never()).close();

        when(process.isAlive()).thenReturn(false);
        assertThat(session.close()).isTrue();
        verify(snapshot).close();
    }

    @Test
    @DisplayName("清退隔离进程时保留混入快照的旁支和父 PID 复用前遗留的进程")
    void leavesUnrelatedProcessesAliveDuringShutdown() throws Exception {
        System.setProperty(IsolatedPluginSession.SHUTDOWN_TIMEOUT_PROPERTY, "1");
        var process = mock(Process.class);
        var root = handle(101, null, 10);
        var console = handle(102, root, 11);
        var sibling = handle(103, null, 12);
        var older = handle(104, root, 9);
        var orphan = handle(105, null, 1);
        when(process.toHandle()).thenReturn(root);
        when(process.isAlive()).thenAnswer(ignored -> root.isAlive());
        when(root.descendants()).thenAnswer(ignored -> Stream.of(console, sibling, older));
        when(console.descendants()).thenAnswer(ignored -> Stream.of(orphan));
        for (var owned : List.of(root, console)) {
            when(owned.destroy()).thenAnswer(ignored -> {
                when(owned.isAlive()).thenReturn(false);
                return true;
            });
        }

        boolean closed = sessionWithProcess(process, mock(PluginArtifactSnapshot.class)).close();

        for (var other : List.of(orphan, older, sibling)) {
            verify(other, never()).destroy();
            verify(other, never()).destroyForcibly();
        }
        verify(console).destroy();
        assertThat(closed).isTrue();
    }

    private static ProcessHandle handle(long pid, ProcessHandle parent, long created) {
        var handle = mock(ProcessHandle.class);
        var info = mock(ProcessHandle.Info.class);
        when(info.startInstant()).thenReturn(Optional.of(Instant.ofEpochMilli(created)));
        when(handle.info()).thenReturn(info);
        when(handle.parent()).thenReturn(Optional.ofNullable(parent));
        when(handle.pid()).thenReturn(pid);
        when(handle.isAlive()).thenReturn(true);
        return handle;
    }

    private IsolatedPluginSession sessionWithProcess(Process process, PluginArtifactSnapshot snapshot)
            throws Exception {
        PluginDescriptor descriptor = mock(PluginDescriptor.class);
        when(descriptor.id()).thenReturn("cleanup-probe");
        IsolatedPluginSession session = new IsolatedPluginSession(
                descriptor, tempDir.resolve("plugin.jar"), "a".repeat(64), snapshot);
        var processField = IsolatedPluginSession.class.getDeclaredField("process");
        processField.setAccessible(true);
        processField.set(session, process);
        return session;
    }

    @Test
    @DisplayName("强制清退 worker 时同时终止其后代进程")
    void terminatesWholeProcessTree() throws Exception {
        verifyProcessCleanup(false);
    }

    @Test
    @org.junit.jupiter.api.Tag("windows")
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("Windows 上 worker 已退出时仍回收其退出前派生的子进程")
    void terminatesChildAfterWorkerExit() throws Exception {
        verifyProcessCleanup(true);
    }

    private void verifyProcessCleanup(boolean exitFirst) throws Exception {
        Process root = new ProcessBuilder(
                javaExecutable(),
                "-cp",
                System.getProperty("java.class.path"),
                ProcessTreeRoot.class.getName())
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        ProcessHandle child = null;
        try (var stdin = root.getOutputStream();
             var reader = new BufferedReader(new InputStreamReader(root.getInputStream(), StandardCharsets.UTF_8))) {
            child = ProcessHandle.of(Long.parseLong(reader.readLine()))
                    .filter(handle -> handle.parent().filter(root.toHandle()::equals).isPresent()).orElseThrow();
            if (exitFirst) root.destroyForcibly().waitFor();
            assertThat(child.isAlive()).isTrue();
            assertThat(sessionWithProcess(root, mock(PluginArtifactSnapshot.class)).close()).isTrue();
            assertThat(root.isAlive()).isFalse();
            assertThat(child.isAlive()).isFalse();
        } finally {
            if (child != null && child.isAlive()) child.destroyForcibly();
            if (root.isAlive()) root.destroyForcibly().waitFor();
        }
    }

    private static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin",
                        System.getProperty("os.name", "").startsWith("Windows") ? "java.exe" : "java")
                .toString();
    }

    private static byte[] roundTripFrame(int size) throws IOException {
        return IsolatedPluginProtocol.readFrame(new DataInputStream(
                new ByteArrayInputStream(writeFrame(new byte[size]))));
    }

    private static byte[] writeFrame(byte[] frame) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        IsolatedPluginProtocol.writeFrame(new DataOutputStream(bytes), frame);
        return bytes.toByteArray();
    }

    private static byte[] readFrameWithDeclaredLength(int length, byte[] payload) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(length);
            output.write(payload);
        }
        return IsolatedPluginProtocol.readFrame(new DataInputStream(
                new ByteArrayInputStream(bytes.toByteArray())));
    }

    private static String roundTripString(String value) throws IOException {
        return IsolatedPluginProtocol.readString(new DataInputStream(
                new ByteArrayInputStream(writeString(value))));
    }

    private static byte[] writeString(String value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            IsolatedPluginProtocol.writeString(output, value);
        }
        return bytes.toByteArray();
    }

    private static String readStringWithDeclaredLength(int length) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(length);
        }
        return IsolatedPluginProtocol.readString(new DataInputStream(
                new ByteArrayInputStream(bytes.toByteArray())));
    }

    private static IsolatedPluginProtocol.Snapshot snapshotWithI18n(int count) {
        List<I18nContribution> i18n = IntStream.range(0, count)
                .mapToObj(index -> new I18nContribution("namespace-" + index, "bundle-" + index, index))
                .toList();
        return new IsolatedPluginProtocol.Snapshot(List.of(), List.of(), i18n, List.of());
    }

    private static IsolatedPluginProtocol.Snapshot snapshotWithPlacements(int count) {
        Set<String> placements = IntStream.range(0, count)
                .mapToObj(index -> "placement-" + index)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        NavigationContribution navigation = new NavigationContribution(
                "navigation", placements, null, "nav.label", "/plugin/index.html", "puzzle",
                AccessPolicy.PUBLIC, 0, Set.of());
        return new IsolatedPluginProtocol.Snapshot(
                List.of(), List.of(), List.of(), List.of(navigation));
    }

    private static IsolatedPluginProtocol.Snapshot emptySnapshot() {
        return new IsolatedPluginProtocol.Snapshot(List.of(), List.of(), List.of(), List.of());
    }

    private static IsolatedPluginProtocol.Snapshot roundTripSnapshot(
            IsolatedPluginProtocol.Snapshot snapshot) throws IOException {
        return decodeSnapshot(encodeSnapshot(snapshot));
    }

    private static byte[] encodeSnapshot(IsolatedPluginProtocol.Snapshot snapshot) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            snapshot.writeTo(output);
        }
        return bytes.toByteArray();
    }

    private static IsolatedPluginProtocol.Snapshot decodeSnapshot(byte[] bytes) throws IOException {
        return IsolatedPluginProtocol.Snapshot.readFrom(new DataInputStream(new ByteArrayInputStream(bytes)));
    }

    private static byte[] snapshotWithOversizedList() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(MAX_ITEMS + 1);
        }
        return bytes.toByteArray();
    }

    private static byte[] snapshotWithOversizedSet() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(0);
            output.writeInt(0);
            output.writeInt(0);
            output.writeInt(1);
            IsolatedPluginProtocol.writeString(output, "navigation");
            output.writeInt(MAX_SET_ITEMS + 1);
        }
        return bytes.toByteArray();
    }

    private static byte[] snapshotWithUnknownAccessPolicy() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(1);
            IsolatedPluginProtocol.writeString(output, "/plugin/**");
            IsolatedPluginProtocol.writeString(output, "NOT_A_POLICY");
            output.writeInt(0);
            output.writeBoolean(false);
            output.writeInt(0);
            output.writeInt(0);
            output.writeInt(0);
        }
        return bytes.toByteArray();
    }

    public static final class ProcessTreeRoot {

        private ProcessTreeRoot() {
        }

        public static void main(String[] args) throws Exception {
            Process child = new ProcessBuilder(
                    javaExecutable(),
                    "-cp",
                    System.getProperty("java.class.path"),
                    ProcessTreeLeaf.class.getName())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            System.out.println(child.pid());
            System.out.flush();
            Thread.sleep(TimeUnit.MINUTES.toMillis(5));
        }
    }

    public static final class ProcessTreeLeaf {

        private ProcessTreeLeaf() {
        }

        public static void main(String[] args) throws Exception {
            Thread.sleep(TimeUnit.MINUTES.toMillis(5));
        }
    }
}
