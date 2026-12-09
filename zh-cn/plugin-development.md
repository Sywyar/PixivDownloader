# 第三方插件 SDK

第三方插件从 SDK 开发包的独立工程模板起步，只需 JDK 25、Node.js 及包内自带的构建工具与运行清单，无需克隆主仓库。

SDK 2.x 基于 JDK 25、Spring Framework 7、Servlet 6.1 与 Jackson 3，对应 Spring Boot 4 宿主；宿主在安装与启动检查时会直接拒绝 SDK 1.x 插件。

- **SDK 1.x 升级到 2.x 的主要适配项**（仅修改 `plugin.requires` 无法加载，须适配契约并重新编译）：
  - **子上下文与描述符**：`PixivPluginProvider` 仅保留 `featurePlugin()`；Spring 子上下文 `@Bean` 配置类改由 `plugin.properties` 的 `pixiv.configuration-classes` 声明。
  - **数据库与 UI 契约**：`PluginDataSource` 替换为方言无关的 `PluginDatabase`，表约束使用 `TableSpec.check` 中性表达式代替 SQL 字符串；`DesktopUiHost.resolveDatabasePath` 改为数据库目标契约；资源 bundle 须显式传入 `LocaleBundlePolicy`。
  - **凭据与计划任务视图**：请求头取得凭据统一为 `X-Acquisition-Credential`，定时任务凭据绑定/解绑改用通用 `POST` / `DELETE /api/schedule/tasks/{id}/credential`（须满足激活令牌与鉴权要求）。`ScheduleTaskView` 移除 `type`、`lastStatus`、`lastMessage`、`runStartedTime`、`pendingRetryArmed`，改用 `sourceType`、`runState`、`lastOutcome`、`suspendReason`/`suspendCode`、`outcomeCode`/`outcomeMessage` 与 `lastRunTime`。
  - **Jackson 3 与 Spring 7**：Jackson 数据绑定类迁至 `tools.jackson.*`（注解保留 `com.fasterxml.jackson.annotation`）；Spring `HttpHeaders` 需 Map 视图时调用 `asMultiValueMap()`。

