package acceptance;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import top.sywyar.pixivdownload.PixivDownloadApplication;
import top.sywyar.pixivdownload.common.Utf8ConsoleStreams;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.plugin.api.web.page.PageCatalog;
import top.sywyar.pixivdownload.plugin.lifecycle.ClassifiedPluginLifecycleException;
import top.sywyar.pixivdownload.plugin.lifecycle.ExternalPluginContextManager;
import top.sywyar.pixivdownload.plugin.lifecycle.ExternalPluginLifecycleCoordinator;
import top.sywyar.pixivdownload.plugin.lifecycle.PluginLifecycleService;
import top.sywyar.pixivdownload.plugin.lifecycle.PluginLifecycleState;
import top.sywyar.pixivdownload.plugin.management.PluginManagementErrorCode;
import top.sywyar.pixivdownload.plugin.runtime.bootstrap.*;
import top.sywyar.pixivdownload.plugin.runtime.install.ExternalPluginInstaller;
import top.sywyar.pixivdownload.plugin.runtime.install.model.*;
import top.sywyar.pixivdownload.plugin.runtime.install.verify.*;
import top.sywyar.pixivdownload.plugin.signature.*;
import top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool;
import top.sywyar.pixivdownload.plugin.signature.internal.trust.SigningKeyFiles;
import top.sywyar.pixivdownload.setup.SetupService;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** 固定宿主产物上的独立插件安装、真实 HTTP 和浏览器验收，不把业务类放入宿主 classpath。 */
public final class PageEditorAcceptance {
    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults().build();
    private static Path root;
    private static final Map<Path, SignatureMetadata> signatures = new HashMap<>();

