'use strict';
    function queueItemCanonicalUrl(item) {
        const kind = String(item && item.kind || 'illust');
        const fallback = kind === 'illust'
            ? `https://www.pixiv.net/artworks/${item && item.id != null ? item.id : ''}`
            : '';
        const stored = queueItemStoredCanonicalUrl(item);
        if (stored) return stored;
        const queueTypes = window.PixivBatch && window.PixivBatch.queueTypes;
        const behavior = queueTypes && typeof queueTypes.get === 'function'
            ? queueTypes.get(kind) : null;
        if (!behavior || typeof behavior.canonicalUrl !== 'function') return fallback;
        try {
            const typeData = cloneQueueTypeData(item && (item.typeData || item.pluginData));
            const snapshot = Object.freeze(Object.assign({}, item || {}, {typeData}));
            const value = behavior.canonicalUrl(snapshot);
            if (value && typeof value.then === 'function') {
                throw new Error('canonicalUrl must return a synchronous value');
            }
            const normalized = normalizeQueueCanonicalUrl(value);
            return normalized || fallback;
        } catch (e) {
            console.warn('[queue] Unable to resolve the canonical queue item URL:', item && item.kind, e);
            return fallback;
        }
    }

    function buildQueueExportLines(items) {
        return (items || []).map(q =>
            `${queueItemCanonicalUrl(q)} | ${queueItemDisplayTitle(q)}`);
    }

    async function handleExport() {
        const rows = await window.PixivBatch.packets.allWorks();
        if (!rows) return;
        if (!rows.length) {
            await uiAlertKey('alert.queue-empty', '队列为空');
            return;
        }
        const lines = buildQueueExportLines(rows);
        downloadTxt(lines.join('\n'), `pixiv_all_list_${Date.now()}.txt`);
        setStatus({key: 'status.exported-all', fallback: '已导出 {count} 个作品', args: {count: lines.length}}, 'success');
    }

    async function handleExportFailed() {
        const rows = await window.PixivBatch.packets.allWorks();
        if (!rows) return;
        const items = rows.filter(q => q.status !== 'completed');
        if (!items.length) {
            await uiAlertKey('alert.no-undownloaded', '没有未下载的作品');
            return;
        }
        const lines = buildQueueExportLines(items);
        downloadTxt(lines.join('\n'), `pixiv_undownloaded_list_${Date.now()}.txt`);
        setStatus(
            {key: 'status.exported-undownloaded', fallback: '已导出 {count} 个未下载作品', args: {count: lines.length}},
            'success'
        );
    }

    // 队列 Vue reactive 岛门面句柄（batch-queue-vue.js 注册）。缺失 / 未激活时各门面回退命令式渲染。
