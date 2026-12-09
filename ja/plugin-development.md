# サードパーティープラグイン SDK

サードパーティープラグインは SDK 開発パッケージの独立したプロジェクトテンプレートから作成できます。必要なのは JDK 25、Node.js、同梱のビルドツールと実行マニフェストだけで、主リポジトリのクローンは不要です。

SDK 2.x は JDK 25、Spring Framework 7、Servlet 6.1、Jackson 3 を基盤とし、Spring Boot 4 ホストに対応します。SDK 1.x プラグインはインストール時および起動時の検査で拒否されます。

- **SDK 1.x から 2.x への主な移行項目**（`plugin.requires` の変更だけでは読み込めないため、新しい契約に合わせて再コンパイルが必要）：
  - **子コンテキストと記述子**：`PixivPluginProvider` は `featurePlugin()` のみを維持し、Spring 子コンテキストの `@Bean` 設定クラスは `plugin.properties` の `pixiv.configuration-classes` で宣言します。
  - **データベースと UI 契約**：`PluginDataSource` を方言非依存の `PluginDatabase` に、SQL 制約文字列を `TableSpec.check` の中立式に、`DesktopUiHost.resolveDatabasePath` をデータベース接続先の契約に置き換えます。リソース bundle には `LocaleBundlePolicy` を明示してください。
  - **認証情報とスケジュールタスク表示**：取得用認証情報ヘッダーは `X-Acquisition-Credential` に統一され、スケジュールタスクの認証情報登録・解除は汎用の `POST` / `DELETE /api/schedule/tasks/{id}/credential` を使用します（有効化トークンと認可要件を満たす必要あり）。`ScheduleTaskView` から `type`、`lastStatus`、`lastMessage`、`runStartedTime`、`pendingRetryArmed` が削除され、`sourceType`、`runState`、`lastOutcome`、`suspendReason`/`suspendCode`、`outcomeCode`/`outcomeMessage`、`lastRunTime` に置き換わりました。
  - **Jackson 3 と Spring 7**：Jackson のデータバインドクラスは `tools.jackson.*` に移動しました（アノテーションは `com.fasterxml.jackson.annotation` を維持）。Spring の `HttpHeaders` を `Map` として扱う場合は `asMultiValueMap()` を呼び出します。

