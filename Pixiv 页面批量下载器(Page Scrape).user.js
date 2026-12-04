// ==UserScript==
// @name         Pixiv 页面批量下载器
// @namespace    http://tampermonkey.net/
// @version      1.2.3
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
        get BACKEND_URL() {
            return serverBase + '/api/download/pixiv';
        },
        get STATUS_URL() {
            return serverBase + '/api/download/status';
        },
        get CLEAR_QUEUE_URL() {
            return serverBase + '/api/download/queue/clear';
        },
        get SSE_BASE() {
            return serverBase + '/api/sse/download';
        },
        get SSE_CLOSE_BASE() {
            return serverBase + '/api/sse/close/aggregated';
        },
        get QUOTA_INIT_URL() {
            return serverBase + '/api/quota/init';
        },
        DEFAULT_INTERVAL: 2,
        DEFAULT_CONCURRENT: 1,
        STATUS_TIMEOUT_MS: 300000,
        STORAGE_KEY: 'pixiv_page_batch_v1',
        KEY_SKIP_HISTORY: 'pixiv_global_skip_history',
        KEY_VERIFY_HISTORY_FILES: 'pixiv_global_verify_history_files',
        KEY_REDOWNLOAD_DELETED: 'pixiv_global_redownload_deleted',
        KEY_R18_ONLY: 'pixiv_global_r18_only',
        KEY_INTERVAL: 'pixiv_global_interval',
        KEY_INTERVAL_UNIT: 'pixiv_global_interval_unit',
        KEY_IMAGE_DELAY: 'pixiv_global_image_delay',
        KEY_IMAGE_DELAY_UNIT: 'pixiv_global_image_delay_unit',
        KEY_CONCURRENT: 'pixiv_global_concurrent',
        KEY_USER_UUID: 'pixiv_user_uuid',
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

    let quotaInfo = {enabled: false, artworksUsed: 0, maxArtworks: 50, resetSeconds: 0};
    let userUUID = GM_getValue(CONFIG.KEY_USER_UUID, null);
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
            'common.stats.summary': 'Queue: {pending} | Success: {success} | Failed: {failed} | Active: {active} | Skipped: {skipped}',
            'common.progress.downloaded': 'Downloaded: {count}/{total}',
            'common.progress.current': 'Downloaded {count} / {total}',
            'common.status.idle': 'Pending',
            'common.status.pending': 'Pending',
            'common.status.downloading': 'Downloading',
            'common.status.completed': 'Completed',
            'common.status.failed': 'Failed',
            'common.status.paused': 'Paused',
            'common.status.skipped': 'Skipped',
            'common.quota.summary': 'Quota: {used}/{max} artworks',
            'common.quota.reset': ' | resets in: {time}',
            'common.archive.limit-title': 'Download limit reached',
            'common.archive.restore-title': 'An unfinished archive is available',
            'common.archive.preparing': 'Preparing downloaded files, please wait...',
            'common.archive.expired': 'Download link expired',
            'common.archive.empty': 'No files available for packaging',
            'common.archive.ready': 'Archive is ready:',
            'common.archive.download-link': 'Download Archive',
            'common.archive.validity': 'Valid for: {time}',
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
            'page.confirm.clear': 'Force clear the queue? This force-stops and deletes all related download tasks (including the artwork currently downloading, no matter how much has been downloaded). Terminated downloads will not be recorded and cannot be undone.',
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
            'page.status.quota-exceeded': 'Download limit reached',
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
            'page.msg.failed-quota': 'Failed - quota reached',
            'page.archive.packing-after-complete': 'Download complete, packaging',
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
            'common.stats.summary': '队列: {pending} | 成功: {success} | 失败: {failed} | 进行中: {active} | 跳过: {skipped}',
            'common.progress.downloaded': '已下载: {count}/{total}',
            'common.progress.current': '已下载 {count} / {total}',
            'common.status.idle': '等待中',
            'common.status.pending': '等待中',
            'common.status.downloading': '下载中',
            'common.status.completed': '已完成',
            'common.status.failed': '失败',
            'common.status.paused': '暂停中',
            'common.status.skipped': '已跳过',
            'common.quota.summary': '配额：{used}/{max} 个作品',
            'common.quota.reset': ' | 重置剩余：{time}',
            'common.archive.limit-title': '已达到下载限额',
            'common.archive.restore-title': '已有未下载的压缩包',
            'common.archive.preparing': '正在打包已下载文件，请稍候...',
            'common.archive.expired': '下载链接已过期',
            'common.archive.empty': '暂无可打包文件',
            'common.archive.ready': '压缩包已就绪：',
            'common.archive.download-link': '下载压缩包',
            'common.archive.validity': '有效期：{time}',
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
            'page.confirm.clear': '确认强制清除队列？此操作会强制停止并删除所有相关下载任务（包括正在下载中的作品，无论已下载多少），被终止的下载不会被记录，且无法恢复。',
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
            'page.status.quota-exceeded': '已达到下载限额',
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
            'page.msg.failed-quota': '失败 - 达到限额',
            'page.archive.packing-after-complete': '下载完成，正在打包',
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
            'common.stats.summary': '佇列：{pending} | 成功：{success} | 失敗：{failed} | 進行中：{active} | 略過：{skipped}',
            'common.progress.downloaded': '已下載：{count}/{total}',
            'common.progress.current': '已下載 {count} 張／共 {total} 張',
            'common.status.idle': '等待中',
            'common.status.pending': '等待中',
            'common.status.downloading': '下載中',
            'common.status.completed': '已完成',
            'common.status.failed': '失敗',
            'common.status.paused': '暫停中',
            'common.status.skipped': '已略過',
            'common.quota.summary': '配額：{used}/{max} 個作品',
            'common.quota.reset': ' | 重設剩餘：{time}',
            'common.archive.limit-title': '已達到下載限額',
            'common.archive.restore-title': '已有未下載的壓縮檔',
            'common.archive.preparing': '正在封裝已下載檔案，請稍候…',
            'common.archive.expired': '下載連結已過期',
            'common.archive.empty': '目前沒有可封裝檔案',
            'common.archive.ready': '壓縮檔已就緒：',
            'common.archive.download-link': '下載壓縮檔',
            'common.archive.validity': '有效期限：{time}',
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
            'page.confirm.clear': '確定要強制清除佇列嗎？此操作會強制停止並刪除所有相關下載工作（包括正在下載中的作品，不論已下載多少），被終止的下載不會被記錄，且無法復原。',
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
            'page.status.quota-exceeded': '已達到下載限額',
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
            'page.msg.failed-quota': '失敗 — 已達到限額',
            'page.archive.packing-after-complete': '下載完成，正在封裝',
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
            'common.stats.summary': 'キュー：{pending} | 成功：{success} | 失敗：{failed} | 実行中：{active} | スキップ：{skipped}',
            'common.progress.downloaded': 'ダウンロード済み：{count}/{total}',
            'common.progress.current': 'ダウンロード済み {count} / {total}',
            'common.status.idle': '待機中',
            'common.status.pending': '待機中',
            'common.status.downloading': 'ダウンロード中',
            'common.status.completed': '完了',
            'common.status.failed': '失敗',
            'common.status.paused': '一時停止中',
            'common.status.skipped': 'スキップ済み',
            'common.quota.summary': 'クォータ：{used}/{max} 作品',
            'common.quota.reset': ' | リセットまで：{time}',
            'common.archive.limit-title': 'ダウンロード上限に達しました',
            'common.archive.restore-title': '未完了のアーカイブがあります',
            'common.archive.preparing': 'ダウンロード済みファイルを準備中です。しばらくお待ちください…',
            'common.archive.expired': 'ダウンロードリンクの有効期限が切れています',
            'common.archive.empty': 'パッケージ化できるファイルがありません',
            'common.archive.ready': 'アーカイブの準備ができました：',
            'common.archive.download-link': 'アーカイブをダウンロード',
            'common.archive.validity': '有効期限：{time}',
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
            'page.confirm.clear': 'キューを強制的に消去しますか？ダウンロード済みの量にかかわらず、関連するすべてのダウンロードタスク（現在ダウンロード中の作品を含む）を強制停止して削除します。中止したダウンロードは記録されず、元に戻せません。',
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
            'page.status.quota-exceeded': 'ダウンロード上限に達しました',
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
            'page.msg.failed-quota': '失敗 — クォータに達しました',
            'page.archive.packing-after-complete': 'ダウンロード完了。パッケージ化中',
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
            'common.stats.summary': '대기열: {pending} | 성공: {success} | 실패: {failed} | 진행 중: {active} | 건너뜀: {skipped}',
            'common.progress.downloaded': '다운로드됨: {count}/{total}',
            'common.progress.current': '다운로드됨 {count}/{total}',
            'common.status.idle': '대기 중',
            'common.status.pending': '대기 중',
            'common.status.downloading': '다운로드 중',
            'common.status.completed': '완료',
            'common.status.failed': '실패',
            'common.status.paused': '일시 중지됨',
            'common.status.skipped': '건너뜀',
            'common.quota.summary': '할당량: {used}/{max}개 작품',
            'common.quota.reset': ' | 재설정까지: {time}',
            'common.archive.limit-title': '다운로드 한도에 도달했습니다',
            'common.archive.restore-title': '다운로드하지 않은 압축 패키지가 있습니다',
            'common.archive.preparing': '다운로드한 파일을 준비하는 중입니다. 잠시 기다리세요...',
            'common.archive.expired': '다운로드 링크가 만료되었습니다',
            'common.archive.empty': '패키징할 파일이 없습니다',
            'common.archive.ready': '압축 패키지가 준비되었습니다:',
            'common.archive.download-link': '압축 패키지 다운로드',
            'common.archive.validity': '유효 기간: {time}',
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
            'page.confirm.clear': '대기열을 강제로 지우시겠습니까? 이 작업은 관련된 모든 다운로드 작업을 강제로 중지하고 삭제합니다(다운로드 중인 작품 포함). 종료된 다운로드는 기록되지 않으며 취소할 수 없습니다.',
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
            'page.status.quota-exceeded': '다운로드 한도에 도달했습니다',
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
            'page.msg.failed-quota': '실패 - 할당량 도달',
            'page.archive.packing-after-complete': '다운로드 완료, 패키징 중',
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
    // >>> SHARED:download-queue-runner.js
    // 领取前读取当前并发；降低并发不取消已开始的任务，冷却时间跟随当前设置。
    async function runUserscriptDownloadQueue(manager, getConcurrent, signal) {
        const active = new Set();
        try {
            while (!signal?.aborted && manager.isRunning && !manager.stopRequested) {
                const configured = Number(getConcurrent());
                const limit = Number.isFinite(configured) ? Math.max(1, Math.floor(configured)) : 1;
                if (!manager.isPaused && active.size < limit) {
                    const next = manager._getNextPending();
                    if (next) {
                        const work = Promise.resolve().then(() => manager._processSingle(next, signal))
                            .catch(error => console.error(error))
                            .then(async () => {
                                const completedAt = Date.now();
                                while (!signal?.aborted && manager.isRunning && !manager.stopRequested
                                    && Date.now() - completedAt < manager.getIntervalMs()) await manager._sleep(100);
                            }).finally(() => active.delete(work));
                        active.add(work);
                        continue;
                    }
                }
                if (!manager.isPaused && !active.size && !manager.queue.some(item => item.status === 'pending')) break;
                await manager._sleep(100);
            }
        } finally {
            await Promise.allSettled(active);
        }
    }

    // 清空时结算并撤销本队列请求；已发送的后端写入仍由清空接口处理。
    function requestUserscriptQueue(options, signal) {
        signal?.throwIfAborted();
        let handle, settled = false;
        const finish = callback => value => {
            if (settled) return;
            settled = true;
            signal?.removeEventListener('abort', cancel);
            callback?.(value);
        };
        const cancel = () => {
            finish(options.onerror)(signal.reason);
            try { handle?.abort(); } catch { /* 本地等待已结算，旧回调不再交付。 */ }
        };
        signal?.addEventListener('abort', cancel, {once: true});
        try {
            handle = GM_xmlhttpRequest({...options,
                onload: finish(options.onload), onerror: finish(options.onerror),
                ontimeout: finish(options.ontimeout || options.onerror),
                onabort: finish(options.onabort || options.onerror)
            });
            if (signal?.aborted) handle?.abort();
            return handle;
        } catch (error) {
            signal?.removeEventListener('abort', cancel);
            throw error;
        }
    }

    // 终态等待与队列共同撤销；状态补查每项只保留一个在途请求。
    function waitForUserscriptDownload(manager, artworkId, timeoutMs, signal) {
        return new Promise((resolve, reject) => {
            if (signal.aborted) { resolve(null); return; }
            let resolved = false;
            const requestedBase = serverBase;
            let polling = false;
            let timer = null;
            let pollTimer = null;

            const finish = (data, error) => {
                if (resolved) return;
                resolved = true;
                clearTimeout(timer);
                clearInterval(pollTimer);
                signal.removeEventListener('abort', cancel);
                manager.sse.close(String(artworkId));
                if (error) reject(error);
                else resolve(data);
            };

            const targetChanged = () => {
                if (requestedBase === serverBase) return false;
                finish(null, new Error(UserscriptDownloadOptions.text('unavailable')));
                return true;
            };
            const cancel = () => finish(null);
            signal.addEventListener('abort', cancel, {once: true});
            timer = setTimeout(() => finish(null), timeoutMs);

            // 每5秒轮询一次，防止 SSE 事件丢失导致任务卡死
            pollTimer = setInterval(async () => {
                if (resolved) {
                    clearInterval(pollTimer);
                    return;
                }
                if (targetChanged() || polling) return;
                polling = true;
                try {
                    const status = await Api.getDownloadStatus(String(artworkId), signal);
                    if (!targetChanged() && status && (status.completed || status.failed)) finish(status);
                } catch (error) {
                    if (error?.code === 'AUTH_REQUIRED') finish(null, error);
                } finally {
                    polling = false;
                }
            }, 5000);

            const handler = (data) => {
                if (resolved || !data || targetChanged()) return;
                // 切换服务器后新领取的作品由补查观察，不消费旧批次连接的同名事件。
                if (manager.sse.url && manager.sse.url !== CONFIG.SSE_BASE) return;
                if (data.completed || data.failed || data.cancelled) {
                    finish(data);
                } else {
                    const q = manager.queue.find(x => x.id === String(artworkId));
                    if (q) {
                        if (data.downloadedCount !== undefined) q.downloadedCount = data.downloadedCount;
                        if (data.ugoiraProgress) q.ugoiraProgress = mergeUgoiraProgress(q.ugoiraProgress, data.ugoiraProgress);
                        if (data.imageProgress) q.imageProgress = data.imageProgress;
                        manager.saveToStorage();
                        manager.ui.renderQueue(manager.queue);
                        manager.ui.setCurrent(q);
                    }
                    clearTimeout(timer);
                    timer = setTimeout(() => finish(null), timeoutMs);
                }
            };
            manager.sse.addListener(String(artworkId), handler);
        });
    }
    // <<< SHARED:download-queue-runner.js
    // >>> SHARED:illust-exact-cancel.js
    /* Captures one illust descriptor publication for the lifetime of this page.
     * A stale page must fail closed instead of rebinding cancellation to a replacement.
     */
    function createIllustExactCancelClient(options) {
        const QUEUE_TYPE = 'illust';
        const MAX_WORK_KEY_LENGTH = 4096;
        const MAX_OWNER_ID_LENGTH = 512;
        const REQUEST_TIMEOUT_MS = 5000;
        const UUID_PATTERN = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;
        const settings = options || {};
        const request = settings.request;
        if (typeof request !== 'function') {
            throw new TypeError('userscript request function is required');
        }

        const capturedServerBase = normalizeServerBase(settings.initialServerBase);
        const currentServerBase = typeof settings.currentServerBase === 'function'
            ? settings.currentServerBase
            : () => settings.initialServerBase;
        const currentOwnerUuid = typeof settings.currentOwnerUuid === 'function'
            ? settings.currentOwnerUuid
            : () => null;
        const onFailure = typeof settings.onFailure === 'function'
            ? settings.onFailure
            : () => {};
        const publicationPromise = capturePublication();

        function normalizeServerBase(value) {
            return String(value == null ? '' : value).trim().replace(/\/+$/, '');
        }

        function text(value) {
            return value == null ? '' : String(value).trim();
        }

        function error(code, status) {
            const failure = new Error(code);
            failure.code = code;
            if (Number.isFinite(status)) failure.status = status;
            return failure;
        }

        function send(init) {
            return new Promise((resolve, reject) => {
                let settled = false;
                const complete = callback => value => {
                    if (settled) return;
                    settled = true;
                    callback(value);
                };
                const onload = complete(resolve);
                const onerror = complete(() => reject(error('QUEUE_CANCEL_NETWORK_ERROR')));
                const ontimeout = complete(() => reject(error('QUEUE_CANCEL_TIMEOUT')));
                try {
                    request(Object.assign({}, init, {onload, onerror, ontimeout}));
                } catch (requestError) {
                    if (!settled) {
                        settled = true;
                        reject(requestError);
                    }
                }
            });
        }

        function parsePayload(response) {
            try {
                return JSON.parse(response && typeof response.responseText === 'string'
                    ? response.responseText
                    : '');
            } catch (parseError) {
                return null;
            }
        }

        function successfulStatus(response) {
            const status = Number(response && response.status);
            return Number.isInteger(status) && status >= 200 && status < 300;
        }

        function selectPublication(payload) {
            const downloadTypes = payload && Array.isArray(payload.downloadTypes)
                ? payload.downloadTypes
                : [];
            const descriptor = downloadTypes.find(candidate =>
                candidate && text(candidate.type) === QUEUE_TYPE && candidate.cancelSupported === true);
            const owner = descriptor && descriptor.owner;
            const pluginId = text(owner && owner.pluginId);
            const packageId = text(owner && owner.packageId);
            const generation = Number(owner && owner.generation);
            const publicationId = Number(owner && owner.publicationId);
            if (!pluginId || pluginId.length > MAX_OWNER_ID_LENGTH
                || !packageId || packageId.length > MAX_OWNER_ID_LENGTH
                || !Number.isSafeInteger(generation) || generation < 0
                || !Number.isSafeInteger(publicationId) || publicationId <= 0) {
                return null;
            }
            return Object.freeze({pluginId, packageId, generation, publicationId});
        }

        function capturePublication() {
            if (!capturedServerBase) return Promise.resolve(null);
            return send({
                method: 'GET',
                url: capturedServerBase + '/api/download/extensions',
                headers: {'Accept': 'application/json'},
                timeout: REQUEST_TIMEOUT_MS
            }).then(response => {
                if (!successfulStatus(response)) return null;
                return selectPublication(parsePayload(response));
            }, () => null);
        }

        async function cancel(workKey) {
            try {
                const normalizedWorkKey = String(workKey == null ? '' : workKey);
                if (!normalizedWorkKey.trim() || normalizedWorkKey.length > MAX_WORK_KEY_LENGTH) {
                    throw error('QUEUE_CANCEL_REQUEST_INVALID');
                }
                const publication = await publicationPromise;
                if (!publication) {
                    throw error('QUEUE_CANCEL_DESCRIPTOR_UNAVAILABLE');
                }
                if (normalizeServerBase(currentServerBase()) !== capturedServerBase) {
                    throw error('QUEUE_CANCEL_DESCRIPTOR_STALE');
                }

                const headers = {
                    Origin: new URL(capturedServerBase).origin,
                    'Accept': 'application/json',
                    'Content-Type': 'application/json'
                };
                const ownerUuid = text(currentOwnerUuid());
                if (UUID_PATTERN.test(ownerUuid)) headers['X-User-UUID'] = ownerUuid;
                const response = await send({
                    method: 'POST',
                    url: capturedServerBase + '/api/download/queue/' + QUEUE_TYPE + '/cancel',
                    headers,
                    data: JSON.stringify({
                        workKey: normalizedWorkKey,
                        owner: publication
                    }),
                    timeout: REQUEST_TIMEOUT_MS
                });
                const payload = parsePayload(response);
                if (!successfulStatus(response) || !payload || payload.success !== true) {
                    const responseCode = text(payload && payload.code);
                    throw error(responseCode || 'QUEUE_CANCEL_FAILED', Number(response && response.status));
                }
                return true;
            } catch (failure) {
                try {
                    onFailure(failure);
                } catch (callbackError) {
                    // A presentation failure must not turn a rejected cancellation into success.
                }
                return false;
            }
        }

        return Object.freeze({cancel});
    }
    // <<< SHARED:illust-exact-cancel.js
    const illustExactCancelClient = createIllustExactCancelClient({
        initialServerBase: serverBase,
        currentServerBase: () => serverBase,
        currentOwnerUuid: () => userUUID,
        request: GM_xmlhttpRequest,
        onFailure: () => alert(t(
            'page.alert.cancel-failed',
            '取消失败：下载类型信息可能不可用或已过期，请刷新页面后重试。'))
    });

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
        [/^已达到下载限额$/, () => t('page.status.quota-exceeded', '已达到下载限额')],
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
        [/^失败 - 达到限额$/, () => t('page.msg.failed-quota', '失败 - 达到限额')],
        [/^下载完成，正在打包$/, () => t('page.archive.packing-after-complete', '下载完成，正在打包')],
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

    function checkLoginStatus() {
        return new Promise((resolve) => {
            GM_xmlhttpRequest({
                method: 'GET',
                url: serverBase + '/api/download/status/0',
                timeout: 5000,
                onload: (res) => {
                    if (res.status === 401) {
                        handleUnauthorized();
                        resolve(false);
                    } else resolve(true);
                },
                onerror: () => resolve(true),
                ontimeout: () => resolve(true)
            });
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

    function formatImageDownloadProgressHtml(progress, status) {
        if (!progress || ['completed', 'failed', 'skipped'].includes(status)) return '';
        const imageText = progress.imageNumber && progress.totalImages
            ? t('common.image-download.index', '第 {current}/{total} 张', {
                current: progress.imageNumber,
                total: progress.totalImages
            })
            : '';
        const bytesText = progress.totalBytes > 0
            ? `${formatBytes(progress.downloadedBytes || 0)} / ${formatBytes(progress.totalBytes)}`
            : formatBytes(progress.downloadedBytes || 0);
        const valueText = [imageText, bytesText].filter(Boolean).join(' · ');
        return miniProgressHtml(
            t('common.image-download.label', '图片下载'),
            valueText,
            progress.progress,
            progress.status === 'failed' ? '#dc3545' : '#0ea5e9'
        );
    }

    function formatUgoiraProgressHtml(progress, itemStatus) {
        if (!progress || itemStatus === 'completed' || progress.status === 'completed') return '';
        const phase = String(progress.phase || '');
        const status = String(progress.status || '');
        const parts = [];

        const hasZip = phase === 'zip' || phase === 'extract' || phase === 'ffmpeg'
            || progress.zipDownloadedBytes !== undefined || progress.zipProgress !== undefined;
        if (hasZip) {
            const zipBytes = progress.zipTotalBytes > 0
                ? `${formatBytes(progress.zipDownloadedBytes || 0)} / ${formatBytes(progress.zipTotalBytes)}`
                : formatBytes(progress.zipDownloadedBytes || 0);
            parts.push(miniProgressHtml(
                t('common.ugoira.zip', '动图压缩包'),
                zipBytes,
                progress.zipProgress,
                '#0ea5e9'
            ));
        }

        const hasFfmpeg = phase === 'ffmpeg' || progress.ffmpegProgress !== undefined || status === 'completed';
        if (hasFfmpeg) {
            const timeText = progress.ffmpegDurationMs > 0
                ? `${formatDurationMs(progress.ffmpegOutTimeMs || 0)} / ${formatDurationMs(progress.ffmpegDurationMs)}`
                : '';
            parts.push(miniProgressHtml(
                t('common.ugoira.ffmpeg', 'ffmpeg 转换'),
                timeText,
                progress.ffmpegProgress,
                status === 'failed' ? '#dc3545' : '#6610f2'
            ));
        }

        if (phase === 'extract') {
            const extracted = progress.totalFrames > 0
                ? t('common.ugoira.extracting-count', '正在解压帧 {current}/{total}', {
                    current: progress.extractedFrames || 0,
                    total: progress.totalFrames
                })
                : t('common.ugoira.extracting', '正在解压帧');
            parts.push(`<div style="font-size:10px;color:var(--pixiv-panel-muted, #666);margin-top:4px;">${escapeHtml(extracted)}</div>`);
        } else if (status === 'failed') {
            parts.push(`<div style="font-size:10px;color:var(--pixiv-panel-danger, #dc3545);margin-top:4px;">${escapeHtml(t('common.ugoira.failed', '动图处理失败'))}</div>`);
        }

        return parts.length ? `<div>${parts.join('')}</div>` : '';
    }

    function renderQueueDescHtml(q, fallbackText, statusColorFn) {
        const fallbackColor = statusColorFn(q.status);
        if (Array.isArray(q.lastMessageParts) && q.lastMessageParts.length) {
            return q.lastMessageParts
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
            const m = a.href.match(/\/novel\/show\.php\?[^#]*\bid=(\d+)/);
            if (m && !seen.has(m[1])) {
                seen.add(m[1]);
                ids.push(m[1]);
            }
        });
        return ids;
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

    function fetchPixivCsrfToken(signal) {
        if (_pixivCsrfToken) return Promise.resolve(_pixivCsrfToken);
        return new Promise((resolve, reject) => {
            requestUserscriptQueue({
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
            }, signal);
        });
    }

    async function _pixivBookmark(url, payload, signal) {
        let token;
        try {
            token = await fetchPixivCsrfToken(signal);
            signal?.throwIfAborted();
        } catch (e) {
            return {status: 'failed', message: e && e.message ? e.message : 'csrf failed'};
        }
        return new Promise((resolve) => {
            requestUserscriptQueue({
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
            }, signal);
        });
    }

    function pixivBookmarkArtwork(artworkId, signal) {
        return _pixivBookmark('https://www.pixiv.net/ajax/illusts/bookmarks/add', {
            illust_id: String(artworkId),
            restrict: 0,
            comment: '',
            tags: []
        }, signal);
    }

    function pixivBookmarkNovel(novelId, signal) {
        return _pixivBookmark('https://www.pixiv.net/ajax/novels/bookmarks/add', {
            novel_id: String(novelId),
            restrict: 0,
            comment: '',
            tags: []
        }, signal);
    }


    /* ========== API 封装 ========== */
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
    const Api = {
        checkBackend(signal) {
            return new Promise(resolve => {
                requestUserscriptQueue({
                    method: 'GET', url: CONFIG.STATUS_URL, timeout: 2000,
                    onload: (res) => resolve(res.status === 200),
                    onerror: () => resolve(false), ontimeout: () => resolve(false)
                }, signal);
            });
        },
        getArtworkMeta(artworkId, signal) {
            return new Promise((resolve, reject) => {
                requestUserscriptQueue({
                    method: 'GET',
                    url: `https://www.pixiv.net/ajax/illust/${artworkId}`,
                    headers: {Referer: 'https://www.pixiv.net/'},
                    onload: (res) => {
                        try {
                            const data = JSON.parse(res.responseText);
                            if (data.error) reject(new Error(data.message || 'pixiv ajax error'));
                            else resolve(data.body);
                        } catch (e) {
                            reject(e);
                        }
                    },
                    onerror: reject
                }, signal);
            });
        },
        getArtworkPages(artworkId, signal) {
            return new Promise((resolve, reject) => {
                requestUserscriptQueue({
                    method: 'GET',
                    url: `https://www.pixiv.net/ajax/illust/${artworkId}/pages`,
                    headers: {Referer: 'https://www.pixiv.net/'},
                    onload: (res) => {
                        try {
                            const data = JSON.parse(res.responseText);
                            if (data.error) reject(new Error(data.message || 'pixiv ajax error'));
                            else resolve((data.body || []).map(p => p.urls.original));
                        } catch (e) {
                            reject(e);
                        }
                    },
                    onerror: reject
                }, signal);
            });
        },
        getUgoiraMeta(artworkId, signal) {
            return new Promise((resolve, reject) => {
                requestUserscriptQueue({
                    method: 'GET',
                    url: `https://www.pixiv.net/ajax/illust/${artworkId}/ugoira_meta`,
                    headers: {Referer: 'https://www.pixiv.net/'},
                    onload: (res) => {
                        try {
                            const data = JSON.parse(res.responseText);
                            if (data.error) reject(new Error(data.message || 'pixiv ajax error'));
                            else resolve(data.body);
                        } catch (e) {
                            reject(e);
                        }
                    },
                    onerror: reject
                }, signal);
            });
        },
        getRelatedArtworks(artworkId, limit = 18) {
            return new Promise((resolve, reject) => {
                GM_xmlhttpRequest({
                    method: 'GET',
                    url: `https://www.pixiv.net/ajax/illust/${artworkId}/recommend/init?limit=${limit}`,
                    headers: {Referer: `https://www.pixiv.net/artworks/${artworkId}`},
                    onload: (res) => {
                        try {
                            const data = JSON.parse(res.responseText);
                            if (data.error) reject(new Error(data.message || 'pixiv ajax error'));
                            else resolve(data.body);
                        } catch (e) {
                            reject(e);
                        }
                    },
                    onerror: reject
                });
            });
        },
        // 同一下载批次复用系列查询，批次结束或清空后释放。
        _seriesMetaPromises: new Map(),
        getSeriesEnrichment(seriesId, signal) {
            const sid = Number(seriesId);
            if (!Number.isFinite(sid) || sid <= 0) return Promise.resolve(null);
            if (this._seriesMetaPromises.has(sid)) return this._seriesMetaPromises.get(sid);
            const p = new Promise((resolve) => {
                requestUserscriptQueue({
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
                        } catch (_) {
                            resolve(null);
                        }
                    },
                    onerror: () => resolve(null)
                }, signal);
            });
            this._seriesMetaPromises.set(sid, p);
            return p;
        },
        async sendDownloadRequest(artworkId, imageUrls, title, authorId, authorName, xRestrict, isAi, ugoiraData, delayMs, bookmark, description, tags, seriesInfo, rawMetaJson, signal) {
            const requestedBase = serverBase;
            // bookmark 参数保留以维持调用方签名，但永远不传给后端：bookmark 由脚本侧
            // pixivBookmarkArtwork 直连 Pixiv 完成（document.cookie 取不到 HttpOnly PHPSESSID，
            // 后端代理 bookmark 必然失败）。
            const parsedAuthorId = Number.parseInt(String(authorId ?? ''), 10);
            const other = {
                userDownload: false,
                authorId: Number.isFinite(parsedAuthorId) ? parsedAuthorId : null,
                authorName: authorName || null,
                xRestrict: Number(xRestrict) || 0,
                isAi: !!isAi,
                delayMs: delayMs || 0,
                bookmark: false,
                description: description ?? null,
                tags: Array.isArray(tags) && tags.length ? tags : null
            };
            if (seriesInfo && seriesInfo.seriesId) {
                other.seriesId = Number(seriesInfo.seriesId);
                other.seriesOrder = Number(seriesInfo.seriesOrder ?? 0);
                other.seriesTitle = seriesInfo.seriesTitle || null;
                const enrich = await this.getSeriesEnrichment(seriesInfo.seriesId, signal);
                signal?.throwIfAborted();
                if (enrich) {
                    if (enrich.caption) other.seriesDescription = enrich.caption;
                    if (enrich.coverUrl) other.seriesCoverUrl = enrich.coverUrl;
                }
            }
            if (rawMetaJson) other.rawMetaJson = rawMetaJson;
            Object.assign(other, await UserscriptDownloadOptions.other('illust'));
            signal?.throwIfAborted();
            if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));
            return new Promise((resolve, reject) => {
                if (ugoiraData) {
                    other.isUgoira = true;
                    other.ugoiraZipUrl = ugoiraData.zipUrl;
                    other.ugoiraDelays = ugoiraData.delays;
                }
                const payload = {
                    artworkId: parseInt(artworkId),
                    imageUrls,
                    title,
                    referer: 'https://www.pixiv.net/',
                    // bookmark 已迁到脚本端，后端不再需要用户 Pixiv cookie；pximg 下图只看 Referer。
                    cookie: null,
                    other
                };
                const headers = {Origin: new URL(serverBase).origin, 'Content-Type': 'application/json'};
                if (userUUID) headers['X-User-UUID'] = userUUID;
                requestUserscriptQueue({
                    method: 'POST', url: CONFIG.BACKEND_URL, headers, data: JSON.stringify(payload),
                    onload: (res) => {
                        if (requestedBase !== serverBase) { reject(new Error(UserscriptDownloadOptions.text('unavailable'))); return; }
                        if (signal?.aborted) { reject(signal.reason); return; }
                        if (res.status === 401) {
                            handleUnauthorized();
                            reject(Object.assign(new Error(t('page.err.need-login', '需要登录')), {code: 'AUTH_REQUIRED'}));
                            return;
                        }
                        try {
                            const data = JSON.parse(res.responseText);
                            if (!data || typeof data !== 'object' || Array.isArray(data)) {
                                reject(new Error(t('page.err.backend-failed', '后端返回失败')));
                            } else if (res.status === 429 && data.quotaExceeded) {
                                const err = new Error('quota_exceeded');
                                err.quotaData = data;
                                reject(err);
                            } else if (res.status === 200) {
                                resolve(data);
                            } else {
                                reject(new Error(data.message || t('page.err.backend-failed', '后端返回失败')));
                            }
                        } catch (e) {
                            reject(e);
                        }
                    },
                    onerror: reject
                }, signal);
            });
        },
        getDownloadStatus(artworkId, signal) {
            const requestedBase = serverBase;
            return new Promise((resolve, reject) => {
                requestUserscriptQueue({
                    method: 'GET', url: `${CONFIG.STATUS_URL}/${artworkId}`,
                    onload: (res) => {
                        if (requestedBase !== serverBase) { reject(new Error(UserscriptDownloadOptions.text('unavailable'))); return; }
                        if (signal?.aborted) { reject(signal.reason); return; }
                        if (res.status === 401) {
                            handleUnauthorized();
                            reject(Object.assign(new Error(t('page.err.need-login', '需要登录')), {code: 'AUTH_REQUIRED'}));
                            return;
                        }
                        try {
                            resolve(JSON.parse(res.responseText));
                        } catch (e) {
                            reject(e);
                        }
                    },
                    onerror: reject
                }, signal);
            });
        },
        cancelDownload(artworkId) {
            return illustExactCancelClient.cancel(artworkId);
        },
        clearQueue(url = CONFIG.CLEAR_QUEUE_URL, uuid = userUUID) {
            // 强制清除后端队列并终止所有正在进行的下载（多人模式下后端仅终止当前 owner 的任务）
            const headers = {Origin: new URL(url).origin};
            if (uuid) headers['X-User-UUID'] = uuid;
            return new Promise((resolve) => {
                GM_xmlhttpRequest({
                    method: 'POST', url, headers,
                    onload: () => resolve(true), onerror: () => resolve(false)
                });
            });
        },
        // 三态判重：null = 未下载；{deleted:false} = 已下载；{deleted:true} = 已下载但被画廊删除（软删除）
        checkDownloaded(artworkId, verifyFiles = false, signal) {
            return new Promise((resolve, reject) => {
                const query = verifyFiles ? '?verifyFiles=true' : '';
                const fail = () => reject(new Error(t('page.err.backend-failed', '后端请求失败')));
                requestUserscriptQueue({
                    method: 'GET', url: `${serverBase}/api/downloaded/${artworkId}${query}`,
                    onload: (res) => {
                        if (res.status === 400) { resolve(null); return; }
                        if (res.status !== 200) { fail(); return; }
                        try {
                            const data = JSON.parse(res.responseText);
                            if (!data.artworkId) { fail(); return; }
                            resolve({deleted: !!data.deleted});
                        } catch { fail(); }
                    },
                    onerror: fail, ontimeout: fail
                }, signal);
            });
        },

        getNovelMeta(novelId, signal) {
            const requestedBase = serverBase;
            // 直连 Pixiv：GM_xmlhttpRequest 会带上浏览器的登录 Cookie（含 HttpOnly 的
            // PHPSESSID），从而能取到受限 / R18 小说的完整 meta（含正文 content）。
            // 不要走后端代理 + document.cookie —— document.cookie 取不到 HttpOnly 会话
            // Cookie，导致后端以匿名身份请求 Pixiv，受限小说被隐藏或元信息缺失。
            return new Promise((resolve, reject) => {
                requestUserscriptQueue({
                    method: 'GET',
                    url: `https://www.pixiv.net/ajax/novel/${encodeURIComponent(novelId)}?lang=zh`,
                    headers: {Referer: 'https://www.pixiv.net/'},
                    onload: async (res) => {
                        try {
                            const data = JSON.parse(res.responseText);
                            if (data && data.error) {
                                reject(new Error(data.message || 'pixiv novel meta error'));
                                return;
                            }
                            if (res.status < 200 || res.status >= 300) {
                                reject(new Error('meta HTTP ' + res.status));
                                return;
                            }
                            const meta = buildNovelMetaFromPixivBody(novelId, data.body || {});
                            signal?.throwIfAborted();
                            if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));
                            meta.fetchToken = await NovelBrowserImport.importResponse(requestedBase, novelId, res.responseText, signal);
                            if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));
                            resolve(meta);
                        } catch (e) {
                            reject(e);
                        }
                    },
                    onerror: reject
                }, signal);
            });
        },
        // 三态判重：null = 未下载；{deleted:false} = 已下载；{deleted:true} = 已下载但被画廊删除（软删除）
        checkNovelDownloaded(novelId, signal) {
            return new Promise((resolve, reject) => {
                const fail = () => reject(new Error(t('page.err.backend-failed', '后端请求失败')));
                requestUserscriptQueue({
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
                }, signal);
            });
        },
        sendNovelDownloadRequest(body, signal) {
            const requestedBase = serverBase;
            return new Promise((resolve, reject) => {
                const headers = {Origin: new URL(serverBase).origin, 'Content-Type': 'application/json'};
                if (userUUID) headers['X-User-UUID'] = userUUID;
                requestUserscriptQueue({
                    method: 'POST',
                    url: `${serverBase}/api/novel/download`,
                    headers,
                    data: JSON.stringify(body),
                    onload: (res) => {
                        if (requestedBase !== serverBase) { reject(new Error(UserscriptDownloadOptions.text('unavailable'))); return; }
                        if (signal?.aborted) { reject(signal.reason); return; }
                        let data = null;
                        try {
                            data = JSON.parse(res.responseText);
                        } catch (_) {
                        }
                        if (res.status === 401) {
                            handleUnauthorized();
                            reject(Object.assign(new Error(t('page.err.need-login', '需要登录')), {code: 'AUTH_REQUIRED'}));
                        } else if (!data || typeof data !== 'object' || Array.isArray(data)) {
                            reject(new Error(t('page.err.backend-failed', '后端返回失败')));
                        } else if (res.status === 429 && data.quotaExceeded) {
                            const err = new Error('quota_exceeded');
                            err.quotaData = data;
                            reject(err);
                        } else if (res.status === 200) {
                            resolve(data);
                        } else {
                            reject(new Error(data.message || t('page.err.backend-failed', '后端返回失败')));
                        }
                    },
                    onerror: reject
                }, signal);
            });
        },
        getNovelStatus(novelId, signal) {
            const requestedBase = serverBase;
            return new Promise((resolve, reject) => {
                requestUserscriptQueue({
                    method: 'GET',
                    url: `${serverBase}/api/novel/status/${encodeURIComponent(novelId)}`,
                    onload: (res) => {
                        if (requestedBase !== serverBase) { reject(new Error(UserscriptDownloadOptions.text('unavailable'))); return; }
                        try {
                            resolve(JSON.parse(res.responseText));
                        } catch (e) {
                            reject(e);
                        }
                    },
                    onerror: reject
                }, signal);
            });
        },
        initQuota() {
            const headers = {Origin: new URL(serverBase).origin, 'Content-Type': 'application/json'};
            if (userUUID) headers['X-User-UUID'] = userUUID;
            return new Promise((resolve) => {
                GM_xmlhttpRequest({
                    method: 'POST', url: CONFIG.QUOTA_INIT_URL, headers,
                    onload: (res) => {
                        try {
                            const data = JSON.parse(res.responseText);
                            if (data.uuid) {
                                userUUID = data.uuid;
                                GM_setValue(CONFIG.KEY_USER_UUID, userUUID);
                            }
                            resolve(data);
                        } catch {
                            resolve({});
                        }
                    },
                    onerror: () => resolve({}), ontimeout: () => resolve({})
                });
            });
        },
    };

    // >>> SHARED:sse-manager.js
    /* ========== SSE 管理器（共享单连接版：所有作品复用同一条聚合 SSE，按 artworkId 路由） ========== */
    function _sseLogT(key, fallback, vars) {
        if (typeof t !== 'undefined') return t(key, fallback, vars);
        return fallback || key;
    }

    class SSEManager {
        constructor() {
            this.handle = null;
            this.reader = null;
            this.connected = false;
            this.connecting = false;
            this.batchActive = false;
            this.listeners = new Map();        // artworkId -> [fn]
            this.connectionId = null;
            this.closing = false;
            this._buffer = '';
            this._reconnectTimer = null;
            this._connection = null;
        }

        // 共享连接由批量任务生命周期统一开关。
        openShared() {
            if (this.closing) this._cleanup();
            if (!this.batchActive) {
                this.url = CONFIG.SSE_BASE;
                this.closeUrl = CONFIG.SSE_CLOSE_BASE;
                this.uuid = userUUID;
            }
            this.batchActive = true;
            this.closing = false;
            this._ensureConnection();
        }

        close(artworkId) {
            this.listeners.delete(String(artworkId));
        }

        closeAll() {
            this.batchActive = false;
            this.listeners.clear();
            this._closeNow();
        }

        addListener(artworkId, fn) {
            const key = String(artworkId);
            if (!this.listeners.has(key)) this.listeners.set(key, []);
            this.listeners.get(key).push(fn);
        }

        _ensureConnection() {
            if (this.connected || this.connecting) return;
            this._openConnection();
        }

        _openConnection() {
            const connection = this._connection = Symbol();
            this.connecting = true;
            this.closing = false;
            this._buffer = '';
            const headers = {};
            if (this.uuid) headers['X-User-UUID'] = this.uuid;
            try {
                const handle = GM_xmlhttpRequest({
                    method: 'GET',
                    url: this.url, // 聚合端点：不带 artworkId
                    headers,
                    responseType: 'stream',
                    onloadstart: (res) => {
                        if (this._connection !== connection) return;
                        this.connecting = false;
                        this.connected = true;
                        const stream = res.response;
                        if (!stream || typeof stream.getReader !== 'function') {
                            console.warn(_sseLogT('log.sse.no-readable-stream', 'SSE: ReadableStream 不可用，将依赖轮询兜底'));
                            return;
                        }
                        this._readStream(stream, connection);
                    },
                    onerror: (err) => {
                        if (this._connection !== connection) return;
                        console.error(_sseLogT('log.sse.connection-error', 'SSE connection error'), err);
                        this._cleanup();
                        this._scheduleReconnect();
                    },
                    ontimeout: () => {
                        if (this._connection !== connection) return;
                        this._cleanup();
                        this._scheduleReconnect();
                    }
                });
                if (this._connection === connection) this.handle = handle;
                else handle.abort();
            } catch (err) {
                if (this._connection !== connection) return;
                console.error(_sseLogT('log.sse.open-failed', 'SSE open failed'), err);
                this._cleanup();
                this._scheduleReconnect();
            }
        }

        _readStream(stream, connection) {
            const reader = this.reader = stream.getReader();
            const decoder = new TextDecoder();
            const pump = () => {
                reader.read().then(({done, value}) => {
                    if (this._connection !== connection) return;
                    if (done) {
                        const shouldReconnect = !this.closing;
                        this._cleanup();
                        if (shouldReconnect) this._scheduleReconnect();
                        return;
                    }
                    const chunk = decoder.decode(value, {stream: true});
                    this._buffer += chunk;
                    const parts = this._buffer.split('\n\n');
                    this._buffer = parts.pop(); // 最后一段可能不完整，留作缓冲
                    for (const part of parts) {
                        if (!part.trim()) continue;
                        this._processEvent(part);
                        if (this._connection !== connection) return;
                    }
                    pump();
                }).catch(() => {
                    if (this._connection !== connection) return;
                    const shouldReconnect = !this.closing;
                    this._cleanup();
                    if (shouldReconnect) this._scheduleReconnect();
                });
            };
            pump();
        }

        _processEvent(rawEvent) {
            let eventName = '';
            const dataLines = [];
            for (const line of rawEvent.split('\n')) {
                if (line.startsWith('event:')) eventName = line.substring(6).trim();
                else if (line.startsWith('data:')) dataLines.push(line.substring(5));
            }
            if (eventName === 'aggregated-ready') {
                this.connectionId = dataLines.join('\n').trim() || null;
                return;
            }
            if (eventName === 'sse-closing') {
                this.closing = true;
                this._cleanup();
                return;
            }
            if (eventName !== 'download-status' || dataLines.length === 0) return;
            try {
                const parsed = JSON.parse(dataLines.join('\n'));
                const aid = parsed && parsed.artworkId !== undefined && parsed.artworkId !== null
                    ? String(parsed.artworkId) : null;
                if (!aid) return;
                const fns = this.listeners.get(aid);
                if (fns) fns.forEach(fn => fn(parsed));
            } catch (e) { /* 握手 / 心跳等非 download-status JSON 忽略 */
            }
        }

        _scheduleReconnect() {
            if (this.closing) return;
            if (!this.batchActive) return;
            if (this._reconnectTimer) return;
            this._reconnectTimer = setTimeout(() => {
                this._reconnectTimer = null;
                if (this.batchActive && !this.connected && !this.connecting) {
                    this._openConnection();
                }
            }, 2000);
        }

        _closeNow() {
            if (this._reconnectTimer) {
                clearTimeout(this._reconnectTimer);
                this._reconnectTimer = null;
            }
            if (!this.connected && !this.connecting && !this.handle && !this.reader) {
                this.connectionId = null;
                this.closing = false;
                return;
            }
            this.closing = true;
            const connectionId = this.connectionId;
            this.connectionId = null;
            if (connectionId) this._notifyAggregatedClose(connectionId);
            const connection = this._connection;
            setTimeout(() => {
                if (this._connection === connection && this.closing) this._cleanup();
            }, 1000);
        }

        _notifyAggregatedClose(connectionId) {
            const headers = {};
            if (this.uuid) headers['X-User-UUID'] = this.uuid;
            try {
                headers.Origin = new URL(this.closeUrl).origin;
                GM_xmlhttpRequest({
                    method: 'POST',
                    url: `${this.closeUrl}/${encodeURIComponent(connectionId)}`,
                    headers,
                    timeout: 2000,
                    onload: () => {
                    },
                    onerror: () => {
                    },
                    ontimeout: () => {
                    }
                });
            } catch (e) {
            }
        }

        _cleanup() {
            // 取消与中止也会触发回调，先撤销连接身份和资源引用。
            this._connection = null;
            const reader = this.reader, handle = this.handle;
            this.reader = null;
            this.handle = null;
            this.connected = false;
            this.connecting = false;
            this.connectionId = null;
            if (reader) {
                try {
                    reader.cancel().catch(() => {});
                } catch (e) {
                }
            }
            if (handle) {
                try {
                    handle.abort();
                } catch (e) {
                }
            }
            this._buffer = '';
            this.closing = false;
        }
    }
    // <<< SHARED:sse-manager.js
    /* ========== 下载管理器 ========== */
    class DownloadManager {
        constructor(ui) {
            this.ui = ui;
            this.queue = [];
            this._queueController = new AbortController();
            this.isRunning = false;
            this.isPaused = false;

            this.stopRequested = false;
            this.stats = {completed: 0, success: 0, failed: 0, active: 0, skipped: 0};
            this.sse = new SSEManager();
            this._quotaExceededHandled = false;
            this.globalSettings = {
                interval: GM_getValue(CONFIG.KEY_INTERVAL, CONFIG.DEFAULT_INTERVAL),
                intervalUnit: GM_getValue(CONFIG.KEY_INTERVAL_UNIT, 's') || 's',
                imageDelay: GM_getValue(CONFIG.KEY_IMAGE_DELAY, 0),
                imageDelayUnit: GM_getValue(CONFIG.KEY_IMAGE_DELAY_UNIT, 'ms') || 'ms',
                concurrent: GM_getValue(CONFIG.KEY_CONCURRENT, CONFIG.DEFAULT_CONCURRENT) || CONFIG.DEFAULT_CONCURRENT,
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

        loadFromStorage() {
            try {
                const raw = GM_getValue(CONFIG.STORAGE_KEY, null);
                if (!raw) return;
                const parsed = JSON.parse(raw);
                if (Array.isArray(parsed.queue)) {
                    this.queue = parsed.queue.map(q =>
                        q.status === 'downloading' ? {
                            ...q,
                            status: 'idle',
                            lastMessage: '刷新后重置',
                            lastMessageParts: null
                        } : q
                    );
                    this.isPaused = !!parsed.isPaused;
                    this.stats = parsed.stats || {completed: 0, success: 0, failed: 0, active: 0, skipped: 0};
                    this.updateStats();
                    this.ui.updateOverlays();
                }
            } catch {
                this.queue = [];
            }
        }

        saveToStorage() {
            try {
                GM_setValue(CONFIG.STORAGE_KEY, JSON.stringify({
                    queue: this.queue, isPaused: this.isPaused, stats: this.stats,
                    savedAt: new Date().toISOString()
                }));
            } catch {
            }
        }

        deleteStorage() {
            try {
                GM_deleteValue(CONFIG.STORAGE_KEY);
            } catch {
            }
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

        _parseMergeResponse(res) {
            try {
                return JSON.parse(res.responseText || '{}');
            } catch {
                return null;
            }
        }

        _reportMergeFailure(sid, message) {
            console.warn('[PageScrape] novel series merge failed', sid, message);
            if (this.ui) {
                this.ui.setStatus(t('page.msg.novel-series-merge-failed',
                    '小说系列合订本生成失败（系列 {id}）：{message}',
                    {id: sid, message}), 'error');
            }
        }

        _handleMergeResponse(sid, res) {
            if (res.status === 401) {
                handleUnauthorized();
                this._reportMergeFailure(sid, t('page.err.need-login', '需要登录'));
                return;
            }
            const data = this._parseMergeResponse(res);
            if (res.status >= 200 && res.status < 300 && data && data.success === true) {
                if (this.ui) {
                    this.ui.setStatus(t('page.msg.novel-series-merged',
                        '小说系列合订本已生成（系列 {id}）', {id: sid}), 'success');
                }
                return;
            }
            const message = data && data.message ? data.message : `HTTP ${res.status}`;
            this._reportMergeFailure(sid, message);
        }

        // 队列结束后，对已完成的小说按其所属系列各生成一次合订本
        _mergeFinishedNovelSeries() {
            if (!this.globalSettings.mergeNovelSeries) return;
            const signal = this._queueController.signal;
            const requestedBase = serverBase;
            const isCurrent = () => !signal.aborted && requestedBase === serverBase;
            const seriesIds = new Set();
            for (const q of this.queue) {
                if (q.kind === 'novel' && q.status === 'completed' && Number(q.seriesId) > 0) {
                    seriesIds.add(Number(q.seriesId));
                }
            }
            if (!seriesIds.size) return;
            const fmt = (this.globalSettings.mergeNovelFormat || 'epub').toLowerCase();
            for (const sid of seriesIds) {
                GM_xmlhttpRequest({
                    method: 'POST',
                    url: `${serverBase}/api/novel/series/${encodeURIComponent(sid)}/merge?format=${encodeURIComponent(fmt)}`,
                    headers: {Origin: new URL(serverBase).origin, 'X-User-UUID': userUUID || ''},
                    onload: (res) => { if (isCurrent()) this._handleMergeResponse(sid, res); },
                    onerror: () => isCurrent() && this._reportMergeFailure(
                        sid, t('page.err.backend-failed', '后端返回失败'))
                });
            }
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

        setInterval(val) {
            this.globalSettings.interval = Math.max(0, parseFloat(val) || 0);
            GM_setValue(CONFIG.KEY_INTERVAL, this.globalSettings.interval);
        }

        setIntervalUnit(unit) {
            this.globalSettings.intervalUnit = unit;
            GM_setValue(CONFIG.KEY_INTERVAL_UNIT, unit);
        }

        setImageDelay(val) {
            this.globalSettings.imageDelay = Math.max(0, parseFloat(val) || 0);
            GM_setValue(CONFIG.KEY_IMAGE_DELAY, this.globalSettings.imageDelay);
        }

        setImageDelayUnit(unit) {
            this.globalSettings.imageDelayUnit = unit;
            GM_setValue(CONFIG.KEY_IMAGE_DELAY_UNIT, unit);
        }

        setConcurrent(val) {
            let n = parseInt(val) || CONFIG.DEFAULT_CONCURRENT;
            if (n < 1) n = 1;
            this.globalSettings.concurrent = n;
            GM_setValue(CONFIG.KEY_CONCURRENT, n);
        }

        getIntervalMs() {
            const {interval, intervalUnit} = this.globalSettings;
            return intervalUnit === 's' ? Math.round(interval * 1000) : Math.round(interval);
        }

        getImageDelayMs() {
            const {imageDelay, imageDelayUnit} = this.globalSettings;
            return imageDelayUnit === 's' ? Math.round(imageDelay * 1000) : Math.round(imageDelay);
        }

        addItemsToQueue(idList, kind = 'illust') {
            const isNovel = kind === 'novel';
            const existingIds = new Set(this.queue.map(q => q.id));
            let added = 0;
            const newItems = [];
            for (const rawId of idList) {
                const nid = String(rawId);
                const qid = isNovel ? 'n' + nid : nid;
                if (!existingIds.has(qid)) {
                    newItems.push({
                        id: qid,
                        kind: isNovel ? 'novel' : 'illust',
                        novelId: isNovel ? nid : null,
                        title: `ID: ${nid}`,
                        url: isNovel
                            ? `https://www.pixiv.net/novel/show.php?id=${nid}`
                            : `https://www.pixiv.net/artworks/${nid}`,
                        status: 'idle', totalImages: 0, downloadedCount: 0,
                        startTime: null, endTime: null, lastMessage: '',
                        lastMessageParts: null,
                        bookmarkResult: null,
                        collectionResult: null,
                        ugoiraProgress: null,
                        imageProgress: null
                    });
                    added++;
                }
            }
            this.queue = [...this.queue, ...newItems];
            this.updateStats();
            this.saveToStorage();
            this.ui.renderQueue(this.queue);
            this.ui.updateOverlays();
            return added;
        }

        async start() {
            if (this.isRunning || this._starting || this._queueRun) return;
            if (this.queue.length === 0) {
                this.ui.setStatus('队列为空', 'error');
                return;
            }
            this._starting = true;
            const startingQueue = this.queue;
            const controller = this._queueController;
            const signal = controller.signal;
            let backendOk;
            try {
                await this._clearRequest;
                if (signal.aborted) return;
                backendOk = await Api.checkBackend(signal);
            } finally {
                if (this._queueController === controller) this._starting = false;
            }
            if (signal.aborted || startingQueue !== this.queue) return;
            if (!backendOk) {
                alert(t('page.alert.backend-unavailable', '后端服务不可用，如果您使用是非localhost地址，请遵循README说明替换 脚本头部 @connect YOUR_SERVER_HOST 为您的服务器地址'));
                return;
            }

            const intervalMs = this.getIntervalMs();
            const maxConcurrent = this.globalSettings.concurrent;

            this.queue.forEach(q => {
                if (['idle', 'failed', 'paused'].includes(q.status)) {
                    q.status = 'pending';
                    q.lastMessageParts = null;
                }
            });
            this.isRunning = true;
            this.isPaused = false;
            this.stopRequested = false;
            this._quotaExceededHandled = false;
            this.updateStats();
            this.ui.updateButtonsState(true, false);
            this.saveToStorage();
            this.ui.renderQueue(this.queue);
            this.ui.setStatus(`开始下载 (并发:${maxConcurrent}, 间隔:${intervalMs}ms)`, 'info');

            Api._seriesMetaPromises.clear();
            this.sse.openShared();
            try {
                this._queueRun = runUserscriptDownloadQueue(this, () => this.globalSettings.concurrent, signal);
                await this._queueRun;
            } finally {
                if (this._queueController === controller) {
                    this._queueRun = null;
                    this.sse.closeAll();
                    Api._seriesMetaPromises.clear();
                }
            }
            if (signal.aborted) return;

            this.isRunning = false;
            this.saveToStorage();
            this.ui.setStatus('批量下载结束', 'info');
            this.ui.updateButtonsState(false, false);
            this._mergeFinishedNovelSeries();

            const completed = this.queue.filter(q => q.status === 'completed').length;
            if (quotaInfo.enabled && completed > 0 && !this._quotaExceededHandled) {
                this._autoPackAfterQueue();
            }
        }

        async _autoPackAfterQueue() {
            const signal = this._queueController.signal;
            const requestedBase = serverBase;
            try {
                const data = await new Promise((resolve) => {
                    const headers = {Origin: new URL(serverBase).origin, 'Content-Type': 'application/json'};
                    if (userUUID) headers['X-User-UUID'] = userUUID;
                    GM_xmlhttpRequest({
                        method: 'POST', url: serverBase + '/api/quota/pack', headers,
                        onload: (res) => {
                            if (res.status === 204) {
                                resolve(null);
                                return;
                            }
                            try {
                                resolve(JSON.parse(res.responseText));
                            } catch {
                                resolve(null);
                            }
                        },
                        onerror: () => resolve(null), ontimeout: () => resolve(null)
                    });
                });
                if (signal.aborted || requestedBase !== serverBase) return;
                if (data && data.archiveToken) {
                    this.ui.setStatus('批量下载结束，正在打包文件...', 'info');
                    this.ui.showQuotaExceeded(data, '下载完成，正在打包');
                }
            } catch {
            }
        }

        _getNextPending() {
            const downloadingIds = new Set(this.queue.filter(q => q.status === 'downloading').map(q => q.id));
            const idx = this.queue.findIndex(q => q.status === 'pending' && !downloadingIds.has(q.id));
            if (idx === -1) return null;
            this.queue[idx].status = 'downloading';
            this.queue[idx].startTime = new Date().toISOString();
            this.saveToStorage();
            this.ui.renderQueue(this.queue);
            return {idx, item: this.queue[idx]};
        }

        // 下载成功后由脚本端直连 Pixiv 发 bookmark；失败仅记录到 item.bookmarkResult，
        // 不阻断下载完成流程。
        async _maybeBookmarkAfterDownload(item, kind, signal) {
            if (!this.globalSettings.bookmark) return;
            const id = kind === 'novel'
                ? (item.novelId || String(item.id).replace(/^n/, ''))
                : item.id;
            try {
                const fn = kind === 'novel' ? pixivBookmarkNovel : pixivBookmarkArtwork;
                signal.throwIfAborted();
                item.bookmarkResult = await fn(id, signal);
            } catch (e) {
                item.bookmarkResult = {status: 'failed', message: e && e.message ? e.message : 'bookmark error'};
            }
        }

        async _processNovel({item}, signal = this._queueController.signal) {
            if (signal.aborted) return;
            item.filterSkipped = false;
            item.translatePhase = null;
            item.lastMessageParts = null;
            item.bookmarkResult = null;
            item.collectionResult = null;
            item.ugoiraProgress = null;
            item.imageProgress = null;
            const novelId = item.novelId || String(item.id).replace(/^n/, '');
            item.lastMessage = '正在检查历史记录...';
            this.ui.renderQueue(this.queue);
            try {
                if (this.globalSettings.skipHistory) {
                    const downloaded = await Api.checkNovelDownloaded(novelId, signal);
                    if (signal.aborted) return;
                    // 软删除记录 + 允许重下：当作未下载继续走正常下载流程（落库后删除标记自动复位）
                    if (downloaded && !(downloaded.deleted && this.globalSettings.redownloadDeleted)) {
                        item.status = 'skipped';
                        item.lastMessage = downloaded.deleted ? '跳过 — 已经下载过，但被删除' : '跳过 — 历史记录中已存在';
                        item.endTime = new Date().toISOString();
                        this.updateStats();
                        this.saveToStorage();
                        this.ui.renderQueue(this.queue);
                        return;
                    }
                }

                item.lastMessage = '正在获取作品信息...';
                this.ui.setCurrent(item);
                this.ui.setStatus(`获取信息：${novelId}`, 'info');
                this.ui.renderQueue(this.queue);

                const requestedBase = serverBase;
                const meta = await Api.getNovelMeta(novelId, signal);
                if (signal.aborted) return;

                if (!UserscriptDownloadOptions.matches(meta, 'novel', this.globalSettings.r18Only)) {
                    item.status = 'skipped';
                    item.filterSkipped = true;
                    item.lastMessage = '';
                    item.endTime = new Date().toISOString();
                    this.updateStats();
                    this.saveToStorage();
                    this.ui.renderQueue(this.queue);
                    this.ui.setStatus(UserscriptDownloadOptions.text('filtered'), 'warning');
                    return;
                }

                item.title = meta.title || item.title;
                item.totalImages = 1;
                item.downloadedCount = 0;
                this.saveToStorage();
                this.ui.setStatus(`下载中：${item.title}`, 'info');
                this.ui.renderQueue(this.queue);

                const fmt = (this.globalSettings.novelFormat || 'txt').toLowerCase();
                if (meta.seriesId) item.seriesId = Number(meta.seriesId);
                const body = {
                    novelId: Number(novelId),
                    fetchToken: meta.fetchToken || null,
                    other: {
                        // bookmark 由脚本侧直连 Pixiv 完成（见 _maybeBookmarkAfterDownload），
                        // 永远不让后端代发 —— document.cookie 取不到 HttpOnly PHPSESSID。
                        bookmark: false,
                        ...await UserscriptDownloadOptions.other('novel'),
                        format: fmt
                    }
                };

                if (signal.aborted) return;
                if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));
                const dlData = await Api.sendNovelDownloadRequest(body, signal);
                if (signal.aborted) return;
                if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));
                if (dlData && dlData.alreadyDownloaded) {
                    item.status = 'skipped';
                    item.lastMessage = '跳过 — 已下载（服务器确认）';
                    item.endTime = new Date().toISOString();
                    this.updateStats();
                    this.saveToStorage();
                    this.ui.renderQueue(this.queue);
                    this.ui.setStatus(`跳过：${item.title}（已下载）`, 'info');
                    return;
                }

                item.lastMessage = '下载中，等待完成...';
                this.ui.renderQueue(this.queue);

                const start = Date.now();
                while (Date.now() - start < CONFIG.STATUS_TIMEOUT_MS) {
                    await this._sleep(800);
                    if (signal.aborted) return;
                    if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));
                    let status;
                    try {
                        status = await Api.getNovelStatus(novelId, signal);
                        if (signal.aborted) return;
                    } catch (_) {
                        if (signal.aborted) return;
                        continue;
                    }
                    if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));
                    if (status && status.completed) {
                        if (status.failed) {
                            item.status = 'failed';
                            item.lastMessage = `失败 — ${status.message || t('page.msg.backend-reported-failure', '后端报告失败')}`;
                            this.ui.setStatus(`失败：${item.title}`, 'error');
                        } else {
                            item.status = 'completed';
                            item.downloadedCount = 1;
                            if (body.other.autoTranslate) {
                                UserscriptNovelTranslation.watch(item, novelId,
                                    () => this.queue.includes(item) && item.status === 'completed',
                                    () => { this.saveToStorage(); this.ui.renderQueue(this.queue); });
                            }
                            item.collectionResult = status.collectionResult || null;
                            // 脚本端直连 Pixiv 完成 bookmark；item.bookmarkResult 在此填入。
                            await this._maybeBookmarkAfterDownload(item, 'novel', signal);
                            if (signal.aborted) return;
                            const baseMessage = t('page.msg.novel-completed', '完成');
                            item.lastMessage = appendPostDownloadOutcome(baseMessage, item);
                            item.lastMessageParts = buildPostDownloadMessageParts(baseMessage, 'success', item);
                            this.ui.setStatus(`完成：${item.title}`, 'success');
                            if (quotaInfo.enabled) {
                                quotaInfo.artworksUsed = Math.min(quotaInfo.maxArtworks, quotaInfo.artworksUsed + 1);
                                this.ui.updateQuotaBar(quotaInfo);
                            }
                        }
                        item.endTime = new Date().toISOString();
                        this.updateStats();
                        this.saveToStorage();
                        this.ui.renderQueue(this.queue);
                        return;
                    }
                    if (status && status.stage) {
                        const eTotal = Number(status.embeddedTotal || 0);
                        const eDone = Number(status.embeddedDone || 0);
                        if (status.stage === 'downloading-images' && eTotal > 0) {
                            item.lastMessage = t('page.msg.novel-stage-images',
                                '阶段：下载内嵌图片（{done}/{total}）', {done: eDone, total: eTotal});
                        } else {
                            item.lastMessage = t('page.msg.novel-stage', '阶段：{stage}',
                                {stage: novelStageLabel(status.stage)});
                        }
                        this.ui.renderQueue(this.queue);
                    }
                }
                item.status = 'failed';
                item.lastMessage = '失败 — 超时未收到完成状态';
                this.ui.setStatus(`失败：${item.title}`, 'error');
            } catch (e) {
                if (signal.aborted) return;
                if (e.code === 'AUTH_REQUIRED') {
                    item.status = 'failed';
                    item.lastMessage = '失败 - 需要登录';
                    this.queue.forEach(q => {
                        if (['pending', 'idle', 'paused'].includes(q.status)) {
                            q.status = 'failed';
                            q.lastMessage = '失败 - 需要登录';
                        }
                    });
                    this.stopRequested = true;
                    this.isRunning = false;
                    this.ui.setStatus('需要登录，已停止下载', 'error');
                } else if (e.message === 'quota_exceeded') {
                    item.status = 'failed';
                    item.lastMessage = '失败 - 达到限额';
                    if (!this._quotaExceededHandled) {
                        this._quotaExceededHandled = true;
                        this.queue.forEach(q => {
                            if (['pending', 'idle', 'paused'].includes(q.status)) {
                                q.status = 'failed';
                                q.lastMessage = '失败 - 达到限额';
                            }
                        });
                        this.stopRequested = true;
                        this.isRunning = false;
                        this.ui.setStatus('已达到下载限额', 'error');
                        if (e.quotaData) {
                            this.ui.showQuotaExceeded(e.quotaData);
                        }
                    }
                } else {
                    item.status = 'failed';
                    item.lastMessage = `失败 — ${e.message}`;
                    this.ui.setStatus(`错误：${item.title} - ${item.lastMessage}`, 'error');
                }
            } finally {
                if (!signal.aborted) {
                    item.endTime = item.endTime || new Date().toISOString();
                    this.updateStats();
                    this.saveToStorage();
                    this.ui.renderQueue(this.queue);
                    this.ui.setCurrent(null);
                }
            }
        }

        async _processSingle({item}, signal = this._queueController.signal) {
            if (signal.aborted) return;
            if (item.kind === 'novel') {
                return this._processNovel({item}, signal);
            }
            item.filterSkipped = false;
            item.translatePhase = null;
            item.lastMessageParts = null;
            item.bookmarkResult = null;
            item.collectionResult = null;
            item.ugoiraProgress = null;
            item.imageProgress = null;
            item.lastMessage = '正在检查历史记录...';
            this.ui.renderQueue(this.queue);

            try {
                if (this.globalSettings.skipHistory) {
                    const downloaded = await Api.checkDownloaded(item.id, this.globalSettings.verifyHistoryFiles, signal);
                    if (signal.aborted) return;
                    // 软删除记录 + 允许重下：当作未下载继续走正常下载流程（落库后删除标记自动复位）
                    if (downloaded && !(downloaded.deleted && this.globalSettings.redownloadDeleted)) {
                        item.status = 'skipped';
                        item.lastMessage = downloaded.deleted ? '跳过 — 已经下载过，但被删除' : '跳过 — 历史记录中已存在';
                        item.endTime = new Date().toISOString();
                        this.updateStats();
                        this.saveToStorage();
                        this.ui.renderQueue(this.queue);
                        return;
                    }
                }

                item.lastMessage = '正在获取作品信息...';
                this.ui.setCurrent(item);
                this.ui.setStatus(`获取信息：${item.id}`, 'info');
                this.ui.renderQueue(this.queue);

                const meta = await Api.getArtworkMeta(item.id, signal);
                if (signal.aborted) return;
                const safeTitle = (meta && meta.illustTitle) ? meta.illustTitle : `Artwork ${item.id}`;
                item.title = safeTitle;
                this.saveToStorage();

                const authorId = meta?.userId ?? null;
                const authorName = meta?.userName || null;
                const xRestrict = Number(meta?.xRestrict ?? meta?.xrestrict ?? 0);
                const isAi = Number(meta?.aiType ?? 0) >= 2;
                const description = meta?.description ?? null;
                const tagsArr = meta && meta.tags && Array.isArray(meta.tags.tags) ? meta.tags.tags : [];
                const tags = tagsArr
                    .filter(t => t && t.tag)
                    .map(t => ({
                        name: String(t.tag),
                        translatedName: (t.translation && t.translation.en) ? String(t.translation.en) : null
                    }));
                // 系列导航：仅在 Pixiv 标注作品属于漫画系列时附带，封面/简介由 Api.getSeriesEnrichment 缓存查询。
                const nav = meta && meta.seriesNavData;
                const seriesInfo = (nav && Number(nav.seriesId) > 0) ? {
                    seriesId: Number(nav.seriesId),
                    seriesOrder: Number(nav.order || 0),
                    seriesTitle: nav.title || ''
                } : null;

                if (!UserscriptDownloadOptions.matches(meta, 'illust', this.globalSettings.r18Only)) {
                    item.status = 'skipped';
                    item.filterSkipped = true;
                    item.lastMessage = '';
                    item.endTime = new Date().toISOString();
                    this.updateStats();
                    this.saveToStorage();
                    this.ui.renderQueue(this.queue);
                    this.ui.setStatus(UserscriptDownloadOptions.text('filtered'), 'warning');
                    return;
                }

                let urls;
                let ugoiraData = null;

                if (meta && meta.illustType === 2) {
                    const ugoiraMeta = await Api.getUgoiraMeta(item.id, signal);
                    if (signal.aborted) return;
                    const zipSrc = ugoiraMeta.originalSrc || ugoiraMeta.src;
                    ugoiraData = {zipUrl: zipSrc, delays: ugoiraMeta.frames.map(f => f.delay)};
                    urls = [zipSrc];
                    item.totalImages = 1;
                } else if (meta && meta.pageCount === 1 && meta.urls && meta.urls.original) {
                    // 单页插画：meta 已带 original URL，无需再请求 /pages
                    urls = [meta.urls.original];
                    item.totalImages = 1;
                } else {
                    urls = await Api.getArtworkPages(item.id, signal);
                    if (signal.aborted) return;
                    if (!urls || !urls.length) throw new Error(t('page.err.no-image-url', '无图片URL'));
                    item.totalImages = urls.length;
                }

                item.lastMessage = '正在提交下载...';
                this.saveToStorage();
                this.ui.renderQueue(this.queue);
                this.ui.setStatus(`下载中：${item.title}`, 'info');

                const requestedBase = serverBase;
                const dlData = await Api.sendDownloadRequest(item.id, urls, item.title, authorId, authorName, xRestrict, isAi, ugoiraData, this.getImageDelayMs(), this.globalSettings.bookmark, description, tags, seriesInfo, buildForwardMetaJson(meta), signal);
                if (signal.aborted) return;
                if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));
                if (dlData && dlData.alreadyDownloaded) {
                    item.status = 'skipped';
                    item.lastMessage = '跳过 — 已下载（服务器确认）';
                    item.endTime = new Date().toISOString();
                    this.updateStats();
                    this.saveToStorage();
                    this.ui.renderQueue(this.queue);
                    this.ui.setStatus(`跳过：${item.title}（已下载）`, 'info');
                    return;
                }

                const ssePromise = waitForUserscriptDownload(this, item.id, CONFIG.STATUS_TIMEOUT_MS, signal);
                item.lastMessage = '下载中，等待完成...';
                this.ui.renderQueue(this.queue);
                const final = await ssePromise;
                if (signal.aborted) return;
                if (requestedBase !== serverBase) throw new Error(UserscriptDownloadOptions.text('unavailable'));

                if (final && final.completed) {
                    const dCount = final.downloadedCount !== undefined ? final.downloadedCount : item.totalImages;
                    item.downloadedCount = dCount;
                    item.collectionResult = final.collectionResult || null;
                    item.ugoiraProgress = mergeUgoiraProgress(item.ugoiraProgress, final.ugoiraProgress);
                    item.imageProgress = final.imageProgress || item.imageProgress || null;
                    if (dCount < item.totalImages) {
                        item.status = 'failed';
                        const baseMessage = `失败 — 仅 ${dCount}/${item.totalImages} 张已下载`;
                        item.lastMessage = appendPostDownloadOutcome(baseMessage, item);
                        item.lastMessageParts = buildPostDownloadMessageParts(baseMessage, 'error', item);
                        this.ui.setStatus(`失败：${item.title} (文件缺失)`, 'error');
                    } else {
                        item.status = 'completed';
                        // 脚本端直连 Pixiv 完成 bookmark；item.bookmarkResult 在此填入。
                        await this._maybeBookmarkAfterDownload(item, 'illust', signal);
                        if (signal.aborted) return;
                        const baseMessage = `已完成，共 ${dCount} 张`;
                        item.lastMessage = appendPostDownloadOutcome(baseMessage, item);
                        item.lastMessageParts = buildPostDownloadMessageParts(baseMessage, 'success', item);
                        this.ui.setStatus(`完成：${item.title}`, 'success');
                        if (quotaInfo.enabled) {
                            quotaInfo.artworksUsed = Math.min(quotaInfo.maxArtworks, quotaInfo.artworksUsed + 1);
                            this.ui.updateQuotaBar(quotaInfo);
                        }
                    }
                } else if (final && final.failed) {
                    item.ugoiraProgress = mergeUgoiraProgress(item.ugoiraProgress, final.ugoiraProgress);
                    item.imageProgress = final.imageProgress || item.imageProgress || null;
                    item.status = 'failed';
                    item.lastMessage = `失败 — ${final.message || t('page.msg.backend-reported-failure', '后端报告失败')}`;
                    this.ui.setStatus(`失败：${item.title}`, 'error');
                } else {
                    try {
                        const check = await Api.getDownloadStatus(item.id, signal);
                        if (signal.aborted) return;
                        if (check && check.completed) {
                            const dCount = check.downloadedCount !== undefined ? check.downloadedCount : 0;
                            item.downloadedCount = dCount;
                            item.collectionResult = check.collectionResult || null;
                            item.ugoiraProgress = mergeUgoiraProgress(item.ugoiraProgress, check.ugoiraProgress);
                            item.imageProgress = check.imageProgress || item.imageProgress || null;
                            if (dCount < item.totalImages) {
                                item.status = 'failed';
                                const baseMessage = `失败 — 文件缺失 (${dCount}/${item.totalImages})`;
                                item.lastMessage = appendPostDownloadOutcome(baseMessage, item);
                                item.lastMessageParts = buildPostDownloadMessageParts(baseMessage, 'error', item);
                            } else {
                                item.status = 'completed';
                                // 脚本端直连 Pixiv 完成 bookmark；item.bookmarkResult 在此填入。
                                await this._maybeBookmarkAfterDownload(item, 'illust', signal);
                                if (signal.aborted) return;
                                const baseMessage = `已完成（确认），共 ${dCount} 张`;
                                item.lastMessage = appendPostDownloadOutcome(baseMessage, item);
                                item.lastMessageParts = buildPostDownloadMessageParts(baseMessage, 'success', item);
                            }
                        } else {
                            item.status = 'failed';
                            item.lastMessage = '失败 — 超时未收到完成状态';
                        }
                    } catch {
                        item.status = 'failed';
                        item.lastMessage = '失败 — 状态查询异常';
                    }
                }

            } catch (e) {
                if (signal.aborted) return;
                if (e.code === 'AUTH_REQUIRED') {
                    item.status = 'failed';
                    item.lastMessage = '失败 - 需要登录';
                    this.queue.forEach(q => {
                        if (['pending', 'idle', 'paused'].includes(q.status)) {
                            q.status = 'failed';
                            q.lastMessage = '失败 - 需要登录';
                        }
                    });
                    this.stopRequested = true;
                    this.isRunning = false;
                    this.ui.setStatus('需要登录，已停止下载', 'error');
                } else if (e.message === 'quota_exceeded') {
                    item.status = 'failed';
                    item.lastMessage = '失败 - 达到限额';
                    if (!this._quotaExceededHandled) {
                        this._quotaExceededHandled = true;
                        this.queue.forEach(q => {
                            if (['pending', 'idle', 'paused'].includes(q.status)) {
                                q.status = 'failed';
                                q.lastMessage = '失败 - 达到限额';
                            }
                        });
                        this.stopRequested = true;
                        this.isRunning = false;
                        this.ui.setStatus('已达到下载限额', 'error');
                        if (e.quotaData) this.ui.showQuotaExceeded(e.quotaData);
                    }
                } else {
                    item.status = 'failed';
                    item.lastMessage = `失败 — ${e.message || String(e)}`;
                    this.ui.setStatus(`错误：${item.title} - ${item.lastMessage}`, 'error');
                }
            } finally {
                if (!signal.aborted) {
                    try {
                        this.sse.close(item.id);
                    } catch (e) {
                    }
                    item.endTime = item.endTime || new Date().toISOString();
                    this.updateStats();
                    this.saveToStorage();
                    this.ui.renderQueue(this.queue);
                    this.ui.setCurrent(null);
                }
            }
        }

        pause() {
            if (!this.isRunning) return;
            this.isPaused = true;
            this.queue.forEach(q => {
                if (q.status === 'pending') q.status = 'paused';
            });
            this.saveToStorage();
            const activeCount = this.queue.filter(q => q.status === 'downloading').length;
            this.ui.updateButtonsState(true, true);
            this.ui.setStatus(activeCount > 0 ? `正在暂停... (等待 ${activeCount} 个当前任务完成)` : '已暂停', 'warning');
        }

        resume() {
            if (!this.isRunning) {
                this.start();
                return;
            }
            this.isPaused = false;
            this.queue.forEach(q => {
                if (q.status === 'paused') q.status = 'pending';
            });
            this.saveToStorage();
            this.ui.updateButtonsState(true, false);
            this.ui.setStatus('继续下载', 'info');
        }

        stopAndClear() {
            this.stopRequested = true;
            this.isRunning = false;
            this.isPaused = false;
            this.sse.closeAll();
            this._queueController.abort();
            Api._seriesMetaPromises.clear();
            this._queueController = new AbortController();
            this._starting = false;
            this._queueRun = null;
            const clearUrl = CONFIG.CLEAR_QUEUE_URL, clearUuid = userUUID;
            this._clearRequest = Promise.resolve(this._clearRequest)
                .then(() => Api.clearQueue(clearUrl, clearUuid)).catch(() => {});
            this.queue = [];
            this.stats = {completed: 0, success: 0, failed: 0, active: 0, skipped: 0};
            this.ui.updateStats(this.stats);
            this.ui.setCurrent(null);
            this.deleteStorage();
            this.ui.renderQueue(this.queue);
            this.ui.updateButtonsState(false, false);
            this.ui.setStatus('已强制清除队列', 'info');
            this.ui.updateOverlays();
        }

        updateStats() {
            this.stats.success = this.queue.filter(q => q.status === 'completed').length;
            this.stats.failed = this.queue.filter(q => q.status === 'failed').length;
            this.stats.skipped = this.queue.filter(q => q.status === 'skipped').length;
            this.stats.active = this.queue.filter(q => q.status === 'downloading').length;
            this.ui.updateStats(this.stats);
        }

        removeFromQueue(id) {
            const idx = this.queue.findIndex(q => q.id === String(id));
            if (idx === -1) return false;
            if (this.queue[idx].status === 'downloading') return false;
            this.queue.splice(idx, 1);
            this.updateStats();
            this.saveToStorage();
            this.ui.renderQueue(this.queue);
            this.ui.updateOverlays();
            return true;
        }

        _sleep(ms) {
            return new Promise(r => setTimeout(r, ms));
        }
    }

    /* ========== UI ========== */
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
    class UI {
        constructor() {
            this.root = null;
            this.elements = {};
            this._collapsed = false;
            this.archiveMonitor = new UserscriptArchiveMonitor();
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
                innerText: t('common.stats.summary', '队列: {pending} | 成功: {success} | 失败: {failed} | 进行中: {active} | 跳过: {skipped}', {
                    pending: 0,
                    success: 0,
                    failed: 0,
                    active: 0,
                    skipped: 0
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

            const quotaBar = $el('div', {
                id: 'pixiv-page-quota-bar',
                style: {
                    display: 'none',
                    marginBottom: '10px',
                    padding: '6px 8px',
                    background: 'var(--pixiv-panel-surface, #f8f9fa)',
                    borderRadius: '5px',
                    fontSize: '11px',
                    color: 'var(--pixiv-panel-text, #555)'
                }
            });

            const archiveCard = $el('div', {
                id: 'pixiv-page-archive-card',
                style: {
                    display: 'none',
                    marginBottom: '10px',
                    padding: '10px',
                    background: 'var(--pixiv-panel-warning-bg, #fff8e1)',
                    border: '2px solid #ffc107',
                    borderRadius: '5px',
                    fontSize: '12px'
                }
            });

            container.appendChild(titleRow);
            container.appendChild(status);
            container.appendChild(stats);
            container.appendChild(settings);
            mountUserscriptDownloadOptions(container, GM_getValue(CONFIG.KEY_R18_ONLY, false));
            container.appendChild(buttonContainer);
            container.appendChild(quotaBar);
            container.appendChild(archiveCard);
            container.appendChild(currentDownload);
            container.appendChild(queueContainer);
            document.body.appendChild(container);
            this.root = container;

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
            bindChange(this.elements.interval, (e) => this.manager && this.manager.setInterval(e.target.value));
            bindChange(this.elements.imageDelay, (e) => this.manager && this.manager.setImageDelay(e.target.value));
            bindChange(this.elements.concurrent, (e) => this.manager && this.manager.setConcurrent(e.target.value));
            this.elements.serverUrl.addEventListener('change', (e) => {
                serverBase = e.target.value.trim().replace(/\/$/, '') || DEFAULT_SERVER;
                GM_setValue(KEY_SERVER_URL, serverBase);
            });

            // Unit toggle: interval
            this.elements.intervalUnitBtn.addEventListener('click', () => {
                if (!this.manager) return;
                const cur = parseFloat(this.elements.interval.value) || 0;
                const curUnit = this.manager.globalSettings.intervalUnit;
                if (curUnit === 's') {
                    this.manager.setIntervalUnit('ms');
                    this.elements.interval.value = Math.round(cur * 1000);
                    this.elements.intervalUnitBtn.textContent = 'ms';
                } else {
                    this.manager.setIntervalUnit('s');
                    this.elements.interval.value = +(cur / 1000).toFixed(3);
                    this.elements.intervalUnitBtn.textContent = 's';
                }
                this.manager.setInterval(this.elements.interval.value);
            });

            // Unit toggle: image delay
            this.elements.imageDelayUnitBtn.addEventListener('click', () => {
                if (!this.manager) return;
                const cur = parseFloat(this.elements.imageDelay.value) || 0;
                const curUnit = this.manager.globalSettings.imageDelayUnit;
                if (curUnit === 's') {
                    this.manager.setImageDelayUnit('ms');
                    this.elements.imageDelay.value = Math.round(cur * 1000);
                    this.elements.imageDelayUnitBtn.textContent = 'ms';
                } else {
                    this.manager.setImageDelayUnit('s');
                    this.elements.imageDelay.value = +(cur / 1000).toFixed(3);
                    this.elements.imageDelayUnitBtn.textContent = 's';
                }
                this.manager.setImageDelay(this.elements.imageDelay.value);
            });
        }

        bindManager(manager) {
            this.manager = manager;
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
            this.elements.interval.value = s.interval;
            this.elements.intervalUnitBtn.textContent = s.intervalUnit || 's';
            this.elements.imageDelay.value = s.imageDelay ?? 0;
            this.elements.imageDelayUnitBtn.textContent = s.imageDelayUnit || 'ms';
            this.elements.concurrent.value = s.concurrent;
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

        handleScrape() {
            const isNovel = this.manager.globalSettings.pageKind === 'novel';
            if (isNovel) {
                const ids = scrapePageNovelIds();
                if (ids.length === 0) {
                    this.setStatus('当前页面未找到小说链接', 'warning');
                    return;
                }
                const added = this.manager.addItemsToQueue(ids, 'novel');
                this.setStatus(`抓取完成：页面共 ${ids.length} 篇小说，新增 ${added} 篇到队列`, 'success');
                return;
            }
            const ids = scrapePageArtworkIds();
            if (ids.length === 0) {
                this.setStatus('当前页面未找到任何作品链接', 'warning');
                return;
            }
            const added = this.manager.addItemsToQueue(ids, 'illust');
            this.setStatus(`抓取完成：页面共 ${ids.length} 个作品，新增 ${added} 个到队列`, 'success');
        }

        handleScrapeCurrent() {
            const m = location.pathname.match(/\/artworks\/(\d+)/);
            if (!m) {
                this.setStatus('当前不在单作品页面', 'warning');
                return;
            }
            const id = m[1];
            const added = this.manager.addItemsToQueue([id]);
            if (added > 0) this.setStatus(`已将当前作品 ${id} 加入队列`, 'success');
            else this.setStatus(`作品 ${id} 已在队列中`, 'warning');
        }

        async handleScrapeRelated() {
            const m = location.pathname.match(/\/artworks\/(\d+)/);
            if (!m) {
                this.setStatus('当前不在单作品页面', 'warning');
                return;
            }
            const currentId = m[1];
            const signal = this.manager._queueController.signal;
            this.setStatus('正在获取相关作品...', 'info');
            try {
                const body = await Api.getRelatedArtworks(currentId);
                if (signal.aborted) return;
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
                const added = this.manager.addItemsToQueue(ids);
                this.setStatus(`相关作品：共 ${ids.length} 个，新增 ${added} 个到队列`, 'success');
            } catch (e) {
                if (signal.aborted) return;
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

        handleRetry() {
            if (!this.manager) return;
            const failed = this.manager.queue.filter(q => q.status === 'failed');
            if (!failed.length) {
                alert(t('page.alert.no-failed', '当前没有失败的作品！'));
                return;
            }
            failed.forEach(q => {
                q.status = 'pending';
                q.lastMessage = '';
                q.lastMessageParts = null;
                q.bookmarkResult = null;
                q.collectionResult = null;
                q.ugoiraProgress = null;
                q.imageProgress = null;
                q.startTime = null;
                q.endTime = null;
            });
            this.manager.saveToStorage();
            this.renderQueue(this.manager.queue);
            this.handleStart();
        }

        handleClear() {
            if (confirm(t('page.confirm.clear', '确认强制清除队列？此操作会强制停止并删除所有相关下载任务（包括正在下载中的作品，无论已下载多少），被终止的下载不会被记录，且无法恢复。'))) this.manager && this.manager.stopAndClear();
        }

        handleExport() {
            if (!this.manager || !this.manager.queue.length) {
                alert(t('page.alert.queue-empty-export', '队列为空，无内容可导出'));
                return;
            }
            const lines = this.manager.queue.map(item => `${item.kind === 'novel' ? 'https://www.pixiv.net/novel/show.php?id=' + (item.novelId || String(item.id).replace(/^n/, '')) : 'https://www.pixiv.net/artworks/' + item.id} | ${item.title}`);
            this._downloadTxt(lines.join('\n'), 'pixiv_page_all_list.txt');
            this.setStatus(`已导出 ${lines.length} 个作品`, 'success');
        }

        handleExportFailed() {
            if (!this.manager) return;
            const items = this.manager.queue.filter(q => q.status !== 'completed');
            if (!items.length) {
                alert(t('page.alert.no-undownloaded', '没有未下载的作品'));
                return;
            }
            const lines = items.map(item => `${item.kind === 'novel' ? 'https://www.pixiv.net/novel/show.php?id=' + (item.novelId || String(item.id).replace(/^n/, '')) : 'https://www.pixiv.net/artworks/' + item.id} | ${item.title}`);
            this._downloadTxt(lines.join('\n'), 'pixiv_page_undownloaded_list.txt');
            this.setStatus(`已导出 ${lines.length} 个未下载作品`, 'success');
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
            node.innerHTML = `<div style="font-weight: bold; margin-bottom: 5px;">${t('common.queue.label', '下载队列:')}</div>`;
            if (!queue || queue.length === 0) {
                node.innerHTML += `<div style="color: var(--pixiv-panel-muted, #666); text-align: center;">${t('common.queue.empty', '队列为空')}</div>`;
                return;
            }
            for (const q of queue) {
                const item = $el('div', {
                    style: {
                        padding: '5px',
                        marginBottom: '3px',
                        background: 'var(--pixiv-panel-bg, white)',
                        fontSize: '10px',
                        borderLeft: `3px solid ${this._colorByStatus(q.status)}`
                    }
                });
                const desc = translateStatusText(q.lastMessage || this._statusText(q.status));
                const descHtml = q.filterSkipped
                    ? escapeHtml(UserscriptDownloadOptions.text('filtered'))
                    : renderQueueDescHtml(q, desc, (s) => this._colorByStatus(s));
                const translationHtml = q.translatePhase
                    ? `<div>${escapeHtml(UserscriptNovelTranslation.label(q))}</div>` : '';
                const detailProgress = formatImageDownloadProgressHtml(q.imageProgress, q.status)
                    + formatUgoiraProgressHtml(q.ugoiraProgress, q.status);
                const canRemove = q.status !== 'downloading';
                const removeBtn = canRemove
                    ? `<button data-remove-id="${q.id}" title="${t('common.action.remove', '从队列移除')}" style="background:none;border:none;color:var(--pixiv-panel-muted, #aaa);cursor:pointer;font-size:11px;padding:1px 2px;line-height:1;">✕</button>`
                    : '';
                const isNovel = q.kind === 'novel';
                const nid = isNovel ? (q.novelId || String(q.id).replace(/^n/, '')) : q.id;
                const linkHref = isNovel
                    ? `https://www.pixiv.net/novel/show.php?id=${nid}`
                    : `https://www.pixiv.net/artworks/${q.id}`;
                const linkBtn = `<a href="${linkHref}" target="_blank" title="${t('common.action.open-artwork', '打开作品页面')}" style="color:var(--pixiv-panel-info, #007bff);font-size:11px;padding:1px 2px;text-decoration:none;line-height:1;">🔗</a>`;
                const novelTag = isNovel
                    ? `<span style="background:#0d9488;color:white;border-radius:3px;padding:0 4px;font-size:9px;margin-left:3px;vertical-align:middle;">📕 ${escapeHtml(t('page.novel.tag', '小说'))}</span>`
                    : '';
                const idLabel = isNovel ? `${nid} (Novel)` : q.id;
                item.innerHTML = `<div style="display:flex;justify-content:space-between;align-items:center;"><strong style="flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;margin-right:4px;">${escapeHtml(q.title || 'ID: ' + q.id)}${novelTag}</strong><span style="display:flex;gap:1px;flex-shrink:0;">${linkBtn}${removeBtn}</span></div><div>ID: ${idLabel} | ${descHtml}</div>${translationHtml}${this._progressHtml(q)}${detailProgress}`;
                node.appendChild(item);
            }
            node.onclick = (e) => {
                const btn = e.target.closest('[data-remove-id]');
                if (btn) {
                    e.stopPropagation();
                    this.manager.removeFromQueue(btn.dataset.removeId);
                }
            };
        }

        _progressHtml(q, isMain = false) {
            if (q.totalImages <= 0) return '';
            const pct = Math.min(Math.round(((q.downloadedCount || 0) / q.totalImages) * 100), 100);
            return `<div style="margin-top:3px;"><div style="display:flex;justify-content:space-between;font-size:9px;margin-bottom:2px;"><span>${isMain ? t('common.progress.current', '已下载 {count} / {total}', {
                count: q.downloadedCount || 0,
                total: q.totalImages
            }) : t('common.progress.downloaded', '已下载: {count}/{total}', {
                count: q.downloadedCount || 0,
                total: q.totalImages
            })}</span><span>${pct}%</span></div><div style="width:100%;height:${isMain ? 6 : 4}px;background:var(--pixiv-panel-line, #e0e0e0);border-radius:2px;overflow:hidden;"><div style="height:100%;background:${isMain ? '#17a2b8' : '#007bff'};width:${pct}%;transition:width 0.3s;"></div></div></div>`;
        }

        setCurrent(item) {
            const c = this.elements.currentDownload;
            if (!item) {
                c.innerHTML = `<strong>${t('common.current.label', '当前下载:')}</strong> ${t('common.current.none', '无')}`;
                return;
            }
            const detailProgress = formatImageDownloadProgressHtml(item.imageProgress, item.status)
                + formatUgoiraProgressHtml(item.ugoiraProgress, item.status);
            c.innerHTML = `<strong>${t('common.current.label', '当前下载:')}</strong> ${escapeHtml(item.title)} (ID: ${item.id})${this._progressHtml(item, true)}${detailProgress}`;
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
            const pending = this.manager.queue.filter(q => ['pending', 'paused', 'idle'].includes(q.status)).length;
            this.elements.stats.textContent = t('common.stats.summary', '队列: {pending} | 成功: {success} | 失败: {failed} | 进行中: {active} | 跳过: {skipped}', {
                pending: pending,
                success: stats.success,
                failed: stats.failed,
                active: stats.active,
                skipped: stats.skipped
            });
        }

        updateButtonsState(isRunning, isPaused) {
            this.elements.startBtn.disabled = isRunning;
            this.elements.pauseBtn.disabled = !isRunning;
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
            }[status] || status;
        }

        // ---- 配额 UI ----

        updateQuotaBar(info) {
            const bar = document.getElementById('pixiv-page-quota-bar');
            if (!bar || !info || !info.enabled) return;
            const pct = Math.min(100, Math.round(info.artworksUsed / info.maxArtworks * 100));
            const color = pct >= 90 ? '#dc3545' : pct >= 70 ? '#ffc107' : '#28a745';
            const resetTxt = info.resetSeconds > 0 ? t('common.quota.reset', ' | 重置剩余：{time}', {time: this._fmtSeconds(info.resetSeconds)}) : '';
            bar.style.display = 'block';
            bar.innerHTML = `<div style="display:flex;align-items:center;gap:6px;"><span style="white-space:nowrap;">${t('common.quota.summary', '配额：{used}/{max} 个作品', {
                used: info.artworksUsed,
                max: info.maxArtworks
            })}</span><div style="flex:1;height:5px;background:var(--pixiv-panel-line, #e0e0e0);border-radius:3px;overflow:hidden;"><div style="height:100%;width:${pct}%;background:${color};border-radius:3px;"></div></div><span style="white-space:nowrap;color:var(--pixiv-panel-muted, #888);font-size:10px;">${pct}%${resetTxt}</span></div>`;
        }

        showQuotaExceeded(data, title = '已达到下载限额') {
            this.archiveMonitor.stop();
            const card = document.getElementById('pixiv-page-archive-card');
            if (!card) return;
            card.style.display = 'block';
            card.innerHTML = `<div style="font-weight:bold;color:var(--pixiv-panel-warning, #856404);margin-bottom:6px;">${translateStatusText(title)}</div><div id="pixiv-page-ac-status" style="font-size:11px;color:var(--pixiv-panel-muted, #666);">${t('common.archive.preparing', '正在打包已下载文件，请稍候...')}</div><div id="pixiv-page-ac-dl" style="display:none;margin-top:6px;"></div><div id="pixiv-page-ac-expired" style="display:none;color:var(--pixiv-panel-danger, #dc3545);font-weight:bold;">${t('common.archive.expired', '下载链接已过期')}</div>`;
            this._watchArchive(data.archiveToken, data.archiveExpireSeconds ?? 3600, false);
        }

        restoreArchiveCard(token, expireSec, ready) {
            this.archiveMonitor.stop();
            const card = document.getElementById('pixiv-page-archive-card');
            if (!card) return;
            card.style.display = 'block';
            card.innerHTML = `<div style="font-weight:bold;color:var(--pixiv-panel-warning, #856404);margin-bottom:6px;">${t('common.archive.restore-title', '已有未下载的压缩包')}</div><div id="pixiv-page-ac-status" style="font-size:11px;color:var(--pixiv-panel-muted, #666);"></div><div id="pixiv-page-ac-dl" style="display:none;margin-top:6px;"></div><div id="pixiv-page-ac-expired" style="display:none;color:var(--pixiv-panel-danger, #dc3545);font-weight:bold;">${t('common.archive.expired', '下载链接已过期')}</div>`;
            if (ready) this._watchArchive(token, expireSec, true);
            else {
                document.getElementById('pixiv-page-ac-status').textContent = t('common.archive.preparing', '正在打包已下载文件，请稍候...');
                this._watchArchive(token, expireSec, false);
            }
        }

        _watchArchive(token, expireSec, ready) {
            this.archiveMonitor.watch(token, expireSec, ready, (status, currentToken, base) => {
                const statusEl = document.getElementById('pixiv-page-ac-status');
                const expired = document.getElementById('pixiv-page-ac-expired');
                const download = document.getElementById('pixiv-page-ac-dl');
                if (status === 'ready') this._activateArchiveDl(currentToken, base);
                else if (status === 'expired') {
                    if (expired) expired.style.display = 'block';
                    if (download) download.style.display = 'none';
                    if (statusEl) statusEl.textContent = '';
                } else if (status === 'empty' && statusEl) {
                    statusEl.textContent = t('common.archive.empty', '暂无可打包文件');
                }
            }, remaining => {
                const countdown = document.getElementById('pixiv-page-ac-countdown');
                if (countdown) countdown.textContent = t('common.archive.validity', '有效期：{time}', {
                    time: this._fmtSeconds(remaining)
                });
            });
        }

        _activateArchiveDl(token, base) {
            const statusEl = document.getElementById('pixiv-page-ac-status');
            const dlEl = document.getElementById('pixiv-page-ac-dl');
            if (statusEl) statusEl.textContent = t('common.archive.ready', '压缩包已就绪：');
            if (dlEl) {
                dlEl.style.display = 'block';
                const filename = 'pixiv_download_' + token.substring(0, 8) + '.zip';
                dlEl.innerHTML = `<a href="${base}/api/archive/download/${token}" download="${filename}" style="display:inline-block;padding:5px 12px;background:#28a745;color:white;border-radius:4px;text-decoration:none;font-size:12px;font-weight:bold;">${t('common.archive.download-link', '下载压缩包')}</a><span id="pixiv-page-ac-countdown" style="font-size:10px;color:var(--pixiv-panel-muted, #888);margin-left:8px;"></span>`;
            }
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
            const queuedIds = new Set(this.manager.queue.map(q => q.id));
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
                if (!a.querySelector('img')) return; // 只标记缩略图链接，跳过标题链接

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
                    overlay.addEventListener('click', (e) => {
                        e.preventDefault();
                        e.stopPropagation();
                        const qid = overlay.dataset.queueId;
                        if (this.manager.queue.some(q => q.id === qid)) {
                            this.manager.removeFromQueue(qid);
                        } else {
                            this.manager.addItemsToQueue([overlay.dataset.rawId], overlay.dataset.kind);
                        }
                    });
                    container.appendChild(overlay);
                }
                if (queuedIds.has(queueId)) {
                    overlay.classList.add('pqo-checked');
                    overlay.classList.remove('pqo-unchecked');
                    overlay.title = t('page.overlay.remove', '已加入队列，点击移出');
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
            if (quotaInfo && quotaInfo.enabled) {
                ui.updateQuotaBar(quotaInfo);
            }
            ui._collapsed = !collapsed;
            ui.toggleCollapse();
        }
    });
    PixivUserscriptI18n.enrichFromBackend(serverBase);

    checkExternalServerNotice();

    // Load persisted queue
    manager.loadFromStorage();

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

    // Quota init
    let quotaResetTimer = null;

    function startQuotaResetCountdown() {
        clearInterval(quotaResetTimer);
        if (quotaInfo.resetSeconds <= 0) return;
        quotaResetTimer = setInterval(() => {
            if (quotaInfo.resetSeconds > 0) quotaInfo.resetSeconds--;
            ui.updateQuotaBar(quotaInfo);
            if (quotaInfo.resetSeconds <= 0) clearInterval(quotaResetTimer);
        }, 1000);
    }

    (async () => {
        const authed = await checkLoginStatus();
        if (!authed) {
            ui.setStatus('需要登录，请登录后刷新页面', 'error');
            return;
        }
        Api.initQuota().then(data => {
            if (!data.enabled) return;
            quotaInfo = {
                enabled: true,
                artworksUsed: data.artworksUsed || 0,
                maxArtworks: data.maxArtworks || 50,
                resetSeconds: data.resetSeconds || 0
            };
            ui.updateQuotaBar(quotaInfo);
            startQuotaResetCountdown();
            if (data.archive && data.archive.token) {
                ui.restoreArchiveCard(data.archive.token, data.archive.expireSeconds ?? 3600, data.archive.status === 'ready');
            }
        }).catch(() => {
        });
    })();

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
