package top.sywyar.pixivdownload.plugin.api.gui;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 桌面界面可消费的稳定、工具包无关宿主业务契约。
 */
public interface DesktopUiHost extends DesktopUiToolHost {
    /** 选择新作品存储位置的宿主配置键。 */
    String WORK_STORAGE_SELECTOR = "download.storage-location";

    /** {@return 后端活动时可用的本地模板导入入口} */
    default Optional<top.sywyar.pixivdownload.plugin.api.gui.importing.LocalArtworkImports> localArtworkImports() {
        return Optional.empty();
    }
    /**
     * 解析设置草稿，不要求后端运行，也不保存配置。
     * @param value 路径预设 JSON
     * @return 校验后的路径预设
     */
    default List<top.sywyar.pixivdownload.plugin.api.gui.importing.LocalArtworkImports.Preset> parseLocalImportPresets(String value) {
        throw new UnsupportedOperationException("LOCAL_IMPORT_UNAVAILABLE");
    }
    /**
     * 校验并编码预设草稿，不保存配置。
     * @param presets 待编码的路径预设
     * @return 可保存的路径预设 JSON
     */
    default String formatLocalImportPresets(List<top.sywyar.pixivdownload.plugin.api.gui.importing.LocalArtworkImports.Preset> presets) {
        throw new UnsupportedOperationException("LOCAL_IMPORT_UNAVAILABLE");
    }
    /** 保存已确认的本地导入预设，并供后续扫描使用；不提交其它配置草稿。
     * @param value 经校验的路径预设 JSON
     * @throws IOException 持久化失败
     */
    default void saveLocalImportPresets(String value) throws IOException {
        throw new UnsupportedOperationException("LOCAL_IMPORT_UNAVAILABLE");
    }
    /** {@return 活动文件导入能力；缺席时不显示入口} */
    default List<top.sywyar.pixivdownload.plugin.api.gui.importing.DesktopFileImportTool> fileImportTools() {
        return List.of();
    }

    /**
     * 取得绑定到精确文件导入工具发布身份的可撤回代理。
     * @param identity 精确发布身份
     * @return 可撤回命令；缺席或换代时明确拒绝
     */
    default top.sywyar.pixivdownload.plugin.api.gui.importing.DesktopFileImportTool.Source fileImportTool(
            top.sywyar.pixivdownload.plugin.api.gui.importing.DesktopFileImportTool.Identity identity) {
        throw new top.sywyar.pixivdownload.plugin.api.gui.importing.DesktopFileImportTool.OperationException(
                DesktopUiText.key("gui.message.backend-busy"));
    }

    /**
     * {@return 活动媒体维护能力的纯值快照；缺席时不显示工具入口}
     */
    default List<top.sywyar.pixivdownload.plugin.api.gui.media.DesktopMediaTool> mediaTools() {
        return List.of();
    }

    /**
     * 取得绑定到精确媒体工具发布身份的可撤回代理。
     *
     * @param identity 发现期的精确 publication
     * @return 可撤回的业务代理；撤回或后端停止时拒绝命令，不改投替代来源
     */
    default top.sywyar.pixivdownload.plugin.api.gui.media.DesktopMediaTool.Source mediaTool(
            top.sywyar.pixivdownload.plugin.api.gui.media.DesktopMediaTool.Identity identity) {
        throw new top.sywyar.pixivdownload.plugin.api.gui.media.DesktopMediaTool.OperationException(
                DesktopUiText.key("gui.message.backend-busy"));
    }

    /**
     * {@return 桌面界面显示的产品名称}
     */
    String applicationName();

    /**
     * {@return 公开项目 URL}
     */
    String projectUrl();

    /**
     * {@return 公开发布页 URL}
     */
    String releasesUrl();

    /**
     * {@return 默认稳定版更新清单 URL}
     */
    String defaultUpdateManifestUrl();

    /**
     * {@return 默认 Nightly 更新清单 URL}
     */
    String defaultNightlyUpdateManifestUrl();

    /**
     * {@return 宿主拥有的应用配置端口}
     */
    ConfigFile applicationConfig();

    /** {@return 可选的宿主环境迁移能力；缺席时不提供迁移操作入口} */
    default java.util.Optional<DesktopEnvironmentTransfer> environmentTransfer() {
        return java.util.Optional.empty();
    }

    /** {@return 在线后端的作品存储迁移入口} */
    default Optional<DesktopWorkStorageMigration> workStorageMigration() { return Optional.empty(); }

    /** {@return 可选的进程级数据库配置能力；缺席时不提供连接检查} */
    default Optional<DesktopDatabaseSettings> databaseSettings() {
        return Optional.empty();
    }

    /**
     * {@return 宿主拥有的核心配置分组语义}
     */
    List<GuiConfigGroupContribution> coreConfigGroups();

    /**
     * {@return 宿主拥有的核心配置字段语义}
     */
    List<GuiConfigFieldContribution> coreConfigFields();

    /**
     * Resolve a draft storage location, including host-defined aliases, without accessing the store.
     * @param selector configured storage location
     * @return provider ID, or an empty result for an unrecognized location
     */
    java.util.Optional<String> workStorageProvider(String selector);

    /** {@return 宿主字段的语义组合；字段与保存仍使用原有配置目录} */
    default List<GuiConfigSectionContribution> coreConfigSections() { return List.of(); }

    /**
     * 取得指定插件的配置读写端口。
     *
     * @param pluginId 已验证的插件 id
     * @return 宿主拥有的插件 properties 配置端口
     */
    ConfigFile pluginConfig(String pluginId);

    /**
     * {@return 桌面语言选择器中可见的 locale}
     */
    java.util.List<UiLocale> visibleLocales();

    /**
     * 将已保存的语言标签或别名匹配到可见语言。
     *
     * @param tag 已持久化的 locale 标签或别名
     * @return 匹配的可见 locale；没有时为空
     */
    java.util.Optional<UiLocale> matchLocale(String tag);

