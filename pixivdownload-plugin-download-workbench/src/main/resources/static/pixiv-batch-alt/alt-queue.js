'use strict';

/* ============================================================
   下载坞渲染
   ============================================================ */
function setDockStatus(message, tone) {
    dockState.statusMessage = message;
    dockState.statusTone = tone || 'info';
    renderDockStatus();
}

function renderDockStatus() {
    const node = document.getElementById('abDockStatus');
    if (!node) return;
    const message = dockState.statusMessage;
    node.textContent = message && typeof message === 'object'
        ? bt(message.key, message.fallback, message.args)
        : message || '';
    node.hidden = !node.textContent;
    node.dataset.tone = dockState.statusTone;
}

// 所选下载包的七项计数，每个作品状态只属于一项；顺序与颜色对应详情进度条的分段。
// 每项同时是作品列表的筛选按钮（类别名与后端计数字段一致），再点一次取消筛选。
// [数值节点 id, state.stats 字段, 筛选类别, 图标, 文案键, 回退文案]
const DOCK_STAT_CARDS = [
    ['abStatSuccess', 'success', 'completed', 'check', 'stats.success', '成功'],
    ['abStatSkipped', 'skipped', 'skipped', 'chevron-right', 'stats.skipped', '跳过'],
    ['abStatFailed', 'failed', 'failed', 'x', 'stats.failed', '失败'],
    ['abStatCancelled', 'cancelled', 'cancelled', 'stop', 'stats.cancelled', '取消'],
    ['abStatPaused', 'paused', 'paused', 'pause', 'stats.paused', '暂停'],
    ['abStatActive', 'active', 'active', 'download', 'stats.active', '进行中'],
    ['abStatPending', 'pending', 'pending', 'clock', 'queue.status.waiting', '等待中']
];
const DOCK_STAT_KEYS = DOCK_STAT_CARDS.map(card => card[1]);

function statCard(id, key, category, icon, labelKey, labelFallback) {
    // 统计项是紧凑的筛选开关，不套用 Framework7 按钮外观。
    const card = document.createElement('button');
    card.className = 'ab-stat stat-card ab-stat--' + key;
    card.type = 'button';
    card.dataset.category = category;
    card.setAttribute('aria-pressed', 'false');
    card.appendChild(abIconEl(icon, 'ab-stat-icon'));
    const value = el('strong', 'ab-stat-value', '0');
    value.id = id;
    card.appendChild(value);
    card.appendChild(el('span', 'ab-stat-label', () => bt(labelKey, labelFallback)));
    card.addEventListener('click', () => window.PixivBatch.packets.filter(category));
    return card;
}

function dockStatFilter() {
    return typeof packetModel !== 'undefined' && packetModel ? packetModel.filter || null : null;
}

/* ============================================================
   下载坞 Vue 岛门面（alt-queue-vue.js）：激活时进度扇出改经 reactive store，
   未激活 / 挂载失败时以下各渲染函数继续走既有命令式路径（首屏占位 + 回退）。
   ============================================================ */
function altQueueVue() {
    return window.PixivBatchAlt && window.PixivBatchAlt.queueVue;
}

function altQueueVueActive(kind) {
    const vue = altQueueVue();
    return !!(vue && typeof vue.isActive === 'function' && vue.isActive(kind));
}

function ensureDockVue() {
    const vue = altQueueVue();
    if (!vue || typeof vue.ensure !== 'function') return;
    vue.ensure();
}

function updateStats() {
    DOCK_STAT_KEYS.forEach(key => { state.stats[key] = 0; });
    const packet = window.PixivBatch?.packets?.selectedPacket?.();
    if (packet) {
        Object.assign(state.stats, {success: packet.completed, skipped: packet.skipped, failed: packet.failed,
            cancelled: packet.cancelled || 0, paused: packet.paused || 0, active: packet.active, pending: packet.pending});
    } else for (const item of state.queue) {
        const key = {completed: 'success', failed: 'failed', downloading: 'active', skipped: 'skipped',
            cancelled: 'cancelled', paused: 'paused', idle: 'pending', pending: 'pending'}[item.status];
        if (key) state.stats[key]++;
    }
    const filter = dockStatFilter();
    if (altQueueVueActive('stats')) {
        altQueueVue().syncStats(Object.assign(Object.fromEntries(DOCK_STAT_KEYS.map(key => [key, state.stats[key]])), {filter}));
    } else {
        DOCK_STAT_CARDS.forEach(([id, key, category]) => {
            const node = document.getElementById(id);
            if (!node) return;
            animateCount(node, state.stats[key]);
            if (node.parentElement) syncStatChip(node.parentElement, category, state.stats[key], filter);
        });
    }
    updateButtonsState();
    if (typeof syncPacketLine === 'function') syncPacketLine();
}

// 计数为零且未选中的类别没有可显示的作品，禁用以免点击后得到空列表；已选中的类别保持可取消。
function syncStatChip(chip, category, count, filter) {
    const pressed = filter === category;
    if (chip.getAttribute('aria-pressed') !== String(pressed)) chip.setAttribute('aria-pressed', String(pressed));
    chip.disabled = !pressed && !(count > 0);
}

function renderDownloadSpeed(bytesPerSec) {
    const {value, unit} = formatSpeed(bytesPerSec);
    dockState.speed = {value, unit};
    if (altQueueVueActive('stats')) {
        altQueueVue().syncSpeed(value, unit);
        return;
    }
    const valEl = document.getElementById('abStatSpeed');
    const unitEl = document.getElementById('abStatSpeedUnit');
    if (valEl) valEl.textContent = value;
    if (unitEl) unitEl.textContent = unit;
}

