'use strict';

function queueHas(id, kind) {
    if (window.PixivBatch?.candidates) return window.PixivBatch.candidates.has(id, kind);
    const key = String(id);
    return state.queue.some(q => String(q.id) === key);
}

function queueItemCanonicalUrl(item) {
    if (!item) return '';
    if (item.canonicalUrl) return item.canonicalUrl;
    const runtime = window.PixivBatch && window.PixivBatch.queueTypes;
    const behavior = runtime && runtime.get(item.kind || 'illust');
    if (behavior && typeof behavior.canonicalUrl === 'function') {
        try {
            const url = behavior.canonicalUrl(item);
            if (url) return url;
        } catch (e) {
            console.warn('[batch-alt] Queue link creation failed:', item.kind, e);
        }
    }
    if (item.kind === 'novel') {
        const id = item.novelId || String(item.id).replace(/^n/, '');
        return `https://www.pixiv.net/novel/show.php?id=${encodeURIComponent(id)}`;
    }
    return item.kind === 'illust' ? `https://www.pixiv.net/artworks/${item.id != null ? item.id : ''}` : '';
}

function dedupeQueueItems(items) {
    const seen = new Set();
    const uniqueItems = [];
    for (const item of items || []) {
        if (!item || item.id === undefined || item.id === null) continue;
        const id = String(item.id);
        if (seen.has(id)) continue;
        seen.add(id);
        uniqueItems.push({...item, id});
    }
    return uniqueItems;
}


const QUEUE_ITEM_PATCH_FIELDS = new Set([
    'status', 'rawStatus', 'failureCode', 'statusMessageKey',
    'downloadedCount', 'totalImages', 'startTime', 'endTime', 'cancelWorkKey'
]);
const QUEUE_ITEM_PROCESS_STATUSES = new Set(['downloading', 'completed', 'failed', 'skipped']);


function queueItemMessage(q) {
    if (!q) return '';
    const packetMessage = q.packetId && window.PixivBatch.packets.workMessage(q);
    const base = packetMessage || (q.statusMessageKey
        ? bt(q.statusMessageKey, q.lastMessage || queueStatusText(q.status), {count: q.downloadedCount})
        : q.lastMessage || queueStatusText(q.status));
    return q.status === 'completed' ? appendPostDownloadOutcome(base, q) : base;
}


function buildQueueExportLines(items) {
    const unfinished = [], finished = [];
    for (const q of items || []) {
        const group = q.status === 'completed' || q.status === 'skipped' ? finished : unfinished;
        group.push(`${queueItemCanonicalUrl(q)} | ${queueItemDisplayTitle(q)}`);
    }
    return unfinished.concat(finished);
}

async function handleExport() {
    const rows = await window.PixivBatch.packets.allWorks();
    if (!rows) return;
    if (!rows.length) {
        await abAlert('alert.queue-empty', '队列为空');
        return;
    }
    const lines = buildQueueExportLines(rows);
    downloadTxt(lines.join('\n'), `pixiv_all_list_${Date.now()}.txt`);
    setDockStatus({key: 'status.exported-all', fallback: '已导出 {count} 个作品', args: {count: lines.length}}, 'success');
}

async function handleExportFailed() {
    const rows = await window.PixivBatch.packets.allWorks();
    if (!rows) return;
    const items = rows.filter(q => q.status !== 'completed');
    if (!items.length) {
        await abAlert('alert.no-undownloaded', '没有未下载的作品');
        return;
    }
    const lines = buildQueueExportLines(items);
    downloadTxt(lines.join('\n'), `pixiv_undownloaded_list_${Date.now()}.txt`);
    setDockStatus({key: 'status.exported-undownloaded', fallback: '已导出 {count} 个未下载作品', args: {count: lines.length}}, 'success');
}
