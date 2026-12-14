// ==UserScript==
// @name         Pixiv作品图片下载器（Java后端版）
// @namespace    http://tampermonkey.net/
// @version      2.2.4
// @updateURL    https://raw.githubusercontent.com/Sywyar/PixivDownloader/master/Pixiv%20%E5%8D%95%E4%BD%9C%E5%93%81%E5%9B%BE%E7%89%87%E4%B8%8B%E8%BD%BD%E5%99%A8(Java%E5%90%8E%E7%AB%AF%E7%89%88).user.js
// @downloadURL  https://raw.githubusercontent.com/Sywyar/PixivDownloader/master/Pixiv%20%E5%8D%95%E4%BD%9C%E5%93%81%E5%9B%BE%E7%89%87%E4%B8%8B%E8%BD%BD%E5%99%A8(Java%E5%90%8E%E7%AB%AF%E7%89%88).user.js
// @description  通过Java后端服务下载 Pixiv 单个作品图片
// @author       Rewritten by ChatGPT,Claude,Sywyar
// @match        https://www.pixiv.net/*
// @grant        GM_registerMenuCommand
// @grant        GM_xmlhttpRequest
// @grant        GM_setValue
// @grant        GM_getValue
// @connect      i.pximg.net
// @connect      www.pixiv.net
// @connect      localhost
// @connect      127.0.0.1
// @connect      ::1
// @connect      YOUR_SERVER_HOST
// @run-at       document-start
// @pixiv-presence-page /pixiv-batch.html
// @pixiv-presence-page /pixiv-batch-alt.html
// ==/UserScript==

