package top.sywyar.pixivdownload.storagefilesystem;

import java.util.List;
import top.sywyar.pixivdownload.plugin.api.plugin.PixivFeaturePlugin;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginKind;
import top.sywyar.pixivdownload.plugin.api.web.I18nContribution;

public final class FileSystemStoragePlugin implements PixivFeaturePlugin {
    @Override public String id() { return "storage-filesystem"; }
    @Override public String displayName() { return "plugin.name"; }
    @Override public String description() { return "plugin.summary"; }
    @Override public String iconKey() { return "folder"; }
    @Override public String colorToken() { return "blue"; }
    @Override public PluginKind kind() { return PluginKind.FEATURE; }
    @Override public List<I18nContribution> i18n() {
        return List.of(new I18nContribution(id(), "i18n.web.storage-filesystem"));
    }
}
