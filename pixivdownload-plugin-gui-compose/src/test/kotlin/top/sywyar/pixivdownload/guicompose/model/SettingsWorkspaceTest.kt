package top.sywyar.pixivdownload.guicompose.model

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.sywyar.pixivdownload.guicompose.*
import top.sywyar.pixivdownload.guicompose.settings.SettingsWorkspace
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.*
import top.sywyar.pixivdownload.plugin.api.gui.*
import top.sywyar.pixivdownload.plugin.api.web.WebRouteContribution
import java.io.File
import java.lang.reflect.Proxy
import java.text.MessageFormat
import java.util.Properties
import java.util.function.Function
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class SettingsWorkspaceTest {
    @Test
    @DisplayName("清空搜索保留输入焦点，重复定位同一设置仍有效")
    fun clearingSearchDoesNotReplayFieldFocus() = runComposeUiTest {
        val model = DirectoryTemplateSettingsTest.model(mutableMapOf(), false)
        var snapshot by mutableStateOf(model.snapshot())
        val subscription = model.subscribeSnapshots { snapshot = it }
        try {
            setContent { PixivDownloaderTheme("dark") {
                Box(Modifier.size(1050.dp, 650.dp)) {
                    SettingsWorkspace(workspace(snapshot), ::resolve, { model.dispatch(snapshot, it) })
                }
            } }
            onNodeWithTag("settings.category.download").performClick()
            onNodeWithTag("config.app.fixture.user.remove").performClick()
            val directory = onNodeWithContentDescription("fixture.directory")
            directory.assertIsFocused()
            val search = onNodeWithContentDescription(resolve(settingsKey("search")))
            search.performClick().performTextInput("no matching setting")
            search.performTextClearance()
            search.assertIsFocused()
            repeat(2) {
                search.performTextInput("fixture.directory")
                onNodeWithTag("config.app.fixture.directory.row.locate").performClick()
                directory.assertIsFocused()
                search.performClick().performTextInput("no matching setting")
                search.performKeyInput { pressKey(Key.Escape) }
                search.assertIsFocused()
                assertEquals("", search.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            }
            directory.assertTextEquals(DirectoryTemplateSettingsTest.DEFAULT)
            capture("search-cleared-focus")
        } finally { subscription.close(); model.close() }
    }

    @Test
    @DisplayName("搜索包含渲染后的默认目录标签、分组与未添加模式，并保持原字段名称可检索")
    fun searchesDirectoryLabelsAndUnselectedModes() {
        for (plugin in listOf(false, true)) runComposeUiTest {
            val model = DirectoryTemplateSettingsTest.model(mutableMapOf(), plugin)
            var snapshot by mutableStateOf(model.snapshot())
            val subscription = model.subscribeSnapshots { snapshot = it }
            val owner = if (plugin) "independent" else "app"
            try {
                setContent { PixivDownloaderTheme(if (plugin) "light" else "dark") {
                    Box(Modifier.size(if (plugin) 530.dp else 1050.dp, 650.dp).background(LocalExperiencePalette.current.surface)) {
                        SettingsWorkspace(workspace(snapshot), { token ->
                            if (token.key() == "gui.config.directory.default") "默认目录" else resolve(token)
                        }, { model.dispatch(snapshot, it) })
                    }
                } }
                val search = onNodeWithContentDescription(resolve(settingsKey("search")))
                search.performTextInput("默认目录")
                onNodeWithTag("config.$owner.fixture.directory.row.locate").assertIsDisplayed()
                capture("search-default-$owner")
                search.performTextReplacement("fixture.directory")
                onNodeWithTag("config.$owner.fixture.directory.row.locate").assertIsDisplayed()
                search.performTextReplacement(resolve(TextToken.key("gui.config.directory.illustration")))
                onNodeWithTag("config.$owner.fixture.directory.row.locate").assertIsDisplayed()
                search.performTextReplacement(resolve(TextToken.key("gui.config.directory.mode.series")))
                onNodeWithTag("config.$owner.fixture.series.row.locate").performClick()
                onNodeWithContentDescription("fixture.series").assertIsFocused()
            } finally { subscription.close(); model.close() }
        }
    }

    @Test
    @DisplayName("浅深色窄窗口中的保存警告换行且不遮挡设置正文")
    fun savedWarningInCompactWindow() {
        for (theme in listOf("light", "dark")) runComposeUiTest(
            effectContext = object : MotionDurationScale { override val scaleFactor = 0f },
        ) {
            val stored = mutableMapOf<String, String>()
            val model = createModel(stored)
            var snapshot by mutableStateOf(model.snapshot())
            val subscription = model.subscribeSnapshots { snapshot = it }
            try {
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                        PixivDownloaderTheme(theme) {
                            Box(Modifier.size(530.dp, 500.dp).background(LocalExperiencePalette.current.surface)) {
                                SettingsWorkspace(workspace(snapshot), { token ->
                                    if (token.fallback() == "gui.config.notice.saved-hot-failed")
                                        "Settings were saved, but the running service could not apply them. Restart the service to use the changes."
                                    else resolve(token)
                                }, { model.dispatch(snapshot, it) })
                            }
                        }
                    }
                }
                onNodeWithTag("settings.categories").performClick()
                onNodeWithText(resolve(workspace(snapshot).tabs().first { it.id() == "download" }.title())).performClick()
                onNodeWithContentDescription("sample.address").performScrollTo().performTextReplacement("changed")
                onNodeWithTag("config.save").performClick()
                waitUntil(timeoutMillis = 5000) { !model.busy() && workspace(model.snapshot()).changes().isEmpty() }
                assertEquals("changed", stored["sample.address"])
                val notice = onNodeWithTag("config.notice")
                notice.assertIsDisplayed().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
                val page = onNodeWithTag("settings.workspace").fetchSemanticsNode().boundsInRoot
                val content = onNodeWithTag("settings.content").fetchSemanticsNode().boundsInRoot
                assertTrue(content.height >= page.height * .4f, "page=$page content=$content")
                assertTrue(notice.fetchSemanticsNode().boundsInRoot.bottom <= page.bottom)
                capture("saved-warning-$theme")
            } finally {
                subscription.close()
                model.close()
            }
        }
    }
    @Test
    @DisplayName("窄矮设置保留正文高度，分类菜单、搜索和带草稿的保存操作均可达")
    fun compactHeightKeepsContentUsable() = runComposeUiTest(
        effectContext = object : MotionDurationScale { override val scaleFactor = 0f },
    ) {
        val model = createModel(mutableMapOf())
        var snapshot by mutableStateOf(model.snapshot())
        val subscription = model.subscribeSnapshots { snapshot = it }
        try {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                    PixivDownloaderTheme("light") {
                        Box(Modifier.size(530.dp, 480.dp).background(LocalExperiencePalette.current.surface)) {
                            SettingsWorkspace(workspace(snapshot), ::resolve, { model.dispatch(snapshot, it) })
                        }
                    }
                }
            }
            onNodeWithTag("settings.categories").assertIsDisplayed().performClick()
            onNodeWithText(resolve(workspace(snapshot).tabs().first { it.id() == "download" }.title())).performClick()
            onNodeWithContentDescription("download.root-folder").performScrollTo().performTextReplacement("D:/Changed")
            onNodeWithTag("config.save").assertIsDisplayed()
            val page = onNodeWithTag("settings.workspace").fetchSemanticsNode().boundsInRoot
            val content = onNodeWithTag("settings.content").fetchSemanticsNode().boundsInRoot
            val save = onNodeWithTag("config.save").fetchSemanticsNode().boundsInRoot
            assertTrue(content.height >= page.height * .4f, "page=$page content=$content")
            assertTrue(save.top >= page.top && save.bottom <= page.bottom, "page=$page save=$save")
            onNodeWithContentDescription("download.root-folder").performClick().performKeyInput {
                keyDown(Key.CtrlLeft)
                pressKey(Key.K)
                keyUp(Key.CtrlLeft)
            }
            onNodeWithContentDescription(resolve(settingsKey("search"))).assertIsFocused().performTextInput("port")
            onNodeWithTag("config.app.server.port.row.locate").performClick()
            onNodeWithContentDescription("server.port").performScrollTo().assertIsDisplayed()
            assertTrue(workspace(snapshot).changes().any { it.rowId() == "config.app.download.root-folder.row" })
        } finally {
            subscription.close()
            model.close()
        }
    }

    @Test
    @DisplayName("浅色设置在目标字段旁查询候选，下拉选择可连续切换并适应窄窗口")
    fun lightFieldSelection() = fieldSelection("light")

    @Test
    @DisplayName("深色设置在目标字段旁查询候选，下拉选择可连续切换并适应窄窗口")
    fun darkFieldSelection() = fieldSelection("dark")

    private fun fieldSelection(theme: String) = runComposeUiTest(
        effectContext = object : MotionDurationScale { override val scaleFactor = 0f },
    ) {
        fun fieldText(token: TextToken) = if (token.key() == "action.get") "Fetch available models" else resolve(token)
        val model = DesktopConfigurationActionTest.model(
            AtomicReference(listOf(DesktopConfigurationActionTest.source("demo.value", false))),
            DesktopConfigurationActionTest::response,
        )
        var snapshot by mutableStateOf(model.snapshot())
        var width by mutableStateOf(1150.dp)
        var height by mutableStateOf(820.dp)
        var fontScale by mutableStateOf(1f)
        val subscription = model.subscribeSnapshots { snapshot = it }
        try {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    PixivDownloaderTheme(theme) {
                        Box(Modifier.size(width, height).background(LocalExperiencePalette.current.surface)) {
                            SettingsWorkspace(
                                workspace(snapshot),
                                ::fieldText,
                                { model.dispatch(snapshot, it) },
                            )
                        }
                    }
                }
            }
            onNodeWithTag("settings.category.config.demo").performClick()
            val row = onNodeWithTag("config.demo.demo.value.row", useUnmergedTree = true)
            val input = onNodeWithTag("config.demo.demo.value.input", useUnmergedTree = true)
            val query = onNodeWithText("Fetch available models")
            query.assertIsDisplayed().assert(hasAnyAncestor(hasTestTag("config.demo.demo.value.row")))
            val inputBounds = input.fetchSemanticsNode().boundsInRoot
            val queryBounds = query.fetchSemanticsNode().boundsInRoot
            assertTrue(queryBounds.left >= inputBounds.right, "input=$inputBounds query=$queryBounds")
            assertTrue(queryBounds.center.y in inputBounds.top..inputBounds.bottom)
            query.performClick()
            waitUntil(timeoutMillis = 5000) { !model.busy() }
            val editor = onNodeWithContentDescription("demo.value")
            editor.assertTextEquals("initial")
            val choiceMatcher = hasContentDescription("Fetch available models") and
                hasAnyAncestor(hasTestTag("config.demo.demo.value.row"))
            waitUntilExactlyOneExists(choiceMatcher, timeoutMillis = 5000)
            val choice = onNode(choiceMatcher)
            choice.assertIsDisplayed().performClick()
            onNodeWithText("test/2+测试").performClick()
            onNodeWithContentDescription("demo.value").assertTextEquals("test/2+测试")
            capture("field-selection-$theme-wide")
            runOnIdle { width = 360.dp }
            row.assertIsDisplayed()
            query.assertIsDisplayed()
            assertTrue(query.fetchSemanticsNode().boundsInRoot.top >= input.fetchSemanticsNode().boundsInRoot.bottom)
            choice.assertIsDisplayed().performClick()
            onNodeWithText("test/3+测试").performClick()
            onNodeWithContentDescription("demo.value").assertTextEquals("test/3+测试")
            capture("field-selection-$theme-narrow")
            onNodeWithContentDescription("demo.value").performTextReplacement("custom")
            choice.assertIsDisplayed()
            editor.performTextClearance()
            choice.performClick()
            onNodeWithText("test/1+测试").performClick()
            editor.assertTextEquals("test/1+测试").assertIsFocused()
            editor.performKeyInput { pressKey(Key.DirectionDown) }
            onNodeWithText("test/4+测试").assertIsDisplayed()
            onNodeWithText("test/4+测试").performKeyInput { pressKey(Key.DirectionDown) }
            onNodeWithText("test/2+测试").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            editor.assertTextEquals("test/2+测试").assertIsFocused()
            editor.performKeyInput { pressKey(Key.DirectionDown) }
            onNodeWithText("test/4+测试").performKeyInput { pressKey(Key.Escape) }
            onNodeWithText("test/4+测试").assertDoesNotExist()
            editor.assertIsFocused().assertTextEquals("test/2+测试")
            runOnIdle { height = 500.dp; fontScale = 1.3f }
            choice.performScrollTo().assertIsDisplayed().performClick()
            onNodeWithText("test/4+测试").performClick()
            editor.assertTextEquals("test/4+测试")
            capture("field-selection-$theme-large-text")
        } finally { subscription.close(); model.close() }
    }

    @Test
    @DisplayName("浅色设置密码框可辨认，清除时重置输入，保存时才更新凭据")
    fun lightCredentialInput() = credentialInput("light")

    @Test
    @DisplayName("深色设置密码框可辨认，清除时重置输入，保存时才更新凭据")
    fun darkCredentialInput() = credentialInput("dark")

    private fun credentialInput(theme: String) = runComposeUiTest {
        val field = GuiConfigFieldContribution(
            "sample.secret",
            "sample",
            "sample.secret.label",
            "",
            GuiConfigFieldType.PASSWORD,
            "",
            1,
            true,
            GuiConfigEffect.HOT_RELOAD,
        )
        val action = GuiConfigActionContribution(
            "probe",
            "sample.probe",
            "sample-probe",
            1,
            listOf(GuiConfigActionPayloadField("secret", field.key())),
        )
        val section = GuiConfigSectionContribution(
            "sample.connection",
            "sample",
            "",
            "",
            "sample",
            GuiConfigSectionLayout.FIELD_LIST,
            1,
            listOf(GuiConfigFieldLayoutContribution(field.key(), "", "", 1)),
            listOf(action),
            emptyList(),
        )
        val source = DesktopUiPluginSnapshot(
            "sample",
            false,
            "sample",
            1,
            false,
            "sample",
            "sample.title",
            emptyList(),
            listOf(GuiConfigContribution(
                listOf(GuiConfigGroupContribution("sample", "sample.title", "sample", 1, true)),
                listOf(field),
                listOf(section),
            )),
            emptyList(),
            listOf(WebRouteContribution.gui("/api/gui/sample-probe")),
            emptyList(),
        )
        val config = Proxy.newProxyInstance(
            DesktopUiHost.ConfigFile::class.java.classLoader,
            arrayOf(DesktopUiHost.ConfigFile::class.java),
        ) { _, method, _ ->
            check(method.name == "readAll") { "Unexpected config write" }
            emptyMap<String, String>()
        } as DesktopUiHost.ConfigFile
        val request = AtomicReference<Map<*, *>>()
        val cleared = AtomicReference<Map<*, *>>()
        val model = DesktopConfigurationControllerTest.model(
            mutableMapOf(),
            mapOf(
                "pluginConfig" to Function { config },
                "readCredentials" to Function {
                    if (cleared.get() == null) mapOf("sample.secret" to "fixture-saved") else emptyMap<String, String>()
                },
                "snapshotCredentials" to Function { DesktopUiHost.CredentialSnapshot(false, null) },
                "updateCredentials" to Function { args ->
                    cleared.set(args[1] as Map<*, *>)
                    null
                },
                "guiPostJson" to Function { args ->
                    request.set(args[1] as Map<*, *>)
                    DesktopUiHost.GuiResponse.unreachable()
                },
            ),
        ) { listOf(source) }
        var snapshot by mutableStateOf(model.snapshot())
        val subscription = model.subscribeSnapshots { snapshot = it }
        try {
            setContent {
                PixivDownloaderTheme(theme) {
                    Box(Modifier.size(1150.dp, 820.dp).background(LocalExperiencePalette.current.surface)) {
                        SettingsWorkspace(
                            workspace(snapshot),
                            ::resolve,
                            { model.dispatch(snapshot, it) },
                        )
                    }
                }
            }
            onNodeWithTag("settings.category.config.sample").performClick()
            val input = onNodeWithTag("config.sample.sample.secret.input", useUnmergedTree = true)
            input.assertIsDisplayed().assertIsEnabled()
            val image = input.captureToImage().toAwtImage()
            val edge = java.awt.Color(image.getRGB(0, image.height / 2))
            val center = java.awt.Color(image.getRGB(image.width / 2, image.height / 2))
            assertTrue(kotlin.math.abs(edge.red - center.red) > 12, "Empty credential input needs a visible boundary")
            capture("credential-$theme")
            val editor = onNodeWithContentDescription("sample.secret")
            editor.performTextInput("test-draft-secret")
            editor.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            assertFalse(workspace(model.snapshot()).toString().contains("test-draft-secret"))
            onNodeWithTag("settings.category.interface").performClick()
            onNodeWithTag("settings.category.config.sample").performClick()
            onNodeWithText("sample.probe").performClick()
            waitUntil(timeoutMillis = 5000) { request.get() != null && !model.busy() }
            assertEquals("test-draft-secret", request.get()["secret"])
            onNodeWithText(resolve(TextToken.key("desktop.ui.config.clear-secret"))).performClick()
            editor.assertTextEquals("")
            assertNull(cleared.get())
            onNodeWithText(resolve(TextToken.key("gui.credential.status.clear-pending"))).assertIsDisplayed()
            onNodeWithTag("config.save").performClick()
            waitUntil(timeoutMillis = 5000) { cleared.get() != null && !model.busy() }
            assertEquals(mapOf("sample.secret" to ""), cleared.get())
        } finally { subscription.close(); model.close() }
    }

    @Test
    @DisplayName("设置搜索支持标题和说明命中，显示匹配上下文并定位字段")
    fun searchExplainsSecondaryMatchesAndLocatesFields() = runComposeUiTest {
        val model = createModel(mutableMapOf())
        var snapshot by mutableStateOf(model.snapshot())
        val subscription = model.subscribeSnapshots { snapshot = it }
        try {
            setContent { PixivDownloaderTheme("light") {
                Box(Modifier.size(1150.dp, 820.dp).background(LocalExperiencePalette.current.surface)) {
                    SettingsWorkspace(workspace(snapshot), ::resolve, { model.dispatch(snapshot, it) })
                }
            } }
            onNodeWithContentDescription(resolve(settingsKey("search"))).performTextInput("port")
            val titleResult = onNodeWithTag("config.app.server.port.row.locate")
            titleResult.assertIsDisplayed()
            titleResult.performClick()
            onNodeWithTag("config.app.server.port.row").assertIsDisplayed()
            onNodeWithContentDescription(resolve(settingsKey("search"))).performTextInput("service")
            onNodeWithText("Service address").assertIsDisplayed()
            capture("search-help")
            onNodeWithTag("config.app.sample.address.row.locate").performClick()
            onNodeWithTag("config.app.sample.address.row").assertIsDisplayed()
        } finally { subscription.close(); model.close() }
    }

    @Test
    @DisplayName("路径和文本设置紧凑对齐，窄窗口换行后仍可编辑和浏览文件")
    fun compactSettingsRows() = runComposeUiTest {
        val model = createModel(mutableMapOf())
        var snapshot by mutableStateOf(model.snapshot())
        var width by mutableStateOf(1150.dp)
        val subscription = model.subscribeSnapshots { snapshot = it }
        try {
            setContent { PixivDownloaderTheme("light") {
                Box(Modifier.size(width, 820.dp).background(LocalExperiencePalette.current.surface)) {
                    SettingsWorkspace(workspace(snapshot), ::resolve, { model.dispatch(snapshot, it) })
                }
            } }
            onNodeWithTag("settings.category.download").performClick()
            onAllNodesWithText(resolve(TextToken.key("gui.config.group.download"))).assertCountEquals(2)
            capture("downloads-wide")
            for (key in listOf("download.root-folder", "sample.executable", "sample.address")) {
                val label = onNodeWithTag("config.app.$key.row.label").fetchSemanticsNode().boundsInRoot
                val input = onNodeWithContentDescription(key).fetchSemanticsNode().boundsInRoot
                assertTrue(input.left > label.right, "$key should share a row with its label")
                assertTrue(kotlin.math.abs(input.center.y - label.center.y) < 8, "$key should align vertically")
            }
            val browse = messages.getProperty("gui.compose.browse")
            onAllNodesWithText(browse).assertCountEquals(2)
            for (index in 0..1) {
                onAllNodesWithText(browse)[index].assertIsDisplayed()
                assertTrue(onAllNodesWithText(browse)[index].fetchSemanticsNode().boundsInRoot.width > 24)
            }
            runOnIdle { width = 530.dp }
            onNodeWithContentDescription("download.root-folder").performScrollTo()
            capture("downloads-narrow")
            val label = onNodeWithTag("config.app.download.root-folder.row.label").fetchSemanticsNode().boundsInRoot
            val input = onNodeWithContentDescription("download.root-folder").fetchSemanticsNode().boundsInRoot
            assertTrue(input.top >= label.bottom)
            assertTrue(input.top - label.bottom < 24, "Stacked fields should keep their label nearby")
            onNodeWithContentDescription("download.root-folder").performTextReplacement("D:/New folder")
            onNodeWithTag("config.save").assertIsDisplayed()
        } finally { subscription.close(); model.close() }
    }

    @Test
    @DisplayName("真实设置模型支持主题预览、跨分类草稿、搜索定位和统一保存")
    fun settingsFlow() = runComposeUiTest {
        val stored = mutableMapOf<String, String>()
        val model = createModel(stored)
        var snapshot by mutableStateOf(model.snapshot())
        val subscription = model.subscribeSnapshots { snapshot = it }
        try {
            setContent { PixivDownloaderTheme(model.themePreference()) {
                Box(Modifier.size(1150.dp, 820.dp).background(LocalExperiencePalette.current.surface)) {
                    SettingsWorkspace(workspace(snapshot), ::resolve, { model.dispatch(snapshot, it) })
                }
            } }
            onNodeWithTag("settings.savebar").assertDoesNotExist()
            capture("appearance")
            onNodeWithTag("settings.theme.dark").performClick()
            onNodeWithTag("settings.savebar").assertExists()
            onNodeWithTag("settings.category.interface.changes", useUnmergedTree = true).assertExists()
            assertEquals("dark", model.themePreference())
            assertNotEquals("dark", stored["app.theme"])
            onNodeWithTag("settings.category.download").performClick()
            onNodeWithContentDescription("download.root-folder").performTextReplacement("D:/Artwork")
            onNodeWithTag("settings.category.interface").performClick()
            onNodeWithTag("settings.theme.dark").assertIsSelected()
            onNodeWithTag("settings.theme.dark").performKeyInput {
                keyDown(Key.CtrlLeft)
                pressKey(Key.K)
                keyUp(Key.CtrlLeft)
            }
            onNodeWithContentDescription(resolve(settingsKey("search"))).assertIsFocused().performTextInput("port")
            onNodeWithTag("config.app.server.port.row.locate").performClick()
            onNodeWithTag("config.app.server.port.row").assertIsDisplayed()
            onNodeWithContentDescription("server.port").performTextReplacement("70000")
            onNodeWithTag("config.save").performClick()
            waitUntil(timeoutMillis = 5000) { !model.busy() && workspace(model.snapshot()).invalidRow().isNotEmpty() }
            assertNotEquals("70000", stored["server.port"])
            onNodeWithTag("config.app.server.port.row").assertIsDisplayed()
            capture("network-error")
            onNodeWithContentDescription("server.port").performTextReplacement("18080")
            onNodeWithTag("settings.review").performClick()
            onNodeWithTag("settings.review.dialog").assertExists()
            onNodeWithText("D:/Downloads → D:/Artwork").assertExists()
            onNodeWithContentDescription(resolve(settingsKey("close"))).performClick()
            onNodeWithTag("config.save").performClick()
            waitUntil(timeoutMillis = 5000) { !model.busy() && workspace(model.snapshot()).changes().isEmpty() }
            assertEquals("18080", stored["server.port"])
            assertEquals("D:/Artwork", stored["download.root-folder"])
            assertEquals("dark", stored["app.theme"])
        } finally { subscription.close(); model.close() }
    }

    @Test
    @DisplayName("窄窗口和减少动态效果下字段提示可悬停、键盘关闭且保存入口可达")
    fun narrowHints() = runComposeUiTest(effectContext = object : MotionDurationScale { override val scaleFactor = 0f }) {
        val model = createModel(mutableMapOf())
        var snapshot by mutableStateOf(model.snapshot())
        val subscription = model.subscribeSnapshots { snapshot = it }
        try {
            setContent { PixivDownloaderTheme("light") {
                Box(Modifier.size(530.dp, 700.dp).background(LocalExperiencePalette.current.surface)) {
                    SettingsWorkspace(workspace(snapshot), ::resolve, { model.dispatch(snapshot, it) })
                }
            } }
            val label = onNodeWithTag("interface.language.row.label")
            onNodeWithTag("interface.language.row.label.hint").assertDoesNotExist()
            label.performMouseInput { moveTo(center) }
            waitUntil(timeoutMillis = 2000) { onAllNodesWithTag("interface.language.row.label.hint").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("interface.language.row.label.hint").assertIsDisplayed()
            label.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
            label.performKeyInput { pressKey(Key.Escape) }
            onNodeWithTag("interface.language.row.label.hint").assertDoesNotExist()
            onNodeWithTag("settings.theme.dark").performScrollTo().performClick()
            onNodeWithTag("config.save").assertIsDisplayed()
            capture("narrow")
        } finally { subscription.close(); model.close() }
    }

    @Test
    @DisplayName("目录覆盖在完整设置页支持增删、模式选择、保存及浅深色窄窗口")
    fun directoryTemplateList() {
        for (theme in listOf("light", "dark")) runComposeUiTest(
            effectContext = object : MotionDurationScale { override val scaleFactor = 0f },
        ) {
            val stored = mutableMapOf<String, String>()
            val opened = java.util.concurrent.atomic.AtomicReference<java.net.URI>()
            val model = DirectoryTemplateSettingsTest.model(stored, false, opened::set)
            var snapshot by mutableStateOf(model.snapshot())
            var narrow by mutableStateOf(false)
            val subscription = model.subscribeSnapshots { snapshot = it }
            try {
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f, if (narrow) 1.3f else 1f)) {
                        PixivDownloaderTheme(theme) {
                            Box(Modifier.size(if (narrow) 530.dp else 1050.dp, 650.dp)
                                .background(LocalExperiencePalette.current.surface)) {
                                SettingsWorkspace(workspace(snapshot), ::resolve, { model.dispatch(snapshot, it) })
                            }
                        }
                    }
                }
                onNodeWithText(resolve(TextToken.key("gui.config.group.download"))).performClick()
                onNodeWithTag("config.app.fixture.user.input").assertIsDisplayed()
                onNodeWithTag("config.app.fixture.series.input").assertDoesNotExist()
                capture("directories-$theme-wide")
                val helpToggle = onNodeWithTag("config.section.fixture-directories.help.toggle")
                onNodeWithTag("config.section.fixture-directories.help").assertDoesNotExist()
                helpToggle.performClick()
                onNodeWithTag("config.section.fixture-directories.help").assertIsDisplayed()
                onNodeWithText(resolve(TextToken.key("gui.config.directory.guide"))).performScrollTo().performClick()
                waitUntil(timeoutMillis = 5000) { opened.get() != null && !model.busy() }
                assertEquals("https://example.test/templates", opened.get().toString())
                assertTrue(stored.isEmpty())
                capture("directories-$theme-help")
                onNodeWithText(resolve(TextToken.key("gui.config.directory.guide")))
                    .performKeyInput { pressKey(Key.Escape) }
                onNodeWithTag("config.section.fixture-directories.help").assertDoesNotExist()
                helpToggle.assertIsFocused()
                onNodeWithTag("config.section.fixture-directories.add").performClick()
                onNodeWithContentDescription("fixture.series").assertIsFocused()
                onNodeWithContentDescription("fixture.series").performScrollTo().performTextReplacement("pictures/{series_id}/{artwork_id}")
                assertTrue(stored.isEmpty())
                helpToggle.performScrollTo().performClick()
                onNodeWithTag("config.section.fixture-directories.help").assertIsDisplayed()
                helpToggle.performClick()
                onNodeWithContentDescription("fixture.series").performScrollTo()
                    .assertTextEquals("pictures/{series_id}/{artwork_id}")
                onNodeWithTag("config.app.fixture.series.mode").performClick()
                onAllNodesWithText(resolve(TextToken.key("gui.config.directory.mode.series"))).onLast().performClick()
                onNodeWithTag("config.save").performClick()
                waitUntil(timeoutMillis = 5000) { !model.busy() && stored.containsKey("fixture.series") }
                assertEquals("pictures/{series_id}/{artwork_id}", stored["fixture.series"])
                model.dispatch(model.snapshot(), Event(EventType.ACTIVATE, "config.restart.later", Value.empty()))
                runOnIdle { narrow = true }
                helpToggle.performScrollTo().performClick()
                helpToggle.assertIsDisplayed()
                capture("directories-$theme-narrow-help")
                helpToggle.performKeyInput { pressKey(Key.Escape) }
                onNodeWithTag("config.app.fixture.series.input").performScrollTo().assertIsDisplayed()
                onNodeWithTag("config.app.fixture.series.remove").assertIsDisplayed()
                capture("directories-$theme-narrow")
                onNodeWithTag("config.app.fixture.series.remove").performClick()
                onNodeWithTag("config.app.fixture.series.input").assertDoesNotExist()
                assertEquals("pictures/{series_id}/{artwork_id}", stored["fixture.series"])
                onNodeWithTag("config.save").performClick()
                waitUntil(timeoutMillis = 5000) { !model.busy() && stored["fixture.series"] == "" }
                assertEquals("", stored["fixture.series"])
            } finally {
                subscription.close()
                model.close()
            }
        }
    }

    @Test
    @DisplayName("存储页切换保留地域草稿并通过设置页保存")
    fun savesRegionAcrossTopLevelSettings() = runComposeUiTest {
        val stored = mutableMapOf<String, String>()
        val model = createModel(stored, includeStorage = true)
        var snapshot by mutableStateOf(model.snapshot())
        val subscription = model.subscribeSnapshots { snapshot = it }
        try {
            setContent { PixivDownloaderTheme("light") {
                Box(Modifier.size(1000.dp, 700.dp)) {
                    SettingsWorkspace(workspace(snapshot), ::resolve, { model.dispatch(snapshot, it) })
                }
            } }
            assertEquals(listOf("interface", GuiConfigGroups.WORK_STORAGE, "download"),
                workspace(snapshot).tabs().take(3).map { it.id() })
            val download = onNodeWithTag("settings.category.download")
            val region = onNodeWithContentDescription("fixture.region")
            download.performClick()
            onNodeWithContentDescription("download.root-folder").assertExists()
            region.assertDoesNotExist()
            onNodeWithTag("settings.category.work-storage").performClick()
            onNodeWithContentDescription("download.root-folder").assertDoesNotExist()
            val selector = onNodeWithTag("config.app.download.storage-location.input")
            region.assertDoesNotExist()
            assertFalse(workspace(snapshot).locations().any { it.rowId().contains("fixture.region") })
            selector.performClick()
            onNodeWithText("cloud://fixture").performClick()
            region.performScrollTo().performTextReplacement("eu-west-2")
            selector.performClick()
            onNodeWithText("file:/").performClick()
            region.assertDoesNotExist()
            assertFalse(workspace(snapshot).locations().any { it.rowId().contains("fixture.region") })
            selector.performClick()
            onNodeWithText("cloud://fixture").performClick()
            region.assertTextEquals("eu-west-2")
            download.performClick()
            region.assertDoesNotExist()
            onNodeWithContentDescription(resolve(settingsKey("search"))).performTextInput("fixture.region")
            onNodeWithTag("config.fixture.fixture.region.row.locate").performClick()
            region.assertIsFocused().assertTextEquals("eu-west-2")
            onNodeWithTag("config.save").performClick()
            waitUntil(timeoutMillis = 5000) { !model.busy() && stored["fixture.region"] == "eu-west-2" }
        } finally { subscription.close(); model.close() }
    }

    @Test
    @DisplayName("只有本地目标时隐藏存储页及其搜索结果")
    fun hidesLocalOnlyStorage() {
        val model = createModel(mutableMapOf(), includeStorage = true, storageChoices = listOf("file:/"))
        try {
            val settings = workspace(model.snapshot())
            assertFalse(settings.tabs().any { it.id() == GuiConfigGroups.WORK_STORAGE })
            assertFalse(settings.locations().any { it.rowId().contains("storage-location") || it.rowId().contains("fixture.region") })
            assertTrue(settings.tabs().any { it.id() == "download" })
        } finally { model.close() }
    }

    @Test
    @DisplayName("只有对象存储时仍可编辑地域，子项禁用时隐藏页面和搜索结果")
    fun singleCloudChoiceFollowsEditableChildren() {
        val model = createModel(mutableMapOf(), includeStorage = true, storageChoices = listOf("cloud://fixture"))
        try {
            fun setAllowed(allowed: Boolean) = model.dispatch(model.snapshot(),
                Event(EventType.CHANGE, "config.fixture.fixture.allow-region.input", Value.bool(allowed)))
            fun assertStorageVisible(visible: Boolean) {
                val settings = workspace(model.snapshot())
                assertEquals(visible, settings.tabs().any { it.id() == GuiConfigGroups.WORK_STORAGE })
                assertEquals(visible, settings.locations().any { it.rowId().contains("fixture.region") })
            }

            assertStorageVisible(true)
            setAllowed(false)
            assertStorageVisible(false)
            setAllowed(true)
            assertStorageVisible(true)
        } finally { model.close() }
    }

    private fun createModel(stored: MutableMap<String, String>, includeStorage: Boolean = false,
                            storageChoices: List<String> = listOf("file:/", "cloud://fixture")): ComposeDesktopUiModel {
        val fields = listOf(
            GuiConfigFieldContribution("download.root-folder", GuiConfigGroups.DOWNLOAD, "Download folder", "Folder for new downloads",
                GuiConfigFieldType.PATH_DIR, "D:/Downloads", 1, false, GuiConfigEffect.HOT_RELOAD),
            GuiConfigFieldContribution("sample.executable", GuiConfigGroups.DOWNLOAD, "Executable", "Optional executable path",
                GuiConfigFieldType.PATH_FILE, "", 2, false, GuiConfigEffect.HOT_RELOAD),
            GuiConfigFieldContribution("sample.address", GuiConfigGroups.DOWNLOAD, "Address", "Service address",
                GuiConfigFieldType.STRING, "localhost", 3, false, GuiConfigEffect.HOT_RELOAD),
            GuiConfigFieldContribution("sample.parallel", GuiConfigGroups.DOWNLOAD, "Parallel downloads", "Maximum parallel downloads",
                GuiConfigFieldType.INT, "4", 4, false, GuiConfigEffect.HOT_RELOAD),
            GuiConfigFieldContribution("sample.flat", GuiConfigGroups.DOWNLOAD, "Flat folders", "Keep downloads in one folder",
                GuiConfigFieldType.BOOL, "false", 5, false, GuiConfigEffect.HOT_RELOAD),
            GuiConfigFieldContribution("server.port", GuiConfigGroups.SERVER, "Server port", "Port used by the local download service",
                GuiConfigFieldType.PORT, "8080", 1, false, GuiConfigEffect.BACKEND_RESTART),
        ) + if (includeStorage) listOf(GuiConfigFieldContribution(
            DesktopUiHost.WORK_STORAGE_SELECTOR, GuiConfigGroups.WORK_STORAGE, "Destination", "", null,
            GuiConfigFieldType.ENUM, storageChoices.first(), 0, false, GuiConfigEffect.HOT_RELOAD,
            storageChoices, emptyList(), emptyList(), null, null)) else emptyList()
        val allowRegion = GuiConfigFieldContribution("fixture.allow-region", GuiConfigGroups.DOWNLOAD, "Allow region changes",
            GuiConfigFieldType.BOOL, "true", 1)
        val region = GuiConfigFieldContribution("fixture.region", GuiConfigGroups.WORK_STORAGE, "Bucket region", "", null,
            GuiConfigFieldType.STRING, "us-east-1", 1, false, GuiConfigEffect.HOT_RELOAD,
            emptyList(), listOf(GuiConfigCondition.isTrue(allowRegion.key())), emptyList(), null, null)
        val section = GuiConfigSectionContribution("cloud-settings", GuiConfigGroups.WORK_STORAGE, "Cloud options", "", null,
            GuiConfigSectionLayout.FIELD_LIST, 1, listOf(GuiConfigFieldLayoutContribution(region.key(), 1)), emptyList(), emptyList())
        val providers = if (includeStorage) listOf(DesktopUiPluginSnapshot("fixture", false, "fixture", 1, false,
            "fixture", "Fixture cloud", emptyList(), listOf(GuiConfigContribution(emptyList(), listOf(region, allowRegion), listOf(section))),
            emptyList(), emptyList(), emptyList())) else emptyList()
        return DesktopConfigurationControllerTest.model(stored, mapOf(
            "coreConfigFields" to Function { fields },
            "coreConfigGroups" to Function { listOf(
                GuiConfigGroupContribution(GuiConfigGroups.DOWNLOAD, "gui.config.group.download", null, 1, true),
                GuiConfigGroupContribution(GuiConfigGroups.SERVER, "Local service", null, 2, true),
                GuiConfigGroupContribution(GuiConfigGroups.WORK_STORAGE, "gui.config.group.work-storage", null, 3, true),
            ) },
            "validateCoreConfigValue" to Function { null },
            "snapshotCredentials" to Function { DesktopUiHost.CredentialSnapshot(false, byteArrayOf()) },
            "workStorageProvider" to Function { args -> java.util.Optional.ofNullable(java.net.URI.create(args[0] as String).host) },
            "guiPostJson" to Function { DesktopUiHost.GuiResponse.unreachable() },
        )) { providers }
    }

    private fun workspace(snapshot: DesktopUiSnapshot) = top.sywyar.pixivdownload.guicompose.settings.descendants(
        snapshot.document().pages().first { it.id() == "settings" }.content()).filterIsInstance<DesktopUiNode.SettingsWorkspace>().first()

    private fun ComposeUiTest.capture(name: String) {
        val image = onNodeWithTag("settings.workspace").captureToImage().toAwtImage()
        val file = File("build/reports/settings-workspace/$name.png")
        file.parentFile.mkdirs()
        ImageIO.write(image, "png", file)
    }

    private fun settingsKey(key: String) = TextToken(GuiComposePlugin.ID, "gui.compose.settings.$key", "", emptyList())
    private val messages = Properties().apply {
        SettingsWorkspaceTest::class.java.getResourceAsStream("/i18n/web/gui-compose_en.properties")!!.reader(Charsets.UTF_8).use(::load)
    }
    private val app = Properties().apply {
        File("../pixivdownload-app/src/main/resources/i18n/messages_en.properties").reader(Charsets.UTF_8).use(::load)
    }
    private fun resolve(token: TextToken): String = MessageFormat.format(
        messages.getProperty(token.key(), app.getProperty(token.key(), token.fallback().ifBlank { token.key() })), *token.arguments().toTypedArray(),
    )
}
