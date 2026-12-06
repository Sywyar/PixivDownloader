# 存储与备份

PixivDownloader 将下载作品、宿主运行期文件与外置插件包分目录管理。所有相对路径均基于程序的**当前工作目录**（而非 JAR 所在目录）；发行包启动脚本与 Windows 快捷方式会将工作目录设为程序根目录。

## 顶层目录结构

| 类别 | 默认路径 | 用途 |
| --- | --- | --- |
| 配置 | `config/` | 宿主 `config.yaml`、插件业务配置与加密凭据 |
| 状态 | `state/` | 初始化状态、登录会话、GUI 引导标记与插件状态 |
| 数据 | `data/` | SQLite 主库、插件私库、收藏夹图标、缩略图/TTS 缓存与迁移/恢复记录 |
| 插件 | `plugins/` | 外置插件安装包、provenance 与运行期私有冻结工作区 |
| 日志 | `log/` | GUI 与后端运行日志 |
| 作品 | 按保存目录模板展开 | 插画与小说的最终作品目录；可按模式覆盖 |

作品元数据与逐页媒体记录集中保存在所选数据库中，新下载不再在作品目录生成 `.meta.json` 或 `.media.properties`（Ugoira 保留原始 ZIP 时仍附带 `.frames.properties` 帧时序）。请勿将配置、数据库、插件包、状态或缓存放入作品下载根目录。

主数据库保存下载队列、各下载包（Packet）的设置和逐件处理记录。重启后队列暂停，核对后可手动启动。使用内存凭据的下载包可能需要先重新绑定凭据。

## 运行期文件明细

### 配置、状态与数据

| 路径 | 内容与注意事项 |
| --- | --- |
| `config/config.yaml` | 宿主配置与 `plugins.{id}.enabled` 启停状态 |
| `config/plugins/{pluginId}.properties` | 对应插件的非敏感业务配置 |
| `config/credentials/{pluginId}.properties` | 宿主加密维护、按 owner 注入的敏感凭据信封 |
| `config/image_classifier.properties` | 保留的旧版图片分类配置 |
| `config/web-publications.enrolled` | 页面编辑器正式发布登记文件（不可当作缓存清理） |
| `state/setup_config.json` | 管理员账号初始化与登录状态。删除此文件后需要重新初始化。 |
| `state/download-workbench/batch_state.json` | 下载工作台偏好和已保存的输入 |
| `state/gui/`、`state/download_root_marker.txt` | GUI 引导标记、上次解析的下载根绝对路径 |
| `state/{pluginId}/` | 插件通过 `RuntimePathProvider` 取得的 owner 状态目录 |
| `data/pixiv_download.db` | 默认 SQLite 主库（运行期可能伴随 `-wal` / `-shm`，备份前须正常停止程序） |
| `data/collection_icons/`、`data/novel/narration-voice/` | 收藏夹自定义图标、小说多角色朗读参考音 |
| `data/gallery_thumbs/`、`data/tts/`、`data/backfill/` | 可重建的画廊缩略图缓存、Edge TTS 版本缓存、回填不可达记录 |
| `data/install_identity.txt` | 首次运行生成的持久安装标识 UUID |
| `data/delete-staging/`、`data/database-migrations/`、`data/environment-transfers/`、`data/web-publications/` | 删除/发布恢复暂存、数据库切换与环境迁移备份报告、已发布页面状态（勿当作缓存删除） |
| `data/{pluginId}/` | 插件持久数据与 SQLite 私库 `plugin.db` |

### 外置插件目录（`plugins/`）

| 路径 | 用途 |
| --- | --- |
| `plugins/*.jar`、`plugins/*.zip` | 已安装的原始插件包（离线复验与身份信任源） |
| `plugins/provenance/*.pixiv-plugin-provenance` | 插件来源、摘要、签名与复验记录 |
| `plugins/runtime/` | 各运行代际（generation）独占的私有冻结工作区（非共享缓存或安装源） |
| `plugins/.preparing/`、`.staging/`、`.transaction-cleanup/`、`.pixivdownload-runtime.lock` | 安装事务、崩溃恢复与运行期目录锁 |

可通过 JVM 属性 `pixivdownload.plugins-dir` 指定插件根目录。切勿在程序运行时手动覆盖、移动或删除 `plugins/` 下的文件；安装、更新与卸载统一通过[插件管理](/zh-cn/plugin-management)事务执行。

## 下载作品目录布局

插画与小说的保存路径由[作品保存目录模板](/zh-cn/configuration?id=directory-templates)决定（默认插画为 `pixiv-download/{artwork_id}`，默认小说为 `pixiv-download/novel-{artwork_id}`，User 等取得模式可单独覆盖）。下表中的 `{root}` 指默认插画模板在首个变量之前的固定前缀：

