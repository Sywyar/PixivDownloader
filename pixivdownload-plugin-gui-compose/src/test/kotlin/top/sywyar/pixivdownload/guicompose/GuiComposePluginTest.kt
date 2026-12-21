package top.sywyar.pixivdownload.guicompose

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import cn.longzhengyi.windowsdecoration.BorderlessTitleBarScaffold
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.jetbrains.skia.Image
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiContext
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiHost
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiIcon
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiTone
import top.sywyar.pixivdownload.guicompose.model.DesktopUiSnapshot
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiDocument
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode
import java.awt.Dimension
import java.awt.Frame
import java.awt.Insets
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.WindowStateListener
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.Locale
import java.util.Optional
import java.util.ResourceBundle
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@DisplayName("Compose Multiplatform GUI 插件")
class GuiComposePluginTest {
    @Test
    @DisplayName("作为默认提供者完整拥有 Compose 桌面界面")
    fun exposesDefaultComposeProvider() {
        val plugin = GuiComposePlugin()

        assertEquals("gui-compose", plugin.id())
        assertTrue(plugin.defaultProvider())
        assertEquals("Compose Multiplatform GUI",
            ResourceBundle.getBundle("i18n.web.gui-compose", Locale.US).getString("plugin.name"))
    }

    @Test
    @DisplayName("订阅即时重放渲染器尚未显示的新快照并在 dispose 后停止观察")
    fun replaysNewerSnapshotUntilDisposed() {
        val source = SnapshotSource(snapshot(2))
        val observed = mutableListOf<Long>()
        val subscription = DesktopSnapshotObserver(snapshot(1), source::subscribe) {
            observed += it.revision()
        }

        assertEquals(listOf(2L), observed)
        source.publish(snapshot(2))
        source.publish(snapshot(1))
        assertEquals(listOf(2L), observed)

        source.publish(snapshot(3))
        assertEquals(listOf(2L, 3L), observed)
        subscription.close()
        source.publish(snapshot(4))
        assertEquals(listOf(2L, 3L), observed)
    }

    @Test
    @DisplayName("并发发布后观察器不会永久停留在旧 revision")
    fun observesLatestRevisionAfterConcurrentPublishing() {
        val source = SnapshotSource(snapshot(1))
        val observed = mutableListOf<Long>()
        DesktopSnapshotObserver(source.current, source::subscribe) {
            observed += it.revision()
        }.use { subscription ->
            val executor = Executors.newFixedThreadPool(4)
            (2L..100L).forEach { revision ->
                executor.submit { source.publish(snapshot(revision)) }
            }
            executor.shutdown()

            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertEquals(100L, observed.last())
        }
    }

    @Test
    @DisplayName("私有页面节点树覆盖每一种 Compose 渲染分派")
    fun validatesEveryPrivateNodeKind() {
        assertEquals(DesktopUiNode.Kind.entries.toSet(), DesktopUiNode.validateTree(completeTree()))
    }

    @Test
    @DisplayName("当前平台 Skiko 原生库可以真实初始化并解码图像")
    fun initializesCurrentPlatformNativeRuntime() {
        Image.makeFromEncoded(Base64.getDecoder().decode(PIXEL_GIF)).use { image ->
            assertEquals(1, image.width)
            assertEquals(1, image.height)
        }
    }

    @Test
    @DisplayName("长原始文本留在 Compose 内且不进入宿主文本契约")
    fun keepsLongRawTextInsideComposeProvider() {
        val host = Proxy.newProxyInstance(
            DesktopUiHost::class.java.classLoader,
            arrayOf(DesktopUiHost::class.java),
        ) { _, method, _ -> error("unexpected host call: ${method.name}") } as DesktopUiHost
        val context = DesktopUiContext(
            false, 6999, ".", Path.of("config.yaml"), host, emptyList(), { emptyList() },
            { error("raw text must not reach the host resolver") }, { "system" },
        )
        val licenseText = "license text\n".repeat(2_000)

        assertEquals(licenseText, ComposeMessages(context).resolve(raw(licenseText)))
    }

    @Test
    @DisplayName("现代托盘菜单以图标为锚点并保持在可用屏幕内")
    fun anchorsTrayPopupInsideUsableScreen() {
        val anchor = Point(1209, 795)
        val popup = Dimension(260, 262)
        val origin = trayPopupOrigin(anchor, popup, Rectangle(0, 0, 1600, 1000), Insets(0, 0, 0, 0))

        assertEquals(Point(949, 533), origin)
        assertEquals(anchor, Point(origin.x + popup.width, origin.y + popup.height))
        assertEquals(
            Point(1650, 880),
            trayPopupOrigin(
                Point(1910, 1070),
                Dimension(260, 160),
                Rectangle(0, 0, 1920, 1080),
                Insets(0, 0, 40, 0),
            ),
        )
    }

