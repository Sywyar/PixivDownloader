package top.sywyar.pixivdownload.setup;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.ApplicationArguments;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.core.JacksonException;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@DisplayName("SetupService 单元测试")
class SetupServiceTest {

    @TempDir
    Path tempDir;

    private SetupService setupService;
    private Path configDir;
    private Path stateDir;

    @BeforeEach
    void setUp() {
        configDir = tempDir.resolve("config");
        stateDir = tempDir.resolve("state");
        System.setProperty(RuntimeFiles.CONFIG_DIR_PROPERTY, configDir.toString());
        System.setProperty(RuntimeFiles.STATE_DIR_PROPERTY, stateDir.toString());
        setupService = createSetupService();
    }

    @AfterEach
    void tearDown() throws IOException {
        System.clearProperty(RuntimeFiles.CONFIG_DIR_PROPERTY);
        System.clearProperty(RuntimeFiles.STATE_DIR_PROPERTY);
        top.sywyar.pixivdownload.testsupport.TestDirectoryCleanup.delete(tempDir);
    }

    private SetupService createSetupService() {
        return createSetupServiceWithArgs();
    }

    private SetupService createSetupServiceWithArgs(String... args) {
        return createSetupService(JsonMapper.builderWithJackson2Defaults().build(), args);
    }

    private SetupService createSetupService(ObjectMapper mapper, String... args) {
        DownloadConfig config = new DownloadConfig();
        config.setRootFolder(tempDir.resolve("pixiv-download").toString() + "/{artwork_id}");
        ApplicationArguments arguments = mock(ApplicationArguments.class);
        when(arguments.getSourceArgs()).thenReturn(args);
        return new SetupService(config, mapper, arguments, TestI18nBeans.appMessages());
    }

    // ========== 初始状态 ==========

    @Test
    @DisplayName("初始状态应为未完成配置")
    void shouldBeNotSetupInitially() {
        assertThat(setupService.isSetupComplete()).isFalse();
        assertThat(setupService.getMode()).isEqualTo("solo");
    }

    // ========== introMode ==========

    @Nested
    @DisplayName("introMode - --intro 启动参数")
    class IntroModeTests {

        @Test
        @DisplayName("不含 --intro 参数时 introMode 应为 false")
        void shouldBeNotIntroModeWithoutArg() {
            SetupService service = createSetupServiceWithArgs();
            assertThat(service.isIntroMode()).isFalse();
        }

        @Test
        @DisplayName("含 --intro 参数时 introMode 应为 true")
        void shouldBeIntroModeWithArg() {
            SetupService service = createSetupServiceWithArgs("--intro");
            assertThat(service.isIntroMode()).isTrue();
        }

        @Test
        @DisplayName("--intro 与其他参数共存时 introMode 仍为 true")
        void shouldBeIntroModeWithMixedArgs() {
            SetupService service = createSetupServiceWithArgs("--server.port=8080", "--intro");
            assertThat(service.isIntroMode()).isTrue();
        }

        @Test
        @DisplayName("仅含 --no-gui 时 introMode 应为 false")
        void shouldNotBeIntroModeWithNoGuiArg() {
            SetupService service = createSetupServiceWithArgs("--no-gui");
            assertThat(service.isIntroMode()).isFalse();
        }
    }

    // ========== init ==========

    @Nested
    @DisplayName("init - 初始化配置")
    class InitTests {

        @Test
        @DisplayName("8 位密码应允许初始化")
        void shouldCompleteSetup() throws IOException {
            setupService.init("admin", "12345678", "solo");

            assertThat(setupService.isSetupComplete()).isTrue();
            assertThat(setupService.getMode()).isEqualTo("solo");
        }