// 队列条与下载包详情的按钮都只显示当前能产生效果的操作。
function updateButtonsState() {
    syncQueueBar();
    syncPacketActions();
}

function renderDock() {
    const body = document.getElementById('abDockBody');
    if (!body) return;
    body.innerHTML = '';

    const stats = el('div', 'ab-dock-stats');
    bindAltText(stats, () => bt('stats.group', '按状态筛选'), 'aria-label');
    stats.setAttribute('role', 'group');
    DOCK_STAT_CARDS.forEach(card => stats.appendChild(statCard(...card)));
    const speedCard = el('div', 'ab-stat stat-card ab-stat--speed');
    speedCard.appendChild(abIconEl('gauge', 'ab-stat-icon'));
    const speedValue = el('strong', 'ab-stat-value', '0');
    speedValue.id = 'abStatSpeed';
    speedCard.appendChild(speedValue);
    const speedUnit = el('span', 'ab-stat-label', 'B/s');
    speedUnit.id = 'abStatSpeedUnit';
    speedCard.appendChild(speedUnit);
    stats.appendChild(speedCard);

    const archiveBox = el('div', 'ab-archive card');
    archiveBox.id = 'abArchiveBox';
    archiveBox.hidden = true;
    const list = el('div', 'ab-queue-list');
    list.id = 'abQueueList';
    body.append(buildQueueBar(), archiveBox, buildPacketWorkspace(stats, list));
    renderArchiveCard();

    renderDockStatus();
    renderQueue();
    updateStats();
    updateButtonsState();
    // 首屏已由上方命令式渲染即时出图；随后尝试把统计与作品列表升级为 Vue 主渲染
    //（异步懒加载运行时，失败即保持命令式，不影响本函数返回）。
    ensureDockVue();
    window.PixivBatch.packets.renderPanel();
}

// 当前作品由所选下载包的固定状态行展示；门面保留给既有调用点（下载引擎、语言刷新）。
function renderCurrent(item) {
    state.currentItemId = item ? String(item.id) : null;
    if (typeof syncPacketLine === 'function') syncPacketLine();
}

function queueItemTags(q) {
    const runtime = window.PixivBatch && window.PixivBatch.queueTypes;
    const xr = q.xRestrict == null ? null : Number(q.xRestrict);
    let xrTag;
    if (xr === 2) xrTag = {key: 'xr', cls: 'ab-queue-tag--r18g', text: 'R-18G'};
    else if (xr === 1) xrTag = {key: 'xr', cls: 'ab-queue-tag--r18', text: 'R-18'};
    else if (xr === null || !Number.isFinite(xr)) {
        xrTag = {key: 'xr', cls: 'ab-queue-tag--unknown', text: bt('queue.unknown', '未知')};
    } else xrTag = {key: 'xr', cls: 'ab-queue-tag--sfw', text: 'SFW'};
    // 来源与获取方式由所属下载包统一说明，行内只保留作品自身的分级与插件标签。
    const tags = [xrTag];
    const contributed = runtime && typeof runtime.queueTags === 'function' ? runtime.queueTags(q) : [];
    contributed.forEach(tag => {
        if (!tag || !tag.label) return;
        tags.push({key: 'plugin-' + (tag.id || tag.label), cls: 'ab-queue-tag--plugin', text: tag.label});
    });
    return tags;
}

function packetActive(packet) {
    return !!packet && ['RUNNING', 'PAUSING', 'CANCELLING'].includes(packet.state);
}

// 作品行状态图标；路径待处理与用户暂停共用前端 paused，按原始状态区分。
function queueRowState(q) {
    const raw = q.rawStatus || q.status;
    if (q.rawStatus === 'paused' && q.failureCode === 'DOWNLOAD_PATH_ACTION_REQUIRED') return {icon: 'alert', tone: 'warn'};
    const [icon, tone] = {
        completed: ['check', 'ok'], downloaded: ['check', 'ok'], failed: ['x', 'danger'],
        downloading: ['download', 'run'], running: ['download', 'run'],
        paused: ['pause', 'muted'], held: ['pause', 'muted'], pausing: ['pause', 'muted'],
        cancelled: ['stop', 'muted'], cancelling: ['stop', 'muted'], skipped: ['chevron-right', 'muted'],
        'skipped-downloaded': ['chevron-right', 'muted'], 'skipped-filter': ['chevron-right', 'muted']
    }[raw] || ['clock', 'faint'];
    return {icon, tone};
}

// 作品行只列出后端在当前状态会接受的操作，图标与下载包、队列的同名操作一致：
// 已开始的作品只能取消，暂停只对尚未开始的作品提供；恢复、重试、处理路径与移除要求所属下载包空闲；
// 已取消的下载包是终态，只能移除作品记录。
function queueRowActions(q) {
    if (!q.packetId) return [];
    const action = (name, icon, key, fallback) => ({action: name, icon, key, fallback});
    const pause = action('pause', 'pause', 'button.pause', '暂停');
    const cancel = action('cancel', 'stop', 'queue.cancel', '取消下载');
    const resume = action('resume', 'play', 'button.resume', '继续');
    const remove = action('delete', 'trash', 'queue.remove', '移除');
    const packet = window.PixivBatch.packets.selectedPacket();
    const idle = !!packet && packet.id === q.packetId && !packetActive(packet);
    if (packet?.state === 'CANDIDATE') return [remove];
    if (packet?.state === 'CANCELLED') return idle ? [remove] : [];
    const actions = {
        running: [cancel],
        pending: [pause, cancel],
        held: [resume, cancel],
        paused: q.failureCode === 'DOWNLOAD_PATH_ACTION_REQUIRED'
            ? [action('resolve', 'folder', 'packet.resolve', '确认保存路径'), cancel] : [resume, cancel],
        failed: [action('retry', 'refresh', 'queue.retry', '重试')],
        cancelled: [resume]
    }[q.rawStatus] || [];
    return actions.filter(entry => idle || !['resume', 'retry', 'resolve'].includes(entry.action))
        .concat(idle ? [remove] : []);
}