    @Test
    @DisplayName("自启动仅在托盘实际安装成功后隐藏主窗口")
    fun derivesStartupVisibilityFromInstalledTray() {
        assertFalse(windowVisibleForTrayState(true, true))
        assertTrue(windowVisibleForTrayState(true, false))
        assertTrue(windowVisibleForTrayState(false, true))
    }

    @Test
    @DisplayName("恢复普通窗口尺寸并单独保留最大化状态")
    fun restoresWindowSizeAndMaximizedState() {
        assertEquals(DpSize(1120.dp, 760.dp), restoredWindowSize(null))
        assertEquals(
            DpSize(1280.dp, 800.dp),
            restoredWindowSize(DesktopUiHost.WindowStateSnapshot(1280, 800, true)),
        )
        assertEquals(
            DesktopUiHost.WindowStateSnapshot(1280, 800, true),
            persistedWindowState(DpSize(1280.dp, 800.dp), true),
        )
    }

    @Test
    @DisplayName("多选值按文档顺序完整投射")
    fun projectsMultipleSelectionsInDocumentOrder() {
        val items = listOf(
            DesktopUiNode.TreeItem("root", raw("Root"), listOf(
                DesktopUiNode.TreeItem("child", raw("Child"), emptyList()),
            )),
            DesktopUiNode.TreeItem("last", raw("Last"), emptyList()),
        )

        assertEquals(
            listOf("root", "child", "last"),
            ComposeDesktopUiNodeRenderer.treeItemIds(items),
        )
        assertEquals(listOf("root"), ComposeDesktopUiNodeRenderer.treeBranchIds(items))
        assertEquals(
            listOf("root", "last"),
            ComposeDesktopUiNodeRenderer.selectedIdsInDocumentOrder(
                ComposeDesktopUiNodeRenderer.treeItemIds(items),
                listOf("last", "root"),
            ),
        )
    }

    @Test
    @DisplayName("分栏拖动比例保持在可用范围并处理零尺寸")
    fun boundsResizableSplitWeight() {
        assertEquals(.7f, ComposeDesktopUiNodeRenderer.resizedSplitWeight(.5f, 20f, 100), .0001f)
        assertEquals(.9f, ComposeDesktopUiNodeRenderer.resizedSplitWeight(.8f, 50f, 100), .0001f)
        assertEquals(.1f, ComposeDesktopUiNodeRenderer.resizedSplitWeight(.2f, -50f, 100), .0001f)
        assertEquals(.5f, ComposeDesktopUiNodeRenderer.resizedSplitWeight(.5f, 20f, 0), .0001f)
    }

    @Test
    @DisplayName("数值控件输出始终限制并对齐到最小值步长")
    fun alignsNumericControlValues() {
        assertEquals(0, ComposeDesktopUiNodeRenderer.alignedNumberValue(-5, 0, 10, 3))
        assertEquals(0, ComposeDesktopUiNodeRenderer.alignedNumberValue(2, 0, 10, 3))
        assertEquals(3, ComposeDesktopUiNodeRenderer.alignedNumberValue(3, 0, 10, 3))
        assertEquals(9, ComposeDesktopUiNodeRenderer.alignedNumberValue(10, 0, 10, 3))
        assertEquals(9, ComposeDesktopUiNodeRenderer.alignedNumberValue(99, 0, 10, 3))
    }

    @Test
    @DisplayName("数值文本只在语法、范围与步长全部有效时提交")
    fun validatesDirectNumericInput() {
        assertTrue(ComposeDesktopUiNodeRenderer.isIntegerDraft("", 0))
        assertTrue(ComposeDesktopUiNodeRenderer.isIntegerDraft("8080", 0))
        assertFalse(ComposeDesktopUiNodeRenderer.isIntegerDraft("80ms", 0))
        assertEquals(8080, ComposeDesktopUiNodeRenderer.numericInputValue("8080", 1, 65535, 1))
        assertEquals(null, ComposeDesktopUiNodeRenderer.numericInputValue("70000", 1, 65535, 1))
        assertEquals(null, ComposeDesktopUiNodeRenderer.numericInputValue("4", 0, 10, 3))
    }

