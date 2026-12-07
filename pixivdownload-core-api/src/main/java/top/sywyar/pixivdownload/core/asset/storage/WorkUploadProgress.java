package top.sywyar.pixivdownload.core.asset.storage;

import java.util.EnumMap;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * 一次下载的对象存储上传进度。准备更多页面时，待上传总量可能增加。
 * @param uploadedBytes 存储端已确认接收的字节数
 * @param totalBytes 已登记待上传的总字节数
 * @param sentBytes HTTP 传输层已读取的字节数，重试时不重复计数
 * @param phase 当前活跃发布操作的存储阶段
 */
public record WorkUploadProgress(long uploadedBytes, long totalBytes, long sentBytes, Phase phase) {
    /** 存储提供方报告的阶段。{@code SETTLED} 表示本次存储操作结束。 */
    public enum Phase {
        /** 正在准备文件。 */ PREPARING,
        /** 正在传输文件内容。 */ UPLOADING,
        /** 正在发布目标文件。 */ PUBLISHING,
        /** 本次发布已完成。 */ SETTLED,
        /** 本次发布失败。 */ FAILED
    }

    /**
     * 为只报告已确认字节数的存储提供方创建进度快照。
     * @param uploadedBytes 存储端已确认的字节数
     * @param totalBytes 计划上传的字节总数
     */
    public WorkUploadProgress(long uploadedBytes, long totalBytes) {
        this(uploadedBytes, totalBytes, uploadedBytes, Phase.UPLOADING);
    }
    /**
     * 校验已确认、已发送和计划上传的字节数。
     * @param sentBytes 已发送的字节数，包含等待存储端确认的部分
     * @param phase 存储提供方报告的发布阶段
     * @param uploadedBytes 存储端已确认的非负字节数
     * @param totalBytes 计划上传的字节总数，不小于已发送的字节数
     */
    public WorkUploadProgress {
        Objects.requireNonNull(phase);
        if (uploadedBytes < 0 || sentBytes < uploadedBytes || sentBytes > totalBytes) throw new IllegalArgumentException("Invalid upload progress");
    }

    /** 调用方可在执行存储发布的线程上绑定进度跟踪器。 */
    public static final ScopedValue<Tracker> CURRENT = ScopedValue.newInstance();

    /** 汇总同一次执行中的并发发布进度。 */
    public static final class Tracker {
        private final Consumer<WorkUploadProgress> listener;
        private final boolean verifyAfterUpload;
        private final java.util.Map<WorkStorageReference, String> checkedUploads = new java.util.HashMap<>();
        private final java.util.LinkedHashSet<Publication> observed = new java.util.LinkedHashSet<>();
        private long total;
        private long uploaded;
        private long sent;
        private final EnumMap<Phase, Integer> active = new EnumMap<>(Phase.class);

        /** {@return 本次发布的进度句柄，并发页面各自更新阶段} */
        public synchronized Publication beginPublication() {
            return beginPublication(null);
        }

        /**
         * 在传输线程与调用线程上用同一统计快照通知提供方和任务。
         * @param progressObserver 提供方本次执行的汇总进度回调，可以为空
         * @return 单次发布的句柄
         */
        public synchronized Publication beginPublication(Consumer<WorkUploadProgress> progressObserver) {
            var publication = new Publication(progressObserver);
            if (progressObserver != null) observed.add(publication);
            active.merge(Phase.PREPARING, 1, Integer::sum);
            emit(Phase.PREPARING);
            return publication;
        }

        /** 单次发布的阶段。到达终态后从本次执行的活跃阶段中移除。 */
        public final class Publication {
            private Phase phase = Phase.PREPARING;
            private final Consumer<WorkUploadProgress> observer;

            private Publication(Consumer<WorkUploadProgress> observer) {
                this.observer = observer;
            }