// 没有真实标题时标题行已显示作品 ID，元信息不再重复。
function queueItemIdText(q) {
    if (q.packetId && !q.rawTitle) return '';
    return q.kind === 'novel'
        ? 'ID: ' + (q.novelId || String(q.id).replace(/^n/, '')) + ' · ' + bt('schedule.kind.novel', '小说')
        : 'ID: ' + q.id;
}

function renderQueueTags(item) {
    const tags = el('div', 'ab-queue-tags');
    queueItemTags(item).forEach(tag => tags.appendChild(el('span', 'ab-queue-tag ' + tag.cls, tag.text)));
    return tags;
}

// 计划任务详情的当前卡内容节点（命令式回退与 Vue 主路径共用同一外观）：head + 队首进度信息（进度环 + 标题 +
// 详情 + 流式图片进度条 + 附加进度）；item 为 null 时仅 head + idle「无」。
function buildCurrentCardContent(item) {
    const model = currentCardModel(item);
    const card = el('div', '');
    const head = el('div', 'ab-current-head');
    head.appendChild(abIconEl('download'));
    head.appendChild(el('strong', '', bt('current.title', '当前下载')));
    card.appendChild(head);
    if (!item) {
        card.appendChild(el('p', 'ab-current-idle', bt('status.current-idle', '无')));
        return card;
    }
    const row = el('div', 'ab-current-row');
    const percent = model.percent;
    row.appendChild(progressRing(percent));
    const meta = el('div', 'ab-current-meta');
    meta.appendChild(el('div', 'ab-current-title', model.title));
    const detail = el('div', 'ab-current-detail');
    detail.textContent = model.detail;
    meta.appendChild(detail);
    meta.appendChild(renderQueueTags(item));
    row.appendChild(meta);
    card.appendChild(row);
    if (!progressSlotsFor(item).length && item.totalImages > 0) {
        card.appendChild(miniProgress(model.progressLabel, null,
            item.totalImages > 0 ? percent : null, 'is-image', false));
    }
    const extras = progressExtras(item);
    if (extras) card.appendChild(extras);
    return card;
}

// 仅在当前渲染中派生文案，Vue 与命令式路径共用显示口径。
function currentCardModel(item) {
    if (!item) return null;
    const percent = progressSlotsFor(item).length
        ? progressExtrasModel(item)[0].progress || 0 : item.totalImages > 0 ? pct(item) : 0;
    const progressLabel = item.totalImages > 0 ? bt('status.image-progress', '{downloaded} / {total} 张',
        {downloaded: item.downloadedCount || 0, total: item.totalImages}) : bt('queue.progress.inactive', null);
    return {title: queueItemDisplayTitle(item), percent, progressLabel,
        detail: item.kind !== 'novel' && item.totalImages > 0
            ? progressLabel + ' · ' + percent + '%' : queueItemMessage(item)};
}

// 计划详情使用的当前卡完整 HTML：内容节点 +
// 剩余计数行；无未完成项（含暂停且无收尾任务）时回退 idle「无」。
function computeCurrentCardHtml(queue, isPaused) {
    const front = currentFrontItem(queue, isPaused);
    const card = buildCurrentCardContent(front);
    if (front) {
        const counts = currentRemainingCounts(queue, front);
        const line = currentRemainingLineText(counts.downloading, counts.queued);
        if (line) card.appendChild(el('p', 'ab-current-remaining', line));
    }
    return card.innerHTML;
}

function progressRing(percent) {
    const wrap = el('span', 'ab-ring');
    const radius = 26;
    const circumference = 2 * Math.PI * radius;
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('viewBox', '0 0 64 64');
    const track = document.createElementNS('http://www.w3.org/2000/svg', 'circle');
    track.setAttribute('cx', '32');
    track.setAttribute('cy', '32');
    track.setAttribute('r', String(radius));
    track.setAttribute('class', 'ab-ring-track');
    const fill = document.createElementNS('http://www.w3.org/2000/svg', 'circle');
    fill.setAttribute('cx', '32');
    fill.setAttribute('cy', '32');
    fill.setAttribute('r', String(radius));
    fill.setAttribute('class', 'ab-ring-fill');
    fill.style.strokeDasharray = String(circumference);
    fill.style.strokeDashoffset = String(circumference * (1 - Math.min(100, Math.max(0, percent)) / 100));
    svg.appendChild(track);
    svg.appendChild(fill);
    wrap.appendChild(svg);
    wrap.appendChild(el('span', 'ab-ring-text', Math.round(percent) + '%'));
    return wrap;
}