    @Test
    @DisplayName("密码短暂状态只随宿主状态代际换代")
    fun scopesPasswordStateToHostGeneration() {
        val first = input("password", DesktopUiNode.InputKind.PASSWORD, 4)
        val refreshed = input("password", DesktopUiNode.InputKind.PASSWORD, 4)
        val cleared = input("password", DesktopUiNode.InputKind.PASSWORD, 5)

        assertEquals(
            ComposeDesktopUiNodeRenderer.textInputStateKey(first),
            ComposeDesktopUiNodeRenderer.textInputStateKey(refreshed),
        )
        assertFalse(
            ComposeDesktopUiNodeRenderer.textInputStateKey(first) ==
                ComposeDesktopUiNodeRenderer.textInputStateKey(cleared),
        )
    }

    @Test
    @DisplayName("动态重排按稳定标识保持选择并在删除后回退")
    fun preservesStableSelectionAcrossReordering() {
        assertEquals("details", selectedIdOrFirst("details", listOf("details", "overview")))
        assertEquals("overview", selectedIdOrFirst("removed", listOf("overview", "details")))
        assertEquals(setOf("removed"), removedPageIds(setOf("overview", "removed"), listOf("overview", "added")))
    }

    @Test
    @DisplayName("关闭导航时始终停留在首个引导页")
    fun keepsFirstPageWhileNavigationIsHidden() {
        val pages = listOf(
            DesktopUiDocument.Page("home", raw("Home"), text("wizard")),
            DesktopUiDocument.Page("settings", raw("Settings"), text("settings")),
        )

        val wizard = DesktopUiDocument(pages, listOf(), listOf(), Optional.empty(), false)
        val ready = DesktopUiDocument(pages, listOf(), listOf(), Optional.empty(), true)

        assertFalse(wizard.navigationVisible())
        assertEquals("home", activePageId(wizard, "settings"))
        assertEquals("settings", activePageId(ready, "settings"))
    }

    @Test
    @DisplayName("共享主题偏好映射为 Material 明暗外观")
    fun mapsSharedThemePreferenceToMaterialAppearance() {
        assertFalse(darkForThemePreference("light", true))
        assertTrue(darkForThemePreference("dark", false))
        assertTrue(darkForThemePreference("system", true))
        assertFalse(darkForThemePreference("unsupported", false))
    }

