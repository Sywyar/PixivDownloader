'use strict';

// 新版下载页的下载包工作区：逐状态的可用操作、状态行、需要处理、列表节点复用、分页、角标与焦点。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const {MiniElement} = require('./workbench-test-dom');
const {fixture, header, work, endpoint} = require('./packet-client-fixture');

const assets = path.resolve(__dirname, '../../main/resources/static');

class Element extends MiniElement {
    get firstChild() { return this.children[0] || null; }
    get lastChild() { return this.children.at(-1) || null; }
    get parentElement() { return this.parentNode; }
    append(...children) { children.forEach(child => this.appendChild(child)); }
    prepend(...children) { children.reverse().forEach(child => this.insertBefore(child, this.children[0] || null)); }
    remove() { this.parentNode?.removeChild(this); }
}

function packet(id, overrides = {}) {
    return {id, name: 'Packet ' + id, sourceType: 'explicit-list', state: 'PAUSED', createdTime: Date.UTC(2026, 11, 3, 6, 0),
        total: 10, completed: 0, skipped: 0, failed: 0, active: 0, pending: 10, completedByType: {}, ...overrides};
}

function harness({admin = true} = {}) {
    const root = new Element('body');
    const document = {activeElement: null, body: root, addEventListener() {},
        createElement: tag => new Element(tag, document),
        getElementById: id => root.querySelector('#' + id),
        querySelectorAll: selector => root.querySelectorAll(selector)};
    root.ownerDocument = document;
    const calls = [];
    let selected = null;
    const packets = {
        renderPanel() {}, setView: view => calls.push(['setView', typeof view]),
        selectedPacket: () => selected,
        select: id => calls.push(['select', id]),
        page: (scope, amount) => calls.push(['page', scope, amount]),
        command: async action => { calls.push(['command', action]); return true; },
        clear: async snapshot => { calls.push(['clear', snapshot]); return true; },
        filter: category => calls.push(['filter', category]),
        offPageCurrent: () => null,
        // 与真实客户端一致：作品行按读取时的所选项归属，单个下载包时所属包即所选包。
        rowPacket: row => selected && row?.selectionId === selected.id ? selected : null,
        belongs: row => !!selected && row?.selectionId === selected.id
    };
    const context = vm.createContext({console, document, Intl, Date, AbortController,
        state: {queue: [], stats: {}, isPaused: false, isRunning: true}, dockState: {}, isAdmin: admin,
        PixivBatch: {packets, queueTypes: {}}, addEventListener() {},
        handleStart() {}, handlePause() {}, handleClear() {}, handleExport() {}, handleExportFailed() {}, triggerAdminPack() {},
        scheduleTypeLabel: type => type === 'explicit-list' ? 'Link import' : type,
        localizeScheduleMachineCode: code => code === 'plugin.reason.rate' ? 'Plugin says slow down' : ''});
    context.window = context;
    for (const file of ['pixiv-batch/queue-display.js', 'pixiv-batch-alt/alt-core.js', 'pixiv-batch-alt/alt-queue-model.js',
        'pixiv-batch-alt/alt-queue.js', 'pixiv-batch-alt/alt-packets.js']) {
        vm.runInContext(fs.readFileSync(path.join(assets, file), 'utf8'), context, {filename: file});
    }
    // 译文替身去掉命名空间，断言只关心选用的键与插值。
    vm.runInContext("pageI18n = {lang: 'en-US', t: (key, fallback, vars) => "
        + "key.replace(/^batch(-alt)?:/, '') + (vars ? ' ' + JSON.stringify(vars) : '')};", context);
    const confirms = [], toasts = [];
    context.abConfirm = async (key, fallback, vars, options) => { confirms.push({key, vars, options}); return context.confirmResult; };
    context.abToast = (tone, text) => toasts.push(text);
    context.confirmResult = true;
    let renders = 0;
    context.renderQueue = () => { renders++; };
    const badge = new Element('span', document);
    badge.id = 'abDockBadge';
    root.appendChild(badge);
    const stats = context.el('div', 'ab-dock-stats');
    const list = context.el('div', 'ab-queue-list');
    list.id = 'abQueueList';
    root.append(context.buildQueueBar(), context.buildPacketWorkspace(stats, list));
    const get = id => document.getElementById(id);
    function view(packetsList, selectedId, extra = {}) {
        selected = packetsList.find(p => p.id === selectedId) || null;
        context.renderPacketView({loaded: true, packets: packetsList, selected, paused: false,
            settings: {concurrency: 2, intervalMs: 1500}, queue: {pauseReason: null, attention: null, candidateWorks: 0},
            packetPage: {offset: 0, limit: 20, total: packetsList.length},
            itemPage: {offset: 0, limit: 50, total: selected ? selected.total : 0}, ...extra});
    }
    const visible = () => ['abPacketPause', 'abPacketResume', 'abBtnRetry', 'abPacketBind', 'abPacketCancel']
        .filter(id => !get(id).hidden);
    const primary = () => visible().filter(id => get(id).classList.contains('ab-btn--primary'));
    const line = () => {
        const node = get('abPacketLine');
        return [node.dataset.tone, node.children[0].dataset.icon, node.children[1].textContent, node.children[2].textContent];
    };
    return {context, document, root, get, view, line, calls, confirms, toasts, visible, primary, renders: () => renders};
}

test('导出全部与导出未下载沿用列表分组，各组内保留原顺序', async () => {
    const {context} = harness();
    const rows = ['completed', 'failed', 'skipped', 'paused', 'pending', 'completed'].map((status, i) => ({
        status, title: String(i), canonicalUrl: 'https://example.test/' + i
    }));
    context.PixivBatch.packets.allWorks = async mapPage => [rows.slice(0, 3), rows.slice(3)].flatMap(mapPage);
    let lines;
    context.downloadTxt = text => { lines = text.split('\n'); };
    context.setDockStatus = () => {};
    const line = i => rows[i].canonicalUrl + ' | ' + rows[i].title;
    await context.handleExport();
    assert.deepEqual(Array.from(lines), [1, 3, 4, 0, 2, 5].map(line));
    await context.handleExportFailed();
    assert.deepEqual(Array.from(lines), [1, 3, 4, 2].map(line));
});

