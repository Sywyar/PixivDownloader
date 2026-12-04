'use strict';

// 新版下载页的下载包工作区：逐状态的可用操作、原因说明、列表节点复用、分页、角标与焦点。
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
        command: async action => { calls.push(['command', action]); return true; }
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
    const current = context.el('div', 'ab-current');
    current.id = 'abCurrentCard';
    const list = context.el('div', 'ab-queue-list');
    list.id = 'abQueueList';
    root.append(context.buildQueueBar(), context.buildPacketWorkspace(stats, current, list));
    const get = id => document.getElementById(id);
    function view(packetsList, selectedId, extra = {}) {
        selected = packetsList.find(p => p.id === selectedId) || null;
        context.renderPacketView({loaded: true, packets: packetsList, selected, paused: false,
            settings: {concurrency: 2, intervalMs: 1500},
            packetPage: {offset: 0, limit: 20, total: packetsList.length},
            itemPage: {offset: 0, limit: 50, total: selected ? selected.total : 0}, ...extra});
    }
    const visible = () => ['abPacketPause', 'abPacketResume', 'abBtnRetry', 'abPacketBind', 'abPacketCancel']
        .filter(id => !get(id).hidden);
    const primary = () => visible().filter(id => get(id).classList.contains('ab-btn--primary'));
    return {context, document, root, get, view, calls, confirms, toasts, visible, primary, renders: () => renders};
}

test('导出全部与导出未下载沿用列表分组，各组内保留原顺序', async () => {
    const {context} = harness();
    const rows = ['completed', 'failed', 'skipped', 'paused', 'pending', 'completed'].map((status, i) => ({
        status, title: String(i), canonicalUrl: 'https://example.test/' + i
    }));
    context.PixivBatch.packets.allWorks = async () => rows;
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
    const cases = [
        [{state: 'RUNNING', active: 1}, ['abPacketPause', 'abPacketCancel'], ['abPacketPause'], true],
        [{state: 'QUEUED'}, ['abPacketPause', 'abPacketCancel'], ['abPacketPause'], false],
        [{state: 'PAUSING', active: 1}, ['abPacketPause', 'abPacketCancel'], ['abPacketPause'], true],
        [{state: 'PAUSED'}, ['abPacketResume', 'abPacketCancel'], ['abPacketResume'], false],
        [{state: 'PAUSED', failed: 2}, ['abPacketResume', 'abBtnRetry', 'abPacketCancel'], ['abPacketResume'], false],
        [{state: 'FAILED', failed: 2, code: 'batch.work-failed'}, ['abPacketResume', 'abBtnRetry'], ['abBtnRetry'], false],
        [{state: 'SUSPENDED', code: 'batch.credentials-required'}, ['abPacketBind'], ['abPacketBind'], false],
        [{state: 'SUSPENDED', code: 'schedule.error.source-publication-changed'}, [], [], false],
        [{state: 'RETRY_LATER', retryAfterMillis: 90000}, ['abPacketResume'], ['abPacketResume'], false],
        [{state: 'COMPLETED', completed: 10, pending: 0}, [], [], false]
    ];
    for (const [overrides, shown, main, active] of cases) {
        h.view([packet('a', overrides)], 'a');
        const label = overrides.state + (overrides.code ? ' ' + overrides.code : '');
        assert.deepEqual(h.visible(), shown, label);
        assert.deepEqual(h.primary(), main, label);
        assert.equal(h.get('abPacketDelete').disabled, active, label);
        assert.equal(h.get('abPacketDelete').getAttribute('title'), active ? 'packet.delete-busy' : null, label);
        assert.equal(h.get('abCurrentCard').hidden, !active, label);
    }
    h.view([packet('a', {state: 'PAUSING'})], 'a');
    assert.equal(h.get('abPacketPause').disabled, true, '暂停中的下载包不重复提交暂停');
    h.view([packet('a', {state: 'PAUSED', code: 'batch.credentials-required'})], 'a');
    assert.equal(h.get('abPacketBindMenu').hidden, true, '主按钮已是绑定凭据时菜单不重复');
    h.view([packet('a', {state: 'PAUSED'})], 'a');
    assert.equal(h.get('abPacketBindMenu').hidden, false);
});

