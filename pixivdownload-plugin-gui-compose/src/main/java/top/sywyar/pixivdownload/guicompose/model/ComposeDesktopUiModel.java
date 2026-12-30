package top.sywyar.pixivdownload.guicompose.model;

import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiPluginSnapshot;

import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiHost;

import top.sywyar.pixivdownload.guicompose.model.DesktopUiEventProtocol.EventEndpoint;
import top.sywyar.pixivdownload.guicompose.model.DesktopUiEventProtocol.InteractionSignature;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiIcon;
import top.sywyar.pixivdownload.guicompose.model.DesktopUiModel;
import top.sywyar.pixivdownload.guicompose.model.DesktopUiSnapshot;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiDocument;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.TextStyle;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.TextToken;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static top.sywyar.pixivdownload.guicompose.model.GuiActionResponseSafety.sanitizeActionText;
import static top.sywyar.pixivdownload.guicompose.model.DesktopUiNodes.*;

/**
 * Compose 插件拥有的完整桌面文档与事件分派器。
 */
public final class ComposeDesktopUiModel implements DesktopUiModel, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ComposeDesktopUiModel.class);
    private final int serverPort;
    private final String rootFolder;
    private final String selectedProviderId;
    private final DesktopUiHost host;
    private final DesktopToolsController tools;
    private final DesktopMediaToolsController mediaTools;
    private final DesktopFileImportController fileImports;
    private final DesktopLocalImportController localImports;
    final DesktopImportPresetEditor importPresets;
    private final DesktopOnboardingController onboarding;
    private final DesktopStatusController statusController;
    final DesktopNavigationView navigation;
    private final DesktopPluginStatusController pluginStatus;
    private final DesktopSecurityController security;
    private final DesktopAboutView aboutView;
    private final DesktopControlCenterView controlCenterView;
    private final DesktopDirectoryMigrationController directoryMigration;
    private final DesktopConfigurationController configuration;
    final DesktopDirectorySuggestionController directorySuggestions;
    private final Supplier<List<DesktopUiPluginSnapshot>> pluginSources;
    private final ExecutorService worker = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "desktop-ui-model");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<String, String> formValues = new ConcurrentHashMap<>();
    private final List<Consumer<DesktopUiSnapshot>> snapshotListeners = new CopyOnWriteArrayList<>();
    private volatile Map<String, Consumer<List<String>>> selectionBindings = Map.of();
    private volatile Map<String, Runnable> actions = Map.of();
    private volatile Map<String, EventEndpoint> eventEndpoints = Map.of();
    private Map<String, InteractionSignature> interactionSignatures = Map.of();
    private Map<String, ActionScope> actionScopes = Map.of();
    private final Map<DesktopUiNode, Map<String, EventEndpoint>> pageEventIndexes = new IdentityHashMap<>();
    private StablePages stablePages;

    private record StablePages(
            DesktopUiDocument.Page security,
            DesktopUiDocument.Page about,
            Map<String, Runnable> actions,
            List<DesktopUiNode.AboutFact> facts
    ) {}

    private record ActionScope(
            Object owner,
            List<DesktopUiDocument.Dialog> dialogs,
            List<DesktopUiPluginSnapshot.Fingerprint> sources,
            long revision
    ) {}
    private long interactionRevisionSequence;
    private volatile DesktopUiSnapshot snapshot;
    private java.util.UUID requestedBackfill;
    private volatile DesktopUiHost.BackendSnapshot backend;
    volatile String statusNotice = "";
    private volatile long backendStateChangedAt = System.currentTimeMillis();
    private volatile boolean busy;
    private volatile DialogState dialogState;
    private volatile AutoCloseable backendSubscription;
    private volatile List<DesktopUiPluginSnapshot> rebuildSources;
    private volatile List<DesktopUiPluginSnapshot.Fingerprint> documentSourceFingerprints = List.of();
    private volatile Locale documentLocale;
    private volatile boolean closed;

    public ComposeDesktopUiModel(
            int serverPort,
            String rootFolder,
            Path configPath,
            String selectedProviderId,
            DesktopUiHost host,
            Supplier<List<DesktopUiPluginSnapshot>> pluginSources
    ) {
        this.serverPort = serverPort;
        this.rootFolder = Objects.requireNonNull(rootFolder, "rootFolder");
        Objects.requireNonNull(configPath, "configPath");
        this.selectedProviderId = Objects.requireNonNull(selectedProviderId, "selectedProviderId");
        this.host = Objects.requireNonNull(host, "host");
        this.mediaTools = new DesktopMediaToolsController(this, host);
        this.fileImports = new DesktopFileImportController(this, host);
        this.localImports = new DesktopLocalImportController(this, host);
        this.importPresets = new DesktopImportPresetEditor(this, host);
        this.tools = new DesktopToolsController(
                this,
                host,
                rootFolder,
                formValues
        );
        this.pluginSources = Objects.requireNonNull(pluginSources, "pluginSources");
        this.configuration = new DesktopConfigurationController(
                this,
                host,
                configPath,
                formValues
        );
        this.backend = host.backendSnapshot();
        this.directorySuggestions = new DesktopDirectorySuggestionController(this, host, formValues);
        this.onboarding = new DesktopOnboardingController(
                this,
                host,
                rootFolder,
                formValues
        );
        this.statusController = new DesktopStatusController(
                this,
                host,
                rootFolder,
                formValues
        );
        this.navigation = new DesktopNavigationView(this, host, statusController);
        this.pluginStatus = new DesktopPluginStatusController(this, host);
        this.security = new DesktopSecurityController(
                this,
                host,
                formValues,
                serverPort
        );
        this.aboutView = new DesktopAboutView(
                this,
                host,
                statusController
        );
        this.controlCenterView = new DesktopControlCenterView(this, host, rootFolder);
        this.directoryMigration = new DesktopDirectoryMigrationController(
                this,
                host,
                formValues
        );
        configuration.load();
        rebuild();
        try {
            backendSubscription = host.subscribeBackend(snapshot -> {
                DesktopUiHost.BackendState previousState = backend.state();
                if (snapshot.state() != previousState)
                    backendStateChangedAt = System.currentTimeMillis();
                backend = snapshot;
                if (snapshot.state() != previousState) {
                    executeAsync(() -> {
                        configuration.database.refresh();
                        rebuild();
                    });
                }
                if (snapshot.state() != DesktopUiHost.BackendState.RUNNING) {
                    statusController.resetConnection();
                }
                if (snapshot.state() == DesktopUiHost.BackendState.RUNNING && previousState != DesktopUiHost.BackendState.RUNNING) {
                    executeAsync(() -> {
                        statusController.refreshSnapshot();
                        onboarding.refreshState();
                        pluginStatus.load();
                        rebuild();
                    });
                } else {
                    rebuild();
                }
            });
        } catch (RuntimeException ignored) {
            backendSubscription = null;
        }
        statusController.refresh();
        statusController.startPolling();
        tools.startPolling();
        statusController.updates.scheduleInitialUpdateLookup();
        directoryMigration.scheduleSymbolicOrphanCheck();
    }

    void leaveMediaTools() {
        statusController.leaveFfmpeg();
        mediaTools.leave();
        rebuild();
    }

    @Override
    public DesktopUiSnapshot snapshot() {
        return snapshot;
    }

    /**
     * 订阅实际发布的桌面快照；注册后立即投递当前值，回调应快速返回。
     *
     * @param listener 快照监听器
     * @return 用于取消订阅的句柄
     */
    public synchronized AutoCloseable subscribeSnapshots(Consumer<DesktopUiSnapshot> listener) {
        Consumer<DesktopUiSnapshot> value = Objects.requireNonNull(listener, "listener");
        if (closed) return () -> {};
        snapshotListeners.add(value);
        notifySnapshotListener(value, snapshot);
        return () -> snapshotListeners.remove(value);
    }

    public void dispatch(DesktopUiSnapshot observed, DesktopUiNode.Event event) {
        Objects.requireNonNull(observed, "observed");
        DesktopUiNode.Event value = Objects.requireNonNull(event, "event");
        Long interactionRevision = observed.interactionRevisions().get(value.nodeId());
        if (value.type() == DesktopUiNode.EventType.ACTIVATE && interactionRevision == null) {
            dispatch(value.atRevision(observed.revision()));
            return;
        }
        if (interactionRevision == null) {
            throw new IllegalArgumentException(
                    "snapshot has no interaction revision for node " + value.nodeId());
        }
        dispatch(value.atRevisions(observed.revision(), interactionRevision));
    }

    public void dispatch(long documentRevision, DesktopUiNode.Event event) {
        DesktopUiNode.Event value = Objects.requireNonNull(event, "event");
        if (value.type() != DesktopUiNode.EventType.ACTIVATE) {
            throw new IllegalArgumentException(
                    "value event must be stamped from a desktop UI snapshot");
        }
        dispatch(value.atRevision(documentRevision));
    }

    @Override
    public synchronized void dispatch(DesktopUiNode.Event event) {
        Objects.requireNonNull(event, "event");
        if (closed) return;
        DesktopUiSnapshot currentSnapshot = snapshot;
        EventEndpoint endpoint = eventEndpoints.get(event.nodeId());
        if (event.type() == DesktopUiNode.EventType.ACTIVATE && event.interactionRevision() < 0L) {
            if (event.documentRevision() != currentSnapshot.revision()) {
                LOG.warn(
                        "Ignored stale desktop UI event (nodeId={}, type={}, reason=stale-document)",
                        event.nodeId(),
                        event.type()
                );
                return;
            }
        } else {
            Long currentInteractionRevision = currentSnapshot.interactionRevisions().get(event.nodeId());
            if (currentInteractionRevision == null || event.interactionRevision() != currentInteractionRevision) {
                LOG.warn(
                        "Ignored stale desktop UI event (nodeId={}, type={}, reason=stale-interaction)",
                        event.nodeId(),
                        event.type()
                );
                return;
            }
        }
        String rejection = DesktopUiEventProtocol.validate(endpoint, event);
        if (rejection != null) {
            LOG.warn(
                    "Ignored invalid desktop UI event (nodeId={}, type={}, reason={})",
                    event.nodeId(),
                    event.type(),
                    rejection
            );
            return;
        }
        String targetId = endpoint.targetId();
        if (event.type() == DesktopUiNode.EventType.ACTIVATE) {
            Runnable action = actions.get(targetId);
            if (action != null) action.run();
            return;
        }
        String value = event.value().values().stream().findFirst().orElse("");
        if (importPresets.accept(targetId, value) || localImports.accept(targetId, value) || fileImports.accept(targetId, value) || mediaTools.accept(targetId, value)) {
            rebuild();
            return;
        }
        if (configuration.acceptField(targetId, value)) {
            rebuild();
            return;
        }
        Consumer<List<String>> selection = selectionBindings.get(targetId);
        if (selection != null) {
            acceptSelection(selection, endpoint.node(), event.value());
            rebuild();
            return;
        }
        if (configuration.acceptForm(targetId, value)) {
            rebuild();
            return;
        }
        formValues.put(targetId, value);
        switch (targetId) {
            case "security.current", "security.new", "security.confirm",
                    "security.https", "security.domain", "security.port",
                    "security.certificate", "security.private-key" -> security.inputChanged();
            case "welcome.username", "welcome.password" -> onboarding.credentialsChanged();
            case "welcome.proxy.enabled", "welcome.proxy.host", "welcome.proxy.port" -> onboarding.proxyChanged();
            case "folder.selected" -> tools.selectFolder(value);
            default -> {
            }
        }
        rebuild();
    }

    static void acceptSelection(
            Consumer<List<String>> selection,
            DesktopUiNode node,
            DesktopUiNode.Value value
    ) {
        if (value.kind() != DesktopUiNode.ValueKind.MULTI_SELECTION) {
            selection.accept(value.values());
            return;
        }
        Set<String> selected = Set.copyOf(value.values());
        if (node instanceof DesktopUiNode.Choice choice) {
            selection.accept(choice.options().stream().map(DesktopUiNode.Option::id).filter(selected::contains).toList());
        } else if (node instanceof DesktopUiNode.Table table) {
            selection.accept(table.rows().stream().map(DesktopUiNode.TableRow::id).filter(selected::contains).toList());
        } else if (node instanceof DesktopUiNode.Tree tree) {
            List<String> ordered = new ArrayList<>();
            DesktopUiEventProtocol.collectTreeItemIds(tree.items(), ordered);
            selection.accept(ordered.stream().filter(selected::contains).toList());
        } else {
            throw new IllegalArgumentException("selection binding requires a selectable node");
        }
    }

    synchronized void rebuild() {
        rebuild(false);
    }

    synchronized void rebuildStatus() {
        rebuild(true);
    }

    private void rebuild(boolean statusOnly) {
        if (closed) return;
        DesktopUiSnapshot published = null;
        List<DesktopUiPluginSnapshot> previousSources = rebuildSources;
        rebuildSources = loadCurrentSources();
        List<DesktopUiPluginSnapshot.Fingerprint> sourceFingerprints = rebuildSources.stream().map(
                DesktopUiPluginSnapshot::fingerprint).toList();
        boolean sourcesChanged = !sourceFingerprints.equals(documentSourceFingerprints);
        Locale currentLocale = Locale.getDefault();
        boolean localeChanged = !currentLocale.equals(documentLocale);
        if (!statusOnly || sourcesChanged || localeChanged || busy) {
            configuration.invalidatePage();
            stablePages = null;
        }
        try {
            Map<String, Consumer<List<String>>> nextSelections = new LinkedHashMap<>();
            Map<String, Runnable> nextActions = new LinkedHashMap<>();
            DesktopUiHost.OnboardingSnapshot onboardingState = host.onboardingState(rootFolder);
            List<DesktopUiDocument.Page> pages = new ArrayList<>();
            appendControlCenterPages(pages, nextSelections, nextActions, onboardingState);
            List<DesktopUiDocument.Dialog> dialogs = new ArrayList<>();
            if (dialogState != null) dialogs.add(dialog(dialogState, nextActions));
            long candidateRevision = snapshot == null ? 1L : snapshot.revision() + 1L;
            DesktopUiDocument.Tray tray = navigation.tray(nextActions);
            nextActions.put("debug.unlock", configuration::unlockDebug);
            DesktopUiDocument nextDocument = new DesktopUiDocument(
                    pages,
                    dialogs,
                    List.of(new DesktopUiDocument.KeyboardShortcut(
                            "debug.unlock.shortcut",
                            List.of(
                                    keyStroke("ArrowUp"),
                                    keyStroke("ArrowUp"),
                                    keyStroke("ArrowDown"),
                                    keyStroke("ArrowDown"),
                                    keyStroke("ArrowLeft"),
                                    keyStroke("ArrowRight"),
                                    keyStroke("ArrowLeft"),
                                    keyStroke("ArrowRight"),
                                    keyStroke("KeyB"),
                                    keyStroke("KeyA"),
                                    keyStroke("KeyB"),
                                    keyStroke("KeyA")
                            ),
                            "debug.unlock",
                            false
                    )),
                    Optional.of(tray),
                    onboardingState.complete()
            );
            Map<String, EventEndpoint> nextEventEndpoints = DesktopUiEventProtocol.index(
                    nextDocument,
                    pageEventIndexes
            );
            Map<String, InteractionSignature> nextInteractionSignatures = DesktopUiEventProtocol.interactionSignatures(
                    nextEventEndpoints,
                    sourceFingerprints,
                    eventEndpoints,
                    interactionSignatures
            );
            Map<String, Long> nextInteractionRevisions = interactionRevisions(
                    nextInteractionSignatures,
                    nextDocument,
                    nextEventEndpoints,
                    sourceFingerprints
            );
            selectionBindings = Map.copyOf(nextSelections);
            actions = Map.copyOf(nextActions);
            eventEndpoints = nextEventEndpoints;
            var automaticBackfillNotice = tools.automaticBackfillNotice();
            if (sourcesChanged || localeChanged || snapshot == null || !nextDocument.equals(snapshot.document())
                    || !Objects.equals(automaticBackfillNotice, snapshot.automaticBackfillNotice())
                    || !Objects.equals(requestedBackfill, snapshot.requestedBackfill())) {
                documentSourceFingerprints = sourceFingerprints;
                documentLocale = currentLocale;
                snapshot = new DesktopUiSnapshot(
                        candidateRevision,
                        nextDocument,
                        nextInteractionRevisions,
                        automaticBackfillNotice,
                        requestedBackfill
                );
                published = snapshot;
            }
            interactionSignatures = nextInteractionSignatures;
        } finally {
            rebuildSources = previousSources;
        }
        if (published != null) {
            for (Consumer<DesktopUiSnapshot> listener : snapshotListeners) {
                notifySnapshotListener(listener, published);
            }
        }
    }

    private static void notifySnapshotListener(
            Consumer<DesktopUiSnapshot> listener,
            DesktopUiSnapshot value) {
        try {
            listener.accept(value);
        } catch (RuntimeException failure) {
            LOG.warn("Desktop snapshot listener failed", failure);
        }
    }

    private void appendControlCenterPages(
            List<DesktopUiDocument.Page> pages,
            Map<String, Consumer<List<String>>> nextSelections,
            Map<String, Runnable> nextActions,
            DesktopUiHost.OnboardingSnapshot onboardingState
    ) {
        pages.add(onboardingState.complete() ? controlCenterView.homePage(nextActions) : page(
                "home",
                DesktopUiIcon.HOME,
                this.onboarding.controlCenterPage(nextActions)
        ));
        pages.add(page(
                "automation",
                DesktopUiIcon.AUTOMATION,
                controlCenterView.automationPage(nextActions)
        ));
        pages.add(page(
                "plugins",
                DesktopUiIcon.PLUGIN,
                pluginStatus.controlCenterPage(nextActions),
                DesktopUiNode.Insets.NONE
        ));
        pages.add(page(
                "tools",
                DesktopUiIcon.TOOLS,
                tools.controlCenterPage(nextActions, statusController.ffmpegPanel(nextActions),
                        mediaTools.panels(nextSelections, nextActions), java.util.stream.Stream.concat(
                                localImports.panels(nextActions).stream(), fileImports.panels(nextActions).stream()).toList()),
                DesktopUiNode.Insets.NONE
        ));
        var platformFacts = platformFacts();
        if (stablePages == null || !stablePages.facts().equals(platformFacts)) {
            Map<String, Runnable> stableActions = new LinkedHashMap<>();
            stablePages = new StablePages(
                    page("security", DesktopUiIcon.SECURITY, security.page(stableActions)),
                    page("about", DesktopUiIcon.ABOUT, aboutView.page(stableActions, platformFacts)),
                    Map.copyOf(stableActions),
                    platformFacts
            );
        }
        nextActions.putAll(stablePages.actions());
        pages.add(stablePages.security());
        pages.add(page(
                "settings",
                DesktopUiIcon.SETTINGS,
                configuration.controlCenterPage(nextSelections, nextActions),
                DesktopUiNode.Insets.NONE
        ));
        pages.add(stablePages.about());
        if (busy) stablePages = null;
    }

    private Map<String, Long> interactionRevisions(
            Map<String, InteractionSignature> signatures,
            DesktopUiDocument document,
            Map<String, EventEndpoint> endpoints,
            List<DesktopUiPluginSnapshot.Fingerprint> sources
    ) {
        Map<String, ActionScope> nextScopes = new LinkedHashMap<>();
        document.pages().forEach(page -> nextScopes.put("page:" + page.id(),
                actionScope("page:" + page.id(), page, document.dialogs(), sources)));
        document.dialogs().forEach(dialog -> nextScopes.put("dialog:" + dialog.id(),
                actionScope("dialog:" + dialog.id(), dialog, document.dialogs(), sources)));
        if (snapshot != null && signatures.equals(interactionSignatures) && nextScopes.equals(actionScopes)) {
            return snapshot.interactionRevisions();
        }
        Map<String, Long> revisions = new LinkedHashMap<>();
        Map<String, Long> previous = snapshot == null ? Map.of() : snapshot.interactionRevisions();
        signatures.forEach((nodeId, signature) -> {
            Long revision = signature.equals(interactionSignatures.get(nodeId)) ? previous.get(
                    nodeId) : null;
            revisions.put(nodeId, revision == null ? nextInteractionRevision() : revision);
        });
        endpoints.forEach((nodeId, endpoint) -> {
            if (endpoint.eventType() == DesktopUiNode.EventType.ACTIVATE && endpoint.scopeId() != null) {
                revisions.put(nodeId, nextScopes.get(endpoint.scopeId()).revision());
            }
        });
        actionScopes = Map.copyOf(nextScopes);
        return Map.copyOf(revisions);
    }

    private ActionScope actionScope(
            String id,
            Object owner,
            List<DesktopUiDocument.Dialog> dialogs,
            List<DesktopUiPluginSnapshot.Fingerprint> sources
    ) {
        ActionScope previous = actionScopes.get(id);
        if (previous != null && previous.owner().equals(owner)
                && previous.dialogs().equals(dialogs) && previous.sources().equals(sources)) return previous;
        // 只和上一版比较；关闭后重开相同内容也必须获得新的动作上下文。
        return new ActionScope(owner, dialogs, sources, nextInteractionRevision());
    }

    private long nextInteractionRevision() {
        interactionRevisionSequence = Math.incrementExact(interactionRevisionSequence);
        return interactionRevisionSequence;
    }

    private static DesktopUiDocument.KeyStroke keyStroke(String key) {
        return DesktopUiDocument.KeyStroke.key(key);
    }

    private DesktopUiDocument.Page page(
            String id,
            DesktopUiIcon icon,
            DesktopUiNode content
    ) {
        return page(
                id,
                icon,
                content,
                new DesktopUiNode.Insets(
                        16,
                        24,
                        16,
                        24
                )
        );
    }

    DesktopUiDocument.Page page(
            String id,
            DesktopUiIcon icon,
            DesktopUiNode content,
            DesktopUiNode.Insets padding
    ) {
        return page(
                id,
                icon,
                content,
                padding,
                null
        );
    }

    DesktopUiDocument.Page page(
            String id,
            DesktopUiIcon icon,
            DesktopUiNode content,
            DesktopUiNode.Insets padding,
            DesktopUiNode floatingAction
    ) {
        return new DesktopUiDocument.Page(
                id,
                key("desktop.ui.page." + id),
                icon,
                new DesktopUiNode.Surface(
                        id + ".page",
                        DesktopUiNode.SurfaceStyle.PLAIN,
                        padding,
                        true,
                        true,
                        content
                ),
                Optional.ofNullable(floatingAction)
        );
    }

    private DesktopUiDocument.Dialog dialog(
            DialogState state,
            Map<String, Runnable> nextActions
    ) {
        String dismissAction = state.id() + ".dismiss";
        Runnable dismiss = () -> {
            configuration.transfer.dismissed(state.id());
            dialogState = null;
            rebuild();
        };
        nextActions.put(dismissAction, dismiss);
        DesktopUiNode body = state.content() == null ? dialogContent(
                state.id() + ".content",
                new DesktopUiNode.Text(
                        state.id() + ".message",
                        state.message(),
                        TextStyle.BODY,
                        true,
                        true
                ),
                row(
                        state.id() + ".actions",
                        button(
                                state.id() + ".close",
                                dismissAction,
                                "desktop.ui.action.close",
                                true,
                                nextActions,
                                dismiss
                        )
                )
        ) : state.content().build(nextActions, dismissAction, dismiss);
        DesktopUiNode content = new DesktopUiNode.Surface(
                state.id() + ".surface",
                DesktopUiNode.SurfaceStyle.PLAIN,
                DesktopUiNode.Insets.all(0),
                true,
                body
        );
        return new DesktopUiDocument.Dialog(
                state.id(),
                state.title(),
                state.style(),
                content,
                dismissAction,
                state.dismissible(),
                state.width(),
                state.height(),
                false
        );
    }

    void showDialog(
            String id,
            String titleKey,
            String messageKey,
            DesktopUiDocument.DialogStyle style
    ) {
        showDialog(
                id,
                titleKey,
                key(messageKey),
                style
        );
    }

    void showDialog(
            String id,
            String titleKey,
            TextToken message,
            DesktopUiDocument.DialogStyle style
    ) {
        dialogState = new DialogState(
                id,
                key(titleKey),
                message,
                style,
                null,
                true,
                440,
                0
        );
    }

    void showDialog(
            String id,
            String titleKey,
            DesktopUiDocument.DialogStyle style,
            DialogContent content,
            int width,
            int height
    ) {
        showDialog(
                id,
                titleKey,
                style,
                content,
                true,
                width,
                height
        );
    }

    void showDialog(
            String id,
            String titleKey,
            DesktopUiDocument.DialogStyle style,
            DialogContent content,
            boolean dismissible,
            int width,
            int height
    ) {
        showDialog(id, key(titleKey), style, content, dismissible, width, height);
    }

    void showDialog(
            String id,
            TextToken title,
            DesktopUiDocument.DialogStyle style,
            DialogContent content,
            int width,
            int height
    ) {
        showDialog(id, title, style, content, true, width, height);
    }

    private void showDialog(
            String id,
            TextToken title,
            DesktopUiDocument.DialogStyle style,
            DialogContent content,
            boolean dismissible,
            int width,
            int height
    ) {
        dialogState = new DialogState(
                id,
                title,
                null,
                style,
                content,
                dismissible,
                width,
                height
        );
        rebuild();
    }

    boolean isDialogOpen(String id) {
        return !closed && dialogState != null && dialogState.id().equals(id);
    }

    boolean hasDialog() { return closed || dialogState != null; }

    void startImportedBackfill() { tools.runImportedBackfill(); }

    synchronized void showBackfill(java.util.UUID executionId) {
        if (closed) return;
        requestedBackfill = executionId;
        rebuildStatus();
    }

    /** 消费本次导航请求，避免进度刷新重新打开已收起的面板。 */
    public synchronized boolean consumeBackfillNavigation(java.util.UUID executionId) {
        if (closed || dialogState != null || executionId == null
                || !executionId.equals(requestedBackfill)) return false;
        requestedBackfill = null;
        rebuildStatus();
        return true;
    }

    /** 只收起指定执行的自动提示，不停止回填或改变表单。 */
    public synchronized boolean dismissAutomaticBackfill(java.util.UUID executionId) {
        if (closed || dialogState != null) return false;
        tools.refreshBackfill();
        return tools.dismissAutomaticBackfill(executionId);
    }

    void pluginDirectorySaved(String pluginId, String key, String value) {
        configuration.pluginValueSaved(pluginId, key, value);
    }

    public synchronized void leaveSecurity() {
        security.leavePage();
    }

    void closeDialog() {
        dialogState = null;
    }

    void restartApplication() {
        statusController.restartApplication();
    }

    void loadConfiguration() {
        configuration.load();
    }

    void locateCoreSetting(String key) {
        configuration.locateCoreField(key);
        rebuild();
    }

    public String themePreference() {
        return configuration.themePreference();
    }

    void coreConfigValueSaved(String key, String value) {
        coreConfigValuesSaved(Map.of(key, value));
    }

    Map<String, String> readConfiguration(java.util.Collection<String> keys) throws java.io.IOException {
        return configuration.readCoreValues(keys);
    }

    void coreConfigValuesSaved(Map<String, String> saved) {
        saved.forEach(configuration::coreValueSaved);
        tools.configurationSaved(saved);
        statusController.configurationSaved(saved);
        security.configurationSaved(saved);
    }

    DesktopUiHost.FfmpegProxy proxySettings() {
        return configuration.proxySettings();
    }

    void openDirectoryMigration() {
        directoryMigration.open();
    }

    void loadPluginStatus() {
        pluginStatus.load();
    }

    String localizedCode(String prefix, String code) {
        return pluginStatus.localizedCode(prefix, code);
    }

    List<DesktopUiNode.AboutFact> platformFacts() {
        return ComposeApplicationInfo.platformFacts(
                host,
                pluginStatus.buildInfo(),
                pluginStatus.noticeKey(),
                configuration.database.activeTarget()
        );
    }

    DesktopUiNode.TextToken pluginSummary() {
        return pluginStatus.summary();
    }

    /** 返回 {@code false} 时，当前快照已经不是忙碌期间的内容。 */
    synchronized boolean busy() {
        return busy;
    }

    /** 忙碌标记与据此生成的快照一起生效。 */
    synchronized void setBusy(boolean value) {
        busy = value;
        rebuild();
    }

    DesktopUiHost.BackendSnapshot backendSnapshot() {
        return backend;
    }

    void runBusy(Runnable action) {
        if (busy || closed) return;
        setBusy(true);
        executeAsync(() -> {
            try {
                action.run();
            } catch (RuntimeException failure) {
                statusNotice = safeMessage(failure);
            } finally {
                setBusy(false);
            }
        });
    }

    void executeAsync(Runnable action) {
        if (closed) return;
        try {
            worker.execute(action);
        } catch (RejectedExecutionException rejected) {
            if (!closed) throw rejected;
        }
    }

    void refreshStorageMigration() { configuration.storageMigration.refresh(); }

    void refreshOnboarding() {
        onboarding.refreshState();
    }

    @Override
    public synchronized void close() throws Exception {
        if (closed) return;
        closed = true;
        security.clearSecrets();
        configuration.transfer.clear();
        mediaTools.close();
        fileImports.close();
        localImports.close();
        configuration.invalidatePage();
        stablePages = null;
        pageEventIndexes.clear();
        snapshotListeners.clear();
        worker.shutdownNow();
        AutoCloseable subscription = backendSubscription;
        backendSubscription = null;
        if (subscription != null) subscription.close();
    }

    void openWeb(String path) {
        openUri(webUri(path).toString());
    }

    void openUri(String value) {
        runBusy(() -> {
            try {
                host.openExternalUri(URI.create(value));
            } catch (Exception failure) {
                statusNotice = safeMessage(failure);
            }
        });
    }

    int serverPort() {
        return host.backendPort(serverPort);
    }

    URI webUri(String path) {
        return host.backendUri(path);
    }

    List<DesktopUiPluginSnapshot> currentSources() {
        List<DesktopUiPluginSnapshot> sources = rebuildSources;
        return sources == null ? loadCurrentSources() : sources;
    }

    String selectedProviderId() {
        return selectedProviderId;
    }

    private List<DesktopUiPluginSnapshot> loadCurrentSources() {
        try {
            List<DesktopUiPluginSnapshot> sources = pluginSources.get();
            return sources == null ? List.of() : List.copyOf(sources);
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    long backendStartingAt() {
        return backend.state() == DesktopUiHost.BackendState.STARTING && !host.maintenanceSnapshot().active()
                ? backendStateChangedAt : 0L;
    }

    String backendMessage() {
        DesktopUiHost.MaintenanceSnapshot maintenance = host.maintenanceSnapshot();
        if (maintenance.active()) return maintenanceMessage(maintenance);
        long elapsed = elapsedSeconds(backendStateChangedAt);
        String exclusiveToolName = tools.exclusiveToolName();
        if (!exclusiveToolName.isBlank()) {
            if (backend.state() == DesktopUiHost.BackendState.STOPPING) {
                return host.message("gui.status.state.stopping-for-tool", exclusiveToolName);
            }
            if (backend.state() == DesktopUiHost.BackendState.STOPPED) {
                long toolElapsed = elapsedSeconds(tools.exclusiveToolStartedAt());
                return host.message(
                        toolElapsed >= 30L ? "gui.status.state.stopped-by-tool.elapsed" : "gui.status.state.stopped-by-tool",
                        toolElapsed >= 30L ? new Object[]{exclusiveToolName, toolElapsed} : new Object[]{exclusiveToolName}
                );
            }
        }
        if (backend.state() == DesktopUiHost.BackendState.RUNNING && !statusController.connected()) {
            return host.message(elapsed < 3L ? "gui.status.state.connecting" : "gui.status.state.connection-failed");
        }
        return host.message(switch (backend.state()) {
            case RUNNING -> "gui.backend.state.running";
            case STARTING -> "gui.backend.state.starting";
            case STOPPING -> "gui.backend.state.stopping";
            case STOPPED -> "gui.backend.state.stopped";
            case FAILED -> "gui.backend.state.failed";
        });
    }

    DesktopUiHost.GuiValue controlCenterSnapshot() {
        return statusController.controlCenterSnapshot();
    }

    String pixivConnectivityDetails() {
        return statusController.connectivitySummary();
    }

    boolean canCheckPixivConnectivity() {
        return statusController.canCheckConnectivity();
    }

    void checkPixivConnectivity() {
        statusController.checkConnectivity();
    }

    boolean backendRecoveryMode() {
        return backend.state() == DesktopUiHost.BackendState.RUNNING
                && statusController.connected() && pluginStatus.recoveryMode()
                && !host.maintenanceSnapshot().active();
    }

    TextStyle backendTextStyle() {
        if (host.maintenanceSnapshot().active()) return TextStyle.WARNING;
        return switch (backend.state()) {
            case RUNNING -> statusController.connected() && !pluginStatus.recoveryMode()
                    ? TextStyle.SUCCESS : TextStyle.WARNING;
            case FAILED -> TextStyle.ERROR;
            default -> TextStyle.WARNING;
        };
    }

    private String maintenanceMessage(DesktopUiHost.MaintenanceSnapshot maintenance) {
        if ("startup".equals(maintenance.trigger())) return host.message("gui.backend.state.startup-transactions");
        if (maintenance.index() <= 0 || nullToEmpty(maintenance.taskName()).isBlank()) {
            return host.message("gui.status.state.maintenance.preparing");
        }
        String task = host.message(
                "gui.maintenance.task." + switch (maintenance.taskName()) {
                    case "database-optimize", "guest-invite-cleanup" -> maintenance.taskName();
                    default -> "other";
                },
                "database-optimize".equals(maintenance.taskName()) || "guest-invite-cleanup".equals(
                        maintenance.taskName()) ? new Object[]{} : new Object[]{maintenance.taskName()}
        );
        String header = host.message(
                "gui.status.state.maintenance",
                task,
                maintenance.index(),
                maintenance.total()
        );
        if (maintenance.unitsTotal() > 0) {
            String progress;
            if (maintenance.unitsDone() > 0 && maintenance.unitsDone() < maintenance.unitsTotal()) {
                long elapsed = elapsedSeconds(maintenance.taskStartedAt());
                long eta = elapsed * ((long) maintenance.unitsTotal() - maintenance.unitsDone()) / maintenance.unitsDone();
                progress = host.message(
                        "gui.status.state.maintenance.progress",
                        maintenance.unitsDone(),
                        maintenance.unitsTotal(),
                        formatCompactDuration(eta)
                );
            } else {
                progress = host.message(
                        "gui.status.state.maintenance.progress.eta-pending",
                        maintenance.unitsDone(),
                        maintenance.unitsTotal()
                );
            }
            return header + "\n" + progress;
        }
        long elapsed = elapsedSeconds(maintenance.taskStartedAt());
        return elapsed >= 30L ? host.message(
                "gui.status.state.maintenance.elapsed",
                task,
                maintenance.index(),
                maintenance.total(),
                elapsed
        ) : header;
    }

    private static long elapsedSeconds(long startedAt) {
        return startedAt <= 0 ? 0 : Math.max(
                0,
                (System.currentTimeMillis() - startedAt) / 1_000L
        );
    }

    private static String formatCompactDuration(long seconds) {
        long safe = Math.max(0L, seconds);
        if (safe < 60L) return safe + "s";
        long hours = safe / 3_600L;
        long minutes = safe % 3_600L / 60L;
        long remaining = safe % 60L;
        if (hours > 0L) return minutes > 0 ? hours + "h" + minutes + "m" : hours + "h";
        return remaining > 0 ? minutes + "m" + remaining + "s" : minutes + "m";
    }

    @FunctionalInterface
    interface DialogContent {
        DesktopUiNode build(
                Map<String, Runnable> actions,
                String dismissAction,
                Runnable dismiss
        );
    }

    private record DialogState(
            String id,
            TextToken title,
            TextToken message,
            DesktopUiDocument.DialogStyle style,
            DialogContent content,
            boolean dismissible,
            int width,
            int height
    ) {
    }

}