function miniProgress(label, valueText, progress, cls, active = true) {
    const wrap = el('div', 'ab-mini-prog');
    const head = el('div', 'ab-mini-prog-label');
    head.appendChild(el('span', '', label));
    const pctValue = progress == null || !Number.isFinite(Number(progress))
        ? null : Math.max(0, Math.min(100, Math.round(progress)));
    head.appendChild(el('span', '', [valueText, pctValue == null ? '' : pctValue + '%'].filter(Boolean).join(' · ')));
    wrap.appendChild(head);
    const bar = el('div', 'ab-mini-prog-bar');
    bar.setAttribute('role', 'progressbar');
    bar.setAttribute('aria-label', [label, valueText].filter(Boolean).join(' · '));
    bar.setAttribute('aria-valuemin', '0');
    bar.setAttribute('aria-valuemax', '100');
    bar.setAttribute('aria-busy', String(pctValue == null && active));
    if (pctValue != null) bar.setAttribute('aria-valuenow', String(pctValue));
    const fill = el('div', 'ab-mini-prog-fill' + (cls ? ' ' + cls : ''));
    if (pctValue != null || !active) fill.style.transform = 'translateX(' + ((pctValue || 0) - 100) + '%)';
    if (pctValue == null && active) fill.classList.add('is-indeterminate');
    if (pctValue == null && !active) fill.classList.add('is-inactive');
    bar.appendChild(fill);
    wrap.appendChild(bar);
    return wrap;
}

// 图片 / 动图 / 小说附加进度（计划任务详情的当前卡使用；作品行只取总进度与当前步骤两条轨道）
function progressExtras(q) {
    const entries = progressExtrasModel(q);
    if (!entries.length) return null;
    const parts = el('div', 'ab-progress-extras');
    for (const entry of entries) {
        if (entry.kind === 'progress') {
            parts.appendChild(miniProgress(entry.label, entry.value, entry.progress, entry.cls, entry.active));
        } else {
            const line = el('p', 'ab-progress-note' + (entry.tone ? ' ab-progress-note--' + entry.tone : ''));
            if (entry.badge) line.appendChild(el('span', 'ab-mini-badge' + (entry.ai ? ' ab-mini-badge--ai' : ''), entry.badge));
            line.appendChild(document.createTextNode((entry.badge ? ' ' : '') + entry.text));
            parts.appendChild(line);
        }
    }
    return parts;
}

// 媒体识别前后保持两处进度位置，传输与处理共用子进度条。
const altProgressSlots = new WeakMap();
function progressSlotsFor(q) {
    if (q.progressSlots) return q.progressSlots;
    let seen = altProgressSlots.get(q);
    if (!seen || seen.kind !== q.kind) {
        seen = {kind: q.kind, slots: []};
        altProgressSlots.set(q, seen);
    }
    if (!seen.slots.length && (['novel', 'illust'].includes(q.kind)
            || q.uploadProgress || q.imageProgress || q.ugoiraProgress || [0, 1, 2].includes(q.illustType))) {
        seen.slots = [{key: 'overall', labelKey: 'queue.progress.overall'},
            {key: 'current', labelKey: 'queue.progress.current'}];
    }
    return seen.slots;
}

function queueProgressSnapshot(q) {
    // Vue 的行快照携带纯值显示位置，不把派生状态写入持久队列。
    return Object.assign({}, q, {overallProgress: progressExtrasModel(q)[0]?.progress,
        progressStarting: altProgressSlots.get(q)?.starting === true,
        progressSlots: progressSlotsFor(q).slice()});
}

function retainQueueProgressSlots(item, previous) {
    if (previous && previous.kind === item.kind) {
        progressSlotsFor(previous);
        altProgressSlots.set(item, {...altProgressSlots.get(previous), slots: progressSlotsFor(previous).slice()});
    }
}

function progressFraction(done, total) {
    return done != null && Number.isFinite(Number(done)) && Number.isFinite(Number(total)) && total > 0
        ? Math.max(0, Math.min(1, Number(done) / Number(total))) : null;
}

function novelProgressModel(q) {
    const stage = q.novelStage || (q.novelText ? 'text' : q.novelEmbedded ? 'downloading-images'
        : q.novelCover ? 'downloading-cover' : 'text');
    // 阶段等权，阶段内使用实际字节或项数；不按耗时估算。
    const steps = ['text', 'downloading-images', 'downloading-cover', 'writing', 'saving'];
    let index = steps.indexOf(stage);
    if (stage === 'preparing' || stage === 'pending') index = 1;
    if (stage === 'bookmarking' || stage === 'collecting') index = 4;
    index = Math.max(0, index);
    let label = bt('queue.stage.' + stage, stage), value = '', fraction = null;
    const bytes = stage === 'text' ? q.novelText : stage === 'downloading-cover' ? q.novelCover : null;
    if (stage === 'text') label = bt('queue.novel-text.label', '小说正文');
    if (stage === 'downloading-cover') label = bt('queue.novel-cover.label', '封面');
    if (bytes) {
        value = formatBytes(bytes.done || 0) + (bytes.total > 0 ? ' / ' + formatBytes(bytes.total) : '');
        fraction = progressFraction(bytes.done, bytes.total);
    }
    if (stage === 'downloading-images') {
        label = bt('queue.novel-images.label', '内嵌图片');
        if (q.novelEmbedded?.total > 0) {
            value = bt('queue.novel-images.count', '{done}/{total} 张', q.novelEmbedded);
            fraction = progressFraction(q.novelEmbedded.done || 0, q.novelEmbedded.total);
        }
    }
    if (stage === 'writing') {
        label = q.novelFormat ? bt('queue.novel-writing.label', '生成 {format}', {format: q.novelFormat.toUpperCase()})
            : bt('queue.stage.writing', null);
    }
    return {overall: (index + (fraction || 0)) / steps.length, label, value,
        progress: fraction == null ? null : fraction * 100, cls: 'is-image'};
}

