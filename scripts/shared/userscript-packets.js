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
        this.finishedTranslations.clear();
        this.thumbnailMembership = null;
        this._queueController.abort();
        this._queueController = new AbortController();
    }
    targetChanged() {
        this.resetObservation();
        this.packetBase = serverBase;
        this.packetId = null;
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
                            let reason;
                            try {
                                const body = JSON.parse(response.responseText);
                                reason = [body?.error || body?.message || body?.code, body?.field, body?.reason]
                                    .filter(value => typeof value === 'string' && value).join(' · ');
                            }
                            catch (_) { /* The backend may return an empty error response. */ }
                            const error = new Error(reason || 'HTTP ' + response.status);
                            error.status = response.status;
                            throw error;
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
        const receipt = await this.request(base, '/api/download/batches/queue/enqueue?' + query, 'POST', {name: Array.from(source.username || sourceType).slice(0, 100).join(''),
            sourceType, activationToken: descriptor.activationToken, definition: {kind, source, filters, download}},
            library.defaultId ? {'X-Acquisition-Credentials': library.defaultId} : {}, signal);
        if (!packetUuid.test(receipt?.packet?.id) || !Number.isInteger(receipt.added))
            throw new Error(UserscriptDownloadOptions.text('unavailable'));
        this.packetId = receipt.packet.id;
        this.packetOffset = null;
        this.pageOffset = 0;
        await this.refresh();
        if (signal.aborted || base !== serverBase) throw new DOMException('Target changed', 'AbortError');
        return receipt;
    }
    // 旧版脚本把队列保存在 GM 存储中，由各脚本的 legacyQueueKeys() 给出全部键（User Batch 按画师分键），合并为一次导入或丢弃。
    // 按键列表缓存解析结果，轮询不重复读取；逐键解析，只保留待导入的作品。
    legacyQueue() {
        const keys = this.legacyQueueKeys?.() || [];
        const id = keys.join('\n');
        if (this.legacyCache?.id === id) return this.legacyCache.value;
        const found = [], works = [];
        let total = 0;
        for (const key of keys) {
            let saved = null;
            try { saved = JSON.parse(GM_getValue(key, null) || 'null'); } catch { saved = null; }
            const queue = Array.isArray(saved?.queue) ? saved.queue : [];
            if (!queue.length) continue;
            found.push(key);
            total += queue.length;
            for (const item of queue) {
                if (item?.id == null || ['completed', 'skipped'].includes(item.status)) continue;
                const id = String(item.id), novel = item.kind === 'novel' || /^n\d+$/.test(id);
                const work = {kind: novel ? 'novel' : 'illust', id: novel ? id.slice(1) : id};
                if (/^\d+$/.test(work.id)) works.push(work);
            }
        }
        const value = found.length ? {keys: found, total, works} : null;
        this.legacyCache = {id, value};
        return value;
    }
    // 由键和分片序号确定提交 ID；导入中途失败后重试，后端按回执去重。四个种子的 FNV-1a 只作幂等键。
    legacySubmissionId(text) {
        const hex = [0x811c9dc5, 0x9e3779b9, 0x85ebca6b, 0xc2b2ae35].map(seed => {
            let hash = seed >>> 0;
            for (let i = 0; i < text.length; i++) hash = Math.imul(hash ^ text.charCodeAt(i), 0x01000193) >>> 0;
            return hash.toString(16).padStart(8, '0');
        }).join('');
        return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
    }
    async importLegacy() {
        const legacy = this.legacyQueue();
        if (!legacy || this.legacyBusy) return false;
        this.legacyBusy = true;
        try {
            let added = 0;
            for (let offset = 0, chunk = 0; offset < legacy.works.length; offset += 1000, chunk++) {
                const receipt = await this.submit('explicit-list', 'mixed', {acquisitionMode: 'single-import',
                    works: legacy.works.slice(offset, offset + 1000)}, false,
                    {manual: true, submissionId: this.legacySubmissionId(legacy.keys.join('\n') + ':' + legacy.total + ':' + chunk)});
                added += receipt.added;
            }
            legacy.keys.forEach(key => GM_deleteValue(key));
            this.legacyCache = null;
            this.ui.setStatus(t('packet.legacy-imported', null, {count: added}));
            await this.refresh();
            return true;
        } catch (error) { this.error(error); return false; }
        finally { this.legacyBusy = false; }
    }
    async discardLegacy() {
        const legacy = this.legacyQueue();
        if (!legacy || this.legacyBusy || !confirm(t('packet.legacy-confirm-discard', null, {count: legacy.total}))) return false;
        legacy.keys.forEach(key => GM_deleteValue(key));
        this.legacyCache = null;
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
        if (row.packet && (!row.autoGroup || row.packetCount <= 1)) return row.packet;
        const codes = Array.isArray(row.codes) ? row.codes : [];
        return {...row, group: true, packet: undefined,
            code: codes.includes('batch.credentials-required') ? 'batch.credentials-required' : codes[0] || null};
    }
    itemsPath(entry) {
        return '/api/download/batches/' + (entry?.group ? 'groups/' : '') + entry.id + '/items';
    }
    async allWorks() {
        const id = this.packetId, base = this.packetBase, signal = this._queueController.signal;
        if (!id) return [];
        const entry = this.selectedEntry?.id === id ? this.selectedEntry : {id};
        const rows = [];
        try {
            for (let offset = 0; ; offset += 200) {
                const page = await this.request(base, this.itemsPath(entry) + '?offset=' + offset + '&limit=200&exportOrder=true',
                    'GET', undefined, {}, signal);
                if (id !== this.packetId) return null;
                const owners = new Map((page.packets || []).map(member => [member.id, member]));
                rows.push(...this.pageItems(page).map(item => this.project(item, entry.group ? owners.get(item.packetId) : undefined)));
                if (offset + 200 >= page.total) return rows;
            }
        } catch (error) { this.error(error); return null; }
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
    async refresh() {
        if (this.suspended || !this.ui?.elements?.startBtn) return;
        if (this.packetBase !== serverBase) return this.targetChanged();
        const base = this.packetBase, revision = ++this.revision;
        clearTimeout(this.timer);
        try {
            const offset = this.packetOffset || 0;
            const queue = await this.request(base, '/api/download/batches/groups?limit=20&offset=' + offset);
            if (revision !== this.revision) return;
            queue.packets = queue.rows.map(row => this.groupEntry(row));
            const lastOffset = Math.floor(Math.max(0, queue.total - 1) / 20) * 20;
            this.packetOffset = this.packetOffset === null ? lastOffset : Math.min(offset, lastOffset);
            if (this.packetOffset !== offset) return this.refresh();
            this.hasCandidates = !!queue.candidates?.length;
            if (offset === 0 && this.hasCandidates) queue.packets = [...queue.candidates, ...queue.packets];
            this.isRunning = !!queue.downloading;
            this.isPaused = queue.paused;
            this.serverSettings = queue.settings;
            const {concurrent, interval, intervalUnitBtn} = this.ui.elements;
            const unit = this.globalSettings?.intervalUnit || intervalUnitBtn?.textContent || 's';
            const amount = queue.settings.intervalMs / (unit === 's' ? 1000 : 1);
            if (this.globalSettings) Object.assign(this.globalSettings, {interval: amount, concurrent: queue.settings.concurrency});
            if (concurrent && document.activeElement !== concurrent) concurrent.value = queue.settings.concurrency;
            if (interval && document.activeElement !== interval) interval.value = amount;
            this.loadPacing(base);
            const selected = this.packetId || queue.packets[0]?.id;
            let rows = [], packet = null, offPageActive = null, total = 0;
            if (selected) {
                // 不在本页的自动提交组没有单独的头信息接口，回到本页首项。
                const listed = queue.packets.find(packet => packet.id === selected);
                if (!listed && this.selectedEntry?.group) { this.packetId = null; return this.refresh(); }
                const entry = listed || {id: selected};
                const [header, page] = await Promise.all([listed || this.request(base, '/api/download/batches/' + selected),
                    this.request(base, this.itemsPath(entry) + '?limit=50&offset=' + this.pageOffset)]);
                if (revision !== this.revision) return;
                this.packetId = selected;
                this.selectedEntry = packet = header;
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
            const summary = JSON.stringify([this.stats, this.isPaused, this.isRunning, this.hasCandidates, rows.length]);
            if (this.summary !== summary) {
                this.ui.updateStats(this.stats);
                this.ui.updateButtonsState(this.isRunning, this.isPaused);
                this.summary = summary;
            }
            this.pager(total, packet, queue);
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
        const packets = queue.packets.slice();
        if (packet && !packets.some(entry => entry.id === packet.id)) packets.push(packet);
        const existing = new Map(Array.from(select.options, option => [option.value, option]));
        packets.forEach((entry, index) => {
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
        resumePacket.hidden = !finalization && !(packet?.state === 'FAILED' && packet.canResume === true);
        resumePacket.dataset.finalization = String(finalization);
        resumePacket.textContent = t(finalization ? 'packet.retry-finalization' : 'packet.resume');
        const label = t('packet.workbench');
        if (link.textContent !== label) link.textContent = label;
        link.href = serverBase + '/pixiv-batch-alt.html';
        previous.disabled = this.pageOffset === 0;
        next.disabled = this.pageOffset + 50 >= total;
    }
    async command(action, item) {
        const base = this.packetBase;
        try {
            const route = '/api/download/batches/';
            const packetId = this.packetId;
            if (!action.startsWith('queue/') && !packetId) return false;
            const group = !item && this.selectedEntry?.id === packetId && this.selectedEntry.group;
            const path = action.startsWith('queue/') ? action : item ? (item.packetId || packetId) + '/items/' + action
                : (group ? 'groups/' : '') + packetId + '/' + action;
            const signal = this._queueController.signal;
            let body = item?.key;
            if (action === 'queue/submit') {
                const queue = await this.request(base, '/api/download/batches?offset=0&limit=1', 'GET', undefined, {}, signal);
                body = {candidates: (queue.candidates || []).map(p => ({id:p.id, revision:p.candidateRevision}))};
            }
            const clearing = action === 'queue/clear-candidates';
            const result = await this.request(base, route + path, 'POST', body, clearing ? {Prefer: 'return=representation'} : {}, signal);
            if (clearing) {
                const key = result == null ? 'packet.clear-processed' : result.cleared ? 'packet.cleared' : 'packet.none-to-clear';
                this.ui.setStatus(t(key, null, {count: result?.cleared}));
            } else if (action === 'delete' && item && result === null && !signal.aborted && this.packetId === packetId) {
                this.packetId = null;
                this.pageOffset = 0;
            }
            await this.refresh();
            return true;
        } catch (error) { this.error(error); return false; }
    }
    start() { return this.command('queue/submit'); }
    pause() { return this.command('queue/pause'); }
    resume() { return this.command('queue/start'); }
    retry() { return this.command('queue/retry'); }
    async stopAndClear() {
        this.resetObservation();
        return this.command('queue/clear-candidates');
    }
    removeFromQueue(id) {
        const item = this.queue.find(row => row.id === id);
        return item?.removable && this.packetId === this.renderedPacketId ? this.command('delete', item) : Promise.resolve(false);
    }
    async savePacing(concurrency, intervalMs) {
        const base = this.packetBase, signal = this._queueController.signal;
        const update = async () => {
            try {
                await this.request(base, '/api/download/batches/queue/settings', 'PUT', {concurrency, intervalMs}, {}, signal);
                await this.refresh();
            } catch (error) { this.error(error); }
        };
        this.pacingWrite = (this.pacingWrite || Promise.resolve()).then(update);
        return this.pacingWrite;
    }
    // 图片间隔由下载插件保存、对整个队列生效：每个服务器只在首次刷新时读取，之后以本页写入的值为准。
    // 读取失败时不重试，避免每次轮询都报同一个错误；切换服务器或重新打开页面后再读。
    async loadPacing(base) {
        if (this.pacingBase === base) return;
        this.pacingBase = base;
        try { this.applyImageDelay((await this.request(base, '/api/batch/pacing')).imageDelayMs); }
        catch (error) { this.error(error); }
    }
    applyImageDelay(imageDelayMs) {
        if (!Number.isInteger(imageDelayMs)) return;
        this.serverImageDelayMs = imageDelayMs;
        const {imageDelay, imageDelayUnitBtn} = this.ui.elements;
        const unit = this.globalSettings?.imageDelayUnit || imageDelayUnitBtn?.textContent || 'ms';
        const amount = unit === 's' ? imageDelayMs / 1000 : imageDelayMs;
        if (this.globalSettings) this.globalSettings.imageDelay = amount;
        if (imageDelay && document.activeElement !== imageDelay) imageDelay.value = amount;
    }
    // 只提交图片间隔：翻页间隔由工作台维护，这里不覆盖。切换单位不改变毫秒值，不重复提交。
    async saveImageDelay(imageDelayMs) {
        if (imageDelayMs === this.serverImageDelayMs) return this.pacingWrite;
        const base = this.packetBase, signal = this._queueController.signal;
        const update = async () => {
            try {
                await this.request(base, '/api/batch/pacing', 'PUT', {imageDelayMs}, {}, signal);
                this.serverImageDelayMs = imageDelayMs;
            } catch (error) {
                // 写入失败时恢复显示后端的值，不让未保存的数值看起来已经生效。
                this.error(error);
                this.applyImageDelay(this.serverImageDelayMs);
            }
        };
        this.pacingWrite = (this.pacingWrite || Promise.resolve()).then(update);
        return this.pacingWrite;
    }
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
        const key = JSON.stringify([row.key.workType, row.key.id]);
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
