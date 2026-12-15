'use strict';

const {test} = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const {MiniElement} = require('./workbench-test-dom');
const rootPath = resolve(__dirname, '../../main/resources/static/pixiv-batch-alt');
const escape = value => String(value ?? '').replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;');

class Element extends MiniElement {
    set href(value) { this.setAttribute('href', value); }
    get href() { return this.getAttribute('href'); }
    replaceChildren(...children) {
        this.children.slice().forEach(child => this.removeChild(child));
        this._html = '';
        children.forEach(child => this.appendChild(child));
    }
    append(...children) { children.forEach(child => this.appendChild(child)); }
    prepend(child) { this.insertBefore(child, this.children[0]); }
    get innerHTML() { return this._html || this.children.map(child => child.outerHTML || escape(child.textContent)).join(''); }
    set innerHTML(value) { this.replaceChildren(); this._html = value; }
    get outerHTML() {
        const attrs = Object.entries(this.attributes).map(([k, v]) => ` ${k}="${escape(v)}"`).join('');
        return `<${this.tagName.toLowerCase()}${attrs}>${this.innerHTML || escape(this.textContent)}</${this.tagName.toLowerCase()}>`;
    }
}

function setup() {
    const nodes = new Map(), storage = new Map(), listeners = new Map(), frames = new Map();
    let snapshot = {items: []}, frameId = 0;
    const document = {
        getElementById: id => nodes.get(id) || null, addEventListener() {},
        createElement: tag => new Element(tag),
        createElementNS: (_namespace, tag) => new Element(tag),
        createTextNode: text => ({textContent: String(text), outerHTML: escape(text), children: [], matches: () => false}),
        querySelectorAll: () => []
    };
    const runtime = {
        get: () => null,
        queueKey: (type, id) => JSON.stringify([type, id]),
        scheduledQueueItem: (type, item) => ({rawTitle: item.title || item.presentation?.title,
            canonicalUrl: 'https://example.test/' + encodeURIComponent(item.workId),
            source: 'schedule', typeData: {owner: type}}),
        supportsScheduledSse: () => true,
        queueTags: () => [], dataSourceForItem: () => ({label: 'Fixture'}), canCancel: () => true,
        queueLiveStatus: item => item.liveStatus
            ? {label: 'Owner phase', message: item.liveStatus.phase, tone: 'info'} : null,
        manifestDescriptor: () => ({i18nNamespace: 'fixture'})
    };
    const c = vm.createContext({AbortController, console, document, Map, Set, Promise, URLSearchParams,
        setTimeout, clearTimeout, setInterval: () => 1, clearInterval() {},
        requestAnimationFrame: fn => { const id = ++frameId; frames.set(id, fn); return id; },
        cancelAnimationFrame: id => frames.delete(id)});
    c.window = c;
    c.PixivBatchAlt = {queue: {}, schedule: {}};
    c.PixivBatch = {queueTypes: runtime};
    for (const file of ['../pixiv-batch/queue-display.js', 'alt-core.js', '../pixiv-batch/batch-download-defaults.js', '../pixiv-batch/batch-pagination.js', '../pixiv-batch/state-storage.js', 'alt-state.js', 'alt-queue-model.js', 'alt-queue.js', 'alt-engine-stream.js', 'alt-schedule.js', 'alt-schedule-actions.js', 'alt-schedule-editor.js']) {
        vm.runInContext(readFileSync(resolve(rootPath, file), 'utf8'), c, {filename: file});
    }
    vm.runInContext(readFileSync(resolve(rootPath, '../pixiv-batch/batch-media-progress.js'), 'utf8'), c);
    Object.assign(c, {
        altQueueTypes: () => runtime,
        bt: (key, _fallback, vars) => [key, ...Object.entries(vars || {}).map(([k, v]) => `${k}=${v}`)].join(' '),
        storeGet: key => storage.get(key), storeSet: (key, value) => storage.set(key, value),
        storeRemove: key => storage.delete(key),
        fetch: async () => ({ok: true, json: async () => snapshot}),
        fmtScheduleTime: () => '12:00', formatBytes: bytes => String(bytes) + ' B',
        formatDurationMs: ms => String(ms), computeCurrentCardHtml: () => '<div>Current work</div>',
        abIconEl: () => new Element('span'), errorBox: message => {
            const node = new Element('aside'); node.textContent = message; return node;
        },
        queueDataSourceText: () => 'Fixture',
        ensureSharedSSE() {},
        addSSEListener(id, fn) { const set = listeners.get(id) || new Set(); set.add(fn); listeners.set(id, set); },
        removeSSEListener(id, fn) { listeners.get(id)?.delete(fn); }
    });
    const task = {id: 1, runState: 'RUNNING', lastRunTime: 42, sourceType: 'source'};
    nodes.set('abScheduleQueue-1', new Element('div'));
    c.run = code => vm.runInContext(code, c);
    c.task = task;
    c.run("state.mode='schedule'; scheduleState.tasks=[task]; scheduleState.expandedQueues.add(1)");
    return {c, task, nodes, storage, listeners, frames, runtime,
        setSnapshot: value => { snapshot = value; },
        flush: () => { const pending = Array.from(frames.values()); frames.clear(); pending.forEach(fn => fn()); }};
}

