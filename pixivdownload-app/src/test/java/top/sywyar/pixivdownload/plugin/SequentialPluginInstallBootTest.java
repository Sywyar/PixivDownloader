package top.sywyar.pixivdownload.plugin;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("plugin-boot")
class SequentialPluginInstallBootTest extends PluginBootHarness {
    @Test
    void sequentialUploadsPreserveServingAndRestartGraphs() throws Exception {
        stageBootPackages();
        runProcesses("install", "restart");
    }

    @Test
    void processRestartConsumersRetainTheirReplacedProviders() throws Exception {
        stageBootPackages();
        runProcesses("replacement", "replacement-restart");
    }

    @Test
    void coldBootAndProjectionAgreeOnDuplicateAdmission() throws Exception {
        stageBootPackages();
        runProcesses("duplicates", "duplicates-restart");
    }

    @Test
    void headlessExportRetriesWithTheLiveWriter() throws Exception {
        stageBootPackages();
        runProcesses("export");
    }
}