    /**
     * 按宿主语言策略解析目标语言及其回退顺序。
     *
     * @param requested 请求的 locale
     * @return 解析后的 locale 及从目标语言到源语言的有序回退链
     */
    UiLocaleResolution resolveLocale(java.util.Locale requested);

    /**
     * {@return 应用宿主策略后检测到的系统 locale}
     */
    java.util.Locale detectSystemLocale();

    /**
     * 按宿主路径规则移除路径值末尾的分隔符。
     *
     * @param value 路径值
     * @return 不含末尾分隔符的路径值
     */
    String stripTrailingPathSeparators(String value);

    /**
     * {@return 默认代理主机}
     */
    String defaultProxyHost();

    /**
     * {@return 默认代理端口}
     */
    int defaultProxyPort();

    /**
     * {@return setup 接受的最小密码长度}
     */
    int minimumPasswordLength();

    /**
     * {@return setup 建议的密码长度}
     */
    int recommendedPasswordLength();

    /**
     * {@return 默认维护时间}
     */
    String defaultMaintenanceTime();

    /**
     * 检查维护时间是否符合宿主接受的格式。
     *
     * @param value 维护时间值
     * @return 该值是否有效
     */
    boolean validMaintenanceTime(String value);

    /**
     * {@return 宿主保留的仓库 id}
     */
    java.util.Set<String> reservedPluginRepositoryIds();

    /**
     * 批量校验并规范化待访问的配置键。
     *
     * @param keys 配置键
     * @return 已验证并规范化的键
     * @throws IOException 无法完成验证时抛出
     */
    java.util.Set<String> validatedConfigKeys(java.util.Collection<String> keys) throws
            java.io.IOException;

    /**
     * 批量校验并规范化待保存的配置值。
     *
     * @param values 配置值
     * @return 已验证并规范化的值
     * @throws IOException 无法完成验证时抛出
     */
    java.util.Map<String, String> validatedConfigValues(java.util.Map<String, String> values) throws
            java.io.IOException;

    /**
     * 校验并规范化单个配置键。
     *
     * @param key 配置键
     * @return 已验证并规范化的键
     * @throws IOException 键无效时抛出
     */
    String requireSafeConfigKey(String key) throws java.io.IOException;

    /**
     * 校验并规范化单个配置值。
     *
     * @param value 配置值
     * @return 已验证并规范化的值
     * @throws IOException 值无效时抛出
     */
    String requireSafeConfigValue(String value) throws java.io.IOException;

    /**
     * 保存前校验宿主拥有的配置字段；不适用的字段无需额外校验。
     *
     * @param key 配置键
     * @param value 待保存的值
     * @throws java.io.IOException 值不符合宿主约束时
     */
    void validateCoreConfigValue(String key, String value) throws java.io.IOException;

    /**
     * 校验非空的最终作品目录模板，供所有配置 owner 与桌面 provider 共用。
     * @param value 模板原文，空值留给字段的必填或回退语义处理
     * @throws java.io.IOException 模板无效，消息可直接展示
     */
    void validateDirectoryTemplate(String value) throws java.io.IOException;

    /** 校验新固定目录可由当前模板原样表示；校验失败时不得提交关联的路径前缀修改。
     * @param root 用户选择的目录
     * @throws java.io.IOException 目录无法表示或配置读取失败，消息可直接展示
     */
    void validateDownloadTemplateRoot(String root) throws java.io.IOException;

    /**
     * 目录迁移确认后保存默认模板的新固定前缀，保留作品模板后缀与独立模式覆盖。
     * @param root 用户确认的新固定目录
     * @return 已保存的默认模板
     * @throws java.io.IOException 配置读取或保存失败
     */
    String saveDownloadTemplateRoot(String root) throws java.io.IOException;

    /**
     * 从宿主拥有的配置文件读取结构化插件仓库。
     *
     * @param configFile 宿主拥有的配置文件
     * @return 结构化仓库条目
     * @throws IOException 无法读取配置时抛出
     */
    default List<RepositoryConfigEntry> readPluginRepositories(ConfigFile configFile) throws
            IOException {
        throw new UnsupportedOperationException(
                "Plugin repository persistence is not supported by this host");
    }

    /**
     * 向宿主拥有的配置文件写入结构化插件仓库。
     *
     * @param configFile 宿主拥有的配置文件
     * @param entries    结构化仓库条目
     * @throws IOException 无法写入配置时抛出
     */
    default void writePluginRepositories(
            ConfigFile configFile,
            List<RepositoryConfigEntry> entries
    ) throws IOException {
        throw new UnsupportedOperationException(
                "Plugin repository persistence is not supported by this host");
    }

    /**
     * 在既有限制内读取描述符事实，不改变配置或信任状态。
     *
     * @param descriptorUrl 仓库描述符的公网 HTTPS 地址
     * @return 待用户核对的仓库与信任事实
     * @throws IOException 描述符无法获取或未通过校验时抛出
     */
    default RepositoryImportPreview previewPluginRepository(String descriptorUrl) throws IOException {
        throw new UnsupportedOperationException("Repository descriptor import is not supported by this host");
    }

    /**
     * 复验已确认的描述符并返回草稿；持久化由 writePluginRepositories 完成。
     *
     * @param descriptorUrl 已预览的仓库描述符地址
     * @param expectedSha256 用户确认的描述符 SHA-256
     * @param trustConfirmed 用户是否已核对并确认信任该仓库
     * @return 通过复验的仓库配置草稿
     * @throws IOException 描述符无法获取、事实变化或信任校验失败时抛出
     */
    default RepositoryConfigEntry preparePluginRepository(
            String descriptorUrl,
            String expectedSha256,
            boolean trustConfirmed
    ) throws IOException {
        throw new UnsupportedOperationException("Repository descriptor import is not supported by this host");
    }

