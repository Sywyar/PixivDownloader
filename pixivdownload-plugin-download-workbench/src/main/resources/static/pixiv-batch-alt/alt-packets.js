'use strict';
/* ============================================================
   alt-packets — 新版下载页的下载包工作区
   队列条（状态灯、开始 / 暂停 / 继续）、下载包列表（逐包状态与进度、需要处理的汇总）和所选
   下载包详情（固定状态行、当前可用操作、七项计数筛选与作品分页）。数据、命令与分页由共享的
   packet-queue.js 持有，本文件只负责新版视图：节点首次构建后复用，刷新只改文字、属性与显隐；
   语言切换经 renderPanel 重算。
   ============================================================ */
const PACKET_REASON_CODES = new Set(['batch.work-failed', 'batch.work.capacity-exceeded', 'batch.discovery-incomplete',
    'batch.credentials-required', 'batch.account-changed', 'batch.execution-failed', 'batch.dispatch-failed',
    'batch.operation-failed', 'schedule.work.finalizer-failed', 'schedule.pixiv.discovery-network-failed',
    'schedule.error.source-publication-changed',
    'schedule.error.execution-capability-unavailable', 'schedule.error.definition-invalid', 'auth.program.forbidden']);
const PACKET_STUCK_CODES = new Set(['schedule.error.source-publication-changed', 'schedule.error.definition-invalid',
    'batch.work.capacity-exceeded']);
const PACKET_LAMPS = {run: 'blue', ok: 'green', warn: 'yellow', danger: 'red', idle: 'gray'};
// 分段进度：已处理的四类与进行中；暂停与等待留在轨道底色里。
const PACKET_SEGMENTS = [['completed', 'ok'], ['skipped', 'skip'], ['failed', 'fail'], ['cancelled', 'cancel'],
    ['active', 'run']];
const PACKET_STATE_ICONS = {RUNNING: 'download', PAUSING: 'pause', CANCELLING: 'stop', QUEUED: 'clock', PAUSED: 'pause',
    FAILED: 'x', SUSPENDED: 'alert', RETRY_LATER: 'alert', COMPLETED: 'check', CANCELLED: 'stop', CANDIDATE: 'clock'};
let packetModel = null;
let packetRowsScope = null;
let packetActionBusy = false;

function packetTone(packet) {
    if (packetActive(packet)) return 'run';
    if (packet.state === 'COMPLETED') return 'ok';
    if (packet.state === 'FAILED') return 'danger';
    if (packet.state === 'SUSPENDED' || packet.state === 'RETRY_LATER') return 'warn';
    return 'idle';
}

function packetStateText(packet) {
    return bt('packet.state.' + String(packet.state).toLowerCase(), '');
}

function packetUnit(value, unit, unitDisplay) {
    try {
        return new Intl.NumberFormat(uiLang() || undefined, {style: 'unit', unit, unitDisplay, maximumFractionDigits: 1})
            .format(value);
    } catch (e) {
        return String(value);
    }
}

function packetDuration(ms) {
    if (ms >= 3600000) return packetUnit(Math.ceil(ms / 360000) / 10, 'hour', 'long');
    if (ms >= 60000) return packetUnit(Math.ceil(ms / 60000), 'minute', 'long');
    return packetUnit(Math.max(1, Math.ceil(ms / 1000)), 'second', 'long');
}