(function () {
    'use strict';
    // @pixiv-presence-bootstrap

    // 配置后端服务地址
    // >>> SHARED:installed-server.js
    function installedServer() {
        const info = typeof GM_info !== 'undefined' ? GM_info
            : typeof GM !== 'undefined' ? GM.info : null;
        for (const address of [info?.script?.downloadURL, info?.script?.updateURL, info?.scriptUpdateURL]) {
            try {
                const url = new URL(address);
                const route = url.pathname.match(/^(.*)\/api\/scripts\/[a-z0-9]+(?:-[a-z0-9]+)*(?:\.user\.js|\/install)$/);
                if (['http:', 'https:'].includes(url.protocol) && !url.username && !url.password
                    && !url.search && !url.hash && route) {
                    return url.origin + route[1];
                }
            } catch (_) { /* 直接从源码安装时可能没有后端安装地址。 */ }
        }
        return 'http://localhost:6999';
    }
    // <<< SHARED:installed-server.js
    const DEFAULT_SERVER = installedServer();
    const KEY_SERVER_URL = 'pixiv_server_base';
    let serverBase = GM_getValue(KEY_SERVER_URL, DEFAULT_SERVER).replace(/\/$/, '');

    const KEY_BOOKMARK_AFTER_DL = 'pixiv_bookmark_after_dl';
    const KEY_SKIP_HISTORY = 'pixiv_single_skip_history';
    const KEY_VERIFY_HISTORY_FILES = 'pixiv_single_verify_history_files';
    const KEY_REDOWNLOAD_DELETED = 'pixiv_single_redownload_deleted';
    const KEY_NOVEL_FORMAT = 'pixiv_single_novel_format';
    const VERIFY_HISTORY_FILES_TOOLTIP = '检查已登记的插画、漫画和动图是否完整，缺页或空文件会重新下载，检测出错则报错。历史记录会保留，已删除作品按重下设置处理。';

    // 动态 URL 计算
    const getBackendURL = () => serverBase + '/api/download/pixiv';
    const getDownloadedCheckBase = () => serverBase + '/api/downloaded';


    /* ========== PromptGuard：跨脚本一次性弹窗协调 ========== */
    // localStorage + BroadcastChannel 在同源页面下被所有用户脚本共享，借此让多个脚本
    // （或 All-in-One bundle 的多个模块）相同的弹窗只触发一次。
    const PromptGuard = (() => {
        const LS_KEY = '__pixiv_prompt_state_v1__';
        const CHAN_NAME = '__pixiv_prompt_channel_v1__';
        const ownerId = Math.random().toString(36).slice(2) + Date.now().toString(36);
        const claimed = new Set();
        let bc = null;
        try { if (typeof BroadcastChannel !== 'undefined') bc = new BroadcastChannel(CHAN_NAME); } catch (e) {}
        if (bc) bc.addEventListener('message', ev => {
            if (ev && ev.data && ev.data.type === 'claim' && ev.data.id) claimed.add(ev.data.id);
        });
        const readState = () => {
            try { return JSON.parse(localStorage.getItem(LS_KEY) || '{}') || {}; } catch (e) { return {}; }
        };
        const writeState = s => {
            try { localStorage.setItem(LS_KEY, JSON.stringify(s)); } catch (e) {}
        };
        const isFresh = (entry, opts) => {
            if (!entry) return false;
            if (opts.persist) return true;
            return Date.now() - (entry.t || 0) < (opts.ttlMs || 60000);
        };
        function once(id, opts, fn) {
            opts = opts || {};
            if (claimed.has(id)) return false;
            const state = readState();
            if (isFresh(state[id], opts)) { claimed.add(id); return false; }
            claimed.add(id);
            state[id] = { t: Date.now(), owner: ownerId };
            writeState(state);
            if (bc) { try { bc.postMessage({ type: 'claim', id }); } catch (e) {} }
            // 30ms jitter：让同帧启动的对端有机会覆盖 owner，最终只有一个 ownerId 留存并执行 fn
            setTimeout(() => {
                const cur = readState()[id];
                if (!cur || cur.owner !== ownerId) return;
                try { fn(); } catch (e) { console.error('[PromptGuard]', e); }
            }, 30);
            return true;
        }
        return { once };
    })();

    /* ========== PixivPanelState: 跨脚本共享的面板展开/收起状态 ==========
     * 所有 Pixiv 用户脚本共用同一个折叠状态：localStorage 权威 + BroadcastChannel +
     * storage 事件 + 1s 轮询兜底（跨 sandbox 对齐），同一 sandbox 内经 window 共享单例。
     * 默认展开（无存储值时 collapsed=false）。仅“用户手动收/展”写入；页面类型默认值与
     * 跨面板自动收起不写入（沿用各脚本既有语义）。收起任一面板 → 全部收起；展开时各脚本
     * 仍按自身页面类型 + pixiv_panel_active 互斥决定实际可见的那一个。
     * ------------------------------------------------------------------------ */
    const PixivPanelState = (() => {
        const SHARED_KEY = '__PixivPanelState_v1__';
        if (typeof window !== 'undefined' && window[SHARED_KEY]) return window[SHARED_KEY];
        const LS_KEY = 'pixiv_panel_collapsed_shared';
        const BC_NAME = '__pixiv_panel_collapsed_v1__';
        let collapsed = null;
        const listeners = new Set();
        let bc = null;
        const readLS = () => {
            try {
                return localStorage.getItem(LS_KEY) === '1';
            } catch (e) {
                return false;
            }
        };
        const notify = () => listeners.forEach(fn => {
            try {
                fn(collapsed);
            } catch (e) {
                console.error('[PixivPanelState]', e);
            }
        });

        function ensureInit() {
            if (collapsed !== null) return;
            collapsed = readLS();
            try {
                if (typeof BroadcastChannel !== 'undefined') {
                    bc = new BroadcastChannel(BC_NAME);
                    bc.addEventListener('message', ev => {
                        if (ev && ev.data && ev.data.type === 'panel-collapsed') {
                            const v = ev.data.value === true;
                            if (v !== collapsed) {
                                collapsed = v;
                                notify();
                            }
                        }
                    });
                }
            } catch (e) {
            }
            try {
                window.addEventListener('storage', ev => {
                    if (ev.key !== LS_KEY) return;
                    const v = ev.newValue === '1';
                    if (v !== collapsed) {
                        collapsed = v;
                        notify();
                    }
                });
            } catch (e) {
            }
            try {
                setInterval(() => {
                    const v = readLS();
                    if (v !== collapsed) {
                        collapsed = v;
                        notify();
                    }
                }, 1000);
            } catch (e) {
            }
        }

        function get() {
            ensureInit();
            return collapsed;
        }

        function set(v) {
            ensureInit();
            v = v === true;
            if (v === collapsed) return;
            collapsed = v;
            try {
                localStorage.setItem(LS_KEY, v ? '1' : '0');
            } catch (e) {
            }
            if (bc) {
                try {
                    bc.postMessage({type: 'panel-collapsed', value: v});
                } catch (e) {
                }
            }
            notify();
        }

        function onChange(fn) {
            ensureInit();
            listeners.add(fn);
            return () => listeners.delete(fn);
        }

        const api = {get, set, onChange};
        try {
            if (typeof window !== 'undefined') window[SHARED_KEY] = api;
        } catch (e) {
        }
        return api;
    })();

    let panelCollapsed = PixivPanelState.get();

    /* ========== PixivUserscriptI18n: shared userscript i18n runtime ==========
     * Same-origin Pixiv userscripts share localStorage + BroadcastChannel state
     * so standalone installs, parallel installs, and bundle installs stay aligned.
     * Within a single sandbox (e.g. the All-in-One bundle), all modules share the
     * same instance via window.__PixivUserscriptI18n_v1__ so a single switch toggle
     * updates every module without relying on BroadcastChannel delivery.
     * ------------------------------------------------------------------------ */
    const PixivUserscriptI18n = (() => {
        const SHARED_KEY = '__PixivUserscriptI18n_v1__';
        if (typeof window !== 'undefined' && window[SHARED_KEY]) {
            return window[SHARED_KEY];
        }
        const LS_KEY = 'pixiv_userscript_lang';
        const GM_KEY = 'pixiv_userscript_lang';
        const BC_NAME = '__pixiv_userscript_lang_v1__';
        const SUPPORTED = ['en-US', 'zh-CN', 'zh-Hant', 'ja-JP', 'ko-KR'];
        const DEFAULT_LANG = 'en-US';

        let DICT = { 'en-US': {}, 'zh-CN': {}, 'zh-Hant': {}, 'ja-JP': {}, 'ko-KR': {} };
        let currentLang = null;
        const listeners = new Set();
        let bc = null;

        function normalize(lang) {
            if (!lang) return null;
            const tag = String(lang).trim().replace('_', '-');
            if (SUPPORTED.indexOf(tag) >= 0) return tag;
            const language = tag.split('-')[0].toLowerCase();
            for (let i = 0; i < SUPPORTED.length; i += 1) {
                if (SUPPORTED[i].toLowerCase().startsWith(language + '-')) return SUPPORTED[i];
            }
            return null;
        }

        function readInitialLang() {
            try {
                const stored = normalize(localStorage.getItem(LS_KEY));
                if (stored) return stored;
            } catch (e) {}
            try {
                if (typeof GM_getValue === 'function') {
                    const stored = normalize(GM_getValue(GM_KEY, null));
                    if (stored) return stored;
                }
            } catch (e) {}
            return normalize(navigator.language) || DEFAULT_LANG;
        }

        function notify(next) {
            listeners.forEach(fn => {
                try {
                    fn(next);
                } catch (e) {
                    console.error('[PixivUserscriptI18n]', e);
                }
            });
        }

        function ensureInit() {
            if (currentLang) return;
            currentLang = readInitialLang();
            try {
                if (typeof BroadcastChannel !== 'undefined') {
                    bc = new BroadcastChannel(BC_NAME);
                    bc.addEventListener('message', ev => {
                        if (!ev || !ev.data || ev.data.type !== 'lang-changed') return;
                        const next = normalize(ev.data.lang);
                        if (next && next !== currentLang) {
                            applyLang(next, false);
                        }
                    });
                }
            } catch (e) {}
            try {
                window.addEventListener('storage', ev => {
                    if (ev.key !== LS_KEY) return;
                    const next = normalize(ev.newValue);
                    if (next && next !== currentLang) {
                        applyLang(next, false);
                    }
                });
            } catch (e) {}
            // Cross-sandbox polling fallback: standalone userscripts each run
            // in a separate Tampermonkey sandbox; BroadcastChannel delivery
            // between sandboxes is unreliable and the storage event never
            // fires within the same browsing context. Polling every ~1s
            // picks up any change made by a sibling script.
            try {
                setInterval(() => {
                    try {
                        const stored = normalize(localStorage.getItem(LS_KEY));
                        if (stored && stored !== currentLang) {
                            applyLang(stored, false);
                        }
                    } catch (e) {}
                }, 1000);
            } catch (e) {}
        }

        function applyLang(lang, broadcast) {
            const next = normalize(lang) || DEFAULT_LANG;
            currentLang = next;
            if (broadcast) {
                try {
                    localStorage.setItem(LS_KEY, next);
                } catch (e) {}
                try {
                    if (typeof GM_setValue === 'function') GM_setValue(GM_KEY, next);
                } catch (e) {}
                if (bc) {
                    try {
                        bc.postMessage({ type: 'lang-changed', lang: next });
                    } catch (e) {}
                }
            }
            notify(next);
        }

        function interpolate(template, args) {
            if (!args) return String(template);
            if (Array.isArray(args)) {
                return String(template).replace(/\{(\d+)\}/g, (match, index) => {
                    const idx = parseInt(index, 10);
                    return idx < args.length ? String(args[idx]) : match;
                });
            }
            return String(template).replace(/\{([a-zA-Z0-9_.-]+)\}/g, (match, name) => {
                return Object.prototype.hasOwnProperty.call(args, name) ? String(args[name]) : match;
            });
        }

        function t(key, fallback, args) {
            ensureInit();
            const active = DICT[currentLang] || {};
            let template = Object.prototype.hasOwnProperty.call(active, key) ? active[key] : null;
            if (template == null) {
                const defaults = DICT[DEFAULT_LANG] || {};
                template = Object.prototype.hasOwnProperty.call(defaults, key) ? defaults[key] : null;
            }
            if (template == null) {
                template = fallback != null ? fallback : key;
            }
            if (typeof template === 'function') {
                return template(args || {});
            }
            return interpolate(template, args);
        }

        function register(dict) {
            if (!dict || typeof dict !== 'object') return;
            Object.keys(dict).forEach(lang => {
                DICT[lang] = Object.assign({}, DICT[lang] || {}, dict[lang] || {});
            });
        }

        function onChange(fn) {
            listeners.add(fn);
            return () => listeners.delete(fn);
        }

        function setLang(lang) {
            ensureInit();
            applyLang(lang, true);
        }

        function getLang() {
            ensureInit();
            return currentLang;
        }

        function listSupported() {
            return SUPPORTED.slice();
        }

        let enrichmentId = 0;
        function enrichFromBackend(serverBase) {
            const current = ++enrichmentId;
            if (!serverBase || typeof GM_xmlhttpRequest !== 'function') return;
            const base = serverBase.replace(/\/$/, '');
            try {
                GM_xmlhttpRequest({
                    method: 'GET',
                    url: base + '/api/i18n/meta',
                    timeout: 3000,
                    onload: res => {
                        if (current !== enrichmentId || res.status !== 200) return;
                        let metadata;
                        try { metadata = JSON.parse(res.responseText); } catch (e) { return; }
                        // 插件词典随贡献撤回，缺席时保留脚本自带翻译。
                        if (!Array.isArray(metadata?.supportedNamespaces)
                                || !metadata.supportedNamespaces.includes('userscript')) return;
                        SUPPORTED.forEach(lang => {
                            try {
                                GM_xmlhttpRequest({
                                    method: 'GET',
                                    url: base + '/api/i18n/messages/userscript?lang=' + encodeURIComponent(lang),
                                    timeout: 3000,
                                    onload: bundle => {
                                        if (current !== enrichmentId || bundle.status !== 200) return;
                                        try {
                                            const data = JSON.parse(bundle.responseText);
                                            if (!data || !data.messages) return;
                                            const incoming = {};
                                            incoming[lang] = data.messages;
                                            register(incoming);
                                            if (lang === currentLang) notify(currentLang);
                                        } catch (e) {}
                                    }
                                });
                            } catch (e) {}
                        });
                    }
                });
            } catch (e) {}
        }

        const api = {
            register,
            t,
            onChange,
            setLang,
            getLang,
            listSupported,
            enrichFromBackend
        };
        try {
            if (typeof window !== 'undefined') window[SHARED_KEY] = api;
        } catch (e) {}
        return api;
    })();

    PixivUserscriptI18n.register({
        'en-US': {
            "common.bookmark.csrf-missing": "Could not read the Pixiv CSRF token. Check that you are logged in to Pixiv.",
            "common.bookmark.request-failed": "The Pixiv request failed.",
            "common.bookmark.login-required": "Bookmark failed. Log in to Pixiv again.",
            'switcher.label': 'Language',
            'switcher.zh-CN': '简体中文',
            'switcher.zh-Hant': '繁體中文',
            'switcher.ja-JP': '日本語',
            'switcher.en-US': 'English',
            'switcher.ko-KR': '한국어',
            'common.dialog.unauthorized': 'Backend requires login. Opening login page...',
            'common.dialog.connect-notice': 'Pixiv download script first-run hint\n\nIf you use an external server instead of localhost, replace this userscript header line:\n  // @connect      YOUR_SERVER_HOST\nwith your real server IP or domain, for example:\n  // @connect      192.168.1.100\n\nPath: Tampermonkey dashboard -> target script -> Edit -> Save\n\nOr use the web UI directly:\n{serverBase}/login.html\n\n(This hint is shown only once)',
            'common.option.verify-history-files.tooltip': 'Checks all recorded illustration, manga and Ugoira pages. Missing or empty files are downloaded again; check failures are reported as errors. History is kept, and deleted works follow the re-download setting.',
            'common.option.redownload-deleted.tooltip': 'Works deleted from the gallery keep a deletion mark. When unchecked (default) they are treated as already downloaded and skipped; when checked they are re-downloaded and the mark is cleared on success.',
            'single.title': 'Pixiv Downloader (Java Backend)',
            'single.action.collapse': 'Collapse',
            'single.fab.title': 'Pixiv Downloader (Java Backend)',
            'single.menu.open': 'Open Pixiv single-artwork downloader panel',
            'single.status.ready': '⬇️ This artwork can be downloaded',
            'single.button.download': '📥 Download via Backend',
            'single.option.bookmark': 'Auto-bookmark after download',
            'single.option.skip-history': 'Skip download history',
            'single.option.verify-history-files': 'Verify saved directory',
            'single.option.redownload-deleted': 'Allow re-downloading deleted works',
            'single.artwork-id': 'Artwork ID: {id}',
            'single.backend.checking': 'Checking backend status...',
            'single.backend.available': '✅ Backend available',
            'single.backend.unavailable': '❌ Backend unavailable',
            'single.info': 'Uses the Java backend and keeps the full folder structure',
            'single.menu.download': 'Download current artwork via backend',
            'single.menu.server': '⚙️ Set backend server URL',
            'single.prompt.server': 'Enter backend server URL (without trailing slash):',
            'single.alert.server-updated': 'Server URL updated: {serverBase}',
            'single.alert.no-artwork-id': 'Cannot detect artwork ID',
            'single.alert.backend-not-running': 'Backend is not running.\nPlease make sure the Java Spring server is available at {serverBase}',
            'single.alert.history-skipped': 'Artwork {artworkId} already exists in download history and was skipped.',
            'single.alert.history-skipped-deleted': 'Artwork {artworkId} was downloaded before but deleted from the gallery; skipped. Enable "Allow re-downloading deleted works" to download it again.',
            'single.alert.start-download': 'Starting download for artwork {artworkId}...',
            'single.alert.no-images': 'No images found',
            'single.alert.download-submitted': 'Download task submitted to backend.\n{typeHint}\n{message}',
            'single.alert.download-failed': 'Download failed: {message}',
            'single.type.ugoira': 'Animated illustration (will be converted to WebP)',
            'single.type.images': 'Images: {count}',
            'single.type.novel': 'Novel ({format})',
            'single.novel.title': 'Pixiv Novel Downloader (Java Backend)',
            'single.novel.status.ready': '⬇️ This novel can be downloaded',
            'single.novel.button.download': '📥 Download novel via Backend',
            'single.novel.id': 'Novel ID: {id}',
            'single.novel.format-label': 'Novel format:',
            'single.novel.format-txt': 'Plain text (TXT)',
            'single.novel.format-html': 'Web page (HTML)',
            'single.novel.format-epub': 'eBook (EPUB)',
            'single.novel.menu.download': 'Download current novel via backend',
            'single.alert.no-novel-id': 'Cannot detect novel ID',
            'single.alert.novel-history-skipped': 'Novel {novelId} already exists in download history and was skipped.',
            'single.alert.novel-history-skipped-deleted': 'Novel {novelId} was downloaded before but deleted from the gallery; skipped. Enable "Allow re-downloading deleted works" to download it again.',
            'single.alert.novel-start-download': 'Starting download for novel {novelId}...'
        },
        'zh-CN': {
            "common.bookmark.csrf-missing": "无法获取 Pixiv CSRF token，请检查是否已登录 Pixiv。",
            "common.bookmark.request-failed": "Pixiv 请求失败。",
            "common.bookmark.login-required": "收藏失败，请重新登录 Pixiv。",
            'switcher.label': '语言',
            'switcher.zh-CN': '简体中文',
            'switcher.zh-Hant': '繁體中文',
            'switcher.ja-JP': '日本語',
            'switcher.en-US': 'English',
            'common.dialog.unauthorized': '后端服务需要登录验证，即将为您打开登录页面...',
            'common.dialog.connect-notice': 'Pixiv 下载脚本初始化提示\n\n如果您使用外部服务器（非 localhost），需将脚本头部的：\n  // @connect      YOUR_SERVER_HOST\n替换为实际的服务器 IP 或域名，例如：\n  // @connect      192.168.1.100\n\n修改路径：Tampermonkey 管理面板 -> 对应脚本 -> 编辑 -> 保存\n\n或者直接通过网页端下载作品（无需脚本）：\n{serverBase}/login.html\n\n（此提示只显示一次）',
            'common.option.verify-history-files.tooltip': '检查已登记的插画、漫画和动图是否完整，缺页或空文件会重新下载，检测出错则报错。历史记录会保留，已删除作品按重下设置处理。',
            'common.option.redownload-deleted.tooltip': '通过画廊删除的作品会保留删除标记：不勾选（默认）时视为已下载而跳过；勾选后重新下载，成功后删除标记自动清除',
            'single.title': 'Pixiv下载器 (Java后端)',
            'single.action.collapse': '收起',
            'single.fab.title': 'Pixiv 单作品下载器 (Java后端)',
            'single.menu.open': '打开 Pixiv 单作品下载器面板',
            'single.status.ready': '⬇️ 可下载此作品',
            'single.button.download': '📥 通过后端下载',
            'single.option.bookmark': '下载后自动收藏',
            'single.option.skip-history': '跳过历史下载',
            'single.option.verify-history-files': '实际目录检测',
            'single.option.redownload-deleted': '允许已删除的作品被重新下载',
            'single.artwork-id': '作品ID: {id}',
            'single.backend.checking': '检查后端状态...',
            'single.backend.available': '✅ 后端服务可用',
            'single.backend.unavailable': '❌ 后端服务未启动',
            'single.info': '使用Java后端服务下载，支持完整文件夹结构',
            'single.menu.download': '通过后端下载当前作品',
            'single.menu.server': '⚙️ 设置服务器地址',
            'single.prompt.server': '请输入后端服务器地址（不含末尾斜杠）:',
            'single.alert.server-updated': '服务器地址已更新为: {serverBase}',
            'single.alert.no-artwork-id': '无法获取作品ID',
            'single.alert.backend-not-running': '后端下载服务未启动！\n请确保Java Spring程序正在 {serverBase} 运行',
            'single.alert.history-skipped': '作品 {artworkId} 已存在于下载历史中，已跳过本次下载。',
            'single.alert.history-skipped-deleted': '作品 {artworkId} 已经下载过，但被画廊删除，已跳过本次下载。勾选「允许已删除的作品被重新下载」可重新下载。',
            'single.alert.start-download': '开始下载作品 {artworkId} 的图片...',
            'single.alert.no-images': '未找到图片',
            'single.alert.download-submitted': '下载任务已提交到后端处理！\n{typeHint}\n{message}',
            'single.alert.download-failed': '下载失败: {message}',
            'single.type.ugoira': '动图（将合成为WebP）',
            'single.type.images': '图片数量: {count}张',
            'single.type.novel': '小说（{format}）',
            'single.novel.title': 'Pixiv小说下载器 (Java后端)',
            'single.novel.status.ready': '⬇️ 可下载此小说',
            'single.novel.button.download': '📥 通过后端下载小说',
            'single.novel.id': '小说ID: {id}',
            'single.novel.format-label': '小说格式:',
            'single.novel.format-txt': '纯文本（TXT）',
            'single.novel.format-html': '网页（HTML）',
            'single.novel.format-epub': '电子书（EPUB）',
            'single.novel.menu.download': '通过后端下载当前小说',
            'single.alert.no-novel-id': '无法获取小说ID',
            'single.alert.novel-history-skipped': '小说 {novelId} 已存在于下载历史中，已跳过本次下载。',
            'single.alert.novel-history-skipped-deleted': '小说 {novelId} 已经下载过，但被画廊删除，已跳过本次下载。勾选「允许已删除的作品被重新下载」可重新下载。',
            'single.alert.novel-start-download': '开始下载小说 {novelId} ...'
        },
        'zh-Hant': {
            "common.bookmark.csrf-missing": "無法取得 Pixiv CSRF token，請檢查是否已登入 Pixiv。",
            "common.bookmark.request-failed": "Pixiv 請求失敗。",
            "common.bookmark.login-required": "收藏失敗，請重新登入 Pixiv。",
            'switcher.label': '語言',
            'switcher.zh-CN': '簡體中文',
            'switcher.zh-Hant': '繁體中文',
            'switcher.ja-JP': '日本語',
            'switcher.en-US': 'English',
            'common.dialog.unauthorized': '後端服務需要登入驗證，即將為你開啟登入頁面…',
            'common.dialog.connect-notice': 'Pixiv 下載腳本首次執行提示\n\n如果你使用外部伺服器（非 localhost），需要將腳本標頭中的：\n  // @connect      YOUR_SERVER_HOST\n替換為實際的伺服器 IP 或網域，例如：\n  // @connect      192.168.1.100\n\n修改路徑：Tampermonkey 管理面板 → 對應腳本 → 編輯 → 儲存\n\n或直接透過網頁端下載作品（不需腳本）：\n{serverBase}/login.html\n\n（此提示只顯示一次）',
            'common.option.verify-history-files.tooltip': '檢查已登記的插畫、漫畫和動圖是否完整，缺頁或空檔案會重新下載，檢查出錯則回報錯誤。歷史記錄會保留，已刪除作品依重新下載設定處理。',
            'common.option.redownload-deleted.tooltip': '透過畫廊刪除的作品會保留刪除標記：未勾選（預設）時視為已下載並略過；勾選後重新下載，成功後自動清除刪除標記',
            'single.title': 'Pixiv 下載器（Java 後端）',
            'single.action.collapse': '收起',
            'single.fab.title': 'Pixiv 單一作品下載器（Java 後端）',
            'single.menu.open': '開啟 Pixiv 單一作品下載器面板',
            'single.status.ready': '⬇️ 可以下載此作品',
            'single.button.download': '📥 透過後端下載',
            'single.option.bookmark': '下載後自動收藏',
            'single.option.skip-history': '略過下載歷史',
            'single.option.verify-history-files': '檢查實際目錄',
            'single.option.redownload-deleted': '允許重新下載已刪除的作品',
            'single.artwork-id': '作品 ID：{id}',
            'single.backend.checking': '正在檢查後端狀態…',
            'single.backend.available': '✅ 後端服務可用',
            'single.backend.unavailable': '❌ 後端服務未啟動',
            'single.info': '使用 Java 後端服務下載，支援完整資料夾結構',
            'single.menu.download': '透過後端下載目前作品',
            'single.menu.server': '⚙️ 設定伺服器位址',
            'single.prompt.server': '請輸入後端伺服器位址（不含結尾斜線）：',
            'single.alert.server-updated': '伺服器位址已更新為：{serverBase}',
            'single.alert.no-artwork-id': '無法取得作品 ID',
            'single.alert.backend-not-running': '後端下載服務未啟動！\n請確認 Java Spring 程式正在 {serverBase} 執行',
            'single.alert.history-skipped': '作品 {artworkId} 已存在於下載歷史中，已略過此次下載。',
            'single.alert.history-skipped-deleted': '作品 {artworkId} 已下載過，但已被畫廊刪除，因此略過此次下載。勾選「允許重新下載已刪除的作品」即可再次下載。',
            'single.alert.start-download': '正在下載作品 {artworkId} 的圖片…',
            'single.alert.no-images': '找不到圖片',
            'single.alert.download-submitted': '下載工作已提交至後端處理！\n{typeHint}\n{message}',
            'single.alert.download-failed': '下載失敗：{message}',
            'single.type.ugoira': '動圖（將合成為 WebP）',
            'single.type.images': '圖片數量：{count} 張',
            'single.type.novel': '小說（{format}）',
            'single.novel.title': 'Pixiv 小說下載器（Java 後端）',
            'single.novel.status.ready': '⬇️ 可以下載此小說',
            'single.novel.button.download': '📥 透過後端下載小說',
            'single.novel.id': '小說 ID：{id}',
            'single.novel.format-label': '小說格式：',
            'single.novel.format-txt': '純文字（TXT）',
            'single.novel.format-html': '網頁（HTML）',
            'single.novel.format-epub': '電子書（EPUB）',
            'single.novel.menu.download': '透過後端下載目前小說',
            'single.alert.no-novel-id': '無法取得小說 ID',
            'single.alert.novel-history-skipped': '小說 {novelId} 已存在於下載歷史中，已略過此次下載。',
            'single.alert.novel-history-skipped-deleted': '小說 {novelId} 已下載過，但已被畫廊刪除，因此略過此次下載。勾選「允許重新下載已刪除的作品」即可再次下載。',
            'single.alert.novel-start-download': '正在下載小說 {novelId}…'
        },
        'ja-JP': {
            "common.bookmark.csrf-missing": "Pixiv の CSRF トークンを取得できません。Pixiv にログインしているか確認してください。",
            "common.bookmark.request-failed": "Pixiv へのリクエストに失敗しました。",
            "common.bookmark.login-required": "ブックマークに失敗しました。Pixiv に再度ログインしてください。",
            'switcher.label': '言語',
            'switcher.zh-CN': '簡体字中国語',
            'switcher.zh-Hant': '繁体字中国語',
            'switcher.en-US': 'English',
            'switcher.ja-JP': '日本語',
            'common.dialog.unauthorized': 'バックエンドサービスへのログインが必要です。ログインページを開きます…',
            'common.dialog.connect-notice': 'Pixiv ダウンロードスクリプトの初回実行案内\n\nlocalhost 以外の外部サーバーを使う場合は、Userscript ヘッダーの次の行を：\n  // @connect      YOUR_SERVER_HOST\n実際のサーバー IP またはドメインに置き換えてください。例：\n  // @connect      192.168.1.100\n\n変更場所：Tampermonkey 管理画面 → 対象スクリプト → 編集 → 保存\n\nまたは Web 版から直接ダウンロードできます（スクリプト不要）：\n{serverBase}/login.html\n\n（この案内は 1 回だけ表示されます）',
            'common.option.verify-history-files.tooltip': '記録済みのイラスト・漫画・うごイラの全ページを確認します。ファイルの欠落や空ファイルがあれば再ダウンロードし、確認に失敗した場合はエラーを表示します。履歴は保持され、削除済みの作品は再ダウンロード設定に従います。',
            'common.option.redownload-deleted.tooltip': 'ギャラリーから削除した作品には削除マークが残ります。オフ（デフォルト）ではダウンロード済みとして扱いスキップし、オンにすると再ダウンロードして成功時にマークを消去します。',
            'single.title': 'Pixiv ダウンローダー（Java バックエンド）',
            'single.action.collapse': '折りたたむ',
            'single.fab.title': 'Pixiv 単一作品ダウンローダー（Java バックエンド）',
            'single.menu.open': 'Pixiv 単一作品ダウンローダーパネルを開く',
            'single.status.ready': '⬇️ この作品をダウンロードできます',
            'single.button.download': '📥 バックエンド経由でダウンロード',
            'single.option.bookmark': 'ダウンロード後に自動でブックマーク',
            'single.option.skip-history': 'ダウンロード履歴をスキップ',
            'single.option.verify-history-files': '保存先ディレクトリを確認',
            'single.option.redownload-deleted': '削除済み作品の再ダウンロードを許可',
            'single.artwork-id': '作品 ID：{id}',
            'single.backend.checking': 'バックエンドの状態を確認中…',
            'single.backend.available': '✅ バックエンドを利用できます',
            'single.backend.unavailable': '❌ バックエンドを利用できません',
            'single.info': 'Java バックエンドを使い、完全なフォルダー構成を維持します',
            'single.menu.download': 'バックエンド経由で現在の作品をダウンロード',
            'single.menu.server': '⚙️ バックエンドサーバー URL を設定',
            'single.prompt.server': 'バックエンドサーバー URL を入力してください（末尾のスラッシュは不要）：',
            'single.alert.server-updated': 'サーバー URL を更新しました：{serverBase}',
            'single.alert.no-artwork-id': '作品 ID を検出できません',
            'single.alert.backend-not-running': 'バックエンドが実行されていません。\nJava Spring サーバーが {serverBase} で利用可能か確認してください',
            'single.alert.history-skipped': '作品 {artworkId} はダウンロード履歴にすでに存在するため、スキップしました。',
            'single.alert.history-skipped-deleted': '作品 {artworkId} は以前ダウンロードされましたが、ギャラリーから削除されているためスキップしました。「削除済み作品の再ダウンロードを許可」を有効にすると再度ダウンロードできます。',
            'single.alert.start-download': '作品 {artworkId} のダウンロードを開始中…',
            'single.alert.no-images': '画像が見つかりません',
            'single.alert.download-submitted': 'ダウンロードタスクをバックエンドに送信しました。\n{typeHint}\n{message}',
            'single.alert.download-failed': 'ダウンロードに失敗しました：{message}',
            'single.type.ugoira': 'アニメーション（WebP に変換されます）',
            'single.type.images': '画像：{count} 枚',
            'single.type.novel': '小説（{format}）',
            'single.novel.title': 'Pixiv 小説ダウンローダー（Java バックエンド）',
            'single.novel.status.ready': '⬇️ この小説をダウンロードできます',
            'single.novel.button.download': '📥 バックエンド経由で小説をダウンロード',
            'single.novel.id': '小説 ID：{id}',
            'single.novel.format-label': '小説形式：',
            'single.novel.format-txt': 'プレーンテキスト（TXT）',
            'single.novel.format-html': 'Web ページ（HTML）',
            'single.novel.format-epub': '電子書籍（EPUB）',
            'single.novel.menu.download': 'バックエンド経由で現在の小説をダウンロード',
            'single.alert.no-novel-id': '小説 ID を検出できません',
            'single.alert.novel-history-skipped': '小説 {novelId} はダウンロード履歴にすでに存在するため、スキップしました。',
            'single.alert.novel-history-skipped-deleted': '小説 {novelId} は以前ダウンロードされましたが、ギャラリーから削除されているためスキップしました。「削除済み作品の再ダウンロードを許可」を有効にすると再度ダウンロードできます。',
            'single.alert.novel-start-download': '小説 {novelId} のダウンロードを開始中…'
        },
        'ko-KR': {
            "common.bookmark.csrf-missing": "Pixiv CSRF 토큰을 가져오지 못했습니다. Pixiv에 로그인되어 있는지 확인하세요.",
            "common.bookmark.request-failed": "Pixiv 요청에 실패했습니다.",
            "common.bookmark.login-required": "즐겨찾기에 추가하지 못했습니다. Pixiv에 다시 로그인하세요.",
            'switcher.label': '언어',
            'switcher.zh-CN': '简体中文',
            'switcher.zh-Hant': '繁體中文',
            'switcher.ja-JP': '日本語',
            'switcher.en-US': 'English',
            'switcher.ko-KR': '한국어',
            'common.dialog.unauthorized': '백엔드 서비스에 로그인해야 합니다. 로그인 페이지를 엽니다...',
            'common.dialog.connect-notice': 'Pixiv 다운로드 스크립트 최초 실행 안내\n\nlocalhost가 아닌 외부 서버를 사용하는 경우 사용자 스크립트 헤더의 다음 줄을 실제 서버 IP 또는 도메인으로 바꾸세요:\n  // @connect      YOUR_SERVER_HOST\n예: \n  // @connect      192.168.1.100\n\n변경 경로: Tampermonkey 대시보드 → 대상 스크립트 → 편집 → 저장\n\n또는 웹 UI에서 직접 사용할 수 있습니다(스크립트 불필요):\n{serverBase}/login.html\n\n(이 안내는 한 번만 표시됩니다)',
            'common.option.verify-history-files.tooltip': '기록된 일러스트·만화·우고이라의 모든 페이지를 확인합니다. 파일이 없거나 비어 있으면 다시 다운로드하며, 확인에 실패하면 오류를 표시합니다. 기록은 유지되며 삭제된 작품은 다시 다운로드 설정에 따라 처리됩니다.',
            'common.option.redownload-deleted.tooltip': '갤러리에서 삭제한 작품은 삭제 표시가 유지됩니다. 선택하지 않으면(기본값) 이미 다운로드된 것으로 처리하여 건너뛰고, 선택하면 다시 다운로드한 후 성공 시 표시를 지웁니다.',
            'single.title': 'Pixiv 다운로드 도구(Java 백엔드)',
            'single.action.collapse': '접기',
            'single.fab.title': 'Pixiv 다운로드 도구(Java 백엔드)',
            'single.menu.open': 'Pixiv 단일 작품 다운로드 패널 열기',
            'single.status.ready': '⬇️ 이 작품을 다운로드할 수 있습니다',
            'single.button.download': '📥 백엔드를 통해 다운로드',
            'single.option.bookmark': '다운로드 후 자동으로 즐겨찾기에 추가',
            'single.option.skip-history': '다운로드 기록 건너뛰기',
            'single.option.verify-history-files': '저장된 디렉터리 확인',
            'single.option.redownload-deleted': '삭제된 작품 다시 다운로드 허용',
            'single.artwork-id': '작품 ID: {id}',
            'single.backend.checking': '백엔드 상태 확인 중...',
            'single.backend.available': '✅ 백엔드 사용 가능',
            'single.backend.unavailable': '❌ 백엔드 사용 불가',
            'single.info': 'Java 백엔드를 사용하며 전체 폴더 구조를 유지합니다',
            'single.menu.download': '백엔드를 통해 현재 작품 다운로드',
            'single.menu.server': '⚙️ 백엔드 서버 URL 설정',
            'single.prompt.server': '백엔드 서버 URL을 입력하세요(끝의 슬래시 제외):',
            'single.alert.server-updated': '서버 URL이 업데이트되었습니다: {serverBase}',
            'single.alert.no-artwork-id': '작품 ID를 감지할 수 없습니다',
            'single.alert.backend-not-running': '백엔드가 실행 중이 아닙니다.\nJava Spring 서버를 {serverBase}에서 사용할 수 있는지 확인하세요',
            'single.alert.history-skipped': '작품 {artworkId}이(가) 이미 다운로드 기록에 있어 건너뛰었습니다.',
            'single.alert.history-skipped-deleted': '작품 {artworkId}은(는) 이전에 다운로드되었지만 갤러리에서 삭제되어 건너뛰었습니다. 「삭제된 작품 다시 다운로드 허용」을 활성화하면 다시 다운로드할 수 있습니다.',
            'single.alert.start-download': '작품 {artworkId} 다운로드를 시작합니다...',
            'single.alert.no-images': '이미지를 찾을 수 없습니다',
            'single.alert.download-submitted': '다운로드 작업을 백엔드에 제출했습니다.\n{typeHint}\n{message}',
            'single.alert.download-failed': '다운로드 실패: {message}',
            'single.type.ugoira': '움직이는 이미지(WebP로 변환됨)',
            'single.type.images': '이미지: {count}개',
            'single.type.novel': '소설({format})',
            'single.novel.title': 'Pixiv 소설 다운로드 도구(Java 백엔드)',
            'single.novel.status.ready': '⬇️ 이 소설을 다운로드할 수 있습니다',
            'single.novel.button.download': '📥 백엔드를 통해 소설 다운로드',
            'single.novel.id': '소설 ID: {id}',
            'single.novel.format-label': '소설 형식:',
            'single.novel.format-txt': '일반 텍스트(TXT)',
            'single.novel.format-html': '웹 페이지(HTML)',
            'single.novel.format-epub': '전자책(EPUB)',
            'single.novel.menu.download': '백엔드를 통해 현재 소설 다운로드',
            'single.alert.no-novel-id': '소설 ID를 감지할 수 없습니다',
            'single.alert.novel-history-skipped': '소설 {novelId}이(가) 이미 다운로드 기록에 있어 건너뛰었습니다.',
            'single.alert.novel-history-skipped-deleted': '소설 {novelId}은(는) 이전에 다운로드되었지만 갤러리에서 삭제되어 건너뛰었습니다. 「삭제된 작품 다시 다운로드 허용」을 활성화하면 다시 다운로드할 수 있습니다.',
            'single.alert.novel-start-download': '소설 {novelId} 다운로드를 시작합니다...'
        }
    });

    const t = (key, fallback, args) => PixivUserscriptI18n.t(key, fallback, args);

    const USERSCRIPT_DOWNLOAD_OPTIONS_KEY = 'pixiv_single_download_options';

    // >>> SHARED:download-options-i18n.js
    PixivUserscriptI18n.register({
        'en-US': {
            'queue.upload.label': 'Object storage upload',
            'packet.reason.retry-later': "The source is temporarily unavailable.",
            'packet.reason.unknown': "This Packet needs attention before it can continue.",
            'packet.resume': "Resume selected packet",
            'packet.retry-finalization': "Retry post-download actions",
            'packet.reason.schedule.work.finalizer-failed': "Some post-download actions failed. Resume the selected packet to retry them.",
            'pixiv.novel.series-merge-failed': "The chapters were downloaded. Creating the collected edition failed.",
            'pixiv.novel.series-merged': "Collected edition created.",
            'download.rebuild.target-exists': "Cannot replace the output file. Check the existing file before retrying.",
            'download.selection.layout-changed': "The source, page count, folder or output settings changed. Omit pages to rebuild the whole artwork.",
            'download.selection.library-registered': "The artwork is registered. Read its saved pages or submit the whole work to replace its outputs.",
            'download.rebuild.output-in-use': "Another work references a path this download needs to create, replace or remove, or a concurrent operation is using it. The download stopped and the existing files were kept.",
            'packet.reason.batch.work-failed': "Some works failed to download. You can retry the failed works.",
            'packet.reason.batch.work.capacity-exceeded': "This Packet has more works than a single Packet can hold. Narrow the source range and add it again.",
            'packet.reason.batch.discovery-incomplete': "Some works have not been processed yet. Resume to keep downloading.",
            'packet.reason.batch.credentials-required': "The app restarted, so acquisition credentials kept only in memory are no longer valid. Use the selected credentials to rebind them.",
            'packet.reason.batch.account-changed': "The selected credentials do not match the account bound to this source.",
            'packet.reason.batch.execution-failed': "The Packet hit an error while running. Check the server log.",
            'packet.reason.batch.dispatch-failed': "The Packet could not start. Check the server log.",
            'packet.reason.batch.operation-failed': "A Packet operation failed. Check the server log.",
            'packet.reason.schedule.error.source-publication-changed': "The download source was updated, so this Packet cannot continue. Reload the page and add the works again.",
            'packet.reason.schedule.error.execution-capability-unavailable': "The download source or its executor plugin is currently unavailable.",
            'packet.reason.schedule.error.definition-invalid': "The source parameters of this Packet are invalid.",
            'packet.reason.auth.program.forbidden': "The program key does not have permission to run this Packet.",
            'pixiv.illust.fetch-failed': "Could not fetch artwork information. Try again.",
            'pixiv.illust.access-unavailable': "The current credentials cannot access this artwork.",
            'pixiv.illust.gone': "The artwork is unavailable or access is restricted.",
            'pixiv.illust.http': "Pixiv returned HTTP {status} while fetching the artwork.",
            'pixiv.illust.download-failed': "The artwork download did not finish. Try again.",
            'pixiv.illust.images-empty': "Pixiv returned an incomplete list of images.",
            'pixiv.illust.ugoira-empty': "Pixiv did not return a download URL for the animation.",
            'pixiv.illust.page-selection-invalid': "The selected pages are unavailable for this artwork.",
            'pixiv.illust.id-invalid': "The artwork ID is invalid.",
            'pixiv.illust.payload-invalid': "Invalid artwork task data. Add the artwork again.",
            'pixiv.novel.fetch-retryable': "Could not fetch the novel. Try again.",
            'pixiv.novel.download-incomplete': "The novel download is incomplete.",
            'pixiv.novel.download-retryable': "Could not download the novel. Try again.",
            'pixiv.novel.not-found': "The novel is unavailable or access is restricted.",
            'pixiv.novel.response-invalid': "Pixiv returned invalid novel data.",
            'pixiv.novel.execution-lane-failed': "Could not run the novel download. Try again.",
            'pixiv.credential.invalid': "Update your Pixiv credentials and try again.",
            'packet.cleared': "Cleared {count} candidate packets.",
            'packet.none-to-clear': "There are no candidate packets to clear. Manage submitted packets in their details.",
            'packet.clear-processed': "Clear request processed. Check the candidate list.",
            'packet.workbench': "Open backend queue",
            'packet.source-unavailable': "Download source unavailable",
            'packet.previous': "Previous works",
            'packet.next': "Next works",
            'packet.select': "Select a packet",
            'packet.previous-packets': "Previous packets",
            'packet.next-packets': "Next packets",
            'packet.clear': "Clear the unsubmitted candidates?",
            'packet.auto-idle': "Automatically submit when idle",
            'packet.auto-busy': "Automatically submit additions while downloads are running",
            'packet.group-count': "{count} packets",
            'packet.legacy-found': "Old queue: {count} works",
            'packet.legacy-import': "Import old queue",
            'packet.legacy-discard': "Discard old queue",
            'packet.legacy-confirm-discard': "Discard {count} works from the old queue? Downloaded files are not affected.",
            'packet.legacy-imported': "Added {count} works from the old queue to the candidate batch",
            'packet.legacy-changed': "The old queue changed. Review it and try again.",
            'packet.legacy-unconfirmed': "The server could not confirm every work. The old entries are still available. Check the packets and remove any invalid packet before retrying.",
            'packet.selection-changed': "The packet or its group members changed. Review the selection and try again.",
            'packet.retry-credentials': "Rebind credentials in the backend queue before retrying all works.",
            'packet.none-applied': "No packets qualify for this action. Check the queue status.",
            'packet.action-unconfirmed': "Could not confirm the result. Refresh the queue and check its status.",
            'packet.invalid-image-delay': "Enter an image interval from 0 to 2147483647 milliseconds in whole numbers.",
            'packet.capacity-auto': "The limit is {count} packets. Automatic reclamation is on. Remove packets or raise the limit.",
            'packet.capacity-manual': "The limit is {count} packets. Turn on automatic reclamation or raise the limit in Settings.",
            'packet.state.candidate': "Candidate batch",
            'packet.state.queued': "Queued",
            'packet.state.running': "Running",
            'packet.state.pausing': "Pausing",
            'packet.state.paused': "Paused",
            'packet.state.cancelling': "Cancelling",
            'packet.state.cancelled': "Cancelled",
            'packet.state.failed': "Failed",
            'packet.state.completed': "Completed",
            'packet.state.suspended': "Needs attention",
            'packet.state.retry_later': "Waiting to retry",
            'download.options.title': 'More download options',
            'download.options.content': 'Content rating', 'download.options.all': 'All',
            'download.options.safe': 'All ages only', 'download.options.r18plus': 'R-18 + R-18G',
            'download.options.r18': 'R-18 only', 'download.options.r18g': 'R-18G only',
            'download.options.ai': 'AI-generated works', 'download.options.exclude': 'Exclude', 'download.options.only': 'Only',
            'download.options.type': 'Image type', 'download.options.illust': 'Illustration',
            'download.options.manga': 'Manga', 'download.options.ugoira': 'Ugoira',
            'download.options.tagsExact': 'Exact tags (comma-separated, all required)',
            'download.options.tagsFuzzy': 'Partial tags (comma-separated, all required)',
            'download.options.bookmark': 'Pixiv bookmarks', 'download.options.page': 'Image pages',
            'download.options.words': 'Novel words', 'download.options.min': 'Minimum', 'download.options.max': 'Maximum',
            'download.options.fileNameTemplate': 'Filename template',
            'download.options.template-hint': 'Blank uses the server default. Example: {artwork_title}_{artwork_id}_p{page}',
            'download.options.collection': 'Local collection', 'download.options.none': 'Do not add to a collection',
            'download.options.refresh': 'Refresh collections',
            'download.options.autoTranslate': 'Automatically translate new novels',
            'download.options.autoTranslateLanguage': 'Translation language',
            'download.options.autoTranslateSegmentSize': 'Segment size (0 = whole chapter)',
            'download.options.autoTranslateMerge': 'Merge translated series',
            'download.options.autoTranslateMergeFormat': 'Merged translation format',
            'download.options.admin': 'Log in to the backend as an administrator; translation also requires configured AI.',
            'download.options.live': 'Changes apply to work that has not started. Running downloads keep their submitted settings.',
            'download.options.filtered': 'Skipped — does not match the current filters',
            'download.options.unavailable': 'Cannot read backend data. Check the server address, login and installed plugins.',
            'download.options.collection-changed': 'The selected collection is no longer available. Refresh and select it again.',
            'download.options.invalid': 'Check the filename template, language and segment size.',
            'download.options.translate.QUEUED': 'Translation queued',
            'download.options.translate.WAITING_SERIES': 'Waiting for earlier chapters ({pending})',
            'download.options.translate.RESOLVING': 'Preparing translation',
            'download.options.translate.TRANSLATING': 'Translating ({seconds}s)',
            'download.options.translate.MERGING': 'Merging translations',
            'download.options.translate.DONE': 'Translation complete',
            'download.options.translate.SAME_LANGUAGE': 'Already in the target language',
            'download.options.translate.FAILED': 'Translation failed; the download is saved',
            'download.options.translate.UNAVAILABLE': 'Translation status unavailable; check the backend',
            'download.options.translate.STOPPED': 'Stopped checking translation status; check the backend'
        },
        'zh-CN': {
            'queue.upload.label': '对象存储上传',
            'packet.reason.retry-later': "来源暂时不可用。",
            'packet.reason.unknown': "下载包需要处理后才能继续。",
            'packet.resume': "继续所选下载包",
            'packet.retry-finalization': "重试下载后操作",
            'packet.reason.schedule.work.finalizer-failed': "部分下载后操作失败，可继续所选下载包以重试。",
            'pixiv.novel.series-merge-failed': "章节已下载。系列合订失败。",
            'pixiv.novel.series-merged': "系列合订完成。",
            'download.rebuild.target-exists': "无法替换目标文件。请检查现有文件后重试。",
            'download.selection.layout-changed': "选页下载的来源、页数、目录或输出设置已变更。请省略 pages，提交整部作品以重新下载。",
            'download.selection.library-registered': "作品已登记。可直接读取保存的页面，需要重新输出时请提交整部作品。",
            'download.rebuild.output-in-use': "要新建、替换或清理的路径已被其他作品引用，或正被另一项操作使用。本次下载已停止，已有文件已保留。",
            'packet.reason.batch.work-failed': "部分作品下载失败，可以重试失败的作品。",
            'packet.reason.batch.work.capacity-exceeded': "作品数量超过单个下载包的上限，请缩小来源范围后重新添加。",
            'packet.reason.batch.discovery-incomplete': "还有作品没有处理完，继续即可接着下载。",
            'packet.reason.batch.credentials-required': "应用重启后，只保存在内存中的采集凭据已失效，请使用当前凭据重新绑定。",
            'packet.reason.batch.account-changed': "所选凭据与此来源绑定的账号不符。",
            'packet.reason.batch.execution-failed': "下载包执行时出错，请查看服务端日志。",
            'packet.reason.batch.dispatch-failed': "下载包未能启动，请查看服务端日志。",
            'packet.reason.batch.operation-failed': "下载包操作失败，请查看服务端日志。",
            'packet.reason.schedule.error.source-publication-changed': "下载来源已更新，此下载包无法继续，请刷新页面后重新添加作品。",
            'packet.reason.schedule.error.execution-capability-unavailable': "下载来源或执行插件当前不可用。",
            'packet.reason.schedule.error.definition-invalid': "下载包的来源参数无效。",
            'packet.reason.auth.program.forbidden': "程序密钥没有执行此下载包的权限。",
            'pixiv.illust.fetch-failed': "获取插画信息失败，请重试。",
            'pixiv.illust.access-unavailable': "当前凭据无法访问此作品。",
            'pixiv.illust.gone': "作品不存在或无权查看。",
            'pixiv.illust.http': "获取作品时 Pixiv 返回了 HTTP {status}。",
            'pixiv.illust.download-failed': "作品下载未完成，请重试。",
            'pixiv.illust.images-empty': "Pixiv 返回的图片列表不完整。",
            'pixiv.illust.ugoira-empty': "Pixiv 未返回动图下载地址。",
            'pixiv.illust.page-selection-invalid': "所选页不适用于此作品。",
            'pixiv.illust.id-invalid': "作品 ID 无效。",
            'pixiv.illust.payload-invalid': "插画任务数据无效，请重新添加作品。",
            'pixiv.novel.fetch-retryable': "获取小说失败，请重试。",
            'pixiv.novel.download-incomplete': "小说下载未完成。",
            'pixiv.novel.download-retryable': "小说下载失败，请重试。",
            'pixiv.novel.not-found': "小说不存在或无权查看。",
            'pixiv.novel.response-invalid': "Pixiv 返回的小说数据无效。",
            'pixiv.novel.execution-lane-failed': "无法执行小说下载任务，请重试。",
            'pixiv.credential.invalid': "当前 Pixiv 凭据无效，请更新后重试。",
            'packet.cleared': "已清空 {count} 个候选包。",
            'packet.none-to-clear': "没有可清空的候选包。已经提交的下载包可在包详情中管理。",
            'packet.clear-processed': "已处理清空请求。请查看候选包列表。",
            'packet.workbench': "查看后端队列",
            'packet.source-unavailable': "下载来源不可用",
            'packet.previous': "上一页作品",
            'packet.next': "下一页作品",
            'packet.select': "选择工作包",
            'packet.previous-packets': "上一页工作包",
            'packet.next-packets': "下一页工作包",
            'packet.clear': "清空尚未提交的候选包？",
            'packet.auto-idle': "空闲时加入作品自动提交",
            'packet.auto-busy': "入队时已有下载任务则自动提交",
            'packet.group-count': "{count} 个下载包",
            'packet.legacy-found': "旧版队列 {count} 个作品",
            'packet.legacy-import': "导入旧版队列",
            'packet.legacy-discard': "丢弃旧版队列",
            'packet.legacy-confirm-discard': "丢弃旧版队列中的 {count} 个作品？已下载的文件不受影响。",
            'packet.legacy-imported': "已从旧版队列加入 {count} 个作品到候选包",
            'packet.legacy-changed': "旧版队列已更改，请核对后重试。",
            'packet.legacy-unconfirmed': "无法确认全部作品已入队，旧记录已保留。请核对下载包，移除无效包后重试。",
            'packet.selection-changed': "下载包或组成员已更改，请核对后重试。",
            'packet.retry-credentials': "请先在后端队列重新绑定凭据，再重试全部。",
            'packet.none-applied': "当前没有符合条件的下载包。请核对队列状态。",
            'packet.action-unconfirmed': "无法确认操作结果，请刷新队列后核对。",
            'packet.invalid-image-delay': "图片间隔须为 0 至 2147483647 毫秒的整数。",
            'packet.capacity-auto': "上限为 {count} 个下载包，已开启自动回收。请清理下载包或提高上限。",
            'packet.capacity-manual': "上限为 {count} 个下载包，自动回收已关闭。可在设置中开启自动回收或提高上限。",
            'packet.state.candidate': "候选包",
            'packet.state.queued': "排队中",
            'packet.state.running': "下载中",
            'packet.state.pausing': "正在暂停",
            'packet.state.paused': "已暂停",
            'packet.state.cancelling': "正在取消",
            'packet.state.cancelled': "已取消",
            'packet.state.failed': "失败",
            'packet.state.completed': "已完成",
            'packet.state.suspended': "等待处理",
            'packet.state.retry_later': "等待重试",
            'download.options.title': '更多下载设置',
            'download.options.content': '内容分级', 'download.options.all': '不限',
            'download.options.safe': '仅全年龄', 'download.options.r18plus': 'R-18 + R-18G',
            'download.options.r18': '仅 R-18', 'download.options.r18g': '仅 R-18G',
            'download.options.ai': 'AI 作品', 'download.options.exclude': '排除', 'download.options.only': '仅此类',
            'download.options.type': '图片类型', 'download.options.illust': '插画',
            'download.options.manga': '漫画', 'download.options.ugoira': '动图',
            'download.options.tagsExact': '精确标签（逗号分隔，全部匹配）',
            'download.options.tagsFuzzy': '模糊标签（逗号分隔，全部匹配）',
            'download.options.bookmark': 'Pixiv 收藏数', 'download.options.page': '图片页数',
            'download.options.words': '小说字数', 'download.options.min': '最小值', 'download.options.max': '最大值',
            'download.options.fileNameTemplate': '文件名模板',
            'download.options.template-hint': '留空使用服务端默认值。例如：{artwork_title}_{artwork_id}_p{page}',
            'download.options.collection': '本地收藏夹', 'download.options.none': '不加入收藏夹',
            'download.options.refresh': '刷新收藏夹',
            'download.options.autoTranslate': '新下载小说自动翻译',
            'download.options.autoTranslateLanguage': '翻译目标语言',
            'download.options.autoTranslateSegmentSize': '分段大小（0 为整章）',
            'download.options.autoTranslateMerge': '合订系列译文',
            'download.options.autoTranslateMergeFormat': '译文合订格式',
            'download.options.admin': '需在后端以管理员身份登录；翻译还需配置 AI。',
            'download.options.live': '更改对尚未开始的任务生效。进行中的下载保留提交时的设置。',
            'download.options.filtered': '跳过 — 不符合当前筛选条件',
            'download.options.unavailable': '无法读取后端数据，请检查服务器地址、登录状态和插件。',
            'download.options.collection-changed': '所选收藏夹已不可用，请刷新后重新选择。',
            'download.options.invalid': '请检查文件名模板、目标语言及分段大小。',
            'download.options.translate.QUEUED': '翻译排队中',
            'download.options.translate.WAITING_SERIES': '等待前面的章节翻译（{pending}）',
            'download.options.translate.RESOLVING': '准备翻译',
            'download.options.translate.TRANSLATING': '翻译中（{seconds} 秒）',
            'download.options.translate.MERGING': '合订译文中',
            'download.options.translate.DONE': '翻译完成',
            'download.options.translate.SAME_LANGUAGE': '已是目标语言',
            'download.options.translate.FAILED': '翻译失败，下载文件已保留',
            'download.options.translate.UNAVAILABLE': '翻译状态不可用，请到后端查看',
            'download.options.translate.STOPPED': '已停止查询翻译状态，请到后端查看'
        },
        'zh-Hant': {
            'queue.upload.label': '物件儲存上傳',
            'packet.reason.retry-later': "來源暫時無法使用。",
            'packet.reason.unknown': "下載包需要處理後才能繼續。",
            'packet.resume': "繼續所選下載包",
            'packet.retry-finalization': "重試下載後操作",
            'packet.reason.schedule.work.finalizer-failed': "部分下載後操作失敗，可繼續所選下載包以重試。",
            'pixiv.novel.series-merge-failed': "章節已下載。系列合訂失敗。",
            'pixiv.novel.series-merged': "系列合訂完成。",
            'download.rebuild.target-exists': "無法取代目標檔案。請檢查現有檔案後重試。",
            'download.selection.layout-changed': "選頁下載的來源、頁數、目錄或輸出設定已變更。請省略 pages，重新下載完整作品。",
            'download.selection.library-registered': "作品已登錄。可直接讀取已儲存的頁面，需要重新輸出時請提交整部作品。",
            'download.rebuild.output-in-use': "要建立、取代或清理的路徑已被其他作品引用，或正由另一項操作使用。已停止下載並保留現有檔案。",
            'packet.reason.batch.work-failed': "部分作品下載失敗，可以重試失敗的作品。",
            'packet.reason.batch.work.capacity-exceeded': "作品數量超過單一下載包的上限，請縮小來源範圍後重新加入。",
            'packet.reason.batch.discovery-incomplete': "還有作品尚未處理完，繼續即可接著下載。",
            'packet.reason.batch.credentials-required': "應用程式重新啟動後，只保存在記憶體中的擷取憑證已失效，請使用目前憑證重新綁定。",
            'packet.reason.batch.account-changed': "所選憑證與此來源綁定的帳號不符。",
            'packet.reason.batch.execution-failed': "下載包執行時發生錯誤，請查看伺服器日誌。",
            'packet.reason.batch.dispatch-failed': "下載包無法啟動，請查看伺服器日誌。",
            'packet.reason.batch.operation-failed': "下載包操作失敗，請查看伺服器日誌。",
            'packet.reason.schedule.error.source-publication-changed': "下載來源已更新，此下載包無法繼續，請重新整理頁面後重新加入作品。",
            'packet.reason.schedule.error.execution-capability-unavailable': "下載來源或執行外掛目前無法使用。",
            'packet.reason.schedule.error.definition-invalid': "下載包的來源參數無效。",
            'packet.reason.auth.program.forbidden': "程式金鑰沒有執行此下載包的權限。",
            'pixiv.illust.fetch-failed': "無法取得插畫資訊，請重試。",
            'pixiv.illust.access-unavailable': "目前的憑證無法存取此作品。",
            'pixiv.illust.gone': "作品不存在或無權檢視。",
            'pixiv.illust.http': "取得作品時 Pixiv 傳回了 HTTP {status}。",
            'pixiv.illust.download-failed': "作品下載未完成，請重試。",
            'pixiv.illust.images-empty': "Pixiv 傳回的圖片清單不完整。",
            'pixiv.illust.ugoira-empty': "Pixiv 未傳回動圖下載位址。",
            'pixiv.illust.page-selection-invalid': "所選頁面不適用於此作品。",
            'pixiv.illust.id-invalid': "作品 ID 無效。",
            'pixiv.illust.payload-invalid': "插畫任務資料無效，請重新加入作品。",
            'pixiv.novel.fetch-retryable': "無法取得小說，請重試。",
            'pixiv.novel.download-incomplete': "小說下載未完成。",
            'pixiv.novel.download-retryable': "小說下載失敗，請重試。",
            'pixiv.novel.not-found': "小說不存在或無權檢視。",
            'pixiv.novel.response-invalid': "Pixiv 傳回的小說資料無效。",
            'pixiv.novel.execution-lane-failed': "無法執行小說下載任務，請重試。",
            'pixiv.credential.invalid': "目前的 Pixiv 憑證無效，請更新後重試。",
            'packet.cleared': "已清除 {count} 個候選包。",
            'packet.none-to-clear': "沒有可清除的候選包。已送出的下載包可在詳細資料中管理。",
            'packet.clear-processed': "已處理清除要求。請查看候選包清單。",
            'packet.workbench': "查看後端佇列",
            'packet.source-unavailable': "下載來源無法使用",
            'packet.previous': "上一頁作品",
            'packet.next': "下一頁作品",
            'packet.select': "選擇工作包",
            'packet.previous-packets': "上一頁工作包",
            'packet.next-packets': "下一頁工作包",
            'packet.clear': "清空尚未提交的候選包？",
            'packet.auto-idle': "閒置時加入作品自動提交",
            'packet.auto-busy': "下載進行時自動提交新加入的作品",
            'packet.group-count': "{count} 個下載包",
            'packet.legacy-found': "舊版佇列 {count} 個作品",
            'packet.legacy-import': "匯入舊版佇列",
            'packet.legacy-discard': "捨棄舊版佇列",
            'packet.legacy-confirm-discard': "捨棄舊版佇列中的 {count} 個作品？已下載的檔案不受影響。",
            'packet.legacy-imported': "已從舊版佇列加入 {count} 個作品到候選包",
            'packet.legacy-changed': "舊版佇列已變更，請核對後再試。",
            'packet.legacy-unconfirmed': "無法確認所有作品已加入佇列，已保留舊記錄。請核對下載包，移除無效的下載包後再試。",
            'packet.selection-changed': "下載包或群組成員已變更，請核對後再試。",
            'packet.retry-credentials': "請先在後端佇列重新綁定憑證，再全部重試。",
            'packet.none-applied': "目前沒有符合條件的下載包。請確認佇列狀態。",
            'packet.action-unconfirmed': "無法確認操作結果，請重新整理佇列後確認。",
            'packet.invalid-image-delay': "圖片間隔須為 0 至 2147483647 毫秒的整數。",
            'packet.capacity-auto': "上限為 {count} 個下載包，已開啟自動回收。請清理下載包或提高上限。",
            'packet.capacity-manual': "上限為 {count} 個下載包，自動回收已關閉。可在設定中開啟自動回收或提高上限。",
            'packet.state.candidate': "候選包",
            'packet.state.queued': "排隊中",
            'packet.state.running': "下載中",
            'packet.state.pausing': "正在暫停",
            'packet.state.paused': "已暫停",
            'packet.state.cancelling': "正在取消",
            'packet.state.cancelled': "已取消",
            'packet.state.failed': "失敗",
            'packet.state.completed': "已完成",
            'packet.state.suspended': "等待處理",
            'packet.state.retry_later': "等待重試",
            'download.options.title': '更多下載設定',
            'download.options.content': '內容分級', 'download.options.all': '不限',
            'download.options.safe': '僅全年齡', 'download.options.r18plus': 'R-18 + R-18G',
            'download.options.r18': '僅 R-18', 'download.options.r18g': '僅 R-18G',
            'download.options.ai': 'AI 作品', 'download.options.exclude': '排除', 'download.options.only': '僅此類',
            'download.options.type': '圖片類型', 'download.options.illust': '插畫',
            'download.options.manga': '漫畫', 'download.options.ugoira': '動圖',
            'download.options.tagsExact': '精確標籤（逗號分隔，全部符合）',
            'download.options.tagsFuzzy': '模糊標籤（逗號分隔，全部符合）',
            'download.options.bookmark': 'Pixiv 收藏數', 'download.options.page': '圖片頁數',
            'download.options.words': '小說字數', 'download.options.min': '最小值', 'download.options.max': '最大值',
            'download.options.fileNameTemplate': '檔名範本',
            'download.options.template-hint': '留空使用伺服器預設值。例如：{artwork_title}_{artwork_id}_p{page}',
            'download.options.collection': '本機收藏夾', 'download.options.none': '不加入收藏夾',
            'download.options.refresh': '重新整理收藏夾',
            'download.options.autoTranslate': '自動翻譯新下載的小說',
            'download.options.autoTranslateLanguage': '翻譯目標語言',
            'download.options.autoTranslateSegmentSize': '分段大小（0 為整章）',
            'download.options.autoTranslateMerge': '合訂系列譯文',
            'download.options.autoTranslateMergeFormat': '譯文合訂格式',
            'download.options.admin': '需在後端以管理員身分登入；翻譯還需設定 AI。',
            'download.options.live': '變更對尚未開始的工作生效。進行中的下載保留送出時的設定。',
            'download.options.filtered': '略過 — 不符合目前的篩選條件',
            'download.options.unavailable': '無法讀取後端資料，請檢查伺服器位址、登入狀態與外掛。',
            'download.options.collection-changed': '所選收藏夾已無法使用，請重新整理後再選取。',
            'download.options.invalid': '請檢查檔名範本、目標語言與分段大小。',
            'download.options.translate.QUEUED': '翻譯排隊中',
            'download.options.translate.WAITING_SERIES': '等待前面的章節翻譯（{pending}）',
            'download.options.translate.RESOLVING': '準備翻譯',
            'download.options.translate.TRANSLATING': '翻譯中（{seconds} 秒）',
            'download.options.translate.MERGING': '合訂譯文中',
            'download.options.translate.DONE': '翻譯完成',
            'download.options.translate.SAME_LANGUAGE': '已是目標語言',
            'download.options.translate.FAILED': '翻譯失敗，下載檔案已保留',
            'download.options.translate.UNAVAILABLE': '翻譯狀態無法取得，請到後端查看',
            'download.options.translate.STOPPED': '已停止查詢翻譯狀態，請到後端查看'
        },
        'ja-JP': {
            'queue.upload.label': 'オブジェクトストレージへのアップロード',
            'packet.reason.retry-later': "取得元が一時的に利用できません。",
            'packet.reason.unknown': "この Packet は、対応してからでないと続行できません。",
            'packet.resume': "選択したパケットを再開",
            'packet.retry-finalization': "ダウンロード後の処理を再試行",
            'packet.reason.schedule.work.finalizer-failed': "ダウンロード後の処理に失敗しました。選択したパケットを再開して再試行してください。",
            'pixiv.novel.series-merge-failed': "各話はダウンロード済みです。シリーズの合本を作成できませんでした。",
            'pixiv.novel.series-merged': "シリーズの合本を作成しました。",
            'download.rebuild.target-exists': "出力先のファイルを置き換えられません。既存のファイルを確認してから再試行してください。",
            'download.selection.layout-changed': "取得元、ページ数、保存先、または出力設定が変わりました。pages を省略して作品全体を再取得してください。",
            'download.selection.library-registered': "この作品は登録済みです。保存済みのページを読み込むか、作品全体を指定して再取得してください。",
            'download.rebuild.output-in-use': "作成、置換または削除するパスを別の作品が参照しているか、別の処理が使用中です。ダウンロードを停止し、既存のファイルを保持しました。",
            'packet.reason.batch.work-failed': "一部の作品のダウンロードに失敗しました。失敗した作品を再試行できます。",
            'packet.reason.batch.work.capacity-exceeded': "作品数が 1 つの Packet の上限を超えています。取得範囲を狭めてから追加し直してください。",
            'packet.reason.batch.discovery-incomplete': "まだ処理されていない作品があります。再開するとダウンロードを続けます。",
            'packet.reason.batch.credentials-required': "アプリの再起動により、メモリ上にだけ保存されていた取得用の認証情報が無効になりました。選択した認証情報で再設定してください。",
            'packet.reason.batch.account-changed': "選択した認証情報は、この取得元に紐付けられたアカウントと一致しません。",
            'packet.reason.batch.execution-failed': "Packet の実行中にエラーが発生しました。サーバーログを確認してください。",
            'packet.reason.batch.dispatch-failed': "Packet を開始できませんでした。サーバーログを確認してください。",
            'packet.reason.batch.operation-failed': "Packet の操作に失敗しました。サーバーログを確認してください。",
            'packet.reason.schedule.error.source-publication-changed': "ダウンロード元が更新されたため、この Packet は続行できません。ページを再読み込みして作品を追加し直してください。",
            'packet.reason.schedule.error.execution-capability-unavailable': "ダウンロード元または実行プラグインが現在利用できません。",
            'packet.reason.schedule.error.definition-invalid': "この Packet の取得元パラメーターが無効です。",
            'packet.reason.auth.program.forbidden': "このプログラム用キーには、この Packet を実行する権限がありません。",
            'pixiv.illust.fetch-failed': "作品情報を取得できませんでした。もう一度お試しください。",
            'pixiv.illust.access-unavailable': "現在の認証情報ではこの作品にアクセスできません。",
            'pixiv.illust.gone': "作品が存在しないか、閲覧が制限されています。",
            'pixiv.illust.http': "作品の取得時に Pixiv が HTTP {status} を返しました。",
            'pixiv.illust.download-failed': "作品のダウンロードが完了しませんでした。もう一度お試しください。",
            'pixiv.illust.images-empty': "Pixiv から受け取った画像一覧が不完全です。",
            'pixiv.illust.ugoira-empty': "Pixiv からうごイラのダウンロード先を取得できませんでした。",
            'pixiv.illust.page-selection-invalid': "この作品では選択したページを取得できません。",
            'pixiv.illust.id-invalid': "作品 ID が無効です。",
            'pixiv.illust.payload-invalid': "作品のタスクデータが無効です。作品を追加し直してください。",
            'pixiv.novel.fetch-retryable': "小説を取得できませんでした。もう一度お試しください。",
            'pixiv.novel.download-incomplete': "小説のダウンロードが完了していません。",
            'pixiv.novel.download-retryable': "小説をダウンロードできませんでした。もう一度お試しください。",
            'pixiv.novel.not-found': "小説が存在しないか、閲覧が制限されています。",
            'pixiv.novel.response-invalid': "Pixiv から受け取った小説データが無効です。",
            'pixiv.novel.execution-lane-failed': "小説のダウンロードを実行できませんでした。もう一度お試しください。",
            'pixiv.credential.invalid': "Pixiv の認証情報を更新して、もう一度お試しください。",
            'packet.cleared': "候補を {count} 件削除しました。",
            'packet.none-to-clear': "削除できる候補はありません。送信済みのパケットは詳細画面で管理できます。",
            'packet.clear-processed': "削除リクエストを処理しました。候補一覧を確認してください。",
            'packet.workbench': "バックエンドのキューを開く",
            'packet.source-unavailable': "ダウンロード元を利用できません",
            'packet.previous': "前の作品",
            'packet.next': "次の作品",
            'packet.select': "パケットを選択",
            'packet.previous-packets': "前のパケット",
            'packet.next-packets': "次のパケット",
            'packet.clear': "未送信の候補をクリアしますか？",
            'packet.auto-idle': "待機中は追加した作品を自動送信",
            'packet.auto-busy': "ダウンロード中は追加した作品を自動的に送信",
            'packet.group-count': "{count} 個のパケット",
            'packet.legacy-found': "旧キュー {count} 件",
            'packet.legacy-import': "旧キューを取り込む",
            'packet.legacy-discard': "旧キューを破棄",
            'packet.legacy-confirm-discard': "旧キューの {count} 件を破棄しますか？ダウンロード済みのファイルには影響しません。",
            'packet.legacy-imported': "旧キューから {count} 件を候補パケットに追加しました",
            'packet.legacy-changed': "旧キューが変更されました。内容を確認してから、もう一度お試しください。",
            'packet.legacy-unconfirmed': "全作品の登録を確認できないため、旧キューの記録を残しました。パケットを確認し、無効なものを削除してからもう一度お試しください。",
            'packet.selection-changed': "Packet またはグループの構成が変わりました。選択内容を確認してから、もう一度お試しください。",
            'packet.retry-credentials': "すべて再試行するには、バックエンドのキューで認証情報を再設定してください。",
            'packet.none-applied': "操作の対象となるパケットがありません。キューの状態を確認してください。",
            'packet.action-unconfirmed': "操作結果を確認できません。キューを更新し、状態を確認してください。",
            'packet.invalid-image-delay': "画像の間隔は 0～2147483647 ミリ秒の整数で指定してください。",
            'packet.capacity-auto': "上限は {count} Packet です。自動削除は有効です。不要な Packet を削除するか、上限を引き上げてください。",
            'packet.capacity-manual': "上限は {count} Packet です。設定で自動削除を有効にするか、上限を引き上げてください。",
            'packet.state.candidate': "候補パケット",
            'packet.state.queued': "待機中",
            'packet.state.running': "実行中",
            'packet.state.pausing': "一時停止中",
            'packet.state.paused': "一時停止",
            'packet.state.cancelling': "キャンセル中",
            'packet.state.cancelled': "キャンセル済み",
            'packet.state.failed': "失敗",
            'packet.state.completed': "完了",
            'packet.state.suspended': "対応待ち",
            'packet.state.retry_later': "再試行待ち",
            'download.options.title': 'その他のダウンロード設定',
            'download.options.content': '年齢制限', 'download.options.all': '指定なし',
            'download.options.safe': '全年齢のみ', 'download.options.r18plus': 'R-18 + R-18G',
            'download.options.r18': 'R-18 のみ', 'download.options.r18g': 'R-18G のみ',
            'download.options.ai': 'AI 生成作品', 'download.options.exclude': '除外', 'download.options.only': '該当作品のみ',
            'download.options.type': '画像の種類', 'download.options.illust': 'イラスト',
            'download.options.manga': '漫画', 'download.options.ugoira': 'うごイラ',
            'download.options.tagsExact': '完全一致タグ（カンマ区切り、すべて必須）',
            'download.options.tagsFuzzy': '部分一致タグ（カンマ区切り、すべて必須）',
            'download.options.bookmark': 'Pixiv ブックマーク数', 'download.options.page': '画像ページ数',
            'download.options.words': '小説の文字数', 'download.options.min': '最小値', 'download.options.max': '最大値',
            'download.options.fileNameTemplate': 'ファイル名テンプレート',
            'download.options.template-hint': '空欄の場合はサーバーの既定値を使用します。例：{artwork_title}_{artwork_id}_p{page}',
            'download.options.collection': 'ローカルコレクション', 'download.options.none': 'コレクションに追加しない',
            'download.options.refresh': 'コレクションを更新',
            'download.options.autoTranslate': '新しくダウンロードした小説を自動翻訳',
            'download.options.autoTranslateLanguage': '翻訳先の言語',
            'download.options.autoTranslateSegmentSize': '分割サイズ（0 = 章全体）',
            'download.options.autoTranslateMerge': 'シリーズの訳文を合本にする',
            'download.options.autoTranslateMergeFormat': '翻訳合本の形式',
            'download.options.admin': 'バックエンドへの管理者ログインが必要です。翻訳には AI の設定も必要です。',
            'download.options.live': '変更は未開始のタスクに適用されます。実行中のダウンロードは送信時の設定を維持します。',
            'download.options.filtered': 'スキップ — 現在の絞り込み条件に一致しません',
            'download.options.unavailable': 'バックエンドのデータを取得できません。アドレス、ログイン状態、プラグインを確認してください。',
            'download.options.collection-changed': '選択したコレクションは利用できなくなりました。更新して選び直してください。',
            'download.options.invalid': 'ファイル名テンプレート、翻訳先言語、分割サイズを確認してください。',
            'download.options.translate.QUEUED': '翻訳待ち',
            'download.options.translate.WAITING_SERIES': '前の章の翻訳を待機中（{pending}）',
            'download.options.translate.RESOLVING': '翻訳を準備中',
            'download.options.translate.TRANSLATING': '翻訳中（{seconds} 秒）',
            'download.options.translate.MERGING': '訳文を合本中',
            'download.options.translate.DONE': '翻訳完了',
            'download.options.translate.SAME_LANGUAGE': 'すでに翻訳先の言語です',
            'download.options.translate.FAILED': '翻訳失敗。ダウンロード済みファイルは保持されています',
            'download.options.translate.UNAVAILABLE': '翻訳状態を取得できません。バックエンドで確認してください',
            'download.options.translate.STOPPED': '翻訳状態の確認を停止しました。バックエンドで確認してください'
        },
        'ko-KR': {
            'queue.upload.label': '객체 스토리지 업로드',
            'packet.reason.retry-later': "소스를 일시적으로 사용할 수 없습니다.",
            'packet.reason.unknown': "계속하려면 이 Packet에 조치가 필요합니다.",
            'packet.resume': "선택한 패킷 계속",
            'packet.retry-finalization': "다운로드 후 작업 다시 시도",
            'packet.reason.schedule.work.finalizer-failed': "일부 다운로드 후 작업에 실패했습니다. 선택한 패킷을 계속하여 다시 시도하세요.",
            'pixiv.novel.series-merge-failed': "각 장을 다운로드했습니다. 시리즈 합본을 만들지 못했습니다.",
            'pixiv.novel.series-merged': "시리즈 합본을 만들었습니다.",
            'download.rebuild.target-exists': "출력 파일을 교체할 수 없습니다. 기존 파일을 확인한 뒤 다시 시도하세요.",
            'download.selection.layout-changed': "원본, 페이지 수, 저장 폴더 또는 출력 설정이 변경되었습니다. pages를 생략하고 작품 전체를 다시 다운로드하세요.",
            'download.selection.library-registered': "이미 등록한 작품입니다. 저장된 페이지를 읽거나 작품 전체를 요청해 출력을 교체하세요.",
            'download.rebuild.output-in-use': "만들거나 교체하거나 삭제할 경로를 다른 작품이 참조하거나 다른 작업이 사용 중입니다. 다운로드를 중단하고 기존 파일을 보존했습니다.",
            'packet.reason.batch.work-failed': "일부 작품의 다운로드에 실패했습니다. 실패한 작품을 다시 시도할 수 있습니다.",
            'packet.reason.batch.work.capacity-exceeded': "작품 수가 Packet 하나의 상한을 초과했습니다. 소스 범위를 좁힌 후 다시 추가하세요.",
            'packet.reason.batch.discovery-incomplete': "아직 처리되지 않은 작품이 있습니다. 계속하면 다운로드를 이어 갑니다.",
            'packet.reason.batch.credentials-required': "앱이 다시 시작되어 메모리에만 저장된 수집 인증 정보가 더 이상 유효하지 않습니다. 선택한 인증 정보로 다시 연결하세요.",
            'packet.reason.batch.account-changed': "선택한 인증 정보가 이 소스에 연결된 계정과 일치하지 않습니다.",
            'packet.reason.batch.execution-failed': "Packet 실행 중 오류가 발생했습니다. 서버 로그를 확인하세요.",
            'packet.reason.batch.dispatch-failed': "Packet을 시작하지 못했습니다. 서버 로그를 확인하세요.",
            'packet.reason.batch.operation-failed': "Packet 작업에 실패했습니다. 서버 로그를 확인하세요.",
            'packet.reason.schedule.error.source-publication-changed': "다운로드 소스가 업데이트되어 이 Packet을 계속할 수 없습니다. 페이지를 새로 고친 후 작품을 다시 추가하세요.",
            'packet.reason.schedule.error.execution-capability-unavailable': "다운로드 소스 또는 실행 플러그인을 현재 사용할 수 없습니다.",
            'packet.reason.schedule.error.definition-invalid': "이 Packet의 소스 매개변수가 올바르지 않습니다.",
            'packet.reason.auth.program.forbidden': "이 프로그램 키에는 이 Packet을 실행할 권한이 없습니다.",
            'pixiv.illust.fetch-failed': "작품 정보를 가져오지 못했습니다. 다시 시도하세요.",
            'pixiv.illust.access-unavailable': "현재 인증 정보로 이 작품에 접근할 수 없습니다.",
            'pixiv.illust.gone': "작품이 없거나 열람 권한이 없습니다.",
            'pixiv.illust.http': "작품을 가져오는 중 Pixiv가 HTTP {status}을(를) 반환했습니다.",
            'pixiv.illust.download-failed': "작품 다운로드가 완료되지 않았습니다. 다시 시도하세요.",
            'pixiv.illust.images-empty': "Pixiv가 반환한 이미지 목록이 불완전합니다.",
            'pixiv.illust.ugoira-empty': "Pixiv가 우고이라 다운로드 주소를 반환하지 않았습니다.",
            'pixiv.illust.page-selection-invalid': "이 작품에서 선택한 페이지를 가져올 수 없습니다.",
            'pixiv.illust.id-invalid': "작품 ID가 올바르지 않습니다.",
            'pixiv.illust.payload-invalid': "작품 작업 데이터가 올바르지 않습니다. 작품을 다시 추가하세요.",
            'pixiv.novel.fetch-retryable': "소설을 가져오지 못했습니다. 다시 시도하세요.",
            'pixiv.novel.download-incomplete': "소설 다운로드가 완료되지 않았습니다.",
            'pixiv.novel.download-retryable': "소설을 다운로드하지 못했습니다. 다시 시도하세요.",
            'pixiv.novel.not-found': "소설이 없거나 열람 권한이 없습니다.",
            'pixiv.novel.response-invalid': "Pixiv가 반환한 소설 데이터가 올바르지 않습니다.",
            'pixiv.novel.execution-lane-failed': "소설 다운로드 작업을 실행할 수 없습니다. 다시 시도하세요.",
            'pixiv.credential.invalid': "Pixiv 인증 정보를 갱신한 뒤 다시 시도하세요.",
            'packet.cleared': "후보 패킷 {count}개를 비웠습니다.",
            'packet.none-to-clear': "비울 후보 패킷이 없습니다. 제출한 패킷은 상세 화면에서 관리할 수 있습니다.",
            'packet.clear-processed': "비우기 요청을 처리했습니다. 후보 목록을 확인하세요.",
            'packet.workbench': "백엔드 대기열 열기",
            'packet.source-unavailable': "다운로드 소스를 사용할 수 없습니다",
            'packet.previous': "이전 작품",
            'packet.next': "다음 작품",
            'packet.select': "패킷 선택",
            'packet.previous-packets': "이전 패킷",
            'packet.next-packets': "다음 패킷",
            'packet.clear': "아직 제출하지 않은 후보를 비울까요?",
            'packet.auto-idle': "대기 중에 추가한 작품 자동 제출",
            'packet.auto-busy': "다운로드 중에 추가한 작품 자동 제출",
            'packet.group-count': "패킷 {count}개",
            'packet.legacy-found': "이전 대기열 작품 {count}개",
            'packet.legacy-import': "이전 대기열 가져오기",
            'packet.legacy-discard': "이전 대기열 버리기",
            'packet.legacy-confirm-discard': "이전 대기열의 작품 {count}개를 버릴까요? 이미 다운로드한 파일에는 영향이 없습니다.",
            'packet.legacy-imported': "이전 대기열에서 작품 {count}개를 후보 패킷에 추가했습니다",
            'packet.legacy-changed': "이전 대기열이 변경되었습니다. 내용을 확인한 후 다시 시도하세요.",
            'packet.legacy-unconfirmed': "일부 작품이 대기열에 추가되었는지 확인할 수 없어 이전 기록을 유지했습니다. 패킷을 확인하고 유효하지 않은 패킷을 삭제한 후 다시 시도하세요.",
            'packet.selection-changed': "Packet 또는 그룹 구성원이 변경되었습니다. 선택 내용을 확인한 후 다시 시도하세요.",
            'packet.retry-credentials': "모두 다시 시도하려면 백엔드 대기열에서 인증 정보를 다시 연결하세요.",
            'packet.none-applied': "현재 이 작업을 적용할 패킷이 없습니다. 대기열 상태를 확인하세요.",
            'packet.action-unconfirmed': "작업 결과를 확인할 수 없습니다. 대기열을 새로 고친 후 상태를 확인하세요.",
            'packet.invalid-image-delay': "이미지 간격은 0~2147483647밀리초 사이의 정수로 입력하세요.",
            'packet.capacity-auto': "한도는 Packet {count}개이며 자동 정리가 켜져 있습니다. Packet을 삭제하거나 한도를 높이세요.",
            'packet.capacity-manual': "한도는 Packet {count}개입니다. 설정에서 자동 정리를 켜거나 한도를 높이세요.",
            'packet.state.candidate': "후보 패킷",
            'packet.state.queued': "대기 중",
            'packet.state.running': "실행 중",
            'packet.state.pausing': "일시 정지 처리 중",
            'packet.state.paused': "일시 정지됨",
            'packet.state.cancelling': "취소 중",
            'packet.state.cancelled': "취소됨",
            'packet.state.failed': "실패",
            'packet.state.completed': "완료",
            'packet.state.suspended': "조치 필요",
            'packet.state.retry_later': "재시도 대기",
            'download.options.title': '추가 다운로드 설정',
            'download.options.content': '연령 등급', 'download.options.all': '제한 없음',
            'download.options.safe': '전체 연령만', 'download.options.r18plus': 'R-18 + R-18G',
            'download.options.r18': 'R-18만', 'download.options.r18g': 'R-18G만',
            'download.options.ai': 'AI 생성 작품', 'download.options.exclude': '제외', 'download.options.only': '해당 작품만',
            'download.options.type': '이미지 유형', 'download.options.illust': '일러스트',
            'download.options.manga': '만화', 'download.options.ugoira': '움짤',
            'download.options.tagsExact': '정확한 태그 (쉼표로 구분, 모두 일치)',
            'download.options.tagsFuzzy': '부분 태그 (쉼표로 구분, 모두 일치)',
            'download.options.bookmark': 'Pixiv 북마크 수', 'download.options.page': '이미지 페이지 수',
            'download.options.words': '소설 글자 수', 'download.options.min': '최솟값', 'download.options.max': '최댓값',
            'download.options.fileNameTemplate': '파일 이름 템플릿',
            'download.options.template-hint': '비워 두면 서버 기본값을 사용합니다. 예: {artwork_title}_{artwork_id}_p{page}',
            'download.options.collection': '로컬 컬렉션', 'download.options.none': '컬렉션에 추가하지 않음',
            'download.options.refresh': '컬렉션 새로 고침',
            'download.options.autoTranslate': '새로 다운로드한 소설 자동 번역',
            'download.options.autoTranslateLanguage': '번역 대상 언어',
            'download.options.autoTranslateSegmentSize': '분할 크기 (0 = 장 전체)',
            'download.options.autoTranslateMerge': '시리즈 번역문 합본 생성',
            'download.options.autoTranslateMergeFormat': '번역 합본 형식',
            'download.options.admin': '백엔드에 관리자로 로그인해야 합니다. 번역하려면 AI 설정도 필요합니다.',
            'download.options.live': '변경 사항은 아직 시작하지 않은 작업에 적용됩니다. 진행 중인 다운로드는 요청 시 설정을 유지합니다.',
            'download.options.filtered': '건너뜀 — 현재 필터 조건과 일치하지 않음',
            'download.options.unavailable': '백엔드 데이터를 읽을 수 없습니다. 서버 주소, 로그인 상태와 플러그인을 확인하세요.',
            'download.options.collection-changed': '선택한 컬렉션을 더 이상 사용할 수 없습니다. 새로 고친 후 다시 선택하세요.',
            'download.options.invalid': '파일 이름 템플릿, 대상 언어와 분할 크기를 확인하세요.',
            'download.options.translate.QUEUED': '번역 대기 중',
            'download.options.translate.WAITING_SERIES': '앞선 장의 번역 대기 중 ({pending})',
            'download.options.translate.RESOLVING': '번역 준비 중',
            'download.options.translate.TRANSLATING': '번역 중 ({seconds}초)',
            'download.options.translate.MERGING': '번역문 합본 생성 중',
            'download.options.translate.DONE': '번역 완료',
            'download.options.translate.SAME_LANGUAGE': '이미 대상 언어입니다',
            'download.options.translate.FAILED': '번역 실패. 다운로드한 파일은 보존됩니다',
            'download.options.translate.UNAVAILABLE': '번역 상태를 확인할 수 없습니다. 백엔드에서 확인하세요',
            'download.options.translate.STOPPED': '번역 상태 확인을 중지했습니다. 백엔드에서 확인하세요'
        }
    });
    // <<< SHARED:download-options-i18n.js
    // >>> SHARED:download-options.js
    // 四个独立下载器共用设置与请求参数；收藏夹只在当前后端会话内选择。
    const UserscriptDownloadOptions = (() => {
        const STORAGE_KEY = USERSCRIPT_DOWNLOAD_OPTIONS_KEY;
        let collection = null;
        const text = (key, args) => PixivUserscriptI18n.t('download.options.' + key, null, args);
        const scope = () => serverBase;
        const choice = (value, values, fallback) => values.includes(value) ? value : fallback;
        const number = value => value === '' || value == null || !Number.isSafeInteger(Number(value))
            || Number(value) < 0 ? null : Number(value);

        function read(legacyR18 = false) {
            const saved = GM_getValue(STORAGE_KEY, {}) || {};
            const settings = {
                content: choice(saved.content, ['all', 'safe', 'r18plus', 'r18', 'r18g'], legacyR18 ? 'r18plus' : 'all'),
                ai: choice(saved.ai, ['all', 'exclude', 'only'], 'all'),
                type: choice(saved.type, ['all', 'illust', 'manga', 'ugoira'], 'all'),
                tagsExact: String(saved.tagsExact || ''),
                tagsFuzzy: String(saved.tagsFuzzy || ''),
                fileNameTemplate: String(saved.fileNameTemplate || ''),
                autoTranslate: saved.autoTranslate === true,
                autoTranslateLanguage: String(saved.autoTranslateLanguage || ''),
                autoTranslateSegmentSize: number(saved.autoTranslateSegmentSize) ?? 0,
                autoTranslateMerge: saved.autoTranslateMerge === true,
                autoTranslateMergeFormat: choice(saved.autoTranslateMergeFormat, ['txt', 'html', 'epub'], 'epub')
            };
            for (const prefix of ['bookmark', 'page', 'words']) {
                settings[prefix + 'Min'] = number(saved[prefix + 'Min']);
                settings[prefix + 'Max'] = number(saved[prefix + 'Max']);
                if (settings[prefix + 'Min'] !== null && settings[prefix + 'Max'] !== null
                    && settings[prefix + 'Min'] > settings[prefix + 'Max']) {
                    [settings[prefix + 'Min'], settings[prefix + 'Max']] = [settings[prefix + 'Max'], settings[prefix + 'Min']];
                }
            }
            return settings;
        }

        function matches(meta, kind, legacyR18 = false) {
            const f = read(legacyR18);
            const xr = Number(meta.xRestrict ?? meta.xrestrict ?? 0);
            if (f.content === 'safe' && xr !== 0 || f.content === 'r18plus' && xr !== 1 && xr !== 2
                || f.content === 'r18' && xr !== 1 || f.content === 'r18g' && xr !== 2) return false;
            const ai = Number(meta.aiType ?? (meta.isAi ? 2 : 0)) >= 2;
            if (f.ai === 'exclude' && ai || f.ai === 'only' && !ai) return false;
            const tags = (Array.isArray(meta.tags) ? meta.tags : meta.tags?.tags || []).flatMap(tag =>
                typeof tag === 'string' ? [tag] : [tag?.name || tag?.tag, tag?.translatedName || tag?.translation?.en]
            ).filter(Boolean).map(tag => String(tag).toLowerCase());
            const terms = value => value.split(/[,，\n]/).map(tag => tag.trim().toLowerCase()).filter(Boolean);
            if (!terms(f.tagsExact).every(term => tags.includes(term))
                || !terms(f.tagsFuzzy).every(term => tags.some(tag => tag.includes(term)))) return false;
            const within = (value, prefix) => {
                const min = f[prefix + 'Min'], max = f[prefix + 'Max'];
                if (min === null && max === null) return true;
                const n = number(value);
                return n !== null && (min === null || n >= min) && (max === null || n <= max);
            };
            if (!within(meta.bookmarkCount, 'bookmark')) return false;
            if (kind === 'novel') return within(meta.wordCount, 'words');
            const types = {illust: 0, manga: 1, ugoira: 2};
            return (f.type === 'all' || Number(meta.illustType) === types[f.type]) && within(meta.pageCount, 'page');
        }

        function request(path, base = serverBase) {
            return new Promise((resolve, reject) => {
                const headers = {Accept: 'application/json'};
                GM_xmlhttpRequest({
                    method: 'GET', url: base + path, headers, timeout: 10000,
                    onload: response => {
                        try {
                            resolve({status: response.status, data: response.status === 204 ? null : JSON.parse(response.responseText)});
                        } catch (_) { reject(new Error(text('unavailable'))); }
                    },
                    onerror: () => reject(new Error(text('unavailable'))),
                    ontimeout: () => reject(new Error(text('unavailable')))
                });
            });
        }

        async function collections() {
            const captured = scope();
            const result = await request('/api/collections');
            if (captured !== scope()) throw new Error(text('unavailable'));
            if (result.status !== 200 || !Array.isArray(result.data?.collections)) {
                throw new Error(text('unavailable'));
            }
            return result.data.collections.filter(row => number(row.id) > 0);
        }

        function selectCollection(id) {
            collection = number(id) > 0 ? {id: number(id), scope: scope()} : null;
        }

        async function other(kind) {
            const settings = read();
            if (settings.fileNameTemplate.length > 512 || settings.autoTranslateLanguage.length > 100
                || settings.autoTranslateSegmentSize > 1000000) throw new Error(text('invalid'));
            const captured = scope();
            if (collection?.scope !== captured) collection = null;
            const selected = collection;
            if (selected) {
                const rows = await collections();
                if (collection !== selected) throw new Error(text('collection-changed'));
                if (!rows.some(row => Number(row.id) === selected.id)) {
                    collection = null;
                    throw new Error(text('collection-changed'));
                }
            }
            const result = {fileNameTemplate: settings.fileNameTemplate || null, collectionId: collection?.id || null};
            if (kind === 'novel') {
                if (settings.autoTranslate) {
                    const auth = await request('/api/auth/check');
                    if (auth.status !== 200 || auth.data?.valid !== true) throw new Error(text('admin'));
                }
                Object.assign(result, {
                    autoTranslate: settings.autoTranslate,
                    autoTranslateLanguage: settings.autoTranslateLanguage || null,
                    autoTranslateSegmentSize: settings.autoTranslateSegmentSize,
                    autoTranslateMerge: settings.autoTranslateMerge,
                    autoTranslateMergeFormat: settings.autoTranslateMergeFormat
                });
            }
            if (captured !== scope()) throw new Error(text('unavailable'));
            return result;
        }

        const selectedCollectionId = () => collection?.scope === scope() ? collection.id : null;
        return {STORAGE_KEY, text, read, matches, request, collections, selectCollection, selectedCollectionId, other};
    })();
    // <<< SHARED:download-options.js
    // >>> SHARED:download-options-ui.js
    function applyUserscriptPanelStyle(container) {
        container.classList.add('pixiv-download-panel');
        if (document.getElementById('pixiv-download-panel-style')) return;
        const style = document.createElement('style');
        style.id = 'pixiv-download-panel-style';
        const dark = `color-scheme:dark;
            --pixiv-panel-bg:#202124;--pixiv-panel-surface:#303134;
            --pixiv-panel-text:#f1f3f4;--pixiv-panel-muted:#bdc1c6;--pixiv-panel-line:#686b70;
            --pixiv-panel-info:#8ab4f8;--pixiv-panel-success:#81c995;--pixiv-panel-danger:#f28b82;
            --pixiv-panel-warning:#fdd663;--pixiv-panel-warning-bg:#40351c;--pixiv-panel-teal:#78d9cc;`;
        style.textContent = `
            .pixiv-download-panel {
                color-scheme:light;
                --pixiv-panel-bg:#fff;--pixiv-panel-surface:#f8f9fa;
                --pixiv-panel-text:#333;--pixiv-panel-muted:#62666b;--pixiv-panel-line:#ccc;
                --pixiv-panel-info:#0066cc;--pixiv-panel-success:#187a35;--pixiv-panel-danger:#c62828;
                --pixiv-panel-warning:#805400;--pixiv-panel-warning-bg:#fff4db;--pixiv-panel-teal:#08796e;
                width:420px;color:var(--pixiv-panel-text);overflow-wrap:anywhere;
            }
            @media (prefers-color-scheme:dark) {
                :root:not([data-theme="light"]) .pixiv-download-panel { ${dark} }
            }
            :root[data-theme="dark"] .pixiv-download-panel { ${dark} }
            .pixiv-download-panel, .pixiv-download-panel * { box-sizing:border-box; }
            .pixiv-download-panel :is(input,select,textarea) {
                min-width:0;max-width:100%;color:var(--pixiv-panel-text);
                background:var(--pixiv-panel-bg);border:1px solid var(--pixiv-panel-line);
            }
            .pixiv-download-panel :is(input,textarea)::placeholder { color:var(--pixiv-panel-muted);opacity:1; }
            .pixiv-download-settings div { flex-wrap:wrap; }
            .pixiv-download-settings :is(input[type="text"],select) { min-width:min(140px,100%); }
            .pixiv-download-panel button {
                color:var(--pixiv-panel-text);background:var(--pixiv-panel-surface);
                border:1px solid var(--pixiv-panel-line);padding:4px 8px;font-family:inherit;
            }
            .pixiv-download-panel :is(button,input,select,textarea,summary):focus-visible {
                outline:2px solid var(--pixiv-panel-info);outline-offset:2px;
            }
            .pixiv-download-options p { margin:10px 0;line-height:1.5; }
            .pixiv-download-options summary { cursor:pointer; }
        `;
        document.head.appendChild(style);
    }

    function mountUserscriptDownloadOptions(container, legacyR18 = false) {
        applyUserscriptPanelStyle(container);
        const options = UserscriptDownloadOptions;
        const text = options.text;
        const settings = options.read(legacyR18);
        const details = document.createElement('details');
        details.className = 'pixiv-download-options';
        details.style.cssText = 'margin:8px 0;padding:8px;border:1px solid var(--pixiv-panel-line);border-radius:6px;background:var(--pixiv-panel-surface);font-size:12px;min-width:0;';
        const summary = document.createElement('summary');
        summary.textContent = text('title');
        details.appendChild(summary);
        const note = document.createElement('p');
        note.textContent = text('live');
        details.appendChild(note);
        function field(key, type, values, label = key) {
            const row = document.createElement('label');
            row.style.cssText = 'display:flex;flex-wrap:wrap;align-items:center;gap:6px;margin:8px 0;';
            const caption = document.createElement('span');
            caption.textContent = text(label);
            caption.style.cssText = 'flex:1 1 130px;';
            const input = document.createElement(values ? 'select' : 'input');
            input.dataset.downloadOption = key;
            input.style.cssText = 'box-sizing:border-box;min-width:0;max-width:100%;font:inherit;';
            if (values) for (const value of values) {
                const option = document.createElement('option');
                option.value = value;
                option.textContent = ['txt', 'html', 'epub'].includes(value) ? value.toUpperCase() : text(value);
                input.appendChild(option);
            } else {
                input.type = type;
                if (type === 'number') { input.min = '0'; input.step = '1'; input.max = String(Number.MAX_SAFE_INTEGER); }
            }
            if (type === 'checkbox') input.checked = settings[key];
            else { input.value = settings[key] ?? ''; input.style.width = '160px'; }
            if (key === 'fileNameTemplate') { input.maxLength = 512; input.title = text('template-hint'); }
            if (key === 'autoTranslateLanguage') input.maxLength = 100;
            if (key === 'autoTranslateSegmentSize') input.max = '1000000';
            input.addEventListener('change', () => {
                if (key === 'collection') return;
                if (!input.reportValidity()) return;
                const current = options.read(legacyR18);
                current[key] = type === 'checkbox' ? input.checked : input.value;
                GM_setValue(options.STORAGE_KEY, current);
            });
            row.append(caption, input);
            details.appendChild(row);
            return input;
        }
        field('content', 'select', ['all', 'safe', 'r18plus', 'r18', 'r18g']);
        field('ai', 'select', ['all', 'exclude', 'only']);
        field('type', 'select', ['all', 'illust', 'manga', 'ugoira']);
        field('tagsExact', 'text');
        field('tagsFuzzy', 'text');
        for (const prefix of ['bookmark', 'page', 'words']) {
            for (const bound of ['Min', 'Max']) {
                const input = field(prefix + bound, 'number', null, prefix);
                input.setAttribute('aria-label', text(prefix) + ' — ' + text(bound.toLowerCase()));
                input.placeholder = text(bound.toLowerCase());
            }
        }
        field('fileNameTemplate', 'text');
        const collection = field('collection', 'select', ['none']);
        collection.options[0].value = '';
        collection.value = '';
        const selected = options.selectedCollectionId();
        if (selected) {
            const option = document.createElement('option');
            option.value = String(selected);
            option.textContent = String(selected);
            collection.appendChild(option);
            collection.value = String(selected);
        }
        collection.disabled = !selected;
        collection.addEventListener('change', () => options.selectCollection(collection.value));
        const refresh = document.createElement('button');
        refresh.type = 'button';
        refresh.textContent = text('refresh');
        details.appendChild(refresh);
        const message = document.createElement('p');
        message.setAttribute('role', 'status');
        details.appendChild(message);
        refresh.addEventListener('click', async () => {
            refresh.disabled = true;
            collection.disabled = true;
            message.textContent = '';
            try {
                const rows = await options.collections();
                if (!details.isConnected) return;
                if (!rows.some(row => Number(row.id) === options.selectedCollectionId())) options.selectCollection(null);
                collection.replaceChildren();
                for (const row of [{id: '', name: text('none')}, ...rows]) {
                    const option = document.createElement('option');
                    option.value = String(row.id);
                    option.textContent = String(row.name || row.id);
                    collection.appendChild(option);
                }
                collection.value = String(options.selectedCollectionId() || '');
                collection.disabled = false;
            } catch (_) {
                if (!details.isConnected) return;
                collection.value = '';
                options.selectCollection(null);
                message.textContent = text('unavailable');
            } finally { refresh.disabled = false; }
        });
        const admin = document.createElement('p');
        admin.textContent = text('admin');
        details.appendChild(admin);
        field('autoTranslate', 'checkbox');
        field('autoTranslateLanguage', 'text');
        field('autoTranslateSegmentSize', 'number');
        field('autoTranslateMerge', 'checkbox');
        field('autoTranslateMergeFormat', 'select', ['epub', 'txt', 'html']);
        container.appendChild(details);
        // 原分级开关的保存值仍作为首次使用的默认值，界面只保留一份分级控件。
        const oldRating = container.querySelector('#r18-only, #pbd-r18-only');
        if (oldRating) oldRating.parentElement.style.display = 'none';
        container.style.boxSizing = 'border-box';
        container.style.maxHeight = `calc(100vh - ${(parseFloat(container.style.top) || 20) + 20}px)`;
        container.style.overflowY = 'auto';
        container.style.minWidth = '0';
        container.style.maxWidth = 'calc(100vw - 96px)';
        const notice = document.createElement('div');
        notice.className = 'pixiv-download-options-notice';
        notice.setAttribute('role', 'status');
        container.appendChild(notice);
        return details;
    }

    function showUserscriptDownloadNotice(message) {
        const notice = document.querySelector('#pixiv-java-downloader-ui .pixiv-download-options-notice');
        if (notice) notice.textContent = message;
    }
    // <<< SHARED:download-options-ui.js
    // >>> SHARED:novel-translate-monitor.js
    // 翻译由服务端执行，状态观察独立于下载 worker；只保留原始状态，不展示上游错误正文。
    const UserscriptNovelTranslation = (() => {
        const pending = new Map();
        let timer = null;
        let stopped = false;
        let polling = false;
        const phases = ['QUEUED', 'WAITING_SERIES', 'RESOLVING', 'TRANSLATING', 'MERGING',
            'DONE', 'SAME_LANGUAGE', 'FAILED', 'UNAVAILABLE', 'STOPPED'];
        function label(item) {
            if (!item.translatePhase) return '';
            let phase = phases.includes(item.translatePhase) ? item.translatePhase : 'UNAVAILABLE';
            if (!pending.has(item) && ['QUEUED', 'WAITING_SERIES', 'RESOLVING', 'TRANSLATING', 'MERGING'].includes(phase)) phase = 'STOPPED';
            return UserscriptDownloadOptions.text('translate.' + phase, {
                seconds: item.translateElapsed || 0, pending: item.translateSeriesPending || 0
            });
        }
        function finish(item, watch, phase) {
            pending.delete(item);
            if (!stopped && watch.base === serverBase && watch.current()) { item.translatePhase = phase; watch.update(); }
        }
        async function poll(item, watch) {
            if (!watch.current() || watch.base !== serverBase || stopped) { pending.delete(item); return; }
            if (Date.now() - watch.started > 30 * 60 * 1000) { finish(item, watch, 'STOPPED'); return; }
            try {
                const path = watch.waitDownload ? '/api/novel/status/' : '/api/novel/translate-status/';
                const result = await UserscriptDownloadOptions.request(path + encodeURIComponent(watch.id), watch.base);
                if (!watch.current() || watch.base !== serverBase || stopped || pending.get(item) !== watch) return;
                if ([401, 403, 404].includes(result.status)) { finish(item, watch, 'UNAVAILABLE'); return; }
                const status = result.data;
                if (result.status !== 200 || !status) {
                    if (++watch.missing >= 10) finish(item, watch, 'UNAVAILABLE');
                    return;
                }
                if (watch.waitDownload) {
                    if (status.failed) { finish(item, watch, 'UNAVAILABLE'); return; }
                    if (status.completed) watch.waitDownload = false;
                    return;
                }
                if (!phases.includes(status.phase)) {
                    if (++watch.missing >= 10) finish(item, watch, 'UNAVAILABLE');
                    return;
                }
                watch.missing = 0;
                item.translatePhase = status.failed ? 'FAILED' : status.done && status.phase !== 'SAME_LANGUAGE' ? 'DONE' : status.phase;
                item.translateElapsed = Math.max(0, Number(status.elapsedSeconds) || 0);
                item.translateSeriesPending = Math.max(0, Number(status.seriesPending) || 0);
                watch.update();
                if (status.done || status.failed || ['DONE', 'FAILED', 'SAME_LANGUAGE'].includes(status.phase)) pending.delete(item);
            } catch (_) {
                if (pending.get(item) === watch && ++watch.missing >= 10) finish(item, watch, 'UNAVAILABLE');
            }
        }
        async function tick() {
            timer = null;
            if (stopped) return;
            polling = true;
            const batch = [...pending.entries()].slice(0, 4);
            // 轮转观察，避免较早的长篇翻译独占状态请求。
            for (const [item, watch] of batch) { pending.delete(item); pending.set(item, watch); }
            await Promise.all(batch.map(([item, watch]) => poll(item, watch)));
            polling = false;
            if (pending.size && !stopped) timer = setTimeout(tick, 1500);
        }
        function watch(item, id, current, update, waitDownload = false) {
            if (stopped) return;
            const entry = {id, current, update, waitDownload, base: serverBase, started: Date.now(), missing: 0};
            // ponytail: 每脚本最多观察 128 项；更大批次的完整观察交给后端工作台。
            if (pending.size >= 128 && !pending.has(item)) { finish(item, entry, 'STOPPED'); return; }
            item.translatePhase = 'QUEUED';
            pending.set(item, entry);
            update();
            if (timer === null && !polling && !stopped) timer = setTimeout(tick, 1500);
        }
        window.addEventListener('pagehide', () => {
            for (const [item, entry] of pending) finish(item, entry, 'STOPPED');
            stopped = true;
            clearTimeout(timer);
            timer = null;
            pending.clear();
        });
        window.addEventListener('pageshow', () => { stopped = false; });
        return {watch, label};
    })();
    // <<< SHARED:novel-translate-monitor.js
    function buildLangSwitcher() {
        const wrapper = document.createElement('span');
        wrapper.style.cssText = 'display:inline-flex;align-items:center;gap:6px;flex-shrink:0;';
        const select = document.createElement('select');
        select.title = t('switcher.label', 'Language');
        select.style.cssText = 'padding:2px 4px;border:1px solid var(--pixiv-panel-line, #ccc);border-radius:4px;background:var(--pixiv-panel-bg, #fff);color:var(--pixiv-panel-text, #333);font-size:11px;';
        PixivUserscriptI18n.listSupported().forEach(lang => {
            const option = document.createElement('option');
            option.value = lang;
            option.textContent = t('switcher.' + lang, lang);
            option.selected = lang === PixivUserscriptI18n.getLang();
            select.appendChild(option);
        });
        select.addEventListener('change', () => PixivUserscriptI18n.setLang(select.value));
        wrapper.appendChild(select);
        return wrapper;
    }

    // 首次启动提示（跨脚本只显示一次）
    function checkExternalServerNotice() {
        // 兼容旧的 GM_setValue 标记：历史用户已看过则继续跳过
        if (GM_getValue('pixiv_connect_notice_shown', false)) return;
        PromptGuard.once('connect-notice', { persist: true }, () => {
            GM_setValue('pixiv_connect_notice_shown', true);
            alert(t('common.dialog.connect-notice', null, { serverBase: serverBase }));
        });
    }

    // 检查登录状态（solo 模式未登录返回 401）
    function checkLoginStatus() {
        return new Promise((resolve) => {
            GM_xmlhttpRequest({
                method: 'GET',
                url: serverBase + '/api/download/status/0',
                timeout: 5000,
                onload: (res) => {
                    if (res.status === 401) { handleUnauthorized(); resolve(false); }
                    else resolve(true);
                },
                onerror: () => resolve(true),
                ontimeout: () => resolve(true)
            });
        });
    }

    // 处理 solo 模式未登录（401）：跨脚本去重交给 PromptGuard
    function handleUnauthorized() {
        PromptGuard.once('unauthorized', { ttlMs: 60000 }, () => {
            alert(t('common.dialog.unauthorized', '后端服务需要登录验证，即将为您打开登录页面...'));
            window.open(serverBase + '/login.html', '_blank');
        });
    }

    // 等待页面加载完成
    function waitForPageLoad() {
        return new Promise(resolve => {
            if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', resolve);
            } else {
                resolve();
            }
        });
    }

    // 获取作品ID
    function getArtworkId() {
        const url = window.location.href;
        const match = url.match(/artworks\/(\d+)/);
        return match ? match[1] : null;
    }

    // 获取小说ID（/novel/show.php?id=N）
    function getNovelId() {
        const m = window.location.href.match(/\/novel\/show\.php\?[^#]*\bid=(\d+)/);
        return m ? m[1] : null;
    }

    // 当前页面目标：插画单作品或小说单作品
    function getPageTarget() {
        const novelId = getNovelId();
        if (novelId) return {kind: 'novel', id: novelId};
        const artworkId = getArtworkId();
        if (artworkId) return {kind: 'illust', id: artworkId};
        return null;
    }

    // >>> SHARED:pixiv-metadata.js
    // 浏览器取得的 Pixiv 元数据保留原始正文与 HTML，由后端负责持久化校验和归一化。
    function _pn_parsePositiveLong(value) {
        if (value == null) return null;
        const n = Number(String(value).trim());
        return Number.isFinite(n) && n > 0 ? n : null;
    }

    function _pn_extractTags(body) {
        let arr = body && body.tags && body.tags.tags;
        if (!Array.isArray(arr) || arr.length === 0) {
            arr = Array.isArray(body && body.tags) ? body.tags : null;
        }
        if (!Array.isArray(arr) || arr.length === 0) return [];
        const out = [];
        for (const t of arr) {
            let name = '';
            if (typeof t === 'string') name = t;
            else if (t && typeof t === 'object') name = String(t.tag || t.name || '');
            if (!name) continue;
            let translated = null;
            const tr = t && typeof t === 'object' ? t.translation : null;
            if (tr && typeof tr === 'object') {
                const en = String(tr.en || '');
                if (en) translated = en;
            }
            out.push({name, translatedName: translated});
        }
        return out;
    }

    function _pn_extractReadingTimeSeconds(node) {
        const fields = ['readingTimeSeconds', 'readingTime', 'readTime', 'estimatedReadingTime'];
        for (const f of fields) {
            const v = node ? node[f] : undefined;
            if (v == null) continue;
            if (typeof v === 'number') return v > 0 ? Math.floor(v) : null;
            const raw = String(v).trim();
            if (!raw) continue;
            const digits = raw.replace(/[^0-9]/g, '');
            if (!digits) continue;
            const n = parseInt(digits, 10);
            if (Number.isFinite(n) && n > 0) return n;
        }
        return null;
    }

    function _pn_countPages(content) {
        if (!content) return 1;
        let pages = 1, idx = 0;
        while ((idx = content.indexOf('[newpage]', idx)) >= 0) {
            pages++;
            idx += '[newpage]'.length;
        }
        return pages;
    }

    function _pn_extractCoverUrl(node) {
        if (!node) return '';
        for (const parent of ['imageUrls', 'urls']) {
            const urls = node[parent];
            if (urls && typeof urls === 'object') {
                for (const k of ['original', 'large', 'regular', 'medium', 'squareMedium']) {
                    const u = String(urls[k] || '');
                    if (u) return u;
                }
            }
        }
        for (const k of ['coverUrl', 'url', 'thumbnailUrl']) {
            const u = String(node[k] || '');
            if (u) return u;
        }
        return '';
    }

    function _pn_extractUploadTimestamp(node) {
        if (!node) return null;
        for (const f of ['uploadDate', 'createDate', 'updateDate']) {
            const iso = String(node[f] || '');
            if (!iso) continue;
            const ts = Date.parse(iso);
            if (Number.isFinite(ts) && ts > 0) return ts;
        }
        return null;
    }

    function _pn_extractTextEmbeddedImages(body) {
        const node = body && body.textEmbeddedImages;
        if (!node || typeof node !== 'object') return {};
        const out = {};
        for (const key of Object.keys(node)) {
            const item = node[key];
            const url = item && item.urls && item.urls.original ? String(item.urls.original) : '';
            if (!url) continue;
            try {
                const u = new URL(url);
                if (!u.host || !/\.pximg\.net$/.test(u.host)) continue;
            } catch (_) {
                continue;
            }
            out[String(key)] = url;
        }
        return out;
    }

    function _pn_extractSeriesCoverUrl(meta) {
        if (!meta) return '';
        const urls = meta.cover && meta.cover.urls;
        if (urls && typeof urls === 'object') {
            for (const k of ['original', '1200x1200', '720x720', '480mw', '240mw']) {
                const u = String(urls[k] || '');
                if (u) return u;
            }
        }
        for (const k of ['coverImageUrl', 'coverImage', 'thumbnailUrl']) {
            const u = String(meta[k] || '');
            if (u) return u;
        }
        return '';
    }

    function buildNovelMetaFromPixivBody(novelId, body) {
        const nav = body && body.seriesNavData;
        const hasSeries = nav && Number(nav.seriesId) > 0;
        return {
            novelId: Number(novelId),
            title: String((body && body.title) || ''),
            xRestrict: Number((body && body.xRestrict) || 0),
            isAi: Number((body && body.aiType) || 0) >= 2,
            bookmarkCount: body && body.bookmarkCount != null ? Number(body.bookmarkCount) : -1,
            authorId: _pn_parsePositiveLong(body && body.userId),
            authorName: String((body && body.userName) || ''),
            description: typeof body?.description === 'string' ? body.description : null,
            tags: _pn_extractTags(body),
            seriesId: hasSeries ? Number(nav.seriesId) : null,
            seriesOrder: hasSeries ? Number(nav.order || 0) : null,
            seriesTitle: hasSeries ? String(nav.title || '') : null,
            content: String((body && body.content) || ''),
            wordCount: body && body.wordCount != null ? Number(body.wordCount) : null,
            textLength: body && body.characterCount != null ? Number(body.characterCount) : null,
            readingTimeSeconds: _pn_extractReadingTimeSeconds(body),
            pageCount: _pn_countPages(body && body.content),
            isOriginal: !!(body && body.isOriginal),
            language: String((body && body.language) || ''),
            coverUrl: _pn_extractCoverUrl(body),
            uploadTimestamp: _pn_extractUploadTimestamp(body),
            textEmbeddedImages: _pn_extractTextEmbeddedImages(body)
        };
    }

    function buildForwardMetaJson(meta) {
        if (!meta || typeof meta !== 'object') return null;
        try {
            const pruned = { ...meta };
            const stripKeys = ['userIllusts', 'userNovels', 'zoneConfig', 'extraData', 'noLoginData',
                'comicPromotion', 'fanboxPromotion', 'contestBanners', 'contestData',
                'pollData', 'imageResponseData', 'imageResponseOutData'];
            stripKeys.forEach(k => { delete pruned[k]; });
            return JSON.stringify(pruned);
        } catch (_) {
            return null;
        }
    }
    // <<< SHARED:pixiv-metadata.js
    /* ========== Pixiv bookmark helper ==========
     * 直连 Pixiv 发 bookmark 请求（GM_xmlhttpRequest 自带浏览器登录态含 HttpOnly
     * PHPSESSID）；不再把 document.cookie 透传给后端让后端代发，那条路径取不到 PHPSESSID
     * 必然失败。CSRF token 通过首页 HTML 正则提取（与后端 PixivBookmarkService.fetchCsrfToken
     * 同款）+ 缓存复用。返回 {status, message} 与现有 bookmarkResult 渲染管线兼容。
     * ------------------------------------------------------------------------ */
    let _pixivCsrfToken = null;

    function _resetPixivCsrfToken() {
        _pixivCsrfToken = null;
    }

    function fetchPixivCsrfToken() {
        if (_pixivCsrfToken) return Promise.resolve(_pixivCsrfToken);
        return new Promise((resolve, reject) => {
            GM_xmlhttpRequest({
                method: 'GET',
                url: 'https://www.pixiv.net/',
                headers: {Referer: 'https://www.pixiv.net/'},
                onload: (res) => {
                    const body = res.responseText || '';
                    const patterns = [
                        /token\\":\\"([^\\"]+)\\"/,
                        /"token":"([^"]+)"/,
                        /&quot;token&quot;\s*:\s*&quot;([^&]+)&quot;/
                    ];
                    for (const p of patterns) {
                        const m = body.match(p);
                        if (m && m[1]) {
                            _pixivCsrfToken = m[1];
                            return resolve(_pixivCsrfToken);
                        }
                    }
                    reject(new Error(t('common.bookmark.csrf-missing')));
                },
                onerror: () => reject(new Error(t('common.bookmark.request-failed'))),
                ontimeout: () => reject(new Error(t('common.bookmark.request-failed')))
            });
        });
    }

    async function _pixivBookmark(url, payload) {
        let token;
        try {
            token = await fetchPixivCsrfToken();
        } catch (e) {
            return {status: 'failed', message: e && e.message ? e.message : 'csrf failed'};
        }
        return new Promise((resolve) => {
            GM_xmlhttpRequest({
                method: 'POST',
                url,
                headers: {
                    'Content-Type': 'application/json; charset=utf-8',
                    'x-csrf-token': token,
                    Referer: 'https://www.pixiv.net/'
                },
                data: JSON.stringify(payload),
                onload: (res) => {
                    let body = null;
                    try { body = JSON.parse(res.responseText || '{}'); } catch (_) {}
                    if (res.status === 200) {
                        if (body && body.error) {
                            _resetPixivCsrfToken();
                            resolve({status: 'failed', message: body.message || 'pixiv error'});
                            return;
                        }
                        resolve(body && body.error === false
                            ? {status: 'success'}
                            : {status: 'failed', message: UserscriptDownloadOptions.text('unavailable')});
                        return;
                    }
                    if (res.status === 401 || res.status === 403) {
                        _resetPixivCsrfToken();
                        resolve({status: 'failed', message: t('common.bookmark.login-required')});
                        return;
                    }
                    resolve({status: 'failed', message: 'HTTP ' + res.status});
                },
                onerror: () => resolve({status: 'failed', message: t('common.bookmark.request-failed')}),
                ontimeout: () => resolve({status: 'failed', message: t('common.bookmark.request-failed')})
            });
        });
    }

    function pixivBookmarkArtwork(artworkId) {
        return _pixivBookmark('https://www.pixiv.net/ajax/illusts/bookmarks/add', {
            illust_id: String(artworkId),
            restrict: 0,
            comment: '',
            tags: []
        });
    }

    function pixivBookmarkNovel(novelId) {
        return _pixivBookmark('https://www.pixiv.net/ajax/novels/bookmarks/add', {
            novel_id: String(novelId),
            restrict: 0,
            comment: '',
            tags: []
        });
    }


    // >>> SHARED:novel-browser-import.js
    // 仅向精确回环后端交换浏览器取得的小说响应。
    const NovelBrowserImport = (() => {
        function isLoopback(serverBase) {
            try {
                const url = new URL(serverBase);
                return (url.protocol === 'http:' || url.protocol === 'https:')
                    && !url.username && !url.password
                    && (url.hostname === 'localhost' || url.hostname === '127.0.0.1' || url.hostname === '[::1]');
            } catch (_) {
                return false;
            }
        }

        function request(options) {
            return new Promise((resolve, reject) => {
                GM_xmlhttpRequest(Object.assign({}, options, {
                    anonymous: true,
                    timeout: 5000,
                    onload: resolve,
                    onerror: reject,
                    onabort: reject,
                    ontimeout: reject
                }));
            });
        }

        function parse(response) {
            try {
                return JSON.parse(response && response.responseText || '{}');
            } catch (_) {
                return {};
            }
        }

        async function importResponse(serverBase, novelId, responseText, signal) {
            signal?.throwIfAborted();
            if (!isLoopback(serverBase)) return null;
            const id = Number(novelId);
            if (!Number.isSafeInteger(id) || id <= 0 || typeof responseText !== 'string') return null;

            const tokenResponse = await request({
                method: 'GET',
                url: `${serverBase}/api/novel/browser-import/token`
            });
            signal?.throwIfAborted();
            if (tokenResponse.status === 403 || tokenResponse.status === 404) return null;
            const tokenBody = parse(tokenResponse);
            if (tokenResponse.status !== 200 || typeof tokenBody.token !== 'string' || !tokenBody.token) {
                throw new Error(tokenBody.error || `HTTP ${tokenResponse.status}`);
            }

            const importResponse = await request({
                method: 'POST',
                url: `${serverBase}/api/novel/browser-import/${encodeURIComponent(id)}`,
                headers: {
                    Origin: new URL(serverBase).origin,
                    'Content-Type': 'application/json',
                    'X-Novel-Import-Token': tokenBody.token
                },
                data: responseText
            });
            signal?.throwIfAborted();
            if (importResponse.status === 403 || importResponse.status === 404) return null;
            const importBody = parse(importResponse);
            if (importResponse.status !== 200
                || typeof importBody.fetchToken !== 'string' || !importBody.fetchToken) {
                throw new Error(importBody.error || `HTTP ${importResponse.status}`);
            }
            return importBody.fetchToken;
        }

        return Object.freeze({importResponse});
    })();
    // <<< SHARED:novel-browser-import.js
    let singleNovelTranslation = null;

    // Pixiv 小说元数据（直连 Pixiv：GM_xmlhttpRequest 会带上浏览器的登录 Cookie，
    // 含 HttpOnly 的 PHPSESSID，从而能取到受限 / R18 小说的完整 meta 与正文 content。
    // 不要走后端代理 + document.cookie —— document.cookie 取不到 HttpOnly 会话 Cookie，
    // 导致后端以匿名身份请求 Pixiv，受限小说被隐藏或元信息缺失）。
    async function getNovelMeta(novelId) {
        const requestedBase = serverBase;
        return new Promise((resolve, reject) => {
            GM_xmlhttpRequest({
                method: 'GET',
                url: `https://www.pixiv.net/ajax/novel/${encodeURIComponent(novelId)}?lang=zh`,
                headers: {Referer: 'https://www.pixiv.net/'},
                onload: async function (response) {
                    try {
                        const data = JSON.parse(response.responseText);
                        if (data && data.error) {
                            reject(new Error(data.message || 'pixiv novel meta error'));
                            return;
                        }
                        if (response.status < 200 || response.status >= 300) {
                            reject(new Error('meta HTTP ' + response.status));
                            return;
                        }
                        const meta = buildNovelMetaFromPixivBody(novelId, data.body || {});
                        if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));
                        meta.fetchToken = await NovelBrowserImport.importResponse(requestedBase, novelId, response.responseText);
                        if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));
                        resolve(meta);
                    } catch (e) {
                        reject(e);
                    }
                },
                onerror: reject
            });
        });
    }

    // 小说三态判重：null = 未下载；{deleted:false} = 已下载；{deleted:true} = 已下载但被画廊删除（软删除）
    async function checkNovelDownloaded(novelId) {
        return new Promise((resolve, reject) => {
            const fail = (status = 0) => reject(new Error(t('single.alert.download-failed', null,
                        {message: 'HTTP ' + status})));
            GM_xmlhttpRequest({
                method: 'GET',
                url: `${serverBase}/api/novel/${encodeURIComponent(novelId)}/downloaded`,
                timeout: 5000,
                onload: res => {
                    if (res.status !== 200) { fail(res.status); return; }
                    try {
                        const data = JSON.parse(res.responseText);
                        if (!data || typeof data.downloaded !== 'boolean' || typeof data.deleted !== 'boolean') { fail(); return; }
                        resolve(data.downloaded ? {deleted: data.deleted} : null);
                    } catch { fail(); }
                },
                onerror: () => fail(), ontimeout: () => fail()
            });
        });
    }

    async function downloadNovel() {
        const novelId = getNovelId();
        if (!novelId) {
            alert(t('single.alert.no-novel-id', '无法获取小说ID'));
            return;
        }
        const isBackendAvailable = await checkBackendStatus();
        if (!isBackendAvailable) {
            alert(t('single.alert.backend-not-running', null, {serverBase: serverBase}));
            return;
        }
        try {
            const skipHistory = GM_getValue(KEY_SKIP_HISTORY, false);
            if (skipHistory) {
                const already = await checkNovelDownloaded(novelId);
                // 软删除记录 + 允许重下：当作未下载继续走正常下载流程（落库后删除标记自动复位）
                if (already && !(already.deleted && GM_getValue(KEY_REDOWNLOAD_DELETED, false))) {
                    alert(already.deleted
                        ? t('single.alert.novel-history-skipped-deleted', null, {novelId: novelId})
                        : t('single.alert.novel-history-skipped', null, {novelId: novelId}));
                    return;
                }
            }
            alert(t('single.alert.novel-start-download', null, {novelId: novelId}));
            const requestedBase = serverBase;
            const meta = await getNovelMeta(novelId);
            if (!UserscriptDownloadOptions.matches(meta, 'novel')) {
                showUserscriptDownloadNotice(UserscriptDownloadOptions.text('filtered'));
                return;
            }
            const fmt = (GM_getValue(KEY_NOVEL_FORMAT, 'txt') || 'txt').toLowerCase();
            const bookmark = GM_getValue(KEY_BOOKMARK_AFTER_DL, false);
            const body = {
                novelId: Number(novelId),
                fetchToken: meta.fetchToken || null,
                other: {
                    // bookmark 由脚本侧直连 Pixiv 完成（见下方 pixivBookmarkNovel 调用），
                    // 永远不让后端代发 —— document.cookie 取不到 HttpOnly PHPSESSID。
                    bookmark: false,
                    ...await UserscriptDownloadOptions.other('novel'),
                    acquisitionMode: 'single-import',
                    format: fmt
                }
            };
            if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));
            const response = await new Promise((resolve, reject) => {
                const headers = {Origin: new URL(requestedBase).origin, 'Content-Type': 'application/json'};
                GM_xmlhttpRequest({
                    method: 'POST',
                    url: `${serverBase}/api/novel/download`,
                    headers,
                    data: JSON.stringify(body),
                    onload: (res) => {
                        if (requestedBase !== serverBase) { reject(new Error(UserscriptDownloadOptions.text('unavailable'))); return; }
                        let data = null;
                        try {
                            data = JSON.parse(res.responseText);
                        } catch (_) {
                        }
                        if (res.status === 401) {
                            handleUnauthorized();
                            reject(new Error(t('common.dialog.unauthorized'), {cause: res.status}));
                        } else if (!data || typeof data !== 'object' || Array.isArray(data)) {
                            reject(new Error(UserscriptDownloadOptions.text('unavailable'), {cause: res.status}));
                        } else if (res.status === 200) {
                            resolve(data);
                        } else {
                            reject(new Error(data.message || UserscriptDownloadOptions.text('unavailable'), {cause: res.status}));
                        }
                    },
                    onerror: reject
                });
            });
            if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));
            createDownloadUI();
            if (body.other.autoTranslate && !response.alreadyDownloaded) {
                const item = {novelId};
                singleNovelTranslation = item;
                UserscriptNovelTranslation.watch(item, novelId,
                    () => singleNovelTranslation === item && String(getNovelId()) === String(novelId),
                    () => showUserscriptDownloadNotice(UserscriptNovelTranslation.label(item)), true);
            }
            const typeHint = t('single.type.novel', '小说（{format}）', {format: fmt.toUpperCase()});
            alert(t('single.alert.download-submitted', null, {
                typeHint: typeHint,
                message: response.message || ''
            }));
            // 脚本端直连 Pixiv 完成 bookmark（best-effort，不阻断下载结果）。
            if (bookmark) {
                const bookmarkResult = await pixivBookmarkNovel(novelId);
                if (bookmarkResult.status !== 'success') {
                    alert(t('single.alert.bookmark-failed', '收藏失败：{message}', {
                        message: bookmarkResult.message || ''
                    }));
                }
            }
        } catch (error) {
            logSingleDownloadFailure('Novel', novelId, error);
            alert(t('single.alert.download-failed', null, {message: error.message}));
        }
    }

    function logSingleDownloadFailure(kind, workId, error) {
        const status = error?.cause ?? error?.status;
        let reason = 'operation-failed';
        if (status === 0) reason = 'network';
        else if (Number.isInteger(status) && status >= 400 && status <= 599) reason = 'http-' + status;
        else if (status === 200 || error instanceof SyntaxError) reason = 'response-rejected';
        console.error('%s download failed: workId=%s reason=%s', kind, workId, reason);
    }

    // 获取图片URL
    async function getImageUrls(artworkId) {
        return new Promise((resolve, reject) => {
            GM_xmlhttpRequest({
                method: 'GET',
                url: `https://www.pixiv.net/ajax/illust/${artworkId}/pages`,
                headers: {
                    'Referer': 'https://www.pixiv.net/'
                },
                onload: function (response) {
                    try {
                        const data = JSON.parse(response.responseText);
                        if (data.error) {
                            reject(new Error(data.message));
                            return;
                        }

                        const urls = data.body.map(page => page.urls.original);
                        resolve(urls);
                    } catch (e) {
                        reject(e);
                    }
                },
                onerror: function (error) {
                    reject(error);
                }
            });
        });
    }

    // 从 Pixiv meta 中提取 tags，返回 [{name, translatedName}] 数组
    function extractTagsFromMeta(meta) {
        const arr = meta && meta.tags && Array.isArray(meta.tags.tags) ? meta.tags.tags : [];
        return arr
            .filter(t => t && t.tag)
            .map(t => ({
                name: String(t.tag),
                translatedName: (t.translation && t.translation.en) ? String(t.translation.en) : null
            }));
    }


    // 单作品每次下载只查询一次系列，避免跨导航保留失败或过期资料。
    function fetchSeriesEnrichment(seriesId) {
        const sid = Number(seriesId);
        if (!Number.isFinite(sid) || sid <= 0) return Promise.resolve(null);
        return new Promise((resolve) => {
            GM_xmlhttpRequest({
                method: 'GET',
                url: `https://www.pixiv.net/ajax/series/${sid}?p=1&lang=zh`,
                headers: {Referer: 'https://www.pixiv.net/'},
                onload: (res) => {
                    try {
                        const data = JSON.parse(res.responseText);
                        if (!data || data.error) return resolve(null);
                        const arr = data.body && data.body.illustSeries;
                        const meta = Array.isArray(arr) && arr.length > 0 ? arr[0] : null;
                        if (!meta) return resolve(null);
                        resolve({
                            caption: String(meta.caption || ''),
                            coverUrl: _pn_extractSeriesCoverUrl(meta)
                        });
                    } catch (_) { resolve(null); }
                },
                onerror: () => resolve(null)
            });
        });
    }

    // 获取作品元数据
    async function getArtworkMeta(artworkId) {
        return new Promise((resolve, reject) => {
            GM_xmlhttpRequest({
                method: 'GET',
                url: `https://www.pixiv.net/ajax/illust/${artworkId}`,
                headers: { 'Referer': 'https://www.pixiv.net/' },
                onload: function (response) {
                    try {
                        const data = JSON.parse(response.responseText);
                        if (data.error) reject(new Error(data.message));
                        else resolve(data.body);
                    } catch (e) { reject(e); }
                },
                onerror: reject
            });
        });
    }

    // 获取动图元数据
    async function getUgoiraMeta(artworkId) {
        return new Promise((resolve, reject) => {
            GM_xmlhttpRequest({
                method: 'GET',
                url: `https://www.pixiv.net/ajax/illust/${artworkId}/ugoira_meta`,
                headers: { 'Referer': 'https://www.pixiv.net/' },
                onload: function (response) {
                    try {
                        const data = JSON.parse(response.responseText);
                        if (data.error) reject(new Error(data.message));
                        else resolve(data.body);
                    } catch (e) { reject(e); }
                },
                onerror: reject
            });
        });
    }


    // 发送下载请求到后端
    async function sendDownloadRequest(artworkId, title, imageUrls, other) {
        const requestedUrl = getBackendURL();
        other = {...other, ...await UserscriptDownloadOptions.other('illust'), acquisitionMode: 'single-import'};
        if (requestedUrl !== getBackendURL()) throw new Error(UserscriptDownloadOptions.text('unavailable'));
        return new Promise((resolve, reject) => {
            const requestData = {
                artworkId: parseInt(artworkId),
                title: title,
                imageUrls: imageUrls,
                referer: 'https://www.pixiv.net/',
                // bookmark 已迁到脚本端，后端不再需要用户 Pixiv cookie；pximg 下图只看 Referer。
                cookie: null,
                other: other || {}
            };
            const headers = {Origin: new URL(requestedUrl).origin, 'Content-Type': 'application/json'};

            GM_xmlhttpRequest({
                method: 'POST',
                url: requestedUrl,
                headers,
                data: JSON.stringify(requestData),
                onload: function (response) {
                    if (requestedUrl !== getBackendURL()) { reject(new Error(UserscriptDownloadOptions.text('unavailable'))); return; }
                    if (response.status === 401) {
                        handleUnauthorized();
                        reject(new Error(t('common.dialog.unauthorized'), {cause: response.status}));
                        return;
                    }
                    try {
                        const data = JSON.parse(response.responseText);
                        if (!data || typeof data !== 'object' || Array.isArray(data)) {
                            reject(new Error(UserscriptDownloadOptions.text('unavailable'), {cause: response.status}));
                            return;
                        }
                        if (response.status === 200 && data.success) {
                            resolve(data);
                        } else {
                            reject(new Error(data.message || UserscriptDownloadOptions.text('unavailable'), {cause: response.status}));
                        }
                    } catch (e) {
                        reject(new Error(e.message, {cause: response.status}));
                    }
                },
                onerror: function (error) {
                    reject(error);
                }
            });
        });
    }

    // 检查后端服务状态
    async function checkBackendStatus() {
        return new Promise((resolve) => {
            GM_xmlhttpRequest({
                method: 'GET',
                url: serverBase + '/api/download/status',
                timeout: 3000,
                onload: function (response) {
                    resolve(response.status === 200);
                },
                onerror: function () {
                    resolve(false);
                },
                ontimeout: function () {
                    resolve(false);
                }
            });
        });
    }

    // 下载图片
    async function checkDownloaded(artworkId, verifyFiles = false) {
        return new Promise((resolve, reject) => {
            const query = verifyFiles ? '?verifyFiles=true' : '';
            const fail = (status = 0) => reject(new Error(t('single.alert.download-failed', null,
                    {message: 'HTTP ' + status})));
            GM_xmlhttpRequest({
                method: 'GET', url: `${getDownloadedCheckBase()}/${artworkId}${query}`,
                timeout: 5000,
                onload: response => {
                    if (response.status === 401) handleUnauthorized();
                    if (response.status === 400) { resolve(null); return; }
                    if (response.status !== 200) { fail(response.status); return; }
                    try {
                        const data = JSON.parse(response.responseText);
                        if (!data.artworkId) { fail(response.status); return; }
                        resolve({deleted: !!data.deleted});
                    } catch { fail(response.status); }
                },
                onerror: () => fail(), ontimeout: () => fail()
            });
        });
    }

    async function downloadImages() {
        if (getNovelId()) {
            return downloadNovel();
        }
        const artworkId = getArtworkId();
        if (!artworkId) {
            alert(t('single.alert.no-artwork-id', '无法获取作品ID'));
            return;
        }

        // 检查后端服务是否可用
        const isBackendAvailable = await checkBackendStatus();
        if (!isBackendAvailable) {
            alert(t('single.alert.backend-not-running', null, { serverBase: serverBase }));
            return;
        }

        try {
            // 检查是否已下载
            const skipHistory = GM_getValue(KEY_SKIP_HISTORY, false);
            const verifyHistoryFiles = skipHistory && GM_getValue(KEY_VERIFY_HISTORY_FILES, false);
            if (skipHistory) {
                const downloaded = await checkDownloaded(artworkId, verifyHistoryFiles);
                // 软删除记录 + 允许重下：当作未下载继续走正常下载流程（落库后删除标记自动复位）
                if (downloaded && !(downloaded.deleted && GM_getValue(KEY_REDOWNLOAD_DELETED, false))) {
                    alert(downloaded.deleted
                        ? t('single.alert.history-skipped-deleted', null, { artworkId: artworkId })
                        : t('single.alert.history-skipped', null, { artworkId: artworkId }));
                    return;
                }
            }

            // 显示下载开始提示
            alert(t('single.alert.start-download', null, { artworkId: artworkId }));

            // 获取作品元数据（用于标题和类型检测）
            const meta = await getArtworkMeta(artworkId);
            if (!UserscriptDownloadOptions.matches(meta, 'illust')) {
                showUserscriptDownloadNotice(UserscriptDownloadOptions.text('filtered'));
                return;
            }
            const title = (meta && meta.illustTitle) ? meta.illustTitle : `Artwork ${artworkId}`;
            const parsedAuthorId = Number.parseInt(String(meta?.userId || ''), 10);
            const authorId = Number.isFinite(parsedAuthorId) ? parsedAuthorId : null;
            const authorName = meta?.userName || null;
            const xRestrict = Number(meta?.xRestrict ?? 0);
            const isAi = Number(meta?.aiType ?? 0) >= 2;
            const description = meta?.description ?? null;
            const tags = extractTagsFromMeta(meta);

            let imageUrls;
            const bookmark = GM_getValue(KEY_BOOKMARK_AFTER_DL, false);
            // 系列导航：仅在 Pixiv 标注该作品属于某个漫画系列时附带。
            // 系列简介/封面通过 fetchSeriesEnrichment 直连 Pixiv 查询。
            const nav = meta && meta.seriesNavData;
            const seriesId = nav && Number(nav.seriesId) > 0 ? Number(nav.seriesId) : null;
            const seriesEnrich = seriesId ? await fetchSeriesEnrichment(seriesId) : null;
            const seriesFields = seriesId ? {
                seriesId,
                seriesOrder: Number(nav.order || 0),
                seriesTitle: nav.title || '',
                seriesDescription: seriesEnrich && seriesEnrich.caption ? seriesEnrich.caption : null,
                seriesCoverUrl: seriesEnrich && seriesEnrich.coverUrl ? seriesEnrich.coverUrl : null
            } : {};
            // bookmark 由脚本侧直连 Pixiv 完成（见下方 pixivBookmarkArtwork 调用），
            // 永远不让后端代发 —— document.cookie 取不到 HttpOnly PHPSESSID。
            let other = { bookmark: false, authorId, authorName, xRestrict, isAi, description, tags, ...seriesFields };

            if (meta && meta.illustType === 2) {
                // 动图作品：获取ugoira元数据，下载ZIP并在后端合成WebP
                const ugoiraMeta = await getUgoiraMeta(artworkId);
                const zipSrc = ugoiraMeta.originalSrc || ugoiraMeta.src;
                imageUrls = [zipSrc];
                other = {
                    isUgoira: true,
                    ugoiraZipUrl: zipSrc,
                    ugoiraDelays: ugoiraMeta.frames.map(f => f.delay),
                    bookmark: false,
                    authorId,
                    authorName,
                    xRestrict,
                    isAi,
                    description,
                    tags,
                    ...seriesFields
                };
            } else if (meta && meta.pageCount === 1 && meta.urls && meta.urls.original) {
                // 单页插画：meta 已携带 original URL，无需再调用 /pages
                imageUrls = [meta.urls.original];
            } else {
                imageUrls = await getImageUrls(artworkId);
            }

            if (imageUrls.length === 0) {
                alert(t('single.alert.no-images', '未找到图片'));
                return;
            }

            // 顺手转发已抓到的原始 meta（轻剪枝），供后端旁路归一化 meta sidecar + 列投影（零额外请求）。
            const rawMetaJson = buildForwardMetaJson(meta);
            if (rawMetaJson) other.rawMetaJson = rawMetaJson;

            // 发送下载请求到后端
            const response = await sendDownloadRequest(artworkId, title, imageUrls, other);

            createDownloadUI();

            const typeHint = other.isUgoira
                ? t('single.type.ugoira', '动图（将合成为WebP）')
                : t('single.type.images', '图片数量: {count}张', { count: imageUrls.length });
            alert(t('single.alert.download-submitted', null, {
                typeHint: typeHint,
                message: response.message
            }));

            // 脚本端直连 Pixiv 完成 bookmark（best-effort，不阻断下载结果）。
            if (bookmark) {
                const bookmarkResult = await pixivBookmarkArtwork(artworkId);
                if (bookmarkResult.status !== 'success') {
                    alert(t('single.alert.bookmark-failed', '收藏失败：{message}', {
                        message: bookmarkResult.message || ''
                    }));
                }
            }

        } catch (error) {
            logSingleDownloadFailure('Artwork', artworkId, error);
            alert(t('single.alert.download-failed', null, { message: error.message }));
        }
    }

    // 创建下载UI
    function createDownloadUI() {
        // 移除已存在的UI
        const existingUI = document.getElementById('pixiv-java-downloader-ui');
        if (existingUI) {
            existingUI.remove();
        }
        const existingFab = document.getElementById('pixiv-single-java-mini-fab');
        if (existingFab) existingFab.remove();

        const target = getPageTarget();
        if (!target) return; // 不是单作品/单小说页面，不显示UI
        const isNovel = target.kind === 'novel';
        const artworkId = target.id;

        const skipHistoryEnabled = GM_getValue(KEY_SKIP_HISTORY, false);
        const verifyHistoryFilesEnabled = GM_getValue(KEY_VERIFY_HISTORY_FILES, false);

        const container = document.createElement('div');
        container.id = 'pixiv-java-downloader-ui';
        container.style.cssText = `
            position: fixed;
            top: 260px;
            right: 80px;
            z-index: 9999;
            background: var(--pixiv-panel-bg, white);
            border: 2px solid #0096fa;
            border-radius: 8px;
            padding: 10px;
            box-shadow: 0 2px 10px rgba(0,0,0,0.2);
            min-width: 260px;
            font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
        `;

        const titleRow = document.createElement('div');
        titleRow.style.cssText = `
            display: flex;
            align-items: center;
            gap: 8px;
            margin-bottom: 5px;
            border-bottom: 1px solid var(--pixiv-panel-line, #eee);
            padding-bottom: 5px;
        `;

        const titleDiv = document.createElement('div');
        titleDiv.textContent = isNovel
            ? t('single.novel.title', 'Pixiv小说下载器 (Java后端)')
            : t('single.title', 'Pixiv下载器 (Java后端)');
        titleDiv.style.cssText = `
            font-weight: bold;
            color: var(--pixiv-panel-text, #333);
            text-align: center;
            font-size: 16px;
            flex: 1;
        `;
        const collapseBtn = document.createElement('button');
        collapseBtn.textContent = '◀';
        collapseBtn.title = t('single.action.collapse', '收起');
        collapseBtn.style.cssText = 'background:none;border:1px solid var(--pixiv-panel-line, #ccc);border-radius:4px;cursor:pointer;font-size:12px;padding:2px 6px;color:var(--pixiv-panel-muted, #666);flex-shrink:0;';
        collapseBtn.addEventListener('click', () => toggleSinglePanel(true));
        titleRow.appendChild(collapseBtn);
        titleRow.appendChild(titleDiv);
        titleRow.appendChild(buildLangSwitcher());

        const statusDiv = document.createElement('div');
        statusDiv.textContent = isNovel
            ? t('single.novel.status.ready', '⬇️ 可下载此小说')
            : t('single.status.ready', '⬇️ 可下载此作品');
        statusDiv.style.cssText = `
            font-weight: bold;
            margin-bottom: 8px;
            color: var(--pixiv-panel-info, #0096fa);
            text-align: center;
            font-size: 14px;
        `;

        const button = document.createElement('button');
        button.textContent = isNovel
            ? t('single.novel.button.download', '📥 通过后端下载小说')
            : t('single.button.download', '📥 通过后端下载');
        button.style.cssText = `
            width: 100%;
            background: #0096fa;
            color: white;
            border: none;
            padding: 8px 12px;
            border-radius: 5px;
            cursor: pointer;
            font-size: 14px;
            font-weight: bold;
            transition: background 0.2s;
            margin-bottom: 5px;
        `;
        button.addEventListener('mouseenter', () => {
            button.style.background = '#007acc';
        });
        button.addEventListener('mouseleave', () => {
            button.style.background = '#0096fa';
        });
        button.addEventListener('click', downloadImages);

        // 下载后收藏开关
        const bookmarkRow = document.createElement('div');
        bookmarkRow.style.cssText = 'display:flex;align-items:center;gap:6px;margin-bottom:6px;font-size:12px;color:var(--pixiv-panel-text, #555);';
        const bookmarkChk = document.createElement('input');
        bookmarkChk.type = 'checkbox';
        bookmarkChk.id = 'pixiv-dl-bookmark';
        bookmarkChk.checked = GM_getValue(KEY_BOOKMARK_AFTER_DL, false);
        bookmarkChk.addEventListener('change', () => GM_setValue(KEY_BOOKMARK_AFTER_DL, bookmarkChk.checked));
        const bookmarkLabel = document.createElement('label');
        bookmarkLabel.htmlFor = 'pixiv-dl-bookmark';
        bookmarkLabel.textContent = t('single.option.bookmark', '下载后自动收藏');
        bookmarkLabel.style.cursor = 'pointer';
        bookmarkRow.appendChild(bookmarkChk);
        bookmarkRow.appendChild(bookmarkLabel);

        const skipHistoryRow = document.createElement('div');
        skipHistoryRow.style.cssText = 'display:flex;align-items:center;gap:6px;margin-bottom:6px;font-size:12px;color:var(--pixiv-panel-text, #555);';
        const skipHistoryChk = document.createElement('input');
        skipHistoryChk.type = 'checkbox';
        skipHistoryChk.id = 'pixiv-dl-skip-history';
        skipHistoryChk.checked = skipHistoryEnabled;
        const skipHistoryLabel = document.createElement('label');
        skipHistoryLabel.htmlFor = 'pixiv-dl-skip-history';
        skipHistoryLabel.textContent = t('single.option.skip-history', '跳过历史下载');
        skipHistoryLabel.style.cursor = 'pointer';
        skipHistoryRow.appendChild(skipHistoryChk);
        skipHistoryRow.appendChild(skipHistoryLabel);

        const verifyHistoryFilesRow = document.createElement('div');
        verifyHistoryFilesRow.style.cssText = `display:${skipHistoryEnabled ? 'flex' : 'none'};align-items:center;gap:6px;margin-bottom:6px;font-size:12px;color:var(--pixiv-panel-text, #555);`;
        const verifyHistoryFilesChk = document.createElement('input');
        verifyHistoryFilesChk.type = 'checkbox';
        verifyHistoryFilesChk.id = 'pixiv-dl-verify-history-files';
        verifyHistoryFilesChk.checked = verifyHistoryFilesEnabled;
        const verifyHistoryFilesLabel = document.createElement('label');
        verifyHistoryFilesLabel.htmlFor = 'pixiv-dl-verify-history-files';
        verifyHistoryFilesLabel.textContent = t('single.option.verify-history-files', '实际目录检测');
        verifyHistoryFilesLabel.style.cursor = 'pointer';
        const verifyHistoryFilesHelp = document.createElement('span');
        verifyHistoryFilesHelp.textContent = '?';
        verifyHistoryFilesHelp.title = t('common.option.verify-history-files.tooltip', VERIFY_HISTORY_FILES_TOOLTIP);
        verifyHistoryFilesHelp.style.cssText = 'display:inline-flex;align-items:center;justify-content:center;width:14px;height:14px;border:1px solid var(--pixiv-panel-muted, #999);border-radius:50%;color:var(--pixiv-panel-muted, #666);font-size:10px;font-weight:700;line-height:1;cursor:help;user-select:none;flex-shrink:0;';
        verifyHistoryFilesRow.appendChild(verifyHistoryFilesChk);
        verifyHistoryFilesRow.appendChild(verifyHistoryFilesLabel);
        verifyHistoryFilesRow.appendChild(verifyHistoryFilesHelp);

        const redownloadDeletedRow = document.createElement('div');
        redownloadDeletedRow.style.cssText = `display:${skipHistoryEnabled ? 'flex' : 'none'};align-items:center;gap:6px;margin-bottom:6px;font-size:12px;color:var(--pixiv-panel-text, #555);`;
        const redownloadDeletedChk = document.createElement('input');
        redownloadDeletedChk.type = 'checkbox';
        redownloadDeletedChk.id = 'pixiv-dl-redownload-deleted';
        redownloadDeletedChk.checked = GM_getValue(KEY_REDOWNLOAD_DELETED, false);
        const redownloadDeletedLabel = document.createElement('label');
        redownloadDeletedLabel.htmlFor = 'pixiv-dl-redownload-deleted';
        redownloadDeletedLabel.textContent = t('single.option.redownload-deleted', '允许已删除的作品被重新下载');
        redownloadDeletedLabel.style.cursor = 'pointer';
        const redownloadDeletedHelp = document.createElement('span');
        redownloadDeletedHelp.textContent = '?';
        redownloadDeletedHelp.title = t('common.option.redownload-deleted.tooltip', '通过画廊删除的作品会保留删除标记：不勾选（默认）时视为已下载而跳过；勾选后重新下载，成功后删除标记自动清除');
        redownloadDeletedHelp.style.cssText = 'display:inline-flex;align-items:center;justify-content:center;width:14px;height:14px;border:1px solid var(--pixiv-panel-muted, #999);border-radius:50%;color:var(--pixiv-panel-muted, #666);font-size:10px;font-weight:700;line-height:1;cursor:help;user-select:none;flex-shrink:0;';
        redownloadDeletedRow.appendChild(redownloadDeletedChk);
        redownloadDeletedRow.appendChild(redownloadDeletedLabel);
        redownloadDeletedRow.appendChild(redownloadDeletedHelp);
        redownloadDeletedChk.addEventListener('change', () => {
            GM_setValue(KEY_REDOWNLOAD_DELETED, redownloadDeletedChk.checked);
        });

        skipHistoryChk.addEventListener('change', () => {
            GM_setValue(KEY_SKIP_HISTORY, skipHistoryChk.checked);
            verifyHistoryFilesRow.style.display = skipHistoryChk.checked ? 'flex' : 'none';
            redownloadDeletedRow.style.display = skipHistoryChk.checked ? 'flex' : 'none';
        });
        verifyHistoryFilesChk.addEventListener('change', () => {
            GM_setValue(KEY_VERIFY_HISTORY_FILES, verifyHistoryFilesChk.checked);
        });

        // 小说格式选择（仅小说页面显示）
        const novelFormatRow = document.createElement('div');
        novelFormatRow.style.cssText = `display:${isNovel ? 'flex' : 'none'};align-items:center;gap:6px;margin-bottom:6px;font-size:12px;color:var(--pixiv-panel-text, #555);`;
        const novelFormatLabel = document.createElement('label');
        novelFormatLabel.htmlFor = 'pixiv-dl-novel-format';
        novelFormatLabel.textContent = t('single.novel.format-label', '小说格式:');
        const novelFormatSel = document.createElement('select');
        novelFormatSel.id = 'pixiv-dl-novel-format';
        novelFormatSel.style.cssText = 'flex:1;padding:3px 4px;border:1px solid var(--pixiv-panel-line, #ddd);border-radius:4px;font-size:12px;';
        [['txt', t('single.novel.format-txt', '纯文本（TXT）')],
            ['html', t('single.novel.format-html', '网页（HTML）')],
            ['epub', t('single.novel.format-epub', '电子书（EPUB）')]].forEach(([val, label]) => {
            const opt = document.createElement('option');
            opt.value = val;
            opt.textContent = label;
            novelFormatSel.appendChild(opt);
        });
        novelFormatSel.value = GM_getValue(KEY_NOVEL_FORMAT, 'txt');
        novelFormatSel.addEventListener('change', () => GM_setValue(KEY_NOVEL_FORMAT, novelFormatSel.value));
        novelFormatRow.appendChild(novelFormatLabel);
        novelFormatRow.appendChild(novelFormatSel);

        const artworkIdDiv = document.createElement('div');
        artworkIdDiv.textContent = isNovel
            ? t('single.novel.id', '小说ID: {id}', { id: artworkId })
            : t('single.artwork-id', '作品ID: {id}', { id: artworkId });
        artworkIdDiv.style.cssText = `
            font-size: 12px;
            color: var(--pixiv-panel-muted, #666);
            text-align: center;
            margin-bottom: 5px;
        `;

        const backendStatusDiv = document.createElement('div');
        backendStatusDiv.id = 'backend-status';
        backendStatusDiv.textContent = t('single.backend.checking', '检查后端状态...');
        backendStatusDiv.style.cssText = `
            font-size: 11px;
            color: var(--pixiv-panel-muted, #888);
            text-align: center;
            margin-bottom: 5px;
        `;

        const infoDiv = document.createElement('div');
        infoDiv.textContent = t('single.info', '使用Java后端服务下载，支持完整文件夹结构');
        infoDiv.style.cssText = `
            font-size: 10px;
            color: var(--pixiv-panel-muted, #999);
            text-align: center;
        `;


        // 压缩包下载卡片

        container.appendChild(titleRow);
        container.appendChild(statusDiv);
        container.appendChild(button);
        container.appendChild(bookmarkRow);
        container.appendChild(skipHistoryRow);
        if (isNovel) {
            container.appendChild(redownloadDeletedRow);
            container.appendChild(novelFormatRow);
        } else {
            container.appendChild(verifyHistoryFilesRow);
            container.appendChild(redownloadDeletedRow);
        }
        mountUserscriptDownloadOptions(container);
        container.appendChild(artworkIdDiv);
        container.appendChild(backendStatusDiv);
        container.appendChild(infoDiv);
        document.body.appendChild(container);
        if (isNovel && singleNovelTranslation && String(singleNovelTranslation.novelId) === String(artworkId)) {
            showUserscriptDownloadNotice(UserscriptNovelTranslation.label(singleNovelTranslation));
        }

        // Mini FAB（收起态显示，固定在视口右侧，堆叠在工具箱 FAB 下方）
        const miniFab = document.createElement('button');
        miniFab.id = 'pixiv-single-java-mini-fab';
        miniFab.textContent = '☁️';
        miniFab.title = isNovel
            ? t('single.novel.title', 'Pixiv小说下载器 (Java后端)')
            : t('single.fab.title', 'Pixiv 单作品下载器 (Java后端)');
        miniFab.style.cssText = 'display:none;position:fixed;top:260px;right:20px;z-index:10001;background:#0096fa;color:white;border:none;border-radius:50%;width:40px;height:40px;cursor:pointer;font-size:18px;box-shadow:0 2px 8px rgba(0,0,0,0.3);line-height:40px;text-align:center;padding:0;';
        miniFab.addEventListener('click', () => toggleSinglePanel(true));
        document.body.appendChild(miniFab);

        // 重建面板时沿用当前折叠状态（初始值来自共享存储，跨脚本变更经 onChange 同步）
        applySinglePanelCollapsed();



        // 检查后端状态
        const checkedBase = serverBase;
        checkBackendStatus().then(available => {
            if (backendStatusDiv.isConnected && checkedBase === serverBase) {
                backendStatusDiv.textContent = available
                    ? t('single.backend.available', '✅ 后端服务可用')
                    : t('single.backend.unavailable', '❌ 后端服务未启动');
                backendStatusDiv.style.color = available ? 'var(--pixiv-panel-success)' : 'var(--pixiv-panel-danger)';
            }
        });
    }






    // 面板收起/展开：收起态显示 Mini FAB，展开态显示面板
    function applySinglePanelCollapsed() {
        const container = document.getElementById('pixiv-java-downloader-ui');
        const fab = document.getElementById('pixiv-single-java-mini-fab');
        if (panelCollapsed) {
            if (container) container.style.display = 'none';
            if (fab) fab.style.display = 'block';
        } else {
            if (container) container.style.display = 'block';
            if (fab) fab.style.display = 'none';
        }
    }

    function setSinglePanelCollapsed(collapsed, manual) {
        panelCollapsed = !!collapsed;
        applySinglePanelCollapsed();
        if (!panelCollapsed) {
            // 展开时与其它面板互斥：通知同侧面板收起
            document.dispatchEvent(new CustomEvent('pixiv_panel_active', { detail: 'single-java' }));
        }
        // 仅用户手动收/展写入共享状态；自动收起不持久化
        if (manual) PixivPanelState.set(panelCollapsed);
    }

    function toggleSinglePanel(manual) {
        setSinglePanelCollapsed(!panelCollapsed, manual);
    }

    // 初始化下载UI
    async function initDownloadUI() {
        try {
            // 等待页面基本加载
            await waitForPageLoad();

            // 等待Pixiv主要内容区域加载
            setTimeout(createDownloadUI, 1000);

            // 监听URL变化
            let lastUrl = location.href;
            new MutationObserver(() => {
                const url = location.href;
                if (url !== lastUrl) {
                    lastUrl = url;
                    setTimeout(createDownloadUI, 500);
                }
            }).observe(document, {subtree: true, childList: true});

        } catch (error) {
            console.log(t('log.init-download-ui-failed', '初始化下载UI失败'), error);
            setTimeout(createDownloadUI, 3000);
        }
    }

    // 注册菜单命令
    GM_registerMenuCommand(t('single.menu.download', '通过后端下载当前作品'), downloadImages);
    GM_registerMenuCommand(t('single.menu.server', '⚙️ 设置服务器地址'), () => {
        const input = prompt(t('single.prompt.server', '请输入后端服务器地址（不含末尾斜杠）:'), serverBase);
        if (input !== null) {
            serverBase = input.trim().replace(/\/$/, '') || DEFAULT_SERVER;
            GM_setValue(KEY_SERVER_URL, serverBase);
            createDownloadUI();
            alert(t('single.alert.server-updated', null, { serverBase: serverBase }));
        }
    });

    PixivUserscriptI18n.onChange(() => {
        createDownloadUI();
    });
    PixivUserscriptI18n.enrichFromBackend(serverBase);

    // 跨脚本共享折叠状态：仅“收起”跨脚本传播（收一个=全收），“展开”不在此级联
    PixivPanelState.onChange(c => {
        if (c && !panelCollapsed) {
            panelCollapsed = true;
            applySinglePanelCollapsed();
        }
    });

    // 跨脚本面板互斥：其它面板展开时收起本面板，避免同侧堆叠遮挡
    document.addEventListener('pixiv_panel_active', e => {
        if (e.detail && e.detail !== 'single-java' && !panelCollapsed) {
            panelCollapsed = true;
            applySinglePanelCollapsed();
        }
    });

    GM_registerMenuCommand(t('single.menu.open', '打开 Pixiv 单作品下载器面板'), () => {
        setSinglePanelCollapsed(false, true);
    });

    // 添加快捷键支持 (Ctrl+Shift+J)
    document.addEventListener('keydown', function (e) {
        if (e.ctrlKey && e.shiftKey && e.key === 'J') {
            e.preventDefault();
            downloadImages();
        }
    });

    // 首次启动提示
    checkExternalServerNotice();

    // 第一步：检查登录状态，通过后再初始化
    (async () => {
        const authed = await checkLoginStatus();
        if (!authed) return;


        // 启动初始化
        initDownloadUI();
    })();
})();