function ugoiraProgressModel(up) {
    const phase = up.phase;
    const count = Math.max(1, Number(up.outputCount) || 1);
    const index = Math.max(0, Math.min(count - 1, (Number(up.outputIndex) || 1) - 1));
    let fraction = null, done = 0, label = mediaProgressLabel(up), value = '';
    if (phase === 'zip') {
        label = bt('queue.ugoira.zip', '动图压缩包');
        fraction = progressFraction(up.zipProgress, 100);
        value = formatBytes(up.zipDownloadedBytes || 0)
            + (up.zipTotalBytes > 0 ? ' / ' + formatBytes(up.zipTotalBytes) : '');
    } else if (phase === 'extract') {
        done = 1;
        label = bt('queue.ugoira.extracting', '正在解压帧');
        fraction = progressFraction(up.extractedFrames || 0, up.totalFrames);
        if (up.totalFrames > 0) value = (up.extractedFrames || 0) + ' / ' + up.totalFrames;
    } else if (phase === 'ffmpeg-waiting' || phase === 'ffmpeg' || phase === 'finalizing') {
        done = 2 + index * 2 + (phase === 'finalizing' ? 1 : 0);
        if (phase === 'ffmpeg') {
            fraction = progressFraction(up.ffmpegProgress, 100);
            if (up.ffmpegDurationMs > 0) value = formatDurationMs(up.ffmpegOutTimeMs || 0)
                + ' / ' + formatDurationMs(up.ffmpegDurationMs);
        }
    }
    return {overall: (done + (fraction || 0)) / (3 + count * 2), label, value,
        progress: fraction == null ? null : fraction * 100,
        cls: phase === 'zip' ? 'is-zip' : 'is-ffmpeg', failed: up.status === 'failed'};
}

function imageProgressModel(q) {
    const snapshot = q.imageProgress;
    const images = snapshot ? [snapshot, ...(Array.isArray(snapshot.processing) ? snapshot.processing : [])]
        .filter(ip => ip && ip.phase !== 'processing') : [];
    // 同一张图片在传输结束与进入处理的交界只计一次。
    const units = new Map();
    for (const ip of images) {
        let fraction = progressFraction(ip.progress, 100);
        if (ip.phase) {
            const count = Math.max(0, Number(ip.outputCount) || 0);
            const index = Math.max(0, Math.min(count, Number(ip.outputIndex) || 0));
            const done = ip.phase === 'finalizing' ? 2 + count * 2
                : ip.phase === 'thumbnail' ? 1 + count * 2
                : index ? 1 + (index - 1) * 2 + (ip.phase === 'verifying' ? 1 : 0) : 0;
            fraction = 1 + done / (3 + count * 2);
        }
        const key = ip.imageNumber || 0;
        units.set(key, Math.max(units.get(key) || 0, fraction || 0));
    }
    const total = q.totalImages || snapshot?.totalImages || 0;
    const completed = Math.max(0, q.downloadedCount || 0);
    const inFlight = Array.from(units.values()).reduce((sum, value) => sum + value, 0);
    // 每张图片分为传输与输出处理，另计整项保存。
    const overall = total > 0 ? (completed * 2 + inFlight) / (total * 2 + 1) : null;
    // 传输优先；只有处理仍在进行时，显示最早一张，避免并行回调来回切换。
    const current = images.find(ip => !ip.phase) || images[0];
    if (!current) return {overall, label: bt(total > 0 && completed >= total
        ? 'queue.media.finalizing' : 'queue.stage.preparing', null), progress: null};
    const imageText = current.imageNumber && (current.totalImages || total)
        ? bt('queue.image-download.index', '第 {current}/{total} 张',
            {current: current.imageNumber, total: current.totalImages || total}) : '';
    const byteText = current.phase ? '' : formatBytes(current.downloadedBytes || 0)
        + (current.totalBytes > 0 ? ' / ' + formatBytes(current.totalBytes) : '');
    return {overall, label: current.phase ? mediaProgressLabel(current) : bt('queue.image-download.label', '图片下载'),
        value: [imageText, byteText].filter(Boolean).join(' · '),
        progress: current.phase ? null : progressFraction(current.progress, 100) == null ? null : current.progress,
        cls: current.phase ? 'is-ffmpeg' : 'is-image', failed: current.status === 'failed'};
}

function retainOverallProgress(q, value) {
    if (q.overallProgress !== undefined) return q.overallProgress;
    const seen = altProgressSlots.get(q);
    if (!seen) return value;
    const attempt = [q.taskId, q.startTime].join('|');
    const source = q.uploadProgress || (q.kind === 'novel' ? q.novelText || q.novelEmbedded || q.novelCover || q.novelStage
        : q.ugoiraProgress || q.imageProgress || q.downloadedCount);
    // worker 领取条目的首帧可能早于类型 owner 清除上一轮快照。
    const starting = q.status === 'downloading' && (['idle', 'pending'].includes(seen.status)
        || (seen.attempt !== undefined && q.startTime && seen.startedAt !== q.startTime));
    if (seen.attempt !== attempt || ['idle', 'pending'].includes(q.status)
            || (q.status === 'downloading' && seen.status && seen.status !== 'downloading')) seen.overall = null;
    seen.attempt = attempt;
    seen.startedAt = q.startTime;
    seen.status = q.status;
    if (starting) {
        seen.starting = true;
        seen.startSource = source;
    } else if (q.status !== 'downloading' || source !== seen.startSource) {
        seen.starting = false;
        delete seen.startSource;
    }
    if (seen.starting) value = 0;
    // 传输移交后台处理的短暂空快照不代表已完成的工作被撤销。
    seen.overall = value == null ? seen.overall ?? null : Math.max(seen.overall || 0, value);
    return q.status === 'completed' || seen.overall == null ? seen.overall : Math.min(99, seen.overall);
}

