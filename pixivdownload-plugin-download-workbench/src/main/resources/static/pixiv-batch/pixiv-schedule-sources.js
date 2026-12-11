'use strict';
(function () {
    const runtime = window.PixivBatch && window.PixivBatch.scheduleSources;
    if (!runtime) return;

    const MODULE_URL = '/pixiv-batch/pixiv-schedule-sources.js';
    const defaults = window.PixivBatch.pixivScheduleDefaults;
    function withDefaults(value, fallback) {
        const result = {...value};
        Object.entries(fallback).forEach(([key, initial]) => {
            if (result[key] == null) result[key] = Array.isArray(initial) ? [...initial] : initial;
        });
        return result;
    }
    const SOURCE = Object.freeze({
        USER_NEW: 'user-new',
        USER_REQUEST: 'user-request',
        SEARCH: 'search',
        SERIES: 'series',
        MY_BOOKMARKS: 'my-bookmarks',
        FOLLOW_LATEST: 'follow-latest',
        COLLECTION: 'collection'
    });
    const FETCH_LIMIT_PRESENTATION = Object.freeze({
        namespace: 'batch',
        watermarkHintKey: 'schedule.pixiv.fetch-limit.hint.watermark',
        perRunHintKey: 'schedule.pixiv.fetch-limit.hint.per-run',
        fullFetchConfirmKey: 'schedule.pixiv.confirm.full-fetch'
    });
    const CREDENTIAL_POLICY_ID = 'pixiv-cookie';
    const CREDENTIAL_STATUS_AUTH_EXPIRED = 'AUTH_EXPIRED';
    const CREDENTIAL_STATUS_OVERUSE_PAUSED = 'OVERUSE_PAUSED';
    const OVERUSE_SUSPEND_REASON = 'POLICY';
    const OVERUSE_SUSPEND_CODE = 'PIXIV_OVERUSE';

    function canonicalSourceType(value) {
        const normalized = value == null ? '' : String(value).trim();
        return SOURCE[normalized] || normalized;
    }

    function parsePixivUserInput(raw) {
        const value = String(raw || '').trim();
        if (!value) return '';
        if (/^\d+$/.test(value)) return value;
        const match = value.match(/\/users\/(\d+)/);
        return match ? match[1] : '';
    }

    function parseParams(task) {
        try {
            const parsed = JSON.parse((task || {}).paramsJson || '{}');
            return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : null;
        } catch (e) {
            return null;
        }
    }

    function taskSourceType(task) {
        return canonicalSourceType(task && (task.sourceType));
    }

    function normalizedQuickSource(context) {
        const value = context && context.quickSource;
        if (!value || typeof value !== 'object') return null;
        const sourceType = canonicalSourceType(value.sourceType || value.type);
        if (!sourceType) return null;
        return {
            sourceType,
            source: value.source && typeof value.source === 'object' ? value.source : {},
            kind: value.kind || defaults.kind,
            label: value.label || ''
        };
    }

    function modeFor(sourceType) {
        if (sourceType === SOURCE.SEARCH) return 'search';
        if (sourceType === SOURCE.SERIES) return 'series';
        if (sourceType === SOURCE.MY_BOOKMARKS
            || sourceType === SOURCE.FOLLOW_LATEST
            || sourceType === SOURCE.COLLECTION) return QUICK_FETCH_MODE;
        return 'user';
    }

    function matches(sourceType, context) {
        const mode = context && context.mode;
        const quick = normalizedQuickSource(context);
        if (mode === QUICK_FETCH_MODE) return !!quick && quick.sourceType === sourceType;
        if (sourceType === SOURCE.USER_REQUEST || sourceType === SOURCE.USER_NEW) {
            if (mode !== 'user') return false;
            let variant = state.settings.userKind;
            if (context.manualPacket && variant !== 'request') {
                const raw = document.getElementById('user-id-input')?.value || '';
                const owner = window.PixivBatch.queueTypes.acquisition(variant, 'user');
                variant = owner?.detectVariant?.(raw, variant) || variant;
            }
            return (sourceType === SOURCE.USER_REQUEST) === (variant === 'request');
        }
        return modeFor(sourceType) === mode;
    }

    function fetchLimitMode(sourceType, source) {
        if (sourceType === SOURCE.USER_NEW || sourceType === SOURCE.USER_REQUEST
            || sourceType === SOURCE.FOLLOW_LATEST) return 'watermark';
        if (sourceType === SOURCE.MY_BOOKMARKS || sourceType === SOURCE.COLLECTION) return 'per-run';
        if (sourceType === SOURCE.SEARCH) {
            return source && Number(source.maxPages) === -1
                && (source.order || defaults.source.order) === 'date_d' ? 'watermark' : 'per-run';
        }
        return null;
    }

    function fetchLimitPresentation(sourceType, source) {
        if (sourceType === SOURCE.SEARCH && Number(source.maxPages) === 1) {
            return {
                ...FETCH_LIMIT_PRESENTATION,
                perRunHintKey: 'schedule.pixiv.fetch-limit.hint.first-page',
                fullFetchConfirmRequired: false
            };
        }
        return FETCH_LIMIT_PRESENTATION;
    }

    function currentSearchMaxPages() {
        const batchSubmode = searchState.submode === 'batch'
            || ((document.querySelector('input[name="search-submode"]:checked') || {}).value === 'batch');
        if (!batchSubmode) return 1;
        const raw = parseInt((document.getElementById('batch-end-page') || {}).value, 10);
        return (isAdmin && raw === -1) ? -1 : Math.max(1, Number.isFinite(raw) ? raw : defaults.source.maxPages);
    }

    function sourceFromUi(sourceType, context) {
        const quick = normalizedQuickSource(context);
        if (context.mode === QUICK_FETCH_MODE) {
            if (!quick || quick.sourceType !== sourceType) {
                throw new Error(bt('batch:schedule.error.quick-source',
                    '请先展开具体的作品列表后再存为计划任务'));
            }
            return {source: quick.source, kind: quick.kind, label: quick.label};
        }
        if (sourceType === SOURCE.USER_NEW || sourceType === SOURCE.USER_REQUEST) {
            const userId = parsePixivUserInput((document.getElementById('user-id-input') || {}).value || '');
            if (!userId) {
                throw new Error(bt('batch:schedule.error.user-id', '请填写有效的画师 ID 或画师主页链接'));
            }
            const kind = sourceType === SOURCE.USER_REQUEST
                ? 'illust' : (state.settings.userKind === 'novel' ? 'novel' : 'illust');
            const saved = parseParams(context.editingTask)?.source;
            const username = String(userState.userId || '') === String(userId) && userState.verifiedUsername
                ? String(userState.username) : String(saved?.userId || '') === String(userId) ? String(saved.username || '') : '';
            return {source: {userId, username}, kind, label: ''};
        }
        if (sourceType === SOURCE.SEARCH) {
            const word = ((document.getElementById('search-word') || {}).value || '').trim();
            if (!word) throw new Error(bt('batch:schedule.error.word', '请填写搜索关键词'));
            const uiMode = (document.getElementById('search-content-filter') || {}).value || defaults.filters.content;
            const sMode = (document.querySelector('input[name="search-smode"]:checked') || {}).value || defaults.source.sMode;
            const order = (document.querySelector('input[name="search-order"]:checked') || {}).value || defaults.source.order;
            const pixivMode = ['r18', 'r18g', 'r18plus'].includes(uiMode) ? 'r18' : uiMode;
            return {
                source: {word, order, mode: pixivMode, sMode, maxPages: currentSearchMaxPages()},
                kind: state.settings.searchKind === 'novel' ? 'novel' : 'illust',
                label: ''
            };
        }
        if (sourceType === SOURCE.SERIES) {
            if (context.manualPacket) {
                const raw = String(document.getElementById('series-input-url')?.value || '').trim();
                const parsed = context.manualSeries || (typeof parseSeriesInput === 'function' ? parseSeriesInput(raw) : null);
                if (parsed?.seriesId != null) return {source: {seriesId: String(parsed.seriesId)}, kind: parsed.type};
                const resolved = seriesState.resolvedInput;
                if (resolved?.value === raw && resolved.kind === seriesState.kind) {
                    return {source: {seriesId: String(resolved.seriesId)}, kind: resolved.kind};
                }
                if (parsed?.resolveWorkId != null) {
                    return {source: {resolveWorkId: String(parsed.resolveWorkId)}, kind: parsed.type};
                }
                throw new Error(bt('batch:status.series-url-invalid', '请输入当前数据来源支持的系列、合集或关联作品 URL'));
            }
            if (!seriesState.seriesId) {
                throw new Error(bt('batch:schedule.error.series-id', '请先在上方解析并预览系列'));
            }
            return {
                source: {seriesId: String(seriesState.seriesId)},
                kind: seriesState.kind === 'novel' ? 'novel' : 'illust',
                label: ''
            };
        }
        throw new Error(bt('batch:schedule.error.mode', '当前模式不支持创建计划任务'));
    }

    function capture(sourceType, context) {
        if (typeof window.PixivBatch.pixivScheduleCapture === 'function') {
            context = window.PixivBatch.pixivScheduleCapture(context);
        }
        const selected = sourceFromUi(sourceType, context);
        syncSettings();
        const limitMode = fetchLimitMode(sourceType, selected.source);
        let fetchLimit = defaults.fetchLimit;
        if (limitMode) {
            const raw = parseInt((document.getElementById('sch-fetch-limit') || {}).value, 10);
            fetchLimit = Number.isFinite(raw) && raw > 0 ? raw : defaults.fetchLimit;
        }
        const existing = context.editingTask ? parseParams(context.editingTask) || {} : {};
        const filters = {...existing.filters, ...window.PixivBatch.snapshotPixivFilters(context.manualPacket)};
        // 缺省内容范围另有凭证降级语义；未改动该筛选时保留字段缺席。
        if (context.editingTask && filters.content === (existing.filters?.content
            ?? existing.source?.mode ?? defaults.filters.content)) {
            if (existing.filters?.content == null) delete filters.content;
            if (sourceType === SOURCE.SEARCH) {
                if (existing.source?.mode == null) delete selected.source.mode;
                else selected.source.mode = existing.source.mode;
            }
        }
        const download = {...existing.download, ...window.PixivBatch.snapshotPixivDownload()};
        if (context.manualPacket) {
            // 手动下载包的并发数和三种间隔由队列设置决定，不随包保存。
            ['concurrent', 'intervalMs', 'imageDelayMs', 'pageDelayMs'].forEach(key => delete download[key]);
            if (sourceType === SOURCE.SEARCH) {
                selected.source.mode = ['r18', 'r18g', 'r18plus'].includes(filters.content) ? 'r18' : filters.content;
            }
            fetchLimit = 0;
            if (sourceType === SOURCE.SEARCH && context.pageRange) {
                const {start, end} = context.pageRange;
                selected.source.startPage = start;
                selected.source.maxPages = end === -1 ? 1 : end - start + 1;
            }
        }
        return {
            params: {
                ...existing,
                kind: selected.kind,
                source: {...existing.source, ...selected.source,
                    ...(!context.editingTask ? {acquisitionMode: context.mode === QUICK_FETCH_MODE ? 'quick' : context.mode} : {}),
                    ...(context.mode === QUICK_FETCH_MODE && sourceType !== SOURCE.FOLLOW_LATEST ? {myPixiv: true} : {})},
                filters,
                download,
                fetchLimit
            },
            fetchLimitMode: limitMode,
            fetchLimitPresentation: fetchLimitPresentation(sourceType, selected.source),
            quickLabel: selected.label,
            workType: selected.kind
        };
    }

    async function prepareDefinition(params, context, lease) {
        if (context.manualPacket && params.source.acquisitionMode === 'series' && params.source.resolveWorkId) {
            const types = window.PixivBatch.queueTypes;
            const acquisition = types.acquisition(params.kind, 'series');
            const owner = types.acquisitionLease(params.kind, 'series');
            lease.assertCurrent();
            owner.assertCurrent();
            const seriesId = await acquisition.resolveSeriesId(params.source.resolveWorkId, {
                signal: AbortSignal.any([lease.signal, owner.signal])
            });
            lease.assertCurrent();
            owner.assertCurrent();
            if (seriesId == null || !String(seriesId).trim()) throw new Error(bt('batch:status.series-url-invalid'));
            return {...params, source: {acquisitionMode: 'series', seriesId: String(seriesId)}};
        }
        if (params.source.acquisitionMode !== 'user') return params;
        if (context.manualPacket && typeof params.source.username === 'string' && params.source.username.trim()) return params;
        const saved = parseParams(context.editingTask)?.source;
        if (String(saved?.userId || '') === String(params.source.userId)
                && typeof saved?.username === 'string' && saved.username.trim() && saved.username.length <= 512) {
            return {...params, source: {...params.source, username: saved.username}};
        }
        const request = context.request || {};
        let headers = {'Content-Type': 'application/json'};
        if (request.credential) headers['X-Acquisition-Credential'] = request.credential;
        else if (request.savedCredentialSelection) {
            const ids = request.savedCredentialSelection.ids;
            const selected = Array.isArray(ids) && ids.length ? window.PixivCredentials?.headers(ids) : null;
            if (!selected) throw new Error(bt('batch:schedule.error.no-credential', '当前来源没有可用的已保存凭证'));
            headers = {...headers, ...selected};
        }
        const types = window.PixivBatch.queueTypes;
        const acquisition = types.acquisition(params.kind, 'user');
        const acquisitionLease = types.acquisitionLease(params.kind, 'user');
        lease.assertCurrent();
        acquisitionLease.assertCurrent();
        const username = await acquisition.fetchMeta(params.source.userId, {
            signal: AbortSignal.any([lease.signal, acquisitionLease.signal]),
            requestInit: context.manualPacket ? undefined : {method: 'POST', headers, body: JSON.stringify({
                sourceType: lease.sourceType, activationToken: lease.activationToken,
                taskId: request.taskId, expectedStateVersion: request.expectedStateVersion,
                useTaskCredential: request.useTaskCredential === true, proxy: request.proxy || null
            })}
        });
        lease.assertCurrent();
        acquisitionLease.assertCurrent();
        if (typeof username !== 'string' || !username.trim()) {
            throw new Error(bt('batch:status.user-display-fetch-failed',
                'ID: {id}（获取用户名失败）', {id: params.source.userId}));
        }
        return {...params, source: {...params.source, username}};
    }

    function preview(sourceType, context) {
        const quick = normalizedQuickSource(context);
        if (quick && quick.sourceType === sourceType) {
            return {
                label: quick.label,
                fetchLimitMode: fetchLimitMode(sourceType, quick.source),
                fetchLimitPresentation: fetchLimitPresentation(sourceType, quick.source)
            };
        }
        let source = {};
        if (sourceType === SOURCE.SEARCH) {
            source = {
                maxPages: currentSearchMaxPages(),
                order: (document.querySelector('input[name="search-order"]:checked') || {}).value || defaults.source.order
            };
        }
        return {
            label: '',
            fetchLimitMode: fetchLimitMode(sourceType, source),
            fetchLimitPresentation: fetchLimitPresentation(sourceType, source)
        };
    }

    function setRadio(name, value) {
        const radio = document.querySelector(`input[name="${name}"][value="${value}"]`);
        if (radio) radio.checked = true;
    }

    function applyKind(modePrefix, kind) {
        const value = kind === 'novel' ? 'novel' : (kind === 'request' ? 'request' : 'illust');
        if (modePrefix === 'user') state.settings.userKind = value;
        else state.settings.searchKind = value;
        const controls = window.PixivBatch && window.PixivBatch.modeControls;
        if (controls) {
            controls.selectSource(modePrefix, 'pixiv', false);
            controls.selectType(modePrefix, value === 'request' ? 'illust' : value, false);
            const mode = window.PixivBatch.modes && window.PixivBatch.modes[modePrefix];
            const applyAvailability = modePrefix === 'user'
                ? mode && mode.applyUserSourceKindAvailability
                : mode && mode.applySearchSourceKindAvailability;
            if (typeof applyAvailability === 'function') applyAvailability();
        }
        const radio = document.querySelector(`input[name="${modePrefix}-kind"][value="${value}"]`);
        if (radio) radio.checked = true;
        applyKindSwitcherUI(`${modePrefix}-kind-switcher`, value);
    }

    function selectSeriesDataSource() {
        const seriesMode = window.PixivBatch && window.PixivBatch.modes
            && window.PixivBatch.modes.series;
        if (seriesMode && typeof seriesMode.selectSeriesDataSource === 'function') {
            seriesMode.selectSeriesDataSource('pixiv');
        }
    }

    function applyDownload(value, controls = true, maxPages) {
        const download = withDefaults(value, defaults.download);
        Object.assign(state.settings, window.PixivMediaSettings.snapshot(download));
        Object.assign(state.settings, {
            fileNameTemplate: download.fileNameTemplate,
            pathOverflowAction: download.pathOverflowAction,
            bookmark: !!download.bookmark,
            collectionId: download.collectionId ?? null,
            concurrent: download.concurrent,
            interval: download.intervalMs,
            intervalUnit: 'ms',
            imageDelay: download.imageDelayMs,
            pageDelayMs: download.pageDelayMs ?? null,
            imageDelayUnit: 'ms',
            verifyHistoryFiles: !!download.verifyFiles,
            skipHistory: download.skipHistory,
            redownloadDeleted: !!download.redownloadDeleted,
            novelFormat: download.novelFormat,
            mergeNovelSeries: !!download.novelMerge,
            mergeNovelFormat: download.novelMergeFormat,
            novelAutoTranslate: !!download.novelAutoTranslate,
            novelTranslateLang: download.novelTranslateLanguage,
            novelTranslateSeg: download.novelTranslateSegmentSize
        });
        if (!controls) return;
        window.PixivBatch.queueTypes.contributionsOf('settings').forEach(setting => {
            if (typeof setting.mount === 'function') setting.mount(document.getElementById('type-output-settings'));
        });
        state.settings.pathOverflowAction = download.pathOverflowAction;
        const delay = document.getElementById('s-page-delay');
        if (delay) {
            delay.defaultValue = String(window.PixivBatch.defaultSearchPageDelay(maxPages));
            delay.value = state.settings.pageDelayMs ?? delay.defaultValue;
        }
        const pathAction = document.getElementById('s-path-overflow-action');
        if (pathAction) pathAction.value = download.pathOverflowAction;
        if (typeof download.fileNameTemplate === 'string') {
            const field = document.getElementById('s-file-name-template');
            if (field) field.value = download.fileNameTemplate;
        }
        const bm = document.getElementById('s-bookmark');
        if (bm) bm.checked = !!download.bookmark;
        const col = document.getElementById('s-collection');
        if (col) col.value = download.collectionId != null ? String(download.collectionId) : '';
        const fmt = document.getElementById('s-novel-format');
        if (fmt && download.novelFormat) fmt.value = download.novelFormat;
        const merge = document.getElementById('s-novel-merge');
        if (merge) merge.checked = !!download.novelMerge;
        const mergeFormat = document.getElementById('s-novel-merge-format');
        if (mergeFormat && download.novelMergeFormat) mergeFormat.value = download.novelMergeFormat;
        const translate = document.getElementById('s-novel-auto-translate');
        if (translate) {
            translate.checked = !!download.novelAutoTranslate;
            state.settings.novelAutoTranslate = !!download.novelAutoTranslate;
        }
        const language = document.getElementById('s-novel-translate-lang');
        if (language && typeof download.novelTranslateLanguage === 'string') {
            language.value = download.novelTranslateLanguage;
            state.settings.novelTranslateLang = download.novelTranslateLanguage;
        }
        const segment = document.getElementById('s-novel-translate-seg');
        if (segment && Number.isFinite(download.novelTranslateSegmentSize)
            && download.novelTranslateSegmentSize >= 0) {
            segment.value = download.novelTranslateSegmentSize;
            state.settings.novelTranslateSeg = download.novelTranslateSegmentSize;
        }
        const concurrent = document.getElementById('s-concurrent');
        if (concurrent && Number.isFinite(download.concurrent) && download.concurrent >= 1) {
            concurrent.value = download.concurrent;
            state.settings.concurrent = download.concurrent;
        }
        if (Number.isFinite(download.intervalMs) && download.intervalMs >= 0) {
            const field = document.getElementById('s-interval');
            const unit = document.getElementById('s-interval-unit');
            const ms = Math.round(download.intervalMs);
            if (field) field.value = ms;
            if (unit) unit.textContent = 'ms';
            state.settings.intervalUnit = 'ms';
            state.settings.interval = ms;
        }
        if (Number.isFinite(download.imageDelayMs) && download.imageDelayMs >= 0) {
            const field = document.getElementById('s-image-delay');
            const unit = document.getElementById('s-image-delay-unit');
            const ms = Math.round(download.imageDelayMs);
            if (field) field.value = ms;
            if (unit) unit.textContent = 'ms';
            state.settings.imageDelayUnit = 'ms';
            state.settings.imageDelay = ms;
        }
        const verify = document.getElementById('s-verify-files');
        if (verify) {
            verify.checked = !!download.verifyFiles;
            state.settings.verifyHistoryFiles = !!download.verifyFiles;
        }
        const redownload = document.getElementById('s-redownload-deleted');
        if (redownload) {
            redownload.checked = !!download.redownloadDeleted;
            state.settings.redownloadDeleted = !!download.redownloadDeleted;
        }
        updateMergeFormatVisibility();
        updateNovelTranslateVisibility();
    }

    function restore(sourceType, task) {
        const params = parseParams(task);
        if (!params) throw new Error(bt('batch:schedule.snapshot.error.parse', '任务快照解析失败'));
        const kind = params.kind === 'novel' ? 'novel' : (params.kind === 'mixed' ? 'mixed' : defaults.kind);
        const source = sourceType === SOURCE.SEARCH
            ? withDefaults(params.source, defaults.source)
            : sourceType === SOURCE.MY_BOOKMARKS
                ? withDefaults(params.source, {rest: defaults.source.rest}) : params.source || {};
        const filters = withDefaults(params.filters, defaults.filters);
        const targetMode = source.myPixiv === true ? QUICK_FETCH_MODE : modeFor(sourceType);
        const restored = {
            mode: targetMode, params: {...params, source}, kind,
            accountKey: String(task.credentialPolicy?.accountKey || ''),
            filters: normalizeSearchFilters({
                content: params.filters?.content ?? source.mode ?? defaults.filters.content,
                ai: filters.aiFilter, type: filters.typeFilter,
                pageMin: filters.pagesMin, pageMax: filters.pagesMax,
                bookmarkMin: filters.bookmarksMin, bookmarkMax: filters.bookmarksMax,
                wordsMin: filters.wordsMin, wordsMax: filters.wordsMax,
                tagsExact: filters.tagsExact, tagsFuzzy: filters.tagsFuzzy
            }),
            quickSource: targetMode === QUICK_FETCH_MODE ? {
                sourceType, type: sourceType, source, kind,
                label: quickSourceLabel(sourceType, source, kind)
            } : null
        };
        if (typeof window.PixivBatch.pixivScheduleRestore === 'function') {
            applyDownload(params.download, false);
            window.PixivBatch.pixivScheduleRestore(restored, sourceType);
            return restored;
        }
        switchMode(targetMode);
        const quickSource = restored.quickSource;
        if (targetMode === 'user' && sourceType === SOURCE.USER_NEW) {
            applyKind('user', kind);
            const input = document.getElementById('user-id-input');
            if (input) input.value = source.userId || '';
        } else if (targetMode === 'user' && sourceType === SOURCE.USER_REQUEST) {
            applyKind('user', 'request');
            const input = document.getElementById('user-id-input');
            if (input) input.value = source.userId || '';
        } else if (sourceType === SOURCE.SEARCH) {
            applyKind('search', kind);
            const input = document.getElementById('search-word');
            if (input) input.value = source.word || '';
            setRadio('search-order', source.order);
            setRadio('search-smode', source.sMode);
            const maxPages = Number(source.maxPages);
            const batch = maxPages === -1 || maxPages >= 2;
            applySubmodeUI(batch ? 'batch' : 'search', {clear: false});
            const end = document.getElementById('batch-end-page');
            if (end && batch) end.value = maxPages;
        } else if (sourceType === SOURCE.SERIES) {
            selectSeriesDataSource();
            const seriesId = source.seriesId || '';
            const input = document.getElementById('series-input-url');
            if (input) {
                input.value = seriesId
                    ? (kind === 'novel' ? `https://www.pixiv.net/novel/series/${seriesId}` : String(seriesId))
                    : '';
            }
            seriesState.kind = kind;
            seriesState.seriesId = seriesId ? Number(seriesId) : null;
            if (seriesId) loadSeriesPreview();
        }
        applyDownload(params.download || {}, true, source.maxPages);
        setSearchFiltersUI(restored.filters);
        syncSettings();
        applyNovelSettingsVisibility();
        updateExtraFiltersCardVisibility();
        return {mode: targetMode, quickSource, params, kind};
    }

    function valueOrUnset(value) {
        return value == null || value === ''
            ? bt('batch:schedule.snapshot.value.unset', '未设置') : String(value);
    }

    function boolLabel(value) {
        return value ? bt('batch:schedule.snapshot.value.yes', '是') : bt('batch:schedule.snapshot.value.no', '否');
    }

    function listValue(value) {
        const list = Array.isArray(value)
            ? value.map(item => String(item).trim()).filter(Boolean)
            : String(value || '').split(',').map(item => item.trim()).filter(Boolean);
        return list.length ? list.join(', ') : valueOrUnset(null);
    }

    function rangeValue(min, max) {
        const hasMin = min != null && min !== '';
        const hasMax = max != null && max !== '';
        if (hasMin && hasMax) return bt('batch:schedule.snapshot.value.range', '{min} - {max}', {min, max});
        if (hasMin) return bt('batch:schedule.snapshot.value.at-least', '≥ {value}', {value: min});
        if (hasMax) return bt('batch:schedule.snapshot.value.at-most', '≤ {value}', {value: max});
        return bt('batch:schedule.snapshot.value.unlimited', '不限');
    }

    function mapped(value, fallback, values) {
        return values[value || fallback] || valueOrUnset(value);
    }

    function kindLabel(kind) {
        return mapped(kind, '', {
            novel: bt('batch:schedule.kind.novel', '小说'),
            illust: bt('batch:schedule.kind.illust', '插画'),
            mixed: bt('batch:schedule.kind.mixed', '插画+小说')
        });
    }

    function quickSourceLabel(sourceType, source, kind) {
        if (sourceType === SOURCE.MY_BOOKMARKS) {
            const rest = source.rest === 'hide'
                ? bt('batch:quick.schedule.rest.hide', '不公开') : bt('batch:quick.schedule.rest.show', '公开');
            return bt('batch:quick.schedule.source.bookmarks', '我的收藏（{kind}，{rest}）',
                {kind: kindLabel(kind), rest});
        }
        if (sourceType === SOURCE.FOLLOW_LATEST) {
            return bt('batch:quick.title.following-new', '已关注的用户的新作');
        }
        if (sourceType === SOURCE.COLLECTION) {
            return bt('batch:quick.schedule.source.collection', '珍藏集 {name}（ID {id}）',
                {name: source.collectionId, id: source.collectionId});
        }
        return '';
    }

    function collectionLabel(collectionId) {
        if (collectionId == null || collectionId === '') {
            return bt('batch:option.collection.none', '（不加入收藏夹）');
        }
        const id = String(collectionId);
        const select = document.getElementById('s-collection');
        const option = select && select.options
            ? Array.from(select.options).find(item => String(item.value) === id) : null;
        const optionText = option ? (option.textContent || '').trim() : '';
        const idText = bt('batch:schedule.snapshot.value.id', 'ID');
        return optionText ? `${optionText} (${idText} ${id})` : `${idText} ${id}`;
    }

    function sourceRows(sourceType, source) {
        if (sourceType === SOURCE.USER_NEW || sourceType === SOURCE.USER_REQUEST) {
            return [[bt('batch:schedule.snapshot.field.user-id', '画师 ID'), valueOrUnset(source.userId)]];
        }
        if (sourceType === SOURCE.SEARCH) {
            const maxPages = Number(source.maxPages);
            const pageValue = maxPages === -1
                ? bt('batch:schedule.snapshot.value.until-downloaded', '直到遇到已下载作品为止')
                : bt('batch:schedule.snapshot.value.pages-count', '{count} 页',
                    {count: Number.isFinite(maxPages) && maxPages > 0 ? maxPages : defaults.source.maxPages});
            return [
                [bt('batch:schedule.snapshot.field.keyword', '搜索关键词'), valueOrUnset(source.word)],
                [bt('batch:schedule.snapshot.field.search-order', '排序'), mapped(source.order, defaults.source.order, {
                    date_d: bt('batch:search.order.latest', '最新'),
                    date: bt('batch:search.order.oldest', '最旧'),
                    popular_d: bt('batch:search.order.popular', '热门 ⚠')
                })],
                [bt('batch:schedule.snapshot.field.search-mode', '搜索方式'), mapped(source.sMode, defaults.source.sMode, {
                    s_tag: bt('batch:search.mode.tag', '标签'),
                    s_tc: bt('batch:search.mode.title-desc', '标题/描述')
                })],
                [bt('batch:schedule.snapshot.field.pixiv-mode', 'Pixiv 内容范围'), mapped(source.mode, defaults.source.mode, {
                    all: bt('batch:search.content.all', '全部'),
                    safe: bt('batch:search.content.safe', '全年龄'),
                    r18: bt('batch:search.content.r18', 'R-18')
                })],
                [bt('batch:schedule.snapshot.field.max-pages', '发现页数'), pageValue]
            ];
        }
        if (sourceType === SOURCE.SERIES) {
            return [[bt('batch:schedule.snapshot.field.series-id', '系列 ID'), valueOrUnset(source.seriesId)]];
        }
        if (sourceType === SOURCE.MY_BOOKMARKS) {
            return [[bt('batch:schedule.snapshot.field.bookmark-visibility', '收藏可见性'),
                source.rest === 'hide' ? bt('batch:quick.schedule.rest.hide', '不公开')
                    : bt('batch:quick.schedule.rest.show', '公开')]];
        }
        if (sourceType === SOURCE.FOLLOW_LATEST) {
            return [[bt('batch:schedule.snapshot.field.source', '来源'),
                bt('batch:schedule.type.follow-latest', '📰 已关注用户的新作')]];
        }
        if (sourceType === SOURCE.COLLECTION) {
            return [[bt('batch:schedule.snapshot.field.collection-id', '珍藏集 ID'), valueOrUnset(source.collectionId)]];
        }
        return [];
    }

    function summary(sourceType, task) {
        const params = parseParams(task);
        if (!params) throw new Error('invalid Pixiv schedule definition');
        const kind = params.kind === 'novel' ? 'novel' : (params.kind === 'mixed' ? 'mixed' : defaults.kind);
        const source = sourceType === SOURCE.SEARCH
            ? withDefaults(params.source, defaults.source)
            : sourceType === SOURCE.MY_BOOKMARKS
                ? withDefaults(params.source, {rest: defaults.source.rest}) : params.source || {};
        const filters = withDefaults(params.filters, defaults.filters);
        const download = withDefaults(params.download, defaults.download);
        const rows = sourceRows(sourceType, source);
        if (fetchLimitMode(sourceType, source)) {
            rows.push([bt('batch:schedule.snapshot.field.fetch-limit', '抓取上限'),
                typeof params.fetchLimit === 'number' && params.fetchLimit > 0
                    ? bt('batch:schedule.snapshot.value.fetch-limit', '{n} 个作品', {n: params.fetchLimit})
                    : bt('batch:schedule.snapshot.value.fetch-limit-all', '全量（不限）')]);
        }
        const format = value => mapped(value, defaults.download.novelFormat, {
            txt: bt('novel:format.txt', '纯文本（TXT）'),
            html: bt('novel:format.html', '网页（HTML）'),
            epub: bt('novel:format.epub', '电子书（EPUB）')
        });
        const ms = value => Number.isFinite(value) && value >= 0
            ? bt('batch:schedule.snapshot.value.ms', '{ms} ms', {ms: value}) : valueOrUnset(null);
        const concurrent = Number.isFinite(download.concurrent) && download.concurrent >= 1
            ? bt('batch:schedule.snapshot.value.concurrent', '{n} 路并发', {n: download.concurrent})
            : valueOrUnset(null);
        const downloadRows = [
            [bt('batch:label.settings.skip', '跳过已下载作品'), bt('batch:schedule.snapshot.value.always-on', '始终开启')],
            [bt('batch:label.settings.redownload-deleted', '允许已删除的作品被重新下载'), boolLabel(!!download.redownloadDeleted)],
            [bt('batch:label.settings.filename-template', '文件名格式:'), valueOrUnset(download.fileNameTemplate)],
            [bt('batch:path.overflow.label', null), mapped(download.pathOverflowAction, defaults.download.pathOverflowAction, {
                ASK: bt('batch:path.overflow.ask', null), TRUNCATE: bt('batch:path.overflow.truncate', null),
                DEFAULT_NAME: bt('batch:path.overflow.default', null), CANCEL: bt('batch:path.overflow.cancel', null)
            })],
            [bt('batch:label.settings.bookmark', '下载后自动收藏'), boolLabel(!!download.bookmark)],
            [bt('batch:label.settings.collection', '收藏到:'), collectionLabel(download.collectionId)],
            [bt('batch:label.settings.concurrent', '最大并发数:'), concurrent],
            [bt('batch:label.settings.interval', '作品间隔:'), ms(download.intervalMs)]
        ];
        if (sourceType === SOURCE.SEARCH) {
            downloadRows.push([bt('batch:label.settings.page-delay'), ms(download.pageDelayMs ?? window.PixivBatch.defaultSearchPageDelay(source.maxPages))]);
        }
        if (kind !== 'novel') {
            downloadRows.push([bt('batch:label.settings.image-delay', '图片间隔:'), ms(download.imageDelayMs)]);
            downloadRows.push([bt('batch:label.settings.verify', '实际目录检测'), boolLabel(!!download.verifyFiles)]);
        }
        downloadRows.push([bt('novel:batch.format-label', '小说格式'), format(download.novelFormat)]);
        downloadRows.push([bt('novel:batch.merge-label', '系列下载完成后生成合订本'), boolLabel(!!download.novelMerge)]);
        downloadRows.push([bt('novel:batch.merge-format-label', '合订本格式'), format(download.novelMergeFormat)]);
        downloadRows.push([bt('translate:batch.auto-translate-label', '新下载小说自动翻译'), boolLabel(!!download.novelAutoTranslate)]);
        if (download.novelAutoTranslate) {
            downloadRows.push([bt('translate:batch.translate-lang-label', '目标语言:'),
                valueOrUnset(download.novelTranslateLanguage)]);
            downloadRows.push([bt('translate:batch.translate-seg-label', '分段字数:'),
                Number.isFinite(download.novelTranslateSegmentSize) && download.novelTranslateSegmentSize > 0
                    ? String(download.novelTranslateSegmentSize)
                    : bt('batch:schedule.snapshot.value.whole-chapter', '整章一次性')]);
        }
        return {
            kind,
            description: (source.myPixiv || [SOURCE.MY_BOOKMARKS, SOURCE.FOLLOW_LATEST].includes(sourceType)
                ? bt('batch:credentials.my-pixiv') + ' · ' : '') + (quickSourceLabel(sourceType, source, kind)
                || (rows.length ? rows[0].join(bt('common:punctuation.colon', ': ')) : '')),
            sections: [
                {title: bt('batch:schedule.snapshot.section.source', '来源快照'), rows},
                {title: bt('batch:schedule.snapshot.section.filters', '筛选快照'), rows: [
                    [bt('batch:label.search-content-rating', '内容分级'), mapped(filters.content, defaults.filters.content, {
                        all: bt('batch:search.content.all', '全部'),
                        safe: bt('batch:search.content.safe', '全年龄'),
                        r18plus: bt('batch:search.content.r18plus', 'R18+(R-18 + R-18G)'),
                        r18: bt('batch:search.content.r18', 'R-18'),
                        r18g: bt('batch:search.content.r18g', 'R-18G')
                    })],
                    [bt('batch:label.search-ai', 'AI 作品'), mapped(filters.aiFilter, defaults.filters.aiFilter, {
                        all: bt('batch:search.filter.all', '全部'),
                        exclude: bt('batch:search.filter.exclude-ai', '排除 AI'),
                        only: bt('batch:search.filter.only-ai', '仅 AI')
                    })],
                    [bt('batch:label.search-tags-exact', '标签(精确匹配)'), listValue(filters.tagsExact)],
                    [bt('batch:label.search-tags-fuzzy', '标签(模糊匹配)'), listValue(filters.tagsFuzzy)],
                    [bt('batch:label.search-type', '作品类型'), mapped(filters.typeFilter, defaults.filters.typeFilter, {
                        all: bt('batch:search.filter.all', '全部'),
                        illust: bt('batch:search.type.illust', '插画'),
                        manga: bt('batch:search.type.manga', '漫画'),
                        ugoira: bt('batch:search.type.ugoira', '动图')
                    })],
                    [bt('batch:schedule.snapshot.field.pages-range', '页数范围'), rangeValue(filters.pagesMin, filters.pagesMax)],
                    [bt('batch:schedule.snapshot.field.words-range', '字数范围'), rangeValue(filters.wordsMin, filters.wordsMax)],
                    [bt('batch:schedule.snapshot.field.bookmarks-range', '收藏数范围'), rangeValue(filters.bookmarksMin, filters.bookmarksMax)]
                ]},
                {title: bt('batch:schedule.snapshot.section.download', '下载设置快照'), rows: downloadRows}
            ]
        };
    }

    function personalCredential(context = {}, lease = {}) {
        return !context.editingTask && !!context.mode && context.mode === QUICK_FETCH_MODE || parseParams(context.editingTask)?.source?.myPixiv === true
            || [SOURCE.MY_BOOKMARKS, SOURCE.FOLLOW_LATEST].includes(lease.sourceType);
    }

    function credentialReadOnly(context = {}, lease = {}) {
        return context?.editingTask?.credentialBound === true && personalCredential(context, lease);
    }

    function fixedCredentialMessage() {
        return bt('batch:schedule.credential.fixed', '此计划的 Cookie 已固定，不能更换或清除。使用其他 Cookie 请新建计划。');
    }

    function credentialContribution(context = {}, lease = {}) {
        const singleCredential = personalCredential(context, lease);
        const readOnly = credentialReadOnly(context, lease);
        return Object.freeze({
            supportsCredential: true,
            supportsProxy: true,
            singleCredential,
            credentialReadOnly: readOnly,
            defaultCredentialSelection: singleCredential && !context.editingTask
                ? window.PixivCredentials?.accountSelection() : null,
            presentation: Object.freeze({
                boundLabel: bt('batch:schedule.cookie.bound', '已绑定 Cookie'),
                unboundLabel: bt('batch:schedule.cookie.restricted', '受限模式（无 Cookie）'),
                overrideLabel: bt('batch:schedule.action.override', '🔑 指定单独的 代理/cookie'),
                modalTitle: bt('batch:schedule.override.title', '指定单独的 代理/cookie'),
                modalIntro: bt('batch:schedule.override.intro', '为该计划任务指定独立的下载代理与 Cookie；清除专用代理后使用全局代理，清除凭证后解除任务绑定。'),
                proxyToggleLabel: bt('batch:schedule.field.proxy-enabled', '设置单独的代理'),
                credentialToggleLabel: bt('batch:schedule.field.cookie-enabled', '设置单独的cookie'),
                savedCredentialLabel: bt('batch:schedule.action.use-saved-cookie', '使用当前保存的cookie'),
                boundPlaceholder: bt('batch:schedule.field.cookie.placeholder-bound', '已绑定 Cookie（不回显）；留空保持不变，填写则替换'),
                placeholder: bt('batch:schedule.field.cookie.placeholder', '粘贴含 PHPSESSID 的 Cookie，或使用已保存的 Cookie'),
                proxyHint: bt('batch:schedule.field.proxy.hint', '该任务每轮运行中对 Pixiv 的全部访问（发现 / 元数据 / 下载 / 站内信检测）都会改走此 HTTP 代理（host:port）；清除后使用全局代理设置。'),
                credentialHint: readOnly ? fixedCredentialMessage() : bt('batch:schedule.field.cookie.hint', '该任务将使用这份 Cookie 访问 Pixiv（替代默认绑定的 Cookie）。出于安全考虑，已绑定的 Cookie 不会回显。'),
                emptyCredentialMessage: bt('batch:schedule.error.override-cookie-empty', '请填写单独的 Cookie（或点「使用当前保存的cookie」），或取消勾选'),
                namespace: 'batch',
                clearProxyConfirmKey: 'schedule.pixiv.confirm.clear-proxy',
                clearCredentialConfirmKey: 'schedule.pixiv.confirm.clear-cookie'
            })
        });
    }

    function validateCredential(cookie, _context, lease) {
        lease.assertCurrent();
        return /(?:^|;\s*)PHPSESSID=/.test(String(cookie || ''))
            ? null
            : bt('batch:schedule.error.cookie-no-phpsessid', '当前 Cookie 不含 PHPSESSID，无法授权');
    }

    async function credentialHttp(url, init, lease, successStatus) {
        lease.assertCurrent();
        try {
            const response = await fetch(url, Object.assign({}, init, {signal: lease.signal}));
            lease.assertCurrent();
            if (response.ok) return {ok: true, status: successStatus};
            const error = await response.json().catch(() => ({}));
            lease.assertCurrent();
            return {
                ok: false,
                status: 'failed',
                error: error.error || error.message || bt('batch:schedule.error.authorize', '授权失败')
            };
        } catch (e) {
            lease.assertCurrent();
            return {
                ok: false,
                status: 'failed',
                error: bt('batch:schedule.error.authorize', '授权失败')
            };
        }
    }

    function bindCredential(taskId, cookie, context, lease) {
        if (credentialReadOnly(context, lease)) return {ok: false, status: 'failed', error: fixedCredentialMessage()};
        const validation = validateCredential(cookie, null, lease);
        if (validation) return {ok: false, status: 'failed', error: validation};
        return credentialHttp(`${BASE}/api/schedule/tasks/${taskId}/credential`, {
            method: 'POST',
            credentials: 'same-origin',
            headers: {
                'Content-Type': 'application/json',
                'X-Acquisition-Credential': String(cookie)
            },
            body: JSON.stringify({activationToken: lease.activationToken})
        }, lease, 'bound');
    }

    async function selectSavedCredential(context, lease) {
        lease.assertCurrent();
        if (credentialReadOnly(context, lease)) throw new Error(fixedCredentialMessage());
        const result = await window.PixivCredentials.choose({
            single: personalCredential(context, lease),
            signal: context.signal ? AbortSignal.any([context.signal, lease.signal]) : lease.signal,
            openDialog: context.openCredentialDialog
        });
        lease.assertCurrent();
        return result;
    }

    function bindSavedCredential(taskId, context, lease) {
        lease.assertCurrent();
        if (credentialReadOnly(context, lease)) return {ok: false, status: 'failed', error: fixedCredentialMessage()};
        if (context.savedCredentialSelection && !Array.isArray(context.savedCredentialSelection.ids)) {
            return {ok: false, status: 'missing'};
        }
        const ids = context.savedCredentialSelection?.ids
            || (personalCredential(context, lease) ? window.PixivCredentials?.accountSelection()?.ids : undefined);
        if (personalCredential(context, lease) && ids?.length !== 1) return {ok: false, status: 'missing'};
        const selected = window.PixivCredentials?.headers(ids);
        if (context.savedCredentialSelection && !selected) return {ok: false, status: 'missing'};
        if (selected) return credentialHttp(`${BASE}/api/schedule/tasks/${taskId}/credential`, {
            method: 'POST', credentials: 'same-origin',
            headers: {...selected, 'Content-Type': 'application/json'},
            body: JSON.stringify({activationToken: lease.activationToken})
        }, lease, 'bound');
        const cookie = getCookie().trim();
        if (!cookie || validateCredential(cookie, null, lease)) {
            return {ok: false, status: 'missing'};
        }
        return bindCredential(taskId, cookie, context, lease);
    }

    function revokeCredential(taskId, context, lease) {
        if (credentialReadOnly(context, lease)) return {ok: false, status: 'failed', error: fixedCredentialMessage()};
        return credentialHttp(`${BASE}/api/schedule/tasks/${taskId}/credential`, {
            method: 'DELETE',
            credentials: 'same-origin'
        }, lease, 'revoked');
    }

    function normalizedCredentialPolicy(task) {
        const value = task && task.credentialPolicy && typeof task.credentialPolicy === 'object'
            ? task.credentialPolicy : {};
        const publicationId = Number(value.publicationId);
        return {
            ownerPluginId: String(value.ownerPluginId || '').trim(),
            policyId: String(value.policyId || '').trim(),
            publicationId: Number.isSafeInteger(publicationId) && publicationId > 0
                ? publicationId : null,
            accountKey: String(value.accountKey || '').trim(),
            bound: value.bound === true,
            statusCode: String(value.statusCode || '').trim(),
            acknowledgedEventTime: value.acknowledgedEventTime == null
                ? null : value.acknowledgedEventTime
        };
    }

    function credentialTaskPresentation(task, _context, lease) {
        lease.assertCurrent();
        const policy = normalizedCredentialPolicy(task);
        if (policy.ownerPluginId !== lease.ownerPluginId
                || policy.policyId !== CREDENTIAL_POLICY_ID
                || policy.publicationId !== lease.publicationId) return null;
        if (policy.statusCode === CREDENTIAL_STATUS_AUTH_EXPIRED) {
            return {
                statusLabel: bt('batch:schedule.run-status.auth-expired',
                    '登录凭证已失效，请重新绑定有效凭证'),
                lightTone: 'red',
                lightText: bt('batch:schedule.light.auth-expired',
                    '运行失败，来源登录凭证已失效，请重新绑定有效凭证'),
                suspended: true,
                manualRecoveryRequired: true
            };
        }
        if (policy.statusCode === CREDENTIAL_STATUS_OVERUSE_PAUSED
                || (task.suspendReason === OVERUSE_SUSPEND_REASON
                    && task.suspendCode === OVERUSE_SUSPEND_CODE)) {
            let reason = '';
            try {
                const detail = JSON.parse(String(task.suspendDetailJson || ''));
                reason = typeof detail.excerpt === 'string'
                    ? detail.excerpt.trim().slice(0, 500) : '';
            } catch (e) {
                reason = '';
            }
            const reasonText = reason
                ? bt('batch:schedule.light.overuse-paused-reason',
                    '已暂停：检测到过度访问警告（账号级）。原因：{reason}', {reason})
                : null;
            return {
                statusLabel: reasonText || bt('batch:schedule.run-status.overuse-paused',
                    '已暂停：检测到过度访问警告'),
                lightTone: 'red',
                lightText: reasonText || bt('batch:schedule.light.overuse-paused',
                    '已暂停：检测到过度访问警告（账号级）'),
                suspended: true,
                manualRecoveryRequired: true
            };
        }
        return null;
    }

    function credentialPolicyGroups(tasks, _context, lease) {
        lease.assertCurrent();
        const groups = new Map();
        (Array.isArray(tasks) ? tasks : []).forEach(task => {
            if (!Object.values(SOURCE).includes(taskSourceType(task))) return;
            const policy = normalizedCredentialPolicy(task);
            const overuse = policy.statusCode === CREDENTIAL_STATUS_OVERUSE_PAUSED
                || (task.suspendReason === OVERUSE_SUSPEND_REASON
                    && task.suspendCode === OVERUSE_SUSPEND_CODE);
            if (!overuse || !policy.accountKey
                    || policy.ownerPluginId !== lease.ownerPluginId
                    || policy.policyId !== CREDENTIAL_POLICY_ID
                    || policy.publicationId !== lease.publicationId) return;
            const suspendReason = task.suspendReason || OVERUSE_SUSPEND_REASON;
            const suspendCode = task.suspendCode || OVERUSE_SUSPEND_CODE;
            const identity = {
                ownerPluginId: policy.ownerPluginId,
                policyId: policy.policyId,
                publicationId: policy.publicationId,
                accountKey: policy.accountKey,
                suspendReason,
                suspendCode
            };
            const key = JSON.stringify(identity);
            const value = groups.get(key) || {identity, tasks: []};
            value.tasks.push(task);
            groups.set(key, value);
        });
        return Array.from(groups.values()).map(group => ({
            identity: group.identity,
            title: bt('batch:schedule.overuse.banner.title', '⚠️ 过度访问暂停'),
            description: bt('batch:schedule.overuse.banner.desc',
                '账号 {account} 有 {count} 个计划任务因检测到 Pixiv 过度访问警告被暂停。', {
                    account: group.identity.accountKey,
                    count: group.tasks.length
                }),
            actions: [{
                actionId: 'ignore',
                label: bt('batch:schedule.overuse.action.ignore',
                    '无视风险，继续下载！(可能会导致删号)'),
                tone: 'danger',
                confirmMessage: bt('batch:schedule.overuse.confirm.ignore',
                    '确定无视过度访问警告并立即继续下载吗？短时间内继续大量下载可能导致账号被封禁。')
            }, {
                actionId: 'defer',
                label: bt('batch:schedule.overuse.action.defer',
                    '我已知晓，在 {minutes} 分钟后继续所有同账号任务', {minutes: 60}),
                tone: 'primary',
                prompt: {
                    parameterName: 'minutes',
                    message: bt('batch:schedule.overuse.prompt.minutes', '延迟多少分钟后继续？（最低 60）'),
                    defaultValue: '60',
                    inputType: 'number',
                    min: 60,
                    step: 1
                }
            }]
        }));
    }

    function applyCredentialPolicyAction(request, _context, lease) {
        lease.assertCurrent();
        const identity = request && request.identity && typeof request.identity === 'object'
            ? request.identity : {};
        if (identity.ownerPluginId !== lease.ownerPluginId
                || identity.policyId !== CREDENTIAL_POLICY_ID
                || Number(identity.publicationId) !== lease.publicationId) {
            return {ok: false, status: 'failed', error: bt(
                'batch:schedule.error.concurrent-change', '任务状态已变化，请刷新后重试')};
        }
        return credentialHttp(`${BASE}/api/schedule/credential-policies/actions`, {
            method: 'POST',
            credentials: 'same-origin',
            headers: {'Content-Type': 'application/json'},
            body: JSON.stringify({
                ownerPluginId: identity.ownerPluginId,
                policyId: identity.policyId,
                publicationId: identity.publicationId,
                accountKey: identity.accountKey,
                actionId: request.actionId,
                parameters: request.parameters || {}
            })
        }, lease, 'applied');
    }

    runtime.registerModule(MODULE_URL, function (api) {
        const declared = new Set(api.descriptors.map(item => item.sourceType));
        Object.values(SOURCE).forEach(sourceType => {
            if (!declared.has(sourceType)) return;
            api.registerSource(sourceType, {
                matches: context => matches(sourceType, context),
                preview: context => preview(sourceType, context),
                capture: context => capture(sourceType, context),
                prepareDefinition,
                restore: task => restore(sourceType, task),
                summary: task => summary(sourceType, task),
                fetchLimitMode: definition => fetchLimitMode(
                    sourceType, definition && definition.source ? definition.source : definition),
                quickSourceNote: context => {
                    const quick = normalizedQuickSource(context);
                    return quick && quick.sourceType === sourceType ? quick.label : null;
                },
                credentialContribution,
                validateCredential,
                bindCredential,
                bindSavedCredential,
                selectSavedCredential,
                revokeCredential,
                credentialTaskPresentation,
                credentialPolicyGroups,
                applyCredentialPolicyAction
            });
        });
    });
})();
