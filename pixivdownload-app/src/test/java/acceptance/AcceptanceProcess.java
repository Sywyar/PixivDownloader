package acceptance;

import java.lang.ref.Reference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/** 仅以阶段和进程 ID 诊断，参数及环境可能含凭据。 */
public final class AcceptanceProcess implements AutoCloseable {
    private final String stage;
    private final Process process;
    private final Map<ProcessHandle, Instant> descendants = new HashMap<>();
    private Instant exitObserved;

    public AcceptanceProcess(String stage, Process process) {
        this.stage = stage;
        this.process = process;
    }

    public Process process() {
        return process;
    }

    private void observeChildren() {
        descendants.keySet().removeIf(child -> !child.isAlive());
        if (process.isAlive()) observeDescendants(process.toHandle(), process.descendants());
    }

    private void observeDescendants(ProcessHandle root, Stream<ProcessHandle> children) {
        try (children) {
            children.forEach(candidate -> ProcessHandle.of(candidate.pid()).ifPresent(child -> {
                if (descendants.containsKey(child)) return;
                var started = child.info().startInstant().orElse(null);
                if (started != null && belongsTo(root, child, started)) descendants.put(child, started);
            }));
        }
    }

    // Windows 的 Process 仍持有原生句柄，父 PID 尚不能复用，但子进程的 parent() 已为空。
    private void observeWindowsSurvivors() {
        var latestStart = exitObserved == null ? Instant.now() : exitObserved;
        var root = process.toHandle();
        var created = root.info().startInstant().orElse(null);
        if (created == null) return;
        try (var children = root.children()) {
            children.forEach(child -> {
                if (child.pid() == ProcessHandle.current().pid() || child.parent().isPresent()) return;
                var started = child.info().startInstant().orElse(null);
                if (started == null || !started.isAfter(created) || started.isAfter(latestStart)) return;
                descendants.put(child, started);
                observeDescendants(child, child.descendants());
            });
        } finally {
            Reference.reachabilityFence(process);
        }
    }

    // Windows 的快照可能包含复用 PID 的旧父链。父进程退出前核实每一跳，再保留有创建时间的句柄。
    private static boolean belongsTo(ProcessHandle root, ProcessHandle child, Instant started) {
        var seen = new HashSet<Long>();
        while (child.pid() != ProcessHandle.current().pid() && seen.add(child.pid())) {
            var parent = child.parent().orElse(null);
            if (parent == null) return false;
            var parentStarted = parent.info().startInstant().orElse(null);
            if (parentStarted == null || parentStarted.isAfter(started)) return false;
            if (parent.equals(root)) return root.isAlive();
            child = parent;
            started = parentStarted;
        }
        return false;
    }

    public static void run(String stage, ProcessBuilder command, long seconds) throws Exception {
        try (var child = new AcceptanceProcess(stage, command.inheritIO().start())) {
            child.awaitSuccess(seconds);
        }
    }

    void awaitSuccess(long seconds) throws InterruptedException {
        int status = awaitExit(seconds);
        if (status != 0) throw failure("exited with status " + status);
    }

    /** 超时不能当作预期的非零退出。等待退出时记录后代，交接完成后再由 close 回收。 */
    public int awaitExit(long seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (process.isAlive()) {
            observeChildren();
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0 && process.isAlive()) throw failure("timed out after " + seconds + " seconds");
            process.waitFor(Math.min(remaining, TimeUnit.SECONDS.toNanos(1)), TimeUnit.NANOSECONDS);
        }
        if (exitObserved == null) exitObserved = Instant.now();
        return process.exitValue();
    }

    void awaitSignal(Path signal) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        while (true) {
            boolean ready = Files.exists(signal);
            observeChildren();
            if (ready) return;
            if (!process.isAlive()) throw failure("exited with status " + process.exitValue() + " before " + signal.getFileName());
            if (System.nanoTime() >= deadline) throw failure("timed out waiting for " + signal.getFileName());
            process.waitFor(50, TimeUnit.MILLISECONDS);
        }
    }

    @Override public void close() throws Exception {
        try (var input = process.getInputStream(); var error = process.getErrorStream();
             var output = process.getOutputStream()) {
            terminateTree();
        }
    }

    private void terminateTree() throws Exception {
        observeChildren();
        if (process.isAlive()) process.destroyForcibly();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw failure("did not terminate");
            if (System.getProperty("os.name").startsWith("Windows")) observeWindowsSurvivors();
        } finally {
            descendants.forEach((child, started) -> {
                if (child.info().startInstant().filter(started::equals).isPresent()) child.destroyForcibly();
            });
        }
        for (var child : descendants.keySet()) {
            if (!child.isAlive()) continue;
            try {
                child.onExit().get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException timeout) {
                throw new AssertionError(stage + " child pid=" + child.pid() + " did not terminate", timeout);
            }
        }
    }

    private AssertionError failure(String details) {
        return new AssertionError(stage + " pid=" + process.pid() + " " + details);
    }
}
