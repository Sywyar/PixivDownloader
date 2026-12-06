package top.sywyar.pixivdownload.core.download;

/** 标记手动 Packet 的执行范围，供相邻手动下载复用短期探活和风险检查结果。 */
public final class ManualPacketExecution {
    private static final ScopedValue<Boolean> ACTIVE = ScopedValue.newInstance();

    private ManualPacketExecution() {}

    /** {@return 当前线程是否正在执行手动 Packet 的准入或下载操作} */
    public static boolean active() { return ACTIVE.orElse(false); }

    /**
     * 在手动 Packet 的执行范围内调用操作并返回结果。
     * @param <T> 返回值类型
     * @param <X> 异常类型
     * @param action 要执行的操作
     * @return 操作的返回值
     * @throws X 操作抛出的异常
     */
    public static <T, X extends Throwable> T call(ScopedValue.CallableOp<T, X> action) throws X {
        return ScopedValue.where(ACTIVE, true).call(action);
    }

    /**
     * 在手动 Packet 的执行范围内运行操作，直至操作结束。
     * @param action 要执行的操作
     */
    public static void run(Runnable action) { ScopedValue.where(ACTIVE, true).run(action); }
}
