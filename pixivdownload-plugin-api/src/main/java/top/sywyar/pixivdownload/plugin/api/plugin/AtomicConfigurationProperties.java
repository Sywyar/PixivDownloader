package top.sywyar.pixivdownload.plugin.api.plugin;

/**
 * Opts a plugin {@code @ConfigurationProperties} bean into atomic hot reload. Bind the initial
 * snapshot when creating the bean. During hot reload the host binds a new snapshot from the
 * plugin context and publishes it only after binding succeeds.
 *
 * @param <T> immutable configuration value, typically a record
 */
public interface AtomicConfigurationProperties<T> {
    /**
     * Declares the value type to bind for this bean.
     *
     * @return immutable configuration type
     */
    Class<T> snapshotType();

    /**
     * Replace the snapshot in one operation. A reader should use one snapshot per operation.
     *
     * @param snapshot newly bound configuration for this plugin
     */
    void publish(T snapshot);
}
