package top.sywyar.pixivdownload.plugin.api.web;

import java.util.Set;
import java.util.Map;

/**
 * 插件声明的路由与访问策略。
 *
 * @param pathPattern              路径模式（Ant 风格，如 {@code /api/content/**}）
 * @param accessPolicy             访问策略（允许的身份组合，见 {@link AccessPolicy}）
 * @param methods                  允许的 HTTP 方法；空集合表示全部方法
 * @param visibleDuringMaintenance 维护窗口（503）期间是否仍可访问
 * @param programPermissions 程序身份按方法显式授予的权限，空映射表示不开放
 * @param trustedWriteOrigins 允许无环境 cookie 的扩展脚本写入来源；不改变路由鉴权
 */
public record WebRouteContribution(
        String pathPattern,
        AccessPolicy accessPolicy,
        Set<HttpMethod> methods,
        boolean visibleDuringMaintenance,
        Set<String> trustedWriteOrigins,
        Map<HttpMethod, ProgramPermission> programPermissions
) {
    /**
     * 创建 {@code WebRouteContribution} 实例。
     *
     * @param pathPattern 路径模式
     * @param accessPolicy 访问策略
     * @param methods 方法集合
     * @param visibleDuringMaintenance 维护窗口期间是否可见
     * @param trustedWriteOrigins 最多四个精确 HTTPS origin，仅适用于无 cookie 的 ADMIN/LOCAL POST
     * @param programPermissions 程序可调用的方法与权限
     */
    public WebRouteContribution {
        methods = Set.copyOf(methods);
        trustedWriteOrigins = Set.copyOf(trustedWriteOrigins);
        programPermissions = Map.copyOf(programPermissions);
        if (!programPermissions.isEmpty()) {
            if (!pathPattern.startsWith("/api/") || pathPattern.contains("**")
                    || pathPattern.startsWith("/api/gui/") || !accessPolicy.supportsUiVisibility())
                throw new IllegalArgumentException("Program permissions require explicit business API routes");
            for (HttpMethod method : programPermissions.keySet()) {
                if ((!methods.isEmpty() && !methods.contains(method))
                        || method == HttpMethod.OPTIONS)
                    throw new IllegalArgumentException("Invalid program permission method");
            }
        }
        if (!trustedWriteOrigins.isEmpty()) {
            if ((accessPolicy != AccessPolicy.ADMIN && accessPolicy != AccessPolicy.LOCAL)
                    || pathPattern.contains("*") || !methods.equals(Set.of(HttpMethod.POST)) || trustedWriteOrigins.size() > 4)
                throw new IllegalArgumentException("Script writes require an exact ADMIN/LOCAL POST route");
            for (String origin : trustedWriteOrigins) {
                java.net.URI uri = java.net.URI.create(origin);
                if (origin.length() > 256 || !"https".equals(uri.getScheme()) || uri.getHost() == null
                        || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                        || !uri.getPath().isEmpty() || uri.getPort() != -1)
                    throw new IllegalArgumentException("Invalid script origin");
            }
        }
        if (accessPolicy == AccessPolicy.VISITOR) accessPolicy = AccessPolicy.ADMIN;
        if (accessPolicy == AccessPolicy.VISITOR_AND_INVITED_GUEST) accessPolicy = AccessPolicy.INVITED_GUEST;
    }

    /**
     * 创建未授权程序访问的路由，保留原有浏览器与脚本策略。
     * @param pathPattern 路径模式
     * @param accessPolicy 访问策略
     * @param methods 方法集合
     * @param visibleDuringMaintenance 维护期间是否可见
     * @param trustedWriteOrigins 可信脚本来源
     */
    public WebRouteContribution(String pathPattern, AccessPolicy accessPolicy, Set<HttpMethod> methods,
                                boolean visibleDuringMaintenance, Set<String> trustedWriteOrigins) {
        this(pathPattern, accessPolicy, methods, visibleDuringMaintenance, trustedWriteOrigins, Map.of());
    }

    /**
     * 显式声明程序可调用的方法及权限；未声明的方法继续拒绝程序身份。
     * @param permissions 方法与局部权限映射
     * @return 带程序权限的新路由
     */
    public WebRouteContribution withProgramPermissions(Map<HttpMethod, ProgramPermission> permissions) {
        return new WebRouteContribution(pathPattern, accessPolicy, methods, visibleDuringMaintenance,
                trustedWriteOrigins, permissions);
    }

    /**
     * 创建未声明跨源脚本写入的路由。
     * @param pathPattern 路径模式
     * @param accessPolicy 访问策略
     * @param methods 方法集合
     * @param visibleDuringMaintenance 维护期间是否可见
     */
    public WebRouteContribution(String pathPattern, AccessPolicy accessPolicy, Set<HttpMethod> methods,
                                boolean visibleDuringMaintenance) {
        this(pathPattern, accessPolicy, methods, visibleDuringMaintenance, Set.of());
    }

    // ── 命名静态工厂（对标 List.of / Optional.of）：声明「指定访问策略 + 全部 HTTP 方法 + 维护窗口不可见」
    //    这一常见档，全插件统一复用。宿主流程专用策略不进入第三方便利工厂；需要限定 HTTP 方法集或
    //    维护期可见的少数特例，继续用标准构造器兜底，宿主仍会按可信 owner 校验策略适用范围。

    /**
     * 公开路由（{@link AccessPolicy#PUBLIC}）：任何人无需鉴权即可访问。
     *
     * @param pathPattern 路径模式
     * @return 方法返回的 {@code WebRouteContribution} 实例
     */
    public static WebRouteContribution publicRoute(String pathPattern) {
        return new WebRouteContribution(pathPattern, AccessPolicy.PUBLIC, Set.of(), false);
    }

    /**
     * @deprecated 使用 {@link #admin(String)}。
     *
     * @param pathPattern 路径模式
     * @return 方法返回的 {@code WebRouteContribution} 实例
     */
    @Deprecated(forRemoval = true)
    public static WebRouteContribution visitor(String pathPattern) {
        return new WebRouteContribution(pathPattern, AccessPolicy.VISITOR, Set.of(), false);
    }

    /**
     * @deprecated 使用 {@link #invitedGuest(String)}。
     *
     * @param pathPattern 路径模式
     * @return 方法返回的 {@code WebRouteContribution} 实例
     */
    @Deprecated(forRemoval = true)
    public static WebRouteContribution visitorAndInvitedGuest(String pathPattern) {
        return new WebRouteContribution(pathPattern, AccessPolicy.VISITOR_AND_INVITED_GUEST, Set.of(), false);
    }

    /**
     * 受邀访客可读 + 登录用户 / 管理员、同时受 monitor 管控（{@link AccessPolicy#INVITED_GUEST}）：
     * 受保护业务页面与其 API。
     *
     * @param pathPattern 路径模式
     * @return 方法返回的 {@code WebRouteContribution} 实例
     */
    public static WebRouteContribution invitedGuest(String pathPattern) {
        return new WebRouteContribution(pathPattern, AccessPolicy.INVITED_GUEST, Set.of(), false);
    }

    /**
     * 管理员专属（{@link AccessPolicy#ADMIN}）：受 monitor 管控、绝不入访客 / 公开清单。
     *
     * @param pathPattern 路径模式
     * @return 方法返回的 {@code WebRouteContribution} 实例
     */
    public static WebRouteContribution admin(String pathPattern) {
        return new WebRouteContribution(pathPattern, AccessPolicy.ADMIN, Set.of(), false);
    }

    /**
     * 本机放行特例（{@link AccessPolicy#LOCAL}）：本地回环直通、远端回退常规鉴权。
     *
     * @param pathPattern 路径模式
     * @return 方法返回的 {@code WebRouteContribution} 实例
     */
    public static WebRouteContribution local(String pathPattern) {
        return new WebRouteContribution(pathPattern, AccessPolicy.LOCAL, Set.of(), false);
    }

    /**
     * {@code /api/gui/**} 双重校验（{@link AccessPolicy#GUI}）：由宿主同时校验本机可信请求与有效 GUI token。
     *
     * @param pathPattern 路径模式
     * @return 方法返回的 {@code WebRouteContribution} 实例
     */
    public static WebRouteContribution gui(String pathPattern) {
        return new WebRouteContribution(pathPattern, AccessPolicy.GUI, Set.of(), false);
    }

    /**
     * 路径是否命中本路由的模式。以 {@code **} 结尾的模式按去掉末尾 {@code **} 后的前缀做 {@code startsWith}
     * 匹配（含 {@code /api/authors**} 这类无尾斜杠前缀）；其它模式允许整段 {@code *} 通配一个路径段
     * （例如带 user-id 的动态段）；无通配符时按精确相等匹配。
     *
     * @param path 路径
     * @return 满足条件时返回 {@code true}，否则返回 {@code false}
     */
    public boolean matches(String path) {
        if (path == null) {
            return false;
        }
        if (pathPattern.endsWith("**")) {
            return path.regionMatches(0, pathPattern, 0, pathPattern.length() - 2);
        }
        if (pathPattern.contains("*")) {
            String[] patternSegments = pathPattern.split("/");
            String[] pathSegments = path.split("/");
            if (patternSegments.length != pathSegments.length) {
                return false;
            }
            for (int i = 0; i < patternSegments.length; i++) {
                if (!patternSegments[i].equals("*") && !patternSegments[i].equals(pathSegments[i])) {
                    return false;
                }
            }
            return true;
        }
        return path.equals(pathPattern);
    }

    /**
     * 本路由是否接受该 HTTP 方法（空方法集表示接受全部方法）。
     *
     * @param method HTTP 方法
     * @return 满足条件时返回 {@code true}，否则返回 {@code false}
     */
    public boolean acceptsMethod(HttpMethod method) {
        return methods.isEmpty() || methods.contains(method);
    }
}
