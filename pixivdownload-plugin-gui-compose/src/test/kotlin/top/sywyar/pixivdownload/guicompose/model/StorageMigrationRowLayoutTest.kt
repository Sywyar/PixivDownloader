package top.sywyar.pixivdownload.guicompose.model

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.sywyar.pixivdownload.guicompose.DocumentDialog
import top.sywyar.pixivdownload.guicompose.LocalExperiencePalette
import top.sywyar.pixivdownload.guicompose.PixivDownloaderTheme
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.*
import top.sywyar.pixivdownload.guicompose.settings.SettingsWorkspace
import top.sywyar.pixivdownload.guicompose.settings.descendants
import top.sywyar.pixivdownload.plugin.api.gui.*
import java.io.File
import java.text.MessageFormat
import java.util.Locale
import java.util.Optional
import java.util.Properties
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Function
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
@DisplayName("作品存储迁移入口布局")
class StorageMigrationRowLayoutTest {
    @Test
    @DisplayName("宽窗口中迁移入口与其它设置项同为一行，确认前不启动，运行时原位显示进度与取消")
    fun regularWindow() = storageMigration(1100, 740, "light", 1f, Locale.SIMPLIFIED_CHINESE, pendingCleanup = 0)

    @Test
    @DisplayName("窄矮深色窗口放大文字后，入口、说明、待清理数量与确认按钮仍完整可见")
    fun compactWindow() = storageMigration(560, 420, "dark", 1.3f, Locale.ENGLISH, pendingCleanup = 2)

    @Test
    @DisplayName("下载服务未运行时按钮不可用并显示简短原因")
    fun offline() = storageMigration(1100, 740, "dark", 1f, Locale.SIMPLIFIED_CHINESE, available = false)

    @Test
    @DisplayName("没有待迁移内容时只提供关闭，不出现无效的开始按钮")
    fun nothingToMigrate() = storageMigration(1100, 740, "light", 1f, Locale.ENGLISH, works = 0, files = 0, pendingCleanup = 0)

