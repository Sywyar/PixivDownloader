package top.sywyar.pixivdownload.core.download;

/** Scope for short-lived observations shared by adjacent manual downloads. */
public final class ManualPacketExecution {
    private static final ScopedValue<Boolean> ACTIVE = ScopedValue.newInstance();

    private ManualPacketExecution() {}

    public static boolean active() { return ACTIVE.orElse(false); }

    public static <T, X extends Throwable> T call(ScopedValue.CallableOp<T, X> action) throws X {
        return ScopedValue.where(ACTIVE, true).call(action);
    }

    public static void run(Runnable action) { ScopedValue.where(ACTIVE, true).run(action); }
}
