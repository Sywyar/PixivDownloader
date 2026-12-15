'use strict';

window.PixivBatch = window.PixivBatch || {};
window.PixivBatch.packets = (() => {
    const endpoint = '/api/download/batches', pacingPath = '/api/batch/pacing';
    const packetLimit = 20, itemLimit = 50;
    const refreshDelayMs = 80;
    const mediaListeners = new Map();
    const finishedResults = new WeakMap();
    let mediaTimer, mediaCloseTimer, mediaGeneration = 0, mediaController, mediaPolls = [];
    let lifetime, pageReads, events, timer;
    let packetOffset = 0, itemOffset = 0, itemTotal = 0, packetTotal = 0, selected, view, loaded = false;
    let candidateOffset = 0, candidateTotal = 0, pageTarget, candidateStamps;
    let serverSettings, pendingSettings, lastSettingsWrite = Promise.resolve(), hidden = false;
    let serverPacing = null, lastPacingWrite, pacingFailure, readingPacing;
    let packets = [], packetsMerged = false, queueRevision = 0, itemRevision = 0;
    // 合并显示时，所选组本页作品引用到的成员包视图（运行身份、run、来源与状态按成员各自匹配）。
    let members = new Map();
    let refreshQueue = false, refreshItems = false, urgentRefresh = false, reading, refreshFailed = false;
    let offPageActive = null;
    // 作品列表的计数类别筛选（与视图七项计数同名），以及队列响应里的全局汇总。
    let itemCategory = null, queueInfo = {pauseReason: null, attention: null, downloading: false, waiting: 0, candidateWorks: 0};
    // 指针或焦点停在作品列表内时推迟重排，避免正要点击的行移走；用户翻页、筛选或切换下载包时立即应用。
    let holdOrder = null, orderDeferred = false, forceOrder = false;

    function report(error) {
        if (error?.name === 'AbortError') return;
        (typeof setDockStatus === 'function' ? setDockStatus : setStatus)(error.message, 'error');
    }
    function session() {
        if (hidden) throw Object.assign(new Error('Page closed'), {name: 'AbortError'});
        return lifetime ||= new AbortController();
    }
    function current(owner) {
        if (owner !== lifetime || owner.signal.aborted) throw Object.assign(new Error('Page closed'), {name: 'AbortError'});
    }
    function request(path, method = 'GET', body, credentials, signal) {
        return call(endpoint + path, method, body, credentials, signal);
    }
    function responseError(status, body) {
        const code = typeof body?.code === 'string' ? body.code : undefined;
        const reason = typeof body?.reason === 'string' && /^[\w.-]+$/.test(body.reason) ? body.reason : undefined;
        const field = reason !== 'unknown_field' && typeof body?.field === 'string'
            && /^(?:[\w.-]+|(?:\/[\w.~:-]+)*)$/.test(body.field) ? body.field : undefined;
        const summary = [body?.error, body?.message].find(value => typeof value === 'string' && value) || 'HTTP ' + status;
        const parts = [summary];
        const detail = {status, code, field, reason};
        if (['query', 'path', 'header', 'part', 'body'].includes(body?.in)) detail.in = body.in;
        if (code === 'batch.capacity-exceeded' && Number.isInteger(body.capacity) && typeof body.autoReclaim === 'boolean') {
            Object.assign(detail, {capacity: body.capacity, autoReclaim: body.autoReclaim});
            parts[0] = bt(body.autoReclaim ? 'packet.capacity-auto' : 'packet.capacity-manual', null, {count: body.capacity});
        } else if (code === 'batch.receipt-limit' && Number.isInteger(body.receiptLimit)
                && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(body.packetId)) {
            Object.assign(detail, {packetId: body.packetId, receiptLimit: body.receiptLimit});
        } else if (code === 'batch.legacy-changed') {
            parts[0] = bt('legacy.changed');
        } else if (code === 'batch.action-changed') {
            parts[0] = bt('packet.selection-changed');
        } else if ((field === '/imageDelayMs' || field === '/pageDelayMs') && ['type', 'out_of_range'].includes(reason)) {
            parts[0] = bt(field === '/imageDelayMs' ? 'packet.invalid-image-delay' : 'packet.invalid-page-delay');
        } else {
            const label = field === '/concurrency' ? bt('settings.concurrent') : field === '/intervalMs' ? bt('settings.work-interval') : field;
            if (label && !summary.includes(label)) parts.push(label);
            parts.push(['required', 'type', 'unknown_field', 'out_of_range', 'invalid_value'].includes(reason)
                ? bt('packet.invalid.' + reason) : reason);
        }
        return Object.assign(new Error(parts.filter(Boolean).join(' · ')), detail);
    }
    async function call(path, method = 'GET', body, credentials, signal) {
        const owner = session();
        const headers = {Accept: 'application/json', ...credentials};
        if (body !== undefined) headers['Content-Type'] = 'application/json';
        const response = await fetch(BASE + path, {method, headers, credentials: 'same-origin',
            signal: signal || owner.signal, body: body === undefined ? undefined : JSON.stringify(body)});
        current(owner);
        signal?.throwIfAborted();
        if (!response.ok) {
            const error = await response.json().catch(() => null);
            current(owner);
            signal?.throwIfAborted();
            throw responseError(response.status, error);
        }
        const data = response.status === 204 || response.headers.get('content-length') === '0'
            ? null : (await response.text().then(text => text ? JSON.parse(text) : null));
        current(owner);
        signal?.throwIfAborted();
        return data;
    }
    function changed(queue, items, immediate = false) {
        if (!events || !lifetime || lifetime.signal.aborted) return;
        refreshQueue ||= queue;
        refreshItems ||= items;
        if (immediate && reading) {
            refreshQueue ||= reading.queue;
            refreshItems ||= reading.items;
            pageReads.abort();
            pageReads = null;
            reading = null;
        }
        if (immediate && !urgentRefresh) {
            urgentRefresh = true;
            clearTimeout(timer);
            timer = null;
        }
        if (timer != null || reading) return;
        timer = setTimeout(async () => {
            timer = null;
            urgentRefresh = false;
            const owner = lifetime;
            const readQueue = refreshQueue, readItems = refreshItems;
            const job = reading = {queue: readQueue, items: readItems};
            const signal = (pageReads ||= new AbortController()).signal;
            refreshQueue = false;
            refreshItems = false;
            try {
                if (readQueue) {
                    await list(signal);
                    signal.throwIfAborted();
                    job.queue = false;
                }
                if (readItems || refreshItems) {
                    refreshItems = false;
                    job.items = true;
                    current(owner);
                    await works(signal);
                }
                if (reading === job && readQueue && readItems) refreshFailed = false;
            } catch (error) {
                if (reading === job) { refreshFailed = true; report(error); }
            } finally {
                if (reading === job) {
                    reading = null;
                    if (refreshQueue || refreshItems) changed(false, false);
                }
            }
        }, urgentRefresh ? 0 : refreshDelayMs);
    }
    function selectedPacket() { return packets.find(p => p.id === selected); }
    function merging() { return state.settings?.mergeAutoPackets !== false; }
    function autoGroupId(packet) {
        if (packet?.group) return packet.id;
        return packet?.groupId ?? (packet?.autoSubmitted ? packet.submissionGroup : null);
    }
    // 首包移除后组号仍不变。单成员行保留组号用于定位，详情和操作使用实际包 ID。
    function groupEntry(row) {
        if (row.packet && (!row.autoGroup || row.packetCount <= 1))
            return row.autoGroup ? {...row.packet, groupId: row.id} : row.packet;
        const codes = Array.isArray(row.codes) ? row.codes : [];
        return {...row, group: true, code: row.needsCredentials ? 'batch.credentials-required'
                : codes.find(code => code !== 'batch.credentials-required') || null,
            run: null, runIdentity: null, submissionGroup: null, packet: undefined};
    }
    // 作品行所属的下载包：组内为对应成员，单个下载包即所选包。
    function rowPacket(row, packet = selectedPacket()) {
        if (!row || !packet || row.selectionId !== packet.id) return null;
        return packet.group ? members.get(row.packetId) || null : row.packetId === packet.id ? packet : null;
    }
    function belongs(row) { return !!rowPacket(row); }
    function status(raw) {
        if (raw === 'downloaded') return 'completed';
        if (raw.startsWith('skipped')) return 'skipped';
        if (raw === 'held' || raw === 'paused') return 'paused';
        if (['running', 'active', 'pausing', 'cancelling'].includes(raw)) return 'downloading';
        return raw;
    }
    // packet 是作品所属的下载包（组内为成员包），selection 是用户选中的列表行（单个下载包或自动提交组）。
    function project(item, packet = selectedPacket(), previous, selection = selectedPacket()) {
        const key = item.key;
        const entry = window.PixivBatch.queueTypes.scheduledQueueItem(key.workType,
            {...item, resultAttributes: item.result?.attributes ?? item.resultAttributes, workId: key.id}, {sourceType: packet?.sourceType, previous});
        return {...entry, id: entry.kind === 'novel' ? 'n' + key.id
            : entry.kind === 'illust' ? String(key.id) : entry.kind + ':' + key.id,
            title: entry.rawTitle || key.id, packetId: packet?.id, selectionId: selection?.id, workKey: key,
            status: status(item.status), rawStatus: item.status, runIdentity: packet?.runIdentity,
            liveStatusAvailable: item.result?.liveStatusAvailable === true, failureCode: item.message, statusMessageKey: messageKey(item.status, item.message), lastMessage: ''};
    }
    function workMessage(row) {
        if (row.rawStatus === 'downloaded' || row.rawStatus === 'skipped-downloaded')
            return scheduleQueueWorkMessage(row.failureCode, row.kind) || '';
        if (row.rawStatus !== 'failed') return '';
        return scheduleQueueWorkMessage(row.failureCode, row.kind) || bt('queue.status.failed', '失败');
    }
    function messageKey(raw, reason) {
        if (raw === 'paused' || raw === 'held') {
            return reason === 'DOWNLOAD_PATH_ACTION_REQUIRED' ? 'path.overflow.waiting' : 'packet.state.paused';
        }
        return {downloaded: 'queue.message.completed', cancelled: 'queue.stage.cancelled',
            'skipped-downloaded': 'schedule.queue.status.skipped-downloaded',
            'skipped-filter': 'schedule.queue.status.skipped-filter',
            pausing: 'packet.state.pausing', cancelling: 'packet.state.cancelling'}[raw] || null;
    }
    const RUNNING_STATES = ['RUNNING', 'PAUSING', 'CANCELLING'];
    // 作品仍属于当前所选，且所属下载包正在执行同一次运行。
    function runningRow(row) {
        const owner = rowPacket(row);
        return !!owner && RUNNING_STATES.includes(owner.state) && row.runIdentity === owner.runIdentity;
    }
    function offPageCurrent() {
        const packet = selectedPacket();
        if (!lifetime || !RUNNING_STATES.includes(packet?.state)) return null;
        return offPageActive?.status === 'downloading' && runningRow(offPageActive) ? offPageActive : null;
    }
    function syncMedia() {
        const packet = selectedPacket();
        const active = RUNNING_STATES.includes(packet?.state) && lifetime
            ? state.queue.filter(row => row.status === 'downloading' && runningRow(row)) : [];
        const front = offPageCurrent();
        if (front) active.push(front);
        const results = lifetime && packet ? state.queue.filter(row => belongs(row) && row.status === 'completed'
            && row.liveStatusAvailable && finishedResults.get(row) !== row.packetStamp
            && typeof window.PixivBatch.queueTypes.get(row.workKey.workType)?.packetResultProgress === 'function') : [];
        for (const [row, entry] of mediaListeners) {
            if (active.includes(row) && window.PixivBatch.queueTypes.get(row.workKey.workType) === entry.type) continue;
            removeSSEListener(row.workKey.id, entry.listener);
            mediaListeners.delete(row);
        }
        const polls = results.map(row => ({row, type: window.PixivBatch.queueTypes.get(row.workKey.workType),
            terminal: true, stamp: row.packetStamp}));
        for (const row of active) {
            const type = window.PixivBatch.queueTypes.get(row.workKey.workType);
            if (!type) continue;
            if (type.scheduledSse && !mediaListeners.has(row)) {
                const workId = String(row.workKey.id);
                const sourceType = rowPacket(row)?.sourceType || packet.sourceType;
                const listener = data => {
                    if (mediaListeners.get(row)?.listener !== listener || window.PixivBatch.queueTypes.get(row.workKey.workType) !== type
                            || packet.id !== selected || data.scheduleRunIdentity !== row.runIdentity
                            || data.workType !== row.workKey.workType || row.status !== 'downloading') return;
                    Object.assign(row, {totalImages: data.totalImages, downloadedCount: data.downloadedCount,
                        stepProgress: data.stepProgress, overallPercent: data.overallPercent,
                        uploadProgress: data.uploadProgress || null, imageProgress: data.imageProgress, ugoiraProgress: data.ugoiraProgress,
                        bookmarkResult: data.bookmarkResult, collectionResult: data.collectionResult});
                    if ((data.title && data.title !== row.rawTitle) || (data.presentationAttributes
                            && Object.entries(data.presentationAttributes).some(([key, value]) => row.presentationAttributes?.[key] !== value))) {
                        const presentation = window.PixivBatch.queueTypes.scheduledQueueItem(row.kind,
                            {workId, title: data.title, presentationAttributes: data.presentationAttributes},
                            {sourceType, previous: row});
                        Object.assign(row, {title: presentation.rawTitle || data.title || row.title,
                            rawTitle: presentation.rawTitle || data.title || row.rawTitle,
                            presentationAttributes: presentation.presentationAttributes, typeData: presentation.typeData,
                            xRestrict: presentation.xRestrict, isAi: presentation.isAi});
                    }
                    renderQueue(row);
                };
                addSSEListener(workId, listener);
                mediaListeners.set(row, {type, listener});
            }
            if (typeof type.packetWorkProgress === 'function') polls.push({row, type});
        }
        if (mediaListeners.size) {
            clearTimeout(mediaCloseTimer);
            mediaCloseTimer = null;
            ensureSharedSSE();
        } else if (packet?.state === 'RUNNING' && packet.pending > 0 && state.sharedSse) {
            // 最后一项完成与下一项开始可能分两条事件到达，给同一包留一个合并窗口。
            mediaCloseTimer ??= setTimeout(closeUnusedMedia, refreshDelayMs);
        } else closeUnusedMedia();
        if (polls.length === mediaPolls.length && polls.every(({row, type, terminal, stamp}, index) => {
            const old = mediaPolls[index];
            return row === old.row && type === old.type && terminal === old.terminal && stamp === old.stamp;
        })) return;
        stopMediaPolls();
        mediaPolls = polls;
        if (!polls.length) return;
        const generation = mediaGeneration;
        mediaController = new AbortController();
        const signal = mediaController.signal;
        const poll = async () => {
            for (const entry of polls) {
                const {row, type, terminal} = entry;
                if (entry.done) continue;
                if (generation !== mediaGeneration) return;
                try {
                    if (window.PixivBatch.queueTypes.get(row.workKey.workType) !== type) { entry.done = true; continue; }
                    if (terminal) {
                        const result = await type.packetResultProgress(row, signal);
                        if (generation !== mediaGeneration) return;
                        if (window.PixivBatch.queueTypes.get(row.workKey.workType) !== type) { entry.done = true; continue; }
                        if (!result || result.done) {
                            entry.done = true;
                            finishedResults.set(row, row.packetStamp);
                        }
                        if (result?.liveStatus) { row.liveStatus = result.liveStatus; renderQueue(row); }
                        continue;
                    }
                    const patch = await type.packetWorkProgress(row.workKey.id, row.runIdentity, signal);
                    if (generation !== mediaGeneration || !patch || row.status !== 'downloading'
                            || window.PixivBatch.queueTypes.get(row.workKey.workType) !== type) continue;
                    Object.assign(row, {stepProgress: patch.stepProgress, overallPercent: patch.overallPercent,
                        uploadProgress: patch.uploadProgress, novelStage: patch.novelStage, novelEmbedded: patch.novelEmbedded, novelCover: patch.novelCover});
                    renderQueue(row);
                } catch (error) {
                    if (generation === mediaGeneration) report(error);
                }
            }
            if (generation === mediaGeneration && polls.some(entry => !entry.done)) mediaTimer = setTimeout(poll, 1200);
        };
        poll();
    }
    function stopMediaPolls() {
        mediaPolls = [];
        mediaGeneration++;
        clearTimeout(mediaTimer);
        mediaController?.abort();
        mediaController = null;
    }
    function closeUnusedMedia() {
        clearTimeout(mediaCloseTimer);
        mediaCloseTimer = null;
        if (state.sharedSse && !Object.keys(state.sseListeners).length && !Object.keys(state.sseRefs).length) closeAllSSE();
    }
    function releaseMedia() {
        stopMediaPolls();
        mediaListeners.forEach(({listener}, row) => removeSSEListener(row.workKey.id, listener));
        mediaListeners.clear();
        closeUnusedMedia();
    }
    async function list(signal) {
        const revision = ++queueRevision;
        const settingsWrite = pendingSettings ? null : lastSettingsWrite;
        const grouped = merging();
        const read = (offset, limit) => request((grouped ? '/groups' : '') + '?offset=' + offset + '&limit=' + limit + '&finishedLast=true',
            'GET', undefined, undefined, signal);
        let queue = await read(packetOffset, packetLimit);
        if (revision !== queueRevision) return;
        if (packetOffset > 0 && packetOffset >= queue.total) {
            packetOffset = Math.floor(Math.max(0, queue.total - 1) / packetLimit) * packetLimit;
            return list(signal);
        }
        const previous = selectedPacket();
        const groupId = !pageTarget && autoGroupId(previous);
        const switching = !pageTarget && previous && packetsMerged !== grouped;
        const field = grouped ? 'rows' : 'packets';
        let target = grouped && groupId || (switching ? previous.id : null);
        // 逐包视图把已完成包排在末尾。组号对应的首包可能已被回收，按组内队列顺序确认首个成员。
        if (switching && !grouped && groupId && !queue.packets.some(packet => packet.id === target)) {
            try {
                const members = await request('/groups/' + groupId + '/packets?offset=0&limit=1', 'GET', undefined, undefined, signal);
                if (revision !== queueRevision) return;
                target = members.packets[0]?.id;
            } catch (error) {
                if (revision !== queueRevision) return;
                if (error.code !== 'batch.not-found') throw error;
                target = null;
            }
        }
        // 显式翻页时不追踪旧选择；合并视图的候选包另行分页。
        if (target && !(grouped && previous.state === 'CANDIDATE') && queue.total > packetLimit
                && !queue[field].some(entry => entry.id === target)) {
            for (let offset = 0, total = queue.total; offset < total; offset += 200) {
                const page = await read(offset, 200);
                if (revision !== queueRevision) return;
                const index = page[field].findIndex(entry => entry.id === target);
                if (index < 0) continue;
                const start = Math.floor(index / packetLimit) * packetLimit;
                packetOffset = offset + start;
                queue = {...page, [field]: page[field].slice(start, start + packetLimit)};
                break;
            }
        }
        packetTotal = queue.total;
        // 逐包列表已包含候选包。合并视图单独对候选包分页，不占用提交组的页数。
        const drafts = queue.candidates || [];
        candidateStamps = drafts.map(p => ({id: p.id, revision: p.candidateRevision}));
        candidateTotal = grouped ? drafts.length : 0;
        if (switching && grouped && previous.state === 'CANDIDATE') {
            const index = drafts.findIndex(packet => packet.id === previous.id);
            if (index >= 0) candidateOffset = Math.floor(index / packetLimit) * packetLimit;
        }
        if (candidateOffset >= candidateTotal) candidateOffset = Math.floor(Math.max(0, candidateTotal - 1) / packetLimit) * packetLimit;
        const listed = grouped ? queue.rows.map(groupEntry) : queue.packets;
        packets = grouped ? drafts.slice(candidateOffset, candidateOffset + packetLimit).concat(listed) : listed;
        packetsMerged = grouped;
        if (switching && !grouped && target) selected = target;
        if (groupId && !selectedPacket()) {
            const match = listed.find(packet => autoGroupId(packet) === groupId);
            if (match) selected = match.id;
        }
        const current = selectedPacket();
        if (current && (current.id !== previous?.id || !!current.group !== !!previous?.group
                || current.candidateRevision !== previous?.candidateRevision)) {
            members = new Map();
            offPageActive = null;
            forceOrder = true;
            itemRevision++;
            changed(false, true);
        }
        const candidates = window.PixivBatch.candidates;
        if (candidates) candidates.update({...queue, packets});
        queueInfo = {pauseReason: queue.pauseReason || null, attention: queue.attention || null,
            downloading: !!queue.downloading, waiting: Number(queue.waiting) || 0, activeWorks: Number(queue.activeWorks) || 0,
            submittedSnapshot: queue.submittedSnapshot,
            candidateSnapshot: queue.candidateSnapshot, candidateWorks: drafts.reduce((sum, packet) => sum + (Number(packet.total) || 0), 0)};
        loaded = true;
        state.isPaused = queue.paused;
        state.isRunning = candidates ? !!queue.downloading : !queue.paused;
        if (settingsWrite === lastSettingsWrite) applySettings(queue.settings);
        if (!current || pageTarget) {
            selected = (pageTarget === 'packet' && listed[0] || packets[0])?.id;
            pageTarget = null;
            members = new Map();
            itemRevision++;
            itemCategory = null;
            offPageActive = null;
            itemOffset = 0;
            forceOrder = true;
            changed(false, true);
        }
        renderPanel();
        updateStats();
        updateButtonsState();
    }
    async function works(signal) {
        const revision = ++itemRevision;
        const id = selected;
        let page = {items: [], total: 0};
        if (id) {
            const filter = itemCategory ? '&category=' + encodeURIComponent(itemCategory) : '';
            const path = (selectedPacket()?.group ? '/groups/' : '/') + id + '/items';
            try { page = await request(path + '?offset=' + itemOffset + '&limit=' + itemLimit + '&finishedLast=true' + filter, 'GET', undefined, undefined, signal); }
            catch (error) {
                if (id !== selected || revision !== itemRevision) return;
                if (error.code !== 'batch.not-found') throw error;
                changed(true, true);
                return;
            }
        }
        if (id !== selected || revision !== itemRevision) return;
        itemTotal = page.total;
        if (itemOffset > 0 && itemOffset >= itemTotal) {
            itemOffset = Math.floor(Math.max(0, itemTotal - 1) / itemLimit) * itemLimit;
            return works(signal);
        }
        const packet = selectedPacket();
        const previousMembers = members;
        if (packet?.group) members = new Map(page.packets.map(member => [member.id, member]));
        const identity = (packetId, key) => JSON.stringify([packetId, key.workType, key.id]);
        const previous = new Map(state.queue.map(row => [identity(row.packetId, row.workKey), row]));
        const previousFront = offPageActive;
        if (previousFront) previous.set(identity(previousFront.packetId, previousFront.workKey), previousFront);
        const dirty = [];
        function readRow(item) {
            const owner = packet?.group ? members.get(item.packetId) : packet;
            if (!owner) throw new Error(bt('packet.selection-changed'));
            const old = previous.get(identity(owner.id, item.key));
            const stamp = JSON.stringify(item);
            if (old && old.selectionId === id && old.runIdentity === owner.runIdentity) {
                if (old.packetStamp !== stamp || old.rawStatus !== item.status) {
                    Object.assign(old, project(item, owner, old, packet), {packetStamp: stamp});
                    dirty.push(old);
                } else if (packet.group && previousMembers.get(owner.id)?.state !== owner.state) {
                    dirty.push(old);
                }
                return old;
            }
            return {...project(item, owner, undefined, packet), packetStamp: stamp};
        }
        const next = pageItems(page, true).map(readRow);
        offPageActive = page.offPageActiveWork ? readRow(page.offPageActiveWork) : null;
        let reordered = next.length !== state.queue.length || next.some((row, i) => row !== state.queue[i]);
        if (reordered && !itemCategory && !forceOrder && state.queue.length && holdOrder?.()) {
            // 已显示的行继续原位更新；新顺序等用户离开列表后重新读取。
            orderDeferred = true;
            reordered = false;
        } else {
            forceOrder = false;
            orderDeferred = false;
        }
        if (reordered) state.queue = next;
        syncMedia();
        if (reordered) {
            renderQueue(undefined, true, true);
            syncAllResultsQueueState();
        }
        dirty.forEach(row => renderQueue(row, true));
        // 计数与状态行（含页外的队首标题）随状态、顺序或队首变化刷新。
        if (reordered || dirty.length || previousFront !== offPageActive) updateStats();
        renderPanel();
    }
    function pageItems(page, finishedLast = false) {
        if (page.candidateWorks?.length) return page.candidateWorks.map(key => ({key, status: 'pending', presentation: {}}));
        if (!page.undiscoveredWorks?.length) return page.items;
        if (page.workOrder?.length) {
            const identity = ({workType, id}) => JSON.stringify([workType, id]);
            const rows = new Map([...page.items, ...page.undiscoveredWorks].map(row => [identity(row.key), row]));
            return page.workOrder.map(key => rows.get(identity(key)));
        }
        const split = finishedLast ? page.items.findIndex(item => finished(item.status)) : -1;
        if (split < 0) return [...page.items, ...page.undiscoveredWorks];
        return [...page.items.slice(0, split), ...page.undiscoveredWorks, ...page.items.slice(split)];
    }
    function finished(raw) {
        return raw === 'downloaded' || raw === 'skipped-downloaded' || raw === 'skipped-filter';
    }
    // 导出和打包按页提取文本或 ID，避免整组的作品视图随结果一起常驻。
    async function allWorks(mapPage = rows => rows) {
        const packet = selectedPacket();
        if (!packet) return [];
        const rows = [];
        let total, revision;
        try {
            for (let offset = 0; ; offset += 200) {
                const page = await request((packet.group ? '/groups/' : '/') + packet.id + '/items?offset=' + offset + '&limit=200&exportOrder=true');
                if (selected !== packet.id) return null;
                const current = selectedPacket();
                total ??= page.total;
                revision ??= page.exportInfo?.revision;
                if (!current || !!current.group !== !!packet.group || current.memberSnapshot !== packet.memberSnapshot
                        || current.candidateRevision !== packet.candidateRevision || total !== page.total || page.offset !== offset
                        || !Number.isSafeInteger(total) || total < 0
                        || typeof revision !== 'string' || !revision || revision !== page.exportInfo?.revision)
                    throw new Error(bt('packet.selection-changed'));
                const owners = new Map((page.packets || []).map(member => [member.id, member]));
                const works = pageItems(page).map(item => {
                    const owner = packet.group ? owners.get(item.packetId) : packet;
                    if (!owner) throw new Error(bt('packet.selection-changed'));
                    return project(item, owner, undefined, packet);
                });
                rows.push(...mapPage(works));
                if (offset + 200 >= page.total) return rows;
            }
        } catch (error) { report(error); return null; }
    }
    function delta(event) {
        const {packetId, work, status: raw, group} = JSON.parse(event.data);
        window.PixivBatch.candidates?.invalidate(work);
        if (work && raw === 'downloaded' && typeof notifyFirstDownloadCompleted === 'function') notifyFirstDownloadCompleted();
        const mine = packetId === selected || !!selectedPacket()?.group && (group === selected || members.has(packetId));
        if (!work) { changed(true, mine); return; }
        if (!mine) { changed(true, false); return; }
        // 同一组的不同成员可能包含同一作品（如重试后重新加入），按所属下载包精确匹配。
        const matches = item => item.workKey.workType === work.workType && item.workKey.id === work.id && item.packetId === packetId;
        const row = offPageActive && matches(offPageActive) ? offPageActive : state.queue.find(matches);
        if (!row || raw === 'removed') { itemRevision++; changed(true, true); return; }
        const wasFinished = finished(row.rawStatus);
        const statusChanged = raw !== row.rawStatus;
        const nextStatus = status(raw);
        const filterStatus = itemCategory === 'active' ? 'downloading' : itemCategory;
        const membershipChanged = filterStatus && (row.status === filterStatus) !== (nextStatus === filterStatus);
        if (statusChanged) row.failureCode = null;
        row.status = nextStatus;
        row.rawStatus = raw;
        row.statusMessageKey = messageKey(raw, row.failureCode);
        const reload = membershipChanged || row === offPageActive || wasFinished || (statusChanged && !!reading)
            || !['running', 'active', 'pending'].includes(raw);
        if (reload) itemRevision++;
        changed(true, reload);
        syncMedia();
        renderQueue(row, true);
        updateStats();
    }
    function editingSchedule() {
        return typeof scheduleSettingsDraft !== 'undefined' && scheduleSettingsDraft || typeof scheduleState !== 'undefined' && scheduleState.editing;
    }
    function showValue(id, value) {
        const input = document.getElementById(id);
        if (input && !input.dataset.editing) input.value = value ?? input.defaultValue;
    }
    function applySettings(settings) {
        if (pendingSettings) return;
        serverSettings = settings;
        const manual = editingSchedule()?.original?.settings || state.settings;
        manual.concurrent = settings.concurrency;
        manual.interval = settings.intervalMs / (manual.intervalUnit === 'ms' ? 1 : 1000);
        if (editingSchedule()) return;
        showValue('s-concurrent', settings.concurrency);
        showValue('s-interval', state.settings.interval);
        window.PixivDownloadProfiles?.refresh();
    }
    async function settings(concurrency, intervalMs) {
        const values = pendingSettings = {concurrency, intervalMs};
        const readOnly = concurrency === undefined && intervalMs === undefined;
        let saved = false;
        try {
            const owner = session();
            const write = lastSettingsWrite.then(async () => {
                current(owner);
                // 另一字段只用于回填，服务端在队列锁内合并本次修改。
                if (concurrency === undefined || intervalMs === undefined) {
                    const latest = (await request('?offset=0&limit=1')).settings;
                    current(owner);
                    values.concurrency ??= latest.concurrency;
                    values.intervalMs ??= latest.intervalMs;
                    if (readOnly) return;
                }
                return request('/queue/settings', 'PUT', {concurrency, intervalMs});
            });
            lastSettingsWrite = write.catch(() => {});
            await write;
            saved = true;
            return true;
        } catch (error) { report(error); return false; }
        finally {
            if (pendingSettings === values) {
                pendingSettings = null;
                if (saved) applySettings(values);
                else serverSettings = null;
                if (!readOnly) changed(true, false);
            }
        }
    }
    // 图片间隔与翻页间隔由下载插件保存，对整个队列生效；编辑计划任务时，设置抽屉改的是任务自己的值。
    function applyPacing(pacing) {
        const manual = editingSchedule()?.original?.settings || state.settings;
        const unit = manual.imageDelayUnit === 's' ? 's' : 'ms';
        if ('imageDelayMs' in pacing) manual.imageDelay = pacing.imageDelayMs / (unit === 's' ? 1000 : 1);
        if ('pageDelayMs' in pacing) manual.pageDelayMs = pacing.pageDelayMs ?? null;
        if (editingSchedule()) return;
        showValue('s-image-delay', state.settings.imageDelay);
        showValue('s-page-delay', state.settings.pageDelayMs);
        window.PixivDownloadProfiles?.refresh();
    }
    function validPageDelay(delay) {
        return delay === null || Number.isInteger(delay) && delay >= 0 && delay <= 2147483647;
    }
    async function readPacing() {
        const result = await call(pacingPath);
        if (!validPageDelay(result?.pageDelayMs)) throw new Error(bt('packet.invalid-page-delay'));
        return result;
    }
    // 另存和覆盖都不能把页面初值当成队列设置。复用在途请求，之后的重试只补读缺失项。
    async function beforeCapture() {
        const owner = session();
        if (!pendingSettings && !serverSettings) settings();
        if (!lastPacingWrite && !serverPacing) pacing();
        while (pendingSettings || lastPacingWrite) {
            await Promise.all([lastSettingsWrite, lastPacingWrite]);
            current(owner);
        }
        if (!Number.isInteger(serverSettings?.concurrency) || !Number.isInteger(serverSettings.intervalMs)
            || !Number.isInteger(serverPacing?.imageDelayMs) || !validPageDelay(serverPacing.pageDelayMs))
            throw new Error('profiles.not-ready');
    }
    async function searchPacing() {
        const owner = session(), draft = editingSchedule();
        if (!draft) {
            // 每次多页搜索读取一次，复用进行中的读取，排在本页尚未完成的写入之后。
            if (!lastPacingWrite || !readingPacing) pacing();
            while (lastPacingWrite) {
                await lastPacingWrite;
                current(owner);
            }
        }
        const pageDelayMs = draft ? draft.settings.pageDelayMs : serverPacing?.pageDelayMs;
        if (!validPageDelay(pageDelayMs)) throw new Error(pacingFailure || bt('packet.invalid-page-delay'));
        return {pageDelayMs, signal: owner.signal};
    }
    // 初读、比较、写入和失败回读共用顺序。只有最后一次操作能更新输入框，null 表示按来源自动。
    function pacing(values, {explicit = false} = {}) {
        if (hidden || values && editingSchedule()) return Promise.resolve(false);
        const owner = session();
        const write = (lastPacingWrite || Promise.resolve()).then(async () => {
            let success = true;
            try {
                current(owner);
                pacingFailure = null;
                if (!values) serverPacing = await readPacing();
                else {
                    // 清空输入框恢复自动或应用方案时，另一页面可能已经修改设置。只提交明确指定的字段。
                    if (explicit && (!('imageDelayMs' in values) || !('pageDelayMs' in values))) {
                        serverPacing = await readPacing();
                        current(owner);
                    }
                    const changes = explicit ? values
                        : Object.fromEntries(Object.entries(values).filter(([key, value]) => serverPacing?.[key] !== value));
                    if (Object.keys(changes).length) {
                        await call(pacingPath, 'PUT', changes);
                        serverPacing = {...serverPacing, ...changes};
                    }
                }
            } catch (error) {
                if (owner.signal.aborted) return false;
                success = false;
                pacingFailure = error.message;
                report(error);
                serverPacing = null;
                if (values) {
                    try { serverPacing = await readPacing(); }
                    catch (readError) { report(readError); }
                }
            }
            if (write === lastPacingWrite) {
                lastPacingWrite = null;
                if (serverPacing) applyPacing(serverPacing);
            }
            return success;
        });
        readingPacing = !values;
        lastPacingWrite = write;
        return write;
    }
    async function command(action, row, target = selectedPacket()) {
        const id = row?.packetId || target?.id;
        if (row && (!belongs(row) || !state.queue.includes(row))) return false;
        if (!id && !action.startsWith('queue/')) return false;
        // 合并显示时，所选自动提交组的整组操作走组接口；作品行操作仍发给所属下载包。
        const group = !row && !action.startsWith('queue/') && target?.group ? '/groups/' + id : null;
        const needsReceipt = group || action === 'queue/retry';
        try {
            let result;
            if (action === 'resolve' && row) {
                const run = rowPacket(row)?.run, signal = lifetime?.signal;
                if (!signal || !belongs(row) || !state.queue.includes(row)) return false;
                const choice = await chooseQueuePathAction(row.workKey.id, signal);
                if (!choice || signal.aborted || lifetime?.signal !== signal
                        || rowPacket(row)?.run !== run || !state.queue.includes(row)) return false;
                await request('/' + id + '/resolve', 'POST', {expectedRun: run, workType: row.workKey.workType,
                    workId: row.workKey.id, reasonCode: 'DOWNLOAD_PATH_ACTION_REQUIRED',
                    userAction: choice.value, rememberForRun: !!choice.remember});
            } else if (row) {
                const updated = await request('/' + id + '/items/' + action, 'POST', row.workKey);
                if (action === 'delete' && updated === null && selected === id) selected = null;
            } else if (action === 'queue/submit') {
                if (!candidateStamps?.length || candidateStamps.some(p => !p.id || !Number.isSafeInteger(p.revision) || p.revision < 0))
                    throw responseError(409, {code: 'batch.action-changed'});
                await request('/queue/submit', 'POST', {candidates: candidateStamps, requireAll: true});
            } else if (action === 'queue/clear-candidates') {
                await clearCandidates(target?.candidateSnapshot);
            } else if (action === 'queue/retry') {
                result = await request('/queue/retry', 'POST', undefined, {Prefer: 'return=representation'});
            } else if (action.startsWith('queue/')) await request('/' + action, 'POST');
            else if (group && (action === 'delete' || action === 'cancel')) {
                if (!target.memberSnapshot) throw new Error(bt('packet.selection-changed'));
                const expected = '?expectedMembers=' + encodeURIComponent(target.memberSnapshot);
                if (action === 'delete') result = await request(group + expected, 'DELETE');
                else result = await request(group + '/cancel' + expected, 'POST');
            } else if (group && action === 'credentials') result = await request(group + '/credentials', 'PUT', {}, pixivHeader());
            else if (group) result = await request(group + '/' + action, 'POST');
            else if (action === 'delete') {
                const candidate = target.state === 'CANDIDATE';
                if (candidate && !Number.isSafeInteger(target.candidateRevision)) throw new Error(bt('packet.selection-changed'));
                await request('/' + id + (candidate ? '?expectedCandidateRevision=' + target.candidateRevision : ''), 'DELETE');
            }
            else if (action === 'credentials') await request('/' + id + '/credentials', 'PUT',
                {expectedRun: target.run}, pixivHeader());
            else await request('/' + id + '/' + action, 'POST');
            if (needsReceipt) {
                if (!Number.isSafeInteger(result?.applied) || result.applied < 0
                        || !Number.isSafeInteger(result.skipped) || result.skipped < 0)
                    throw new Error(bt('packet.action-unconfirmed'));
                if (!result.applied) {
                    changed(true, true, true);
                    (typeof setDockStatus === 'function' ? setDockStatus : setStatus)(bt('packet.none-applied'), 'info');
                    return false;
                }
            }
            // 用户对作品行的操作（移除、重试等）要立即反映到列表顺序上。
            if (row) forceOrder = true;
            changed(true, true);
            return true;
        } catch (error) {
            if (needsReceipt && error.name === 'SyntaxError') error = new Error(bt('packet.action-unconfirmed'));
            report(error);
            if (error.code === 'batch.action-changed' || needsReceipt && !error.status) changed(true, true, true);
            return false;
        }
    }
    function setView(renderer) {
        view = renderer;
        renderPanel();
    }
    function select(id) {
        if (id === selected || !packets.some(packet => packet.id === id)) return false;
        pageTarget = null;
        selected = id;
        offPageActive = null;
        members = new Map();
        itemCategory = null;
        forceOrder = true;
        itemRevision++;
        itemOffset = 0;
        releaseMedia();
        changed(false, true, true);
        renderPanel();
        return true;
    }
    // 先从原页按包或组定位，连续切换回原视图时也能保留所选成员。
    function regroup() {
        queueRevision++;
        itemRevision++;
        pageTarget = null;
        itemOffset = 0;
        members = new Map();
        offPageActive = null;
        forceOrder = true;
        releaseMedia();
        changed(true, true, true);
    }
    function page(scope, amount) {
        if (scope === 'packet' || scope === 'candidate') {
            queueRevision++;
            pageTarget = scope;
            if (scope === 'candidate') candidateOffset = Math.max(0, candidateOffset + amount * packetLimit);
            else packetOffset = Math.max(0, packetOffset + amount * packetLimit);
        } else {
            itemRevision++;
            itemOffset = Math.max(0, itemOffset + amount * itemLimit);
        }
        forceOrder = true;
        changed(scope !== 'item', true, true);
    }
    // 再次选择同一类别即取消筛选；类别名与视图计数字段一致。
    function filter(category) {
        itemCategory = category && category !== itemCategory ? category : null;
        itemRevision++;
        itemOffset = 0;
        forceOrder = true;
        changed(false, true, true);
        renderPanel();
    }
    function setOrderHold(hold) { holdOrder = hold; }
    function releaseOrder() {
        if (orderDeferred) changed(false, true, true);
    }
    function renderPanel() {
        view?.({loaded, packets, selected: selectedPacket(), paused: state.isPaused, settings: serverSettings,
            filter: itemCategory, queue: queueInfo,
            packetPage: {offset: packetOffset, limit: packetLimit, total: packetTotal, merged: packetsMerged},
            candidatePage: {offset: candidateOffset, limit: packetLimit, total: candidateTotal},
            itemPage: {offset: itemOffset, limit: itemLimit, total: itemTotal}});
    }
    function open() {
        if (events) return;
        hidden = false;
        session();
        const source = events = new EventSource(BASE + endpoint + '/events');
        const reload = () => {
            if (source !== events) return;
            window.PixivBatch.candidates?.invalidate();
            changed(true, true);
        };
        source.addEventListener('open', reload);
        source.addEventListener('heartbeat', () => { if (source === events && refreshFailed) changed(true, true); });
        source.addEventListener('reset', reload);
        source.addEventListener('change', event => { if (source === events) delta(event); });
        changed(true, true);
        pacing();
    }
    function close() {
        hidden = true;
        offPageActive = null;
        members.clear();
        candidateStamps = null;
        window.PixivBatch.candidates?.close();
        releaseMedia();
        if (state.sharedSse) closeAllSSE();
        lifetime?.abort();
        lifetime = null;
        pendingSettings = serverSettings = serverPacing = null;
        lastPacingWrite = pacingFailure = null;
        lastSettingsWrite = Promise.resolve();
        events?.close();
        events = null;
        pageReads?.abort();
        pageReads = null;
        clearTimeout(timer);
        timer = reading = null;
        refreshQueue = refreshItems = urgentRefresh = refreshFailed = orderDeferred = false;
        queueRevision++; itemRevision++;
    }
    function confirmedSnapshot(value) {
        if (typeof value !== 'string' || !/^[0-9a-f]{64}$/.test(value))
            throw Object.assign(new Error(bt('packet.selection-changed')), {code: 'batch.action-changed'});
        return value;
    }
    async function clearCandidates(snapshot) {
        const result = await request('/queue/clear-candidates?expectedCandidateSnapshot=' + confirmedSnapshot(snapshot),
            'POST', undefined, {Prefer: 'return=representation'});
        const key = result == null ? 'candidate.clear-processed' : result.cleared ? 'candidate.cleared' : 'candidate.none-to-clear';
        setDockStatus({key, args: {count: result?.cleared}}, result?.cleared ? 'success' : 'info');
    }
    // manual 只加入候选包、不按自动提交设置启动；submissionId 由调用方固定时，重复提交返回同一回执。
    async function submit(snapshot, name, credentials, {manual = false, submissionId, expectedItems, replace, candidateSnapshot} = {}) {
        const candidates = window.PixivBatch.candidates;
        const {autoStartOnEnqueue, autoStartWhileDownloading} = state.settings;
        const query = new URLSearchParams({whenIdle: !manual && autoStartOnEnqueue === true,
            whileDownloading: !manual && autoStartWhileDownloading === true});
        if (replace) query.set('replaceCandidateSnapshot', confirmedSnapshot(candidateSnapshot));
        query.set('submissionId', submissionId || candidates.submissionId());
        if (expectedItems) query.set('expectedItems', expectedItems);
        const receipt = await request('/queue/enqueue?' + query, 'POST', {name: Array.from(String(name)).slice(0, 100).join(''),
            sourceType: snapshot.sourceType, activationToken: snapshot.activationToken, definition: snapshot.params}, credentials);
        if (!receipt?.packet?.id || !Number.isInteger(receipt.added) || receipt.added < 0) throw new Error(bt('packet.missing-receipt'));
        candidates.invalidate();
        changed(true, true, true);
        return receipt;
    }
    function packetInput(items) {
        const runtime = window.PixivBatch.queueTypes;
        const owners = new Map(items.map(item => [item.kind || 'illust', runtime.get(item.kind || 'illust')]));
        const first = owners.values().next().value;
        if (!first?.packetSource || [...owners.values()].some(owner => owner?.packetSource !== first.packetSource))
            throw new Error(bt('packet.incompatible'));
        const definition = first.packetDefinition(structuredClone(items));
        if (!definition || typeof definition !== 'object' || Array.isArray(definition) || typeof definition.then === 'function') {
            if (typeof definition?.then === 'function') Promise.resolve(definition).catch(report);
            throw new Error(bt('packet.incompatible'));
        }
        return {owners, sourceType: first.packetSource, params: structuredClone(definition)};
    }

    // 旧队列的 kind 是队列类型。只有类型模块生成的定义才包含服务端用于去重的作品键。
    function packetKeys(items, source) {
        const {params, sourceType} = packetInput(items);
        const layout = source.packetLayout;
        const at = (node, path) => path?.reduce((value, key) =>
            value != null && Object.hasOwn(value, key) ? value[key] : undefined, node);
        const entries = at(params, layout.array);
        if (sourceType !== source.sourceType || !Array.isArray(entries) || entries.length !== items.length)
            throw new Error(bt('packet.legacy-unconfirmed'));
        return entries.map(entry => {
            const workType = layout.type ? at(entry, layout.type) : layout.workType;
            const id = at(entry, layout.id);
            if (typeof workType !== 'string' || !workType.trim() || typeof id !== 'string' && !Number.isSafeInteger(id))
                throw new Error(bt('packet.legacy-unconfirmed'));
            return {workType: workType.trim(), id: String(id)};
        });
    }

    async function enqueue(items, {replace = false, candidateSnapshot, onError, onAccepted, manual = false, submissionId, expectedSource} = {}) {
        if (!items.length) return 0;
        try {
            const owner = session(), credentials = {...pixivHeader()};
            syncSettings();
            const runtime = window.PixivBatch.queueTypes;
            const {owners, sourceType, params} = packetInput(items);
            const sources = window.PixivBatch.scheduleSources;
            if (!expectedSource && (manual || !sources.descriptor(sourceType))) await sources.refresh(false);
            const source = sources.descriptor(sourceType);
            current(owner);
            if (!source?.activationToken || expectedSource && (source.sourceType !== expectedSource.sourceType
                    || source.activationToken !== expectedSource.activationToken) || [...owners].some(([type, owner]) => runtime.get(type) !== owner))
                throw new Error(bt('packet.incompatible'));
            const expectedItems = manual || source.packetItems ? items.length : null;
            const receipt = await submit({sourceType, activationToken: source.activationToken, params},
                items[0].title || sourceType, credentials, {manual, submissionId, expectedItems, replace, candidateSnapshot});
            if (receipt.added > items.length) throw new Error(bt('packet.missing-receipt'));
            if (manual && receipt.itemCount !== items.length) throw new Error(bt('packet.legacy-unconfirmed'));
            onAccepted?.(receipt.packet);
            return receipt.added;
        } catch (error) {
            if (error.code === 'batch.action-changed') changed(true, true, true);
            if (expectedSource) throw error;
            report(error);
            if (error?.name !== 'AbortError') onError?.(error);
            return 0;
        }
    }
    async function whole(range, context) {
        try {
            const sources = window.PixivBatch.scheduleSources;
            const owner = session(), credentials = {...pixivHeader()};
            context ||= typeof altScheduleSourceContext === 'function' ? altScheduleSourceContext(0, true) : scheduleSourceContext(true);
            context = {...context, editingTask: null, editingSourceType: null, manualPacket: true, pageRange: range};
            const snapshot = await sources.prepareSubmission(sources.captureForMode(state.mode, context), context);
            current(owner);
            await submit(snapshot, snapshot.quickLabel || snapshot.sourceType, credentials);
            return true;
        } catch (error) { report(error); return false; }
    }
    window.addEventListener('pagehide', close);
    window.addEventListener('pageshow', event => { if (event.persisted) open(); });
    async function clear(snapshot = queueInfo.submittedSnapshot) {
        try {
            const owner = session();
            const path = '/queue/clear-submitted?expectedSubmittedSnapshot=' + confirmedSnapshot(snapshot);
            // 服务端在同一事务中停止所有目标。只等在途包退出，随后仍按确认时的范围删除。
            let result = await request(path + '&cancelActive=true', 'POST');
            if (result.stopping.length) {
                for (const id of result.stopping) {
                    let packet;
                    do {
                        if (packet || id === result.stopping[0]) await new Promise(resolve => setTimeout(resolve, 250));
                        current(owner);
                        packet = await request('/' + encodeURIComponent(id));
                    } while (packet.state === 'CANCELLING');
                    if (!['CANCELLED', 'COMPLETED'].includes(packet.state))
                        throw responseError(409, {code: 'batch.action-changed'});
                }
                current(owner);
                result = await request(path, 'POST');
            }
            const removed = result.cleared;
            changed(true, true);
            (typeof setDockStatus === 'function' ? setDockStatus : setStatus)(
                {key: removed ? 'packet.cleared-all' : 'packet.none-to-clear', args: {count: removed}}, removed ? 'success' : 'info');
            return true;
        } catch (error) {
            if (error.code === 'batch.not-found') error = responseError(409, {code: 'batch.action-changed'});
            report(error);
            changed(true, true, error.code === 'batch.action-changed');
            return false;
        }
    }
    return {open, close, request, responseError, allWorks, workMessage, command, settings, pacing, searchPacing, beforeCapture, packetKeys, enqueue, whole,
        clear, renderPanel, selectedPacket, rowPacket, belongs, offPageCurrent, setView, select, page, filter, setOrderHold,
        releaseOrder, regroup, get candidateSnapshot() { return queueInfo.candidateSnapshot; },
        get submittedSnapshot() { return queueInfo.submittedSnapshot; }};
})();