| 默认路径 | 内容 |
| --- | --- |
| `pixiv-download/{artwork_id}/` | 单作品、URL 批量、搜索等插画 / 漫画 / 动图（含合成的 `_p0.webp` 与 `_p0_thumb.jpg`） |
| `pixiv-download/{username}/{R18}/{artwork_id}/` | 画师批量下载（插画 User 模式默认模板） |
| `{root}/artwork-series-{seriesId}/cover.{ext}` | 漫画系列封面 |
| `pixiv-download/novel-{artwork_id}/` | 单篇小说的 TXT / HTML / EPUB 与内嵌图片 |
| `{root}/novel-series-{seriesId}/` | 小说系列封面与合订本 |
| `{root}/douyin/{owner}/...` | Douyin 插件默认下载目录（或该插件配置的自定义目录） |
| `{root}/_archives/{token}.zip` | 管理员批量导出的临时 ZIP 文件 |

第三方下载类型插件同样应将作品保存在 `{root}/{pluginId}/` 或用户在插件设置中指定的作品目录。工具页「旧数据与元数据导入」可从已登记作品目录导入历史 `<作品 ID>.meta.json` 快照；若无快照但路径中包含作品 ID，可使用[本地作品导入](/zh-cn/local-import)重新登记文件引用并配合数据回填补齐元数据。

## 数据库路径前缀与目录搬迁

已有前缀可以用 `{N}/relative/path` 引用。修正作品目录时，如果前缀之后还有 `..` 路径段，数据库会保留原绝对路径。此后单独改写该前缀，作品仍指向登记时的目录。

- **`{0}` 符号根**：当默认插画模板的固定前缀为相对路径（如 `pixiv-download/{artwork_id}` 中的 `pixiv-download`）时，该前缀下的文件记录为 `{0}/...`，启动时按「当前工作目录 + 相对前缀」动态解析。**整体搬迁整个程序目录及该相对下载目录时，无需手动修改数据库路径。**
- **普通 `{N}` 前缀**：当下载根或收藏夹使用绝对路径时，记录引用 `path_prefixes` 表中的绝对路径前缀。 按原路径恢复时，即使两个历史前缀指向同一目录，也会保留各自的 ID 和作品引用。手动更改映射时，请为该前缀选择与其他前缀不同的目标目录。

跨系统恢复时，程序按来源系统的路径规则匹配作品记录。改映射普通前缀时，即使经过符号链接，也不能与另一个普通前缀指向同一现有目录。恢复和桌面下载根迁移都会按文件系统解析符号链接之后的 `..`。在 POSIX 上，登记或改写前缀、固定符号根、同步下载根以及修正单件作品目录均保留目录名末尾的空格。

恢复作品时，POSIX 文件名中的反斜杠保留原样，Windows 前缀下旧作品引用中的反斜杠按目录分隔符处理。桌面下载根的目录名不能含花括号。在 POSIX 上，下载根的目录名也不能含字面反斜杠，可以保留开头和末尾的空格。

在 Windows 上恢复 POSIX 备份时，如果文件名含有字面反斜杠（如单个文件名 `volume\one.jpg`）或冒号（如 `portrait:blue.jpg`），恢复会在替换目标数据库前停止。可从恢复日志查看表名、列名和归档行号，修正源文件名及登记路径后重新导出。重新扫描已恢复的作品时，指向同一文件的页会跳过，追加新页会保留已有引用。

恢复会保留页文件名的大小写。如果两个不同的源文件在目标目录中对应同一路径，恢复会在替换数据库前停止，日志列出双方的作品和页码。跨系统迁移时，请先在源端将外部作品目录登记为路径前缀，重新导出后再映射。若恢复失败，可用桌面提示中的任务 ID 搜索应用日志。

映射作品目录时，请把页文件放在对应的作品根目录下。页文件可以在恢复后再复制。新备份会记录源端能确认的页文件身份，同一文件通过不同大小写拼写登记时，恢复会保留各条登记的原文。若确认后目标配置或数据发生变化，请重新预览并确认。

只搬移作品下载根目录时：

1. 正常停止程序。
2. 在文件系统中将作品目录移动到新位置。
3. 启动程序，在桌面 GUI「状态」页打开「迁移下载目录」，选择实际新位置并确认同步更新 `config.yaml` 与数据库路径前缀（迁移工具只更新路径引用，不会替你移动磁盘文件）。
4. 重启后抽查历史作品、画廊预览与一次新下载。

SQLite 与 PostgreSQL 之间的数据库引擎切换属于独立流程，见[配置参考中的数据库切换](/zh-cn/configuration#主数据库与引擎切换)。

## 备份与恢复

停止程序后，完整备份应包含：

1. `config/`、`state/`、`data/`、`plugins/`；
2. `download.root-folder`、收藏夹自定义下载目录及第三方插件自定义作品目录；
3. 若使用 PostgreSQL，还须备份服务器上的主库与全部插件私有 schema；
4. 若使用[导入外部下载](/zh-cn/pixiv-batch-downloader-import)或[本地作品导入](/zh-cn/local-import)，还须备份以只读方式引用的外部源目录；
5. 若需跨机器/跨部署恢复 `config/credentials/` 中的加密凭据，须同时保留对应的凭据主密钥（否则需在目标环境重新录入凭据）。

恢复后请依次验证管理员登录、画廊与小说正文读取、计划任务状态及一次新下载。
