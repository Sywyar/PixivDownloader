'use strict';
/* ============================================================
   alt-init — 页面装配（最后加载）
   ============================================================ */
let pageLangSwitcher = null;

function applyPageLanguageViews(nextClient) {
    pageI18n = nextClient || pageI18n;
    if (pageI18n) pageI18n.apply();
    document.title = bt('page.title', '下载工作台 · Pixiv 下载助手');
    refreshAltText();
    window.PixivCredentials?.refresh();
    window.PixivBatch?.packets?.renderPanel?.();
    renderDockStatus();
    renderArchiveCard();
    renderQueue();
    updateStats();
    syncAllResultsQueueState();
    if (state.mode === 'schedule') {
        scheduleState.expandedQueues.forEach(id => {
            const task = scheduleState.tasks.find(task => task.id === id);
            const entry = altScheduleQueues.get(id);
            if (task && entry) refreshScheduleQueueView(task, entry);
        });
    }
    renderAuthButton();
    refreshCookieUi();
    renderBackendBanner();
    syncFilterButtonBadge();
    refreshGuideFab();
}

async function initPageI18n() {
    try {
        pageI18n = await PixivI18n.create({namespaces: ['batch-alt', 'batch', 'common', 'tour']});
    } catch {
        pageI18n = null;
    }
    if (pageI18n) {
        pageI18n.apply();
        document.title = bt('page.title', '下载工作台 · Pixiv 下载助手');
    }
    const langAnchor = document.getElementById('abLangAnchor');
    if (langAnchor && window.PixivLangSwitcher && pageI18n) {
        try {
            pageLangSwitcher = await PixivLangSwitcher.mount({
                mountPoint: langAnchor,
                i18n: pageI18n,
                variant: 'topbar',
                onChange: applyPageLanguageViews
            });
        } catch (e) {
            console.warn('[batch-alt] Language switcher mount failed:', e);
        }
    }
    const themeAnchor = document.getElementById('abThemeAnchor');
    if (themeAnchor && window.PixivTheme) {
        try {
            PixivTheme.mount({
                mountPoint: themeAnchor,
                variant: 'topbar',
                titleDark: bt('theme.to-light', '切换到浅色模式'),
                titleLight: bt('theme.to-dark', '切换到深色模式')
            });
        } catch (e) {
            console.warn('[batch-alt] Theme switcher mount failed:', e);
        }
    }
}

function setupTour(auto) {
    if (typeof PixivTour === 'undefined') return;
    const controller = PixivTour.init({
        pageKey: 'batch',
        noHelpFab: true,
        i18n: pageI18n,
        auto,
        steps: [
            {target: '#abCookieChip', titleKey: 'tour:batch.cookie.title', bodyKey: 'tour:batch.cookie.body'},
            {target: '#abRail', titleKey: 'tour:batch.mode.title', bodyKey: 'tour:batch.mode.body'},
            {target: '#abDockToggle', titleKey: 'tour:batch.queue.title', bodyKey: 'tour:batch.queue.body'},
            {
                target: 'a.ab-topnav-link[data-nav-markers~="first-download-result"]',
                titleKey: 'tour:batch.gallery.title',
                bodyKey: 'tour:batch.gallery.body'
            }
        ]
    });
    window.PixivBatch.onboarding.bindTourButton(controller);
}

async function setupOnboardingOrTour() {
    if (typeof PixivDownloadOnboarding !== 'undefined') {
        let savedName = '';
        try {
            const res = await fetch('/api/onboarding/profile', {credentials: 'same-origin'});
            if (res.ok) {
                const data = await res.json();
                savedName = (data && data.displayName) || '';
            }
        } catch {}
        PixivDownloadOnboarding.boot(buildOnboardingConfig(savedName));
        return;
    }
    setupTour(false);
    const controller = typeof PixivTour !== 'undefined' && PixivTour.get('batch');
    if (controller) controller.start(false);
}

function refreshGuideFab() {
    if (typeof PixivTour !== 'undefined') PixivTour.refreshTranslations(pageI18n);
    if (typeof PixivOnboarding !== 'undefined') {
        PixivOnboarding.refreshFab(pageI18n);
    } else {
        setupTour(false);
    }
}

