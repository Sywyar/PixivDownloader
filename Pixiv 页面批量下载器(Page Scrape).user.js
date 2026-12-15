// ==UserScript==
// @name         Pixiv 页面批量下载器
// @namespace    http://tampermonkey.net/
// @version      1.3.0
// @updateURL    https://raw.githubusercontent.com/Sywyar/PixivDownloader/master/Pixiv%20%E9%A1%B5%E9%9D%A2%E6%89%B9%E9%87%8F%E4%B8%8B%E8%BD%BD%E5%99%A8(Page%20Scrape).user.js
// @downloadURL  https://raw.githubusercontent.com/Sywyar/PixivDownloader/master/Pixiv%20%E9%A1%B5%E9%9D%A2%E6%89%B9%E9%87%8F%E4%B8%8B%E8%BD%BD%E5%99%A8(Page%20Scrape).user.js
// @description  抓取当前 Pixiv 页面（搜索页、关注动态、排行榜、主页等）上的所有作品
// @author       Sywyar
// @match        https://www.pixiv.net/*
// @grant        GM_xmlhttpRequest
// @grant        GM_setValue
// @grant        GM_getValue
// @grant        GM_deleteValue
// @grant        GM_registerMenuCommand
// @connect      i.pximg.net
// @connect      www.pixiv.net
// @connect      localhost
// @connect      127.0.0.1
// @connect      ::1
// @connect      YOUR_SERVER_HOST
// @run-at       document-end
// @pixiv-presence-page /pixiv-batch.html
// @pixiv-presence-page /pixiv-batch-alt.html
// ==/UserScript==