test('计划详情复用只读队列行、类型展示、图片与动图进度和完整统计', async () => {
    const h = setup();
    h.setSnapshot({startedTime: 1, total: 2, items: [
        {workType: 'image', workId: 'same', status: 'pending', title: '<img onerror=bad>', liveStatus: {phase: 'translating'}},
        {workType: 'text', workId: 'same', status: 'downloaded', title: 'Text'}
    ]});
    await h.c.loadScheduleQueue(h.task);
    const data = h.c.run('altScheduleQueues.get(1).data');
    assert.equal(data.items[0].typeData.owner, 'image');
    const model = h.c.scheduleQueueDetailModel(data);
    assert.match(h.nodes.get('abScheduleQueue-1').querySelector('.ab-queue-item').outerHTML, /&lt;img onerror=bad&gt;/);
    assert.match(h.nodes.get('abScheduleQueue-1').querySelector('.ab-queue-item').outerHTML, /Owner phase/);
    assert.doesNotMatch(h.nodes.get('abScheduleQueue-1').querySelector('.ab-queue-item').outerHTML, /<button/);
    assert.match(h.nodes.get('abScheduleQueue-1').querySelector('.ab-queue-item').outerHTML, /https:\/\/example.test\/same/);
    assert.equal(new Set(model.rows.map(row => row.queueKey)).size, 2);
    assert.deepEqual(model.statsText.split(' ').sort(),
        ['status.stats', 'pending=1', 'success=1', 'failed=0', 'active=0', 'skipped=0'].sort());
    const persistent = JSON.parse(h.storage.get('pixiv_schedule_queue_1'));
    assert.equal(persistent.items[0].liveStatus, null);
});

test('SSE 使用复合身份，合批刷新，并保留后续快照前的逐图进度', async () => {
    const h = setup();
    h.setSnapshot({startedTime: 1, items: [
        {workType: 'image', workId: 'same', status: 'pending', title: 'Image'},
        {workType: 'text', workId: 'same', status: 'pending', title: 'Text'}
    ]});
    await h.c.loadScheduleQueue(h.task);
    const send = event => Array.from(h.listeners.get('same')).forEach(fn => fn(event));
    send({totalImages: 5, downloadedCount: 1});
    assert.equal(h.c.run('altScheduleQueues.get(1).data.items[0].status'), 'pending', '无类型的歧义事件不串写');
    send({workType: 'image', totalImages: 5, downloadedCount: 1, imageProgress: {progress: 20},
        overallPercent: 46, stepProgress: {label: 'FFmpeg', unit: 'COUNT', completed: 30, total: 100},
        ugoiraProgress: {phase: 'ffmpeg', ffmpegProgress: 30}});
    send({workType: 'image', totalImages: 5, downloadedCount: 2});
    assert.equal(h.frames.size, 1);
    h.flush();
    assert.equal(h.c.run('altScheduleQueues.get(1).data.items[0].downloadedCount'), 2);
    assert.equal(h.c.run('altScheduleQueues.get(1).data.items[1].status'), 'pending');
    await h.c.loadScheduleQueue(h.task, true);
    const model = h.c.scheduleQueueDetailModel(h.c.run('altScheduleQueues.get(1).data'));
    assert.match(h.nodes.get('abScheduleQueue-1').querySelector('.ab-queue-item').outerHTML, /46%/);
    assert.match(h.nodes.get('abScheduleQueue-1').querySelector('.ab-queue-item').outerHTML, /FFmpeg/);
    assert.match(h.nodes.get('abScheduleQueue-1').querySelector('.ab-round-current').innerHTML, /Current work/);
    h.c.run('scheduleState.expandedQueues.clear()');
    h.c.startScheduleQueuePolling();
    assert.equal(h.listeners.get('same').size, 0);
    assert.equal(h.frames.size, 0);
});