function addItemsToQueue(ids, metadata, source, username, authorId, authorName, onAccepted) {
    return window.PixivBatch.packets.enqueue(ids.map((id, i) => {
        const item = metadata?.[i] || {};
        return {...item, id: String(id), source: item.source || source, username: item.username || username,
            authorId: item.authorId || authorId, authorName: item.authorName || authorName};
    }), {onAccepted});
}
function commandQueueItem(action, id) {
    const matches = state.queue.filter(row => row.id === String(id));
    return matches.length === 1 ? window.PixivBatch.packets.command(action, matches[0]) : Promise.resolve(false);
}
function removeFromQueue(id) {
    return commandQueueItem('delete', id);
}
function requestQueueItemCancel(id) {
    return commandQueueItem('cancel', id);
}
function start() { return window.PixivBatch.packets.command(window.PixivBatch.candidates ? 'queue/submit' : 'queue/start'); }
function pause() { return window.PixivBatch.packets.command('queue/pause'); }
function resume() { return window.PixivBatch.packets.command('queue/start'); }
function handleStart() { return start(); }
function handlePause() { return state.isPaused ? resume() : pause(); }
function handleRetry() { return window.PixivBatch.packets.command('retry'); }
function stopAndClear(snapshot) { return window.PixivBatch.packets.clear(snapshot); }
async function handleClear() {
    const confirmClear = typeof abConfirm === 'function' ? abConfirm : uiConfirmKey;
    const snapshot = window.PixivBatch.packets.submittedSnapshot ?? null;
    if (await confirmClear('dialog.confirm-clear-queue')) await stopAndClear(snapshot);
}

const packetQueueActions = {addItemsToQueue, removeFromQueue, requestQueueItemCancel};
const packetRunActions = {start, pause, resume, stopAndClear, handleStart, handlePause, handleRetry, handleClear};
Object.assign(window.PixivBatch.queue ||= {}, packetQueueActions);
Object.assign(window.PixivBatch.download ||= {}, packetRunActions);
if (window.PixivBatchAlt) {
    Object.assign(window.PixivBatchAlt.queue, packetQueueActions);
    Object.assign(window.PixivBatchAlt.engine, packetRunActions, {requestQueueItemCancel});
}
