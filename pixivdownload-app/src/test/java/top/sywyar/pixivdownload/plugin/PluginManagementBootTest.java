package top.sywyar.pixivdownload.plugin;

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
    void requiredServiceKeepsRecoveryGateUntilServing() throws Exception {
        stageBootPackages();
        String gallery = System.getProperty("gallery.plugin.classes");
        if (gallery != null && Files.isRegularFile(Path.of(gallery, "plugin.properties"))) {
            PluginTestArtifacts.zipDirectoryAsJar(Path.of(gallery), root.resolve("input/gallery.jar"));
        }
        runProcesses("sentinel");
        Path middle;
        try (var installer = new ExternalPluginInstaller(root.resolve("plugins"))) {
            installer.recoverPendingTransactions();
            middle = installer.listInstalled().stream().filter(p -> p.id().equals("sentinel-middle")).findFirst().orElseThrow().path();
        }
        var held = Files.move(middle, root.resolve("held-middle.jar"));
        try { runProcesses("sentinel-missing-restart"); }
        finally { Files.move(held, middle); }
        runProcesses("sentinel-restart");
    }

    @Test
    void disabledHotPackagesAndRestartHintsThroughManagementPage() throws Exception {
        stageBootPackages();
        var input = root.resolve("input");
        stageApproved(List.of(probe(input, "cycle-backend", "1.0.0", requires("cycle-ui")),
                probe(input, "cycle-ui", "1.0.0", DESKTOP + "\n" + requires("cycle-backend?")),
                probe(input, "required-cycle-a", "1.0.0", requires("required-cycle-b")),
                probe(input, "required-cycle-b", "1.0.0", requires("required-cycle-a"))));
        runProcesses("toggles", "toggles-restart", "toggles-again-restart");
    }

    @Test
    void managementActionsRespectResidentAndPendingGenerations() throws Exception {
        stageBootPackages();
        runProcesses("management", "management-restart");
    }
}