    /**
     * {@return 以纯配置值表示的内置官方仓库信任根}
     */
    default TrustedKeyConfigEntry officialPluginRepositoryKey() {
        throw new UnsupportedOperationException(
                "The official plugin repository key is not supported by this host");
    }

    /**
     * 宿主拥有的配置持久化端口。
     */
    interface ConfigFile {
        /**
         * 串行执行短配置事务，覆盖快照、写入和失败回滚；回调不得启动异步工作。
         * 宿主提供的同一文件各句柄共享锁，避免恢复旧快照覆盖另一入口已经保存的配置。
         *
         * @param operation 同步文件操作
         * @throws IOException 操作失败时原样传播，回滚仍由调用方完成
         */
        default void withWriteLock(IoOperation operation) throws IOException {
            synchronized (this) { operation.run(); }
        }
        /**
         * 读取一个配置键对应的值。
         *
         * @param key 配置键
         * @return 已配置的值；不存在时为 {@code null}
         * @throws IOException 无法读取文件时抛出
         */
        default String read(String key) throws java.io.IOException {
            return readAll(java.util.Set.of(key)).get(key);
        }

        /**
         * 批量读取指定配置键对应的值。
         *
         * @param keys 配置键
         * @return 按名称索引的已配置值
         * @throws IOException 无法读取文件时抛出
         */
        java.util.Map<String, String> readAll(java.util.Collection<String> keys) throws
                java.io.IOException;

        /**
         * 写入一个配置值，null 按空字符串保存。
         *
         * @param key   配置键
         * @param value 配置值
         * @throws IOException 无法写入文件时抛出
         */
        default void write(String key, String value) throws java.io.IOException {
            writeAll(java.util.Map.of(key, value == null ? "" : value));
        }

        /**
         * 批量写入配置值。
         *
         * @param values 配置值
         * @throws IOException 无法写入文件时抛出
         */
        void writeAll(java.util.Map<String, String> values) throws java.io.IOException;

        /**
         * 从配置文件中移除指定的键。
         *
         * @param keys 配置键
         * @throws IOException 无法写入文件时抛出
         */
        void removeAll(java.util.Collection<String> keys) throws java.io.IOException;

        /**
         * 捕获配置文件的精确状态，供写入失败后回滚。
         *
         * @return 用于回滚的精确文件状态
         * @throws IOException 无法读取文件时抛出
         */
        ConfigSnapshot snapshot() throws java.io.IOException;

        /**
         * 恢复先前捕获的配置文件状态。
         *
         * @param snapshot 要恢复的精确文件状态
         * @throws IOException 无法恢复文件时抛出
         */
        void restore(ConfigSnapshot snapshot) throws java.io.IOException;
    }

    /**
     * 宿主拥有的配置文件的精确逐行快照。
     *
     * @param existed 文件是否存在
     * @param lines 精确文件行
     */
    record ConfigSnapshot(boolean existed, java.util.List<String> lines) {
        /**
         * 对快照行执行防御性复制。
         *
         * @param existed 文件是否存在
         * @param lines   精确文件行
         */
        public ConfigSnapshot {
            lines = java.util.List.copyOf(lines == null ? java.util.List.of() : lines);
        }
    }

    /**
     * 桌面 locale 描述符。
     *
     * @param tag BCP 47 语言标签
     * @param nativeName 语言自身的显示名称
     * @param resourceSuffix 对应翻译资源的文件名后缀
     */
    record UiLocale(String tag, String nativeName, String resourceSuffix) {
        /**
         * {@return 此描述符对应的 JDK locale}
         */
        public java.util.Locale toLocale() {
            return java.util.Locale.forLanguageTag(tag);
        }
    }

    /**
     * 已解析的桌面 locale 与回退链。
     *
     * @param target 已解析的目标 locale
     * @param fallbackChain 有序回退链
     */
    record UiLocaleResolution(
            UiLocale target,
            java.util.List<UiLocale> fallbackChain
    ) {
        /**
         * 对回退链执行防御性复制。
         *
         * @param target        已解析的目标 locale
         * @param fallbackChain 有序回退链
         */
        public UiLocaleResolution {
            fallbackChain = java.util.List.copyOf(fallbackChain);
        }
    }

    /**
     * 桌面界面渲染的稳定仓库代理选项。
     */
    enum RepositoryProxyPolicy {
        /**
         * 要求 HTTPS 直连。
         */
        DIRECT_STRICT("direct-strict"),
        /**
         * 允许使用已配置的受信代理。
         */
        PROXY_TRUSTED("proxy-trusted"),
        /**
         * 使用自定义仓库策略。
         */
        CUSTOM("custom");
        /**
         * 默认仓库代理策略。
         */
        public static final RepositoryProxyPolicy DEFAULT = DIRECT_STRICT;
        private final String configId;

        RepositoryProxyPolicy(String configId) {
            this.configId = configId;
        }

        /**
         * {@return 持久化的策略 id}
         */
        public String configId() {
            return configId;
        }

        /**
         * 按持久化标识解析仓库代理策略，未知值使用默认策略。
         *
         * @param raw 持久化的策略 id
         * @return 匹配的策略；没有时返回默认值
         */
        public static RepositoryProxyPolicy fromConfig(String raw) {
            if (raw != null) {
                for (RepositoryProxyPolicy policy : values()) {
                    if (policy.configId.equalsIgnoreCase(raw.trim())) {
                        return policy;
                    }
                }
            }
            return DEFAULT;
        }
    }

    /**
     * 返回本地化的宿主消息。
     *
     * @param code      稳定消息码
     * @param arguments 消息参数
     * @return 本地化消息
     */
    String message(String code, Object... arguments);

    /**
     * 返回应用版本。
     *
     * @return 应用版本
     */
    String applicationVersion();

