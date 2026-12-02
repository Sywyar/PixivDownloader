package top.sywyar.pixivdownload.plugin.api.web;

/**
 * Web UI contribution 与业务落点消费的<b>页面身份</b>。
 * <p>
 * 页面请求投影为管理员或邀请访客，供导航、页面区块与下钻链接选择可见内容。
 * 具体路由的授权由 {@link AccessPolicy} 声明。
 */
public enum Audience {

    /** @deprecated 保留旧插件二进制兼容。宿主不再从请求解析此身份。 */
    @Deprecated(forRemoval = true)
    VISITOR,

    /** 持邀请会话的受邀访客（按邀请码限流）。 */
    INVITED_GUEST,

    /** 经 setup 登录的管理员。 */
    ADMIN
}
