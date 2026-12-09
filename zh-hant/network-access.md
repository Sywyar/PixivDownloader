# 網路存取與第三方服務

本頁說明各功能連線的目標位址、傳送的資料、代理路由與關閉方式。前半部為已安裝應用程式的**執行期請求**；建置、測試、CI 與社群投稿的工程請求另列於[開發、建置和發布流程的網路存取](#開發、建置和發布流程的網路存取)，不會因日常執行應用程式而觸發。

?> 本頁列出程式碼內固定的預設位址及受控動態位址範圍。第三方服務可能經 DNS、CDN、重新導向或暫時下載連結散布資源；管理員自行設定的自訂 URL 取決於實際設定。

## 執行期概覽與代理路由

- **觸發原則**：AI、翻譯、TTS、推播、郵件、驗證碼和 Douyin 僅在啟用且被呼叫時連網；管理員或程式金鑰呼叫 HTTP API（資料回填、來源探索、下載與背景批次、AI/郵件/推播測試、FFmpeg 安裝、更新檢查與下載）同樣會依需求觸發對應外掛請求（測試參數僅當次有效，HTTP 批次可在用戶端斷線後繼續執行，停止任務或停用功能即停止後續請求）。`notification` 外掛啟用後會在背景定期取得簽署公告索引；啟用線上更新與自動檢查時，宿主在啟動就緒後檢查 GitHub Releases；桌面與無頭服務在就緒後依需求於背景回填已登記作品缺少的中繼資料。
- **外掛市場**：`plugin-catalog.enabled`、官方儲存庫與社群儲存庫預設開啟，但應用程式啟動本身不會取得遠端清單；僅在管理員頁面檢查外掛更新、開啟/重新整理市場、預覽儲存庫、安裝外掛或手動重新整理撤銷資訊時，才請求對應儲存庫。
- 開啟下載工作台不會向 PostHog 傳送調查請求。
- **出站代理路由與重試邊界**：
  - Pixiv、線上更新、FFmpeg 自動下載、官方/社群外掛儲存庫、伺服器端驗證碼核驗與公告同步，沿用宿主或任務層級代理設定。
  - AI、翻譯、TTS 和 Douyin 支援功能層級或任務層級的直接連線 / 代理選擇；`direct-strict` 自訂外掛儲存庫強制直接連線。
  - SMTP 使用 `mail` 外掛自有連線與選用 SOCKS 代理；PostgreSQL JDBC 直接連線至目標資料庫伺服器，不經 HTTP 代理。
  - 瀏覽器同源 API、介紹頁 Google Fonts、瀏覽器端 Web Speech API、驗證碼前端控制項、PostHog 與使用者腳本由瀏覽器直接發起，不經 Java 後端代理。
  - 外掛使用宿主受管 HTTP 用戶端時，傳輸層不會對限流、服務不可用或連線錯誤自動重送請求；需重試的功能在業務層依各自策略控制次數與退避。

啟用 S3 作品儲存後，`storage-s3` 外掛程式透過 HTTPS 存取已設定的 Amazon S3 或阿里雲 OSS 端點，以上傳、讀取及刪除私人作品。服務商會收到儲存桶名稱、物件金鑰及簽署請求。上傳時也會傳送作品檔案。OSS 支援同地區的內網端點。瀏覽器仍透過主程式的圖庫網址存取媒體。如要停用此服務，請先將既有作品遷回本機，再停用外掛程式。

Amazon S3 預設使用區域端點。若要指定 VPC 介面端點，請開啟對應選項，並從 AWS VPC 主控台貼上與儲存桶同地區的端點 DNS 名稱。使用閘道端點或已設定私有 DNS 時，可繼續使用標準區域端點。 預設為直接連線。每個服務都可以分別設為依照全域代理開關，或一律使用應用程式設定的 HTTP 代理伺服器。

## 核心宿主與預設請求

- **本地匯入線上指南**：僅當使用者在設定頁或工具頁點選「使用說明與範例」時，才由系統瀏覽器開啟 `https://sywyar.github.io/PixivDownloader/`（頁面從 `cdn.jsdelivr.net` 載入 docsify 資源、從 `raw.githubusercontent.com` 載入專案圖示；URL 僅帶介面語言路徑，不附帶作品 ID、本機路徑、檔案內容或憑證，沿用瀏覽器網路設定而非 Java 後端代理）。
- **同源驗證與國際化**：登入頁透過同源 `/api/auth/check`、`/api/auth/login`、`/api/auth/invite-redeem` 檢查工作階段與提交驗證（返回位址僅接受同源站內路徑）。前端頁面透過 `/api/i18n/meta`、`/api/i18n/messages/{namespace}` 與同源 `i18n-static/` 載入字典（單次逾時 10 秒，缺少字典時最多重試 3 輪：1.5、5、15 秒），不連線至外部翻譯服務。
- **本機 GUI 通道**：桌面模式透過 `http://127.0.0.1:{隨機連接埠}/api/gui/**` 輪詢狀態與提交操作，攜帶後端產生的 GUI token，強制本機直接連線並拒絕代理、重新導向與轉送標頭；`--no-gui` 模式不建立此連接埠。
- **外部連結確認**：在應用程式 Web 頁面點擊外部 HTTP(S) 連結時，會先出現目標位址確認視窗，確認後才由瀏覽器開啟。

| 擁有者 | 目標位址 | 用途與傳送內容 | 觸發與關閉方式 |
| --- | --- | --- | --- |
| 應用程式宿主（更新檢查與下載） | `https://github.com/Sywyar/PixivDownloader/releases/latest/download/update.json` 及 `.sig`、nightly 同名清單、已核驗簽章清單中的安裝包 URL（含 GitHub Release CDN 重新導向） | 檢查更新並核驗內建 Ed25519 簽章（清單/簽章上限 1 MiB / 16 KiB）；僅在使用者確認更新後下載安裝包（上限 500 MiB，核對精確大小與 SHA-256）。不傳送目前版本、Cookie 或憑證 | `update.enabled` 與 `update.auto-check` 預設開啟（啟用 nightly 時會獨立檢查兩路清單）；沿用宿主代理，最多 5 跳 HTTPS 重新導向。本專案 GitHub Release 入口的整條鏈路限於 `github.com`、`githubusercontent.com` 及其子網域；啟用代理時由代理解析網域，不受本機 Fake-IP 影響。直接連線和自訂更新位址仍逐跳檢查公網 IP。關閉上述設定即可停用 |
| 應用程式宿主（介紹頁字型） | `https://fonts.googleapis.com/css2?...`、`https://fonts.gstatic.com/...` | 瀏覽器載入 Noto Sans SC 字型，僅暴露標準瀏覽器連線資訊 | 開啟 `intro.html` 時觸發；不經後端代理，封鎖網域後會自動退回本地字型 |
| 應用程式宿主（連線探測） | `https://www.pixiv.net/` | 偵測後端至 Pixiv 的連線能力，不攜帶 Pixiv Cookie | 首次設定引導或手動執行探測時觸發，無背景心跳 |
| `notification` 外掛 | `https://sywyar.github.io/PixivDownloader-Remote-Content/announcements/index.json`、相鄰 `.sig` 及 `.../announcements/<message-id>/<locale>.html` | 核驗官方 Ed25519 簽章、有效期限、遞增序號與正文 SHA-256，僅為未知或摘要變更的公告下載多語言受控 HTML 並儲存在本地；不傳送 Cookie 或應用程式憑證 | 啟動後隨機等待 0–30 分鐘，之後每 6 小時（±15%）檢查（支援 `ETag`/`Last-Modified` 條件請求與退避）。沿用宿主代理；停用或解除安裝 `notification` 即停止 |

## Pixiv 下載、瀏覽與匯入

| 擁有者 | 目標位址 | 用途與傳送內容 | 觸發與關閉方式 |
| --- | --- | --- | --- |
| 應用程式宿主（共用查詢與縮圖） | `https://www.pixiv.net/ajax/user/{id}?lang=zh`；HTTPS `*.pximg.net`、`embed.pixiv.net` | `/api/pixiv/user/{id}/meta` 使用請求提供的取得憑證；排程查詢 `/api/pixiv/user/{id}/meta/schedule` 使用本次排程的憑證與代理，已綁定的 secret 僅在伺服器端讀取。`/api/pixiv/thumbnail-proxy` 僅存取上述圖片網域，不帶 Cookie、不跟隨重新導向，單次上限 100 MiB | 頁面請求對應本地介面時觸發。儲存 User 來源的插畫或小說排程時，同一使用者已有有效名稱快照便沿用；新增、更換使用者或缺少名稱時查詢並儲存名字，查詢失敗則不儲存排程。停止相關預覽、不儲存這類排程即可避免對應請求 |
| 應用程式宿主（中繼資料回填） | `https://www.pixiv.net/ajax/illust/{id}`、`/ajax/novel/{id}` | 先匯入已登記作品目錄的舊 `.meta.json` 並用本地中繼資料補缺，仍有缺少才不帶 Cookie 請求上述介面（單次上限 4 MiB；404 記入 `data/backfill/unreachable.json`，年齡限制回應會暫緩自動重試） | 桌面與無頭服務啟動就緒後，於背景自動回填，或從桌面工具頁 / 獨立 CLI 手動執行；讀取已儲存的全域代理（工具頁可單次暫時覆寫），可在工具頁或停止服務取消 |
| `pixiv-content` (公開查詢) | `https://www.pixiv.net/ajax/search/artworks/**`、`/ajax/search/illustrations/**`、`/ajax/search/manga/**`、`/ajax/search/novels/**`、`/ajax/illust/**`、`/ajax/user/**`、`/ajax/series/**`、`/ajax/novel/**`、`/ranking.php`、`/ajax/ranking/novel` | 將關鍵字、作品類型、頁碼、日期或 ID 傳給 Pixiv，搜尋繪圖作品與小說，查詢創作者的作品與系列，以及繪圖作品與小說的排行榜。呼叫端可提供本次請求的 Pixiv 憑證。 | 預設安裝。呼叫 `/api/pixiv-content/` 下的介面時使用宿主的代理設定，停用外掛即可停止連線。 |
| `pixiv-content` (作品瀏覽) | `/ajax/illust/{id}/recommend/init`, `/ajax/illusts/comments/roots`, `/ajax/user/{id}/profile/all`, `/ranking.php`, `/rpc/cps.php`, `/ajax/user/self`, `/ajax/user/{id}`, `https://*.pximg.net` | 依作品查詢相關推薦與頂層留言、依創作者列出系列，亦可依作品類型查詢排行榜。標籤建議的關鍵詞會匿名傳送。創作者大頭貼由 CDN 提供，請求不帶 Cookie。 | 呼叫對應 API 時觸發。/me 會先驗證所選帳號，再讀取帳號資料。 |
| `pixiv-content` | `/ajax/search/*`, `/ajax/{illust,novel}/{new,discovery}`, `/ajax/{illust,novel}/recommend/*`, `/ajax/{illusts,novels}/comments/{roots,replies}`, `/ajax/top/*`, `/ajax/watch_list/*`, `/ajax/user/{id}/*`, `/ajax/user/{id}/{illustmanga,novels}/tag`, `/ajax/collection/{id}`, `/ranking.php` | 可用作品標籤搜尋作者投稿。指定多個標籤時，會分批讀取候選投稿。 搜尋使用者、標籤與公開珍藏集，讀取探索頁、全站新作、後續推薦及留言回覆。個人首頁、追更與收藏標籤使用同一個已驗證帳號；依收藏數篩選時也會讀取其會員資格。 | 按需發出請求。標籤搜尋詞會匿名送往 Pixiv。公開珍藏集的封面連結可能指向 embed.pixiv.net。 |
| `pixiv-content` (個人內容) | `https://www.pixiv.net/ajax/user/self`、`/ajax/user/{id}/illusts/bookmarks`、`/ajax/user/{id}/novels/bookmarks`、`/ajax/user/{id}/following`、`/ajax/follow_latest/illust`、`/ajax/follow_latest/novel`、`/ajax/user/{id}/profile/all`、`/ajax/user/{id}/profile/collections`、`/ajax/collection/{id}` | 先以選定的 Pixiv Cookie 確認登入帳號，再以同一個 Cookie 查詢收藏（可依標籤及公開狀態篩選）、關注名單、關注作者的新作與珍藏集。讀取珍藏集內的作品前，會先確認該珍藏集屬於目前的帳號。 | 僅在呼叫 `/api/pixiv-content/me/` 下的介面時連線。 |
| `pixiv-content` (圖片與動圖) | `https://www.pixiv.net/ajax/illust/{id}/pages`、`/ajax/illust/{id}/ugoira_meta`、`/ajax/novel/{id}`、`/ajax/novel/{id}/insert_illusts`、`https://*.pximg.net` | 向 Pixiv 查詢作品各頁、動圖影格、小說封面及文中插圖。向 CDN 取得圖片或影格 ZIP 時，以對應的作品頁或小說頁作為 `Referer`，不傳送 Pixiv Cookie。外掛在本機將影格轉成 APNG。 | 讀取作品詳情時可查詢各頁資訊，讀取小說詳情時會核對文中引用的繪圖作品。僅在呼叫端請求圖片或動圖時從 CDN 取得檔案。 |
| `download-workbench` 外掛 | `https://www.pixiv.net/ajax/illust/**`、`/ajax/user/**`、`/ajax/search/artworks/**`、`/ajax/series/**`、`/ajax/collection/**`、`/ajax/follow_latest/illust`、`/rpc/index.php`、`/ajax/illusts/bookmarks/add` | 取得插畫/動圖/畫師/系列/搜尋/收藏夾/關注新作/約稿中繼資料（一般 JSON 上限 4 MiB，關注新作總頁數未知時，最多掃描 1,000 頁），以及開啟「自動收藏」後，在下載完成時新增收藏；依需求攜帶 Pixiv Cookie | 預覽、快速取得、下載、排程工作、收藏數篩選補查（每次最多並行 6 件）或系列簡介補查時觸發；停用外掛或關閉自動收藏可停止對應請求 |
| `download-workbench` 批次搜尋與搜尋排程 | `https://www.pixiv.net/ajax/search/artworks/**`、`/ajax/search/novels/**` | 手動預覽使用目前憑證，搜尋排程使用任務憑證與代理，逐頁取得作品 | 固定頁數搜尋在本頁完成後請求下一頁，達到本輪上限或本頁仍有作品待重試時停止翻頁。下載設定中的最短翻頁間隔同時適用於手動批次取得；設定正值時，工作台依間隔逐頁請求預覽。停用排程可停止後續執行 |
| `novel` 外掛 | `https://www.pixiv.net/ajax/novel/**`、`/ajax/novel/series/**`、`/ajax/novel/series_content/**`、`/ajax/user/**/novels`、`/ajax/user/**/novels/bookmarks`、`/ajax/search/novels/**`、`/ajax/novels/bookmarks/add` | 取得小說正文、系列（回應上限 1 MiB）、作者小說、收藏、搜尋結果及下載後自動收藏；預覽後緊接的下載，會透過綁定 owner 與憑證的 256 KiB 短期一次性票據，重用已驗證回應 | 小說預覽、合訂、搜尋、排程工作時觸發；停用 `novel` 外掛即停止 |
| 應用程式宿主（共用圖片傳輸） | HTTPS `*.pximg.net`（縮圖另允許 `embed.pixiv.net`） | 下載原圖、封面、縮圖、Ugoira ZIP 與小說內嵌圖（最多 512 個對應），攜帶 Pixiv Referer；非 2xx 不緩衝錯誤正文 | 下載作品、產生封面/縮圖或小說檔案時觸發 |
| 根目錄使用者腳本 | `https://www.pixiv.net/ajax/**`、`*.pximg.net`；設定的後端位址（程式預設 `http://localhost:6999`；從後端安裝的腳本採用安裝位址，已儲存的使用者設定優先） | 在 Pixiv 頁面透過瀏覽器登入狀態讀取作品或進行本地下載；向後端呼叫下載、佇列、收藏夾、小說狀態、`/api/i18n/meta`（3 秒逾時）與工具箱工作階段/Cookie 同步介面（不將 Pixiv Cookie 傳送至小說票據介面） | 在 Pixiv 頁面操作腳本時，由瀏覽器/腳本管理器直接連線；停用腳本即可停止 |
| `pixiv-batch-downloader-import` 外掛與腳本 | 本機 `/api/pixiv-batch-downloader-import/token`, `/api/pixiv-batch-downloader-import`, `/api/pixiv-batch-downloader-import/history`; 腳本更新來源 | 即時自動匯入沿用 PixivBatchDownloader 下載事件中的中繼資料，將本機檔案路徑與中繼資料傳送至 solo 迴路服務。瀏覽器與桌面歷史匯入僅驗證本地紀錄與原始檔案，不請求 Pixiv 中繼資料、不使用 Pixiv Cookie，也不上傳原始檔案。歷史匯入完成後，可在 GUI 確認啟動宿主資料回填 | 自動匯入由下載觸發；歷史匯入由使用者啟動，結束後不會自行啟動回填。停用腳本/外掛或取消任務即停止對應匯入 |

此外，透過 SDK `DownloadTasks.submit` 或管理員 `POST /api/download/tasks` 提交任務時，同樣會呼叫對應外掛取得中繼資料與媒體；工作台在可見時每 2 秒輪詢同源 `GET /api/download/tasks`（終止狀態保留 5 分鐘）。

多 Cookie 只對明確失效或上游 HTTP 401、429 依選擇順序嘗試，每次請求每項最多一次。429 按帳號冷卻至少 30 秒，並遵守更長的 Retry-After；一次中繼資料請求的候選共用 60 秒期限，媒體請求共用 600 秒期限。公開作品讀取及使用者名稱查詢可換帳號，帳號私有來源只使用首選帳號的候選，收藏寫入不切換或重播。403、404、驗證挑戰、網路錯誤、5xx 和本機限流不觸發換號。取消、插件停用和風險保護優先；沿用原代理，不增加輪詢或第三方服務，帶憑證請求不跟隨重新導向。

## 第三方與選用功能外掛

### `douyin` 外掛（第三方，依需求安裝）

預設發行包未預置，僅在手動安裝、啟用並執行 Douyin 操作時存取：

- `https://www.douyin.com/aweme/v1/web/**`：取得使用者作品、喜歡、合集、搜尋、音樂、收藏、帳號與作品詳細資料（攜帶使用者設定的 Douyin Cookie、從 Cookie 擷取的 UIFID 及本地計算的 `x-secsdk-web-signature`）。
- HTTPS `*.douyin.com`、`*.iesdouyin.com`（如 `v.douyin.com`）：透過受限重新導向解析短連結。
- HTTPS `*.douyinvod.com`、`*.douyinpic.com`、`*.douyinstatic.com`、`*.amemv.com`、`*.byteimg.com`、`*.bytedance.com`、`*.bytecdn.cn`、`*.pstatp.com`、`*.snssdk.com`：下載影片、圖集、封面與實況照片。

路由依「任務獨立代理 → 來源預設路由 → 宿主全域代理」選擇；停止任務或停用外掛即停止。

### `ai` 與 `translation` 外掛

AI 外掛使用 OpenAI 相容協定：連線測試、小說翻譯和多角色分析，向所選基底位址的 `/chat/completions` 傳送文字、提示詞、模型名稱與 API Key（小說翻譯附帶最多 1,000 筆名詞對照表項目）；其他外掛透過 AI 外掛辨識圖片時，還會向同一位址傳送所選圖片，「測試圖片輸入」只傳送程式產生的雙色小圖；在桌面設定點擊取得模型清單時，向草稿基底位址的 `/models` 傳送 GET（先匿名請求，遇到 401/403 且已填金鑰時，攜帶 Bearer 金鑰重試一次；`https://api.anthropic.com/v1` 依 [Anthropic 協定](https://platform.claude.com/docs/en/api/models/list)使用 `anthropic-version`、`x-api-key` 與 `after_id` 分頁）。所有請求不儲存 Cookie、不跟隨重新導向。

| AI 預設組合 | 預設基底位址 | AI 預設組合 | 預設基底位址 |
| --- | --- | --- | --- |
| OpenAI | `https://api.openai.com/v1` | 智譜 | `https://open.bigmodel.cn/api/paas/v4` |
| Anthropic 相容 | `https://api.anthropic.com/v1` | Moonshot | `https://api.moonshot.cn/v1` |
| Gemini 相容 | `https://generativelanguage.googleapis.com/v1beta/openai` | 豆包 / 火山方舟 | `https://ark.cn-beijing.volces.com/api/v3` |
| xAI | `https://api.x.ai/v1` | 騰訊混元 / TokenHub | `https://tokenhub.tencentmaas.com/v1` |
| Mistral | `https://api.mistral.ai/v1` | 百度千帆 / ERNIE | `https://qianfan.baidubce.com/v2` |
| Groq | `https://api.groq.com/openai/v1` | 訊飛星火 | `https://spark-api-open.xf-yun.com/v1` |
| DeepSeek | `https://api.deepseek.com` | MiniMax | `https://api.minimax.cn/v1` |
| 阿里雲百煉 / Qwen | `https://dashscope.aliyuncs.com/compatible-mode/v1` | OpenRouter / SiliconFlow | `https://openrouter.ai/api/v1`、`https://api.siliconflow.cn/v1` |
| Ollama（本機） | `http://localhost:11434/v1` | LM Studio（本機） | `http://localhost:1234/v1` |

`translation` 外掛在手動或自動翻譯時呼叫所選引擎。AI 沿用上表設定；有道單條請求 `https://openapi.youdao.com/api`，批次請求 `https://openapi.youdao.com/v2/api`，傳送文本、應用 ID 與本機計算的 v3 簽章，不直接傳送應用密鑰。LibreTranslate 向管理員設定的 `{libretranslate-url}/translate` 傳送 JSON，含單條或陣列文本及選用 `api_key`。兩個引擎分別設定 `translation.<engine>.use-proxy` 與 `read-timeout-seconds`（預設關閉代理、讀取 120 秒）；連線逾時為 30 秒。字元、批次、並行、傳送間隔和限流重試參數見[小說與朗讀](/zh-hant/novel)。回應讀取預算取 1 MiB 與本批實際輸入碼點數乘 16 位元組的較大值，最大 16,000,000 位元組，超限拒絕。僅明確限流時有限重試，逾時等其他錯誤不自動重送。

選擇 LibreTranslate 後，開啟翻譯對話框或重新載入語言時，`translation` 外掛會向同一設定地址的 `/languages` 傳送 GET 請求，讀取目標語言，不傳送正文或 API 金鑰。查詢沿用上述代理、逾時和 1 MiB 回應限制；不開啟對話框或切換引擎即可避免此查詢。有道選項使用內建官方語種表，無額外查詢。

手動、系列或下載後自動翻譯時，`translation` 外掛將選取的標題、簡介或本文片段與目標語言傳給選定的服務。下表的雲端服務均須主動選擇，預設直接連線，可在設定中為各引擎啟用代理。切換引擎後，新工作使用新服務。金鑰和權杖透過 HTTPS 傳送；簽章介面傳送存取 ID 和簽章，簽章密鑰留在本機。

| 提供商 | HTTPS 目的地 | 驗證方式 |
| --- | --- | --- |
| DeepL | `api-free.deepl.com/v2/translate`, `api.deepl.com/v2/translate` | `DeepL-Auth-Key` |
| Google 翻譯 | `translation.googleapis.com/language/translate/v2` | `X-Goog-Api-Key` |
| Microsoft Azure 翻譯 | `api.cognitive.microsofttranslator.com/translate` | `Ocp-Apim-Subscription-Key, Ocp-Apim-Subscription-Region` |
| 百度翻譯 | `fanyi-api.baidu.com/api/trans/vip/translate` | `appid / MD5` |
| 騰訊雲 TMT | `tmt.tencentcloudapi.com/` | `TC3-HMAC-SHA256` |
| 火山翻譯 | `translate.volcengineapi.com/?Action=TranslateText&Version=2020-06-01` | `HMAC-SHA256` |
| 彩雲小譯 | `api.interpreter.caiyunai.com/v1/translator` | `X-Authorization` |
| 小牛翻譯 | `api.niutrans.com/NiuTransServer/translation` | `apikey` |
| 阿里雲機器翻譯 | `mt.aliyuncs.com/` | `ACS3-HMAC-SHA256` |

選擇 DeepL 後，開啟翻譯對話框或重新載入目標語言時也會攜帶金鑰存取同一網域的 `/v3/languages?resource=translate_text`。下表中的其他雲端服務使用內建語言清單。

### `tts`、`push` 與 `mail` 外掛

| 外掛 | 服務 / 通道 | 預設目標位址 |
| --- | --- | --- |
| `tts` | 瀏覽器引擎 | 瀏覽器直接呼叫系統 / 瀏覽器 Web Speech API（不經後端） |
| `tts` | Edge TTS 與版本探測 | `wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1`、同主機 `/voices/list`；交握 403 更新版本時，請求 `https://edgeupdates.microsoft.com/api/products?view=enterprise` |
| `tts` | 雲端與自架 TTS | 小米 MiMo `https://api.xiaomimimo.com/v1/chat/completions`；Fish Audio `https://api.fish.audio/v1/tts`；MiniMax `https://api.minimax.io/v1/t2a_v2`（中國境內 `https://api.minimaxi.chat/v1/t2a_v2`）；ElevenLabs `https://api.elevenlabs.io/v1/text-to-speech/{voice_id}`；阿里雲百煉 `https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation`（國際區 `dashscope-intl.aliyuncs.com`）及回傳的暫時音訊 URL；豆包 `https://openspeech.bytedance.com/api/v1/tts`；VoxCPM / CosyVoice `{base-url}/audio/speech`（VoxCPM 另查 `/models`） |
| `push` | 推播通道 | Bark `https://api.day.app/push`（可改為自架）；釘釘 `https://oapi.dingtalk.com/robot/send`；飛書 `https://open.feishu.cn/open-apis/bot/v2/hook/{key}`；企業微信 `https://qyapi.weixin.qq.com/cgi-bin/webhook/send`；Telegram `https://api.telegram.org/bot{token}/sendMessage`；PushPlus `https://www.pushplus.plus/send`；Server 醬 Turbo `https://sctapi.ftqq.com/{key}.send`；Server 醬³ `https://{uid}.push.ft07.com/send/{key}.send`；自訂 Webhook URL |
| `mail` | SMTP 預設組合與自訂 | 網易 `smtp.163.com:465` / `126.com` / `yeah.net` / `qiye.163.com`；騰訊 `smtp.qq.com:465` / `exmail.qq.com:465`；新浪 `smtp.sina.com:465`；Gmail `smtp.gmail.com:587`；Outlook `smtp-mail.outlook.com:587`；Microsoft 365 `smtp.office365.com:587`；iCloud `smtp.mail.me.com:587`；Yahoo `smtp.mail.yahoo.com:465`；阿里企業郵 `smtp.qiye.aliyun.com:465`；或自訂 SMTP + 選用 SOCKS 代理 |

攜帶憑證的 TTS 與 Push HTTP 請求均不儲存 Cookie、不跟隨重新導向。停用對應外掛、關閉通道或清空憑證即可停止連線。

### 外掛市場、FFmpeg、資料庫、頁面編輯器與驗證碼

- **外掛市場與撤銷檢查**：
  - 官方儲存庫讀取 `https://raw.githubusercontent.com/Sywyar/PixivDownloader-plugins/master/manifest.json`（nightly 為 `nightly-manifest.json`）、依需求取得的歷史分片 `history/<pluginId>-<sha256>.json`、版本 Release 中的市場文件/截圖附件及外掛套件 URL。
  - 社群儲存庫讀取 `https://raw.githubusercontent.com/Sywyar/PixivDownloader-community-plugins/master/generated/current.json`、世代目錄分片、撤銷清單、審核紀錄及已簽署 Release 資源。
  - 自訂儲存庫讀取管理員匯入的 `repository.json`（上限 64 KiB）及其宣告的 `manifest-v1` / `paged-v2` 端點、`revocations.json` 與 `repository-update.json`。
  - 已安裝外掛更新檢查結果快取 5 分鐘（部分失敗快取 30 秒）；相容舊版回退查詢單一外掛最多讀取 10 頁、共用 10 秒時間額度。關閉 `plugin-catalog.enabled` 或對應儲存庫開關即可停用。
- **FFmpeg 自動安裝**：桌面狀態頁下載或 Windows 安裝程式勾選 FFmpeg 任務時，請求 `https://github.com/Sywyar/PixivDownloader-Remote-Content/releases/download/ffmpeg-stable/ffmpeg-release.json`、`.sig` 及對應平台 `ffmpeg-*.zip`，核驗官方 Ed25519 簽章、大小與 SHA-256 後解壓縮（桌面端使用宿主代理，Windows 安裝程式優先使用目前使用者的系統 HTTP/HTTPS 代理）。
- **使用者腳本更新**：從儲存庫安裝的獨立腳本，由 Tampermonkey 存取 `https://raw.githubusercontent.com/Sywyar/PixivDownloader/master/*.user.js`；從後端安裝的腳本指向該後端 `/api/scripts/*.user.js`。
- 管理員開啟已啟用外掛提供的調查後，瀏覽器可連線到該外掛設定的 HTTPS 服務。PostHog 適配器會核對外掛宣告的允許來源。
- **PostgreSQL 資料庫外掛**：透過 JDBC 連線至管理員設定的 `database.jdbc-url`（預設連接埠 5432，連線預先檢查逾時 10 秒），傳送資料庫驗證資料、業務與私有資料庫資料；直接連線至目標伺服器，不經 HTTP 代理。詳見[設定參考](/zh-hant/configuration#主資料庫與引擎切換)。
- **無固定外部公網目標的外掛**：`gallery`、`gallery-tools`、`gui-compose`、`gui-swing`、`page-editor`（內建本地 GrapesJS 與 CodeMirror，關閉 CDN 與遙測）本身僅存取目前執行個體的同源 API，不發起固定第三方公網請求。
- **`captcha` 操作驗證碼外掛**：
  - **ALTCHA（SHA-256 / PBKDF2）、字元驗證碼（Hutool）、滑塊拼圖（Tianai）**：均在目前執行個體與瀏覽器本地完成，不存取第三方服務。
  - **Cloudflare Turnstile**：綁定並發布後，瀏覽器載入 `https://challenges.cloudflare.com/turnstile/v0/api.js` 與 iframe；提交時，伺服器端經受管 HTTP（繼承應用程式代理、禁止重新導向與 Cookie）向 `/turnstile/v0/siteverify` 傳送密鑰與票據。
  - **Google reCAPTCHA v2**：綁定並發布後，瀏覽器載入 `https://www.google.com/recaptcha/api.js?render=explicit`（及 `www.gstatic.com`、`recaptcha.google.com`）；提交時，伺服器端經受管 HTTP 向 `https://www.google.com/recaptcha/api/siteverify` 傳送密鑰與票據。移除元件並重新發布頁面，即可停止外部請求。

## 開發、建置和發布流程的網路存取

以下請求僅在開發者或 CI 執行原始碼建置、相依項目解析、測試、打包、簽署、發布或執行社群投稿工具時發生，**已安裝的用戶端執行期不會發起這些請求**：

| 工程環節 | 存取目標與用途 |
| --- | --- |
| JDK 與容器執行環境 | CI 的 `actions/setup-java` 從 `api.adoptium.net` 查詢並經 GitHub Releases / CDN 下載 Temurin 25 JDK、校驗檔與簽章（ProGuard 工作使用 `jdk+jmods` 同時取得同版本 JMOD；請求僅含版本與平台識別，可帶 job 權杖，不傳送應用程式資料）。Docker 建置與 SDK 專案 `Plugin candidate` 工作流程從 Docker Hub registry / CDN 拉取 `eclipse-temurin:25-jre` 或固定摘要的 Temurin 25 JDK 映像（遵循 runner / Docker 代理設定，可透過 workflow 或 `Dockerfile` 替換來源；用戶端執行不觸發下載） |
| Maven / Gradle / sbt 與 npm 相依項目解析 | Maven Wrapper 與 Java 模組從設定的 Maven 儲存庫/鏡像（預設 `https://repo.maven.apache.org/maven2`、`https://repo1.maven.org/maven2`、`https://plugins.gradle.org`）下載建置工具與相依項目（含 `maven-toolchains-plugin`、Tink、PostgreSQL/SQLite/H2 JDBC、Hutool/Tianai/ALTCHA、Cupertino、WebP/JSON Schema/JCS、sbt-launch 等；Toolchains 與 Compose 僅使用本機已安裝的 JDK 25，不自動下載 JDK）；前端檢查與外掛資源建置從鎖定檔設定的 npm 來源（目前為 `https://registry.npmmirror.com`，維護 Web 資源時偶爾使用 `https://registry.npmjs.org`）下載相依項目 |
| AOT 開發準備 | 明確執行 `AOT Prepare` 時呼叫上述 Maven / Gradle 建置與維護者資源產生流程（沿用 Maven 儲存庫、鏡像、代理與離線 `-o` 設定，僅傳送依賴座標，不上傳執行個體設定或作品資料；快取訓練本身在本機隔離目錄執行，既有產物的 CI 驗收不重複建置） |
| 瀏覽器與資料庫整合驗收 | Playwright 瀏覽器安裝從 `cdn.playwright.dev` / `playwright.download.prss.microsoft.com` 下載 Chromium；明確執行 `page-editor-acceptance.mjs` 驗證碼驗收時，使用官方公開測試金鑰存取 Cloudflare Turnstile 與 Google reCAPTCHA 測試端點；PostgreSQL 容器驗收取得 Docker `postgres:17`，並僅連線至 `PIXIV_TEST_POSTGRES_URL` 隔離資料庫 |
| 貢獻者名單 | Maven 建置應用程式資源時，指令碼會向 `api.github.com/graphql` 傳送儲存庫名稱和目前 Git 歷史中的代表性提交 SHA，以查詢作者與共同作者。透過 `/repos/Sywyar/PixivDownloader` 和 `/user/{id}` 讀取儲存庫擁有者和帳號資料，並從 `avatars.githubusercontent.com` 下載 GitHub 傳回的頭像。`GITHUB_TOKEN` 或 `GH_TOKEN` 只傳送到 API。請求使用環境或系統 HTTP(S) 代理，每次限時 30 秒。Maven `-o` 或缺少權杖時略過。 |
| 授權條款與本地打包腳本 | 授權條款維護腳本依需求讀取 `spdx/license-list-data`；`package-local.ps1` 建置離線包時下載並核驗 `ffmpeg-stable` 資源簽章；`package-installer-with-plugins.ps1 -PluginSource Catalog` 從官方外掛儲存庫下載簽署清單與外掛套件 |
| CI 相依項目快取與驗收產物傳輸 | `actions/cache` 與 `gradle/actions/setup-gradle` 透過 runner 的 GitHub Actions 快取服務讀寫 Maven/Gradle 相依項目及輸入相符的 Compose 編譯與 ProGuard 輸出（主線建置設定、SDK/Compose 原始碼或 ProGuard 規則變更時在 Linux/Windows 預熱快取，僅實際執行 Gradle 的任務才初始化 Gradle 快取並核驗官方 Wrapper 摘要；不上傳 Build Scan 或相依圖）。SDK 建置 job 透過 Actions artifact 服務上傳凍結產物，下游驗收依同次 run 的 artifact ID 下載並核對 SHA-256 |
| SDK 驗證、發布與跨儲存庫 Pages 建置 | `sdk-legacy-plugin.mjs` 下載固定 `gui-swing-v1.0.2` 資源驗證 SDK 2.x 在載入前拒絕 SDK 1.x 外掛；主儲存庫僅驗證通用 SDK 消費者；獨立儲存庫 `Sywyar/PixivDownloader-Plugin-Douyin` 的 `Host compatibility` CI 取得主儲存庫固定宿主提交並依 Maven 來源解析相依項目以驗證外掛相容性（唯讀權限、不傳送使用者憑證、不發布外掛，可停用 workflow 或更新 `HOST_REVISION`）；SDK 發布工作流程向 Sonatype Central Portal 發布 5 個 SDK Maven 座標、向 `Sywyar/PixivDownloader-Plugin-SDK` 建立簽署 Release 並建置 Javadoc GitHub Pages；開發者在 SDK 專案首次執行 `sdk-prepare` / `sdk-run` 時從 SDK Release 下載固定執行包並快取至 `~/.cache/pixivdownloader-sdk/` |
| 主儲存庫 CI、Gate Checks、Release 與公告續簽 | GitHub Actions 執行 Quality Gate、發行包 E2E、簽署外掛發布與 `Gate Checks`（透過 GitHub API 與 App token 為開啟中的 PR 簽發必要檢查）；`PixivDownloader-Remote-Content` 的定時工作流程檢查並續簽 `announcements/index.json.sig`，以及觸發 Pages 部署 |
| 線上文件部署 | 推送 `docs-v*` 標籤時，GitHub 託管執行器從 `github.com` 取出標籤指向的文件提交，確認它屬於 `gh-pages`，再將靜態網站上傳至 GitHub Actions 構件服務。工作流程使用 `GITHUB_TOKEN` 和本次工作的 OIDC 權杖，透過 `api.github.com/repos/Sywyar/PixivDownloader/pages/deployments` 提交部署。構件服務的位址由 GitHub 提供，連線由託管執行器管理。維護者可停用 `Deploy documentation` 工作流程來暫停部署。 |
| 官方外掛下載統計與發布結轉 | `publish-plugins.yml` 預設每日 18:33 UTC 在完整 Quality Gate 通過後，用 `release` Environment 跨儲存庫權杖分頁讀取 `api.github.com/repos/Sywyar/PixivDownloader-plugins/releases`（每頁 100 筆），彙總正式版各版本與 nightly 目前附件下載量，並透過 Git HTTPS 向該儲存庫 `master` 提交簽署清單（私鑰留在 runner，移除 `schedule` 即可停用每日更新；外掛發布腳本替換附件前會經 `releases/{release_id}` 將累計下載量與附件 ID 寫入 Release 說明供重試去重） |
| 社群外掛投稿精靈、隔離建置與審核發布 | 投稿入口 `irm https://raw.githubusercontent.com/Sywyar/PixivDownloader-community-plugins/master/tools/submit.ps1 \| iex` 下載已簽署的 `submission-channel.json` 與固定提交工具，依 `no_proxy` → `https_proxy` / `all_proxy` → Windows 系統代理解析網路（單檔 60 秒、最多 3 次嘗試），透過 GitHub CLI / Git 存取社群儲存庫與投稿者 fork、上傳候選 Release 資源與文件圖片；社群 CI 在受控 Squid 代理容器內，僅從批准的 Maven / Gradle 來源預先取得相依項目，在斷網容器內重建外掛，並透過 GitHub Actions OIDC / Sigstore（`fulcio.sigstore.dev`、`rekor.sigstore.dev`、`tuf-repo.github.com`）產生封存證明、執行審核合併與撤銷清單續簽 |
| 社群撤銷清單定期續簽 | `Renew community revocations` 預設依排程執行。建立或沿用開啟的續簽 PR 後，GitHub 託管執行器透過 GitHub CLI 和該作業的 `GITHUB_TOKEN`，將 `master` 分支名稱、PR 編號及完整 head SHA 傳至 `api.github.com/repos/Sywyar/PixivDownloader-community-plugins/actions/workflows/community-status.yml/dispatches`，啟動受保護的簽署與合併。維護者可在 Actions 中停用續簽工作流程，以停止定期派送 |