        @Test
        @DisplayName("7 位密码应拒绝初始化")
        void shouldRejectPasswordBelowMinimumLength() {
            assertThatThrownBy(() -> setupService.init("admin", "1234567", "solo"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("at least 8 characters");
            assertThat(setupService.isSetupComplete()).isFalse();
        }

        @Test
        @DisplayName("初始化后配置应持久化并可重新加载")
        void shouldPersistConfig() throws IOException {
            setupService.init("admin", "password1234", "solo");
            Path path = stateDir.resolve(RuntimeFiles.SETUP_CONFIG_JSON);
            var mapper = JsonMapper.builderWithJackson2Defaults().build();
            var config = SetupConfigFile.read(path, mapper);
            config.setMode("multi");
            SetupConfigFile.write(path, config, mapper);

            // 创建新的 SetupService 实例，模拟重启
            SetupService reloaded = createSetupService();

            assertThat(reloaded.isSetupComplete()).isTrue();
            assertThat(reloaded.getMode()).isEqualTo("solo");
            assertThat(SetupConfigFile.read(path, mapper).getMode()).isEqualTo("solo");
            assertThat(reloaded.checkLogin("admin", "password1234")).isTrue();
        }
    }

    @Test
    @DisplayName("修改密码应接受 8 位并拒绝 7 位")
    void shouldEnforcePasswordMinimumWhenChangingPassword() throws IOException {
        setupService.init("admin", "password", "solo");

        assertThatThrownBy(() -> setupService.changePassword("password", "1234567"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least 8 characters");
        setupService.changePassword("password", "12345678");

        assertThat(setupService.checkLogin("admin", "12345678")).isTrue();
    }

    // ========== checkLogin ==========

    @Nested
    @DisplayName("checkLogin - 登录验证")
    class CheckLoginTests {

        @BeforeEach
        void initSetup() throws IOException {
            setupService.init("admin", "password1234", "solo");
        }

        @Test
        @DisplayName("正确的用户名密码应通过验证")
        void shouldAcceptCorrectCredentials() {
            assertThat(setupService.checkLogin("admin", "password1234")).isTrue();
        }

        @Test
        @DisplayName("错误的密码应拒绝")
        void shouldRejectWrongPassword() {
            assertThat(setupService.checkLogin("admin", "wrongpassword")).isFalse();
        }

        @Test
        @DisplayName("错误的用户名应拒绝")
        void shouldRejectWrongUsername() {
            assertThat(setupService.checkLogin("wronguser", "password1234")).isFalse();
        }

        @Test
        @DisplayName("null 用户名应拒绝")
        void shouldRejectNullUsername() {
            assertThat(setupService.checkLogin(null, "password1234")).isFalse();
        }

        @Test
        @DisplayName("null 密码应拒绝（BCrypt 抛出异常也视为拒绝）")
        void shouldRejectNullPassword() {
            // BCrypt.matches throws IllegalArgumentException for null password
            // This is acceptable behavior - null passwords are always rejected
            try {
                boolean result = setupService.checkLogin("admin", null);
                assertThat(result).isFalse();
            } catch (IllegalArgumentException e) {
                // Expected: BCrypt rejects null rawPassword
                assertThat(e.getMessage()).contains("rawPassword");
            }
        }
    }

    // ========== Session 管理 ==========

    @Nested
    @DisplayName("Session 管理")
    class SessionTests {

        @BeforeEach
        void initSetup() throws IOException {
            setupService.init("admin", "password1234", "solo");
        }

        @Test
        @DisplayName("创建的短期 session 应有效")
        void shouldCreateValidShortSession() throws IOException {
            String token = setupService.createSession(false);

            assertThat(token).isNotNull().isNotBlank();
            assertThat(setupService.isValidSession(token)).isTrue();
        }

        @Test
        @DisplayName("创建的长期 session 应有效")
        void shouldCreateValidLongSession() throws IOException {
            String token = setupService.createSession(true);

            assertThat(token).isNotNull().isNotBlank();
            assertThat(setupService.isValidSession(token)).isTrue();
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        @DisplayName("创建会话清除不再访问的过期短期条目，保留有效会话和持久化边界")
        @SuppressWarnings("unchecked")
        void creationReleasesExpiredShortSessions(boolean remember) throws Exception {
            String activeShort = setupService.createSession(false);
            String activeLong = setupService.createSession(true);
            var field = SetupService.class.getDeclaredField("sessions");
            field.setAccessible(true);
            Map<String, Long> retained = (Map<String, Long>) field.get(setupService);
            var activeKeys = new HashSet<>(retained.keySet());
            for (int i = 0; i < 8; i++) setupService.createSession(false);
            var expiredKeys = new HashSet<>(retained.keySet());
            expiredKeys.removeAll(activeKeys);
            // 仅推进夹具中的到期时间；清理前不查询这些 token，避免触发访问时清理。
            expiredKeys.forEach(key -> retained.put(key, System.currentTimeMillis() - 1_000));
            Path configPath = stateDir.resolve(RuntimeFiles.SETUP_CONFIG_JSON);
            byte[] before = Files.readAllBytes(configPath);

            String created = setupService.createSession(remember);

            assertThat(retained).hasSize(3).doesNotContainKeys(expiredKeys.toArray(String[]::new));
            assertThat(setupService.isValidSession(activeShort)).isTrue();
            assertThat(setupService.isValidSession(activeLong)).isTrue();
            assertThat(setupService.isValidSession(created)).isTrue();
            if (!remember) assertThat(Files.readAllBytes(configPath)).isEqualTo(before);
            SetupService reloaded = createSetupService();
            assertThat(reloaded.isValidSession(activeShort)).isFalse();
            assertThat(reloaded.isValidSession(activeLong)).isTrue();
            assertThat(reloaded.isValidSession(created)).isEqualTo(remember);
        }

        @Test
        @DisplayName("长期 session 应只以摘要持久化并在重启后保留")
        void shouldPersistLongSessionDigest() throws IOException {
            String token = setupService.createSession(true);
            Path configPath = stateDir.resolve(RuntimeFiles.SETUP_CONFIG_JSON);
            String persisted = Files.readString(configPath, StandardCharsets.UTF_8);

            SetupService reloaded = createSetupService();
            assertThat(persisted).doesNotContain(token);
            assertThat(JsonMapper.builderWithJackson2Defaults().build().readValue(configPath.toFile(), SetupConfig.class)
                    .getSessions().keySet()).allMatch(key -> key.matches("[0-9a-f]{64}"));
            assertThat(reloaded.isValidSession(token)).isTrue();
        }

        @Test
        @DisplayName("旧版 session 原文应迁移为摘要且不进入备份")
        void shouldMigrateRawPersistentSessionWithoutBackup() throws IOException {
            String token = "legacy-session-token";
            Path configPath = stateDir.resolve(RuntimeFiles.SETUP_CONFIG_JSON);
            ObjectMapper mapper = JsonMapper.builderWithJackson2Defaults().build();
            SetupConfig config = mapper.readValue(configPath.toFile(), SetupConfig.class);
            config.setSessions(Map.of(token, System.currentTimeMillis() + 60_000));
            mapper.writeValue(configPath.toFile(), config);

            SetupService reloaded = createSetupService();
            String persisted = Files.readString(configPath, StandardCharsets.UTF_8);

            assertThat(reloaded.isValidSession(token)).isTrue();
            assertThat(persisted).doesNotContain(token);
            assertThat(SetupConfigFile.backupPath(configPath)).doesNotExist();
        }

        @Test
        @DisplayName("短期 session 不应在重启后保留")
        void shouldNotPersistShortSession() throws IOException {
            String token = setupService.createSession(false);

            SetupService reloaded = createSetupService();
            assertThat(reloaded.isValidSession(token)).isFalse();
        }

        @Test
        @DisplayName("移除 session 后应失效")
        void shouldInvalidateRemovedSession() throws IOException {
            String token = setupService.createSession(false);
            assertThat(setupService.isValidSession(token)).isTrue();

            setupService.removeSession(token);
            assertThat(setupService.isValidSession(token)).isFalse();
        }

        @Test
        @DisplayName("null/空 token 应返回无效")
        void shouldReturnInvalidForNullOrBlankToken() {
            assertThat(setupService.isValidSession(null)).isFalse();
            assertThat(setupService.isValidSession("")).isFalse();
            assertThat(setupService.isValidSession("   ")).isFalse();
        }

        @Test
        @DisplayName("不存在的 token 应返回无效")
        void shouldReturnInvalidForNonExistentToken() {
            assertThat(setupService.isValidSession("non-existent-token")).isFalse();
        }

        @Test
        @DisplayName("removeSession(null) 应无异常")
        void shouldHandleRemoveNullSession() {
            assertThatCode(() -> setupService.removeSession(null))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("多个 session 应独立管理")
        void shouldManageMultipleSessions() throws IOException {
            String token1 = setupService.createSession(false);
            String token2 = setupService.createSession(false);

            assertThat(setupService.isValidSession(token1)).isTrue();
            assertThat(setupService.isValidSession(token2)).isTrue();

            setupService.removeSession(token1);
            assertThat(setupService.isValidSession(token1)).isFalse();
            assertThat(setupService.isValidSession(token2)).isTrue();
        }

        @Test
        @DisplayName("长期 session 持久化失败时不发布到内存")
        void shouldRollbackRememberedSessionWhenSaveFails() throws IOException {
            Path backup = blockStateDirectory();
            try {
                assertThatThrownBy(() -> setupService.createSession(true))
                        .isInstanceOf(IOException.class);
            } finally {
                restoreStateDirectory(backup);
            }

            setupService.updateDisplayName("after-failure");
            SetupConfig persisted = JsonMapper.builderWithJackson2Defaults().build().readValue(
                    stateDir.resolve(RuntimeFiles.SETUP_CONFIG_JSON).toFile(), SetupConfig.class);
            assertThat(persisted.getSessions()).isEmpty();
        }

        @Test
        @DisplayName("长期 session 注销持久化失败时保持原登录态")
        void shouldRollbackLogoutWhenSaveFails() throws IOException {
            String token = setupService.createSession(true);
            Path backup = blockStateDirectory();
            try {
                assertThatThrownBy(() -> setupService.removeSession(token))
                        .isInstanceOf(IOException.class);
                assertThat(setupService.isValidSession(token)).isTrue();
            } finally {
                restoreStateDirectory(backup);
            }
        }

        @Test
        @DisplayName("长期 session 超过上限时淘汰最早到期项")
        void shouldCapPersistentSessions() throws IOException {
            String first = null;
            String latest = null;
            for (int i = 0; i <= SetupService.MAX_PERSISTENT_SESSIONS; i++) {
                latest = setupService.createSession(true);
                if (i == 0) {
                    first = latest;
                }
            }

            assertThat(setupService.isValidSession(first)).isFalse();
            assertThat(setupService.isValidSession(latest)).isTrue();
            SetupConfig persisted = JsonMapper.builderWithJackson2Defaults().build().readValue(
                    stateDir.resolve(RuntimeFiles.SETUP_CONFIG_JSON).toFile(), SetupConfig.class);
            assertThat(persisted.getSessions()).hasSize(SetupService.MAX_PERSISTENT_SESSIONS);
        }
    }

    @Test
    @DisplayName("密码和称呼持久化失败时回滚内存状态")
    void shouldRollbackAccountMutationsWhenSaveFails() throws IOException {
        setupService.init("admin", "password1234", "solo");
        setupService.updateDisplayName("Before");
        String token = setupService.createSession(true);
        Path backup = blockStateDirectory();
        try {
            assertThatThrownBy(() -> setupService.changePassword("password1234", "new-password-1234"))
                    .isInstanceOf(IOException.class);
            assertThat(setupService.checkLogin("admin", "password1234")).isTrue();
            assertThat(setupService.checkLogin("admin", "new-password-1234")).isFalse();
            assertThat(setupService.isValidSession(token)).isTrue();

            assertThatThrownBy(() -> setupService.updateDisplayName("After"))
                    .isInstanceOf(IOException.class);
            assertThat(setupService.getDisplayName()).isEqualTo("Before");
        } finally {
            restoreStateDirectory(backup);
        }
    }

    @Test
    @DisplayName("退出全部登录同时撤销短期和持久会话并保留管理员密码")
    void shouldRevokeAllSessionsAndPersist() throws IOException {
        setupService.init("admin", "password1234", "solo");
        String shortToken = setupService.createSession(false);
        String longToken = setupService.createSession(true);
        setupService.revokeAllSessions();
        assertThat(setupService.isValidSession(shortToken)).isFalse();
        assertThat(setupService.isValidSession(longToken)).isFalse();
        assertThat(setupService.checkLogin("admin", "password1234")).isTrue();
        SetupConfig saved = JsonMapper.builderWithJackson2Defaults().build().readValue(
                stateDir.resolve(RuntimeFiles.SETUP_CONFIG_JSON).toFile(), SetupConfig.class);
        assertThat(saved.getSessions()).isEmpty();
        setupService.revokeAllSessions();
        assertThat(setupService.isValidSession(setupService.createSession(true))).isTrue();
    }

    @Test
    @DisplayName("全部注销写盘失败时恢复两类会话，未安装时拒绝注销")
    void shouldRollbackAllSessionRevocation() throws IOException {
        assertThatThrownBy(() -> setupService.revokeAllSessions()).isInstanceOf(IllegalStateException.class);
        setupService.init("admin", "password1234", "solo");
        String shortToken = setupService.createSession(false);
        String longToken = setupService.createSession(true);
        Path backup = blockStateDirectory();
        try {
            assertThatThrownBy(() -> setupService.revokeAllSessions()).isInstanceOf(IOException.class);
            assertThat(setupService.isValidSession(shortToken)).isTrue();
            assertThat(setupService.isValidSession(longToken)).isTrue();
        } finally {
            restoreStateDirectory(backup);
        }
    }

    @Test
    @DisplayName("安装状态在持久化完成前不对并发读取发布")
    void shouldNotExposeSetupStateBeforePersistenceCompletes() throws Exception {
        BlockingFailingObjectMapper mapper = new BlockingFailingObjectMapper();
        SetupService service = createSetupService(mapper);
        ExecutorService executor = Executors.newFixedThreadPool(4);
        Future<Void> write = executor.submit(() -> {
            service.init("admin", "password1234", "solo");
            return null;
        });
        try {
            assertThat(mapper.writeStarted.await(5, TimeUnit.SECONDS)).isTrue();
            Future<Boolean> setupCompleteRead = executor.submit(service::isSetupComplete);
            Future<String> modeRead = executor.submit(service::getMode);
            Future<String> displayNameRead = executor.submit(service::getDisplayName);

            assertThatThrownBy(() -> setupCompleteRead.get(200, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);
            assertThatThrownBy(() -> modeRead.get(200, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);
            assertThatThrownBy(() -> displayNameRead.get(200, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);

            mapper.releaseWrite.countDown();
            assertThatThrownBy(() -> write.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
            assertThat(setupCompleteRead.get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(modeRead.get(5, TimeUnit.SECONDS)).isEqualTo("solo");
            assertThat(displayNameRead.get(5, TimeUnit.SECONDS)).isNull();
        } finally {
            mapper.releaseWrite.countDown();
            executor.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{broken", "null"})
    @DisplayName("损坏的安装状态应保持原文件并阻止重新初始化")
    void shouldFailClosedOnCorruptedConfig(String content) throws IOException {
        Path configPath = stateDir.resolve(RuntimeFiles.SETUP_CONFIG_JSON);
        Files.createDirectories(configPath.getParent());
        Files.writeString(configPath, content, StandardCharsets.UTF_8);

        SetupService corrupted = createSetupService();

        assertThat(corrupted.isConfigurationCorrupted()).isTrue();
        assertThatThrownBy(() -> corrupted.init("admin", "password1234", "solo"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(Files.readString(configPath, StandardCharsets.UTF_8)).isEqualTo(content);
    }

    @Test
    @DisplayName("后续写入应生成可解析的安装状态备份")
    void shouldCreateParseableBackupBeforeReplacement() throws IOException {
        setupService.init("admin", "password1234", "solo");
        Path configPath = stateDir.resolve(RuntimeFiles.SETUP_CONFIG_JSON);

        setupService.updateDisplayName("Alice");

        ObjectMapper mapper = JsonMapper.builderWithJackson2Defaults().build();
        SetupConfig backup = mapper.readValue(SetupConfigFile.backupPath(configPath).toFile(), SetupConfig.class);
        SetupConfig current = mapper.readValue(configPath.toFile(), SetupConfig.class);
        assertThat(backup.getDisplayName()).isNull();
        assertThat(current.getDisplayName()).isEqualTo("Alice");
    }

    @Nested
    @DisplayName("isAdminLoggedIn - 请求登录态判断")
    class IsAdminLoggedInTests {

        @BeforeEach
        void initSetup() throws IOException {
            setupService.init("admin", "password1234", "solo");
        }

        @Test
        @DisplayName("有效 session cookie 应识别为已登录")
        void shouldRecognizeValidSessionCookie() throws IOException {
            String token = setupService.createSession(false);
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.setCookies(new Cookie("pixiv_session", token));

            assertThat(setupService.isAdminLoggedIn(request)).isTrue();
        }

        @Test
        @DisplayName("无效 session 应返回未登录")
        void shouldRejectInvalidSession() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.setCookies(new Cookie("pixiv_session", "invalid-token"));

            assertThat(setupService.isAdminLoggedIn(request)).isFalse();
        }
    }

    private Path blockStateDirectory() throws IOException {
        Path backup = tempDir.resolve("state-backup");
        Files.move(stateDir, backup);
        Files.writeString(stateDir, "blocked", StandardCharsets.UTF_8);
        return backup;
    }

    private void restoreStateDirectory(Path backup) throws IOException {
        Files.deleteIfExists(stateDir);
        Files.move(backup, stateDir);
    }

    private static final class BlockingFailingObjectMapper extends ObjectMapper {
        private final CountDownLatch writeStarted = new CountDownLatch(1);
        private final CountDownLatch releaseWrite = new CountDownLatch(1);

        @Override
        public byte[] writeValueAsBytes(Object value) {
            writeStarted.countDown();
            try {
                if (!releaseWrite.await(5, TimeUnit.SECONDS)) {
                    throw new JacksonException("timed out waiting to fail setup persistence") { };
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new JacksonException("interrupted while failing setup persistence", e) { };
            }
            throw new JacksonException("forced setup persistence failure") { };
        }
    }
}
