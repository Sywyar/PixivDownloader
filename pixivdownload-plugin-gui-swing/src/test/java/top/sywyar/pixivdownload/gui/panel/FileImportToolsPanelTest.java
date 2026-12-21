package top.sywyar.pixivdownload.gui.panel;

import org.junit.jupiter.api.*;
import top.sywyar.pixivdownload.plugin.api.gui.*;
import top.sywyar.pixivdownload.plugin.api.gui.importing.DesktopFileImportTool;
import static top.sywyar.pixivdownload.plugin.api.gui.importing.DesktopFileImportTool.*;
import javax.swing.*;
import java.awt.*;
import java.nio.file.*;
import java.util.List;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

class FileImportToolsPanelTest {
    @BeforeEach
    void requireDesktop() {
        Assumptions.assumeFalse(GraphicsEnvironment.isHeadless(), "requires:desktop 需要桌面图形环境创建真实窗口");
    }

    @Test @DisplayName("未打开导入表单也能提示完成，稍后不会启动回填，确认才启动")
    void completionPrompt() throws Exception {
        var tool = new DesktopFileImportTool(new Identity("local", "local", 1, 1),
                new Description(DesktopUiText.raw("Local import"), DesktopUiText.raw("Local files"), false));
        var pending = new AtomicReference<Completion>();
        var starts = new AtomicInteger();
        var started = new java.util.concurrent.CountDownLatch(1);
        var acknowledged = new java.util.concurrent.LinkedBlockingQueue<String>();
        var opened = new java.util.concurrent.LinkedBlockingQueue<JDialog>();
        Source source = new Source() {
            public Description description() { return tool.description(); }
            public Result<Preview> inspect(Request request) { throw new AssertionError(); }
            public Result<Status> start(String token, String credential) { throw new AssertionError(); }
            public Status status() { return new Status(Phase.IDLE, 0, 0, 0, 0, 0, List.of()); }
            public void cancel() { throw new AssertionError(); }
            public Optional<Completion> pendingCompletion() { return Optional.ofNullable(pending.get()); }
            public void acknowledgeCompletion(String id) {
                pending.set(null);
                acknowledged.add(id);
            }
        };
        var host = (DesktopUiHost) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{DesktopUiHost.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "fileImportTools" -> List.of(tool);
                    case "fileImportTool" -> source;
                    case "message" -> args[0];
                    case "defaultBackfillOptions" -> null;
                    case "startBackfill" -> { starts.incrementAndGet(); started.countDown(); yield UUID.randomUUID(); }
                    default -> throw new AssertionError(method.getName());
                });
        var context = new DesktopUiContext(false, 8080, ".", Path.of("config.yaml"), "swing", host,
                List.of(), List::of, DesktopUiText::fallback, () -> "system");
        var panel = new AtomicReference<FileImportToolsPanel>();
        var frame = new AtomicReference<JFrame>();
        java.awt.event.AWTEventListener listener = event -> {
            if (event.getID() == java.awt.event.WindowEvent.WINDOW_OPENED
                    && event.getSource() instanceof JDialog dialog && dialog.getOwner() == frame.get()) {
                opened.add(dialog);
            }
        };
        SwingUtilities.invokeAndWait(() -> {
            panel.set(new FileImportToolsPanel(context));
            frame.set(new JFrame("Import completion fixture"));
            frame.get().setContentPane(panel.get());
            frame.get().setSize(500, 400);
            frame.get().setVisible(true);
        });
        var toolkit = Toolkit.getDefaultToolkit();
        toolkit.addAWTEventListener(listener, AWTEvent.WINDOW_EVENT_MASK);
        try {
            for (boolean confirm : List.of(false, true)) {
                String id = confirm ? "second" : "first";
                pending.set(new Completion(id, 2));
                var dialog = opened.poll(15, java.util.concurrent.TimeUnit.SECONDS);
                assertNotNull(dialog, "导入完成后没有显示回填选项 " + id);
                SwingUtilities.invokeAndWait(() -> {
                    assertTrue(dialog.isShowing());
                    assertEquals(0, starts.get());
                    var option = descendants(dialog).filter(JButton.class::isInstance).map(JButton.class::cast)
                            .filter(b -> ("gui.import.backfill-" + (confirm ? "start" : "later")).equals(b.getText()))
                            .findFirst().orElseThrow();
                    option.doClick();
                });
                assertEquals(id, acknowledged.poll(5, java.util.concurrent.TimeUnit.SECONDS));
                if (confirm) assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(confirm ? 1 : 0, starts.get());
            }
        } finally {
            toolkit.removeAWTEventListener(listener);
            SwingUtilities.invokeAndWait(() -> { panel.get().close(); frame.get().dispose(); });
        }
    }

    @Test @DisplayName("原生表单检查、修改、提交、取消和撤回；窄窗口主操作保持可见")
    void nativeImportWorkflow() throws Exception {
        var tool = new DesktopFileImportTool(new Identity("fixture", "fixture", 1, 1),
                new Description(DesktopUiText.raw("History import"), DesktopUiText.raw("Select history and original files. Preview checks local data.")));
        var tools = new AtomicReference<>(List.of(tool));
        var starts = new AtomicInteger();
        var secret = new AtomicReference<String>();
        var status = new AtomicReference<>(new Status(Phase.IDLE, 0, 0, 0, 0, 0, List.of()));
        Source source = new Source() {
            public Description description() { return tool.description(); }
            public Result<Preview> inspect(Request request) {
                assertFalse(SwingUtilities.isEventDispatchThread());
                status.set(new Status(Phase.READY, 1, 0, 0, 0, 0, List.of()));
                return Result.success(new Preview("token", 1, 1, 1, 0, 0, List.of(new Item("artwork:42", 1, Disposition.CANDIDATE))));
            }
            public Result<Status> start(String token, String cookie) {
                starts.incrementAndGet(); secret.set(cookie);
                status.set(new Status(Phase.RUNNING, 1, 0, 0, 0, 0, List.of())); return Result.success(status.get());
            }
            public Status status() { return status.get(); }
            public void cancel() { status.set(new Status(Phase.CANCELLED, 1, 0, 0, 0, 0, List.of())); }
        };
        var messages = new Properties();
        try (var reader = Files.newBufferedReader(Path.of("../pixivdownload-app/src/main/resources/i18n/messages_en.properties"))) { messages.load(reader); }
        var host = (DesktopUiHost) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{DesktopUiHost.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "fileImportTools" -> tools.get();
                    case "fileImportTool" -> source;
                    case "message" -> {
                        String pattern = messages.getProperty((String) args[0]);
                        assertNotNull(pattern, "宿主必须提供导入表单文案: " + args[0]);
                        yield java.text.MessageFormat.format(pattern, (Object[]) args[1]);
                    }
                    default -> throw new AssertionError(method.getName());
                });
        var context = new DesktopUiContext(false, 8080, ".", Path.of("config.yaml"), "swing", host,
                List.of(), List::of, DesktopUiText::fallback, () -> "system");
        var panel = new AtomicReference<FileImportToolsPanel>();
        var dialog = new AtomicReference<JDialog>();
        SwingUtilities.invokeAndWait(() -> {
            panel.set(new FileImportToolsPanel(context));
            descendants(panel.get()).filter(c -> c instanceof JButton && c.getName() != null
                    && c.getName().startsWith("tools.import.")).map(JButton.class::cast).findFirst().orElseThrow().doClick();
            dialog.set(Arrays.stream(Window.getWindows()).filter(JDialog.class::isInstance).map(JDialog.class::cast)
                    .filter(w -> w.isVisible() && w.getTitle().equals("History import")).findFirst().orElseThrow());
            dialog.get().setSize(560, 480);
            field(dialog.get(), "file").setText("/records.json");
            field(dialog.get(), "root").setText("/source");
            field(dialog.get(), "credential").setText("secret");
            button(dialog.get(), "inspect").doClick();
        });
        try {
            await(() -> button(dialog.get(), "start").isEnabled());
            SwingUtilities.invokeAndWait(() -> {
                assertEquals(0, starts.get());
                field(dialog.get(), "root").setText("/other");
                assertFalse(button(dialog.get(), "start").isEnabled());
                button(dialog.get(), "inspect").doClick();
            });
            await(() -> button(dialog.get(), "start").isEnabled());
            SwingUtilities.invokeAndWait(() -> {
                dialog.get().setSize(560, 480);
                dialog.get().validate();
                assertTrue(button(dialog.get(), "start").isShowing());
                var image = new java.awt.image.BufferedImage(560, 480, java.awt.image.BufferedImage.TYPE_INT_RGB);
                var graphics = image.createGraphics();
                dialog.get().paint(graphics); graphics.dispose();
                try {
                    Path output = Path.of("target/tools-ui/history-swing.png"); Files.createDirectories(output.getParent());
                    javax.imageio.ImageIO.write(image, "png", output.toFile());
                } catch (java.io.IOException failure) { throw new AssertionError(failure); }
                button(dialog.get(), "start").doClick();
            });
            await(() -> starts.get() == 1 && button(dialog.get(), "cancel").isEnabled());
            SwingUtilities.invokeAndWait(() -> {
                assertEquals("secret", secret.get());
                assertEquals(0, ((JPasswordField) field(dialog.get(), "credential")).getPassword().length);
                button(dialog.get(), "cancel").doClick();
            });
            await(() -> status.get().phase() == Phase.CANCELLED && button(dialog.get(), "inspect").isEnabled());
            SwingUtilities.invokeAndWait(() -> {
                tools.set(List.of()); panel.get().refreshTools();
                assertEquals(0, panel.get().getComponentCount());
                assertFalse(dialog.get().isDisplayable());
            });
        } finally { SwingUtilities.invokeAndWait(panel.get()::close); }
    }
    private static Stream<Component> descendants(Component c) {
        return Stream.concat(Stream.of(c), c instanceof Container container
                ? Arrays.stream(container.getComponents()).flatMap(FileImportToolsPanelTest::descendants) : Stream.empty());
    }
    private static JButton button(Container c, String key) {
        return descendants(c).filter(v -> ("import." + key).equals(v.getName())).map(JButton.class::cast).findFirst().orElseThrow();
    }
    private static JTextField field(Container c, String key) {
        return descendants(c).filter(v -> ("import." + key).equals(v.getName())).map(JTextField.class::cast).findFirst().orElseThrow();
    }
    private static void await(java.util.function.BooleanSupplier condition) {
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
            var result = new AtomicBoolean();
            while (!result.get()) { SwingUtilities.invokeAndWait(() -> result.set(condition.getAsBoolean())); Thread.sleep(10); }
        });
    }
}
