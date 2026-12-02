'use strict';

function formatSeconds(s) {
    s = Math.max(0, Math.round(s));
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const sec = s % 60;
    if (h > 0) return h + 'h ' + String(m).padStart(2, '0') + 'm ' + String(sec).padStart(2, '0') + 's';
    return String(m).padStart(2, '0') + ':' + String(sec).padStart(2, '0');
}

function formatBytes(bytes) {
    const n = Number(bytes);
    if (!Number.isFinite(n) || n < 0) return '';
    const units = ['B', 'KB', 'MB', 'GB'];
    let value = n;
    let idx = 0;
    while (value >= 1024 && idx < units.length - 1) {
        value /= 1024;
        idx++;
    }
    const digits = idx === 0 || value >= 10 ? 0 : 1;
    return `${value.toFixed(digits)} ${units[idx]}`;
}

function formatDurationMs(ms) {
    const n = Number(ms);
    if (!Number.isFinite(n) || n < 0) return '';
    const totalSeconds = Math.round(n / 1000);
    const minutes = Math.floor(totalSeconds / 60);
    const seconds = totalSeconds % 60;
    return minutes > 0 ? `${minutes}:${String(seconds).padStart(2, '0')}` : `${seconds}s`;
}

function queueStatusText(status) {
    return {
        idle: bt('queue.status.waiting', '等待中'),
        pending: bt('queue.status.waiting', '等待中'),
        downloading: bt('queue.status.downloading', '下载中'),
        completed: bt('queue.status.completed', '已完成'),
        failed: bt('queue.status.failed', '失败'),
        paused: bt('queue.status.paused', '已暂停'),
        skipped: bt('queue.status.skipped', '已跳过')
    }[status] || status;
}

function queueAcquisitionMode(source, fallback = 'single-import') {
    const normalizedSource = String(source || '').trim();
    if (normalizedSource === 'quick' || normalizedSource === QUICK_FETCH_MODE
        || normalizedSource.startsWith(QUICK_FETCH_MODE + '-')) return 'quick';
    if (normalizedSource === SINGLE_IMPORT_MODE
        || normalizedSource.startsWith(SINGLE_IMPORT_MODE + '-')) return 'single-import';
    if (normalizedSource === 'user' || normalizedSource.startsWith('user-')) return 'user';
    if (normalizedSource === 'search' || normalizedSource.startsWith('search-')) return 'search';
    if (normalizedSource === 'series' || normalizedSource.startsWith('series-')) return 'series';
    if (normalizedSource === 'schedule' || normalizedSource.startsWith('schedule-')) return 'schedule';
    return fallback;
}

function queueDownloadMode(source) {
    const mode = queueAcquisitionMode(source, null);
    return mode === 'schedule' ? null : mode;
}

function queueSourceText(source) {
    return {
        user: bt('queue.source.user', 'User'),
        search: bt('queue.source.search', 'Search'),
        series: bt('queue.source.series', 'Series'),
        quick: bt('queue.source.quick-fetch', '快捷'),
        'single-import': bt('queue.source.import', '导入'),
        schedule: bt('queue.source.schedule', '计划')
    }[queueAcquisitionMode(source)] || bt('queue.source.import', '导入');
}

// 渲染时派生队列项标题：模型里 title 只存原始字符串（可为空），此处补 i18n fallback。
function queueItemDisplayTitle(q) {
    if (q && q.title) return q.title;
    if (q && q.kind === 'novel') {
        const id = q.novelId || (q.id != null ? String(q.id).replace(/^n/, '') : '');
        return bt('queue.novel-fallback', '小说 {id}', {id});
    }
    return bt('queue.artwork-fallback', '作品 {id}', {id: q && q.id != null ? q.id : ''});
}

// 队首未完成项 = 队列镜像中第一个 status 属于 downloading/pending/paused 的项（completed/failed/skipped/idle
// 视为已结束）。含 pending/paused 是为了避免并发=1 时「上一项完成 → 下一项被认领」的间隙短暂闪「无」。暂停
//（停止接受新任务）期间仍展示正在收尾下载的作品（drain）：有 downloading 项时照常展示队首；仅当没有任何
// downloading 项时才回退 idle「无」。queue 参数传按结构键排列的原始行快照（Vue 路径，经 currentCardSummary）
// 或 state.queue（命令式路径），两路共用同一口径。
function currentFrontItem(queue, isPaused) {
    for (let i = 0; i < queue.length; i++) {
        const s = queue[i].status;
        if (s === 'downloading') return queue[i];
    }
    if (isPaused) return null;
    for (let i = 0; i < queue.length; i++) {
        const s = queue[i].status;
        if (s === 'pending' || s === 'paused') return queue[i];
    }
    return null;
}

