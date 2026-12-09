# Third-party plugin SDK

Start a third-party plugin from an independent project template in the SDK development package. You need only JDK 25, Node.js, and the build tools and runtime manifest included in the package; cloning the main repository is unnecessary.

SDK 2.x is built on JDK 25, Spring Framework 7, Servlet 6.1 and Jackson 3 for the Spring Boot 4 host; SDK 1.x plugins are rejected during installation and startup checks.

- **Key migration items from SDK 1.x to 2.x** (changing only `plugin.requires` is not enough; adapt to the new contracts and recompile):
  - **Child context and descriptor**: `PixivPluginProvider` retains only `featurePlugin()`; declare Spring child-context `@Bean` configuration classes via `pixiv.configuration-classes` in `plugin.properties`.
  - **Database and UI contracts**: replace `PluginDataSource` with dialect-neutral `PluginDatabase` and SQL check strings with neutral `TableSpec.check` expressions; replace `DesktopUiHost.resolveDatabasePath` with the database-target contract; pass an explicit `LocaleBundlePolicy` for resource bundles.
  - **Credentials and scheduled-task views**: pass acquisition credentials in `X-Acquisition-Credential` and bind/revoke scheduled-task credentials via `POST` / `DELETE /api/schedule/tasks/{id}/credential` (satisfying activation-token and authorization checks). `ScheduleTaskView` removes `type`, `lastStatus`, `lastMessage`, `runStartedTime` and `pendingRetryArmed` in favor of `sourceType`, `runState`, `lastOutcome`, `suspendReason`/`suspendCode`, `outcomeCode`/`outcomeMessage` and `lastRunTime`.
  - **Jackson 3 and Spring 7**: Jackson databinding classes move to `tools.jackson.*` (annotations remain in `com.fasterxml.jackson.annotation`); call `HttpHeaders.asMultiValueMap()` when a `Map` view is needed.