test('后端丢失队列时保留缓存，完成时间变化且无法确认轮次时清空', async () => {
    const h = setup();
    h.setSnapshot({startedTime: 1, items: [{workType: 'image', workId: '1', status: 'downloaded', title: 'Cached'}]});
    await h.c.loadScheduleQueue(h.task);
    h.c.run('altScheduleQueues.clear()');
    h.setSnapshot({startedTime: null, items: []});
    await h.c.loadScheduleQueue(h.task);
    assert.equal(h.c.run('altScheduleQueues.get(1).data.items[0].rawTitle'), 'Cached');
    h.task.lastRunTime = 43;
    await h.c.loadScheduleQueue(h.task);
    assert.equal(h.c.run('altScheduleQueues.get(1).data.items.length'), 0);
});

test('同轮刷新保留已识别的进度位置，持久缓存不保存展示位置，换轮重新识别', async () => {
    const h = setup();
    h.setSnapshot({startedTime: 1, items: [{workType: 'image', workId: '1', status: 'pending'}]});
    await h.c.loadScheduleQueue(h.task);
    for (const fn of h.listeners.get('1')) fn({totalImages: 1, downloadedCount: 0,
        stepProgress: {label: 'ZIP', completed: 1, total: 5, unit: 'BYTES'}, ugoiraProgress: {phase: 'zip', zipProgress: 20}});
    h.flush();
    let item = h.c.run('altScheduleQueues.get(1).data.items[0]');
    assert.equal(h.c.queueProgressSnapshot(item).progressSlots.length, 2);
    h.setSnapshot({startedTime: 1, items: [{workType: 'image', workId: '1', status: 'downloaded'}]});
    await h.c.loadScheduleQueue(h.task, true);
    item = h.c.run('altScheduleQueues.get(1).data.items[0]');
    assert.equal(h.c.queueProgressSnapshot(item).progressSlots.length, 2);
    assert.equal(item.ugoiraProgress, null);
    assert.doesNotMatch(h.storage.get('pixiv_schedule_queue_1'), /progressSlots|stepProgress|overallPercent/);
    h.setSnapshot({startedTime: 2, items: [{workType: 'image', workId: '1', status: 'pending'}]});
    await h.c.loadScheduleQueue(h.task);
    item = h.c.run('altScheduleQueues.get(1).data.items[0]');
    assert.equal(h.c.queueProgressSnapshot(item).progressSlots.length, 0);
});

test('普通队列保留操作，计划行禁止触发普通队列的取消和移除', () => {
    const h = setup();
    const actions = row => row.querySelectorAll('button').map(button => button.dataset.action).join();
    const selected = {id: 'p', state: 'RUNNING'};
    h.c.PixivBatch.packets = {selectedPacket: () => selected, rowPacket: () => selected, workMessage: () => ''};
    const item = {id: '42', kind: 'image', status: 'pending', rawStatus: 'pending', title: 'Work', packetId: 'p'};
    assert.equal(actions(h.c.queueItemRow(item)), 'pause,cancel');
    assert.equal(h.c.queueItemRow(item, {readOnly: true}).querySelectorAll('button').length, 0);
    // 已开始的作品只能取消；暂停只对尚未开始的作品提供。
    Object.assign(item, {status: 'downloading', rawStatus: 'running'});
    assert.equal(actions(h.c.queueItemRow(item)), 'cancel');
    assert.equal(h.c.queueItemRow(item, {readOnly: true}).querySelectorAll('button').length, 0);
});