| 開発内容 | 対応する章 |
| --- | --- |
| 最初のプラグインを作成してローカルでデバッグ | [テンプレートから始める](#テンプレートから始める) · [ローカル開発](#ローカル開発) |
| ダウンロードする作品の種類や独立ギャラリーを追加 | [新しいダウンロード種類を追加する手順](#新しいダウンロード種類を追加する手順) · [プラグイン専用ギャラリーの追加](#プラグイン専用ギャラリーの追加) |
| 設定、暗号化した認証情報、ファイル、専用データベースの管理 | [設定、認証情報、ファイル](#設定、認証情報、ファイル) · [GUI に依存しない認証情報と汎用操作検証](#gui-に依存しない認証情報と汎用操作検証) |
| プラグイン間のサービス契約やページエディターのコンポーネントを宣言 | [独立したサービス契約と組み合わせ](#独立したサービス契約と組み合わせ) · [マルチモーダルモデルを呼び出す](#マルチモーダルモデルを呼び出す) · [通常のスロットとページコンポーネント](#通常のスロットとページコンポーネント) |
| SDK 更新、コミュニティマーケットへの投稿、自前リポジトリでの配布 | [外部プロジェクトの保守と SDK 更新](#外部プロジェクトの保守と-sdk-更新) · [マーケット用資料の投稿](#マーケット用資料の投稿) · [署名と公開](#署名と公開) |

以下の `SDK_VERSION`、パッケージ名、プラグイン ID、パス、SHA-256、署名はプレースホルダーです。実際の値に置き換えてください。コード片は対応するテンプレートの中に配置し、import と業務処理を補う必要があります。利用可能な API は、選択した [SDK Release](https://github.com/Sywyar/PixivDownloader-Plugin-SDK/releases) と[バージョン別 Javadoc](https://sywyar.github.io/PixivDownloader-Plugin-SDK/)を基準にしてください。

参照ソース：[プラグインテンプレート](https://github.com/Sywyar/PixivDownloader/tree/master/plugin-templates) · [SDK Info](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-sdk-info) · [Plugin API](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-plugin-api) · [Core API](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-core-api) · [署名ツール](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-plugin-signature) · [Douyin の完全なプラグイン例](https://github.com/Sywyar/PixivDownloader-Plugin-Douyin)。Douyin はダウンロード、設定、プロキシ、キュー、スケジュールタスク、専用データベース、独立ギャラリーを示しますが、公式の配布対象には含まれません。新規プロジェクトは `plugin-templates` から始めてください。

## プラグインのライセンスと公開先

PixivDownloader と公式プラグインは [AGPL-3.0](https://github.com/Sywyar/PixivDownloader/blob/master/LICENSE) を採用し、[プラグインリンク例外](https://github.com/Sywyar/PixivDownloader/blob/master/PLUGIN-LINKING-EXCEPTION.txt)を同梱するバージョンには追加の許諾があります。公開 SDK / API だけを使い、例外条件を満たす独立したサードパーティープラグインは、MIT などのライセンスを選べます。プロジェクトテンプレートをコピー・変更する場合は、上流の著作権表示と例外の本文を保持する必要があります。ホスト、SDK、公式プラグインには引き続き AGPL-3.0 が適用されます。

[公式コミュニティプラグインリポジトリ](https://github.com/Sywyar/PixivDownloader-community-plugins)はオープンソースのプラグインだけを受け付けます。完全な GitHub ソース、オープンソースライセンス、再現可能なビルドを公開し、手動審査を通過する必要があります。

## 作品ストレージエンジン

完全信頼のプラグインは子コンテキストに `WorkStorageProvider` を 1 個登録できます。`memory://example-store/library` はスキーム、提供元のプラグイン ID、そのプラグイン内の保存先を指定します。オブジェクトキーの解釈はエンジンが担当します。配布パッケージは従来の `file:/` に `storage-filesystem` を割り当て、データベースの登録済みパスを使用します。

機能プラグインのエントリクラスに `@WorkStorageProvider.Protocol("memory")` を付けると、バックエンド停止中も設定画面に表示されます。プロトコル名はエンジンの `scheme()` と一致させてください。フィールドとセクションを `GuiConfigGroups.WORK_STORAGE` に配置してください。「設定 → ストレージ」でそのプラグインを選ぶと、設定項目が表示されます。

移行には `stat`、`read`、`publish` を使用します。移行先は新規作成限定の書き込みに対応し、`commit` 時に新しいオブジェクトを検証できるようにするか、今回の読み戻しで確認した SHA-256 を提供してください。`removeVerified(ref, sha256)` は指定した移行元をダイジェストで確認して削除します。既に存在しなければ成功とし、内容が変わっていれば削除を拒否します。実際の削除は、ホストが呼び出した `removeVerified` の処理中に完了してください。`publish` が削除を後回しにする場合は、`removeVerified` を実装します。削除を完了できなければ、定められた理由を示す `IOException` をスローしてください。ホストは移行先を再検証してから再試行します。デスクトッププラグインでは `DesktopUiHost.workStorageMigration()` でプレビュー、開始、状態取得、キャンセルができます。

参照を切り替える前に、ホストは `isMigrationSourceCurrent(ref, expected, sha256)` を呼び出します。既定の実装は `stat` が返したバージョンとサイズを比較します。所有者や内容のダイジェストを記録するエンジンは、このメソッドで現在のオブジェクトとコピー済みの内容が記録に合うかも確認してください。`false` を返すと、その作品の移行を中止し、移行元への参照を保持します。

ダウンロード中は、ストレージプロバイダーが `WorkUploadProgress.CURRENT` を使ってアップロード量を報告できます。トラッカーがバインドされている場合、バッチごとに一度 `schedule(bytes)` で予定量を登録し、ストレージが受信を確認した分だけ `acknowledge(bytes)` を呼びます。再試行時の二重計上を避け、ローカル書き込みとバケット内コピーは集計から除きます。`beginPublication(observer)` で集計値を受け取り、現在のアップロード工程と計測値をダウンロードの進捗受信先に渡します。全バイト転送後に最終パスへの公開が続きます。

ダウンロードの各処理は、`DownloadStepProgress.CURRENT` がバインドされている場合に進捗を通知できます。プラグインの i18n 名前空間、表示名のキー、単位、処理済みの量、総量を渡します。単位には `COUNT`、`BYTES`、`MILLISECONDS` を使用します。総量が不明な場合は `0` を指定してください。内側の処理が終了したら受信先に `null` を渡すと、外側の処理の表示に戻ります。ワークベンチと一括ダウンロード用ユーザースクリプトはステータス応答の `stepProgress` から翻訳済みの表示名と数値を読み取ります。`overallPercent` は作品全体の進捗率です。独自のワーカースレッドを使う場合は、起動前に受信先を取得し、スレッドが終了する前にステップを解放してください。

`DownloadProgressBudget.CURRENT` がバインドされていれば、`child(weight, totalWeight)` で今回実行する各処理に進捗の比重を割り当てます。末端の処理では `measuring` 内で実測値を報告し、完了時に `finish()` を呼びます。並列処理には個別の比重を割り当て、再試行では同じものを使います。オブジェクトストレージの提供元はアップロードトラッカーの `verifyAfterUpload()` を確認し、読み戻したデータがローカルの SHA-256 と一致したときに `verified(ref, sha256)` を呼びます。

作品タイプが独自のステータス API を持つ場合、`packetWorkProgress(workId, runIdentity, signal)` からその実行の `stepProgress` と `overallPercent` を返します。ステップには `label`、`detail`、`unit`、`completed`、`total`、`failed` を含めます。

Swing と Compose は、操作できる項目がない設定グループと、それによって空になった上位メニューを非表示にします。編集できる項目、有効なボタンやリンク、警告またはエラーがあれば表示を続けます。単一選択の項目で唯一の値がすでに選択されている場合は、グループごと非表示にできます。保存値が無効な場合や候補の確定が必要な場合は選択できます。セクションの警告とエラーには `GuiConfigSectionNoticeStyle.WARNING` または `ERROR` を指定してください。

作品へのアクセス権を確認してから `WorkStorageAccess` を使います。`stat` は長さとバージョンを返します。`open` が返すストリームは呼び出し元が閉じます。ローカルファイルを必要とするデコーダーには `withFile` を使い、コールバック内で処理を完了してください。`read` はバージョンを確認し、要求位置に移動したストリームを `fromStream` に、またはローカルファイルを `fromFile` に渡します。エンジンが開いたストリームは戻る前に閉じます。

ダウンロードを一時保存するときは `DownloadPathGuard.claimDirectoryIf` を使用し、同じトランザクションでレイアウトと作品ディレクトリの使用権を記録します。ホストはローカルファイルシステムに書き込む際に親ディレクトリを作成します。オブジェクトストレージではディレクトリは論理パスとして扱われます。一部取得した作品を再開するときは `PartialArtwork.verifiedFiles` に `WorkStorageAccess` を渡し、登録済みの保存先でページを検証してください。

`publish` はステージング済みファイル、削除対象、新規作成限定や既存ファイルの SHA-256 の条件を受け取ります。一括検証後、記録用トランザクション内で呼び出しスレッドから `commit.commit()` を 1 回実行します。記録の保存に失敗した場合は公開前の状態を復旧できるようにします。ファイルシステムエンジンはホストのファイル操作ジャーナルを使用します。

`writeLocation` は設定された保存先を永続的な場所に解決します。ホストはその場所とオブジェクトキーを記録します。プロバイダーは `WorkStorageRead.fromStream` で要求範囲のバイトを渡せます。ファイルを必要とするデコーダーには、コールバック中に使える一時ファイルがホストから渡されます。

`requiresStorageRead()` が `true` の場合、`read` はその呼び出し中に保存先から指定バージョンを直接読み取ってください。空のオブジェクトも対象で、読み取りキャッシュは使用しません。読み取れない場合は `IOException` をスローすると、ホストは移行元のコピーとクリーンアップ記録を保持します。外部の読み取り専用作品を一括アーカイブに含める場合は、選択済みのローカルファイルを `ArchiveExportEntry.externalFile(...)` に渡してください。

`WorkStorageChanges.paths()` は書き込みキーごとに、ファイル名を含む展開済みの作品パスを返します。相対ディレクトリはそのまま維持し、Windows のドライブ文字は先頭のディレクトリになります。パスで作品を管理するプロバイダーはこの値を使えます。

ストレージを利用できない場合は、`ACCESS_DENIED` や `NETWORK` などの理由を指定して `WorkStorageUnavailableException` を送出します。ホストにはその理由が伝わり、ギャラリーの読み取りには HTTP 503 が返ります。ダウンロード中は `DownloadAttempt.CURRENT_ID` で同じ実行のログを追跡できます。新しいワーカースレッドでは `attempt.diagnosticScope()` をバインドしてください。

## 信頼と SDK アーキテクチャの境界

- **実行モードと信頼の境界**：`declarative-process` は独立した worker JVM でリソースとプロトコルを分離し、`host-process-full-trust` はホスト JVM で実行します。両方とも現在の OS アカウントを共有し、OS レベルのセキュリティサンドボックスではありません。Ed25519 署名は公開者の識別とバイト列の完全性だけを証明するため、インストール前に作者とソースを信頼できるか判断してください（[プラグイン管理](/ja/plugin-management)を参照）。
- **コンパイル依存の方向**：サードパーティープラグインは単一の `pixivdownload-sdk`（`provided`）依存を宣言します。そこから `pixivdownload-sdk-info`、`pixivdownload-plugin-api`、`pixivdownload-core-api`、ホストが提供する PF4J、Spring、Servlet、Jackson のコンパイル依存が伝播します。3 つの API モジュールと BOM は個別にも使用できます。**`pixivdownload-app`、ホスト内部の実装クラス、公式プラグインの非公開クラス、ホストの `DataSource`、非公開フロントエンドグローバル変数への依存は禁止です。**
- **機能の公開と不在時の対応**：プラグインは `PixivFeaturePlugin` で機能を提供し、`plugin.properties` / `pixiv.configuration-classes` で独立した Spring 子コンテキストの設定クラスを宣言します。無効化、アンインストール、世代交代時には、ホストが publication 単位でルート、静的リソース、i18n、ナビゲーション、ダウンロード種類、キュー、スケジュール機能を撤回します。呼び出し側は機能の不在を処理し、NullPointerException や処理途中のタスクを残してはいけません。
- **デスクトップ UI の境界**：ホストはツールキット非依存の純データ契約（`GuiConfigContribution` など）で設定、ガイド、状態を集約し、`gui-compose`（デフォルト）と `gui-swing`（代替）がそれぞれ画面を描画します。機能プラグインは Swing / Compose のコンポーネントを返しません。

### `PixivFeaturePlugin` の主な提供入口

| メソッド | 提供する内容 |
| --- | --- |
| `id`、`displayName`、`description`、`displayNamespace`、`iconKey`、`colorToken`、`kind` | プラグイン識別情報、i18n 表示キー、制御されたアイコン・色・分類 token |
| `start`、`stop` | プラグイン所有のローカルリソースのライフサイクル。`stop` は冪等であること |
| `privateSchema`、`privateStorageMigrations` | 現在の owner が管理する正式な専用テーブル構造と、順序付きのデータ移行宣言 |
| `schema`、`sharedMainStorage` | ホストの主データベースと協調する管理対象テーブル、公開ストレージ領域の利用申請。他の owner のテーブルにはアクセス不可 |
| `routes`、`staticResources`、`i18n` | Web ルートのアクセスポリシー、classpath の静的リソースマッピング、フロントエンド i18n namespace |
| `navigation`、`startupRoutes`、`landings`、`pageSections`、`uiSlots`、`drilldowns` | ナビゲーション項目、起動時の遷移先、ページ区画、Web UI スロット、詳細へのリンク |
| `guiConfigContributions`、`guiOnboardingSteps`、`guiThemes` | デスクトップ設定の項目・グループ・操作・プリセット、ガイド手順、起動時のテーマ |
| `userscripts`、`scheduledSourceDescriptors`、`downloadTypes` | ユーザースクリプトのリソース、スケジュールタスクの取得元記述子、ダウンロードワークベンチの作品種類記述子 |

## テンプレートから始める

| テンプレート | 用途 | 含まれるもの |
| --- | --- | --- |
| `minimal-feature-plugin` | 宣言型ページ、ナビゲーション、i18n | `declarative-process` worker、PF4J 入口、route/static/i18n、thin JAR テスト。Spring 子コンテキストは持たない |
| `download-type-plugin` | ダウンロード可能な作品種類とギャラリーの追加 | `host-process-full-trust`、ダウンロード種類記述子、5 種類の取得モード、キュー、スケジュール取得元、Vue スロット、独立ギャラリー、フロントエンド・バックエンドテスト |
| `typed-service-plugin` | プラグイン間の型付きサービスとリモート呼び出し | 独立した `api` / `contract` / `provider` / `consumer` のマルチモジュールプロジェクト、Schema・クライアント生成 |

リポジトリ外へコピーしたテンプレートは、主リポジトリの parent を継承しない独立した Maven プロジェクトです。`mvn clean verify` で検証できます。主リポジトリ内では `mvn -f plugin-templates/pom.xml clean verify` を使えます。

Maven の依存宣言は次のとおりです。Java Controller で引数名を明示しない `@PathVariable` / `@RequestParam` を使う場合は、`<maven.compiler.parameters>true</maven.compiler.parameters>` または `-parameters` が必要です。

```xml
<dependency>
    <groupId>io.github.sywyar.pixivdownloader</groupId>
    <artifactId>pixivdownload-sdk</artifactId>
    <version>SDK_VERSION</version>
    <scope>provided</scope>
</dependency>
```

Gradle は `compileOnly("io.github.sywyar.pixivdownloader:pixivdownload-sdk:SDK_VERSION")`、sbt は `"io.github.sywyar.pixivdownloader" % "pixivdownload-sdk" % "SDK_VERSION" % Provided` を使います。コピー後は Maven `artifactId`、全体で一意のプラグイン ID、Java パッケージ名とクラス名の接頭辞、バージョン、ルート接頭辞、静的リソースディレクトリ、専用テーブル名、i18n namespace を一貫して置き換えてください。

## パッケージ記述子と子コンテキストの構成

JAR のルートには `plugin.properties` が必要です。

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

- `plugin.id` は `PixivFeaturePlugin.id()` と完全一致させます。`plugin.requires` は必要な SDK バージョンを示し、安定版は `requiredMajor == hostMajor && requiredMinor <= hostMinor`、プレリリースは `alpha.N` / `beta.N` / `rc.N` の形式で完全一致を要求します。
- `pixiv.execution-mode` は必須で、`declarative-process` または `host-process-full-trust` を指定します。`pixiv.lifecycle-policy` は `hot-reload`（デフォルト）、`backend-restart`、`process-restart` から選択できます。`pixiv.risk-signals` にはリスクを示す token を宣言できます。
- `pixiv.desktop-only` の既定値は `false` です。デスクトップ専用のプラグインには `true` を指定できます。ヘッドレス起動時は、バックエンドのプラグインが直接または間接的に必須の依存先としている場合だけ読み込みます。読み込みを省略したパッケージも、プラグイン管理画面にはインストール済みと表示されます。
- `plugin.dependencies` には依存先の外部 PF4J パッケージを指定します。`core` などホストの組み込みコンポーネントを必須依存に指定すると、インストール先への書き込み前に拒否されます。必要なホスト SDK のバージョンは `plugin.requires` で宣言してください。
- デスクトップ UI プロバイダーは、`DesktopUiHost.stopBackend(afterStop, onFailure)` でバックエンドの停止を要求できます。データへの排他アクセスが必要なツールは `afterStop` で起動してください。要求が受理された場合は、結果に応じていずれか一方のコールバックだけが呼ばれます。戻り値が `false` の場合は要求が直ちに拒否され、コールバックは呼ばれません。
- デスクトップのダウンロードルートも変更する場合は、ディレクトリ移行を送信する前に `DesktopUiHost.validateDownloadTemplateRoot(root)` を呼び出します。検証と移行に成功したら `saveDownloadTemplateRoot(root)` で既存のテンプレートの接尾部を保持します。
- 外部プラグインの入口は `PixivPluginProvider` を実装し、唯一の `PixivFeaturePlugin` を返します。Spring 子コンテキストの明示的な `@Bean` 設定クラスは記述子の `pixiv.configuration-classes` で宣言します。ホストのパッケージ走査に依存してはいけません。

```java
public final class ExampleDownloadPf4jPlugin
        extends org.pf4j.Plugin implements PixivPluginProvider {
    @Override
    public PixivFeaturePlugin featurePlugin() {
        return new ExampleDownloadPlugin();
    }
}
```

### Web ルート、静的リソース、i18n、通知テンプレート、アンケートスロット

SDK 2.x では、既存バイナリ用に旧ルート宣言を保持しています。ホストは `AccessPolicy.VISITOR` を `ADMIN` として、`VISITOR_AND_INVITED_GUEST` を `INVITED_GUEST` として扱います。ページからのリクエストで識別するのは管理者または招待ゲストです。既存のプラグインは引き続き `Audience.VISITOR` を参照できます。`ApplicationModeProvider.getMode()` は常に `"solo"` を返します。廃止予定の訪問者クォータとマルチユーザー設定サービスは制限や設定変更を適用しません。

すべての Controller パス、静的リソース、HTML ページは、同じプラグインの `routes()` で `AccessPolicy` を宣言する必要があります。`publicRoute`、`invitedGuest`、`admin`、`local`、`gui` に対応し、未宣言の `path + method` は 404 を返します。

```java
@Override
public List<WebRouteContribution> routes() {
    return List.of(
            WebRouteContribution.admin("/example-download-gallery.html"),
            WebRouteContribution.admin("/example-download-gallery/**"),
            WebRouteContribution.admin("/api/example-download/gallery"));
}
```

- **業務通知テンプレート**：シナリオの owner が子コンテキストに `NotificationTemplateContributor` Bean を登録し、純値の `NotificationTemplateContribution(scenarioId, medium, locale, titleTemplate, bodyTemplate)` を返します。タイトルは最大 16 KiB、本文は 1 MiB、1 プラグインは最大 256 件 / 8 MiB です。信頼できない値を挿入する前に HTML エスケープが必要です。
- **PostHog アンケートとサイト内メッセージ**：Web プラグインは `plugin.dependencies=posthog?@1.0` を宣言し、`/pixiv-posthog/pixiv-posthog.js` を読み込んで `window.PixivPostHog.createSurveyClient` と `captureSurveyWithAck` を呼べます。管理者のサイト内メッセージに常設する場合は、`new SurveyInboxMessage(...).toUiSlotContribution()` で `notification.inbox` スロットを提供します。

## 新しいダウンロード種類を追加する手順

ダウンロード種類の関連機能は同じプラグインがまとめて提供します。

1. **`DownloadTypeDescriptor` を宣言**：`PixivFeaturePlugin.downloadTypes()` で descriptor を返します。`contractVersion = DownloadTypeDescriptor.PACKET_CONTRACT_VERSION`、全体で一意の `type`、i18n キー、アイコン・色 token、同一オリジンの動作モジュール `moduleUrl`、対応する取得モード `single-import` / `user` / `series` / `search` / `quick`、`cancelSupported`、絞り込み・設定の許可リストを指定します。JavaScript が返す descriptor にも `contractVersion: 2` を指定します。ホストはバージョン 1 の型宣言を拒否します。JavaScript モジュールがバージョンを省略した場合やバージョン 1 を指定した場合、ワークベンチはその型を有効にしません。
2. `moduleUrl` で `PixivBatch.queueTypes.registerModule(initializer)` を呼び出します。初期化関数は `{descriptor}` を返します。この記述子の `packetSource` に取得元の識別子を指定し、同期関数 `packetDefinition(items)` から選択した作品の定義を JSON オブジェクトとして返します。宣言した `import`、`acquisition.*`、`filters`、`settings` も実装します。非同期プレビューは有効化時のキャンセルシグナルを受け取り、`onCleanup()` でリスナーを解除します。
   作品カードはワークベンチが描画します。`acquisition.*` の `render`、`cardId`、`gridCardId`、`innerCardHtml` は省略できます。これらのフックを必須とする旧バージョンにも対応する場合は、実装を残してください。
3. **バックエンドで信頼できる利用者識別を解決**：Controller に親コンテキストの `RequestOwnerIdentityResolver` を注入して、現在のリクエストの利用者を解決します。本文やパラメーターで自己申告された owner UUID を信頼してはいけません。ファイルが耐久的に保存され、記録がコミットされてから完了とします。
4. **`QueueOperations` と実際の処理完了待ち（Quiesce / Drain）を実装**：`workKey` は不透明な文字列で、ホストが `POST /api/download/queue/{queueType}/cancel` の JSON 本文に入れて渡します。非同期・バックグラウンドタスクを持つキューは、`prepareQuiesce` をオーバーライドして新規受付を停止し、正の世代番号を持つ実際の `QueueDrain` を返す必要があります。処理中のタスクがゼロになってから drain を完了します。
5. `scheduledSourceDescriptors()` で取得元を宣言し、子コンテキストに `ScheduledSourceExecutor` と `ScheduledWorkExecutor` を登録します。取得元は型付きの作品キーを出力し、作品実行器はファイルとデータベースへの書き込みが確定してから結果を返します。ページ内の処理を待つには `context.workSink().drain()` を呼び、`context.isPending(key)` で再試行待ちを調べます。任意の UI スロットは `WebUiSlotContribution` で宣言し、ホストの `PixivVue.mountUiSlot` でマウントします。
   `finishRun(context)` の `completedPacketWorks()` で、この実行器がパケット内で処理した作品の結果を読み取れます。過去の実行でダウンロードした作品と、結果属性付きで別のパケットから再利用した作品が含まれます。後続処理の結果コードは `reportPacketWorkResult(key, resultCode)` で保存します。ダウンロード済み・スキップ済みの件数は変わりません。定期スケジュールでは `completedPacketWorks()` は空のマップを返します。
   利用者の対応が必要なローカル出力の競合では、作品実行器からカテゴリが `OUTPUT_CONFLICT` の `ScheduledExecutionException` を具体的な理由コードとともに送出できます。ホストはその作品を失敗として記録し、ほかの作品を処理します。手動ダウンロードパケットでは、競合を解消した後に再試行できます。定期スケジュールでは保留レコードを保持し、取得元の再処理ポリシーに従って後続の実行で再試行します。競合は再試行回数を消費しません。`reportPacketWorkResult` に無効なコードを渡すと、`schedule.work.invalid-result` の `ScheduledExecutionException` が送出されます。
6. **統一送信入口 `POST /api/download/tasks` への接続（`DownloadSubmissionHandler`）**：プラグインの子コンテキストに `DownloadSubmissionHandler` Bean を登録します：
   - `workType()` で作品種別 ID を返し、OpenAPI に入力スキーマを出力する場合は `inputSchemaResource()` でプラグイン内 JSON Schema の絶対クラスパスを返します。
   - `submit` でオプションを検証し、正常復帰前にホストから渡された `DownloadAttempt` を `DownloadLifecycle.track` で登録します。
   - **エラーと理由コードの伝播**：ホストは SDK のデフォルトメソッド `submitAndReportFailure` を介してプラグインプロキシ越しに失敗理由を受け取ります（既存の実装は引き続き `submit` のみを実装可能）。上流のメタデータ照会で明確に 404 が返った場合は `new DownloadTaskException(DownloadTaskException.Code.WORK_NOT_FOUND)` をスローすると初回送信で `404 WORK_NOT_FOUND` が返ります（個別ページや添付ファイルのみが欠けている場合はそのリソースの失敗として扱う）。送信オプションが不正な場合は JSON Pointer と安定した理由コードを持つ `InputFieldException`（例：`/options/pages` と `out_of_range`。診断に入力原値や認証情報を含めないこと）をスローします。
   - **進捗の報告**：現在の工程の総数が既知かつ正の値である場合、その試行で登録したキューハンドルを使って `DownloadLifecycle.reportProgress(attempt, task, progress)` を呼び出します（`DownloadTaskProgress` の単位は `PAGES`、`IMAGES`、`BYTES` のいずれかで完了数と総数を同一単位にし、最終結果は終端イベントで確定します）。

`plugin-templates/download-type-plugin` は Pixiv 以外の取得元の実装例です。2 作品を選択すると、フロントエンドは以下の定義を返します。取得元は `example-download.ids`、作品型は `example-download` として登録します。他のプラグインは独自のスキーマを使用できます。

```json
{"ids":["42","43"]}
```

ワークベンチは定義のスナップショットと取得元の現在の `activationToken` を送信します。一度に選択する作品型には同じ `packetSource` が必要です。ワークベンチは最初に選択した型の `packetDefinition` に一覧全体を渡します。この関数で選択されたすべての型を処理してください。サーバーが定義を検証し、作品の検出と実行を担当するため、ページを閉じても処理は続きます。認証情報は専用の経路で渡します。

ダウンロード後の進捗を表示するには、`ScheduledWorkResult.liveStatusAvailable` を設定し、実際に受け付けた処理の ID を結果属性に保存します。任意の `packetResultProgress(row, signal)` は該当する処理を照会し、`{liveStatus, done}` を返します。該当する記録がなければ `null` を返します。`done`、ページの終了、Packet の切り替えでポーリングは止まります。状態は表示時に翻訳し、キャンセル通知でリクエストを終了してください。

明示的に選んだ作品をまとめるには、取得元の定義スキーマのルートに `x-packet-items` を指定します。`array` は作品配列への JSON Pointer、`id` と `type` は各要素を基準とする JSON Pointer です。型が固定なら `type` の代わりに `workType` を使います。指定しない場合は取得元の定義全体を保持します。

`"x-packet-items": {"array":"/items","id":"/id","type":"/type"}`

## プラグイン専用ギャラリーの追加

ダウンロード種類のプラグインは、自分のギャラリーの HTML、CSS/JS、ルート、i18n、Controller をすべて所有します。`/pixiv-gallery.html` と `/api/gallery/**` は公式 Pixiv ギャラリープラグイン専用で、汎用のギャラリー集約 API はありません。

上部の種類切り替えバーに接続するには、自分のギャラリー HTML の上部に次を配置します。

```html
<nav data-nav-slot="gallery.type-switch"></nav>
```

さらに `navigation()` で `NavigationPlacements.GALLERY_TYPE_SWITCH` のナビゲーション項目を提供します。サイドバーの入口には `gallery.sidebar`、`gallery.sidebar.tools`、`novel.sidebar`、`novel.sidebar.tools` を使います。

```java
new NavigationContribution(
        "example-gallery-type-switch",
        Set.of(NavigationPlacements.GALLERY_TYPE_SWITCH),
        "example-download", "nav.gallery",
        "/example-download-gallery.html", "images",
        AccessPolicy.ADMIN, 50)
```

## 設定、認証情報、ファイル

| データの種類 | ディスク上のパス | プラグインからのアクセス方法 |
| --- | --- | --- |
| ホスト設定とプラグインの有効・無効 | `config/config.yaml` | Core API の安定したポート（`DownloadSettings`、`OutboundProxySettings` など）から読み取り専用で取得 |
| プラグインの業務設定 | `config/plugins/{pluginId}.properties` | 子コンテキストの `Environment`（`Binder.get(environment).bind(...)` を推奨）と `GuiConfigContribution` |
| プラグインの機密認証情報 | `config/credentials/{pluginId}.properties` | ホストが暗号化して保存し、この owner が宣言した機密キーだけを子コンテキストの `Environment` または `PluginCredentials` に注入 |
| プラグインの状態と永続データ | `state/{pluginId}/`、`data/{pluginId}/` | `RuntimePathProvider` を注入し、`stateDirectory()`、`dataDirectory()` を呼ぶ |
| ダウンロード作品のファイル | `{rootFolder}/{pluginId}/` またはプラグイン指定のディレクトリ | `DownloadSettings.getRootFolder()` から導出。`state/` や `data/` には書き込まない |

- **データベースアクセス**：新しいプラグインは `PluginDatabase` を注入し、`privateSchema()` と `privateStorageMigrations()` で構造を宣言して、`read(work)` / `transaction(work)` で方言非依存の操作を行います。SQLite と PostgreSQL に対応します。主データベースと協調する場合は `PluginMainDatabase` を注入し、この owner の管理対象テーブルや申請済みの `sharedMainStorage()` にアクセスします。
- **データベースプロバイダーでの書き込みトランザクションの開始**。同時に書き込める接続が一つのデータベースでは、同じ物理データベースを指す各ターゲットの `DatabaseConnectionTarget.writeStartLock()` から共通の公平なロックを返せます。ホストは接続を借りる前に順番を待ち、書き込みトランザクションが始まるとこのロックを解放します。`prepareTransaction(connection, readOnly, lockWaitMillis)` では、指定された時間内で書き込みロックを待ち、接続をプールに返す前に設定を元に戻してください。ロック競合でトランザクションを開始できなかった場合に限り、SQLState が `55P03` の `SQLTimeoutException` を送出します。ホストは接続を借り直して開始を再試行できます。待機期限を過ぎると呼び出し側に `DATABASE_BUSY` が返ります。業務コールバックの実行は最大1回です。既存のプロバイダーでは引数が二つのメソッドを引き続き利用できます。この競合で作品のダウンロードが失敗すると、ダウンロードオブザーバーには `DownloadEvent.FailureReason.DATABASE_BUSY` が通知されます。
- **外向き HTTP / WebSocket**：`OutboundHttpClientFactory` / `OutboundWebSocketClientFactory` を注入し、プラグインの Bean が所有して破棄時に `close()` するクライアントを作成します。`exchangeStream` が返す応答ストリームはすべての分岐で閉じる必要があります。独自の `HttpClient`、`ProxySelector` の作成や、ホストの HTTP 設定クラスへの依存は禁止です。
- **Pixiv へのアクセス**：`www.pixiv.net` の JSON を読むときは core-api の `PixivAjaxClient` を、`*.pximg.net` の画像やうごイラのアーカイブを読むときは `PixivMediaClient` を注入します。`OutboundHttpClientFactory` で Pixiv へ直接リクエストしないでください。ホストがブラウザーのリクエストヘッダーを付け、プロキシ設定と応答サイズの上限を適用し、リダイレクトには従いません。保存済みの認証情報を使うリクエストでは、ホストの認証情報リトライ規則に従って候補の認証情報に切り替えます。`PixivAjaxClient` が受け付けるのは `/ajax/**`、`/rpc/**`、およびクエリに `format=json` を含むルート直下の `*.php` ページで、失敗時は `PixivAjaxException` を投げます。`PixivMediaClient.open(source, referer, maximumBytes)` は渡した Pixiv のページだけを `Referer` として送り、Cookie は送りません。返された `PixivMediaStream` はすべての分岐で閉じ、バイト上限の超過と通常の転送失敗は `exceededLimit()` で区別します。汎用クライアントから Pixiv へのリクエストをホストが遮断することはありませんが、ログイン Cookie を付けたままブラウザーのヘッダーがないリクエストは、Pixiv の前段の保護機能にそのまま拒否されることがあります（HTTP 403）。
- **ストリーミング応答の中断**：応答の送信開始後に、上流の内容が途切れる、バイト上限を超える、または変換に失敗した場合は、まず既定のログレベルで原因と必要な業務上のコンテキストを記録し、その後 core-api の `ResponseStreamAbortedException` を投げます。ホストは接続を終了するだけで、エラー本文は書き込まず、サーバーの入出力エラーとして重ねて記録することもありません。クライアントの切断は従来どおりホストが処理します。

ホットリロード時に接続先と認証情報などをまとめて更新するには、ホストプロセス内の `@ConfigurationProperties` Bean に `AtomicConfigurationProperties<T>` を実装します。Bean の作成時に、子コンテキストの `Binder` で初期値をバインドします。`snapshotType()` は record などの不変型を返し、`publish(T)` はスナップショット全体を一度に置き換えます。リクエストごとにスナップショットを一度読み取り、その値から各フィールドを取得します。

デスクトップ設定を保存するとき、`requiredWhen` は保存後に有効になる値を評価します。同じプラグインの認証情報も条件に含められます。パスワード欄が空か空白文字のみの場合は、引き続き有効な保存済みの認証情報を使用します。`DesktopUiHost` でアプリケーション設定とプラグインの認証情報を一緒に扱う場合は、先に `applicationConfig()` の書き込みロックを取得し、次に認証情報の owner ロックを取得します。

## 独立したサービス契約と組み合わせ

SDK 2.x はプラグイン間の型付きサービスをサポートします。`typed-service-plugin` テンプレートを参照してください。

- 契約を保持するプラグインは `pixiv.contract-api` と `pixiv.contract-sha256` で元の純 JDK API JAR を宣言し、`process-restart` を使用します。提供側は `serviceExports()` で実装を公開し、利用側は `serviceImports()` で依存を宣言して `PluginServices` を注入します。
- `find(key)`、`require(key)`、`findAll(key)`、またはライフサイクルに結び付く `bind(keys, activation)` / `bindAll(keys, activation)` で、正確な publication に紐付いたプロキシを取得します。
- 呼び出し時にホストの API で必要な機能が利用できるかを確認し、機能が見つからない場合や呼び出しが拒否された場合は、その機能に依存する操作だけで対処してください。
- `sdk-tools.jar` で JSON Schema、リモート呼び出し adapter を生成し、バイナリー互換性を検査できます。

```text
java -jar sdk-tools.jar schema <api-module> <classpath>
java -jar sdk-tools.jar remote <consumer-module> <classpath> example.one.Service example.two.Service
java -jar sdk-tools.jar contract-evolution <old-api.jar> <new-api.jar> <new-report.json>
```

大きな整数は record のフィールドに `@ValueProperty(encoding = ValueEncoding.DECIMAL_STRING)` を付けます。`UUID`、`Instant`、`Duration`、`float`、`double` は SDK が定める可逆な文字列エンコーディングを使用します。

### マルチモーダルモデルを呼び出す

AI プラグインは 1.1.0 から、契約 `multimodal-inference-contract` を通じてテキストと画像の推論を提供します。入力はテキストと画像、出力はテキストです。推論にはユーザーが「AI モデル」ページに保存したサービス、モデル、認証情報、プロキシを使うため、利用側が API キーを扱うことはありません。画像を認識できるかどうかは選択したモデルによります。ユーザーは「画像入力をテスト」で確認できます。

AI プラグイン 1.1.0 はホスト SDK 2.0 に対応しています。AI プラグイン 1.2.0 にはホスト SDK 2.1 が必要です。

1. `multimodal-inference-contract` のプラグインパッケージから `lib/pixivdownload-multimodal-inference-api.jar` を取り出し、`provided` の依存関係としてコンパイルに使います。自分のプラグインには含めないでください。
2. `plugin.properties` に `plugin.dependencies=multimodal-inference-contract@>=1.0` を宣言します。`ai` への依存は不要で、AI プラグインがなくても自分のプラグインは起動します。
3. `serviceImports()` で `KEY` を返し、`PluginServices` を注入して、操作のたびに `find` で機能の有無を確認します。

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

この例ではすべての失敗を `null` にまとめていますが、実際の機能では状態ごとに異なる案内を表示してください。機能がない場合、`find` は空を返します。提供側が複数ある場合は `ServiceAccessException`（理由は `AMBIGUOUS`）を投げるため、`findAll` で選択します。提供側が取り下げられると、取得済みのプロキシは `ServiceAccessException` を投げ、アップロードハンドルも無効になります。

| 状態 | 対処 |
| --- | --- |
| `NOT_CONFIGURED` | AI を有効にし、有効なアドレスとモデルを入力するよう案内 |
| `REJECTED` | キー、モデルの画像対応、コンテンツの制限を確認するよう案内。自動で再試行しない |
| `BUSY`、`RATE_LIMITED` | しばらくしてから再試行 |
| `MEDIA_UNAVAILABLE` | 画像を再アップロード |
| `LIMIT_EXCEEDED` | `capabilities()` に従って画像を縮小するか、テキストを減らすか、パートをまとめる |
| `CONFIG_CHANGED` | タスクを一時停止し、ユーザーの確認を待つ |
| `INVALID_REQUEST` | リクエストを修正し、画像の内容が宣言した種類と一致するか確認 |
| `UNSUPPORTED` | 現在の提供側にその機能がないため、別の入力または提供側を使う |
| `FAILED` と未知の状態 | 失敗として扱う。課金済みの可能性がある |

ホストがリクエストをコピーしてから、提供側が `capabilities()` の上限を確認します。コピーできても提供側の上限を超えた場合は、モデルを呼び出す前に `LIMIT_EXCEEDED` が返ります。ホストでは引数と結果で、推定コピー容量 1 MiB、値ノード 16,384 個、深さ 32 層の上限を共有します。入力がホストの上限を超えると、提供側の処理が始まる前に `ServiceAccessException` が発生し、理由は `INVALID_VALUE` になります。戻り値がコピー契約に違反した場合にも `INVALID_VALUE` が発生します。機能の入り口で例外を捕捉し、`reason()` と提供側の状態を分けて処理してください。自動再試行は避けてください。

コンテンツフィルターが作動した場合やモデルが明示的に拒否した場合は `REJECTED` を返します。それ以外で利用できる本文がない場合や、本文が `maxReplyChars` を超えた場合は `FAILED` を返します。処理の判断には `status` を使います。`detail` は提供側がその場での表示用に生成する概要です。

GUI と `POST /api/admin/ai/image-test` は画像テストの実行枠を 1 件共有します。テスト実行中にこのエンドポイントを呼び出すと、モデルへのリクエストは送信されず、HTTP 200 と `success: false`、`code: "busy"` が返ります。

- 提供側の上限は `capabilities()` で確認できます。AI プラグインは JPEG、PNG、WebP を受け付けます。画像は 1 枚 6 MiB、1 回のリクエストで最大 20 枚、合計 12 MiB です。1 回のリクエストに含められるのは最大 256 件のメッセージ、2,048 個のパート、131,072 UTF-16 コード単位のテキストです。モデルを呼び出す前に上限を確認し、最大 262,144 コード単位の応答用の領域を確保します。推論は同時に 2 件まで実行でき、画像ハンドルは 5 分間使われないと期限切れになります。
- **呼び出し方**：`infer` は同期処理で、数分かかることがあります。ロックの保持中や UI スレッドでは呼び出さないでください。画像ハンドルは閉じるまで複数のリクエストに使えます。`finally` で必ず閉じてください。画像を入れられるのはユーザーメッセージだけです。`callType` はログ専用で、小文字の英字、数字、ドット、アンダースコア、ハイフンからなる 64 文字以内の値です。
- **永続タスク**：`capabilities().fingerprint()` を保存し、再開時に `expectedFingerprint` として渡します。アドレスまたはモデルが変わると `CONFIG_CHANGED` を返します。キーだけの変更は影響しません。
- **ユーザーデータ**：画像はユーザーが設定したモデルサービスに送信されます。関連機能はユーザーの操作で開始してください。
- **互換性**：同じメジャーバージョン内では、メソッド、状態、record のフィールドが追加されることがあります。既存のコンストラクターは維持されます。状態を処理する `switch` には `default` 分岐が必要です。

SDK 2.1 以降でデスクトップの操作から設定可能な HTTP エンドポイントに認証情報を送る場合は、`GuiConfigActionPayloadField.originScopedCredential(payloadPath, fieldKey, originFieldKey)` でパスワードをマッピングし、同じ owner のアドレスフィールドも文字列としてリクエストに含めます。パスワードが空欄の場合、Swing と Compose は入力中のアドレスと保存済みアドレスのスキーム、ホスト、有効ポートが一致するときだけ保存済みの認証情報を再利用します。入力された認証情報が優先されます。

ペイロードの検証に失敗した操作は、認証情報の消去対象を登録しません。異なるオリジンのアドレスを保存または環境アーカイブから復元すると、古い認証情報は消去されます。必須項目の検証には保存後に使える値が適用されます。旧版のデスクトップ UI では更新案内を表示し、独立した設定や操作は引き続き使用できます。

## GUI に依存しない認証情報と汎用操作検証

- **`PluginCredentials`**：プラグインは `credentialKeys()` でこの owner の接頭辞を持つ機密キーを宣言し、`PluginCredentials` を注入して原子的な `read`、`update`、`delete` を実行できます。最大 128 項目、1 値 64 KiB、1 バッチ 1 MiB で、同名の GUI 項目も機密として指定する必要があります。
- **HTTP Hooks**：`OperationHook` Bean で `id()`、`definition()`、`generation()`、`invoke(...)` を実装します。ホストは Spring の実際のマッピングから owner、HTTP メソッド、ルートテンプレート、照合条件を取得します。通常のコントローラーも動的な外部コントローラーも Hook 注釈や Guard の呼び出しは不要です。承認済みの関連付けでは endpoint または明示的なグループを選択し、`OperationEndpoint` は任意のグループ情報として使用します。
- **設定と検索**：管理者は `/api/web/operation-hooks/catalog`、`definitions`、`configuration` を取得します。既存設定を保持し、同じ接頭辞の `prepare` に `{revision, settings}` を送信します。対象、影響するページ、権限を確認してから `publish` に `{plan, approvals}` を送信します。設定は `groups` と `bindings`、関連付けは `id/hook/operation/endpoint/phase/order/completion/configuration/fields` を持ち、`operation` と `endpoint` は一方を選びます。`resolveTargets` と `getFormEndpoints(pageId, formId, actionId)` は共通のリゾルバーです。未宣言、曖昧、権限不足、利用不可の結果を処理してください。検索によって呼び出しや関連付けの権限は付与されません。
- **実行とデータ**：`BEFORE_INVOKE` はホストの認証・認可、CSRF、受付制限の後、コントローラーの前に `CONTINUE/REJECT/CHALLENGE` を返します。既定ではメタデータのみを渡します。本文、クエリ、結果のフィールドは承認済み `fields` 許可リストで上限付き抽出を行い、認証情報は許可しません。servlet オブジェクトや業務 action は渡しません。`AFTER_COMPLETION` は `SUCCEEDED/FAILED/BLOCKED/TIMED_OUT/CANCELLED` または `ALL` を選択できます。成功は HTTP 状態が 400 未満であることを示し、本文の業務成功、トランザクションのコミット、バックグラウンド処理の完了を意味しません。SSE、ダウンロード、非同期リクエストは完了メタデータを観測し、ストリーム全体を保存しません。
- **チャレンジと終了処理**：ホストの `POST /api/operation-hooks/prepare` と `X-Pixiv-Hook-Ticket` が準備、公開リビジョンの確認、一度限りの消費を行います。DTO に証明フィールドを追加せず、リクエストを無条件に再送しません。必須の前処理 provider が不在、故障、タイムアウトの場合は実行を拒否します。後処理の失敗は HTTP 結果を変えず、永続的な配送も保証しません。タイムアウト後も Java 処理が続く間は同じ世代のリースを保持します。上限はページ当たり 16 関連付けと 128 フォーム関係、関連付け当たり 16 フィールド、実行中 HTTP 64 件、worker 8 個、待機 64 件です。前処理の累積待機と後処理の待機はそれぞれ 10 秒です。
- **ログとローカル呼び出し**：既定の英語ログに相関 ID、呼び出し ID、信頼済み plugin と generation/publication、コールバック入口、関連付け元、handler・メソッド・ルートテンプレート、段階、結果を記録します。証明や本文は記録しません。`OperationVerification` は対話式の前処理 Hook に適応し、`OperationGuard` は明示的なローカル同期操作に使用します。同じ HTTP 入口で重ねて呼び出さないでください。コンポーネントは[操作 CAPTCHA](/ja/captcha)を参照してください。

### 注釈で固定 HTTP 対象を宣言する

SDK 2.x ではプラグイン子コンテキストのシングルトン `@Bean` メソッドに `@HttpHook` を付与して固定 HTTP コールバックを宣言でき、対象 Controller の変更は不要です。次の例はローカルヘルスチェック `GET /api/download/status` の成功リクエストを数えます（このエンドポイントは状態プローブであり、作品のダウンロード完了を示すものではありません）：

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

- **メソッド形式と上限**：コールバックはシングルトン Bean の `public` 同期インスタンスメソッドとし、引数は `OperationHook.Invocation` 1 つだけです（`BEFORE_INVOKE` は `Decision` を返し、`AFTER_COMPLETION` は `void` も可。`@Async` や復帰後に非同期で処理を続けるコールバックは非対応）。1 プラグインにつきインターフェース方式と注釈方式を合わせて最大 16 個まで宣言でき、ホストログには実際のクラスとメソッドが記録されます。
- **対象の照合**：`targetOwner`、`method`、`path` で実際のルートカタログ上の handler を選択し、同一パスに複数候補がある場合は `params`、`headers`、`consumes`、`produces` で完全な条件集合を指定します（空リストはその条件を絞り込まず、対象不在や曖昧なままでは承認不可。同一 handler のすべてのルート別名が関連付けを共有します）。
- **フィールド抽出と対話式チャレンジ**：通常の注釈メソッドはメタデータのみを受け取り、設定は `{}` に固定されます。フィールド抽出、設定 schema、リソース、対話式チャレンジが必要な場合は `OperationHook` を実装してその `invoke` メソッドに `@HttpHook` を付け、`id()` と注釈 `id` を一致させます（`fields` は管理者承認、機密フィールド検査、予算制限の対象）。動的な設定やページエディターの関連付けは引き続き従来のインターフェースを使用します。
- **管理者による承認と API**：管理者は[プラグイン管理 → プラグイン詳細 → HTTP Hook 宣言](/ja/plugin-management#プラグインの-http-hook-を承認する)でプレビュー・承認して公開します（API では `GET /api/web/operation-hooks/declarations?provider=<pluginId>` と `POST /api/web/operation-hooks/declarations/prepare` に `{revision, provider, id, fingerprint, remove}` を渡して計画を取得し、`publish` に送信します。カタログ・プラグイン・公開リビジョンが変わった後は古い計画を使い回さないでください）。

## 通常のスロットとページコンポーネント

通常のページは `/js/pixiv-ui-slots.js` の `PixivUiSlots.connect(...)` で `data-ui-slot` をマウントします。プラグインモジュールは `registerModule(moduleUrl, mount)` を呼び、`onCleanup` で DOM、リスナー、リクエストを解放します。ページエディターのコンポーネントと編集可能なページの接続方法は[ページエディターとプラグインコンポーネント](/ja/page-editor#サードパーティープラグインのコンポーネントとページを接続する)を参照してください。

## 外部プロジェクトの保守と SDK 更新

### ローカル開発

SDK 開発パッケージでは IntelliJ IDEA（`Developer Mode`）、VS Code（`Run Plugin` / `Debug Plugin`）、Eclipse（`eclipse/Run Plugin.launch`）、またはコマンドラインから、対応するホストと公式プラグイン一式を直接ビルド・起動できます。実行データはプロジェクトの `.dev/` に分離されます。初回は固定の実行パッケージを `~/.cache/pixivdownloader-sdk/` に自動ダウンロードし、検証します。

```powershell
.\mvnw.cmd verify exec:exec@sdk-run
.\mvnw.cmd verify exec:exec@sdk-debug
.\mvnw.cmd exec:exec@sdk-stop
```

デフォルトのパッケージ形式は、ルートに `plugin.properties` を持ち、ホストの共有クラスを含まない thin PF4J `.jar` です。プラグイン専用のサードパーティー依存がある場合は、`lib/*.jar` に依存を置く PF4J JAR-with-lib を使えます。SDK 更新時は新しい開発パッケージを別ディレクトリに展開し、Javadoc を参照して契約と実行マニフェストを更新し、プラグイン管理ページで有効化・無効化、reload、タスクの drain を確認してください。

## マーケット用資料の投稿

SDK 2.0 でビルドしたプラグインが候補 CI を通過したら、コミュニティ投稿ウィザードで候補パッケージに対応する Java 25 のビルドプロファイルを選んでください。ウィザード自体は引き続き JDK 17 で動作します。

コミュニティ投稿ウィザードでは、プラグインのアイコン、スクリーンショット、外部リンク一覧、多言語の `README`、今回の更新説明、`CHANGELOG.md` を添付できます。`## [v1.2.0]` などのバージョン見出しからの自動抽出にも対応します。すべての文書と画像は同じバージョンの Release とともに署名で固定され、クライアントでは無害化した静的な隔離文書として表示されます。[コミュニティリポジトリの投稿説明](https://github.com/Sywyar/PixivDownloader-community-plugins#投稿与版本管理)を参照してください。

### オープンな投稿を修正する

元のプラグインプロジェクトでコミュニティ投稿ウィザードを開き、「既存の投稿を修正」を選択します。「プラグインの公開・更新」から該当する PR を選んでも修正できます。初回投稿でもバージョン更新でも、オープンな PR のバージョン番号を維持できます。ソースやライセンスを変更した場合は、ソースのコミットをプッシュし、その候補ビルドの CI が通るまで待ちます。プレビューを確認すると、ウィザードは元のブランチにコミットを追加します。審査のやり取りは同じ PR に残ります。プッシュが中断した場合は、保存したセッションを再開して結果を確認できます。

## 署名と公開

主リポジトリで `pixivdownload-plugin-signature` をビルドした後、`PluginSignatureTool` で Ed25519 キーと署名を管理します。秘密キーはリポジトリとビルドディレクトリの外に保存してください。

```powershell
# 1. キーペアを生成し、公開キーのフィンガープリントを出力
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool keygen --directory "C:\secure\keys"
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool public-key --public-key "C:\secure\keys\public-key.pem" --key-id example-2026 --out "public.json"

# 2. プラグインパッケージとリポジトリの manifest.json に署名
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool artifact --artifact "plugin.jar" --plugin-id example-download --version 0.1.0 --key-id example-2026 --private-key "C:\secure\keys\private-key.pem" --out "plugin.jar.sig"
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool manifest --manifest "manifest.json" --repository-id example.plugins --key-id example-2026 --private-key "C:\secure\keys\private-key.pem" --out "manifest.json.sig"
```

自前のプラグインリポジトリでは、`manifest.json` + `manifest.json.sig`（`manifest-v1`）を公開するか、`paged-v2` のページ分割エンドポイントを実装できます。最大 64 KiB の公開 HTTPS `repository.json` 記述子を提供すると、利用者がデスクトップ設定からワンクリックで取り込めます。`DIRECT_STRICT` または `GITHUB_RELEASES` のネットワーク方針、`repository-update` のローテーション証明、`plugin-revocations` の撤回リストに対応します。

主リポジトリへ SDK 契約や公式プラグインの修正を寄稿する場合は、[主リポジトリの開発](/ja/development)を先に読んでください。
