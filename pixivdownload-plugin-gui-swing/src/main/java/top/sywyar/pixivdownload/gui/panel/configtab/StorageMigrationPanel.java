package top.sywyar.pixivdownload.gui.panel.configtab;

import top.sywyar.pixivdownload.core.asset.storage.WorkStorageCleanupReason;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiHost;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration;

import javax.swing.*;
import java.awt.Component;
import java.awt.event.HierarchyEvent;
import java.util.concurrent.ExecutionException;

/** 在作品存储设置中预览目标并确认迁移，后端负责执行生命周期。 */
public final class StorageMigrationPanel extends JPanel {
    private final DesktopUiHost host;
    private final JButton action = new JButton();
    private final JTextArea status = new JTextArea();
    private final JProgressBar progress = new JProgressBar();
    private final JProgressBar stepProgress = new JProgressBar();
    private final Timer refresh;
    private DesktopWorkStorageMigration.Task displayed;
    private boolean inspecting;

    public StorageMigrationPanel(DesktopUiHost host) {
        this.host = host;
        setOpaque(false);
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        setAlignmentX(Component.LEFT_ALIGNMENT);
        status.setEditable(false);
        status.setLineWrap(true);
        status.setWrapStyleWord(true);
        status.setOpaque(false);
        status.setAlignmentX(Component.LEFT_ALIGNMENT);
        progress.setAlignmentX(Component.LEFT_ALIGNMENT);
        stepProgress.setAlignmentX(Component.LEFT_ALIGNMENT);
        stepProgress.setStringPainted(true);
        action.setAlignmentX(Component.LEFT_ALIGNMENT);
        action.setName("storage.migration.action");
        action.addActionListener(e -> activate());
        add(status);
        add(progress);
        add(stepProgress);
        add(action);
        refresh = new Timer(1000, e -> refresh());
        addHierarchyListener(event -> {
            if ((event.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0) {
                if (isShowing()) { refresh(); refresh.start(); }
                else refresh.stop();
            }
        });
        refresh();
    }

    public void refresh() {
        var jobs = host.workStorageMigration();
        var task = jobs.flatMap(DesktopWorkStorageMigration::current).orElse(null);
        boolean active = task != null && task.active();
        action.setEnabled(jobs.isPresent() && !inspecting
                && (!active || task.state() == DesktopWorkStorageMigration.State.RUNNING));
        action.setText(host.message(active ? "desktop.ui.action.cancel" : "storage.migration.title"));
        progress.setIndeterminate(inspecting || active && task.totalWorks() == 0);
        if (active && task.totalWorks() > 0) progress.setValue(percent(task.works(), task.totalWorks()));
        progress.setVisible(active || inspecting);
        var step = task == null ? null : task.step();
        stepProgress.setVisible(step != null);
        if (step != null) {
            stepProgress.setIndeterminate(step.total() == 0);
            if (step.total() > 0) stepProgress.setValue(percent(step.completed(), step.total()));
            stepProgress.setString(step.text());
        }
        String text = task == null ? "" : host.message("storage.migration." + task.state(), task.works(), task.files());
        if (task != null && !task.error().isEmpty()) text += "\n" + host.message(DesktopWorkStorageMigration.errorKey(task.error()));
        if (task != null && task.state() == DesktopWorkStorageMigration.State.PARTIAL)
            text += "\n" + host.message("storage.migration.blockedResult", task.blockedWorks(), task.blockedFiles());
        if (task != null && task.pendingCleanup() != null && task.pendingCleanup() > 0) {
            text += "\n" + host.message("storage.migration.cleanupResult", task.pendingCleanup());
            for (var entry : task.cleanupReasons().entrySet().stream().sorted(java.util.Map.Entry.comparingByKey()).toList()) {
                String reason = host.message(WorkStorageCleanupReason.messageKey(entry.getKey()));
                text += "\n" + host.message("storage.migration.cleanupReason", reason, entry.getValue());
            }
            text += "\n" + host.message("storage.migration.STORAGE_CLEANUP_PENDING");
        }
        if (inspecting) text = host.message("storage.migration.inspecting");
        if (jobs.isEmpty()) text = host.message("storage.migration.offline");
        if (!text.equals(status.getText())) status.setText(text);
        status.setVisible(!text.isEmpty());
        displayed = task;
    }

    private static int percent(long completed, long total) {
        return (int) Math.min(100, 100d * completed / total);
    }

    private void activate() {
        var jobs = host.workStorageMigration();
        if (jobs.isEmpty()) { refresh(); return; }
        if (displayed != null && displayed.active()) {
            try { jobs.get().cancel(displayed.id()); }
            catch (IllegalStateException failure) { error(failure); }
            refresh();
            return;
        }
        inspecting = true;
        refresh();
        new SwingWorker<DesktopWorkStorageMigration.Plan, Void>() {
            @Override protected DesktopWorkStorageMigration.Plan doInBackground() throws Exception { return jobs.get().preview(); }
            @Override protected void done() {
                try {
                    var plan = get();
                    if (!isShowing()) return;
                    String summary = summary(host, plan);
                    if (plan.works() == 0 && plan.files() == 0 && plan.pendingCleanup() == 0) {
                        JOptionPane.showMessageDialog(StorageMigrationPanel.this, summary, host.message("storage.migration.title"),
                                JOptionPane.INFORMATION_MESSAGE);
                    } else {
                        var choices = new String[] {host.message("storage.migration.start"), host.message("desktop.ui.action.cancel")};
                        int choice = JOptionPane.showOptionDialog(StorageMigrationPanel.this, summary, host.message("storage.migration.title"),
                                JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null, choices, choices[1]);
                        if (choice == 0) host.workStorageMigration().orElseThrow(() -> new IllegalStateException("WORK_STORAGE_UNAVAILABLE"))
                                .start(plan.token());
                    }
                } catch (ExecutionException failed) { error(failed.getCause()); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                catch (IllegalStateException failed) { error(failed); }
                finally { inspecting = false; refresh(); }
            }
        }.execute();
    }

    /** 预览说明：目标与数量之后逐行列出待迁文件的来源，最后是迁移说明。 */
    static String summary(DesktopUiHost host, DesktopWorkStorageMigration.Plan plan) {
        var sources = new StringBuilder();
        plan.sources().forEach(source -> sources.append('\n')
                .append(host.message("storage.migration.source", location(host, source.location()), source.files())));
        return host.message("storage.migration.preview", location(host, plan.target()), plan.works(), plan.files(),
                plan.pendingCleanup(), sources.toString());
    }

    /** 本机文件系统显示为本地化名称，其它位置保留宿主给出的持久标识。 */
    private static String location(DesktopUiHost host, String uri) {
        return DesktopWorkStorageMigration.LOCAL_FILES.equals(uri) ? host.message("gui.config.storage.local") : uri;
    }

    private void error(Throwable failure) {
        JOptionPane.showMessageDialog(this, host.message(DesktopWorkStorageMigration.errorKey(failure.getMessage())),
                host.message("gui.dialog.error.title"), JOptionPane.ERROR_MESSAGE);
    }
}