test('小说的正文、内嵌图片和封面共用子进度条，计划行保留插件状态', () => {
    const h = setup();
    for (const [field, label] of [['novelText', 'novel-text'], ['novelCover', 'novel-cover'], ['novelEmbedded', 'novel-images']]) {
        const row = h.c.queueItemRow({id: 'n1', kind: 'novel', status: 'downloading', title: 'Novel',
            totalImages: 1, downloadedCount: 0, stepProgress: {label, unit: 'COUNT', completed: 1, total: 4}, [field]: {done: 1, total: 4},
            liveStatus: {phase: 'TRANSLATING'}}, {readOnly: true});
        assert.equal(row.querySelectorAll('[role="progressbar"]').length, 2);
        assert.match(row.outerHTML, new RegExp(label));
        assert.match(row.outerHTML, /TRANSLATING/);
    }
});

test('来源贡献凭证策略分组，确认和数值提示后按 owner 身份执行', async () => {
    const h = setup(), calls = [], toasts = [];
    const group = {sourceType: 'fixture-source', identityKey: 'fixture:account',
        identity: {owner: 'fixture-owner', accountKey: 'account'}, title: 'Policy', description: 'Description',
        actions: [{actionId: 'defer', label: 'Defer', tone: 'danger', confirmMessage: 'Confirm',
            prompt: {message: 'Minutes', inputType: 'number', parameterName: 'minutes', min: 60, defaultValue: '60'}}]};
    let groups = [group];
    h.c.altScheduleSources = () => ({
        credentialPolicyGroups: () => groups,
        applyCredentialPolicyAction: async (...args) => { calls.push(args); return {ok: true}; }
    });
    h.c.abConfirm = async () => false;
    h.c.abPrompt = async () => '2';
    h.c.abToast = (...args) => toasts.push(args);
    h.c.loadScheduleTasks = async () => {};
    const host = new Element('div');
    h.c.renderScheduleCredentialPolicyBanners(host);
    const button = host.querySelector('button');
    assert.equal(button.textContent, 'Defer');
    h.c.renderScheduleCredentialPolicyBanners(host);
    assert.equal(host.querySelector('button'), button, '刷新保留按钮与键盘焦点');
    await h.c.applyScheduleCredentialPolicyAction(group, group.actions[0], button);
    assert.equal(calls.length, 0);
    h.c.abConfirm = async () => true;
    await h.c.applyScheduleCredentialPolicyAction(group, group.actions[0], button);
    assert.equal(calls[0][0], 'fixture-source');
    assert.equal(calls[0][1].identity.owner, 'fixture-owner');
    assert.equal(calls[0][1].parameters.minutes, 60);
    assert.equal(toasts[0][0], 'success');
    groups = [];
    h.c.renderScheduleCredentialPolicyBanners(host);
    assert.equal(host.children.length, 0, '来源撤回时动作一并移除');
});

test('待重试原因按来源解析详细机器码，忙碌任务不能清除', async () => {
    const h = setup(), bodyCalls = [];
    h.c.localizeScheduleMachineCode = (code, source) => source === 'source' && code === 'fixture.failure' ? 'Localized failure' : null;
    assert.equal(h.c.schedulePendingReasonText({reasonDetailJson: '{"reason":"fixture.failure"}'}, 'source'), 'Localized failure');
    assert.equal(h.c.schedulePendingReasonText({reasonDetailJson: '<secret>', reasonCode: 'fixture.failure'}, 'source'), 'schedule.pending.reason-unavailable');
    h.c.openModal = options => bodyCalls.push(options.body);
    h.c.summaryJoin = list => list.filter(Boolean).join(' · ');
    h.c.scheduleKindLabel = kind => kind;
    let writes = 0;
    h.c.fetch = async (_url, options = {}) => {
        if (options.method === 'DELETE') writes++;
        return {ok: true, json: async () => [{workType: 'image', workId: 'x', attempts: 1,
            reasonDetailJson: '{"reason":"fixture.failure"}'}]};
    };
    await h.c.openSchedulePending(h.task);
    assert.match(bodyCalls[0].outerHTML, /Localized failure/);
    const button = bodyCalls[0].querySelector('button');
    assert.equal(button.disabled, true);
    button.click();
    await Promise.resolve();
    assert.equal(writes, 0);
});