test('每种下载包状态只给出后端会接受的操作，最可能的下一步是主按钮', () => {
    const h = harness();
    // 暂停让在途作品下完，取消立即中断且不可继续；没有效果的按钮不显示。
    const cases = [
        [{state: 'RUNNING', active: 1}, ['abPacketPause', 'abPacketCancel'], ['abPacketPause'], true],
        [{state: 'QUEUED'}, ['abPacketPause', 'abPacketCancel'], ['abPacketPause'], false],
        [{state: 'PAUSING', active: 1}, ['abPacketCancel'], [], true],
        [{state: 'CANCELLING', active: 1}, [], [], true],
        [{state: 'PAUSED'}, ['abPacketResume', 'abPacketCancel'], ['abPacketResume'], false],
        [{state: 'PAUSED', failed: 2}, ['abPacketResume', 'abBtnRetry', 'abPacketCancel'], ['abPacketResume'], false],
        [{state: 'FAILED', failed: 2, code: 'batch.work-failed'}, ['abPacketResume', 'abBtnRetry', 'abPacketCancel'],
            ['abBtnRetry'], false],
        [{state: 'FAILED', failed: 2, pending: 0, code: 'batch.work-failed'}, ['abBtnRetry', 'abPacketCancel'], ['abBtnRetry'], false],
        [{state: 'SUSPENDED', code: 'batch.credentials-required'}, ['abPacketBind', 'abPacketCancel'], ['abPacketBind'], false],
        [{state: 'SUSPENDED', code: 'schedule.error.source-publication-changed'}, ['abPacketCancel'], [], false],
        [{state: 'RETRY_LATER', retryAfterMillis: 90000}, ['abPacketResume', 'abPacketCancel'], ['abPacketResume'], false],
        [{state: 'COMPLETED', completed: 10, pending: 0}, [], [], false],
        [{state: 'CANCELLED', cancelled: 10, pending: 0}, [], [], false]
    ];
    for (const [overrides, shown, main, active] of cases) {
        h.view([packet('a', overrides)], 'a');
        const label = overrides.state + (overrides.code ? ' ' + overrides.code : '');
        assert.deepEqual(h.visible(), shown, label);
        assert.deepEqual(h.primary(), main, label);
        assert.equal(h.get('abPacketDelete').disabled, active, label);
        assert.equal(h.get('abPacketDelete').getAttribute('title'), active ? 'packet.delete-busy' : null, label);
    }
    h.view([packet('a', {state: 'FAILED', failed: 3})], 'a');
    assert.equal(h.get('abBtnRetry').lastChild.textContent, 'packet.retry-count {"count":3}', '重试按钮带失败数量');
    h.view([packet('a', {state: 'PAUSED', code: 'batch.credentials-required'})], 'a');
    assert.equal(h.get('abPacketBindMenu').hidden, true, '主按钮已是绑定凭据时菜单不重复');
    h.view([packet('a', {state: 'PAUSED'})], 'a');
    assert.equal(h.get('abPacketBindMenu').hidden, false);
    h.view([packet('a', {state: 'FAILED', failed: 2, group: true, packetCount: 3})], 'a');
    assert.equal(h.get('abPacketBindMenu').hidden, true, '整组只为缺少凭据的成员绑定凭据');
    h.view([packet('a', {state: 'SUSPENDED', code: 'batch.credentials-required', needsCredentials: true, group: true, packetCount: 3})], 'a');
    assert.equal(h.get('abPacketBind').hidden, false, '组内有成员缺少凭据时显示绑定主按钮');
});
test('自动组操作独立使用可重试作品数和当前缺少凭据的成员，保留历史计数', () => {
    const h = harness();
    for (const [state, retryableFailed, needsCredentials] of [
        ['PAUSED', 0, false], ['QUEUED', 0, false], ['FAILED', 1, false], ['SUSPENDED', 1, true], ['SUSPENDED', 0, true], ['RUNNING', 1, true]
    ]) {
        h.view([packet('g', {state, code: 'batch.credentials-required', group: true, packetCount: 3, failed: 3,
            retryableFailed, needsCredentials})], 'g');
        const retry = h.get('abBtnRetry');
        assert.equal(retry.hidden, !retryableFailed, state);
        if (retryableFailed) assert.equal(retry.lastChild.textContent, 'packet.retry-count {"count":1}');
        assert.equal(h.get('abPacketBind').hidden, !needsCredentials, state);
    }
    h.view([packet('g', {group: true, packetCount: 2, failed: 1, retryableFailed: 0})], 'g');
    assert.equal(h.get('abBtnRetry').hidden, true);
});

test('整组和全队列操作核实生效回执，空操作刷新而不开始队列', async () => {
    for (const action of ['retry', 'resume', 'credentials', 'pause', 'cancel', 'delete', 'queue/retry']) {
        const h = harness(), f = fixture();
        f.queue.packets.push(header('a', {autoGroup: 'a', failed: 1}), header('b', {autoGroup: 'a'}), header('c', {state: 'QUEUED'}));
        let result;
        f.respond((req, handle) => req.method === 'GET' ? handle(req) : result);
        await f.mount();
        h.context.state.isPaused = true;
        h.context.PixivBatch.packets = f.api;
        const run = () => action === 'queue/retry' ? h.context.runRetryAll(h.get('abAttentionRetry'))
            : h.context.runPacketAction(null, action);
        for (result of [{applied: 0, skipped: 2}, null, {applied: '1', skipped: 1}, new Response('{')]) {
            const before = f.requests.length;
            await run();
            await f.flush();
            const writes = f.requests.slice(before).filter(req => req.method !== 'GET');
            assert.equal(writes.length, 1, action);
            if (action === 'queue/retry') assert.equal(writes[0].headers.Prefer, 'return=representation');
            assert.ok(f.requests.slice(before).some(req => req.method === 'GET' && req.url.startsWith(endpoint + '/groups?')));
            assert.equal(f.messages.at(-1).message, result?.applied === 0 ? 'packet.none-applied' : 'packet.action-unconfirmed', action);
            assert.deepEqual(h.toasts, []);
        }
        result = {applied: 1, skipped: 1};
        await run();
        assert.equal(f.writes().at(-1).url.endsWith('/queue/start'), ['retry', 'resume', 'queue/retry'].includes(action));
        assert.equal(h.toasts.length, action === 'delete' ? 1 : 0);
        f.api.close();
    }
});

test('自动组按可继续成员显示操作，普通排队和只有凭据缺失的组不显示', async () => {
    for (const [state, canResume, code, paused] of [
        ['QUEUED', true, 'fixture.delay', false], ['QUEUED', true, 'fixture.delay', true],
        ['QUEUED', true, 'batch.credentials-required', false], ['RUNNING', true, 'fixture.delay', false],
        ['QUEUED', false, null, false], ['SUSPENDED', false, 'batch.credentials-required', false]
    ]) {
        const h = harness();
        h.context.state.isPaused = paused;
        h.view([packet('g', {state, canResume, code, needsCredentials: code === 'batch.credentials-required', group: true, packetCount: 2})], 'g', {paused});
        const resume = h.get('abPacketResume');
        assert.equal(resume.hidden, !canResume, state);
        if (code === 'batch.credentials-required') assert.equal(h.get('abPacketBind').hidden, false);
        if (!canResume) continue;
        if (paused) assert.equal(resume.getAttribute('title'), 'packet.resume-start');
        resume.click();
        await new Promise(resolve => setImmediate(resolve));
        assert.deepEqual(h.calls.filter(call => call[0] === 'command'),
            [['command', 'resume'], ...(paused ? [['command', 'queue/start']] : [])]);
    }
});

