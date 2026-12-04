'use strict';
/* ============================================================
   alt-packets — 新版下载页的下载包工作区
   队列条（全局开始 / 暂停）、下载包列表（逐包状态与进度）和所选下载包详情
   （原因说明、当前可用操作、分项统计与作品分页）。数据、命令与分页由共享的
   packet-queue.js 持有，本文件只负责新版视图：节点首次构建后复用，刷新只改
   文字、属性与显隐；语言切换经 renderPanel 重算。
   ============================================================ */
const PACKET_REASON_CODES = new Set(['batch.work-failed', 'batch.work.capacity-exceeded', 'batch.discovery-incomplete',
    'batch.credentials-required', 'batch.account-changed', 'batch.execution-failed', 'batch.dispatch-failed',
    'batch.operation-failed', 'schedule.error.source-publication-changed',
    'schedule.error.execution-capability-unavailable', 'schedule.error.definition-invalid', 'auth.program.forbidden']);
const PACKET_STUCK_CODES = new Set(['schedule.error.source-publication-changed', 'schedule.error.definition-invalid',
    'batch.work.capacity-exceeded']);
const PACKET_LAMPS = {run: 'blue', ok: 'green', warn: 'yellow', danger: 'red', idle: 'gray'};
const PACKET_SEGMENTS = [['completed', 'ok'], ['skipped', 'skip'], ['failed', 'fail'], ['active', 'run']];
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