test('小说实际贡献的翻译阶段在计划行显示，不推断新的下载状态', async () => {
    const h = setup();
    const file = resolve(__dirname, '../../../../pixivdownload-plugin-novel/src/main/resources/static/pixiv-novel-download/novel-queue-acquisition.js');
    const shared = {};
    h.runtime.registerSubmodule = initialize => initialize(shared);
    Object.assign(h.c, {SINGLE_IMPORT_NOVEL_SOURCE: 'single-import-novel', QUICK_PAGE_SIZE_NOVEL: 2});
    vm.runInContext(readFileSync(file, 'utf8'), h.c, {filename: file});
    const descriptor = shared.buildNovelDescriptor({type: 'novel'});
    h.runtime.supportsScheduledSse = () => descriptor.scheduledSse;
    h.runtime.queueLiveStatus = descriptor.queueLiveStatus;
    h.runtime.scheduledQueueItem = (type, item, context) => {
        assert.equal(type, 'novel');
        return descriptor.scheduledQueueItem(item, context);
    };
    h.setSnapshot({items: [{workType: 'novel', workId: '1', status: 'downloaded', title: 'Novel',
        liveStatus: {phase: 'TRANSLATING', elapsedSeconds: 12}}]});
    await h.c.loadScheduleQueue(h.task);
    const data = h.c.run('altScheduleQueues.get(1).data');
    const model = h.c.scheduleQueueDetailModel(data);
    assert.equal(data.items[0].status, 'completed');
    assert.equal(data.items[0].novelId, '1');
    assert.equal(data.items[0].rawTitle, 'Novel');
    assert.match(h.nodes.get('abScheduleQueue-1').querySelector('.ab-queue-item').outerHTML, /Novel/);
    assert.match(h.nodes.get('abScheduleQueue-1').querySelector('.ab-queue-item').outerHTML, /novel:queue\.translate\.label/);
    assert.match(h.nodes.get('abScheduleQueue-1').querySelector('.ab-queue-item').outerHTML, /novel:queue\.message\.translating sec=12/);
    assert.equal(h.listeners.size, 0);
});


test('计划媒体状态显示等待格式并正确区分失败和取消', async () => {
    const h = setup();
    h.setSnapshot({startedTime: 1, items: [{workType: 'image', workId: '123', status: 'pending'}]});
    await h.c.loadScheduleQueue(h.task);
    const send = data => Array.from(h.listeners.get('123')).forEach(fn => fn(data));
    send({downloadedCount: 0, stepProgress: {label: 'queue.media.waiting', detail: 'PNG · 1/2', total: 0}, imageProgress: {phase: 'ffmpeg-waiting', outputFormat: 'png', outputIndex: 1, outputCount: 2}});
    h.flush();
    const data = h.c.run('altScheduleQueues.get(1).data');
    assert.match(h.nodes.get('abScheduleQueue-1').querySelector('.ab-queue-item').outerHTML, /queue\.media\.waiting.*PNG.*1\/2/);
    send({downloadedCount: 0, stepProgress: null, imageProgress: null});
    assert.equal(data.items[0].imageProgress, null);
    send({completed: true, failed: true});
    assert.equal(data.items[0].status, 'failed');
    send({completed: true, cancelled: true});
    assert.equal(data.items[0].status, 'paused');
    assert.equal(data.items[0].rawStatus, 'cancelled');
});