    /**
     * 返回宿主构建时写入的渠道，只供展示，不决定更新策略。
     * 此只读事实由进程宿主拥有，不随插件启停变化，也没有持久化副作用。
     *
     * @return 构建渠道；元数据缺失或无法识别时为 {@link BuildChannel#UNKNOWN}
     */
    BuildChannel applicationBuildChannel();

    /** 宿主构建元数据中的渠道，与当前进程的开发模式无关。 */
    enum BuildChannel {
        /** 本地源码构建，未指定发行渠道。 */
        LOCAL,
        /** 通过发行流程生成的构建。 */
        RELEASE,
        /** 通过每夜流程生成的构建。 */
        NIGHTLY,
        /** 构建元数据缺失或渠道无法识别。 */
        UNKNOWN
    }

    /**
     * 返回当前宿主进程是否启用了插件开发模式，不通过 IDE 或版本字符串推断。
     * 此只读事实由进程宿主拥有，不随插件启停变化，也没有持久化副作用。
     *
     * @return 当前进程的开发模式开关
     */
    boolean developmentMode();

    /**
     * 返回进程是否由打包后的可执行文件启动。
     *
     * @return 进程是否由可执行文件启动
     */
    boolean launchedFromExecutable();

    /**
     * 返回当前版本是否为 Nightly 构建。
     *
     * @return 当前版本是否为 Nightly
     */
    boolean currentVersionNightly();

    /**
     * 返回调用本地 GUI API 所需的密钥 token。
     *
     * @return 用于 GUI API 的 token
     */
    String guiToken();

    /**
     * 返回承载 GUI token 的 HTTP header 名称。
     *
     * @return GUI token header 名称
     */
    String guiTokenHeader();

    /**
     * 返回应用数据目录。
     *
     * @return 数据目录
     */
    Path dataDirectory();

    /**
     * 返回公开插件安装目录。
     *
     * @return 插件安装目录
     */
    Path pluginsDirectory();

    /**
     * 返回插件拥有的配置路径。
     *
     * @param pluginId  已验证的插件 id
     * @param extension 不含前导点的文件扩展名
     * @return 插件拥有的配置路径
     */
    Path resolvePluginConfigPath(String pluginId, String extension);

    /**
     * 返回应用根目录对应的图片分类器状态路径。
     *
     * @param rootFolder 应用根目录
     * @return 图片分类器状态路径
     */
    Path resolveImageClassifierPath(String rootFolder);

    /**
     * 返回应用根目录对应的 setup 配置路径。
     *
     * @param rootFolder 应用根目录
     * @return setup 配置路径
     */
    Path resolveSetupConfigPath(String rootFolder);

    /**
     * 返回已配置的下载根目录，缺失时返回给定回退值。
     *
     * @param configPath        宿主配置路径
     * @param defaultRootFolder 回退根目录
     * @return 已配置或回退的下载根目录
     */
    String readDownloadRootFromConfig(Path configPath, String defaultRootFolder);

    /**
     * 返回规范化的应用根目录。
     *
     * @param rootFolder 要规范化的根目录
     * @return 规范化后的根目录
     */
    String normalizeRootFolder(String rootFolder);

    /**
     * 使用操作系统浏览器打开一个受信应用 URI。
     *
     * @param uri 受信应用 URI
     * @throws Exception 操作系统无法打开该 URI 时抛出
     */
    default void openExternalUri(java.net.URI uri) throws Exception {
        throw new UnsupportedOperationException(
                "Opening external URIs is not supported by this host");
    }

    /**
     * 使用操作系统默认应用打开一个受信本地路径。
     *
     * @param path 受信本地路径
     * @throws Exception 操作系统无法打开该路径时抛出
     */
    default void openLocalPath(Path path) throws Exception {
        throw new UnsupportedOperationException("Opening local paths is not supported by this host");
    }

    /**
     * 将纯文本复制到桌面剪贴板。
     *
     * @param text 要复制的文本
     * @throws Exception 桌面剪贴板不可用时抛出
     */
    default void copyText(String text) throws Exception {
        throw new UnsupportedOperationException(
                "The desktop clipboard is not supported by this host");
    }

    /**
     * 返回当前后端生命周期快照。
     *
     * @return 后端快照
     */
    BackendSnapshot backendSnapshot();

    /**
     * 查询当前后端的监听端口，供本实例的桌面链接与状态展示使用。
     * 宿主拥有此只读事实；后端未运行或宿主不提供动态端口时返回调用方的启动端口，
     * 后端重启后应重新查询，不持久化该值。
     *
     * @param startupPort 本次桌面启动时的端口
     * @return 当前监听端口，尚不可用时为 startupPort
     */
    default int backendPort(int startupPort) { return startupPort; }

    /**
     * 构造当前实例的用户访问地址，协议、域名和实际端口由宿主统一提供。
     * 后端重启后重新查询；未启动时返回宿主配置的预览地址，不表示服务可达。
     * 这是宿主只读能力，无插件 publication 或持久化副作用；不支持时明确拒绝。
     *
     * @param path 应用内路径，可带查询参数；空值返回服务根地址
     * @return 当前实例的绝对 URI
     */
    default java.net.URI backendUri(String path) {
        throw new UnsupportedOperationException("Backend addresses are not supported by this host");
    }

    /**
     * 订阅后端生命周期变化。
     *
     * @param listener 生命周期监听器
     * @return 订阅句柄
     */
    AutoCloseable subscribeBackend(Consumer<BackendSnapshot> listener);

    /**
     * 启动后端，并在成功后调用回调。
     *
     * @param afterStart 成功回调
     * @return 操作是否被接受
     */
    boolean startBackend(Runnable afterStart);

    /**
     * 停止后端，并在成功后调用回调。
     *
     * @param afterStop 成功回调
     * @return 操作是否被接受
     */
    default boolean stopBackend(Runnable afterStop) { return stopBackend(afterStop, null); }