            /**
             * 更新单次发布的阶段。
             * @param next 本次发布到达的阶段
             */
            public void stage(Phase next) {
                synchronized (Tracker.this) {
                    if (phase == next) return;
                    if (phase == Phase.SETTLED || phase == Phase.FAILED) throw new IllegalStateException("Publication ended");
                    active.compute(phase, (key, count) -> count == 1 ? null : count - 1);
                    phase = next;
                    if (next != Phase.SETTLED && next != Phase.FAILED) {
                        active.merge(next, 1, Integer::sum);
                    } else if (observed.remove(this)) {
                        // Release this worker's display before another publication reports the aggregate.
                        observer.accept(new WorkUploadProgress(uploaded, total, sent, next));
                    }
                    emit(next);
                }
            }
        }

        private void emit(Phase fallback) {
            Phase current = active.containsKey(Phase.UPLOADING) ? Phase.UPLOADING
                    : active.containsKey(Phase.PREPARING) ? Phase.PREPARING
                    : active.containsKey(Phase.PUBLISHING) ? Phase.PUBLISHING : fallback;
            var snapshot = new WorkUploadProgress(uploaded, total, sent, current);
            if (!observed.isEmpty()) observed.getFirst().observer.accept(snapshot);
            listener.accept(snapshot);
        }

        /**
         * 记录传输的字节数。
         * @param bytes 新增的已发送字节数，排除 SDK 重试中重复发送的部分
         */
        public synchronized void transmitted(long bytes) {
            if (bytes < 0 || bytes > total - sent) throw new IllegalArgumentException("Invalid transmitted size");
            if (bytes == 0) return;
            long previous = sent;
            sent += bytes;
            // Emit the first payload and each visible percentage change. SDK buffer size varies by transport.
            if (previous == 0 || sent == total || (int) (100.0 * sent / total) != (int) (100.0 * previous / total))
                emit(Phase.UPLOADING);
        }

        /**
         * 创建本次执行的上传进度跟踪器。
         * @param listener 按顺序接收最新的上传进度快照
         */
        public Tracker(Consumer<WorkUploadProgress> listener) {
            this(listener, false);
        }

        /** Create a tracker for a download with its snapshotted read-back policy.
         * @param listener receives progress snapshots
         * @param verifyAfterUpload whether to read the uploaded bytes back
         */
        public Tracker(Consumer<WorkUploadProgress> listener, boolean verifyAfterUpload) {
            this.listener = Objects.requireNonNull(listener);
            this.verifyAfterUpload = verifyAfterUpload;
        }

        /** Whether this download requires checking the bytes received by the object store.
         * @return whether to verify uploaded bytes
         */
        public boolean verifyAfterUpload() { return verifyAfterUpload; }

        /** Record a successfully checked immutable upload for this execution only.
         * @param ref uploaded object
         * @param sha256 observed digest
         */
        public synchronized void verified(WorkStorageReference ref, String sha256) { checkedUploads.put(ref, sha256); }

        /** Whether the provider verified this exact payload during this execution.
         * @param ref uploaded object
         * @param sha256 expected digest
         * @return whether this upload was verified
         */
        public synchronized boolean verifiedUpload(WorkStorageReference ref, String sha256) {
            return sha256.equalsIgnoreCase(checkedUploads.get(ref));
        }

        /**
         * 登记待上传的字节数。
         * @param bytes 新增的待上传字节数，SDK 重试时不重复计数
         */
        public synchronized void schedule(long bytes) {
            if (bytes < 0) throw new IllegalArgumentException("Negative upload size");
            total = Math.addExact(total, bytes);
            if (bytes > 0) emit(Phase.UPLOADING);
        }

        /**
         * 记录存储端已确认的字节数。
         * @param bytes 存储端新确认的已登记字节数
         */
        public synchronized void acknowledge(long bytes) {
            if (bytes < 0 || bytes > total - uploaded) throw new IllegalArgumentException("Invalid acknowledged bytes");
            uploaded += bytes;
            sent = Math.max(sent, uploaded);
            if (bytes > 0) emit(Phase.UPLOADING);
        }
    }
}