test('计划下载从实时元数据补齐标题和标签，同轮快照保留、换轮清空', async () => {
    const h = setup();
    Object.assign(h.runtime, await require('./scheduled-metadata-test-support').metadataRuntime());
    const raw = {workType: 'illust', workId: '123', status: 'pending', title: null, presentationAttributes: {}};
    h.setSnapshot({startedTime: 1, items: [raw]});
    await h.c.loadScheduleQueue(h.task);
    const send = event => [...h.listeners.get('123')].forEach(fn => fn(event));
    send({title: '<b>作品标题</b>', presentationAttributes: {xRestrict: '1', ai: 'true', illustType: '1'},
        totalImages: 90, downloadedCount: 43});
    send({totalImages: 90, downloadedCount: 44});
    await h.c.loadScheduleQueue(h.task, true);
    const item = h.c.run('altScheduleQueues.get(1).data.items[0]');
    assert.equal(item.rawTitle, '<b>作品标题</b>');
    assert.equal(item.xRestrict, 1);
    assert.equal(item.isAi, true);
    assert.equal(item.typeData.illustType, 1);
    assert.equal(item.downloadedCount, 44);
    const card = h.c.buildCurrentCardContent(h.c.localizedScheduleQueueItem(item)).outerHTML;
    assert.match(card, /&lt;b&gt;作品标题&lt;\/b&gt;/);
    assert.match(card, /R-18/);
    assert.match(card, /漫画/);
    assert.match(card, /AI/);
    assert.doesNotMatch(card, /<b>/);
    assert.equal(h.c.scheduleQueueCached(h.task).items[0].rawTitle, item.rawTitle);
    h.setSnapshot({startedTime: 2, items: [raw]});
    await h.c.loadScheduleQueue(h.task, true);
    const fresh = h.c.run('altScheduleQueues.get(1).data.items[0]');
    assert.equal(fresh.rawTitle, null);
    assert.equal(fresh.xRestrict, null);
    assert.equal(fresh.isAi, false);
    assert.equal(fresh.typeData.illustType, undefined);
});

for (const [outcome, status] of [['ERROR', 'failed'], ['CANCELLED', 'paused']]) {
    test(`同轮 ${outcome} 结束保留实时元数据，下一轮清空且旧监听不能回写`, async () => {
        const h = setup();
        Object.assign(h.runtime, await require('./scheduled-metadata-test-support').metadataRuntime());
        const raw = {workType: 'illust', workId: '123', status: 'pending'};
        h.setSnapshot({startedTime: 100, items: [raw]});
        await h.c.loadScheduleQueue(h.task);
        const oldListener = [...h.listeners.get('123')][0];
        const metadata = {title: 'known title', presentationAttributes: {xRestrict: '1', ai: 'true', illustType: '1'},
            totalImages: 4, downloadedCount: 2};
        oldListener(metadata);
        h.task.runState = null;
        h.task.lastOutcome = outcome;
        h.task.lastRunTime = 150;
        h.setSnapshot({startedTime: 100, items: [{...raw, status, message: 'pixiv.illust.download-failed'}]});
        await h.c.loadScheduleQueue(h.task, true);
        const item = h.c.run('altScheduleQueues.get(1).data.items[0]');
        assert.equal(item.rawTitle, 'known title');
        assert.equal(item.xRestrict, 1);
        assert.equal(item.isAi, true);
        assert.equal(item.typeData.illustType, 1);
        assert.equal(item.rawStatus, status);
        assert.equal(item.downloadedCount, 2);
        assert.equal(h.listeners.get('123').size, 0);
        oldListener({...metadata, title: 'late title'});
        assert.equal(h.frames.size, 0, '已解绑的监听不能再次安排刷新');
        assert.equal(item.rawTitle, 'known title');

        h.task.runState = 'RUNNING';
        h.setSnapshot({startedTime: 200, items: [raw]});
        await h.c.loadScheduleQueue(h.task, true);
        const fresh = h.c.run('altScheduleQueues.get(1).data.items[0]');
        oldListener(metadata);
        assert.equal(fresh.rawTitle, null);
        assert.equal(fresh.xRestrict, null);
        assert.equal(fresh.isAi, false);
        assert.equal(fresh.typeData.illustType, undefined);
        assert.equal(fresh.downloadedCount, 0);
        assert.equal(fresh.status, 'pending');
        assert.equal(h.listeners.get('123').size, 1);
        [...h.listeners.get('123')][0]({...metadata, title: 'new title'});
        assert.equal(fresh.rawTitle, 'new title');
        h.c.releaseScheduleQueue(h.task.id);
    });
}