| 开发任务 | 对应章节 |
| --- | --- |
| 创建并本地调试第一个插件 | [从模板开始](#从模板开始) · [本地开发](#本地开发) |
| 新增下载作品类型或独立画廊 | [新增下载类型的完整流程](#新增下载类型的完整流程) · [新增插件自有画廊](#新增插件自有画廊) |
| 管理配置、加密凭据、文件与私有数据库 | [配置、凭据和文件](#配置、凭据和文件) · [不依赖 GUI 的凭据与通用操作验证](#不依赖-gui-的凭据与通用操作验证) |
| 声明跨插件服务契约或页面编辑器组件 | [独立服务契约与组合](#独立服务契约与组合) · [调用多模态模型](#调用多模态模型) · [普通槽位与页面组件](#普通槽位与页面组件) |
| 升级 SDK、投稿社区市场或自建仓库分发 | [维护外部工程与 SDK 升级](#维护外部工程与-sdk-升级) · [投稿市场资料](#投稿市场资料) · [签名和发布](#签名和发布) |

下文中的 `SDK_VERSION`、包名、插件 ID、路径、SHA-256 与签名均为占位符，使用时请替换为实际值。代码片段需放入对应模板上下文并补齐 import 与业务实现，接口可用性以所选 [SDK Release](https://github.com/Sywyar/PixivDownloader-Plugin-SDK/releases) 及[版本化 Javadoc](https://sywyar.github.io/PixivDownloader-Plugin-SDK/) 为准。

参考源码：[插件模板](https://github.com/Sywyar/PixivDownloader/tree/master/plugin-templates) · [SDK Info](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-sdk-info) · [Plugin API](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-plugin-api) · [Core API](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-core-api) · [签名工具](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-plugin-signature) · [Douyin 完整示例插件](https://github.com/Sywyar/PixivDownloader-Plugin-Douyin)（展示下载、配置、代理、队列、计划任务、私库与独立画廊，但不属于官方分发集合；新项目请从 `plugin-templates` 开始）。

## 插件许可证与发布渠道

PixivDownloader 及官方插件采用 [AGPL-3.0](https://github.com/Sywyar/PixivDownloader/blob/master/LICENSE)，并为随附[插件链接例外](https://github.com/Sywyar/PixivDownloader/blob/master/PLUGIN-LINKING-EXCEPTION.txt)的版本提供额外授权：仅通过公开 SDK / API 开发且满足例外条件的独立第三方插件，可选择 MIT 等许可证（复制修改项目模板时须保留上游版权声明与例外文本；宿主、SDK 与官方插件仍适用 AGPL-3.0）。

[官方社区插件仓库](https://github.com/Sywyar/PixivDownloader-community-plugins)仅收录开源插件，要求公开完整 GitHub 源码、开源许可证、可复现构建并通过人工审核。

## 作品存储引擎

全信任插件可以在子上下文注册一个 `WorkStorageProvider` Bean。位置 `memory://example-store/library` 指定协议、提供引擎的插件 ID 和该插件内的位置。对象键由引擎解释。发行包将旧作品的 `file:/` 位置绑定到 `storage-filesystem`，沿用数据库登记的文件路径。

在功能插件入口类上标注 `@WorkStorageProvider.Protocol("memory")`，后端停止时桌面设置仍可列出该方案。协议名须与引擎的 `scheme()` 一致。将配置字段和区段放在 `GuiConfigGroups.WORK_STORAGE` 中。用户在「设置 → 存储」选中你的插件时，页面会显示这些配置。

宿主通过 `stat`、`read` 和 `publish` 迁移整件作品。目标必须支持仅创建写入，并在调用 `commit` 时允许核验新对象或提供本次回读的 SHA-256。`removeVerified(ref, sha256)` 按摘要清理精确的旧引用，重复清理已缺失的对象应成功，内容发生变化时应拒绝删除。实际删除须在宿主当次调用 `removeVerified` 时完成。`publish` 会延后删除的引擎须覆盖此方法。清理未完成时，抛出带受控原因的 `IOException`。宿主会重新核验目标后重试。桌面插件可通过 `DesktopUiHost.workStorageMigration()` 预览、启动、查询和取消任务。

切换引用前，宿主调用 `isMigrationSourceCurrent(ref, expected, sha256)` 核对源版本。默认实现比较 `stat` 返回的版本和大小。引擎另行登记属主或内容摘要时，应在此方法中核对这些记录与当前对象及已复制内容是否相符。返回 `false` 会中止本件作品的迁移，保留源引用。

下载期间，存储提供方可以通过 `WorkUploadProgress.CURRENT` 报告上传字节数。当前线程已绑定跟踪器时，每批调用一次 `schedule(bytes)` 登记待传字节，在存储端确认接收后用 `acknowledge(bytes)` 增加已传字节。重试时每个字节只计一次。本地写入和桶内复制均不计入。用 `beginPublication(observer)` 获取汇总快照，并把当前上传步骤及其计数交给下载进度接收器。字节传完后仍要完成最终路径发布。

下载步骤可以通过已绑定的 `DownloadStepProgress.CURRENT` 上报进度。传入插件自己的 i18n 命名空间、名称键、计量单位、已处理量和总量。单位可选 `COUNT`、`BYTES` 或 `MILLISECONDS`。总量未知时填 `0`。内部步骤结束后向接收器传入 `null`，恢复外层步骤。工作台和批量下载脚本从状态响应的 `stepProgress` 读取本地化名称和计数，`overallPercent` 表示整项进度。插件自建工作线程时，在启动线程前捕获接收器，并在该线程结束前释放步骤。

执行方法可从已绑定的 `DownloadProgressBudget.CURRENT` 取得当前步骤占总进度的份额。用 `child(weight, totalWeight)` 给本次启用的子步骤分配份额，在叶步骤的 `measuring` 中上报实测量，工作完成后调用 `finish()`。并行任务各用一个份额，重试沿用原份额。对象存储提供者通过上传跟踪器的 `verifyAfterUpload()` 读取本次策略，回读数据的 SHA-256 比对成功后用 `verified(ref, sha256)` 记录结果。

作品类型有独立状态接口时，通过 `packetWorkProgress(workId, runIdentity, signal)` 返回该次执行的 `stepProgress` 和 `overallPercent`。步骤包含 `label`、`detail`、`unit`、`completed`、`total` 和 `failed`。

Swing 和 Compose 会自动隐藏没有可操作内容的设置组，以及因此变空的上级菜单。可编辑字段、可用按钮或链接、警告和错误都会使分组保持可见。单选字段只剩一个值且已选中时，可以随组隐藏。旧值失效或候选待确认时仍可选择。区块警告和错误分别使用 `GuiConfigSectionNoticeStyle.WARNING` 和 `ERROR`。

校验作品访问权限后，调用 `WorkStorageAccess.stat` 取得长度和版本，用 `open` 读取并关闭返回的流。解码器需要本地文件时使用 `withFile`，在回调结束前完成处理。引擎的 `read` 须核对版本，再向 `fromStream` 传入已定位至请求偏移的流，或向 `fromFile` 传入本地文件。引擎在返回前关闭自己打开的流。

暂存下载时，用 `DownloadPathGuard.claimDirectoryIf` 在同一事务里登记布局和作品目录归属。宿主在发布到本地文件系统时创建父目录。使用对象存储时，作品目录可以仅用于逻辑定位。继续下载已保存部分页面的插画时，将 `WorkStorageAccess` 传给 `PartialArtwork.verifiedFiles`，在已登记的存储位置校验页面。

`publish` 接收暂存文件、删除清单，以及只允许新建或校验旧文件 SHA-256 的条件。核验整批操作后，在记录事务中由调用线程执行一次 `commit.commit()`。如果保存记录失败，上一份已发布文件必须可恢复。本地引擎使用宿主的文件事务日志。

`writeLocation` 将配置里的目标解析为持久位置。宿主将引擎返回的位置与对象键一起登记，引擎可通过 `WorkStorageRead.fromStream` 直接返回请求范围内的字节。文件解码器需要路径时，宿主在回调期间提供临时文件。

`read` 收到 `requiresStorageRead()` 为 `true` 的请求时，须在当次调用中从存储介质读取指定版本，包括空对象。此请求跳过读取缓存。介质无法读取时抛出 `IOException`，宿主保留迁移前的源副本和清理记录。插件为外部只读作品构建批量归档时，用 `ArchiveExportEntry.externalFile(...)` 传入已选定的本地文件。

`WorkStorageChanges.paths()` 按写入键提供已展开的作品路径，保留文件名和相对目录，Windows 盘符作为首级目录。以路径组织作品的引擎可以直接使用这个值。

存储不可用时，抛出 `WorkStorageUnavailableException` 并指定原因，如 `ACCESS_DENIED` 或 `NETWORK`。宿主跨插件传递该原因，画廊读取时返回 HTTP 503。下载期间可用 `DownloadAttempt.CURRENT_ID` 关联日志。另起工作线程时，在该线程绑定 `attempt.diagnosticScope()`。

## 信任与 SDK 架构边界

- **执行模式与信任边界**：`declarative-process` 运行在独立 worker JVM（隔离资源与协议），`host-process-full-trust` 运行在宿主 JVM；两者均共享当前 OS 账户，不构成操作系统级安全沙箱。Ed25519 签名仅证明发布者身份与字节完整性，安装前仍需信任作者与源码（详见[插件管理](/zh-cn/plugin-management)）。
- **编译依赖方向**：第三方插件声明单个 `pixivdownload-sdk`（`provided`）依赖，由其传递 `pixivdownload-sdk-info`、`pixivdownload-plugin-api`、`pixivdownload-core-api` 及宿主提供的 PF4J、Spring、Servlet、Jackson 编译依赖（三个 API 模块与 BOM 也可单独使用）。**严禁依赖 `pixivdownload-app`、宿主内部实现类、官方插件私有类、宿主 `DataSource` 或私有前端全局变量**。
- **能力发布与缺席降级**：插件通过 `PixivFeaturePlugin` 贡献能力，通过 `plugin.properties` / `pixiv.configuration-classes` 声明独立 Spring 子上下文配置类。插件停用、卸载或换代时，宿主按 publication 撤回路由、静态资源、i18n、导航、下载类型、队列与计划能力；调用方必须处理能力缺席，不能产生空指针或半完成任务。
- **桌面 UI 边界**：宿主通过工具包无关的纯数据契约（`GuiConfigContribution` 等）聚合配置、引导与状态，由 `gui-compose`（默认）和 `gui-swing`（后备）各自渲染界面；功能插件不返回 Swing / Compose 组件。

### `PixivFeaturePlugin` 主要贡献入口

| 方法 | 贡献内容 |
| --- | --- |
| `id`、`displayName`、`description`、`displayNamespace`、`iconKey`、`colorToken`、`kind` | 插件身份、i18n 展示键与受控图标/颜色/分类 token |
| `start`、`stop` | 插件自有本地资源生命周期（`stop` 必须幂等） |
| `privateSchema`、`privateStorageMigrations` | 当前 owner 权威私有表结构与按序数据迁移声明 |
| `schema`、`sharedMainStorage` | 参与宿主主库协作的受管表与公开存储域申请（不可访问其他 owner 表） |
| `routes`、`staticResources`、`i18n` | Web 路由访问策略、classpath 静态资源映射、前端 i18n namespace |
| `navigation`、`startupRoutes`、`landings`、`pageSections`、`uiSlots`、`drilldowns` | 导航项、启动落点、页面区块、Web UI 槽位与下钻链接 |
| `guiConfigContributions`、`guiOnboardingSteps`、`guiThemes` | 桌面配置字段/分组/动作/预设、引导步骤与启动期主题 |
| `userscripts`、`scheduledSourceDescriptors`、`downloadTypes` | 油猴脚本资源、计划任务来源描述符、下载工作台作品类型描述符 |

## 从模板开始

| 模板 | 适用场景 | 已包含内容 |
| --- | --- | --- |
| `minimal-feature-plugin` | 声明式页面、导航与 i18n | `declarative-process` worker、PF4J 入口、route/static/i18n 与 thin JAR 测试（无 Spring 子上下文） |
| `download-type-plugin` | 新增可下载作品类型与画廊 | `host-process-full-trust`、下载类型描述符、5 种取得模式、队列、计划来源、Vue 槽位、独立画廊与前后端测试 |
| `typed-service-plugin` | 跨插件类型化服务与远程调用 | 独立 `api` / `contract` / `provider` / `consumer` 多模块工程与 Schema/客户端生成 |

复制到仓库外后，模板是不继承主仓库 parent 的独立 Maven 工程，直接运行 `mvn clean verify` 即可验证（在主仓库内可用 `mvn -f plugin-templates/pom.xml clean verify` 验证）。

Maven 依赖声明（Java 控制器若使用未显式命名的 `@PathVariable` / `@RequestParam`，须设置 `<maven.compiler.parameters>true</maven.compiler.parameters>` 或 `-parameters`）：

```xml
<dependency>
    <groupId>io.github.sywyar.pixivdownloader</groupId>
    <artifactId>pixivdownload-sdk</artifactId>
    <version>SDK_VERSION</version>
    <scope>provided</scope>
</dependency>
```

Gradle 使用 `compileOnly("io.github.sywyar.pixivdownloader:pixivdownload-sdk:SDK_VERSION")`，sbt 使用 `"io.github.sywyar.pixivdownloader" % "pixivdownload-sdk" % "SDK_VERSION" % Provided`。复制模板后，请统一替换 Maven `artifactId`、全局唯一插件 ID、Java 包名与类名前缀、版本号、路由前缀、静态资源目录、私有表名和 i18n namespace。

## 插件包描述符与子上下文装配

JAR 根目录必须包含 `plugin.properties`：

```properties
plugin.id=example-download
plugin.version=0.1.0
plugin.requires=2.0
plugin.class=com.example.pixivdownload.downloadtype.ExampleDownloadPf4jPlugin
plugin.provider=Example Developer
plugin.description=Example download type.
pixiv.display-namespace=example-download
pixiv.display-name-key=plugin.name
pixiv.description-key=plugin.summary
pixiv.icon-key=download
pixiv.color-token=green
pixiv.execution-mode=host-process-full-trust
pixiv.configuration-classes=com.example.pixivdownload.downloadtype.ExampleDownloadConfiguration
pixiv.lifecycle-policy=process-restart
```

- `plugin.id` 必须与 `PixivFeaturePlugin.id()` 完全一致；`plugin.requires` 声明所需 SDK 版本（稳定版按 `requiredMajor == hostMajor && requiredMinor <= hostMinor` 匹配，预发布版采用 `alpha.N` / `beta.N` / `rc.N` 并要求精确匹配）。
- `pixiv.execution-mode` 必填（`declarative-process` 或 `host-process-full-trust`）；`pixiv.lifecycle-policy` 可选 `hot-reload`（默认）、`backend-restart` 或 `process-restart`；`pixiv.risk-signals` 可声明风险信号 token。
- `pixiv.desktop-only` 默认为 `false`。纯桌面插件可以设为 `true`。无头启动时，宿主会跳过这类插件，除非后端插件直接或间接将它列为必需依赖。跳过的包仍在插件管理页显示为已安装。
- `plugin.dependencies` 声明外置 PF4J 包之间的依赖。将 `core` 等宿主内置组件列为必需依赖会在写入安装目录前被拒绝。宿主 SDK 版本要求通过 `plugin.requires` 声明。
- 桌面界面提供方可用 `DesktopUiHost.stopBackend(afterStop, onFailure)` 请求停止后端。需要独占数据的工具应在 `afterStop` 中启动。请求被接受后，成功和失败只触发其中一个回调。返回 `false` 表示请求立即被拒绝，不会触发回调。
- 同步桌面下载根时，先调用 `DesktopUiHost.validateDownloadTemplateRoot(root)` 校验所选目录。校验通过后再提交目录迁移，迁移成功后调用 `saveDownloadTemplateRoot(root)`，保留现有模板后缀。
- 外置入口实现 `PixivPluginProvider`，仅返回唯一 `PixivFeaturePlugin`；Spring 子上下文的显式 `@Bean` 配置类由描述符 `pixiv.configuration-classes` 声明，禁止依赖宿主包扫描：

```java
public final class ExampleDownloadPf4jPlugin
        extends org.pf4j.Plugin implements PixivPluginProvider {
    @Override
    public PixivFeaturePlugin featurePlugin() {
        return new ExampleDownloadPlugin();
    }
}
```

### Web 路由、静态资源、i18n、通知模板与问卷槽位

SDK 2.x 保留旧路由声明的二进制兼容性。宿主将 `AccessPolicy.VISITOR` 映射为 `ADMIN`，将 `VISITOR_AND_INVITED_GUEST` 映射为 `INVITED_GUEST`。页面请求只解析出管理员或邀请访客。旧插件仍可引用 `Audience.VISITOR`。`ApplicationModeProvider.getMode()` 固定返回 `"solo"`，已废弃的游客配额和多人设置服务不再执行配额或设置操作。

每个 Controller 路径、静态资源和 HTML 页面均须由同一插件在 `routes()` 中声明 `AccessPolicy`（支持 `publicRoute`、`invitedGuest`、`admin`、`local`、`gui`；未声明的 `path + method` 返回 404）：

```java
@Override
public List<WebRouteContribution> routes() {
    return List.of(
            WebRouteContribution.admin("/example-download-gallery.html"),
            WebRouteContribution.admin("/example-download-gallery/**"),
            WebRouteContribution.admin("/api/example-download/gallery"));
}
```

- **业务通知模板**：场景 owner 在子上下文注册 `NotificationTemplateContributor` Bean，返回纯值 `NotificationTemplateContribution(scenarioId, medium, locale, titleTemplate, bodyTemplate)`（单标题上限 16 KiB、正文 1 MiB，单插件最多 256 项 / 8 MiB；填入不可信值前必须做 HTML 转义）。
- **PostHog 调查与站内信**：Web 插件可声明 `plugin.dependencies=posthog?@1.0`，加载 `/pixiv-posthog/pixiv-posthog.js` 并调用 `window.PixivPostHog.createSurveyClient` 与 `captureSurveyWithAck`；需常驻管理员站内信时，使用 `new SurveyInboxMessage(...).toUiSlotContribution()` 贡献 `notification.inbox` 槽位。

## 新增下载类型的完整流程

下载类型由同一插件协同贡献：

1. **声明 `DownloadTypeDescriptor`**：在 `PixivFeaturePlugin.downloadTypes()` 中返回 descriptor（`contractVersion = DownloadTypeDescriptor.PACKET_CONTRACT_VERSION`、全局唯一 `type`、i18n 键、图标与颜色 token、同源行为模块 `moduleUrl`、支持的取得模式 `single-import` / `user` / `series` / `search` / `quick`、`cancelSupported`、筛选与设置白名单）。JavaScript 返回的 descriptor 也须声明 `contractVersion: 2`。宿主拒绝版本 1 的类型声明。JavaScript 模块省略版本或声明为 1 时，工作台不会启用该类型。
2. 在 `moduleUrl` 中调用 `PixivBatch.queueTypes.registerModule(initializer)`。初始化函数返回 `{descriptor}`。在该描述符上声明 `packetSource`（来源类型的精确标识）和同步函数 `packetDefinition(items)`，将选中的作品转换成普通 JSON 对象。实现已声明的 `import`、`acquisition.*`、`filters` 和 `settings`。异步预览应跟随本次激活的取消信号，并在 `onCleanup()` 释放监听器。
   工作台负责绘制作品卡片，`acquisition.*` 可以省略 `render`、`cardId`、`gridCardId` 和 `innerCardHtml`。如果插件也支持要求这些钩子的旧版工作台，请保留相应实现。
3. **后端解析可信身份**：Controller 注入父上下文提供的 `RequestOwnerIdentityResolver` 解析当前请求身份（严禁信任请求体或参数自报的 owner UUID），并在文件耐久落盘且记录提交后才标记完成。
4. **实现 `QueueOperations` 与真实排空（Quiesce / Drain）**：`workKey` 为不透明字符串（由宿主通过 `POST /api/download/queue/{queueType}/cancel` 的 JSON 请求体传递）。凡有异步或后台任务的队列，必须覆写 `prepareQuiesce` 停止新接纳并返回正代际的真实 `QueueDrain`，待在途任务归零后完成 drain。
5. 在 `scheduledSourceDescriptors()` 声明来源，在子上下文注册 `ScheduledSourceExecutor` 与 `ScheduledWorkExecutor`。来源提交带类型的作品标识，作品执行器在落盘和数据库提交后报告结果。需要等本页执行完毕再翻页时，可调用 `context.workSink().drain()`，再用 `context.isPending(key)` 检查待重试作品。可选 UI 槽位通过 `WebUiSlotContribution` 声明，使用宿主提供的 `PixivVue.mountUiSlot` 挂载。
   在 `finishRun(context)` 中，可通过 `completedPacketWorks()` 读取该执行器在下载包中的作品结果，包含此前各轮已下载的作品和带有结果属性的跨包复用作品。用 `reportPacketWorkResult(key, resultCode)` 保存后续操作的结果码。作品原有的下载或跳过计数保持不变。周期计划的 `completedPacketWorks()` 返回空映射。
   作品执行器遇到需要用户处理的本地输出冲突时，可抛出类别为 `OUTPUT_CONFLICT` 的 `ScheduledExecutionException`，并提供具体原因码。宿主将该作品记为失败并继续处理其它作品。手动下载包可在排除冲突后重试。周期计划保留待处理记录，按来源的重放策略在后续轮次重试，冲突不消耗重试次数。`reportPacketWorkResult` 收到非法结果码时抛出 `ScheduledExecutionException`，错误码为 `schedule.work.invalid-result`。
6. **接入统一提交入口 `POST /api/download/tasks`（`DownloadSubmissionHandler`）**：在插件子上下文注册 `DownloadSubmissionHandler` Bean：
   - `workType()` 返回作品类型标识，`inputSchemaResource()` 可返回插件内 JSON Schema 的绝对 classpath 路径供宿主生成 OpenAPI。
   - 在 `submit` 中校验输入选项，并在成功返回前调用 `DownloadLifecycle.track` 登记宿主传入的 `DownloadAttempt`。
   - **错误与原因码回传**：宿主通过 SDK 默认方法 `submitAndReportFailure` 跨越插件代理传递结构化失败原因（已有实现可继续只覆写 `submit`）。若上游查询作品元数据时明确返回 404，抛出 `new DownloadTaskException(DownloadTaskException.Code.WORK_NOT_FOUND)` 使首次提交直接返回 `404 WORK_NOT_FOUND`（仅缺单页或附件时保留对应资源失败语义）；若提交选项非法，抛出带 JSON Pointer 与稳定原因码的 `InputFieldException`（如 `/options/pages` 与 `out_of_range`，诊断中严禁包含输入原值或凭据）。
   - **进度报告**：当前步骤总量已知且大于 `0` 时，使用该尝试登记的队列句柄调用 `DownloadLifecycle.reportProgress(attempt, task, progress)`（`DownloadTaskProgress` 单位可选 `PAGES`、`IMAGES` 或 `BYTES`，已完成数与总数须同单位；最终状态仍由终态事件决定）。

`plugin-templates/download-type-plugin` 演示了非 Pixiv 来源。选中两部作品时，前端返回下面的定义。来源注册为 `example-download.ids`，作品类型为 `example-download`。其他插件可以自行定义来源格式。

```json
{"ids":["42","43"]}
```

工作台对定义取快照，连同来源当前的 `activationToken` 一起提交。混合选中的作品类型须声明相同的 `packetSource`。工作台把完整列表交给首个选中类型的 `packetDefinition`，该函数须能处理其中的所有类型。服务端校验定义、发现并执行作品，关页后仍会继续。凭据由独立的凭据通道传递。

需要展示下载完成后的进度时，设置 `ScheduledWorkResult.liveStatusAvailable`，并在结果属性中保存实际提交的操作 ID。可选的 `packetResultProgress(row, signal)` 读取该次操作，返回 `{liveStatus, done}`。没有匹配记录时返回 `null`。工作台在 `done`、离页或切换 Packet 后停止该轮询。使用机器状态，在展示时翻译，并响应取消信号释放请求。

要让宿主归并显式选择的作品，在来源定义 schema 的根节点声明 `x-packet-items`。`array` 指向作品数组，`id` 和 `type` 是相对于单件作品的 JSON Pointer。固定作品类型时用 `workType` 取代 `type`。省略声明时，宿主保留整个来源定义。

`"x-packet-items": {"array":"/items","id":"/id","type":"/type"}`

## 新增插件自有画廊

每个下载类型插件完整拥有自己的画廊 HTML、CSS/JS、路由、i18n 与 Controller（`/pixiv-gallery.html` 与 `/api/gallery/**` 仅归官方 Pixiv 画廊插件所有，不存在通用画廊聚合 API）。

要接入画廊顶部的跨类型切换栏，在自有画廊 HTML 顶部放入：

```html
<nav data-nav-slot="gallery.type-switch"></nav>
```

并在 `navigation()` 中贡献 `NavigationPlacements.GALLERY_TYPE_SWITCH` 导航项（侧边栏入口则使用 `gallery.sidebar`、`gallery.sidebar.tools`、`novel.sidebar`、`novel.sidebar.tools`）：

```java
new NavigationContribution(
        "example-gallery-type-switch",
        Set.of(NavigationPlacements.GALLERY_TYPE_SWITCH),
        "example-download", "nav.gallery",
        "/example-download-gallery.html", "images",
        AccessPolicy.ADMIN, 50)
```

## 配置、凭据和文件

| 数据类别 | 磁盘路径 | 插件访问方式 |
| --- | --- | --- |
| 宿主配置与插件开关 | `config/config.yaml` | 经 Core API 稳定端口（如 `DownloadSettings`、`OutboundProxySettings`）只读获取 |
| 插件业务配置 | `config/plugins/{pluginId}.properties` | 子上下文 `Environment`（推荐 `Binder.get(environment).bind(...)`）与 `GuiConfigContribution` |
| 插件敏感凭据 | `config/credentials/{pluginId}.properties` | 宿主加密存储，仅将本 owner 已声明的敏感键注入子上下文 `Environment` 或 `PluginCredentials` |
| 插件状态与持久数据 | `state/{pluginId}/`、`data/{pluginId}/` | 注入 `RuntimePathProvider` 调用 `stateDirectory()`、`dataDirectory()` |
| 下载作品文件 | `{rootFolder}/{pluginId}/` 或插件自定义目录 | 由 `DownloadSettings.getRootFolder()` 派生，不得写入 `state/` 或 `data/` |

- **数据库访问**：新插件注入 `PluginDatabase`，通过 `privateSchema()` 与 `privateStorageMigrations()` 声明结构，使用 `read(work)` / `transaction(work)` 执行方言无关操作（兼容 SQLite 与 PostgreSQL）；参与主库协作时注入 `PluginMainDatabase` 访问本 owner 受管表或已申请的 `sharedMainStorage()`。
- **数据库提供者的写事务**。如果一个物理数据库同时只允许一个写者，`DatabaseConnectionTarget.writeStartLock()` 可以为访问该库的目标返回同一把公平锁。宿主在借连接前排队，写事务启动后立即释放这把锁。实现 `prepareTransaction(connection, readOnly, lockWaitMillis)` 时，按本次预算等待写锁，并在归还连接前恢复原设置。只有写事务因争锁尚未开始时才抛出 SQLState 为 `55P03` 的 `SQLTimeoutException`。宿主可以重新借连接尝试启动事务。等待耗尽时调用方收到 `DATABASE_BUSY`。业务回调最多执行一次。已有提供者可以沿用双参数方法。下载观察者可从失败事件的 `DownloadEvent.FailureReason.DATABASE_BUSY` 识别这种情况。
- **出站 HTTP / WebSocket**：注入 `OutboundHttpClientFactory` / `OutboundWebSocketClientFactory` 创建由插件 Bean 拥有并在销毁时 `close()` 的客户端（`exchangeStream` 返回的响应流必须在所有分支关闭）；禁止自行创建 `HttpClient`、`ProxySelector` 或依赖宿主 HTTP 配置类。
- **访问 Pixiv**：读取 `www.pixiv.net` 的 JSON 时注入 core-api 的 `PixivAjaxClient`，读取 `*.pximg.net` 的图片或动图归档时注入 `PixivMediaClient`，不要用 `OutboundHttpClientFactory` 自行请求 Pixiv。宿主统一添加浏览器请求头，应用代理设置和响应大小上限，不跟随重定向；请求使用已保存凭据时，按宿主的凭据重试规则换用候选凭据。`PixivAjaxClient` 接受 `/ajax/**`、`/rpc/**` 和查询参数含 `format=json` 的根级 `*.php` 页面，失败时抛出 `PixivAjaxException`。`PixivMediaClient.open(source, referer, maximumBytes)` 只把传入的 Pixiv 页面作为 `Referer` 发送，不发送 Cookie；返回的 `PixivMediaStream` 必须在所有分支关闭，`exceededLimit()` 用于区分超过字节上限与普通传输失败。宿主不会拦截用通用客户端发往 Pixiv 的请求，但带登录 Cookie 而缺少浏览器请求头的请求可能被 Pixiv 的前置防护直接拒绝（HTTP 403）。
- **流式响应中止**：响应已开始回传后，若上游内容截断、超出字节上限或转换失败，先在默认日志级别记录原因和必要的业务上下文，再抛出 core-api 的 `ResponseStreamAbortedException`。宿主只结束连接，不补写错误正文，也不再记成服务器读写错误；客户端断开仍按宿主原有方式处理。

若热重载时需要一起更新地址、凭据等字段，可让宿主进程内的 `@ConfigurationProperties` Bean 实现 `AtomicConfigurationProperties<T>`。创建 Bean 时，用子上下文的 `Binder` 绑定初始值。`snapshotType()` 返回不可变类型（如 record），`publish(T)` 一次替换整个快照。每次调用只读取一次快照，再从中取各字段。

桌面设置保存时，`requiredWhen` 读取保存后的有效值，也可检查同一插件的凭据。密码框留空或只输入空白时，沿用仍有效的已存凭据。通过 `DesktopUiHost` 同时操作应用配置和插件凭据时，先取得 `applicationConfig()` 的写锁，再取得凭据的 owner 锁。

## 独立服务契约与组合

SDK 2.x 支持跨插件类型化服务（参考 `typed-service-plugin` 模板）：

- 契约载体插件通过 `pixiv.contract-api` 与 `pixiv.contract-sha256` 声明原始纯 JDK API JAR（采用 `process-restart`）；提供者在 `serviceExports()` 导出实现，消费者在 `serviceImports()` 声明依赖并注入 `PluginServices`。
- 调用 `find(key)`、`require(key)`、`findAll(key)` 或生命周期绑定 `bind(keys, activation)` / `bindAll(keys, activation)` 获取绑定精确 publication 的代理。
- 插件应在调用时通过宿主接口确认所需的上游能力是否可用，把能力缺席或调用被拒的影响限定在依赖该能力的操作上。
- 使用 `sdk-tools.jar` 生成 JSON Schema、远程调用适配器与检查二进制兼容性：

```text
java -jar sdk-tools.jar schema <api-module> <classpath>
java -jar sdk-tools.jar remote <consumer-module> <classpath> example.one.Service example.two.Service
java -jar sdk-tools.jar contract-evolution <old-api.jar> <new-api.jar> <new-report.json>
```

大整数在 record 字段标注 `@ValueProperty(encoding = ValueEncoding.DECIMAL_STRING)`；`UUID`、`Instant`、`Duration`、`float`、`double` 使用 SDK 固定无损字符串编码。

### 调用多模态模型

AI 插件自 1.1.0 起通过契约 `multimodal-inference-contract` 提供图文推理：输入文本与图片，返回文本。推理使用用户在「AI 模型」页保存的服务商、模型、凭据与代理，使用方不接触密钥。能否识别图片取决于所选模型，用户可点击「测试图片输入」确认。

AI 插件 1.1.0 兼容宿主 SDK 2.0。运行 AI 插件 1.2.0 需要宿主 SDK 2.1。

1. 从 `multimodal-inference-contract` 插件包取出 `lib/pixivdownload-multimodal-inference-api.jar`，作为 `provided` 依赖参与编译，不要打进自己的插件包。
2. 在 `plugin.properties` 声明 `plugin.dependencies=multimodal-inference-contract@>=1.0`。不需要依赖 `ai`，AI 插件缺席时自己的插件仍会启动。
3. 在 `serviceImports()` 返回 `KEY`，注入 `PluginServices`，每次操作前用 `find` 检查能力。

```java
static final ServiceKey<MultimodalInference> KEY =
        new ServiceKey<>(MultimodalInference.CONTRACT_ID, MultimodalInference.class);

static String describe(PluginServices services, byte[] png) throws ServiceAccessException {
    MultimodalInference inference = services.find(KEY).orElse(null);
    if (inference == null) return null;
    var caps = inference.capabilities();
    String prompt = "Describe this image.";
    if (!caps.configured() || !caps.mediaTypes().contains("image/png")
            || caps.maxMediaPerRequest() < 1 || caps.maxMessages() < 1 || caps.maxParts() < 2
            || png.length == 0 || png.length > caps.maxMediaBytes()
            || png.length > caps.maxRequestMediaBytes() || prompt.length() > caps.maxTextChars()) {
        return null;
    }
    var upload = inference.open("image/png", png.length);
    if (upload.status() != MultimodalInference.Status.OK) return null;
    try {
        int size = MultimodalInference.CHUNK_BYTES;
        for (int offset = 0; offset < png.length; offset += size) {
            byte[] chunk = Arrays.copyOfRange(
                    png, offset, Math.min(png.length, offset + size));
            var appended = inference.append(upload.media(), offset, chunk);
            if (appended != MultimodalInference.Status.OK) return null;
        }
        var message = new MultimodalInference.Message(
                MultimodalInference.Role.USER, List.of(
                        new MultimodalInference.Part(prompt, null),
                        new MultimodalInference.Part(null, upload.media())));
        var result = inference.infer(new MultimodalInference.Request(
                "example.describe", List.of(message), null, false, caps.fingerprint()));
        return result.status() == MultimodalInference.Status.OK ? result.text() : null;
    } finally {
        try {
            inference.close(upload.media());
        } catch (ServiceAccessException failure) {
            if (failure.reason() != ServiceAccessException.Reason.UNAVAILABLE) throw failure;
        }
    }
}
```

示例把各种失败都合并为 `null`，实际功能应按状态给出不同提示。`find` 在能力缺席时返回空；存在多个提供者时抛出 `ServiceAccessException`（原因为 `AMBIGUOUS`），可改用 `findAll` 选择。提供者撤回后，已取得的代理抛出 `ServiceAccessException`，上传句柄一并失效。

| 状态 | 处理方式 |
| --- | --- |
| `NOT_CONFIGURED` | 提示用户启用 AI，并填写有效的地址与模型 |
| `REJECTED` | 提示检查密钥、模型是否支持图片以及内容限制；不要自动重试 |
| `BUSY`、`RATE_LIMITED` | 稍后重试 |
| `MEDIA_UNAVAILABLE` | 重新上传图片 |
| `LIMIT_EXCEEDED` | 按 `capabilities()` 缩小图片、减少文本或合并片段 |
| `CONFIG_CHANGED` | 暂停任务，等待用户确认 |
| `INVALID_REQUEST` | 修正请求，并核对图片内容与声明的类型一致 |
| `UNSUPPORTED` | 当前提供者没有该能力，换用其它输入或提供者 |
| `FAILED` 及不认识的状态 | 按失败处理；请求可能已被计费 |

宿主先复制请求，提供者再检查 `capabilities()` 公布的限制。通过复制但超出提供者上限的请求在触网前返回 `LIMIT_EXCEEDED`。宿主的参数和结果共用 1 MiB 估算复制预算、16,384 个值节点和 32 层深度上限。输入超过宿主预算时，代理在进入提供者前抛出 `ServiceAccessException`，原因为 `INVALID_VALUE`。返回值不符合复制契约时也可能收到 `INVALID_VALUE`。在功能入口捕获异常，按 `reason()` 与提供者状态分别处理，避免自动重试。

内容过滤或模型明确拒答时返回 `REJECTED`。未被过滤的回复缺少可用正文或正文超过 `maxReplyChars` 时，返回 `FAILED`。使用 `status` 决定如何处理。`detail` 是提供者生成的即时展示摘要。

GUI 和 `POST /api/admin/ai/image-test` 共用一个图片测试名额。已有测试运行时，该接口返回 HTTP 200，响应为 `success: false`、`code: "busy"`，此次请求不会调用模型。

- 通过 `capabilities()` 读取提供者的上限。AI 插件接受 JPEG、PNG 和 WebP，单图最多 6 MiB，单次请求最多 20 张、合计 12 MiB。每次请求最多包含 256 条消息、2,048 个片段和 131,072 个 UTF-16 码元的文本。插件在调用模型前检查这些上限，并为最多 262,144 个码元的回复留出空间。普通推理最多同时运行两路，图片句柄闲置五分钟后过期。
- **调用方式**：`infer` 同步执行，可能持续数分钟，不要在持锁或界面线程中调用。图片句柄关闭前可用于多次请求，须在 `finally` 中关闭。图片只能放在用户消息中。`callType` 只用于日志，最多 64 个字符，限小写字母、数字、点、下划线和短横线。
- **持久任务**：保存 `capabilities().fingerprint()`，恢复时作为 `expectedFingerprint` 传入。地址或模型变化后返回 `CONFIG_CHANGED`，只更换密钥不受影响。
- **用户数据**：图片会发往用户配置的模型服务，应由用户主动启动相关功能。
- **兼容**：同一主版本内可能新增方法、状态和 record 字段，原有构造器保留。处理状态的 `switch` 须写 `default` 分支。

SDK 2.1 起，桌面动作把凭据发给可配置的 HTTP 端点时，用 `GuiConfigActionPayloadField.originScopedCredential(payloadPath, fieldKey, originFieldKey)` 声明密码映射，并把同一 owner 的地址字段作为字符串放入载荷。密码留空时，Swing 和 Compose 只在草稿与已保存地址的协议、主机和有效端口一致时复用已保存凭据。显式输入优先。

未通过载荷校验的动作不会登记凭据清退关系。保存跨来源的地址或从环境归档恢复该地址时，宿主清退旧凭据。校验只计入保存后仍可用的凭据。旧桌面界面会提示升级，独立的设置和动作仍可使用。

## 不依赖 GUI 的凭据与通用操作验证

- **`PluginCredentials`**：插件可在 `credentialKeys()` 声明本 owner 前缀下的敏感键（最多 128 项，单值 64 KiB、单批 1 MiB；同名 GUI 字段必须标为敏感），注入 `PluginCredentials` 执行原子 `read`、`update`、`delete`。
- **HTTP Hooks**：提供 `OperationHook` Bean，实现 `id()`、`definition()`、`generation()` 和 `invoke(...)`。宿主从 Spring 的真实映射发现接口，包含 owner、方法、路径模板和匹配条件；普通控制器与动态外置控制器都无需 Hook 注解或 Guard 包装。正式绑定可选择单个 endpoint 或显式配置的接口组，`OperationEndpoint` 只用于可选的操作分组。
- **绑定与查询**：管理员读取 `/api/web/operation-hooks/catalog`、`definitions`、`configuration`；保留当前配置后，将 `{revision, settings}` 提交到同前缀的 `prepare`，审阅目标、受影响页面和权限，再以 `{plan, approvals}` 提交到 `publish`。配置含 `groups` 和 `bindings`；绑定指定 `id/hook/operation/endpoint/phase/order/completion/configuration/fields`，`operation` 与 `endpoint` 二选一。`resolveTargets` 与 `getFormEndpoints(pageId, formId, actionId)` 共用解析器；未声明、歧义、越权或不可用必须处理，发现接口不授予调用或绑定权限。
- **执行与数据**：`BEFORE_INVOKE` 在宿主鉴权、CSRF 和准入之后、controller 之前返回 `CONTINUE/REJECT/CHALLENGE`。默认只传元数据；正文、查询参数和结果字段按正式绑定的 `fields` 白名单有界提取，禁止凭据字段。提供者只拿纯值，不能取得请求对象或业务 action。`AFTER_COMPLETION` 可筛选 `SUCCEEDED/FAILED/BLOCKED/TIMED_OUT/CANCELLED` 或 `ALL`；成功表示 HTTP 状态小于 400，不推断正文中的业务成功、事务提交或后台任务完成。SSE、下载和异步请求观察完成元数据，不缓存整条流。
- **挑战与生命周期**：宿主 `POST /api/operation-hooks/prepare` 与统一证明头 `X-Pixiv-Hook-Ticket` 负责挑战准备、正式修订核对和一次消费，业务 DTO 不增加证明字段；框架不会盲目重放请求。必需前置提供者缺席、故障或超时会拒绝执行。后置失败保留原 HTTP 结果，不保证持久送达；超时不代表 Java 工作已停止，精确代际租约在实际退出后释放。每页最多 16 个绑定、128 个表单关系，每个绑定最多 16 个获批字段；HTTP 执行最多 64 个在途请求、8 个工作线程、64 个排队任务，前置累计等待及后置等待各 10 秒。
- **诊断与本地调用**：默认英文日志记录 correlationId、单次调用、可信插件及 generation/publication、注册回调入口、绑定来源、目标 handler/方法/路由模板、阶段和结果，不记录证明或请求正文。`OperationVerification` 适配可交互前置 Hook；`OperationGuard` 保留给显式的本地同步操作，不在同一 HTTP 入口重复调用。验证组件见[操作验证码](/zh-cn/captcha)。

### 用注解声明固定 HTTP 目标

SDK 2.x 支持在插件子上下文的单例 `@Bean` 方法上标注 `@HttpHook` 声明固定 HTTP 回调，无需修改目标 Controller。下例统计本机健康探针 `GET /api/download/status` 的成功请求（注意该接口仅代表状态探针，不代表作品下载完成）：

```java
import java.util.concurrent.atomic.AtomicLong;
import top.sywyar.pixivdownload.plugin.api.operation.HttpHook;
import top.sywyar.pixivdownload.plugin.api.operation.OperationHook;
import top.sywyar.pixivdownload.plugin.api.web.HttpMethod;

public final class StatusObserver {
    private final AtomicLong completed = new AtomicLong();

    @HttpHook(id = "example-status-observer", targetOwner = "core",
            method = HttpMethod.GET, path = "/api/download/status",
            phase = OperationHook.Phase.AFTER_COMPLETION,
            completion = OperationHook.Completion.SUCCEEDED)
    public void onStatus(OperationHook.Invocation invocation) {
        completed.incrementAndGet();
    }

    public long count() { return completed.get(); }
}
```

- **方法签名与上限**：回调方法必须是单例 Bean 的 `public` 同步实例方法，唯一参数为 `OperationHook.Invocation`（`BEFORE_INVOKE` 返回 `Decision`，`AFTER_COMPLETION` 可返回 `void`；不支持 `@Async` 或提前返回后异步继续工作）。每个插件最多声明 16 个普通或注解 Hook，宿主日志记录实际回调类与方法。
- **目标匹配**：`targetOwner`、`method`、`path` 指定真实路由目录中的 handler；同一路径存在多个候选时，通过 `params`、`headers`、`consumes`、`produces` 精确匹配完整条件集合（空列表不筛选该维度；未找到或仍有歧义时禁止批准，同一 handler 的多个路由别名共享绑定）。
- **字段读取与交互挑战**：普通注解方法仅接收元数据（配置固定为 `{}`）。若需读取请求/响应字段、声明配置 schema、挂载资源或发起交互挑战，请实现 `OperationHook` 并在其 `invoke` 方法上标注 `@HttpHook`（保持 `id()` 与注解 `id` 一致；`fields` 仍须经管理员批准并通过敏感字段与预算校验）。动态配置与页面编辑器绑定继续使用原接口。
- **管理员审批与 API**：管理员在[插件管理 → 插件详情 → HTTP Hook 声明](/zh-cn/plugin-management#批准插件的-http-hook)中预览并批准发布（或调用 `GET /api/web/operation-hooks/declarations?provider=<pluginId>` 与 `POST /api/web/operation-hooks/declarations/prepare` 提交 `{revision, provider, id, fingerprint, remove}` 生成计划后交 `publish` 发布；切勿跨目录、插件或修订变化复用旧计划）。

## 普通槽位与页面组件

普通页面通过 `/js/pixiv-ui-slots.js` 的 `PixivUiSlots.connect(...)` 挂载 `data-ui-slot`，插件模块调用 `registerModule(moduleUrl, mount)` 并在 `onCleanup` 中释放 DOM、监听器与请求。页面编辑器组件与可编辑页面的接入方式见[页面编辑器与插件组件](/zh-cn/page-editor#开发第三方插件组件与接入页面)。

## 维护外部工程与 SDK 升级

### 本地开发

SDK 开发包支持在 IntelliJ IDEA（运行 `Developer Mode`）、VS Code（`Run Plugin` / `Debug Plugin`）、Eclipse（`eclipse/Run Plugin.launch`）或命令行中直接构建并启动配套宿主与完整官方插件，运行数据隔离在工程 `.dev/` 目录（首次运行自动下载并校验固定运行包到 `~/.cache/pixivdownloader-sdk/`）：

```powershell
.\mvnw.cmd verify exec:exec@sdk-run
.\mvnw.cmd verify exec:exec@sdk-debug
.\mvnw.cmd exec:exec@sdk-stop
```

打包形态默认为根部含 `plugin.properties`、不含宿主共享类的 thin PF4J `.jar`；含插件私有第三方依赖时可使用 PF4J JAR-with-lib（私有依赖置于 `lib/*.jar`）。升级 SDK 时请将新开发包解压到独立目录，对照 Javadoc 更新契约与运行清单，并在插件管理页验证启停、reload 与任务排空。

## 投稿市场资料

用 SDK 2.0 构建并通过候选 CI 后，在社区投稿向导中选择与候选包一致的 Java 25 构建配置。向导本身仍可在 JDK 17 上运行。

社区投稿向导支持附加插件图标、截图、外链列表以及多语言 `README`、本次更新说明和 `CHANGELOG.md`（可按版本标题如 `## [v1.2.0]` 自动提取）。所有文档与图片随同一版本 Release 签名锁定，客户端以净化后的静态隔离文档展示，详见[社区仓库投稿说明](https://github.com/Sywyar/PixivDownloader-community-plugins#投稿与版本管理)。

### 修订开放投稿

在原插件工程的社区投稿向导中选择「修订现有投稿」。也可以从「发布或更新插件」进入找到的原 PR。首次投稿和版本更新的开放 PR 都可以保留版本号。若修改了源码或许可证，先推送源码提交，等该提交的候选 CI 通过。确认修订预览后，向导会把新提交追加到原分支，审核讨论仍在原 PR 中。推送中断时，可以继续上次会话核对结果。

## 签名和发布

在主仓库构建 `pixivdownload-plugin-signature` 后，使用 `PluginSignatureTool` 管理 Ed25519 密钥与签名（私钥须保存在仓库与构建目录之外）：

```powershell
# 1. 生成密钥对与导出公钥指纹
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool keygen --directory "C:\secure\keys"
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool public-key --public-key "C:\secure\keys\public-key.pem" --key-id example-2026 --out "public.json"

# 2. 签署插件包与仓库 manifest.json
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool artifact --artifact "plugin.jar" --plugin-id example-download --version 0.1.0 --key-id example-2026 --private-key "C:\secure\keys\private-key.pem" --out "plugin.jar.sig"
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool manifest --manifest "manifest.json" --repository-id example.plugins --key-id example-2026 --private-key "C:\secure\keys\private-key.pem" --out "manifest.json.sig"
```

自建插件仓库可发布 `manifest.json` + `manifest.json.sig`（`manifest-v1` 协议）或实现 `paged-v2` 分页端点，并提供最大 64 KiB 的公网 HTTPS `repository.json` 描述符供用户在桌面设置中一键导入（支持 `DIRECT_STRICT` 或 `GITHUB_RELEASES` 网络策略，以及 `repository-update` 轮换证明和 `plugin-revocations` 撤销清单）。

需要向主仓库贡献 SDK 契约或官方插件修复时，请先阅读[主仓库开发](/zh-cn/development)。
