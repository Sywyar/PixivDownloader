# 参与贡献

中文 | [English](./CONTRIBUTING_en.md)

欢迎报告问题、改进翻译和文档、提交代码。Issue 和 PR 用中文或英文都可以。参与时请遵守[行为准则](./CODE_OF_CONDUCT.md)。

## 从哪里开始

| 你想做的事 | 去处 |
| --- | --- |
| 提问、交流用法 | [Discussions](https://github.com/Sywyar/PixivDownloader/discussions) |
| 报告错误、提出建议 | [新建 Issue](https://github.com/Sywyar/PixivDownloader/issues/new/choose) |
| 报告安全漏洞 | 按[安全政策](./SECURITY.md)私下报告 |
| 修改主程序、官方插件、油猴脚本、SDK 或翻译 | 本仓库的 `master` 分支 |
| 修改在线文档 | 本仓库的 `gh-pages` 分支 |
| 开发自己的插件 | [第三方插件 SDK](https://sywyar.github.io/PixivDownloader/#/zh-cn/plugin-development) |
| 向社区仓库投稿插件 | [社区插件仓库](https://github.com/Sywyar/PixivDownloader-community-plugins) |

## 报告问题

1. 先查[常见问题](https://sywyar.github.io/PixivDownloader/#/zh-cn/faq)和[已有的 Issue](https://github.com/Sywyar/PixivDownloader/issues?q=is%3Aissue)。
2. 写清复现步骤和预期结果，并按模板附上平台与构建信息。
3. 上传日志和截图前，去掉 Cookie、密码、令牌和私人地址。

## 修改代码

1. 改动较大，或者会改变插件契约、数据库结构时，先开 Issue 商量做法。
2. Fork 仓库，按[主仓库开发](https://sywyar.github.io/PixivDownloader/#/zh-cn/development)准备环境，从最新的 `master` 创建分支。分支名建议写成 `类型/模块/说明`，例如 `fix/gallery/empty-filter`。
3. 每个 PR 只做一件事，并补上能覆盖改动的测试。
4. 运行与改动有关的检查，命令列在 [PR 模板](./.github/pull_request_template.md)里。

## 提交信息

格式遵循 [Conventional Commits](https://www.conventionalcommits.org/zh-hans/v1.0.0/)，主题和正文用中文，不写中文时可以用英文：

```text
fix(gallery): 修复筛选条件为空时不显示作品

- 没有选择标签时返回全部作品
- 清除筛选后恢复原来的排序
```

- **类型**：`feat`、`fix`、`refactor`、`perf`、`test`、`docs`、`build`、`ci`、`chore` 或 `revert`。
- **模块**：改动所在的部分，例如 `download`、`gallery`、`plugin-runtime`、`i18n`。
- **正文**：与标题隔一个空行，每行一条，写改了什么和为什么。标题已经说清楚时可以省略。
- 只描述改动本身。

## 提交 PR

- 提交前按在线文档的[提交与 PR 规范](https://sywyar.github.io/PixivDownloader/#/zh-cn/development?id=提交与-pr-规范)检查改动。
- 目标分支选 `master`，标题与提交信息用同样的格式。
- 需要同步上游时，把分支变基到最新的 `master`，不要把 `master` 合并进来。
- 按模板填写，只勾选真正运行过并通过的检查，没有运行的写明原因。
- 在“关联”一节写 `完成 #编号` 或 `关联 #编号`，不要用 `Fixes`、`Closes` 等关键字。Issue 会在改动随正式版发布后关闭。
- 必需检查全部通过后，由维护者以合并提交的方式合入。

## 许可证

你提交的内容按本仓库的 [AGPL-3.0](./LICENSE) 和[插件链接例外](./PLUGIN-LINKING-EXCEPTION.txt)发布。引入第三方代码或素材时，请在 PR 里写明来源和许可证。