    public static void main(String[] args) throws Exception {
        Utf8ConsoleStreams.install();
        String group = args.length > 2 ? args[2] : "all";
        check(Set.of("all", "operations", "components", "custom", "captcha", "publication-recovery").contains(group),
                "known acceptance group");
        Path fixed = Path.of(args[0]); root = fixed.resolve("runtime"); Files.createDirectory(root);
        Path plugins = root.resolve("plugins"); Files.createDirectory(plugins);
        System.setProperty(RuntimeFiles.CONFIG_DIR_PROPERTY, root.resolve("config").toString());
        System.setProperty(RuntimeFiles.STATE_DIR_PROPERTY, root.resolve("state").toString());
        System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, root.resolve("data").toString());
        System.setProperty(RuntimeFiles.INSTANCE_DIR_PROPERTY, root.resolve("instance").toString());
        System.setProperty(RuntimeFiles.PLUGINS_DIR_PROPERTY, plugins.toString());
        System.setProperty("pixivdownload.plugin-dev.enabled", "false");
        PluginSignatureTool.main(new String[]{"keygen", "--directory", root.resolve("keys").toString()});
        var key = new TrustedPluginKey("page-test", SignatureMetadata.ED25519,
                SigningKeyFiles.publicKey(root.resolve("keys/public-key.pem")), TrustedPluginKey.State.ACTIVE,
                "Isolated page acceptance", "Isolated page acceptance", true);
        var verifier = new PluginSupplyChainVerifier(PluginTrustStores.of(List.of(key)));
        try (var installer = new ExternalPluginInstaller(plugins, PluginPackageLimits.defaults(), verifier)) {
            check(installer.recoverPendingTransactions().safeToScan(), "initial recovery");
            for (String id : List.of("database-sqlite", "download-workbench", "page-editor", "multimodal-inference-contract", "ai", "tts", "novel-translation-contract", "novel", "translation"))
                install(installer, fixed.resolve(id + ".jar"), true);
            install(installer, fixed.resolve("fixture/page-checklist-contract.jar"), false);
        }
        new top.sywyar.pixivdownload.gui.config.PropertiesConfigFileEditor(RuntimeFiles.resolvePluginConfigPath("ai", "properties"))
                .writeAll(Map.of("ai.enabled", "true", "ai.base-url", "http://127.0.0.1:9", "ai.model", "fixture-model"));
        new top.sywyar.pixivdownload.config.credential.PluginCredentialStore().update("ai", Map.of("ai.api-key", "neutral-browser-key"));
        var app = new SpringApplication(PixivDownloadApplication.class);
        app.addInitializers(context -> {
            var session = PluginBootstrapSession.createContext(plugins, PluginEnabledSnapshot.empty(), ignored -> verifier);
            session.start(); session.releaseStartupSnapshot();
            context.getBeanFactory().registerSingleton("pluginBootstrapSessionHandoff", new PluginBootstrapSessionHandoff(session));
            context.addApplicationListener(event -> {
                if (event instanceof org.springframework.context.event.ContextRefreshedEvent refreshed
                        && refreshed.getApplicationContext() == context) session.updateVerifierResolver(ignored -> verifier);
            });
        });
        try (HTTP; ConfigurableApplicationContext context = app.run("--server.port=0", "--server.address=127.0.0.1",
                "--setup.browser.auto-open=false", "--update.auto-check=false", "--plugin-catalog.enabled=false",
                "--spring.main.banner-mode=off")) {
            context.getBean(SetupService.class).init("acceptance", "Isolated-page-password-2026", "solo");
            int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
            String origin = "http://127.0.0.1:" + port;
            var login = request(origin, "/api/auth/login", "{\"username\":\"acceptance\",\"password\":\"Isolated-page-password-2026\"}", null);
            check(login.statusCode() == 200, "login");
            String cookie = login.headers().allValues("set-cookie").stream().filter(value -> value.startsWith("pixiv_session="))
                    .findFirst().orElseThrow().split(";")[0];
            if (args.length > 2 && args[2].equals("captcha")) {
                CaptchaAcceptance.verify(context, origin, cookie, fixed,
                        Path.of(args[1]).resolveSibling("captcha-browser.mjs").toString());
                return;
            }
            if (args.length > 2 && args[2].equals("publication-recovery")) {
                browser(args[1], origin, cookie, "publication-recovery", fixed);
                return;
            }
            if (group.equals("operations")) {
                OperationFormsAcceptance.verify(context, origin, cookie,
                        Path.of(args[1]).resolveSibling("operation-browser.mjs").toString(), fixed);
                installChecklist(context.getBean(ExternalPluginLifecycleCoordinator.class), fixed);
                OperationFormsAcceptance.verifyPresentationWithdrawal(context, origin, cookie);
                OperationFormsAcceptance.verifyAccessForms(context, origin, cookie,
                        Path.of(args[1]).resolveSibling("access-browser.mjs").toString(), fixed);
                System.out.println("PAGE_EDITOR_GROUP_OPERATIONS_PASSED");
                return;
            }
            if (group.equals("custom")) {
                verifyCustomComponents(context, origin, cookie, args[1], fixed);
                System.out.println("PAGE_EDITOR_GROUP_CUSTOM_PASSED");
                return;
            }
            var aiStatus = request(origin, "/api/admin/ai/status", null, cookie);
            check(aiStatus.statusCode() == 200 && JSON.readTree(aiStatus.body()).path("configured").asBoolean(),
                    "isolated AI fixture configured without external requests");
            var translationStatus = request(origin, "/api/translation/status", null, cookie);
            check(translationStatus.statusCode() == 200 && JSON.readTree(translationStatus.body()).path("configured").asBoolean(),
                    "translation service has the actual content provider and configured engine");
            var contexts = context.getBean(ExternalPluginContextManager.class);
            check(contexts.contextFor("page-editor").isPresent(), "page editor started");
            check(request(origin, "/api/page-editor/catalog", null, null).statusCode() == 401, "anonymous catalog rejected");
            check(request(origin, "/api/page-editor/documents/core:login", null, null).statusCode() == 401, "anonymous draft rejected");
            String cssPath = "/api/page-editor/styles/parse";
            String declarations = "{\"css\":\"padding: 16px;\"}";
            check(request(origin, cssPath, declarations, null).statusCode() == 401, "anonymous CSS validation rejected");
            check(request(origin, cssPath, declarations, cookie).statusCode() == 200, "administrator CSS validation");
            check(request(origin, cssPath, "{\"css\":\"position:fixed\"}", cookie).statusCode() == 422, "unsupported CSS rejected on server");
            var crossSite = HttpRequest.newBuilder(URI.create(origin + cssPath)).header("Cookie", cookie)
                    .header("Origin", "https://example.test").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(declarations)).build();
            check(HTTP.send(crossSite, HttpResponse.BodyHandlers.ofString()).statusCode() == 403, "CSS validation enforces CSRF");
            check(request(origin, "/api/web/page-publications/core:login", null, null).statusCode() == 404, "no publication");
            if (group.equals("all")) OperationFormsAcceptance.verify(context, origin, cookie,
                    Path.of(args[1]).resolveSibling("operation-browser.mjs").toString(), fixed);
            browser(args[1], origin, cookie, "unchanged", fixed);
            check(request(origin, "/api/web/page-publications/core:login", null, null).statusCode() == 404, "unchanged publication uses owner default");
            Path incompleteFile = root.resolve("data/page-editor/pages/core_login.json");
            byte[] completeState = Files.readAllBytes(incompleteFile);
            try {
                var incomplete = JSON.readTree(completeState);
                var wrapper = (tools.jackson.databind.node.ObjectNode) incomplete.path("draft").path("project")
                        .path("pages").get(0).path("frames").get(0).path("component");
                wrapper.putArray("components").addObject().put("type", "page-region").put("region", "authentication");
                byte[] damaged = JSON.writeValueAsBytes(incomplete);
                Files.write(incompleteFile, damaged);
                browser(args[1], origin, cookie, "incomplete", fixed);
                check(Arrays.equals(damaged, Files.readAllBytes(incompleteFile)), "recovery preview never rewrites the saved draft");
            } finally { Files.write(incompleteFile, completeState); }
            var catalog = context.getBean(PageCatalog.class);
            check(fixtureComponents(catalog).isEmpty(), "fixed editor has no knowledge of fixture");
            var coordinator = context.getBean(ExternalPluginLifecycleCoordinator.class);
            try (var live = startBrowser(args[1], origin, cookie, "live", fixed)) {
                live.awaitSignal(fixed.resolve("live-ready"));
                installChecklist(coordinator, fixed);
                check(fixtureComponents(catalog).size() == 1, "component discovered");
                live.awaitSignal(fixed.resolve("live-discovered"));
                coordinator.stop("page-checklist");
                live.awaitSignal(fixed.resolve("live-withdrawn"));
                coordinator.start("page-checklist");
                live.awaitSuccess(300);
            }
            if (group.equals("all")) OperationFormsAcceptance.verifyPresentationWithdrawal(context, origin, cookie);
            try (var slots = startBrowser(Path.of(args[1]).resolveSibling("ui-slot-browser.mjs").toString(), origin, cookie, "slots", fixed)) {
                slots.awaitSignal(fixed.resolve("slots-ready"));
                coordinator.stop("page-checklist");
                slots.awaitSignal(fixed.resolve("slots-withdrawn"));
                coordinator.start("page-checklist");
                slots.awaitSuccess(300);
            }
            try (var officialSlots = startBrowser(Path.of(args[1]).resolveSibling("official-slot-browser.mjs").toString(),
                    origin, cookie, "official", fixed)) {
                officialSlots.awaitSignal(fixed.resolve("official-slots-loading"));
                var processRestartProviders = List.of("translation", "tts");
                for (String id : processRestartProviders) {
                    try {
                        coordinator.stop(id);
                        throw new AssertionError("Hot stop accepted for " + id);
                    } catch (ClassifiedPluginLifecycleException refused) {
                        check(refused.code() == PluginManagementErrorCode.RESTART_REQUIRED_PLUGIN, "process restart required for " + id);
                    }
                }
                // 保持浏览器会话，直接模拟宿主撤回并恢复服务贡献。
                var services = context.getBean(PluginLifecycleService.class);
                processRestartProviders.forEach(services::stop);
                officialSlots.awaitSignal(fixed.resolve("official-slots-withdrawn"));
                processRestartProviders.forEach(services::start);
                officialSlots.awaitSuccess(300);
            }
            String oldPublication = fixtureComponents(catalog).get(0).publication();
            browser(args[1], origin, cookie, "active", fixed);
            var publicView = request(origin, "/api/web/page-publications/core:login", null, null);
            check(publicView.statusCode() == 200 && !publicView.body().contains("propertiesModuleUrl")
                    && !publicView.body().contains("\"configurationSchema\"") && !publicView.body().contains("\"draft\""), "public projection only");
            var publicPorts = JSON.readTree(publicView.body()).findValues("inputs");
            check(!publicPorts.isEmpty() && publicPorts.stream().allMatch(ports -> ports.isArray()
                    && ports.path(0).path("contractId").isString() && ports.path(0).path("schema").isString()),
                    "public ports carry only their explicit value contracts");
            var head = HTTP.send(HttpRequest.newBuilder(URI.create(origin + "/api/web/page-publications/core:login"))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            check(head.statusCode() == 200 && head.body().isEmpty(), "publication liveness does not download the document");
            var original = request(origin, "/api/page-editor/documents/core:login", null, cookie);
            var state = JSON.readTree(original.body());
            var unsafe = state.path("draft").deepCopy();
            ((tools.jackson.databind.node.ObjectNode) unsafe.path("project")).put("scripts", "alert(1)");
            var invalid = JSON.createObjectNode().put("revision", state.path("revision").asLong()); invalid.set("document", unsafe);
            check(request(origin, "/api/page-editor/documents/core:login/save", invalid.toString(), cookie).statusCode() == 422, "engine script rejected");
            var prepared = request(origin, "/api/page-editor/documents/core:login/prepare",
                    JSON.createObjectNode().put("revision", state.path("revision").asLong()).put("restoring", false).toString(), cookie);
            check(prepared.statusCode() == 200, "publication prepared");
            var plan = JSON.readTree(prepared.body());
            var stalePublish = JSON.createObjectNode().put("revision", 0);
            stalePublish.putObject("decision").put("revision", plan.path("revision").asLong())
                    .put("fingerprint", plan.path("fingerprint").asString()).set("approvals", plan.path("permissions"));
            check(request(origin, "/api/page-editor/documents/core:login/publish", stalePublish.toString(), cookie).statusCode() == 409, "concurrent publish rejected");
            check(request(origin, "/api/page-editor/documents/core:login", null, cookie).body().equals(original.body()), "failed changes preserve document");
            var componentClass = contexts.contextFor("page-checklist").orElseThrow().getClassLoader()
                    .loadClass("example.pages.plugin.ChecklistPlugin");
            Path snapshot = Path.of(componentClass.getProtectionDomain().getCodeSource().getLocation().toURI());
            coordinator.stop("page-checklist");
            coordinator.unload("page-checklist");
            check(!Files.exists(snapshot), "unload releases the served artifact snapshot");
            check(fixtureComponents(catalog).isEmpty(), "withdrawn catalog");
            check(request(origin, "/api/web/page-publications/core:login", null, null).statusCode() == 503, "missing component refuses publication");
            browser(args[1], origin, cookie, "missing", fixed);
            coordinator.load("page-checklist");
            coordinator.start("page-checklist");
            check(!fixtureComponents(catalog).get(0).publication().equals(oldPublication), "new publication after start");
            var stale = HTTP.send(HttpRequest.newBuilder(URI.create(origin + "/page-checklist/render/component.mjs?pagePublication=" + oldPublication))
                    .header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
            check(stale.statusCode() == 409, "old module publication rejected");
            browser(args[1], origin, cookie, "restored", fixed);
            Path pageFile = root.resolve("data/page-editor/pages/core_login.json");
            byte[] savedPage = Files.readAllBytes(pageFile);
            try {
                Files.writeString(pageFile, "{broken", java.nio.charset.StandardCharsets.UTF_8);
                check(request(origin, "/api/web/page-publications/core:login", null, null).statusCode() == 200, "corrupt draft cannot change the formal publication");
            } finally { Files.write(pageFile, savedPage); }
            Path commit = RuntimeFiles.webPublicationDirectory().resolve("current.json");
            byte[] savedCommit = Files.readAllBytes(commit);
            try {
                Files.writeString(commit, "{broken", java.nio.charset.StandardCharsets.UTF_8);
                check(request(origin, "/api/web/page-publications/core:login", null, null).statusCode() == 503, "corrupt formal publication rejected");
                browser(args[1], origin, cookie, "corrupt", fixed);
                var refused = request(origin, "/api/auth/login", "{\"username\":\"acceptance\",\"password\":\"Isolated-page-password-2026\"}", null);
                check(refused.statusCode() == 503, "corrupt publication must reject login with 503, got " + refused.statusCode());
                check(refused.headers().allValues("Set-Cookie").stream().noneMatch(value -> value.startsWith("pixiv_session=")),
                        "corrupt publication must not issue a session cookie");
            } finally { Files.write(commit, savedCommit); }
            verifyDrain(context, origin, cookie);
            coordinator.start("page-checklist");
            coordinator.stop("page-editor");
            check(request(origin, "/api/web/page-publications/core:login", null, null).statusCode() == 200, "editor absence retains the formal publication");
            browser(args[1], origin, cookie, "restored", fixed);
            coordinator.start("page-editor");
            if (group.equals("all")) {
                verifyCustomComponents(context, origin, cookie, args[1], fixed);
                // 合并运行还提交了默认与损坏页面的登录请求。保留真实限流窗口，让接下来的预检和提交都能到达 Hook。
                Thread.sleep(60_000 - System.currentTimeMillis() % 60_000);
                OperationFormsAcceptance.verifyAccessForms(context, origin, cookie, Path.of(args[1]).resolveSibling("access-browser.mjs").toString(), fixed);
                System.out.println("PAGE_EDITOR_SIGNED_INSTALL_HTTP_BROWSER_LIFECYCLE_PASSED");
            } else System.out.println("PAGE_EDITOR_GROUP_COMPONENTS_PASSED");
        }
    }