    private fun completeTree(): DesktopUiNode = DesktopUiNode.Container(
        "root", DesktopUiNode.ContainerLayout.COLUMN, 1, 4, DesktopUiNode.Alignment.STRETCH,
        listOf(
            DesktopUiNode.RepositoryEditor(
                "repository.editor",
                DesktopUiNode.Tabs(
                    "repository.modes",
                    listOf(DesktopUiNode.Tab("descriptor", raw("Descriptor"), text("repository.descriptor"))),
                ),
            ),
            DesktopUiNode.AboutOverview("about", null, "Example", "test-build",
                DesktopUiNode.Button("about.check", "about.check", raw("Check"), null, DesktopUiNode.ButtonStyle.NORMAL, true),
                DesktopUiNode.AboutUpdateState.UNKNOWN, emptyList(), emptyList(), emptyList(), raw("Notice"), "License", emptyList()),
            DesktopUiNode.SettingsWorkspace("settings.workspace",
                DesktopUiNode.Choice("settings.categories", "settings.category", raw("Categories"), null,
                    DesktopUiNode.ChoiceStyle.LIST, DesktopUiNode.SelectionMode.SINGLE,
                    listOf(DesktopUiNode.Option("interface", raw("Interface"), true)), listOf("interface"), true),
                listOf(DesktopUiNode.Tab("interface", raw("Interface"), text("settings.interface"))),
                emptyList(), emptyList(), listOf(DesktopUiNode.Button("config.save", "config.save", raw("Save"), null,
                    DesktopUiNode.ButtonStyle.PRIMARY, false)), "", "", 0, 0),
            DesktopUiNode.SecurityOverview("security", "", false, 8, emptyList(),
                DesktopUiNode.Toggle("security.https", "security.https", raw("HTTPS"), null, DesktopUiNode.ToggleStyle.SWITCH, false, true),
                emptyList(), null, "", 0, 0, "", "", false, emptyList(), null),
            DesktopUiNode.PluginOverview("plugins.overview", emptyList(), "", "", false,
                DesktopUiNode.Button("plugins.refresh", "plugins.refresh", raw("Refresh"), null, DesktopUiNode.ButtonStyle.NORMAL, true),
                DesktopUiNode.Button("plugins.manage", "plugins.manage", raw("Manage"), null, DesktopUiNode.ButtonStyle.NORMAL, true)),
            DesktopUiNode.ToolsOverview("tools.overview", text("tools.backend"), emptyList(),
                DesktopUiNode.Group("tools.media", raw("Media"), text("tools.media.content")), emptyList(), emptyList(), text("tools.history"), null, null),
            DesktopUiNode.AutomationOverview("automation", 0L, false, emptyList(), emptyList(), emptyList()),
            DesktopUiNode.HomeOverview("overview", emptyList(), emptyList(), emptyList(), false,
                text("overview.backend"), 0L, false, DesktopUiNode.HomeSystem(raw("Disabled"), null, raw("Unavailable"), null)),
            DesktopUiNode.Dock("dock", 4, text("dock.top"), text("dock.center"), null, null, null),
            DesktopUiNode.AccountSetup(
                "account",
                input("account.username", DesktopUiNode.InputKind.TEXT),
                input("account.password", DesktopUiNode.InputKind.PASSWORD),
                DesktopUiNode.Button("account.finish", "account.finish", raw("Finish"), null,
                    DesktopUiNode.ButtonStyle.PRIMARY, true),
                8, 12, false, false, null,
            ),
            DesktopUiNode.AdaptiveGrid("adaptive", 160, 4, 8, 8, listOf(text("adaptive.text"))),
            DesktopUiNode.OnboardingHub("hub", emptyList(),
                DesktopUiNode.Button("hub.next", "hub.next", raw("Continue"), null,
                    DesktopUiNode.ButtonStyle.PRIMARY, true), null, false),
            DesktopUiNode.PagedRow("paged", 4, 8, listOf(text("paged.text"))),
            DesktopUiNode.Surface("surface", DesktopUiNode.SurfaceStyle.CARD,
                DesktopUiNode.Insets.all(8), true, "surface.open", text("surface.text")),
            DesktopUiNode.Group("group", raw("Group"), text("group.text")),
            DesktopUiNode.Form("form", DesktopUiNode.FormStyle.RESPONSIVE, raw(":"), listOf(
                DesktopUiNode.FormRow("form.row", raw("Field"), raw("Help"),
                    input("form.input", DesktopUiNode.InputKind.NUMBER), text("form.trailing")),
            )),
            DesktopUiNode.Tabs("tabs", listOf(DesktopUiNode.Tab("tab", raw("Tab"), text("tab.text")))),
            DesktopUiNode.Scroll("scroll", text("scroll.text")),
            DesktopUiNode.Split("split", DesktopUiNode.Axis.HORIZONTAL, .5, text("split.first"), text("split.second")),
            DesktopUiNode.Icon("icon", DesktopUiIcon.HOME, DesktopUiTone.INFO, raw("Home")),
            DesktopUiNode.Image("image", DesktopUiNode.ImageData.fromBase64("image/gif", PIXEL_GIF), raw("Pixel"),
                16, 16, DesktopUiNode.ScaleMode.FILL, DesktopUiNode.ImageShape.CIRCLE),
            DesktopUiNode.Separator("separator", DesktopUiNode.Axis.HORIZONTAL),
            DesktopUiNode.Spacer("spacer", 4, 4),
            DesktopUiNode.Progress("progress", .5, false, raw("Half")),
            DesktopUiNode.Timeline(
                "timeline",
                listOf(
                    DesktopUiNode.TimelineItem(
                        raw("Check"), raw("Check resources"), raw("Passed"),
                        DesktopUiNode.TimelineState.COMPLETE,
                    ),
                ),
            ),
            DesktopUiNode.ScheduleTimeline(
                "schedule.timeline", 0L, 50L, 100L,
                listOf(
                    DesktopUiNode.ScheduleTimelineItem(
                        75L, raw("00:00"), raw("Scheduled"), raw("Hourly"),
                    ),
                ),
            ),
            input("input.text", DesktopUiNode.InputKind.TEXT),
            input("input.password", DesktopUiNode.InputKind.PASSWORD),
            DesktopUiNode.Toggle("toggle", "toggle.value", raw("Toggle"), null, DesktopUiNode.ToggleStyle.SWITCH, true, true),
            DesktopUiNode.Choice("choice", "choice.value", raw("Choice"), null,
                DesktopUiNode.ChoiceStyle.LIST, DesktopUiNode.SelectionMode.MULTIPLE,
                listOf(DesktopUiNode.Option("one", raw("One"), true)), listOf("one"), true),
            DesktopUiNode.NumberInput("number", "number.value", raw("Number"), null,
                DesktopUiNode.NumberStyle.SLIDER, 5, 0, 10, 1, true),
            DesktopUiNode.Table("table", "table.rows",
                listOf(DesktopUiNode.TableColumn("name", raw("Name"), 100)),
                listOf(DesktopUiNode.TableRow("row", listOf("One"))),
                DesktopUiNode.SelectionMode.SINGLE, listOf("row"), true),
            DesktopUiNode.Tree("tree", "tree.items",
                listOf(DesktopUiNode.TreeItem("item", raw("Item"), emptyList())),
                DesktopUiNode.SelectionMode.SINGLE, listOf("item"), true),
            DesktopUiNode.Button("button", "action.run", raw("Run"), null, DesktopUiNode.ButtonStyle.PRIMARY, true),
            DesktopUiNode.Link("link", "action.help", raw("Help"), null, true),
        ),
    )