test('混合失败包保存路径决定后可继续，失败重试仍单独可用', async () => {
    const h = harness();
    const failed = packet('a', {state: 'FAILED', total: 2, failed: 1, paused: 1, pending: 0, canResume: false});
    h.view([failed], 'a');
    assert.equal(h.get('abPacketResume').hidden, true);
    assert.equal(h.get('abBtnRetry').hidden, false);
    h.view([{...failed, canResume: true}], 'a');
    assert.equal(h.get('abPacketResume').hidden, false);
    h.get('abPacketResume').click();
    await new Promise(resolve => setImmediate(resolve));
    h.get('abBtnRetry').click();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(h.calls.filter(call => call[0] === 'command'), [['command', 'resume'], ['command', 'retry']]);
});

test('状态行一行说明下载包在做什么或为什么停下，原因只显示本地化文案，未知原因不回显机器码', () => {
    const h = harness();
    h.view([packet('a', {state: 'FAILED', failed: 1, pending: 9, code: 'batch.work-failed'})], 'a');
    assert.deepEqual(h.line(), ['danger', 'x', 'packet.state.failed · packet.reason.batch.work-failed', '1 / 10']);
    h.view([packet('a', {state: 'FAILED', code: 'auth.program.forbidden',
        programPermission: 'other-work:batches.execute'})], 'a');
    assert.match(h.line()[2], /other-work:batches\.execute/);
    h.view([packet('a', {state: 'FAILED', code: 'schedule.error.definition-invalid',
        field: '/source/works/0/pages', reason: 'invalid_value'})], 'a');
    assert.match(h.line()[2], /\/source\/works\/0\/pages · invalid_value/);
    h.view([packet('a', {state: 'FAILED', pending: 0, completed: 10, code: 'schedule.work.finalizer-failed', canResume: true})], 'a');
    assert.match(h.line()[2], /packet.reason.schedule.work.finalizer-failed/);
    assert.deepEqual(h.primary(), ['abPacketResume']);
    h.view([packet('a', {state: 'SUSPENDED', code: 'plugin.reason.rate'})], 'a');
    assert.deepEqual(h.line(), ['warn', 'alert', 'packet.state.suspended · Plugin says slow down', '0 / 10']);
    h.view([packet('a', {state: 'SUSPENDED', code: 'vendor.internal.x9'})], 'a');
    assert.equal(h.line()[2], 'packet.state.suspended · packet.reason.unknown');
    assert.ok(!h.root.querySelectorAll('span').some(node => node.textContent.includes('vendor.internal.x9')));
    h.view([packet('a', {state: 'RETRY_LATER', retryAfterMillis: 90000})], 'a');
    assert.equal(h.line()[2], 'packet.state.retry_later · packet.reason.retry-later · packet.retry-after {"duration":"2 minutes"}');
    h.view([packet('a', {state: 'PAUSED', cancelled: 2, pending: 8})], 'a');
    assert.deepEqual(h.line(), ['idle', 'pause', 'packet.state.paused', '2 / 10'], '已取消计入已处理');
    // 队列暂停时排队的下载包不会开始，状态行直接说明原因。
    h.context.state.isPaused = true;
    h.view([packet('a', {state: 'QUEUED'})], 'a');
    assert.deepEqual(h.line().slice(0, 3), ['info', 'pause', 'packet.state.queued · packet.line.queue-paused']);
    // 执行中显示队首作品，其余进行中的作品以 +N 表示；同一节点原地更新。
    h.context.state.isPaused = false;
    const text = h.get('abPacketLine').children[1];
    h.context.state.queue = [{id: '7', kind: 'illust', packetId: 'a', selectionId: 'a', status: 'downloading', title: 'Front'}];
    h.view([packet('a', {state: 'RUNNING', active: 3, pending: 7})], 'a');
    assert.deepEqual(h.line().slice(0, 3), ['run', 'download', 'packet.state.running · Front +2']);
    assert.equal(h.get('abPacketLine').children[1], text);
    assert.equal(text.title, 'packet.state.running · Front +2', '截断时可以悬停看全文');
    const remote = {id: '9', kind: 'illust', packetId: 'a', selectionId: 'a', status: 'downloading', title: 'Other page'};
    h.context.PixivBatch.packets.offPageCurrent = () => remote;
    h.context.syncPacketLine();
    assert.equal(h.line()[2], 'packet.state.running · Other page +2', '队首在别的页时仍显示');
});
test('下载包列表按身份复用节点并只标记所选项，详情显示状态、来源与处理进度', () => {
    const h = harness();
    const first = [packet('a', {state: 'COMPLETED', completed: 9, skipped: 1, pending: 0}),
        packet('b', {state: 'RUNNING', completed: 4, failed: 1, active: 1, pending: 4})];
    h.view(first, 'b');
    const list = h.get('abPacketList');
    const [rowA, rowB] = list.children;
    assert.equal(rowB.firstChild.getAttribute('aria-current'), 'true');
    assert.equal(rowA.firstChild.getAttribute('aria-current'), null);
    assert.equal(rowB.querySelector('.ab-packet-failed').textContent, 'packets.failed-count {"count":1}');
    assert.equal(rowA.querySelector('.ab-packet-failed').textContent, '');
    assert.equal(rowB.querySelector('.ab-lamp').className, 'ab-lamp ab-lamp--blue');
    assert.equal(rowB.querySelector('.ab-lamp-text').textContent, 'packet.state.running');
    const segments = rowB.querySelector('.ab-packet-bar').children.map(node => node.style.width);
    assert.deepEqual(segments, ['40.00%', '0.00%', '10.00%', '0.00%', '10.00%']);
    assert.equal(rowB.querySelector('.ab-packet-count').textContent, '5 / 10');
    assert.equal(h.get('abPacketName').textContent, 'Packet b');
    assert.equal(h.get('abPacketSource').textContent, 'Link import');
    assert.equal(h.get('abPacketProcessed').textContent, '5 / 10');
    assert.equal(h.get('abPacketBar').getAttribute('aria-valuenow'), '50');
    assert.equal(h.get('abPacketBar').getAttribute('aria-labelledby'), 'abPacketProcessed');

    h.view([packet('c'), first[1], first[0]], 'a');
    assert.deepEqual(list.children.map(node => node.dataset.packetId), ['c', 'b', 'a']);
    assert.equal(list.children[1], rowB);
    assert.equal(list.children[2], rowA);
    assert.equal(rowA.firstChild.getAttribute('aria-current'), 'true');
    assert.equal(rowB.firstChild.getAttribute('aria-current'), null);
    h.view([first[1]], 'b');
    assert.deepEqual(list.children, [rowB]);
    rowB.firstChild.click();
    assert.deepEqual(h.calls.at(-1), ['select', 'b']);
    h.view([packet('d', {sourceType: 'unknown.plugin.source'})], 'd');
    assert.equal(h.get('abPacketSource').hidden, true, '无法本地化的来源类型不显示原始 id');
});

