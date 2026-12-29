package top.sywyar.pixivdownload.plugin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.plugin.runtime.install.ExternalPluginInstaller;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

@Tag("plugin-boot")
@Tag("boot-lifecycle")
class PluginManagementBootTest extends PluginBootHarness {
    @Test
    @DisplayName("必需插件缺失时保留恢复限制，补回插件后真实重启恢复服务")
    void requiredServiceKeepsRecoveryGateUntilServing() throws Exception {
        stageBootPackages();
        String gallery = System.getProperty("gallery.plugin.classes");
        if (gallery != null && Files.isRegularFile(Path.of(gallery, "plugin.properties"))) {
            PluginTestArtifacts.zipDirectoryAsJar(Path.of(gallery), root.resolve("input/gallery.jar"));
        } else if (Boolean.getBoolean("pixivdownload.test.requirePluginClasses")) {
            throw new IllegalStateException("Missing plugin.properties for gallery.plugin.classes: " + gallery);
        }
        runProcesses("sentinel");
        Path middle;
        try (var installer = new ExternalPluginInstaller(root.resolve("plugins"))) {
            installer.recoverPendingTransactions();
            middle = installer.listInstalled().stream().filter(p -> p.id().equals("sentinel-middle")).findFirst().orElseThrow().path();
        }
        var held = Files.move(middle, root.resolve("held-middle.jar"));
        runProcesses("sentinel-missing-restart");
        Files.move(held, middle);
        runProcesses("sentinel-restart");
    }

    @Test
    @DisplayName("在管理页停用热更新插件后，重启提示与重启后的实际状态一致")
    void disabledHotPackagesAndRestartHintsThroughManagementPage() throws Exception {
        stageBootGraph();
        var input = root.resolve("input");
        stageApproved(List.of(probe(input, "cycle-backend", "1.0.0", requires("cycle-ui")),
                probe(input, "cycle-ui", "1.0.0", DESKTOP + "\n" + requires("cycle-backend?")),
                probe(input, "required-cycle-a", "1.0.0", requires("required-cycle-b")),
                probe(input, "required-cycle-b", "1.0.0", requires("required-cycle-a"))));
        runProcesses("toggles", "toggles-restart", "toggles-again-restart");
    }

    @Test
    @DisplayName("管理操作区分仍在使用和等待重启的插件版本")
    void managementActionsRespectResidentAndPendingGenerations() throws Exception {
        stageBootGraph();
        runProcesses("management", "management-restart");
    }
}
