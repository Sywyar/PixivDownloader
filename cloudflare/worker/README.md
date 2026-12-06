# PixivDownloader Issue 与看板自动化

运行在 Cloudflare Workers 上的仓库维护服务，通过 GitHub Webhook 与每日定时任务自动维护 [Sywyar/PixivDownloader](https://github.com/Sywyar/PixivDownloader) 的 Issue 标签、PR 进度流转、正式版关单以及 [Pixivdownloader Roadmap](https://github.com/users/Sywyar/projects/1) 看板。

> **适用范围**：本目录仅供维护 `Sywyar/PixivDownloader` 官方仓库使用（硬编码了该仓库与看板的节点 ID）。下载、使用或自建 PixivDownloader 应用**不需要**部署此 Worker。

---

## 日常协作约定

提 PR、管 Issue 或发版时，自动化依赖以下约定：

### 1. PR 正文如何关联 Issue

合并到默认分支（`master`）的 PR，**只解析正文中 `## 关联` 章节下的独立行**（自动忽略 HTML 模板注释、其它章节的叙述与跨仓库引用）：

- `完成 #123`（支持列表项或同行多项，如 `- 完成 #7、#8 和 #9`）：表示该 Issue 的改动已全部完成。PR 合并后若该 Issue 仍开启，自动替换其进度标签并同步看板：
  - `bug` → `status: fixed`
  - `enhancement`、`feature` → `status: implemented`
  - `question`、`documentation` 或无类型标签 → 不自动改进度（日志记 `issue_type_unknown`）
- `关联 #123`：仅登记为相关 PR，合并时不改变 Issue 进度；但正式版发布收尾时仍会核查该 PR 是否已打进版本 tag。

> **不要使用 `Closes #123` / `Fixes #123` 等 GitHub 自动关单关键字**。本仓库约定 Issue 在对应改动随正式版实际发布后才关闭；合并 PR 后应保持开启并停留在 `Pending release`。若维护者提前将带 `status: fixed` / `status: implemented` 的 Issue 以“已完成（Completed）”手动关闭，卡片仍会留在 `Pending release`，等首个包含它的正式版发布时自动补标 `status: released` 并留言版本号。

### 2. 什么情况下正式版会自动关单

发布 GitHub Release 时，同时满足以下条件才会将候选 Issue 标为 `status: released`、留言版本链接并关闭：

1. **正式应用版本**：非草稿（Draft）、非预发布（Pre-release），且 tag 严格匹配 `vX.Y.Z`（`nightly`、`v1.16.0-beta.1`、`sdk-api-*` 等一律跳过）。
2. **常规收尾**：针对带 `status: fixed` / `status: implemented` 的开启 Issue 或以“已完成”关闭的 Issue。其时间线至少要有一个包含在 tag 内的同仓库提交引用，或一个已合入 `master` 的关联 PR。所有符合条件的关联 PR（含 `完成 #N` 与 `关联 #N`）的合并提交都须包含在该 tag 内。
3. **先行发布的 hotfix**：Worker 从本次 tag 相对最近的正式版祖先 tag 新增的提交中查找完成标识。带显式标识的 Issue 可直接进入发布收尾。主线 PR 的合并提交可以在另一个版本中发布。

### 3. 提交正文如何标识先行发布的 hotfix

同一 Issue 在提交历史中保留一次编号引用。修复涉及多个提交时，完成标识写在完成修复的那个提交中。

| 提交正文中的独立行 | 含义 |
| --- | --- |
| `- 感谢 @alice #123 反馈的 Bug` | 致谢并关联 Issue |
| `- 感谢(完成) @alice #123 反馈的 Bug` | 致谢并声明截至该提交，Issue 的修复已全部完成 |
| `- 完成 #123` | 声明修复已完成，适用于没有致谢对象的情况 |

后两种格式适用于先从 hotfix 提交发布、再合入 `master` 的情况。对应 tag 正式发布后，即使还没有 `status: fixed` / `status: implemented` 标签，Worker 也可以收尾。无法确认发布基线或读完整个新增提交范围时，日志会记录原因，相关 Issue 等待核对。

---

## 自动行为与看板规则

### 事件触发总览

| 触发时机 | 处理行为 |
| --- | --- |
| 新建 Issue | AI 自动添加类型、领域、优先级与进度标签；不可用或无法判断时兜底加 `status: needs triage` |
| Issue 改标签、关闭 | 读取 GitHub 最新状态，按下方映射表同步 Roadmap 看板列 |
| Issue 重新打开 | 带 `status: released` 的替换为 `status: needs triage`，其余按当前标签同步看板 |
| 报告者评论 | 开启中的 Issue 收到原作者本人（非维护者、非 Bot）回复且带 `status: waiting for response` 时，摘除该标签；无其它进度标签时补 `status: needs triage` |
| PR 合并到 `master` | 将 `## 关联` 中写了 `完成 #N` 的开启 Issue 标为 `status: fixed` 或 `status: implemented`（不关单） |
| 正式版发布 | 核实发布证据后标 `status: released`、中英双语留言版本号并按“已完成”关闭（已提前按“已完成”关闭的只改标签和留言） |
| 每日定时巡检 | UTC `00:17`–`04:17` 分批对账补漏、提醒超时等待回复的 Issue（详见[定时巡检](#定时巡检与补漏窗口)） |

发版通知和等待回复提醒会在文末附上自动化服务署名，以及指向本文档的链接。

### AI 自动分类边界

- **发送范围**：仅向模型接口（默认 DeepSeek）发送 Issue 标题、去除 HTML 注释后的正文，以及仓库候选标签的名称与描述；不拉取图片，不发送作者信息。由 Bot 创建或已有类型标签（`bug`、`enhancement`、`feature`、`question`、`documentation`）的 Issue 直接跳过。
- **只增不删**：AI 只能从候选列表中新增最多 8 个标签，不删除或覆盖已有标签；`status:*` 与 `priority:*` 各最多添加一个，Issue 已有同类标签时不再添加；模型返回期间若已有人处理过则放弃写入。
- **禁用结论标签**：AI 不能使用 `duplicate`、`invalid`、`wontfix`、`cannot reproduce`、`not planned`、`out of scope`，以及 `status: fixed`、`status: implemented`、`status: released`。
- **催回复保护**：仅当 Issue 带 `status: waiting for response`、已有维护者（`OWNER` / `MEMBER` / `COLLABORATOR`）留言提问过、且距打标满 `WAITING_REMINDER_DAYS`（默认 14 天）仍无原作者回复时，才发送中英双语提醒。每个等待周期最多提醒一次，**绝不自动关闭 Issue**（注：`status: needs reproduction` 需人工确认复现后手动移除，不随回复自动摘除）。

### 标签与看板列映射

同时命中多条规则时，按表中从上到下的优先级取第一条：

| 优先级 | Issue 状态与标签条件 | Roadmap 目标列 | 未在看板上时 |
| --- | --- | --- | --- |
| 1 | 带 `status: released`（无论开启或关闭） | Released | 自动加入看板 |
| 2 | 已关闭：按“已完成”关闭且带 `status: fixed` / `status: implemented` | Pending release | 仅移动已有卡片 |
| 3 | 已关闭：其它关闭原因（如 Not planned / Duplicate）或未带待发布标签 | Won't Do | 仅移动已有卡片 |
| 4 | 开启：带 `status: fixed` 或 `status: implemented` | Pending release | 自动加入看板 |
| 5 | 开启：带 `status: waiting for response` 或 `status: needs reproduction` | Waiting for response | 自动加入看板 |
| 6 | 开启：带 `status: in progress` | In Progress | 自动加入看板 |
| 7 | 开启：同时带 `status: planned` 与 `documentation` | Todo(gh-pages) | 自动加入看板 |
| 8 | 开启：带 `status: planned` 或 `status: confirmed` | Todo | 自动加入看板 |
| 9 | 开启：带 `status: needs triage` | Todo | 仅移动已有卡片 |

不满足以上任何条件时（例如仅带 `status: blocked`、`status: needs review`、`status: changes requested` 或尚无进度标签），保持看板现状不移动。

---

## 故障排查与日常运维

### 紧急停用与手动重放

- **只读停用（推荐）**：在 Cloudflare Worker 设置中将变量 `DRY_RUN` 改为 `true`（代码中只有严格等于 `"false"` 才会真正执行写入，其余值一律只读并记录 `dry_run_write` 日志）。也可在 GitHub App 设置中直接取消勾选 Webhook Active。
- **手动重放**：所有任务均为幂等设计（每次先读最新状态再补齐差异），可重复执行。处理失败返回 `500` 时，在 GitHub App 的 **Advanced → Recent Deliveries** 中点击 Redeliver 即可重放。
  - 例外：新建 Issue（`ai_triage`）因等待模型响应可能超过 GitHub 的 10 秒超时限制，Webhook 会固定先返回 `202` 并在后台继续执行，实际成败需看 Worker 日志。

### 定时巡检与补漏窗口

为避开 Cloudflare Workers 单次调用的子请求额度上限（每次调用限制最多发送 45 次 GitHub API 请求），Cron `17 0-4 * * *` 每天分 5 个整点各跑一个独立任务：

| 时间（UTC） | 任务名 | 巡检内容与边界 |
| --- | --- | --- |
| `00:17` | `reconcile_merged_prs` | 补标最近 **3 天**内合并到 `master` 的 PR 关联 Issue；合并后若有人改动过进度标签则保留人工结果 |
| `01:17` | `reconcile_release` | 对仓库当前最新正式版（`latestRelease`）重新执行一次发布收尾 |
| `02:17` | `remind_waiting` | 检查带 `status: waiting for response` 的开启 Issue，补摘已回复标签或发送 14 天提醒 |
| `03:17` | `reconcile_board` | 对账全部开启 Issue，以及最近更新的 30 个已在看板上的已关闭 Issue |
| `04:17` | `reconcile_unlabeled` | 对最近 **3 天**内新建且没有任何标签的开启 Issue 补跑 AI 分类 |

> 超过 3 天的漏投递 PR 或无标签旧 Issue 不在自动回溯窗口内，需在 Recent Deliveries 手动重放或人工处理。

### 日志定位与常见结果码

Worker 输出单行 JSON 日志，`delivery` 与 GitHub Webhook 投递 ID 一致（定时任务为 `cron-<时间戳>`）。`task_finished` 输出每个 Issue 的判定结果，`task_failed` 输出脱敏错误码。

**凭证报错速查（本服务使用两套独立凭证）**：

- **仅看板任务（`sync_board` / `reconcile_board`）报 `github_unauthorized` 或 `github_forbidden`**：检查 `PROJECT_TOKEN`（个人账号下的 Projects V2 依赖带 `project` 权限的 classic PAT，常见原因为 PAT 到期或被吊销）。
- **仓库与 Issue 任务报 `app_not_installed`、`github_unauthorized` 或 `github_forbidden`**：检查 GitHub App 私钥、`GITHUB_APP_CLIENT_ID`、`OWNER_ID` / `REPO_ID` 或 App 仓库权限。
- **新 Issue 总是落入 `needs_triage`**：查看 `ai_triage_failed` 日志中的 `code`（`ai_not_configured`、`ai_timeout`、`ai_rejected` 等），检查 `DEEPSEEK_API_KEY` 与模型接口额度。

**常见跳过/未执行原因速查**：

| 日志结果码 | 含义 |
| --- | --- |
| `no_release_evidence` | Issue 时间线中既无同仓库提交引用，也无 `## 关联` 指向它的已合并 PR，发布时不自动关单 |
| `linked_pr_not_in_release` | 至少有一个关联该 Issue 的已合并 PR 尚未包含在当前发布 tag 内（常见于分批 PR 尚未全部发版） |
| `commit_not_in_release` | 无关联 PR，且时间线引用的同仓库提交均不在当前发布 tag 内 |
| `released_in_earlier_version` | 已提前关闭的候选 Issue 早在上一正式版中就已包含，跳过以避免留言错误的新版本号 |
| `evidence_incomplete` | Issue 时间线引用事件超过 100 条，未自动关单，需人工核实后处理 |
| `reopened_after_release` | 曾关闭过又被重新打开且仍带 `status: released`，不再自动关闭 |
| `status_changed_after_merge` | 定时补漏 PR 时检测到合并后有人手动改过进度标签，尊重人工修改 |
| `no_maintainer_question` | Issue 虽带 `status: waiting for response`，但尚无维护者留言提问，不催促报告者 |
| `deferred_request_budget` | 单次调用接近 45 次 GitHub 请求预算上限，剩余条目留待下次定时任务或重放继续处理 |

---

## 开发与更新部署

本目录不依赖任何第三方 npm 包（需 Node.js >= 22），也**未接入仓库根目录的 `npm run test:js` 或 GitHub Actions 自动发布**；构建产物 `dist/worker.js` 已在 `.gitignore` 中忽略，修改源码后需手动打包并更新到 Cloudflare。

### 本地命令

在 `cloudflare/worker` 目录下运行（无需执行 `npm install`）：

```sh
npm test          # 运行离线单元测试（不访问网络）
npm run dry-run   # 借用已登录的 gh CLI 读取真实线上仓库做只读演练，并校验全部标签与看板列 ID
npm run bundle    # 将 src/*.js 合并为单文件 dist/worker.js
npm run e2e       # 在官方运行时验证 dist/worker.js（需环境变量 WORKERD 指向 workerd 程序，本地 Mock 不联网）
```

### 常规代码更新上线

1. 在 `cloudflare/worker` 目录运行 `npm test` 和 `npm run bundle`（若调整了分类、PR 解析或关单规则，建议先运行 `npm run dry-run` 对照真实仓库历史核对输出）。
2. 打开 Cloudflare 控制台的目标 Worker 代码编辑器，将生成的 `dist/worker.js` 全量粘贴替换并部署。
3. 若改动涉及写操作逻辑，可先将 `DRY_RUN` 设为 `true`，观察线上日志中的 `dry_run_write` 符合预期后再改回 `false`。

### 标签或看板列变更后的 ID 同步

仓库、账号、标签和看板列均在 [`src/rules.js`](src/rules.js) 中按 GitHub ID 硬编码识别：

- **直接改名**：无论是改标签名、改看板列名还是仓库改名，**均不影响运行**，无需改代码。
- **删除后重建**：重建会产生新 ID。运行 `npm run dry-run` 查看 `== identifiers` 一节中变为 `null` / `undefined` 的条目，用新的 GraphQL Node ID（或看板单选字段 Option ID）更新 [`src/rules.js`](src/rules.js)，再重新打包部署。

---

## 首次部署参考

从零搭建、迁移 Cloudflare 账号或轮换全部凭证时按以下步骤配置：

1. 在 `cloudflare/worker` 目录运行 `npm run bundle`，生成 `dist/worker.js`。
2. 在 Cloudflare 控制台新建 Worker，用在线编辑器将代码替换为 `dist/worker.js` 并部署，记下 Worker 访问地址。
3. 新建 GitHub App（用于仓库读取与 Issue 标签/评论/关单写入）：
   - **Webhook URL**：`<Worker 地址>/webhook`
   - **Webhook Secret**：生成随机高强度字符串
   - **Repository permissions**：`Issues` 读写（Read and write）、`Pull requests` 只读、`Contents` 只读
   - **Subscribe to events**：`Issues`、`Issue comment`、`Pull request`、`Release`
   - 仅安装到 `Sywyar/PixivDownloader`，并在 App 设置页生成一份私钥（PEM 文件）。
4. 新建仅勾选 `project` scope 的 GitHub **classic PAT**（GitHub App 安装令牌无法读写个人账号名下的 Projects V2 看板，看板操作单独使用此令牌）。
5. 在 Cloudflare Worker 的 **Settings → Variables and Secrets** 中配置：

   **必填环境变量**：

   | 变量名 | 值 / 说明 |
   | --- | --- |
   | `OWNER_ID` | `83223374`（`Sywyar` 账号数字 ID） |
   | `REPO_ID` | `1089943605`（`PixivDownloader` 仓库数字 ID） |
   | `REPO_NODE_ID` | `R_kgDOQPc4NQ`（仓库 GraphQL Node ID） |
   | `DEFAULT_BRANCH` | `master` |
   | `WAITING_REMINDER_DAYS` | `14`（等待补充信息多少天后提醒报告者） |
   | `GITHUB_APP_CLIENT_ID` | GitHub App 的 Client ID |
   | `DRY_RUN` | 初次接入填 `true`；核对无误后改为 `false` |

   **必填 Secret**：

   | Secret 名 | 说明 |
   | --- | --- |
   | `GITHUB_WEBHOOK_SECRET` | 与第 3 步 GitHub App 中一致的 Webhook Secret |
   | `GITHUB_APP_PRIVATE_KEY` | 直接粘贴 GitHub 下载的 `.pem` 原文（代码内置 PKCS#1/PKCS#8 兼容，无需转换格式） |
   | `PROJECT_TOKEN` | 第 4 步创建的 `project` scope classic PAT |

   **可选配置（AI 自动分类）**：

   | 名称 | 类型 | 默认值 / 说明 |
   | --- | --- | --- |
   | `DEEPSEEK_API_KEY` | Secret | 未配置时跳过模型调用，新 Issue 统一兜底加 `status: needs triage` |
   | `AI_MODEL` | 变量 | 默认 `deepseek-flash` |
   | `AI_URL` | 变量 | 默认 `https://api.deepseek.com/chat/completions`（可替换为兼容 OpenAI Chat Completions 的接口） |

6. 在 Worker 的 **Triggers → Cron Triggers** 中添加：`17 0-4 * * *`。
7. 打开 GitHub Roadmap 看板的 **Workflows**，关闭内置的 **Item closed** 自动工作流（否则它会在 Issue 关闭时与 Worker 争抢移动卡片）。
8. 保持 `DRY_RUN` 为 `true`，在 GitHub App 的 **Recent Deliveries** 和 Cloudflare Worker 实时日志中核对演练写入无误后，再将 `DRY_RUN` 改为 `false` 正式启用。
