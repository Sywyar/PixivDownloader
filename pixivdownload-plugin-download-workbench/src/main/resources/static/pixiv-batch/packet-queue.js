'use strict';

window.PixivBatch = window.PixivBatch || {};
window.PixivBatch.packets = (() => {
    const endpoint = '/api/download/batches';
    const packetLimit = 20, itemLimit = 50;
    const mediaListeners = new Map();
    const finishedResults = new WeakMap();
    let mediaTimer, mediaGeneration = 0, mediaController, mediaSignature = '';
    let lifetime, events, timer;
    let packetOffset = 0, itemOffset = 0, itemTotal = 0, packetTotal = 0, selected, view, loaded = false;
    let serverSettings, lastSettingsWrite = Promise.resolve(), hidden = false;
    let packets = [], queueRevision = 0, itemRevision = 0;
    let refreshQueue = false, refreshItems = false, reading, refreshFailed = false;
    let offPageActive = null;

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
    async function request(path, method = 'GET', body, credentials) {
        const owner = session();
        const headers = {Accept: 'application/json', ...credentials};
        if (body !== undefined) headers['Content-Type'] = 'application/json';
        const response = await fetch(BASE + endpoint + path, {method, headers, credentials: 'same-origin',
            signal: owner.signal, body: body === undefined ? undefined : JSON.stringify(body)});
        current(owner);
        if (!response.ok) {
            const error = await response.json().catch(() => ({}));
            throw Object.assign(new Error(error.error || error.message || 'HTTP ' + response.status), {code: error.code});
        }
        const data = response.status === 204 || response.headers.get('content-length') === '0'
            ? null : (await response.text().then(text => text ? JSON.parse(text) : null));
        current(owner);
        return data;
    }
    function changed(queue, items) {
        if (!events || !lifetime || lifetime.signal.aborted) return;
        refreshQueue ||= queue;
        refreshItems ||= items;
        if (timer != null || reading) return;
        timer = setTimeout(async () => {
            timer = null;
            const owner = reading = lifetime;
            const readQueue = refreshQueue, readItems = refreshItems;
            refreshQueue = false;
            refreshItems = false;
            try {
                if (readQueue) await list();
                if (readItems || refreshItems) {
                    refreshItems = false;
                    current(owner);
                    await works();
                }
                if (owner === lifetime && readQueue && readItems) refreshFailed = false;
            } catch (error) {
                if (owner === lifetime) { refreshFailed = true; report(error); }
            } finally {
                if (reading === owner) {
                    reading = null;
                    if (refreshQueue || refreshItems) changed(false, false);
                }
            }
        }, 80);
    }
    function selectedPacket() { return packets.find(p => p.id === selected); }
    function status(raw) {
        if (raw === 'downloaded') return 'completed';
        if (raw.startsWith('skipped')) return 'skipped';
        if (raw === 'held' || raw === 'paused') return 'paused';
        if (['running', 'active', 'pausing', 'cancelling'].includes(raw)) return 'downloading';
        return raw;
    }
    function project(item, packet = selectedPacket(), previous) {
        const key = item.key;
        const entry = window.PixivBatch.queueTypes.scheduledQueueItem(key.workType,
            {...item, resultAttributes: item.result?.attributes ?? item.resultAttributes, workId: key.id}, {sourceType: packet?.sourceType, previous});
        return {...entry, id: entry.kind === 'novel' ? 'n' + key.id
            : entry.kind === 'illust' ? String(key.id) : entry.kind + ':' + key.id,
            title: entry.rawTitle || key.id, packetId: packet?.id, workKey: key,
            status: status(item.status), rawStatus: item.status, runIdentity: packet?.runIdentity,
            liveStatusAvailable: item.result?.liveStatusAvailable === true, failureCode: item.message, statusMessageKey: messageKey(item.status, item.message), lastMessage: ''};
    }
    function failureText(row) {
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
    function offPageCurrent() {
        const packet = selectedPacket();
        if (!lifetime || !['RUNNING', 'PAUSING', 'CANCELLING'].includes(packet?.state)) return null;
        return offPageActive?.status === 'downloading' && offPageActive.packetId === packet.id
            && offPageActive.runIdentity === packet.runIdentity ? offPageActive : null;
    }
    function syncMedia() {
        const packet = selectedPacket();
        const active = ['RUNNING', 'PAUSING', 'CANCELLING'].includes(packet?.state) && lifetime ? state.queue.filter(row =>
            row.status === 'downloading' && row.runIdentity === packet.runIdentity && row.packetId === packet.id) : [];
        const front = offPageCurrent();
        if (front) active.push(front);
        const results = lifetime && packet ? state.queue.filter(row => row.packetId === packet.id && row.status === 'completed'
            && row.liveStatusAvailable && finishedResults.get(row) !== row.packetStamp
            && typeof window.PixivBatch.queueTypes.get(row.workKey.workType)?.packetResultProgress === 'function') : [];
        const signature = JSON.stringify([packet?.id, packet?.runIdentity, active.map(row => row.workKey),
            results.map(row => [row.workKey, row.packetStamp])]);
        if (signature === mediaSignature) return;
        releaseMedia();
        mediaSignature = signature;
        if (!active.length && !results.length) return;
        const polls = results.map(row => ({row, type: window.PixivBatch.queueTypes.get(row.workKey.workType), terminal: true}));
        for (const row of active) {
            const type = window.PixivBatch.queueTypes.get(row.workKey.workType);
            if (!type) continue;
            if (type.scheduledSse) {
                const workId = String(row.workKey.id);
                const listener = data => {
                    if (window.PixivBatch.queueTypes.get(row.workKey.workType) !== type || packet.id !== selected || data.scheduleRunIdentity !== packet.runIdentity
                            || data.workType !== row.workKey.workType || row.status !== 'downloading') return;
                    Object.assign(row, {totalImages: data.totalImages, downloadedCount: data.downloadedCount,
                        imageProgress: data.imageProgress, ugoiraProgress: data.ugoiraProgress,
                        bookmarkResult: data.bookmarkResult, collectionResult: data.collectionResult});
                    if (data.title || data.presentationAttributes) {
                        const presentation = window.PixivBatch.queueTypes.scheduledQueueItem(row.kind,
                            {workId, title: data.title, presentationAttributes: data.presentationAttributes},
                            {sourceType: packet.sourceType, previous: row});
                        Object.assign(row, {title: presentation.rawTitle || data.title || row.title,
                            rawTitle: presentation.rawTitle || data.title || row.rawTitle,
                            presentationAttributes: presentation.presentationAttributes, typeData: presentation.typeData,
                            xRestrict: presentation.xRestrict, isAi: presentation.isAi});
                    }
                    renderQueue(row);
                };
                ensureSharedSSE();
                addSSEListener(workId, listener);
                mediaListeners.set(listener, workId);
            }
            if (typeof type.packetWorkProgress === 'function') polls.push({row, type});
        }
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
                    const patch = await type.packetWorkProgress(row.workKey.id, packet.runIdentity, signal);
                    if (generation !== mediaGeneration || !patch || row.status !== 'downloading'
                            || window.PixivBatch.queueTypes.get(row.workKey.workType) !== type) continue;
                    Object.assign(row, {novelStage: patch.novelStage, novelEmbedded: patch.novelEmbedded, novelCover: patch.novelCover});
                    renderQueue(row);
                } catch (error) {
                    if (generation === mediaGeneration) report(error);
                }
            }
            if (generation === mediaGeneration && polls.some(entry => !entry.done)) mediaTimer = setTimeout(poll, 1200);
        };
        poll();
    }
    function releaseMedia() {
        mediaSignature = '';
        mediaGeneration++;
        clearTimeout(mediaTimer);
        mediaController?.abort();
        mediaListeners.forEach((id, listener) => removeSSEListener(id, listener));
        mediaListeners.clear();
        if (state.sharedSse && !Object.keys(state.sseListeners).length && !Object.keys(state.sseRefs).length) closeAllSSE();
    }
    async function list() {
        const revision = ++queueRevision;
        const queue = await request('?offset=' + packetOffset + '&limit=' + packetLimit + '&finishedLast=true');
        if (revision !== queueRevision) return;
        packetTotal = queue.total;
        if (packetOffset > 0 && packetOffset >= packetTotal) {
            packetOffset = Math.floor(Math.max(0, packetTotal - 1) / packetLimit) * packetLimit;
            return list();
        }
        const candidates = window.PixivBatch.candidates;
        if (candidates) candidates.update(queue);
        packets = queue.packets;
        loaded = true;
        state.isPaused = queue.paused;
        state.isRunning = candidates ? !!queue.downloading : !queue.paused;
        applySettings(queue.settings);
        if (!selectedPacket()) {
            selected = packets[0]?.id;
            itemOffset = 0;
            changed(false, true);
        }
        renderPanel();
        updateStats();
        updateButtonsState();
    }
    async function works() {
        const revision = ++itemRevision;
        const id = selected;
        let page = {items: [], total: 0};
        if (id) {
            try { page = await request('/' + id + '/items?offset=' + itemOffset + '&limit=' + itemLimit + '&finishedLast=true'); }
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
            return works();
        }
        const packet = selectedPacket();
        const identity = key => JSON.stringify([key.workType, key.id]);
        const previous = new Map(state.queue.map(row => [identity(row.workKey), row]));
        const previousFront = offPageActive;
        if (previousFront) previous.set(identity(previousFront.workKey), previousFront);
        const dirty = [];
        function readRow(item) {
            const old = previous.get(identity(item.key));
            const stamp = JSON.stringify(item);
            if (old && old.packetId === id && old.runIdentity === packet?.runIdentity) {
                if (old.packetStamp !== stamp || old.rawStatus !== item.status) {
                    Object.assign(old, project(item, packet, old), {packetStamp: stamp});
                    dirty.push(old);
                }
                return old;
            }
            return {...project(item, packet), packetStamp: stamp};
        }
        const next = pageItems(page, true).map(readRow);
        offPageActive = page.offPageActiveWork ? readRow(page.offPageActiveWork) : null;
        const reordered = next.length !== state.queue.length || next.some((row, i) => row !== state.queue[i]);
        state.queue = next;
        syncMedia();
        if (reordered) {
            if (dirty.length && next.length === previous.size && next.every(row => previous.get(identity(row.workKey)) === row)
                    && typeof queueOrderChanged === 'boolean') {
                queueOrderChanged = true;
                dirty.forEach(row => renderQueue(row, true));
            } else renderQueue();
            syncAllResultsQueueState();
        } else dirty.forEach(row => renderQueue(row, true));
        if (reordered || dirty.length || previousFront !== offPageActive) {
            updateStats();
            refreshCurrentCard();
        }
        renderPanel();
    }
    function pageItems(page, finishedLast = false) {
        if (page.candidateWorks?.length) return page.candidateWorks.map(key => ({key, status: 'pending', presentation: {}}));
        if (!page.undiscoveredWorks?.length) return page.items;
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
                const page = await request('/' + packet.id + '/items?offset=' + offset + '&limit=200');
                if (selected !== packet.id) return null;
                rows.push(...pageItems(page).map(item => project(item, packet)));
                if (offset + 200 >= page.total) return rows;
            }
        } catch (error) { report(error); return null; }
    }
    function delta(event) {
        const {packetId, work, status: raw} = JSON.parse(event.data);
        window.PixivBatch.candidates?.invalidate(work);
        if (work && raw === 'downloaded' && typeof notifyFirstDownloadCompleted === 'function') notifyFirstDownloadCompleted();
        if (!work) { changed(true, packetId === selected); return; }
        if (packetId !== selected) { changed(true, false); return; }
        const matches = item => item.workKey.workType === work.workType && item.workKey.id === work.id;
        const row = offPageActive && matches(offPageActive) ? offPageActive : state.queue.find(matches);
        if (!row || raw === 'removed') { itemRevision++; changed(true, true); return; }
        const wasFinished = finished(row.rawStatus);
        const statusChanged = raw !== row.rawStatus;
        if (statusChanged) row.failureCode = null;
        row.status = status(raw);
        row.rawStatus = raw;
        row.statusMessageKey = messageKey(raw, row.failureCode);
        const reload = row === offPageActive || wasFinished || (statusChanged && !!reading)
            || !['running', 'active', 'pending'].includes(raw);
        if (reload) itemRevision++;
        changed(true, reload);
        syncMedia();
        renderQueue(row, true);
        updateStats();
        refreshCurrentCard(row);
    }
    function applySettings(settings) {
        serverSettings = settings;
        if (typeof scheduleSettingsDraft !== 'undefined' && scheduleSettingsDraft || typeof scheduleState !== 'undefined' && scheduleState.editing) return;
        const unit = state.settings.intervalUnit === 'ms' ? 'ms' : 's';
        state.settings.concurrent = settings.concurrency;
        state.settings.interval = settings.intervalMs / (unit === 's' ? 1000 : 1);
        for (const [id, value] of [['s-concurrent', settings.concurrency], ['s-interval', state.settings.interval]]) {
            const input = document.getElementById(id);
            if (input && input !== document.activeElement) input.value = value;
        }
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
    async function command(action, row) {
        const id = row?.packetId || selected;
        if (row && (selected !== id || !state.queue.includes(row))) return false;
        if (!id && !action.startsWith('queue/')) return false;
        try {
            if (action === 'resolve' && row) {
                const run = selectedPacket()?.run, signal = lifetime?.signal;
                if (!signal || row.packetId !== selected || !state.queue.includes(row)) return false;
                const choice = await chooseQueuePathAction(row.workKey.id, signal);
                if (!choice || signal.aborted || lifetime?.signal !== signal || selected !== id
                        || selectedPacket()?.run !== run || !state.queue.includes(row)) return false;
                await request('/' + id + '/resolve', 'POST', {expectedRun: run, workType: row.workKey.workType,
                    workId: row.workKey.id, reasonCode: 'DOWNLOAD_PATH_ACTION_REQUIRED',
                    userAction: choice.value, rememberForRun: !!choice.remember});
            } else if (row) await request('/' + id + '/items/' + action, 'POST', row.workKey);
            else if (action === 'queue/submit') {
                const {candidates} = await request('?offset=0&limit=1');
                await request('/queue/submit', 'POST', {candidates: candidates.map(p => ({id:p.id, revision:p.candidateRevision}))});
            } else if (action === 'queue/clear-submitted') {
                const {cleared} = await request('/' + action, 'POST');
                setDockStatus({key: cleared ? 'packet.cleared-all' : 'packet.none-to-clear', args: {count: cleared}},
                    cleared ? 'success' : 'info');
            } else if (action === 'queue/clear-candidates') {
                await clearCandidates();
            } else if (action.startsWith('queue/')) await request('/' + action, 'POST');
            else if (action === 'delete') await request('/' + id, 'DELETE');
            else if (action === 'credentials') await request('/' + id + '/credentials', 'PUT',
                {expectedRun: selectedPacket().run}, pixivHeader());
            else await request('/' + id + '/' + action, 'POST');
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
        itemRevision++;
        itemOffset = 0;
        releaseMedia();
        changed(false, true);
        renderPanel();
        return true;
    }
    function page(scope, amount) {
        if (scope === 'packet') {
            queueRevision++;
            packetOffset = Math.max(0, packetOffset + amount * packetLimit);
        } else {
            itemRevision++;
            itemOffset = Math.max(0, itemOffset + amount * itemLimit);
        }
        changed(scope === 'packet', true);
    }
    function renderPanel() {
        view?.({loaded, packets, selected: selectedPacket(), paused: state.isPaused, settings: serverSettings,
            packetPage: {offset: packetOffset, limit: packetLimit, total: packetTotal},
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
        clearTimeout(timer);
        timer = reading = null;
        refreshQueue = refreshItems = refreshFailed = false;
        queueRevision++; itemRevision++;
    }
    async function clearCandidates() {
        const result = await request('/queue/clear-candidates', 'POST', undefined, {Prefer: 'return=representation'});
        const key = result == null ? 'candidate.clear-processed' : result.cleared ? 'candidate.cleared' : 'candidate.none-to-clear';
        setDockStatus({key, args: {count: result?.cleared}}, result?.cleared ? 'success' : 'info');
    }
    async function submit(snapshot, name, count, credentials, replace = false) {
        const owner = session();
        if (window.PixivBatch.candidates) {
            const {autoStartOnEnqueue, autoStartWhileDownloading} = state.settings;
            const query = new URLSearchParams({whenIdle: autoStartOnEnqueue === true, whileDownloading: autoStartWhileDownloading === true});
            if (replace) {
                const {candidateSnapshot} = await request('?offset=0&limit=1');
                if (!/^[0-9a-f]{64}$/.test(candidateSnapshot)) throw new Error(bt('packet.missing-receipt'));
                query.set('replaceCandidateSnapshot', candidateSnapshot);
            }
            query.set('submissionId', window.PixivBatch.candidates.submissionId());
            const receipt = await request('/queue/enqueue?' + query, 'POST', {name: Array.from(String(name)).slice(0, 100).join(''),
                sourceType: snapshot.sourceType, activationToken: snapshot.activationToken, definition: snapshot.params}, credentials);
            if (!receipt?.packet?.id || !Number.isInteger(receipt.added)) throw new Error(bt('packet.missing-receipt'));
            window.PixivBatch.candidates.invalidate();
            changed(true, true);
            return receipt;
        }
        const previous = replace ? await listPacketIds() : [];
        const receipt = await request('', 'POST', {name: Array.from(String(name)).slice(0, 100).join(''), sourceType: snapshot.sourceType,
            activationToken: snapshot.activationToken, definition: snapshot.params}, credentials);
        if (!receipt || typeof receipt.id !== 'string' || !receipt.id.trim()) throw new Error(bt('packet.missing-receipt'));
        changed(true, false);
        if (previous.length) await removePackets(previous, owner);
        if (state.settings.autoStartOnEnqueue === true && state.isPaused) await command('queue/start');
        return {packet: receipt, added: count};
    }
    async function enqueue(items, {replace = false, onError, onAccepted} = {}) {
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
            const receipt = await submit({sourceType, activationToken, params}, items[0].title || sourceType, items.length, credentials, replace);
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
            await submit(snapshot, snapshot.quickLabel || snapshot.sourceType, 1, credentials);
            return true;
        } catch (error) { report(error); return false; }
    }
    window.addEventListener('pagehide', close);
    window.addEventListener('pageshow', event => { if (event.persisted) open(); });
    async function listPacketIds() {
        const ids = [];
        for (let offset = 0; ; offset += 200) {
            const page = await request('?offset=' + offset + '&limit=200');
            ids.push(...page.packets.map(p => p.id));
            if (offset + 200 >= page.total) return ids;
        }
    }
    async function removePackets(ids, owner) {
        for (const id of ids) {
            current(owner);
            let p = await request('/' + id);
            if (['QUEUED', 'RUNNING', 'PAUSING'].includes(p.state)) p = await request('/' + id + '/cancel', 'POST');
            while (['RUNNING','CANCELLING','PAUSING'].includes(p.state)) {
                await new Promise(resolve => setTimeout(resolve, 250));
                current(owner);
                p = await request('/' + id);
            }
            await request('/' + id, 'DELETE');
        }
        changed(true, true);
    }
    async function clear() {
        try {
            const owner = session();
            await removePackets(await listPacketIds(), owner);
            return true;
        } catch (error) { report(error); return false; }
    }
    function settingsChanged(concurrency, intervalMs) {
        return serverSettings && (serverSettings.concurrency !== concurrency || serverSettings.intervalMs !== intervalMs);
    }
    return {open, close, request, allWorks, failureText, command, settings, settingsChanged, enqueue, whole, clear, renderPanel,
        selectedPacket, offPageCurrent, setView, select, page};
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