    /**
     * 请求停止后端。接受请求后，只回调该请求的一个终态；失败时后端仍可能持有资源。
     * @param afterStop 确认关闭后的回调，可为空
     * @param onFailure 异步停服失败回调，可为空
     * @return 请求是否被接受；立即拒绝时不调用回调
     */
    boolean stopBackend(Runnable afterStop, Consumer<Throwable> onFailure);

    /**
     * 重启后端，并在成功后调用回调。
     *
     * @param afterRestart 成功回调
     * @return 操作是否被接受
     */
    boolean restartBackend(Runnable afterRestart);

    /**
     * 通过已认证的本地 GUI 端点请求完整重启应用进程。
     *
     * @return 重启请求是否被接受
     */
    default boolean restartApplication() {
        GuiResponse response = guiPostJson("restart", Map.of(), 5000);
        return response.reachable() && response.is2xx();
    }

    /**
     * 请求当前应用进程优雅退出。
     * Renderer 必须把进程所有权交给宿主，不得自行终止 JVM。
     */
    default void requestApplicationExit() {
        throw new UnsupportedOperationException("Application exit is not supported by this host");
    }

    /**
     * 返回是否支持操作系统自动启动。
     *
     * @return 是否支持自动启动
     */
    boolean autoStartSupported();

    /**
     * 返回是否已启用操作系统自动启动。
     *
     * @return 是否已启用自动启动
     */
    boolean autoStartEnabled();

    /**
     * 更新操作系统自动启动状态。
     *
     * @param enabled 请求的状态
     * @throws IOException          无法更新操作系统条目时抛出
     * @throws InterruptedException 更新过程被中断时抛出
     */
    void setAutoStartEnabled(boolean enabled) throws IOException, InterruptedException;

    /**
     * 读取一个插件拥有的凭据。
     *
     * @param ownerPluginId 凭据 owner id
     * @return 已解密的凭据值
     * @throws IOException 无法读取凭据存储时抛出
     */
    Map<String, String> readCredentials(String ownerPluginId) throws IOException;

    /**
     * 应用一个插件的凭据更新。
     *
     * @param ownerPluginId 凭据 owner id
     * @param updates       凭据更新
     * @throws IOException 无法更新凭据存储时抛出
     */
    void updateCredentials(
            String ownerPluginId,
            Map<String, String> updates
    ) throws IOException;

    /**
     * 持有所请求的凭据 owner 锁时执行操作。
     *
     * @param ownerPluginIds 凭据 owner id
     * @param operation      要执行的操作
     * @throws IOException 获取锁或执行操作失败时抛出
     */
    void withCredentialLocks(
            Collection<String> ownerPluginIds,
            IoOperation operation
    ) throws
            IOException;

    /**
     * 捕获一个插件拥有的加密凭据文件。
     *
     * @param ownerPluginId 凭据 owner id
     * @return 防御性凭据快照
     * @throws IOException 无法读取凭据存储时抛出
     */
    CredentialSnapshot snapshotCredentials(String ownerPluginId) throws IOException;

    /**
     * 恢复先前捕获的凭据快照。
     *
     * @param ownerPluginId 凭据 owner id
     * @param snapshot      要恢复的快照
     * @throws IOException 无法恢复凭据存储时抛出
     */
    void restoreCredentials(
            String ownerPluginId,
            CredentialSnapshot snapshot
    ) throws IOException;

    /**
     * 对宿主拥有的本地 GUI API 执行一次已认证请求。
     *
     * @param request 工具包中立的 GUI 请求
     * @return 工具包中立的 GUI 响应
     */
    default GuiResponse exchangeGui(GuiRequest request) {
        throw new UnsupportedOperationException("Local GUI requests are not supported by this host");
    }

    /**
     * 读取一个本地 GUI 端点。相对路径在 {@code /api/gui/} 下解析。
     *
     * @param path              相对或绝对的本地 GUI 路径
     * @param readTimeoutMillis 读取超时毫秒数
     * @return 工具包中立的 GUI 响应
     */
    default GuiResponse guiGet(String path, int readTimeoutMillis) {
        return exchangeGui(GuiRequest.get(path, readTimeoutMillis));
    }

    /**
     * {@return 当前受保护的本机控制中心快照响应}
     */
    default GuiResponse controlCenterSnapshot() {
        return guiGet("control-center", 2_000);
    }

    /**
     * 向一个本地 GUI 端点提交与 JSON 兼容的 JDK 值。
     *
     * @param path              相对或绝对的本地 GUI 路径
     * @param body              与 JSON 兼容的 JDK 值
     * @param readTimeoutMillis 读取超时毫秒数
     * @return 工具包中立的 GUI 响应
     */
    default GuiResponse guiPostJson(
            String path,
            Object body,
            int readTimeoutMillis
    ) {
        return exchangeGui(GuiRequest.json(
                path,
                body,
                readTimeoutMillis,
                null
        ));
    }

    /**
     * 携带发现期绑定的 owner header，提交插件拥有的 GUI 动作。
     *
     * @param path              相对或绝对的本地 GUI 路径
     * @param body              与 JSON 兼容的 JDK 值
     * @param readTimeoutMillis 读取超时毫秒数
     * @param ownerPluginId     发现期绑定的 owner 插件 id
     * @return 工具包中立的 GUI 响应
     */
    default GuiResponse guiPostJson(
            String path,
            Object body,
            int readTimeoutMillis,
            String ownerPluginId
    ) {
        return exchangeGui(GuiRequest.json(
                path,
                body,
                readTimeoutMillis,
                ownerPluginId
        ));
    }