    private static void installChecklist(ExternalPluginLifecycleCoordinator coordinator, Path fixed) throws Exception {
        Path sample = fixed.resolve("fixture/page-checklist.jar");
        var pending = coordinator.installOrUpdate(sample, false, origin(sample, false, null));
        check(pending.installResult().outcome() == PluginInstallOutcome.TRUST_CONFIRMATION_REQUIRED, "independent plugin needs trust");
        var active = coordinator.installOrUpdate(sample, false, origin(sample, false, pending.installResult().trustRequirement().artifactSha256()));
        check(active.activated(), "independent plugin activated: " + active);
    }

    private static void verifyCustomComponents(ConfigurableApplicationContext context, String origin, String cookie,
                                               String browser, Path fixed) throws Exception {
        var coordinator = context.getBean(ExternalPluginLifecycleCoordinator.class);
        browser(browser, origin, cookie, "custom", fixed);
        coordinator.stop("page-editor");
        coordinator.start("page-editor");
        browser(browser, origin, cookie, "custom-restarted", fixed);
        var store = context.getBean(top.sywyar.pixivdownload.plugin.web.page.WebPublicationStore.class);
        var published = store.snapshot();
        coordinator.stop("page-editor");
        check(store.snapshot().equals(published), "editor withdrawal preserves the complete formal state");
        check(request(origin, "/api/web/page-publications/core:login", null, null).statusCode() == 503, "withdrawn custom component refuses presentation");
        browser(browser, origin, cookie, "default", fixed);
        coordinator.start("page-editor");
        browser(browser, origin, cookie, "publication-recovery", fixed);
    }

