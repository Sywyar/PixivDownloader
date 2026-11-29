package top.sywyar.pixivdownload.scripts;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import top.sywyar.pixivdownload.testsupport.HostTestMessages;
import top.sywyar.pixivdownload.i18n.NamespaceMessageResolver;
import top.sywyar.pixivdownload.plugin.api.userscript.UserscriptArtifact;
import top.sywyar.pixivdownload.plugin.api.userscript.UserscriptCatalog;

import java.util.List;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("ScriptController 单元测试")
@org.junit.jupiter.api.Tag("process")
class ScriptControllerTest {

    private MockMvc mockMvc;

    @Mock
    private UserscriptCatalog userscriptCatalog;

    @Mock
    private NamespaceMessageResolver namespaceMessages;

    private static final String SCRIPT_CONTENT =
            """
                    // ==UserScript==
                    // @name         Test Script
                    // @version      1.0.0
                    // @updateURL    https://raw.githubusercontent.com/example/test.user.js
                    // @downloadURL  https://raw.githubusercontent.com/example/test.user.js
                    // @description  Test
                    // @pixiv-presence-page /fixture-home.html
                    // @pixiv-presence-page /fixture-alt.html
                    // @connect      i.pximg.net
                    // @connect      YOUR_SERVER_HOST
                    // ==/UserScript==
                    (function(){'use strict';
                    // @pixiv-presence-bootstrap
                    window.originalScriptRan = true;
                    })();""";

    private static final UserscriptArtifact SAMPLE_ARTIFACT = new UserscriptArtifact(
            "test-script",
            "Test Script",
            "Test",
            "1.0.0",
            SCRIPT_CONTENT
    );