    /**
     * 向一个本地 GUI 端点发送表单请求。
     *
     * @param method            HTTP 方法
     * @param path              相对或绝对的本地 GUI 路径
     * @param body              表单编码正文；没有时为 {@code null}
     * @param readTimeoutMillis 读取超时毫秒数
     * @return 工具包中立的 GUI 响应
     */
    default GuiResponse guiForm(
            String method,
            String path,
            String body,
            int readTimeoutMillis
    ) {
        return exchangeGui(GuiRequest.form(
                method,
                path,
                body,
                readTimeoutMillis
        ));
    }

    /**
     * 读取由应用宿主进程拥有的桌面窗口状态。该状态不属于插件 publication；宿主不支持、文件缺失、
     * 损坏或不可读取时返回空，provider 必须使用自己的默认窗口状态继续启动。
     *
     * @return 上次关闭桌面窗口时保存的普通窗口尺寸与最大化状态；没有可用状态时为空
     */
    default Optional<WindowStateSnapshot> loadWindowState() {
        return Optional.empty();
    }

    /**
     * 尽力保存由应用宿主进程拥有的工具包无关桌面窗口状态。最大化时的宽高仍表示最后一次普通窗口
     * 尺寸；状态不含坐标、凭据或其它敏感信息。该持久化是非权威辅助效果，失败时返回 {@code false}，
     * 不阻止窗口关闭，也不受插件 quiesce 或 publication 换代影响。
     *
     * @param state 窗口状态
     * @return 状态是否已持久化
     */
    default boolean saveWindowState(WindowStateSnapshot state) {
        return false;
    }

    /**
     * 返回宿主拥有的引导持久化快照。
     *
     * @param rootFolder 应用根目录
     * @return 引导状态
     */
    default OnboardingSnapshot onboardingState(String rootFolder) {
        throw new UnsupportedOperationException("Onboarding state is not supported by this host");
    }

    /**
     * 持久化当前引导页进度。
     *
     * @param step 当前引导页索引
     * @return 状态是否已持久化
     */
    default boolean saveOnboardingProgress(int step) {
        return false;
    }

    /**
     * 持久化已查看引导的状态。
     *
     * @return 状态是否已持久化
     */
    default boolean markOnboardingSeen() {
        return false;
    }

    /**
     * 持久化已完成引导代理配置的状态。
     *
     * @return 状态是否已持久化
     */
    default boolean markOnboardingProxyConfigured() {
        return false;
    }

    /**
     * 持久化引导已完成的状态。
     *
     * @return 状态是否已持久化
     */
    default boolean markOnboardingFinished() {
        return false;
    }

    /**
     * 清除宿主保存的引导状态。
     *
     * @return 状态是否已清除
     */
    default boolean clearOnboardingState() {
        return false;
    }

    /**
     * 本地 GUI 传输支持的请求正文编码。
     */
    enum GuiBodyFormat {
        /**
         * 请求没有正文。
         */
        NONE,
        /**
         * 请求正文是与 JSON 兼容的 JDK 值。
         */
        JSON,
        /**
         * 请求正文采用表单编码。
         */
        FORM
    }

    /**
     * 工具包中立的本地 GUI 请求。
     *
     * @param method HTTP 方法
     * @param path 相对或绝对的本地 GUI 路径
     * @param body 请求正文
     * @param bodyFormat 请求正文格式
     * @param readTimeoutMillis 读取超时毫秒数
     * @param maxResponseBytes 接受的最大响应大小
     * @param ownerPluginId 发现期绑定的 owner 插件 id；没有时为空
     * @param languageTag 请求的响应语言
     */
    record GuiRequest(
            String method,
            String path,
            Object body,
            GuiBodyFormat bodyFormat,
            int readTimeoutMillis,
            int maxResponseBytes,
            String ownerPluginId,
            String languageTag
    ) {
        private static final int MAX_GET_BYTES = 1024 * 1024;
        private static final int MAX_POST_BYTES = 64 * 1024;

        /**
         * 验证并规范化一个本地 GUI 请求。
         *
         * @param method            HTTP 方法
         * @param path              相对或绝对的本地 GUI 路径
         * @param body              请求正文
         * @param bodyFormat        请求正文格式
         * @param readTimeoutMillis 读取超时毫秒数
         * @param maxResponseBytes  接受的最大响应大小
         * @param ownerPluginId     发现期绑定的 owner 插件 id；没有时为空
         * @param languageTag       请求的响应语言
         */
        public GuiRequest {
            method = method == null ? "GET" : method.trim().toUpperCase(java.util.Locale.ROOT);
            if (!method.equals("GET") && !method.equals("POST")) {
                throw new IllegalArgumentException("Only GET and POST are supported");
            }
            String requestedPath = path == null ? "" : path.trim();
            path = requestedPath.startsWith("/api/gui/") ? requestedPath : "/api/gui/" + requestedPath.replaceFirst(
                    "^/+",
                    ""
            );
            if (path.contains("..") || path.indexOf('\r') >= 0 || path.indexOf('\n') >= 0) {
                throw new IllegalArgumentException("Unsafe local GUI path");
            }
            bodyFormat = bodyFormat == null ? GuiBodyFormat.NONE : bodyFormat;
            readTimeoutMillis = Math.max(1, readTimeoutMillis);
            maxResponseBytes = Math.max(1, maxResponseBytes);
            ownerPluginId = ownerPluginId == null || ownerPluginId.isBlank() ? null : ownerPluginId.trim();
            languageTag = languageTag == null || languageTag.isBlank() ? java.util.Locale.getDefault().toLanguageTag() : languageTag;
        }

        /**
         * 构造限制响应大小的本地 GUI GET 请求。
         *
         * @param path    相对或绝对的本地 GUI 路径
         * @param timeout 读取超时毫秒数
         * @return 有界 GET 请求
         */
        public static GuiRequest get(String path, int timeout) {
            return new GuiRequest(
                    "GET",
                    path,
                    null,
                    GuiBodyFormat.NONE,
                    timeout,
                    MAX_GET_BYTES,
                    null,
                    null
            );
        }

        /**
         * 构造限制响应大小的本地 GUI JSON POST 请求。
         *
         * @param path          相对或绝对的本地 GUI 路径
         * @param body          与 JSON 兼容的 JDK 值
         * @param timeout       读取超时毫秒数
         * @param ownerPluginId 发现期绑定的 owner 插件 id；没有时为空
         * @return 有界 JSON POST 请求
         */
        public static GuiRequest json(
                String path,
                Object body,
                int timeout,
                String ownerPluginId
        ) {
            return new GuiRequest(
                    "POST",
                    path,
                    body,
                    GuiBodyFormat.JSON,
                    timeout,
                    MAX_POST_BYTES,
                    ownerPluginId,
                    null
            );
        }

        /**
         * 构造限制响应大小的本地 GUI 表单请求。
         *
         * @param method  HTTP 方法
         * @param path    相对或绝对的本地 GUI 路径
         * @param body    表单编码正文；没有时为 {@code null}
         * @param timeout 读取超时毫秒数
         * @return 有界表单请求
         */
        public static GuiRequest form(
                String method,
                String path,
                String body,
                int timeout
        ) {
            return new GuiRequest(
                    method,
                    path,
                    body,
                    body == null ? GuiBodyFormat.NONE : GuiBodyFormat.FORM,
                    timeout,
                    MAX_POST_BYTES,
                    null,
                    null
            );
        }
    }

