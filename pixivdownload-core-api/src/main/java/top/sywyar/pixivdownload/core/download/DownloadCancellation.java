package top.sywyar.pixivdownload.core.download;

import java.util.function.BooleanSupplier;

/** Cooperative cancellation for a synchronous work invocation and its joined child tasks. */
public final class DownloadCancellation {
    private static final ScopedValue<BooleanSupplier> CURRENT = ScopedValue.newInstance();

    private DownloadCancellation() {}

    /**
     * Binds this work's cancellation signal for the duration of its plugin call.
     * @param <T> result type
     * @param <X> failure type
     * @param signal cooperative cancellation check
     * @param action plugin operation
     * @return the operation result
     * @throws X when the operation fails
     */
    public static <T, X extends Throwable> T call(BooleanSupplier signal, ScopedValue.CallableOp<T, X> action) throws X {
        return ScopedValue.where(CURRENT, signal).call(action);
    }

    /** {@return whether the enclosing work has been cancelled} */
    public static boolean requested() {
        return CURRENT.isBound() && CURRENT.get().getAsBoolean();
    }

    /**
     * Propagates the current work signal across an executor handoff.
     * @param action child task
     * @return task with the captured signal
     */
    public static Runnable capture(Runnable action) {
        if (!CURRENT.isBound()) return action;
        var signal = CURRENT.get();
        return () -> ScopedValue.where(CURRENT, signal).run(action);
    }
}