test('作品行在切换下载包或空闲状态变化时才整页重算，旧下载包的行在新页到达前标记忙碌', () => {
    const h = harness();
    const start = h.renders();
    h.view([packet('a', {state: 'RUNNING', active: 1})], 'a');
    h.view([packet('a', {state: 'RUNNING', active: 1, completed: 3})], 'a');
    assert.equal(h.renders() - start, 1);
    h.view([packet('a', {state: 'PAUSED', completed: 3})], 'a');
    assert.equal(h.renders() - start, 2);
    h.context.state.queue = [{packetId: 'a', selectionId: 'a'}];
    h.view([packet('a', {state: 'PAUSED'}), packet('b')], 'b');
    assert.equal(h.renders() - start, 3);
    assert.equal(h.get('abQueueList').getAttribute('aria-busy'), 'true');
    h.context.state.queue = [{packetId: 'b', selectionId: 'b'}];
    h.view([packet('a', {state: 'PAUSED'}), packet('b')], 'b');
    assert.equal(h.get('abQueueList').getAttribute('aria-busy'), null);
});

test('分页只在多页时出现，边界按钮禁用并转交对应范围', () => {
    const h = harness();
    const packets = [packet('a')];
    h.view(packets, 'a', {packetPage: {offset: 20, limit: 20, total: 45}, itemPage: {offset: 0, limit: 50, total: 50}});
    const pager = h.get('abPacketPager');
    assert.equal(pager.hidden, false);
    assert.deepEqual([pager.children[0].disabled, pager.children[2].disabled], [false, false]);
    assert.equal(pager.children[1].textContent, 'common.page.info {"current":2,"total":3,"count":45}');
    assert.equal(h.get('abWorksPager').hidden, true);
    pager.children[0].click();
    pager.children[2].click();
    h.view(packets, 'a', {itemPage: {offset: 50, limit: 50, total: 51}});
    const works = h.get('abWorksPager');
    assert.deepEqual([works.hidden, works.children[0].disabled, works.children[2].disabled], [false, false, true]);
    works.children[0].click();
    assert.deepEqual(h.calls.filter(call => call[0] === 'page'), [['page', 'packet', -1], ['page', 'packet', 1], ['page', 'item', -1]]);
});

test('合并视图候选包单独计数、翻页和绑定，徽标只计一次候选作品', () => {
    const h = harness();
    h.view([packet('draft', {state: 'CANDIDATE', total: 2, code: 'batch.credentials-required'}), packet('submitted', {pending: 3})],
        'draft', {packetPage: {merged: true, offset: 0, limit: 20, total: 1},
            candidatePage: {offset: 0, limit: 20, total: 21}, queue: {candidateWorks: 42}});
    assert.equal(h.get('abPacketPager').hidden, true);
    assert.equal(h.get('abCandidatePager').hidden, false);
    assert.match(h.get('abPacketCount').textContent, /21/);
    assert.equal(h.get('abDockBadge').textContent, '45');
    assert.equal(h.get('abPacketBind').hidden, false);
    h.get('abCandidatePager').children[2].click();
    assert.deepEqual(h.calls.filter(call => call[0] === 'page'), [['page', 'candidate', 1]]);
});

test('空列表显示引导，加载前只显示读取提示；队列条与角标反映全部已加载下载包', () => {
    const h = harness();
    h.context.renderPacketView({loaded: false, packets: [], selected: null, settings: null,
        packetPage: {offset: 0, limit: 20, total: 0}, itemPage: {offset: 0, limit: 50, total: 0}});
    assert.deepEqual([h.get('abPacketsLoading').hidden, h.get('abPacketsEmpty').hidden, h.get('abPackets').hidden], [false, true, true]);
    h.context.state.isRunning = false;
    h.view([], null);
    assert.deepEqual([h.get('abPacketsLoading').hidden, h.get('abPacketsEmpty').hidden, h.get('abPackets').hidden], [true, false, true]);
    assert.equal(h.get('abDockBadge').hidden, true);
    assert.equal(h.get('abQueueLamp').className, 'ab-lamp ab-lamp--green');
    assert.equal(h.get('abQueueLamp').lastChild.textContent, 'dock.queue-idle');
    assert.match(h.get('abQueueSettings').textContent, /^dock\.queue-settings \{"concurrency":2,"interval":"1\.5 sec"\}$/);

    h.context.state.isRunning = true;
    h.view([packet('a', {state: 'RUNNING', active: 1, pending: 3}), packet('b', {state: 'QUEUED', pending: 5})], 'a',
        {packetPage: {offset: 0, limit: 20, total: 3}, queue: {pauseReason: null, attention: null, candidateWorks: 0, waiting: 1, activeWorks: 1}});
    assert.equal(h.get('abDockBadge').textContent, '9+');
    assert.equal(h.get('abDockBadge').hidden, false);
    assert.equal(h.get('abQueueLamp').className, 'ab-lamp ab-lamp--blue');
    assert.equal(h.get('abQueueLamp').lastChild.textContent, 'dock.queue-running');
    // 暂停后在途作品下完前显示正在暂停与剩余数量，全部停下后才是已暂停。
    h.context.state.isPaused = true;
    h.context.syncQueueBar();
    assert.equal(h.get('abQueueLamp').className, 'ab-lamp ab-lamp--yellow');
    assert.equal(h.get('abQueueLamp').lastChild.textContent, 'dock.queue-pausing-count {"count":1}');
    h.context.state.isRunning = false;
    h.context.syncQueueBar();
    assert.equal(h.get('abQueueLamp').className, 'ab-lamp ab-lamp--gray');
    assert.equal(h.get('abQueueLamp').lastChild.textContent, 'dock.queue-paused');
});

test('全局暂停收尾数随可见范围变化，翻页时保持队列汇总', () => {
    const h = harness();
    h.context.state.isPaused = true;
    h.context.state.isRunning = true;
    const front = [packet('a', {state: 'PAUSING', active: 1}), ...Array.from({length: 19}, (_, i) => packet('p' + i))];
    const back = [packet('b', {state: 'PAUSING', active: 2})];
    const queue = {waiting: 2, activeWorks: 3};
    const text = () => h.get('abQueueLamp').lastChild.textContent;
    h.view(front, 'a', {queue, packetPage: {offset: 0, limit: 20, total: 21}});
    assert.equal(text(), 'dock.queue-pausing-count {"count":3}');
    h.view(back, 'b', {queue, packetPage: {offset: 20, limit: 20, total: 21}});
    assert.equal(text(), 'dock.queue-pausing-count {"count":3}');
    h.view(back, 'b', {queue: {waiting: 1, activeWorks: 2}});
    assert.equal(text(), 'dock.queue-pausing-count {"count":2}');
    h.view(back, 'b', {queue: {waiting: 1}});
    assert.equal(text(), 'dock.queue-pausing');
});