test('原因说明只显示本地化文案，来源插件原因交给来源词典，未知原因不回显机器码', () => {
    const h = harness();
    const banner = () => [h.get('abPacketBanner').hidden, h.get('abPacketBanner').dataset.tone,
        h.get('abPacketBanner').children[1].textContent, h.get('abPacketBanner').children[2].textContent];
    h.view([packet('a', {state: 'FAILED', failed: 1, code: 'batch.work-failed'})], 'a');
    assert.deepEqual(banner(), [false, 'danger', 'packet.reason.batch.work-failed', '']);
    h.view([packet('a', {state: 'SUSPENDED', code: 'plugin.reason.rate'})], 'a');
    assert.deepEqual(banner(), [false, 'warn', 'Plugin says slow down', '']);
    h.view([packet('a', {state: 'SUSPENDED', code: 'vendor.internal.x9'})], 'a');
    assert.deepEqual(banner(), [false, 'warn', 'packet.reason.unknown', '']);
    assert.ok(!h.root.querySelectorAll('p').some(node => node.textContent.includes('vendor.internal.x9')));
    h.view([packet('a', {state: 'RETRY_LATER', retryAfterMillis: 90000})], 'a');
    const [hidden, tone, text, hint] = banner();
    assert.deepEqual([hidden, tone, text], [false, 'warn', 'packet.reason.retry-later']);
    assert.match(hint, /^packet\.retry-after \{"duration":"2 minutes"\}$/);
    h.view([packet('a', {state: 'PAUSED'})], 'a');
    assert.equal(h.get('abPacketBanner').hidden, true);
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
    assert.deepEqual(segments, ['40.00%', '0.00%', '10.00%', '10.00%']);
    assert.equal(h.get('abPacketName').textContent, 'Packet b');
    assert.equal(h.get('abPacketSource').textContent, 'Link import');
    assert.equal(h.get('abPacketProgressText').textContent, 'packets.processed {"done":5,"total":10}');
    assert.equal(h.get('abPacketBar').getAttribute('aria-valuenow'), '50');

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
    h.context.state.queue = [{packetId: 'a'}];
    h.view([packet('a', {state: 'PAUSED'}), packet('b')], 'b');
    assert.equal(h.renders() - start, 3);
    assert.equal(h.get('abQueueList').getAttribute('aria-busy'), 'true');
    h.context.state.queue = [{packetId: 'b'}];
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
        {packetPage: {offset: 0, limit: 20, total: 3}});
    assert.equal(h.get('abDockBadge').textContent, '9+');
    assert.equal(h.get('abDockBadge').hidden, false);
    assert.equal(h.get('abQueueLamp').className, 'ab-lamp ab-lamp--blue');
    assert.equal(h.get('abQueueLamp').lastChild.textContent, 'dock.queue-running');
    h.context.state.isPaused = true;
    h.context.syncQueueBar();
    assert.equal(h.get('abQueueLamp').className, 'ab-lamp ab-lamp--gray');
    assert.equal(h.get('abQueueLamp').lastChild.textContent, 'dock.queue-paused');
});

test('队列开关只显示当前可执行的一项，语言切换复用按钮节点', () => {
    const h = harness();
    const start = h.get('abBtnStart'), pause = h.get('abBtnPause');
    const label = pause.lastChild;
    h.context.state.isRunning = true;
    h.context.updateButtonsState();
    assert.deepEqual([start.hidden, start.disabled, pause.hidden, pause.disabled], [true, true, false, false]);
    assert.equal(label.textContent, 'dock.pause');
    h.context.state.isPaused = true;
    h.context.updateButtonsState();
    assert.deepEqual([start.hidden, pause.hidden], [false, true], '暂停后正在收尾的作品不会隐藏继续入口');
    h.context.state.isPaused = false;
    h.context.window.PixivBatch.candidates = {count: 1};
    h.context.updateButtonsState();
    assert.deepEqual([start.hidden, pause.hidden], [false, false], '已有运行任务仍可提交候选');
    h.context.state.isRunning = false;
    h.context.state.isPaused = true;
    h.context.updateButtonsState();
    assert.deepEqual([start.hidden, pause.hidden], [false, true]);
    vm.runInContext("pageI18n = {lang: 'en-US', t: key => 'Translated ' + key};", h.context);
    h.context.refreshAltText();
    assert.equal(h.get('abBtnPause').lastChild, label);
    assert.equal(label.textContent, 'Translated batch-alt:dock.pause');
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

test('清空所有下载包紧跟候选包操作，只在确认后提交一次', async () => {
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
    assert.deepEqual(h.calls.filter(call => call[0] === 'command'), []);
    h.context.confirmResult = true;
    clear.click();
    clear.click();
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(h.confirms.length, 2);
    assert.deepEqual(h.calls.filter(call => call[0] === 'command'), [['command', 'queue/clear-submitted']]);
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

test('刷新详情时包已被清空，重新加载列表并保留实际清空数量', async () => {
    const f = fixture('alt');
    f.c.setDockStatus = f.c.setStatus;
    f.queue.packets.push(header('old'));
    await f.mount();
    let read, rejectRead;
    const started = new Promise(resolve => { read = resolve; });
    f.respond((req, fallback) => {
        if (req.url.includes('/old/items')) {
            read();
            return new Promise(resolve => { rejectRead = () => resolve(Response.json(
                {code: 'batch.not-found', error: 'gone'}, {status: 404})); });
        }
        if (req.url.endsWith('/queue/clear-submitted')) {
            f.queue.packets.length = 0;
            return {cleared: 1};
        }
        return fallback(req);
    });
    f.emit('old', null, 'changed');
    const refresh = f.flush();
    await started;
    assert.equal(await f.api.command('queue/clear-submitted'), true);
    rejectRead();
    await refresh;
    await f.flush();
    assert.equal(f.api.selectedPacket(), undefined);
    assert.deepEqual(f.messages.map(entry => [entry.message.key, entry.message.args.count, entry.tone]),
        [['packet.cleared-all', 1, 'success']]);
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
    assert.ok(f.requests.some(req => req.url === endpoint + '?offset=0&limit=20&finishedLast=true'));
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