    private static List<PageCatalog.AvailableComponent> fixtureComponents(PageCatalog catalog) {
        return catalog.components().stream().filter(component -> component.definition().type().equals("page-checklist:list")).toList();
    }

    private static void verifyDrain(ConfigurableApplicationContext context,
                                    String origin, String cookie) throws Exception {
        var child = context.getBean(ExternalPluginContextManager.class).contextFor("page-checklist").orElseThrow();
        Class<?> control = child.getClassLoader().loadClass("example.pages.plugin.ChecklistPlugin");
        String identity;
        try (var input = child.getClassLoader().getResourceAsStream("META-INF/pixivdownload/schema/example.pages.contract.Checklist.remote.json")) {
            identity = JSON.readTree(input).path("identity").asText();
        }
        String publication = fixtureComponents(context.getBean(PageCatalog.class)).get(0).publication();
        var failed = HTTP.send(HttpRequest.newBuilder(URI.create(origin + "/api/page-checklist/verify"))
                .header("Origin", origin).header("Cookie", cookie).header("Content-Type", "application/json")
                .header("X-Pixiv-Contract", identity).header("X-Pixiv-Page-Publication", publication)
                .POST(HttpRequest.BodyPublishers.ofString("{\"title\":\"__fail\",\"items\":[]}")).build(), HttpResponse.BodyHandlers.ofString());
        check(failed.statusCode() >= 400, "ordinary business failure is not success");
        var entered = (CountDownLatch) control.getField("entered").get(null);
        var release = (CountDownLatch) control.getField("release").get(null);
        var call = HTTP.sendAsync(HttpRequest.newBuilder(URI.create(origin + "/api/page-checklist/verify"))
                .header("Origin", origin).header("Cookie", cookie).header("Content-Type", "application/json")
                .header("X-Pixiv-Contract", identity).header("X-Pixiv-Page-Publication", publication)
                .POST(HttpRequest.BodyPublishers.ofString("{\"title\":\"__block\",\"items\":[]}")).build(), HttpResponse.BodyHandlers.ofString());
        stopDuringCall(context, "page-checklist", entered, release, () -> {
            check(child.isActive(), "in-flight business call retains owner");
            check(call.cancel(true), "client cancelled an outstanding request");
            check(child.isActive(), "client cancellation does not fake server drain");
        });
        check(!child.isActive(), "owner closes after operation exits");
    }

