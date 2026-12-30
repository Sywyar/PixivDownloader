package top.sywyar.pixivdownload.plugin.runtime.install;

import top.sywyar.pixivdownload.plugin.runtime.install.model.PluginInstallOutcome;
import top.sywyar.pixivdownload.plugin.runtime.install.model.PluginInstallResult;
import top.sywyar.pixivdownload.plugin.runtime.install.model.PluginPackageOrigin;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** 旧包必须实际安装成功，后续操作才能按升级、替换或恢复场景验收。 */
public final class PluginInstallFixture {

    private PluginInstallFixture() {}

    public static PluginInstallResult installInitial(ExternalPluginInstaller installer, Path path) {
        return installInitial(installer, path, PluginPackageOrigin.localUpload());
    }

    static PluginInstallResult installInitial(ExternalPluginInstaller installer, Path path, PluginPackageOrigin origin) {
        var result = tryInstall(installer, path, false, origin);
        assertThat(result.outcome()).as("Initial install of %s: %s", path.getFileName(), result.messages())
                .isEqualTo(PluginInstallOutcome.INSTALLED);
        assertThat(result.installedPath()).isRegularFile();
        return result;
    }

    static PluginInstallResult tryInstall(ExternalPluginInstaller installer, Path path, boolean allowDowngrade,
                                          PluginPackageOrigin origin) {
        var prepared = installer.prepareTransaction(path, allowDowngrade, origin);
        if (prepared.readyToCommit()) {
            var committed = installer.commitTransaction(prepared);
            installer.verifyCommittedTarget(committed);
            installer.markActivated(committed);
            installer.completeTransaction(committed);
        }
        return prepared.result();
    }
}