(function () {
    'use strict';
    // @pixiv-presence-bootstrap

    /* ========== 页面类型判断 ========== */
    const isUserPage = (href) => /\/users\/\d+/.test(href);
    const isSingleArtworkPage = (href) => /\/artworks\/\d+/.test(href);
    const isHomePage = (href) => /^https:\/\/www\.pixiv\.net\/(en\/)?$/.test(href);
    // Page 脚本在非主页、非用户页、非单作品页时默认展开，其他页面收起为 FAB（从不隐藏）
    const shouldDefaultExpand = () => !isUserPage(location.href) && !isSingleArtworkPage(location.href) && !isHomePage(location.href);

    /* ========== 配置 ========== */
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

    const CONFIG = {
        STORAGE_KEY: 'pixiv_page_batch_v1',
        DEFAULT_INTERVAL: 2,
        DEFAULT_CONCURRENT: 1,
        KEY_SKIP_HISTORY: 'pixiv_global_skip_history',
        KEY_VERIFY_HISTORY_FILES: 'pixiv_global_verify_history_files',
        KEY_REDOWNLOAD_DELETED: 'pixiv_global_redownload_deleted',
        KEY_R18_ONLY: 'pixiv_global_r18_only',
        KEY_INTERVAL_UNIT: 'pixiv_global_interval_unit',
        KEY_IMAGE_DELAY_UNIT: 'pixiv_global_image_delay_unit',
        KEY_BOOKMARK: 'pixiv_global_bookmark',
        KEY_NOVEL_FORMAT: 'pixiv_global_novel_format',
        KEY_NOVEL_MERGE: 'pixiv_global_novel_merge',
        KEY_NOVEL_MERGE_FORMAT: 'pixiv_global_novel_merge_format',
        KEY_PAGE_KIND: 'pixiv_page_batch_kind',
        KEY_QUEUE_FRAME: 'pixiv_page_batch_queue_frame',
        KEY_QUEUE_FRAME_WIDTH: 'pixiv_page_batch_queue_frame_width',
        KEY_QUEUE_FRAME_COLOR: 'pixiv_page_batch_queue_frame_color',
        KEY_QUEUE_FRAME_STYLE: 'pixiv_page_batch_queue_frame_style'
    };

    const VERIFY_HISTORY_FILES_TOOLTIP = '检查已登记的插画、漫画和动图是否完整，缺页或空文件会重新下载，检测出错则报错。历史记录会保留，已删除作品按重下设置处理。';

    /* ========== PromptGuard：跨脚本一次性弹窗协调 ========== */
    // localStorage + BroadcastChannel 在同源页面下被所有用户脚本共享，借此让多个脚本
    // （或 All-in-One bundle 的多个模块）相同的弹窗只触发一次。
    const PromptGuard = (() => {
        const LS_KEY = '__pixiv_prompt_state_v1__';
        const CHAN_NAME = '__pixiv_prompt_channel_v1__';
        const ownerId = Math.random().toString(36).slice(2) + Date.now().toString(36);
        const claimed = new Set();
        let bc = null;
        try {
            if (typeof BroadcastChannel !== 'undefined') bc = new BroadcastChannel(CHAN_NAME);
        } catch (e) {
        }
        if (bc) bc.addEventListener('message', ev => {
            if (ev && ev.data && ev.data.type === 'claim' && ev.data.id) claimed.add(ev.data.id);
        });
        const readState = () => {
            try {
                return JSON.parse(localStorage.getItem(LS_KEY) || '{}') || {};
            } catch (e) {
                return {};
            }
        };
        const writeState = s => {
            try {
                localStorage.setItem(LS_KEY, JSON.stringify(s));
            } catch (e) {
            }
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
            if (isFresh(state[id], opts)) {
                claimed.add(id);
                return false;
            }
            claimed.add(id);
            state[id] = {t: Date.now(), owner: ownerId};
            writeState(state);
            if (bc) {
                try {
                    bc.postMessage({type: 'claim', id});
                } catch (e) {
                }
            }
            // 30ms jitter：让同帧启动的对端有机会覆盖 owner，最终只有一个 ownerId 留存并执行 fn
            setTimeout(() => {
                const cur = readState()[id];
                if (!cur || cur.owner !== ownerId) return;
                try {
                    fn();
                } catch (e) {
                    console.error('[PromptGuard]', e);
                }
            }, 30);
            return true;
        }

        return {once};
    })();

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

        let DICT = {'en-US': {}, 'zh-CN': {}, 'zh-Hant': {}, 'ja-JP': {}, 'ko-KR': {}};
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
            } catch (e) {
            }
            try {
                if (typeof GM_getValue === 'function') {
                    const stored = normalize(GM_getValue(GM_KEY, null));
                    if (stored) return stored;
                }
            } catch (e) {
            }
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
            } catch (e) {
            }
            try {
                window.addEventListener('storage', ev => {
                    if (ev.key !== LS_KEY) return;
                    const next = normalize(ev.newValue);
                    if (next && next !== currentLang) {
                        applyLang(next, false);
                    }
                });
            } catch (e) {
            }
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
                    } catch (e) {
                    }
                }, 1000);
            } catch (e) {
            }
        }

        function applyLang(lang, broadcast) {
            const next = normalize(lang) || DEFAULT_LANG;
            currentLang = next;
            if (broadcast) {
                try {
                    localStorage.setItem(LS_KEY, next);
                } catch (e) {
                }
                try {
                    if (typeof GM_setValue === 'function') GM_setValue(GM_KEY, next);
                } catch (e) {
                }
                if (bc) {
                    try {
                        bc.postMessage({type: 'lang-changed', lang: next});
                    } catch (e) {
                    }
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
        } catch (e) {
        }
        return api;
    })();

    PixivUserscriptI18n.register({
        'en-US': {
            "common.bookmark.csrf-missing": "Could not read the Pixiv CSRF token. Check that you are logged in to Pixiv.",
            "common.bookmark.request-failed": "The Pixiv request failed.",
            "common.bookmark.login-required": "Bookmark failed. Log in to Pixiv again.",
            'switcher.label': 'Language',
            'switcher.en-US': 'English',
            'switcher.zh-CN': '简体中文',
            'switcher.zh-Hant': '繁體中文',
            'switcher.ja-JP': '日本語',
            'switcher.ko-KR': '한국어',
            'common.dialog.unauthorized': 'Backend requires login. Opening login page...',
            'common.dialog.connect-notice': 'Pixiv download script first-run hint\n\nIf you use an external server instead of localhost, replace this userscript header line:\n  // @connect      YOUR_SERVER_HOST\nwith your real server IP or domain, for example:\n  // @connect      192.168.1.100\n\nPath: Tampermonkey dashboard -> target script -> Edit -> Save\n\nOr use the web UI directly:\n{serverBase}/login.html\n\n(This hint is shown only once)',
            'common.option.verify-history-files.tooltip': 'Checks all recorded illustration, manga and Ugoira pages. Missing or empty files are downloaded again; check failures are reported as errors. History is kept, and deleted works follow the re-download setting.',
            'common.option.redownload-deleted.tooltip': 'Works deleted from the gallery keep a deletion mark. When unchecked (default) they are treated as already downloaded and skipped with the reason "downloaded before, but deleted"; when checked they are re-downloaded and the mark is cleared on success.',
            'common.status.ready': 'Ready',
            'common.queue.empty': 'Queue is empty',
            'common.current.none': 'None',
            'common.current.label': 'Current download:',
            'common.queue.label': 'Download Queue:',
            'common.button.pause': '⏸️ Pause',
            'common.button.resume': '▶️ Resume',
            'common.action.collapse': 'Collapse',
            'common.action.remove': 'Remove from queue',
            'common.action.open-artwork': 'Open artwork page',
            'common.stats.summary': 'Queue: {pending} | Success: {success} | Failed: {failed} | Active: {active} | Skipped: {skipped} | Paused: {paused} | Cancelled: {cancelled}',
            'common.progress.downloaded': 'Downloaded: {count}/{total}',
            'common.progress.current': 'Downloaded {count} / {total}',
            'common.status.idle': 'Pending',
            'common.status.pending': 'Pending',
            'common.status.downloading': 'Downloading',
            'common.status.completed': 'Completed',
            'common.status.failed': 'Failed',
            'common.status.paused': 'Paused',
            'common.status.skipped': 'Skipped',
            'page.title': '📄 Pixiv Page Batch Downloader',
            'page.fab.title': 'Page Batch Downloader',
            'page.setting.interval': 'Artwork interval:',
            'page.setting.image-delay': 'Image delay:',
            'page.setting.concurrent': 'Max concurrency:',
            'page.setting.skip-history': 'Skip download history',
            'page.setting.r18-only': 'R18 only',
            'page.setting.bookmark': 'Auto-bookmark after download',
            'page.setting.queue-frame': 'Border on queued items',
            'page.frame.settings-title': '🔲 Border settings',
            'page.frame.width': 'Border width (px):',
            'page.frame.color': 'Border color:',
            'page.frame.style': 'Border style:',
            'page.frame.style-solid': 'Solid',
            'page.frame.style-dashed': 'Dashed',
            'page.frame.style-double': 'Double',
            'page.setting.verify-history-files': 'Verify saved directory',
            'page.setting.redownload-deleted': 'Allow re-downloading deleted works',
            'page.setting.server': 'Server URL:',
            'page.button.scrape': '📷 Scrape artworks on this page',
            'page.button.scrape-current': '🎯 Queue current artwork',
            'page.button.scrape-related': '🧩 Queue related artworks',
            'page.button.start': '🚀 Start Batch Download',
            'page.button.retry': '🔁 Retry Failed Artworks',
            'page.button.export': '📤 Export Download List',
            'page.button.export-failed': '📋 Export Undownloaded List',
            'page.button.clear': '🗑️ Clear Queue',
            'page.alert.backend-unavailable': 'Backend is unavailable. If you use a non-localhost server, replace @connect YOUR_SERVER_HOST in the userscript header as described in README.',
            'page.alert.cancel-failed': 'Cancellation failed. The download type information may be unavailable or outdated. Refresh the page and try again.',
            'page.alert.no-failed': 'There are no failed artworks right now.',
            'page.alert.queue-empty-export': 'Queue is empty. Nothing to export.',
            'page.alert.no-undownloaded': 'There are no undownloaded artworks.',
            'page.status.started': 'Batch download started ({concurrent} concurrent, {interval}ms interval)',
            'page.status.finished': 'Batch download finished',
            'page.status.finished-packing': 'Batch download finished. Preparing archive...',
            'page.status.fetching-meta': 'Fetching info: {id}',
            'page.status.downloading': 'Downloading: {title}',
            'page.status.skipped-existing': 'Skipped: {title} (already downloaded)',
            'page.status.failed-missing': 'Failed: {title} (missing files)',
            'page.status.completed': 'Completed: {title}',
            'page.status.failed': 'Failed: {title}',
            'page.status.need-login-stop': 'Login required. Download stopped',
            'page.status.error': 'Error: {title} - {message}',
            'page.status.pause-waiting': 'Pausing... waiting for {count} active task(s)',
            'page.status.paused': 'Paused',
            'page.status.resumed': 'Resumed',
            'page.status.cleared': 'Queue was force-cleared',
            'page.status.no-links': 'No artwork links were found on the current page',
            'page.status.scraped': 'Scraped {total} artworks on this page, {added} added to queue',
            'page.status.not-artwork-page': 'This is not an artwork page',
            'page.status.current-added': 'Added artwork {id} to queue',
            'page.status.current-exists': 'Artwork {id} is already in the queue',
            'page.status.fetching-related': 'Fetching related artworks...',
            'page.status.no-related': 'No related artworks found',
            'page.status.related-added': 'Related artworks: {total} found, {added} added to queue',
            'page.status.related-failed': 'Failed to fetch related artworks: {message}',
            'page.status.exported': 'Exported {count} artworks',
            'page.status.exported-undownloaded': 'Exported {count} undownloaded artworks',
            'page.status.need-login-refresh': 'Login required. Please log in and refresh the page',
            'page.overlay.remove': 'Queued. Click to remove',
            'page.overlay.check-remove': 'Click to check whether this work can be removed',
            'page.overlay.active': 'This packet is active. Cancel the work from the download queue.',
            'page.overlay.multiple': 'Multiple packets contain this work. Choose a packet in the download queue.',
            'page.overlay.add': 'Click to add to queue',
            'page.menu.open': 'Open Pixiv Page Batch Downloader',
            'page.msg.reset-on-refresh': 'Reset after refresh',
            'page.msg.checking-history': 'Checking download history...',
            'page.msg.skip-history-exists': 'Skipped — already in download history',
            'page.msg.skip-deleted': 'Skipped — downloaded before, but deleted',
            'page.msg.fetching-meta': 'Fetching artwork info...',
            'page.msg.skip-non-r18': 'Skipped — not R18 content',
            'page.msg.submitting': 'Submitting download...',
            'page.msg.skip-downloaded-confirmed': 'Skipped — already downloaded (server-confirmed)',
            'page.msg.downloading-wait': 'Downloading, waiting for completion...',
            'page.msg.failed-detail': 'Failed — {message}',
            'page.msg.backend-reported-failure': 'Backend reported failure',
            'page.msg.failed-timeout': 'Failed — timed out waiting for completion status',
            'page.msg.failed-status-query': 'Failed — status query error',
            'page.msg.failed-need-login': 'Failed - login required',
            'page.err.need-login': 'Login required',
            'page.err.backend-failed': 'Backend request failed',
            'page.err.no-image-url': 'No image URL',
            'page.kind.illust': 'Illust+Manga+Ugoira',
            'page.kind.novel': 'Novels',
            'page.button.scrape-novel': '📕 Scrape novels on this page',
            'page.status.no-novel-links': 'No novel links were found on the current page',
            'page.status.scraped-novel': 'Scraped {total} novels on this page, {added} added to queue',
            'page.novel.settings-title': '📕 Novel Settings',
            'page.novel.format-label': 'Novel format:',
            'page.novel.format-txt': 'Plain text (TXT)',
            'page.novel.format-html': 'Web page (HTML)',
            'page.novel.format-epub': 'eBook (EPUB)',
            'page.novel.merge-label': 'Consolidate series',
            'page.novel.merge-format-epub': 'eBook (EPUB, recommended)',
            'page.novel.merge-format-txt': 'Plain text (TXT)',
            'page.novel.merge-format-html': 'Web page (HTML)',
            'page.novel.merge-format-hint': 'EPUB recommended: embeds cover & inline images, builds a clickable Novel → Chapter multi-level table of contents, and carries title/author/synopsis so it shows on a reader bookshelf. TXT/HTML are plain-text / single-page fallbacks without images.',
            'page.novel.tag': 'Novel',
            'page.msg.novel-series-merged': 'Series consolidated file generated (series {id})',
            'page.msg.novel-series-merge-failed': 'Failed to generate series consolidated file (series {id}): {message}',
            'page.msg.novel-completed': 'Completed',
            'page.msg.novel-stage': 'Stage: {stage}',
            'page.msg.novel-stage-images': 'Stage: downloading inline images ({done}/{total})',
            'page.novel.stage.pending': 'Queued',
            'page.novel.stage.preparing': 'Preparing',
            'page.novel.stage.downloading-images': 'Downloading inline images',
            'page.novel.stage.writing': 'Generating file',
            'page.novel.stage.downloading-cover': 'Downloading cover',
            'page.novel.stage.saving': 'Saving',
            'page.novel.stage.bookmarking': 'Bookmarking',
            'page.novel.stage.collecting': 'Adding to collection',
            'page.novel.stage.completed': 'Completed',
            'page.novel.stage.cancelled': 'Cancelled'
        },
        'zh-CN': {
            "common.bookmark.csrf-missing": "无法获取 Pixiv CSRF token，请检查是否已登录 Pixiv。",
            "common.bookmark.request-failed": "Pixiv 请求失败。",
            "common.bookmark.login-required": "收藏失败，请重新登录 Pixiv。",
            'switcher.label': '语言',
            'common.dialog.unauthorized': '后端服务需要登录验证，即将为您打开登录页面...',
            'common.dialog.connect-notice': 'Pixiv 下载脚本初始化提示\n\n如果您使用外部服务器（非 localhost），需将脚本头部的：\n  // @connect      YOUR_SERVER_HOST\n替换为实际的服务器 IP 或域名，例如：\n  // @connect      192.168.1.100\n\n修改路径：Tampermonkey 管理面板 -> 对应脚本 -> 编辑 -> 保存\n\n或者直接通过网页端下载作品（无需脚本）：\n{serverBase}/login.html\n\n（此提示只显示一次）',
            'common.option.verify-history-files.tooltip': '检查已登记的插画、漫画和动图是否完整，缺页或空文件会重新下载，检测出错则报错。历史记录会保留，已删除作品按重下设置处理。',
            'common.option.redownload-deleted.tooltip': '通过画廊删除的作品会保留删除标记：不勾选（默认）时视为已下载而跳过，原因为「已经下载过，但被删除」；勾选后重新下载，成功后删除标记自动清除',
            'common.status.ready': '准备就绪',
            'common.queue.empty': '队列为空',
            'common.current.none': '无',
            'common.current.label': '当前下载:',
            'common.queue.label': '下载队列:',
            'common.button.pause': '⏸️ 暂停下载',
            'common.button.resume': '▶️ 继续下载',
            'common.action.collapse': '收起',
            'common.action.remove': '从队列移除',
            'common.action.open-artwork': '打开作品页面',
            'common.stats.summary': '队列: {pending} | 成功: {success} | 失败: {failed} | 进行中: {active} | 跳过: {skipped} | 暂停: {paused} | 取消: {cancelled}',
            'common.progress.downloaded': '已下载: {count}/{total}',
            'common.progress.current': '已下载 {count} / {total}',
            'common.status.idle': '等待中',
            'common.status.pending': '等待中',
            'common.status.downloading': '下载中',
            'common.status.completed': '已完成',
            'common.status.failed': '失败',
            'common.status.paused': '暂停中',
            'common.status.skipped': '已跳过',
            'page.title': '📄 Pixiv 页面批量下载器',
            'page.fab.title': '页面批量下载器',
            'page.setting.interval': '作品间隔:',
            'page.setting.image-delay': '图片间隔:',
            'page.setting.concurrent': '最大并发数:',
            'page.setting.skip-history': '跳过历史下载',
            'page.setting.r18-only': '仅R18作品',
            'page.setting.bookmark': '下载后自动收藏',
            'page.setting.queue-frame': '抓取项加边框',
            'page.frame.settings-title': '🔲 边框设置',
            'page.frame.width': '边框宽度(px):',
            'page.frame.color': '边框颜色:',
            'page.frame.style': '边框样式:',
            'page.frame.style-solid': '实线',
            'page.frame.style-dashed': '虚线',
            'page.frame.style-double': '双线',
            'page.setting.verify-history-files': '实际目录检测',
            'page.setting.redownload-deleted': '允许已删除的作品被重新下载',
            'page.setting.server': '服务器地址:',
            'page.button.scrape': '📷 抓取当前页面作品',
            'page.button.scrape-current': '🎯 抓取当前作品',
            'page.button.scrape-related': '🧩 抓取相关作品',
            'page.button.start': '🚀 开始批量下载',
            'page.button.retry': '🔁 重新下载失败的作品',
            'page.button.export': '📤 导出下载列表',
            'page.button.export-failed': '📋 导出未下载列表',
            'page.button.clear': '🗑️ 清除队列',
            'page.alert.backend-unavailable': '后端服务不可用，如果您使用是非localhost地址，请遵循README说明替换 脚本头部 @connect YOUR_SERVER_HOST 为您的服务器地址',
            'page.alert.cancel-failed': '取消失败：下载类型信息可能不可用或已过期，请刷新页面后重试。',
            'page.alert.no-failed': '当前没有失败的作品！',
            'page.alert.queue-empty-export': '队列为空，无内容可导出',
            'page.alert.no-undownloaded': '没有未下载的作品',
            'page.status.started': '开始下载 (并发:{concurrent}, 间隔:{interval}ms)',
            'page.status.finished': '批量下载结束',
            'page.status.finished-packing': '批量下载结束，正在打包文件...',
            'page.status.fetching-meta': '获取信息：{id}',
            'page.status.downloading': '下载中：{title}',
            'page.status.skipped-existing': '跳过：{title}（已下载）',
            'page.status.failed-missing': '失败：{title} (文件缺失)',
            'page.status.completed': '完成：{title}',
            'page.status.failed': '失败：{title}',
            'page.status.need-login-stop': '需要登录，已停止下载',
            'page.status.error': '错误：{title} - {message}',
            'page.status.pause-waiting': '正在暂停... (等待 {count} 个当前任务完成)',
            'page.status.paused': '已暂停',
            'page.status.resumed': '继续下载',
            'page.status.cleared': '已强制清除队列',
            'page.status.no-links': '当前页面未找到任何作品链接',
            'page.status.scraped': '抓取完成：页面共 {total} 个作品，新增 {added} 个到队列',
            'page.status.not-artwork-page': '当前不在单作品页面',
            'page.status.current-added': '已将当前作品 {id} 加入队列',
            'page.status.current-exists': '作品 {id} 已在队列中',
            'page.status.fetching-related': '正在获取相关作品...',
            'page.status.no-related': '未找到相关作品',
            'page.status.related-added': '相关作品：共 {total} 个，新增 {added} 个到队列',
            'page.status.related-failed': '获取相关作品失败：{message}',
            'page.status.exported': '已导出 {count} 个作品',
            'page.status.exported-undownloaded': '已导出 {count} 个未下载作品',
            'page.status.need-login-refresh': '需要登录，请登录后刷新页面',
            'page.overlay.remove': '已加入队列，点击移出',
            'page.overlay.check-remove': '已加入队列，点击检查能否移出',
            'page.overlay.active': '下载包正在执行。请在下载队列中取消这件作品。',
            'page.overlay.multiple': '这件作品在多个下载包中。请到下载队列选择要操作的包。',
            'page.overlay.add': '点击加入队列',
            'page.menu.open': '打开 Pixiv 页面批量下载器',
            'page.msg.reset-on-refresh': '刷新后重置',
            'page.msg.checking-history': '正在检查历史记录...',
            'page.msg.skip-history-exists': '跳过 — 历史记录中已存在',
            'page.msg.skip-deleted': '跳过 — 已经下载过，但被删除',
            'page.msg.fetching-meta': '正在获取作品信息...',
            'page.msg.skip-non-r18': '跳过 — 非 R18 内容',
            'page.msg.submitting': '正在提交下载...',
            'page.msg.skip-downloaded-confirmed': '跳过 — 已下载（服务器确认）',
            'page.msg.downloading-wait': '下载中，等待完成...',
            'page.msg.failed-detail': '失败 — {message}',
            'page.msg.backend-reported-failure': '后端报告失败',
            'page.msg.failed-timeout': '失败 — 超时未收到完成状态',
            'page.msg.failed-status-query': '失败 — 状态查询异常',
            'page.msg.failed-need-login': '失败 - 需要登录',
            'page.err.need-login': '需要登录',
            'page.err.backend-failed': '后端返回失败',
            'page.err.no-image-url': '无图片URL',
            'page.kind.illust': '插画+漫画+动图',
            'page.kind.novel': '小说',
            'page.button.scrape-novel': '📕 抓取当前页面小说',
            'page.status.no-novel-links': '当前页面未找到小说链接',
            'page.status.scraped-novel': '抓取完成：页面共 {total} 篇小说，新增 {added} 篇到队列',
            'page.novel.settings-title': '📕 小说设置',
            'page.novel.format-label': '小说格式:',
            'page.novel.format-txt': '纯文本（TXT）',
            'page.novel.format-html': '网页（HTML）',
            'page.novel.format-epub': '电子书（EPUB）',
            'page.novel.merge-label': '系列生成合订本',
            'page.novel.merge-format-epub': '电子书（EPUB，推荐）',
            'page.novel.merge-format-txt': '纯文本（TXT）',
            'page.novel.merge-format-html': '网页（HTML）',
            'page.novel.merge-format-hint': '推荐 EPUB：内嵌封面与插图、按「小说 → 章节」生成可跳转的多级目录、带书名/作者/简介等信息可在阅读器书架显示；TXT/HTML 为无插图的纯文本 / 单页备选。',
            'page.novel.tag': '小说',
            'page.msg.novel-series-merged': '小说系列合订本已生成（系列 {id}）',
            'page.msg.novel-series-merge-failed': '小说系列合订本生成失败（系列 {id}）：{message}',
            'page.msg.novel-completed': '完成',
            'page.msg.novel-stage': '阶段：{stage}',
            'page.msg.novel-stage-images': '阶段：下载内嵌图片（{done}/{total}）',
            'page.novel.stage.pending': '排队中',
            'page.novel.stage.preparing': '准备中',
            'page.novel.stage.downloading-images': '下载内嵌图片',
            'page.novel.stage.writing': '生成文件',
            'page.novel.stage.downloading-cover': '下载封面',
            'page.novel.stage.saving': '保存中',
            'page.novel.stage.bookmarking': '收藏中',
            'page.novel.stage.collecting': '加入收藏夹',
            'page.novel.stage.completed': '已完成',
            'page.novel.stage.cancelled': '已取消'
        },
        'zh-Hant': {
            "common.bookmark.csrf-missing": "無法取得 Pixiv CSRF token，請檢查是否已登入 Pixiv。",
            "common.bookmark.request-failed": "Pixiv 請求失敗。",
            "common.bookmark.login-required": "收藏失敗，請重新登入 Pixiv。",
            'switcher.label': '語言',
            'common.dialog.unauthorized': '後端服務需要登入驗證，即將為你開啟登入頁面…',
            'common.dialog.connect-notice': 'Pixiv 下載腳本首次執行提示\n\n如果你使用外部伺服器（非 localhost），需要將腳本標頭中的：\n  // @connect      YOUR_SERVER_HOST\n替換為實際的伺服器 IP 或網域，例如：\n  // @connect      192.168.1.100\n\n修改路徑：Tampermonkey 管理面板 → 對應腳本 → 編輯 → 儲存\n\n或直接透過網頁端下載作品（不需腳本）：\n{serverBase}/login.html\n\n（此提示只顯示一次）',
            'common.option.verify-history-files.tooltip': '檢查已登記的插畫、漫畫和動圖是否完整，缺頁或空檔案會重新下載，檢查出錯則回報錯誤。歷史記錄會保留，已刪除作品依重新下載設定處理。',
            'common.option.redownload-deleted.tooltip': '透過畫廊刪除的作品會保留刪除標記：未勾選（預設）時視為已下載並略過，原因為「已下載過，但已被刪除」；勾選後重新下載，成功後自動清除刪除標記',
            'common.status.ready': '準備就緒',
            'common.queue.empty': '佇列為空',
            'common.current.none': '無',
            'common.current.label': '目前下載：',
            'common.queue.label': '下載佇列：',
            'common.button.pause': '⏸️ 暫停下載',
            'common.button.resume': '▶️ 繼續下載',
            'common.action.collapse': '收起',
            'common.action.remove': '從佇列移除',
            'common.action.open-artwork': '開啟作品頁面',
            'common.stats.summary': '佇列：{pending} | 成功：{success} | 失敗：{failed} | 進行中：{active} | 略過：{skipped} | 暫停：{paused} | 取消：{cancelled}',
            'common.progress.downloaded': '已下載：{count}/{total}',
            'common.progress.current': '已下載 {count} 張／共 {total} 張',
            'common.status.idle': '等待中',
            'common.status.pending': '等待中',
            'common.status.downloading': '下載中',
            'common.status.completed': '已完成',
            'common.status.failed': '失敗',
            'common.status.paused': '暫停中',
            'common.status.skipped': '已略過',
            'page.title': '📄 Pixiv 頁面批次下載器',
            'page.fab.title': '頁面批次下載器',
            'page.setting.interval': '作品間隔：',
            'page.setting.image-delay': '圖片間隔：',
            'page.setting.concurrent': '最大並行數：',
            'page.setting.skip-history': '略過下載歷史',
            'page.setting.r18-only': '僅下載 R18 作品',
            'page.setting.bookmark': '下載後自動收藏',
            'page.setting.queue-frame': '為擷取項目加上邊框',
            'page.frame.settings-title': '🔲 邊框設定',
            'page.frame.width': '邊框寬度（px）：',
            'page.frame.color': '邊框顏色：',
            'page.frame.style': '邊框樣式：',
            'page.frame.style-solid': '實線',
            'page.frame.style-dashed': '虛線',
            'page.frame.style-double': '雙線',
            'page.setting.verify-history-files': '實際目錄檢查',
            'page.setting.redownload-deleted': '允許重新下載已刪除的作品',
            'page.setting.server': '伺服器位址：',
            'page.button.scrape': '📷 擷取目前頁面的作品',
            'page.button.scrape-current': '🎯 擷取目前作品',
            'page.button.scrape-related': '🧩 擷取相關作品',
            'page.button.start': '🚀 開始批次下載',
            'page.button.retry': '🔁 重新下載失敗的作品',
            'page.button.export': '📤 匯出下載清單',
            'page.button.export-failed': '📋 匯出未下載清單',
            'page.button.clear': '🗑️ 清除佇列',
            'page.alert.backend-unavailable': '後端服務無法使用；如果你使用非 localhost 位址，請依 README 說明將腳本標頭中的 @connect YOUR_SERVER_HOST 替換為伺服器位址',
            'page.alert.cancel-failed': '取消失敗：下載類型資訊可能無法使用或已過期，請重新整理頁面後重試。',
            'page.alert.no-failed': '目前沒有失敗的作品！',
            'page.alert.queue-empty-export': '佇列為空，沒有內容可匯出',
            'page.alert.no-undownloaded': '沒有未下載的作品',
            'page.status.started': '開始下載（並行：{concurrent}，間隔：{interval}ms）',
            'page.status.finished': '批次下載結束',
            'page.status.finished-packing': '批次下載結束，正在封裝檔案…',
            'page.status.fetching-meta': '取得資訊：{id}',
            'page.status.downloading': '下載中：{title}',
            'page.status.skipped-existing': '略過：{title}（已下載）',
            'page.status.failed-missing': '失敗：{title}（檔案遺失）',
            'page.status.completed': '完成：{title}',
            'page.status.failed': '失敗：{title}',
            'page.status.need-login-stop': '需要登入，已停止下載',
            'page.status.error': '錯誤：{title} - {message}',
            'page.status.pause-waiting': '正在暫停…（等待 {count} 個目前工作完成）',
            'page.status.paused': '已暫停',
            'page.status.resumed': '繼續下載',
            'page.status.cleared': '已強制清除佇列',
            'page.status.no-links': '目前頁面找不到任何作品連結',
            'page.status.scraped': '擷取完成：頁面共 {total} 個作品，新增 {added} 個至佇列',
            'page.status.not-artwork-page': '目前不在單一作品頁面',
            'page.status.current-added': '已將目前作品 {id} 加入佇列',
            'page.status.current-exists': '作品 {id} 已在佇列中',
            'page.status.fetching-related': '正在取得相關作品…',
            'page.status.no-related': '找不到相關作品',
            'page.status.related-added': '相關作品：共 {total} 個，新增 {added} 個至佇列',
            'page.status.related-failed': '取得相關作品失敗：{message}',
            'page.status.exported': '已匯出 {count} 個作品',
            'page.status.exported-undownloaded': '已匯出 {count} 個未下載作品',
            'page.status.need-login-refresh': '需要登入，請登入後重新整理頁面',
            'page.overlay.remove': '已加入佇列，點選移出',
            'page.overlay.check-remove': '已加入佇列，點選檢查能否移出',
            'page.overlay.active': '下載包正在執行。請在下載佇列中取消這件作品。',
            'page.overlay.multiple': '這件作品在多個下載包中。請到下載佇列選擇要操作的包。',
            'page.overlay.add': '點選加入佇列',
            'page.menu.open': '開啟 Pixiv 頁面批次下載器',
            'page.msg.reset-on-refresh': '重新整理後重設',
            'page.msg.checking-history': '正在檢查歷史記錄…',
            'page.msg.skip-history-exists': '略過 — 歷史記錄中已存在',
            'page.msg.skip-deleted': '略過 — 已下載過，但已被刪除',
            'page.msg.fetching-meta': '正在取得作品資訊…',
            'page.msg.skip-non-r18': '略過 — 非 R18 內容',
            'page.msg.submitting': '正在提交下載…',
            'page.msg.skip-downloaded-confirmed': '略過 — 已下載（伺服器已確認）',
            'page.msg.downloading-wait': '下載中，等待完成…',
            'page.msg.failed-detail': '失敗 — {message}',
            'page.msg.backend-reported-failure': '後端回報失敗',
            'page.msg.failed-timeout': '失敗 — 超過逾時仍未收到完成狀態',
            'page.msg.failed-status-query': '失敗 — 狀態查詢異常',
            'page.msg.failed-need-login': '失敗 — 需要登入',
            'page.err.need-login': '需要登入',
            'page.err.backend-failed': '後端回傳失敗',
            'page.err.no-image-url': '沒有圖片 URL',
            'page.kind.illust': '插畫＋漫畫＋動圖',
            'page.kind.novel': '小說',
            'page.button.scrape-novel': '📕 擷取目前頁面的小說',
            'page.status.no-novel-links': '目前頁面找不到小說連結',
            'page.status.scraped-novel': '擷取完成：頁面共 {total} 篇小說，新增 {added} 篇至佇列',
            'page.novel.settings-title': '📕 小說設定',
            'page.novel.format-label': '小說格式：',
            'page.novel.format-txt': '純文字（TXT）',
            'page.novel.format-html': '網頁（HTML）',
            'page.novel.format-epub': '電子書（EPUB）',
            'page.novel.merge-label': '系列產生合訂本',
            'page.novel.merge-format-epub': '電子書（EPUB，推薦）',
            'page.novel.merge-format-txt': '純文字（TXT）',
            'page.novel.merge-format-html': '網頁（HTML）',
            'page.novel.merge-format-hint': '推薦 EPUB：內嵌封面與插圖，依「小說 → 章節」產生可跳轉的多層目錄，並附有書名／作者／簡介等資訊，可在閱讀器書架中顯示；TXT／HTML 為無插圖的純文字／單頁備選格式。',
            'page.novel.tag': '小說',
            'page.msg.novel-series-merged': '小說系列合訂本已產生（系列 {id}）',
            'page.msg.novel-series-merge-failed': '小說系列合訂本產生失敗（系列 {id}）：{message}',
            'page.msg.novel-completed': '完成',
            'page.msg.novel-stage': '階段：{stage}',
            'page.msg.novel-stage-images': '階段：下載內嵌圖片（{done}/{total}）',
            'page.novel.stage.pending': '排隊中',
            'page.novel.stage.preparing': '準備中',
            'page.novel.stage.downloading-images': '下載內嵌圖片',
            'page.novel.stage.writing': '產生檔案',
            'page.novel.stage.downloading-cover': '下載封面',
            'page.novel.stage.saving': '儲存中',
            'page.novel.stage.bookmarking': '收藏中',
            'page.novel.stage.collecting': '加入收藏夾',
            'page.novel.stage.completed': '已完成',
            'page.novel.stage.cancelled': '已取消'
        },
        'ja-JP': {
            "common.bookmark.csrf-missing": "Pixiv の CSRF トークンを取得できません。Pixiv にログインしているか確認してください。",
            "common.bookmark.request-failed": "Pixiv へのリクエストに失敗しました。",
            "common.bookmark.login-required": "ブックマークに失敗しました。Pixiv に再度ログインしてください。",
            'switcher.label': '言語',
            'switcher.en-US': 'English',
            'switcher.zh-CN': '簡体字中国語',
            'switcher.zh-Hant': '繁体字中国語',
            'switcher.ja-JP': '日本語',
            'common.dialog.unauthorized': 'バックエンドサービスへのログインが必要です。ログインページを開きます…',
            'common.dialog.connect-notice': 'Pixiv ダウンロードスクリプトの初回実行案内\n\nlocalhost 以外の外部サーバーを使う場合は、Userscript ヘッダーの次の行を：\n  // @connect      YOUR_SERVER_HOST\n実際のサーバー IP またはドメインに置き換えてください。例：\n  // @connect      192.168.1.100\n\n変更場所：Tampermonkey 管理画面 → 対象スクリプト → 編集 → 保存\n\nまたは Web 版から直接ダウンロードできます（スクリプト不要）：\n{serverBase}/login.html\n\n（この案内は 1 回だけ表示されます）',
            'common.option.verify-history-files.tooltip': '記録済みのイラスト・漫画・うごイラの全ページを確認します。ファイルの欠落や空ファイルがあれば再ダウンロードし、確認に失敗した場合はエラーを表示します。履歴は保持され、削除済みの作品は再ダウンロード設定に従います。',
            'common.option.redownload-deleted.tooltip': 'ギャラリーから削除した作品には削除マークが残ります。オフ（デフォルト）では「以前ダウンロード済みだが削除済み」としてスキップし、オンにすると再ダウンロードして成功時にマークを消去します。',
            'common.status.ready': '準備完了',
            'common.queue.empty': 'キューは空です',
            'common.current.none': 'なし',
            'common.current.label': '現在のダウンロード：',
            'common.queue.label': 'ダウンロードキュー：',
            'common.button.pause': '⏸️ 一時停止',
            'common.button.resume': '▶️ 再開',
            'common.action.collapse': '折りたたむ',
            'common.action.remove': 'キューから削除',
            'common.action.open-artwork': '作品ページを開く',
            'common.stats.summary': 'キュー：{pending} | 成功：{success} | 失敗：{failed} | 実行中：{active} | スキップ：{skipped} | 一時停止：{paused} | キャンセル：{cancelled}',
            'common.progress.downloaded': 'ダウンロード済み：{count}/{total}',
            'common.progress.current': 'ダウンロード済み {count} / {total}',
            'common.status.idle': '待機中',
            'common.status.pending': '待機中',
            'common.status.downloading': 'ダウンロード中',
            'common.status.completed': '完了',
            'common.status.failed': '失敗',
            'common.status.paused': '一時停止中',
            'common.status.skipped': 'スキップ済み',
            'page.title': '📄 Pixiv ページ一括ダウンローダー',
            'page.fab.title': 'ページ一括ダウンローダー',
            'page.setting.interval': '作品間隔：',
            'page.setting.image-delay': '画像間隔：',
            'page.setting.concurrent': '最大同時実行数：',
            'page.setting.skip-history': 'ダウンロード履歴をスキップ',
            'page.setting.r18-only': 'R18 のみ',
            'page.setting.bookmark': 'ダウンロード後に自動でブックマーク',
            'page.setting.queue-frame': 'キュー内の項目に枠を表示',
            'page.frame.settings-title': '🔲 枠の設定',
            'page.frame.width': '枠の幅（px）：',
            'page.frame.color': '枠の色：',
            'page.frame.style': '枠のスタイル：',
            'page.frame.style-solid': '実線',
            'page.frame.style-dashed': '破線',
            'page.frame.style-double': '二重線',
            'page.setting.verify-history-files': '保存先ディレクトリを確認',
            'page.setting.redownload-deleted': '削除済み作品の再ダウンロードを許可',
            'page.setting.server': 'サーバー URL：',
            'page.button.scrape': '📷 このページの作品を取得',
            'page.button.scrape-current': '🎯 現在の作品をキューに追加',
            'page.button.scrape-related': '🧩 関連作品をキューに追加',
            'page.button.start': '🚀 一括ダウンロードを開始',
            'page.button.retry': '🔁 失敗した作品を再試行',
            'page.button.export': '📤 ダウンロードリストをエクスポート',
            'page.button.export-failed': '📋 未ダウンロードリストをエクスポート',
            'page.button.clear': '🗑️ キューを消去',
            'page.alert.backend-unavailable': 'バックエンドを利用できません。localhost 以外のサーバーを使う場合は、README の説明に従い Userscript ヘッダーの @connect YOUR_SERVER_HOST をサーバーアドレスに置き換えてください。',
            'page.alert.cancel-failed': 'キャンセルに失敗しました。ダウンロード種別の情報が利用できないか、古くなっている可能性があります。ページを更新して再試行してください。',
            'page.alert.no-failed': '現在、失敗した作品はありません。',
            'page.alert.queue-empty-export': 'キューが空のため、エクスポートするものがありません。',
            'page.alert.no-undownloaded': '未ダウンロードの作品はありません。',
            'page.status.started': '一括ダウンロードを開始しました（同時実行 {concurrent}、間隔 {interval} ms）',
            'page.status.finished': '一括ダウンロードが完了しました',
            'page.status.finished-packing': '一括ダウンロードが完了しました。アーカイブを準備中…',
            'page.status.fetching-meta': '情報を取得中：{id}',
            'page.status.downloading': 'ダウンロード中：{title}',
            'page.status.skipped-existing': 'スキップ：{title}（ダウンロード済み）',
            'page.status.failed-missing': '失敗：{title}（ファイルがありません）',
            'page.status.completed': '完了：{title}',
            'page.status.failed': '失敗：{title}',
            'page.status.need-login-stop': 'ログインが必要なため、ダウンロードを停止しました',
            'page.status.error': 'エラー：{title} - {message}',
            'page.status.pause-waiting': '一時停止中… {count} 件の実行中タスクを待っています',
            'page.status.paused': '一時停止しました',
            'page.status.resumed': '再開しました',
            'page.status.cleared': 'キューを強制的に消去しました',
            'page.status.no-links': '現在のページに作品リンクが見つかりません',
            'page.status.scraped': 'このページから {total} 作品を取得し、{added} 作品をキューに追加しました',
            'page.status.not-artwork-page': '作品ページではありません',
            'page.status.current-added': '作品 {id} をキューに追加しました',
            'page.status.current-exists': '作品 {id} はすでにキューにあります',
            'page.status.fetching-related': '関連作品を取得中…',
            'page.status.no-related': '関連作品が見つかりません',
            'page.status.related-added': '関連作品：{total} 件見つかり、{added} 件をキューに追加しました',
            'page.status.related-failed': '関連作品の取得に失敗しました：{message}',
            'page.status.exported': '{count} 作品をエクスポートしました',
            'page.status.exported-undownloaded': '未ダウンロードの {count} 作品をエクスポートしました',
            'page.status.need-login-refresh': 'ログインが必要です。ログインしてページを更新してください',
            'page.overlay.remove': 'キューに追加済み。クリックして削除',
            'page.overlay.check-remove': 'クリックしてキューから削除できるか確認',
            'page.overlay.active': 'パケットは実行中です。ダウンロードキューから作品をキャンセルしてください。',
            'page.overlay.multiple': 'この作品は複数のパケットにあります。ダウンロードキューでパケットを選択してください。',
            'page.overlay.add': 'クリックしてキューに追加',
            'page.menu.open': 'Pixiv ページ一括ダウンローダーを開く',
            'page.msg.reset-on-refresh': '更新後にリセット',
            'page.msg.checking-history': 'ダウンロード履歴を確認中…',
            'page.msg.skip-history-exists': 'スキップ — ダウンロード履歴に存在します',
            'page.msg.skip-deleted': 'スキップ — 以前ダウンロード済みですが削除されています',
            'page.msg.fetching-meta': '作品情報を取得中…',
            'page.msg.skip-non-r18': 'スキップ — R18 コンテンツではありません',
            'page.msg.submitting': 'ダウンロードを送信中…',
            'page.msg.skip-downloaded-confirmed': 'スキップ — ダウンロード済み（サーバー確認済み）',
            'page.msg.downloading-wait': 'ダウンロード中。完了を待っています…',
            'page.msg.failed-detail': '失敗 — {message}',
            'page.msg.backend-reported-failure': 'バックエンドが失敗を報告しました',
            'page.msg.failed-timeout': '失敗 — 完了状態の待機がタイムアウトしました',
            'page.msg.failed-status-query': '失敗 — 状態の取得に失敗しました',
            'page.msg.failed-need-login': '失敗 — ログインが必要です',
            'page.err.need-login': 'ログインが必要です',
            'page.err.backend-failed': 'バックエンドリクエストに失敗しました',
            'page.err.no-image-url': '画像 URL がありません',
            'page.kind.illust': 'イラスト + 漫画 + うごイラ',
            'page.kind.novel': '小説',
            'page.button.scrape-novel': '📕 このページの小説を取得',
            'page.status.no-novel-links': '現在のページに小説リンクが見つかりません',
            'page.status.scraped-novel': 'このページから {total} 件の小説を取得し、{added} 件をキューに追加しました',
            'page.novel.settings-title': '📕 小説設定',
            'page.novel.format-label': '小説形式：',
            'page.novel.format-txt': 'プレーンテキスト（TXT）',
            'page.novel.format-html': 'Web ページ（HTML）',
            'page.novel.format-epub': '電子書籍（EPUB）',
            'page.novel.merge-label': 'シリーズを合本',
            'page.novel.merge-format-epub': '電子書籍（EPUB、推奨）',
            'page.novel.merge-format-txt': 'プレーンテキスト（TXT）',
            'page.novel.merge-format-html': 'Web ページ（HTML）',
            'page.novel.merge-format-hint': 'EPUB を推奨します。カバーと本文内画像を埋め込み、「小説 → 章」のクリック可能な多階層目次を作成し、タイトル・作者・あらすじも保持するため、リーダーの本棚に表示できます。TXT / HTML は画像のないプレーンテキスト・単一ページの代替形式です。',
            'page.novel.tag': '小説',
            'page.msg.novel-series-merged': 'シリーズの合本ファイルを生成しました（シリーズ {id}）',
            'page.msg.novel-series-merge-failed': 'シリーズの合本ファイルの生成に失敗しました（シリーズ {id}）：{message}',
            'page.msg.novel-completed': '完了',
            'page.msg.novel-stage': '段階：{stage}',
            'page.msg.novel-stage-images': '段階：本文内画像をダウンロード中（{done}/{total}）',
            'page.novel.stage.pending': 'キュー待ち',
            'page.novel.stage.preparing': '準備中',
            'page.novel.stage.downloading-images': '本文内画像をダウンロード中',
            'page.novel.stage.writing': 'ファイルを生成中',
            'page.novel.stage.downloading-cover': 'カバーをダウンロード中',
            'page.novel.stage.saving': '保存中',
            'page.novel.stage.bookmarking': 'ブックマーク中',
            'page.novel.stage.collecting': 'コレクションに追加中',
            'page.novel.stage.completed': '完了',
            'page.novel.stage.cancelled': 'キャンセル済み'
        },
        'ko-KR': {
            "common.bookmark.csrf-missing": "Pixiv CSRF 토큰을 가져오지 못했습니다. Pixiv에 로그인되어 있는지 확인하세요.",
            "common.bookmark.request-failed": "Pixiv 요청에 실패했습니다.",
            "common.bookmark.login-required": "즐겨찾기에 추가하지 못했습니다. Pixiv에 다시 로그인하세요.",
            'switcher.label': '언어',
            'switcher.en-US': 'English',
            'switcher.zh-CN': '简体中文',
            'switcher.zh-Hant': '繁體中文',
            'switcher.ja-JP': '日本語',
            'switcher.ko-KR': '한국어',
            'common.dialog.unauthorized': '백엔드 서비스에 로그인해야 합니다. 로그인 페이지를 엽니다...',
            'common.dialog.connect-notice': 'Pixiv 다운로드 스크립트 최초 실행 안내\n\nlocalhost가 아닌 외부 서버를 사용하는 경우 사용자 스크립트 헤더의 다음 줄을 실제 서버 IP 또는 도메인으로 바꾸세요:\n  // @connect      YOUR_SERVER_HOST\n예: \n  // @connect      192.168.1.100\n\n변경 경로: Tampermonkey 대시보드 → 대상 스크립트 → 편집 → 저장\n\n또는 웹 UI에서 직접 사용할 수 있습니다:\n{serverBase}/login.html\n\n(이 안내는 한 번만 표시됩니다)',
            'common.option.verify-history-files.tooltip': '기록된 일러스트·만화·우고이라의 모든 페이지를 확인합니다. 파일이 없거나 비어 있으면 다시 다운로드하며, 확인에 실패하면 오류를 표시합니다. 기록은 유지되며 삭제된 작품은 다시 다운로드 설정에 따라 처리됩니다.',
            'common.option.redownload-deleted.tooltip': '갤러리에서 삭제한 작품은 삭제 표시가 유지됩니다. 선택하지 않으면(기본값) 이미 다운로드된 것으로 처리하여 「이미 다운로드했지만 삭제됨」이라는 이유로 건너뛰고, 선택하면 다시 다운로드한 후 성공 시 표시를 지웁니다.',
            'common.status.ready': '준비 완료',
            'common.queue.empty': '대기열이 비어 있습니다',
            'common.current.none': '없음',
            'common.current.label': '현재 다운로드:',
            'common.queue.label': '다운로드 대기열:',
            'common.button.pause': '⏸️ 일시 중지',
            'common.button.resume': '▶️ 재개',
            'common.action.collapse': '접기',
            'common.action.remove': '대기열에서 제거',
            'common.action.open-artwork': '작품 페이지 열기',
            'common.stats.summary': '대기열: {pending} | 성공: {success} | 실패: {failed} | 진행 중: {active} | 건너뜀: {skipped} | 일시 정지: {paused} | 취소: {cancelled}',
            'common.progress.downloaded': '다운로드됨: {count}/{total}',
            'common.progress.current': '다운로드됨 {count}/{total}',
            'common.status.idle': '대기 중',
            'common.status.pending': '대기 중',
            'common.status.downloading': '다운로드 중',
            'common.status.completed': '완료',
            'common.status.failed': '실패',
            'common.status.paused': '일시 중지됨',
            'common.status.skipped': '건너뜀',
            'page.title': '📄 Pixiv 페이지 일괄 다운로드 도구',
            'page.fab.title': '페이지 일괄 다운로드 도구',
            'page.setting.interval': '작품 간격:',
            'page.setting.image-delay': '이미지 지연:',
            'page.setting.concurrent': '최대 동시 작업 수:',
            'page.setting.skip-history': '다운로드 기록 건너뛰기',
            'page.setting.r18-only': 'R18만',
            'page.setting.bookmark': '다운로드 후 자동으로 즐겨찾기에 추가',
            'page.setting.queue-frame': '대기열 항목에 테두리 표시',
            'page.frame.settings-title': '🔲 테두리 설정',
            'page.frame.width': '테두리 너비(px):',
            'page.frame.color': '테두리 색상:',
            'page.frame.style': '테두리 스타일:',
            'page.frame.style-solid': '실선',
            'page.frame.style-dashed': '점선',
            'page.frame.style-double': '이중선',
            'page.setting.verify-history-files': '저장된 디렉터리 확인',
            'page.setting.redownload-deleted': '삭제된 작품 다시 다운로드 허용',
            'page.setting.server': '서버 URL:',
            'page.button.scrape': '📷 이 페이지의 작품 가져오기',
            'page.button.scrape-current': '🎯 현재 작품을 대기열에 추가',
            'page.button.scrape-related': '🧩 관련 작품을 대기열에 추가',
            'page.button.start': '🚀 일괄 다운로드 시작',
            'page.button.retry': '🔁 실패한 작품 재시도',
            'page.button.export': '📤 다운로드 목록 내보내기',
            'page.button.export-failed': '📋 다운로드하지 않은 목록 내보내기',
            'page.button.clear': '🗑️ 대기열 지우기',
            'page.alert.backend-unavailable': '백엔드를 사용할 수 없습니다. localhost가 아닌 서버를 사용한다면 README 안내에 따라 사용자 스크립트 헤더의 @connect YOUR_SERVER_HOST를 바꾸세요.',
            'page.alert.cancel-failed': '취소에 실패했습니다. 다운로드 유형 정보를 사용할 수 없거나 오래되었을 수 있습니다. 페이지를 새로 고친 후 다시 시도하세요.',
            'page.alert.no-failed': '현재 실패한 작품이 없습니다.',
            'page.alert.queue-empty-export': '대기열이 비어 있어 내보낼 항목이 없습니다.',
            'page.alert.no-undownloaded': '다운로드하지 않은 작품이 없습니다.',
            'page.status.started': '일괄 다운로드 시작({concurrent}개 동시 작업, {interval}ms 간격)',
            'page.status.finished': '일괄 다운로드 완료',
            'page.status.finished-packing': '일괄 다운로드 완료. 압축 패키지 준비 중...',
            'page.status.fetching-meta': '정보 가져오는 중: {id}',
            'page.status.downloading': '다운로드 중: {title}',
            'page.status.skipped-existing': '건너뜀: {title}(이미 다운로드됨)',
            'page.status.failed-missing': '실패: {title}(파일 없음)',
            'page.status.completed': '완료: {title}',
            'page.status.failed': '실패: {title}',
            'page.status.need-login-stop': '로그인이 필요하여 다운로드를 중지했습니다',
            'page.status.error': '오류: {title} - {message}',
            'page.status.pause-waiting': '일시 중지 중... 활성 작업 {count}개 완료 대기',
            'page.status.paused': '일시 중지됨',
            'page.status.resumed': '재개됨',
            'page.status.cleared': '대기열을 강제로 지웠습니다',
            'page.status.no-links': '현재 페이지에서 작품 링크를 찾지 못했습니다',
            'page.status.scraped': '이 페이지에서 작품 {total}개를 가져왔고 {added}개를 대기열에 추가했습니다',
            'page.status.not-artwork-page': '작품 페이지가 아닙니다',
            'page.status.current-added': '작품 {id}를 대기열에 추가했습니다',
            'page.status.current-exists': '작품 {id}가 이미 대기열에 있습니다',
            'page.status.fetching-related': '관련 작품을 가져오는 중...',
            'page.status.no-related': '관련 작품이 없습니다',
            'page.status.related-added': '관련 작품: {total}개 발견, {added}개 대기열에 추가',
            'page.status.related-failed': '관련 작품 가져오기 실패: {message}',
            'page.status.exported': '작품 {count}개를 내보냈습니다',
            'page.status.exported-undownloaded': '다운로드하지 않은 작품 {count}개를 내보냈습니다',
            'page.status.need-login-refresh': '로그인이 필요합니다. 로그인한 후 페이지를 새로 고치세요',
            'page.overlay.remove': '대기열에 추가됨. 클릭하여 제거',
            'page.overlay.check-remove': '클릭하여 대기열에서 제거할 수 있는지 확인',
            'page.overlay.active': '패킷을 실행 중입니다. 다운로드 대기열에서 작품을 취소하세요.',
            'page.overlay.multiple': '이 작품은 여러 패킷에 들어 있습니다. 다운로드 대기열에서 패킷을 선택하세요.',
            'page.overlay.add': '클릭하여 대기열에 추가',
            'page.menu.open': 'Pixiv 페이지 일괄 다운로드 도구 열기',
            'page.msg.reset-on-refresh': '새로 고치면 초기화됩니다',
            'page.msg.checking-history': '다운로드 기록 확인 중...',
            'page.msg.skip-history-exists': '건너뜀 — 다운로드 기록에 이미 있음',
            'page.msg.skip-deleted': '건너뜀 — 이미 다운로드했지만 삭제됨',
            'page.msg.fetching-meta': '작품 정보 가져오는 중...',
            'page.msg.skip-non-r18': '건너뜀 — R18 콘텐츠가 아님',
            'page.msg.submitting': '다운로드 제출 중...',
            'page.msg.skip-downloaded-confirmed': '건너뜀 — 이미 다운로드됨(서버 확인)',
            'page.msg.downloading-wait': '다운로드 중, 완료 대기...',
            'page.msg.failed-detail': '실패 — {message}',
            'page.msg.backend-reported-failure': '백엔드에서 실패를 보고했습니다',
            'page.msg.failed-timeout': '실패 — 완료 상태를 기다리는 동안 시간 초과',
            'page.msg.failed-status-query': '실패 — 상태 조회 오류',
            'page.msg.failed-need-login': '실패 - 로그인 필요',
            'page.err.need-login': '로그인이 필요합니다',
            'page.err.backend-failed': '백엔드 요청 실패',
            'page.err.no-image-url': '이미지 URL 없음',
            'page.kind.illust': '일러스트+만화+움직이는 이미지',
            'page.kind.novel': '소설',
            'page.button.scrape-novel': '📕 이 페이지의 소설 가져오기',
            'page.status.no-novel-links': '현재 페이지에서 소설 링크를 찾지 못했습니다',
            'page.status.scraped-novel': '이 페이지에서 소설 {total}개를 가져왔고 {added}개를 대기열에 추가했습니다',
            'page.novel.settings-title': '📕 소설 설정',
            'page.novel.format-label': '소설 형식:',
            'page.novel.format-txt': '일반 텍스트(TXT)',
            'page.novel.format-html': '웹 페이지(HTML)',
            'page.novel.format-epub': '전자책(EPUB)',
            'page.novel.merge-label': '시리즈 합치기',
            'page.novel.merge-format-epub': '전자책(EPUB, 권장)',
            'page.novel.merge-format-txt': '일반 텍스트(TXT)',
            'page.novel.merge-format-html': '웹 페이지(HTML)',
            'page.novel.merge-format-hint': 'EPUB을 권장합니다. 표지와 포함된 이미지를 넣고 클릭 가능한 소설 → 장 다단계 목차를 만들며 제목/작가/줄거리를 포함하여 리더 책장에 표시합니다. TXT/HTML은 이미지가 없는 일반 텍스트/단일 페이지 대체 형식입니다.',
            'page.novel.tag': '소설',
            'page.msg.novel-series-merged': '시리즈 합본 파일 생성 완료(시리즈 {id})',
            'page.msg.novel-series-merge-failed': '시리즈 합본 파일 생성 실패(시리즈 {id}): {message}',
            'page.msg.novel-completed': '완료',
            'page.msg.novel-stage': '단계: {stage}',
            'page.msg.novel-stage-images': '단계: 포함된 이미지 다운로드({done}/{total})',
            'page.novel.stage.pending': '대기 중',
            'page.novel.stage.preparing': '준비 중',
            'page.novel.stage.downloading-images': '포함된 이미지 다운로드',
            'page.novel.stage.writing': '파일 생성',
            'page.novel.stage.downloading-cover': '표지 다운로드',
            'page.novel.stage.saving': '저장 중',
            'page.novel.stage.bookmarking': '즐겨찾기에 추가 중',
            'page.novel.stage.collecting': '컬렉션에 추가 중',
            'page.novel.stage.completed': '완료',
            'page.novel.stage.cancelled': '취소됨'
        }
    });

    const t = (key, fallback, args) => PixivUserscriptI18n.t(key, fallback, args);

    const USERSCRIPT_DOWNLOAD_OPTIONS_KEY = 'pixiv_page_download_options';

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
    // >>> SHARED:userscript-packets.js
    const packetUuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i;

    // A browser session observes one page of backend work. Closing it only releases reads.
    class UserscriptPacketQueue {
        constructor(ui) {
            this.ui = ui;
            this.queue = [];
            this.finishedTranslations = new Map();
            this._queueController = new AbortController();
            this.packetId = null;
            this.packetBase = serverBase;
            this.packetOffset = 0;
            this.pageOffset = 0;
            this.isRunning = false;
            this.isPaused = true;
            this.stats = {success: 0, failed: 0, pending: 0, active: 0, skipped: 0, paused: 0, cancelled: 0};
            this.timer = null;
            this.revision = 0;
            this.suspended = false;
            window.addEventListener('pagehide', () => { this.suspended = true; this.resetObservation(); });
            window.addEventListener('pageshow', event => { if (event.persisted) { this.suspended = false; this.refresh(); } });
        }
        resetObservation() {
            clearTimeout(this.timer);
            this.timer = null;
            this.revision++;
            this.legacyCache = null;
            this.candidateSnapshot = null;
            this.candidateStamps = null;
            this.candidateCount?.remove();
            this.candidateCount = null;
            this.pacingBase = this.serverImageDelayMs = this.imageWrite = this.pacingWrite = null;
            this.serverSettings = null;
            this.savingPacing = false;
            this.finishedTranslations.clear();
            this.thumbnailMembership = null;
            this._queueController.abort();
            this._queueController = new AbortController();
        }
        targetChanged() {
            this.resetObservation();
            this.packetBase = serverBase;
            this.packetId = null;
            this.selectedEntry = null;
            this.retryNeedsCredentials = false;
            this.renderRetry();
            this.packetOffset = this.pageOffset = 0;
            this.fingerprint = this.currentDigest = this.summary = null;
            this.queue = [];
            this.stats = {success: 0, failed: 0, pending: 0, active: 0, skipped: 0, paused: 0, cancelled: 0};
            this.isPaused = true;
            this.isRunning = false;
            if (this.ui.elements?.startBtn) {
                this.ui.renderQueue([]);
                this.ui.setCurrent(null);
                this.ui.updateStats(this.stats);
                this.ui.updateButtonsState(false, true);
                this.pageControls?.remove();
            }
            return this.refresh();
        }
        async request(base, path, method = 'GET', data, extra = {}, signal = this._queueController.signal) {
            if (base !== serverBase || signal.aborted) throw new DOMException('Target changed', 'AbortError');
            return new Promise((resolve, reject) => {
                const stale = () => signal.aborted || base !== serverBase;
                const target = new URL(base.replace(/\/$/, '') + path);
                const headers = {Accept: 'application/json', 'Accept-Language': PixivUserscriptI18n.getLang(), ...extra};
                if (method !== 'GET') headers.Origin = target.origin;
                if (data !== undefined) headers['Content-Type'] = 'application/json';
                const aborted = () => new DOMException('Target changed', 'AbortError');
                const abort = () => { reject(aborted()); operation?.abort?.(); };
                const failed = () => {
                    signal.removeEventListener('abort', abort);
                    reject(stale() ? aborted() : new Error(UserscriptDownloadOptions.text('unavailable')));
                };
                let operation;
                operation = GM_xmlhttpRequest({method, url: target.href, headers, data: JSON.stringify(data), timeout: 15000,
                    onload: response => {
                        signal.removeEventListener('abort', abort);
                        if (stale()) return reject(new DOMException('Target changed', 'AbortError'));
                        try {
                            if (response.status < 200 || response.status >= 300) {
                                let body;
                                try { body = JSON.parse(response.responseText); }
                                catch (_) { /* The backend may return an empty error response. */ }
                                throw this.responseError(response.status, body);
                            }
                            if (response.status === 204) return resolve(null);
                            const body = JSON.parse(response.responseText);
                            if (!body || typeof body !== 'object' || Array.isArray(body)) throw new Error(UserscriptDownloadOptions.text('unavailable'));
                            resolve(body);
                        } catch (error) { reject(error); }
                    },
                    onerror: failed, ontimeout: failed, onabort: failed
                });
                if (signal.aborted) abort();
                else signal.addEventListener('abort', abort, {once: true});
            });
        }
        responseError(status, body) {
            const code = typeof body?.code === 'string' ? body.code : undefined;
            const reason = typeof body?.reason === 'string' && /^[\w.-]+$/.test(body.reason) ? body.reason : undefined;
            const field = reason !== 'unknown_field' && typeof body?.field === 'string'
                && /^(?:[\w.-]+|(?:\/[\w.~:-]+)*)$/.test(body.field) ? body.field : undefined;
            const summary = [body?.error, body?.message, code].find(value => typeof value === 'string' && value) || 'HTTP ' + status;
            const parts = [summary];
            const detail = {status, code, field, reason};
            if (['query', 'path', 'header', 'part', 'body'].includes(body?.in)) detail.in = body.in;
            if (code === 'batch.capacity-exceeded' && Number.isInteger(body.capacity) && typeof body.autoReclaim === 'boolean') {
                Object.assign(detail, {capacity: body.capacity, autoReclaim: body.autoReclaim});
                parts[0] = t(body.autoReclaim ? 'packet.capacity-auto' : 'packet.capacity-manual', null, {count: body.capacity});
            } else if (code === 'batch.receipt-limit' && Number.isInteger(body.receiptLimit) && packetUuid.test(body.packetId)) {
                Object.assign(detail, {packetId: body.packetId, receiptLimit: body.receiptLimit});
            } else if (code === 'batch.action-changed') {
                parts[0] = t('packet.selection-changed');
            } else if (field === '/imageDelayMs' && ['type', 'out_of_range'].includes(reason)) {
                parts[0] = t('packet.invalid-image-delay');
            } else if (reason !== 'unknown_field' && !(field && summary.includes(field))) parts.push(field, reason);
            return Object.assign(new Error(parts.filter(Boolean).join(' · ')), detail);
        }
        error(failure) {
            if (failure.name === 'AbortError') return;
            if (failure.status === 401 && typeof handleUnauthorized === 'function') handleUnauthorized();
            this.ui.setStatus(failure.message, 'error');
        }
        // manual 只加入候选包，不按自动提交设置启动；submissionId 固定时重复提交返回同一回执。
        async submit(sourceType, kind, source, startImmediately = false, {manual = false, submissionId} = {}) {
            const base = serverBase;
            if (this.packetBase !== base) this.targetChanged();
            const signal = this._queueController.signal;
            const cfg = {...(this.globalSettings || this)};
            const filter = UserscriptDownloadOptions.read(cfg.r18Only);
            const optionsKind = kind === 'novel' || source.works?.some(w => w.kind === 'novel') ? 'novel' : 'illust';
            let options;
            try { options = await UserscriptDownloadOptions.other(optionsKind); }
            catch (error) {
                if (signal.aborted || base !== serverBase) throw new DOMException('Target changed', 'AbortError');
                throw error;
            }
            const [catalog, library] = await Promise.all([
                this.request(base, '/api/schedule/sources', 'GET', undefined, {}, signal),
                this.request(base, '/api/acquisition/credentials', 'GET', undefined, {}, signal)
            ]);
            const descriptor = catalog.sources.find(s => s.sourceType === sourceType);
            if (!descriptor?.activationToken) throw new Error(t('packet.source-unavailable'));
            const tags = value => value.split(/[,，\n]/).map(term => term.trim()).filter(Boolean);
            const filters = {content: filter.content, aiFilter: filter.ai, typeFilter: filter.type,
                tagsExact: tags(filter.tagsExact), tagsFuzzy: tags(filter.tagsFuzzy), pagesMin: filter.pageMin,
                pagesMax: filter.pageMax, bookmarksMin: filter.bookmarkMin, bookmarksMax: filter.bookmarkMax,
                wordsMin: filter.wordsMin, wordsMax: filter.wordsMax};
            const download = {skipHistory: !!cfg.skipHistory, verifyFiles: !!cfg.verifyHistoryFiles,
                redownloadDeleted: !!cfg.redownloadDeleted, bookmark: !!cfg.bookmark, novelFormat: cfg.novelFormat,
                novelMerge: !!cfg.mergeNovelSeries, novelMergeFormat: cfg.mergeNovelSeries ? cfg.mergeNovelFormat : undefined,
                novelMergeDiscoveredSeries: !!cfg.mergeNovelSeries,
                fileNameTemplate: options.fileNameTemplate || undefined, collectionId: options.collectionId || undefined,
                novelAutoTranslate: options.autoTranslate, novelTranslateLanguage: options.autoTranslateLanguage || undefined,
                novelTranslateSegmentSize: options.autoTranslateSegmentSize, novelTranslateMerge: options.autoTranslateMerge,
                novelTranslateMergeFormat: options.autoTranslateMergeFormat};
            const query = new URLSearchParams({whenIdle: !manual && (startImmediately || GM_getValue('packetStartIdle', false)),
                whileDownloading: !manual && (startImmediately || GM_getValue('packetStartBusy', false))});
            query.set('submissionId', submissionId || crypto.randomUUID());
            if (source.works?.length) query.set('expectedItems', source.works.length);
            const receipt = await this.request(base, '/api/download/batches/queue/enqueue?' + query, 'POST', {name: Array.from(source.username || sourceType).slice(0, 100).join(''),
                sourceType, activationToken: descriptor.activationToken, definition: {kind, source, filters, download}},
                library.defaultId ? {'X-Acquisition-Credentials': library.defaultId} : {}, signal);
            if (!packetUuid.test(receipt?.packet?.id) || !Number.isInteger(receipt.added) || receipt.added < 0
                    || (source.works && receipt.added > source.works.length))
                throw new Error(UserscriptDownloadOptions.text('unavailable'));
            const packet = receipt.packet;
            this.packetId = packet.autoSubmitted && packet.submissionGroup || packet.id;
            this.selectedEntry = null;
            if (packet.state === 'CANDIDATE') this.packetOffset = 0;
            this.pageOffset = 0;
            await this.refresh();
            if (signal.aborted || base !== serverBase) throw new DOMException('Target changed', 'AbortError');
            return receipt;
        }
        // 旧版脚本把队列保存在 GM 存储中，由各脚本的 legacyQueueKeys() 给出全部键（User Batch 按画师分键），合并为一次导入或丢弃。
        // 轮询复用已提示的快照，用户操作时再逐键核对原文。
        legacyQueue() {
            const keys = this.legacyQueueKeys?.() || [];
            const id = keys.join('\n');
            if (this.legacyCache?.id === id) return this.legacyCache;
            const snapshots = new Map(), works = [];
            let total = 0;
            for (const key of keys) {
                const raw = GM_getValue(key, null);
                let saved;
                try { saved = JSON.parse(raw); } catch { continue; }
                const queue = Array.isArray(saved?.queue) ? saved.queue : [];
                if (!queue.length) continue;
                snapshots.set(key, raw);
                total += queue.length;
                for (const item of queue) {
                    if (item?.id == null || ['completed', 'skipped'].includes(item.status)) continue;
                    const id = String(item.id), novel = item.kind === 'novel' || /^n\d+$/.test(id);
                    const work = {kind: novel ? 'novel' : 'illust', id: novel ? id.replace(/^n/, '') : id};
                    if (/^\d+$/.test(work.id)) works.push(work);
                }
            }
            this.legacyCache = snapshots.size ? {id, keys: [...snapshots.keys()], snapshots, total, works} : null;
            return this.legacyCache;
        }
        checkLegacy(legacy, remove = false) {
            const unchanged = key => GM_getValue(key, null) === legacy.snapshots.get(key);
            const changed = () => {
                this.legacyCache = null;
                throw new Error(t('packet.legacy-changed'));
            };
            if (this.legacyQueueKeys().join('\n') !== legacy.id || !legacy.keys.every(unchanged)) changed();
            if (remove) for (const key of legacy.keys) {
                if (!unchanged(key)) changed();
                GM_deleteValue(key);
            }
            if (remove) this.legacyCache = null;
        }
        // 用快照和分片序号查找原回执，不保存下载定义或凭据。四个种子的 FNV-1a 只作幂等键。
        legacySubmissionId(text) {
            const hex = [0x811c9dc5, 0x9e3779b9, 0x85ebca6b, 0xc2b2ae35].map(seed => {
                let hash = seed >>> 0;
                for (let i = 0; i < text.length; i++) hash = Math.imul(hash ^ text.charCodeAt(i), 0x01000193) >>> 0;
                return hash.toString(16).padStart(8, '0');
            }).join('');
            return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
        }
        async importLegacy() {
            const legacy = this.legacyCache || this.legacyQueue();
            if (!legacy || this.legacyBusy) return false;
            this.legacyBusy = true;
            const base = this.packetBase, signal = this._queueController.signal;
            try {
                this.checkLegacy(legacy);
                const snapshot = this.legacySubmissionId(JSON.stringify([legacy.keys, legacy.works]));
                let added = 0;
                for (let offset = 0, chunk = 0; offset < legacy.works.length; offset += 1000, chunk++) {
                    const submissionId = this.legacySubmissionId(snapshot + ':' + chunk);
                    const works = legacy.works.slice(offset, offset + 1000);
                    const saved = await this.request(base, '/api/download/batches/queue/receipts/' + submissionId, 'GET', undefined, {}, signal);
                    if (signal.aborted || base !== serverBase) return false;
                    const receipt = saved ?? await this.submit('explicit-list', 'mixed', {acquisitionMode: 'single-import', works},
                        false, {manual: true, submissionId});
                    if (!packetUuid.test(receipt?.packet?.id) || !Number.isInteger(receipt.added) || receipt.added < 0 || receipt.added > works.length)
                        throw new Error(UserscriptDownloadOptions.text('unavailable'));
                    if (receipt.itemCount !== works.length) throw new Error(t('packet.legacy-unconfirmed'));
                    added += receipt.added;
                }
                if (signal.aborted || base !== serverBase) return false;
                this.checkLegacy(legacy, true);
                this.ui.setStatus(t('packet.legacy-imported', null, {count: added}));
                await this.refresh();
                return true;
            } catch (error) { this.error(error); return false; }
            finally { this.legacyBusy = false; }
        }
        async discardLegacy() {
            const legacy = this.legacyCache || this.legacyQueue();
            if (!legacy || this.legacyBusy) return false;
            try {
                this.checkLegacy(legacy);
                if (!confirm(t('packet.legacy-confirm-discard', null, {count: legacy.total}))) return false;
                this.checkLegacy(legacy, true);
            } catch (error) { this.error(error); return false; }
            await this.refresh();
            return true;
        }
        async addItemsToQueue(ids, kind = 'illust') {
            return this.explicit(ids.map(id => ({kind, id: String(id).replace(/^n/, '')})));
        }
        async explicit(works) {
            if (!works.length) return 0;
            try {
                return (await this.submit('explicit-list', 'mixed', {acquisitionMode: 'single-import', works})).added;
            } catch (error) { this.error(error); return 0; }
        }
        pageItems(page) {
            if (page.candidateWorks?.length) return page.candidateWorks.map(key => ({key, status: 'pending', presentation: {}}));
            if (page.workOrder?.length) {
                const identity = ({workType, id}) => JSON.stringify([workType, id]);
                const rows = new Map([...page.items, ...page.undiscoveredWorks].map(row => [identity(row.key), row]));
                return page.workOrder.map(key => rows.get(identity(key)));
            }
            return page.undiscoveredWorks?.length ? [...page.items, ...page.undiscoveredWorks] : page.items;
        }
        project(item, packet) {
            const {workType: kind, id} = item.key;
            const status = item.status === 'downloaded' ? 'completed' : item.status.startsWith('skipped') ? 'skipped'
                : item.status === 'held' ? 'paused'
                    : ['running', 'pausing', 'cancelling'].includes(item.status) ? 'downloading' : item.status;
            const url = /^\d+$/.test(id) && (kind === 'novel' ? 'https://www.pixiv.net/novel/show.php?id=' + id
                : kind === 'illust' ? 'https://www.pixiv.net/artworks/' + id : null);
            const attrs = item.result?.attributes || {};
            return {id: kind === 'novel' ? 'n' + id : kind === 'illust' ? id : kind + ':' + id, url, novelId: kind === 'novel' ? id : null,
                translationJobId: kind === 'novel' && url && packetUuid.test(attrs.translationJobId) ? attrs.translationJobId : undefined,
                totalImages: kind === 'illust' ? Number(attrs.totalImages) || 0 : 0,
                downloadedCount: kind === 'illust' ? Number(attrs.downloadedCount) || 0 : 0,
                bookmarkResult: url && attrs.bookmarkStatus ? {status: attrs.bookmarkStatus} : undefined,
                collectionResult: url && attrs.collectionStatus ? {status: attrs.collectionStatus} : undefined,
                filterSkipped: item.status === 'skipped-filter',
                removable: !!packet && !['RUNNING', 'PAUSING', 'CANCELLING'].includes(packet.state) && status !== 'downloading',
                kind, key: item.key, packetId: packet?.id, runIdentity: packet?.runIdentity,
                title: item.presentation?.title || id, status, lastMessage: item.message || ''};
        }
        // 合并显示：自动提交组列为一行，组号即首个成员包 ID；只有一个成员时按普通下载包处理。
        groupEntry(row) {
            if (row.packet && (!row.autoGroup || row.packetCount <= 1))
                return row.autoGroup ? {...row.packet, groupId: row.id} : row.packet;
            const codes = Array.isArray(row.codes) ? row.codes : [];
            return {...row, group: true, packet: undefined,
                code: row.needsCredentials ? 'batch.credentials-required'
                    : codes.find(code => code !== 'batch.credentials-required') || null};
        }
        itemsPath(entry) {
            return '/api/download/batches/' + (entry?.group ? 'groups/' : '') + entry.id + '/items';
        }
        async allWorks(mapPage = rows => rows) {
            const id = this.packetId, base = this.packetBase, signal = this._queueController.signal;
            if (!id) return [];
            const entry = this.selectedEntry;
            if (entry?.id !== id || this.renderedPacketId !== id) return null;
            const rows = [];
            let total, revision;
            try {
                for (let offset = 0; ; offset += 200) {
                    const page = await this.request(base, this.itemsPath(entry) + '?offset=' + offset + '&limit=200&exportOrder=true',
                        'GET', undefined, {}, signal);
                    if (id !== this.packetId) return null;
                    const current = this.selectedEntry;
                    total ??= page.total;
                    revision ??= page.exportInfo?.revision;
                    if (current?.id !== id || !!current.group !== !!entry.group || current.memberSnapshot !== entry.memberSnapshot
                            || current.candidateRevision !== entry.candidateRevision || total !== page.total || page.offset !== offset
                            || !Number.isSafeInteger(total) || total < 0
                            || typeof revision !== 'string' || !revision || revision !== page.exportInfo?.revision)
                        throw new Error(t('packet.selection-changed'));
                    const owners = new Map((page.packets || []).map(member => [member.id, member]));
                    const works = this.pageItems(page).map(item => {
                        const owner = entry.group ? owners.get(item.packetId) : entry;
                        if (!owner) throw new Error(t('packet.selection-changed'));
                        return this.project(item, owner);
                    });
                    rows.push(...mapPage(works));
                    if (offset + 200 >= page.total) return rows;
                }
            } catch (error) { this.error(error); return null; }
        }
        async exportText(undownloaded, withTitle) {
            let count = 0;
            const chunks = await this.allWorks(rows => {
                const lines = [];
                for (const item of rows) {
                    if (undownloaded && item.status === 'completed') continue;
                    const link = item.url || item.id;
                    lines.push(withTitle ? link + ' | ' + item.title : link);
                }
                count += lines.length;
                return lines.length ? [lines.join('\n')] : [];
            });
            return chunks && {content: chunks.join('\n'), count};
        }
        // 每件作品按所属下载包的运行身份查询进度（合并显示时组内成员各不相同）。
        async readProgress(rows, base, revision) {
            const active = rows.filter(row => row.status === 'downloading' && row.url
                && typeof row.runIdentity === 'string' && /^[1-9][0-9]{0,18}$/.test(row.runIdentity));
            // Poll the running works shown on this page or in the current-work panel.
            for (const row of active) {
                if (revision !== this.revision) return;
                const route = row.kind === 'novel' ? '/api/novel/status/' : '/api/download/status/';
                try {
                    const status = await this.request(base, route + row.key.id + '?scheduleRunIdentity=' + row.runIdentity);
                    if (revision !== this.revision || !status?.success) continue;
                    row.stepProgress = status.stepProgress;
                    row.overallPercent = status.overallPercent;
                    row.uploadProgress = status.uploadProgress;
                    if (status.title) row.title = status.title;
                    if (row.kind === 'novel') {
                        row.stage = status.stage;
                        row.embeddedDone = status.embeddedDone;
                        row.embeddedTotal = status.embeddedTotal;
                        row.coverDownloadedBytes = status.coverDownloadedBytes;
                        row.coverTotalBytes = status.coverTotalBytes;
                    } else {
                        row.imageProgress = status.imageProgress;
                        row.ugoiraProgress = status.ugoiraProgress;
                        row.totalImages = status.totalImages;
                        row.downloadedCount = status.downloadedCount;
                    }
                } catch (error) {
                    if (revision !== this.revision) return;
                    this.error(error);
                    return;
                }
            }
        }
        async readTranslations(rows, base, revision) {
            const jobs = rows.filter(row => row.translationJobId);
            const visible = new Set(jobs.map(row => row.translationJobId));
            for (const id of this.finishedTranslations.keys()) if (!visible.has(id)) this.finishedTranslations.delete(id);
            for (const row of jobs) {
                if (revision !== this.revision) return;
                const jobId = row.translationJobId;
                if (this.finishedTranslations.has(jobId)) {
                    row.translation = this.finishedTranslations.get(jobId);
                    continue;
                }
                try {
                    const status = await this.request(base, '/api/novel/translate-status/' + row.key.id + '?jobId=' + encodeURIComponent(jobId));
                    if (revision !== this.revision) return;
                    const phase = status?.failed ? 'FAILED' : status?.done && status.phase !== 'SAME_LANGUAGE' ? 'DONE' : status?.phase;
                    const known = ['QUEUED', 'WAITING_SERIES', 'RESOLVING', 'TRANSLATING', 'MERGING', 'DONE', 'SAME_LANGUAGE', 'FAILED'];
                    row.translation = {phase: known.includes(phase) ? phase : 'UNAVAILABLE',
                        seconds: Math.max(0, Number(status?.elapsedSeconds) || 0), pending: Math.max(0, Number(status?.seriesPending) || 0)};
                    if (!status || status.done || status.failed || ['DONE','SAME_LANGUAGE','FAILED'].includes(phase))
                        this.finishedTranslations.set(jobId, row.translation);
                } catch (error) {
                    if (revision !== this.revision) return;
                    row.translation = {phase: 'UNAVAILABLE'};
                    this.error(error);
                    return;
                }
            }
        }
        async packetPage(base, revision) {
            const read = (offset, limit) => this.request(base, '/api/download/batches/groups?limit=' + limit + '&offset=' + offset);
            const id = this.selectedEntry?.id === this.packetId && this.selectedEntry?.groupId || this.packetId;
            const matches = row => row.id === id || row.packet?.id === id;
            let offset = this.packetOffset, queue = await read(offset, 20);
            if (revision !== this.revision) return;
            const last = Math.floor(Math.max(0, queue.total - 1) / 20) * 20;
            const draft = id && queue.candidates?.some(packet => packet.id === id);
            const validOffset = draft ? 0 : Math.min(offset, last);
            if (validOffset !== offset) {
                offset = validOffset;
                queue = await read(offset, 20);
                if (revision !== this.revision) return;
            }
            // 新成员可能加入任意一页的旧组。只在选中项移出当前页时查找，不把成员单独追加到列表。
            if (id && !draft && queue.total > 20 && !queue.rows.some(matches)) {
                for (let start = Math.floor(last / 200) * 200; start >= 0; start -= 200) {
                    const page = await read(start, 200);
                    if (revision !== this.revision) return;
                    const index = page.rows.findIndex(matches);
                    if (index < 0) continue;
                    const first = Math.floor(index / 20) * 20;
                    offset = start + first;
                    queue = {...page, rows: page.rows.slice(first, first + 20)};
                    break;
                }
            }
            this.packetOffset = offset;
            queue.packets = queue.rows.map(row => this.groupEntry(row));
            if (!offset && queue.candidates?.length) queue.packets.unshift(...queue.candidates);
            const packet = queue.packets.find(entry => entry.id === id || entry.groupId === id);
            if (!packet) this.pageOffset = 0;
            return {queue, packet: packet || queue.packets[0]};
        }
        get hasCandidates() { return !!this.candidateStamps?.length; }
        async refresh() {
            if (this.suspended || !this.ui?.elements?.startBtn) return;
            if (this.packetBase !== serverBase) return this.targetChanged();
            const base = this.packetBase, revision = ++this.revision;
            // 读取期间只要有过编辑，即使写入已结束，也不能用旧快照回填输入框。
            const before = this.pacingWrite, editing = this.savingPacing;
            clearTimeout(this.timer);
            try {
                const result = await this.packetPage(base, revision);
                if (revision !== this.revision) return;
                const {queue, packet} = result;
                this.isRunning = !!queue.downloading;
                this.isPaused = queue.paused;
                this.retryNeedsCredentials = queue.attention?.retryNeedsCredentials === true;
                this.renderRetry();
                if (!editing && before === this.pacingWrite) this.applySettings(queue.settings);
                this.loadPacing(base);
                const selected = this.packetId = packet?.id || null;
                this.selectedEntry = packet;
                let rows = [], offPageActive = null, total = 0;
                if (selected) {
                    const page = await this.request(base, this.itemsPath(packet) + '?limit=50&offset=' + this.pageOffset);
                    if (revision !== this.revision) return;
                    total = page.total;
                    if (this.pageOffset > 0 && this.pageOffset >= total) {
                        this.pageOffset = Math.floor(Math.max(0, total - 1) / 50) * 50;
                        return this.refresh();
                    }
                    const owners = new Map((page.packets || []).map(member => [member.id, member]));
                    const owner = item => packet.group ? owners.get(item.packetId) : packet;
                    rows = this.pageItems(page).map(item => this.project(item, owner(item)));
                    if (page.offPageActiveWork) offPageActive = this.project(page.offPageActiveWork, owner(page.offPageActiveWork));
                }
                await this.readProgress(offPageActive ? [...rows, offPageActive] : rows, base, revision);
                if (revision !== this.revision) return;
                await this.readTranslations(rows, base, revision);
                if (revision !== this.revision) return;
                const fingerprint = JSON.stringify([selected, rows]);
                this.renderedPacketId = selected;
                if (this.fingerprint !== fingerprint) { this.fingerprint = fingerprint; this.queue = rows; this.ui.renderQueue(rows); }
                this.stats = {success: packet?.completed || 0, failed: packet?.failed || 0, skipped: packet?.skipped || 0,
                    pending: packet?.pending || 0, active: packet?.active || 0, paused: packet?.paused || 0,
                    cancelled: packet?.cancelled || 0};
                this.syncThumbnailMembership?.(packet, total, rows);
                const current = offPageActive ?? rows.find(item => item.status === 'downloading') ?? null;
                const currentDigest = JSON.stringify(current);
                if (this.currentDigest !== currentDigest) { this.ui.setCurrent(current); this.currentDigest = currentDigest; }
                // 在任何下载包页都显示这次开始操作覆盖的候选作品总数。
                const start = this.ui.elements.startBtn;
                if (this.candidateCount?.parentNode !== start)
                    this.candidateCount = start.appendChild(document.createElement('span'));
                const count = queue.candidates?.reduce((sum, p) => sum + p.total, 0);
                const suffix = count ? ' (' + count + ')' : '';
                if (this.candidateCount.textContent !== suffix) this.candidateCount.textContent = suffix;
                this.candidateStamps = queue.candidates?.map(p => ({id: p.id, revision: p.candidateRevision}));
                const summary = JSON.stringify([this.stats, this.isPaused, this.isRunning, this.hasCandidates, rows.length]);
                if (this.summary !== summary) {
                    this.ui.updateStats(this.stats);
                    this.ui.updateButtonsState(this.isRunning, this.isPaused);
                    this.summary = summary;
                }
                this.pager(total, packet, queue);
                this.candidateSnapshot = queue.candidateSnapshot;
            } catch (error) {
                if (revision !== this.revision) return;
                if (error.status === 404 && this.packetId) {
                    this.packetId = null;
                    this.pageOffset = 0;
                    return this.refresh();
                }
                this.error(error);
            }
            finally { if (revision === this.revision && !this.suspended) this.timer = setTimeout(() => this.refresh(), 5000); }
        }
        pager(total, packet, queue) {
            const anchor = this.ui.elements.startBtn;
            if (!this.pageControls?.isConnected) {
                const controls = document.createElement('span');
                const link = document.createElement('a');
                link.textContent = t('packet.workbench');
                link.target = '_blank';
                link.rel = 'noopener noreferrer';
                controls.append(link);
                const select = document.createElement('select');
                select.setAttribute('aria-label', t('packet.select'));
                select.addEventListener('change', () => {
                    this.packetId = select.value;
                    this.pageOffset = 0;
                    this.refresh();
                });
                controls.append(select);
                for (const [scope, direction, label] of [['packet',-1,'«'],['packet',1,'»'],['work',-1,'‹'],['work',1,'›']]) {
                    const button = document.createElement('button');
                    button.type = 'button';
                    button.textContent = label;
                    const key = direction < 0 ? 'packet.previous' : 'packet.next';
                    button.setAttribute('aria-label', t(scope === 'packet' ? key + '-packets' : key));
                    button.addEventListener('click', () => {
                        if (scope === 'packet') { this.packetOffset += direction * 20; this.packetId = null; this.pageOffset = 0; }
                        else this.pageOffset += direction * 50;
                        this.refresh();
                    });
                    controls.append(button);
                }
                const outcome = document.createElement('span');
                outcome.setAttribute('role', 'status');
                controls.append(outcome);
                const resumePacket = document.createElement('button');
                resumePacket.type = 'button';
                resumePacket.onclick = async () => {
                    if (resumePacket.hidden || resumePacket.disabled || this.packetId !== this.renderedPacketId) return;
                    const signal = this._queueController.signal;
                    const startQueue = resumePacket.dataset.finalization === 'true';
                    resumePacket.disabled = true;
                    try {
                        if (await this.command('resume') && startQueue && !signal.aborted && this.packetBase === serverBase && this.isPaused) {
                            await this.resume();
                        }
                    } finally {
                        resumePacket.disabled = false;
                    }
                };
                controls.append(resumePacket);
                for (const [pref, key] of [['packetStartIdle','packet.auto-idle'], ['packetStartBusy','packet.auto-busy']]) {
                    const label = document.createElement('label');
                    const box = document.createElement('input');
                    box.type = 'checkbox';
                    box.checked = GM_getValue(pref, false);
                    box.addEventListener('change', () => GM_setValue(pref, box.checked));
                    const caption = document.createElement('span');
                    caption.textContent = t(key);
                    label.append(box, caption);
                    controls.append(label);
                }
                // 只有存在旧版队列时才显示导入与丢弃，打开页面不写入。
                const legacyImport = document.createElement('button');
                legacyImport.type = 'button';
                legacyImport.addEventListener('click', () => this.importLegacy());
                const legacyDiscard = document.createElement('button');
                legacyDiscard.type = 'button';
                legacyDiscard.addEventListener('click', () => this.discardLegacy());
                controls.append(legacyImport, legacyDiscard);
                this.legacyControls = {legacyImport, legacyDiscard};
                anchor.after(controls);
                this.pageControls = controls;
            }
            const legacy = this.legacyQueue();
            const {legacyImport, legacyDiscard} = this.legacyControls;
            legacyImport.hidden = legacyDiscard.hidden = !legacy;
            if (legacy) {
                legacyImport.textContent = t('packet.legacy-import');
                legacyImport.title = t('packet.legacy-found', null, {count: legacy.total});
                legacyDiscard.textContent = t('packet.legacy-discard');
            }
            const [link, select, older, newer, previous, next, outcome, resumePacket] = this.pageControls.children;
            const existing = new Map(Array.from(select.options, option => [option.value, option]));
            queue.packets.forEach((entry, index) => {
                const option = existing.get(entry.id) || document.createElement('option');
                existing.delete(entry.id);
                option.value = entry.id;
                const state = t('packet.state.' + entry.state.toLowerCase(), entry.state);
                const label = [entry.name, state, entry.group ? t('packet.group-count', null, {count: entry.packetCount}) : '']
                    .filter(Boolean).join(' · ');
                if (option.textContent !== label) option.textContent = label;
                if (select.options[index] !== option) select.insertBefore(option, select.options[index] || null);
            });
            existing.forEach(option => option.remove());
            select.value = this.packetId || '';
            older.disabled = this.packetOffset === 0;
            newer.disabled = this.packetOffset + 20 >= queue.total;
            const reason = packet?.code && t('packet.reason.' + packet.code,
                t(packet.code, t('packet.reason.unknown')));
            const detail = [reason, packet?.field, packet?.reason, packet?.programPermission].filter(Boolean).join(' · ');
            if (outcome.textContent !== detail) outcome.textContent = detail;
            const finalization = packet?.state === 'FAILED' && packet.code === 'schedule.work.finalizer-failed'
                && !(packet.failed || packet.pending || packet.paused);
            resumePacket.hidden = !finalization && packet?.canResume !== true;
            resumePacket.dataset.finalization = String(finalization);
            resumePacket.textContent = t(finalization ? 'packet.retry-finalization' : 'packet.resume');
            const label = t('packet.workbench');
            if (link.textContent !== label) link.textContent = label;
            link.href = serverBase + '/pixiv-batch-alt.html';
            previous.disabled = this.pageOffset === 0;
            next.disabled = this.pageOffset + 50 >= total;
        }
        async command(action, item, expectedSnapshot) {
            const base = this.packetBase, signal = this._queueController.signal;
            const packetId = this.packetId, retryAll = action === 'queue/retry';
            if (!action.startsWith('queue/') && !packetId) return false;
            const group = !action.startsWith('queue/') && !item && this.selectedEntry?.id === packetId && this.selectedEntry.group;
            const needsReceipt = group || retryAll;
            try {
                const route = '/api/download/batches/';
                const path = action.startsWith('queue/') ? action : item ? (item.packetId || packetId) + '/items/' + action
                    : (group ? 'groups/' : '') + packetId + '/' + action;
                let body = item?.key;
                if (action === 'queue/submit') {
                    if (!this.hasCandidates || this.candidateStamps.some(p => !packetUuid.test(p.id) || !Number.isSafeInteger(p.revision) || p.revision < 0))
                        throw this.responseError(409, {code: 'batch.action-changed'});
                    body = {candidates: this.candidateStamps, requireAll: true};
                }
                const clearing = action === 'queue/clear-candidates';
                if (clearing && !/^[0-9a-f]{64}$/.test(expectedSnapshot)) throw new Error(t('packet.selection-changed'));
                const query = clearing ? '?expectedCandidateSnapshot=' + expectedSnapshot : '';
                const result = await this.request(base, route + path + query, 'POST', body,
                    clearing || retryAll ? {Prefer: 'return=representation'} : {}, signal);
                if (needsReceipt) {
                    if (!Number.isSafeInteger(result?.applied) || result.applied < 0
                            || !Number.isSafeInteger(result.skipped) || result.skipped < 0)
                        throw new Error(t('packet.action-unconfirmed'));
                    if (!result.applied) {
                        await this.refresh();
                        if (!signal.aborted && this.packetBase === base) this.ui.setStatus(t('packet.none-applied'));
                        return false;
                    }
                }
                if (clearing) {
                    const key = result == null ? 'packet.clear-processed' : result.cleared ? 'packet.cleared' : 'packet.none-to-clear';
                    this.ui.setStatus(t(key, null, {count: result?.cleared}));
                } else if (action === 'delete' && item && result === null && !signal.aborted && this.packetId === packetId) {
                    this.packetId = null;
                    this.pageOffset = 0;
                }
                await this.refresh();
                return true;
            } catch (error) {
                if (signal.aborted || this.packetBase !== base) return false;
                if (needsReceipt && error.name === 'SyntaxError') error = new Error(t('packet.action-unconfirmed'));
                this.error(error);
                if (needsReceipt && !error.status || action === 'queue/submit' && error.code === 'batch.action-changed') await this.refresh();
                return false;
            }
        }
        start() { return this.command(this.candidateStamps?.length === 0 ? 'queue/start' : 'queue/submit'); }
        pause() { return this.command('queue/pause'); }
        resume() { return this.command('queue/start'); }
        renderRetry() {
            const button = this.ui.elements?.retryBtn;
            if (!button) return;
            button.dataset.label ??= button.textContent;
            button.disabled = !!this.retryNeedsCredentials;
            const text = button.disabled ? t('packet.retry-credentials') : button.dataset.label;
            if (button.textContent !== text) button.textContent = text;
        }
        retry() { return this.command('queue/retry'); }
        async stopAndClear() {
            const snapshot = this.candidateSnapshot;
            if (!confirm(t('packet.clear'))) return false;
            this.resetObservation();
            const cleared = await this.command('queue/clear-candidates', null, snapshot);
            if (!cleared) await this.refresh();
            return cleared;
        }
        removeFromQueue(key) {
            if (this.packetId !== this.renderedPacketId) return Promise.resolve(false);
            const item = this.queue.find(row => packetRowKey(row) === key);
            return item?.removable ? this.command('delete', item) : Promise.resolve(false);
        }
        applySettings(settings) {
            if (!settings) return;
            this.serverSettings = settings;
            const {concurrent, interval, intervalUnitBtn} = this.ui.elements;
            const unit = this.globalSettings?.intervalUnit || intervalUnitBtn?.textContent || 's';
            const amount = settings.intervalMs / (unit === 's' ? 1000 : 1);
            if (this.globalSettings) Object.assign(this.globalSettings, {interval: amount, concurrent: settings.concurrency});
            showPacketValue(concurrent, settings.concurrency);
            showPacketValue(interval, amount);
        }
        // 读取的另一项仅用于回填，不将它写回服务器。
        savePacing(concurrency, intervalMs) {
            const base = this.packetBase, signal = this._queueController.signal;
            const read = async () => {
                const queue = await this.request(base, '/api/download/batches?offset=0&limit=1', 'GET', undefined, {}, signal);
                const settings = queue?.settings;
                if (!Number.isInteger(settings?.concurrency) || !Number.isInteger(settings?.intervalMs))
                    throw new Error(UserscriptDownloadOptions.text('unavailable'));
                return settings;
            };
            this.savingPacing = true;
            const write = (this.pacingWrite || Promise.resolve()).then(async () => {
                let sent = false;
                try {
                    const changes = {concurrency, intervalMs};
                    if (concurrency === undefined || intervalMs === undefined) {
                        const latest = await read();
                        if (signal.aborted) return;
                        this.serverSettings = latest;
                        concurrency ??= latest.concurrency;
                        intervalMs ??= latest.intervalMs;
                    }
                    sent = true;
                    await this.request(base, '/api/download/batches/queue/settings', 'PUT', changes, {}, signal);
                    if (!signal.aborted) this.serverSettings = {concurrency, intervalMs};
                } catch (error) {
                    if (signal.aborted) return;
                    this.error(error);
                    if (sent) {
                        try {
                            const latest = await read();
                            if (!signal.aborted) this.serverSettings = latest;
                        } catch (readError) { if (!signal.aborted) this.error(readError); }
                    }
                } finally {
                    if (!signal.aborted && this.pacingWrite === write) {
                        this.savingPacing = false;
                        this.applySettings(this.serverSettings);
                    }
                }
            });
            this.pacingWrite = write;
            return write;
        }
        // 图片间隔由下载插件保存、对整个队列生效：每个服务器只在首次刷新时读取，之后以本页写入的值为准。
        // 读取失败时不重试，避免每次轮询都报同一个错误；切换服务器或重新打开页面后再读。
        loadPacing(base) {
            if (this.pacingBase === base) return;
            this.pacingBase = base;
            return this.saveImageDelay();
        }
        applyImageDelay(imageDelayMs) {
            if (!Number.isInteger(imageDelayMs)) return;
            const {imageDelay, imageDelayUnitBtn} = this.ui.elements;
            const unit = this.globalSettings?.imageDelayUnit || imageDelayUnitBtn?.textContent || 'ms';
            const amount = unit === 's' ? imageDelayMs / 1000 : imageDelayMs;
            if (this.globalSettings) this.globalSettings.imageDelay = amount;
            showPacketValue(imageDelay, amount);
        }
        // 只提交图片间隔：翻页间隔由工作台维护，这里不覆盖。切换单位不改变毫秒值，不重复提交。
        saveImageDelay(imageDelayMs, explicit = false) {
            const base = this.packetBase, signal = this._queueController.signal;
            const read = async () => {
                const pacing = await this.request(base, '/api/batch/pacing', 'GET', undefined, {}, signal);
                if (!signal.aborted) this.serverImageDelayMs = pacing.imageDelayMs;
            };
            const write = (this.imageWrite || Promise.resolve()).then(async () => {
                try {
                    if (imageDelayMs === undefined) await read();
                    else if (explicit || imageDelayMs !== this.serverImageDelayMs) {
                        await this.request(base, '/api/batch/pacing', 'PUT', {imageDelayMs}, {}, signal);
                        if (!signal.aborted) this.serverImageDelayMs = imageDelayMs;
                    }
                } catch (error) {
                    if (signal.aborted) return;
                    this.error(error);
                    // 响应丢失时写入可能已生效，先回读再比较下一次输入。
                    if (imageDelayMs !== undefined && (!error.status || error.status >= 500)) {
                        this.serverImageDelayMs = null;
                        try { await read(); }
                        catch (readError) { if (!signal.aborted) this.error(readError); }
                    }
                }
                if (!signal.aborted && this.imageWrite === write) this.applyImageDelay(this.serverImageDelayMs);
            });
            this.imageWrite = write;
            return write;
        }
    }

    function showPacketValue(input, value) {
        if (!input) return;
        input.defaultValue = value;
        if (!input.dataset?.editing) input.value = value;
    }

    // 逐键输入只留在本页。change 确认后才写入，收到回执时保留更新的输入。
    function bindPacketPacing(ui, intervalKey, imageKey, previous) {
        for (const name of ['interval', 'imageDelay', 'concurrent']) {
            const input = ui.elements[name], old = previous?.[name];
            input.required = true;
            if (name === 'concurrent') input.max = '16';
            if (old) {
                input.defaultValue = old.defaultValue;
                input.value = old.value;
                if (old.dataset.editing) input.dataset.editing = '1';
            } else if (ui.manager?.globalSettings) showPacketValue(input, ui.manager.globalSettings[name]);
            input.addEventListener('input', () => { input.dataset.editing = '1'; });
            input.addEventListener('change', () => {
                if (ui.elements[name] !== input || !ui.manager) return;
                delete input.dataset.editing;
                if (!input.reportValidity()) { input.value = input.defaultValue; return; }
                const value = Number(input.value);
                if (ui.manager.globalSettings) ui.manager.globalSettings[name] = value;
                if (name === 'imageDelay') ui.manager.saveImageDelay(ui.manager.getImageDelayMs(), true);
                else if (name === 'interval') ui.manager.savePacing(undefined, ui.manager.getIntervalMs());
                else ui.manager.savePacing(value);
            });
            input.addEventListener('blur', () => {
                if (input.dataset.editing) input.value = input.defaultValue;
                delete input.dataset.editing;
            });
        }
        bindPacketDelayUnit(ui, 'interval', intervalKey, previous?.intervalUnitBtn?.textContent);
        bindPacketDelayUnit(ui, 'imageDelay', imageKey, previous?.imageDelayUnitBtn?.textContent);
    }

    // 单位只在首次挂载时读取偏好。其他标签页可以随时更新 GM 存储，换算始终以眼前的控件为准。
    function bindPacketDelayUnit(ui, name, storageKey, unit) {
        const input = ui.elements[name], button = ui.elements[name + 'UnitBtn'];
        const fallback = name === 'interval' ? 's' : 'ms';
        input.step = 'any';
        button.textContent = unit || ui.manager?.globalSettings?.[name + 'Unit'] || GM_getValue(storageKey, fallback) || fallback;
        const maximum = name === 'interval' ? 3600000 : 2147483647;
        const setLimit = () => { input.max = String(maximum / (button.textContent === 's' ? 1000 : 1)); };
        setLimit();
        button.addEventListener('click', () => {
            const value = Number(input.value) || 0;
            const seconds = button.textContent === 's';
            const next = seconds ? 'ms' : 's';
            input.value = seconds ? Math.round(value * 1000) : +(value / 1000).toFixed(3);
            button.textContent = next;
            input.defaultValue = input.value;
            setLimit();
            const settings = ui.manager?.globalSettings;
            if (settings) {
                settings[name + 'Unit'] = next;
                settings[name] = Number(input.value);
            }
            GM_setValue(storageKey, next);
        });
    }

    function packetRowKey(row) {
        return JSON.stringify([row.packetId, row.key.workType, row.key.id]);
    }

    function renderPacketRows(node, rows, createRow) {
        if (!node.packetList) {
            const header = document.createElement('div');
            header.style.fontWeight = 'bold';
            header.textContent = t('common.queue.label');
            const empty = document.createElement('div');
            empty.textContent = t('common.queue.empty');
            const list = document.createElement('div');
            node.append(header, empty, list);
            node.packetList = {empty, list, rows: new Map()};
        }
        const view = node.packetList;
        view.empty.hidden = !!rows.length;
        const next = new Map();
        rows.forEach((row, index) => {
            const key = packetRowKey(row);
            const digest = JSON.stringify(row);
            let cached = view.rows.get(key);
            if (!cached || cached.digest !== digest) {
                const element = createRow(row);
                if (cached) cached.element.replaceWith(element);
                cached = {element, digest};
            }
            if (view.list.children[index] !== cached.element) view.list.insertBefore(cached.element, view.list.children[index] || null);
            next.set(key, cached);
        });
        view.rows.forEach((entry, key) => { if (!next.has(key)) entry.element.remove(); });
        view.rows = next;
    }

    function packetStatusDescription(row, label) {
        const message = row.lastMessage;
        if (!message || row.status === 'completed'
            && !['pixiv.novel.series-merged', 'pixiv.novel.series-merge-failed'].includes(message)) return label;
        let detail;
        if (/^[a-zA-Z][a-zA-Z0-9._-]*$/.test(message)) {
            const http = /^(.*\.http)-(\d{3})$/.exec(message);
            detail = http ? t(http[1], '', {status: http[2]}) : t(message, '');
        } else {
            detail = translateStatusText(message);
        }
        return detail ? label + ' · ' + detail : label;
    }

    function packetOverallProgressHtml(item) {
        if (!Number.isFinite(item.overallPercent) && !(item.totalImages > 0)) return '';
        const label = item.totalImages > 0 ? t('common.progress.downloaded', '已下载: {count}/{total}',
            {count: item.downloadedCount || 0, total: item.totalImages}) : t('common.status.' + item.status, item.status);
        const percent = item.status === 'completed' ? 100 : Number.isFinite(item.overallPercent)
            ? Math.min(99, item.overallPercent) : null;
        return miniProgressHtml(label, '', percent, '#007bff');
    }

    function packetWorkProgressHtml(item) {
        const step = item.stepProgress;
        if (!step?.label || !['downloading', 'failed'].includes(item.status)) return '';
        const format = step.unit === 'BYTES' ? formatBytes : step.unit === 'MILLISECONDS'
            ? ms => ms < 1000 ? ms + ' ms' : formatDurationMs(ms) : String;
        const counts = step.total > 0 ? format(step.completed) + ' / ' + format(step.total)
            : step.completed > 0 ? format(step.completed) : '';
        return miniProgressHtml(step.label, [step.detail, counts].filter(Boolean).join(' · '),
            step.total > 0 ? Math.floor(100 * step.completed / step.total) : null,
            item.status === 'failed' ? '#dc3545' : '#0ea5e9');
    }
    // <<< SHARED:userscript-packets.js
    const STATUS_TRANSLATORS = [
        [/^队列为空$/, () => t('common.queue.empty', '队列为空')],
        [/^开始下载 \(并发:(\d+), 间隔:(\d+)ms\)$/, (_, concurrent, interval) => t('page.status.started', '开始下载 (并发:{concurrent}, 间隔:{interval}ms)', {
            concurrent: concurrent,
            interval: interval
        })],
        [/^批量下载结束$/, () => t('page.status.finished', '批量下载结束')],
        [/^批量下载结束，正在打包文件\.\.\.$/, () => t('page.status.finished-packing', '批量下载结束，正在打包文件...')],
        [/^获取信息：(.+)$/, (_, id) => t('page.status.fetching-meta', '获取信息：{id}', {id: id})],
        [/^下载中：(.+)$/, (_, title) => t('page.status.downloading', '下载中：{title}', {title: title})],
        [/^跳过：(.+)（已下载）$/, (_, title) => t('page.status.skipped-existing', '跳过：{title}（已下载）', {title: title})],
        [/^失败：(.+) \(文件缺失\)$/, (_, title) => t('page.status.failed-missing', '失败：{title} (文件缺失)', {title: title})],
        [/^完成：(.+)$/, (_, title) => t('page.status.completed', '完成：{title}', {title: title})],
        [/^失败：(.+)$/, (_, title) => t('page.status.failed', '失败：{title}', {title: title})],
        [/^需要登录，已停止下载$/, () => t('page.status.need-login-stop', '需要登录，已停止下载')],
        [/^错误：(.+) - (.+)$/, (_, title, message) => t('page.status.error', '错误：{title} - {message}', {
            title: title,
            message: message
        })],
        [/^正在暂停\.\.\. \(等待 (\d+) 个当前任务完成\)$/, (_, count) => t('page.status.pause-waiting', '正在暂停... (等待 {count} 个当前任务完成)', {count: count})],
        [/^已暂停$/, () => t('page.status.paused', '已暂停')],
        [/^继续下载$/, () => t('page.status.resumed', '继续下载')],
        [/^已强制清除队列$/, () => t('page.status.cleared', '已强制清除队列')],
        [/^当前页面未找到任何作品链接$/, () => t('page.status.no-links', '当前页面未找到任何作品链接')],
        [/^抓取完成：页面共 (\d+) 个作品，新增 (\d+) 个到队列$/, (_, total, added) => t('page.status.scraped', '抓取完成：页面共 {total} 个作品，新增 {added} 个到队列', {
            total: total,
            added: added
        })],
        [/^当前页面未找到小说链接$/, () => t('page.status.no-novel-links', '当前页面未找到小说链接')],
        [/^抓取完成：页面共 (\d+) 篇小说，新增 (\d+) 篇到队列$/, (_, total, added) => t('page.status.scraped-novel', '抓取完成：页面共 {total} 篇小说，新增 {added} 篇到队列', {
            total: total,
            added: added
        })],
        [/^当前不在单作品页面$/, () => t('page.status.not-artwork-page', '当前不在单作品页面')],
        [/^已将当前作品 (\d+) 加入队列$/, (_, id) => t('page.status.current-added', '已将当前作品 {id} 加入队列', {id: id})],
        [/^作品 (\d+) 已在队列中$/, (_, id) => t('page.status.current-exists', '作品 {id} 已在队列中', {id: id})],
        [/^正在获取相关作品\.\.\.$/, () => t('page.status.fetching-related', '正在获取相关作品...')],
        [/^未找到相关作品$/, () => t('page.status.no-related', '未找到相关作品')],
        [/^相关作品：共 (\d+) 个，新增 (\d+) 个到队列$/, (_, total, added) => t('page.status.related-added', '相关作品：共 {total} 个，新增 {added} 个到队列', {
            total: total,
            added: added
        })],
        [/^获取相关作品失败：(.+)$/, (_, message) => t('page.status.related-failed', '获取相关作品失败：{message}', {message: message})],
        [/^已导出 (\d+) 个作品$/, (_, count) => t('page.status.exported', '已导出 {count} 个作品', {count: count})],
        [/^已导出 (\d+) 个未下载作品$/, (_, count) => t('page.status.exported-undownloaded', '已导出 {count} 个未下载作品', {count: count})],
        [/^需要登录，请登录后刷新页面$/, () => t('page.status.need-login-refresh', '需要登录，请登录后刷新页面')],
        [/^刷新后重置$/, () => t('page.msg.reset-on-refresh', '刷新后重置')],
        [/^正在检查历史记录\.\.\.$/, () => t('page.msg.checking-history', '正在检查历史记录...')],
        [/^跳过 — 历史记录中已存在$/, () => t('page.msg.skip-history-exists', '跳过 — 历史记录中已存在')],
        [/^跳过 — 已经下载过，但被删除$/, () => t('page.msg.skip-deleted', '跳过 — 已经下载过，但被删除')],
        [/^正在获取作品信息\.\.\.$/, () => t('page.msg.fetching-meta', '正在获取作品信息...')],
        [/^跳过 — 非 R18 内容$/, () => t('page.msg.skip-non-r18', '跳过 — 非 R18 内容')],
        [/^正在提交下载\.\.\.$/, () => t('page.msg.submitting', '正在提交下载...')],
        [/^跳过 — 已下载（服务器确认）$/, () => t('page.msg.skip-downloaded-confirmed', '跳过 — 已下载（服务器确认）')],
        [/^下载中，等待完成\.\.\.$/, () => t('page.msg.downloading-wait', '下载中，等待完成...')],
        [/^失败 — 超时未收到完成状态$/, () => t('page.msg.failed-timeout', '失败 — 超时未收到完成状态')],
        [/^失败 — 状态查询异常$/, () => t('page.msg.failed-status-query', '失败 — 状态查询异常')],
        [/^失败 - 需要登录$/, () => t('page.msg.failed-need-login', '失败 - 需要登录')],
        [/^失败 — (.+)$/, (_, message) => t('page.msg.failed-detail', '失败 — {message}', {message: message})]
    ];

    function novelStageLabel(stage) {
        if (!stage) return '';
        return t('page.novel.stage.' + stage, stage);
    }

    function translateStatusText(text) {
        const source = String(text ?? '');
        if (!source.trim()) return source;
        for (let i = 0; i < STATUS_TRANSLATORS.length; i += 1) {
            const [pattern, translate] = STATUS_TRANSLATORS[i];
            if (!pattern.test(source)) continue;
            pattern.lastIndex = 0;
            return source.replace(pattern, translate);
        }
        return source;
    }

    function buildLangSwitcher() {
        const wrapper = document.createElement('span');
        wrapper.style.cssText = 'display:inline-flex;align-items:center;gap:6px;flex-shrink:0;';
        const select = document.createElement('select');
        select.title = t('switcher.label', '语言');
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

    /* ========== 初始化提示（跨脚本只显示一次）========== */
    function checkExternalServerNotice() {
        // 兼容旧的 GM_setValue 标记：历史用户已看过则继续跳过
        if (GM_getValue('pixiv_connect_notice_shown', false)) return;
        PromptGuard.once('connect-notice', {persist: true}, () => {
            GM_setValue('pixiv_connect_notice_shown', true);
            alert(t('common.dialog.connect-notice', null, {serverBase: serverBase}));
        });
    }


    // 处理 solo 模式未登录（401）：跨脚本去重交给 PromptGuard
    function handleUnauthorized() {
        PromptGuard.once('unauthorized', {ttlMs: 60000}, () => {
            alert(t('common.dialog.unauthorized', '后端服务需要登录验证，即将为您打开登录页面...'));
            window.open(serverBase + '/login.html', '_blank');
        });
    }


    /* ========== DOM 帮助函数 ========== */
    function $el(tag, props = {}, children = []) {
        const e = document.createElement(tag);
        Object.entries(props).forEach(([k, v]) => {
            if (k === 'style') {
                if (typeof v === 'string') e.style.cssText = v;
                else Object.assign(e.style, v);
            } else if (k === 'html') e.innerHTML = v;
            else e[k] = v;
        });
        (Array.isArray(children) ? children : [children]).forEach(c => {
            if (typeof c === 'string') e.appendChild(document.createTextNode(c));
            else if (c) e.appendChild(c);
        });
        return e;
    }

    function escapeHtml(s) {
        return String(s).replace(/[&<>"']/g, c => ({
            '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
        })[c]);
    }

    /* ========== 进度/后处理结果渲染辅助 ========== */
    function uiLang() {
        try {
            return PixivUserscriptI18n.getLang();
        } catch (e) {
            return 'zh-CN';
        }
    }

    function actionOutcomePart(action, labels) {
        if (!action) return null;
        const status = String(action.status || '').toLowerCase();
        const reason = action.message ? String(action.message) : '';
        let text = labels.unknown;
        if (status === 'success') text = labels.success;
        else if (status === 'failed') text = labels.failed;
        else if (status === 'skipped') text = labels.skipped;
        else if (status === 'exists') text = labels.exists;
        if ((status === 'failed' || status === 'skipped') && reason) {
            text = text + (uiLang() === 'en-US' ? ': ' : '：') + reason;
        } else if (!['success', 'failed', 'skipped', 'exists'].includes(status) && reason) {
            text = text + (uiLang() === 'en-US' ? ': ' : '：') + reason;
        }
        const tone = status === 'success' || status === 'exists'
            ? 'success'
            : status === 'failed' || status === 'skipped'
                ? 'error'
                : 'warning';
        return {text, tone};
    }

    function postDownloadOutcomeParts(data) {
        const parts = [];
        if (data && data.bookmarkResult) {
            parts.push(actionOutcomePart(data.bookmarkResult, {
                success: t('common.outcome.pixiv-bookmark.success', 'Pixiv 收藏成功'),
                failed: t('common.outcome.pixiv-bookmark.failed', 'Pixiv 收藏失败'),
                skipped: t('common.outcome.pixiv-bookmark.skipped', 'Pixiv 收藏跳过'),
                exists: t('common.outcome.pixiv-bookmark.exists', 'Pixiv 已收藏'),
                unknown: t('common.outcome.pixiv-bookmark.unknown', 'Pixiv 收藏状态未知')
            }));
        }
        if (data && data.collectionResult) {
            parts.push(actionOutcomePart(data.collectionResult, {
                success: t('common.outcome.collection.success', '加入收藏夹成功'),
                failed: t('common.outcome.collection.failed', '加入收藏夹失败'),
                skipped: t('common.outcome.collection.skipped', '收藏夹加入跳过'),
                exists: t('common.outcome.collection.exists', '已在收藏夹中'),
                unknown: t('common.outcome.collection.unknown', '收藏夹状态未知')
            }));
        }
        return parts.filter(Boolean);
    }

    function appendPostDownloadOutcome(base, data) {
        const parts = postDownloadOutcomeParts(data);
        if (!parts.length) return base;
        const sep = uiLang() === 'en-US' ? '; ' : '；';
        return base + sep + parts.map(p => p.text).join(sep);
    }

    function buildPostDownloadMessageParts(base, baseTone, data) {
        const sep = uiLang() === 'en-US' ? '; ' : '；';
        const parts = [{text: base, tone: baseTone}].concat(postDownloadOutcomeParts(data));
        return parts.map((part, idx) => ({
            text: part.text + (idx < parts.length - 1 ? sep : ''),
            tone: part.tone
        }));
    }

    function toneColor(tone, fallback) {
        return ({
            success: 'var(--pixiv-panel-success, #28a745)',
            error: 'var(--pixiv-panel-danger, #dc3545)',
            warning: 'var(--pixiv-panel-warning, #e6a700)',
            info: 'var(--pixiv-panel-info, #007bff)'
        })[tone] || fallback || 'var(--pixiv-panel-muted, #666)';
    }

    function mergeUgoiraProgress(existing, incoming) {
        if (!incoming) return existing || null;
        return {...(existing || {}), ...incoming};
    }

    function clampProgressValue(value) {
        if (value == null) return null;
        const n = Number(value);
        if (!Number.isFinite(n)) return null;
        return Math.max(0, Math.min(100, Math.round(n)));
    }

    function formatBytes(bytes) {
        const n = Number(bytes);
        if (!Number.isFinite(n) || n < 0) return '';
        const units = ['B', 'KB', 'MB', 'GB'];
        let value = n;
        let idx = 0;
        while (value >= 1024 && idx < units.length - 1) {
            value /= 1024;
            idx++;
        }
        const digits = idx === 0 || value >= 10 ? 0 : 1;
        return `${value.toFixed(digits)} ${units[idx]}`;
    }

    function formatDurationMs(ms) {
        const n = Number(ms);
        if (!Number.isFinite(n) || n < 0) return '';
        const totalSeconds = Math.round(n / 1000);
        const minutes = Math.floor(totalSeconds / 60);
        const seconds = totalSeconds % 60;
        return minutes > 0 ? `${minutes}:${String(seconds).padStart(2, '0')}` : `${seconds}s`;
    }

    function miniProgressHtml(label, valueText, progress, color) {
        const pctValue = clampProgressValue(progress);
        const pctText = pctValue === null ? '' : `${pctValue}%`;
        const right = [valueText, pctText].filter(Boolean).join(' · ');
        const width = pctValue === null ? 100 : pctValue;
        const opacity = pctValue === null ? '.28' : '1';
        return `<div style="margin-top:4px;">
            <div style="display:flex;justify-content:space-between;font-size:9px;margin-bottom:2px;color:var(--pixiv-panel-muted, #666);"><span>${escapeHtml(label)}</span><span>${escapeHtml(right)}</span></div>
            <div style="width:100%;height:4px;background:var(--pixiv-panel-line, #e0e0e0);border-radius:2px;overflow:hidden;"><div style="height:100%;width:${width}%;background:${color};opacity:${opacity};transition:width 0.3s;"></div></div>
           </div>`;
    }

    function renderQueueDescHtml(q, fallbackText, statusColorFn) {
        const fallbackColor = statusColorFn(q.status);
        if (q.bookmarkResult || q.collectionResult) {
            return buildPostDownloadMessageParts(fallbackText, q.status === 'completed' ? 'success' : '', q)
                .map(part => `<span style="color:${toneColor(part.tone, fallbackColor)};font-weight:bold;">${escapeHtml(part.text)}</span>`)
                .join('');
        }
        return `<span style="color:${fallbackColor};font-weight:bold;">${escapeHtml(fallbackText)}</span>`;
    }

    /* ========== 页面作品 ID 抓取 ========== */
    function scrapePageArtworkIds() {
        const seen = new Set();
        const ids = [];
        document.querySelectorAll('a[href]').forEach(a => {
            if (a.closest('.pixiv-download-panel')) return;
            const m = a.href.match(/\/artworks\/(\d+)/);
            if (m && !seen.has(m[1])) {
                seen.add(m[1]);
                ids.push(m[1]);
            }
        });
        return ids;
    }

    /* ========== 页面小说 ID 抓取 ========== */
    function scrapePageNovelIds() {
        const seen = new Set();
        const ids = [];
        document.querySelectorAll('a[href]').forEach(a => {
            if (a.closest('.pixiv-download-panel')) return;
            const m = a.href.match(/\/novel\/show\.php\?[^#]*\bid=(\d+)/);
            if (m && !seen.has(m[1])) {
                seen.add(m[1]);
                ids.push(m[1]);
            }
        });
        return ids;
    }

    /* ========== API 封装 ========== */
    const Api = {
        async getRelatedArtworks(artworkId, signal) {
            const response = await fetch('/ajax/illust/' + artworkId + '/recommend/init?limit=18', {credentials: 'same-origin', signal});
            if (!response.ok) throw new Error('HTTP ' + response.status);
            const data = await response.json();
            if (data.error) throw new Error(data.message || UserscriptDownloadOptions.text('unavailable'));
            return data.body;
        }
    };


    /* ========== 下载管理器 ========== */
    class DownloadManager extends UserscriptPacketQueue {
        // 旧版脚本保存未完成队列的 GM 存储键，由共享队列客户端提示导入或丢弃。
        legacyQueueKeys() {
            return [CONFIG.STORAGE_KEY];
        }
        constructor(ui) {
            super(ui);
            this.globalSettings = {
                interval: CONFIG.DEFAULT_INTERVAL,
                intervalUnit: GM_getValue(CONFIG.KEY_INTERVAL_UNIT, 's') || 's',
                imageDelay: 0,
                imageDelayUnit: GM_getValue(CONFIG.KEY_IMAGE_DELAY_UNIT, 'ms') || 'ms',
                concurrent: CONFIG.DEFAULT_CONCURRENT,
                skipHistory: GM_getValue(CONFIG.KEY_SKIP_HISTORY, false),
                verifyHistoryFiles: GM_getValue(CONFIG.KEY_VERIFY_HISTORY_FILES, false),
                redownloadDeleted: GM_getValue(CONFIG.KEY_REDOWNLOAD_DELETED, false),
                r18Only: GM_getValue(CONFIG.KEY_R18_ONLY, false),
                bookmark: GM_getValue(CONFIG.KEY_BOOKMARK, false),
                novelFormat: GM_getValue(CONFIG.KEY_NOVEL_FORMAT, 'txt'),
                mergeNovelSeries: GM_getValue(CONFIG.KEY_NOVEL_MERGE, false),
                mergeNovelFormat: GM_getValue(CONFIG.KEY_NOVEL_MERGE_FORMAT, 'epub'),
                pageKind: GM_getValue(CONFIG.KEY_PAGE_KIND, 'illust') === 'novel' ? 'novel' : 'illust',
                queueFrame: GM_getValue(CONFIG.KEY_QUEUE_FRAME, true) !== false,
                queueFrameWidth: Math.min(12, Math.max(1, parseInt(GM_getValue(CONFIG.KEY_QUEUE_FRAME_WIDTH, 3), 10) || 3)),
                queueFrameColor: GM_getValue(CONFIG.KEY_QUEUE_FRAME_COLOR, '#17a2b8') || '#17a2b8',
                queueFrameStyle: GM_getValue(CONFIG.KEY_QUEUE_FRAME_STYLE, 'solid') || 'solid'
            };
        }

        setSkipHistory(val) {
            this.globalSettings.skipHistory = val;
            GM_setValue(CONFIG.KEY_SKIP_HISTORY, val);
            if (this.ui && this.ui.updateSkipHistoryVisibility) {
                this.ui.updateSkipHistoryVisibility(val);
            }
        }

        setVerifyHistoryFiles(val) {
            this.globalSettings.verifyHistoryFiles = val;
            GM_setValue(CONFIG.KEY_VERIFY_HISTORY_FILES, val);
        }

        setRedownloadDeleted(val) {
            this.globalSettings.redownloadDeleted = val;
            GM_setValue(CONFIG.KEY_REDOWNLOAD_DELETED, val);
        }

        setR18Only(val) {
            this.globalSettings.r18Only = val;
            GM_setValue(CONFIG.KEY_R18_ONLY, val);
        }

        setBookmark(val) {
            this.globalSettings.bookmark = val;
            GM_setValue(CONFIG.KEY_BOOKMARK, val);
        }

        setNovelFormat(val) {
            this.globalSettings.novelFormat = val;
            GM_setValue(CONFIG.KEY_NOVEL_FORMAT, val);
        }

        setMergeNovelSeries(val) {
            this.globalSettings.mergeNovelSeries = !!val;
            GM_setValue(CONFIG.KEY_NOVEL_MERGE, !!val);
        }

        setMergeNovelFormat(val) {
            this.globalSettings.mergeNovelFormat = (val || 'epub').toLowerCase();
            GM_setValue(CONFIG.KEY_NOVEL_MERGE_FORMAT, this.globalSettings.mergeNovelFormat);
        }

        setPageKind(val) {
            this.globalSettings.pageKind = val === 'novel' ? 'novel' : 'illust';
            GM_setValue(CONFIG.KEY_PAGE_KIND, this.globalSettings.pageKind);
        }

        setQueueFrame(val) {
            this.globalSettings.queueFrame = val !== false;
            GM_setValue(CONFIG.KEY_QUEUE_FRAME, this.globalSettings.queueFrame);
            if (this.ui && this.ui.updateFrameSettingsVisibility) {
                this.ui.updateFrameSettingsVisibility(this.globalSettings.queueFrame);
            }
            if (this.ui && this.ui.updateOverlays) this.ui.updateOverlays();
        }

        setQueueFrameWidth(val) {
            let n = parseInt(val, 10);
            if (!Number.isFinite(n)) n = 3;
            this.globalSettings.queueFrameWidth = Math.min(12, Math.max(1, n));
            GM_setValue(CONFIG.KEY_QUEUE_FRAME_WIDTH, this.globalSettings.queueFrameWidth);
            if (this.ui && this.ui.updateOverlays) this.ui.updateOverlays();
        }

        setQueueFrameColor(val) {
            this.globalSettings.queueFrameColor = val || '#17a2b8';
            GM_setValue(CONFIG.KEY_QUEUE_FRAME_COLOR, this.globalSettings.queueFrameColor);
            if (this.ui && this.ui.updateOverlays) this.ui.updateOverlays();
        }

        setQueueFrameStyle(val) {
            this.globalSettings.queueFrameStyle = ['solid', 'dashed', 'double'].includes(val) ? val : 'solid';
            GM_setValue(CONFIG.KEY_QUEUE_FRAME_STYLE, this.globalSettings.queueFrameStyle);
            if (this.ui && this.ui.updateOverlays) this.ui.updateOverlays();
        }

        getIntervalMs() {
            const {interval, intervalUnit} = this.globalSettings;
            return intervalUnit === 's' ? Math.round(interval * 1000) : Math.round(interval);
        }

        syncThumbnailMembership() {
            this.ui.updateOverlays?.();
            const view = this.thumbnailMembership;
            if (view?.visible.size && !view.loading) this.loadThumbnailMembership(view);
        }

        async loadThumbnailMembership(view) {
            if (view.loading || !view.visible.size) return;
            view.loading = true;
            const base = this.packetBase, signal = this._queueController.signal;
            const ids = [...view.visible], matches = new Map();
            try {
                for (let i = 0; i < ids.length; i += 200) {
                    const keys = ids.slice(i, i + 200).map(id => id.startsWith('n')
                        ? {workType:'novel', id:id.slice(1)} : {workType:'illust', id});
                    const found = await this.request(base, '/api/download/batches/queue/membership', 'POST', {keys}, {}, signal);
                    if (view !== this.thumbnailMembership) return;
                    for (const match of found.matches) {
                        const id = (match.key.workType === 'novel' ? 'n' : '') + match.key.id;
                        const group = matches.get(id) || [];
                        group.push(match);
                        matches.set(id, group);
                    }
                }
                view.matches = matches;
                view.checked = new Set(ids);
                this.ui.updateOverlays?.();
            } catch (error) { if (!signal.aborted) this.error(error); }
            finally { view.loading = false; }
        }

        getImageDelayMs() {
            const {imageDelay, imageDelayUnit} = this.globalSettings;
            return imageDelayUnit === 's' ? Math.round(imageDelay * 1000) : Math.round(imageDelay);
        }
    }

    /* ========== UI ========== */
    class UI {
        constructor() {
            this.root = null;
            this.elements = {};
            this._collapsed = false;
        }

        mount() {
            if (document.getElementById('pixiv-page-batch-ui')) return;
            this._injectOverlayStyles();
            this._build();
            if (this.manager) this.syncSettings();
            this.updateSinglePageButtonsVisibility();
        }

        _injectOverlayStyles() {
            if (document.getElementById('pixiv-queue-overlay-style')) return;
            const style = document.createElement('style');
            style.id = 'pixiv-queue-overlay-style';
            style.textContent = 'div.pixiv-queue-overlay{opacity:0;transition:opacity .15s,background .15s;}div.pixiv-queue-overlay.pqo-checked{opacity:1;}a:hover div.pixiv-queue-overlay{opacity:1;}div.pixiv-queue-overlay.pqo-unchecked:hover{opacity:1;}:hover>div.pixiv-queue-overlay{opacity:1;}';
            document.head.appendChild(style);
        }

        _build() {
            const container = $el('div', {
                id: 'pixiv-page-batch-ui',
                style: {
                    position: 'fixed', top: '160px', right: '80px', zIndex: 10000,
                    background: 'var(--pixiv-panel-bg, white)', border: '2px solid #17a2b8', borderRadius: '8px',
                    padding: '15px', boxShadow: '0 4px 20px rgba(0,0,0,0.3)',
                    minWidth: '400px', fontFamily: '-apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif',
                    maxHeight: '80vh', overflowY: 'auto'
                }
            });

            // Title row
            const titleRow = $el('div', {
                style: {
                    display: 'flex',
                    alignItems: 'center',
                    marginBottom: '15px',
                    borderBottom: '2px solid var(--pixiv-panel-line, #eee)',
                    paddingBottom: '10px'
                }
            });
            const collapseBtn = $el('button', {
                innerText: '◀', title: t('common.action.collapse', '收起'),
                style: {
                    background: 'none',
                    border: '1px solid var(--pixiv-panel-line, #ccc)',
                    borderRadius: '4px',
                    cursor: 'pointer',
                    fontSize: '12px',
                    padding: '2px 6px',
                    color: 'var(--pixiv-panel-muted, #666)',
                    flexShrink: '0'
                }
            });
            const titleEl = $el('div', {
                id: 'page-batch-ui-title',
                innerText: t('page.title', '📄 Pixiv 页面批量下载器'),
                style: {fontWeight: 'bold', color: 'var(--pixiv-panel-text, #333)', textAlign: 'center', fontSize: '16px', flex: '1'}
            });
            collapseBtn.addEventListener('click', () => this.manualToggleCollapse());
            titleRow.appendChild(collapseBtn);
            titleRow.appendChild(titleEl);
            titleRow.appendChild(buildLangSwitcher());

            // Mini FAB
            const existingFab = document.getElementById('page-batch-mini-fab');
            if (existingFab) existingFab.remove();
            const miniFab = $el('button', {
                id: 'page-batch-mini-fab', innerText: '📄', title: t('page.fab.title', '页面批量下载器'),
                style: {
                    display: 'none',
                    position: 'fixed',
                    top: '160px',
                    right: '20px',
                    zIndex: '10001',
                    background: '#17a2b8',
                    color: 'white',
                    border: 'none',
                    borderRadius: '50%',
                    width: '40px',
                    height: '40px',
                    cursor: 'pointer',
                    fontSize: '18px',
                    boxShadow: '0 2px 8px rgba(0,0,0,0.3)',
                    lineHeight: '40px',
                    textAlign: 'center',
                    padding: '0'
                }
            });
            miniFab.addEventListener('click', () => this.manualToggleCollapse());
            document.body.appendChild(miniFab);

            const status = $el('div', {
                innerText: t('common.status.ready', '准备就绪'),
                style: {marginBottom: '10px', color: 'var(--pixiv-panel-muted, #666)', fontSize: '12px', textAlign: 'center'}
            });
            const stats = $el('div', {
                innerText: t('common.stats.summary', '队列: {pending} | 成功: {success} | 失败: {failed} | 进行中: {active} | 跳过: {skipped} | 暂停: {paused} | 取消: {cancelled}', {
                    pending: 0,
                    success: 0,
                    failed: 0,
                    active: 0,
                    skipped: 0,
                    paused: 0,
                    cancelled: 0
                }),
                style: {
                    marginBottom: '10px',
                    color: 'var(--pixiv-panel-info, #007bff)',
                    fontSize: '12px',
                    textAlign: 'center',
                    fontWeight: 'bold'
                }
            });

            const settings = $el('div', {className: 'pixiv-download-settings', style: {marginBottom: '15px'}});
            settings.innerHTML = `
                <div style="display: flex; align-items: center; margin-bottom: 8px;">
                    <label style="font-size: 12px; margin-right: 10px; width: 120px;">${t('page.setting.interval', '作品间隔:')}</label>
                    <input type="number" id="pbd-interval" min="0" value="${CONFIG.DEFAULT_INTERVAL}"
                           style="width: 60px; padding: 4px; border: 1px solid var(--pixiv-panel-line, #ddd); border-radius: 4px 0 0 4px;">
                    <button id="pbd-interval-unit-btn" style="padding: 4px 7px; font-size: 12px; font-weight: bold; border: 1px solid var(--pixiv-panel-line, #ddd); border-left: none; border-radius: 0 4px 4px 0; background: var(--pixiv-panel-surface, #f0f0f0); cursor: pointer;">s</button>
                </div>
                <div style="display: flex; align-items: center; margin-bottom: 8px;">
                    <label style="font-size: 12px; margin-right: 10px; width: 120px;">${t('page.setting.image-delay', '图片间隔:')}</label>
                    <input type="number" id="pbd-image-delay" min="0" value="0"
                           style="width: 60px; padding: 4px; border: 1px solid var(--pixiv-panel-line, #ddd); border-radius: 4px 0 0 4px;">
                    <button id="pbd-image-delay-unit-btn" style="padding: 4px 7px; font-size: 12px; font-weight: bold; border: 1px solid var(--pixiv-panel-line, #ddd); border-left: none; border-radius: 0 4px 4px 0; background: var(--pixiv-panel-surface, #f0f0f0); cursor: pointer;">ms</button>
                </div>
                <div style="display: flex; align-items: center; margin-bottom: 8px;">
                    <label style="font-size: 12px; margin-right: 10px; width: 120px;">${t('page.setting.concurrent', '最大并发数:')}</label>
                    <input type="number" id="pbd-concurrent" min="1" value="${CONFIG.DEFAULT_CONCURRENT}"
                           style="width: 60px; padding: 4px; border: 1px solid var(--pixiv-panel-line, #ddd); border-radius: 4px;">
                </div>
                <div style="display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 8px;">
                    <label style="font-size: 12px; cursor:pointer;">
                        <input type="checkbox" id="pbd-skip-history" style="vertical-align: middle;"> ${t('page.setting.skip-history', '跳过历史下载')}
                    </label>
                    <label style="font-size: 12px; cursor:pointer; color:var(--pixiv-panel-danger, #d63384);">
                        <input type="checkbox" id="pbd-r18-only" style="vertical-align: middle;"> ${t('page.setting.r18-only', '仅R18作品')}
                    </label>
                    <label style="font-size: 12px; cursor:pointer;">
                        <input type="checkbox" id="pbd-bookmark" style="vertical-align: middle;"> ${t('page.setting.bookmark', '下载后自动收藏')}
                    </label>
                    <label style="font-size: 12px; cursor:pointer;">
                        <input type="checkbox" id="pbd-queue-frame" style="vertical-align: middle;"> ${t('page.setting.queue-frame', '抓取项加边框')}
                    </label>
                </div>
                <div id="pbd-frame-settings" style="display:none;margin:6px 0 10px;padding-top:8px;border-top:1px dashed var(--pixiv-panel-line, #ddd);">
                    <div style="font-size:12px;font-weight:bold;color:var(--pixiv-panel-teal, #17a2b8);margin-bottom:8px;">${t('page.frame.settings-title', '🔲 边框设置')}</div>
                    <div style="display:flex;align-items:center;margin-bottom:6px;">
                        <label style="font-size:12px;margin-right:10px;width:120px;">${t('page.frame.width', '边框宽度(px):')}</label>
                        <input type="number" id="pbd-frame-width" min="1" max="12" step="1"
                               style="width:70px;padding:4px;border:1px solid var(--pixiv-panel-line, #ddd);border-radius:4px;font-size:12px;">
                    </div>
                    <div style="display:flex;align-items:center;margin-bottom:6px;">
                        <label style="font-size:12px;margin-right:10px;width:120px;">${t('page.frame.color', '边框颜色:')}</label>
                        <input type="color" id="pbd-frame-color"
                               style="width:48px;height:28px;padding:0;border:1px solid var(--pixiv-panel-line, #ddd);border-radius:4px;cursor:pointer;">
                    </div>
                    <div style="display:flex;align-items:center;">
                        <label style="font-size:12px;margin-right:10px;width:120px;">${t('page.frame.style', '边框样式:')}</label>
                        <select id="pbd-frame-style" style="flex:1;padding:4px;border:1px solid var(--pixiv-panel-line, #ddd);border-radius:4px;font-size:12px;">
                            <option value="solid">${t('page.frame.style-solid', '实线')}</option>
                            <option value="dashed">${t('page.frame.style-dashed', '虚线')}</option>
                            <option value="double">${t('page.frame.style-double', '双线')}</option>
                        </select>
                    </div>
                </div>
                <div id="pbd-kind-switcher" role="radiogroup" style="display:flex;gap:0;margin:6px 0 10px;border:1px solid #17a2b8;border-radius:6px;overflow:hidden;">
                    <label data-kind="illust" style="flex:1;text-align:center;font-size:12px;padding:6px 4px;cursor:pointer;">
                        <input type="radio" name="pbd-kind" value="illust" style="display:none;"> ${t('page.kind.illust', '插画+漫画+动图')}
                    </label>
                    <label data-kind="novel" style="flex:1;text-align:center;font-size:12px;padding:6px 4px;cursor:pointer;border-left:1px solid #17a2b8;">
                        <input type="radio" name="pbd-kind" value="novel" style="display:none;"> ${t('page.kind.novel', '小说')}
                    </label>
                </div>
                <div id="pbd-novel-settings" style="display:none;margin:6px 0 10px;padding-top:8px;border-top:1px dashed var(--pixiv-panel-line, #ddd);">
                    <div style="font-size:12px;font-weight:bold;color:var(--pixiv-panel-teal, #0d9488);margin-bottom:8px;">${t('page.novel.settings-title', '📕 小说设置')}</div>
                    <div style="display:flex;align-items:center;">
                        <label style="font-size:12px;margin-right:10px;width:120px;">${t('page.novel.format-label', '小说格式:')}</label>
                        <select id="pbd-novel-format" style="flex:1;padding:4px;border:1px solid var(--pixiv-panel-line, #ddd);border-radius:4px;font-size:12px;">
                            <option value="txt">${t('page.novel.format-txt', '纯文本（TXT）')}</option>
                            <option value="html">${t('page.novel.format-html', '网页（HTML）')}</option>
                            <option value="epub">${t('page.novel.format-epub', '电子书（EPUB）')}</option>
                        </select>
                    </div>
                    <div style="display:flex;align-items:center;margin-top:8px;">
                        <label style="font-size:12px;margin-right:10px;width:120px;cursor:pointer;">
                            <input type="checkbox" id="pbd-novel-merge" style="vertical-align:middle;margin-right:4px;">${t('page.novel.merge-label', '系列生成合订本')}</label>
                        <select id="pbd-novel-merge-format" style="flex:1;padding:4px;border:1px solid var(--pixiv-panel-line, #ddd);border-radius:4px;font-size:12px;">
                            <option value="epub">${t('page.novel.merge-format-epub', '电子书（EPUB，推荐）')}</option>
                            <option value="txt">${t('page.novel.merge-format-txt', '纯文本（TXT）')}</option>
                            <option value="html">${t('page.novel.merge-format-html', '网页（HTML）')}</option>
                        </select>
                    </div>
                    <div style="font-size:11px;color:var(--pixiv-panel-muted, #888);line-height:1.5;margin-top:6px;">${t('page.novel.merge-format-hint', '推荐 EPUB：内嵌封面与插图、按「小说 → 章节」生成可跳转的多级目录、带书名/作者/简介等信息可在阅读器书架显示；TXT/HTML 为无插图的纯文本 / 单页备选。')}</div>
                </div>
                <div style="margin-bottom:8px;">
                    <label id="pbd-verify-history-files-row" style="display:none; font-size: 12px; cursor:pointer; margin-right: 10px;">
                        <input type="checkbox" id="pbd-verify-history-files" style="vertical-align: middle;"> ${t('page.setting.verify-history-files', '实际目录检测')}
                        <span title="${t('common.option.verify-history-files.tooltip', VERIFY_HISTORY_FILES_TOOLTIP)}" style="display:inline-flex;align-items:center;justify-content:center;width:14px;height:14px;border:1px solid var(--pixiv-panel-muted, #999);border-radius:50%;color:var(--pixiv-panel-muted, #666);font-size:10px;font-weight:700;line-height:1;cursor:help;user-select:none;vertical-align:middle;margin-left:4px;">?</span>
                    </label>
                    <label id="pbd-redownload-deleted-row" style="display:none; font-size: 12px; cursor:pointer; margin-right: 10px;">
                        <input type="checkbox" id="pbd-redownload-deleted" style="vertical-align: middle;"> ${t('page.setting.redownload-deleted', '允许已删除的作品被重新下载')}
                        <span title="${t('common.option.redownload-deleted.tooltip', '通过画廊删除的作品会保留删除标记：不勾选（默认）时视为已下载而跳过，原因为「已经下载过，但被删除」；勾选后重新下载，成功后删除标记自动清除')}" style="display:inline-flex;align-items:center;justify-content:center;width:14px;height:14px;border:1px solid var(--pixiv-panel-muted, #999);border-radius:50%;color:var(--pixiv-panel-muted, #666);font-size:10px;font-weight:700;line-height:1;cursor:help;user-select:none;vertical-align:middle;margin-left:4px;">?</span>
                    </label>
                </div>
                <div style="display: flex; align-items: center; margin-bottom: 8px;">
                    <label style="font-size: 12px; margin-right: 10px; width: 120px;">${t('page.setting.server', '服务器地址:')}</label>
                    <input type="text" id="pbd-server-url" value="${serverBase}" placeholder="http://localhost:6999"
                           style="flex: 1; padding: 4px; border: 1px solid var(--pixiv-panel-line, #ddd); border-radius: 4px; font-size: 12px;">
                </div>
            `;

            const buttonContainer = $el('div', {
                style: {
                    display: 'flex',
                    flexDirection: 'column',
                    gap: '8px',
                    marginBottom: '10px'
                }
            });
            const buttons = [
                {
                    id: 'pbd-scrape-btn',
                    text: t('page.button.scrape', '📷 抓取当前页面作品'),
                    bgColor: '#17a2b8',
                    onClick: () => this.handleScrape()
                },
                {
                    id: 'pbd-scrape-current-btn',
                    text: t('page.button.scrape-current', '🎯 抓取当前作品'),
                    bgColor: '#17a2b8',
                    onClick: () => this.handleScrapeCurrent(),
                    singlePageOnly: true
                },
                {
                    id: 'pbd-scrape-related-btn',
                    text: t('page.button.scrape-related', '🧩 抓取相关作品'),
                    bgColor: '#17a2b8',
                    onClick: () => this.handleScrapeRelated(),
                    singlePageOnly: true
                },
                {
                    id: 'pbd-start-btn',
                    text: t('page.button.start', '🚀 开始批量下载'),
                    bgColor: '#28a745',
                    onClick: () => this.handleStart()
                },
                {
                    id: 'pbd-retry-btn',
                    text: t('page.button.retry', '🔁 重新下载失败的作品'),
                    bgColor: '#17a2b8',
                    onClick: () => this.handleRetry()
                },
                {
                    id: 'pbd-pause-btn',
                    text: t('common.button.pause', '⏸️ 暂停下载'),
                    bgColor: '#ffc107',
                    onClick: () => this.handlePause(),
                    disabled: true
                },
                {
                    id: 'pbd-export-btn',
                    text: t('page.button.export', '📤 导出下载列表'),
                    bgColor: '#007bff',
                    onClick: () => this.handleExport()
                },
                {
                    id: 'pbd-export-failed-btn',
                    text: t('page.button.export-failed', '📋 导出未下载列表'),
                    bgColor: '#6610f2',
                    onClick: () => this.handleExportFailed()
                },
                {
                    id: 'pbd-clear-btn',
                    text: t('page.button.clear', '🗑️ 清除队列'),
                    bgColor: '#6c757d',
                    onClick: () => this.handleClear()
                }
            ];
            const singlePageButtons = [];
            buttons.forEach(cfg => {
                const btn = $el('button', {
                    id: cfg.id, innerText: cfg.text,
                    style: {
                        width: '100%',
                        background: cfg.bgColor,
                        color: cfg.bgColor === '#ffc107' ? 'black' : 'white',
                        border: 'none',
                        padding: '10px',
                        borderRadius: '5px',
                        cursor: 'pointer',
                        fontSize: '14px'
                    }
                });
                btn.disabled = !!cfg.disabled;
                btn.addEventListener('click', cfg.onClick);
                if (cfg.singlePageOnly) {
                    btn.style.display = 'none';
                    singlePageButtons.push(btn);
                }
                buttonContainer.appendChild(btn);
            });
            this._singlePageButtons = singlePageButtons;

            const currentDownload = $el('div', {
                style: {
                    marginBottom: '10px',
                    padding: '8px',
                    background: 'var(--pixiv-panel-surface, #f8f9fa)',
                    borderRadius: '5px',
                    borderLeft: '4px solid #17a2b8',
                    fontSize: '11px'
                }
            });
            currentDownload.innerHTML = `<strong>${t('common.current.label', '当前下载:')}</strong> ${t('common.current.none', '无')}`;

            const queueContainer = $el('div', {
                style: {
                    maxHeight: '250px',
                    overflowY: 'auto',
                    border: '1px solid var(--pixiv-panel-line, #ddd)',
                    borderRadius: '5px',
                    padding: '10px',
                    marginBottom: '10px',
                    background: 'var(--pixiv-panel-surface, #f8f9fa)',
                    fontSize: '11px'
                }
            });



            container.appendChild(titleRow);
            container.appendChild(status);
            container.appendChild(stats);
            container.appendChild(settings);
            mountUserscriptDownloadOptions(container, GM_getValue(CONFIG.KEY_R18_ONLY, false));
            container.appendChild(buttonContainer);
            container.appendChild(currentDownload);
            container.appendChild(queueContainer);
            document.body.appendChild(container);
            this.root = container;

            const previous = this.elements;
            this.elements = {
                title: titleEl, status, stats, currentDownload, queueContainer,
                interval: container.querySelector('#pbd-interval'),
                intervalUnitBtn: container.querySelector('#pbd-interval-unit-btn'),
                imageDelay: container.querySelector('#pbd-image-delay'),
                imageDelayUnitBtn: container.querySelector('#pbd-image-delay-unit-btn'),
                concurrent: container.querySelector('#pbd-concurrent'),
                skipHistory: container.querySelector('#pbd-skip-history'),
                verifyHistoryFiles: container.querySelector('#pbd-verify-history-files'),
                verifyHistoryFilesRow: container.querySelector('#pbd-verify-history-files-row'),
                redownloadDeleted: container.querySelector('#pbd-redownload-deleted'),
                redownloadDeletedRow: container.querySelector('#pbd-redownload-deleted-row'),
                r18Only: container.querySelector('#pbd-r18-only'),
                bookmark: container.querySelector('#pbd-bookmark'),
                queueFrame: container.querySelector('#pbd-queue-frame'),
                frameSettings: container.querySelector('#pbd-frame-settings'),
                frameWidth: container.querySelector('#pbd-frame-width'),
                frameColor: container.querySelector('#pbd-frame-color'),
                frameStyle: container.querySelector('#pbd-frame-style'),
                novelFormat: container.querySelector('#pbd-novel-format'),
                novelMerge: container.querySelector('#pbd-novel-merge'),
                novelMergeFormat: container.querySelector('#pbd-novel-merge-format'),
                kindSwitcher: container.querySelector('#pbd-kind-switcher'),
                novelSettings: container.querySelector('#pbd-novel-settings'),
                scrapeBtn: container.querySelector('#pbd-scrape-btn'),
                serverUrl: container.querySelector('#pbd-server-url'),
                startBtn: container.querySelector('#pbd-start-btn'),
                retryBtn: container.querySelector('#pbd-retry-btn'),
                pauseBtn: container.querySelector('#pbd-pause-btn')
            };

            // Bind settings changes
            const bindChange = (el, fn) => {
                el.addEventListener('change', fn);
                if (el.type === 'number') el.addEventListener('input', fn);
            };
            bindChange(this.elements.skipHistory, (e) => {
                if (!this.manager) return;
                this.manager.setSkipHistory(e.target.checked);
                this.updateSkipHistoryVisibility(e.target.checked);
            });
            bindChange(this.elements.verifyHistoryFiles, (e) => this.manager && this.manager.setVerifyHistoryFiles(e.target.checked));
            bindChange(this.elements.redownloadDeleted, (e) => this.manager && this.manager.setRedownloadDeleted(e.target.checked));
            bindChange(this.elements.r18Only, (e) => this.manager && this.manager.setR18Only(e.target.checked));
            bindChange(this.elements.bookmark, (e) => this.manager && this.manager.setBookmark(e.target.checked));
            if (this.elements.queueFrame) {
                bindChange(this.elements.queueFrame, (e) => this.manager && this.manager.setQueueFrame(e.target.checked));
            }
            if (this.elements.frameWidth) {
                bindChange(this.elements.frameWidth, (e) => this.manager && this.manager.setQueueFrameWidth(e.target.value));
            }
            if (this.elements.frameColor) {
                const applyColor = (e) => this.manager && this.manager.setQueueFrameColor(e.target.value);
                this.elements.frameColor.addEventListener('input', applyColor);
                this.elements.frameColor.addEventListener('change', applyColor);
            }
            if (this.elements.frameStyle) {
                bindChange(this.elements.frameStyle, (e) => this.manager && this.manager.setQueueFrameStyle(e.target.value));
            }
            if (this.elements.novelFormat) {
                bindChange(this.elements.novelFormat, (e) => this.manager && this.manager.setNovelFormat(e.target.value));
            }
            if (this.elements.novelMerge) {
                bindChange(this.elements.novelMerge, (e) => this.manager && this.manager.setMergeNovelSeries(e.target.checked));
            }
            if (this.elements.novelMergeFormat) {
                bindChange(this.elements.novelMergeFormat, (e) => this.manager && this.manager.setMergeNovelFormat(e.target.value));
            }
            if (this.elements.kindSwitcher) {
                this.elements.kindSwitcher.querySelectorAll('input[name="pbd-kind"]').forEach(radio => {
                    radio.addEventListener('change', (e) => {
                        if (!this.manager || !e.target.checked) return;
                        this.manager.setPageKind(e.target.value);
                        this.applyKindUI();
                    });
                });
            }
            this.elements.serverUrl.addEventListener('change', (e) => {
                serverBase = e.target.value.trim().replace(/\/$/, '') || DEFAULT_SERVER;
                    this.manager?.targetChanged();
                GM_setValue(KEY_SERVER_URL, serverBase);
            });

            bindPacketPacing(this, CONFIG.KEY_INTERVAL_UNIT, CONFIG.KEY_IMAGE_DELAY_UNIT, previous);
        }

        bindManager(manager) {
            this.manager = manager;
            manager.renderRetry();
            if (this.root) this.syncSettings();
        }

        updateSkipHistoryVisibility(enabled) {
            if (!this.elements) return;
            if (this.elements.verifyHistoryFilesRow) {
                this.elements.verifyHistoryFilesRow.style.display = enabled ? 'flex' : 'none';
            }
            if (this.elements.redownloadDeletedRow) {
                this.elements.redownloadDeletedRow.style.display = enabled ? 'flex' : 'none';
            }
        }

        updateFrameSettingsVisibility(enabled) {
            if (!this.elements || !this.elements.frameSettings) return;
            this.elements.frameSettings.style.display = enabled ? 'block' : 'none';
        }

        syncSettings() {
            if (!this.manager || !this.elements.interval) return;
            const s = this.manager.globalSettings;
            this.elements.skipHistory.checked = s.skipHistory;
            this.elements.verifyHistoryFiles.checked = s.verifyHistoryFiles ?? false;
            if (this.elements.redownloadDeleted) this.elements.redownloadDeleted.checked = s.redownloadDeleted ?? false;
            this.elements.r18Only.checked = s.r18Only;
            this.elements.bookmark.checked = s.bookmark;
            if (this.elements.queueFrame) this.elements.queueFrame.checked = s.queueFrame !== false;
            if (this.elements.frameWidth) this.elements.frameWidth.value = s.queueFrameWidth ?? 3;
            if (this.elements.frameColor) this.elements.frameColor.value = s.queueFrameColor || '#17a2b8';
            if (this.elements.frameStyle) this.elements.frameStyle.value = s.queueFrameStyle || 'solid';
            this.updateFrameSettingsVisibility(s.queueFrame !== false);
            if (this.elements.novelFormat) {
                this.elements.novelFormat.value = s.novelFormat || 'txt';
            }
            if (this.elements.novelMerge) {
                this.elements.novelMerge.checked = !!s.mergeNovelSeries;
            }
            if (this.elements.novelMergeFormat) {
                this.elements.novelMergeFormat.value = s.mergeNovelFormat || 'epub';
            }
            if (this.elements.kindSwitcher) {
                const target = this.elements.kindSwitcher.querySelector(`input[value="${s.pageKind === 'novel' ? 'novel' : 'illust'}"]`);
                if (target) target.checked = true;
            }
            this.applyKindUI();
            this.updateSkipHistoryVisibility(s.skipHistory);
        }

        applyKindUI() {
            const isNovel = this.manager && this.manager.globalSettings.pageKind === 'novel';
            if (this.elements.kindSwitcher) {
                this.elements.kindSwitcher.querySelectorAll('label[data-kind]').forEach(lbl => {
                    const active = (lbl.dataset.kind === 'novel') === !!isNovel;
                    lbl.style.background = active ? '#17a2b8' : 'transparent';
                    lbl.style.color = active ? '#fff' : 'var(--pixiv-panel-muted, #666)';
                    lbl.style.fontWeight = active ? '700' : '400';
                });
            }
            if (this.elements.novelSettings) {
                this.elements.novelSettings.style.display = isNovel ? 'block' : 'none';
            }
            if (this.elements.scrapeBtn) {
                this.elements.scrapeBtn.innerText = isNovel
                    ? t('page.button.scrape-novel', '📕 抓取当前页面小说')
                    : t('page.button.scrape', '📷 抓取当前页面作品');
            }
        }

        toggleCollapse() {
            this._collapsed = !this._collapsed;
            const fab = document.getElementById('page-batch-mini-fab');
            if (this._collapsed) {
                if (this.root) this.root.style.display = 'none';
                if (fab) fab.style.display = 'block';
            } else {
                if (this.root) this.root.style.display = 'block';
                if (fab) fab.style.display = 'none';
                document.dispatchEvent(new CustomEvent('pixiv_panel_active', {detail: 'page'}));
            }
        }

        // 用户手动收起/展开：在切换后持久化状态
        manualToggleCollapse() {
            this.toggleCollapse();
            PixivPanelState.set(this._collapsed);
        }

        show() {
            if (!document.getElementById('pixiv-page-batch-ui')) this.mount();
            this._collapsed = false;
            if (this.root) this.root.style.display = 'block';
            const fab = document.getElementById('page-batch-mini-fab');
            if (fab) fab.style.display = 'none';
        }

        hide() {
            if (this.root) this.root.style.display = 'none';
            const fab = document.getElementById('page-batch-mini-fab');
            if (fab) fab.style.display = 'none';
        }

        async handleScrape() {
            const isNovel = this.manager.globalSettings.pageKind === 'novel';
            if (isNovel) {
                const ids = scrapePageNovelIds();
                if (ids.length === 0) {
                    this.setStatus('当前页面未找到小说链接', 'warning');
                    return;
                }
                const added = await this.manager.addItemsToQueue(ids, 'novel');
                if (!added) return;
                this.setStatus(`抓取完成：页面共 ${ids.length} 篇小说，新增 ${added} 篇到队列`, 'success');
                return;
            }
            const ids = scrapePageArtworkIds();
            if (ids.length === 0) {
                this.setStatus('当前页面未找到任何作品链接', 'warning');
                return;
            }
            const added = await this.manager.addItemsToQueue(ids, 'illust');
            if (!added) return;
            this.setStatus(`抓取完成：页面共 ${ids.length} 个作品，新增 ${added} 个到队列`, 'success');
        }

        async handleScrapeCurrent() {
            const m = location.pathname.match(/\/artworks\/(\d+)/);
            if (!m) {
                this.setStatus('当前不在单作品页面', 'warning');
                return;
            }
            const id = m[1];
            const added = await this.manager.addItemsToQueue([id]);
            if (added > 0) this.setStatus(`已将当前作品 ${id} 加入队列`, 'success');
        }

        async handleScrapeRelated() {
            const m = location.pathname.match(/\/artworks\/(\d+)/);
            if (!m) {
                this.setStatus('当前不在单作品页面', 'warning');
                return;
            }
            const currentId = m[1];
            const target = serverBase, pathname = location.pathname;
            const signal = this.manager._queueController.signal;
            const stale = () => signal.aborted || target !== serverBase || location.pathname !== pathname;
            this.setStatus('正在获取相关作品...', 'info');
            try {
                const body = await Api.getRelatedArtworks(currentId, signal);
                if (stale()) return;
                const seen = new Set();
                const ids = [];
                const pushId = (rawId) => {
                    const s = String(rawId);
                    if (!/^\d+$/.test(s)) return;
                    if (s === currentId || seen.has(s)) return;
                    seen.add(s);
                    ids.push(s);
                };
                if (body && Array.isArray(body.illusts)) {
                    for (const it of body.illusts) if (it && it.id) pushId(it.id);
                }
                if (body && Array.isArray(body.nextIds)) {
                    for (const nid of body.nextIds) pushId(nid);
                }
                if (!ids.length) {
                    this.setStatus('未找到相关作品', 'warning');
                    return;
                }
                const added = await this.manager.addItemsToQueue(ids);
                if (!added) return;
                this.setStatus(`相关作品：共 ${ids.length} 个，新增 ${added} 个到队列`, 'success');
            } catch (e) {
                if (stale()) return;
                this.setStatus(`获取相关作品失败：${e.message || e}`, 'error');
            }
        }

        updateSinglePageButtonsVisibility() {
            if (!this._singlePageButtons) return;
            const show = /\/artworks\/\d+/.test(location.pathname);
            this._singlePageButtons.forEach(btn => {
                btn.style.display = show ? 'block' : 'none';
            });
        }

        handleStart() {
            this.manager && this.manager.start();
        }

        handlePause() {
            if (!this.manager) return;
            if (this.manager.isPaused) this.manager.resume(); else this.manager.pause();
        }

        async handleRetry() {
            await this.manager.retry();
        }

        handleClear() {
            this.manager?.stopAndClear();
        }

        async handleExport() {
            const result = await this.manager?.exportText(false, true);
            if (!result) return;
            if (!result.count) {
                alert(t('page.alert.queue-empty-export', '队列为空，无内容可导出'));
                return;
            }
            this._downloadTxt(result.content, 'pixiv_page_all_list.txt');
            this.setStatus(t('page.status.exported', null, {count: result.count}), 'success');
        }

        async handleExportFailed() {
            const result = await this.manager?.exportText(true, true);
            if (!result) return;
            if (!result.count) {
                alert(t('page.alert.no-undownloaded', '没有未下载的作品'));
                return;
            }
            this._downloadTxt(result.content, 'pixiv_page_undownloaded_list.txt');
            this.setStatus(t('page.status.exported-undownloaded', null, {count: result.count}), 'success');
        }

        _downloadTxt(content, filename) {
            const blob = new Blob([content], {type: 'text/plain'});
            const url = URL.createObjectURL(blob);
            const a = document.createElement('a');
            a.href = url;
            a.download = filename;
            document.body.appendChild(a);
            a.click();
            document.body.removeChild(a);
            URL.revokeObjectURL(url);
        }

        renderQueue(queue) {
            const node = this.elements.queueContainer;
            renderPacketRows(node, queue || [], q => {
                const item = $el('div', {
                    style: {
                        padding: '5px',
                        marginBottom: '3px',
                        background: 'var(--pixiv-panel-bg, white)',
                        fontSize: '10px',
                        borderLeft: `3px solid ${this._colorByStatus(q.status)}`
                    }
                });
                const label = this._statusText(q.status);
                const desc = packetStatusDescription(q, label);
                const descHtml = q.filterSkipped
                    ? escapeHtml(UserscriptDownloadOptions.text('filtered'))
                    : renderQueueDescHtml(q, desc, (s) => this._colorByStatus(s));
                const translationHtml = q.translation
                    ? `<div>${escapeHtml(UserscriptDownloadOptions.text('translate.' + q.translation.phase, q.translation))}</div>` : '';
                const detailProgress = packetWorkProgressHtml(q);
                const canRemove = q.removable;
                const removeBtn = canRemove
                    ? `<button data-remove-id="${escapeHtml(packetRowKey(q))}" title="${t('common.action.remove', '从队列移除')}" style="background:none;border:none;color:var(--pixiv-panel-muted, #aaa);cursor:pointer;font-size:11px;padding:1px 2px;line-height:1;">✕</button>`
                    : '';
                const isNovel = q.kind === 'novel';
                const nid = isNovel ? (q.novelId || String(q.id).replace(/^n/, '')) : q.id;
                const linkHref = q.url;
                const linkBtn = linkHref ? `<a href="${linkHref}" target="_blank" title="${t('common.action.open-artwork', '打开作品页面')}" style="color:var(--pixiv-panel-info, #007bff);font-size:11px;padding:1px 2px;text-decoration:none;line-height:1;">🔗</a>` : '';
                const novelTag = isNovel
                    ? `<span style="background:#0d9488;color:white;border-radius:3px;padding:0 4px;font-size:9px;margin-left:3px;vertical-align:middle;">📕 ${escapeHtml(t('page.novel.tag', '小说'))}</span>`
                    : '';
                const idLabel = isNovel ? `${nid} (Novel)` : q.id;
                item.innerHTML = `<div style="display:flex;justify-content:space-between;align-items:center;"><strong style="flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;margin-right:4px;">${escapeHtml(q.title || 'ID: ' + q.id)}${novelTag}</strong><span style="display:flex;gap:1px;flex-shrink:0;">${linkBtn}${removeBtn}</span></div><div>ID: ${escapeHtml(idLabel)} | ${descHtml}</div>${translationHtml}${this._progressHtml(q)}${detailProgress}`;
                return item;
            });
            node.onclick ||= (e) => {
                const btn = e.target.closest('[data-remove-id]');
                if (btn) {
                    e.stopPropagation();
                    this.manager.removeFromQueue(btn.dataset.removeId);
                }
            };
        }

        _progressHtml(q) {
            return packetOverallProgressHtml(q);
        }

        setCurrent(item) {
            const c = this.elements.currentDownload;
            if (!item) {
                c.innerHTML = `<strong>${t('common.current.label', '当前下载:')}</strong> ${t('common.current.none', '无')}`;
                return;
            }
            const detailProgress = packetWorkProgressHtml(item);
            c.innerHTML = `<strong>${t('common.current.label', '当前下载:')}</strong> ${escapeHtml(item.title)} (ID: ${escapeHtml(item.id)})${this._progressHtml(item, true)}${detailProgress}`;
        }

        setStatus(msg, type = 'info') {
            this.elements.status.innerText = translateStatusText(msg);
            this.elements.status.style.color = {
                info: 'var(--pixiv-panel-info, #007bff)',
                success: 'var(--pixiv-panel-success, #28a745)',
                error: 'var(--pixiv-panel-danger, #dc3545)',
                warning: 'var(--pixiv-panel-warning, #ffc107)'
            }[type] || 'var(--pixiv-panel-muted, #666)';
        }

        updateStats(stats) {
            this.elements.stats.textContent = t('common.stats.summary', '队列: {pending} | 成功: {success} | 失败: {failed} | 进行中: {active} | 跳过: {skipped} | 暂停: {paused} | 取消: {cancelled}', {
                pending: stats.pending,
                success: stats.success,
                failed: stats.failed,
                active: stats.active,
                skipped: stats.skipped,
                paused: stats.paused,
                cancelled: stats.cancelled
            });
        }

        updateButtonsState(isRunning, isPaused) {
            this.elements.startBtn.disabled = isRunning && !this.manager?.hasCandidates;
            this.elements.pauseBtn.disabled = !isRunning && !isPaused;
            this.elements.pauseBtn.innerText = isPaused
                ? t('common.button.resume', '▶️ 继续下载')
                : t('common.button.pause', '⏸️ 暂停下载');
        }

        _colorByStatus(status) {
            return {
                completed: 'var(--pixiv-panel-success, #28a745)',
                downloading: 'var(--pixiv-panel-teal, #17a2b8)',
                failed: 'var(--pixiv-panel-danger, #dc3545)',
                paused: 'var(--pixiv-panel-muted, #6c757d)',
                skipped: 'var(--pixiv-panel-warning, #ffa500)'
            }[status] || 'var(--pixiv-panel-muted, #6c757d)';
        }

        _statusText(status) {
            return {
                idle: t('common.status.idle', '等待中'),
                pending: t('common.status.pending', '等待中'),
                downloading: t('common.status.downloading', '下载中'),
                completed: t('common.status.completed', '已完成'),
                failed: t('common.status.failed', '失败'),
                paused: t('common.status.paused', '暂停中'),
                skipped: t('common.status.skipped', '已跳过')
            }[status] || t('packet.state.' + status, status);
        }







        _fmtSeconds(s) {
            s = Math.max(0, Math.round(s));
            const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), sec = s % 60;
            if (h > 0) return h + 'h ' + String(m).padStart(2, '0') + 'm ' + String(sec).padStart(2, '0') + 's';
            return String(m).padStart(2, '0') + ':' + String(sec).padStart(2, '0');
        }

        updateOverlays() {
            if (!this.manager) return;
            this._injectOverlayStyles();
            const membership = this.manager.thumbnailMembership ||= {visible:new Set(), matches:new Map(), checked:new Set(), loading:false};
            const queuedIds = membership.matches;
            membership.visible.clear();
            const gs = this.manager.globalSettings;
            const frameOn = gs.queueFrame !== false;
            const fw = Math.min(12, Math.max(1, parseInt(gs.queueFrameWidth, 10) || 3));
            const fc = gs.queueFrameColor || '#17a2b8';
            const fs = ['solid', 'dashed', 'double'].includes(gs.queueFrameStyle) ? gs.queueFrameStyle : 'solid';
            const frameCss = 'position:absolute;inset:0;pointer-events:none;box-sizing:border-box;'
                + 'border:' + fw + 'px ' + fs + ' ' + fc + ';border-radius:8px;z-index:9998;';

            // 在缩略图链接上标记复选框（点击加入/移出队列）+ 可选边框。
            // 插画与小说处理一致；小说的队列 id 形如 'n<id>'。
            const mark = (a, queueId, rawId, kind) => {
                if (!a.querySelector('img')) return;
                membership.visible.add(queueId);

                // 确定 overlay 容器：如果 <a> 本身已定位则直接使用，
                // 否则查找最近的已定位祖先元素，避免给 <a> 强制设置 position:relative
                // 导致其内部 absolute 定位的子元素（如主页的缩略图 img）布局错乱
                let container;
                if (['relative', 'absolute', 'fixed', 'sticky'].includes(getComputedStyle(a).position)) {
                    container = a;
                } else {
                    container = null;
                    let p = a.parentElement;
                    while (p && p !== document.body) {
                        if (['relative', 'absolute', 'fixed', 'sticky'].includes(getComputedStyle(p).position)) {
                            container = p;
                            break;
                        }
                        p = p.parentElement;
                    }
                    if (!container) {
                        a.style.position = 'relative';
                        container = a;
                    }
                }

                let overlay = container.querySelector(`.pixiv-queue-overlay[data-queue-id="${queueId}"]`);
                if (!overlay) {
                    overlay = document.createElement('div');
                    overlay.className = 'pixiv-queue-overlay';
                    overlay.dataset.queueId = queueId;
                    overlay.dataset.rawId = rawId;
                    overlay.dataset.kind = kind;
                    overlay.style.cssText = 'position:absolute;bottom:4px;left:4px;width:18px;height:18px;border-radius:3px;font-size:13px;line-height:14px;text-align:center;z-index:9999;cursor:pointer;pointer-events:all;user-select:none;font-weight:bold;box-sizing:border-box;border:2px solid #007bff;';
                    overlay.addEventListener('click', async (e) => {
                        e.preventDefault();
                        e.stopPropagation();
                        const manager = this.manager;
                        const qid = overlay.dataset.queueId;
                        const current = manager.thumbnailMembership;
                        if (!current?.checked.has(qid)) return;
                        const matches = current.matches.get(qid);
                        const {rawId, kind} = overlay.dataset;
                        if (!matches?.length) {
                            manager.addItemsToQueue([rawId], kind);
                            return;
                        }
                        if (matches.length > 1) {
                            this.setStatus(t('page.overlay.multiple', '这件作品在多个下载包中。请到下载队列选择要操作的包。'));
                            return;
                        }
                        const [match] = matches;
                        const endpoint = '/api/download/batches/' + match.packet;
                        const base = manager.packetBase, signal = manager._queueController.signal;
                        try {
                            if (!match.candidate) {
                                const packet = await manager.request(base, endpoint, 'GET', undefined, {}, signal);
                                if (signal.aborted) return;
                                const latest = manager.thumbnailMembership?.matches.get(qid);
                                if (latest?.length > 1) {
                                    this.setStatus(t('page.overlay.multiple', '这件作品在多个下载包中。请到下载队列选择要操作的包。'));
                                    return;
                                }
                                if (latest?.[0]?.packet !== match.packet) return;
                                if (['RUNNING', 'PAUSING', 'CANCELLING'].includes(packet.state)) {
                                    this.setStatus(t('page.overlay.active', '下载包正在执行。请在下载队列中取消这件作品。'));
                                    return;
                                }
                            }
                            await manager.request(base, endpoint + '/items/delete', 'POST', match.key, {}, signal);
                            await manager.refresh();
                        } catch (error) {
                            if (!signal.aborted) manager.error(error);
                        }
                    });
                    container.appendChild(overlay);
                }
                if (queuedIds.has(queueId)) {
                    overlay.classList.add('pqo-checked');
                    overlay.classList.remove('pqo-unchecked');
                    const matches = queuedIds.get(queueId);
                    overlay.title = matches.length > 1
                        ? t('page.overlay.multiple', '这件作品在多个下载包中。请到下载队列选择要操作的包。')
                        : matches[0].candidate ? t('page.overlay.remove', '已加入队列，点击移出')
                        : t('page.overlay.check-remove', '已加入队列，点击检查能否移出');
                    overlay.style.background = '#007bff';
                    overlay.style.color = 'white';
                    if (overlay.textContent !== '✓') overlay.textContent = '✓';
                } else {
                    overlay.classList.remove('pqo-checked');
                    overlay.classList.add('pqo-unchecked');
                    overlay.title = t('page.overlay.add', '点击加入队列');
                    overlay.style.background = 'rgba(255,255,255,0.85)';
                    overlay.style.color = 'var(--pixiv-panel-info, #007bff)';
                    if (overlay.textContent !== '') overlay.textContent = '';
                }

                // 已加入队列（抓取到）的项在缩略图上画一圈边框，一眼可辨（可在设置中关闭）
                let frame = container.querySelector(`.pixiv-queue-frame[data-queue-id="${queueId}"]`);
                if (frameOn && queuedIds.has(queueId)) {
                    if (!frame) {
                        frame = document.createElement('div');
                        frame.className = 'pixiv-queue-frame';
                        frame.dataset.queueId = queueId;
                        container.appendChild(frame);
                    }
                    // 每次都按当前设置重写，确保宽度/颜色/样式变更后即时生效
                    frame.style.cssText = frameCss;
                } else if (frame) {
                    frame.remove();
                }
            };

            document.querySelectorAll('a[href*="/artworks/"]').forEach(a => {
                const m = a.href.match(/\/artworks\/(\d+)/);
                if (m) mark(a, m[1], m[1], 'illust');
            });
            document.querySelectorAll('a[href*="/novel/show.php"]').forEach(a => {
                const m = a.href.match(/\/novel\/show\.php\?[^#]*\bid=(\d+)/);
                if (m) mark(a, 'n' + m[1], m[1], 'novel');
            });
            if (!membership.loading && [...membership.visible].some(id => !membership.checked.has(id)))
                this.manager.loadThumbnailMembership(membership);
        }
    }

    /* ========== 初始化 ========== */
    const ui = new UI();
    const manager = new DownloadManager(ui);
    ui.bindManager(manager);

    PixivUserscriptI18n.onChange(() => {
        if (ui.root) {
            const collapsed = ui._collapsed;
            ui.root.remove();
            const fab = document.getElementById('page-batch-mini-fab');
            if (fab) fab.remove();
            ui._build();
            ui.bindManager(manager);
            ui.renderQueue(manager.queue);
            ui.updateStats(manager.stats);
            ui.updateButtonsState(manager.isRunning, manager.isPaused);
            ui.setCurrent(manager.queue.find(item => item.status === 'downloading') || null);
            ui.updateOverlays();
            ui.updateSinglePageButtonsVisibility();
            ui._collapsed = !collapsed;
            ui.toggleCollapse();
        }
    });
    PixivUserscriptI18n.enrichFromBackend(serverBase);

    checkExternalServerNotice();



    // SPA navigation — show/hide based on current URL
    let lastHref = location.href;

    function updateVisibility(isNavigation, isInitial) {
        if (!document.getElementById('pixiv-page-batch-ui')) ui.mount();
        if (isInitial) {
            // 首次加载优先沿用上次记忆的展开/收缩状态
            ui._collapsed = PixivPanelState.get();
        } else if (isNavigation) {
            if (PixivPanelState.get()) {
                // 用户已手动收起：存储值优先级最高，跳转到任何页面（含默认展开的页面）都不自动展开
                ui._collapsed = true;
            } else {
                // 未被手动收起时，站内导航按页面类型决定默认展开/收起
                const shouldExpand = shouldDefaultExpand();
                if (shouldExpand && ui._collapsed) {
                    ui._collapsed = false;
                } else if (!shouldExpand && !ui._collapsed) {
                    ui._collapsed = true;
                }
            }
        }
        if (!ui._collapsed) {
            if (ui.root) ui.root.style.display = 'block';
            const fab = document.getElementById('page-batch-mini-fab');
            if (fab) fab.style.display = 'none';
            if (isNavigation) document.dispatchEvent(new CustomEvent('pixiv_panel_active', {detail: 'page'}));
        } else {
            if (ui.root) ui.root.style.display = 'none';
            const fab = document.getElementById('page-batch-mini-fab');
            if (fab) fab.style.display = 'block';
        }
        ui.renderQueue(manager.queue);
        ui.updateOverlays();
        ui.updateSinglePageButtonsVisibility();
    }

    updateVisibility(true, true);
    manager.refresh();

    // 跨脚本共享折叠状态：仅“收起”跨脚本传播（收一个=全收）；展开不在此级联，
    // 由用户点击本面板 FAB 或站内导航按页面类型决定，避免点任意 FAB 误展开本面板
    PixivPanelState.onChange(c => {
        if (c && ui && !ui._collapsed) ui.toggleCollapse();
    });

    // MutationObserver: re-apply overlays when Pixiv's SPA injects new thumbnail nodes
    let _overlayDebounce = null;
    new MutationObserver(() => {
        clearTimeout(_overlayDebounce);
        _overlayDebounce = setTimeout(() => ui.updateOverlays(), 250);
    }).observe(document.body, {childList: true, subtree: true});

    setInterval(() => {
        if (location.href !== lastHref) {
            lastHref = location.href;
            updateVisibility(true);
        }
    }, 500);




    // Cross-script panel coordination
    document.addEventListener('pixiv_panel_active', e => {
        if (e.detail && e.detail !== 'page' && ui && !ui._collapsed) {
            ui.toggleCollapse();
        }
    });

    GM_registerMenuCommand(t('page.menu.open', '打开 Pixiv 页面批量下载器'), () => {
        ui.show();
        window.scrollTo(0, 0);
    });
})();