    /**
     * 一次本地 GUI 请求的可达性、HTTP 状态与解析后响应。
     *
     * @param reachable 是否已到达本地端点
     * @param status HTTP 状态；不可达时为零
     * @param body 可用时的解析后响应正文
     * @param rawBody 原始响应正文
     * @param bodyLimitExceeded 响应是否超过大小上限
     */
    record GuiResponse(
            boolean reachable,
            int status,
            GuiValue body,
            String rawBody,
            boolean bodyLimitExceeded
    ) {
        /**
         * 规范化缺失的原始响应正文。
         *
         * @param reachable         是否已到达本地端点
         * @param status            HTTP 状态；不可达时为零
         * @param body              可用时的解析后响应正文
         * @param rawBody           原始响应正文
         * @param bodyLimitExceeded 响应是否超过大小上限
         */
        public GuiResponse {
            rawBody = rawBody == null ? "" : rawBody;
        }

        /**
         * {@return 响应是否为 2xx 状态}
         */
        public boolean is2xx() {
            return status >= 200 && status < 300;
        }

        /**
         * {@return 响应状态是否为 200}
         */
        public boolean successful() {
            return status == 200;
        }

        /**
         * {@return 是否已解析响应正文}
         */
        public boolean responseParsed() {
            return body != null;
        }

        /**
         * {@return 表示本地端点不可达的响应}
         */
        public static GuiResponse unreachable() {
            return new GuiResponse(
                    false,
                    0,
                    null,
                    "",
                    false
            );
        }
    }

    /**
     * 仅由 JDK map、list 和标量类型支持的只读 JSON 值。
     */
    final class GuiValue implements Iterable<GuiValue> {
        private static final Object MISSING = new Object();
        private static final GuiValue MISSING_VALUE = new GuiValue(MISSING);
        private final Object value;

        private GuiValue(Object value) {
            this.value = value;
        }

        /**
         * 将 JDK 值包装为只读的 GUI 响应值。
         *
         * @param value JDK map、list、标量或 {@code null}
         * @return 只读 GUI 值
         */
        public static GuiValue of(Object value) {
            return new GuiValue(value);
        }

        /**
         * 读取子值，路径不可用时保留缺失哨兵以便继续访问。
         *
         * @param field 对象字段名
         * @return 字段值或缺失哨兵
         */
        public GuiValue path(String field) {
            if (value instanceof Map<?, ?> map && map.containsKey(field)) return of(map.get(field));
            return MISSING_VALUE;
        }

        /**
         * 读取子值，路径不可用时保留缺失哨兵以便继续访问。
         *
         * @param index 数组索引
         * @return 索引值或缺失哨兵
         */
        public GuiValue path(int index) {
            if (value instanceof List<?> list && index >= 0 && index < list.size())
                return of(list.get(index));
            return MISSING_VALUE;
        }

        /**
         * 读取对象字段，字段不存在时返回 null。
         *
         * @param field 对象字段名
         * @return 字段值；缺失时为 {@code null}
         */
        public GuiValue get(String field) {
            return value instanceof Map<?, ?> map && map.containsKey(field) ? of(map.get(field)) : null;
        }

        /**
         * 检查对象中是否存在指定字段且值不为 JSON null。
         *
         * @param field 对象字段名
         * @return 是否存在非 null 字段
         */
        public boolean hasNonNull(String field) {
            GuiValue child = get(field);
            return child != null && !child.isNull();
        }

        /**
         * {@return 此值是否为缺失哨兵}
         */
        public boolean isMissingNode() {
            return value == MISSING;
        }

        /**
         * {@return 此值是否为 JSON null}
         */
        public boolean isNull() {
            return value == null;
        }

        /**
         * {@return 此值是否为数组}
         */
        public boolean isArray() {
            return value instanceof List<?>;
        }

        /**
         * {@return 此值是否为对象}
         */
        public boolean isObject() {
            return value instanceof Map<?, ?>;
        }

        /**
         * {@return 此值是否为布尔值}
         */
        public boolean isBoolean() {
            return value instanceof Boolean;
        }

        /**
         * {@return 此值是否为数值}
         */
        public boolean isNumber() {
            return value instanceof Number;
        }

        /**
         * {@return 此值是否为文本}
         */
        public boolean isTextual() {
            return value instanceof String;
        }

        /**
         * {@return 此值是否为标量或 JSON null}
         */
        public boolean isValueNode() {
            return value == null || value instanceof String || value instanceof Number || value instanceof Boolean;
        }