    static void stopDuringCall(ConfigurableApplicationContext context, String owner, CountDownLatch entered,
                               CountDownLatch release, Runnable verify) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> stopping;
            try {
                var coordinator = context.getBean(ExternalPluginLifecycleCoordinator.class);
                var states = context.getBean(PluginLifecycleState.class);
                check(entered.await(5, TimeUnit.SECONDS), owner + " business operation entered");
                check(states.acceptsNewRequests(owner), owner + " serving before stop");
                stopping = executor.submit(() -> coordinator.stop(owner));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (states.acceptsNewRequests(owner) && !stopping.isDone() && System.nanoTime() < deadline) Thread.sleep(10);
                check(!states.acceptsNewRequests(owner), owner + " closed admission");
                verify.run();
                check(!stopping.isDone(), owner + " must wait for the active operation");
            } finally { release.countDown(); }
            stopping.get(10, TimeUnit.SECONDS);
        }
    }

    static void browser(String script, String origin, String cookie, String phase, Path fixed) throws Exception {
        try (var browser = startBrowser(script, origin, cookie, phase, fixed)) {
            browser.awaitSuccess(300);
        }
    }

    private static AcceptanceProcess startBrowser(String script, String origin, String cookie, String phase, Path fixed) throws Exception {
        var builder = new ProcessBuilder("node", script, phase, fixed.toString());
        builder.environment().put("PAGE_ORIGIN", origin); builder.environment().put("PAGE_COOKIE", cookie);
        return AcceptanceProcess.start("Browser " + phase, builder.inheritIO());
    }

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static volatile String hookCookie = "";
    static HttpResponse<String> request(String origin, String path, String body, String cookie) throws Exception {
        return hookRequest(origin, path, body, cookie, "");
    }
    static HttpResponse<String> hookRequest(String origin, String path, String body, String cookie, String ticket) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(origin + path)).header("Accept-Language", "en-US");
        String cookies = java.util.stream.Stream.of(cookie, hookCookie).filter(value -> value != null && !value.isEmpty())
                .collect(java.util.stream.Collectors.joining("; "));
        if (!cookies.isEmpty()) request.header("Cookie", cookies);
        if (!ticket.isEmpty()) request.header("X-Pixiv-Hook-Ticket", ticket);
        if (body == null) request.GET();
        else request.header("Origin", origin).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        var result = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        result.headers().allValues("Set-Cookie").stream().filter(value -> value.startsWith("pixiv_hook_client="))
                .findFirst().ifPresent(value -> hookCookie = value.split(";", 2)[0]);
        return result;
    }
    static PluginPackageOrigin origin(Path jar, boolean official, String confirmation) throws Exception {
        SignatureMetadata signature = signatures.get(jar);
        if (signature == null) {
            var descriptor = PluginPackageReader.inspect(jar).descriptor(); Path out = root.resolve(descriptor.id() + ".sig");
            PluginSignatureTool.main(new String[]{"artifact", "--artifact", jar.toString(), "--plugin-id", descriptor.id(),
                    "--version", descriptor.version(), "--key-id", "page-test", "--private-key", root.resolve("keys/private-key.pem").toString(), "--out", out.toString()});
            signature = JSON.readValue(out.toFile(), SignatureMetadata.class); signatures.put(jar, signature);
        }
        return PluginPackageOrigin.forTrustedCatalog("isolated-pages", official, Files.size(jar),
                PluginPackageIntegrity.sha256Hex(jar), signature, Map.of(), confirmation);
    }
    private static void install(ExternalPluginInstaller installer, Path jar, boolean official) throws Exception {
        var pending = installer.prepareTransaction(jar, false, origin(jar, official, null));
        if (pending.result().outcome() == PluginInstallOutcome.TRUST_CONFIRMATION_REQUIRED)
            pending = installer.prepareTransaction(jar, false, origin(jar, official, pending.result().trustRequirement().artifactSha256()));
        check(pending.readyToCommit(), "install ready: " + pending.result());
        var committed = installer.commitTransaction(pending); installer.verifyCommittedTarget(committed);
        installer.markActivated(committed); installer.completeTransaction(committed);
    }
    static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
