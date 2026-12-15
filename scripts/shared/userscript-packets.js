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