    @BeforeEach
    void setUp() {
        ScriptController controller = new ScriptController(
                userscriptCatalog,
                HostTestMessages.messages(), namespaceMessages
        );
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    @DisplayName("GET /api/scripts 返回非空列表，含预期 id")
    void listScripts_returnsExpectedId() throws Exception {
        when(userscriptCatalog.scripts()).thenReturn(List.of(SAMPLE_ARTIFACT));

        mockMvc.perform(get("/api/scripts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scripts", hasSize(1)))
                .andExpect(jsonPath("$.scripts[0].id", is("test-script")))
                .andExpect(jsonPath("$.scripts[0].displayName", is("Test Script")))
                .andExpect(jsonPath("$.scripts[0].content").doesNotExist())
                .andExpect(jsonPath("$.detectedHost").exists());

        verify(userscriptCatalog).scripts();
        verifyNoMoreInteractions(userscriptCatalog);
    }

    @Test
    @DisplayName("插件贡献的翻译独立解析，缺失时回退为同一脚本快照的元数据")
    void contributedNamespaceLocalizesWithoutWorkbenchKeys() throws Exception {
        when(userscriptCatalog.scripts()).thenReturn(List.of(new UserscriptArtifact(
                "test-script", "Default name", "Default description", "1", SCRIPT_CONTENT, "third-party")));
        when(namespaceMessages.resolve(eq("third-party"), any(), eq("script.meta.test-script.name")))
                .thenReturn(java.util.Optional.of("独立脚本"));
        when(namespaceMessages.resolve(eq("third-party"), any(), eq("script.meta.test-script.description")))
                .thenReturn(java.util.Optional.empty());
        mockMvc.perform(get("/api/scripts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scripts[0].displayName", is("独立脚本")))
                .andExpect(jsonPath("$.scripts[0].description", is("Default description")));
    }

    @Test
    @DisplayName("GET /api/scripts/{id}/install 返回 200，Content-Type application/javascript，含脚本标记")
    void installScript_returnsJavascript() throws Exception {
        when(userscriptCatalog.scripts()).thenReturn(List.of(SAMPLE_ARTIFACT));

        mockMvc.perform(get("/api/scripts/test-script/install"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", containsString("application/javascript")))
                .andExpect(content().string(containsString("// ==UserScript==")));
    }

    @Test
    @DisplayName("?raw=true 时 Content-Type 为 text/plain; charset=UTF-8")
    void installScript_rawParam_returnsTextPlain() throws Exception {
        when(userscriptCatalog.scripts()).thenReturn(List.of(SAMPLE_ARTIFACT));

        mockMvc.perform(get("/api/scripts/test-script/install").param("raw", "true"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", containsString("text/plain")))
                .andExpect(header().string("Content-Type", containsString("UTF-8")));
    }

    @Test
    @DisplayName("GET /api/scripts/{id}?raw=true 无 .user.js 后缀时返回源码")
    void viewScriptSource_withoutUserJsSuffix_returnsTextPlain() throws Exception {
        when(userscriptCatalog.scripts()).thenReturn(List.of(SAMPLE_ARTIFACT));

        mockMvc.perform(get("/api/scripts/test-script").param("raw", "true"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", containsString("text/plain")))
                .andExpect(content().string(containsString("// ==UserScript==")));
    }

    @Test
    @DisplayName("非 localhost 请求：YOUR_SERVER_HOST、updateURL 和 downloadURL 被替换")
    void installScript_nonLocalhost_replacesHost() throws Exception {
        when(userscriptCatalog.scripts()).thenReturn(List.of(SAMPLE_ARTIFACT));

        mockMvc.perform(get("/api/scripts/test-script/install")
                        .with(req -> {
                            req.setServerName("example.com");
                            req.setServerPort(6999);
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("YOUR_SERVER_HOST"))))
                .andExpect(content().string(containsString(
                        "// @updateURL    http://example.com:6999/api/scripts/test-script.user.js")))
                .andExpect(content().string(containsString(
                        "// @downloadURL  http://example.com:6999/api/scripts/test-script.user.js")))
                .andExpect(content().string(containsString("example.com")));
    }

    @Test
    @DisplayName("localhost 请求：保留 YOUR_SERVER_HOST，使用本机 updateURL")
    void installScript_localhost_keepsPlaceholder() throws Exception {
        when(userscriptCatalog.scripts()).thenReturn(List.of(SAMPLE_ARTIFACT));

        mockMvc.perform(get("/api/scripts/test-script/install")
                        .with(req -> {
                            req.setServerName("localhost");
                            req.setServerPort(6999);
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("YOUR_SERVER_HOST")))
                .andExpect(content().string(containsString(
                        "// @updateURL    http://localhost:6999/api/scripts/test-script.user.js")))
                .andExpect(content().string(containsString(
                        "// @downloadURL  http://localhost:6999/api/scripts/test-script.user.js")));
    }

    @Test
    @DisplayName("未知 id 返回 404")
    void installScript_unknownId_returns404() throws Exception {
        when(userscriptCatalog.scripts()).thenReturn(List.of());

        mockMvc.perform(get("/api/scripts/no-such-id/install"))
                .andExpect(status().isNotFound());
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:6999", "http://127.0.0.1:8080", "https://example.com", "http://[::1]:6999"})
    @DisplayName("安装响应只增加安装站点下载页面的检测入口，并保留原脚本主体")
    void installedScriptBindsPresenceToItsOrigin(String origin) throws Exception {
        when(userscriptCatalog.scripts()).thenReturn(List.of(SAMPLE_ARTIFACT));
        String body = mockMvc.perform(get(URI.create(origin + "/api/scripts/test-script.user.js"))
                        .with(request -> {
                            URI address = URI.create(origin);
                            request.setServerPort(address.getPort() >= 0 ? address.getPort()
                                    : ("https".equals(address.getScheme()) ? 443 : 80));
                            return request;
                        }))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertTrue(body.contains("\"origin\":\"" + origin + "\""), body);
        assertTrue(body.contains("\"id\":\"test-script\""));
        assertTrue(body.contains("GM_info"));
        assertTrue(body.contains("window.originalScriptRan = true;"));
        assertFalse(body.contains("// @pixiv-presence-bootstrap"));
        assertEquals(1, body.lines().filter(line -> line.startsWith("// @include ")).count());
        String include = body.lines().filter(line -> line.startsWith("// @include ")).findFirst().orElseThrow();
        String regex = include.substring("// @include /".length(), include.length() - 1);
        assertTrue((origin + "/fixture-home.html").matches(regex));
        assertTrue((origin + "/fixture-alt.html?lang=en").matches(regex));
        assertFalse((origin + "/other.html").matches(regex));
        assertFalse((origin + ".attacker.example/fixture-home.html").matches(regex));
        assertFalse(("https://attacker.example/?url=" + origin + "/fixture-home.html").matches(regex));
    }

    @Test
    @DisplayName("未声明检测入口的第三方脚本不增加运行站点或改变主体")
    void leavesNonParticipatingScriptsUnchanged() {
        String original = SCRIPT_CONTENT.replace("// @pixiv-presence-bootstrap", "");
        assertEquals(original, UserscriptPresenceInstaller.apply(original, "third-party",
                "http://localhost:6999/api/scripts/third-party.user.js"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:7000", "http://127.0.0.1:8123", "http://[::1]:8124",
            "https://example.com:8443", "https://EXAMPLE.com:443/downloads"})
    @DisplayName("真实导入脚本安装响应限定当前端口，两版页面都能只读响应实际版本")
    void importScriptRespondsOnInstalledPages(String base, @TempDir Path temp) throws Exception {
        Path classes = Path.of(System.getProperty("pixiv-batch-downloader-import.plugin.classes"));
        String source = Files.readString(classes.resolve("userscripts/pixiv-batch-downloader-import.user.js"));
        String id = "pixiv-batch-downloader-import";
        when(userscriptCatalog.scripts()).thenReturn(List.of(new UserscriptArtifact(id, id, "", "", source)));
        URI uri = URI.create(base);
        String installUrl = base + "/api/scripts/" + id + ".user.js";
        String installed = mockMvc.perform(get(URI.create(installUrl))
                        .contextPath(uri.getPath())
                        .with(request -> { request.setServerPort(uri.getPort()); return request; }))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String expectedUrl = installUrl.replace(":443/", "/");
        assertTrue(installed.contains("// @updateURL    " + expectedUrl));
        assertTrue(installed.contains("// @downloadURL  " + expectedUrl));
        Path script = temp.resolve("installed.user.js");
        Files.writeString(script, installed);
        Path output = temp.resolve("presence.log");
        Process process = new ProcessBuilder("node", "src/test/resources/userscript-presence-check.cjs",
                script.toString(), base, id).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "脚本检测回归未结束");
            assertEquals(0, process.exitValue(), Files.readString(output));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://attacker.example/page", "//attacker.example/page", "/../secret",
            "/page?query=1", "/page#fragment", "/%2e%2e/secret", "/bad\\path"})
    @DisplayName("检测页面声明拒绝跨源、非规范路径和查询片段")
    void rejectsUnsafePresencePages(String page) {
        String content = SCRIPT_CONTENT.replace("/fixture-home.html", page);
        assertThrows(IllegalArgumentException.class, () -> UserscriptPresenceInstaller.apply(
                content, "test-script", "https://example.com/api/scripts/test-script.user.js"));
    }

    @Test
    @DisplayName("只有引导标记但没有声明检测页面时保持原脚本")
    void markerWithoutDeclaredPageDoesNotAddHostSpecificPages() {
        String content = SCRIPT_CONTENT.replaceAll("(?m)^.*@pixiv-presence-page.*\\R", "");
        assertEquals(content, UserscriptPresenceInstaller.apply(content, "test-script",
                "https://example.com/api/scripts/test-script.user.js"));
    }

    @Test
    @DisplayName("检测地址规范化默认端口并保留后端上下文路径")
    void normalizesDefaultPortAndContextPath() {
        String installed = UserscriptPresenceInstaller.apply(SCRIPT_CONTENT, "test-script",
                "https://EXAMPLE.com:443/downloads/api/scripts/test-script.user.js");
        assertTrue(installed.contains("\"origin\":\"https://example.com\""));
        assertTrue(installed.contains("\"pages\":[\"/downloads/fixture-home.html\",\"/downloads/fixture-alt.html\"]"));
    }
}