// 剩余计数原始数据：{downloading, queued}。展示的队首不计入「还有」；文案渲染期经 bt 派生（模型不 bake 翻译）。
function currentRemainingCounts(queue, front) {
    let downloading = 0, queued = 0;
    for (let i = 0; i < queue.length; i++) {
        const s = queue[i].status;
        if (s === 'downloading') downloading++;
        else if (s === 'pending' || s === 'paused') queued++;
    }
    if (front) {
        if (front.status === 'downloading') downloading--;
        else queued--;
    }
    return {downloading, queued};
}

// 两版 Vue 当前卡共用：按结构键顺序在原始行快照中寻找队首并派生剩余计数文案，返回队首复合键，
// 组件再按键订阅该行快照的嵌套进度。keys / rows 传原始对象，遍历不建立逐行响应式依赖；调用方只在
// 结构、行状态或暂停标志变化时调用，纯数值进度不再逐帧遍历整个队列。
function currentCardSummary(keys, rows, isPaused) {
    const ordered = keys.map(key => rows.get(key));
    const front = currentFrontItem(ordered, isPaused);
    if (!front) return {key: null, remaining: ''};
    const counts = currentRemainingCounts(ordered, front);
    return {
        key: keys[ordered.indexOf(front)],
        remaining: currentRemainingLineText(counts.downloading, counts.queued)
    };
}

// 剩余计数行文案（命令式回退与 Vue 路径共用；两项都为 0 时返回空串）。
function currentRemainingLineText(downloading, queued) {
    if (downloading > 0 && queued > 0) {
        return bt('status.current-remaining.both', '还有 {downloading} 个正在下载、{queued} 个排队中…',
            {downloading: downloading, queued: queued});
    }
    if (downloading > 0) {
        return bt('status.current-remaining.downloading', '还有 {count} 个正在下载…', {count: downloading});
    }
    if (queued > 0) {
        return bt('status.current-remaining.queued', '还有 {count} 个排队中…', {count: queued});
    }
    return '';
}

function pct(q) {
    if (!q.totalImages) return 0;
    return Math.min(100, Math.round((q.downloadedCount || 0) / q.totalImages * 100));
}

function actionOutcomePart(action, labels) {
    if (!action) return '';
    const status = String(action.status || '').toLowerCase();
    const reason = action.message ? String(action.message) : '';
    let text = labels.unknown;
    if (status === 'success') text = labels.success;
    else if (status === 'failed') text = labels.failed;
    else if (status === 'skipped') text = labels.skipped;
    else if (status === 'exists') text = labels.exists;

    if (reason && status !== 'success' && status !== 'exists') {
        text = text + punct('colon') + reason;
    }
    const tone = status === 'success' || status === 'exists'
        ? 'success'
        : status === 'failed' || status === 'skipped'
            ? 'error'
            : 'warning';
    return {text, tone};
}

function postDownloadOutcomeParts(data) {
    const parts = [];
    if (data && data.bookmarkResult) {
        parts.push(actionOutcomePart(data.bookmarkResult, {
            success: bt('queue.outcome.pixiv-bookmark.success', 'Pixiv 收藏成功'),
            failed: bt('queue.outcome.pixiv-bookmark.failed', 'Pixiv 收藏失败'),
            skipped: bt('queue.outcome.pixiv-bookmark.skipped', 'Pixiv 收藏跳过'),
            exists: bt('queue.outcome.pixiv-bookmark.exists', 'Pixiv 已收藏'),
            unknown: bt('queue.outcome.pixiv-bookmark.unknown', 'Pixiv 收藏状态未知')
        }));
    }
    if (data && data.collectionResult) {
        parts.push(actionOutcomePart(data.collectionResult, {
            success: bt('queue.outcome.collection.success', '加入收藏夹成功'),
            failed: bt('queue.outcome.collection.failed', '加入收藏夹失败'),
            skipped: bt('queue.outcome.collection.skipped', '收藏夹加入跳过'),
            exists: bt('queue.outcome.collection.exists', '已在收藏夹中'),
            unknown: bt('queue.outcome.collection.unknown', '收藏夹状态未知')
        }));
    }
    return parts.filter(Boolean);
}

function appendPostDownloadOutcome(base, data) {
    const parts = postDownloadOutcomeParts(data);
    if (!parts.length) return base;
    const sep = punct('semicolon');
    return base + sep + parts.map(p => p.text).join(sep);
}
