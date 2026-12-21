package top.sywyar.pixivdownload;

import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestInstanceFactoryContext;
import org.junit.jupiter.api.extension.TestInstancePreConstructCallback;
import top.sywyar.pixivdownload.config.InstallationFixture;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.testsupport.TestDirectoryCleanup;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * 在 Spring 注入前为每个测试类建立独立运行目录。类级 Store 在 SpringExtension.afterAll
 * 关闭标有 DirtiesContext 的上下文后逆序释放资源，启动失败也走同一清理路径。
 */
public final class SpringTestRuntime implements BeforeAllCallback, TestInstancePreConstructCallback {
    @FunctionalInterface
    public interface Preparation {
        void prepare(Path root, ExtensionContext.Store resources) throws Exception;
    }

    private final Preparation preparation;

    public SpringTestRuntime() {
        this((root, resources) -> {});
    }

    public SpringTestRuntime(Preparation preparation) {
        this.preparation = preparation;
    }

    @Override
    public void beforeAll(ExtensionContext context) throws Exception {
        if (context.getTestInstanceLifecycle().orElseThrow() == TestInstance.Lifecycle.PER_METHOD) {
            start(context);
        }
    }

    @Override
    public void preConstructTestInstance(TestInstanceFactoryContext factory, ExtensionContext context) throws Exception {
        // PER_CLASS 在 beforeAll 之前就会创建测试实例并准备 Spring 上下文。
        if (context.getTestInstanceLifecycle().orElseThrow() == TestInstance.Lifecycle.PER_CLASS) {
            start(context);
        }
    }

    private void start(ExtensionContext context) throws Exception {
        var resources = context.getStore(ExtensionContext.Namespace.create(SpringTestRuntime.class));
        Path root = Files.createTempDirectory("pd-spring-");
        resources.put("directory", (AutoCloseable) () -> TestDirectoryCleanup.delete(root));
        // UpdateService has its own network fixtures. These contexts must not contact GitHub.
        resources.put("installation", new InstallationFixture(Map.of(
                "update.auto-check", "false",
                "pixivdownload.test.root", root.toString(),
                RuntimeFiles.DATA_DIR_PROPERTY, Files.createDirectories(root.resolve("data")).toString(),
                RuntimeFiles.CONFIG_DIR_PROPERTY, root.resolve("config").toString(),
                RuntimeFiles.STATE_DIR_PROPERTY, root.resolve("state").toString(),
                RuntimeFiles.INSTANCE_DIR_PROPERTY, root.resolve("instance").toString(),
                RuntimeFiles.PLUGINS_DIR_PROPERTY, root.resolve("plugins").toString())));
        preparation.prepare(root, resources);
    }

    /** IDE 未准备插件时可跳过。完整验收和已经指定的构建输入必须有效。 */
    public static boolean classesAvailable(String property) {
        String configured = System.getProperty(property);
        if (configured == null || configured.isBlank()) {
            if (!Boolean.getBoolean("pixivdownload.test.requirePluginClasses")) return false;
            throw new IllegalStateException("Missing plugin class directory property: " + property);
        }
        if (!Files.isDirectory(Path.of(configured))) {
            throw new IllegalStateException("Missing plugin classes for " + property + ": " + configured);
        }
        return true;
    }
}
