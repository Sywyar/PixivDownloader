package top.sywyar.pixivdownload.plugin;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("plugin-boot")
class PluginDependencyBootTest extends PluginBootHarness {
    @Test
    void deferredInitializationFailureFollowsTheArtifactAcrossRetries() throws Exception {
        stageBootPackages();
        runProcesses("init", "init-load-restart", "init-healthy-restart", "init-broken-restart", "init-restart");
    }

    @Test
    void requiredServiceGraphSurvivesRollbackAndColdBootFailures() throws Exception {
        stageBootPackages();
        runProcesses("graph", "graph-broken-restart", "graph-restart");
    }

    @Test
    void headlessDemandFollowsEnabledAndTrustedConsumersAcrossProcesses() throws Exception {
        stageBootPackages();
        runProcesses("demand", "demand-restart");
    }
}