test('恢复缓存后以队列轮次确认继承，完成时间变化不丢失本轮元数据', async () => {
    const h = setup();
    Object.assign(h.runtime, await require('./scheduled-metadata-test-support').metadataRuntime());
    const raw = {workType: 'illust', workId: '123', status: 'pending'};
    h.setSnapshot({startedTime: 100, items: [raw]});
    await h.c.loadScheduleQueue(h.task);
    [...h.listeners.get('123')][0]({title: 'cached title', presentationAttributes: {xRestrict: '1', illustType: '1'},
        totalImages: 4, downloadedCount: 2});
    await h.c.loadScheduleQueue(h.task, true);
    const cache = h.storage.get('pixiv_schedule_queue_1');
    h.task.runState = null;
    h.task.lastRunTime = 150;
    for (const startedTime of [100, 200]) {
        h.c.releaseScheduleQueue(1);
        h.c.run('altScheduleQueues.clear()');
        h.storage.set('pixiv_schedule_queue_1', cache);
        h.setSnapshot({startedTime, items: [{...raw, status: 'failed'}]});
        await h.c.loadScheduleQueue(h.task);
        const item = h.c.run('altScheduleQueues.get(1).data.items[0]');
        assert.equal(item.rawTitle, startedTime === 100 ? 'cached title' : null);
        assert.equal(item.xRestrict, startedTime === 100 ? 1 : null);
        assert.equal(item.downloadedCount, startedTime === 100 ? 2 : 0);
    }
});

test('下载包失败行按作品类型读取当前语言，未知原因不显示机器码', () => {
    const h = setup();
    h.c.addEventListener = () => {};
    vm.runInContext(readFileSync(resolve(rootPath, '../pixiv-batch/packet-queue.js'), 'utf8'), h.c);
    h.runtime.manifestDescriptor = kind => ({i18nNamespace: kind === 'novel' ? 'novel' : 'batch'});
    for (const suffix of ['', '_en', '_ja', '_ko', '_zh-Hant']) {
        const dictionaries = new Map();
        for (const [ns, module] of [['batch', 'download-workbench'], ['novel', 'novel']]) {
            const path = resolve(__dirname, '../../../../pixivdownload-plugin-' + module,
                'src/main/resources/i18n/web/' + ns + suffix + '.properties');
            for (const line of readFileSync(path, 'utf8').split(/\r?\n/)) {
                const index = line.indexOf('=');
                if (index > 0) dictionaries.set(ns + ':' + line.slice(0, index), line.slice(index + 1));
            }
        }
        h.c.pageI18n = {t: (key, fallback, args) =>
            dictionaries.get(key)?.replace('{status}', args?.status) || fallback};
        for (const [kind, code] of [['illust', 'pixiv.illust.fetch-failed'], ['illust', 'pixiv.illust.download-failed'],
            ['illust', 'download.selection.layout-changed'], ['illust', 'download.selection.library-registered'],
            ['illust', 'download.rebuild.target-exists'], ['illust', 'download.rebuild.output-in-use'],
            ['novel', 'pixiv.novel.fetch-retryable']]) {
            const text = h.c.queueItemMessage({packetId: 'p', status: 'failed', rawStatus: 'failed', kind, failureCode: code});
            assert.equal(text, dictionaries.get((kind === 'illust' ? 'batch' : 'novel') + ':' + code));
            assert.ok(text && !text.includes(code));
        }
        for (const code of ['pixiv.novel.series-merged', 'pixiv.novel.series-merge-failed']) {
            const text = h.c.queueItemMessage({packetId: 'p', status: 'completed', rawStatus: 'downloaded',
                kind: 'novel', failureCode: code, statusMessageKey: 'queue.message.completed'});
            assert.ok(text.includes(dictionaries.get('novel:' + code)));
        }
        assert.match(h.c.PixivBatch.packets.workMessage({kind: 'illust', rawStatus: 'failed',
            failureCode: 'pixiv.illust.http-429'}), /429/);
        assert.equal(h.c.PixivBatch.packets.workMessage({kind: 'other', rawStatus: 'failed',
            failureCode: 'unknown.plugin.reason'}), 'queue.status.failed');
    }
});