test('自动暂停的原因用短标签说明，用户暂停不加标签', () => {
    const h = harness();
    h.context.state.isRunning = false;
    h.context.state.isPaused = true;
    const reason = h.get('abQueueReason');
    for (const [pauseReason, text] of [['STARTUP', 'dock.pause-reason.startup'], ['FAILURE', 'dock.pause-reason.failure'],
        ['USER', null], [null, null]]) {
        h.view([packet('a')], 'a', {queue: {pauseReason, attention: null, candidateWorks: 0, waiting: 1}});
        assert.equal(reason.hidden, text === null, String(pauseReason));
        if (text) {
            assert.equal(reason.textContent, text);
            assert.equal(reason.getAttribute('title'), text + '.title');
        }
    }
    h.view([packet('a')], 'a', {queue: {pauseReason: 'STARTUP', attention: null, candidateWorks: 0, waiting: 0}});
    assert.equal(reason.hidden, true, '没有等待执行的下载包时暂停不拦住任何下载，不显示原因');
    h.context.state.isPaused = false;
    h.view([packet('a')], 'a', {queue: {pauseReason: 'FAILURE', attention: null, candidateWorks: 0, waiting: 1}});
    assert.equal(reason.hidden, true, '队列已开始时不显示过期原因');
});

test('需要处理汇总全部下载包：失败作品一键重试，队列暂停时同时开始，暂停与受阻只计数', async () => {
    const h = harness();
    const retry = h.get('abAttentionRetry'), paused = h.get('abAttentionPaused'), blocked = h.get('abAttentionBlocked');
    h.view([packet('a')], 'a');
    assert.deepEqual([retry.hidden, paused.hidden, blocked.hidden], [true, true, true], '没有需要处理的内容时不占文字');
    const hint = h.get('abAttentionCredentials');
    h.view([packet('a')], 'a', {queue: {attention: {failedWorks: 0, retryNeedsCredentials: true, blockedPackets: 2}}});
    assert.equal(retry.hidden, true);
    assert.equal(hint.hidden, false);
    assert.equal(hint.textContent, 'attention.bind');
    assert.equal(hint.getAttribute('title'), 'attention.retry-credentials');
    const attention = {failedWorks: 7, failedPackets: 2, pausedWorks: 4, pausedPackets: 1, blockedPackets: 3};
    h.view([packet('a')], 'a', {queue: {pauseReason: null, attention, candidateWorks: 0}});
    assert.deepEqual([retry.hidden, paused.hidden, blocked.hidden, hint.hidden], [false, false, false, true]);
    assert.equal(retry.lastChild.textContent, 'attention.retry {"count":7}');
    assert.equal(retry.getAttribute('title'), 'attention.retry.title {"packets":2,"count":7}');
    assert.equal(paused.lastChild.textContent, '1');
    assert.equal(paused.getAttribute('aria-label'), 'attention.paused {"packets":1,"works":4}');
    assert.equal(blocked.lastChild.textContent, '3');
    assert.equal(blocked.getAttribute('title'), 'attention.blocked {"count":3}');
    retry.click();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(h.calls.filter(call => call[0] === 'command'), [['command', 'queue/retry']]);
    h.context.state.isPaused = true;
    retry.click();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(h.calls.filter(call => call[0] === 'command').slice(1),
        [['command', 'queue/retry'], ['command', 'queue/start']]);
});

test('队列条只显示能改变队列的按钮：有候选时开始，下载中暂停，暂停拦住下载包时继续', () => {
    const h = harness();
    const start = h.get('abBtnStart'), resume = h.get('abBtnResume'), pause = h.get('abBtnPause');
    const shown = () => [start, resume, pause].filter(button => !button.hidden).map(button => button.id);
    const label = pause.lastChild;
    h.context.state.isRunning = false;
    h.context.updateButtonsState();
    assert.deepEqual(shown(), [], '空闲且没有候选时不显示点了没有效果的按钮');
    h.context.state.isRunning = true;
    h.context.updateButtonsState();
    assert.deepEqual(shown(), ['abBtnPause']);
    assert.equal(label.textContent, 'button.pause');
    assert.equal(pause.getAttribute('title'), 'dock.pause.title');
    h.context.state.isPaused = true;
    h.view([packet('a', {state: 'PAUSING', active: 1})], 'a', {queue: {pauseReason: null, attention: null, candidateWorks: 0, waiting: 1}});
    assert.deepEqual(shown(), ['abBtnResume'], '暂停收尾期间也可以继续');
    assert.ok(resume.classList.contains('ab-btn--primary'));
    h.view([packet('a', {state: 'CANCELLING', active: 1})], 'a', {queue: {pauseReason: null, attention: null, candidateWorks: 0, waiting: 0}});
    assert.deepEqual(shown(), [], '收尾后不会回到队列时继续没有作用');
    h.context.window.PixivBatch.candidates = {count: 1};
    h.view([packet('a')], 'a', {queue: {pauseReason: null, attention: null, candidateWorks: 12, waiting: 0}});
    assert.deepEqual(shown(), ['abBtnStart'], '暂停只剩候选包时只给开始');
    h.view([packet('a')], 'a', {queue: {pauseReason: null, attention: null, candidateWorks: 12, waiting: 1}});
    assert.deepEqual(shown(), ['abBtnStart', 'abBtnResume']);
    assert.equal(start.lastChild.textContent, 'dock.start-count {"count":12}');
    assert.ok(start.classList.contains('ab-btn--primary') && !resume.classList.contains('ab-btn--primary'),
        '有候选时开始是主按钮');
    h.context.state.isPaused = false;
    h.context.updateButtonsState();
    assert.deepEqual(shown(), ['abBtnStart', 'abBtnPause'], '已有运行任务仍可提交候选');
    vm.runInContext("pageI18n = {lang: 'en-US', t: key => 'Translated ' + key};", h.context);
    h.context.refreshAltText();
    assert.equal(h.get('abBtnPause').lastChild, label);
    assert.equal(label.textContent, 'Translated batch-alt:button.pause');
});

test('清空后队列仍暂停但没有等待执行的下载包：不给继续，状态灯回到空闲', () => {
    const h = harness();
    const resume = h.get('abBtnResume'), lamp = h.get('abQueueLamp'), reason = h.get('abQueueReason');
    h.context.state.isRunning = false;
    h.context.state.isPaused = true;
    h.view([packet('a', {state: 'QUEUED'}), packet('b', {state: 'QUEUED'})], 'a',
        {queue: {pauseReason: 'STARTUP', attention: null, candidateWorks: 0, waiting: 2}});
    assert.deepEqual([resume.hidden, lamp.lastChild.textContent, reason.hidden], [false, 'dock.queue-paused', false]);
    assert.ok(resume.classList.contains('ab-btn--primary'));
    h.view([], null, {queue: {pauseReason: 'STARTUP', attention: null, candidateWorks: 0, waiting: 0}});
    assert.equal(resume.hidden, true, '没有可继续的下载包时不显示继续');
    assert.equal(lamp.className, 'ab-lamp ab-lamp--green');
    assert.equal(lamp.lastChild.textContent, 'dock.queue-idle');
    assert.equal(reason.hidden, true);
    h.context.window.PixivBatch.candidates = {count: 1};
    h.view([], null, {queue: {pauseReason: 'STARTUP', attention: null, candidateWorks: 4, waiting: 0}});
    assert.deepEqual(['abBtnStart', 'abBtnResume', 'abBtnPause'].filter(id => !h.get(id).hidden), ['abBtnStart'],
        '只剩候选包时开始会提交并开始队列，不另给继续');
});