| Development task | Sections |
| --- | --- |
| Create and debug your first plugin locally | [Start from a template](#start-from-a-template) · [Local development](#local-development) |
| Add a downloadable work type or independent gallery | [Complete workflow for a new download type](#complete-workflow-for-a-new-download-type) · [Add a plugin-owned gallery](#add-a-plugin-owned-gallery) |
| Manage settings, encrypted credentials, files and private databases | [Configuration, credentials and files](#configuration-credentials-and-files) · [Credentials and general operation verification without a GUI dependency](#credentials-and-general-operation-verification-without-a-gui-dependency) |
| Declare cross-plugin service contracts or page editor components | [Independent service contracts and composition](#independent-service-contracts-and-composition) · [Call a multimodal model](#call-a-multimodal-model) · [Ordinary slots and page components](#ordinary-slots-and-page-components) |
| Upgrade the SDK, submit to the community market or distribute from your own repository | [Maintain external projects and upgrade the SDK](#maintain-external-projects-and-upgrade-the-sdk) · [Submit market materials](#submit-market-materials) · [Signing and distribution](#signing-and-distribution) |

`SDK_VERSION`, package names, plugin IDs, paths, SHA-256 values and signatures below are placeholders. Replace them with actual values. Put code snippets into the corresponding template context and add imports and business implementations. Interface availability depends on your selected [SDK Release](https://github.com/Sywyar/PixivDownloader-Plugin-SDK/releases) and [versioned Javadoc](https://sywyar.github.io/PixivDownloader-Plugin-SDK/).

Source references: [Plugin templates](https://github.com/Sywyar/PixivDownloader/tree/master/plugin-templates) · [SDK Info](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-sdk-info) · [Plugin API](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-plugin-api) · [Core API](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-core-api) · [Signature tools](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-plugin-signature) · [Complete Douyin example plugin](https://github.com/Sywyar/PixivDownloader-Plugin-Douyin) (demonstrates downloads, configuration, proxies, queues, scheduled tasks, a private database and an independent gallery, but is not part of official distributions; start new projects from `plugin-templates`).

## Plugin licenses and distribution channels

PixivDownloader and official plugins use [AGPL-3.0](https://github.com/Sywyar/PixivDownloader/blob/master/LICENSE). Versions accompanied by the [plugin linking exception](https://github.com/Sywyar/PixivDownloader/blob/master/PLUGIN-LINKING-EXCEPTION.txt) grant additional permission: independent third-party plugins developed solely through public SDK / APIs and meeting the exception's conditions may choose licenses such as MIT (retain upstream copyright notices and the exception text when copying and modifying project templates; the host, SDK and official plugins remain under AGPL-3.0).

The [official community plugin repository](https://github.com/Sywyar/PixivDownloader-community-plugins) accepts only open-source plugins, requiring complete public GitHub source, an open-source license, reproducible builds and manual review.

## Work storage engines

A full-trust plugin can register one `WorkStorageProvider` bean in its child context. A location such as `memory://example-store/library` identifies the scheme, the providing plugin ID and a location within that plugin. Object keys are opaque. The distribution binds the legacy `file:/` location to `storage-filesystem` and uses the paths recorded in the database.

Annotate the feature plugin entry class with `@WorkStorageProvider.Protocol("memory")` to list the provider in desktop settings while the backend is stopped. Use the same protocol as the engine’s `scheme()`. Put provider fields and sections in `GuiConfigGroups.WORK_STORAGE`. **Settings → Storage** shows them when the user selects your provider.

Migration copies each work through `stat`, `read` and `publish`. The destination must honor create-only writes and make the new object verifiable at `commit`, or supply its SHA-256 from a read-back during this publication. `removeVerified(ref, sha256)` retires the exact source object. It must succeed on retry when the object is already absent and refuse deletion if its contents changed. Physical deletion must finish during the host’s `removeVerified` call. If `publish` defers deletion, implement `removeVerified`. If cleanup cannot finish, throw an `IOException` with a controlled reason. The host verifies the destination again before retrying. Desktop plugins can preview, start, inspect and cancel jobs through `DesktopUiHost.workStorageMigration()`.

Before switching references, the host calls `isMigrationSourceCurrent(ref, expected, sha256)`. By default, it compares the version and size returned by `stat`. Engines that track ownership or content digests should also check those records against the current object and the copied bytes. Returning `false` stops migration for that work and leaves its source references in place.

During a download, a storage provider can report upload bytes through the optional `WorkUploadProgress.CURRENT` tracker. When it is bound, call `schedule(bytes)` once for each batch and `acknowledge(bytes)` for newly accepted bytes. Count each byte once across retries. Local writes and server-side copies do not contribute. Call `beginPublication(observer)` to receive aggregate snapshots and report the current upload step and its counts to the download step receiver. Reaching the byte total does not confirm that the final path has been published.

A download step can report progress to `DownloadStepProgress.CURRENT` when it is bound. Supply the plugin’s i18n namespace, label key, unit, completed amount and total. Use `COUNT`, `BYTES` or `MILLISECONDS`. Set the total to `0` when it is unknown. Send `null` when the nested step ends to return the display to the enclosing operation. The workbench and batch userscripts read the localized label and counts from `stepProgress` in the status response. `overallPercent` tracks the whole work. If the plugin starts its own worker thread, capture the receiver before starting the worker and release the step before it exits.

When `DownloadProgressBudget.CURRENT` is bound, use `child(weight, totalWeight)` to divide the assigned share among the operations enabled for this download. Report measured units inside a leaf’s `measuring` call and call `finish()` when it completes. Give parallel operations separate shares and reuse the same share on retry. Object storage providers read the upload tracker’s `verifyAfterUpload()` policy and call `verified(ref, sha256)` after comparing the remote bytes with the local digest.

For a work type with its own status endpoint, return `stepProgress` and `overallPercent` from `packetWorkProgress(workId, runIdentity, signal)`. Include only measurements from that run. The step contains `label`, `detail`, `unit`, `completed`, `total` and `failed`.

Swing and Compose hide settings groups with no available interaction and remove parent menus left empty. Editable fields, enabled buttons or links, warnings and errors keep a group visible. A single-choice field can disappear with its group if its only value is already selected. Users can still choose the sole option to replace an obsolete value or confirm a result. Use `GuiConfigSectionNoticeStyle.WARNING` or `ERROR` for section warnings and errors.

Check access to the work before calling `WorkStorageAccess`. `stat` returns the length and version. Close the stream returned by `open`. Use `withFile` for decoders that need a local file, and finish processing it inside the callback. In `read`, verify the version and pass a stream positioned at the requested offset to `fromStream`, or pass a local file to `fromFile`. The engine closes its stream before returning.

When staging a download, call `DownloadPathGuard.claimDirectoryIf` to record the layout and reserve the work directory in one transaction. The host creates parent directories when publishing to the local filesystem. With object storage, the directory path can be purely logical. For a partial artwork, pass `WorkStorageAccess` to `PartialArtwork.verifiedFiles` to check pages in their registered location.

`publish` receives staged files, deletions and any create-only or SHA-256 conditions. Verify the entire batch and call `commit.commit()` once on the calling thread inside the record transaction. If saving the records fails, the previous publication must be recoverable. The filesystem engine uses the host file-operation journal.

Implement `writeLocation` to resolve a configured destination to its durable location. The host records that location alongside the object key. Providers can deliver the requested bytes through `WorkStorageRead.fromStream`. For file-based decoders the host materializes a temporary file for the duration of the callback.

When `requiresStorageRead()` is `true`, `read` must fetch the requested version from the storage medium during that call, including for an empty object. Bypass read caches. If the medium cannot supply the data, throw `IOException` so the host keeps the original migration source and its cleanup record. When building a batch archive for a read-only external work, pass the selected local file to `ArchiveExportEntry.externalFile(...)`.

`WorkStorageChanges.paths()` maps each managed write key to the expanded work path, including the filename. Relative directories stay relative. A Windows drive letter becomes the first path segment. Path-based providers can use this value directly.

When the store is unavailable, throw `WorkStorageUnavailableException` with the appropriate `Reason`, such as `ACCESS_DENIED` or `NETWORK`. The host copies the reason across the plugin boundary and returns HTTP 503 for gallery reads. Within a download, `DownloadAttempt.CURRENT_ID` provides the execution ID for logs. Bind `attempt.diagnosticScope()` on any worker you start.

## Trust and SDK architectural boundaries

- **Execution modes and trust boundaries**: `declarative-process` runs in a separate worker JVM (resource and protocol isolation), while `host-process-full-trust` runs in the host JVM. Both share the current OS account and are not OS-level security sandboxes. Ed25519 signatures prove only publisher identity and byte integrity; you must still trust the author and source before installation (see [Plugin management](/en/plugin-management)).
- **Compile-time dependency direction**: third-party plugins declare a single `pixivdownload-sdk` dependency (`provided`), which transitively supplies `pixivdownload-sdk-info`, `pixivdownload-plugin-api`, `pixivdownload-core-api`, and host-provided PF4J, Spring, Servlet and Jackson compile dependencies (the three API modules and BOM may also be used separately). **Do not depend on `pixivdownload-app`, internal host implementation classes, private official-plugin classes, the host `DataSource` or private frontend globals**.
- **Capability publication and absence handling**: plugins contribute capabilities through `PixivFeaturePlugin` and declare independent Spring child-context configuration classes through `plugin.properties` / `pixiv.configuration-classes`. When a plugin is disabled, unloaded or replaced by a new generation, the host withdraws routes, static resources, i18n, navigation, download types, queues and scheduling capabilities by publication. Callers must handle absent capabilities without null-pointer errors or partially completed tasks.
- **Desktop UI boundaries**: the host aggregates configuration, onboarding and status through toolkit-independent pure-data contracts such as `GuiConfigContribution`. `gui-compose` (default) and `gui-swing` (fallback) render their own interfaces; feature plugins do not return Swing / Compose components.

### Main `PixivFeaturePlugin` contribution methods

| Method | Contribution |
| --- | --- |
| `id`, `displayName`, `description`, `displayNamespace`, `iconKey`, `colorToken`, `kind` | Plugin identity, i18n display keys and controlled icon/color/category tokens |
| `start`, `stop` | Lifecycle of plugin-owned local resources (`stop` must be idempotent) |
| `privateSchema`, `privateStorageMigrations` | Authoritative private schema for the current owner and ordered data migration declarations |
| `schema`, `sharedMainStorage` | Managed tables participating in host main-database collaboration and requests for public storage domains (no access to other owners' tables) |
| `routes`, `staticResources`, `i18n` | Web route access policies, classpath static-resource mappings and frontend i18n namespaces |
| `navigation`, `startupRoutes`, `landings`, `pageSections`, `uiSlots`, `drilldowns` | Navigation items, startup landing points, page sections, Web UI slots and drilldown links |
| `guiConfigContributions`, `guiOnboardingSteps`, `guiThemes` | Desktop configuration fields/groups/actions/presets, onboarding steps and startup themes |
| `userscripts`, `scheduledSourceDescriptors`, `downloadTypes` | Userscript resources, scheduled-task source descriptors and download-workbench work-type descriptors |

## Start from a template

| Template | Use case | Included |
| --- | --- | --- |
| `minimal-feature-plugin` | Declarative pages, navigation and i18n | `declarative-process` worker, PF4J entry point, route/static/i18n and thin JAR tests (no Spring child context) |
| `download-type-plugin` | Add a downloadable work type and gallery | `host-process-full-trust`, download type descriptor, 5 acquisition modes, queue, scheduled source, Vue slots, independent gallery and frontend/backend tests |
| `typed-service-plugin` | Cross-plugin typed services and remote calls | Independent `api` / `contract` / `provider` / `consumer` multi-module project and Schema/client generation |

Once copied outside the repository, a template is an independent Maven project that does not inherit the main repository's parent. Run `mvn clean verify` to validate it (inside the main repository, use `mvn -f plugin-templates/pom.xml clean verify`).

Maven dependency declaration (if Java controllers use `@PathVariable` / `@RequestParam` without explicit names, set `<maven.compiler.parameters>true</maven.compiler.parameters>` or `-parameters`):

```xml
<dependency>
    <groupId>io.github.sywyar.pixivdownloader</groupId>
    <artifactId>pixivdownload-sdk</artifactId>
    <version>SDK_VERSION</version>
    <scope>provided</scope>
</dependency>
```

For Gradle, use `compileOnly("io.github.sywyar.pixivdownloader:pixivdownload-sdk:SDK_VERSION")`; for sbt, use `"io.github.sywyar.pixivdownloader" % "pixivdownload-sdk" % "SDK_VERSION" % Provided`. After copying the template, replace the Maven `artifactId`, globally unique plugin ID, Java package name and class prefix, version, route prefix, static-resource directory, private table names and i18n namespace consistently.

## Package descriptor and child-context wiring

The JAR root must contain `plugin.properties`:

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

- `plugin.id` must exactly match `PixivFeaturePlugin.id()`. `plugin.requires` declares the required SDK version (stable versions match by `requiredMajor == hostMajor && requiredMinor <= hostMinor`; prereleases use `alpha.N` / `beta.N` / `rc.N` and require an exact match).
- `pixiv.execution-mode` is required (`declarative-process` or `host-process-full-trust`). `pixiv.lifecycle-policy` can be `hot-reload` (default), `backend-restart` or `process-restart`; `pixiv.risk-signals` may declare risk-signal tokens.
- `pixiv.desktop-only` defaults to `false`. Set it to `true` for a desktop-only plugin. During headless startup, the host skips the plugin unless a backend plugin requires it directly or through another required dependency. Skipped packages still appear as installed on the plugin management page.
- `plugin.dependencies` names external PF4J packages. A required dependency on a built-in host component such as `core` is rejected before installation. Use `plugin.requires` to declare the required host SDK version.
- Desktop UI providers can call `DesktopUiHost.stopBackend(afterStop, onFailure)` to request a backend stop. Start tools that need exclusive access to data in `afterStop`. An accepted request invokes one callback according to the outcome. A return value of `false` means the request was rejected immediately and neither callback runs.
- Before submitting a directory migration that also changes the desktop download root, call `DesktopUiHost.validateDownloadTemplateRoot(root)`. If validation succeeds and the migration is applied, call `saveDownloadTemplateRoot(root)` to keep the existing template suffix.
- The external entry point implements `PixivPluginProvider` and returns one `PixivFeaturePlugin`. Declare explicit Spring child-context `@Bean` configuration classes in the descriptor property `pixiv.configuration-classes`; do not rely on host package scanning:

```java
public final class ExampleDownloadPf4jPlugin
        extends org.pf4j.Plugin implements PixivPluginProvider {
    @Override
    public PixivFeaturePlugin featurePlugin() {
        return new ExampleDownloadPlugin();
    }
}
```

### Web routes, static resources, i18n, notification templates and survey slots

SDK 2.x keeps the old route helpers for binary compatibility. The host maps `AccessPolicy.VISITOR` to `ADMIN` and `VISITOR_AND_INVITED_GUEST` to `INVITED_GUEST`. The host resolves the page audience as administrator or invited guest. `Audience.VISITOR` remains available to existing binaries. `ApplicationModeProvider.getMode()` returns `"solo"`. The deprecated visitor quota and multiplayer settings services are inert.

Every Controller path, static resource and HTML page must have an `AccessPolicy` declared by the same plugin in `routes()` (supports `publicRoute`, `invitedGuest`, `admin`, `local`, `gui`; undeclared `path + method` combinations return 404):

```java
@Override
public List<WebRouteContribution> routes() {
    return List.of(
            WebRouteContribution.admin("/example-download-gallery.html"),
            WebRouteContribution.admin("/example-download-gallery/**"),
            WebRouteContribution.admin("/api/example-download/gallery"));
}
```

- **Business notification templates**: the scenario owner registers a `NotificationTemplateContributor` Bean in its child context, returning pure-value `NotificationTemplateContribution(scenarioId, medium, locale, titleTemplate, bodyTemplate)` (at most 16 KiB per title, 1 MiB per body, and 256 entries / 8 MiB per plugin; HTML-escape untrusted values before substitution).
- **PostHog surveys and inbox messages**: Web plugins can declare `plugin.dependencies=posthog?@1.0`, load `/pixiv-posthog/pixiv-posthog.js` and call `window.PixivPostHog.createSurveyClient` and `captureSurveyWithAck`. For a persistent administrator inbox message, contribute a `notification.inbox` slot using `new SurveyInboxMessage(...).toUiSlotContribution()`.

## Complete workflow for a new download type

The same plugin contributes the parts of a download type together:

1. **Declare `DownloadTypeDescriptor`**: return a descriptor from `PixivFeaturePlugin.downloadTypes()` (`contractVersion = DownloadTypeDescriptor.PACKET_CONTRACT_VERSION`, globally unique `type`, i18n keys, icon and color tokens, same-origin behavior-module `moduleUrl`, supported acquisition modes `single-import` / `user` / `series` / `search` / `quick`, `cancelSupported`, and filter/settings allowlists). Set `contractVersion: 2` on the JavaScript descriptor too. The host rejects version 1 type declarations. The workbench leaves the type inactive if the JavaScript module omits the version or reports version 1.
2. Register the frontend module with `PixivBatch.queueTypes.registerModule(initializer)`. The initializer returns `{descriptor}`. On that descriptor, declare `packetSource` (the exact source type) and a synchronous `packetDefinition(items)` that builds a plain JSON object from the selected works. Implement the declared `import`, `acquisition.*`, `filters` and `settings` hooks. Use the activation signal for async preview requests and release listeners in `onCleanup()`.
   The workbench renders the result cards. Plugins can omit `render`, `cardId`, `gridCardId` and `innerCardHtml` from `acquisition.*`. Keep those hooks if your plugin also supports workbench versions that require them.
3. **Resolve trusted identity in the backend**: inject the parent context's `RequestOwnerIdentityResolver` into the Controller to resolve the current request identity (never trust an owner UUID self-reported in a request body or parameter). Mark completion only after files are durably written and records committed.
4. **Implement `QueueOperations` and real Quiesce / Drain**: `workKey` is an opaque string (passed by the host in the JSON body of `POST /api/download/queue/{queueType}/cancel`). Any queue with async or background tasks must override `prepareQuiesce`, stop new admissions and return a real `QueueDrain` with a positive generation. Complete the drain only once in-flight tasks reach zero.
5. Publish the source through `scheduledSourceDescriptors()` and register `ScheduledSourceExecutor` and `ScheduledWorkExecutor` beans. The source emits typed work keys and the work executor reports the result after storage commits. A source that must finish one page before advancing can call `context.workSink().drain()` and inspect `context.isPending(key)`. Optional UI slots use `WebUiSlotContribution` and the host's `PixivVue.mountUiSlot`.
   In `finishRun(context)`, call `completedPacketWorks()` to read this executor’s results for the packet, including downloads from previous runs and works reused from other packets that have result attributes. Use `reportPacketWorkResult(key, resultCode)` to save the outcome of a follow-up action. The original download or skip counts stay the same. For recurring schedules, `completedPacketWorks()` returns an empty map.
   For a local output conflict that needs user intervention, a work executor can throw `ScheduledExecutionException` with category `OUTPUT_CONFLICT` and a specific reason code. The host marks that work as failed and continues processing the others. Users can retry the work in a manual packet after resolving the conflict. Periodic schedules keep a pending record for later runs according to the source’s replay policy. The conflict consumes no retry attempts. An invalid code passed to `reportPacketWorkResult` raises `ScheduledExecutionException` with code `schedule.work.invalid-result`.
6. **Integrate with unified task submission `POST /api/download/tasks` (`DownloadSubmissionHandler`)**: register a `DownloadSubmissionHandler` Bean in the plugin child context:
   - Return the work-type identifier from `workType()` and optionally the absolute classpath path of a JSON Schema from `inputSchemaResource()` for OpenAPI generation.
   - Validate options in `submit` and register the host-supplied `DownloadAttempt` via `DownloadLifecycle.track` before returning.
   - **Structured error and reason propagation**: the host calls the SDK default method `submitAndReportFailure` to propagate failure reasons across the plugin proxy (existing handlers can continue overriding `submit`). Throw `new DownloadTaskException(DownloadTaskException.Code.WORK_NOT_FOUND)` when upstream metadata lookup returns 404 so initial submission returns `404 WORK_NOT_FOUND` (keep resource-level failure semantics when only a single page or attachment is missing); throw `InputFieldException` with a JSON Pointer and stable reason code (such as `/options/pages` and `out_of_range`, without raw input values or credentials) when options are invalid.
   - **Progress reporting**: when the total for the current step is known and greater than `0`, call `DownloadLifecycle.reportProgress(attempt, task, progress)` using the queue handle registered for that attempt (`DownloadTaskProgress` supports `PAGES`, `IMAGES` or `BYTES` with matching completed/total units; final outcome is still determined by the terminal event).

The `plugin-templates/download-type-plugin` example accepts non-Pixiv IDs. For two selected works its frontend returns the definition below. Register `example-download.ids` as the source and `example-download` as the work type. Other providers can choose their own definition schema.

```json
{"ids":["42","43"]}
```

The workbench snapshots the definition and sends it with the source's current `activationToken`. Types in a mixed selection must share a `packetSource`. The workbench calls the first selected type’s `packetDefinition` with the full list, so it must encode every selected type. The server validates the definition, discovers the works and executes them after the page closes. Keep credentials out of the definition.

For post-download progress, set `ScheduledWorkResult.liveStatusAvailable` and store the submitted operation's ID in its result attributes. The optional `packetResultProgress(row, signal)` hook reads that operation and returns `{liveStatus, done}`. Return `null` when the record is missing. Polling ends on `done`, page exit or a change of Packet. Localize the returned machine state at display time and release requests on abort.

To let the host group explicit works, add `x-packet-items` to the root of the source definition schema. `array` points to the list, and `id` and `type` are JSON Pointers relative to each entry. For one fixed type, use `workType` in place of `type`. A source without the annotation keeps its whole definition.

`"x-packet-items": {"array":"/items","id":"/id","type":"/type"}`

## Add a plugin-owned gallery

Each download-type plugin fully owns its gallery HTML, CSS/JS, routes, i18n and Controller (`/pixiv-gallery.html` and `/api/gallery/**` belong only to the official Pixiv gallery plugin; there is no generic gallery aggregation API).

To join the cross-type switcher at the top of galleries, put this at the top of your gallery HTML:

```html
<nav data-nav-slot="gallery.type-switch"></nav>
```

Contribute a `NavigationPlacements.GALLERY_TYPE_SWITCH` item through `navigation()` (use `gallery.sidebar`, `gallery.sidebar.tools`, `novel.sidebar`, `novel.sidebar.tools` for sidebar entries):

```java
new NavigationContribution(
        "example-gallery-type-switch",
        Set.of(NavigationPlacements.GALLERY_TYPE_SWITCH),
        "example-download", "nav.gallery",
        "/example-download-gallery.html", "images",
        AccessPolicy.ADMIN, 50)
```

## Configuration, credentials and files

| Data category | Disk path | Plugin access |
| --- | --- | --- |
| Host settings and plugin switches | `config/config.yaml` | Read-only through stable Core API ports such as `DownloadSettings` and `OutboundProxySettings` |
| Plugin business settings | `config/plugins/{pluginId}.properties` | Child-context `Environment` (prefer `Binder.get(environment).bind(...)`) and `GuiConfigContribution` |
| Sensitive plugin credentials | `config/credentials/{pluginId}.properties` | Encrypted by the host; only sensitive keys declared by this owner are injected into its child-context `Environment` or `PluginCredentials` |
| Plugin state and persistent data | `state/{pluginId}/`, `data/{pluginId}/` | Inject `RuntimePathProvider` and call `stateDirectory()`, `dataDirectory()` |
| Downloaded work files | `{rootFolder}/{pluginId}/` or a plugin-defined directory | Derive from `DownloadSettings.getRootFolder()`; do not write them to `state/` or `data/` |

- **Database access**: new plugins inject `PluginDatabase`, declare structure through `privateSchema()` and `privateStorageMigrations()`, and use `read(work)` / `transaction(work)` for dialect-independent operations (compatible with SQLite and PostgreSQL). For main-database collaboration, inject `PluginMainDatabase` to access this owner's managed tables or requested `sharedMainStorage()`.
- **Starting a write transaction in a database provider.** If a database allows a single writer, `DatabaseConnectionTarget.writeStartLock()` can return the same fair lock for all targets that share that physical database. The host queues before borrowing a connection and releases the lock as soon as the write transaction starts. In `prepareTransaction(connection, readOnly, lockWaitMillis)`, bound the write-lock wait to the supplied budget and restore the connection settings before returning it to the pool. Throw `SQLTimeoutException` with SQLState `55P03` only when contention prevented the transaction from starting. The host can borrow another connection and retry. When the wait expires, the caller receives `DATABASE_BUSY`. The business callback runs at most once. Existing providers can keep the two-argument method. Download observers receive `DownloadEvent.FailureReason.DATABASE_BUSY` when an artwork download fails for this reason.
- **Outbound HTTP / WebSocket**: inject `OutboundHttpClientFactory` / `OutboundWebSocketClientFactory` to create clients owned by plugin Beans and `close()` them on destruction (response streams returned by `exchangeStream` must be closed on every branch). Do not create your own `HttpClient` or `ProxySelector`, or depend on host HTTP configuration classes.
- **Accessing Pixiv**: inject the core-api `PixivAjaxClient` to read JSON from `www.pixiv.net`, and `PixivMediaClient` to read images or animation archives from `*.pximg.net`. Do not request Pixiv yourself through `OutboundHttpClientFactory`. The host adds browser request headers, applies the proxy settings and response size limits, and does not follow redirects; when a request uses saved credentials, the host switches to candidate credentials according to its credential retry rules. `PixivAjaxClient` accepts `/ajax/**`, `/rpc/**`, and root-level `*.php` pages whose query contains `format=json`, and throws `PixivAjaxException` on failure. `PixivMediaClient.open(source, referer, maximumBytes)` sends only the Pixiv page you pass as `Referer` and never sends cookies; close the returned `PixivMediaStream` on every branch, and use `exceededLimit()` to tell a byte-limit overrun from an ordinary transfer failure. The host does not block requests that a generic client sends to Pixiv, but Pixiv's front-end protection may reject a request that carries a login cookie without browser headers outright (HTTP 403).
- **Aborting a streamed response**: if upstream content is truncated, exceeds its byte limit or fails to convert after the response has started, first log the reason and the needed business context at the default level, then throw the core-api `ResponseStreamAbortedException`. The host only ends the connection: it writes no error body and does not log the failure again as a server I/O error. The host still handles client disconnects as before.

To update settings such as an endpoint and its credentials together during hot reload, implement `AtomicConfigurationProperties<T>` on an in-process `@ConfigurationProperties` bean. Bind the initial value with the child context's `Binder` when creating the bean. Return an immutable type such as a record from `snapshotType()`, and replace the snapshot in one operation in `publish(T)`. Read the snapshot once per request and use it for every field.

When desktop settings are saved, `requiredWhen` uses the values that will take effect after the save, including credentials owned by the same plugin. Empty and whitespace-only password input keep an existing credential when it still applies. When using `DesktopUiHost` to access both application configuration and plugin credentials, acquire the `applicationConfig()` write lock before any credential owner lock.

## Independent service contracts and composition

SDK 2.x supports cross-plugin typed services (see the `typed-service-plugin` template):

- Contract-carrier plugins declare an original pure-JDK API JAR through `pixiv.contract-api` and `pixiv.contract-sha256` (using `process-restart`). Providers export implementations through `serviceExports()`, while consumers declare dependencies in `serviceImports()` and inject `PluginServices`.
- Call `find(key)`, `require(key)`, `findAll(key)`, or lifecycle bindings `bind(keys, activation)` / `bindAll(keys, activation)` to obtain proxies bound to an exact publication.
- Check the upstream capability through the host API at the point of use and handle a missing capability or a rejected call within the operations that depend on it, so independent operations can continue.
- Use `sdk-tools.jar` to generate JSON Schema and remote-call adapters, and check binary compatibility:

```text
java -jar sdk-tools.jar schema <api-module> <classpath>
java -jar sdk-tools.jar remote <consumer-module> <classpath> example.one.Service example.two.Service
java -jar sdk-tools.jar contract-evolution <old-api.jar> <new-api.jar> <new-report.json>
```

Annotate large-integer record fields with `@ValueProperty(encoding = ValueEncoding.DECIMAL_STRING)`. `UUID`, `Instant`, `Duration`, `float` and `double` use the SDK's fixed lossless string encoding.

### Call a multimodal model

From version 1.1.0, the AI plugin offers text-and-image inference through the `multimodal-inference-contract` contract: text and images go in, text comes back. Inference uses the provider, model, credentials and proxy that the user saved on the "AI Models" page, so the consumer never handles the API key. Whether images are understood depends on the selected model; users can check with "Test image input".

AI plugin 1.1.0 supports host SDK 2.0. AI plugin 1.2.0 requires host SDK 2.1.

1. Take `lib/pixivdownload-multimodal-inference-api.jar` from the `multimodal-inference-contract` plugin package and compile against it as a `provided` dependency. Do not package it into your plugin.
2. Declare `plugin.dependencies=multimodal-inference-contract@>=1.0` in `plugin.properties`. A dependency on `ai` is not needed; your plugin still starts when the AI plugin is absent.
3. Return `KEY` from `serviceImports()`, inject `PluginServices`, and check the capability with `find` before each operation.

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

The example folds every failure into `null`; a real feature should show a different message for each status. `find` returns empty when the capability is absent. With several providers it throws `ServiceAccessException` (reason `AMBIGUOUS`); use `findAll` to choose one. After the provider is withdrawn, proxies already obtained throw `ServiceAccessException` and upload handles become invalid.

| Status | What to do |
| --- | --- |
| `NOT_CONFIGURED` | Ask the user to enable AI and enter a valid URL and model |
| `REJECTED` | Ask the user to check the key, image support of the model and content restrictions; do not retry automatically |
| `BUSY`, `RATE_LIMITED` | Retry later |
| `MEDIA_UNAVAILABLE` | Upload the image again |
| `LIMIT_EXCEEDED` | Shrink the images, reduce the text, or combine parts according to `capabilities()` |
| `CONFIG_CHANGED` | Pause the task until the user confirms |
| `INVALID_REQUEST` | Correct the request and make sure the image content matches the declared type |
| `UNSUPPORTED` | The current provider lacks this capability; use another input or provider |
| `FAILED` and unknown statuses | Treat as a failure; the request may have been billed |

Provider limits apply after the host has copied the request. When a copied request exceeds a limit from `capabilities()`, the provider returns `LIMIT_EXCEEDED` before contacting the model. The host separately shares a 1 MiB estimated copy budget, 16,384 value nodes and a depth limit of 32 between the arguments and the result. An input that exceeds those limits causes `ServiceAccessException` with reason `INVALID_VALUE` before the provider runs. A result that violates the copy contract can also cause `INVALID_VALUE`. Catch the exception at the operation boundary, report the reason separately from provider statuses and avoid automatic retries.

Content filtering and an explicit model refusal return `REJECTED`. An unfiltered reply with no usable text or with text above `maxReplyChars` returns `FAILED`. Use `status` to decide how to handle the failure. `detail` is a summary generated by the provider for immediate display.

Image input tests use a separate slot shared by the GUI and `POST /api/admin/ai/image-test`. While a test is running, the endpoint returns HTTP 200 with `success: false` and `code: "busy"` without contacting the model.

- Use `capabilities()` to read the provider’s limits. The AI plugin accepts JPEG, PNG and WebP, up to 6 MiB per image, 20 images and 12 MiB total per request. Each request can contain up to 256 messages, 2,048 parts and 131,072 UTF-16 code units of text. The plugin checks these limits before calling the model and reserves space for a reply of up to 262,144 code units. It runs up to two inferences at a time. Image handles expire after five idle minutes.
- **Calling**: `infer` is synchronous and may take several minutes, so do not call it while holding a lock or on a UI thread. An image handle can serve several requests until it is closed; close it in `finally`. Images are allowed only in user messages. `callType` is used only for logs: at most 64 characters of lowercase letters, digits, dots, underscores and hyphens.
- **Persistent tasks**: save `capabilities().fingerprint()` and pass it as `expectedFingerprint` when resuming. A changed URL or model returns `CONFIG_CHANGED`; replacing only the key has no effect.
- **User data**: images are sent to the model service the user configured, so the user should start such a feature explicitly.
- **Compatibility**: methods, statuses and record fields may be added within the same major version, and existing constructors are kept. A `switch` over statuses needs a `default` branch.

For SDK 2.1 or later, when a desktop action sends a credential to a configurable HTTP endpoint, declare the password mapping with `GuiConfigActionPayloadField.originScopedCredential(payloadPath, fieldKey, originFieldKey)` and include the same owner’s endpoint field as a string in the payload. With the password left blank, Swing and Compose reuse the saved credential only when the draft and saved addresses have the same scheme, host and effective port. An explicitly entered credential takes precedence.

An action with an invalid payload cannot make the host retire credentials. Saving or restoring an address with a different origin clears the old credential. Required-field checks use the values that will be available after saving. Older desktop providers show an upgrade notice and keep independent settings and actions available.

## Credentials and general operation verification without a GUI dependency

- **`PluginCredentials`**: plugins can declare sensitive keys under their owner prefix in `credentialKeys()` (at most 128 keys, 64 KiB per value, 1 MiB per batch; same-named GUI fields must be marked sensitive), then inject `PluginCredentials` for atomic `read`, `update` and `delete`.
- **HTTP Hooks**: provide an `OperationHook` Bean implementing `id()`, `definition()`, `generation()` and `invoke(...)`. The host discovers actual Spring mappings, including owner, methods, route templates and matching conditions. Ordinary and dynamic external controllers need no Hook annotations or Guard wrappers. Approved bindings select an endpoint or an explicitly configured endpoint group; `OperationEndpoint` is optional grouping metadata.
- **Bindings and discovery**: administrators read `/api/web/operation-hooks/catalog`, `definitions` and `configuration`. Preserve existing settings, send `{revision, settings}` to `prepare` under the same prefix, review targets, affected pages and permissions, then send `{plan, approvals}` to `publish`. Settings contain `groups` and `bindings`; each binding supplies `id/hook/operation/endpoint/phase/order/completion/configuration/fields`, selecting either `operation` or `endpoint`. `resolveTargets` and `getFormEndpoints(pageId, formId, actionId)` use one resolver. Handle undeclared, ambiguous, forbidden and unavailable results; discovery grants no invocation or binding permission.
- **Execution and data**: `BEFORE_INVOKE` returns `CONTINUE/REJECT/CHALLENGE` after host authentication, CSRF and admission, before the controller. Metadata is the default input. Approved `fields` allowlists enable bounded body, query and result extraction; credential fields are forbidden. Providers receive pure values, never servlet objects or business actions. `AFTER_COMPLETION` filters `SUCCEEDED/FAILED/BLOCKED/TIMED_OUT/CANCELLED` or `ALL`. Success means an HTTP status below 400; it does not establish domain success inside the body, transaction commit or background-task completion. SSE, downloads and asynchronous requests expose completion metadata without buffering the entire stream.
- **Challenges and lifecycle**: the host uses `POST /api/operation-hooks/prepare` and `X-Pixiv-Hook-Ticket` for preparation, publication checks and one-time consumption. Business DTOs need no proof fields; the framework does not blindly replay requests. Missing, failed or timed-out required before providers reject execution. After failures preserve the HTTP result without promising durable delivery. A timeout does not stop Java work: leases retain the exact generation until actual exit. Limits are 16 bindings and 128 form relations per page, 16 approved fields per binding, 64 active HTTP requests, 8 workers, 64 queued tasks, and 10 seconds each for cumulative before waiting and after waiting.
- **Diagnostics and local calls**: default English logs record correlation and invocation IDs, trusted plugin generation/publication, callback entry, binding source, handler/method/route template, phase and outcome. Proofs and request bodies are excluded. `OperationVerification` adapts interactive before Hooks. Keep `OperationGuard` for explicit local synchronous operations; do not call it again at the same HTTP entry. See [Operation CAPTCHA](/en/captcha) for verification components.

### Declare a fixed HTTP target with an annotation

SDK 2.x supports `@HttpHook` on a singleton `@Bean` method in the plugin child context without modifying the target Controller. The example below counts successful requests to the local health probe `GET /api/download/status` (note that this endpoint is a status probe, not a work-download completion event):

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

- **Method signature and limits**: callbacks must be `public` synchronous instance methods on a singleton Bean taking a single `OperationHook.Invocation` parameter (`BEFORE_INVOKE` returns `Decision`; `AFTER_COMPLETION` may return `void`; `@Async` or continuing work asynchronously after returning is unsupported). Each plugin may declare up to 16 interface or annotated Hooks in total; host logs record the callback class and method.
- **Target resolution**: `targetOwner`, `method` and `path` select a handler from the live route catalog; if multiple candidates share the same path, specify exact condition sets via `params`, `headers`, `consumes` and `produces` (empty lists leave that dimension unfiltered; missing or ambiguous targets cannot be approved, and all route aliases of the resolved handler share the binding).
- **Field extraction and interactive challenges**: plain annotated methods receive metadata only (with `{}` configuration). To read request/response fields, declare a configuration schema, attach resources or issue interactive challenges, implement `OperationHook` and annotate its `invoke` method with `@HttpHook` (keeping `id()` identical to the annotation `id`; declared `fields` still require administrator approval, sensitive-field filtering and budget checks). Dynamic bindings and page-editor bindings continue using the interface directly.
- **Administrator approval and API**: administrators preview and approve declarations under [Plugin management → Plugin details → HTTP Hook declarations](/en/plugin-management#approve-a-plugin39s-http-hook) (or call `GET /api/web/operation-hooks/declarations?provider=<pluginId>` and `POST /api/web/operation-hooks/declarations/prepare` with `{revision, provider, id, fingerprint, remove}`, then submit the resulting plan to `publish`; never reuse stale plans across catalog, plugin or revision changes).

## Ordinary slots and page components

Ordinary pages mount `data-ui-slot` through `PixivUiSlots.connect(...)` from `/js/pixiv-ui-slots.js`. Plugin modules call `registerModule(moduleUrl, mount)` and release DOM nodes, listeners and requests in `onCleanup`. For page editor components and editable pages, see [Page editor and plugin components](/en/page-editor#develop-third-party-plugin-components-and-integrate-pages).

## Maintain external projects and upgrade the SDK

### Local development

The SDK development package can build and start its matching host and complete official plugin set directly from IntelliJ IDEA (`Developer Mode`), VS Code (`Run Plugin` / `Debug Plugin`), Eclipse (`eclipse/Run Plugin.launch`) or the command line. Runtime data is isolated under the project's `.dev/` directory (the first run automatically downloads and verifies pinned runtime packages into `~/.cache/pixivdownloader-sdk/`):

```powershell
.\mvnw.cmd verify exec:exec@sdk-run
.\mvnw.cmd verify exec:exec@sdk-debug
.\mvnw.cmd exec:exec@sdk-stop
```

The default package is a thin PF4J `.jar` with `plugin.properties` at the root and no host-shared classes. For plugin-private third-party dependencies, use PF4J JAR-with-lib (private dependencies go in `lib/*.jar`). To upgrade the SDK, extract the new development package into a separate directory, update contracts and runtime manifests against the Javadoc, and verify start/stop, reload and task draining on the plugin management page.

## Submit market materials

After candidate CI passes for your SDK 2.0 plugin, choose the Java 25 build profile that matches the candidate package in the community submission wizard. The wizard itself still runs on JDK 17.

The community submission wizard accepts plugin icons, screenshots, external links, and multilingual `README`, release notes for the update and `CHANGELOG.md` (which can be extracted automatically by version headings such as `## [v1.2.0]`). All documents and images are signature-bound to the same version's Release. Clients display sanitized, statically isolated documents. See [Community repository submission instructions](https://github.com/Sywyar/PixivDownloader-community-plugins#投稿与版本管理).

### Revise an open submission

In the original plugin project, select **Revise an existing submission** in the community wizard. You can also select the matching PR under **Publish or update a plugin**. An open first submission or version update keeps its version number. If the source or license changed, push the source commit and wait for its candidate CI to pass. After you confirm the preview, the wizard adds a commit to the original branch and the review discussion stays on the same PR. If the push was interrupted, resume the saved session to check the result.

## Signing and distribution

After building `pixivdownload-plugin-signature` in the main repository, use `PluginSignatureTool` to manage Ed25519 keys and signatures (keep private keys outside the repository and build directories):

```powershell
# 1. Generate a key pair and export the public-key fingerprint
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool keygen --directory "C:\secure\keys"
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool public-key --public-key "C:\secure\keys\public-key.pem" --key-id example-2026 --out "public.json"

# 2. Sign the plugin package and repository manifest.json
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool artifact --artifact "plugin.jar" --plugin-id example-download --version 0.1.0 --key-id example-2026 --private-key "C:\secure\keys\private-key.pem" --out "plugin.jar.sig"
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool manifest --manifest "manifest.json" --repository-id example.plugins --key-id example-2026 --private-key "C:\secure\keys\private-key.pem" --out "manifest.json.sig"
```

A self-hosted plugin repository can publish `manifest.json` + `manifest.json.sig` (the `manifest-v1` protocol) or implement `paged-v2` endpoints. Provide a public HTTPS `repository.json` descriptor of at most 64 KiB for one-click import in desktop settings (supports `DIRECT_STRICT` or `GITHUB_RELEASES` network policies, `repository-update` rotation proofs and `plugin-revocations` revocation manifests).

To contribute SDK contracts or official-plugin fixes to the main repository, read [Main repository development](/en/development) first.