function storageStep(q, mediaStep) {
    const upload = q.uploadProgress;
    if (!upload) return null;
    switch (upload.phase) {
        case 'PREPARING': return {label: bt('queue.upload.preparing', null)};
        case 'PUBLISHING': return {label: bt('queue.upload.publishing', null)};
        case 'FAILED': return {failed: true, failureLabel: bt('queue.upload.failed', null)};
        case 'SETTLED': {
            // A later page or a novel's collection step can still be active after publication.
            const media = q.ugoiraProgress || q.imageProgress;
            const mediaActive = q.kind === 'novel' ? q.novelStage && q.novelStage !== 'saving'
                : media && media.phase !== 'finalizing' && media.status !== 'completed';
            return mediaActive ? mediaStep : {label: bt('queue.upload.finishing', null)};
        }
    }
    const bytes = upload.sentBytes ?? upload.uploadedBytes;
    const fraction = progressFraction(bytes, upload.totalBytes);
    if (upload.phase === 'UPLOADING' && upload.totalBytes === 0) return {label: bt('queue.upload.label', null)};
    if (fraction == null || bytes < 0 || bytes > upload.totalBytes) return null;
    if (bytes === upload.totalBytes) return {label: bt('queue.upload.confirming', null)};
    return {label: bt('queue.upload.label', null), cls: 'is-image',
        value: formatBytes(bytes) + ' / ' + formatBytes(upload.totalBytes), progress: Math.floor(fraction * 100)};
}

function progressExtrasModel(q) {
    const slots = progressSlotsFor(q);
    const parts = [];
    const running = q.status === 'downloading';
    const completed = q.status === 'completed';
    if (slots.length) {
        let step = null;
        if (running || q.status === 'failed') {
            step = q.kind === 'novel' ? novelProgressModel(q)
                : q.ugoiraProgress ? ugoiraProgressModel(q.ugoiraProgress) : imageProgressModel(q);
        }
        if (completed) {
            step = {overall: 1, progress: 100, label: bt('batch:queue.message.completed', '完成'), value: ''};
        }
        let fraction = step?.overall;
        const publishingLastOutput = q.kind === 'novel' ? q.novelStage === 'saving'
            : (q.totalImages > 0 && q.downloadedCount >= q.totalImages)
                || (q.ugoiraProgress?.phase === 'finalizing' && q.ugoiraProgress.outputIndex === q.ugoiraProgress.outputCount
                    && q.ugoiraProgress.outputCount > 0);
        if (publishingLastOutput && q.uploadProgress && fraction != null) {
            // Only the remaining save step uses upload bytes. Other pages may still join an earlier publication.
            const upload = q.uploadProgress;
            const sent = progressFraction(upload.sentBytes ?? upload.uploadedBytes, upload.totalBytes);
            if (sent != null) fraction += (1 - fraction) * sent;
        }
        const overall = completed ? 100 : fraction == null ? (running ? null : 0)
            : Math.min(99, Math.max(0, Math.floor(fraction * 100)));
        parts.push({key: 'overall', kind: 'progress', label: bt('queue.progress.overall', '总进度'),
            value: '', progress: retainOverallProgress(q, overall), cls: 'is-' + q.status, active: running && !step?.failed});
        if (running || q.status === 'failed') step = storageStep(q, step) || step;
        if (q.progressStarting ?? altProgressSlots.get(q)?.starting) step = null;
        parts.push({key: 'current', kind: 'progress',
            label: step?.failed ? (step.failureLabel || bt('queue.media.failed', null)) : q.status === 'failed' ? bt('queue.status.failed', '失败')
                : step?.label || bt('queue.progress.current', '当前步骤'),
            value: step ? step.value || '' : bt('queue.progress.inactive', '暂无当前进度'),
            progress: step?.progress ?? null, cls: step?.failed || q.status === 'failed' ? 'is-failed' : step?.cls,
            active: running && !step?.failed});
    }
    const runtime = window.PixivBatch && window.PixivBatch.queueTypes;
    const live = runtime && typeof runtime.queueLiveStatus === 'function' ? runtime.queueLiveStatus(q) : null;
    if (live && live.label && live.message && ['info', 'success', 'warning', 'error'].includes(live.tone)) {
        parts.push({key: 'live', tone: live.tone, badge: live.label, text: live.message});
    }
    if (q.ugoiraProgress?.status === 'failed' && q.status !== 'completed') {
        parts.push({key: 'ugoira-error', tone: 'error', text: bt('queue.ugoira.failed', '动图处理失败')});
    }
    if (q.kind === 'novel' && q.translatePhase) {
        const msg = novelTranslateMessage(q);
        if (msg) parts.push({key: 'translate', badge: bt('queue.translate.label', 'AI 翻译'), ai: true, text: msg});
    }
    return parts;
}

function novelTranslateMessage(q) {
    switch (q.translatePhase) {
        case 'QUEUED':
            return bt('queue.message.translate-waiting', '排队等待翻译...');
        case 'WAITING_SERIES':
            return bt('queue.message.translate-wait-series', '等待前系列小说翻译完成，还有 {n} 个', {n: q.translateSeriesPending || 0});
        case 'RESOLVING':
            return bt('queue.message.translate-resolving', '识别目标语言中...');
        case 'TRANSLATING':
            return bt('queue.message.translating', 'AI 翻译中（{sec}s）', {sec: q.translateElapsed || 0});
        case 'MERGING':
            return bt('queue.message.translate-merging', '生成译文合订本中...');
        case 'SAME_LANGUAGE':
            return bt('queue.message.translate-same-lang', '完成（源语言与目标一致，已跳过）');
        case 'DONE':
            return bt('queue.message.translate-done', '完成（已翻译）');
        case 'FAILED':
            return bt('queue.message.translate-failed', '完成（翻译失败）');
        default:
            return '';
    }
}