test('队列条按钮各自提交对应命令，执行中忽略重复点击', async () => {
    const h = harness();
    h.context.window.PixivBatch.candidates = {count: 1};
    h.context.state.isPaused = true;
    h.view([packet('a')], 'a', {queue: {pauseReason: null, attention: null, candidateWorks: 3, waiting: 1}});
    let release;
    h.context.PixivBatch.packets.command = action => new Promise(resolve => {
        h.calls.push(['command', action]);
        release = resolve;
    });
    h.get('abBtnStart').click();
    h.get('abBtnStart').click();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(h.calls.filter(call => call[0] === 'command'), [['command', 'queue/submit']]);
    release(true);
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(h.get('abBtnStart').disabled, false);
    h.get('abBtnResume').click();
    await new Promise(resolve => setImmediate(resolve));
    release(true);
    h.context.state.isPaused = false;
    h.context.state.isRunning = true;
    h.context.updateButtonsState();
    h.get('abBtnPause').click();
    await new Promise(resolve => setImmediate(resolve));
    release(true);
    assert.deepEqual(h.calls.filter(call => call[0] === 'command').map(call => call[1]),
        ['queue/submit', 'queue/start', 'queue/pause']);
});
test('打包随身份显示，只在下载包含已完成插画时启用', () => {
    for (const admin of [true, false]) {
        const h = harness({admin});
        h.view([packet('a', {state: 'COMPLETED', completed: 10, pending: 0, completedByType: {novel: 10}})], 'a');
        assert.equal(h.get('abBtnPack').hidden, !admin);
        assert.equal(h.get('abBtnPack').disabled, true);
        h.view([packet('a', {state: 'COMPLETED', completed: 10, pending: 0, completedByType: {illust: 1}})], 'a');
        assert.equal(h.get('abBtnPack').disabled, false);
    }
});

test('状态变化隐藏聚焦按钮时把焦点交给下一步的主按钮', () => {
    const h = harness();
    h.view([packet('a', {state: 'RUNNING', active: 1})], 'a');
    h.get('abPacketPause').focus();
    h.view([packet('a', {state: 'PAUSED'})], 'a');
    assert.equal(h.document.activeElement, h.get('abPacketResume'));
    h.get('abPacketResume').focus();
    h.view([packet('a', {state: 'COMPLETED', completed: 10, pending: 0})], 'a');
    assert.equal(h.document.activeElement, h.get('abPacketDetail').querySelector('summary'));
});

test('清空所有下载包紧跟候选包操作，只在确认后执行一次', async () => {
    const h = harness();
    const menu = h.root.querySelectorAll('details').find(node => node.name === 'queue-actions');
    const buttons = menu.querySelectorAll('button');
    assert.equal(buttons.at(-2).lastChild.textContent, 'candidate.clear');
    const clear = buttons.at(-1);
    assert.equal(clear.lastChild.textContent, 'packet.clear-all');
    h.context.confirmResult = false;
    clear.click();
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(h.confirms[0].key, 'packet.confirm-clear-all');
    assert.equal(h.confirms[0].options.danger, true);
    assert.deepEqual(h.calls.filter(call => call[0] === 'clear'), []);
    const packets = h.context.PixivBatch.packets;
    const confirmed = packets.submittedSnapshot = 'a'.repeat(64);
    h.context.confirmResult = true;
    clear.click();
    clear.click();
    packets.submittedSnapshot = 'b'.repeat(64);
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(h.confirms.length, 2);
    assert.deepEqual(h.calls.filter(call => call[0] === 'clear'), [['clear', confirmed]]);
    assert.deepEqual(h.calls.filter(call => call[0] === 'command'), []);
    assert.equal(clear.disabled, false);
});
test('危险操作先确认并带下载包名称，取消确认不提交，执行中忽略重复点击', async () => {
    const h = harness();
    h.view([packet('a', {state: 'FAILED', failed: 1})], 'a');
    h.context.confirmResult = false;
    h.get('abPacketDelete').click();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(h.calls.filter(call => call[0] === 'command'), []);
    assert.equal(h.confirms[0].key, 'packet.confirm-delete');
    assert.equal(h.confirms[0].vars.name, 'Packet a');
    assert.equal(h.confirms[0].options.danger, true);
    h.context.confirmResult = true;
    let release;
    h.context.PixivBatch.packets.command = action => new Promise(resolve => {
        h.calls.push(['command', action]);
        release = resolve;
    });
    h.get('abBtnRetry').click();
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(h.get('abBtnRetry').parentNode.getAttribute('aria-busy'), 'true');
    h.get('abPacketResume').click();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(h.calls.filter(call => call[0] === 'command'), [['command', 'retry']]);
    release(true);
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(h.get('abBtnRetry').parentNode.getAttribute('aria-busy'), null);
    h.get('abPacketDelete').click();
    await new Promise(resolve => setImmediate(resolve));
    release(true);
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(h.calls.filter(call => call[0] === 'command').at(-1), ['command', 'delete']);
    assert.deepEqual(h.toasts, ['packet.deleted {"name":"Packet a"}']);
});
test('取消和删除只确认当时的范围，成员增减、等量替换、选择或显示方式变化均中止', async () => {
    const single = packet('g');
    const group = {...single, group: true, packetCount: 2, memberSnapshot: 'before'};
    for (const id of ['abPacketCancel', 'abPacketDelete']) {
        for (const [before, after, switchMode] of [[single, group], [group, single],
            [group, {...group, packetCount: 3}], [group, {...group, memberSnapshot: 'after'}],
            [single, packet('other')], [group, group, true]]) {
            const h = harness();
            h.view([before], before.id);
            h.get(id).click();
            if (before.group) {
                assert.equal(h.confirms[0].vars.count, 2);
                assert.match(h.confirms[0].key, /-group$/);
            }
            if (switchMode) h.context.state.settings = {mergeAutoPackets: false};
            h.view([after], after.id);
            await new Promise(resolve => setImmediate(resolve));
            assert.deepEqual(h.calls.filter(call => call[0] === 'command'), []);
            assert.deepEqual(h.toasts, ['packet.selection-changed']);
        }
    }
});

