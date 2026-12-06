'use strict';

// 来源负责把共享快照回灌到新版取得页面；参数控件与手动下载共用。
window.PixivBatch = window.PixivBatch || {};
window.PixivBatch.pixivScheduleCapture = context => {
    if (!context.manualPacket && context.mode === QUICK_FETCH_MODE
        && ['my-bookmarks', 'user-new'].includes(context.quickSource?.sourceType)) {
        return {...context, quickSource: {...context.quickSource, kind: quickState.kind}};
    }
    if (context.mode !== 'series') return context;
    const input = document.getElementById('abSeriesInput');
    const raw = String(input ? input.value : seriesState.url || '').trim();
    const parsed = parseSeriesUrl(raw);
    if (context.manualPacket) {
        const selection = altSeriesSelection(raw);
        const parsedSource = selection ? {...selection.parsed, type: selection.acquisition.type}
            : parsed ? {seriesId: parsed.id, type: parsed.kind} : null;
        return {...context, manualSeries: parsedSource};
    }
    const resolved = seriesState.resolvedInput;
    seriesState.seriesId = parsed?.id ?? (resolved?.value === raw && resolved.kind === seriesState.kind
        ? resolved.seriesId : null);
    if (parsed && parsed.kind) seriesState.kind = parsed.kind;
    return context;
};
window.PixivBatch.pixivScheduleRestore = (restored, sourceType) => {
    const {mode, params, kind, filters} = restored;
    const source = params.source || {};
    extraFilters = filters;
    if (mode === 'user') {
        Object.assign(userState, {
            source: 'pixiv', kind: sourceType === 'user-request' ? 'request' : kind,
            input: String(source.userId || ''), userId: '', rawItems: [], items: [], error: ''
        });
    } else if (mode === 'search') {
        const maxPages = Number(source.maxPages);
        Object.assign(searchState, {
            source: 'pixiv', kind, word: source.word || '',
            order: source.order, sMode: source.sMode,
            submode: maxPages === -1 || maxPages > 1 ? 'batch' : 'search',
            startPage: 1, endPage: maxPages, optionsOpen: true, preferenceLoaded: true,
            rawResults: [], results: [], total: 0, error: '', batchInfo: null
        });
    } else if (mode === 'series') {
        Object.assign(seriesState, {
            source: 'pixiv', kind, seriesId: source.seriesId,
            url: kind === 'novel' ? `https://www.pixiv.net/novel/series/${source.seriesId}`
                : String(source.seriesId || ''),
            info: null, rawItems: [], items: [], error: ''
        });
    } else {
        const acquisition = altAcquisition('quick', 'pixiv', kind === 'mixed' ? 'illust' : kind);
        const following = sourceType === 'user-new' && restored.accountKey
            && String(source.userId) !== restored.accountKey;
        const action = Object.entries(acquisition?.actions || {}).find(([, descriptor]) =>
            following ? descriptor.viewType === 'following-list'
                : sourceType === 'collection' ? descriptor.viewType === 'collection-list'
                : descriptor.sourceType === sourceType && (!source.rest || descriptor.scheduleRest === source.rest))?.[0] || null;
        const drill = sourceType === 'collection'
            ? {type: 'collection', id: String(source.collectionId), name: String(source.collectionId)}
            : following ? {type: 'user', id: String(source.userId), name: String(source.userId), kind} : null;
        Object.assign(quickState, {source: 'pixiv', kind, action, drill, uid: restored.accountKey || null,
            allIds: [], rawItems: [], items: [], total: 0, error: ''});
    }
    switchMode(mode);
};
