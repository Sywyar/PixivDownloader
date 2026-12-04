// ==UserScript==
// @name         Pixiv User 批量下载器
// @namespace    http://tampermonkey.net/
// @version      2.2.3
// @updateURL    https://raw.githubusercontent.com/Sywyar/PixivDownloader/master/Pixiv%20User%20%E6%89%B9%E9%87%8F%E4%B8%8B%E8%BD%BD%E5%99%A8(User%20Batch).user.js
// @downloadURL  https://raw.githubusercontent.com/Sywyar/PixivDownloader/master/Pixiv%20User%20%E6%89%B9%E9%87%8F%E4%B8%8B%E8%BD%BD%E5%99%A8(User%20Batch).user.js
// @description  适配 Pixiv 用户页面，自动获取所有作品 ID，对接本地 Java 后端。
// @author       Rewritten by ChatGPT,Claude,Sywyar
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
        get CHECK_DOWNLOADED_URL() {
            return serverBase + '/api/downloaded';
        },
        get QUOTA_INIT_URL() {
            return serverBase + '/api/quota/init';
        },
        DEFAULT_INTERVAL: 2,
        DEFAULT_CONCURRENT: 1,
        STATUS_TIMEOUT_MS: 300000,

        // 全局持久化 Keys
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
        KEY_USER_KIND: 'pixiv_user_batch_kind'
    };

    // ====== 配额状态 ======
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
            'user.title': '🖼️ Pixiv User Batch Downloader',
            'user.fab.title': 'User Batch Downloader',
            'user.setting.interval': 'Artwork interval:',
            'user.setting.image-delay': 'Image delay:',
            'user.setting.concurrent': 'Max concurrency:',
            'user.setting.skip-history': 'Skip download history',
            'user.setting.r18-only': 'R18 only',
            'user.setting.verify-history-files': 'Verify saved directory',
            'user.setting.redownload-deleted': 'Allow re-downloading deleted works',
            'user.setting.bookmark': 'Auto-bookmark after download',
            'user.setting.server': 'Server URL:',
            'user.button.fetch-all': '📥 Fetch all artworks by this author',
            'user.button.fetch-new': '🆕 Fetch and download only new artworks',
            'user.button.start': '🚀 Start Batch Download',
            'user.button.retry': '🔁 Retry Failed Artworks',
            'user.button.export': '📤 Export Download List',
            'user.button.export-failed': '📋 Export Undownloaded List',
            'user.button.clear': '🗑️ Clear Queue',
            'user.title.user-id': '🖼️ User: {id}',
            'user.title.user-name': '🖼️ User: {name} ({id})',
            'user.alert.backend-unavailable': 'Backend is unavailable. If you use a non-localhost server, replace @connect YOUR_SERVER_HOST in the userscript header as described in README.',
            'user.alert.cancel-failed': 'Cancellation failed. The download type information may be unavailable or outdated. Refresh the page and try again.',
            'user.alert.no-user-id': 'User ID was not detected',
            'user.alert.no-failed': 'There are no failed artworks right now.',
            'user.alert.no-undownloaded': 'There are no undownloaded artworks.',
            'user.alert.queue-empty-export': 'Queue is empty. Nothing to export.',
            'user.confirm.clear': 'Force clear the queue? This force-stops and deletes all related download tasks (including the artwork currently downloading, no matter how much has been downloaded). Terminated downloads will not be recorded and cannot be undone.',
            'user.status.started': 'Batch download started ({concurrent} concurrent, {interval}ms interval)',
            'user.status.finished': 'Batch download finished',
            'user.status.finished-packing': 'Batch download finished. Preparing archive...',
            'user.status.fetching-meta': 'Fetching info: {id}',
            'user.status.downloading': 'Downloading: {title}',
            'user.status.skipped-existing': 'Skipped: {title} (already downloaded)',
            'user.status.failed-missing': 'Failed: {title} (missing files)',
            'user.status.completed': 'Completed: {title}',
            'user.status.failed': 'Failed: {title}',
            'user.status.need-login-stop': 'Login required. Download stopped',
            'user.status.quota-exceeded': 'Download limit reached',
            'user.status.error': 'Error: {title}',
            'user.status.pause-waiting': 'Pausing... waiting for {count} active task(s)',
            'user.status.paused': 'Paused',
            'user.status.resumed': 'Resumed',
            'user.status.cleared': 'Queue was force-cleared',
            'user.status.fetching-list': 'Fetching artwork list...',
            'user.status.no-artworks': 'This user has no artworks',
            'user.status.fetch-success': 'Fetched {total} artworks, {added} added',
            'user.status.fetch-failed': 'Failed to fetch artwork list: {message}',
            'user.status.exported-undownloaded': 'Exported {count} undownloaded artworks',
            'user.status.exported': 'Export succeeded',
            'user.status.need-login-refresh': 'Login required. Please log in and refresh the page',
            'user.menu.open': 'Force open the download panel',
            'user.msg.reset-on-refresh': 'Reset after refresh',
            'user.msg.checking-history': 'Checking download history...',
            'user.msg.skip-history-exists': 'Skipped — already in download history',
            'user.msg.skip-deleted': 'Skipped — downloaded before, but deleted',
            'user.msg.fetching-meta': 'Fetching artwork info...',
            'user.msg.skip-non-r18': 'Skipped — not R18 content',
            'user.msg.fetching-image-urls': 'Fetching image URLs...',
            'user.msg.skip-downloaded-confirmed': 'Skipped — already downloaded (server-confirmed)',
            'user.msg.downloading-wait': 'Downloading, waiting for completion...',
            'user.msg.failed-detail': 'Failed — {message}',
            'user.msg.backend-reported-failure': 'Backend reported failure',
            'user.msg.failed-timeout': 'Failed — timed out waiting for completion status',
            'user.msg.failed-need-login': 'Failed - login required',
            'user.msg.failed-quota': 'Failed - quota reached',
            'user.archive.packing-after-complete': 'Download complete, packaging',
            'user.err.need-login': 'Login required',
            'user.err.backend-failed': 'Backend request failed',
            'user.err.no-image-url': 'No image URL',
            'user.kind.illust': 'Illust+Manga+Ugoira',
            'user.kind.novel': 'Novels',
            'user.button.fetch-all-novel': '📥 Fetch all novels by this author',
            'user.button.fetch-new-novel': '🆕 Fetch and download only new novels',
            'user.status.no-novels': 'This user has no novels',
            'user.status.fetch-success-novel': 'Fetched {total} novels, {added} added',
            'user.novel.settings-title': '📕 Novel Settings',
            'user.novel.format-label': 'Novel format:',
            'user.novel.format-txt': 'Plain text (TXT)',
            'user.novel.format-html': 'Web page (HTML)',
            'user.novel.format-epub': 'eBook (EPUB)',
            'user.novel.merge-label': 'Consolidate series',
            'user.novel.merge-format-epub': 'eBook (EPUB, recommended)',
            'user.novel.merge-format-txt': 'Plain text (TXT)',
            'user.novel.merge-format-html': 'Web page (HTML)',
            'user.novel.merge-format-hint': 'EPUB recommended: embeds cover & inline images, builds a clickable Novel → Chapter multi-level table of contents, and carries title/author/synopsis so it shows on a reader bookshelf. TXT/HTML are plain-text / single-page fallbacks without images.',
            'user.novel.tag': 'Novel',
            'user.msg.novel-completed': 'Completed',
            'user.msg.novel-series-merged': 'Series consolidated file generated (series {id})',
            'user.msg.novel-series-merge-failed': 'Failed to generate series consolidated file (series {id}): {message}',
            'user.msg.novel-stage': 'Stage: {stage}',
            'user.msg.novel-stage-images': 'Stage: downloading inline images ({done}/{total})',
            'user.novel.stage.pending': 'Queued',
            'user.novel.stage.preparing': 'Preparing',
            'user.novel.stage.downloading-images': 'Downloading inline images',
            'user.novel.stage.writing': 'Generating file',
            'user.novel.stage.downloading-cover': 'Downloading cover',
            'user.novel.stage.saving': 'Saving',
            'user.novel.stage.bookmarking': 'Bookmarking',
            'user.novel.stage.collecting': 'Adding to collection',
            'user.novel.stage.completed': 'Completed',
            'user.novel.stage.cancelled': 'Cancelled'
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
            'common.progress.current': '已下载 {count} 张 / 共 {total} 张',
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
            'user.title': '🖼️ Pixiv User 批量下载器',
            'user.fab.title': 'User批量下载器',
            'user.setting.interval': '作品间隔:',
            'user.setting.image-delay': '图片间隔:',
            'user.setting.concurrent': '最大并发数:',
            'user.setting.skip-history': '跳过历史下载',
            'user.setting.r18-only': '仅下载R18作品',
            'user.setting.verify-history-files': '实际目录检测',
            'user.setting.redownload-deleted': '允许已删除的作品被重新下载',
            'user.setting.bookmark': '下载后自动收藏',
            'user.setting.server': '服务器地址:',
            'user.button.fetch-all': '📥 获取该画师所有作品',
            'user.button.fetch-new': '🆕 获取并仅下载新作品',
            'user.button.start': '🚀 开始批量下载',
            'user.button.retry': '🔁 重新下载失败的作品',
            'user.button.export': '📤 导出下载列表',
            'user.button.export-failed': '📋 导出未下载列表',
            'user.button.clear': '🗑️ 清除队列',
            'user.title.user-id': '🖼️ User: {id}',
            'user.title.user-name': '🖼️ User: {name}({id})',
            'user.alert.backend-unavailable': '后端服务不可用，如果您使用是非localhost地址，请遵循README说明替换 脚本头部 @connect YOUR_SERVER_HOST 为您的服务器地址',
            'user.alert.cancel-failed': '取消失败：下载类型信息可能不可用或已过期，请刷新页面后重试。',
            'user.alert.no-user-id': '未检测到用户ID',
            'user.alert.no-failed': '当前没有失败的作品！',
            'user.alert.no-undownloaded': '没有未下载的作品',
            'user.alert.queue-empty-export': '队列为空，无内容可导出',
            'user.confirm.clear': '确认强制清除队列？此操作会强制停止并删除所有相关下载任务（包括正在下载中的作品，无论已下载多少），被终止的下载不会被记录，且无法恢复。',
            'user.status.started': '开始下载 (并发:{concurrent}, 间隔:{interval}ms)',
            'user.status.finished': '批量下载结束',
            'user.status.finished-packing': '批量下载结束，正在打包文件...',
            'user.status.fetching-meta': '获取信息：{id}',
            'user.status.downloading': '下载中：{title}',
            'user.status.skipped-existing': '跳过：{title}（已下载）',
            'user.status.failed-missing': '失败：{title} (文件缺失)',
            'user.status.completed': '完成：{title}',
            'user.status.failed': '失败：{title}',
            'user.status.need-login-stop': '需要登录，已停止下载',
            'user.status.quota-exceeded': '已达到下载限额',
            'user.status.error': '错误：{title}',
            'user.status.pause-waiting': '正在暂停... (等待 {count} 个当前任务完成)',
            'user.status.paused': '已暂停',
            'user.status.resumed': '继续下载',
            'user.status.cleared': '已强制清除队列',
            'user.status.fetching-list': '正在获取作品列表...',
            'user.status.no-artworks': '该用户没有作品',
            'user.status.fetch-success': '获取成功：共 {total} 个作品，新增 {added} 个',
            'user.status.fetch-failed': '获取列表失败: {message}',
            'user.status.exported-undownloaded': '已导出 {count} 个未下载作品',
            'user.status.exported': '导出成功',
            'user.status.need-login-refresh': '需要登录，请登录后刷新页面',
            'user.menu.open': '强制打开下载面板',
            'user.msg.reset-on-refresh': '刷新后重置',
            'user.msg.checking-history': '正在检查历史记录...',
            'user.msg.skip-history-exists': '跳过 — 历史记录中已存在',
            'user.msg.skip-deleted': '跳过 — 已经下载过，但被删除',
            'user.msg.fetching-meta': '正在获取作品信息...',
            'user.msg.skip-non-r18': '跳过 — 非 R18 内容',
            'user.msg.fetching-image-urls': '正在获取图片地址...',
            'user.msg.skip-downloaded-confirmed': '跳过 — 已下载（服务器确认）',
            'user.msg.downloading-wait': '下载中，等待完成...',
            'user.msg.failed-detail': '失败 — {message}',
            'user.msg.backend-reported-failure': '后端报告失败',
            'user.msg.failed-timeout': '失败 — 超时未收到完成状态',
            'user.msg.failed-need-login': '失败 - 需要登录',
            'user.msg.failed-quota': '失败 - 达到限额',
            'user.archive.packing-after-complete': '下载完成，正在打包',
            'user.err.need-login': '需要登录',
            'user.err.backend-failed': '后端返回失败',
            'user.err.no-image-url': '无图片URL',
            'user.kind.illust': '插画+漫画+动图',
            'user.kind.novel': '小说',
            'user.button.fetch-all-novel': '📥 获取该画师所有小说',
            'user.button.fetch-new-novel': '🆕 获取并仅下载新小说',
            'user.status.no-novels': '该用户没有小说',
            'user.status.fetch-success-novel': '获取成功：共 {total} 篇小说，新增 {added} 篇',
            'user.novel.settings-title': '📕 小说设置',
            'user.novel.format-label': '小说格式:',
            'user.novel.format-txt': '纯文本（TXT）',
            'user.novel.format-html': '网页（HTML）',
            'user.novel.format-epub': '电子书（EPUB）',
            'user.novel.merge-label': '系列生成合订本',
            'user.novel.merge-format-epub': '电子书（EPUB，推荐）',
            'user.novel.merge-format-txt': '纯文本（TXT）',
            'user.novel.merge-format-html': '网页（HTML）',
            'user.novel.merge-format-hint': '推荐 EPUB：内嵌封面与插图、按「小说 → 章节」生成可跳转的多级目录、带书名/作者/简介等信息可在阅读器书架显示；TXT/HTML 为无插图的纯文本 / 单页备选。',
            'user.novel.tag': '小说',
            'user.msg.novel-completed': '完成',
            'user.msg.novel-series-merged': '小说系列合订本已生成（系列 {id}）',
            'user.msg.novel-series-merge-failed': '小说系列合订本生成失败（系列 {id}）：{message}',
            'user.msg.novel-stage': '阶段：{stage}',
            'user.msg.novel-stage-images': '阶段：下载内嵌图片（{done}/{total}）',
            'user.novel.stage.pending': '排队中',
            'user.novel.stage.preparing': '准备中',
            'user.novel.stage.downloading-images': '下载内嵌图片',
            'user.novel.stage.writing': '生成文件',
            'user.novel.stage.downloading-cover': '下载封面',
            'user.novel.stage.saving': '保存中',
            'user.novel.stage.bookmarking': '收藏中',
            'user.novel.stage.collecting': '加入收藏夹',
            'user.novel.stage.completed': '已完成',
            'user.novel.stage.cancelled': '已取消'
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
            'user.title': '🖼️ Pixiv User 批次下載器',
            'user.fab.title': 'User 批次下載器',
            'user.setting.interval': '作品間隔：',
            'user.setting.image-delay': '圖片間隔：',
            'user.setting.concurrent': '最大並行數：',
            'user.setting.skip-history': '略過下載歷史',
            'user.setting.r18-only': '僅下載 R18 作品',
            'user.setting.verify-history-files': '實際目錄檢查',
            'user.setting.redownload-deleted': '允許重新下載已刪除的作品',
            'user.setting.bookmark': '下載後自動收藏',
            'user.setting.server': '伺服器位址：',
            'user.button.fetch-all': '📥 取得此畫師的所有作品',
            'user.button.fetch-new': '🆕 取得並僅下載新作品',
            'user.button.start': '🚀 開始批次下載',
            'user.button.retry': '🔁 重新下載失敗的作品',
            'user.button.export': '📤 匯出下載清單',
            'user.button.export-failed': '📋 匯出未下載清單',
            'user.button.clear': '🗑️ 清除佇列',
            'user.title.user-id': '🖼️ User：{id}',
            'user.title.user-name': '🖼️ User：{name}（{id}）',
            'user.alert.backend-unavailable': '後端服務無法使用；如果你使用非 localhost 位址，請依 README 說明將腳本標頭中的 @connect YOUR_SERVER_HOST 替換為伺服器位址',
            'user.alert.cancel-failed': '取消失敗：下載類型資訊可能無法使用或已過期，請重新整理頁面後重試。',
            'user.alert.no-user-id': '未偵測到使用者 ID',
            'user.alert.no-failed': '目前沒有失敗的作品！',
            'user.alert.no-undownloaded': '沒有未下載的作品',
            'user.alert.queue-empty-export': '佇列為空，沒有內容可匯出',
            'user.confirm.clear': '確定要強制清除佇列嗎？此操作會強制停止並刪除所有相關下載工作（包括正在下載中的作品，不論已下載多少），被終止的下載不會被記錄，且無法復原。',
            'user.status.started': '開始下載（並行：{concurrent}，間隔：{interval}ms）',
            'user.status.finished': '批次下載結束',
            'user.status.finished-packing': '批次下載結束，正在封裝檔案…',
            'user.status.fetching-meta': '取得資訊：{id}',
            'user.status.downloading': '下載中：{title}',
            'user.status.skipped-existing': '略過：{title}（已下載）',
            'user.status.failed-missing': '失敗：{title}（檔案遺失）',
            'user.status.completed': '完成：{title}',
            'user.status.failed': '失敗：{title}',
            'user.status.need-login-stop': '需要登入，已停止下載',
            'user.status.quota-exceeded': '已達到下載限額',
            'user.status.error': '錯誤：{title}',
            'user.status.pause-waiting': '正在暫停…（等待 {count} 個目前工作完成）',
            'user.status.paused': '已暫停',
            'user.status.resumed': '繼續下載',
            'user.status.cleared': '已強制清除佇列',
            'user.status.fetching-list': '正在取得作品清單…',
            'user.status.no-artworks': '此使用者沒有作品',
            'user.status.fetch-success': '取得成功：共 {total} 個作品，新增 {added} 個',
            'user.status.fetch-failed': '取得清單失敗：{message}',
            'user.status.exported-undownloaded': '已匯出 {count} 個未下載作品',
            'user.status.exported': '匯出成功',
            'user.status.need-login-refresh': '需要登入，請登入後重新整理頁面',
            'user.menu.open': '強制開啟下載面板',
            'user.msg.reset-on-refresh': '重新整理後重設',
            'user.msg.checking-history': '正在檢查歷史記錄…',
            'user.msg.skip-history-exists': '略過 — 歷史記錄中已存在',
            'user.msg.skip-deleted': '略過 — 已下載過，但已被刪除',
            'user.msg.fetching-meta': '正在取得作品資訊…',
            'user.msg.skip-non-r18': '略過 — 非 R18 內容',
            'user.msg.fetching-image-urls': '正在取得圖片位址…',
            'user.msg.skip-downloaded-confirmed': '略過 — 已下載（伺服器已確認）',
            'user.msg.downloading-wait': '下載中，等待完成…',
            'user.msg.failed-detail': '失敗 — {message}',
            'user.msg.backend-reported-failure': '後端回報失敗',
            'user.msg.failed-timeout': '失敗 — 超過逾時仍未收到完成狀態',
            'user.msg.failed-need-login': '失敗 — 需要登入',
            'user.msg.failed-quota': '失敗 — 已達到限額',
            'user.archive.packing-after-complete': '下載完成，正在封裝',
            'user.err.need-login': '需要登入',
            'user.err.backend-failed': '後端回傳失敗',
            'user.err.no-image-url': '沒有圖片 URL',
            'user.kind.illust': '插畫＋漫畫＋動圖',
            'user.kind.novel': '小說',
            'user.button.fetch-all-novel': '📥 取得此畫師的所有小說',
            'user.button.fetch-new-novel': '🆕 取得並僅下載新小說',
            'user.status.no-novels': '此使用者沒有小說',
            'user.status.fetch-success-novel': '取得成功：共 {total} 篇小說，新增 {added} 篇',
            'user.novel.settings-title': '📕 小說設定',
            'user.novel.format-label': '小說格式：',
            'user.novel.format-txt': '純文字（TXT）',
            'user.novel.format-html': '網頁（HTML）',
            'user.novel.format-epub': '電子書（EPUB）',
            'user.novel.merge-label': '系列產生合訂本',
            'user.novel.merge-format-epub': '電子書（EPUB，推薦）',
            'user.novel.merge-format-txt': '純文字（TXT）',
            'user.novel.merge-format-html': '網頁（HTML）',
            'user.novel.merge-format-hint': '推薦 EPUB：內嵌封面與插圖，依「小說 → 章節」產生可跳轉的多層目錄，並附有書名／作者／簡介等資訊，可在閱讀器書架中顯示；TXT／HTML 為無插圖的純文字／單頁備選格式。',
            'user.novel.tag': '小說',
            'user.msg.novel-completed': '完成',
            'user.msg.novel-series-merged': '小說系列合訂本已產生（系列 {id}）',
            'user.msg.novel-series-merge-failed': '小說系列合訂本產生失敗（系列 {id}）：{message}',
            'user.msg.novel-stage': '階段：{stage}',
            'user.msg.novel-stage-images': '階段：下載內嵌圖片（{done}/{total}）',
            'user.novel.stage.pending': '排隊中',
            'user.novel.stage.preparing': '準備中',
            'user.novel.stage.downloading-images': '下載內嵌圖片',
            'user.novel.stage.writing': '產生檔案',
            'user.novel.stage.downloading-cover': '下載封面',
            'user.novel.stage.saving': '儲存中',
            'user.novel.stage.bookmarking': '收藏中',
            'user.novel.stage.collecting': '加入收藏夾',
            'user.novel.stage.completed': '已完成',
            'user.novel.stage.cancelled': '已取消'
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
            'user.title': '🖼️ Pixiv ユーザー一括ダウンローダー',
            'user.fab.title': 'ユーザー一括ダウンローダー',
            'user.setting.interval': '作品間隔：',
            'user.setting.image-delay': '画像間隔：',
            'user.setting.concurrent': '最大同時実行数：',
            'user.setting.skip-history': 'ダウンロード履歴をスキップ',
            'user.setting.r18-only': 'R18 のみ',
            'user.setting.verify-history-files': '保存先ディレクトリを確認',
            'user.setting.redownload-deleted': '削除済み作品の再ダウンロードを許可',
            'user.setting.bookmark': 'ダウンロード後に自動でブックマーク',
            'user.setting.server': 'サーバー URL：',
            'user.button.fetch-all': '📥 この作者の全作品を取得',
            'user.button.fetch-new': '🆕 新しい作品だけ取得してダウンロード',
            'user.button.start': '🚀 一括ダウンロードを開始',
            'user.button.retry': '🔁 失敗した作品を再試行',
            'user.button.export': '📤 ダウンロードリストをエクスポート',
            'user.button.export-failed': '📋 未ダウンロードリストをエクスポート',
            'user.button.clear': '🗑️ キューを消去',
            'user.title.user-id': '🖼️ ユーザー：{id}',
            'user.title.user-name': '🖼️ ユーザー：{name}（{id}）',
            'user.alert.backend-unavailable': 'バックエンドを利用できません。localhost 以外のサーバーを使う場合は、README の説明に従い Userscript ヘッダーの @connect YOUR_SERVER_HOST をサーバーアドレスに置き換えてください。',
            'user.alert.cancel-failed': 'キャンセルに失敗しました。ダウンロード種別の情報が利用できないか、古くなっている可能性があります。ページを更新して再試行してください。',
            'user.alert.no-user-id': 'ユーザー ID を検出できません',
            'user.alert.no-failed': '現在、失敗した作品はありません。',
            'user.alert.no-undownloaded': '未ダウンロードの作品はありません。',
            'user.alert.queue-empty-export': 'キューが空のため、エクスポートするものがありません。',
            'user.confirm.clear': 'キューを強制的に消去しますか？ダウンロード済みの量にかかわらず、関連するすべてのダウンロードタスク（現在ダウンロード中の作品を含む）を強制停止して削除します。中止したダウンロードは記録されず、元に戻せません。',
            'user.status.started': '一括ダウンロードを開始しました（同時実行 {concurrent}、間隔 {interval} ms）',
            'user.status.finished': '一括ダウンロードが完了しました',
            'user.status.finished-packing': '一括ダウンロードが完了しました。アーカイブを準備中…',
            'user.status.fetching-meta': '情報を取得中：{id}',
            'user.status.downloading': 'ダウンロード中：{title}',
            'user.status.skipped-existing': 'スキップ：{title}（ダウンロード済み）',
            'user.status.failed-missing': '失敗：{title}（ファイルがありません）',
            'user.status.completed': '完了：{title}',
            'user.status.failed': '失敗：{title}',
            'user.status.need-login-stop': 'ログインが必要なため、ダウンロードを停止しました',
            'user.status.quota-exceeded': 'ダウンロード上限に達しました',
            'user.status.error': 'エラー：{title}',
            'user.status.pause-waiting': '一時停止中… {count} 件の実行中タスクを待っています',
            'user.status.paused': '一時停止しました',
            'user.status.resumed': '再開しました',
            'user.status.cleared': 'キューを強制的に消去しました',
            'user.status.fetching-list': '作品一覧を取得中…',
            'user.status.no-artworks': 'このユーザーには作品がありません',
            'user.status.fetch-success': '{total} 作品を取得し、{added} 作品を追加しました',
            'user.status.fetch-failed': '作品一覧の取得に失敗しました：{message}',
            'user.status.exported-undownloaded': '未ダウンロードの {count} 作品をエクスポートしました',
            'user.status.exported': 'エクスポートに成功しました',
            'user.status.need-login-refresh': 'ログインが必要です。ログインしてページを更新してください',
            'user.menu.open': 'ダウンロードパネルを強制的に開く',
            'user.msg.reset-on-refresh': '更新後にリセット',
            'user.msg.checking-history': 'ダウンロード履歴を確認中…',
            'user.msg.skip-history-exists': 'スキップ — ダウンロード履歴に存在します',
            'user.msg.skip-deleted': 'スキップ — 以前ダウンロード済みですが削除されています',
            'user.msg.fetching-meta': '作品情報を取得中…',
            'user.msg.skip-non-r18': 'スキップ — R18 コンテンツではありません',
            'user.msg.fetching-image-urls': '画像 URL を取得中…',
            'user.msg.skip-downloaded-confirmed': 'スキップ — ダウンロード済み（サーバー確認済み）',
            'user.msg.downloading-wait': 'ダウンロード中。完了を待っています…',
            'user.msg.failed-detail': '失敗 — {message}',
            'user.msg.backend-reported-failure': 'バックエンドが失敗を報告しました',
            'user.msg.failed-timeout': '失敗 — 完了状態の待機がタイムアウトしました',
            'user.msg.failed-need-login': '失敗 — ログインが必要です',
            'user.msg.failed-quota': '失敗 — クォータに達しました',
            'user.archive.packing-after-complete': 'ダウンロード完了。パッケージ化中',
            'user.err.need-login': 'ログインが必要です',
            'user.err.backend-failed': 'バックエンドリクエストに失敗しました',
            'user.err.no-image-url': '画像 URL がありません',
            'user.kind.illust': 'イラスト + 漫画 + うごイラ',
            'user.kind.novel': '小説',
            'user.button.fetch-all-novel': '📥 この作者の全小説を取得',
            'user.button.fetch-new-novel': '🆕 新しい小説だけ取得してダウンロード',
            'user.status.no-novels': 'このユーザーには小説がありません',
            'user.status.fetch-success-novel': '{total} 件の小説を取得し、{added} 件を追加しました',
            'user.novel.settings-title': '📕 小説設定',
            'user.novel.format-label': '小説形式：',
            'user.novel.format-txt': 'プレーンテキスト（TXT）',
            'user.novel.format-html': 'Web ページ（HTML）',
            'user.novel.format-epub': '電子書籍（EPUB）',
            'user.novel.merge-label': 'シリーズを合本',
            'user.novel.merge-format-epub': '電子書籍（EPUB、推奨）',
            'user.novel.merge-format-txt': 'プレーンテキスト（TXT）',
            'user.novel.merge-format-html': 'Web ページ（HTML）',
            'user.novel.merge-format-hint': 'EPUB を推奨します。カバーと本文内画像を埋め込み、「小説 → 章」のクリック可能な多階層目次を作成し、タイトル・作者・あらすじも保持するため、リーダーの本棚に表示できます。TXT / HTML は画像のないプレーンテキスト・単一ページの代替形式です。',
            'user.novel.tag': '小説',
            'user.msg.novel-completed': '完了',
            'user.msg.novel-series-merged': 'シリーズの合本ファイルを生成しました（シリーズ {id}）',
            'user.msg.novel-series-merge-failed': 'シリーズの合本ファイルの生成に失敗しました（シリーズ {id}）：{message}',
            'user.msg.novel-stage': '段階：{stage}',
            'user.msg.novel-stage-images': '段階：本文内画像をダウンロード中（{done}/{total}）',
            'user.novel.stage.pending': 'キュー待ち',
            'user.novel.stage.preparing': '準備中',
            'user.novel.stage.downloading-images': '本文内画像をダウンロード中',
            'user.novel.stage.writing': 'ファイルを生成中',
            'user.novel.stage.downloading-cover': 'カバーをダウンロード中',
            'user.novel.stage.saving': '保存中',
            'user.novel.stage.bookmarking': 'ブックマーク中',
            'user.novel.stage.collecting': 'コレクションに追加中',
            'user.novel.stage.completed': '完了',
            'user.novel.stage.cancelled': 'キャンセル済み'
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
            'user.title': '🖼️ Pixiv 사용자 일괄 다운로드 도구',
            'user.fab.title': '사용자 일괄 다운로드 도구',
            'user.setting.interval': '작품 간격:',
            'user.setting.image-delay': '이미지 지연:',
            'user.setting.concurrent': '최대 동시 작업 수:',
            'user.setting.skip-history': '다운로드 기록 건너뛰기',
            'user.setting.r18-only': 'R18만',
            'user.setting.verify-history-files': '저장된 디렉터리 확인',
            'user.setting.redownload-deleted': '삭제된 작품 다시 다운로드 허용',
            'user.setting.bookmark': '다운로드 후 자동으로 즐겨찾기에 추가',
            'user.setting.server': '서버 URL:',
            'user.button.fetch-all': '📥 이 작가의 모든 작품 가져오기',
            'user.button.fetch-new': '🆕 새 작품만 가져와 다운로드',
            'user.button.start': '🚀 일괄 다운로드 시작',
            'user.button.retry': '🔁 실패한 작품 재시도',
            'user.button.export': '📤 다운로드 목록 내보내기',
            'user.button.export-failed': '📋 다운로드하지 않은 목록 내보내기',
            'user.button.clear': '🗑️ 대기열 지우기',
            'user.title.user-id': '🖼️ 사용자: {id}',
            'user.title.user-name': '🖼️ 사용자: {name}({id})',
            'user.alert.backend-unavailable': '백엔드를 사용할 수 없습니다. localhost가 아닌 서버를 사용한다면 README 안내에 따라 사용자 스크립트 헤더의 @connect YOUR_SERVER_HOST를 바꾸세요.',
            'user.alert.cancel-failed': '취소에 실패했습니다. 다운로드 유형 정보를 사용할 수 없거나 오래되었을 수 있습니다. 페이지를 새로 고친 후 다시 시도하세요.',
            'user.alert.no-user-id': '사용자 ID를 감지하지 못했습니다',
            'user.alert.no-failed': '현재 실패한 작품이 없습니다.',
            'user.alert.no-undownloaded': '다운로드하지 않은 작품이 없습니다.',
            'user.alert.queue-empty-export': '대기열이 비어 있어 내보낼 항목이 없습니다.',
            'user.confirm.clear': '대기열을 강제로 지우시겠습니까? 이 작업은 관련된 모든 다운로드 작업을 강제로 중지하고 삭제합니다(다운로드 중인 작품 포함). 종료된 다운로드는 기록되지 않으며 취소할 수 없습니다.',
            'user.status.started': '일괄 다운로드 시작({concurrent}개 동시 작업, {interval}ms 간격)',
            'user.status.finished': '일괄 다운로드 완료',
            'user.status.finished-packing': '일괄 다운로드 완료. 압축 패키지 준비 중...',
            'user.status.fetching-meta': '정보 가져오는 중: {id}',
            'user.status.downloading': '다운로드 중: {title}',
            'user.status.skipped-existing': '건너뜀: {title}(이미 다운로드됨)',
            'user.status.failed-missing': '실패: {title}(파일 없음)',
            'user.status.completed': '완료: {title}',
            'user.status.failed': '실패: {title}',
            'user.status.need-login-stop': '로그인이 필요하여 다운로드를 중지했습니다',
            'user.status.quota-exceeded': '다운로드 한도에 도달했습니다',
            'user.status.error': '오류: {title}',
            'user.status.pause-waiting': '일시 중지 중... 활성 작업 {count}개 완료 대기',
            'user.status.paused': '일시 중지됨',
            'user.status.resumed': '재개됨',
            'user.status.cleared': '대기열을 강제로 지웠습니다',
            'user.status.fetching-list': '작품 목록을 가져오는 중...',
            'user.status.no-artworks': '이 사용자는 작품이 없습니다',
            'user.status.fetch-success': '작품 {total}개를 가져왔고 {added}개를 추가했습니다',
            'user.status.fetch-failed': '작품 목록 가져오기 실패: {message}',
            'user.status.exported-undownloaded': '다운로드하지 않은 작품 {count}개를 내보냈습니다',
            'user.status.exported': '내보내기 성공',
            'user.status.need-login-refresh': '로그인이 필요합니다. 로그인한 후 페이지를 새로 고치세요',
            'user.menu.open': '다운로드 패널 강제로 열기',
            'user.msg.reset-on-refresh': '새로 고치면 초기화됩니다',
            'user.msg.checking-history': '다운로드 기록 확인 중...',
            'user.msg.skip-history-exists': '건너뜀 — 다운로드 기록에 이미 있음',
            'user.msg.skip-deleted': '건너뜀 — 이미 다운로드했지만 삭제됨',
            'user.msg.fetching-meta': '작품 정보 가져오는 중...',
            'user.msg.skip-non-r18': '건너뜀 — R18 콘텐츠가 아님',
            'user.msg.fetching-image-urls': '이미지 URL 가져오는 중...',
            'user.msg.skip-downloaded-confirmed': '건너뜀 — 이미 다운로드됨(서버 확인)',
            'user.msg.downloading-wait': '다운로드 중, 완료 대기...',
            'user.msg.failed-detail': '실패 — {message}',
            'user.msg.backend-reported-failure': '백엔드에서 실패를 보고했습니다',
            'user.msg.failed-timeout': '실패 — 완료 상태를 기다리는 동안 시간 초과',
            'user.msg.failed-need-login': '실패 - 로그인 필요',
            'user.msg.failed-quota': '실패 - 할당량 도달',
            'user.archive.packing-after-complete': '다운로드 완료, 패키징 중',
            'user.err.need-login': '로그인이 필요합니다',
            'user.err.backend-failed': '백엔드 요청 실패',
            'user.err.no-image-url': '이미지 URL 없음',
            'user.kind.illust': '일러스트+만화+움직이는 이미지',
            'user.kind.novel': '소설',
            'user.button.fetch-all-novel': '📥 이 작가의 모든 소설 가져오기',
            'user.button.fetch-new-novel': '🆕 새 소설만 가져와 다운로드',
            'user.status.no-novels': '이 사용자는 소설이 없습니다',
            'user.status.fetch-success-novel': '소설 {total}개를 가져왔고 {added}개를 추가했습니다',
            'user.novel.settings-title': '📕 소설 설정',
            'user.novel.format-label': '소설 형식:',
            'user.novel.format-txt': '일반 텍스트(TXT)',
            'user.novel.format-html': '웹 페이지(HTML)',
            'user.novel.format-epub': '전자책(EPUB)',
            'user.novel.merge-label': '시리즈 합치기',
            'user.novel.merge-format-epub': '전자책(EPUB, 권장)',
            'user.novel.merge-format-txt': '일반 텍스트(TXT)',
            'user.novel.merge-format-html': '웹 페이지(HTML)',
            'user.novel.merge-format-hint': 'EPUB을 권장합니다. 표지와 포함된 이미지를 넣고 클릭 가능한 소설 → 장 다단계 목차를 만들며 제목/작가/줄거리를 포함하여 리더 책장에 표시합니다. TXT/HTML은 이미지가 없는 일반 텍스트/단일 페이지 대체 형식입니다.',
            'user.novel.tag': '소설',
            'user.msg.novel-completed': '완료',
            'user.msg.novel-series-merged': '시리즈 합본 파일 생성 완료(시리즈 {id})',
            'user.msg.novel-series-merge-failed': '시리즈 합본 파일 생성 실패(시리즈 {id}): {message}',
            'user.msg.novel-stage': '단계: {stage}',
            'user.msg.novel-stage-images': '단계: 포함된 이미지 다운로드({done}/{total})',
            'user.novel.stage.pending': '대기 중',
            'user.novel.stage.preparing': '준비 중',
            'user.novel.stage.downloading-images': '포함된 이미지 다운로드',
            'user.novel.stage.writing': '파일 생성',
            'user.novel.stage.downloading-cover': '표지 다운로드',
            'user.novel.stage.saving': '저장 중',
            'user.novel.stage.bookmarking': '즐겨찾기에 추가 중',
            'user.novel.stage.collecting': '컬렉션에 추가 중',
            'user.novel.stage.completed': '완료',
            'user.novel.stage.cancelled': '취소됨'
        }
    });

    const t = (key, fallback, args) => PixivUserscriptI18n.t(key, fallback, args);

    const USERSCRIPT_DOWNLOAD_OPTIONS_KEY = 'pixiv_user_download_options';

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
            'user.alert.cancel-failed',
            '取消失败：下载类型信息可能不可用或已过期，请刷新页面后重试。'))
    });

    const STATUS_TRANSLATORS = [
        [/^队列为空$/, () => t('common.queue.empty', '队列为空')],
        [/^开始下载 \(并发:(\d+), 间隔:(\d+)ms\)$/, (_, concurrent, interval) => t('user.status.started', '开始下载 (并发:{concurrent}, 间隔:{interval}ms)', {
            concurrent: concurrent,
            interval: interval
        })],
        [/^批量下载结束$/, () => t('user.status.finished', '批量下载结束')],
        [/^批量下载结束，正在打包文件\.\.\.$/, () => t('user.status.finished-packing', '批量下载结束，正在打包文件...')],
        [/^获取信息：(.+)$/, (_, id) => t('user.status.fetching-meta', '获取信息：{id}', {id: id})],
        [/^下载中：(.+)$/, (_, title) => t('user.status.downloading', '下载中：{title}', {title: title})],
        [/^跳过：(.+)（已下载）$/, (_, title) => t('user.status.skipped-existing', '跳过：{title}（已下载）', {title: title})],
        [/^失败：(.+) \(文件缺失\)$/, (_, title) => t('user.status.failed-missing', '失败：{title} (文件缺失)', {title: title})],
        [/^完成：(.+)$/, (_, title) => t('user.status.completed', '完成：{title}', {title: title})],
        [/^失败：(.+)$/, (_, title) => t('user.status.failed', '失败：{title}', {title: title})],
        [/^需要登录，已停止下载$/, () => t('user.status.need-login-stop', '需要登录，已停止下载')],
        [/^已达到下载限额$/, () => t('user.status.quota-exceeded', '已达到下载限额')],
        [/^错误：(.+)$/, (_, title) => t('user.status.error', '错误：{title}', {title: title})],
        [/^正在暂停\.\.\. \(等待 (\d+) 个当前任务完成\)$/, (_, count) => t('user.status.pause-waiting', '正在暂停... (等待 {count} 个当前任务完成)', {count: count})],
        [/^已暂停$/, () => t('user.status.paused', '已暂停')],
        [/^继续下载$/, () => t('user.status.resumed', '继续下载')],
        [/^已强制清除队列$/, () => t('user.status.cleared', '已强制清除队列')],
        [/^正在获取作品列表\.\.\.$/, () => t('user.status.fetching-list', '正在获取作品列表...')],
        [/^该用户没有作品$/, () => t('user.status.no-artworks', '该用户没有作品')],
        [/^获取成功：共 (\d+) 个作品，新增 (\d+) 个$/, (_, total, added) => t('user.status.fetch-success', '获取成功：共 {total} 个作品，新增 {added} 个', {
            total: total,
            added: added
        })],
        [/^该用户没有小说$/, () => t('user.status.no-novels', '该用户没有小说')],
        [/^获取成功：共 (\d+) 篇小说，新增 (\d+) 篇$/, (_, total, added) => t('user.status.fetch-success-novel', '获取成功：共 {total} 篇小说，新增 {added} 篇', {
            total: total,
            added: added
        })],
        [/^获取列表失败: (.+)$/, (_, message) => t('user.status.fetch-failed', '获取列表失败: {message}', {message: message})],
        [/^已导出 (\d+) 个未下载作品$/, (_, count) => t('user.status.exported-undownloaded', '已导出 {count} 个未下载作品', {count: count})],
        [/^导出成功$/, () => t('user.status.exported', '导出成功')],
        [/^需要登录，请登录后刷新页面$/, () => t('user.status.need-login-refresh', '需要登录，请登录后刷新页面')],
        [/^刷新后重置$/, () => t('user.msg.reset-on-refresh', '刷新后重置')],
        [/^正在检查历史记录\.\.\.$/, () => t('user.msg.checking-history', '正在检查历史记录...')],
        [/^跳过 — 历史记录中已存在$/, () => t('user.msg.skip-history-exists', '跳过 — 历史记录中已存在')],
        [/^跳过 — 已经下载过，但被删除$/, () => t('user.msg.skip-deleted', '跳过 — 已经下载过，但被删除')],
        [/^正在获取作品信息\.\.\.$/, () => t('user.msg.fetching-meta', '正在获取作品信息...')],
        [/^跳过 — 非 R18 内容$/, () => t('user.msg.skip-non-r18', '跳过 — 非 R18 内容')],
        [/^正在获取图片地址\.\.\.$/, () => t('user.msg.fetching-image-urls', '正在获取图片地址...')],
        [/^跳过 — 已下载（服务器确认）$/, () => t('user.msg.skip-downloaded-confirmed', '跳过 — 已下载（服务器确认）')],
        [/^下载中，等待完成\.\.\.$/, () => t('user.msg.downloading-wait', '下载中，等待完成...')],
        [/^失败 — 超时未收到完成状态$/, () => t('user.msg.failed-timeout', '失败 — 超时未收到完成状态')],
        [/^失败 - 需要登录$/, () => t('user.msg.failed-need-login', '失败 - 需要登录')],
        [/^失败 - 达到限额$/, () => t('user.msg.failed-quota', '失败 - 达到限额')],
        [/^下载完成，正在打包$/, () => t('user.archive.packing-after-complete', '下载完成，正在打包')],
        [/^失败 — (.+)$/, (_, message) => t('user.msg.failed-detail', '失败 — {message}', {message: message})]
    ];

    function novelStageLabel(stage) {
        if (!stage) return '';
        return t('user.novel.stage.' + stage, stage);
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

    // 首次启动提示（跨脚本只显示一次）
    function checkExternalServerNotice() {
        // 兼容旧的 GM_setValue 标记：历史用户已看过则继续跳过
        if (GM_getValue('pixiv_connect_notice_shown', false)) return;
        PromptGuard.once('connect-notice', {persist: true}, () => {
            GM_setValue('pixiv_connect_notice_shown', true);
            alert(t('common.dialog.connect-notice', null, {serverBase: serverBase}));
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


    // ====== 全局 username 变量 ======
    let username = null;

    function getCurrentUserId() {
        const match = location.href.match(/users\/(\d+)/);
        return match ? match[1] : null;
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

    function createHelpIcon(title) {
        return $el('span', {
            title,
            textContent: '?',
            style: {
                display: 'inline-flex',
                alignItems: 'center',
                justifyContent: 'center',
                width: '14px',
                height: '14px',
                border: '1px solid var(--pixiv-panel-muted, #999)',
                borderRadius: '50%',
                color: 'var(--pixiv-panel-muted, #666)',
                fontSize: '10px',
                fontWeight: '700',
                lineHeight: '1',
                cursor: 'help',
                userSelect: 'none',
                flexShrink: '0'
            }
        });
    }

    function escapeHtml(s) {
        return String(s).replace(/[&<>"']/g, c => ({
            '&': '&amp;',
            '<': '&lt;',
            '>': '&gt;',
            '"': '&quot;',
            "'": '&#39;'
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
                    method: 'GET',
                    url: CONFIG.STATUS_URL,
                    timeout: 2000,
                    onload: (res) => resolve(res.status === 200),
                    onerror: () => resolve(false),
                    ontimeout: () => resolve(false)
                }, signal);
            });
        },
        async getUserMeta(userId) {
            try {
                // 从URL提取用户ID（保底）
                const userIdMatch = String(userId).match(/(\d+)/);
                if (!userIdMatch || !userIdMatch[1]) {
                    console.error(t('log.extract-user-id-failed', '无法从userId提取数字ID'), userId);
                    return null;
                }

                const uid = userIdMatch[1];

                const apiUrl = `https://www.pixiv.net/ajax/user/${uid}?lang=zh`;

                const response = await fetch(apiUrl, {
                    method: 'GET',
                    credentials: 'include', // 包含cookies，保持登录状态
                    headers: {
                        'Accept': 'application/json',
                        'User-Agent': navigator.userAgent,
                        'Referer': window.location.href
                    }
                });

                if (!response.ok) {
                    console.error(t('log.api-error', 'API返回错误: {message}', {message: response.status}));
                    return null;
                }

                const data = await response.json();

                if (data.error) {
                    console.error(t('log.api-error', 'API返回错误: {message}', {message: data.message}));
                    return null;
                }

                if (data.body && data.body.name) {
                    console.log(t('log.api-username', 'API获取的用户名: {name}', {name: data.body.name}));
                    return data.body.name;
                }

                return null;
            } catch (error) {
                console.error(t('log.fetch-username-failed', '获取用户名失败'), error);
                return null;
            }
        },
        getAllUserArtworkIds(userId) {
            return new Promise((resolve, reject) => {
                GM_xmlhttpRequest({
                    method: 'GET',
                    url: `https://www.pixiv.net/ajax/user/${userId}/profile/all`,
                    headers: {Referer: 'https://www.pixiv.net/'},
                    onload: (res) => {
                        try {
                            const data = JSON.parse(res.responseText);
                            if (data.error) return reject(new Error(data.message));
                            const ids = [];
                            if (data.body.illusts) ids.push(...Object.keys(data.body.illusts));
                            if (data.body.manga) ids.push(...Object.keys(data.body.manga));
                            ids.sort((a, b) => b - a);
                            resolve(ids);
                        } catch (e) {
                            reject(e);
                        }
                    },
                    onerror: reject
                });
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
                            if (data.error) reject(new Error(data.message));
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
                            if (data.error) reject(new Error(data.message));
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
                            if (data.error) reject(new Error(data.message));
                            else resolve(data.body);
                        } catch (e) {
                            reject(e);
                        }
                    },
                    onerror: reject
                }, signal);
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
        async sendDownloadRequest(artworkId, imageUrls, title, usernameParam, authorId, authorName, xRestrict, isAi, ugoiraData, delayMs, bookmark, description, tags, seriesInfo, rawMetaJson, signal) {
            const requestedBase = serverBase;
            // bookmark 参数保留以维持调用方签名，但永远不传给后端：bookmark 由脚本侧
            // pixivBookmarkArtwork 直连 Pixiv 完成（document.cookie 取不到 HttpOnly PHPSESSID，
            // 后端代理 bookmark 必然失败）。
            const parsedAuthorId = Number.parseInt(String(authorId || ''), 10);
            const other = {
                userDownload: true,
                acquisitionMode: 'user',
                username: usernameParam,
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
                    method: 'POST',
                    url: CONFIG.BACKEND_URL,
                    headers,
                    data: JSON.stringify(payload),
                    onload: (res) => {
                        if (requestedBase !== serverBase) { reject(new Error(UserscriptDownloadOptions.text('unavailable'))); return; }
                        if (signal?.aborted) { reject(signal.reason); return; }
                        if (res.status === 401) {
                            handleUnauthorized();
                            reject(Object.assign(new Error(t('user.err.need-login', '需要登录')), {code: 'AUTH_REQUIRED'}));
                            return;
                        }
                        try {
                            const data = JSON.parse(res.responseText);
                            if (!data || typeof data !== 'object' || Array.isArray(data)) {
                                reject(new Error(t('user.err.backend-failed', '后端返回失败')));
                            } else if (res.status === 429 && data.quotaExceeded) {
                                const err = new Error('quota_exceeded');
                                err.quotaData = data;
                                reject(err);
                            } else if (res.status === 200) {
                                resolve(data);
                            } else {
                                reject(new Error(data.message || t('user.err.backend-failed', '后端返回失败')));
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
                    method: 'GET',
                    url: `${CONFIG.STATUS_URL}/${artworkId}`,
                    onload: (res) => {
                        if (requestedBase !== serverBase) { reject(new Error(UserscriptDownloadOptions.text('unavailable'))); return; }
                        if (signal?.aborted) { reject(signal.reason); return; }
                        if (res.status === 401) {
                            handleUnauthorized();
                            reject(Object.assign(new Error(t('user.err.need-login', '需要登录')), {code: 'AUTH_REQUIRED'}));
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
                    method: 'POST',
                    url,
                    headers,
                    onload: () => resolve(true),
                    onerror: () => resolve(false)
                });
            });
        },
        // 三态判重：null = 未下载；{deleted:false} = 已下载；{deleted:true} = 已下载但被画廊删除（软删除）
        checkDownloaded(artworkId, verifyFiles = false, signal) {
            return new Promise((resolve, reject) => {
                const query = verifyFiles ? '?verifyFiles=true' : '';
                const fail = () => reject(new Error(t('user.err.backend-failed', '后端请求失败')));
                requestUserscriptQueue({
                    method: 'GET', url: `${CONFIG.CHECK_DOWNLOADED_URL}/${artworkId}${query}`,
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

        getAllUserNovelIds(userId) {
            return new Promise((resolve, reject) => {
                // 直接请求 Pixiv（与 getAllUserArtworkIds 一致）：GM_xmlhttpRequest 会带上
                // 浏览器的登录 Cookie（含 HttpOnly 的 PHPSESSID），从而能列出登录可见 / R18 小说。
                // 不要走后端代理 + document.cookie —— document.cookie 取不到 HttpOnly 会话 Cookie，
                // 导致后端以匿名身份请求，受限小说被隐藏（表现为“该用户没有小说”）。
                GM_xmlhttpRequest({
                    method: 'GET',
                    url: `https://www.pixiv.net/ajax/user/${userId}/profile/all`,
                    headers: {Referer: 'https://www.pixiv.net/'},
                    onload: (res) => {
                        try {
                            const data = JSON.parse(res.responseText);
                            if (data.error) return reject(new Error(data.message));
                            const novels = data.body && data.body.novels;
                            const ids = novels ? Object.keys(novels) : [];
                            resolve(ids.map(String).sort((a, b) => Number(b) - Number(a)));
                        } catch (e) {
                            reject(e);
                        }
                    },
                    onerror: reject
                });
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
                const fail = () => reject(new Error(t('user.err.backend-failed', '后端请求失败')));
                requestUserscriptQueue({
                    method: 'GET',
                    url: `${serverBase}/api/novel/${encodeURIComponent(novelId)}/downloaded`,
                    timeout: 5000,
                    onload: res => {
                        if (res.status !== 200) { fail(); return; }
                        try {
                            const data = JSON.parse(res.responseText);
                            if (!data || typeof data.downloaded !== 'boolean' || typeof data.deleted !== 'boolean') { fail(); return; }
                            resolve(data.downloaded ? {deleted: data.deleted} : null);
                        } catch { fail(); }
                    },
                    onerror: fail, ontimeout: fail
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
                            reject(Object.assign(new Error(t('user.err.need-login', '需要登录')), {code: 'AUTH_REQUIRED'}));
                        } else if (!data || typeof data !== 'object' || Array.isArray(data)) {
                            reject(new Error(t('user.err.backend-failed', '后端返回失败')));
                        } else if (res.status === 429 && data.quotaExceeded) {
                            const err = new Error('quota_exceeded');
                            err.quotaData = data;
                            reject(err);
                        } else if (res.status === 200) {
                            resolve(data);
                        } else {
                            reject(new Error(data.message || t('user.err.backend-failed', '后端返回失败')));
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
                    method: 'POST',
                    url: CONFIG.QUOTA_INIT_URL,
                    headers,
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
                    onerror: () => resolve({}),
                    ontimeout: () => resolve({})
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
            this.userId = null;
            this.userName = null; // 新增：存储用户名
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
                userKind: GM_getValue(CONFIG.KEY_USER_KIND, 'illust') === 'novel' ? 'novel' : 'illust'
            };
        }

        initForUser(userId) {
            if (this.userId === userId) return;
            if (this.isRunning || this._starting || this._queueRun) {
                this.stopAndClear(false);
            } else {
                this._queueController.abort();
                this._queueController = new AbortController();
            }
            this.userId = userId;
            this.userName = null; // 重置用户名
            this.loadFromStorage();
            this.ui.renderQueue(this.queue);
            this.ui.setUserInfo(this.userId, this.userName); // 使用新方法更新UI
        }

        setUserName(name) {
            this.userName = name;
            // 更新UI显示
            if (this.ui) {
                this.ui.setUserInfo(this.userId, this.userName);
            }
        }

        get storageKey() {
            return `pixiv_user_${this.userId}_queue_v1`;
        }

        loadFromStorage() {
            if (!this.userId) return;
            try {
                const raw = GM_getValue(this.storageKey, null);
                if (!raw) {
                    this.queue = [];
                    return;
                }
                const parsed = JSON.parse(raw);
                if (Array.isArray(parsed.queue)) {
                    // 刷新后 downloading 状态的任务已中断，重置为 idle 以便重新下载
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
                }
            } catch (e) {
                this.queue = [];
            }
        }

        saveToStorage() {
            if (!this.userId) return;
            try {
                const snapshot = {
                    queue: this.queue,
                    isRunning: this.isRunning,
                    isPaused: this.isPaused,
                    stats: this.stats,
                    savedAt: new Date().toISOString()
                };
                GM_setValue(this.storageKey, JSON.stringify(snapshot));
            } catch (e) {
            }
        }

        deleteStorage() {
            if (this.userId) GM_deleteValue(this.storageKey);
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
            console.warn('[UserBatch] novel series merge failed', sid, message);
            if (this.ui) {
                this.ui.setStatus(t('user.msg.novel-series-merge-failed',
                    '小说系列合订本生成失败（系列 {id}）：{message}',
                    {id: sid, message}), 'error');
            }
        }

        _handleMergeResponse(sid, res) {
            if (res.status === 401) {
                handleUnauthorized();
                this._reportMergeFailure(sid, t('user.err.need-login', '需要登录'));
                return;
            }
            const data = this._parseMergeResponse(res);
            if (res.status >= 200 && res.status < 300 && data && data.success === true) {
                if (this.ui) {
                    this.ui.setStatus(t('user.msg.novel-series-merged',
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
                        sid, t('user.err.backend-failed', '后端返回失败'))
                });
            }
        }

        setUserKind(val) {
            this.globalSettings.userKind = val === 'novel' ? 'novel' : 'illust';
            GM_setValue(CONFIG.KEY_USER_KIND, this.globalSettings.userKind);
        }

        setInterval(val) {
            this.globalSettings.interval = Math.max(0, parseFloat(val) || 0);
            GM_setValue(CONFIG.KEY_INTERVAL, this.globalSettings.interval);
        }

        setIntervalUnit(unit) {
            this.globalSettings.intervalUnit = unit;
            GM_setValue(CONFIG.KEY_INTERVAL_UNIT, unit);
        }

        getIntervalMs() {
            const {interval, intervalUnit} = this.globalSettings;
            return intervalUnit === 's' ? Math.round(interval * 1000) : Math.round(interval);
        }

        setImageDelay(val) {
            this.globalSettings.imageDelay = Math.max(0, parseFloat(val) || 0);
            GM_setValue(CONFIG.KEY_IMAGE_DELAY, this.globalSettings.imageDelay);
        }

        setImageDelayUnit(unit) {
            this.globalSettings.imageDelayUnit = unit;
            GM_setValue(CONFIG.KEY_IMAGE_DELAY_UNIT, unit);
        }

        getImageDelayMs() {
            const {imageDelay, imageDelayUnit} = this.globalSettings;
            return imageDelayUnit === 's' ? Math.round(imageDelay * 1000) : Math.round(imageDelay);
        }

        setConcurrent(val) {
            let num = parseInt(val) || CONFIG.DEFAULT_CONCURRENT;
            if (num < 1) num = 1;
            this.globalSettings.concurrent = num;
            GM_setValue(CONFIG.KEY_CONCURRENT, num);
        }

        addItemsToQueue(idList, kind = 'illust') {
            const isNovel = kind === 'novel';
            const existingIds = new Set(this.queue.map(q => q.id));
            let addedCount = 0;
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
                        status: 'idle',
                        totalImages: 0, downloadedCount: 0,
                        startTime: null, endTime: null, lastMessage: '',
                        lastMessageParts: null,
                        bookmarkResult: null,
                        collectionResult: null,
                        ugoiraProgress: null,
                        imageProgress: null
                    });
                    addedCount++;
                }
            }
            this.queue = [...this.queue, ...newItems];
            this.updateStats();
            this.saveToStorage();
            this.ui.renderQueue(this.queue);
            return addedCount;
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
                alert(t('user.alert.backend-unavailable', '后端服务不可用，如果您使用是非localhost地址，请遵循README说明替换 脚本头部 @connect YOUR_SERVER_HOST 为您的服务器地址'));
                return;
            }

            const intervalMs = this.getIntervalMs();
            const maxConcurrent = this.globalSettings.concurrent;

            // 只重置 idle/failed/paused 的项目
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

            // 所有 Worker 结束
            this.isRunning = false;
            this.saveToStorage();
            this.ui.setStatus('批量下载结束', 'info');
            this.ui.updateButtonsState(false, false);
            this._mergeFinishedNovelSeries();

            // 多人模式：队列完成后自动打包（配额超限时已在 _processSingle 中触发，不重复）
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
                        method: 'POST',
                        url: serverBase + '/api/quota/pack',
                        headers,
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
                        onerror: () => resolve(null),
                        ontimeout: () => resolve(null)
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
            const downloadingIds = new Set(
                this.queue.filter(q => q.status === 'downloading').map(q => q.id)
            );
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
                        acquisitionMode: 'user',
                        username,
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
                            item.lastMessage = `失败 — ${status.message || t('user.msg.backend-reported-failure', '后端报告失败')}`;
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
                            const baseMessage = t('user.msg.novel-completed', '完成');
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
                            item.lastMessage = t('user.msg.novel-stage-images',
                                '阶段：下载内嵌图片（{done}/{total}）', {done: eDone, total: eTotal});
                        } else {
                            item.lastMessage = t('user.msg.novel-stage', '阶段：{stage}',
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
                    this.ui.setStatus(`错误：${item.title}`, 'error');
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
                // 系列导航：仅在 Pixiv 标注作品属于漫画系列时附带，封面/简介由 Api.getSeriesEnrichment 内部按 seriesId 缓存查询。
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

                if (meta.illustType === 2) {
                    // 动图作品：获取ugoira元数据，由后端下载ZIP并合成WebP
                    const ugoiraMeta = await Api.getUgoiraMeta(item.id, signal);
                    if (signal.aborted) return;
                    const zipSrc = ugoiraMeta.originalSrc || ugoiraMeta.src;
                    ugoiraData = {
                        zipUrl: zipSrc,
                        delays: ugoiraMeta.frames.map(f => f.delay)
                    };
                    urls = [zipSrc];
                    item.totalImages = 1;
                } else if (meta && meta.pageCount === 1 && meta.urls && meta.urls.original) {
                    // 单页插画：meta 已带 original URL，无需再请求 /pages
                    urls = [meta.urls.original];
                    item.totalImages = 1;
                } else {
                    urls = await Api.getArtworkPages(item.id, signal);
                    if (signal.aborted) return;
                    if (!urls || !urls.length) throw new Error(t('user.err.no-image-url', '无图片URL'));
                    item.totalImages = urls.length;
                }

                item.lastMessage = '正在获取图片地址...';
                this.saveToStorage();
                this.ui.renderQueue(this.queue);

                this.ui.setStatus(`下载中：${item.title}`, 'info');
                const requestedBase = serverBase;
                const dlData = await Api.sendDownloadRequest(
                    item.id,
                    urls,
                    item.title,
                    username,
                    this.userId,
                    this.userName || username,
                    xRestrict,
                    isAi,
                    ugoiraData,
                    this.getImageDelayMs(),
                    this.globalSettings.bookmark,
                    description,
                    tags,
                    seriesInfo,
                    buildForwardMetaJson(meta),
                    signal
                );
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

                // 校验下载数量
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
                        // 刷新配额显示（每完成一个作品计 1）
                        if (quotaInfo.enabled) {
                            quotaInfo.artworksUsed = Math.min(quotaInfo.maxArtworks, quotaInfo.artworksUsed + 1);
                            this.ui.updateQuotaBar(quotaInfo);
                        }
                    }
                } else if (final && final.failed) {
                    item.ugoiraProgress = mergeUgoiraProgress(item.ugoiraProgress, final.ugoiraProgress);
                    item.imageProgress = final.imageProgress || item.imageProgress || null;
                    item.status = 'failed';
                    item.lastMessage = `失败 — ${final.message || t('user.msg.backend-reported-failure', '后端报告失败')}`;
                    this.ui.setStatus(`失败：${item.title}`, 'error');
                } else {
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
                        // 标记所有未开始的队列项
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
                    this.ui.setStatus(`错误：${item.title}`, 'error');
                }
            } finally {
                if (!signal.aborted) {
                    try {
                        this.sse.close(item.id);
                    } catch (e) {
                    }
                    item.endTime = new Date().toISOString();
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
            // pending -> paused (让还没开始的任务暂停)
            this.queue.forEach(q => {
                if (q.status === 'pending') q.status = 'paused';
            });
            this.saveToStorage();

            // 计算正在运行的任务
            const activeCount = this.queue.filter(q => q.status === 'downloading').length;
            this.ui.updateButtonsState(true, true);

            if (activeCount > 0) {
                this.ui.setStatus(`正在暂停... (等待 ${activeCount} 个当前任务完成)`, 'warning');
            } else {
                this.ui.setStatus('已暂停', 'warning');
            }
        }

        resume() {
            if (!this.isRunning) {
                this.start();
                return;
            }
            this.isPaused = false;
            // paused -> pending
            this.queue.forEach(q => {
                if (q.status === 'paused') q.status = 'pending';
            });
            this.saveToStorage();
            this.ui.updateButtonsState(true, false);
            this.ui.setStatus('继续下载', 'info');
        }

        stopAndClear(force) {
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
            this.archiveMonitor = new UserscriptArchiveMonitor();
        }

        ensureMounted() {
            if (document.getElementById('pixiv-user-batch-ui')) {
                const fab = document.getElementById('user-batch-mini-fab');
                if (this._collapsed) {
                    if (fab) fab.style.display = 'block';
                } else {
                    if (this.root) this.root.style.display = 'block';
                    if (fab) fab.style.display = 'none';
                }
                return;
            }
            this._collapsed = false;
            this._build();
            this.syncSettings();
            // 恢复上次记忆的展开/收缩状态
            this._collapsed = !PixivPanelState.get();
            this.toggleCollapse();
        }

        hide() {
            if (this.root) this.root.style.display = 'none';
            const fab = document.getElementById('user-batch-mini-fab');
            if (fab) fab.style.display = 'none';
        }

        toggleCollapse() {
            this._collapsed = !this._collapsed;
            const fab = document.getElementById('user-batch-mini-fab');
            if (this._collapsed) {
                if (this.root) this.root.style.display = 'none';
                if (fab) fab.style.display = 'block';
            } else {
                if (this.root) this.root.style.display = 'block';
                if (fab) fab.style.display = 'none';
                document.dispatchEvent(new CustomEvent('pixiv_panel_active', {detail: 'user'}));
            }
        }

        // 用户手动收起/展开：在切换后持久化状态
        manualToggleCollapse() {
            this.toggleCollapse();
            PixivPanelState.set(this._collapsed);
        }

        syncSettings() {
            if (!this.manager || !this.elements.interval) return;
            const s = this.manager.globalSettings;
            this.elements.skipHistory.checked = s.skipHistory;
            this.elements.verifyHistoryFiles.checked = s.verifyHistoryFiles ?? false;
            if (this.elements.redownloadDeleted) this.elements.redownloadDeleted.checked = s.redownloadDeleted ?? false;
            this.elements.r18Only.checked = s.r18Only;
            if (this.elements.bookmarkAfterDl) this.elements.bookmarkAfterDl.checked = s.bookmark ?? false;
            this.elements.interval.value = s.interval;
            this.elements.concurrent.value = s.concurrent;
            if (this.elements.intervalUnitBtn) {
                this.elements.intervalUnitBtn.textContent = s.intervalUnit || 's';
            }
            if (this.elements.imageDelay) {
                this.elements.imageDelay.value = s.imageDelay ?? 0;
            }
            if (this.elements.imageDelayUnitBtn) {
                this.elements.imageDelayUnitBtn.textContent = s.imageDelayUnit || 'ms';
            }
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
                const target = this.elements.kindSwitcher.querySelector(`input[value="${s.userKind === 'novel' ? 'novel' : 'illust'}"]`);
                if (target) target.checked = true;
            }
            this.applyKindUI();
            this.updateSkipHistoryVisibility(s.skipHistory);
        }

        applyKindUI() {
            const isNovel = this.manager && this.manager.globalSettings.userKind === 'novel';
            if (this.elements.kindSwitcher) {
                this.elements.kindSwitcher.querySelectorAll('label[data-kind]').forEach(lbl => {
                    const active = (lbl.dataset.kind === 'novel') === !!isNovel;
                    lbl.style.background = active ? '#28a745' : 'transparent';
                    lbl.style.color = active ? '#fff' : 'var(--pixiv-panel-muted, #666)';
                    lbl.style.fontWeight = active ? '700' : '400';
                });
            }
            if (this.elements.novelSettings) {
                this.elements.novelSettings.style.display = isNovel ? 'block' : 'none';
            }
            if (this.elements.fetchAllBtn) {
                this.elements.fetchAllBtn.innerText = isNovel
                    ? t('user.button.fetch-all-novel', '📥 获取该画师所有小说')
                    : t('user.button.fetch-all', '📥 获取该画师所有作品');
            }
            if (this.elements.fetchNewBtn) {
                this.elements.fetchNewBtn.innerText = isNovel
                    ? t('user.button.fetch-new-novel', '🆕 获取并仅下载新小说')
                    : t('user.button.fetch-new', '🆕 获取并仅下载新作品');
            }
        }

        _build() {
            const container = $el('div', {
                id: 'pixiv-user-batch-ui',
                style: {
                    position: 'fixed', top: '60px', right: '80px', zIndex: 10000,
                    background: 'var(--pixiv-panel-bg, white)', border: '2px solid #28a745', borderRadius: '8px',
                    padding: '15px', boxShadow: '0 4px 20px rgba(0,0,0,0.3)',
                    minWidth: '400px', fontFamily: '-apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif',
                    maxHeight: '80vh', overflowY: 'auto'
                }
            });

            // 标题行（含收起按钮）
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
                innerText: '◀',
                title: t('common.action.collapse', '收起'),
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
            const title = $el('div', {
                id: 'batch-ui-title',
                innerText: t('user.title', '🖼️ Pixiv User 批量下载器'),
                style: {fontWeight: 'bold', color: 'var(--pixiv-panel-text, #333)', textAlign: 'center', fontSize: '16px', flex: '1'}
            });
            collapseBtn.addEventListener('click', () => this.manualToggleCollapse());
            titleRow.appendChild(collapseBtn);
            titleRow.appendChild(title);
            titleRow.appendChild(buildLangSwitcher());

            // 收起后的悬浮按钮
            const existingFab = document.getElementById('user-batch-mini-fab');
            if (existingFab) existingFab.remove();
            const miniFab = $el('button', {
                id: 'user-batch-mini-fab',
                innerText: '🖼️',
                title: t('user.fab.title', 'User批量下载器'),
                style: {
                    display: 'none',
                    position: 'fixed',
                    top: '60px',
                    right: '20px',
                    zIndex: '10001',
                    background: '#28a745',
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
                    <label style="font-size: 12px; margin-right: 10px; width: 120px;">${t('user.setting.interval', '作品间隔:')}</label>
                    <input type="number" id="download-interval" min="0" value="${CONFIG.DEFAULT_INTERVAL}"
                           style="width: 60px; padding: 4px; border: 1px solid var(--pixiv-panel-line, #ddd); border-radius: 4px 0 0 4px;">
                    <button id="interval-unit-btn" style="padding: 4px 7px; font-size: 12px; font-weight: bold; border: 1px solid var(--pixiv-panel-line, #ddd); border-left: none; border-radius: 0 4px 4px 0; background: var(--pixiv-panel-surface, #f0f0f0); cursor: pointer;">s</button>
                </div>
                <div style="display: flex; align-items: center; margin-bottom: 8px;">
                    <label style="font-size: 12px; margin-right: 10px; width: 120px;">${t('user.setting.image-delay', '图片间隔:')}</label>
                    <input type="number" id="image-delay" min="0" value="0"
                           style="width: 60px; padding: 4px; border: 1px solid var(--pixiv-panel-line, #ddd); border-radius: 4px 0 0 4px;">
                    <button id="image-delay-unit-btn" style="padding: 4px 7px; font-size: 12px; font-weight: bold; border: 1px solid var(--pixiv-panel-line, #ddd); border-left: none; border-radius: 0 4px 4px 0; background: var(--pixiv-panel-surface, #f0f0f0); cursor: pointer;">ms</button>
                </div>
                <div style="display: flex; align-items: center; margin-bottom: 8px;">
                    <label style="font-size: 12px; margin-right: 10px; width: 120px;">${t('user.setting.concurrent', '最大并发数:')}</label>
                    <input type="number" id="max-concurrent" min="1" value="${CONFIG.DEFAULT_CONCURRENT}"
                           style="width: 60px; padding: 4px; border: 1px solid var(--pixiv-panel-line, #ddd); border-radius: 4px;">
                </div>
                <div style="display: flex; align-items: center;">
                    <label style="font-size: 12px; margin-right: 10px; width: 120px; cursor:pointer;">
                        <input type="checkbox" id="skip-history" style="vertical-align: middle;"> ${t('user.setting.skip-history', '跳过历史下载')}
                    </label>
                    <label style="font-size: 12px; cursor:pointer; margin-left:15px; color:var(--pixiv-panel-danger, #d63384);">
                        <input type="checkbox" id="r18-only" style="vertical-align: middle;"> ${t('user.setting.r18-only', '仅下载R18作品')}
                    </label>
                </div>
                <div id="verify-history-files-row" style="display:none; align-items:center; margin-top: 8px; margin-bottom: 8px;">
                    <label style="font-size: 12px; cursor:pointer;">
                        <input type="checkbox" id="verify-history-files" style="vertical-align: middle;"> ${t('user.setting.verify-history-files', '实际目录检测')}
                    </label>
                    ${createHelpIcon(t('common.option.verify-history-files.tooltip', VERIFY_HISTORY_FILES_TOOLTIP)).outerHTML}
                </div>
                <div id="redownload-deleted-row" style="display:none; align-items:center; margin-top: 8px; margin-bottom: 8px;">
                    <label style="font-size: 12px; cursor:pointer;">
                        <input type="checkbox" id="redownload-deleted" style="vertical-align: middle;"> ${t('user.setting.redownload-deleted', '允许已删除的作品被重新下载')}
                    </label>
                    ${createHelpIcon(t('common.option.redownload-deleted.tooltip', '通过画廊删除的作品会保留删除标记：不勾选（默认）时视为已下载而跳过，原因为「已经下载过，但被删除」；勾选后重新下载，成功后删除标记自动清除')).outerHTML}
                </div>
                <div style="display: flex; align-items: center; margin-top: 8px; margin-bottom: 8px;">
                    <label style="font-size: 12px; cursor:pointer;">
                        <input type="checkbox" id="bookmark-after-dl" style="vertical-align: middle;"> ${t('user.setting.bookmark', '下载后自动收藏')}
                    </label>
                </div>
                <div id="user-kind-switcher" role="radiogroup" style="display:flex;gap:0;margin:6px 0 10px;border:1px solid #28a745;border-radius:6px;overflow:hidden;">
                    <label data-kind="illust" style="flex:1;text-align:center;font-size:12px;padding:6px 4px;cursor:pointer;">
                        <input type="radio" name="ub-kind" value="illust" style="display:none;"> ${t('user.kind.illust', '插画+漫画+动图')}
                    </label>
                    <label data-kind="novel" style="flex:1;text-align:center;font-size:12px;padding:6px 4px;cursor:pointer;border-left:1px solid #28a745;">
                        <input type="radio" name="ub-kind" value="novel" style="display:none;"> ${t('user.kind.novel', '小说')}
                    </label>
                </div>
                <div id="user-novel-settings" style="display:none;margin:6px 0 10px;padding-top:8px;border-top:1px dashed var(--pixiv-panel-line, #ddd);">
                    <div style="font-size:12px;font-weight:bold;color:var(--pixiv-panel-teal, #0d9488);margin-bottom:8px;">${t('user.novel.settings-title', '📕 小说设置')}</div>
                    <div style="display:flex;align-items:center;">
                        <label style="font-size:12px;margin-right:10px;width:120px;">${t('user.novel.format-label', '小说格式:')}</label>
                        <select id="novel-format" style="flex:1;padding:4px;border:1px solid var(--pixiv-panel-line, #ddd);border-radius:4px;font-size:12px;">
                            <option value="txt">${t('user.novel.format-txt', '纯文本（TXT）')}</option>
                            <option value="html">${t('user.novel.format-html', '网页（HTML）')}</option>
                            <option value="epub">${t('user.novel.format-epub', '电子书（EPUB）')}</option>
                        </select>
                    </div>
                    <div style="display:flex;align-items:center;margin-top:8px;">
                        <label style="font-size:12px;margin-right:10px;width:120px;cursor:pointer;">
                            <input type="checkbox" id="novel-merge" style="vertical-align:middle;margin-right:4px;">${t('user.novel.merge-label', '系列生成合订本')}</label>
                        <select id="novel-merge-format" style="flex:1;padding:4px;border:1px solid var(--pixiv-panel-line, #ddd);border-radius:4px;font-size:12px;">
                            <option value="epub">${t('user.novel.merge-format-epub', '电子书（EPUB，推荐）')}</option>
                            <option value="txt">${t('user.novel.merge-format-txt', '纯文本（TXT）')}</option>
                            <option value="html">${t('user.novel.merge-format-html', '网页（HTML）')}</option>
                        </select>
                    </div>
                    <div style="font-size:11px;color:var(--pixiv-panel-muted, #888);line-height:1.5;margin-top:6px;">${t('user.novel.merge-format-hint', '推荐 EPUB：内嵌封面与插图、按「小说 → 章节」生成可跳转的多级目录、带书名/作者/简介等信息可在阅读器书架显示；TXT/HTML 为无插图的纯文本 / 单页备选。')}</div>
                </div>
                <div style="display: flex; align-items: center; margin-bottom: 10px;">
                    <label style="font-size: 12px; margin-right: 10px; width: 120px;">${t('user.setting.server', '服务器地址:')}</label>
                    <input type="text" id="server-base-url" value="${serverBase}" placeholder="http://localhost:6999" style="flex: 1; padding: 4px; border: 1px solid var(--pixiv-panel-line, #ddd); border-radius: 4px; font-size: 12px;">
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
                    id: 'fetch-all-btn',
                    text: t('user.button.fetch-all', '📥 获取该画师所有作品'),
                    bgColor: '#17a2b8',
                    onClick: () => this.handleFetch(false)
                },
                {
                    id: 'fetch-new-btn',
                    text: t('user.button.fetch-new', '🆕 获取并仅下载新作品'),
                    bgColor: '#6610f2',
                    onClick: () => this.handleFetch(true)
                },
                {
                    id: 'start-btn',
                    text: t('user.button.start', '🚀 开始批量下载'),
                    bgColor: '#28a745',
                    onClick: () => this.handleStart()
                },
                {
                    id: 'retry-btn',
                    text: t('user.button.retry', '🔁 重新下载失败的作品'),
                    bgColor: '#17a2b8',
                    onClick: () => this.handleRetry()
                },
                {
                    id: 'pause-btn',
                    text: t('common.button.pause', '⏸️ 暂停下载'),
                    bgColor: '#ffc107',
                    onClick: () => this.handlePause(),
                    disabled: true
                },
                {
                    id: 'export-btn',
                    text: t('user.button.export', '📤 导出下载列表'),
                    bgColor: '#007bff',
                    onClick: () => this.handleExport()
                },
                {
                    id: 'export-failed-btn',
                    text: t('user.button.export-failed', '📋 导出未下载列表'),
                    bgColor: '#6610f2',
                    onClick: () => this.handleExportFailed()
                },
                {
                    id: 'clear-btn',
                    text: t('user.button.clear', '🗑️ 清除队列'),
                    bgColor: '#6c757d',
                    onClick: () => this.handleClear()
                }
            ];

            buttons.forEach(btnConfig => {
                const button = $el('button', {
                    id: btnConfig.id, innerText: btnConfig.text,
                    style: {
                        width: '100%',
                        background: btnConfig.bgColor,
                        color: btnConfig.bgColor === '#ffc107' ? 'black' : 'white',
                        border: 'none',
                        padding: '10px',
                        borderRadius: '5px',
                        cursor: 'pointer',
                        fontSize: '14px'
                    }
                });
                button.disabled = !!btnConfig.disabled;
                button.addEventListener('click', btnConfig.onClick);
                buttonContainer.appendChild(button);
            });

            const currentDownload = $el('div', {
                style: {
                    marginBottom: '10px',
                    padding: '8px',
                    background: 'var(--pixiv-panel-surface, #f8f9fa)',
                    borderRadius: '5px',
                    borderLeft: '4px solid #007bff',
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

            // 配额栏（多人模式启用时显示）
            const quotaBar = $el('div', {
                id: 'pixiv-quota-bar',
                style: {
                    display: 'none', marginBottom: '10px', padding: '6px 8px',
                    background: 'var(--pixiv-panel-surface, #f8f9fa)', borderRadius: '5px', fontSize: '11px', color: 'var(--pixiv-panel-text, #555)'
                }
            });

            // 压缩包下载卡片（配额超出时显示）
            const archiveCard = $el('div', {
                id: 'pixiv-archive-card',
                style: {
                    display: 'none', marginBottom: '10px', padding: '10px',
                    background: 'var(--pixiv-panel-warning-bg, #fff8e1)', border: '2px solid #ffc107',
                    borderRadius: '5px', fontSize: '12px'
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
                title, status, stats, currentDownload, queueContainer,
                interval: container.querySelector('#download-interval'),
                imageDelay: container.querySelector('#image-delay'),
                concurrent: container.querySelector('#max-concurrent'),
                skipHistory: container.querySelector('#skip-history'),
                verifyHistoryFiles: container.querySelector('#verify-history-files'),
                verifyHistoryFilesRow: container.querySelector('#verify-history-files-row'),
                redownloadDeleted: container.querySelector('#redownload-deleted'),
                redownloadDeletedRow: container.querySelector('#redownload-deleted-row'),
                r18Only: container.querySelector('#r18-only'),
                bookmarkAfterDl: container.querySelector('#bookmark-after-dl'),
                novelFormat: container.querySelector('#novel-format'),
                novelMerge: container.querySelector('#novel-merge'),
                novelMergeFormat: container.querySelector('#novel-merge-format'),
                kindSwitcher: container.querySelector('#user-kind-switcher'),
                novelSettings: container.querySelector('#user-novel-settings'),
                fetchAllBtn: container.querySelector('#fetch-all-btn'),
                fetchNewBtn: container.querySelector('#fetch-new-btn'),
                serverBaseInput: container.querySelector('#server-base-url'),
                startBtn: container.querySelector('#start-btn'),
                pauseBtn: container.querySelector('#pause-btn')
            };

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
            if (this.elements.bookmarkAfterDl) {
                bindChange(this.elements.bookmarkAfterDl, (e) => this.manager && this.manager.setBookmark(e.target.checked));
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
                this.elements.kindSwitcher.querySelectorAll('input[name="ub-kind"]').forEach(radio => {
                    radio.addEventListener('change', (e) => {
                        if (!this.manager || !e.target.checked) return;
                        this.manager.setUserKind(e.target.value);
                        this.applyKindUI();
                    });
                });
            }
            bindChange(this.elements.interval, (e) => this.manager && this.manager.setInterval(e.target.value));
            bindChange(this.elements.imageDelay, (e) => this.manager && this.manager.setImageDelay(e.target.value));
            bindChange(this.elements.concurrent, (e) => this.manager && this.manager.setConcurrent(e.target.value));

            // 图片间隔单位切换
            const imageDelayUnitBtn = container.querySelector('#image-delay-unit-btn');
            if (imageDelayUnitBtn) {
                imageDelayUnitBtn.addEventListener('click', () => {
                    if (!this.manager) return;
                    const cur = parseFloat(this.elements.imageDelay.value) || 0;
                    const curUnit = this.manager.globalSettings.imageDelayUnit;
                    if (curUnit === 's') {
                        this.manager.setImageDelayUnit('ms');
                        this.elements.imageDelay.value = Math.round(cur * 1000);
                        imageDelayUnitBtn.textContent = 'ms';
                    } else {
                        this.manager.setImageDelayUnit('s');
                        this.elements.imageDelay.value = +(cur / 1000).toFixed(3);
                        imageDelayUnitBtn.textContent = 's';
                    }
                    this.manager.setImageDelay(this.elements.imageDelay.value);
                });
                this.elements.imageDelayUnitBtn = imageDelayUnitBtn;
            }

            const unitBtn = container.querySelector('#interval-unit-btn');
            if (unitBtn) {
                unitBtn.addEventListener('click', () => {
                    if (!this.manager) return;
                    const cur = parseFloat(this.elements.interval.value) || 0;
                    const curUnit = this.manager.globalSettings.intervalUnit;
                    if (curUnit === 's') {
                        this.manager.setIntervalUnit('ms');
                        this.elements.interval.value = Math.round(cur * 1000);
                        unitBtn.textContent = 'ms';
                    } else {
                        this.manager.setIntervalUnit('s');
                        this.elements.interval.value = +(cur / 1000).toFixed(3);
                        unitBtn.textContent = 's';
                    }
                    this.manager.setInterval(this.elements.interval.value);
                });
                this.elements.intervalUnitBtn = unitBtn;
            }

            const serverBaseInput = container.querySelector('#server-base-url');
            if (serverBaseInput) {
                serverBaseInput.addEventListener('change', (e) => {
                    serverBase = e.target.value.trim().replace(/\/$/, '') || DEFAULT_SERVER;
                    GM_setValue(KEY_SERVER_URL, serverBase);
                });
            }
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

        // ---- 配额 UI 方法 ----

        updateQuotaBar(info) {
            const bar = document.getElementById('pixiv-quota-bar');
            if (!bar || !info || !info.enabled) return;
            const pct = Math.min(100, Math.round(info.artworksUsed / info.maxArtworks * 100));
            const color = pct >= 90 ? '#dc3545' : pct >= 70 ? '#ffc107' : '#28a745';
            const resetTxt = info.resetSeconds > 0
                ? t('common.quota.reset', ' | 重置剩余：{time}', {time: this._fmtSeconds(info.resetSeconds)}) : '';
            bar.style.display = 'block';
            bar.innerHTML = `<div style="display:flex;align-items:center;gap:6px;">
              <span style="white-space:nowrap;">${t('common.quota.summary', '配额：{used}/{max} 个作品', {
                used: info.artworksUsed,
                max: info.maxArtworks
            })}</span>
              <div style="flex:1;height:5px;background:var(--pixiv-panel-line, #e0e0e0);border-radius:3px;overflow:hidden;">
                <div style="height:100%;width:${pct}%;background:${color};border-radius:3px;"></div>
              </div>
              <span style="white-space:nowrap;color:var(--pixiv-panel-muted, #888);font-size:10px;">${pct}%${resetTxt}</span>
            </div>`;
        }

        showQuotaExceeded(data, title = '已达到下载限额') {
            this.archiveMonitor.stop();
            const card = document.getElementById('pixiv-archive-card');
            if (!card) return;
            card.style.display = 'block';
            card.innerHTML = `<div style="font-weight:bold;color:var(--pixiv-panel-warning, #856404);margin-bottom:6px;">${translateStatusText(title)}</div>
              <div id="pixiv-ac-status" style="font-size:11px;color:var(--pixiv-panel-muted, #666);">${t('common.archive.preparing', '正在打包已下载文件，请稍候...')}</div>
              <div id="pixiv-ac-dl" style="display:none;margin-top:6px;"></div>
              <div id="pixiv-ac-expired" style="display:none;color:var(--pixiv-panel-danger, #dc3545);font-weight:bold;">${t('common.archive.expired', '下载链接已过期')}</div>`;

            const token = data.archiveToken;
            const expireSec = data.archiveExpireSeconds ?? 3600;
            this._watchArchive(token, expireSec, false);
        }

        restoreArchiveCard(token, expireSec, ready) {
            this.archiveMonitor.stop();
            const card = document.getElementById('pixiv-archive-card');
            if (!card) return;
            card.style.display = 'block';
            card.innerHTML = `<div style="font-weight:bold;color:var(--pixiv-panel-warning, #856404);margin-bottom:6px;">${t('common.archive.restore-title', '已有未下载的压缩包')}</div>
              <div id="pixiv-ac-status" style="font-size:11px;color:var(--pixiv-panel-muted, #666);"></div>
              <div id="pixiv-ac-dl" style="display:none;margin-top:6px;"></div>
              <div id="pixiv-ac-expired" style="display:none;color:var(--pixiv-panel-danger, #dc3545);font-weight:bold;">${t('common.archive.expired', '下载链接已过期')}</div>`;
            if (ready) {
                this._watchArchive(token, expireSec, true);
            } else {
                document.getElementById('pixiv-ac-status').textContent = t('common.archive.preparing', '正在打包已下载文件，请稍候...');
                this._watchArchive(token, expireSec, false);
            }
        }

        _watchArchive(token, expireSec, ready) {
            this.archiveMonitor.watch(token, expireSec, ready, (status, currentToken, base) => {
                const statusEl = document.getElementById('pixiv-ac-status');
                const expired = document.getElementById('pixiv-ac-expired');
                const download = document.getElementById('pixiv-ac-dl');
                if (status === 'ready') this._activateArchiveDl(currentToken, base);
                else if (status === 'expired') {
                    if (expired) expired.style.display = 'block';
                    if (download) download.style.display = 'none';
                    if (statusEl) statusEl.textContent = '';
                } else if (status === 'empty' && statusEl) {
                    statusEl.textContent = t('common.archive.empty', '暂无可打包文件');
                }
            }, remaining => {
                const countdown = document.getElementById('pixiv-ac-countdown');
                if (countdown) countdown.textContent = t('common.archive.validity', '有效期：{time}', {
                    time: this._fmtSeconds(remaining)
                });
            });
        }

        _activateArchiveDl(token, base) {
            const statusEl = document.getElementById('pixiv-ac-status');
            const dlEl = document.getElementById('pixiv-ac-dl');
            if (statusEl) statusEl.textContent = t('common.archive.ready', '压缩包已就绪：');
            if (dlEl) {
                dlEl.style.display = 'block';
                const filename = 'pixiv_download_' + token.substring(0, 8) + '.zip';
                dlEl.innerHTML = `<a href="${base}/api/archive/download/${token}" download="${filename}"
                  style="display:inline-block;padding:5px 12px;background:#28a745;color:white;
                         border-radius:4px;text-decoration:none;font-size:12px;font-weight:bold;">
                  ${t('common.archive.download-link', '下载压缩包')}
                </a>
                <span id="pixiv-ac-countdown" style="font-size:10px;color:var(--pixiv-panel-muted, #888);margin-left:8px;"></span>`;
            }
        }

        _fmtSeconds(s) {
            s = Math.max(0, Math.round(s));
            const h = Math.floor(s / 3600);
            const m = Math.floor((s % 3600) / 60);
            const sec = s % 60;
            if (h > 0) return h + 'h ' + String(m).padStart(2, '0') + 'm ' + String(sec).padStart(2, '0') + 's';
            return String(m).padStart(2, '0') + ':' + String(sec).padStart(2, '0');
        }

        // 新增方法：更新用户信息显示
        setUserInfo(uid, userName = null) {
            this.ensureMounted();
            if (this.elements.title) {
                let displayText;
                if (userName) {
                    displayText = t('user.title.user-name', '🖼️ User: {name}({id})', {name: userName, id: uid});
                } else {
                    displayText = t('user.title.user-id', '🖼️ User: {id}', {id: uid});
                }
                this.elements.title.innerText = displayText;
            }
        }

        async handleFetch(onlyNew) {
            if (!this.manager.userId) return alert(t('user.alert.no-user-id', '未检测到用户ID'));
            const userId = this.manager.userId;
            const signal = this.manager._queueController.signal;
            const requestedBase = serverBase;
            const isCurrent = () => !signal.aborted && userId === this.manager.userId && requestedBase === serverBase;
            const isNovel = this.manager.globalSettings.userKind === 'novel';
            this.setStatus('正在获取作品列表...', 'info');
            try {
                const ids = isNovel
                    ? await Api.getAllUserNovelIds(userId)
                    : await Api.getAllUserArtworkIds(userId);
                if (!isCurrent()) return;
                if (!ids.length) {
                    return this.setStatus(isNovel ? '该用户没有小说' : '该用户没有作品', 'warning');
                }
                const added = this.manager.addItemsToQueue(ids, isNovel ? 'novel' : 'illust');
                this.setStatus(
                    isNovel
                        ? `获取成功：共 ${ids.length} 篇小说，新增 ${added} 篇`
                        : `获取成功：共 ${ids.length} 个作品，新增 ${added} 个`,
                    'success'
                );
                if (onlyNew) {
                    this.elements.skipHistory.checked = true;
                    this.manager.setSkipHistory(true);
                    this.updateSkipHistoryVisibility(true);
                    this.handleStart();
                }
            } catch (e) {
                if (!isCurrent()) return;
                this.setStatus('获取列表失败: ' + e.message, 'error');
            }
        }

        handleStart() {
            this.manager.start();
        }

        handlePause() {
            if (this.manager.isPaused) this.manager.resume(); else this.manager.pause();
        }

        handleRetry() {
            const failed = this.manager.queue.filter(q => q.status === 'failed');
            if (!failed.length) return alert(t('user.alert.no-failed', '当前没有失败的作品！'));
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

        handleExportFailed() {
            const items = this.manager.queue.filter(q => q.status !== 'completed');
            if (items.length === 0) {
                alert(t('user.alert.no-undownloaded', '没有未下载的作品'));
                return;
            }
            const exportContent = items.map(item => (item.kind === 'novel' ? 'https://www.pixiv.net/novel/show.php?id=' + (item.novelId || String(item.id).replace(/^n/, '')) : 'https://www.pixiv.net/artworks/' + item.id)).join('\n');
            const blob = new Blob([exportContent], {type: 'text/plain'});
            const url = URL.createObjectURL(blob);
            const a = document.createElement('a');
            a.href = url;
            a.download = `pixiv_undownloaded_list_${this.manager.userId || 'unknown'}.txt`;
            document.body.appendChild(a);
            a.click();
            document.body.removeChild(a);
            URL.revokeObjectURL(url);
            this.setStatus(`已导出 ${items.length} 个未下载作品`, 'success');
        }

        handleClear() {
            if (confirm(t('user.confirm.clear', '确认强制清除队列？此操作会强制停止并删除所有相关下载任务（包括正在下载中的作品，无论已下载多少），被终止的下载不会被记录，且无法恢复。'))) this.manager.stopAndClear(false);
        }

        handleExport() {
            if (!this.manager.queue || this.manager.queue.length === 0) {
                alert(t('user.alert.queue-empty-export', '队列为空，无内容可导出'));
                return;
            }

            const exportContent = this.manager.queue.map(item => (item.kind === 'novel' ? 'https://www.pixiv.net/novel/show.php?id=' + (item.novelId || String(item.id).replace(/^n/, '')) : 'https://www.pixiv.net/artworks/' + item.id)).join('\n');
            const blob = new Blob([exportContent], {type: 'text/plain'});
            const url = URL.createObjectURL(blob);
            const a = document.createElement('a');
            a.href = url;
            a.download = `pixiv_works_list_${this.manager.userId || 'unknown'}.txt`;
            document.body.appendChild(a);
            a.click();
            document.body.removeChild(a);
            URL.revokeObjectURL(url);
            this.setStatus('导出成功', 'success');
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
                const progressHtml = this._createProgressHtml(q);
                const detailProgress = formatImageDownloadProgressHtml(q.imageProgress, q.status)
                    + formatUgoiraProgressHtml(q.ugoiraProgress, q.status);
                const desc = translateStatusText(q.lastMessage || this._statusText(q.status));
                const descHtml = q.filterSkipped
                    ? escapeHtml(UserscriptDownloadOptions.text('filtered'))
                    : renderQueueDescHtml(q, desc, (s) => this._colorByStatus(s));
                const translationHtml = q.translatePhase
                    ? `<div>${escapeHtml(UserscriptNovelTranslation.label(q))}</div>` : '';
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
                    ? `<span style="background:#0d9488;color:white;border-radius:3px;padding:0 4px;font-size:9px;margin-left:3px;vertical-align:middle;">📕 ${escapeHtml(t('user.novel.tag', '小说'))}</span>`
                    : '';
                const idLabel = isNovel ? `${nid} (Novel)` : q.id;
                item.innerHTML = `<div style="display:flex;justify-content:space-between;align-items:center;"><strong style="flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;margin-right:4px;">${escapeHtml(q.title || 'ID: ' + q.id)}${novelTag}</strong><span style="display:flex;gap:1px;flex-shrink:0;">${linkBtn}${removeBtn}</span></div><div>ID: ${idLabel} | ${descHtml}</div>${translationHtml}${progressHtml}${detailProgress}`;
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

        setCurrent(item) {
            const container = this.elements.currentDownload;
            if (!item) {
                container.innerHTML = `<strong>${t('common.current.label', '当前下载:')}</strong> ${t('common.current.none', '无')}`;
                return;
            }
            const progressHtml = this._createProgressHtml(item, true);
            const detailProgress = formatImageDownloadProgressHtml(item.imageProgress, item.status)
                + formatUgoiraProgressHtml(item.ugoiraProgress, item.status);
            container.innerHTML = `<strong>${t('common.current.label', '当前下载:')}</strong> ${escapeHtml(item.title)} (ID: ${item.id})${progressHtml}${detailProgress}`;
        }

        updateStats(stats) {
            const pendingCount = this.manager.queue.filter(q => ['pending', 'paused', 'idle'].includes(q.status)).length;
            this.elements.stats.textContent = t('common.stats.summary', '队列: {pending} | 成功: {success} | 失败: {failed} | 进行中: {active} | 跳过: {skipped}', {
                pending: pendingCount,
                success: stats.success,
                failed: stats.failed,
                active: stats.active,
                skipped: stats.skipped
            });
        }

        setStatus(msg, type = 'info') {
            this.elements.status.innerText = translateStatusText(msg);
            const color = {
                'info': 'var(--pixiv-panel-info, #007bff)',
                'success': 'var(--pixiv-panel-success, #28a745)',
                'error': 'var(--pixiv-panel-danger, #dc3545)',
                'warning': 'var(--pixiv-panel-warning, #ffc107)'
            }[type] || 'var(--pixiv-panel-muted, #666)';
            this.elements.status.style.color = color;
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
                'completed': 'var(--pixiv-panel-success, #28a745)',
                'downloading': 'var(--pixiv-panel-info, #007bff)',
                'failed': 'var(--pixiv-panel-danger, #dc3545)',
                'paused': 'var(--pixiv-panel-muted, #6c757d)',
                'skipped': 'var(--pixiv-panel-warning, #ffa500)'
            }[status] || 'var(--pixiv-panel-muted, #6c757d)';
        }

        _statusText(status) {
            return {
                'idle': t('common.status.idle', '等待中'),
                'pending': t('common.status.pending', '等待中'),
                'downloading': t('common.status.downloading', '下载中'),
                'completed': t('common.status.completed', '已完成'),
                'failed': t('common.status.failed', '失败'),
                'paused': t('common.status.paused', '暂停中'),
                'skipped': t('common.status.skipped', '已跳过')
            }[status] || status;
        }

        _createProgressHtml(q, isMain = false) {
            if (q.totalImages <= 0) return '';
            const downloadedCount = q.downloadedCount || 0;
            const progressPercent = Math.min(Math.round((downloadedCount / q.totalImages) * 100), 100);
            return `<div style="margin-top: 3px;"><div style="display: flex; justify-content: space-between; font-size: 9px; margin-bottom: 2px;"><span>${isMain ? t('common.progress.current', '已下载 {count} 张 / 共 {total} 张', {
                count: downloadedCount,
                total: q.totalImages
            }) : t('common.progress.downloaded', '已下载: {count}/{total}', {
                count: downloadedCount,
                total: q.totalImages
            })}</span><span>${progressPercent}%</span></div><div style="width: 100%; height: ${isMain ? '6px' : '4px'}; background: var(--pixiv-panel-line, #e0e0e0); border-radius: 2px; overflow: hidden;"><div style="height: 100%; background: ${isMain ? '#28a745' : '#007bff'}; width: ${progressPercent}%; transition: width 0.3s ease;"></div></div></div>`;
        }
    }

    const ui = new UI();
    const manager = new DownloadManager(ui);
    ui.bindManager(manager);

    PixivUserscriptI18n.onChange(() => {
        if (ui.root) {
            const collapsed = ui._collapsed;
            const userId = manager.userId;
            const userName = manager.userName || username;
            ui.root.remove();
            const fab = document.getElementById('user-batch-mini-fab');
            if (fab) fab.remove();
            ui._build();
            ui.bindManager(manager);
            if (userId) {
                ui.setUserInfo(userId, userName);
            }
            ui.renderQueue(manager.queue);
            ui.updateStats(manager.stats);
            ui.updateButtonsState(manager.isRunning, manager.isPaused);
            ui.setCurrent(manager.queue.find(item => item.status === 'downloading') || null);
            if (quotaInfo && quotaInfo.enabled) {
                ui.updateQuotaBar(quotaInfo);
            }
            ui._collapsed = !collapsed;
            ui.toggleCollapse();
        }
    });
    PixivUserscriptI18n.enrichFromBackend(serverBase);

    // 首次启动提示
    checkExternalServerNotice();

    // 第一步：检查登录状态，结果供后续所有后端操作使用
    const _authPromise = checkLoginStatus();

    // 初始化配额（仅执行一次，且必须在 auth 通过后）
    let quotaInitDone = false;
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

    function maybeInitQuota() {
        if (quotaInitDone) return;
        quotaInitDone = true;
        _authPromise.then(authed => {
            if (!authed) return;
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
                // 恢复已有的压缩包链接
                if (data.archive && data.archive.token) {
                    ui.restoreArchiveCard(data.archive.token, data.archive.expireSeconds,
                        data.archive.status === 'ready');
                }
            }).catch(() => {
            });
        });
    }

    let lastUid = null;
    let userMetaRequest = null;
    setInterval(() => {
        const uid = getCurrentUserId();
        if (uid) {
            ui.ensureMounted();
            if (lastUid !== uid) {
                lastUid = uid;
                username = uid;
                // 先更新用户ID
                manager.initForUser(uid);
                ui.setUserInfo(uid); // 初始只显示ID

                // 异步获取用户名并更新UI
                const request = {};
                userMetaRequest = request;
                Api.getUserMeta(uid).then(name => {
                    if (userMetaRequest !== request) return;
                    username = name || uid;   // 获取失败就用 userId
                    manager.setUserName(username); // 更新manager中的用户名
                    console.log("[Pixiv Batch] Loaded username:", username);
                }).catch(err => {
                    if (userMetaRequest !== request) return;
                    username = uid;
                    manager.setUserName(uid);
                    console.warn(t('log.fetch-username-exception', '获取用户名异常，使用 uid 作为 username'), err);
                });

                // 初始化配额
                maybeInitQuota();
            }
        } else {
            userMetaRequest = null;
            ui.hide();
            lastUid = null;
        }
    }, 1000);

    GM_registerMenuCommand(t('user.menu.open', '强制打开下载面板'), () => {
        ui.ensureMounted();
        if (ui.root) ui.root.style.display = 'block';
    });

    // 当其他面板展开时，自动收起本面板
    document.addEventListener('pixiv_panel_active', e => {
        if (e.detail && e.detail !== 'user' && ui && !ui._collapsed) {
            ui.toggleCollapse();
        }
    });

    // 跨脚本共享折叠状态：仅“收起”跨脚本传播（收一个=全收）；展开不在此级联，
    // 由用户点击本面板 FAB 或导航到用户页按页面类型决定，避免点任意 FAB 误展开本面板
    PixivPanelState.onChange(c => {
        if (c && ui && !ui._collapsed) ui.toggleCollapse();
    });
})();
