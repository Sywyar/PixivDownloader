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
    let serverSettings, lastSettingsWrite = Promise.resolve(), hidden = false;
    let serverPacing = null, lastPacingWrite = Promise.resolve();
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
    async function call(path, method = 'GET', body, credentials, signal) {
        const owner = session();
        const headers = {Accept: 'application/json', ...credentials};
        if (body !== undefined) headers['Content-Type'] = 'application/json';
        const response = await fetch(BASE + path, {method, headers, credentials: 'same-origin',
            signal: signal || owner.signal, body: body === undefined ? undefined : JSON.stringify(body)});
        current(owner);
        signal?.throwIfAborted();
        if (!response.ok) {
            const error = await response.json().catch(() => ({}));
            throw Object.assign(new Error(error.error || error.message || 'HTTP ' + response.status), {code: error.code});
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
    // 自动提交组的行用组号作身份；组号就是首个成员包的 ID，组从一个包增长为多个时所选项不变。
    function groupEntry(row) {
        if (row.packet && (!row.autoGroup || row.packetCount <= 1)) return row.packet;
        const codes = Array.isArray(row.codes) ? row.codes : [];
        return {...row, group: true, code: codes.includes('batch.credentials-required') ? 'batch.credentials-required' : codes[0] || null,
            run: null, runIdentity: null, submissionGroup: null, packet: undefined};
    }
    // 作品行所属的下载包：组内为对应成员，单个下载包即所选包。
    function rowPacket(row, packet = selectedPacket()) {
        if (!row || !packet || row.selectionId !== packet.id) return null;
        return packet.group ? members.get(row.packetId) || null : packet;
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
        const grouped = merging();
        const queue = await request((grouped ? '/groups' : '') + '?offset=' + packetOffset + '&limit=' + packetLimit + '&finishedLast=true',
            'GET', undefined, undefined, signal);
        if (revision !== queueRevision) return;
        packetTotal = queue.total;
        if (packetOffset > 0 && packetOffset >= packetTotal) {
            packetOffset = Math.floor(Math.max(0, packetTotal - 1) / packetLimit) * packetLimit;
            return list(signal);
        }
        const wasGroup = !!selectedPacket()?.group;
        packets = grouped ? queue.rows.map(groupEntry) : queue.packets;
        packetsMerged = grouped;
        // 所选行在单个下载包与自动提交组之间转换（同一 ID）时，作品改从对应接口读取。
        if (selectedPacket() && !!selectedPacket().group !== wasGroup) {
            members = new Map();
            itemRevision++;
            changed(false, true);
        }
        const candidates = window.PixivBatch.candidates;
        if (candidates) candidates.update({...queue, packets});
        queueInfo = {pauseReason: queue.pauseReason || null, attention: queue.attention || null,
            downloading: !!queue.downloading, waiting: Number(queue.waiting) || 0, activeWorks: Number(queue.activeWorks) || 0,
            candidateWorks: (queue.candidates || []).reduce((sum, packet) => sum + (Number(packet.total) || 0), 0)};
        loaded = true;
        state.isPaused = queue.paused;
        state.isRunning = candidates ? !!queue.downloading : !queue.paused;
        applySettings(queue.settings);
        if (!selectedPacket()) {
            selected = packets[0]?.id;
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
        if (packet?.group) members = new Map((page.packets || []).map(member => [member.id, member]));
        const identity = key => JSON.stringify([key.workType, key.id]);
        const previous = new Map(state.queue.map(row => [identity(row.workKey), row]));
        const previousFront = offPageActive;
        if (previousFront) previous.set(identity(previousFront.workKey), previousFront);
        const dirty = [];
        function readRow(item) {
            const owner = packet?.group ? members.get(item.packetId) : packet;
            const old = previous.get(identity(item.key));
            const stamp = JSON.stringify(item);
            if (old && old.selectionId === id && old.packetId === owner?.id && old.runIdentity === owner?.runIdentity) {
                if (old.packetStamp !== stamp || old.rawStatus !== item.status) {
                    Object.assign(old, project(item, owner, old, packet), {packetStamp: stamp});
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
    async function allWorks() {
        const packet = selectedPacket();
        if (!packet) return [];
        const rows = [];
        try {
            for (let offset = 0; ; offset += 200) {
                const page = await request((packet.group ? '/groups/' : '/') + packet.id + '/items?offset=' + offset + '&limit=200&exportOrder=true');
                if (selected !== packet.id) return null;
                const owners = new Map((page.packets || []).map(member => [member.id, member]));
                rows.push(...pageItems(page).map(item => project(item, packet.group ? owners.get(item.packetId) : packet, undefined, packet)));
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
        if (input && input !== document.activeElement) input.value = value ?? input.defaultValue;
    }
    function applySettings(settings) {
        serverSettings = settings;
        if (editingSchedule()) return;
        const unit = state.settings.intervalUnit === 'ms' ? 'ms' : 's';
        state.settings.concurrent = settings.concurrency;
        state.settings.interval = settings.intervalMs / (unit === 's' ? 1000 : 1);
        showValue('s-concurrent', settings.concurrency);
        showValue('s-interval', state.settings.interval);
    }
    async function settings(concurrency, intervalMs) {
        try {
            const owner = session();
            const write = lastSettingsWrite.then(() => {
                current(owner);
                return request('/queue/settings', 'PUT', {concurrency, intervalMs});
            });
            lastSettingsWrite = write.catch(() => {});
            await write;
            changed(true, false);
        }
        catch (error) { report(error); changed(true, false); }
    }
    // 图片间隔与翻页间隔由下载插件保存，对整个队列生效；编辑计划任务时，设置抽屉改的是任务自己的值。
    function applyPacing(pacing) {
        serverPacing = pacing;
        if (editingSchedule()) return;
        const unit = state.settings.imageDelayUnit === 's' ? 's' : 'ms';
        state.settings.imageDelay = pacing.imageDelayMs / (unit === 's' ? 1000 : 1);
        state.settings.pageDelayMs = pacing.pageDelayMs ?? null;
        showValue('s-image-delay', state.settings.imageDelay);
        showValue('s-page-delay', state.settings.pageDelayMs);
        window.PixivDownloadProfiles?.refresh();
    }
    async function loadPacing() {
        try { applyPacing(await call(pacingPath)); }
        catch (error) { report(error); }
    }
    // 部分更新：只提交与后端不同的字段，不会用旧值覆盖其它页面刚改过的另一项；pageDelayMs 为 null 表示按来源自动。
    async function pacing(values) {
        const changes = Object.fromEntries(Object.entries(values)
            .filter(([key, value]) => !serverPacing || (serverPacing[key] ?? null) !== value));
        if (!Object.keys(changes).length) return;
        try {
            const owner = session();
            const write = lastPacingWrite.then(() => {
                current(owner);
                return call(pacingPath, 'PUT', changes);
            });
            lastPacingWrite = write.catch(() => {});
            await write;
            applyPacing({...serverPacing, ...changes});
        } catch (error) {
            report(error);
            if (error?.name !== 'AbortError') await loadPacing();
        }
    }
    async function command(action, row) {
        const id = row?.packetId || selected;
        if (row && (!belongs(row) || !state.queue.includes(row))) return false;
        if (!id && !action.startsWith('queue/')) return false;
        // 合并显示时，所选自动提交组的整组操作走组接口；作品行操作仍发给所属下载包。
        const group = !row && !action.startsWith('queue/') && selectedPacket()?.group ? '/groups/' + id : null;
        try {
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
                const {candidates} = await request('?offset=0&limit=1');
                await request('/queue/submit', 'POST', {candidates: candidates.map(p => ({id:p.id, revision:p.candidateRevision}))});
            } else if (action === 'queue/clear-candidates') {
                await clearCandidates();
            } else if (action.startsWith('queue/')) await request('/' + action, 'POST');
            else if (group && action === 'delete') await request(group, 'DELETE');
            else if (group && action === 'credentials') await request(group + '/credentials', 'PUT', {}, pixivHeader());
            else if (group) await request(group + '/' + action, 'POST');
            else if (action === 'delete') await request('/' + id, 'DELETE');
            else if (action === 'credentials') await request('/' + id + '/credentials', 'PUT',
                {expectedRun: selectedPacket().run}, pixivHeader());
            else await request('/' + id + '/' + action, 'POST');
            // 用户对作品行的操作（移除、重试等）要立即反映到列表顺序上。
            if (row) forceOrder = true;
            changed(true, true);
            return true;
        } catch (error) { report(error); return false; }
    }
    function setView(renderer) {
        view = renderer;
        renderPanel();
    }
    function select(id) {
        if (id === selected || !packets.some(packet => packet.id === id)) return false;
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
    // 切换合并显示后按新的列表口径重新读取；所选组号等于首个成员包 ID，关闭合并后仍选中该包。
    function regroup() {
        queueRevision++;
        itemRevision++;
        packetOffset = 0;
        itemOffset = 0;
        members = new Map();
        offPageActive = null;
        forceOrder = true;
        releaseMedia();
        changed(true, true, true);
    }
    function page(scope, amount) {
        if (scope === 'packet') {
            queueRevision++;
            packetOffset = Math.max(0, packetOffset + amount * packetLimit);
        } else {
            itemRevision++;
            itemOffset = Math.max(0, itemOffset + amount * itemLimit);
        }
        forceOrder = true;
        changed(scope === 'packet', true, true);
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
        loadPacing();
    }
    function close() {
        hidden = true;
        offPageActive = null;
        window.PixivBatch.candidates?.close();
        releaseMedia();
        if (state.sharedSse) closeAllSSE();
        lifetime?.abort();
        lifetime = null;
        events?.close();
        events = null;
        pageReads?.abort();
        pageReads = null;
        clearTimeout(timer);
        timer = reading = null;
        refreshQueue = refreshItems = urgentRefresh = refreshFailed = orderDeferred = false;
        queueRevision++; itemRevision++;
    }
    async function clearCandidates() {
        const result = await request('/queue/clear-candidates', 'POST', undefined, {Prefer: 'return=representation'});
        const key = result == null ? 'candidate.clear-processed' : result.cleared ? 'candidate.cleared' : 'candidate.none-to-clear';
        setDockStatus({key, args: {count: result?.cleared}}, result?.cleared ? 'success' : 'info');
    }
    // manual 只加入候选包、不按自动提交设置启动；submissionId 由调用方固定时，重复提交返回同一回执。
    async function submit(snapshot, name, credentials, replace = false, {manual = false, submissionId} = {}) {
        const candidates = window.PixivBatch.candidates;
        const {autoStartOnEnqueue, autoStartWhileDownloading} = state.settings;
        const query = new URLSearchParams({whenIdle: !manual && autoStartOnEnqueue === true,
            whileDownloading: !manual && autoStartWhileDownloading === true});
        if (replace) {
            const {candidateSnapshot} = await request('?offset=0&limit=1');
            if (!/^[0-9a-f]{64}$/.test(candidateSnapshot)) throw new Error(bt('packet.missing-receipt'));
            query.set('replaceCandidateSnapshot', candidateSnapshot);
        }
        query.set('submissionId', submissionId || candidates.submissionId());
        const receipt = await request('/queue/enqueue?' + query, 'POST', {name: Array.from(String(name)).slice(0, 100).join(''),
            sourceType: snapshot.sourceType, activationToken: snapshot.activationToken, definition: snapshot.params}, credentials);
        if (!receipt?.packet?.id || !Number.isInteger(receipt.added)) throw new Error(bt('packet.missing-receipt'));
        candidates.invalidate();
        changed(true, true, true);
        return receipt;
    }
    async function enqueue(items, {replace = false, onError, onAccepted, manual = false, submissionId} = {}) {
        if (!items.length) return 0;
        try {
            const owner = session(), credentials = {...pixivHeader()};
            syncSettings();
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
            const params = structuredClone(definition);
            const sourceType = first.packetSource;
            const sources = window.PixivBatch.scheduleSources;
            if (!sources.activationToken(sourceType)) await sources.refresh(false);
            const activationToken = sources.activationToken(sourceType);
            current(owner);
            if (!activationToken || [...owners].some(([type, owner]) => runtime.get(type) !== owner))
                throw new Error(bt('packet.incompatible'));
            const receipt = await submit({sourceType, activationToken, params}, items[0].title || sourceType, credentials, replace,
                {manual, submissionId});
            onAccepted?.(receipt.packet);
            return receipt.added;
        } catch (error) {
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
    async function listPackets() {
        const listed = [];
        for (let offset = 0; ; offset += 200) {
            const page = await request('?offset=' + offset + '&limit=200');
            listed.push(...page.packets);
            if (offset + 200 >= page.total) return listed;
        }
    }
    const RUNNABLE = ['QUEUED', 'RUNNING', 'PAUSING', 'RETRY_LATER'];
    const STOPPING = ['RUNNING', 'CANCELLING', 'PAUSING'];
    // 先取消所有可能开始或正在下载的包，避免逐个删除期间队列派发下一个包；等它们停止后逐个删除记录。
    async function removePackets(listed, owner) {
        const stopping = [];
        for (const packet of listed) {
            current(owner);
            stopping.push({id: packet.id, view: RUNNABLE.includes(packet.state)
                ? await request('/' + packet.id + '/cancel', 'POST') || await request('/' + packet.id) : packet});
        }
        let removed = 0;
        for (const {id, view} of stopping) {
            let p = view;
            while (p && STOPPING.includes(p.state)) {
                await new Promise(resolve => setTimeout(resolve, 250));
                current(owner);
                p = await request('/' + id);
            }
            current(owner);
            await request('/' + id, 'DELETE');
            removed++;
        }
        changed(true, true);
        return removed;
    }
    async function clear() {
        try {
            const owner = session();
            const removed = await removePackets(await listPackets(), owner);
            (typeof setDockStatus === 'function' ? setDockStatus : setStatus)(
                {key: removed ? 'packet.cleared-all' : 'packet.none-to-clear', args: {count: removed}}, removed ? 'success' : 'info');
            return true;
        } catch (error) { report(error); changed(true, true); return false; }
    }
    function settingsChanged(concurrency, intervalMs) {
        return serverSettings && (serverSettings.concurrency !== concurrency || serverSettings.intervalMs !== intervalMs);
    }
    return {open, close, request, allWorks, workMessage, command, settings, settingsChanged, pacing, enqueue, whole,
        clear, renderPanel, selectedPacket, rowPacket, belongs, offPageCurrent, setView, select, page, filter, setOrderHold,
        releaseOrder, regroup};
})();

function addItemsToQueue(ids, metadata, source, username, authorId, authorName, onAccepted) {
    return window.PixivBatch.packets.enqueue(ids.map((id, i) => {
        const item = metadata?.[i] || {};
        return {...item, id: String(id), source: item.source || source, username: item.username || username,
            authorId: item.authorId || authorId, authorName: item.authorName || authorName};
    }), {onAccepted});
}
function removeFromQueue(id) {
    const item = state.queue.find(row => row.id === String(id));
    return item ? window.PixivBatch.packets.command('delete', item) : Promise.resolve(false);
}
function requestQueueItemCancel(id) {
    const item = state.queue.find(row => row.id === String(id));
    return item ? window.PixivBatch.packets.command('cancel', item) : Promise.resolve(false);
}
function start() { return window.PixivBatch.packets.command(window.PixivBatch.candidates ? 'queue/submit' : 'queue/start'); }
function pause() { return window.PixivBatch.packets.command('queue/pause'); }
function resume() { return window.PixivBatch.packets.command('queue/start'); }
function handleStart() { return start(); }
function handlePause() { return state.isPaused ? resume() : pause(); }
function handleRetry() { return window.PixivBatch.packets.command('retry'); }
function stopAndClear() { return window.PixivBatch.packets.clear(); }
async function handleClear() {
    const confirmClear = typeof abConfirm === 'function' ? abConfirm : uiConfirmKey;
    if (await confirmClear('dialog.confirm-clear-queue')) await stopAndClear();
}

const packetQueueActions = {addItemsToQueue, removeFromQueue, requestQueueItemCancel};
const packetRunActions = {start, pause, resume, stopAndClear, handleStart, handlePause, handleRetry, handleClear};
Object.assign(window.PixivBatch.queue ||= {}, packetQueueActions);
Object.assign(window.PixivBatch.download ||= {}, packetRunActions);
if (window.PixivBatchAlt) {
    Object.assign(window.PixivBatchAlt.queue, packetQueueActions);
    Object.assign(window.PixivBatchAlt.engine, packetRunActions, {requestQueueItemCancel});
}
