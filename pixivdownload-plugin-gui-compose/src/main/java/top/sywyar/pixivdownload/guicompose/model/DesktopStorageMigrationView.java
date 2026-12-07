package top.sywyar.pixivdownload.guicompose.model;

import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiDocument.DialogStyle;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.TextStyle;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static top.sywyar.pixivdownload.guicompose.model.DesktopUiNodes.*;

/** 设置页只在用户确认实际目标后启动迁移。 */
final class DesktopStorageMigrationView {
    private final DesktopConfigurationController model;
    private volatile DesktopWorkStorageMigration.Task task;

    DesktopStorageMigrationView(DesktopConfigurationController model) { this.model = model; }

    void refresh() {
        var current = model.host.workStorageMigration().flatMap(DesktopWorkStorageMigration::current).orElse(null);
        if (!Objects.equals(current, task)) {
            task = current;
            model.owner.rebuild();
        }
    }

    List<DesktopUiNode> nodes(Map<String, Runnable> actions) {
        var jobs = model.host.workStorageMigration();
        var current = task;
        var nodes = new ArrayList<DesktopUiNode>();
        if (current != null) {
            var label = appToken("storage.migration." + current.state(), current.works(), current.files());
            nodes.add(current.active() ? new DesktopUiNode.Progress("storage.migration.progress",
                    fraction(current.works(), current.totalWorks()), current.totalWorks() == 0, label)
                    : new DesktopUiNode.Text("storage.migration.result", label,
                            current.error().isEmpty() ? TextStyle.BODY : TextStyle.ERROR, true, true));
            if (current.step() != null) {
                var step = current.step();
                nodes.add(new DesktopUiNode.Progress("storage.migration.step", fraction(step.completed(), step.total()),
                        step.total() == 0, DesktopUiNode.TextToken.raw(step.text())));
            }
            if (!current.error().isEmpty()) nodes.add(text("storage.migration.failure",
                    DesktopWorkStorageMigration.errorKey(current.error()), TextStyle.ERROR));
        }
        if (current != null && current.active()) {
            nodes.add(button("storage.migration.cancel", "storage.migration.cancel", "desktop.ui.action.cancel",
                    current.state() == DesktopWorkStorageMigration.State.RUNNING && jobs.isPresent(), actions,
                    () -> model.owner.runBusy(() -> {
                        try { jobs.orElseThrow().cancel(current.id()); refresh(); }
                        catch (IllegalStateException failed) { error(failed); }
                    })));
        } else {
            if (jobs.isEmpty()) nodes.add(text("storage.migration.offline", "storage.migration.offline", TextStyle.BODY));
            nodes.add(button("storage.migration.preview", "storage.migration.preview", "storage.migration.title",
                    !model.owner.busy() && jobs.isPresent(), actions, () -> model.owner.runBusy(() -> {
                        try { confirm(jobs.orElseThrow().preview()); }
                        catch (Exception failed) { error(failed); }
                    })));
        }
        return nodes;
    }

    private static double fraction(long completed, long total) {
        return total == 0 ? 0 : Math.min(1d, (double) completed / total);
    }

    private void confirm(DesktopWorkStorageMigration.Plan plan) {
        model.owner.showDialog("storage.migration.dialog", "storage.migration.title", DialogStyle.QUESTION,
                (actions, dismissAction, dismiss) -> dialogContent("storage.migration.layout",
                        new DesktopUiNode.Text("storage.migration.summary", appToken("storage.migration.preview", plan.target(),
                                plan.works(), plan.files(), plan.pendingCleanup()), TextStyle.BODY, true, true),
                        endRow("storage.migration.actions",
                                button("storage.migration.dismiss", dismissAction, "desktop.ui.action.cancel", !model.owner.busy(), actions, dismiss),
                                button("storage.migration.start", "storage.migration.start", "storage.migration.start",
                                        !model.owner.busy() && (plan.files() > 0 || plan.pendingCleanup() > 0 || plan.works() > 0), actions,
                                        () -> model.owner.runBusy(() -> {
                                            try {
                                                model.host.workStorageMigration().orElseThrow(() -> new IllegalStateException("WORK_STORAGE_UNAVAILABLE"))
                                                        .start(plan.token());
                                                model.owner.closeDialog();
                                                refresh();
                                            } catch (IllegalStateException failed) { error(failed); }
                                        })))), 550, 310);
    }

    private void error(Exception failure) {
        model.owner.showDialog("storage.migration.error", "gui.dialog.error.title",
                DesktopWorkStorageMigration.errorKey(failure.getMessage()), DialogStyle.ERROR);
    }
}
