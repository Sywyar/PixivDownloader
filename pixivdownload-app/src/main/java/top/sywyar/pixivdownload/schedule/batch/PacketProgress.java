package top.sywyar.pixivdownload.schedule.batch;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey;

/** The ring retains identifiers only. Slow readers reload paged state after a gap. */
final class PacketProgress {
    static final int HISTORY = 256;
    static final int MAX_STREAMS = 16;
    private final String epoch = UUID.randomUUID().toString();
    private final ArrayDeque<Change> history = new ArrayDeque<>();
    private long revision;
    private int clients;
    private boolean closed;
    record Delta(UUID packetId, ScheduledWorkKey work, String status, @top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable UUID group) {}
    private record Change(long revision, UUID owner, Delta delta) {}

    synchronized void changed(UUID packet, UUID owner, ScheduledWorkKey key, String status) {
        changed(packet, owner, key, status, null);
    }

    synchronized void changed(UUID packet, UUID owner, ScheduledWorkKey key, String status, UUID group) {
        if (history.size() == HISTORY) history.removeFirst();
        history.addLast(new Change(++revision, owner, new Delta(packet, key, status, group)));
        notifyAll();
    }

    synchronized SseEmitter stream(String after, UUID owner) {
        if (closed || clients >= MAX_STREAMS) throw new IllegalStateException("batch.stream-capacity");
        long cursor = -1;
        if (after != null && after.startsWith(epoch + "/")) {
            try { cursor = Long.parseLong(after.substring(epoch.length() + 1)); }
            catch (NumberFormatException ignored) { cursor = -1; }
        }
        long initial = cursor;
        clients++;
        var ended = new AtomicBoolean();
        var emitter = new SseEmitter(300_000L);
        Runnable stop = () -> { synchronized (this) { ended.set(true); notifyAll(); } };
        emitter.onCompletion(stop);
        emitter.onTimeout(() -> {
            stop.run();
            emitter.complete();
        });
        emitter.onError(failure -> stop.run());
        Thread.startVirtualThread(() -> write(emitter, owner, initial, ended));
        return emitter;
    }

    private void write(SseEmitter emitter, UUID owner, long cursor, AtomicBoolean ended) {
        try {
            while (!ended.get()) {
                boolean reset;
                long next;
                List<Change> updates;
                synchronized (this) {
                    if (cursor == revision && !closed && !ended.get()) wait(15_000L);
                    if (closed || ended.get()) break;
                    next = revision;
                    reset = cursor < 0 || cursor > next || cursor < next - history.size();
                    long since = cursor;
                    updates = reset ? List.of() : history.stream().filter(change -> change.revision > since
                            && (owner == null || change.delta.packetId() == null || owner.equals(change.owner))).toList();
                }
                if (reset) emitter.send(SseEmitter.event().id(epoch + "/" + next).name("reset").data(next));
                else if (updates.isEmpty()) emitter.send(SseEmitter.event().id(epoch + "/" + next).name("heartbeat").data(next));
                else for (Change change : updates) emitter.send(SseEmitter.event().id(epoch + "/" + change.revision)
                        .name("change").data(change.delta));
                cursor = next;
            }
            if (!ended.get()) emitter.complete();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (!ended.get()) emitter.complete();
        } catch (IOException | IllegalStateException disconnected) {
            if (!ended.get()) emitter.completeWithError(disconnected);
        } finally { synchronized (this) { clients--; } }
    }

    synchronized void stop() { closed = true; notifyAll(); }
    synchronized void start() { closed = false; }
}
