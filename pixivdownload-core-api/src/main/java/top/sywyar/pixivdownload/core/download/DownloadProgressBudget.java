package top.sywyar.pixivdownload.core.download;

/** 单次下载的一份进度额度。并行子步骤独立累计，重复测量不重复计数。 */
public final class DownloadProgressBudget {
    /** 外层操作分配的进度额度。 */
    public static final ScopedValue<DownloadProgressBudget> CURRENT = ScopedValue.newInstance();
    /** 接收当前步骤实测量的末级进度额度。 */
    public static final ScopedValue<DownloadProgressBudget> MEASUREMENT = ScopedValue.newInstance();

    /**
     * 操作执行期间，将测量结果归入此末级额度。
     * @param <T> 操作结果类型
     * @param <X> 操作异常类型
     * @param action 上报测量结果的操作
     * @return 操作结果
     * @throws X 操作失败
     */
    public <T, X extends Throwable> T measuring(ScopedValue.CallableOp<T, X> action) throws X {
        return ScopedValue.where(MEASUREMENT, this).call(action);
    }

    private final DownloadProgressBudget parent;
    private final Object lock;
    private final double share;
    private double fraction;

    /** 为一次执行创建根进度额度。 */
    public DownloadProgressBudget() {
        parent = null;
        lock = this;
        share = 1;
    }

    private DownloadProgressBudget(DownloadProgressBudget parent, double share) {
        this.parent = parent;
        this.lock = parent.lock;
        this.share = share;
    }

    /** 启动同级操作前，由执行方声明各操作权重。
     * @param weight 此操作的相对权重
     * @param totalWeight 所有同级操作的权重总和
     * @return 子操作独立的进度额度
     */
    public DownloadProgressBudget child(double weight, double totalWeight) {
        if (!(weight >= 0 && weight <= totalWeight && totalWeight > 0))
            throw new IllegalArgumentException("Invalid progress weights");
        return new DownloadProgressBudget(this, weight / totalWeight);
    }

    /**
     * 按绝对计数更新此操作的进度，重复尝试不重复计量。
     * @param completed 已完成的数量
     * @param total 使用同一单位的已知总量
     */
    public void measure(double completed, double total) {
        if (total <= 0 || !Double.isFinite(completed) || !Double.isFinite(total)) return;
        synchronized (lock) { advance(Math.clamp(completed / total, 0, 1) - fraction); }
    }

    private void advance(double delta) {
        double increase = Math.min(delta, 1 - fraction);
        if (increase <= 0) return;
        fraction += increase;
        if (parent != null) parent.advance(increase * share);
    }

    /** 标记此额度已完成。重复调用无副作用。 */
    public void finish() { measure(1, 1); }

    /** 读取已累计的进度。
     * @return 此进度额度的整数百分比
     */
    public int percent() {
        synchronized (lock) { return (int) Math.floor(fraction * 100 + 1e-9); }
    }
}
