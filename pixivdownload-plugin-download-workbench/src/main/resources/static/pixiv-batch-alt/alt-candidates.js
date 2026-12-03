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
        pending.add(entry);
        if (!reading && !timer) timer = setTimeout(flush, 0);
    }
    function has(id, kind) {
        const work = keyOf(id, kind), key = JSON.stringify(work);
        let entry = visible.get(key);
        if (!entry) {
            entry = {key, work, member: false, revision: 0};
            visible.set(key, entry);
            schedule(entry);
        }
        return entry.member;
    }
    function prune() {
        const rendered = new Set();
        for (const row of document.querySelectorAll('.ab-work[data-work-id], .ab-import-row[data-work-id]'))
            rendered.add(JSON.stringify(keyOf(row.dataset.workId, row.dataset.kind)));
        for (const [key, entry] of visible) {
            if (rendered.has(key)) continue;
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
                const found = await window.PixivBatch.packets.request('/queue/membership', 'POST',
                    {keys: batch.map(([entry]) => entry.work)});
                const members = new Set(found.matches.map(m => JSON.stringify({workType:m.key.workType, id:m.key.id})));
                let changed = false;
                for (const [entry, revision] of batch) {
                    if (visible.get(entry.key) !== entry || entry.revision !== revision) continue;
                    const member = members.has(entry.key);
                    if (member !== entry.member) { entry.member = member; changed = true; }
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
        const next = JSON.stringify([queue.total, (queue.candidates || []).map(p => [p.id,p.total]),
            queue.packets.map(p => [p.id,p.state,p.run])]);
        if (next !== snapshot) { snapshot = next; invalidate(); }
    }
    return {has, submissionId, update, invalidate, close, get count() { return count; }};
})();