const altQueueProgressRows = new Set();
let altQueueProgressScheduled = false;

function renderQueue(changedItem, statusChanged = false, orderChanged = false) {
    // 不在当前页的队首只由状态行展示标题，它的进度不改变列表。
    if (changedItem && changedItem === window.PixivBatch?.packets?.offPageCurrent?.()) return;
    // 完成项沉底只改变顺序：Vue 列表按复合键保留未变化的行，只需结构同步；
    // 命令式列表按位置替换行，顺序变化后仍须整列表重建。
    if (orderChanged) {
        if (altQueueVueActive('list')) {
            altQueueVue().syncOrder();
            return;
        }
        changedItem = null;
    }
    if (changedItem && !altQueueVueActive('list')) {
        altQueueProgressRows.add(changedItem);
        if (!altQueueProgressScheduled) {
            altQueueProgressScheduled = true;
            const schedule = typeof requestAnimationFrame === 'function' ? requestAnimationFrame : cb => setTimeout(cb, 16);
            schedule(() => {
                altQueueProgressScheduled = false;
                if (!altQueueProgressRows.size) return;
                const rows = Array.from(altQueueProgressRows);
                altQueueProgressRows.clear();
                const list = document.getElementById('abQueueList');
                if (!altQueueVueActive('list') && list && list.children.length === state.queue.length) {
                    rows.forEach(item => {
                        const index = state.queue.indexOf(item);
                        if (index >= 0) list.replaceChild(queueItemRow(item), list.children[index]);
                    });
                } else {
                    renderQueue();
                }
            });
        }
        return;
    }
    altQueueProgressRows.clear();
    if (altQueueVueActive('list')) {
        altQueueVue().syncList(changedItem);
        return;
    }
    const list = document.getElementById('abQueueList');
    if (!list) return;
    list.innerHTML = '';
    if (!state.queue.length) {
        const empty = el('div', 'ab-empty ab-empty--dock');
        empty.appendChild(abIconEl('download'));
        empty.appendChild(el('p', '', bt('status.queue-empty', '队列为空')));
        list.appendChild(empty);
        return;
    }
    state.queue.forEach(q => {
        list.appendChild(queueItemRow(q));
    });
}

// 行内操作按作品身份找回当前页的队列项；Vue 行持有的是快照副本。
async function queueRowAct(action, q) {
    const row = state.queue.find(item => item.packetId === q.packetId
        && item.workKey?.workType === q.workKey?.workType && item.workKey?.id === q.workKey?.id);
    if (row && await window.PixivBatch.packets.command(action, row) && action === 'delete') {
        abToast('info', bt('queue.toast.removed', '已从队列移除'));
    }
}

// 作品行的展示模型（命令式与 Vue 共用）：固定为标题行、元信息行与两条细进度轨道，所有状态都占同样的位置；
// 当前步骤、张数与字节写进元信息行，附加说明（插件状态、翻译、动图失败）也收在这一行。
function queueRowView(q) {
    const entries = progressExtrasModel(q);
    const overall = entries.find(entry => entry.key === 'overall');
    const current = entries.find(entry => entry.key === 'current');
    const running = q.status === 'downloading';
    const imagePercent = !overall && q.totalImages > 0 ? pct(q) : null;
    const step = running && current ? [current.label, current.value].filter(Boolean).join(' · ') : '';
    const overallValue = overall ? overall.progress : imagePercent;
    return {
        message: step || queueItemMessage(q),
        notes: entries.filter(entry => entry.kind !== 'progress'),
        percent: running && overallValue != null ? Math.round(overallValue) + '%' : '',
        tracks: [
            {key: 'overall', label: bt('queue.progress.overall', '总进度'), text: '', value: overallValue,
                cls: overall ? overall.cls : 'is-' + q.status, active: overall ? overall.active : false},
            {key: 'current', label: current?.label || bt('queue.progress.current', '当前步骤'),
                text: current?.value || '', value: current ? current.progress : null,
                cls: current?.cls || '', active: current ? current.active : false}
        ]
    };
}

function queueTrackPercent(value) {
    return value == null || !Number.isFinite(Number(value)) ? null : Math.max(0, Math.min(100, Math.round(value)));
}

function queueRowTrack(track) {
    const percent = queueTrackPercent(track.value);
    const bar = el('div', 'ab-queue-track ab-queue-track--' + track.key);
    bar.setAttribute('role', 'progressbar');
    bar.setAttribute('aria-label', [track.label, track.text].filter(Boolean).join(' · '));
    bar.setAttribute('aria-valuemin', '0');
    bar.setAttribute('aria-valuemax', '100');
    bar.setAttribute('aria-busy', String(percent == null && track.active));
    if (percent != null) bar.setAttribute('aria-valuenow', String(percent));
    const fill = el('div', 'ab-mini-prog-fill' + (track.cls ? ' ' + track.cls : ''));
    if (percent != null || !track.active) fill.style.transform = 'translateX(' + ((percent || 0) - 100) + '%)';
    if (percent == null && track.active) fill.classList.add('is-indeterminate');
    if (percent == null && !track.active) fill.classList.add('is-inactive');
    bar.appendChild(fill);
    return bar;
}

function queueRowNote(entry) {
    const note = el('span', 'ab-queue-note' + (entry.tone ? ' ab-queue-note--' + entry.tone : ''));
    if (entry.badge) note.appendChild(el('span', 'ab-mini-badge' + (entry.ai ? ' ab-mini-badge--ai' : ''), entry.badge));
    note.appendChild(document.createTextNode((entry.badge ? ' ' : '') + entry.text));
    return note;
}