function buildOnboardingConfig(savedName) {
    return {
        page: 'batch',
        i18n: pageI18n,
        eligible: true,
        savedName: savedName || '',
        sel: {
            restartButton: '#batch-guide-button',
            restartFocusTarget: '#abVersionBtn',
            cookieCard: '#abCookieChip',
            scriptsCard: '#abVersionBtn',
            tabs: '#abRail',
            singleImportTab: '#abRailModes [data-mode="single-import"]',
            importTextarea: '#abImportInput',
            importButton: '#abBtnImport',
            filtersCard: '#abSettingsBtn',
            settingsCard: '#abSettingsBtn',
            startButton: '#abBtnStart',
            progressArea: '#abDock',
            firstDownloadResultEntry: 'a.ab-topnav-link[data-nav-markers~="first-download-result"]'
        },
        hooks: {
            switchToSingleImport: () => switchMode(SINGLE_IMPORT_MODE),
            hasLoginCookie: () => cookieHasPhpsessid(),
            beginExampleImport: () => window.PixivBatch.onboarding.beginExampleImport(),
            isExampleQueued: () => window.PixivBatch.onboarding.exampleProgress().status !== 'removed',
            exampleProgress: () => window.PixivBatch.onboarding.exampleProgress(),
            readExampleProgress: signal => window.PixivBatch.onboarding.readExampleProgress(signal),
            retryExample: () => window.PixivBatch.onboarding.retryExample(),
            beforeStart: () => openDock(),
            isRunning: () => state.isRunning,
            applyName: () => {}
        }
    };
}

// 在页面异步初始化前查询，避免覆盖用户已经打开的脚本面板查询。
PixivUserscriptDetection.probe([SCRIPT_ID_TOOLBOX, SCRIPT_ID_ALL_IN_ONE]);

async function init() {
    window.PixivBatch.modes ??= {};
    window.PixivBatch.modes.quick = {quickLoad: dispatchWorkbenchQuickAction};
    hydrateIcons(document);
    await initPageI18n();

    // 基础环境：运行模式 → 登录态 → 后端可达性 → solo 服务器状态
    await detectAuthState();
    chromeState.backendAvailable = await checkBackend();
    await loadServerState();

    if (isAdmin) await window.PixivCredentials.initialize().catch(() => {});
    loadSettings();
    userState.source = storeGet('pixiv_batch_user_data_source') || userState.source;
    loadSearchFilterPrefs();
    const blurPref = storeGet('pixiv_search_blur_r18');
    if (blurPref !== null) searchState.blurR18 = blurPref === 'true';

    bindChrome();
    bindScheduleMenus();
    const compactRail = window.matchMedia('(max-width: 46em)');
    const orientRail = () => document.getElementById('abRailModes')
        ?.setAttribute('aria-orientation', compactRail.matches ? 'horizontal' : 'vertical');
    compactRail.addEventListener('change', orientRail);
    orientRail();
    loadAppInfo();
    renderAuthButton();
    refreshCookieUi();
    await refreshBatchCollections();
    await bootstrapAltExtensions();
    if (pageLangSwitcher && typeof pageLangSwitcher.refresh === 'function') {
        pageLangSwitcher.refresh(pageI18n);
    }
    window.addEventListener('pixivbatch:queuetypeschanged', () => {
        refreshAltI18n().then(() => pageLangSwitcher?.refresh(pageI18n))
            .catch(error => console.warn('[batch-alt] Extension language refresh failed:', error));
    });

    // 队列与坞
    renderDock();
    window.PixivBatch.packets.open();

    // 模式（恢复上次；计划任务仅管理员）
    let savedMode = storeGet('pixiv_mode') || SINGLE_IMPORT_MODE;
    if (!AB_MODES.some(m => m.id === savedMode)) savedMode = QUICK_FETCH_MODE;
    if (savedMode === 'schedule' && !isAdmin) savedMode = QUICK_FETCH_MODE;
    state.mode = savedMode;
    if (savedMode !== 'schedule') lastAcquisitionMode = savedMode;
    renderRail();
    renderStage();
    if (savedMode === 'schedule') enterScheduleMode();

    renderBackendBanner();
    syncFilterButtonBadge();
    try {
        window.dispatchEvent(new CustomEvent('pixivbatchalt:ready'));
    } catch {}

    setupOnboardingOrTour();
}

document.addEventListener('DOMContentLoaded', () => {
    init().catch(e => console.error('[batch-alt] Initialization failed:', e));
});
