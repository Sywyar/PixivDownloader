package top.sywyar.pixivdownload.update;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import top.sywyar.pixivdownload.i18n.AppMessages;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.plugin.catalog.PluginCatalogHttpClient;
import top.sywyar.pixivdownload.plugin.signature.ManifestVerificationRequest;
import top.sywyar.pixivdownload.plugin.signature.OfficialArtifactTrustRoots;
import top.sywyar.pixivdownload.plugin.signature.PluginSupplyChainVerifier;
import top.sywyar.pixivdownload.plugin.signature.PluginTrustStores;
import top.sywyar.pixivdownload.plugin.signature.SignatureMetadata;
import top.sywyar.pixivdownload.plugin.signature.TrustedPluginKey;
import top.sywyar.pixivdownload.plugin.signature.VerificationPolicy;
import top.sywyar.pixivdownload.plugin.signature.VerificationStatus;
import top.sywyar.pixivdownload.plugin.signature.internal.envelope.EnvelopeV1Codec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.mockStatic;

@DisplayName("UpdateService 单元测试")
class UpdateServiceTest {

    private static final AppMessages APP_MESSAGES = TestI18nBeans.appMessages();
    private static final ObjectMapper MAPPER = JsonMapper.builderWithJackson2Defaults().build();
    private static final String MANIFEST_URL = "https://example.com/update.json";
    private static final String ASSET_SHA256 = "0".repeat(64);

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("正式版缺少签名不阻断独立验签的每夜版且不能下载未验证的正式版")
    void signedNightlyRemainsAvailableWhenStableSignatureIsMissing() throws Exception {
        SigningSupport signing = new SigningSupport();
        UpdateConfig config = config();
        config.setCheckNightly(true);
        String nightlyUrl = "https://example.com/nightly/update.json";
        config.setNightlyManifestUrl(nightlyUrl);
        byte[] stable = manifest(10, "stable", "999.0.0", "2099-01-01T00:00:00Z", "stable", ASSET_SHA256);
        byte[] nightly = manifest(11, "nightly", "998.0.0-nightly.20260909.129.1",
                "2099-01-01T00:00:00Z", "nightly", ASSET_SHA256);
        PluginCatalogHttpClient client = mock(PluginCatalogHttpClient.class);
        when(client.fetchBytes(MANIFEST_URL, 1024L * 1024L)).thenReturn(stable);
        when(client.fetchBytes(MANIFEST_URL + ".sig", 16L * 1024L)).thenReturn(new byte[0]);
        when(client.fetchBytes(nightlyUrl, 1024L * 1024L)).thenReturn(nightly);
        when(client.fetchBytes(nightlyUrl + ".sig", 16L * 1024L)).thenReturn(signing.signature(nightly));
        UpdateHttpClientProvider provider = mock(UpdateHttpClientProvider.class);
        when(provider.clientFor(any())).thenReturn(client);
        UpdateService service = new UpdateService(config, APP_MESSAGES, signing.verifier(),
                tempDir.resolve("trust.json"), tempDir.resolve("cache"), provider);
        String oldOs = System.getProperty("os.name");
        String oldArch = System.getProperty("os.arch");
        try {
            System.setProperty("os.name", "Windows 11");
            System.setProperty("os.arch", "amd64");
            UpdateCheckResult result = service.checkForUpdate(true);
            assertThat(result.isCheckSucceeded()).isTrue();
            assertThat(result.isUpdateAvailable()).isFalse();
            assertThat(result.getLatestVersion()).isNull();
            assertThat(result.getError()).isNotBlank();
            assertThat(result.getNightlyAlternative().isUpdateAvailable()).isTrue();
            assertThat(result.getNightlyAlternative().isNightly()).isTrue();
            assertThat(result.getNightlyAlternative().getLatestVersion()).isEqualTo("998.0.0-nightly.20260909.129.1");
            assertThatThrownBy(() -> service.startDownloadAsync(false)).isInstanceOf(IllegalStateException.class);
            when(client.fetchBytes(nightlyUrl + ".sig", 16L * 1024L)).thenReturn(new byte[0]);
            assertThat(service.checkForUpdate(true).isCheckSucceeded()).isFalse();
            assertThat(service.checkForUpdate(false).getNightlyAlternative()).isNull();
        } finally {
            restoreProperty("os.name", oldOs);
            restoreProperty("os.arch", oldArch);
        }
    }

