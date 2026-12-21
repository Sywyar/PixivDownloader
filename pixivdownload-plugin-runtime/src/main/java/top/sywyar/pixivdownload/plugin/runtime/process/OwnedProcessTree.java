package top.sywyar.pixivdownload.plugin.runtime.process;

import java.lang.ref.Reference;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;

/** 进程快照只供查找，清退前须确认父链和创建顺序。 */
public final class OwnedProcessTree {
    private OwnedProcessTree() {}

    // Windows 的 PID 退出通知可能早于原生句柄就绪。清退期间保留中断，等待最初启动的进程。
    public static void awaitExit(Process process) {
        boolean interrupted = false;
        while (process.isAlive()) {
            try {
                process.waitFor();
            } catch (InterruptedException cancel) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    public static List<ProcessHandle> descendants(Process process) {
        var root = process.toHandle();
        var live = descendants(root);
        if (!System.getProperty("os.name").startsWith("Windows") || process.isAlive()) return live;

        // Windows 的 Process 仍持有原生句柄，根 PID 不能复用。退出时刚派生的子进程已没有 parent()。
        try {
            var created = root.info().startInstant().orElse(null);
            if (created == null) return live;
            var exited = Instant.now();
            var result = new LinkedHashSet<>(live);
            root.children().forEach(child -> {
                if (child.pid() == ProcessHandle.current().pid() || child.parent().isPresent()) return;
                var started = child.info().startInstant().orElse(null);
                if (started != null && started.isAfter(created) && !started.isAfter(exited) && result.add(child)) {
                    result.addAll(descendants(child));
                }
            });
            return List.copyOf(result);
        } finally {
            Reference.reachabilityFence(process);
        }
    }

    public static List<ProcessHandle> descendants(ProcessHandle root) {
        if (!root.isAlive()) return List.of();
        return root.descendants().filter(child -> belongsTo(root, child)).toList();
    }

    private static boolean belongsTo(ProcessHandle root, ProcessHandle child) {
        var started = child.info().startInstant().orElse(null);
        var seen = new HashSet<Long>();
        while (started != null && child.pid() != ProcessHandle.current().pid() && seen.add(child.pid())) {
            var parent = child.parent().orElse(null);
            if (parent == null) return false;
            var created = parent.info().startInstant().orElse(null);
            if (created == null || created.isAfter(started)) return false;
            if (parent.equals(root)) return root.isAlive();
            child = parent;
            started = created;
        }
        return false;
    }
}