function packetCreatedText(packet) {
    const time = new Date(packet.createdTime);
    if (!Number.isFinite(time.getTime())) return '';
    try {
        return time.toLocaleString(uiLang() || undefined, {month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit'});
    } catch (e) {
        return time.toLocaleString();
    }
}

function packetSubmissionText(packet) {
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
        text ||= bt('packet.reason.unknown', '下载包需要处理后才能继续。');
    }
    const hint = packet.state === 'RETRY_LATER' && packet.retryAfterMillis > 0
        ? bt('packet.retry-after', '来源建议等待约 {duration} 后再继续。', {duration: packetDuration(packet.retryAfterMillis)})
        : '';
    if (!text && packet.state === 'RETRY_LATER') text = bt('packet.reason.retry-later', '来源暂时不可用。');
    if (!text && packet.state === 'CANDIDATE') text = bt('packets.empty.hint');
    return {text, hint, tone: packet.state === 'FAILED' ? 'danger'
        : packet.state === 'SUSPENDED' || packet.state === 'RETRY_LATER' ? 'warn' : 'info'};
}

function setText(node, text) {
    if (node.textContent !== text) node.textContent = text;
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

function packetProcessed(packet) {
    return packet.completed + packet.skipped + packet.failed;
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
    bindAltText(summary, () => bt(labelKey, fallback), 'aria-label');
    const menu = el('div', 'ab-schedule-menu');
    items.forEach(item => menu.appendChild(item));
    more.append(summary, menu);
    return more;
}

function packetActionButton(id, icon, labelKey, fallback, onClick) {
    const button = el('button', 'ab-btn ab-btn--ghost ab-btn--sm');
    button.type = 'button';
    button.id = id;
    button.append(abIconEl(icon), el('span', '', () => bt(labelKey, fallback)));
    button.addEventListener('click', () => onClick(button));
    return button;
}

function buildQueueBar() {
    const bar = el('div', 'ab-queue-bar');
    const info = el('div', 'ab-queue-info');
    const settings = el('span', 'ab-queue-settings');
    settings.id = 'abQueueSettings';
    info.append(packetLamp('abQueueLamp'), settings);
    const actions = el('div', 'ab-queue-actions');
    const start = el('button', 'ab-btn ab-btn--primary ab-btn--sm');
    start.id = 'abBtnStart';
    start.type = 'button';
    start.append(abIconEl('play'), el('span', '', () => bt('dock.start', '开始下载')));
    start.addEventListener('click', handleStart);
    const pause = el('button', 'ab-btn ab-btn--ghost ab-btn--sm');
    pause.id = 'abBtnPause';
    pause.type = 'button';
    pause.append(abIconEl('pause'), el('span', '', () => bt('dock.pause', '暂停下载')));
    pause.addEventListener('click', handlePause);
    actions.append(start, pause, packetMoreMenu('queue-actions', 'dock.more', '更多队列操作', [
        packetMenuItem('refresh', 'candidate.retry-all', '重试所有包中的失败作品', () => window.PixivBatch.packets.command('queue/retry')),
        packetMenuItem('trash', 'candidate.clear', '清空候选包', async () => {
            if (await abConfirm('candidate.confirm-clear')) await window.PixivBatch.packets.command('queue/clear-candidates');
        }, true),
        packetMenuItem('trash', 'packet.clear-all', '清空所有下载包', async button => {
            if (button.disabled) return;
            button.disabled = true;
            try {
                if (await abConfirm('packet.confirm-clear-all', undefined, undefined, {danger: true, confirmLabel: bt('packet.clear-all')}))
                    await window.PixivBatch.packets.command('queue/clear-submitted');
            } finally { button.disabled = false; }
        }, true)
    ]));
    const status = el('p', 'ab-dock-status');
    status.id = 'abDockStatus';
    status.setAttribute('role', 'status');
    bar.append(info, actions, status);
    return bar;
}

function buildPacketWorkspace(stats, current, list) {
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
    paneHead.append(paneTitle, paneCount);
    const packetList = el('ul', 'ab-packet-list');
    packetList.id = 'abPacketList';
    const packetPager = packetPagerBar('packet');
    packetPager.id = 'abPacketPager';
    pane.append(paneHead, packetList, packetPager);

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
    sub.append(packetLamp('abPacketLamp'), source, created);
    heading.append(name, sub);
    const actions = el('div', 'ab-packet-actions');
    actions.append(
        packetActionButton('abPacketPause', 'pause', 'button.pause', '暂停', button => runPacketAction(button, 'pause')),
        packetActionButton('abPacketResume', 'play', 'button.resume', '继续', button => runPacketAction(button, 'resume')),
        packetActionButton('abBtnRetry', 'refresh', 'queue.retry-failed', '重试失败', button => runPacketAction(button, 'retry')),
        packetActionButton('abPacketBind', 'key', 'packet.credentials', '使用当前凭据',
            button => runPacketAction(button, 'credentials')),
        packetActionButton('abPacketCancel', 'stop', 'packet.cancel', '取消', button => runPacketAction(button, 'cancel', {
            key: 'packet.confirm-cancel', fallback: '取消下载包「{name}」？未完成的作品会停止下载，已下载的文件保留。',
            label: 'packet.cancel', labelFallback: '取消'
        })),
        packetMoreMenu('packet-actions', 'packet.more', '更多下载包操作', [
            Object.assign(packetMenuItem('key', 'packet.credentials', '使用当前凭据',
                button => runPacketAction(button, 'credentials')), {id: 'abPacketBindMenu'}),
            packetMenuItem('file-text', 'queue.export-all', '导出全部', handleExport),
            packetMenuItem('file-text', 'queue.export-undownloaded', '导出未下载', handleExportFailed),
            Object.assign(packetMenuItem('box', 'queue.pack-done', '打包已完成', triggerAdminPack), {id: 'abBtnPack'}),
            Object.assign(packetMenuItem('trash', 'packet.delete', '删除下载包', button => runPacketAction(button, 'delete', {
                key: 'packet.confirm-delete', fallback: '删除下载包「{name}」？只移除队列记录，已下载的文件保留。',
                label: 'packet.delete', labelFallback: '删除下载包'
            }), true), {id: 'abPacketDelete'})
        ])
    );
    head.append(heading, actions);

    const progress = el('div', 'ab-packet-progress');
    const bar = packetBar(true);
    bar.id = 'abPacketBar';
    bar.setAttribute('role', 'progressbar');
    bar.setAttribute('aria-valuemin', '0');
    bar.setAttribute('aria-valuemax', '100');
    bar.setAttribute('aria-labelledby', 'abPacketProgressText');
    const progressText = el('span', 'ab-packet-progress-text');
    progressText.id = 'abPacketProgressText';
    progress.append(progressText, bar, stats);

    const banner = el('div', 'ab-packet-banner');
    banner.id = 'abPacketBanner';
    banner.hidden = true;
    banner.append(abIconEl('alert'), el('p', 'ab-packet-banner-text'), el('p', 'ab-packet-banner-hint'));

    const worksHead = el('div', 'ab-works-head');
    const worksCount = el('span', 'ab-works-count');
    worksCount.id = 'abWorksCount';
    worksHead.append(el('h3', 'ab-works-title', () => bt('packets.works', '作品')), worksCount);
    const worksPager = packetPagerBar('item');
    worksPager.id = 'abWorksPager';

    detail.append(head, banner, progress, current, worksHead, list, worksPager);
    workspace.append(pane, detail);

    const wrap = el('div', 'ab-packets-wrap');
    wrap.append(loading, empty, workspace);
    return wrap;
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
    setText(meta.children[2], [packetCreatedText(packet), packetSubmissionText(packet)].filter(Boolean).join(' · '));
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
    setText(document.getElementById('abPacketCount'), bt('packets.count', '共 {count} 个', {count: model.packetPage.total}));
    setPacketPager(document.getElementById('abPacketPager'), model.packetPage);
}

/* —— 所选下载包详情 —— */
function renderPacketDetail(model) {
    const packet = model.selected;
    if (!packet) return;
    setText(document.getElementById('abPacketName'), packet.name);
    setPacketLamp(document.getElementById('abPacketLamp'), packetTone(packet), packetStateText(packet));
    const source = document.getElementById('abPacketSource');
    setText(source, [packetSourceText(packet), packetSubmissionText(packet)].filter(Boolean).join(' · '));
    source.hidden = !source.textContent;
    setText(document.getElementById('abPacketCreated'),
        bt('packets.created', '添加于 {time}', {time: packetCreatedText(packet)}));

    const processed = packetProcessed(packet);
    const percent = packet.total > 0 ? Math.floor(processed / packet.total * 100) : 0;
    setText(document.getElementById('abPacketProgressText'),
        bt('packets.processed', '已处理 {done} / {total}', {done: processed, total: packet.total}));
    const bar = document.getElementById('abPacketBar');
    setPacketBar(bar, packet);
    if (bar.getAttribute('aria-valuenow') !== String(percent)) bar.setAttribute('aria-valuenow', String(percent));

    const reason = packetReason(packet);
    const banner = document.getElementById('abPacketBanner');
    banner.hidden = !reason.text && !reason.hint;
    if (banner.dataset.tone !== reason.tone) banner.dataset.tone = reason.tone;
    setText(banner.children[1], reason.text);
    setText(banner.children[2], reason.hint);
    banner.children[2].hidden = !reason.hint;

    // 当前卡只在下载包正在执行时出现；空闲时它只会显示「无」。
    const current = document.getElementById('abCurrentCard');
    current.hidden = !packetActive(packet);

    const rowsShowPacket = !state.queue.length || state.queue[0].packetId === packet.id;
    const list = document.getElementById('abQueueList');
    if (rowsShowPacket) list.removeAttribute('aria-busy');
    else list.setAttribute('aria-busy', 'true');
    setText(document.getElementById('abWorksCount'), bt('packets.count', '共 {count} 个', {count: model.itemPage.total}));
    setPacketPager(document.getElementById('abWorksPager'), model.itemPage);
}

// 下载包操作只给出所选下载包当前状态能执行的动作，最可能的下一步使用主按钮。
function packetActionPlan(packet) {
    const idle = !packetActive(packet);
    const open = idle && packet.state !== 'COMPLETED' && packet.state !== 'CANDIDATE';
    const bind = open && packet.code === 'batch.credentials-required';
    const retryFirst = open && packet.state === 'FAILED' && packet.failed > 0;
    // 这些原因下原样继续会再次失败，需要重新添加或缩小来源范围。
    const stuck = PACKET_STUCK_CODES.has(packet.code);
    return {
        pause: ['QUEUED', 'RUNNING', 'PAUSING'].includes(packet.state),
        pauseDisabled: packet.state === 'PAUSING',
        cancel: ['QUEUED', 'RUNNING', 'PAUSING', 'PAUSED'].includes(packet.state),
        bind: bind || packet.state === 'CANDIDATE' && packet.code === 'batch.credentials-required',
        bindMenu: open && !bind,
        resume: open && !bind && !stuck && packet.state !== 'QUEUED',
        retry: open && !bind && packet.failed > 0,
        retryPrimary: retryFirst,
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

function syncPacketActions() {
    const pause = document.getElementById('abPacketPause');
    if (!pause) return;
    const actions = pause.parentElement;
    const focused = actions.contains(document.activeElement) ? document.activeElement : null;
    const packet = window.PixivBatch.packets.selectedPacket();
    const plan = packet ? packetActionPlan(packet) : {};
    setPacketButton(pause, !!plan.pause, true);
    pause.disabled = !!plan.pauseDisabled;
    setPacketButton(document.getElementById('abPacketResume'), !!plan.resume, !plan.retryPrimary);
    setPacketButton(document.getElementById('abBtnRetry'), !!plan.retry, !!plan.retryPrimary);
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

async function runPacketAction(button, action, confirm) {
    const packets = window.PixivBatch.packets;
    const packet = packets.selectedPacket();
    if (!packet || packetActionBusy) return;
    if (confirm && !await abConfirm(confirm.key, confirm.fallback, {name: packet.name},
        {danger: true, confirmLabel: bt(confirm.label, confirm.labelFallback)})) return;
    if (packets.selectedPacket()?.id !== packet.id || packetActionBusy) return;
    packetActionBusy = true;
    syncPacketActions();
    try {
        if (await packets.command(action) && action === 'delete') {
            abToast('info', bt('packet.deleted', '已删除下载包「{name}」', {name: packet.name}));
        }
    } finally {
        packetActionBusy = false;
        syncPacketActions();
    }
}

/* —— 队列条与侧栏角标 —— */
function syncQueueBar() {
    const lamp = document.getElementById('abQueueLamp');
    if (!lamp) return;
    const busy = state.isRunning;
    setPacketLamp(lamp, state.isPaused ? 'idle' : busy ? 'run' : 'ok', state.isPaused ? bt('dock.queue-paused', '已暂停')
        : busy ? bt('dock.queue-running', '正在下载') : bt('dock.queue-idle', '空闲'));
    const settings = packetModel?.settings;
    setText(document.getElementById('abQueueSettings'), settings ? bt('dock.queue-settings', '最大并发 {concurrency} · 作品间隔 {interval}', {
        concurrency: settings.concurrency,
        interval: settings.intervalMs >= 1000 ? packetUnit(settings.intervalMs / 1000, 'second', 'short')
            : packetUnit(settings.intervalMs, 'millisecond', 'short')
    }) : '');
}

// 角标统计已加载下载包中仍待处理的作品；还有未加载的下载包时以「+」表示下限。
function syncPacketBadge(model) {
    const badge = document.getElementById('abDockBadge');
    if (!badge) return;
    const open = model.packets.reduce((sum, packet) => sum + (packet.state === 'CANDIDATE' ? packet.total : packet.pending + packet.active), 0);
    const partial = model.packetPage.offset > 0 || model.packets.length < model.packetPage.total;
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
    // 作品行的可用操作取决于所选下载包是否空闲；切换下载包或空闲状态变化时整页重算一次（每页最多 50 行）。
    const scope = model.selected ? model.selected.id + ':' + packetActive(model.selected) : '';
    if (scope !== packetRowsScope) {
        packetRowsScope = scope;
        renderQueue();
    }
}

window.PixivBatch.packets.setView(renderPacketView);
window.PixivBatchAlt.packets = {buildQueueBar, buildPacketWorkspace, renderPacketView, syncPacketActions, syncQueueBar};