// 今天与昨天用本地化的相对日期，其余显示月日；用户按添加时间回忆下载批次。
function packetDayText(timeMs) {
    const time = new Date(timeMs);
    if (!Number.isFinite(time.getTime())) return '';
    const lang = uiLang() || undefined;
    const dayStart = date => new Date(date.getFullYear(), date.getMonth(), date.getDate()).getTime();
    const days = Math.round((dayStart(new Date()) - dayStart(time)) / 86400000);
    try {
        if (days === 0 || days === 1) {
            const day = new Intl.RelativeTimeFormat(lang, {numeric: 'auto'}).format(-days, 'day');
            return day.charAt(0).toLocaleUpperCase(lang) + day.slice(1) + ' '
                + time.toLocaleTimeString(lang, {hour: '2-digit', minute: '2-digit'});
        }
        return time.toLocaleString(lang, {month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit'});
    } catch (e) {
        return time.toLocaleString();
    }
}

function packetSubmissionText(packet) {
    if (packet.group) return bt('packets.group-count', '{count} 个下载包', {count: packet.packetCount});
    return packet.submissionGroup && packet.submissionGroup !== packet.id
        ? bt('packets.submission-group', '提交批次 {id}', {id: packet.submissionGroup.slice(0, 8)}) : '';
}

function packetSourceText(packet) {
    const label = scheduleTypeLabel(packet.sourceType);
    return label && label !== packet.sourceType ? label : '';
}

// 原因码只显示已知文案；来源插件的原因码交给来源词典，仍无法识别时用通用说明，不回显机器码。
function packetReason(packet) {
    const code = packet.code;
    let text = '';
    if (code) {
        text = PACKET_REASON_CODES.has(code) ? bt('packet.reason.' + code, '')
            : localizeScheduleMachineCode(code, packet.sourceType) || '';
        text ||= bt('packet.reason.unknown', '需要处理');
    }
    if (!text && packet.state === 'RETRY_LATER') text = bt('packet.reason.retry-later', '来源暂时不可用');
    const hint = packet.state === 'RETRY_LATER' && packet.retryAfterMillis > 0
        ? bt('packet.retry-after', '约 {duration} 后重试', {duration: packetDuration(packet.retryAfterMillis)}) : '';
    const details = code === 'auth.program.forbidden' ? [packet.programPermission]
        : code === 'schedule.error.definition-invalid' ? [packet.field, packet.reason] : [];
    return {text: [text, ...details, hint].filter(Boolean).join(' · '), tone: packet.state === 'FAILED' ? 'danger'
        : packet.state === 'SUSPENDED' || packet.state === 'RETRY_LATER' ? 'warn' : 'info'};
}

function setText(node, text) {
    if (node.textContent !== text) node.textContent = text;
}

function setIcon(holder, name) {
    if (holder.dataset.icon === name) return;
    holder.dataset.icon = name;
    holder.innerHTML = abIcon(name);
}

function packetLamp(id) {
    const lamp = el('span', 'ab-lamp');
    if (id) lamp.id = id;
    lamp.append(el('span', 'ab-lamp-dot'), el('span', 'ab-lamp-text'));
    return lamp;
}

function setPacketLamp(lamp, tone, text) {
    const className = 'ab-lamp ab-lamp--' + PACKET_LAMPS[tone];
    if (lamp.className !== className) lamp.className = className;
    setText(lamp.lastChild, text);
}

function packetBar(large) {
    const bar = el('span', 'ab-packet-bar' + (large ? ' ab-packet-bar--lg' : ''));
    PACKET_SEGMENTS.forEach(([, tone]) => bar.appendChild(el('span', 'ab-packet-seg ab-packet-seg--' + tone)));
    return bar;
}

function setPacketBar(bar, packet) {
    PACKET_SEGMENTS.forEach(([field], index) => {
        const share = packet.total > 0 ? Math.min(100, (Number(packet[field]) || 0) / packet.total * 100) : 0;
        const width = share.toFixed(2) + '%';
        if (bar.children[index].style.width !== width) bar.children[index].style.width = width;
    });
}

// 已处理 = 成功 + 跳过 + 失败 + 已取消；暂停、进行中和等待都还没有结果。
function packetProcessed(packet) {
    return packet.completed + packet.skipped + packet.failed + (packet.cancelled || 0);
}

/* —— 骨架：队列条与工作区由 renderDock 组装，节点只建一次 —— */
function packetMenuItem(icon, labelKey, fallback, onClick, danger) {
    const button = el('button', 'ab-btn ab-btn--ghost ab-btn--sm' + (danger ? ' ab-btn--danger-text' : ''));
    button.type = 'button';
    button.append(abIconEl(icon), el('span', '', () => bt(labelKey, fallback)));
    button.addEventListener('click', () => {
        const menu = button.closest('details');
        if (menu) {
            menu.open = false;
            menu.querySelector('summary').focus();
        }
        onClick(button);
    });
    return button;
}

function packetMoreMenu(name, labelKey, fallback, items) {
    const more = el('details', 'ab-schedule-more ab-packet-more');
    more.name = name;
    const summary = el('summary', 'ab-btn ab-btn--ghost ab-btn--sm');
    summary.appendChild(abIconEl('chevron-down'));
    summary.appendChild(el('span', '', () => bt('workspace.more', '更多')));
    // 窄宽度只显示图标时，提示与无障碍名称仍说明这是哪一组操作。
    bindAltText(summary, () => bt(labelKey, fallback), 'aria-label');
    bindAltText(summary, () => bt(labelKey, fallback), 'title');
    const menu = el('div', 'ab-schedule-menu');
    items.forEach(item => menu.appendChild(item));
    more.append(summary, menu);
    return more;
}

// 文字可带计数：标签由闭包按当前模型派生，语言切换与状态同步共用同一读取器。
function packetActionButton(id, icon, label, onClick, primary) {
    const button = el('button', 'ab-btn ab-btn--sm ' + (primary ? 'ab-btn--primary' : 'ab-btn--ghost'));
    button.type = 'button';
    button.id = id;
    button.append(abIconEl(icon), el('span', '', label));
    button.addEventListener('click', () => onClick(button));
    return button;
}

function queueCandidateWorks() {
    return packetModel?.queue?.candidateWorks || 0;
}

async function runQueueCommand(button, action) {
    if (button.disabled) return;
    button.disabled = true;
    try { await window.PixivBatch.packets.command(action); }
    finally { button.disabled = false; syncQueueBar(); }
}

function buildQueueBar() {
    const bar = el('div', 'ab-queue-bar');
    const info = el('div', 'ab-queue-info');
    const reason = el('span', 'ab-queue-reason');
    reason.id = 'abQueueReason';
    reason.hidden = true;
    const settings = el('span', 'ab-queue-settings');
    settings.id = 'abQueueSettings';
    info.append(packetLamp('abQueueLamp'), reason, settings);
    const actions = el('div', 'ab-queue-bar-actions');
    const start = packetActionButton('abBtnStart', 'play', () => queueCandidateWorks() > 0
        ? bt('dock.start-count', '开始 {count}', {count: queueCandidateWorks()}) : bt('dock.start', '开始'),
    button => runQueueCommand(button, 'queue/submit'), true);
    bindAltText(start, () => bt('dock.start.title', '提交候选包并开始下载'), 'title');
    const resume = packetActionButton('abBtnResume', 'play', () => bt('button.resume', '继续'),
        button => runQueueCommand(button, 'queue/start'), true);
    const pause = packetActionButton('abBtnPause', 'pause', () => bt('button.pause', '暂停'),
        button => runQueueCommand(button, 'queue/pause'));
    bindAltText(pause, () => bt('dock.pause.title', '暂停队列，已开始的作品会下完'), 'title');
    actions.append(start, resume, pause, packetMoreMenu('queue-actions', 'dock.more', '更多队列操作', [
        packetMenuItem('trash', 'candidate.clear', '清空候选包', async () => {
            const packets = window.PixivBatch.packets;
            const candidateSnapshot = packets.candidateSnapshot;
            if (await abConfirm('candidate.confirm-clear')) await packets.command('queue/clear-candidates', null, {candidateSnapshot});
        }, true),
        packetMenuItem('trash', 'packet.clear-all', '清空所有下载包', async button => {
            if (button.disabled) return;
            button.disabled = true;
            const packets = window.PixivBatch.packets;
            const snapshot = packets.submittedSnapshot ?? null;
            try {
                if (await abConfirm('packet.confirm-clear-all', undefined, undefined, {danger: true, confirmLabel: bt('packet.clear-all')}))
                    await packets.clear(snapshot);
            } finally { button.disabled = false; }
        }, true)
    ]));
    const status = el('p', 'ab-dock-status');
    status.id = 'abDockStatus';
    status.setAttribute('role', 'status');
    bar.append(info, actions, status);
    return bar;
}

// 需要处理的汇总覆盖全部下载包（不止当前页）：失败作品可一键重试，暂停与受阻的下载包只计数。
function buildAttention() {
    const wrap = el('div', 'ab-attention');
    wrap.id = 'abAttention';
    const retry = packetActionButton('abAttentionRetry', 'refresh',
        () => bt('attention.retry', '重试 {count}', {count: packetModel?.queue?.attention?.failedWorks || 0}),
        button => runRetryAll(button));
    retry.classList.add('ab-attention-retry');
    const badge = (id, icon, tone) => {
        const node = el('span', 'ab-attention-badge ab-attention-badge--' + tone);
        node.id = id;
        node.setAttribute('role', 'img');
        node.append(abIconEl(icon), el('span', 'ab-attention-count'));
        return node;
    };
    const hint = el('span', 'ab-attention-badge ab-attention-badge--warn', () => bt('attention.bind', '先绑定凭据'));
    hint.id = 'abAttentionCredentials';
    hint.hidden = true;
    bindAltText(hint, () => bt('attention.retry-credentials', '请先为缺少凭据的失败下载包绑定凭据，再重试全部。'), 'title');
    wrap.append(retry, hint, badge('abAttentionPaused', 'pause', 'muted'), badge('abAttentionBlocked', 'alert', 'warn'));
    return wrap;
}

async function runRetryAll(button) {
    if (button.disabled) return;
    button.disabled = true;
    try {
        const packets = window.PixivBatch.packets;
        if (await packets.command('queue/retry') && state.isPaused) await packets.command('queue/start');
    } finally { button.disabled = false; }
}

function syncAttention(attention) {
    const retry = document.getElementById('abAttentionRetry');
    if (!retry) return;
    const failed = attention?.failedWorks || 0;
    document.getElementById('abAttentionCredentials').hidden = !attention?.retryNeedsCredentials;
    retry.hidden = !(failed > 0);
    bindAltText(retry.lastChild, () => bt('attention.retry', '重试 {count}', {count: failed}));
    bindAltText(retry, () => bt('attention.retry.title', '重试 {packets} 个下载包中的 {count} 个失败作品',
        {packets: attention?.failedPackets || 0, count: failed}), 'title');
    const setBadge = (id, count, read) => {
        const node = document.getElementById(id);
        node.hidden = !(count > 0);
        setText(node.lastChild, String(count || 0));
        bindAltText(node, read, 'aria-label');
        bindAltText(node, read, 'title');
    };
    setBadge('abAttentionPaused', attention?.pausedPackets || 0, () => bt('attention.paused',
        '{packets} 个下载包已暂停，{works} 个作品暂停', {packets: attention?.pausedPackets || 0, works: attention?.pausedWorks || 0}));
    setBadge('abAttentionBlocked', attention?.blockedPackets || 0, () => bt('attention.blocked',
        '{count} 个下载包需要处理', {count: attention?.blockedPackets || 0}));
}

function buildPacketWorkspace(stats, list) {
    const workspace = el('div', 'ab-packets');
    workspace.id = 'abPackets';

    const empty = el('div', 'ab-empty ab-empty--dock ab-packets-empty');
    empty.id = 'abPacketsEmpty';
    empty.hidden = true;
    empty.append(abIconEl('download'), el('strong', '', () => bt('packets.empty', '还没有下载任务')),
        el('p', '', () => bt('packets.empty.hint')));

    const loading = el('p', 'ab-loading-line ab-packets-loading', () => bt('packets.loading', '正在读取下载包…'));
    loading.id = 'abPacketsLoading';

    const pane = el('section', 'ab-packet-pane');
    pane.setAttribute('aria-labelledby', 'abPacketListTitle');
    const paneHead = el('div', 'ab-packet-pane-head');
    const paneTitle = el('h2', 'ab-packet-pane-title', () => bt('packets.title', '下载包'));
    paneTitle.id = 'abPacketListTitle';
    const paneCount = el('span', 'ab-packet-pane-count');
    paneCount.id = 'abPacketCount';
    paneHead.append(paneTitle, paneCount, buildAttention());
    const packetList = el('ul', 'ab-packet-list');
    packetList.id = 'abPacketList';
    const candidatePager = packetPagerBar('candidate');
    candidatePager.id = 'abCandidatePager';
    candidatePager.setAttribute('role', 'group');
    bindAltText(candidatePager, () => bt('packet.state.candidate'), 'aria-label');
    const packetPager = packetPagerBar('packet');
    packetPager.id = 'abPacketPager';
    pane.append(paneHead, candidatePager, packetList, packetPager);

    const detail = el('section', 'ab-packet-detail');
    detail.id = 'abPacketDetail';
    detail.setAttribute('aria-labelledby', 'abPacketName');
    const head = el('div', 'ab-packet-head');
    const heading = el('div', 'ab-packet-heading');
    const name = el('h2', 'ab-packet-title');
    name.id = 'abPacketName';
    const sub = el('p', 'ab-packet-sub');
    const source = el('span', 'ab-packet-source');
    source.id = 'abPacketSource';
    const created = el('span', 'ab-packet-created');
    created.id = 'abPacketCreated';
    sub.append(source, created);
    heading.append(name, sub);
    const actions = el('div', 'ab-packet-actions');
    actions.append(
        packetActionButton('abPacketPause', 'pause', () => bt('button.pause', '暂停'),
            button => runPacketAction(button, 'pause')),
        packetActionButton('abPacketResume', 'play', () => bt('button.resume', '继续'),
            button => runPacketAction(button, 'resume')),
        packetActionButton('abBtnRetry', 'refresh', () => bt('packet.retry-count', '重试 {count}',
            {count: window.PixivBatch.packets.selectedPacket()?.failed || 0}), button => runPacketAction(button, 'retry')),
        packetActionButton('abPacketBind', 'key', () => bt('packet.credentials', '使用当前凭据'),
            button => runPacketAction(button, 'credentials')),
        packetActionButton('abPacketCancel', 'stop', () => bt('packet.cancel', '取消'), button => runPacketAction(button, 'cancel', packet => ({
            ...packet.group
                ? {key: 'packet.confirm-cancel-group', fallback: '取消「{name}」中的 {count} 个下载包？未完成的作品会立即停止且不能继续，已下载的文件保留。'}
                : {key: 'packet.confirm-cancel', fallback: '取消「{name}」？未完成的作品会立即停止且不能继续，已下载的文件保留。'},
            label: 'packet.cancel', labelFallback: '取消'
        }))),
        packetMoreMenu('packet-actions', 'packet.more', '更多下载包操作', [
            Object.assign(packetMenuItem('key', 'packet.credentials', '使用当前凭据',
                button => runPacketAction(button, 'credentials')), {id: 'abPacketBindMenu'}),
            packetMenuItem('file-text', 'queue.export-all', '导出全部', handleExport),
            packetMenuItem('file-text', 'queue.export-undownloaded', '导出未下载', handleExportFailed),
            Object.assign(packetMenuItem('box', 'queue.pack-done', '打包已完成', triggerAdminPack), {id: 'abBtnPack'}),
            Object.assign(packetMenuItem('trash', 'packet.delete', '删除下载包', button => runPacketAction(button, 'delete',
                // 合并显示的组会删除全部成员，确认时写明包数。
                packet => ({...packet.group
                    ? {key: 'packet.confirm-delete-group', fallback: '删除「{name}」中的 {count} 个下载包？只移除队列记录，已下载的文件保留。'}
                    : {key: 'packet.confirm-delete', fallback: '删除下载包「{name}」？只移除队列记录，已下载的文件保留。'},
                label: 'packet.delete', labelFallback: '删除下载包'})), true), {id: 'abPacketDelete'})
        ])
    );
    head.append(heading, actions);

    // 固定状态行：一行说明下载包正在做什么或为什么停下，右侧是已处理数量；内容变化不改变高度。
    const line = el('div', 'ab-packet-line');
    line.id = 'abPacketLine';
    const lineIcon = abIconEl('clock', 'ab-packet-line-icon');
    lineIcon.dataset.icon = 'clock';
    const lineCount = el('span', 'ab-packet-line-count');
    lineCount.id = 'abPacketProcessed';
    line.append(lineIcon, el('span', 'ab-packet-line-text'), lineCount);

    const progress = el('div', 'ab-packet-progress');
    const bar = packetBar(true);
    bar.id = 'abPacketBar';
    bar.setAttribute('role', 'progressbar');
    bar.setAttribute('aria-valuemin', '0');
    bar.setAttribute('aria-valuemax', '100');
    bar.setAttribute('aria-labelledby', 'abPacketProcessed');
    progress.append(line, bar, stats);

    const worksHead = el('div', 'ab-works-head');
    const worksCount = el('span', 'ab-works-count');
    worksCount.id = 'abWorksCount';
    worksHead.append(el('h3', 'ab-works-title', () => bt('packets.works', '作品')), worksCount);
    const worksPager = packetPagerBar('item');
    worksPager.id = 'abWorksPager';
    bindPacketOrderHold(list);

    detail.append(head, progress, worksHead, list, worksPager);
    workspace.append(pane, detail);

    const wrap = el('div', 'ab-packets-wrap');
    wrap.append(loading, empty, workspace);
    return wrap;
}

// 指针或键盘焦点在作品列表内时，完成项沉底等重排推迟到离开列表后再应用。
function bindPacketOrderHold(list) {
    let pointerInside = false;
    const release = () => {
        if (!pointerInside && !list.contains(document.activeElement)) window.PixivBatch.packets.releaseOrder();
    };
    list.addEventListener('pointerenter', event => { if (event.pointerType !== 'touch') pointerInside = true; });
    list.addEventListener('pointerleave', () => { pointerInside = false; release(); });
    list.addEventListener('focusout', event => { if (!list.contains(event.relatedTarget)) setTimeout(release, 0); });
    window.PixivBatch.packets.setOrderHold?.(() => pointerInside || list.contains(document.activeElement));
}

function packetPagerBar(scope) {
    const bar = el('div', 'ab-pagination ab-packet-pager');
    bar.hidden = true;
    const prev = el('button', 'ab-page-btn');
    prev.type = 'button';
    prev.appendChild(abIconEl('chevron-right', 'ab-flip'));
    bindAltText(prev, () => bt('common.page.prev', '上一页'), 'aria-label');
    prev.addEventListener('click', () => window.PixivBatch.packets.page(scope, -1));
    const next = el('button', 'ab-page-btn');
    next.type = 'button';
    next.appendChild(abIconEl('chevron-right'));
    bindAltText(next, () => bt('common.page.next', '下一页'), 'aria-label');
    next.addEventListener('click', () => window.PixivBatch.packets.page(scope, 1));
    bar.append(prev, el('span', 'ab-page-info'), next);
    return bar;
}

function setPacketPager(bar, page) {
    const pages = Math.max(1, Math.ceil(page.total / page.limit));
    const current = Math.min(pages, Math.floor(page.offset / page.limit) + 1);
    bar.hidden = pages <= 1;
    bar.children[0].disabled = current <= 1;
    bar.children[2].disabled = current >= pages;
    setText(bar.children[1], bt('common.page.info', '第 {current} / {total} 页 · 共 {count} 个',
        {current, total: pages, count: page.total}));
}

/* —— 下载包列表 —— */
function packetListItem(id) {
    const item = el('li', 'ab-packet-item');
    item.dataset.packetId = id;
    // 行按钮不套用 Framework7 按钮外观：它是带多行内容的选择项。
    const row = document.createElement('button');
    row.type = 'button';
    row.className = 'ab-packet-row';
    const head = el('span', 'ab-packet-row-head');
    head.append(el('span', 'ab-packet-name'), packetLamp());
    const bar = packetBar(false);
    bar.setAttribute('aria-hidden', 'true');
    const meta = el('span', 'ab-packet-row-meta');
    meta.append(el('span', 'ab-packet-count'), el('span', 'ab-packet-failed'), el('span', 'ab-packet-time'));
    row.append(head, bar, meta);
    row.addEventListener('click', () => window.PixivBatch.packets.select(id));
    item.appendChild(row);
    return item;
}

function updatePacketListItem(item, packet, current) {
    const row = item.firstChild;
    if (current) row.setAttribute('aria-current', 'true');
    else row.removeAttribute('aria-current');
    const [head, bar, meta] = row.children;
    setText(head.firstChild, packet.name);
    if (row.title !== packet.name) row.title = packet.name;
    setPacketLamp(head.lastChild, packetTone(packet), packetStateText(packet));
    setPacketBar(bar, packet);
    setText(meta.children[0], packetProcessed(packet) + ' / ' + packet.total);
    setText(meta.children[1], packet.failed > 0 ? bt('packets.failed-count', '失败 {count}', {count: packet.failed}) : '');
    setText(meta.children[2], [packetDayText(packet.createdTime), packetSubmissionText(packet)].filter(Boolean).join(' · '));
}

function renderPacketList(model) {
    const list = document.getElementById('abPacketList');
    const prior = new Map(Array.from(list.children, node => [node.dataset.packetId, node]));
    model.packets.forEach((packet, index) => {
        const item = prior.get(packet.id) || packetListItem(packet.id);
        prior.delete(packet.id);
        updatePacketListItem(item, packet, packet.id === model.selected?.id);
        if (list.children[index] !== item) list.insertBefore(item, list.children[index] || null);
    });
    prior.forEach(node => node.remove());
    // 合并显示时一行可能是整组下载包，计数按列表行称“项”，避免与行内的“N 个下载包”矛盾。
    const count = {count: model.packetPage.total};
    const drafts = model.candidatePage;
    const counts = [];
    if (drafts?.total) counts.push(bt('packets.candidate-count', '{count} 个候选包', {count: drafts.total}));
    if (count.count || !drafts?.total) counts.push(model.packetPage.merged
        ? bt('packets.entry-count', '共 {count} 项', count) : bt('packets.count', '共 {count} 个', count));
    setText(document.getElementById('abPacketCount'), counts.join(' · '));
    if (drafts) setPacketPager(document.getElementById('abCandidatePager'), drafts);
    setPacketPager(document.getElementById('abPacketPager'), model.packetPage);
    syncAttention(model.queue?.attention);
}

/* —— 所选下载包详情 —— */
// 正在执行时显示当前作品（可能在别的页，由 offPageActiveWork 提供）；停下时显示原因，排队时说明队列是否暂停。
function packetLineModel(packet) {
    const stateText = packetStateText(packet);
    if (packetActive(packet)) {
        const packets = window.PixivBatch.packets;
        const front = packets.offPageCurrent?.() || state.queue.find(row =>
            packets.belongs(row) && row.status === 'downloading');
        const more = Math.max(0, (packet.active || 0) - (front ? 1 : 0));
        return {icon: PACKET_STATE_ICONS[packet.state], tone: 'run',
            text: [stateText, front ? queueItemDisplayTitle(front) + (more > 0 ? ' +' + more : '') : ''].filter(Boolean).join(' · ')};
    }
    const reason = packetReason(packet);
    if (packet.state === 'QUEUED' && state.isPaused) {
        return {icon: 'pause', tone: 'info', text: stateText + ' · ' + bt('packet.line.queue-paused', '队列已暂停')};
    }
    return {icon: PACKET_STATE_ICONS[packet.state] || 'clock', tone: reason.text ? reason.tone : packetTone(packet),
        text: [stateText, reason.text].filter(Boolean).join(' · ')};
}

function syncPacketLine() {
    const line = document.getElementById('abPacketLine');
    const packet = window.PixivBatch?.packets?.selectedPacket?.();
    if (!line || !packet) return;
    const model = packetLineModel(packet);
    if (line.dataset.tone !== model.tone) line.dataset.tone = model.tone;
    setIcon(line.children[0], model.icon);
    setText(line.children[1], model.text);
    if (line.children[1].title !== model.text) line.children[1].title = model.text;
    setText(line.children[2], packetProcessed(packet) + ' / ' + packet.total);
}

function renderPacketDetail(model) {
    const packet = model.selected;
    if (!packet) return;
    setText(document.getElementById('abPacketName'), packet.name);
    const source = document.getElementById('abPacketSource');
    setText(source, [packetSourceText(packet), packetSubmissionText(packet)].filter(Boolean).join(' · '));
    source.hidden = !source.textContent;
    setText(document.getElementById('abPacketCreated'), packetDayText(packet.createdTime));

    const processed = packetProcessed(packet);
    const percent = packet.total > 0 ? Math.floor(processed / packet.total * 100) : 0;
    const bar = document.getElementById('abPacketBar');
    setPacketBar(bar, packet);
    if (bar.getAttribute('aria-valuenow') !== String(percent)) bar.setAttribute('aria-valuenow', String(percent));
    syncPacketLine();

    const rowsShowPacket = !state.queue.length || state.queue[0].selectionId === packet.id;
    const list = document.getElementById('abQueueList');
    if (rowsShowPacket) list.removeAttribute('aria-busy');
    else list.setAttribute('aria-busy', 'true');
    setText(document.getElementById('abWorksCount'), bt('packets.count', '共 {count} 个', {count: model.itemPage.total}));
    setPacketPager(document.getElementById('abWorksPager'), model.itemPage);
}

// 下载包操作只给出所选下载包当前状态能产生效果的动作，最可能的下一步使用主按钮；
// 已完成与已取消的下载包只保留更多菜单里的导出、打包与删除。
function packetActionPlan(packet) {
    const idle = !packetActive(packet);
    const open = idle && !['COMPLETED', 'CANCELLED', 'CANDIDATE'].includes(packet.state);
    const bind = packet.group ? packet.needsCredentials === true : open && packet.code === 'batch.credentials-required';
    // 这些原因下原样继续会再次失败，需要重新添加或缩小来源范围。
    const stuck = PACKET_STUCK_CODES.has(packet.code);
    const retry = packet.group ? packet.retryableFailed > 0 : open && !bind && packet.failed > 0;
    // 组状态和首个原因可能来自其他成员。继续操作只作用于可恢复的成员。
    const resume = packet.group ? packet.canResume === true : open && !bind && !stuck && packet.state !== 'QUEUED'
        && (packet.canResume ?? (packet.state !== 'FAILED' || packet.pending > 0));
    return {
        pause: ['QUEUED', 'RUNNING'].includes(packet.state),
        cancel: ['QUEUED', 'RUNNING', 'PAUSING'].includes(packet.state) || open,
        bind: bind || packet.state === 'CANDIDATE' && packet.code === 'batch.credentials-required',
        // 整组只为缺少凭据而挂起的成员绑定凭据，其它状态没有可绑定的成员，不在菜单里提供。
        bindMenu: open && !bind && !packet.group,
        resume,
        retry,
        retryPrimary: retry && !bind && (packet.state === 'FAILED' || !resume),
        remove: idle
    };
}

function setPacketButton(button, visible, primary) {
    button.hidden = !visible;
    button.classList.toggle('ab-btn--primary', primary);
    button.classList.toggle('button-fill', primary);
    button.classList.toggle('ab-btn--ghost', !primary);
    button.classList.toggle('button-tonal', !primary);
}

function resumeStartsQueue(packet) {
    return packet?.state !== 'FAILED' || packet.code === 'schedule.work.finalizer-failed';
}

function syncPacketActions() {
    const pause = document.getElementById('abPacketPause');
    if (!pause) return;
    const actions = pause.parentElement;
    const focused = actions.contains(document.activeElement) ? document.activeElement : null;
    const packet = window.PixivBatch.packets.selectedPacket();
    const plan = packet ? packetActionPlan(packet) : {};
    setPacketButton(pause, !!plan.pause, true);
    const resume = document.getElementById('abPacketResume');
    setPacketButton(resume, !!plan.resume, !plan.retryPrimary && !plan.pause && !plan.bind);
    if (state.isPaused && resumeStartsQueue(packet)) bindAltText(resume, () => bt('packet.resume-start', '继续并开始队列'), 'title');
    else resume.removeAttribute('title');
    const retry = document.getElementById('abBtnRetry');
    setPacketButton(retry, !!plan.retry, !!plan.retryPrimary);
    if (plan.retry) bindAltText(retry.lastChild, () => {
        const current = window.PixivBatch.packets.selectedPacket();
        return bt('packet.retry-count', '重试 {count}', {count: current?.group ? current.retryableFailed : current?.failed || 0});
    });
    setPacketButton(document.getElementById('abPacketBind'), !!plan.bind, true);
    setPacketButton(document.getElementById('abPacketCancel'), !!plan.cancel, false);
    document.getElementById('abPacketBindMenu').hidden = !plan.bindMenu;
    const pack = document.getElementById('abBtnPack');
    pack.hidden = !isAdmin;
    pack.disabled = !(packet?.completedByType?.illust > 0);
    const remove = document.getElementById('abPacketDelete');
    remove.disabled = !plan.remove;
    if (packet && !plan.remove) remove.setAttribute('title', bt('packet.delete-busy', '下载包正在执行，暂停或取消后才能删除'));
    else remove.removeAttribute('title');
    if (packetActionBusy) actions.setAttribute('aria-busy', 'true');
    else actions.removeAttribute('aria-busy');
    // 状态变化隐藏了刚操作的按钮时，把焦点交给下一步的主按钮，避免焦点落回页面顶部。
    if (focused && focused.hidden) {
        const next = Array.from(actions.children).find(node => node.tagName === 'BUTTON' && !node.hidden && !node.disabled);
        (next || actions.querySelector('summary')).focus();
    }
}

async function runPacketAction(button, action, confirmation) {
    const packets = window.PixivBatch.packets;
    const packet = packets.selectedPacket();
    if (!packet || packetActionBusy) return;
    const merged = state.settings?.mergeAutoPackets !== false;
    packetActionBusy = true;
    syncPacketActions();
    try {
        if (confirmation) {
            const ask = confirmation(packet);
            if (!await abConfirm(ask.key, ask.fallback, {name: packet.name, count: packet.packetCount},
                {danger: true, confirmLabel: bt(ask.label, ask.labelFallback)})) return;
            const current = packets.selectedPacket();
            if (current?.id !== packet.id || !!current.group !== !!packet.group || current.packetCount !== packet.packetCount
                    || current.memberSnapshot !== packet.memberSnapshot || current.candidateRevision !== packet.candidateRevision
                    || (current.state === 'CANDIDATE') !== (packet.state === 'CANDIDATE')
                    || current.run !== packet.run || merged !== (state.settings?.mergeAutoPackets !== false)) {
                abToast('info', bt('packet.selection-changed', '下载包或组成员已更改，请核对后重试。'));
                return;
            }
        }
        const done = await packets.command(action, null, packet);
        if (done && action === 'delete') {
            abToast('info', bt('packet.deleted', '已删除下载包「{name}」', {name: packet.name}));
        }
        if (done && state.isPaused && (action === 'retry' || action === 'resume' && resumeStartsQueue(packet))) {
            await packets.command('queue/start');
        }
    } finally {
        packetActionBusy = false;
        syncPacketActions();
    }
}

/* —— 队列条与侧栏角标 —— */
// 状态灯说明队列现在的状态，按钮只给出能改变它的操作：暂停中（收尾）与已暂停都可以继续。
// 暂停只拦住等待执行的下载包；清空或全部处理完后没有可继续的下载包，按空闲显示且不给继续。
function syncQueueBar() {
    const lamp = document.getElementById('abQueueLamp');
    if (!lamp) return;
    const paused = !!state.isPaused, busy = !!state.isRunning;
    const holding = paused && (packetModel?.queue?.waiting || 0) > 0;
    const finishing = packetModel?.queue?.activeWorks || 0;
    if (paused && busy) setPacketLamp(lamp, 'warn', finishing > 0
        ? bt('dock.queue-pausing-count', '正在暂停 {count}', {count: finishing}) : bt('dock.queue-pausing', '正在暂停'));
    else setPacketLamp(lamp, holding ? 'idle' : busy ? 'run' : 'ok', holding ? bt('dock.queue-paused', '已暂停')
        : busy ? bt('dock.queue-running', '正在下载') : bt('dock.queue-idle', '空闲'));
    const reasonCode = holding && !busy ? packetModel?.queue?.pauseReason : null;
    const reason = document.getElementById('abQueueReason');
    reason.hidden = !reasonCode || reasonCode === 'USER';
    if (!reason.hidden) {
        const key = reasonCode.toLowerCase();
        bindAltText(reason, () => bt('dock.pause-reason.' + key, ''));
        bindAltText(reason, () => bt('dock.pause-reason.' + key + '.title', ''), 'title');
    }
    const settings = packetModel?.settings;
    const settingsNode = document.getElementById('abQueueSettings');
    const settingsText = settings ? bt('dock.queue-settings', '并发 {concurrency} · 间隔 {interval}', {
        concurrency: settings.concurrency,
        interval: settings.intervalMs >= 1000 ? packetUnit(settings.intervalMs / 1000, 'second', 'short')
            : packetUnit(settings.intervalMs, 'millisecond', 'short')
    }) : '';
    setText(settingsNode, settingsText);
    // 窄宽度下设置摘要按省略号截断，提示保留完整文字。
    if (settingsNode.title !== settingsText) settingsNode.title = settingsText;
    const candidates = (window.PixivBatch.candidates?.count || 0) > 0;
    const start = document.getElementById('abBtnStart');
    start.hidden = !candidates;
    bindAltText(start.lastChild, () => queueCandidateWorks() > 0
        ? bt('dock.start-count', '开始 {count}', {count: queueCandidateWorks()}) : bt('dock.start', '开始'));
    setPacketButton(document.getElementById('abBtnResume'), holding, !candidates);
    setPacketButton(document.getElementById('abBtnPause'), !paused && busy, false);
}

// 角标统计已加载下载包中仍待处理的作品；还有未加载的下载包时以「+」表示下限。
function syncPacketBadge(model) {
    const badge = document.getElementById('abDockBadge');
    if (!badge) return;
    let open = model.queue?.candidateWorks || 0, listed = 0;
    for (const packet of model.packets) {
        if (packet.state !== 'CANDIDATE') open += packet.pending + packet.active;
        if (!model.packetPage.merged || packet.state !== 'CANDIDATE') listed++;
    }
    const partial = model.packetPage.offset > 0 || listed < model.packetPage.total;
    const text = open + (partial ? '+' : '');
    setText(badge, text);
    badge.hidden = open === 0 && !partial;
}

function renderPacketView(model) {
    packetModel = model;
    syncPacketBadge(model);
    syncQueueBar();
    const workspace = document.getElementById('abPackets');
    if (!workspace) return;
    const empty = model.loaded && !model.packets.length;
    workspace.hidden = empty || !model.loaded;
    document.getElementById('abPacketsEmpty').hidden = !empty;
    document.getElementById('abPacketsLoading').hidden = model.loaded;
    renderPacketList(model);
    renderPacketDetail(model);
    syncPacketActions();
    updateStats();
    // 作品行的可用操作取决于所选下载包的状态；切换下载包或状态变化时整页重算一次（每页最多 50 行）。
    const scope = model.selected ? model.selected.id + ':' + model.selected.state : '';
    if (scope !== packetRowsScope) {
        packetRowsScope = scope;
        renderQueue();
    }
}

window.PixivBatch.packets.setView(renderPacketView);
window.PixivBatchAlt.packets = {buildQueueBar, buildPacketWorkspace, renderPacketView, syncPacketActions, syncQueueBar,
    syncPacketLine};