    private fun storageMigration(
        width: Int,
        height: Int,
        theme: String,
        fontScale: Float,
        locale: Locale,
        available: Boolean = true,
        works: Long = 12,
        files: Long = 340,
        pendingCleanup: Long = 0,
    ) = runSkikoComposeUiTest(
        size = Size(width.toFloat(), height.toFloat()),
        effectContext = object : MotionDurationScale { override val scaleFactor = 0f },
    ) {
        val suffix = if (locale == Locale.SIMPLIFIED_CHINESE) "" else "_en"
        val app = Properties().apply {
            File("../pixivdownload-app/src/main/resources/i18n/messages$suffix.properties").reader(Charsets.UTF_8).use(::load)
            File("../pixivdownload-app/src/main/resources/i18n/web/common$suffix.properties").reader(Charsets.UTF_8).use(::load)
        }
        val messages = Properties().apply {
            StorageMigrationRowLayoutTest::class.java.getResourceAsStream("/i18n/web/gui-compose$suffix.properties")!!
                .reader(Charsets.UTF_8).use(::load)
        }
        fun resolve(token: TextToken): String = if (token.key().isEmpty()) token.fallback()
        else MessageFormat(
            messages.getProperty(token.key(), app.getProperty(token.key(), token.fallback().ifBlank { token.key() })),
            locale,
        ).format(token.arguments().toTypedArray())
        fun compose(name: String, vararg arguments: Any) =
            MessageFormat(messages.getProperty("gui.compose.storage-migration.$name"), locale).format(arguments)
        fun capture(name: String) {
            System.getenv("PIXIV_DIALOG_SCREENSHOTS")?.let { directory ->
                val file = File(directory, "storage-migration-$name-$width-$theme-${locale.language}.png")
                file.parentFile.mkdirs()
                ImageIO.write(captureToImage().toAwtImage(), "png", file)
            }
        }
        val target = "s3://pixiv-archive/works/long-prefix-for-layout-checks"
        val oldBucket = "s3://pixiv-old/works"
        val sources = if (files == 0L) emptyList() else listOf(
            DesktopWorkStorageMigration.Source(DesktopWorkStorageMigration.LOCAL_FILES, files - 40),
            DesktopWorkStorageMigration.Source(oldBucket, 40),
        )
        fun source(location: String, count: Long) =
            MessageFormat(app.getProperty("storage.migration.source"), locale).format(arrayOf(location, count.toString()))
        val stored = mutableMapOf(DesktopUiHost.WORK_STORAGE_SELECTOR to "file:/")
        val token = UUID.randomUUID()
        val starts = AtomicInteger()
        val current = AtomicReference<DesktopWorkStorageMigration.Task?>()
        val migration = object : DesktopWorkStorageMigration {
            override fun preview() = DesktopWorkStorageMigration.Plan(token, target, works, files, pendingCleanup, sources)
            override fun start(token: UUID): DesktopWorkStorageMigration.Task {
                starts.incrementAndGet()
                return DesktopWorkStorageMigration.Task(UUID.randomUUID(), DesktopWorkStorageMigration.State.RUNNING, 3, 40, works,
                    DesktopWorkStorageMigration.Step("Uploading", "", "BYTES", 1024, 4096), "", null, null, null, emptyMap()).also(current::set)
            }
            override fun current() = Optional.ofNullable(current.get())
            override fun cancel(id: UUID) = throw AssertionError("Unexpected cancellation")
        }
        val field = GuiConfigFieldContribution(DesktopUiHost.WORK_STORAGE_SELECTOR, GuiConfigGroups.WORK_STORAGE, "Target", "", null,
            GuiConfigFieldType.ENUM, "file:/", 0, false, GuiConfigEffect.PROCESS_RESTART,
            listOf("file:/", target), emptyList(), emptyList(), null, null)
        val model = DesktopConfigurationControllerTest.model(
            stored,
            mapOf<String, Function<Array<Any>, Any?>>(
                "coreConfigGroups" to Function { listOf(GuiConfigGroupContribution(GuiConfigGroups.WORK_STORAGE, "Storage", 1)) },
                "coreConfigFields" to Function { listOf(field) },
                "validateCoreConfigValue" to Function { null },
                "workStorageMigration" to Function { if (available) Optional.of(migration) else Optional.empty<DesktopWorkStorageMigration>() },
                "message" to Function { args -> app.getProperty(args[0] as String, args[0] as String) },
            ),
        )
        var snapshot by mutableStateOf(model.snapshot())
        val subscription = model.subscribeSnapshots { snapshot = it }
        try {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                    PixivDownloaderTheme(theme) {
                        Box(Modifier.fillMaxSize().background(LocalExperiencePalette.current.surface)) {
                            val workspace = descendants(snapshot.document().pages().first { it.id() == "settings" }.content())
                                .filterIsInstance<DesktopUiNode.SettingsWorkspace>().first()
                            SettingsWorkspace(workspace, ::resolve, { model.dispatch(snapshot, it) })
                            snapshot.document().dialogs().forEach { dialog ->
                                DocumentDialog(
                                    dialog = dialog,
                                    text = ::resolve,
                                    closeLabel = "Close dialog",
                                    emit = { model.dispatch(snapshot, it) },
                                    documentRevision = snapshot.revision(),
                                )
                            }
                        }
                    }
                }
            }
            val workspace = descendants(snapshot.document().pages().first { it.id() == "settings" }.content())
                .filterIsInstance<DesktopUiNode.SettingsWorkspace>().first()
            val storageTab = workspace.tabs().first { tab -> descendants(tab.content()).any { it.id() == "storage.migration.form" } }
            if (width >= 760) onNodeWithTag("settings.category.${storageTab.id()}").performClick()
            else {
                onNodeWithTag("settings.categories").performClick()
                onNodeWithText(resolve(storageTab.title())).performClick()
            }