    private fun snapshot(revision: Long): DesktopUiSnapshot = DesktopUiSnapshot(
        revision,
        DesktopUiDocument(listOf(DesktopUiDocument.Page("page", raw("Page"), completeTree()))),
        emptyMap(),
    )

    private class SnapshotSource(initial: DesktopUiSnapshot) {
        @Volatile
        var current: DesktopUiSnapshot = initial
            private set
        private val listeners = CopyOnWriteArrayList<Consumer<DesktopUiSnapshot>>()

        @Synchronized
        fun subscribe(listener: Consumer<DesktopUiSnapshot>): AutoCloseable {
            listeners += listener
            listener.accept(current)
            return AutoCloseable { listeners -= listener }
        }

        @Synchronized
        fun publish(snapshot: DesktopUiSnapshot) {
            current = snapshot
            listeners.forEach { it.accept(snapshot) }
        }
    }

    private fun input(id: String, kind: DesktopUiNode.InputKind) = DesktopUiNode.TextInput(
        id, "$id.value", raw(id), null, kind, "", 20, 1, true,
    )

    private fun input(id: String, kind: DesktopUiNode.InputKind, stateRevision: Long) = DesktopUiNode.TextInput(
        id, "$id.value", raw(id), null, kind, "", 20, 1, true, stateRevision,
    )

    private fun text(id: String) = DesktopUiNode.Text(id, raw(id), DesktopUiNode.TextStyle.BODY, true, false)
    private fun raw(value: String) = DesktopUiNode.TextToken.raw(value)

    companion object {
        private const val PIXEL_GIF = "R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw=="
    }
}

@DisplayName("Windows 原生窗口状态")
class WindowsWindowPlacementTest {
    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("窗口显示后真实恢复最大化状态")
    fun restoresNativeMaximizedWindowAfterShowing() {
        val ready = CountDownLatch(1)
        val maximized = CountDownLatch(1)
        val exit = AtomicReference<(() -> Unit)?>(null)
        val failure = AtomicReference<Throwable?>(null)
        val uiThread = Thread {
            try {
                application(exitProcessOnExit = false) {
                    exit.set(::exitApplication)
                    val windowState = rememberWindowState(size = DpSize(1280.dp, 800.dp))
                    Window(onCloseRequest = ::exitApplication, state = windowState) {
                        RestoreSavedWindowPlacement(
                            window,
                            DesktopUiHost.WindowStateSnapshot(1280, 800, true),
                        )
                        BorderlessTitleBarScaffold(windowState) {}
                        // 原生事件与 Compose 状态更新各自完成，任一顺序都要重新核对两者。
                        LaunchedEffect(windowState.placement) {
                            if (window.extendedState == Frame.MAXIMIZED_BOTH &&
                                windowState.placement == WindowPlacement.Maximized
                            ) {
                                maximized.countDown()
                            }
                        }
                        DisposableEffect(window) {
                            val listener = WindowStateListener {
                                if (window.extendedState == Frame.MAXIMIZED_BOTH &&
                                    windowState.placement == WindowPlacement.Maximized
                                ) {
                                    maximized.countDown()
                                }
                            }
                            window.addWindowStateListener(listener)
                            if (window.extendedState == Frame.MAXIMIZED_BOTH &&
                                windowState.placement == WindowPlacement.Maximized
                            ) {
                                maximized.countDown()
                            }
                            ready.countDown()
                            onDispose { window.removeWindowStateListener(listener) }
                        }
                    }
                }
            } catch (problem: Throwable) {
                failure.set(problem)
                ready.countDown()
            }
        }.apply {
            name = "compose-window-maximized-test"
            isDaemon = true
            start()
        }

        try {
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            failure.get()?.let { throw it }
            assertTrue(maximized.await(5, TimeUnit.SECONDS))
        } finally {
            exit.get()?.invoke()
            uiThread.join(10_000)
        }
        failure.get()?.let { throw it }
    }
}
