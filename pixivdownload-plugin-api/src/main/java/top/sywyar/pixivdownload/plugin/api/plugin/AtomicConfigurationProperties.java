package top.sywyar.pixivdownload.plugin.api.plugin;

/**
 * 让插件的 {@code @ConfigurationProperties} Bean 支持原子热重载。插件在创建 Bean 时
 * 绑定初始快照。热重载时，宿主从插件上下文绑定新快照，绑定成功后才发布。
 *
 * @param <T> 不可变的配置类型，通常使用 record
 */
public interface AtomicConfigurationProperties<T> {
    /**
     * 声明宿主为该 Bean 绑定配置时使用的类型。
     *
     * @return 不可变的配置类型
     */
    Class<T> snapshotType();

    /**
     * 一次性替换配置快照。读取方应在一次操作中使用同一份快照。
     *
     * @param snapshot 为此插件新绑定的配置快照
     */
    void publish(T snapshot);
}