            // 入口是一行设置：名称在左，动作贴右缘；说明只在名称获得焦点或悬停时出现。
            val label = compose("label")
            onNodeWithTag("storage.migration.row").performScrollTo().assertIsDisplayed()
            onNodeWithText(label).assertIsDisplayed()
            onNodeWithText(app.getProperty("storage.migration.title")).assertDoesNotExist()
            onNodeWithText(compose("help")).assertDoesNotExist()
            val row = onNodeWithTag("storage.migration.row").fetchSemanticsNode().boundsInRoot
            val action = onNodeWithTag("storage.migration.preview").assertIsDisplayed()
            action.assertTextEquals(compose("action"))
            val button = action.fetchSemanticsNode().boundsInRoot
            assertTrue(button.left >= row.center.x && abs(button.right - row.right) <= 2f, "button $button in row $row")
            assertTrue(button.right <= width && button.bottom <= height, "$button")
            onNodeWithTag("storage.migration.row.label").performSemanticsAction(SemanticsActions.RequestFocus)
            onNodeWithTag("storage.migration.row.label.hint").assertExists()
            onNodeWithText(compose("help")).assertExists()
            capture("row")
            onNodeWithTag("storage.migration.row.label").performKeyInput { pressKey(Key.Escape) }
            waitUntil(timeoutMillis = 5000) { onAllNodesWithText(compose("help")).fetchSemanticsNodes().isEmpty() }

            if (!available) {
                action.assertIsNotEnabled()
                onNodeWithText(compose("offline")).assertIsDisplayed()
                assertTrue(onNodeWithText(compose("offline")).fetchSemanticsNode().boundsInRoot.top >= row.top)
                return@runSkikoComposeUiTest
            }
            action.assertIsEnabled()
            onNodeWithText(compose("offline")).assertDoesNotExist()

            val start = app.getProperty("storage.migration.start")
            val cancel = app.getProperty("desktop.ui.action.cancel")
            action.performClick()
            waitUntil(timeoutMillis = 5000) { !model.busy() && model.snapshot().document().dialogs().isNotEmpty() }
            onNode(isDialog()).assertExists()
            assertTrue(onAllNodesWithText(label).fetchSemanticsNodes().size >= 2, "dialog title")
            onNodeWithText(compose("target", target)).assertIsDisplayed()
            if (works == 0L && files == 0L && pendingCleanup == 0L) {
                onNodeWithText(compose("none")).assertIsDisplayed()
                onNodeWithText(start).assertDoesNotExist()
                onNodeWithText(compose("note")).assertDoesNotExist()
                capture("dialog-empty")
                onNodeWithText(app.getProperty("desktop.ui.action.close")).assertIsDisplayed().performClick()
                waitUntil(timeoutMillis = 5000) { model.snapshot().document().dialogs().isEmpty() }
                assertEquals(0, starts.get())
                return@runSkikoComposeUiTest
            }
            onNodeWithText(compose("pending", works, files)).assertIsDisplayed()
            // 本机来源显示本地化名称；来源按文件数排列在待迁数量之下、清理与说明之上。
            val summary = listOf(
                compose("pending", works, files),
                source(app.getProperty("gui.config.storage.local"), files - 40),
                source(oldBucket, 40),
                compose("note"),
            )
            // 先在同一滚动位置读取未裁剪坐标比较先后，再逐行滚动确认可见。
            val tops = summary.map { line -> onNodeWithText(line).fetchSemanticsNode().positionInRoot.y }
            assertEquals(tops.sorted(), tops, "summary order")
            summary.forEach { line -> onNodeWithText(line).performScrollTo().assertIsDisplayed() }
            onNodeWithText(source(DesktopWorkStorageMigration.LOCAL_FILES, files - 40)).assertDoesNotExist()
            if (pendingCleanup > 0) onNodeWithText(compose("cleanup", pendingCleanup)).assertIsDisplayed()
            else onNodeWithText(compose("cleanup", pendingCleanup)).assertDoesNotExist()
            onNodeWithText(compose("note")).performScrollTo().assertIsDisplayed()
            listOf(start, cancel).forEach { name ->
                val bounds = onNodeWithText(name).assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().boundsInRoot
                assertTrue(bounds.left >= 0 && bounds.right <= width && bounds.top >= 0 && bounds.bottom <= height, "$name $bounds")
            }
            capture("dialog")
            onNodeWithText(cancel).performClick()
            waitUntil(timeoutMillis = 5000) { model.snapshot().document().dialogs().isEmpty() }
            assertEquals(0, starts.get())