    @Test
    @DisplayName("Spring 明确选择生产构造器装配更新服务")
    void shouldWireProductionConstructorInSpringContext() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(UpdateConfig.class, UpdateServiceTest::config);
            context.registerBean(AppMessages.class, () -> APP_MESSAGES);
            context.registerBean(UpdateHttpClientProvider.class, () -> mock(UpdateHttpClientProvider.class));
            context.registerBean(UpdateService.class);
            context.refresh();

            assertThat(context.getBean(UpdateService.class)).isNotNull();
        }
    }

    @Test
    @DisplayName("生产更新信任根与官方插件信任根相互隔离")
    void productionUpdateTrustRootIsIsolatedFromPluginRoot() {
        byte[] manifest = "{}".getBytes(StandardCharsets.UTF_8);
        String invalidSignature = Base64.getEncoder().encodeToString(new byte[64]);
        SignatureMetadata updateSignature = new SignatureMetadata(
                SignatureMetadata.FORMAT_VERSION, SignatureMetadata.ED25519,
                OfficialArtifactTrustRoots.UPDATE_KEY_ID, invalidSignature);
        SignatureMetadata pluginSignature = new SignatureMetadata(
                SignatureMetadata.FORMAT_VERSION, SignatureMetadata.ED25519,
                OfficialArtifactTrustRoots.PLUGIN_KEY_ID, invalidSignature);

        assertThat(UpdateService.updateManifestVerifier().verifyManifest(new ManifestVerificationRequest(
                manifest, UpdateService.UPDATE_MANIFEST_REPOSITORY_ID,
                updateSignature, VerificationPolicy.officialRepository())).status())
                .isEqualTo(VerificationStatus.INVALID_SIGNATURE);
        assertThat(UpdateService.updateManifestVerifier().verifyManifest(new ManifestVerificationRequest(
                manifest, UpdateService.UPDATE_MANIFEST_REPOSITORY_ID,
                pluginSignature, VerificationPolicy.officialRepository())).status())
                .isEqualTo(VerificationStatus.UNKNOWN_KEY);
        assertThat(new PluginSupplyChainVerifier().verifyManifest(new ManifestVerificationRequest(
                manifest, UpdateService.UPDATE_MANIFEST_REPOSITORY_ID,
                updateSignature, VerificationPolicy.officialRepository())).status())
                .isEqualTo(VerificationStatus.UNKNOWN_KEY);
    }

    @Test
    @DisplayName("已签名 manifest 按 UTF-8 解析并保存防回滚高水位")
    void shouldVerifyAndParseManifestAsUtf8Bytes() throws Exception {
        SigningSupport signing = new SigningSupport();
        String releaseNotes = "本次更新：修复了若干问题，新增「听书」功能。";
        byte[] manifest = manifest(10, "stable", "999.0.0", "2099-01-01T00:00:00Z",
                releaseNotes, ASSET_SHA256);
        UpdateService service = service(signing, manifest, signing.signature(manifest), tempDir.resolve("trust.json"));

        UpdateCheckResult result = service.checkForUpdate(true);

        assertThat(result.isCheckSucceeded()).isTrue();
        assertThat(result.getLatestVersion()).isEqualTo("999.0.0");
        assertThat(result.getReleaseNotes()).isEqualTo(releaseNotes);
        assertThat(tempDir.resolve("trust.json")).exists();
    }

    @Test
    @DisplayName("缺少 detached 签名时拒绝更新清单")
    void shouldRejectMissingSignature() throws Exception {
        SigningSupport signing = new SigningSupport();
        Path state = tempDir.resolve("trust.json");
        byte[] manifest = manifest(10, "stable", "999.0.0", "2099-01-01T00:00:00Z",
                "notes", ASSET_SHA256);
        UpdateCheckResult result = service(signing, manifest, new byte[0], state)
                .checkForUpdate(true);

        assertThat(result.isCheckSucceeded()).isFalse();
        assertThat(result.isUpdateAvailable()).isFalse();
        assertThat(state).doesNotExist();
    }

    @Test
    @DisplayName("缺少资产哈希或大小、清单已过期时 fail closed")
    void shouldRejectInvalidIntegrityMetadataAndExpiry() throws Exception {
        SigningSupport signing = new SigningSupport();
        byte[] missingHash = manifest(10, "stable", "999.0.0", "2099-01-01T00:00:00Z",
                "notes", "");
        byte[] missingSize = manifest(11, "stable", "999.0.1", "2099-01-01T00:00:00Z",
                "notes", ASSET_SHA256, 0);
        byte[] expired = manifest(12, "stable", "999.0.2", "2000-01-01T00:00:00Z",
                "notes", ASSET_SHA256);

        assertThat(service(signing, missingHash, signing.signature(missingHash), tempDir.resolve("missing.json"))
                .checkForUpdate(true).isCheckSucceeded()).isFalse();
        assertThat(service(signing, missingSize, signing.signature(missingSize), tempDir.resolve("missing-size.json"))
                .checkForUpdate(true).isCheckSucceeded()).isFalse();
        assertThat(service(signing, expired, signing.signature(expired), tempDir.resolve("expired.json"))
                .checkForUpdate(true).isCheckSucceeded()).isFalse();
    }

    @Test
    @DisplayName("已签名的空清单、错误渠道和缺失版本在写入信任状态前被拒绝")
    void rejectsSignedInvalidManifestBeforePublishingUpdate() throws Exception {
        record InvalidManifest(String json, String reason) {}
        SigningSupport signing = new SigningSupport();
        var invalidManifests = java.util.List.of(
                new InvalidManifest("{", "INVALID_MANIFEST"),
                new InvalidManifest("[]", "INVALID_MANIFEST"),
                new InvalidManifest("null", "INVALID_MANIFEST"),
                new InvalidManifest("{\"channel\":\"nightly\"}", "CHANNEL_MISMATCH"),
                new InvalidManifest("{\"channel\":\"stable\",\"sequence\":10}", "INVALID_MANIFEST"),
                new InvalidManifest("{\"channel\":\"stable\",\"sequence\":10,\"latestVersion\":\" \"}", "INVALID_MANIFEST"));
        Path state = tempDir.resolve("trust.json");
        for (InvalidManifest invalid : invalidManifests) {
            byte[] body = invalid.json().getBytes(StandardCharsets.UTF_8);
            UpdateCheckResult result = service(signing, body, signing.signature(body), state).checkForUpdate(true);

            assertThat(result.isCheckSucceeded()).isFalse();
            assertThat(result.isUpdateAvailable()).isFalse();
            assertThat(result.getError()).isEqualTo(invalid.reason());
            assertThat(result.getNightlyAlternative()).isNull();
            assertThat(state).doesNotExist();
        }
    }

    @Test
    @DisplayName("损坏的持久化高水位使更新检查 fail closed")
    void shouldRejectCorruptTrustState() throws Exception {
        SigningSupport signing = new SigningSupport();
        Path state = tempDir.resolve("trust.json");
        byte[] manifest = manifest(10, "stable", "999.0.0", "2099-01-01T00:00:00Z",
                "notes", ASSET_SHA256);

        for (String invalid : java.util.List.of("{", "[]", "{\"stableSequence\":1,\"nightlySequence\":0}")) {
            Files.writeString(state, invalid, StandardCharsets.UTF_8);
            UpdateCheckResult result = service(signing, manifest, signing.signature(manifest), state)
                    .checkForUpdate(true);
            assertThat(result.isCheckSucceeded()).isFalse();
            assertThat(result.getError()).isEqualTo("TRUST_STATE_UNAVAILABLE");
            assertThat(Files.readString(state, StandardCharsets.UTF_8)).isEqualTo(invalid);
        }
    }

    @Test
    @DisplayName("持久化高水位拒绝旧序号和同版本替换")
    void shouldRejectRollbackAndSameVersionReplacement() throws Exception {
        SigningSupport signing = new SigningSupport();
        Path state = tempDir.resolve("trust.json");
        byte[] first = manifest(20, "stable", "999.0.0", "2099-01-01T00:00:00Z",
                "first", ASSET_SHA256);
        assertThat(service(signing, first, signing.signature(first), state)
                .checkForUpdate(true).isCheckSucceeded()).isTrue();

        byte[] reusedSequence = manifest(20, "stable", "999.0.1", "2099-01-01T00:00:00Z",
                "rerun", ASSET_SHA256);
        UpdateCheckResult reusedSequenceResult = service(
                signing, reusedSequence, signing.signature(reusedSequence), state).checkForUpdate(true);
        assertThat(reusedSequenceResult.isCheckSucceeded()).isFalse();
        assertThat(reusedSequenceResult.getError()).isEqualTo("SEQUENCE_REUSED");

        byte[] rollback = manifest(19, "stable", "998.0.0", "2099-01-01T00:00:00Z",
                "old", ASSET_SHA256);
        UpdateCheckResult rollbackResult = service(signing, rollback, signing.signature(rollback), state)
                .checkForUpdate(true);
        assertThat(rollbackResult.isCheckSucceeded()).isFalse();
        assertThat(rollbackResult.getError()).isEqualTo("ROLLBACK");

        byte[] replacement = manifest(21, "stable", "999.0.0", "2099-01-01T00:00:00Z",
                "replaced", ASSET_SHA256);
        UpdateCheckResult replacementResult = service(signing, replacement, signing.signature(replacement), state)
                .checkForUpdate(true);
        assertThat(replacementResult.isCheckSucceeded()).isFalse();
        assertThat(replacementResult.getError()).isEqualTo("VERSION_REPLACED");
    }

    @Test
    @DisplayName("正式版与每夜版分别维护更新清单高水位")
    void shouldTrackStableAndNightlySequencesIndependently() throws Exception {
        Path state = tempDir.resolve("trust.json");
        UpdateTrustState stable = new UpdateTrustState(
                100, "999.0.0", "a".repeat(64), 0, null, null);
        UpdateTrustState withNightly = stable.accept("nightly", 1, "999.0.1-nightly", "b".repeat(64));
        withNightly.writeIfChanged(state, stable, MAPPER);

        UpdateTrustState persisted = UpdateTrustState.read(state, MAPPER);
        assertThat(persisted.stableSequence()).isEqualTo(100);
        assertThat(persisted.nightlySequence()).isEqualTo(1);

        UpdateTrustState nextStable = persisted.accept("stable", 101, "999.0.2", "c".repeat(64));
        assertThat(nextStable.stableSequence()).isEqualTo(101);
        assertThat(nextStable.nightlySequence()).isEqualTo(1);
    }

    @Test
    @DisplayName("信任状态按实际读取字节限制大小，不依赖先前的文件大小")
    void trustStateRejectsContentBeyondItsReadBudget() throws Exception {
        Path state = tempDir.resolve("growing-trust.json");
        String json = "{\"stableSequence\":0,\"nightlySequence\":0}";
        Files.writeString(state, json + " ".repeat(4096 - json.length()), StandardCharsets.UTF_8);
        assertThat(UpdateTrustState.read(state, MAPPER).stableSequence()).isZero();

        Files.writeString(state, " ", StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
        try (var files = mockStatic(Files.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            files.when(() -> Files.size(state)).thenReturn((long) json.length());
            assertThatThrownBy(() -> UpdateTrustState.read(state, MAPPER)).isInstanceOf(IOException.class);
        }
    }

    @Test
    @DisplayName("循环异常链仍返回受控更新错误并保留原始异常")
    void cyclicFailureReturnsControlledReason() {
        class GuardedFailure extends IOException {
            private int reads;

            @Override
            public synchronized Throwable getCause() {
                assertThat(++reads).as("每个异常最多遍历一次").isEqualTo(1);
                return super.getCause();
            }
        }
        GuardedFailure first = new GuardedFailure();
        GuardedFailure second = new GuardedFailure();
        first.initCause(second);
        second.initCause(first);

        UpdateCheckException result = UpdateCheckException.classify(first, false);

        assertThat(result.reason).isEqualTo(UpdateCheckException.Reason.UNKNOWN);
        assertThat(result.getCause()).isSameAs(first);
        assertThat(first.reads).isEqualTo(1);
        assertThat(second.reads).isEqualTo(1);
    }

    @Test
    @DisplayName("HTTP 更新清单 URL 在联网前被拒绝")
    void shouldRejectHttpManifestBeforeNetwork() {
        UpdateConfig config = config();
        config.setManifestUrl("http://example.com/update.json");
        UpdateHttpClientProvider provider = mock(UpdateHttpClientProvider.class);
        UpdateService service = new UpdateService(config, APP_MESSAGES, provider);

        assertThat(service.checkForUpdate(true).isCheckSucceeded()).isFalse();
        verifyNoInteractions(provider);
    }

    @Test
    @DisplayName("安装包实际大小不符时删除临时文件并拒绝下载")
    void shouldRejectDownloadedInstallerSizeMismatch() throws Exception {
        String oldOsName = System.getProperty("os.name");
        String oldOsArch = System.getProperty("os.arch");
        String version = "999.0.3-size-mismatch-test";
        Path part = tempDir.resolve("cache").resolve("PixivDownload-" + version + "-win-x64-setup.exe.part");
        try {
            System.setProperty("os.name", "Windows 11");
            System.setProperty("os.arch", "amd64");
            SigningSupport signing = new SigningSupport();
            byte[] manifest = manifest(30, "stable", version, "2099-01-01T00:00:00Z",
                    "notes", ASSET_SHA256);
            PluginCatalogHttpClient client = mock(PluginCatalogHttpClient.class);
            when(client.fetchBytes(MANIFEST_URL, 1024L * 1024L)).thenReturn(manifest);
            when(client.fetchBytes(MANIFEST_URL + ".sig", 16L * 1024L)).thenReturn(signing.signature(manifest));
            doAnswer(invocation -> {
                Path target = invocation.getArgument(2);
                assertThat(target).isEqualTo(part);
                Files.write(target, new byte[]{1, 2});
                invocation.<LongConsumer>getArgument(3).accept(2);
                return 2L;
            }).when(client).streamToFile(anyString(), anyLong(), any(Path.class), any(LongConsumer.class));
            UpdateHttpClientProvider provider = mock(UpdateHttpClientProvider.class);
            when(provider.clientFor(any())).thenReturn(client);
            UpdateService service = new UpdateService(
                    config(), APP_MESSAGES, signing.verifier(), tempDir.resolve("trust.json"), tempDir.resolve("cache"), provider);

            UpdateCheckResult selected = service.checkForUpdate(true);
            assertThat(selected.isUpdateAvailable()).isTrue();
            assertThatThrownBy(() -> service.downloadInstaller(selected))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("size mismatch");
            assertThat(part).doesNotExist();
            assertThat(service.getDownloadProgress().failed()).isTrue();
            assertThat(service.getDownloadProgress().error()).isEqualTo("update.download.failed");
        } finally {
            restoreProperty("os.name", oldOsName);
            restoreProperty("os.arch", oldOsArch);
        }
    }

    @Test
    @DisplayName("异步下载固定启动时选中的更新对象")
    void shouldKeepSelectedUpdateSnapshotForAsyncDownload() throws Exception {
        CountDownLatch received = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        UpdateCheckResult selected = UpdateCheckResult.builder()
                .updateAvailable(true)
                .latestVersion("999.0.4-selected")
                .assetUrl("https://example.com/selected.exe")
                .assetSha256(ASSET_SHA256)
                .assetSizeBytes(1)
                .build();
        UpdateCheckResult replacement = UpdateCheckResult.builder()
                .updateAvailable(true)
                .latestVersion("999.0.5-replacement")
                .assetUrl("https://example.com/replacement.exe")
                .assetSha256(ASSET_SHA256)
                .assetSizeBytes(1)
                .build();
        java.util.concurrent.atomic.AtomicReference<UpdateCheckResult> captured =
                new java.util.concurrent.atomic.AtomicReference<>();
        UpdateService service = new UpdateService(config(), APP_MESSAGES, mock(UpdateHttpClientProvider.class)) {
            @Override
            void downloadInstaller(UpdateCheckResult check) throws IOException {
                captured.set(check);
                received.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IOException("timed out waiting for test release");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
        };
        var lastResult = UpdateService.class.getDeclaredField("lastResult");
        lastResult.setAccessible(true);
        lastResult.set(service, selected);

        service.startDownloadAsync(false);
        assertThat(received.await(5, TimeUnit.SECONDS)).isTrue();
        lastResult.set(service, replacement);
        release.countDown();

        assertThat(captured.get()).isSameAs(selected);
    }

    @Test
    @DisplayName("异步下载失败状态只保存安全错误码")
    void asyncDownloadFailureDoesNotStoreInternalDetails() throws Exception {
        UpdateService service = new UpdateService(config(), APP_MESSAGES, mock(UpdateHttpClientProvider.class)) {
            @Override
            void downloadInstaller(UpdateCheckResult check) throws IOException {
                throw new IOException("internal-probe C:/private/update token=private-value");
            }
        };
        var lastResult = UpdateService.class.getDeclaredField("lastResult");
        lastResult.setAccessible(true);
        lastResult.set(service, UpdateCheckResult.builder().updateAvailable(true)
                .assetUrl("https://example.com/update.exe").assetSizeBytes(30).build());
        service.startDownloadAsync(false);
        org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(service.getDownloadProgress().failed()).isTrue();
            assertThat(service.getDownloadProgress().error()).isEqualTo("update.download.failed");
        });
    }

    @Test
    @DisplayName("安装启动仅使用服务端已验证文件并在启动前重验大小和哈希")
    void shouldBindInstallToVerifiedDownloadSnapshot() throws Exception {
        String oldOsName = System.getProperty("os.name");
        String oldOsArch = System.getProperty("os.arch");
        byte[] payload = {1, 2, 3};
        String hash = java.util.HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(payload));
        String version = "999.0.4-verified-installer-test";
        Path target = tempDir.resolve("cache").resolve("PixivDownload-" + version + "-win-x64-setup.exe");
        try {
            System.setProperty("os.name", "Windows 11");
            System.setProperty("os.arch", "amd64");
            PluginCatalogHttpClient client = mock(PluginCatalogHttpClient.class);
            doAnswer(invocation -> {
                Path output = invocation.getArgument(2);
                Files.write(output, payload);
                invocation.<LongConsumer>getArgument(3).accept(payload.length);
                return (long) payload.length;
            }).when(client).streamToFile(anyString(), anyLong(), any(Path.class), any(LongConsumer.class));
            UpdateHttpClientProvider provider = mock(UpdateHttpClientProvider.class);
            when(provider.clientFor(any())).thenReturn(client);
            UpdateService service = spy(new UpdateService(config(), APP_MESSAGES, UpdateService.updateManifestVerifier(),
                    tempDir.resolve("trust.json"), tempDir.resolve("cache"), provider));
            doNothing().when(service).scheduleExit();
            UpdateCheckResult selected = UpdateCheckResult.builder()
                    .updateAvailable(true)
                    .latestVersion(version)
                    .assetUrl("https://example.com/" + target.getFileName())
                    .assetSha256(hash)
                    .assetSizeBytes(payload.length)
                    .nightly(false)
                    .build();

            service.downloadInstaller(selected);
            assertThat(service.verifiedInstallerForLaunch()).isEqualTo(target.toAbsolutePath().normalize());

            assertThat(service.installerReceipt()).isEqualTo(new UpdateService.InstallerReceipt(hash, payload.length));
            try (var launcher = mockStatic(WindowsInstallerLauncher.class)) {
                assertThatThrownBy(() -> service.launchInstallerAndExit("f".repeat(64)))
                        .isInstanceOf(IllegalStateException.class).hasMessage("UPDATE_INSTALLER_STALE");
                launcher.verifyNoInteractions();
                for (int code : new int[]{1, WindowsInstallerLauncher.CANCELLED, WindowsInstallerLauncher.TIMED_OUT}) {
                    launcher.when(() -> WindowsInstallerLauncher.launch(target.toAbsolutePath().normalize()))
                            .thenReturn(code);
                    assertThatThrownBy(service::launchInstallerAndExit).isInstanceOf(IOException.class);
                    assertThat(service.verifiedInstallerForLaunch()).isEqualTo(target.toAbsolutePath().normalize());
                    verify(service, never()).scheduleExit();
                }
                launcher.when(() -> WindowsInstallerLauncher.launch(target.toAbsolutePath().normalize()))
                        .thenThrow(new IOException("fixture launch failure"));
                assertThatThrownBy(service::launchInstallerAndExit).isInstanceOf(IOException.class);
                assertThat(service.verifiedInstallerForLaunch()).isEqualTo(target.toAbsolutePath().normalize());
                verify(service, never()).scheduleExit();
                Files.write(target, new byte[]{9, 9, 9});
                launcher.clearInvocations();
                assertThatThrownBy(service::launchInstallerAndExit).isInstanceOf(IOException.class);
                launcher.verifyNoInteractions();
                verify(service, never()).scheduleExit();

                Files.write(target, payload);
                launcher.when(() -> WindowsInstallerLauncher.launch(target.toAbsolutePath().normalize())).thenReturn(0);
                service.launchInstallerAndExit(hash);
                assertThat(service.installerReceipt()).isNull();
                verify(service).scheduleExit();
                assertThatThrownBy(service::verifiedInstallerForLaunch).isInstanceOf(IOException.class);
                launcher.clearInvocations();
                assertThatThrownBy(service::launchInstallerAndExit).isInstanceOf(IOException.class);
                launcher.verifyNoInteractions();
            }
        } finally {
            restoreProperty("os.name", oldOsName);
            restoreProperty("os.arch", oldOsArch);
        }
    }

    @Test
    @DisplayName("update.enabled=false 时不联网，直接返回未启用结果")
    void shouldShortCircuitWhenDisabled() {
        UpdateConfig config = new UpdateConfig();
        config.setEnabled(false);
        UpdateHttpClientProvider provider = mock(UpdateHttpClientProvider.class);
        UpdateService service = new UpdateService(config, APP_MESSAGES, provider);

        UpdateCheckResult result = service.checkForUpdate(true);

        assertThat(result.isEnabled()).isFalse();
        assertThat(result.isCheckSucceeded()).isFalse();
        assertThat(result.isUpdateAvailable()).isFalse();
        verifyNoInteractions(provider);
    }

    private UpdateService service(SigningSupport signing, byte[] manifest, byte[] signature, Path state) {
        PluginCatalogHttpClient client = mock(PluginCatalogHttpClient.class);
        when(client.fetchBytes(MANIFEST_URL, 1024L * 1024L)).thenReturn(manifest);
        when(client.fetchBytes(MANIFEST_URL + ".sig", 16L * 1024L)).thenReturn(signature);
        UpdateHttpClientProvider provider = mock(UpdateHttpClientProvider.class);
        when(provider.clientFor(any())).thenReturn(client);
        return new UpdateService(config(), APP_MESSAGES, signing.verifier(), state, tempDir.resolve("cache"), provider);
    }

    @Test
    @DisplayName("网络与 HTTP 失败保留具体原因和状态，不向界面返回地址或异常详情")
    void checkFailuresExposeOnlyControlledDiagnostics() throws Exception {
        record Failure(RuntimeException exception, String code, Integer status) {}
        String detail = "https://example.invalid/?token=private-fixture";
        var failures = java.util.List.of(
                new Failure(new PluginCatalogHttpClient.HttpStatusException(404, detail), "MANIFEST_HTTP_ERROR", 404),
                new Failure(new PluginCatalogHttpClient.HttpStatusException(429, detail), "MANIFEST_HTTP_ERROR", 429),
                new Failure(new top.sywyar.pixivdownload.plugin.catalog.error.PluginCatalogException(
                        top.sywyar.pixivdownload.plugin.catalog.error.PluginCatalogErrorCode.DOWNLOAD_FAILED,
                        detail, new java.net.http.HttpTimeoutException(detail)), "TIMEOUT", null),
                new Failure(new top.sywyar.pixivdownload.plugin.catalog.error.PluginCatalogException(
                        top.sywyar.pixivdownload.plugin.catalog.error.PluginCatalogErrorCode.BLOCKED_ADDRESS,
                        detail, new java.net.UnknownHostException(detail)), "DNS_FAILED", null),
                new Failure(new top.sywyar.pixivdownload.plugin.catalog.error.PluginCatalogException(
                        top.sywyar.pixivdownload.plugin.catalog.error.PluginCatalogErrorCode.DOWNLOAD_FAILED,
                        detail, new java.net.ConnectException(detail)), "CONNECTION_FAILED", null),
                new Failure(new top.sywyar.pixivdownload.plugin.catalog.error.PluginCatalogException(
                        top.sywyar.pixivdownload.plugin.catalog.error.PluginCatalogErrorCode.DOWNLOAD_FAILED,
                        detail, new javax.net.ssl.SSLHandshakeException(detail)), "TLS_FAILED", null)
        );
        var client = mock(PluginCatalogHttpClient.class);
        UpdateHttpClientProvider provider = mock(UpdateHttpClientProvider.class);
        when(provider.clientFor(any())).thenReturn(client);
        var signing = new SigningSupport();
        var service = new UpdateService(config(), APP_MESSAGES, signing.verifier(),
                tempDir.resolve("trust.json"), tempDir.resolve("cache"), provider);
        for (Failure failure : failures) {
            org.mockito.Mockito.reset(client);
            when(client.fetchBytes(anyString(), anyLong())).thenThrow(failure.exception());
            var result = service.checkForUpdate(true);
            assertThat(result.isCheckSucceeded()).isFalse();
            assertThat(result.getError()).isEqualTo(failure.code()).doesNotContain("private-fixture");
            assertThat(result.getErrorHttpStatus()).isEqualTo(failure.status());
        }
        org.mockito.Mockito.reset(client);
        when(client.fetchBytes(MANIFEST_URL, 1024L * 1024L)).thenReturn("{}".getBytes(StandardCharsets.UTF_8));
        when(client.fetchBytes(MANIFEST_URL + ".sig", 16L * 1024L))
                .thenThrow(new PluginCatalogHttpClient.HttpStatusException(404, detail));
        var signature = service.checkForUpdate(true);
        assertThat(signature.getError()).isEqualTo("SIGNATURE_HTTP_ERROR");
        assertThat(signature.getErrorHttpStatus()).isEqualTo(404);
        assertThat(Files.exists(tempDir.resolve("trust.json"))).isFalse();
    }

    private static UpdateConfig config() {
        UpdateConfig config = new UpdateConfig();
        config.setEnabled(true);
        config.setManifestUrl(MANIFEST_URL);
        config.setCheckNightly(false);
        return config;
    }

    private static byte[] manifest(long sequence, String channel, String version, String expiresAt,
                                   String releaseNotes, String sha256) {
        return manifest(sequence, channel, version, expiresAt, releaseNotes, sha256, 1);
    }

    private static byte[] manifest(long sequence, String channel, String version, String expiresAt,
                                   String releaseNotes, String sha256, long sizeBytes) {
        String json = """
                {
                  "channel": "%s",
                  "sequence": %d,
                  "expiresAt": "%s",
                  "latestVersion": "%s",
                  "releaseDate": "2026-05-22",
                  "releaseNotes": "%s",
                  "releaseNotesUrl": "https://example.com/notes",
                  "assets": {
                    "win-x64-installer": {
                      "url": "https://example.com/PixivDownload-%s-win-x64-setup.exe",
                      "sha256": "%s",
                      "sizeBytes": %d
                    }
                  }
                }
                """.formatted(channel, sequence, expiresAt, version, releaseNotes, version, sha256, sizeBytes);
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static final class SigningSupport {
        private final String keyId = "test-update-key";
        private final KeyPair keyPair;
        private final PluginSupplyChainVerifier verifier;

        private SigningSupport() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(SignatureMetadata.ED25519);
            keyPair = generator.generateKeyPair();
            TrustedPluginKey key = new TrustedPluginKey(
                    keyId,
                    SignatureMetadata.ED25519,
                    Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()),
                    TrustedPluginKey.State.ACTIVE,
                    "test",
                    "test update root",
                    true);
            verifier = new PluginSupplyChainVerifier(PluginTrustStores.of(java.util.List.of(key)));
        }

        private PluginSupplyChainVerifier verifier() {
            return verifier;
        }

        private byte[] signature(byte[] manifest) throws Exception {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(manifest);
            byte[] message = EnvelopeV1Codec.manifestMessage(
                    UpdateService.UPDATE_MANIFEST_REPOSITORY_ID, manifest.length, digest);
            Signature signer = Signature.getInstance(SignatureMetadata.ED25519);
            signer.initSign(keyPair.getPrivate());
            signer.update(message);
            SignatureMetadata metadata = new SignatureMetadata(
                    SignatureMetadata.FORMAT_VERSION,
                    SignatureMetadata.ED25519,
                    keyId,
                    Base64.getEncoder().encodeToString(signer.sign()));
            return MAPPER.writeValueAsBytes(metadata);
        }
    }
}
