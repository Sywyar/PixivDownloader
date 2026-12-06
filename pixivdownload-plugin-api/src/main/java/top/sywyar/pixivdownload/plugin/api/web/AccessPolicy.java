package top.sywyar.pixivdownload.plugin.api.web;

import java.util.Objects;
import java.util.Set;

/**
 * 路由的<b>访问策略</b>，以及其中可安全投影为 Web UI 可见性的策略子集。
 * <p>
 * 每条 {@link WebRouteContribution} 必须声明一个 {@code AccessPolicy}；宿主鉴权流程按命中路由的策略执行。
 * 路由策略包含两类语义：面向页面身份的常规策略，以及依赖本机来源、GUI token、actuator 分支等额外上下文的
 * 流程策略。后者无法仅凭 {@link Audience} 判定，因此不得用于导航、页面区块或下钻贡献的 {@code visibleTo}。
 * 调用方应在注册 / 聚合期用 {@link #supportsUiVisibility()} 拒绝这类错误声明；当前页面身份的显隐统一通过
 * {@link #isVisibleTo(Audience)} 判定。
 */
public enum AccessPolicy {

    /** 公开：任何人无需鉴权即可访问。 */
    PUBLIC(true, Set.of()),

    /** @deprecated 使用 {@link #ADMIN}。 */
    @Deprecated(forRemoval = true)
    VISITOR(true, Set.of(Audience.ADMIN)),

    /** @deprecated 使用 {@link #INVITED_GUEST}。 */
    @Deprecated(forRemoval = true)
    VISITOR_AND_INVITED_GUEST(true, Set.of(Audience.INVITED_GUEST, Audience.ADMIN)),

    /**
     * 受邀访客可读（通常为 GET/HEAD；POST 端点必须显式声明方法并有测试覆盖）+ 管理员；
     * 用于受邀访客可读的业务页面与其 API。
     */
    INVITED_GUEST(true, Set.of(Audience.INVITED_GUEST, Audience.ADMIN)),

    /** 要求管理员会话。 */
    ADMIN(true, Set.of(Audience.ADMIN)),

    /**
     * 本机放行特例：本地回环请求走快速直通分支；非本地请求回退到管理员会话校验
     * 。用于 {@code /api/downloaded/**} 等本地资产端点。
     */
    LOCAL(false, Set.of()),

    /** 本机可信请求 + 有效 GUI token（{@code /api/gui/**} 双重校验，由内联分支执行）。 */
    GUI(false, Set.of()),

    /**
     * actuator 探针公开端点（health / info，由内联分支放行）。
     * 仅核心宿主 owner 可注册，第三方 contribution 会在注册期被拒绝。
     */
    ACTUATOR_PUBLIC(false, Set.of());

    private final boolean uiVisibility;
    private final Set<Audience> visibleAudiences;

    AccessPolicy(boolean uiVisibility, Set<Audience> visibleAudiences) {
        this.uiVisibility = uiVisibility;
        this.visibleAudiences = Set.copyOf(visibleAudiences);
    }

    /**
     * 本策略是否能仅凭页面身份安全判定 UI contribution 的可见性。
     *
     * @return 满足条件时返回 {@code true}，否则返回 {@code false}
     */
    public boolean supportsUiVisibility() {
        return uiVisibility;
    }

    /**
     * 本策略对给定页面身份是否可见。
     *
     * @throws IllegalStateException 本策略依赖额外流程上下文，不能投影为 UI 可见性
     * @throws NullPointerException audience 为 {@code null}
     * @param audience 访问主体
     * @return 满足条件时返回 {@code true}，否则返回 {@code false}
     */
    public boolean isVisibleTo(Audience audience) {
        if (!uiVisibility) {
            throw new IllegalStateException("access policy cannot be projected to UI visibility: " + this);
        }
        Objects.requireNonNull(audience, "audience");
        return this == PUBLIC || visibleAudiences.contains(audience);
    }
}