            onNodeWithTag("storage.migration.preview").performClick()
            waitUntil(timeoutMillis = 5000) { !model.busy() && model.snapshot().document().dialogs().isNotEmpty() }
            onNodeWithText(start).assertIsEnabled().performClick()
            waitUntil(timeoutMillis = 5000) { !model.busy() && model.snapshot().document().dialogs().isEmpty() }
            assertEquals(1, starts.get())

            // 运行中原位换成取消，进度紧随本行而不是另起一段。
            val running = MessageFormat(app.getProperty("storage.migration.RUNNING"), locale).format(arrayOf<Any>("3", "40"))
            waitUntil(timeoutMillis = 5000) { onAllNodesWithText(running).fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("storage.migration.preview").assertDoesNotExist()
            val cancelBounds = onNodeWithTag("storage.migration.cancel").assertIsDisplayed().assertIsEnabled()
                .fetchSemanticsNode().boundsInRoot
            val runningRow = onNodeWithTag("storage.migration.row").fetchSemanticsNode().boundsInRoot
            assertTrue(abs(cancelBounds.right - runningRow.right) <= 2f, "cancel $cancelBounds in row $runningRow")
            val progress = onNodeWithText(running).performScrollTo().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(progress.top >= cancelBounds.bottom && progress.bottom <= runningRow.bottom, "progress $progress row $runningRow")
            onNodeWithText("Uploading", substring = true).performScrollTo().assertIsDisplayed()
            capture("running")

            if (pendingCleanup > 0) {
                val blocked = MessageFormat(app.getProperty("storage.migration.blockedResult"), locale)
                    .format(arrayOf<Any>("1", "3"))
                val complete = MessageFormat(app.getProperty("storage.migration.SUCCEEDED"), locale)
                    .format(arrayOf<Any>(works.toString(), files.toString()))
                val incomplete = MessageFormat(app.getProperty("storage.migration.PARTIAL"), locale)
                    .format(arrayOf<Any>(works.toString(), files.toString()))
                for (partial in listOf(false, true)) {
                    val state = if (partial) DesktopWorkStorageMigration.State.PARTIAL else DesktopWorkStorageMigration.State.SUCCEEDED
                    current.set(DesktopWorkStorageMigration.Task(current.get()!!.id(), state, works, files, works,
                        null, "", pendingCleanup, if (partial) 1L else 0L, if (partial) 3L else 0L,
                        mapOf("ACCESS_DENIED" to pendingCleanup)))
                    model.refreshStorageMigration()
                    val pending = MessageFormat(app.getProperty("storage.migration.cleanupResult"), locale)
                        .format(arrayOf<Any>(pendingCleanup.toString()))
                    onNodeWithText(pending).performScrollTo().assertIsDisplayed()
                    val reason = MessageFormat(app.getProperty("storage.migration.cleanupReason"), locale)
                        .format(arrayOf<Any>(app.getProperty("work.storage.reason.access-denied"), pendingCleanup.toString()))
                    onNodeWithText(reason).performScrollTo().assertIsDisplayed()
                    onNodeWithText("ACCESS_DENIED", substring = true).assertDoesNotExist()
                    onNodeWithText(app.getProperty("storage.migration.STORAGE_CLEANUP_PENDING")).performScrollTo().assertIsDisplayed()
                    if (partial) {
                        onNodeWithText(incomplete).performScrollTo().assertIsDisplayed()
                        onNodeWithText(blocked).performScrollTo().assertIsDisplayed()
                        onNodeWithText(complete).assertDoesNotExist()
                    } else {
                        onNodeWithText(complete).performScrollTo().assertIsDisplayed()
                        onNodeWithText(blocked).assertDoesNotExist()
                    }
                }
            }

            assertEquals(mapOf(DesktopUiHost.WORK_STORAGE_SELECTOR to "file:/"), stored)
        } finally {
            subscription.close()
            model.close()
        }
    }
}