test('候选包删除确认期间版本改变或已提交时，中止删除并提示重新核对', async () => {
    const item = packet('draft', {state: 'CANDIDATE', total: 1, candidateRevision: 1});
    for (const next of [{...item, candidateRevision: 2}, {...item, state: 'QUEUED'}]) {
        const h = harness();
        h.view([item], item.id);
        h.get('abPacketDelete').click();
        assert.equal(h.confirms[0].key, 'packet.confirm-delete');
        h.view([next], next.id);
        await new Promise(resolve => setImmediate(resolve));
        assert.deepEqual(h.calls.filter(call => call[0] === 'command'), []);
        assert.deepEqual(h.toasts, ['packet.selection-changed']);
    }
});

test('删除合并显示的组时确认内容写明会删除的下载包数量', async () => {
    const h = harness();
    h.view([packet('g', {state: 'FAILED', failed: 1, group: true, packetCount: 3})], 'g');
    h.context.confirmResult = false;
    h.get('abPacketDelete').click();
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(h.confirms[0].key, 'packet.confirm-delete-group');
    assert.equal(h.confirms[0].vars.count, 3);
    assert.equal(h.confirms[0].options.danger, true);
    assert.deepEqual(h.calls.filter(call => call[0] === 'command'), []);
    assert.equal(h.get('abPacketCount').textContent, 'packets.count {"count":1}');
    h.view([packet('g', {state: 'FAILED', failed: 1, group: true, packetCount: 3})], 'g',
        {packetPage: {offset: 0, limit: 20, total: 1, merged: true}});
    assert.equal(h.get('abPacketCount').textContent, 'packets.entry-count {"count":1}', '合并显示时按列表行计数');
});

test('取消先确认且说明不能继续；队列暂停时继续和重试会同时开始队列', async () => {
    const h = harness();
    h.view([packet('a', {state: 'PAUSED', failed: 1})], 'a');
    h.context.confirmResult = false;
    h.get('abPacketCancel').click();
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(h.confirms[0].key, 'packet.confirm-cancel');
    assert.equal(h.confirms[0].vars.name, 'Packet a');
    assert.deepEqual(h.calls.filter(call => call[0] === 'command'), []);
    assert.equal(h.get('abPacketResume').getAttribute('title'), null, '队列运行时继续只让下载包排队');
    h.context.state.isPaused = true;
    h.view([packet('a', {state: 'PAUSED', failed: 1})], 'a');
    assert.equal(h.get('abPacketResume').getAttribute('title'), 'packet.resume-start');
    h.get('abPacketResume').click();
    await new Promise(resolve => setImmediate(resolve));
    h.get('abBtnRetry').click();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(h.calls.filter(call => call[0] === 'command').map(call => call[1]),
        ['resume', 'queue/start', 'retry', 'queue/start']);
    h.context.PixivBatch.packets.command = async action => { h.calls.push(['command', action]); return false; };
    h.get('abPacketResume').click();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(h.calls.filter(call => call[0] === 'command').map(call => call[1]).slice(4), ['resume'],
        '下载包未恢复时不开始队列');
});

test('可恢复的发现故障只继续所选下载包，并保留全局暂停', async () => {
    const h = harness();
    h.context.state.isPaused = true;
    const requests = [];
    const packets = h.context.PixivBatch.packets;
    packets.command = async action => { requests.push([packets.selectedPacket().id, action]); return true; };
    const failed = packet('a', {state: 'FAILED', total: 0, failed: 0, pending: 0});
    const other = packet('b', {state: 'QUEUED'});
    const failures = [
        {code: 'schedule.pixiv.discovery-network-failed'},
        {code: 'pixiv.guard.check-failed'},
        {code: 'fixture.discovery-unavailable'},
        {code: 'fixture.page-two', total: 2, completed: 1, skipped: 1}
    ];
    for (const result of failures) {
        h.view([other, {...failed, ...result, canResume: true}], 'a', {paused: true});
        assert.deepEqual(h.primary(), ['abPacketResume']);
        assert.equal(h.get('abPacketResume').getAttribute('title'), null);
        h.get('abPacketResume').click();
        await new Promise(resolve => setImmediate(resolve));
    }
    assert.deepEqual(requests, failures.map(() => ['a', 'resume']));
    for (const code of ['schedule.error.definition-invalid', 'schedule.error.source-publication-changed',
        'batch.work.capacity-exceeded', 'fixture.invalid-config']) {
        h.view([other, {...failed, code, canResume: false}], 'a');
        assert.equal(h.get('abPacketResume').hidden, true);
    }
    assert.equal(h.context.state.isPaused, true);
    h.view([other, {...failed, state: 'QUEUED'}], 'a', {paused: true, queue: {waiting: 2}});
    h.get('abBtnResume').click();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(requests.at(-1), ['a', 'queue/start']);
});

test('统计七项是作品筛选：选中项标记按下，零计数项禁用，点击转交筛选', () => {
    const h = harness();
    const stats = h.root.querySelector('.ab-dock-stats');
    vm.runInContext('DOCK_STAT_CARDS', h.context).forEach(card => stats.appendChild(h.context.statCard(...card)));
    h.view([packet('a', {state: 'FAILED', completed: 6, failed: 2, cancelled: 0, paused: 0, pending: 2})], 'a');
    const chip = category => stats.querySelectorAll('button').find(node => node.dataset.category === category);
    assert.deepEqual(stats.querySelectorAll('button').map(node => node.dataset.category),
        ['completed', 'skipped', 'failed', 'cancelled', 'paused', 'active', 'pending']);
    assert.deepEqual([chip('failed').disabled, chip('cancelled').disabled], [false, true]);
    chip('failed').click();
    assert.deepEqual(h.calls.at(-1), ['filter', 'failed']);
    h.view([packet('a', {state: 'FAILED', completed: 6, failed: 0, pending: 4})], 'a', {filter: 'failed'});
    assert.equal(chip('failed').getAttribute('aria-pressed'), 'true');
    assert.equal(chip('failed').disabled, false, '已选中的类别归零后仍可取消筛选');
    assert.equal(chip('completed').getAttribute('aria-pressed'), 'false');
});

