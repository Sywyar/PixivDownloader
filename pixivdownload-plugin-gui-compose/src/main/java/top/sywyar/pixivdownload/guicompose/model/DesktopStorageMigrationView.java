package top.sywyar.pixivdownload.guicompose.model;

import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiDocument.DialogStyle;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.ButtonStyle;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.TextStyle;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.TextToken;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageCleanupReason;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static top.sywyar.pixivdownload.guicompose.model.DesktopUiNodes.*;

/** 设置页只在用户确认实际目标后启动迁移。 */
final class DesktopStorageMigrationView {
    private static final String KEY = "gui.compose.storage-migration.";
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

    /** 迁移入口与其它设置项同为一行：名称与说明在左，动作在右，进度和结果紧随其下。 */
    List<DesktopUiNode> nodes(Map<String, Runnable> actions) {
        var jobs = model.host.workStorageMigration();
        var current = task;
        var status = new ArrayList<DesktopUiNode>();
        if (current != null) {
            var label = appToken("storage.migration." + current.state(), current.works(), current.files());
            status.add(current.active() ? new DesktopUiNode.Progress("storage.migration.progress",
                    fraction(current.works(), current.totalWorks()), current.totalWorks() == 0, label)
                    : new DesktopUiNode.Text("storage.migration.result", label, TextStyle.CAPTION, true, true));
            if (current.step() != null) {
                var step = current.step();
                status.add(new DesktopUiNode.Progress("storage.migration.step", fraction(step.completed(), step.total()),
                        step.total() == 0, TextToken.raw(step.text())));
            }
            if (!current.error().isEmpty()) status.add(text("storage.migration.failure",
                    DesktopWorkStorageMigration.errorKey(current.error()), TextStyle.ERROR));
            if (current.state() == DesktopWorkStorageMigration.State.PARTIAL)
                status.add(new DesktopUiNode.Text("storage.migration.blockedResult",
                        appToken("storage.migration.blockedResult", current.blockedWorks(), current.blockedFiles()),
                        TextStyle.CAPTION, true, true));
            if (current.pendingCleanup() != null && current.pendingCleanup() > 0) {
                status.add(new DesktopUiNode.Text("storage.migration.cleanupResult",
                        appToken("storage.migration.cleanupResult", current.pendingCleanup()),
                        TextStyle.CAPTION, true, true));
                current.cleanupReasons().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                    String reason = model.host.message(WorkStorageCleanupReason.messageKey(entry.getKey()));
                    status.add(new DesktopUiNode.Text("storage.migration.cleanupReason." + entry.getKey(),
                            appToken("storage.migration.cleanupReason", reason, entry.getValue()), TextStyle.CAPTION, true, true));
                });
                status.add(text("storage.migration.cleanupPending", "storage.migration.STORAGE_CLEANUP_PENDING", TextStyle.CAPTION));
            }
        }
        DesktopUiNode.Button action;
        if (current != null && current.active()) {
            action = button("storage.migration.cancel", "storage.migration.cancel", "desktop.ui.action.cancel",
                    current.state() == DesktopWorkStorageMigration.State.RUNNING && jobs.isPresent(), actions,
                    () -> model.owner.runBusy(() -> {
                        try { jobs.orElseThrow().cancel(current.id()); refresh(); }
                        catch (IllegalStateException failed) { error(failed); }
                    }));
        } else {
            if (jobs.isEmpty()) status.add(new DesktopUiNode.Text("storage.migration.offline",
                    composeToken("offline"), TextStyle.CAPTION, true, false));
            actions.put("storage.migration.preview", () -> model.owner.runBusy(() -> {
                try { confirm(jobs.orElseThrow().preview()); }
                catch (Exception failed) { error(failed); }
            }));
            action = new DesktopUiNode.Button("storage.migration.preview", "storage.migration.preview",
                    composeToken("action"), null, ButtonStyle.NORMAL, !model.owner.busy() && jobs.isPresent());
        }
        return List.of(new DesktopUiNode.Form("storage.migration.form", DesktopUiNode.FormStyle.RESPONSIVE,
                key("gui.punctuation.colon"), List.of(new DesktopUiNode.FormRow("storage.migration.row",
                        composeToken("label"), composeToken("help"), action,
                        status.isEmpty() ? null : column("storage.migration.status", status)))));
    }

    private static double fraction(long completed, long total) {
        return total == 0 ? 0 : Math.min(1d, (double) completed / total);
    }

    private void confirm(DesktopWorkStorageMigration.Plan plan) {
        boolean pending = plan.works() > 0 || plan.files() > 0 || plan.pendingCleanup() > 0;
        // 来源较多时只为前几行留出高度，其余由对话框正文滚动显示。
        int height = (pending ? (plan.pendingCleanup() > 0 ? 280 : 250) : 210) + 30 * Math.min(plan.sources().size(), 4);
        model.owner.showDialog("storage.migration.dialog", composeToken("label"),
                pending ? DialogStyle.QUESTION : DialogStyle.INFO,
                (actions, dismissAction, dismiss) -> dialogContent("storage.migration.layout",
                        column("storage.migration.summary", summary(plan, pending)),
                        pending ? endRow("storage.migration.actions",
                                button("storage.migration.dismiss", dismissAction, "desktop.ui.action.cancel", !model.owner.busy(), actions, dismiss),
                                button("storage.migration.start", "storage.migration.start", "storage.migration.start",
                                        !model.owner.busy(), actions, () -> model.owner.runBusy(() -> {
                                            try {
                                                model.host.workStorageMigration().orElseThrow(() -> new IllegalStateException("WORK_STORAGE_UNAVAILABLE"))
                                                        .start(plan.token());
                                                model.owner.closeDialog();
                                                refresh();
                                            } catch (IllegalStateException failed) { error(failed); }
                                        })))
                                : endRow("storage.migration.actions",
                                button("storage.migration.dismiss", dismissAction, "desktop.ui.action.close", true, actions, dismiss))),
                520, height);
    }

    /** 目标在前，待迁数量与各来源的分布紧随其后，最后是清理与说明。 */
    private List<DesktopUiNode> summary(DesktopWorkStorageMigration.Plan plan, boolean pending) {
        var summary = new ArrayList<DesktopUiNode>();
        summary.add(new DesktopUiNode.Text("storage.migration.target", composeToken("target", location(plan.target())),
                TextStyle.BODY, true, true));
        if (plan.works() > 0 || plan.files() > 0) summary.add(new DesktopUiNode.Text("storage.migration.pending",
                composeToken("pending", plan.works(), plan.files()), TextStyle.BODY, true, false));
        for (int index = 0; index < plan.sources().size(); index++) {
            var source = plan.sources().get(index);
            summary.add(new DesktopUiNode.Text("storage.migration.source." + index,
                    appToken("storage.migration.source", location(source.location()), source.files()), TextStyle.BODY, true, true));
        }
        if (plan.pendingCleanup() > 0) summary.add(new DesktopUiNode.Text("storage.migration.cleanup",
                composeToken("cleanup", plan.pendingCleanup()), TextStyle.BODY, true, false));
        summary.add(new DesktopUiNode.Text(pending ? "storage.migration.note" : "storage.migration.none",
                composeToken(pending ? "note" : "none"), TextStyle.CAPTION, true, false));
        return summary;
    }

    /** 本机文件系统显示为本地化名称，其它位置保留宿主给出的持久标识。 */
    private String location(String uri) {
        return DesktopWorkStorageMigration.LOCAL_FILES.equals(uri) ? model.host.message("gui.config.storage.local") : uri;
    }

    private static TextToken composeToken(String name, Object... arguments) {
        return new TextToken("gui-compose", KEY + name, "", Arrays.stream(arguments).map(String::valueOf).toList());
    }

    private void error(Exception failure) {
        model.owner.showDialog("storage.migration.error", "gui.dialog.error.title",
                DesktopWorkStorageMigration.errorKey(failure.getMessage()), DialogStyle.ERROR);
    }
}
