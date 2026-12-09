# 第三方外掛 SDK

第三方外掛從 SDK 開發包的獨立專案範本起步，只需 JDK 25、Node.js 及套件內附的建置工具與執行清單，無需複製主儲存庫。

SDK 2.x 基於 JDK 25、Spring Framework 7、Servlet 6.1 與 Jackson 3，對應 Spring Boot 4 宿主；宿主在安裝與啟動檢查時會直接拒絕 SDK 1.x 外掛。

- **SDK 1.x 升級至 2.x 的主要調整項目**（僅修改 `plugin.requires` 無法載入，須調整契約並重新編譯）：
  - **子上下文與描述檔**：`PixivPluginProvider` 僅保留 `featurePlugin()`；Spring 子上下文 `@Bean` 設定類別改由 `plugin.properties` 的 `pixiv.configuration-classes` 宣告。
  - **資料庫與 UI 契約**：`PluginDataSource` 替換為與方言無關的 `PluginDatabase`，資料表限制使用 `TableSpec.check` 中性運算式取代 SQL 字串；`DesktopUiHost.resolveDatabasePath` 改為資料庫目標契約；資源 bundle 須明確傳入 `LocaleBundlePolicy`。
  - **憑證與排程工作檢視**：請求標頭取得憑證統一為 `X-Acquisition-Credential`，排程工作憑證綁定/解除綁定改用通用 `POST` / `DELETE /api/schedule/tasks/{id}/credential`（須符合啟用權杖與驗證要求）。`ScheduleTaskView` 移除 `type`、`lastStatus`、`lastMessage`、`runStartedTime`、`pendingRetryArmed`，改用 `sourceType`、`runState`、`lastOutcome`、`suspendReason`/`suspendCode`、`outcomeCode`/`outcomeMessage` 與 `lastRunTime`。
  - **Jackson 3 與 Spring 7**：Jackson 資料繫結類別移至 `tools.jackson.*`（註解保留 `com.fasterxml.jackson.annotation`）；Spring `HttpHeaders` 需 Map 檢視時呼叫 `asMultiValueMap()`。

