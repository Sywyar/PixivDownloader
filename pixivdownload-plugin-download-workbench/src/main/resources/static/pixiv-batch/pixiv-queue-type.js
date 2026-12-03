(function () {
    'use strict';

    const queueTypes = window.PixivBatch && window.PixivBatch.queueTypes;
    if (!queueTypes) return;

    queueTypes.registerModule(function (context) {
        const type = context.type;
        let mediaCard = null;
        context.onCleanup(() => { if (mediaCard) mediaCard.remove(); });

        function acquisitionCredentialHeaders() {
            const credential = getCookie();
            return window.PixivCredentials?.headers() || (credential ? {'X-Acquisition-Credential': credential} : {});
        }

        function previewRequestInit() {
            return {credentials: 'same-origin', headers: acquisitionCredentialHeaders()};
        }

        function thumbnailEndpoint(url) {
            return `/api/pixiv/thumbnail-proxy?${new URLSearchParams({url: String(url || '')})}`;
        }

        function pixivUserIdsRequest(userId, endpoint) {
            return {endpoint: `/api/pixiv/user/${encodeURIComponent(userId)}/${endpoint}`};
        }

        function pixivUserCardsRequest(userId, endpoint, ids) {
            return {
                endpoint: `/api/pixiv/user/${encodeURIComponent(userId)}/${endpoint}`,
                params: {ids: (ids || []).map(String)}
            };
        }

        function pixivMePageRequest(endpoint, params) {
            return {endpoint: `/api/pixiv/me/${endpoint}`, params: params || {}};
        }

        function hookSignal(hookContext) {
            return hookContext && hookContext.signal ? hookContext.signal : context.signal;
        }

        async function pixivPreviewJson(path, hookContext) {
            context.assertActive();
            const response = await fetch(`${BASE}${path}`, {
                credentials: 'same-origin',
                ...(hookContext?.requestInit || {headers: acquisitionCredentialHeaders()}),
                signal: hookSignal(hookContext)
            });
            const data = await response.json().catch(() => ({}));
            context.assertActive();
            if (!response.ok || data.error) {
                throw new Error(data.error || data.message || `HTTP ${response.status}`);
            }
            return data;
        }

        function parsePixivUserInput(raw) {
            const value = String(raw || '').trim();
            if (!value) return '';
            if (/^\d+$/.test(value)) return value;
            const match = value.match(/\/users\/(\d+)/);
            return match ? match[1] : '';
        }

        async function fetchPixivUserMeta(userId, hookContext) {
            const data = await pixivPreviewJson(
                `/api/pixiv/user/${encodeURIComponent(userId)}/meta${hookContext?.requestInit ? '/schedule' : ''}`, hookContext);
            return data.name || '';
        }

        async function fetchPixivUserArtworks(userId, hookContext) {
            const data = await pixivPreviewJson(
                `/api/pixiv/user/${encodeURIComponent(userId)}/artworks`, hookContext);
            return data.ids || [];
        }

        async function fetchPixivUserRequests(userId, hookContext) {
            const data = await pixivPreviewJson(
                `/api/pixiv/user/${encodeURIComponent(userId)}/request-artworks`, hookContext);
            return data.ids || [];
        }

        function parsePixivSeriesUrl(text) {
            const value = String(text || '').trim();
            const series = value.match(/\/user\/(\d+)\/series\/(\d+)/);
            if (series) return {seriesId: Number(series[2])};
            const artwork = value.match(/\/artworks\/(\d+)/);
            if (artwork) return {resolveWorkId: artwork[1]};
            if (/^\d+$/.test(value)) return {seriesId: Number(value)};
            return null;
        }

        async function resolvePixivSeriesId(artworkId, hookContext) {
            const meta = await pixivPreviewJson(
                `/api/pixiv/artwork/${encodeURIComponent(artworkId)}/meta`, hookContext);
            if (!meta.seriesId) {
                throw new Error(bt('status.series-artwork-no-series', '该作品不属于任何漫画系列'));
            }
            return Number(meta.seriesId);
        }

        function buildSearchRequest(ctx) {
            const uiMode = String(ctx.uiMode || 'all');
            const r18Family = ['r18', 'r18g', 'r18plus'].includes(uiMode);
            return {
                endpoint: '/api/pixiv/search',
                params: {
                    word: ctx.word,
                    order: ctx.order,
                    mode: r18Family ? 'r18' : uiMode,
                    sMode: ctx.searchMode,
                    page: ctx.page
                },
                clientFilter: uiMode === 'r18' ? 1 : (uiMode === 'r18g' ? 2 : 0),
                premiumOrder: ctx.order === 'popular_d',
                credentialMissing: !hasPixivCookie()
            };
        }

        function buildRangeRequest(ctx) {
            const request = buildSearchRequest(ctx);
            request.endpoint = '/api/pixiv/search/range';
            request.params = Object.assign({}, request.params, {
                startPage: ctx.startPage,
                endPage: ctx.endPage
            });
            delete request.params.page;
            return request;
        }

        function formatPixivSearchStats(metric, stats) {
            const count = Number(stats && stats.count);
            const displayCount = (Number.isFinite(count) ? Math.max(0, count) : 0).toLocaleString();
            if (metric === 'total') {
                return bt('search.summary.pixiv-total', 'Pixiv 总数 {count}', {count: displayCount});
            }
            if (metric === 'returned') {
                return bt('search.summary.pixiv-returned', 'Pixiv 返回 {count} 个', {count: displayCount});
            }
            if (metric === 'batch-fetched') {
                return bt('search.batch.summary.pixiv-fetched', 'Pixiv 已抓取去重 {count} 个', {count: displayCount});
            }
            if (metric === 'current-page') {
                return bt('search.summary.pixiv-current-page-results',
                    'Pixiv 当前页 {count} 个结果', {count: displayCount});
            }
            return '';
        }

        function requirePixivQuickSession(loader) {
            return function () {
                if (window.PixivCredentials ? !window.PixivCredentials.accountSelection() : !cookieHasPhpsessid()) {
                    throw new Error(bt('quick.error.no-cookie', '请先保存含 PHPSESSID 的 Cookie'));
                }
                return loader.apply(this, arguments);
            };
        }

        function pixivQueueSourceType(context) {
            const ctx = context && typeof context === 'object' ? context : {};
            const inner = ctx.inner && typeof ctx.inner === 'object' ? ctx.inner : null;
            if (inner && inner.type === 'collection') return 'collection';
            if (inner && inner.type === 'following-user') return 'user-new';
            if (ctx.variant === 'request') return 'user-request';
            return {
                'my-illust-bookmarks-show': 'my-bookmarks',
                'my-illust-bookmarks-hide': 'my-bookmarks',
                'my-illusts': 'user-new',
                'my-request-artworks': 'user-request',
                'my-following-new': 'follow-latest'
            }[String(ctx.action || '')] || null;
        }

        function pixivQueueTypeData(item, context) {
            const data = {};
            const illustType = item && item.illustType != null ? Number(item.illustType) : NaN;
            if (Number.isInteger(illustType) && illustType >= 0 && illustType <= 2) {
                data.illustType = illustType;
            }
            const sourceType = pixivQueueSourceType(context);
            if (sourceType) data.sourceType = sourceType;
            return Object.keys(data).length ? data : null;
        }

        function pixivCancelWorkKey(value) {
            const raw = value == null ? '' : String(value);
            return /^[0-9]{1,18}$/.test(raw) ? raw : null;
        }

        function pixivMergeQueueTypeData(currentValue, incomingValue) {
            const current = currentValue && typeof currentValue === 'object' ? currentValue : {};
            const incoming = incomingValue && typeof incomingValue === 'object' ? incomingValue : {};
            const merged = Object.assign({}, incoming, current);
            Object.keys(incoming).forEach(key => {
                if (merged[key] == null || merged[key] === '') merged[key] = incoming[key];
            });
            return {
                typeData: Object.keys(merged).length ? merged : null,
                keepExisting: false,
                reprocessExisting: false
            };
        }

        function pixivQueueTags(item) {
            const data = item && item.typeData && typeof item.typeData === 'object'
                ? item.typeData : {};
            const illustType = Number(data.illustType);
            const tags = [];
            if ((item && item.ugoiraProgress) || illustType === 2) {
                tags.push({id: 'media.ugoira', label: bt('queue.tag.ugoira', '动图')});
            } else if (illustType === 1) {
                tags.push({id: 'media.manga', label: bt('queue.tag.manga', '漫画')});
            } else if (illustType === 0) {
                tags.push({id: 'media.image', label: bt('queue.tag.image', '图片')});
            } else {
                tags.push({id: 'media.illust', label: bt('queue.tag.illust', '插画')});
            }
            if (data.sourceType === 'collection') {
                tags.push({id: 'origin.collection', label: bt('queue.tag.collection', '珍藏集')});
            } else if (data.sourceType === 'my-bookmarks') {
                tags.push({id: 'origin.bookmark', label: bt('queue.tag.bookmark', '收藏')});
            } else if (data.sourceType === 'user-request') {
                tags.push({id: 'origin.request', label: bt('queue.tag.request', '约稿')});
            }
            if (item && item.isAi === true) {
                tags.push({id: 'attribute.ai', label: bt('queue.tag.ai', 'AI')});
            }
            return tags;
        }

        function artworkQueueMeta(item, context) {
            return {
                title: item.title || '',
                kind: type,
                cancelWorkKey: pixivCancelWorkKey(item.id),
                typeData: pixivQueueTypeData(item, context),
                authorId: item.userId ? Number(item.userId) : null,
                authorName: item.userName || '',
                isAi: Number(item.aiType ?? 0) >= 2,
                xRestrict: Number(item.xRestrict ?? 0),
                tags: Array.isArray(item.tags) ? item.tags : []
            };
        }

        function userQueueMeta(item, ctx) {
            const meta = artworkQueueMeta(item, ctx);
            meta.authorId = item.userId ? Number(item.userId) : Number(ctx.userId);
            meta.authorName = item.userName || ctx.username || ctx.userId;
            return meta;
        }

        function seriesQueueMeta(item, seriesOrder, ctx) {
            const meta = artworkQueueMeta(item, ctx);
            meta.authorId = item.userId || ctx.seriesAuthorId;
            meta.authorName = item.userName || ctx.seriesAuthorName;
            meta.seriesId = ctx.seriesId;
            meta.seriesOrder = seriesOrder;
            meta.seriesTitle = ctx.seriesTitle;
            return meta;
        }

        function renderPixivUserResults(area, ctx) {
            const items = ctx.items;
            const inQueue = ctx.inQueue;
            area.innerHTML = ctx.summaryHtml + `<div class="search-grid">
      ${items.map((item, idx) => {
                const xr = Number(item.xRestrict ?? 0);
                const illustType = Number(item.illustType ?? 0);
                const isAi = Number(item.aiType ?? 0) >= 2;
                const r18Badge = xr === 2
                    ? '<span class="thumb-badge thumb-badge-r18g">R-18G</span>'
                    : xr === 1 ? '<span class="thumb-badge">R-18</span>' : '';
                const aiBadge = isAi ? '<span class="thumb-badge thumb-badge-ai">AI</span>' : '';
                const typeBadge = illustType === 2
                    ? `<span class="thumb-badge thumb-badge-ugoira">${esc(bt('search.type.ugoira', '动图'))}</span>`
                    : illustType === 1 ? `<span class="thumb-badge thumb-badge-manga">${esc(bt('search.type.manga', '漫画'))}</span>` : '';
                const pagesLabel = item.pageCount > 1 ? `<span class="thumb-pages">${item.pageCount}P</span>` : '';
                const inQueueClass = inQueue.has(String(item.id)) ? ' in-queue' : '';
                const queueTip = buildQueueToggleTip(inQueue.has(String(item.id)));
                return `<div class="search-thumb${inQueueClass}" id="user-thumb-${idx}"
                     data-pixiv-click="addUserItemToQueue(${idx})" title="${esc(item.title)} (${esc(item.userName)})${queueTip}">
          <img id="user-thumb-img-${idx}" src="" alt="${esc(item.title)}">
          <div class="thumb-badge-stack">${r18Badge}${aiBadge}${typeBadge}</div>
          ${pagesLabel}
          <span class="thumb-in-queue-mark">✓</span>
          <div class="thumb-title">${esc(item.title)}</div>
        </div>`;
            }).join('')}
    </div>`;
            loadUserThumbnailsBatched(items, ctx.renderToken);
        }

        function renderPixivSeriesResults(area, ctx) {
            const inQueue = ctx.inQueue;
            area.innerHTML = `
    <div class="search-grid">
      ${ctx.items.map((item, idx) => {
                const xr = Number(item.xRestrict ?? 0);
                const isAi = Number(item.aiType ?? 0) >= 2;
                const r18Badge = xr === 2
                    ? '<span class="thumb-badge thumb-badge-r18g">R-18G</span>'
                    : xr === 1 ? '<span class="thumb-badge">R-18</span>' : '';
                const aiBadge = isAi ? '<span class="thumb-badge thumb-badge-ai">AI</span>' : '';
                const seriesOrder = Number(item.seriesOrder || getSeriesFallbackOrder(idx));
                const orderBadge = `<span class="thumb-badge thumb-badge-series-order">#${seriesOrder}</span>`;
                const pagesLabel = item.pageCount > 1 ? `<span class="thumb-pages">${item.pageCount}P</span>` : '';
                const inQueueClass = inQueue.has(item.id) ? ' in-queue' : '';
                const queueTip = buildQueueToggleTip(inQueue.has(item.id));
                return `<div class="search-thumb${inQueueClass}" id="series-thumb-${idx}"
                     data-pixiv-click="addSeriesItemToQueue(${idx})" title="#${seriesOrder} ${esc(item.title)} (${esc(item.userName)})${queueTip}">
          <img id="series-thumb-img-${idx}" src="" alt="${esc(item.title)}">
          <div class="thumb-badge-stack">${orderBadge}${r18Badge}${aiBadge}</div>
          ${pagesLabel}
          <span class="thumb-in-queue-mark">✓</span>
          <div class="thumb-title">${esc(item.title)}</div>
        </div>`;
            }).join('')}
    </div>`;
            loadSeriesThumbnailsBatched(ctx.items, ctx.renderToken);
        }

        function scheduleSource(sourceType, legacyType, source, kind, label) {
            return {sourceType, type: legacyType, source, kind, label};
        }

        function scheduledSourceStyle(sourceType) {
            if (sourceType === 'search') return 'search';
            if (sourceType === 'series') return 'series';
            if (['user-new', 'user-request', 'my-bookmarks', 'follow-latest', 'collection']
                .includes(sourceType)) return 'user';
            return 'schedule';
        }

        function selfLabel(uid) {
            return bt('quick.schedule.source.self', '我自己（账号 {uid}）', {uid});
        }

        function followingQuickScheduleSource(context) {
            const inner = context && context.inner && typeof context.inner === 'object'
                ? context.inner : null;
            if (!inner || inner.type !== 'following-user' || !inner.userId) return null;
            const kind = window.PixivBatch.queueTypes.resolveTypeForMode(inner.kind, 'quick');
            if (!kind) return null;
            return scheduleSource('user-new', 'USER_NEW', {
                userId: String(inner.userId), ...(inner.name ? {username: String(inner.name)} : {})
            }, kind,
                bt('quick.schedule.source.user', '画师 {name}（ID {id}）', {
                    name: inner.name || inner.userId,
                    id: inner.userId
                }));
        }

        function collectionQuickScheduleSource(context) {
            const inner = context && context.inner && typeof context.inner === 'object'
                ? context.inner : null;
            if (!inner || inner.type !== 'collection' || !inner.id) return null;
            return Object.assign(
                scheduleSource('collection', 'COLLECTION',
                    {collectionId: String(inner.id)}, 'mixed',
                    bt('quick.schedule.source.collection', '珍藏集 {name}（ID {id}）', {
                        name: inner.name || inner.id,
                        id: inner.id
                    })),
                {workTypes: ['illust', 'novel']});
        }

        const descriptor = {
            contractVersion: 2,
            packetSource: 'explicit-list',
            packetDefinition: items => window.PixivBatch.pixivExplicitDefinition(items),
            async queryDownloadStatus(item, signal) {
                context.assertActive();
                const response = await fetch(
                    `${BASE}/api/download/status/${encodeURIComponent(item.id)}`,
                    {credentials: 'same-origin', signal});
                if (!response.ok) return null;
                const data = await response.json();
                context.assertActive();
                if (data.success !== true || String(data.artworkId) !== String(item.id)) return null;
                return {
                    status: data.cancelled ? 'cancelled' : data.failed
                        || (data.completed && data.downloadedCount < data.totalImages) ? 'failed'
                        : data.completed ? 'completed' : 'running',
                    totalImages: data.totalImages,
                    downloadedCount: data.downloadedCount,
                    imageProgress: data.imageProgress || null,
                    ugoiraProgress: data.ugoiraProgress || null
                };
            },
            queueTags: pixivQueueTags,
            mergeQueueTypeData: pixivMergeQueueTypeData,
            scheduledSse: true,
            scheduledQueueItem(item, ctx) {
                const rawId = String(item.workId != null ? item.workId : (item.id == null ? '' : item.id));
                const presentation = item.presentation && typeof item.presentation === 'object'
                    && !Array.isArray(item.presentation) ? item.presentation : {};
                const presentationAttributes = item.presentationAttributes
                    && typeof item.presentationAttributes === 'object'
                    && !Array.isArray(item.presentationAttributes)
                    ? item.presentationAttributes
                    : (presentation.attributes && typeof presentation.attributes === 'object'
                        && !Array.isArray(presentation.attributes) ? presentation.attributes : {});
                const resultAttributes = item.resultAttributes
                    && typeof item.resultAttributes === 'object' && !Array.isArray(item.resultAttributes)
                    ? item.resultAttributes : {};
                const xRestrictRaw = resultAttributes.xRestrict != null
                    ? resultAttributes.xRestrict
                    : (presentationAttributes.xRestrict != null
                        ? presentationAttributes.xRestrict : item.xRestrict);
                const xRestrictNumber = Number(xRestrictRaw);
                const aiRaw = resultAttributes.ai != null ? resultAttributes.ai
                    : (resultAttributes.isAi != null ? resultAttributes.isAi
                        : (presentationAttributes.ai != null ? presentationAttributes.ai
                            : (presentationAttributes.isAi != null
                                ? presentationAttributes.isAi
                                : (item.ai != null ? item.ai : item.isAi))));
                const normalizedAi = typeof aiRaw === 'string' ? aiRaw.trim().toLowerCase() : aiRaw;
                const illustTypeRaw = resultAttributes.illustType ?? presentationAttributes.illustType;
                const illustType = illustTypeRaw == null ? null : Number(illustTypeRaw);
                const typeData = ctx && ctx.sourceType ? {sourceType: String(ctx.sourceType)} : {};
                if (Number.isInteger(illustType) && illustType >= 0 && illustType <= 2) {
                    typeData.illustType = illustType;
                }
                return {
                    id: rawId,
                    bookmarkResult: resultAttributes.bookmarkStatus ? {status: resultAttributes.bookmarkStatus} : null,
                    collectionResult: resultAttributes.collectionStatus ? {status: resultAttributes.collectionStatus} : null,
                    ...(resultAttributes.downloadedCount != null
                        ? {downloadedCount: Number(resultAttributes.downloadedCount), totalImages: Number(resultAttributes.totalImages)} : {}),
                    kind: type,
                    cancelWorkKey: pixivCancelWorkKey(rawId),
                    rawTitle: resultAttributes.title && String(resultAttributes.title).trim()
                        ? String(resultAttributes.title)
                        : (item.title && String(item.title).trim()
                            ? String(item.title)
                            : (presentation.title && String(presentation.title).trim()
                                ? String(presentation.title) : null)),
                    authorName: item.author && String(item.author).trim()
                        ? String(item.author)
                        : (presentation.author && String(presentation.author).trim()
                            ? String(presentation.author) : ''),
                    thumbnailReference: item.thumbnailReference
                        || presentation.thumbnailReference || null,
                    xRestrict: Number.isInteger(xRestrictNumber) && xRestrictNumber >= 0
                        ? xRestrictNumber : null,
                    isAi: normalizedAi === true || normalizedAi === 'true'
                        || normalizedAi === 1 || normalizedAi === '1',
                    source: scheduledSourceStyle(ctx && ctx.sourceType),
                    typeData
                };
            },
            import: {
                dataSource: {
                    id: 'pixiv',
                    displayNamespace: 'batch',
                    displayI18nKey: 'data-source.pixiv',
                    order: 10
                },
                bareDefault: true,
                sectionType: 'artwork',
                sectionAliases: ['illust'],
                matchUrl(line) {
                    const match = String(line).match(/https?:\/\/www\.pixiv\.net\/artworks\/(\d+)/);
                    return match ? match[1] : null;
                },
                buildItem(id, title) {
                    return {
                        id: String(id),
                        kind: type,
                        cancelWorkKey: pixivCancelWorkKey(id),
                        title: title || ''
                    };
                },
                source: SINGLE_IMPORT_MODE
            },
            settings: {
                'media-output': {
                    profileSettings: settings => window.PixivMediaSettings.snapshot(settings),
                    mount(root) {
                        context.assertActive();
                        if (!root) return;
                        if (mediaCard) mediaCard.remove();
                        const card = document.createElement('div');
                        mediaCard = card;
                        card.id = 'media-output-settings';
                        root.append(card);
                        window.PixivMediaSettings.mount(card,
                            window.PixivBatch.settings.target?.() || state.settings, saveSettings,
                            key => bt('batch:' + key, key), isAdmin);
                    }
                }
            },
            filters: {
                'illust-extra': {
                    extraSelector: '.search-illust-only',
                    bookmarkCountFetch(artworkId) {
                        return pixivPreviewJson(
                            `/api/pixiv/artwork/${encodeURIComponent(artworkId)}/meta`);
                    }
                }
            },
            acquisition: {
                user: {
                    dataSource: {
                        id: 'pixiv',
                        displayNamespace: 'batch',
                        displayI18nKey: 'data-source.pixiv',
                        order: 10
                    },
                    pageSize: 30,
                    requestInit: previewRequestInit,
                    thumbnailEndpoint,
                    variants: [{
                        id: 'request',
                        labelNamespace: 'batch',
                        labelI18nKey: 'user.kind.request',
                        label: '约稿'
                    }],
                    accepts(selection) {
                        return selection === type || selection === 'request';
                    },
                    parseInput: parsePixivUserInput,
                    profileUrl(userId) {
                        return `https://www.pixiv.net/users/${encodeURIComponent(userId)}`;
                    },
                    detectVariant(raw, selected) {
                        return /\/request\b/.test(String(raw || '')) ? 'request' : selected;
                    },
                    fetchMeta: fetchPixivUserMeta,
                    fetchIds(userId, ctx) {
                        return ctx && ctx.variant === 'request'
                            ? fetchPixivUserRequests(userId, ctx)
                            : fetchPixivUserArtworks(userId, ctx);
                    },
                    cardsEndpoint(userId) {
                        return `/api/pixiv/user/${encodeURIComponent(userId)}/illust-cards`;
                    },
                    queueId(item) { return String(item.id); },
                    cardId(idx) { return `user-thumb-${idx}`; },
                    render: renderPixivUserResults,
                    buildQueueMeta: userQueueMeta,
                    buildQueueMetaFromId(_id, ctx) {
                        return {
                            kind: type,
                            cancelWorkKey: pixivCancelWorkKey(_id),
                            typeData: pixivQueueTypeData({}, ctx),
                            authorId: Number(ctx.userId),
                            authorName: ctx.username || ctx.userId
                        };
                    }
                },
                search: {
                    dataSource: {
                        id: 'pixiv',
                        displayNamespace: 'batch',
                        displayI18nKey: 'data-source.pixiv',
                        order: 10
                    },
                    pageSize: 60,
                    requestInit: previewRequestInit,
                    thumbnailEndpoint,
                    buildRequest: buildSearchRequest,
                    buildRangeRequest,
                    formatStats: formatPixivSearchStats,
                    queueId(item) { return String(item.id); },
                    queueSource: 'search',
                    emptyResultsLabel() { return bt('status.search-no-results', '无搜索结果'); },
                    render: renderPixivSearchResults,
                    buildQueueMeta: artworkQueueMeta
                },
                series: {
                    dataSource: {
                        id: 'pixiv',
                        displayNamespace: 'batch',
                        displayI18nKey: 'data-source.pixiv',
                        order: 10
                    },
                    pageSize: 12,
                    requestInit: previewRequestInit,
                    thumbnailEndpoint,
                    apiPath(seriesId, page) {
                        return `/api/pixiv/series/${encodeURIComponent(seriesId)}?page=${page}`;
                    },
                    parseUrl: parsePixivSeriesUrl,
                    resolveSeriesId: resolvePixivSeriesId,
                    typeLabel() { return bt('series.meta.type-manga', '漫画系列'); },
                    queueId(item) { return String(item.id); },
                    cardId(idx) { return `series-thumb-${idx}`; },
                    queueSource: 'series',
                    render: renderPixivSeriesResults,
                    buildQueueMeta: seriesQueueMeta
                },
                quick: {
                    dataSource: {
                        id: 'pixiv',
                        displayNamespace: 'batch',
                        displayI18nKey: 'data-source.pixiv',
                        order: 10
                    },
                    pageSize: QUICK_PAGE_SIZE_ILLUST,
                    requestInit() { return {headers: window.PixivCredentials?.accountHeaders() || acquisitionCredentialHeaders()}; },
                    thumbnailEndpoint,
                    account: {
                        credentialMissing() { return window.PixivCredentials ? !window.PixivCredentials.accountSelection() : !cookieHasPhpsessid(); },
                        credentialIdentity() { return window.PixivCredentials?.accountIdentity(); },
                        mountCredential(root, options) { return window.PixivCredentials?.mountAccount(root, options); },
                        missingHint() {
                            return bt('quick.account.hint-no-cookie',
                                '未检测到登录 Cookie，请先在上方保存含 PHPSESSID 的 Cookie');
                        },
                        buildRequest() { return {endpoint: '/api/pixiv/me/uid'}; },
                        readId(data) { return data && data.uid; }
                    },
                    buildMyWorksIdsRequest(userId) {
                        return pixivUserIdsRequest(userId, 'artworks');
                    },
                    buildUserIdsRequest(userId) {
                        return pixivUserIdsRequest(userId, 'artworks');
                    },
                    buildCardsRequest(userId, ids) {
                        return pixivUserCardsRequest(userId, 'illust-cards', ids);
                    },
                    myWorksTitleKey: 'quick.title.my-illusts',
                    queueId(item) { return String(item.id); },
                    gridCardId(idPrefix, idx) { return `${idPrefix}-thumb-${idx}`; },
                    render: renderQuickIllustGrid,
                    innerCardHtml: pixivQuickInnerCard,
                    buildQueueMeta: artworkQueueMeta,
                    buildQueueMetaFromId(_id, ctx) {
                        return {
                            kind: type,
                            cancelWorkKey: pixivCancelWorkKey(_id),
                            typeData: pixivQueueTypeData({}, ctx)
                        };
                    },
                    actions: {
                        'my-illust-bookmarks-show': {
                            viewType: 'works-list', kind: type, pageSize: QUICK_PAGE_SIZE_ILLUST,
                            sourceType: 'my-bookmarks', scheduleRest: 'show', bookmarkEndpoint: 'illust-bookmarks',
                            buildPageRequest(ctx) {
                                return pixivMePageRequest('illust-bookmarks', {
                                    rest: ctx.rest, offset: ctx.offset, limit: ctx.limit
                                });
                            },
                            load: requirePixivQuickSession(() => loadQuickIllustBookmarks(type, 'show', 1)),
                            scheduleSource() {
                                const kindLabel = bt('schedule.kind.' + type, type);
                                const restLabel = bt('quick.schedule.rest.show', '公开');
                                return scheduleSource('my-bookmarks', 'MY_BOOKMARKS', {rest: 'show'}, type,
                                    bt('quick.schedule.source.bookmarks', '我的收藏（{kind}，{rest}）',
                                        {kind: kindLabel, rest: restLabel}));
                            }
                        },
                        'my-illust-bookmarks-hide': {
                            viewType: 'works-list', kind: type, pageSize: QUICK_PAGE_SIZE_ILLUST,
                            sourceType: 'my-bookmarks', scheduleRest: 'hide', bookmarkEndpoint: 'illust-bookmarks',
                            buildPageRequest(ctx) {
                                return pixivMePageRequest('illust-bookmarks', {
                                    rest: ctx.rest, offset: ctx.offset, limit: ctx.limit
                                });
                            },
                            load: requirePixivQuickSession(() => loadQuickIllustBookmarks(type, 'hide', 1)),
                            scheduleSource() {
                                const kindLabel = bt('schedule.kind.' + type, type);
                                const restLabel = bt('quick.schedule.rest.hide', '不公开');
                                return scheduleSource('my-bookmarks', 'MY_BOOKMARKS', {rest: 'hide'}, type,
                                    bt('quick.schedule.source.bookmarks', '我的收藏（{kind}，{rest}）',
                                        {kind: kindLabel, rest: restLabel}));
                            }
                        },
                        'my-illusts': {
                            viewType: 'works-list', kind: type, pageSize: QUICK_PAGE_SIZE_ILLUST,
                            sourceType: 'user-new', allIdsFastPath: true,
                            load: requirePixivQuickSession(() => loadQuickMyWorks(type, 1)),
                            scheduleSource(ctx) {
                                if (!ctx.uid) return null;
                                return scheduleSource('user-new', 'USER_NEW', {userId: String(ctx.uid)}, type,
                                    selfLabel(ctx.uid));
                            }
                        },
                        'my-request-artworks': {
                            viewType: 'works-list', kind: type, pageSize: QUICK_PAGE_SIZE_ILLUST,
                            sourceType: 'user-request', allIdsFastPath: true,
                            buildIdsRequest(userId) {
                                return pixivUserIdsRequest(userId, 'request-artworks');
                            },
                            buildCardsRequest(userId, ids) {
                                return pixivUserCardsRequest(userId, 'illust-cards', ids);
                            },
                            load: requirePixivQuickSession(() => loadQuickMyRequest(type, 1)),
                            scheduleSource(ctx) {
                                if (!ctx.uid) return null;
                                return scheduleSource('user-request', 'USER_REQUEST',
                                    {userId: String(ctx.uid)}, type,
                                    bt('quick.schedule.source.self-request', '我的约稿作品（账号 {uid}）', {uid: ctx.uid}));
                            }
                        },
                        'my-following-show': {
                            viewType: 'following-list', kind: type, userWorkTypes: ['illust', 'novel'],
                            buildPageRequest(ctx) {
                                return pixivMePageRequest('following', {
                                    rest: ctx.rest, offset: ctx.offset, limit: ctx.limit
                                });
                            },
                            load: requirePixivQuickSession(() => loadQuickFollowing('show', 0)),
                            scheduleSource: followingQuickScheduleSource
                        },
                        'my-following-hide': {
                            viewType: 'following-list', kind: type, userWorkTypes: ['illust', 'novel'],
                            buildPageRequest(ctx) {
                                return pixivMePageRequest('following', {
                                    rest: ctx.rest, offset: ctx.offset, limit: ctx.limit
                                });
                            },
                            load: requirePixivQuickSession(() => loadQuickFollowing('hide', 0)),
                            scheduleSource: followingQuickScheduleSource
                        },
                        'my-following-new': {
                            viewType: 'works-list', kind: type, pageSize: QUICK_PAGE_SIZE_ILLUST,
                            sourceType: 'follow-latest',
                            buildPageRequest(ctx) {
                                return pixivMePageRequest('follow-latest', {p: ctx.page});
                            },
                            load: requirePixivQuickSession(() => loadQuickFollowingNew(type, 1)),
                            scheduleSource() {
                                return scheduleSource('follow-latest', 'FOLLOW_LATEST', {}, type,
                                    bt('quick.title.following-new', '已关注的用户的新作'));
                            }
                        },
                        'my-collections': {
                            viewType: 'collection-list', kind: type,
                            buildPageRequest() { return pixivMePageRequest('collections'); },
                            buildCollectionWorksRequest(collectionId) {
                                return pixivMePageRequest(
                                    `collection/${encodeURIComponent(collectionId)}/works`);
                            },
                            load: requirePixivQuickSession(() => loadQuickCollections()),
                            scheduleSource: collectionQuickScheduleSource
                        }
                    }
                }
            }
        };
        return {descriptor};
    });
})();
