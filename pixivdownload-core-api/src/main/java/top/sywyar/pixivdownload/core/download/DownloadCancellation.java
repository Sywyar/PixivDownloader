package top.sywyar.pixivdownload.core.download;

import java.util.function.BooleanSupplier;

/** 向正在执行的单件作品及其子任务传递协作式取消信号。 */
public final class DownloadCancellation {
    private static final ScopedValue<BooleanSupplier> CURRENT = ScopedValue.newInstance();

    private DownloadCancellation() {}

    /**
     * 在插件调用期间绑定该作品的取消信号。
     * @param <T> 返回值类型
     * @param <X> 异常类型
     * @param signal 查询该作品是否已请求取消
     * @param action 插件操作
     * @return 插件操作的返回值
     * @throws X 插件操作抛出的异常
     */
    public static <T, X extends Throwable> T call(BooleanSupplier signal, ScopedValue.CallableOp<T, X> action) throws X {
        return ScopedValue.where(CURRENT, signal).call(action);
    }

    /** {@return 是否已请求取消当前作品，未绑定信号时返回 {@code false}} */
    public static boolean requested() {
        return CURRENT.isBound() && CURRENT.get().getAsBoolean();
    }

    /**
     * 捕获当前信号，供交给其它执行器的子任务查询。
     * @param action 子任务
     * @return 带有当前信号的子任务，未绑定信号时返回原任务
     */
    public static Runnable capture(Runnable action) {
        if (!CURRENT.isBound()) return action;
        var signal = CURRENT.get();
        return () -> ScopedValue.where(CURRENT, signal).run(action);
    }
}
