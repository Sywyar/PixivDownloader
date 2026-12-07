'use strict';
window.PixivBatch = window.PixivBatch || {};
window.PixivBatch.downloadDefaults = Object.freeze({
    interval: 2, intervalUnit: 's', concurrent: 1, skipHistory: false
});

window.PixivBatch.defaultSearchPageDelay = maxPages => {
    const defaults = window.PixivBatch.pixivScheduleDefaults.search;
    return Number(maxPages) === -1 ? defaults.incrementalPageDelayMs : defaults.fixedPageDelayMs;
};

(function () {
    function snapshotFilters(manual = false) {
        const saved = typeof scheduleSettingsDraft !== 'undefined' ? scheduleSettingsDraft?.manualFilters
            : typeof scheduleState !== 'undefined' ? scheduleState.editing?.original?.filters : null;
        const value = manual && saved ? saved : getSearchFiltersFromUI();
        return {
            content: value.content,
            aiFilter: value.ai,
            tagsExact: value.tagsExact,
            tagsFuzzy: value.tagsFuzzy,
            typeFilter: value.type,
            pagesMin: value.pageMin,
            pagesMax: value.pageMax,
            wordsMin: value.wordsMin,
            wordsMax: value.wordsMax,
            bookmarksMin: value.bookmarkMin,
            bookmarksMax: value.bookmarkMax
        };
    }

    function snapshotDownload() {
        const defaults = window.PixivBatch.pixivScheduleDefaults;
        return {
            fileNameTemplate: state.settings.fileNameTemplate,
            ...window.PixivMediaSettings.snapshot(state.settings),
            pathOverflowAction: state.settings.pathOverflowAction || defaults.download.pathOverflowAction,
            bookmark: !!state.settings.bookmark,
            collectionId: state.settings.collectionId,
            concurrent: Math.max(1, parseInt(state.settings.concurrent, 10) || defaults.download.concurrent),
            intervalMs: getIntervalMs(),
            imageDelayMs: getImageDelayMs(),
            pageDelayMs: state.settings.pageDelayMs ?? undefined,
            verifyAfterUpload: state.settings.verifyAfterUpload !== false,
            verifyFiles: !!state.settings.verifyHistoryFiles,
            skipHistory: !!state.settings.skipHistory,
            redownloadDeleted: !!state.settings.redownloadDeleted,
            novelFormat: state.settings.novelFormat || defaults.download.novelFormat,
            novelMerge: !!state.settings.mergeNovelSeries,
            novelMergeFormat: state.settings.mergeNovelFormat || defaults.download.novelMergeFormat,
            novelAutoTranslate: !!state.settings.novelAutoTranslate,
            novelTranslateLanguage: state.settings.novelTranslateLang ?? defaults.download.novelTranslateLanguage,
            novelTranslateSegmentSize: Math.max(0, parseInt(state.settings.novelTranslateSeg, 10)
                || defaults.download.novelTranslateSegmentSize)
        };
    }

    window.PixivBatch.snapshotPixivFilters = snapshotFilters;
    window.PixivBatch.snapshotPixivDownload = snapshotDownload;
    window.PixivBatch.pixivExplicitDefinition = items => {
        const download = snapshotDownload();
        delete download.concurrent;
        delete download.intervalMs;
        const works = items.map(item => {
            const kind = item.kind || 'illust';
            const id = String(kind === 'novel' ? item.novelId || String(item.id).replace(/^n/, '') : item.id);
            const work = {kind, id, acquisitionMode: queueDownloadMode(item.source) || 'single-import'};
            if (item.username) work.username = item.username;
            if (item.mergeAfterSeriesId) work.mergeAfterSeriesId = String(item.mergeAfterSeriesId);
            const pages = item.pages || item.typeData?.pages;
            if (Array.isArray(pages)) work.pages = pages.slice();
            return work;
        });
        return {kind: 'mixed', source: {acquisitionMode: 'single-import', works}, filters: snapshotFilters(true), download};
    };
})();
