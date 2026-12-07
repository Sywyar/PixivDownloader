package top.sywyar.pixivdownload.gui.panel.configtab;

import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiHost;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.Plan;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.Source;

import java.lang.reflect.Proxy;
import java.text.MessageFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class StorageMigrationPanelTest {
    private static final Map<String, String> MESSAGES = Map.of(
            "storage.migration.preview", "Destination: {0}\nTo migrate: {1} groups, {2} files, cleanup {3}.{4}\nNote",
            "storage.migration.source", "Source: {0} · {1} files",
            "gui.config.storage.local", "Local filesystem");

    private final DesktopUiHost host = (DesktopUiHost) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{DesktopUiHost.class}, (proxy, method, args) -> {
                if (!"message".equals(method.getName())) throw new UnsupportedOperationException(method.getName());
                return new MessageFormat(MESSAGES.get((String) args[0])).format((Object[]) args[1]);
            });

    @Test void listsEachSourceBetweenTheCountsAndTheNoteWithTheLocalFilesystemNamed() {
        var plan = new Plan(UUID.randomUUID(), "cloud://fixture/library", 3, 7, 1,
                List.of(new Source("file:/", 5), new Source("cloud://old/library", 2)));

        assertThat(StorageMigrationPanel.summary(host, plan)).isEqualTo("""
                Destination: cloud://fixture/library
                To migrate: 3 groups, 7 files, cleanup 1.
                Source: Local filesystem · 5 files
                Source: cloud://old/library · 2 files
                Note""");
    }

    @Test void localDestinationWithoutPendingFilesShowsNoSourceLine() {
        var plan = new Plan(UUID.randomUUID(), "file:/", 0, 0, 0, List.of());

        assertThat(StorageMigrationPanel.summary(host, plan)).isEqualTo("""
                Destination: Local filesystem
                To migrate: 0 groups, 0 files, cleanup 0.
                Note""");
    }
}
