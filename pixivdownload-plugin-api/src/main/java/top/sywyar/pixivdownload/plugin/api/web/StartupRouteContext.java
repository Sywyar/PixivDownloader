package top.sywyar.pixivdownload.plugin.api.web;

/** {@code /redirect} 使用的启动路由选择上下文。 */
public enum StartupRouteContext {
    /** 单用户模式的默认落点上下文。 */
    SOLO,

    /** 多用户模式的默认落点上下文。 */
    @Deprecated(forRemoval = true)
    MULTI
}
