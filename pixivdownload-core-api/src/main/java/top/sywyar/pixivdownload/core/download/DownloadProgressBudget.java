package top.sywyar.pixivdownload.core.download;

/** A share of one download. Parallel children accumulate independently and repeated measurements are idempotent. */
public final class DownloadProgressBudget {
    /** Share assigned by the enclosing operation. */
    public static final ScopedValue<DownloadProgressBudget> CURRENT = ScopedValue.newInstance();
    /** Leaf receiving the current step's measurements. */
    public static final ScopedValue<DownloadProgressBudget> MEASUREMENT = ScopedValue.newInstance();

    /**
     * Route measurements to this leaf while its operation runs.
     * @param <T> returned value
     * @param <X> operation failure
     * @param action operation reporting measurements
     * @return operation result
     * @throws X when the operation fails
     */
    public <T, X extends Throwable> T measuring(ScopedValue.CallableOp<T, X> action) throws X {
        return ScopedValue.where(MEASUREMENT, this).call(action);
    }

    private final DownloadProgressBudget parent;
    private final Object lock;
    private final double share;
    private double fraction;

    /** Create the root for one execution attempt. */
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

    /** The owner declares the weights of sibling operations before starting them.
     * @param weight relative cost of this operation
     * @param totalWeight sum of all sibling weights
     * @return independent share for the child
     */
    public DownloadProgressBudget child(double weight, double totalWeight) {
        if (!(weight >= 0 && weight <= totalWeight && totalWeight > 0))
            throw new IllegalArgumentException("Invalid progress weights");
        return new DownloadProgressBudget(this, weight / totalWeight);
    }

    /**
     * Update this operation from an absolute count. Retried work never contributes twice.
     * @param completed amount completed
     * @param total known total in the same unit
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

    /** Mark this share complete. Repeated calls have no effect. */
    public void finish() { measure(1, 1); }

    /** Read the accumulated progress.
     * @return whole percentage of this share
     */
    public int percent() {
        synchronized (lock) { return (int) Math.floor(fraction * 100 + 1e-9); }
    }
}
