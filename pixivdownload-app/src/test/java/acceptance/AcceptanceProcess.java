package acceptance;

import java.io.IOException;
import java.lang.ref.Reference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/** 仅以阶段和进程 ID 诊断，参数及环境可能含凭据。 */
public final class AcceptanceProcess implements AutoCloseable {
    private static final String OWNER = "PIXIV_ACCEPTANCE_OWNER";
    private final String stage;
    private final Process process;
    private final String linuxOwner;
    private final Map<ProcessHandle, Instant> descendants = new HashMap<>();
    private Instant exitObserved;

    AcceptanceProcess(String stage, Process process, String linuxOwner) {
        this.stage = stage;
        this.process = process;
        this.linuxOwner = linuxOwner;
    }

    public static AcceptanceProcess start(String stage, ProcessBuilder command) throws IOException {
        if (!System.getProperty("os.name").equals("Linux")) return new AcceptanceProcess(stage, command.start(), null);
        // 重挂后亲缘关系已丢失。独立会话限定查询范围，随机标识排除会话号复用。
        String owner = UUID.randomUUID().toString();
        var original = command.command();
        var isolated = new ArrayList<String>();
        isolated.add("setsid");
        isolated.add("--");
        isolated.addAll(original);
        var previous = command.environment().put(OWNER, owner);
        try {
            return new AcceptanceProcess(stage, command.command(isolated).start(), owner);
        } finally {
            command.command(original);
            if (previous == null) command.environment().remove(OWNER);
            else command.environment().put(OWNER, previous);
        }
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

    private List<String> linuxSession(long deadline) throws IOException, InterruptedException {
        // 先写本轮私有文件，避免查询进程写满管道或使读者越过同一个清理期限。
        if (deadline - System.nanoTime() <= 0) throw failure("session lookup timed out");
        Path output = Files.createTempFile("acceptance-pids-", ".txt");
        try {
            var query = new ProcessBuilder("pgrep", "--session", Long.toString(process.pid()))
                    .redirectError(ProcessBuilder.Redirect.INHERIT).redirectOutput(output.toFile()).start();
            try {
                if (!query.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS))
                    throw failure("session lookup timed out");
                int status = query.exitValue();
                if (status != 0 && status != 1) throw failure("session lookup failed with status " + status);
            } finally {
                if (query.isAlive()) query.destroyForcibly();
            }
            return Files.readAllLines(output, StandardCharsets.US_ASCII);
        } finally {
            Files.deleteIfExists(output);
        }
    }

    private boolean observeLinuxSurvivors(long deadline) throws IOException, InterruptedException {
        boolean vanished = false;
        for (String line : linuxSession(deadline)) {
            var child = ProcessHandle.of(Long.parseLong(line)).orElse(null);
            if (child == null) {
                vanished = true;
                continue;
            }
            if (descendants.containsKey(child)) continue;
            var started = child.info().startInstant().orElse(null);
            if (started == null) {
                vanished |= !child.isAlive();
                continue;
            }
            try {
                var env = Files.readString(Path.of("/proc", line, "environ"), StandardCharsets.ISO_8859_1);
                if (("\0" + env).contains("\0" + OWNER + "=" + linuxOwner + "\0")) descendants.put(child, started);
            } catch (IOException failure) {
                if (child.isAlive()) throw failure;
            }
            vanished |= !child.isAlive();
        }
        return vanished || !descendants.isEmpty();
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
        try (var child = start(stage, command.inheritIO())) {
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
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        InterruptedException interrupted = Thread.interrupted() ? new InterruptedException(stage) : null;
        try (var input = process.getInputStream(); var error = process.getErrorStream();
             var output = process.getOutputStream()) {
            while (true) {
                try {
                    terminateTree(deadline);
                    break;
                } catch (InterruptedException cancel) {
                    // 始终沿用原期限。中断查询时可能还未发现已重挂的后代。
                    interrupted = cancel;
                    if (deadline - System.nanoTime() <= 0) throw failure("interrupted during termination");
                }
            }
        } finally {
            if (interrupted != null) Thread.currentThread().interrupt();
        }
        if (interrupted != null) throw interrupted;
    }

    private void terminateTree(long deadline) throws Exception {
        observeChildren();
        if (process.isAlive()) process.destroyForcibly();
        boolean rescan;
        do {
            try {
                if (!process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) throw failure("did not terminate");
                if (System.getProperty("os.name").startsWith("Windows")) observeWindowsSurvivors();
                // 子进程可在查询后派生再退出。等已确认的进程退出后，在原期限内复查同一会话。
                rescan = linuxOwner != null && observeLinuxSurvivors(deadline);
            } finally {
                descendants.forEach((child, started) -> {
                    if (child.info().startInstant().filter(started::equals).isPresent()) child.destroyForcibly();
                });
            }
            awaitDescendants(deadline);
            descendants.clear();
        } while (rescan);
    }

    private void awaitDescendants(long deadline) throws Exception {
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
