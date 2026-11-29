package top.sywyar.pixivdownload.plugin;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

@Tag("plugin-boot")
@Tag("boot-lifecycle")
class PluginShutdownBootTest extends PluginBootHarness {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"hook-normal", "hook-once", "hook-persistent"})
    void headlessShutdownClosesDrainedWriters(String phase) throws Exception {
        stageBootPackages();
        runProcesses(phase);
        assertThat(Files.readAllLines(root.resolve("stop.log")))
                .containsExactly("writer-hot", "writer-leaf", "writer-mid", "writer-root");
        var order = new java.util.ArrayList<>(List.of("writer-hot", "writer-leaf", "writer-mid", "writer-root"));
        if (!phase.equals("hook-normal")) order.add(2, "writer-leaf");
        try (var lines = Files.lines(root.resolve(phase + ".log"))) {
            String prefix = "writer stop entered ";
            assertThat(lines.filter(line -> line.startsWith(prefix)).map(line -> line.substring(prefix.length())))
                    .containsExactlyElementsOf(order);
        }
    }

    @Test
    void desktopRestartWaitsForFailedPluginToStop() throws Exception {
        stageBootPackages();
        runProcesses("shutdown", "desktop-restart");
    }

    @Test
    void shutdownWritesThroughLiveContextsInDependencyOrder() throws Exception {
        stageBootPackages();
        for (String phase : List.of("shutdown", "shutdown-restart")) {
            runProcesses(phase);
            var records = Files.readAllLines(root.resolve("stop.log"));
            assertThat(records).containsExactly("writer-hot", "writer-leaf", "writer-mid", "writer-root");
            try (var lines = Files.lines(root.resolve(phase + ".log"))) {
                String prefix = "writer stop entered ";
                assertThat(lines.filter(line -> line.startsWith(prefix)).map(line -> line.substring(prefix.length())))
                        .containsExactlyElementsOf(records);
            }
            Files.move(root.resolve("stop.log"), root.resolve(phase + "-stop.log"));
        }
    }

    @Test
    void quiescedReplacementNeverAcceptsPush() throws Exception {
        stageBootPackages();
        runProcesses("push");
    }
}
