package top.sywyar.pixivdownload.core.asset.storage;

import java.io.IOException;
import java.net.URI;
import java.util.Objects;

/** 一次同步发布期间由引擎在记录事务内调用的提交操作。过期、跨线程或重复使用均拒绝。 */
public final class WorkStorageCommit {
    private Thread thread = Thread.currentThread();
    private Runnable action;
    private boolean committed;
    private RuntimeException recordFailure;
    private String conflictingKey;

    /**
     * Report a create-only conflict using the object key from the submitted change set.
     * @param key conflicting target key
     * @return failure to throw after rolling back or preserving recoverable state
     */
    public IOException alreadyExists(String key) {
        if (thread != Thread.currentThread() || action == null || key == null)
            throw new IllegalStateException("Invalid storage conflict");
        action = null;
        conflictingKey = key;
        return new java.nio.file.FileAlreadyExistsException(key);
    }

    private WorkStorageCommit(Runnable action) { this.action = Objects.requireNonNull(action); }

    /** 引擎确认所有产物就绪后，在同一调用线程提交一次业务记录。 */
    public void commit() {
        if (thread != Thread.currentThread() || action == null) throw new IllegalStateException("Invalid storage commit");
        Runnable pending = action;
        action = null;
        try {
            pending.run();
            committed = true;
        } catch (RuntimeException failure) {
            recordFailure = failure;
            throw failure;
        }
    }

    /**
     * 对一次引擎调用授予提交权，返回时验证提交结果并撤回授权。
     * @param engine 负责该位置的存储引擎
     * @param location 不含凭据的存储位置
     * @param changes 本次待发布的完整文件变更
     * @param records 同步保存业务记录的操作
     * @throws IOException 文件、引擎调用或处理失败
     */
    public static void publish(WorkStorageProvider engine, URI location, WorkStorageChanges changes,
                               Runnable records) throws IOException {
        var commit = new WorkStorageCommit(records);
        try {
            engine.publish(location, changes, commit);
            if (!commit.committed) throw new IOException("Storage engine did not commit publication");
        } catch (IOException | RuntimeException failure) {
            // Restore the caller's own exception and the verified key after the plugin exception boundary.
            if (commit.recordFailure != null) throw commit.recordFailure;
            if (commit.conflictingKey != null && changes.createOnly().contains(commit.conflictingKey))
                throw new java.nio.file.FileAlreadyExistsException(commit.conflictingKey);
            throw failure;
        } finally {
            commit.thread = null;
            commit.conflictingKey = null;
            commit.recordFailure = null;
            commit.action = null;
        }
    }
}
