package top.sywyar.pixivdownload.plugin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("plugin-boot")
class SequentialPluginInstallBootTest extends PluginBootHarness {
    @Test
    @DisplayName("连续上传插件时保持当前服务可用，重启后加载新的依赖关系")
    void sequentialUploadsPreserveServingAndRestartGraphs() throws Exception {
        stageBootGraph();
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
    @DisplayName("后台插件未停止时拒绝无界面导出，重试成功后归档最后写入的状态")
    void headlessExportRetriesWithTheLiveWriter() throws Exception {
        stageBootGraph();
        runProcesses("export");
    }
}