function queueItemRow(q, options = {}) {
    const view = queueRowView(q);
    const row = el('div', 'ab-queue-item');
    row.dataset.queueId = String(q.id);
    row.dataset.status = q.status;

    const titleRow = el('div', 'ab-queue-title');
    const rowState = queueRowState(q);
    const mark = abIconEl(rowState.icon, 'ab-queue-state');
    mark.dataset.tone = rowState.tone;
    titleRow.appendChild(mark);
    const title = queueItemDisplayTitle(q);
    const name = el('span', 'ab-queue-name', title);
    name.title = title;
    titleRow.appendChild(name);
    const actions = el('span', 'ab-queue-actions');
    if (!options.readOnly) queueRowActions(q).forEach(entry => {
        const button = el('button', 'ab-iconbtn ab-iconbtn--xs');
        button.type = 'button';
        button.dataset.action = entry.action;
        button.title = bt(entry.key, entry.fallback);
        button.setAttribute('aria-label', button.title);
        button.appendChild(abIconEl(entry.icon));
        button.addEventListener('click', e => {
            e.stopPropagation();
            queueRowAct(entry.action, q);
        });
        actions.appendChild(button);
    });
    const link = el('a', 'ab-iconbtn ab-iconbtn--xs');
    link.href = queueItemCanonicalUrl(q);
    link.target = '_blank';
    link.rel = 'noopener';
    link.title = bt('queue.open-artwork', '打开作品页面');
    link.setAttribute('aria-label', link.title);
    link.appendChild(abIconEl('external'));
    link.addEventListener('click', e => e.stopPropagation());
    actions.appendChild(link);
    titleRow.appendChild(actions);
    row.appendChild(titleRow);

    const metaLine = el('div', 'ab-queue-meta');
    const statusLine = el('span', 'ab-queue-status');
    statusLine.dataset.status = q.status;
    statusLine.textContent = view.message;
    metaLine.appendChild(statusLine);
    view.notes.forEach(entry => metaLine.appendChild(queueRowNote(entry)));
    const idText = queueItemIdText(q);
    if (idText) metaLine.appendChild(el('span', 'ab-queue-id', idText));
    metaLine.append(renderQueueTags(q), el('span', 'ab-queue-percent', view.percent));
    row.appendChild(metaLine);

    const tracks = el('div', 'ab-queue-tracks');
    view.tracks.forEach(track => tracks.appendChild(queueRowTrack(track)));
    row.appendChild(tracks);
    return row;
}

/* ============================================================
   管理员归档卡
   ============================================================ */

function renderArchiveCard() {
    const box = document.getElementById('abArchiveBox');
    if (!box) return;
    const archive = dockState.archive;
    if (!archive) {
        box.hidden = true;
        return;
    }
    box.hidden = false;
    if (!box.firstElementChild) {
        const head = el('div', 'ab-quota-head');
        head.appendChild(abIconEl('box'));
        head.appendChild(el('strong'));
        const row = el('div', 'ab-archive-row');
        const dl = el('a', 'ab-btn ab-btn--primary ab-btn--sm');
        dl.append(abIconEl('download'), el('span', 'ab-archive-label'));
        const countdown = el('span', 'ab-archive-countdown');
        countdown.id = 'abArchiveCountdown';
        row.append(dl, countdown);
        box.append(head, el('p', 'ab-archive-note'), row);
    }
    box.querySelector('strong').textContent = bt(archive.title.key, archive.title.fallback, archive.title.args);
    const note = box.querySelector('.ab-archive-note');
    const messages = {
        expired: ['status.archive-expired', '链接已过期，请重新打包'],
        empty: ['status.archive-empty', '暂无可打包文件（当前下载仍在进行中，完成后自动包含）'],
        ready: ['status.archive-ready', '压缩包已就绪，请在有效期内下载：']
    };
    note.textContent = bt(...(messages[archive.status] || ['status.archive-packing', '正在打包已下载文件，请稍候...']));
    note.className = 'ab-archive-note ' + (messages[archive.status] ? 'ab-field-note' : 'ab-loading-line')
        + (archive.status === 'expired' ? ' ab-progress-note--error' : '');
    const row = box.querySelector('.ab-archive-row');
    const dl = row.querySelector('a');
    row.hidden = archive.status !== 'ready';
    if (row.hidden) dl.removeAttribute('href');
    else dl.href = BASE + '/api/archive/download/' + archive.token;
    dl.querySelector('.ab-archive-label').textContent = bt('archive.download', '下载压缩包');
    updateArchiveCountdown();
}

function updateArchiveCountdown() {
    const node = document.getElementById('abArchiveCountdown');
    if (!node) return;
    node.textContent = bt('status.archive-validity', '有效期：{time}',
        {time: formatSeconds(archiveMonitor.remainingSeconds())});
}

window.PixivBatchAlt.queue = Object.assign(window.PixivBatchAlt.queue, {
    queueHas, pct, queueStatusText, queueSourceText, queueAcquisitionMode,
    queueItemDisplayTitle, queueItemCanonicalUrl, dedupeQueueItems,
    buildQueueExportLines,
    handleExport, handleExportFailed,
    setDockStatus, updateStats, renderDownloadSpeed, updateButtonsState, queueRowActions, queueRowState, queueRowView,
    renderDock, renderQueue, renderCurrent, progressExtras, miniProgress,
     renderArchiveCard, updateArchiveCountdown, queueItemCard: queueItemRow,
    novelTranslateMessage, ensureDockVue, altQueueVueActive
});
