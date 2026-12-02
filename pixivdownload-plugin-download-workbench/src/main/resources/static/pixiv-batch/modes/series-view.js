'use strict';
    async function applySeriesFilters(options = {}) {
        const filters = normalizeSearchFilters(options.filters || getSearchFiltersFromUI());
        searchState.currentFilters = filters;
        saveSearchFilterPrefs(filters);
        const kind = seriesState.kind;
        const seq = ++seriesState.filterSeq;
        const isStale = () => seq !== seriesState.filterSeq;

        const bookmarkActive = hasBookmarkFilter(filters);
        const needsBookmarkMeta = bookmarkActive && (seriesState.rawItems || []).some(item => {
            if (getInlineSearchBookmarkCount(item) !== null) return false;
            const cached = getCachedSearchMeta(item.id, kind);
            return !cached || !cached.bookmarkResolved;
        });
        if (bookmarkActive && needsBookmarkMeta && (seriesState.rawItems || []).length) {
            const area = document.getElementById('series-results-area');
            if (area) area.innerHTML = `<div class="search-spinner"><span class="search-spinner-icon"></span>${esc(bt('status.search-reading-bookmarks', '读取当前页收藏数中...'))}</div>`;
            updateSeriesQueueButtons(true);
        }

        const result = await computeFilteredItems(seriesState.rawItems, filters, kind, isStale);
        if (!result || isStale()) return null;
        seriesState.items = result.filtered;
        seriesState.filterSummary = result.stats;
        renderSeriesResults();
        updateSeriesQueueButtons();

        if (options.setStatus) {
            const parts = [{key: 'search.summary.current-page', fallback: '当前页 {count} 个', args: {count: result.stats.rawCount}}];
            if (hasExtraSearchFilter(filters)) {
                parts.push({key: 'search.summary.extra-filtered', fallback: '附加筛选后 {count} 个', args: {count: result.stats.filteredCount}});
                if (result.stats.bookmarkMetaMissing > 0) {
                    parts.push({key: 'search.summary.bookmark-missing', fallback: '{count} 个收藏数不可用已排除', args: {count: result.stats.bookmarkMetaMissing}});
                }
            } else {
                parts.push({key: 'status.search-no-extra-filters', fallback: '未启用附加筛选'});
            }
            setStatus([{key: 'status.search-filters-applied', fallback: '已应用筛选：'}, {parts, separator: 'enum'}], 'success');
        }
        return result.stats;
    }
    function renderSeriesResults() {
        const area = document.getElementById('series-results-area');
        const metaEl = document.getElementById('series-meta-display');
        const renderToken = ++seriesState.renderToken;
        if (!seriesState.rawItems.length) {
            area.innerHTML = `<div class="preview-message">${esc(bt('status.series-no-results', '该系列没有可用条目'))}</div>`;
            metaEl.textContent = '';
            renderSeriesPagination();
            updateSeriesQueueButtons();
            applyNovelSettingsVisibility();
            return;
        }
        const acq = seriesAcq();
        const inQueue = new Set(state.queue.map(q => q.id));
        const authorPart = seriesState.seriesAuthorName
            ? bt('series.meta.author', '作者：{name}', {name: seriesState.seriesAuthorName})
            : '';
        const typePart = acq.typeLabel({
            seriesId: seriesState.seriesId,
            seriesTitle: seriesState.seriesTitle
        });
        const pagePart = seriesState.totalPages > 1
            ? bt('series.meta.page', '第 {current} / {total} 页', {
                current: seriesState.currentPage,
                total: seriesState.totalPages
            })
            : '';
        metaEl.innerHTML = [
            `<strong>${esc(seriesState.seriesTitle)}</strong>`,
            esc(typePart),
            authorPart ? esc(authorPart) : '',
            esc(bt('series.meta.total', '共 {count} 个作品', {count: seriesState.seriesTotal || seriesState.allItems.length || seriesState.rawItems.length})),
            pagePart ? esc(pagePart) : ''
        ].filter(Boolean).join(' · ');
        // 当前页原始非空、但附加筛选后为空：给出明确提示而非空白网格
        if (!seriesState.items.length) {
            const tips = [bt('search.summary.current-page', '当前页 {count} 个', {count: seriesState.rawItems.length})];
            if (seriesState.filterSummary.bookmarkFilterActive && seriesState.filterSummary.bookmarkMetaMissing > 0) {
                tips.push(bt('search.summary.bookmark-missing', '{count} 个收藏数不可用已排除', {count: seriesState.filterSummary.bookmarkMetaMissing}));
            }
            area.innerHTML = `<div class="preview-message">${esc(bt('status.search-no-filtered-results', '附加筛选后无结果'))}<br><span class="preview-message-detail">${tips.map(t => `<span>${esc(t)}</span>`).join(summarySeparator())}</span></div>`;
            renderSeriesPagination();
            updateSeriesQueueButtons();
            applyNovelSettingsVisibility();
            return;
        }
        acq.render(area, {items: seriesState.items, inQueue, renderToken});
        renderSeriesPagination();
        updateSeriesQueueButtons();
        applyNovelSettingsVisibility();
    }

    function renderSeriesPagination() {
        const pag = document.getElementById('series-pagination');
        if (!pag) return;
        const totalPages = Math.max(1, Number(seriesState.totalPages || 1));
        const cur = Math.min(Math.max(1, Number(seriesState.currentPage || 1)), totalPages);
        if (!seriesState.seriesId || totalPages <= 1) {
            pag.style.display = 'none';
            pag.innerHTML = '';
            return;
        }
        pag.style.display = 'flex';
        const radius = 3;
        const pages = [];
        for (let p = Math.max(1, cur - radius); p <= Math.min(totalPages, cur + radius); p++) {
            pages.push(p);
        }
        pag.innerHTML =
            `<button data-pixiv-click="loadSeriesPreviewPage(1)" ${cur === 1 ? 'disabled' : ''}>&laquo;</button>` +
            `<button data-pixiv-click="loadSeriesPreviewPage(${cur - 1})" ${cur === 1 ? 'disabled' : ''}>&lsaquo;</button>` +
            pages.map(p =>
                `<button data-pixiv-click="${p === cur ? '' : `loadSeriesPreviewPage(${p})`}" ${p === cur ? 'class="pg-active" disabled' : ''}>${p}</button>`
            ).join('') +
            `<button data-pixiv-click="loadSeriesPreviewPage(${cur + 1})" ${cur === totalPages ? 'disabled' : ''}>&rsaquo;</button>` +
            `<button data-pixiv-click="loadSeriesPreviewPage(${totalPages})" ${cur === totalPages ? 'disabled' : ''}>&raquo;</button>` +
            `<span class="pg-info">${esc(bt('series.pagination.info', '第 {current} / {total} 页 · 共 {count} 个', {
                current: cur,
                total: totalPages,
                count: (seriesState.seriesTotal || seriesState.allItems.length || seriesState.items.length).toLocaleString()
            }))}</span>`;
    }

    async function loadSeriesThumbnailsBatched(items, renderToken) {
        const BATCH = 10;
        for (let i = 0; i < items.length; i += BATCH) {
            if (renderToken !== seriesState.renderToken) return;
            const batch = items.slice(i, i + BATCH);
            await Promise.allSettled(batch.map((item, offset) => loadSingleSeriesThumbnail(item, i + offset, renderToken)));
        }
    }

    async function loadSingleSeriesThumbnail(item, idx, renderToken) {
        if (!item.thumbnailUrl) return;
        const imgEl = document.getElementById(`series-thumb-img-${idx}`);
        if (!imgEl) return;
        const blobUrl = await fetchThumbnailBlobUrl(
            item.thumbnailUrl, () => seriesState.activeBlobUrls, seriesState.kind, 'series');
        if (renderToken !== seriesState.renderToken) {
            if (blobUrl) {
                try { URL.revokeObjectURL(blobUrl); } catch {}
            }
            return;
        }
        if (blobUrl && imgEl.isConnected) imgEl.src = blobUrl;
    }

    function getSeriesQueueId(item) {
        if (!item) return '';
        return seriesAcq().queueId(item);
    }

    function seriesQueueSource() {
        return seriesAcq().queueSource;
    }

    function buildSeriesQueueMeta(item, idx, fallbackOrder = getSeriesFallbackOrder(idx)) {
        const seriesOrder = Number(item.seriesOrder || fallbackOrder);
        return seriesAcq().buildQueueMeta(item, seriesOrder, {
            seriesId: seriesState.seriesId,
            seriesTitle: seriesState.seriesTitle,
            seriesAuthorId: seriesState.seriesAuthorId,
            seriesAuthorName: seriesState.seriesAuthorName
        });
    }

    function syncSeriesResultsQueueState() {
        if (!seriesState.items.length) return;
        const inQueue = new Set(state.queue.map(q => q.id));
        const acq = seriesAcq();
        seriesState.items.forEach((item, idx) => {
            const queueId = getSeriesQueueId(item);
            const cardId = acq.cardId(idx);
            const el = document.getElementById(cardId);
            if (!el) return;
            el.classList.toggle('in-queue', inQueue.has(queueId));
        });
    }

    async function addSeriesItemToQueue(idx) {
        const item = seriesState.items[idx];
        if (!item) return;
        const queueId = getSeriesQueueId(item);
        const meta = buildSeriesQueueMeta(item, idx);
        const added = await addItemsToQueue(
            [queueId],
            [meta],
            seriesQueueSource(),
            ''
        );
        if (!added) return;
        setStatus({key: 'status.added-to-queue', fallback: '已加入队列：{title}', args: {title: item.title}}, 'success');
        syncSeriesResultsQueueState();
    }

    async function addSeriesItemsToQueue(items, fallbackOrderBase = 0) {
        const ids = items.map(r => getSeriesQueueId(r));
        const metas = items.map((r, idx) => buildSeriesQueueMeta(r, idx, fallbackOrderBase + idx + 1));
        const added = await addItemsToQueue(ids, metas, seriesQueueSource(), '');
        if (!added) return;
        syncSeriesResultsQueueState();
        return {added, total: ids.length, existing: ids.length - added};
    }

    async function addCurrentSeriesPageToQueue() {
        if (!seriesState.items.length) return;
        const fallbackOrderBase = (Math.max(1, seriesState.currentPage) - 1) * getSeriesPageSize();
        const result = await addSeriesItemsToQueue(seriesState.items, fallbackOrderBase);
        setStatus(
            {key: 'status.added-current-series-page-to-queue', fallback: '已将当前页 {added} 个作品加入队列（本页 {total} 个，{existing} 个已在队列中）', args: result},
            result.added > 0 ? 'success' : 'info'
        );
    }

    async function ensureAllSeriesPagesLoaded(operation) {
        let page = 1;
        while (page <= Math.max(1, seriesState.totalPages || 1)) {
            operation.assertCurrent();
            if (!seriesState.itemsByPage.has(page)) {
                setStatus({key: 'status.series-fetch-all-progress', fallback: '正在补齐系列分页 {page} / {total}...', args: {
                    page,
                    total: seriesState.totalPages
                }}, 'info');
                const data = await fetchSeriesPage(page, operation);
                operation.assertCurrent();
                cacheSeriesPageData(data, page, false);
            }
            page += 1;
        }
        seriesState.rawItems = seriesState.itemsByPage.get(seriesState.currentPage) || seriesState.rawItems;
    }

    async function addAllSeriesResultsToQueue() {
        return window.PixivBatch.packets.whole();
    }