test('刷新详情时包已被清空，重新加载列表并保留实际清空数量', async () => {
    const f = fixture('alt');
    f.c.setDockStatus = f.c.setStatus;
    f.queue.packets.push(header('old'));
    await f.mount();
    let read, rejectRead;
    const started = new Promise(resolve => { read = resolve; });
    f.respond((req, fallback) => {
        if (req.url.includes('/old/items') && !rejectRead) {
            read();
            return new Promise(resolve => { rejectRead = () => resolve(Response.json(
                {code: 'batch.not-found', error: 'gone'}, {status: 404})); });
        }
        if (req.method === 'POST' && req.url.includes('/queue/clear-submitted?')) {
            f.queue.packets.length = 0;
            return {cleared: 1, stopping: []};
        }
        return fallback(req);
    });
    f.emit('old', null, 'changed');
    const refresh = f.flush();
    await started;
    assert.equal(await f.api.clear(), true);
    rejectRead();
    await refresh;
    await f.flush();
    assert.equal(f.api.selectedPacket(), undefined);
    assert.deepEqual(f.messages.map(entry => [entry.message.key, entry.message.args.count, entry.tone]),
        [['packet.cleared-all', 1, 'success']]);
});
test('队列响应的等待执行数交给视图，清空后队列仍暂停，等待数随列表归零', async () => {
    const f = fixture();
    f.c.setDockStatus = f.c.setStatus;
    f.queue.packets.push(header('a', {state: 'QUEUED'}), header('b', {state: 'QUEUED'}), header('c'));
    const views = [];
    f.api.setView(model => views.push(model));
    await f.mount();
    assert.deepEqual([views.at(-1).paused, views.at(-1).queue.waiting], [true, 2]);
    f.respond((req, fallback) => {
        if (req.method !== 'POST' || !req.url.includes('/queue/clear-submitted?')) return fallback(req);
        f.queue.packets.length = 0;
        return {cleared: 3, stopping: []};
    });
    assert.equal(await f.api.clear(), true);
    await f.flush();
    assert.deepEqual([views.at(-1).paused, views.at(-1).queue.waiting, views.at(-1).packets.length], [true, 0, 0]);
    f.api.close();
});

test('登记视图后客户端按所选下载包与页码读取作品并通知视图', async () => {
    const f = fixture();
    f.queue.packets.push(header('a', {total: 60}), header('b', {total: 2}));
    f.queue.items.set('a', Array.from({length: 60}, (_, i) => work(i)));
    f.queue.items.set('b', [work('x'), work('y')]);
    const views = [];
    f.api.setView(model => views.push(model));
    assert.equal(views.at(-1).loaded, false);
    await f.mount();
    assert.equal(f.root.querySelector('select'), null, '登记视图后不再挂载通用表单面板');
    assert.equal(views.at(-1).selected.id, 'a');
    // 合并显示默认开启，列表读取分组接口；没有自动提交组时每个下载包各自成行。
    assert.ok(f.requests.some(req => req.url === endpoint + '/groups?offset=0&limit=20&finishedLast=true'));
    assert.deepEqual({...views.at(-1).itemPage}, {offset: 0, limit: 50, total: 60});
    f.api.page('item', 1);
    assert.ok([...f.timers.values()].some(task => task.delay === 0));
    await f.flush();
    assert.ok(f.requests.some(req => req.url === endpoint + '/a/items?offset=50&limit=50&finishedLast=true'));
    assert.equal(views.at(-1).itemPage.offset, 50);
    assert.equal(f.api.select('a'), false);
    assert.equal(f.api.select('missing'), false);
    assert.equal(f.api.select('b'), true);
    assert.ok([...f.timers.values()].some(task => task.delay === 0));
    assert.equal(views.at(-1).selected.id, 'b');
    assert.equal(views.at(-1).itemPage.offset, 0);
    await f.flush();
    assert.ok(f.requests.some(req => req.url === endpoint + '/b/items?offset=0&limit=50&finishedLast=true'));
    assert.equal(f.state.queue.map(row => row.packetId).join(), 'b,b');
    f.api.close();
});

test('作品筛选按计数类别读取，再点同一类别取消，切换下载包清除筛选', async () => {
    const f = fixture();
    f.queue.packets.push(header('a', {total: 3}), header('b', {total: 1}));
    f.queue.items.set('a', [work(1, 'failed'), work(2), work(3)]);
    f.queue.items.set('b', [work(4)]);
    const views = [];
    f.api.setView(model => views.push(model));
    await f.mount();
    const lastItems = id => f.requests.filter(req => req.url.includes('/' + id + '/items')).at(-1).url;
    f.api.filter('failed');
    assert.equal(views.at(-1).filter, 'failed');
    await f.flush();
    assert.equal(lastItems('a'), endpoint + '/a/items?offset=0&limit=50&finishedLast=true&category=failed');
    f.api.filter('failed');
    assert.equal(views.at(-1).filter, null);
    await f.flush();
    assert.equal(lastItems('a'), endpoint + '/a/items?offset=0&limit=50&finishedLast=true');
    f.api.filter('pending');
    assert.equal(f.api.select('b'), true);
    assert.equal(views.at(-1).filter, null);
    await f.flush();
    assert.equal(lastItems('b'), endpoint + '/b/items?offset=0&limit=50&finishedLast=true');
    f.api.close();
});

test('删除所选下载包时自动切换到下一包并清除失效筛选', async () => {
    const f = fixture();
    f.queue.packets.push(header('a', {failed: 1}), header('b', {pending: 1}));
    f.queue.items.set('a', [work(1, 'failed')]);
    f.queue.items.set('b', [work(2)]);
    f.respond((request, next) => {
        if (request.method === 'DELETE' && request.url === endpoint + '/a') {
            f.queue.packets.shift();
            f.queue.items.delete('a');
            return null;
        }
        return next(request);
    });
    let model;
    f.api.setView(view => { model = view; });
    await f.mount();
    f.api.filter('failed');
    await f.flush();
    assert.equal(model.filter, 'failed');

    assert.equal(await f.api.command('delete'), true);
    await f.flush();

    assert.equal(model.selected.id, 'b');
    assert.equal(model.filter, null);
    assert.equal(f.requests.filter(req => req.url.includes('/b/items')).at(-1).url,
        endpoint + '/b/items?offset=0&limit=50&finishedLast=true');
    assert.equal(f.state.queue[0].workKey.id, '2');
    f.api.close();
});

test('指针或焦点在作品列表内时推迟完成项沉底，离开后应用；用户操作与翻页立即应用', async () => {
    const f = fixture();
    f.queue.packets.push(header('a', {total: 3}));
    f.queue.items.set('a', [work(1, 'running'), work(2), work(3)]);
    let hold = false;
    f.api.setOrderHold(() => hold);
    await f.mount();
    const order = () => f.state.queue.map(row => row.workKey.id).join();
    assert.equal(order(), '1,2,3');
    const first = f.state.queue[0];
    hold = true;
    f.queue.items.set('a', [work(2), work(3), work(1, 'downloaded')]);
    f.emit('a', {workType: 'illust', id: '1'}, 'downloaded');
    await f.flush();
    assert.equal(order(), '1,2,3', '正要点击的行不移走');
    assert.equal(f.state.queue[0], first);
    assert.equal(first.status, 'completed', '已显示的行仍原位更新状态');
    f.api.releaseOrder();
    assert.equal(order(), '1,2,3', '仍在列表内时不应用');
    hold = false;
    f.api.releaseOrder();
    await f.flush();
    assert.equal(order(), '2,3,1');
    // 用户自己的操作要立即看到结果，即使指针还在列表内。
    hold = true;
    f.queue.items.set('a', [work(3), work(2), work(1, 'downloaded')]);
    assert.equal(await f.api.command('retry', f.state.queue[0]), true);
    await f.flush();
    assert.equal(order(), '3,2,1');
    f.api.close();
});
