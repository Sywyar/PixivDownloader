# 安全政策 / Security policy

[中文](#中文) | [English](#english)

## 中文

**请不要在公开的 Issue、讨论或 PR 里报告漏洞。**

1. 打开[私下报告页面](https://github.com/Sywyar/PixivDownloader/security/advisories/new)，需要登录 GitHub。
2. 写明受影响的版本、攻击者需要具备的条件、可能造成的后果和复现步骤。
3. 用演示数据代替真实的 Cookie、密码、程序密钥和令牌。

维护者利用业余时间处理报告，会告诉你是否确认为漏洞。修复发布前，请先不要公开细节。你愿意的话，安全公告里会写上你的名字。

安全修复只随最新的正式版发布，请从 [Releases](https://github.com/Sywyar/PixivDownloader/releases/latest) 更新。

### 报告范围

主程序、官方插件、油猴脚本、SDK，以及插件的签名和分发，都在这里报告。例如：

- 未登录的人、受邀访客或权限不足的程序密钥，能读取或修改本不该接触的内容
- 绕过插件包的签名或完整性检查
- 泄露 Cookie、程序密钥等凭据
- 特制的插件包、作品数据或网页内容造成任意文件写入或代码执行

社区插件的普通漏洞请联系插件作者。发现恶意插件时，仍在这里私下报告。拿不准的情况也可以先私下报告。

## English

**Please do not report vulnerabilities in public issues, discussions or pull requests.**

1. Open the [private report form](https://github.com/Sywyar/PixivDownloader/security/advisories/new). You need to be signed in to GitHub.
2. Describe the affected version, what an attacker needs first, what they could do, and how to reproduce it.
3. Use sample data instead of real cookies, passwords, program keys and tokens.

The maintainer handles reports in their spare time and will tell you whether the report is confirmed. Please keep the details private until a fix is released. If you wish, the advisory will credit you.

Security fixes are released only with the latest stable version. Update from [Releases](https://github.com/Sywyar/PixivDownloader/releases/latest).

### Scope

Report problems in the main program, the official plugins, the userscripts, the SDK, and the signing and distribution of plugins here. For example:

- Someone who is not signed in, an invited guest, or a program key without the permission can read or change something it should not reach
- The signature or integrity check of a plugin package can be bypassed
- Credentials such as cookies or program keys are exposed
- A crafted plugin package, work data or web content leads to arbitrary file writes or code execution

Contact the author about ordinary flaws in a community plugin. Report a malicious plugin here, privately. If you are unsure, report it privately first.
