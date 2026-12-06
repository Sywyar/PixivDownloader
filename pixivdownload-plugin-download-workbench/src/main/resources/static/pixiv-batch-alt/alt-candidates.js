'use strict';

window.PixivBatch.candidates = (() => {
    const visible = new Map();
    const pending = new Set();
    let timer, reading = false, count = 0, snapshot = '';

    function keyOf(id, kind) {
        const value = String(id);
        const workType = kind || (value.startsWith('n') && /^n\d+$/.test(value) ? 'novel' : value.includes(':') ? value.split(':')[0] : 'illust');
        return {workType, id: workType === 'novel' ? value.replace(/^n/, '') :
            value.startsWith(workType + ':') ? value.slice(workType.length + 1) : value};
    }
    function schedule(entry) {
        if (entry.intent != null) return;
        pending.add(entry);
        if (!reading && !timer) timer = setTimeout(flush, 0);
    }
    function entryFor(id, kind) {
        const work = keyOf(id, kind), key = JSON.stringify(work);
        let entry = visible.get(key);
        if (!entry) {
            entry = {key, work, packetId: null, revision: 0};
            visible.set(key, entry);
            schedule(entry);
        } else if (entry.readFailed) schedule(entry);
        return entry;
    }
    function has(id, kind) {
        const entry = entryFor(id, kind);
        return entry.intent ?? !!entry.packetId;
    }
    function prune() {
        const rendered = new Set();
        for (const row of document.querySelectorAll('.ab-work[data-work-id], .ab-import-row[data-work-id]'))
            rendered.add(JSON.stringify(keyOf(row.dataset.workId, row.dataset.kind)));
        for (const [key, entry] of visible) {
            if (rendered.has(key) || entry.intent != null) continue;
            visible.delete(key);
            pending.delete(entry);
        }
    }
    async function flush() {
        timer = null;
        reading = true;
        try {
            prune();
            while (pending.size) {
                const batch = [];
                for (const entry of pending) {
                    pending.delete(entry);
                    batch.push([entry, entry.revision]);
                    if (batch.length === 200) break;
                }
                let found;
                try {
                    found = await window.PixivBatch.packets.request('/queue/membership', 'POST',
                        {keys: batch.map(([entry]) => entry.work)});
                } catch (error) {
                    for (const [entry] of batch) entry.readFailed = true;
                    throw error;
                }
                const members = new Map(found.matches.map(m => [JSON.stringify({workType:m.key.workType, id:m.key.id}), m]));
                let changed = false;
                for (const [entry, revision] of batch) {
                    if (visible.get(entry.key) !== entry || entry.revision !== revision) continue;
                    entry.readFailed = false;
                    const packetId = members.get(entry.key)?.packet;
                    if (!!packetId !== !!entry.packetId) changed = true;
                    entry.packetId = packetId;
                }
                if (changed) syncAllResultsQueueState();
            }
        } catch (error) {
            if (error.name !== 'AbortError') setDockStatus(error.message, 'error');
        } finally {
            reading = false;
            if (pending.size && !timer) timer = setTimeout(flush, 0);
        }
    }
    function close() {
        clearTimeout(timer);
        timer = null;
        pending.clear();
        visible.clear();
        snapshot = '';
    }
    function invalidate(work) {
        if (work) {
            const entry = visible.get(JSON.stringify({workType: work.workType, id: work.id}));
            if (entry) { entry.revision++; schedule(entry); }
            return;
        }
        prune();
        for (const entry of visible.values()) { entry.revision++; schedule(entry); }
        syncAllResultsQueueState();
    }
    async function toggle(id, kind, enqueue) {
        const entry = entryFor(id, kind), work = entry.work;
        if (entry.intent != null) return;
        const previousPacket = entry.packetId;
        entry.intent = !previousPacket;
        entry.revision++;
        pending.delete(entry);
        try {
            syncAllResultsQueueState();
            const {matches} = await window.PixivBatch.packets.request('/queue/membership', 'POST', {keys: [work]});
            if (visible.get(entry.key) !== entry) return;
            const match = matches.find(m => m.key.workType === work.workType && m.key.id === work.id);
            entry.packetId = match?.packet;
            if (!previousPacket && !match) {
                const added = await enqueue(packet => { entry.packetId = packet.id; });
                if (added && visible.get(entry.key) === entry) return 'added';
                return;
            }
            if (!match || previousPacket !== match.packet) return;
            await window.PixivBatch.packets.request('/' + match.packet + '/items/' + (match.candidate ? 'delete' : 'cancel'), 'POST', work);
            entry.packetId = null;
            if (visible.get(entry.key) === entry) return 'removed';
        } catch (error) {
            if (error.name !== 'AbortError') setDockStatus(error.message, 'error');
        } finally {
            delete entry.intent;
            if (visible.get(entry.key) === entry) {
                invalidate(work);
                syncAllResultsQueueState();
            }
        }
    }
    function submissionId() {
        if (crypto.randomUUID) return crypto.randomUUID();
        const bytes = crypto.getRandomValues(new Uint8Array(16));
        bytes[6] = bytes[6] & 15 | 64;
        bytes[8] = bytes[8] & 63 | 128;
        const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('');
        return [hex.slice(0,8), hex.slice(8,12), hex.slice(12,16), hex.slice(16,20), hex.slice(20)].join('-');
    }
    function update(queue) {
        count = (queue.candidates || []).length;
        const next = JSON.stringify([queue.total, (queue.candidates || []).map(p => [p.id,p.candidateRevision]),
            queue.packets.map(p => [p.id,p.state,p.run])]);
        if (next !== snapshot) { snapshot = next; invalidate(); }
    }
    return {has, isToggling: (id, kind) => entryFor(id, kind).intent != null, toggle, submissionId, update, invalidate, close,
        get count() { return count; }};
})();