        /**
         * {@return 此集合或文本值是否为空}
         */
        public boolean isEmpty() {
            if (value instanceof List<?> list) return list.isEmpty();
            if (value instanceof Map<?, ?> map) return map.isEmpty();
            if (value instanceof String text) return text.isEmpty();
            return false;
        }

        /**
         * {@return 文本形式的标量值；非标量时为空字符串}
         */
        public String asText() {
            return asText("");
        }

        /**
         * 将标量转换为文本，无法转换时使用指定的回退值。
         *
         * @param fallback 非标量或 null 值的回退值
         * @return 文本形式的标量值；不可用时返回回退值
         */
        public String asText(String fallback) {
            return isValueNode() && value != null ? String.valueOf(value) : fallback;
        }

        /**
         * {@return 布尔形式的值；不可用时为 {@code false}}
         */
        public boolean asBoolean() {
            return asBoolean(false);
        }

        /**
         * 读取布尔值或解析布尔文本，无法转换时使用指定的回退值。
         *
         * @param fallback 非布尔值的回退值
         * @return 布尔形式的值；不可用时返回回退值
         */
        public boolean asBoolean(boolean fallback) {
            if (value instanceof Boolean bool) return bool;
            if (value instanceof String text) {
                if ("true".equalsIgnoreCase(text)) return true;
                if ("false".equalsIgnoreCase(text)) return false;
            }
            return fallback;
        }

        /**
         * {@return 整数形式的值；不可用时为零}
         */
        public int asInt() {
            return asInt(0);
        }

        /**
         * 转换数值或解析整数文本，无法转换时使用指定的回退值。
         *
         * @param fallback 非整数值的回退值
         * @return 整数形式的值；不可用时返回回退值
         */
        public int asInt(int fallback) {
            if (value instanceof Number number) return number.intValue();
            try {
                return value == null ? fallback : Integer.parseInt(String.valueOf(value));
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }

        /**
         * {@return long 整数形式的值；不可用时为零}
         */
        public long asLong() {
            return asLong(0L);
        }

        /**
         * 转换数值或解析长整数文本，无法转换时使用指定的回退值。
         *
         * @param fallback 非整数值的回退值
         * @return long 整数形式的值；不可用时返回回退值
         */
        public long asLong(long fallback) {
            if (value instanceof Number number) return number.longValue();
            try {
                return value == null ? fallback : Long.parseLong(String.valueOf(value));
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }

        /**
         * @return 数组值迭代器；其它类型返回空迭代器
         */
        @Override
        public Iterator<GuiValue> iterator() {
            if (!(value instanceof List<?> list)) return java.util.Collections.emptyIterator();
            return list.stream().map(GuiValue::of).iterator();
        }
    }

    /**
     * 已持久化的引导状态及 setup 完成状态。
     *
     * @param seen 是否已查看引导
     * @param proxyConfigured 是否已完成引导中的代理配置
     * @param progress 已保存的引导页索引
     * @param finished 是否已完成引导
     * @param setupComplete 是否已完成 setup
     */
    record OnboardingSnapshot(
            boolean seen,
            boolean proxyConfigured,
            int progress,
            boolean finished,
            boolean setupComplete
    ) {
        /**
         * {@return 引导与 setup 是否均已完成}
         */
        public boolean complete() {
            return finished && setupComplete;
        }
    }

    /**
     * 工具包无关的桌面窗口状态，只包含非敏感布局事实，不包含屏幕坐标。
     *
     * @param width     最后一次普通窗口宽度
     * @param height    最后一次普通窗口高度
     * @param maximized 关闭窗口时是否最大化
     */
    record WindowStateSnapshot(int width, int height, boolean maximized) {
        /**
         * 创建并校验可持久化的窗口状态。
         *
         * @param width     最后一次普通窗口宽度
         * @param height    最后一次普通窗口高度
         * @param maximized 关闭窗口时是否最大化
         * @throws IllegalArgumentException 窗口宽度或高度不在 {@code 1..32768} 范围内时抛出
         */
        public WindowStateSnapshot {
            if (width <= 0 || height <= 0 || width > 32_768 || height > 32_768) {
                throw new IllegalArgumentException("window dimensions must be between 1 and 32768");
            }
        }
    }

    /**
     * 向桌面 provider 暴露的稳定后端生命周期状态。
     */
    enum BackendState {
        /**
         * 后端已停止。
         */
        STOPPED,
        /**
         * 后端正在启动。
         */
        STARTING,
        /**
         * 后端正在运行。
         */
        RUNNING,
        /**
         * 后端正在停止。
         */
        STOPPING,
        /**
         * 后端启动或运行失败。
         */
        FAILED
    }

    /**
     * 后端生命周期状态及最近一次失败（如有）。
     *
     * @param state     当前生命周期状态
     * @param lastError 最近一次生命周期失败；没有时为空
     */
    record BackendSnapshot(BackendState state, Throwable lastError) {
    }

    /**
     * 一个插件加密凭据文件的防御性快照。
     *
     * @param existed 凭据文件是否存在
     * @param content 加密文件字节
     */
    record CredentialSnapshot(boolean existed, byte[] content) {
        /**
         * 构造时复制凭据字节。
         *
         * @param existed 凭据文件是否存在
         * @param content 加密文件字节
         */
        public CredentialSnapshot {
            content = content == null ? new byte[0] : content.clone();
        }

        /**
         * 返回已捕获凭据字节的副本。
         *
         * @return 复制后的凭据字节
         */
        @Override
        public byte[] content() {
            return content.clone();
        }
    }

    /**
     * 持有宿主锁时执行的 I/O 操作。
     */
    @FunctionalInterface
    interface IoOperation {
        /**
         * 执行操作。
         *
         * @throws IOException 操作失败时抛出
         */
        void run() throws IOException;
    }

}
