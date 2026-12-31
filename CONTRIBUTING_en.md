# Contributing

[中文](./CONTRIBUTING.md) | English

Bug reports, translations, documentation and code are all welcome. You can write issues and pull requests in Chinese or English. Please follow the [Code of Conduct](./CODE_OF_CONDUCT_en.md) when you take part.

## Where to start

| What you want to do | Where |
| --- | --- |
| Ask a question or share how you use it | [Discussions](https://github.com/Sywyar/PixivDownloader/discussions) |
| Report a bug or suggest a feature | [New issue](https://github.com/Sywyar/PixivDownloader/issues/new/choose) |
| Report a vulnerability | Privately, see the [security policy](./SECURITY.md#english) |
| Change the main program, official plugins, userscripts, the SDK or translations | The `master` branch of this repository |
| Change the online documentation | The `gh-pages` branch of this repository |
| Develop your own plugin | [Third-party plugin SDK](https://sywyar.github.io/PixivDownloader/#/en/plugin-development) |
| Submit a plugin to the community repository | [Community plugins](https://github.com/Sywyar/PixivDownloader-community-plugins) |

## Reporting a problem

1. Check the [FAQ](https://sywyar.github.io/PixivDownloader/#/en/faq) and the [existing issues](https://github.com/Sywyar/PixivDownloader/issues?q=is%3Aissue) first.
2. Describe the steps to reproduce and what you expected, and add the platform and build information that the template asks for.
3. Remove cookies, passwords, tokens and private addresses from logs and screenshots before you upload them.

## Changing code

1. Open an issue first if the change is large, or if it alters a plugin contract or the database schema.
2. Fork the repository, set up your environment as described in [Main repository development](https://sywyar.github.io/PixivDownloader/#/en/development), and create a branch from the latest `master`. We suggest the name `type/scope/description`, for example `fix/gallery/empty-filter`.
3. Keep each pull request to one topic, and add tests that cover the change.
4. Run the checks that relate to your change. The commands are listed in the [pull request template](./.github/pull_request_template.md).

## Commit messages

Commit messages follow [Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/). The subject and body are in Chinese. If you do not write Chinese, use English in the same form:

```text
fix(gallery): show works when no filter is selected

- Return all works when no tag is selected
- Restore the previous order after the filters are cleared
```

- **Type:** `feat`, `fix`, `refactor`, `perf`, `test`, `docs`, `build`, `ci`, `chore` or `revert`.
- **Scope:** the part that changes, such as `download`, `gallery`, `plugin-runtime` or `i18n`.
- **Body:** leave one blank line after the subject, then write one point per line, saying what changed and why. Leave it out if the subject says enough.
- Describe only the change itself.

## Pull requests

- Before you submit, check your change against the [commit and PR conventions](https://sywyar.github.io/PixivDownloader/#/en/development?id=commit-and-pr-conventions) in the online documentation.
- Choose `master` as the target, and give the pull request a title in the same form as a commit message.
- To catch up with upstream, rebase your branch on the latest `master`. Do not merge `master` into it.
- Fill in the template. Tick only the checks that you ran and that passed, and say why you left out the others.
- Under “关联” (related issues), write `完成 #123` if the pull request completes the issue, or `关联 #123` if it only relates to it. Do not use keywords such as `Fixes` or `Closes`: an issue is closed once a stable release contains the change.
- When all required checks have passed, a maintainer merges the pull request with a merge commit.

## License

Your contribution is released under the [AGPL-3.0](./LICENSE) and the [plugin linking exception](./PLUGIN-LINKING-EXCEPTION.txt) of this repository. If you bring in code or assets from elsewhere, name their source and license in the pull request.
