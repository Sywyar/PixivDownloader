// ==UserScript==
// @name         Pixiv作品图片下载器（Java后端版）
// @namespace    http://tampermonkey.net/
// @version      2.2.3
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

    const KEY_USER_UUID = 'pixiv_user_uuid';
    const KEY_BOOKMARK_AFTER_DL = 'pixiv_bookmark_after_dl';
    const KEY_SKIP_HISTORY = 'pixiv_single_skip_history';
    const KEY_VERIFY_HISTORY_FILES = 'pixiv_single_verify_history_files';
    const KEY_REDOWNLOAD_DELETED = 'pixiv_single_redownload_deleted';
    const KEY_NOVEL_FORMAT = 'pixiv_single_novel_format';
    const VERIFY_HISTORY_FILES_TOOLTIP = '检查已登记的插画、漫画和动图是否完整，缺页或空文件会重新下载，检测出错则报错。历史记录会保留，已删除作品按重下设置处理。';

    // 动态 URL 计算
    const getBackendURL = () => serverBase + '/api/download/pixiv';
    const getQuotaInitURL = () => serverBase + '/api/quota/init';
    const getDownloadedCheckBase = () => serverBase + '/api/downloaded';

    let userUUID = GM_getValue(KEY_USER_UUID, null);
    let quotaInfo = { enabled: false, artworksUsed: 0, maxArtworks: 50, resetSeconds: 0 };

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
            'common.archive.download-link': 'Download Archive',
            'common.archive.expired': 'Download link expired',
            'common.archive.preparing': 'Preparing downloaded files, please wait...',
            'common.archive.ready': 'Archive is ready:',
            'common.archive.empty': 'No files available for packaging',
            'common.archive.validity': 'Valid for: {time}',
            'common.quota.exceeded': 'Download limit reached',
            'common.quota.summary': 'Quota: {used}/{max}',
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
            'single.archive.download-limit': 'Download limit reached',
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
            'common.archive.download-link': '下载压缩包',
            'common.archive.expired': '下载链接已过期',
            'common.archive.preparing': '正在打包已下载文件，请稍候...',
            'common.archive.ready': '压缩包已就绪：',
            'common.archive.empty': '暂无可打包文件',
            'common.archive.validity': '有效期：{time}',
            'common.quota.exceeded': '已达到下载限额',
            'common.quota.summary': '配额：{used}/{max}',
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
            'single.archive.download-limit': '已达到下载限额',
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
            'common.archive.download-link': '下載壓縮檔',
            'common.archive.expired': '下載連結已過期',
            'common.archive.preparing': '正在封裝已下載檔案，請稍候…',
            'common.archive.ready': '壓縮檔已就緒：',
            'common.archive.empty': '目前沒有可封裝檔案',
            'common.archive.validity': '有效期限：{time}',
            'common.quota.exceeded': '已達到下載限額',
            'common.quota.summary': '配額：{used}/{max}',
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
            'single.archive.download-limit': '已達到下載限額',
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
            'common.archive.download-link': 'アーカイブをダウンロード',
            'common.archive.expired': 'ダウンロードリンクの有効期限が切れています',
            'common.archive.preparing': 'ダウンロード済みファイルを準備中です。しばらくお待ちください…',
            'common.archive.ready': 'アーカイブの準備ができました：',
            'common.archive.empty': 'パッケージ化できるファイルがありません',
            'common.archive.validity': '有効期限：{time}',
            'common.quota.exceeded': 'ダウンロード上限に達しました',
            'common.quota.summary': 'クォータ：{used}/{max}',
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
            'single.archive.download-limit': 'ダウンロード上限に達しました',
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
            'common.archive.download-link': '압축 패키지 다운로드',
            'common.archive.expired': '다운로드 링크가 만료되었습니다',
            'common.archive.preparing': '다운로드한 파일을 준비하는 중입니다. 잠시 기다리세요...',
            'common.archive.ready': '압축 패키지가 준비되었습니다:',
            'common.archive.empty': '패키징할 파일이 없습니다',
            'common.archive.validity': '유효 기간: {time}',
            'common.quota.exceeded': '다운로드 한도에 도달했습니다',
            'common.quota.summary': '할당량: {used}/{max}',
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
            'single.archive.download-limit': '다운로드 한도에 도달했습니다',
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
        const scope = () => serverBase + '\n' + (userUUID || '');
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
                if (userUUID) headers['X-User-UUID'] = userUUID;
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
            if (!stopped && watch.base === serverBase && watch.uuid === userUUID && watch.current()) { item.translatePhase = phase; watch.update(); }
        }
        async function poll(item, watch) {
            if (!watch.current() || watch.base !== serverBase || watch.uuid !== userUUID || stopped) { pending.delete(item); return; }
            if (Date.now() - watch.started > 30 * 60 * 1000) { finish(item, watch, 'STOPPED'); return; }
            try {
                const path = watch.waitDownload ? '/api/novel/status/' : '/api/novel/translate-status/';
                const result = await UserscriptDownloadOptions.request(path + encodeURIComponent(watch.id), watch.base);
                if (!watch.current() || watch.base !== serverBase || watch.uuid !== userUUID || stopped || pending.get(item) !== watch) return;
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
            const entry = {id, current, update, waitDownload, base: serverBase, uuid: userUUID, started: Date.now(), missing: 0};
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
                if (userUUID) headers['X-User-UUID'] = userUUID;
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
                            reject(new Error(t('common.dialog.unauthorized')));
                        } else if (!data || typeof data !== 'object' || Array.isArray(data)) {
                            reject(new Error(UserscriptDownloadOptions.text('unavailable')));
                        } else if (res.status === 429 && data.quotaExceeded) {
                            const err = new Error('quota_exceeded');
                            err.quotaData = data;
                            reject(err);
                        } else if (res.status === 200) {
                            resolve(data);
                        } else {
                            reject(new Error(data.message || UserscriptDownloadOptions.text('unavailable')));
                        }
                    },
                    onerror: reject
                });
            });
            if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));
            if (quotaInfo.enabled) {
                quotaInfo.artworksUsed = Math.min(quotaInfo.maxArtworks, quotaInfo.artworksUsed + 1);
            }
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
            if (error.message === 'quota_exceeded' && error.quotaData) {
                console.warn(t('log.download-limit-reached', '已达到下载限额'));
                showQuotaExceededUI(error.quotaData);
            } else {
                console.error(t('log.novel-download-failed', '小说下载失败'), error);
                alert(t('single.alert.download-failed', null, {message: error.message}));
            }
        }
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

    // 初始化配额
    function initQuota() {
        const headers = {Origin: new URL(getQuotaInitURL()).origin, 'Content-Type': 'application/json'};
        if (userUUID) headers['X-User-UUID'] = userUUID;
        return new Promise((resolve) => {
            GM_xmlhttpRequest({
                method: 'POST',
                url: getQuotaInitURL(),
                headers,
                onload: (res) => {
                    try {
                        const data = JSON.parse(res.responseText);
                        if (data.uuid) {
                            userUUID = data.uuid;
                            GM_setValue(KEY_USER_UUID, userUUID);
                        }
                        resolve(data);
                    } catch { resolve({}); }
                },
                onerror: () => resolve({}),
                ontimeout: () => resolve({})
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
            if (userUUID) headers['X-User-UUID'] = userUUID;

            GM_xmlhttpRequest({
                method: 'POST',
                url: requestedUrl,
                headers,
                data: JSON.stringify(requestData),
                onload: function (response) {
                    if (requestedUrl !== getBackendURL()) { reject(new Error(UserscriptDownloadOptions.text('unavailable'))); return; }
                    if (response.status === 401) {
                        handleUnauthorized();
                        reject(new Error(t('common.dialog.unauthorized')));
                        return;
                    }
                    try {
                        const data = JSON.parse(response.responseText);
                        if (!data || typeof data !== 'object' || Array.isArray(data)) {
                            reject(new Error(UserscriptDownloadOptions.text('unavailable')));
                            return;
                        }
                        if (response.status === 429 && data.quotaExceeded) {
                            const err = new Error('quota_exceeded');
                            err.quotaData = data;
                            reject(err);
                        } else if (response.status === 200 && data.success) {
                            resolve(data);
                        } else {
                            reject(new Error(data.message || UserscriptDownloadOptions.text('unavailable')));
                        }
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

            // 刷新配额显示
            if (quotaInfo.enabled) {
                quotaInfo.artworksUsed = Math.min(quotaInfo.maxArtworks, quotaInfo.artworksUsed + 1);
            }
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
            if (error.message === 'quota_exceeded' && error.quotaData) {
                console.warn(t('log.download-limit-reached', '已达到下载限额'));
                showQuotaExceededUI(error.quotaData);
            } else {
                console.error(t('log.download-failed', '下载失败'), error);
                alert(t('single.alert.download-failed', null, { message: error.message }));
            }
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

        // 配额栏
        const quotaBarDiv = document.createElement('div');
        quotaBarDiv.id = 'pixiv-single-quota-bar';
        quotaBarDiv.style.cssText = 'display:none;margin-bottom:6px;padding:5px 6px;background:var(--pixiv-panel-surface, #f8f9fa);border-radius:4px;font-size:11px;color:var(--pixiv-panel-text, #555);';

        // 压缩包下载卡片
        const archiveCardDiv = document.createElement('div');
        archiveCardDiv.id = 'pixiv-single-archive-card';
        archiveCardDiv.style.cssText = 'display:none;margin-bottom:8px;padding:8px;background:var(--pixiv-panel-warning-bg, #fff8e1);border:2px solid #ffc107;border-radius:4px;font-size:11px;';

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
        container.appendChild(quotaBarDiv);
        container.appendChild(archiveCardDiv);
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

        // 渲染配额栏
        if (quotaInfo.enabled) renderSingleQuotaBar();

        // 恢复已有压缩包卡片（如果有）
        const s = singleArchiveMonitor.snapshot();
        if (s) {
            renderSingleArchiveCard(s.token, s.expireSec, s.ready);
        }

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

    // 渲染配额栏
    function renderSingleQuotaBar() {
        const bar = document.getElementById('pixiv-single-quota-bar');
        if (!bar || !quotaInfo.enabled) return;
        const pct = Math.min(100, Math.round(quotaInfo.artworksUsed / quotaInfo.maxArtworks * 100));
        const color = pct >= 90 ? '#dc3545' : pct >= 70 ? '#ffc107' : '#28a745';
        bar.style.display = 'block';
        bar.innerHTML = `<div style="display:flex;align-items:center;gap:5px;">
          <span style="white-space:nowrap;">${t('common.quota.summary', '配额：{used}/{max}', { used: quotaInfo.artworksUsed, max: quotaInfo.maxArtworks })}</span>
          <div style="flex:1;height:4px;background:var(--pixiv-panel-line, #e0e0e0);border-radius:2px;overflow:hidden;">
            <div style="height:100%;width:${pct}%;background:${color};border-radius:2px;"></div>
          </div>
          <span style="color:var(--pixiv-panel-muted, #888);">${pct}%</span>
        </div>`;
    }

    // >>> SHARED:archive-monitor.js
    class UserscriptArchiveMonitor {
        constructor() {
            this.current = null;
            this.timer = null;
            this.request = null;
            this.hidden = false;
            window.addEventListener('pagehide', () => {
                this.hidden = true;
                this.stop();
            });
            window.addEventListener('pageshow', () => {
                this.hidden = false;
                this.resume();
            });
        }

        stop() {
            clearTimeout(this.timer);
            this.timer = null;
            const request = this.request;
            this.request = null;
            try { request?.handle?.abort(); } catch { /* 旧回调已失效。 */ }
        }

        watch(token, expireSeconds, ready, update, countdown) {
            this.stop();
            if (!this.current || this.current.token !== token || this.current.base !== serverBase) {
                this.current = {token, base: serverBase, status: 'pending', seconds: expireSeconds};
            }
            if (ready && this.current.status === 'pending') this.markReady(this.current, expireSeconds);
            Object.assign(this.current, {update, countdown});
            this.resume();
        }

        markReady(state, expireSeconds) {
            const seconds = Number.parseInt(expireSeconds, 10);
            state.status = 'ready';
            state.deadline = Date.now() + (Number.isFinite(seconds) ? Math.max(0, seconds) : 0) * 1000;
        }

        snapshot() {
            const state = this.current;
            return state && state.base === serverBase ? {
                token: state.token, expireSec: state.seconds, ready: state.status === 'ready'
            } : null;
        }

        resume() {
            const state = this.current;
            if (!state || this.hidden || state.base !== serverBase) return;
            this.stop();
            if (state.status === 'ready' && Date.now() >= state.deadline) state.status = 'expired';
            state.update(state.status, state.token, state.base);
            if (state.status === 'ready') this.countdown(state);
            else if (state.status === 'pending') this.timer = setTimeout(() => this.poll(state), 2000);
        }

        countdown(state) {
            const remaining = Math.max(0, Math.ceil((state.deadline - Date.now()) / 1000));
            state.countdown(remaining);
            this.timer = setTimeout(() => {
                if (this.current !== state || this.hidden || state.base !== serverBase) return;
                if (Date.now() >= state.deadline) {
                    state.status = 'expired';
                    state.update('expired', state.token, state.base);
                    this.timer = null;
                } else this.countdown(state);
            }, 1000);
        }

        poll(state) {
            if (this.current !== state || this.hidden || state.base !== serverBase) return;
            this.timer = null;
            const request = {};
            this.request = request;
            const finish = data => {
                if (this.request !== request) return;
                this.request = null;
                if (this.current !== state || this.hidden || state.base !== serverBase) return;
                if (['ready', 'expired', 'empty'].includes(data?.status)) {
                    if (data.status === 'ready') this.markReady(state, data.expireSeconds ?? state.seconds);
                    else state.status = data.status;
                    this.resume();
                } else this.timer = setTimeout(() => this.poll(state), 2000);
            };
            try {
                request.handle = GM_xmlhttpRequest({
                    method: 'GET', url: state.base + '/api/archive/status/' + encodeURIComponent(state.token),
                    timeout: 10000,
                    onload: response => {
                        let data;
                        try { if (response.status === 200) data = JSON.parse(response.responseText); } catch {}
                        finish(data);
                    },
                    onerror: () => finish(), ontimeout: () => finish(), onabort: () => finish()
                });
            } catch { finish(); }
        }
    }
    // <<< SHARED:archive-monitor.js
    const singleArchiveMonitor = new UserscriptArchiveMonitor();

    function renderSingleArchiveCard(token, expireSec, ready) {
        const card = document.getElementById('pixiv-single-archive-card');
        if (card) {
            card.style.display = 'block';
            card.innerHTML = `<div style="font-weight:bold;color:var(--pixiv-panel-warning, #856404);margin-bottom:4px;">${t('single.archive.download-limit', '已达到下载限额')}</div>
          <div id="pixiv-single-ac-status" style="color:var(--pixiv-panel-muted, #666);">${ready ? t('common.archive.ready', '压缩包已就绪：') : t('common.archive.preparing', '正在打包已下载文件，请稍候...')}</div>
          <div id="pixiv-single-ac-dl" style="display:${ready ? 'block' : 'none'};margin-top:4px;"></div>
          <div id="pixiv-single-ac-expired" style="display:none;color:var(--pixiv-panel-danger, #dc3545);font-weight:bold;">${t('common.archive.expired', '下载链接已过期')}</div>`;
        }
        singleArchiveMonitor.watch(token, expireSec, ready, (status, currentToken, base) => {
            const statusEl = document.getElementById('pixiv-single-ac-status');
            const expired = document.getElementById('pixiv-single-ac-expired');
            const download = document.getElementById('pixiv-single-ac-dl');
            if (status === 'ready') activateSingleArchiveDl(currentToken, base);
            else if (status === 'expired') {
                if (expired) expired.style.display = 'block';
                if (download) download.style.display = 'none';
                if (statusEl) statusEl.textContent = '';
            } else if (status === 'empty' && statusEl) {
                statusEl.textContent = t('common.archive.empty', '暂无可打包文件');
            }
        }, remaining => {
            const hours = Math.floor(remaining / 3600);
            const minutes = String(Math.floor(remaining % 3600 / 60)).padStart(2, '0');
            const seconds = String(remaining % 60).padStart(2, '0');
            const time = hours > 0 ? `${hours}h ${minutes}m ${seconds}s` : `${minutes}:${seconds}`;
            const countdown = document.getElementById('pixiv-single-ac-countdown');
            if (countdown) countdown.textContent = t('common.archive.validity', '有效期：{time}', {time});
        });
    }

    function activateSingleArchiveDl(token, base) {
        const statusEl = document.getElementById('pixiv-single-ac-status');
        const dlEl = document.getElementById('pixiv-single-ac-dl');
        if (statusEl) statusEl.textContent = t('common.archive.ready', '压缩包已就绪：');
        if (dlEl) {
            dlEl.style.display = 'block';
            const filename = 'pixiv_download_' + token.substring(0, 8) + '.zip';
            dlEl.innerHTML = `<a href="${base}/api/archive/download/${token}" download="${filename}"
              style="display:inline-block;padding:4px 10px;background:#28a745;color:white;
                     border-radius:4px;text-decoration:none;font-size:11px;font-weight:bold;">
              ${t('common.archive.download-link', '下载压缩包')}
            </a>
            <span id="pixiv-single-ac-countdown" style="font-size:10px;color:var(--pixiv-panel-muted, #888);margin-left:6px;"></span>`;
        }
    }

    function showQuotaExceededUI(data) {
        renderSingleArchiveCard(data.archiveToken, data.archiveExpireSeconds ?? 3600, false);
        if (!document.getElementById('pixiv-single-archive-card')) createDownloadUI();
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

        // 初始化配额信息
        initQuota().then(data => {
            if (data && data.enabled) {
                quotaInfo = {
                    enabled: true,
                    artworksUsed: data.artworksUsed || 0,
                    maxArtworks: data.maxArtworks || 50,
                    resetSeconds: data.resetSeconds || 0
                };
                // 恢复已有压缩包
                if (data.archive && data.archive.token) {
                    renderSingleArchiveCard(data.archive.token, data.archive.expireSeconds ?? 3600,
                        data.archive.status === 'ready');
                }
                renderSingleQuotaBar();
            }
        });

        // 启动初始化
        initDownloadUI();
    })();
})();