| 開發任務 | 對應章節 |
| --- | --- |
| 建立並在本地偵錯第一個外掛 | [從範本開始](#從範本開始) · [本地開發](#本地開發) |
| 新增下載作品類型或獨立畫廊 | [新增下載類型的完整流程](#新增下載類型的完整流程) · [新增外掛自有畫廊](#新增外掛自有畫廊) |
| 管理設定、加密憑證、檔案與私有資料庫 | [設定、憑證和檔案](#設定、憑證和檔案) · [不依賴 GUI 的憑證與通用操作驗證](#不依賴-gui-的憑證與通用操作驗證) |
| 宣告跨外掛服務契約或頁面編輯器元件 | [獨立服務契約與組合](#獨立服務契約與組合) · [呼叫多模態模型](#呼叫多模態模型) · [一般插槽與頁面元件](#一般插槽與頁面元件) |
| 升級 SDK、投稿社群市場或自建儲存庫散布 | [維護外部專案與 SDK 升級](#維護外部專案與-sdk-升級) · [投稿市場資料](#投稿市場資料) · [簽署和發布](#簽署和發布) |

下文中的 `SDK_VERSION`、套件名稱、外掛 ID、路徑、SHA-256 與簽章均為預留位置，使用時請替換為實際值。程式碼片段需放入對應範本上下文，並補齊 import 與業務實作，介面可用性以所選 [SDK Release](https://github.com/Sywyar/PixivDownloader-Plugin-SDK/releases) 及[版本化 Javadoc](https://sywyar.github.io/PixivDownloader-Plugin-SDK/) 為準。

參考原始碼：[外掛範本](https://github.com/Sywyar/PixivDownloader/tree/master/plugin-templates) · [SDK Info](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-sdk-info) · [Plugin API](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-plugin-api) · [Core API](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-core-api) · [簽署工具](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-plugin-signature) · [Douyin 完整範例外掛](https://github.com/Sywyar/PixivDownloader-Plugin-Douyin)（展示下載、設定、代理、佇列、排程工作、私有資料庫與獨立畫廊，但不屬於官方發行集合；新專案請從 `plugin-templates` 開始）。

## 外掛授權與發布管道

PixivDownloader 及官方外掛採用 [AGPL-3.0](https://github.com/Sywyar/PixivDownloader/blob/master/LICENSE)，並為隨附[外掛連結例外](https://github.com/Sywyar/PixivDownloader/blob/master/PLUGIN-LINKING-EXCEPTION.txt)的版本提供額外授權：僅透過公開 SDK / API 開發且符合例外條件的獨立第三方外掛，可選擇 MIT 等授權條款（複製修改專案範本時，須保留上游著作權聲明與例外文字；宿主、SDK 與官方外掛仍適用 AGPL-3.0）。

[官方社群外掛儲存庫](https://github.com/Sywyar/PixivDownloader-community-plugins)僅收錄開放原始碼外掛，要求公開完整 GitHub 原始碼、開放原始碼授權條款、可重現建置並通過人工審核。

## 作品儲存引擎

完全信任的外掛程式可在子環境中註冊一個 `WorkStorageProvider` Bean。位置 `memory://example-store/library` 指定協定、提供引擎的外掛程式 ID 與該外掛程式內的位置。物件鍵由引擎解讀。發行套件將舊作品的 `file:/` 位置綁定至 `storage-filesystem`，沿用資料庫登錄的檔案路徑。

在功能外掛程式的進入點類別加上 `@WorkStorageProvider.Protocol("memory")`，後端停止時仍可在桌面設定選取該方案。協定名稱須與引擎的 `scheme()` 一致。將設定欄位及區段放在 `GuiConfigGroups.WORK_STORAGE`。使用者在「設定 → 儲存」選取你的外掛程式時，頁面會顯示這些設定。

宿主透過 `stat`、`read` 和 `publish` 遷移整件作品。目標須支援僅限新建的寫入，並在呼叫 `commit` 時允許核驗新物件，或提供本次讀回的 SHA-256。`removeVerified(ref, sha256)` 會核對摘要後清理指定的舊參照。若物件已不存在，再次清理應成功；若內容變更，則應拒絕刪除。實際刪除須在宿主當次呼叫 `removeVerified` 時完成。若 `publish` 會延後刪除，引擎須覆寫這個方法。清理未完成時，請擲出帶有受控原因的 `IOException`。宿主會再次核對目的地，然後重試。桌面外掛程式可透過 `DesktopUiHost.workStorageMigration()` 預覽、啟動、查詢及取消工作。

切換參照前，宿主呼叫 `isMigrationSourceCurrent(ref, expected, sha256)` 核對來源版本。預設實作比對 `stat` 傳回的版本和大小。引擎另行登記擁有者或內容摘要時，應在此方法中核對這些記錄與目前物件及已複製內容是否相符。傳回 `false` 會中止此件作品的遷移，保留來源參照。

下載期間，儲存提供者可透過 `WorkUploadProgress.CURRENT` 回報上傳位元組數。若目前執行緒已綁定追蹤器，每批呼叫一次 `schedule(bytes)` 登記待傳量，待儲存端確認接收後，以 `acknowledge(bytes)` 增加已傳量。重試時每個位元組只計一次。本機寫入和儲存桶內複製均不計入。用 `beginPublication(observer)` 取得彙總快照，再將目前的上傳步驟與計數傳給下載進度接收器。傳輸完成後仍須發布最終路徑。

下載步驟可透過已綁定的 `DownloadStepProgress.CURRENT` 回報進度。傳入外掛自己的 i18n 命名空間、名稱鍵、計量單位、已處理量和總量。單位可選 `COUNT`、`BYTES` 或 `MILLISECONDS`。總量未知時填 `0`。內部步驟結束後向接收器傳入 `null`，恢復外層步驟。工作台和批次下載腳本從狀態回應的 `stepProgress` 讀取本地化名稱和計數，`overallPercent` 表示整項進度。外掛自行建立工作執行緒時，請在啟動前取得接收器，並在執行緒結束前釋放步驟。

執行方法可從已繫結的 `DownloadProgressBudget.CURRENT` 取得本步驟的進度比重。用 `child(weight, totalWeight)` 為本次啟用的子步驟分配比重，在葉步驟的 `measuring` 中回報實測值，完成後呼叫 `finish()`。平行工作各用一份，重試沿用原來的比重。物件儲存提供者透過上傳追蹤器的 `verifyAfterUpload()` 讀取本次策略，讀回資料的 SHA-256 比對成功後用 `verified(ref, sha256)` 記錄結果。

作品類型有獨立狀態端點時，透過 `packetWorkProgress(workId, runIdentity, signal)` 回傳該次執行的 `stepProgress` 與 `overallPercent`。步驟包含 `label`、`detail`、`unit`、`completed`、`total` 與 `failed`。

Swing 和 Compose 會自動隱藏沒有可操作項目的設定群組，以及因此變空的上層選單。可編輯欄位、可用按鈕或連結、警告和錯誤都會讓群組保持可見。單選欄位只剩一個值且已選取時，可以隨群組隱藏。舊值失效或候選項目待確認時仍可選擇。區段警告和錯誤分別使用 `GuiConfigSectionNoticeStyle.WARNING` 和 `ERROR`。

確認作品存取權後，呼叫 `WorkStorageAccess.stat` 取得長度與版本，再以 `open` 讀取並關閉傳回的串流。解碼器需要本機檔案時使用 `withFile`，在回呼內完成處理。引擎的 `read` 須核對版本，再將已定位至要求偏移量的串流傳給 `fromStream`，或將本機檔案傳給 `fromFile`。引擎須在傳回前關閉自己開啟的串流。

暫存下載時，用 `DownloadPathGuard.claimDirectoryIf` 在同一筆交易中登記配置和作品目錄歸屬。主程式會在發佈到本機檔案系統時建立上層目錄。使用物件儲存時，作品目錄可只做為邏輯路徑。繼續下載已儲存部分頁面的插畫時，將 `WorkStorageAccess` 傳給 `PartialArtwork.verifiedFiles`，在已登記的儲存位置驗證頁面。

`publish` 接收暫存檔、刪除清單，以及僅允許新增或驗證舊檔 SHA-256 的條件。驗證整批操作後，在記錄交易中由呼叫執行緒執行一次 `commit.commit()`。儲存記錄失敗時，上一份已發佈的檔案必須可復原。本機引擎使用宿主的檔案交易日誌。

`writeLocation` 將設定的目標解析為持久位置。主程式一併登記位置和物件鍵。引擎可透過 `WorkStorageRead.fromStream` 提供所要求範圍的位元組。若解碼器需要檔案路徑，主程式會在回呼期間提供暫存檔。

`read` 收到 `requiresStorageRead()` 為 `true` 的請求時，須在這次呼叫中從儲存媒體讀取指定版本，空物件也一樣。這類請求會略過讀取快取。若無法讀取，請擲出 `IOException`，主程式會保留移轉前的來源副本和清理記錄。外掛程式為外部唯讀作品建立批次封存檔時，請以 `ArchiveExportEntry.externalFile(...)` 傳入已選定的本機檔案。

`WorkStorageChanges.paths()` 依寫入鍵提供已展開的作品路徑，保留檔名和相對目錄，Windows 磁碟機代號作為第一層目錄。依路徑儲存作品的引擎可以直接使用這個值。

儲存服務無法使用時，請拋出 `WorkStorageUnavailableException` 並指定原因，例如 `ACCESS_DENIED` 或 `NETWORK`。宿主會跨外掛傳遞原因，圖庫讀取時回傳 HTTP 503。下載期間可用 `DownloadAttempt.CURRENT_ID` 關聯日誌。另開工作執行緒時，請在該執行緒繫結 `attempt.diagnosticScope()`。

## 信任與 SDK 架構邊界

- **執行模式與信任邊界**：`declarative-process` 在獨立 worker JVM 中執行（隔離資源與協定），`host-process-full-trust` 在宿主 JVM 中執行；兩者均共用目前 OS 帳號，不構成作業系統層級安全沙箱。Ed25519 簽章僅證明發布者身分與位元組完整性，安裝前仍需信任作者與原始碼（詳見[外掛管理](/zh-hant/plugin-management)）。
- **編譯依賴方向**：第三方外掛宣告單一 `pixivdownload-sdk`（`provided`）相依項目，由其傳遞 `pixivdownload-sdk-info`、`pixivdownload-plugin-api`、`pixivdownload-core-api` 及宿主提供的 PF4J、Spring、Servlet、Jackson 編譯相依項目（三個 API 模組與 BOM 也可單獨使用）。**嚴禁依賴 `pixivdownload-app`、宿主內部實作類別、官方外掛私有類別、宿主 `DataSource` 或私有前端全域變數**。
- **能力發布與缺少能力時的降級**：外掛透過 `PixivFeaturePlugin` 貢獻能力，透過 `plugin.properties` / `pixiv.configuration-classes` 宣告獨立 Spring 子上下文設定類別。外掛停用、解除安裝或換代時，宿主依 publication 撤回路由、靜態資源、i18n、導覽、下載類型、佇列與排程能力；呼叫端必須處理能力缺少的情況，不能產生空指標或未完整完成的任務。
- **桌面 UI 邊界**：宿主透過不依賴工具套件的純資料契約（`GuiConfigContribution` 等）彙整設定、引導與狀態，由 `gui-compose`（預設）和 `gui-swing`（備用）各自渲染介面；功能外掛不回傳 Swing / Compose 元件。

### `PixivFeaturePlugin` 主要貢獻入口

| 方法 | 貢獻內容 |
| --- | --- |
| `id`、`displayName`、`description`、`displayNamespace`、`iconKey`、`colorToken`、`kind` | 外掛身分、i18n 顯示鍵與受控圖示/顏色/分類 token |
| `start`、`stop` | 外掛自有本地資源生命週期（`stop` 必須具冪等性） |
| `privateSchema`、`privateStorageMigrations` | 目前 owner 的權威私有資料表結構與依序執行的資料遷移宣告 |
| `schema`、`sharedMainStorage` | 參與宿主主資料庫協作的受管資料表與公開儲存域申請（不可存取其他 owner 資料表） |
| `routes`、`staticResources`、`i18n` | Web 路由存取策略、classpath 靜態資源對應、前端 i18n namespace |
| `navigation`、`startupRoutes`、`landings`、`pageSections`、`uiSlots`、`drilldowns` | 導覽項目、啟動落點、頁面區塊、Web UI 插槽與下鑽連結 |
| `guiConfigContributions`、`guiOnboardingSteps`、`guiThemes` | 桌面設定欄位/群組/動作/預設組合、引導步驟與啟動期主題 |
| `userscripts`、`scheduledSourceDescriptors`、`downloadTypes` | 使用者腳本資源、排程工作來源描述檔、下載工作台作品類型描述檔 |

## 從範本開始

| 範本 | 適用情境 | 已包含內容 |
| --- | --- | --- |
| `minimal-feature-plugin` | 宣告式頁面、導覽與 i18n | `declarative-process` worker、PF4J 入口、route/static/i18n 與 thin JAR 測試（無 Spring 子上下文） |
| `download-type-plugin` | 新增可下載作品類型與畫廊 | `host-process-full-trust`、下載類型描述檔、5 種取得模式、佇列、排程來源、Vue 插槽、獨立畫廊與前後端測試 |
| `typed-service-plugin` | 跨外掛型別化服務與遠端呼叫 | 獨立 `api` / `contract` / `provider` / `consumer` 多模組專案與 Schema/用戶端產生 |

複製至儲存庫外後，範本是不繼承主儲存庫 parent 的獨立 Maven 專案，直接執行 `mvn clean verify` 即可驗證（在主儲存庫內可用 `mvn -f plugin-templates/pom.xml clean verify` 驗證）。

Maven 相依宣告（Java 控制器若使用未明確命名的 `@PathVariable` / `@RequestParam`，須設定 `<maven.compiler.parameters>true</maven.compiler.parameters>` 或 `-parameters`）：

```xml
<dependency>
    <groupId>io.github.sywyar.pixivdownloader</groupId>
    <artifactId>pixivdownload-sdk</artifactId>
    <version>SDK_VERSION</version>
    <scope>provided</scope>
</dependency>
```

Gradle 使用 `compileOnly("io.github.sywyar.pixivdownloader:pixivdownload-sdk:SDK_VERSION")`，sbt 使用 `"io.github.sywyar.pixivdownloader" % "pixivdownload-sdk" % "SDK_VERSION" % Provided`。複製範本後，請統一替換 Maven `artifactId`、全域唯一外掛 ID、Java 套件名稱與類別名稱前綴、版本號、路由前綴、靜態資源目錄、私有資料表名稱和 i18n namespace。

## 外掛套件描述檔與子上下文組裝

JAR 根目錄必須包含 `plugin.properties`：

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

- `plugin.id` 必須與 `PixivFeaturePlugin.id()` 完全一致；`plugin.requires` 宣告所需 SDK 版本（穩定版依 `requiredMajor == hostMajor && requiredMinor <= hostMinor` 比對，預先發行版採用 `alpha.N` / `beta.N` / `rc.N` 並要求精確符合）。
- `pixiv.execution-mode` 必填（`declarative-process` 或 `host-process-full-trust`）；`pixiv.lifecycle-policy` 可選 `hot-reload`（預設）、`backend-restart` 或 `process-restart`；`pixiv.risk-signals` 可宣告風險訊號 token。
- `pixiv.desktop-only` 預設為 `false`。僅供桌面使用的外掛可設為 `true`。無頭啟動時，主程式會略過這類外掛，除非後端外掛直接或間接將它列為必要相依項目。略過的套件仍會在外掛管理頁顯示為已安裝。
- `plugin.dependencies` 用來宣告外部 PF4J 套件之間的相依關係。將 `core` 等宿主內建元件列為必要相依項目，會在寫入安裝目錄前遭到拒絕。請使用 `plugin.requires` 宣告所需的宿主 SDK 版本。
- 桌面介面提供者可用 `DesktopUiHost.stopBackend(afterStop, onFailure)` 要求停止後端。需要獨占資料的工具應在 `afterStop` 中啟動。要求獲接受後，成功與失敗只會觸發其中一個回呼。傳回 `false` 表示要求立即遭拒，不會觸發回呼。
- 同步桌面下載根目錄時，先呼叫 `DesktopUiHost.validateDownloadTemplateRoot(root)` 檢查所選目錄。通過檢查後再送出目錄遷移，遷移成功後呼叫 `saveDownloadTemplateRoot(root)`，保留現有的範本後綴。
- 外部入口實作 `PixivPluginProvider`，只回傳唯一的 `PixivFeaturePlugin`；Spring 子上下文的明確 `@Bean` 設定類別由描述符 `pixiv.configuration-classes` 宣告，禁止依賴宿主套件掃描：

```java
public final class ExampleDownloadPf4jPlugin
        extends org.pf4j.Plugin implements PixivPluginProvider {
    @Override
    public PixivFeaturePlugin featurePlugin() {
        return new ExampleDownloadPlugin();
    }
}
```

### Web 路由、靜態資源、i18n、通知範本與問卷插槽

SDK 2.x 保留舊路由宣告的二進位相容性。主程式將 `AccessPolicy.VISITOR` 對應到 `ADMIN`，將 `VISITOR_AND_INVITED_GUEST` 對應到 `INVITED_GUEST`。頁面請求只會解析為管理員或受邀訪客。舊外掛仍可引用 `Audience.VISITOR`。`ApplicationModeProvider.getMode()` 固定回傳 `"solo"`，已淘汰的訪客配額與多人設定服務不再執行配額或設定操作。

每個 Controller 路徑、靜態資源和 HTML 頁面，均須由同一外掛在 `routes()` 中宣告 `AccessPolicy`（支援 `publicRoute`、`invitedGuest`、`admin`、`local`、`gui`；未宣告的 `path + method` 回傳 404）：

```java
@Override
public List<WebRouteContribution> routes() {
    return List.of(
            WebRouteContribution.admin("/example-download-gallery.html"),
            WebRouteContribution.admin("/example-download-gallery/**"),
            WebRouteContribution.admin("/api/example-download/gallery"));
}
```

- **業務通知範本**：情境 owner 在子上下文註冊 `NotificationTemplateContributor` Bean，回傳純值 `NotificationTemplateContribution(scenarioId, medium, locale, titleTemplate, bodyTemplate)`（單一標題上限 16 KiB、正文 1 MiB，單一外掛最多 256 項 / 8 MiB；填入不可信值前必須進行 HTML 跳脫）。
- **PostHog 調查與站內信**：Web 外掛可宣告 `plugin.dependencies=posthog?@1.0`，載入 `/pixiv-posthog/pixiv-posthog.js` 並呼叫 `window.PixivPostHog.createSurveyClient` 與 `captureSurveyWithAck`；需要常駐管理員站內信時，使用 `new SurveyInboxMessage(...).toUiSlotContribution()` 貢獻 `notification.inbox` 插槽。

## 新增下載類型的完整流程

下載類型由同一外掛協同貢獻：

1. **宣告 `DownloadTypeDescriptor`**：在 `PixivFeaturePlugin.downloadTypes()` 中回傳 descriptor（`contractVersion = DownloadTypeDescriptor.PACKET_CONTRACT_VERSION`、全域唯一 `type`、i18n 鍵、圖示與顏色 token、同源行為模組 `moduleUrl`、支援的取得模式 `single-import` / `user` / `series` / `search` / `quick`、`cancelSupported`、篩選與設定白名單）。JavaScript 回傳的 descriptor 也須宣告 `contractVersion: 2`。宿主會拒絕版本 1 的類型宣告。JavaScript 模組省略版本或宣告為 1 時，工作台不會啟用該類型。
2. 在 `moduleUrl` 中呼叫 `PixivBatch.queueTypes.registerModule(initializer)`。初始化函式回傳 `{descriptor}`。在描述器上宣告 `packetSource`（來源類型的完整識別碼）與同步函式 `packetDefinition(items)`，將勾選的作品轉成一般的 JSON 物件。實作已宣告的 `import`、`acquisition.*`、`filters` 和 `settings`。非同步預覽應接收本次啟用的取消訊號，並在 `onCleanup()` 移除監聽器。
   工作台負責繪製作品卡片，`acquisition.*` 可省略 `render`、`cardId`、`gridCardId` 和 `innerCardHtml`。若外掛也支援要求這些掛鉤的舊版工作台，請保留對應實作。
3. **後端解析可信身分**：Controller 注入父上下文提供的 `RequestOwnerIdentityResolver` 以解析目前請求身分（嚴禁信任請求主體或參數自行宣稱的 owner UUID），並在檔案持久寫入磁碟且紀錄提交後，才標示完成。
4. **實作 `QueueOperations` 與確實排空（Quiesce / Drain）**：`workKey` 為不透明字串（由宿主透過 `POST /api/download/queue/{queueType}/cancel` 的 JSON 請求主體傳遞）。凡有非同步或背景任務的佇列，必須覆寫 `prepareQuiesce` 以停止接納新請求，並回傳具有正世代編號的真實 `QueueDrain`，待進行中任務歸零後完成 drain。
5. 在 `scheduledSourceDescriptors()` 宣告來源，並在子容器註冊 `ScheduledSourceExecutor` 和 `ScheduledWorkExecutor`。來源提交附帶類型的作品識別碼，作品執行器在檔案寫入與資料庫交易提交後回報結果。需要等當頁執行完畢再翻頁時，可呼叫 `context.workSink().drain()`，再以 `context.isPending(key)` 檢查等待重試的作品。選用的介面插槽以 `WebUiSlotContribution` 宣告，由主程式提供的 `PixivVue.mountUiSlot` 掛載。
   在 `finishRun(context)` 中，可透過 `completedPacketWorks()` 讀取該執行器在下載包中的作品結果，包含先前各輪已下載的作品和帶有結果屬性的跨包重用作品。使用 `reportPacketWorkResult(key, resultCode)` 儲存後續操作的結果碼。作品原有的下載或略過計數維持不變。週期排程的 `completedPacketWorks()` 回傳空映射。
   作品執行器遇到需要使用者處理的本機輸出衝突時，可拋出類別為 `OUTPUT_CONFLICT` 的 `ScheduledExecutionException`，並提供具體原因碼。宿主會將該作品記為失敗並繼續處理其他作品。手動下載包可在排除衝突後重試。週期計畫保留待處理記錄，依來源的重放策略在後續輪次重試，衝突不消耗重試次數。`reportPacketWorkResult` 收到不合法的結果碼時會拋出 `ScheduledExecutionException`，錯誤碼為 `schedule.work.invalid-result`。
6. **接入統一提交入口 `POST /api/download/tasks`（`DownloadSubmissionHandler`）**：在外掛子上下文註冊 `DownloadSubmissionHandler` Bean：
   - `workType()` 回傳作品類型識別碼，`inputSchemaResource()` 可回傳外掛內 JSON Schema 的絕對 classpath 路徑供宿主產生 OpenAPI。
   - 在 `submit` 中驗證輸入選項，並在成功回傳前呼叫 `DownloadLifecycle.track` 登記宿主傳入的 `DownloadAttempt`。
   - **錯誤與原因碼回傳**：宿主透過 SDK 預設方法 `submitAndReportFailure` 跨越外掛代理傳遞結構化失敗原因（既有實作可繼續只覆寫 `submit`）。若上游查詢作品中繼資料時明確回傳 404，拋出 `new DownloadTaskException(DownloadTaskException.Code.WORK_NOT_FOUND)` 使首次提交直接回傳 `404 WORK_NOT_FOUND`（僅缺單頁或附件時保留對應資源失敗語意）；若提交選項無效，拋出帶 JSON Pointer 與穩定原因碼的 `InputFieldException`（如 `/options/pages` 與 `out_of_range`，診斷中嚴禁包含輸入原值或憑證）。
   - **進度回報**：目前步驟總量已知且大於 `0` 時，使用該次嘗試登記的佇列控制代碼呼叫 `DownloadLifecycle.reportProgress(attempt, task, progress)`（`DownloadTaskProgress` 單位可選 `PAGES`、`IMAGES` 或 `BYTES`，完成數與總數須同單位；最終狀態仍由終態事件決定）。

`plugin-templates/download-type-plugin` 提供非 Pixiv 來源的範例。勾選兩部作品時，前端回傳以下定義。來源註冊為 `example-download.ids`，作品類型為 `example-download`。其他外掛可以定義自己的來源格式。

```json
{"ids":["42","43"]}
```

工作台提交定義快照與來源目前的 `activationToken`。一次勾選的不同作品類型須宣告相同的 `packetSource`。工作台將完整清單傳給第一個所選類型的 `packetDefinition`，該函式須能處理清單內的所有類型。伺服器驗證定義、找出作品並執行下載，關閉頁面後仍會繼續。憑證透過獨立的憑證管道傳遞。

要顯示下載完成後的進度，請設定 `ScheduledWorkResult.liveStatusAvailable`，並在結果屬性中保存實際提交的作業 ID。選用的 `packetResultProgress(row, signal)` 讀取該次作業，回傳 `{liveStatus, done}`，沒有相符記錄時回傳 `null`。工作台在 `done`、離開頁面或切換 Packet 後停止輪詢。請在顯示時翻譯狀態碼，並在取消時釋放請求。

要讓宿主合併明確選取的作品，請在來源定義 schema 根節點加入 `x-packet-items`。`array` 指向作品陣列，`id` 和 `type` 為相對於各項目的 JSON Pointer。固定類型時用 `workType` 取代 `type`。省略這項宣告時，宿主會保留整份來源定義。

`"x-packet-items": {"array":"/items","id":"/id","type":"/type"}`

## 新增外掛自有畫廊

每個下載類型外掛完整擁有自己的畫廊 HTML、CSS/JS、路由、i18n 與 Controller（`/pixiv-gallery.html` 與 `/api/gallery/**` 僅歸官方 Pixiv 畫廊外掛所有，不存在通用畫廊聚合 API）。

要接入畫廊頂部的跨類型切換列，在自有畫廊 HTML 頂部放入：

```html
<nav data-nav-slot="gallery.type-switch"></nav>
```

並在 `navigation()` 中貢獻 `NavigationPlacements.GALLERY_TYPE_SWITCH` 導覽項目（側邊欄入口則使用 `gallery.sidebar`、`gallery.sidebar.tools`、`novel.sidebar`、`novel.sidebar.tools`）：

```java
new NavigationContribution(
        "example-gallery-type-switch",
        Set.of(NavigationPlacements.GALLERY_TYPE_SWITCH),
        "example-download", "nav.gallery",
        "/example-download-gallery.html", "images",
        AccessPolicy.ADMIN, 50)
```

## 設定、憑證和檔案

| 資料類別 | 磁碟路徑 | 外掛存取方式 |
| --- | --- | --- |
| 宿主設定與外掛開關 | `config/config.yaml` | 經 Core API 穩定連接埠（如 `DownloadSettings`、`OutboundProxySettings`）以唯讀方式取得 |
| 外掛業務設定 | `config/plugins/{pluginId}.properties` | 子上下文 `Environment`（建議 `Binder.get(environment).bind(...)`）與 `GuiConfigContribution` |
| 外掛敏感憑證 | `config/credentials/{pluginId}.properties` | 宿主加密儲存，僅將本 owner 已宣告的敏感鍵注入子上下文 `Environment` 或 `PluginCredentials` |
| 外掛狀態與持久資料 | `state/{pluginId}/`、`data/{pluginId}/` | 注入 `RuntimePathProvider`，呼叫 `stateDirectory()`、`dataDirectory()` |
| 下載作品檔案 | `{rootFolder}/{pluginId}/` 或外掛自訂目錄 | 由 `DownloadSettings.getRootFolder()` 衍生，不得寫入 `state/` 或 `data/` |

- **資料庫存取**：新外掛注入 `PluginDatabase`，透過 `privateSchema()` 與 `privateStorageMigrations()` 宣告結構，使用 `read(work)` / `transaction(work)` 執行與方言無關的操作（相容 SQLite 與 PostgreSQL）；參與主資料庫協作時，注入 `PluginMainDatabase` 存取本 owner 受管資料表或已申請的 `sharedMainStorage()`。
- **資料庫提供者的寫入交易**。如果每個實體資料庫同時只允許一個寫入者，`DatabaseConnectionTarget.writeStartLock()` 可為存取同一資料庫的目標回傳同一把公平鎖。宿主在借用連線前排隊，寫入交易開始後立即釋放這把鎖。實作 `prepareTransaction(connection, readOnly, lockWaitMillis)` 時，依本次時限等候寫入鎖，並在歸還連線前還原原有設定。只有因爭鎖而尚未開始寫入交易時，才拋出 SQLState 為 `55P03` 的 `SQLTimeoutException`。宿主可重新借用連線嘗試啟動交易。等候逾時後，呼叫端會收到 `DATABASE_BUSY`。業務回呼最多執行一次。既有提供者可沿用雙參數方法。下載觀察者可從失敗事件的 `DownloadEvent.FailureReason.DATABASE_BUSY` 辨識這種情況。
- **出站 HTTP / WebSocket**：注入 `OutboundHttpClientFactory` / `OutboundWebSocketClientFactory`，建立由外掛 Bean 擁有並在銷毀時 `close()` 的用戶端（`exchangeStream` 回傳的回應串流必須在所有分支關閉）；禁止自行建立 `HttpClient`、`ProxySelector` 或依賴宿主 HTTP 設定類別。
- **存取 Pixiv**：讀取 `www.pixiv.net` 的 JSON 時注入 core-api 的 `PixivAjaxClient`，讀取 `*.pximg.net` 的圖片或動圖封存檔時注入 `PixivMediaClient`，不要用 `OutboundHttpClientFactory` 自行請求 Pixiv。宿主統一加入瀏覽器請求標頭，套用代理設定與回應大小上限，不跟隨重新導向；請求使用已儲存的憑證時，依宿主的憑證重試規則改用候選憑證。`PixivAjaxClient` 接受 `/ajax/**`、`/rpc/**`，以及查詢參數含 `format=json` 的根層級 `*.php` 頁面，失敗時拋出 `PixivAjaxException`。`PixivMediaClient.open(source, referer, maximumBytes)` 只把傳入的 Pixiv 頁面作為 `Referer` 送出，不送出 Cookie；回傳的 `PixivMediaStream` 必須在所有分支關閉，`exceededLimit()` 用於區分超過位元組上限與一般傳輸失敗。宿主不會攔截以通用用戶端發往 Pixiv 的請求，但帶有登入 Cookie 卻缺少瀏覽器請求標頭的請求，可能被 Pixiv 的前置防護直接拒絕（HTTP 403）。
- **串流回應中止**：回應已開始傳回後，若上游內容截斷、超出位元組上限或轉換失敗，先在預設日誌層級記錄原因與必要的業務上下文，再拋出 core-api 的 `ResponseStreamAbortedException`。宿主只結束連線，不補寫錯誤內容，也不再記為伺服器讀寫錯誤；用戶端中斷連線仍依宿主原有方式處理。

若熱重載時需要一併更新位址、憑證等欄位，可讓宿主行程內的 `@ConfigurationProperties` Bean 實作 `AtomicConfigurationProperties<T>`。建立 Bean 時，使用子上下文的 `Binder` 綁定初始值。`snapshotType()` 傳回不可變類型（例如 record），`publish(T)` 一次替換整份快照。每次呼叫只讀取一次快照，再從中取用各欄位。

儲存桌面設定時，`requiredWhen` 讀取儲存後的有效值，也可檢查同一外掛的憑證。密碼欄留空或只輸入空白時，沿用仍有效的已儲存憑證。透過 `DesktopUiHost` 同時操作應用程式設定和外掛憑證時，先取得 `applicationConfig()` 的寫入鎖定，再鎖定憑證的 owner。

## 獨立服務契約與組合

SDK 2.x 支援跨外掛型別化服務（參考 `typed-service-plugin` 範本）：

- 契約載體外掛透過 `pixiv.contract-api` 與 `pixiv.contract-sha256` 宣告原始純 JDK API JAR（採用 `process-restart`）；提供者在 `serviceExports()` 匯出實作，消費者在 `serviceImports()` 宣告相依性並注入 `PluginServices`。
- 呼叫 `find(key)`、`require(key)`、`findAll(key)` 或生命週期綁定 `bind(keys, activation)` / `bindAll(keys, activation)`，取得綁定精確 publication 的代理。
- 外掛應在呼叫時透過宿主介面確認所需的上游能力是否可用，並僅在依賴該能力的操作中處理能力缺少或呼叫遭拒的情況。
- 使用 `sdk-tools.jar` 產生 JSON Schema、遠端呼叫配接器與檢查二進位相容性：

```text
java -jar sdk-tools.jar schema <api-module> <classpath>
java -jar sdk-tools.jar remote <consumer-module> <classpath> example.one.Service example.two.Service
java -jar sdk-tools.jar contract-evolution <old-api.jar> <new-api.jar> <new-report.json>
```

大整數在 record 欄位標註 `@ValueProperty(encoding = ValueEncoding.DECIMAL_STRING)`；`UUID`、`Instant`、`Duration`、`float`、`double` 使用 SDK 固定的無損字串編碼。

### 呼叫多模態模型

AI 外掛自 1.1.0 起透過契約 `multimodal-inference-contract` 提供圖文推理：輸入文字與圖片，傳回文字。推理使用使用者在「AI 模型」頁儲存的服務供應商、模型、憑證與代理，使用方不會接觸金鑰。能否辨識圖片取決於所選模型，使用者可點擊「測試圖片輸入」確認。

AI 外掛 1.1.0 相容宿主 SDK 2.0。執行 AI 外掛 1.2.0 需要宿主 SDK 2.1。

1. 從 `multimodal-inference-contract` 外掛套件取出 `lib/pixivdownload-multimodal-inference-api.jar`，作為 `provided` 相依項目參與編譯，不要打包進自己的外掛。
2. 在 `plugin.properties` 宣告 `plugin.dependencies=multimodal-inference-contract@>=1.0`。不需要依賴 `ai`，缺少 AI 外掛時自己的外掛仍會啟動。
3. 在 `serviceImports()` 傳回 `KEY`，注入 `PluginServices`，每次操作前用 `find` 檢查能力。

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

範例把各種失敗都合併為 `null`，實際功能應依狀態給出不同提示。`find` 在缺少能力時傳回空值；存在多個提供者時擲出 `ServiceAccessException`（原因為 `AMBIGUOUS`），可改用 `findAll` 選擇。提供者撤回後，已取得的代理擲出 `ServiceAccessException`，上傳控制代碼一併失效。

| 狀態 | 處理方式 |
| --- | --- |
| `NOT_CONFIGURED` | 提示使用者啟用 AI，並填寫有效的位址與模型 |
| `REJECTED` | 提示檢查金鑰、模型是否支援圖片以及內容限制；不要自動重試 |
| `BUSY`、`RATE_LIMITED` | 稍後重試 |
| `MEDIA_UNAVAILABLE` | 重新上傳圖片 |
| `LIMIT_EXCEEDED` | 依 `capabilities()` 縮小圖片、減少文字或合併片段 |
| `CONFIG_CHANGED` | 暫停任務，等待使用者確認 |
| `INVALID_REQUEST` | 修正請求，並核對圖片內容與宣告的類型一致 |
| `UNSUPPORTED` | 目前的提供者沒有該能力，改用其他輸入或提供者 |
| `FAILED` 及無法識別的狀態 | 視為失敗；請求可能已計費 |

宿主先複製請求，提供者再檢查 `capabilities()` 公布的限制。通過複製但超出提供者上限的請求會在呼叫模型前傳回 `LIMIT_EXCEEDED`。宿主的參數與結果共用 1 MiB 估算複製預算、16,384 個值節點及 32 層深度上限。輸入超過宿主預算時，代理會在進入提供者前擲出 `ServiceAccessException`，原因為 `INVALID_VALUE`。傳回值不符合複製契約時也可能收到 `INVALID_VALUE`。請在功能入口捕捉例外，依 `reason()` 與提供者狀態分別處理，避免自動重試。

內容過濾或模型明確拒答時會傳回 `REJECTED`。未經過濾的回覆缺少可用內文，或內文超過 `maxReplyChars` 時，會傳回 `FAILED`。請用 `status` 決定如何處理。`detail` 是提供者產生的即時顯示摘要。

GUI 與 `POST /api/admin/ai/image-test` 共用一個圖片測試名額。若已有測試正在執行，端點會回傳 HTTP 200，內容為 `success: false` 和 `code: "busy"`，這次請求不會呼叫模型。

- 透過 `capabilities()` 讀取提供者的上限。AI 外掛接受 JPEG、PNG 和 WebP，單張圖片最多 6 MiB，單次請求最多 20 張、合計 12 MiB。每次請求最多可包含 256 則訊息、2,048 個片段及 131,072 個 UTF-16 碼元的文字。外掛在呼叫模型前檢查這些上限，並為最多 262,144 個碼元的回覆預留空間。一般推理最多同時執行兩個請求，圖片控制代碼閒置五分鐘後到期。
- **呼叫方式**：`infer` 同步執行，可能持續數分鐘，不要在持有鎖或介面執行緒中呼叫。圖片控制代碼關閉前可用於多次請求，須在 `finally` 中關閉。圖片只能放在使用者訊息中。`callType` 只用於日誌，最多 64 個字元，限小寫字母、數字、點、底線和連字號。
- **持久任務**：儲存 `capabilities().fingerprint()`，恢復時作為 `expectedFingerprint` 傳入。位址或模型變更後傳回 `CONFIG_CHANGED`，只更換金鑰不受影響。
- **使用者資料**：圖片會傳送到使用者設定的模型服務，應由使用者主動啟動相關功能。
- **相容性**：同一主版本內可能新增方法、狀態和 record 欄位，原有建構子保留。處理狀態的 `switch` 須寫 `default` 分支。

自 SDK 2.1 起，桌面動作把憑據送到可設定的 HTTP 端點時，請以 `GuiConfigActionPayloadField.originScopedCredential(payloadPath, fieldKey, originFieldKey)` 宣告密碼對應，並將同一 owner 的位址欄位以字串放入請求內容。密碼留空時，Swing 與 Compose 只會在草稿與已儲存位址的通訊協定、主機及有效連接埠相同時重用已儲存憑據。明確輸入的憑據優先。

未通過請求內容驗證的動作不會登記憑據清除關係。儲存不同來源的位址或從環境封存還原該位址時，宿主會清除舊憑據。必填驗證使用儲存後仍可用的憑據。舊版桌面介面會提示升級，獨立的設定與動作仍可使用。

## 不依賴 GUI 的憑證與通用操作驗證

- **`PluginCredentials`**：外掛可在 `credentialKeys()` 宣告本 owner 前綴下的敏感鍵（最多 128 項，單值 64 KiB、單批 1 MiB；同名 GUI 欄位必須標為敏感），注入 `PluginCredentials` 執行原子 `read`、`update`、`delete`。
- **HTTP Hooks**：提供 `OperationHook` Bean，實作 `id()`、`definition()`、`generation()` 與 `invoke(...)`。宿主從 Spring 的實際映射探索介面，包括 owner、方法、路由範本與匹配條件。一般控制器及動態外置控制器均不需 Hook 註解或 Guard 包裝。正式綁定選擇 endpoint 或明確設定的介面群組；`OperationEndpoint` 僅為可選的操作分組資訊。
- **綁定與查詢**：管理員讀取 `/api/web/operation-hooks/catalog`、`definitions`、`configuration`；保留原設定，以 `{revision, settings}` 呼叫同前綴的 `prepare`，審閱目標、受影響頁面與權限，再將 `{plan, approvals}` 提交至 `publish`。設定含 `groups` 與 `bindings`；綁定指定 `id/hook/operation/endpoint/phase/order/completion/configuration/fields`，`operation` 與 `endpoint` 二選一。`resolveTargets` 與 `getFormEndpoints(pageId, formId, actionId)` 共用解析器；須處理未宣告、歧義、越權與不可用，探索不授予呼叫或綁定權限。
- **執行與資料**：`BEFORE_INVOKE` 在宿主驗證授權、CSRF 與准入之後、controller 之前回傳 `CONTINUE/REJECT/CHALLENGE`。預設僅傳中繼資料；正文、查詢參數與結果欄位經正式 `fields` 白名單有界擷取，禁止憑證欄位。提供者不會取得 servlet 物件或業務 action。`AFTER_COMPLETION` 可篩選 `SUCCEEDED/FAILED/BLOCKED/TIMED_OUT/CANCELLED` 或 `ALL`；成功僅表示 HTTP 狀態小於 400，不推斷正文業務結果、交易提交或背景任務完成。SSE、下載與非同步請求僅觀察完成中繼資料，不快取整條串流。
- **挑戰與生命週期**：`POST /api/operation-hooks/prepare` 與 `X-Pixiv-Hook-Ticket` 處理挑戰準備、正式修訂核對和單次消費，業務 DTO 不增加證明欄位，框架不盲目重放請求。必需前置提供者缺席、故障或逾時時拒絕執行；後置失敗保留原 HTTP 結果，不保證持久送達。Java 工作逾時不代表已停止，精確代際租約保留至實際退出。每頁上限 16 個綁定、128 個表單關係，每個綁定 16 個獲批欄位；HTTP 上限為 64 個在途請求、8 個執行緒、64 個排隊任務，前置累計等待與後置等待各 10 秒。
- **診斷與本地呼叫**：預設英文日誌記錄關聯與單次呼叫 ID、可信外掛 generation/publication、回呼入口、綁定來源、handler/方法/路由範本、階段及結果，不記錄證明或正文。`OperationVerification` 適配互動式前置 Hook；`OperationGuard` 保留給明確的本地同步操作，不在同一 HTTP 入口重複呼叫。元件見[操作驗證碼](/zh-hant/captcha)。

### 以註解宣告固定 HTTP 目標

SDK 2.x 支援在外掛子上下文的單例 `@Bean` 方法上標註 `@HttpHook` 宣告固定 HTTP 回呼，無需修改目標 Controller。下例統計本機健康探針 `GET /api/download/status` 的成功請求（注意該介面僅代表狀態探針，不代表作品下載完成）：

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

- **方法簽章與上限**：回呼方法必須是單例 Bean 的 `public` 同步實例方法，唯一參數為 `OperationHook.Invocation`（`BEFORE_INVOKE` 回傳 `Decision`，`AFTER_COMPLETION` 可回傳 `void`；不支援 `@Async` 或提早回傳後非同步繼續工作）。每個外掛最多宣告 16 個一般或註解 Hook，宿主日誌會記錄實際回呼類別與方法。
- **目標比對**：`targetOwner`、`method`、`path` 指定真實路由目錄中的 handler；同一路徑存在多個候選時，透過 `params`、`headers`、`consumes`、`produces` 精確匹配完整條件集合（空清單不篩選該維度；找不到或仍有歧義時禁止核准，同一 handler 的所有路由別名共用綁定）。
- **欄位讀取與互動挑戰**：一般註解方法僅接收中繼資料（設定固定為 `{}`）。若需讀取請求/回應欄位、宣告設定 schema、掛載資源或發起互動挑戰，請實作 `OperationHook` 並在其 `invoke` 方法上標註 `@HttpHook`（保持 `id()` 與註解 `id` 一致；`fields` 仍須經管理員核准並通過敏感欄位與預算檢查）。動態設定與頁面編輯器綁定繼續使用原介面。
- **管理員審批與 API**：管理員在[外掛管理 → 外掛詳細資料 → HTTP Hook 宣告](/zh-hant/plugin-management#核准外掛的-http-hook)中預覽並核准發布（或呼叫 `GET /api/web/operation-hooks/declarations?provider=<pluginId>` 與 `POST /api/web/operation-hooks/declarations/prepare` 提交 `{revision, provider, id, fingerprint, remove}` 產生計畫後交由 `publish` 發布；切勿跨目錄、外掛或修訂變更重用舊計畫）。

## 一般插槽與頁面元件

一般頁面透過 `/js/pixiv-ui-slots.js` 的 `PixivUiSlots.connect(...)` 掛載 `data-ui-slot`，外掛模組呼叫 `registerModule(moduleUrl, mount)`，並在 `onCleanup` 中釋放 DOM、監聽器與請求。頁面編輯器元件與可編輯頁面的接入方式見[頁面編輯器與外掛元件](/zh-hant/page-editor#開發第三方外掛元件與接入頁面)。

## 維護外部專案與 SDK 升級

### 本地開發

SDK 開發包支援在 IntelliJ IDEA（執行 `Developer Mode`）、VS Code（`Run Plugin` / `Debug Plugin`）、Eclipse（`eclipse/Run Plugin.launch`）或命令列中，直接建置並啟動配套宿主與完整官方外掛，執行資料隔離於專案 `.dev/` 目錄（首次執行會自動下載並核驗固定執行包至 `~/.cache/pixivdownloader-sdk/`）：

```powershell
.\mvnw.cmd verify exec:exec@sdk-run
.\mvnw.cmd verify exec:exec@sdk-debug
.\mvnw.cmd exec:exec@sdk-stop
```

打包形式預設為根目錄含 `plugin.properties`、不含宿主共用類別的 thin PF4J `.jar`；含外掛私有第三方相依項目時，可使用 PF4J JAR-with-lib（私有相依項目置於 `lib/*.jar`）。升級 SDK 時，請將新開發包解壓縮至獨立目錄，對照 Javadoc 更新契約與執行清單，並在外掛管理頁驗證啟停、reload 與任務排空。

## 投稿市場資料

使用 SDK 2.0 建置並通過候選 CI 後，請在社群投稿精靈中選擇與候選套件相符的 Java 25 建置設定。精靈本身仍可在 JDK 17 上執行。

社群投稿精靈支援附加外掛圖示、截圖、外部連結清單，以及多語言 `README`、本次更新說明和 `CHANGELOG.md`（可依版本標題如 `## [v1.2.0]` 自動擷取）。所有文件與圖片隨同一版本 Release 以簽章鎖定，用戶端以淨化後的靜態隔離文件顯示，詳見[社群儲存庫投稿說明](https://github.com/Sywyar/PixivDownloader-community-plugins#投稿与版本管理)。

### 修訂開放中的投稿

在原外掛工程的社群投稿精靈選擇「修訂現有投稿」。也可以從「發布或更新外掛」進入找到的原 PR。首次投稿和版本更新的開放中 PR 都可以保留版本號。若修改了原始碼或授權條款，請先推送原始碼提交，等待該提交的候選 CI 通過。確認修訂預覽後，精靈會把新提交附加到原分支，審核討論仍在原 PR 中。推送中斷時，可以繼續上次的工作階段核對結果。

## 簽署和發布

在主儲存庫建置 `pixivdownload-plugin-signature` 後，使用 `PluginSignatureTool` 管理 Ed25519 金鑰與簽章（私鑰須儲存在儲存庫與建置目錄之外）：

```powershell
# 1. 產生金鑰對與匯出公鑰指紋
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool keygen --directory "C:\secure\keys"
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool public-key --public-key "C:\secure\keys\public-key.pem" --key-id example-2026 --out "public.json"

# 2. 簽署外掛套件與儲存庫 manifest.json
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool artifact --artifact "plugin.jar" --plugin-id example-download --version 0.1.0 --key-id example-2026 --private-key "C:\secure\keys\private-key.pem" --out "plugin.jar.sig"
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool manifest --manifest "manifest.json" --repository-id example.plugins --key-id example-2026 --private-key "C:\secure\keys\private-key.pem" --out "manifest.json.sig"
```

自建外掛儲存庫可發布 `manifest.json` + `manifest.json.sig`（`manifest-v1` 協定）或實作 `paged-v2` 分頁端點，並提供最大 64 KiB 的公網 HTTPS `repository.json` 描述檔，供使用者在桌面設定中一鍵匯入（支援 `DIRECT_STRICT` 或 `GITHUB_RELEASES` 網路策略，以及 `repository-update` 輪替證明和 `plugin-revocations` 撤銷清單）。

需要向主儲存庫貢獻 SDK 契約或官方外掛修復時，請先閱讀[主儲存庫開發](/zh-hant/development)。
