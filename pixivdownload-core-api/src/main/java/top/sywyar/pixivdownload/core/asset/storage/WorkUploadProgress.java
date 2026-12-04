package top.sywyar.pixivdownload.core.asset.storage;

import java.util.EnumMap;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Bytes acknowledged by storage during a download attempt. More files may join the total as pages are prepared.
 * @param uploadedBytes acknowledged bytes across files
 * @param totalBytes bytes scheduled for upload
 * @param sentBytes bytes consumed by the HTTP transport, counting retried payload only once
 * @param phase current storage operation across active publications
 */
public record WorkUploadProgress(long uploadedBytes, long totalBytes, long sentBytes, Phase phase) {
    /** Storage stages reported by the provider. SETTLED ends storage work for this call. */
    public enum Phase { PREPARING, UPLOADING, PUBLISHING, SETTLED, FAILED }

    /** Create a snapshot for a provider which reports acknowledged bytes only. */
    public WorkUploadProgress(long uploadedBytes, long totalBytes) {
        this(uploadedBytes, totalBytes, uploadedBytes, Phase.UPLOADING);
    }
    /**
     * @param sentBytes transmitted high-water mark, including bytes still awaiting acknowledgement
     * @param phase provider-reported publication stage
     * @param uploadedBytes nonnegative acknowledged byte count
     * @param totalBytes scheduled bytes, at least as large as the acknowledged count
     */
    public WorkUploadProgress {
        Objects.requireNonNull(phase);
        if (uploadedBytes < 0 || sentBytes < uploadedBytes || sentBytes > totalBytes) throw new IllegalArgumentException("Invalid upload progress");
    }

    /** Optional tracker bound by the caller on each worker performing storage publication. */
    public static final ScopedValue<Tracker> CURRENT = ScopedValue.newInstance();

    /** Aggregates concurrent publications belonging to one execution. */
    public static final class Tracker {
        private final Consumer<WorkUploadProgress> listener;
        private long total;
        private long uploaded;
        private long sent;
        private final EnumMap<Phase, Integer> active = new EnumMap<>(Phase.class);

        /** Track one publication so concurrent pages cannot hide each other's current stage. */
        public synchronized Publication beginPublication() {
            var publication = new Publication();
            active.merge(Phase.PREPARING, 1, Integer::sum);
            emit(Phase.PREPARING);
            return publication;
        }

        /** Stage of one invocation. Terminal stages release its entry from the attempt. */
        public final class Publication {
            private Phase phase = Phase.PREPARING;
            private Publication() {}

            /** @param next the stage reached by this publication */
            public void stage(Phase next) {
                synchronized (Tracker.this) {
                    if (phase == next) return;
                    if (phase == Phase.SETTLED || phase == Phase.FAILED) throw new IllegalStateException("Publication ended");
                    active.compute(phase, (key, count) -> count == 1 ? null : count - 1);
                    phase = next;
                    if (next != Phase.SETTLED && next != Phase.FAILED) active.merge(next, 1, Integer::sum);
                    emit(next);
                }
            }
        }

        private void emit(Phase fallback) {
            Phase current = active.containsKey(Phase.UPLOADING) ? Phase.UPLOADING
                    : active.containsKey(Phase.PREPARING) ? Phase.PREPARING
                    : active.containsKey(Phase.PUBLISHING) ? Phase.PUBLISHING : fallback;
            listener.accept(new WorkUploadProgress(uploaded, total, sent, current));
        }

        /** @param bytes newly transmitted payload, excluding replayed bytes of an SDK retry */
        public synchronized void transmitted(long bytes) {
            if (bytes < 0 || bytes > total - sent) throw new IllegalArgumentException("Invalid transmitted size");
            if (bytes == 0) return;
            long previous = sent;
            sent += bytes;
            // Emit the first payload and each visible percentage change. SDK buffer size varies by transport.
            if (previous == 0 || sent == total || (int) (100.0 * sent / total) != (int) (100.0 * previous / total))
                emit(Phase.UPLOADING);
        }

        /** @param listener receives ordered snapshots after the total or acknowledged bytes change */
        public Tracker(Consumer<WorkUploadProgress> listener) {
            this.listener = Objects.requireNonNull(listener);
        }

        /** @param bytes additional bytes scheduled, counted once across SDK retries */
        public synchronized void schedule(long bytes) {
            if (bytes < 0) throw new IllegalArgumentException("Negative upload size");
            total = Math.addExact(total, bytes);
            if (bytes > 0) emit(Phase.UPLOADING);
        }

        /** @param bytes newly acknowledged bytes of a previously scheduled transfer */
        public synchronized void acknowledge(long bytes) {
            if (bytes < 0 || bytes > total - uploaded) throw new IllegalArgumentException("Invalid acknowledged bytes");
            uploaded += bytes;
            sent = Math.max(sent, uploaded);
            if (bytes > 0) emit(Phase.UPLOADING);
        }
    }
}
