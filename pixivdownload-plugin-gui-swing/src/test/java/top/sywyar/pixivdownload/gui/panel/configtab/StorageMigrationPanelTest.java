package top.sywyar.pixivdownload.gui.panel.configtab;

import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiHost;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.State;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.Task;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.Plan;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.Source;

import java.lang.reflect.Proxy;
import java.text.MessageFormat;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;

import static org.assertj.core.api.Assertions.assertThat;

class StorageMigrationPanelTest {
    private static final Map<String, String> MESSAGES = Map.ofEntries(
            Map.entry("storage.migration.preview", "Destination: {0}\nTo migrate: {1} groups, {2} files, cleanup {3}.{4}\nNote"),
            Map.entry("storage.migration.source", "Source: {0} · {1} files"),
            Map.entry("gui.config.storage.local", "Local filesystem"),
            Map.entry("storage.migration.title", "Migrate"),
            Map.entry("storage.migration.SUCCEEDED", "Migration complete. Switched {0} groups and {1} files."),
            Map.entry("storage.migration.PARTIAL", "Migration incomplete. Switched {0} groups and {1} files."),
            Map.entry("storage.migration.blockedResult", "Pending cleanup blocked {0} groups and {1} files."),
            Map.entry("storage.migration.cleanupResult", "{0} source cleanup records remain."),
            Map.entry("storage.migration.cleanupReason", "{0} ({1} records)"),
            Map.entry("storage.migration.cleanup.path-occupied", "The path is in use"),
            Map.entry("storage.migration.STORAGE_CLEANUP_PENDING", "Resolve source cleanup, then retry."));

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

    @Test void distinguishesBlockedGroupsFromCleanupOfSwitchedFiles() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            for (State state : List.of(State.SUCCEEDED, State.PARTIAL)) {
                boolean partial = state == State.PARTIAL;
                var task = new Task(UUID.randomUUID(), state, 2, 2, partial ? 3 : 2,
                        null, "", 1L, partial ? 1L : 0L, partial ? 3L : 0L, Map.of("STORAGE_PATH_OCCUPIED", 1L));
                var migration = (DesktopWorkStorageMigration) Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{DesktopWorkStorageMigration.class}, (proxy, method, args) -> {
                            if (method.getName().equals("current")) return Optional.of(task);
                            throw new UnsupportedOperationException(method.getName());
                        });
                var desktop = (DesktopUiHost) Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{DesktopUiHost.class}, (proxy, method, args) -> method.getName().equals("workStorageMigration")
                                ? Optional.of(migration) : method.invoke(host, args));
                var panel = new StorageMigrationPanel(desktop);
                String status = Arrays.stream(panel.getComponents()).filter(JTextArea.class::isInstance)
                        .map(JTextArea.class::cast).findFirst().orElseThrow().getText();
                assertThat(status).contains("1 source cleanup records remain.", "The path is in use (1 records)")
                        .doesNotContain("STORAGE_PATH_OCCUPIED");
                if (partial) assertThat(status).startsWith("Migration incomplete. Switched 2 groups and 2 files.")
                        .contains("Pending cleanup blocked 1 groups and 3 files.").doesNotContain("Migration complete.");
                else assertThat(status).startsWith("Migration complete. Switched 2 groups and 2 files.")
                        .doesNotContain("Pending cleanup blocked");
            }
        });
    }

    @Test void localDestinationWithoutPendingFilesShowsNoSourceLine() {
        var plan = new Plan(UUID.randomUUID(), "file:/", 0, 0, 0, List.of());

        assertThat(StorageMigrationPanel.summary(host, plan)).isEqualTo("""
                Destination: Local filesystem
                To migrate: 0 groups, 0 files, cleanup 0.
                Note""");
    }
}
