package top.sywyar.pixivdownload.plugin.api.gui;

/** 内置 GUI 配置分组的稳定 ID。 */
public final class GuiConfigGroups {

    /** 服务配置分组。 */
    public static final String SERVER = "server";
    /** 主数据库配置分组。 */
    public static final String DATABASE = "database";
    /** 下载配置分组。 */
    public static final String DOWNLOAD = "download";
    /** 作品存储方案及其配置分组。 */
    public static final String WORK_STORAGE = "work-storage";
    /** 插件配置分组。 */
    public static final String PLUGINS = "plugins";
    /** 代理配置分组。 */
    public static final String PROXY = "proxy";
    /** 多人模式配置分组。 */
    @Deprecated(forRemoval = true)
    public static final String MULTI_MODE = "multi-mode";
    /** 受邀访客配置分组。 */
    public static final String GUEST_INVITE = "guest-invite";
    /** 安全配置分组。 */
    public static final String SECURITY = "security";
    /** 维护配置分组。 */
    public static final String MAINTENANCE = "maintenance";
    /** HTTPS 配置分组。 */
    public static final String HTTPS = "https";
    /** 更新配置分组。 */
    public static final String UPDATE = "update";
    /** 计划任务配置分组。 */
    public static final String SCHEDULE = "schedule";
    /** AI 配置分组。 */
    public static final String AI = "ai";
    /** 通知配置分组。 */
    public static final String NOTIFICATION = "notification";

    private GuiConfigGroups() {
    }
}
