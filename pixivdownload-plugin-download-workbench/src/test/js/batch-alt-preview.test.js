'use strict';

const assert = require('node:assert/strict');
const {test} = require('node:test');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const vm = require('node:vm');
const {MiniElement} = require('./workbench-test-dom');

function previewContext(localStorage) {
    const root = new MiniElement('body');
    root.id = 'abModePanel';
    const selectionBar = new MiniElement('div');
    selectionBar.id = 'abSelectionBar';
    selectionBar.hidden = true;
    selectionBar.append = (...children) => children.forEach(child => selectionBar.appendChild(child));
    Object.defineProperty(selectionBar, 'firstChild', {get: () => selectionBar.children[0]});
    root.appendChild(selectionBar);
    const document = {
        addEventListener() {},
        getElementById: id => root.querySelector('#' + id),
        querySelectorAll: selector => root.querySelectorAll(selector),
        createElement(tag) {
            const node = new MiniElement(tag);
            node.append = (...children) => children.forEach(child => node.appendChild(child));
            node.style.setProperty = () => {};
            return node;
        }
    };
    const context = vm.createContext({document, console, localStorage, state: {mode: 'search'},
        QUICK_FETCH_MODE: 'quick-fetch', SINGLE_IMPORT_MODE: 'single-import',
        applyThumbHue() {}, chromeState: {}, addEventListener() {},
        searchState: {kind: 'illust', word: 'sample'}, extraFilters: {}, dockState: {},
        workTypeMeta: () => ({cls: 'illust', label: 'Illustration'}),
        getSearchBookmarkCount: item => item.bookmarkCount ?? null,
        summaryJoin: values => values.join(' · '),
        queueHas: () => false
    });
    context.window = context;
    for (const name of ['../pixiv-batch/queue-display.js', 'alt-core.js', 'alt-selection.js', 'alt-modes.js']) {
        vm.runInContext(readFileSync(resolve(__dirname, '../../main/resources/static/pixiv-batch-alt', name), 'utf8'), context);
    }
    context.bt = (key, _fallback, args) => [key, ...Object.values(args || {})].join(' ');
    return {context, root};
}

test('preview toggles the matching candidate or submitted packet outside the selected page', async () => {
    const {context} = previewContext();
    const work = {workType: 'novel', id: '42'};
    const row = {dataset: {workId: 'n42', kind: 'novel'}};
    context.document.querySelectorAll = () => [row];
    context.setTimeout = setTimeout;
    context.clearTimeout = clearTimeout;
    const writes = [];
    const feedback = [];
    let matches;
    context.syncAllResultsQueueState = () => {};
    context.abToast = (_, message) => feedback.push(message);
    context.PixivBatch = {packets: {async request(path, method, body) {
        assert.equal(method, 'POST');
        if (path.endsWith('/membership')) return {matches};
        writes.push([path, {...body}]);
        matches = [];
    }}};
    vm.runInContext(readFileSync(resolve(__dirname, '../../main/resources/static/pixiv-batch-alt/alt-candidates.js'), 'utf8'), context);
    const candidates = context.PixivBatch.candidates;
    try {
        for (const candidate of [true, false]) {
            matches = [{key: work, packet: 'other-page', candidate}];
            const refreshed = new Promise(resolve => { context.syncAllResultsQueueState = resolve; });
            candidates.has('n42', 'novel');
            candidates.invalidate(work);
            await refreshed;
            assert.equal(candidates.has('n42', 'novel'), true);
            await context.toggleWorkInQueue({id: 'n42'}, 'novel');
            assert.equal(candidates.has('n42', 'novel'), false);
        }
        assert.deepEqual(writes, [['/other-page/items/delete', work], ['/other-page/items/cancel', work]]);
        assert.deepEqual(feedback, ['queue.toast.removed', 'queue.toast.removed']);
    } finally { candidates.close(); }
});

test('预览切换期间刷新与重复点击不会闪回，失败时恢复已确认的状态', async () => {
    const {context, root} = previewContext({getItem: () => 'direct'});
    const item = {id: 'n42', kind: 'novel'};
    const work = {workType: 'novel', id: '42'};
    const packet = {id: 'draft', state: 'CANDIDATE'};
    let timer, matches = [], mutation, delayedRead, writes = 0;
    const flush = () => {
        const callback = timer;
        timer = null;
        return callback?.();
    };
    Object.assign(context, {
        setTimeout(fn) { timer = fn; return 1; }, clearTimeout() {}, normalizeAuthorId: () => null,
        abToast() {}, setDockStatus() {},
        PixivBatch: {packets: {request: async path => {
            if (path.endsWith('/membership')) {
                const response = {matches};
                const delay = delayedRead;
                delayedRead = null;
                if (delay) await delay.promise;
                return response;
            }
            assert.equal(path, '/draft/items/delete');
            writes++;
            await mutation.promise;
            matches = [];
            return null;
        }}},
        addItemsToQueue: async (_ids, _metadata, _source, _username, _authorId, _authorName, onAccepted) => {
            writes++;
            await mutation.promise;
            matches = [{key: work, packet: packet.id, candidate: true}];
            onAccepted(packet);
            return 1;
        }
    });
    vm.runInContext(readFileSync(resolve(__dirname, '../../main/resources/static/pixiv-batch-alt/alt-candidates.js'), 'utf8'), context);
    const candidates = context.PixivBatch.candidates;
    context.queueHas = candidates.has;
    const card = context.workCard(item);
    root.appendChild(card);
    const check = card.querySelector('.ab-work-select'), button = card.querySelector('.ab-work-enqueue');
    const verify = (checked, busy) => {
        context.syncAllResultsQueueState();
        assert.equal(check.checked, checked);
        assert.equal(card.classList.contains('in-queue'), checked);
        assert.equal(button.getAttribute('aria-pressed'), String(checked));
        assert.equal(check.disabled, busy);
        assert.equal(button.disabled, busy);
    };
    verify(false, false);
    await flush();
    for (const [target, fail] of [[true, true], [true, false], [false, true], [false, false]]) {
        mutation = Promise.withResolvers();
        const stale = delayedRead = Promise.withResolvers();
        candidates.invalidate(work);
        const refresh = flush();
        const before = writes;
        check.checked = target;
        check.dispatchEvent({type: 'change'});
        await new Promise(resolve => setImmediate(resolve));
        verify(target, true);
        await context.toggleWorkInQueue(item, item.kind);
        candidates.invalidate(work);
        verify(target, true);
        assert.equal(writes, before + 1);
        if (fail) mutation.reject(new Error('failed'));
        else mutation.resolve();
        await new Promise(resolve => setImmediate(resolve));
        verify(fail ? !target : target, false);
        stale.resolve();
        await refresh;
        verify(fail ? !target : target, false);
    }
    candidates.close();
});

test('User 单张卡片及跨页选择入队保存目标用户名，切换页面不会改成作者或新用户', async () => {
    const {context, root} = previewContext();
    const stage = context.document.createElement('div');
    stage.id = 'abUserStage'; root.appendChild(stage);
    Object.assign(context, {
        PixivBatchAlt: {queue: {}, modes: {}},
        state: {mode: 'user', queue: [], settings: {}},
        userState: {source: 'pixiv', kind: 'illust', userId: '7', username: 'Target user',
            items: [], rawItems: [{}], page: 1, pageSize: 30, total: 60},
        altAcquisition: () => ({}), hasExtraSearchFilter: () => false,
        normalizeAuthorId: value => value == null ? null : Number(value),
        pixivCancelWorkKey: value => 'illust:' + value,
        updateStats() {}, saveQueue() {}, renderQueue() {}, abToast() {}
    });
    for (const name of ['alt-queue-model.js', 'alt-mode-discovery.js']) {
        vm.runInContext(readFileSync(resolve(__dirname, '../../main/resources/static/pixiv-batch-alt', name), 'utf8'), context);
    }
    context.syncAllResultsQueueState = () => {};
    context.saveQueue = () => {};
    for (const [id, kind] of [['42', 'illust'], ['n43', 'novel']]) {
        context.userState.items = [{id, kind, userId: '99', userName: 'Work author'}];
        context.renderUserStage();
        const card = stage.querySelector('.ab-work');
        const checkbox = card.querySelector('.ab-work-select');
        checkbox.checked = true; checkbox.dispatchEvent({type: 'change'});
        context.userState.page++;
        stage.children.slice().forEach(child => stage.removeChild(child));
    }
    context.PixivBatch = {packets: {enqueue: async items => {
        context.state.queue.push(...items);
        return items.length;
    }}};
    context.addItemsToQueue = (ids, meta, source, username) => context.PixivBatch.packets.enqueue(
        meta.map((item, index) => ({...item, id: ids[index], source, username})));
    await context.enqueueSelectedWorks();
    assert.equal(context.state.queue.length, 2);
    assert.ok(context.state.queue.every(item => item.username === 'Target user' && item.authorName === 'Work author'));
    context.userState.items = [{id: '44', kind: 'illust', userId: '99', userName: 'Another author'}];
    context.renderUserStage();
    const button = stage.querySelector('.ab-work-enqueue');
    context.userState.username = 'Next user'; context.userState.userId = '8'; context.state.mode = 'search';
    button.dispatchEvent({type: 'click', stopPropagation() {}});
    const queued = context.state.queue.find(item => item.id === '44');
    assert.equal(queued.source, 'user');
    assert.equal(queued.username, 'Target user');
    assert.equal(queued.authorName, 'Another author');
});

test('预览收起跨重绘保留，分页一起隐藏，各预览独立', () => {
    const {context, root} = previewContext();
    const options = {previewKey: 'search', page: 1, totalPages: 2, total: 4, onPage() {}, onEnqueueAll() {}};
    const bar = context.enqueueBar(options);
    const grid = context.worksGrid([{id: '1', title: 'Test'}], options);
    const pages = context.paginationBar(options);
    root.appendChild(bar); root.appendChild(grid); root.appendChild(pages);
    const collapse = bar.querySelector('.ab-preview-toggle');
    collapse.dispatchEvent({type: 'click'});
    assert.equal(grid.hidden, true);
    assert.equal(pages.hidden, true);
    assert.equal(collapse.getAttribute('aria-expanded'), 'false');
    const replacement = context.worksGrid([{id: '2'}], options);
    assert.equal(replacement.hidden, true);
    assert.equal(context.worksGrid([], {previewKey: 'user'}).hidden, false);
    root.appendChild(replacement);
    collapse.dispatchEvent({type: 'click'});
    assert.equal(replacement.hidden, false);
    assert.equal(pages.hidden, false);
});

test('入队提示跟随真实队列状态，小说卡片保留元数据和可展开详情', () => {
    const {context, root} = previewContext();
    const card = context.workCard({id: 'n12', kind: 'novel', title: 'Example', userName: 'Author',
        wordCount: 1200, bookmarkCount: 4, isOriginal: true, uploadTimestamp: Date.UTC(2026, 8, 27),
        readingTimeSeconds: 300, tags: ['tag-a']});
    root.appendChild(card);
    const enqueue = card.querySelector('.ab-work-enqueue');
    const enqueueLabel = enqueue.title;
    assert.ok(enqueueLabel);
    assert.equal(enqueue.parentNode, card.querySelector('.ab-work-info'));
    assert.match(card.querySelector('.ab-work-meta').textContent, /1,200/);
    const details = card.querySelector('.ab-work-details').querySelector('p').textContent;
    assert.match(details, /2026/);
    assert.match(details, /tag-a/);
    context.queueHas = () => true;
    context.syncAllResultsQueueState();
    assert.equal(enqueue.title, 'queue.remove');
    assert.equal(enqueue.title, enqueue.getAttribute('aria-label'));
    assert.equal(enqueue.getAttribute('aria-pressed'), 'true');
    context.queueHas = () => false;
    context.syncAllResultsQueueState();
    assert.equal(enqueue.title, enqueueLabel);
});

test('重复队列刷新及语言切换不重建未变入队图标', () => {
    const {context, root} = previewContext();
    const card = context.workCard({id: '1', title: 'Work'});
    root.appendChild(card);
    const button = card.querySelector('.ab-work-enqueue');
    const initial = button.children[0];
    const icon = context.abIcon;
    let builds = 0;
    context.abIcon = name => { builds++; return icon(name); };
    for (let i = 0; i < 4; i++) context.syncAllResultsQueueState();
    assert.equal(builds, 0);
    assert.equal(button.children[0], initial);
    context.queueHas = () => true;
    context.syncAllResultsQueueState();
    assert.equal(builds, 1);
    const previous = button.getAttribute('aria-label');
    context.bt = key => 'next:' + key;
    for (let i = 0; i < 4; i++) context.syncAllResultsQueueState();
    assert.equal(builds, 1);
    assert.notEqual(button.getAttribute('aria-label'), previous);
    assert.equal(button.getAttribute('aria-pressed'), 'true');
});

test('已知总页数可跳页，非法页码不请求，游标分页只允许逐页浏览', () => {
    const {context} = previewContext();
    const calls = [];
    const bar = context.paginationBar({page: 2, totalPages: 8, total: 80, onPage: p => calls.push(p)});
    const jump = bar.querySelector('.ab-page-jump');
    const page = jump.querySelector('input');
    for (const value of ['', '0', '9', '1.5', 'no', '2']) {
        page.value = value;
        jump.dispatchEvent({type: 'submit', preventDefault() {}});
    }
    assert.deepEqual(calls, []);
    page.value = '6';
    jump.dispatchEvent({type: 'submit', preventDefault() {}});
    assert.deepEqual(calls, [6]);
    for (const label of ['common.page.first', 'common.page.last']) {
        bar.querySelectorAll('button').find(node => node.textContent === label).dispatchEvent({type: 'click'});
    }
    assert.deepEqual(calls, [6, 1, 8]);
    assert.equal(context.paginationBar({page: 2, hasNext: true, onPage() {}}).querySelector('.ab-page-jump'), null);
});

test('操作模式切换不提交选择，直接模式的复选框与卡片均保留入队反馈并阻止重复添加', async () => {
    const {context, root} = previewContext();
    const queued = new Set();
    const added = [];
    const notices = [];
    let accept = true;
    context.queueHas = id => queued.has(id);
    context.normalizeAuthorId = id => id || null;
    context.abToast = (level, message) => notices.push({level, message});
    context.addItemsToQueue = (ids, metadata) => {
        if (!accept || ids.every(id => queued.has(id))) return 0;
        ids.forEach(id => queued.add(id));
        added.push(...metadata);
        return ids.length;
    };
    const bar = context.enqueueBar({pageEnabled: true, onEnqueueAll() {}});
    const grid = context.worksGrid([
        {id: '1', title: 'Draft'}, {id: '2', title: 'Image'},
        {id: 'n3', kind: 'novel', title: 'Book', seriesId: 7, seriesOrder: 3, tags: ['tag']}
    ]);
    root.appendChild(bar); root.appendChild(grid);
    const cards = grid.querySelectorAll('.ab-work');
    const click = node => node.dispatchEvent({type: 'click', stopPropagation() {}});
    const choose = card => {
        const checkbox = card.querySelector('.ab-work-select');
        checkbox.checked = !checkbox.checked;
        checkbox.dispatchEvent({type: 'change'});
    };
    context.syncAllResultsQueueState();
    click(cards[0]);
    assert.equal(context.currentWorkSelection().size, 1);
    assert.equal(queued.size, 0);
    const modes = bar.querySelectorAll('[data-work-mode]');
    assert.equal(bar.children[bar.children.indexOf(bar.querySelector('.ab-preview-toggle')) - 1],
        modes[0].parentNode, '切换位于预览收起按钮左侧');
    click(modes[1]);
    assert.equal(modes[1].getAttribute('aria-pressed'), 'true');
    assert.equal(context.currentWorkSelection().size, 1);
    assert.equal(queued.size, 0, '切换不会提交原有批量草稿');
    assert.equal(root.querySelector('#abSelectionBar').hidden, true);
    assert.equal(bar.querySelector('.ab-select-page').hidden, true);
    assert.ok(cards.every(card => card.querySelector('.ab-work-enqueue').hidden));
    choose(cards[1]);
    click(cards[2]);
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual([...queued], ['2', 'n3']);
    assert.equal(added[1].kind, 'novel');
    assert.equal(added[1].seriesOrder, 3);
    assert.equal(cards[2].querySelector('.ab-work-select').checked, true);
    assert.match(cards[2].querySelector('.ab-work-select').title, /queue\.remove/);
    choose(cards[2]);
    click(cards[2]);
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(added.map(item => item.id), ['2', 'n3']);
    cards[2].dispatchEvent({type: 'click', target: cards[2].querySelector('summary')});
    assert.equal(added.length, 2, '重复点击和展开详情均不追加作品');
    accept = false;
    choose(cards[0]);
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(cards[0].querySelector('.ab-work-select').checked, false);
    assert.equal(notices.filter(note => note.level === 'success').length, 2);
    const nextPage = context.workCard({id: '4'});
    assert.equal(nextPage.querySelector('.ab-work-enqueue').hidden, true);
    click(modes[0]);
    assert.equal(root.querySelector('#abSelectionBar').hidden, false);
    assert.equal(cards[0].querySelector('.ab-work-select').checked, true);
    assert.equal(cards[1].querySelector('.ab-work-select').disabled, false, '作品可随另一次入队动作重新选择');
    assert.equal(cards[1].querySelector('.ab-work-enqueue').hidden, false);
});

test('操作模式在重新打开后恢复，未知值和存储不可用时仍可正常使用', () => {
    const values = new Map();
    const storage = {
        getItem: key => values.get(key) ?? null,
        setItem: (key, value) => values.set(key, value)
    };
    const open = localStorage => {
        const {context, root} = previewContext(localStorage);
        const controls = context.workInteractionModeControl();
        root.appendChild(controls);
        const buttons = controls.querySelectorAll('button');
        const active = () => buttons.find(button => button.getAttribute('aria-pressed') === 'true').dataset.workMode;
        const select = mode => buttons.find(button => button.dataset.workMode === mode).dispatchEvent({type: 'click'});
        return {context, active, select};
    };
    const first = open(storage);
    assert.equal(first.active(), 'select');
    first.select('direct');
    const restored = open(storage);
    assert.equal(restored.active(), 'direct');
    assert.equal(restored.context.workCard({id: '1'}).querySelector('.ab-work-enqueue').hidden, true);
    assert.equal(restored.context.currentWorkSelection().size, 0, '恢复模式不恢复或提交作品选择');
    restored.select('select');
    assert.equal(open(storage).active(), 'select');
    for (const value of ['', 'unknown', '{"mode":"direct"}']) {
        const invalid = open({getItem: () => value});
        assert.equal(invalid.active(), 'select');
    }
    const unavailable = open({
        getItem() { throw new Error('Storage blocked'); },
        setItem() { throw new Error('Storage blocked'); }
    });
    assert.equal(unavailable.active(), 'select');
    unavailable.select('direct');
    assert.equal(unavailable.active(), 'direct');
    const readOnly = open({getItem: () => 'direct', setItem() { throw new Error('Quota exceeded'); }});
    assert.equal(readOnly.active(), 'direct');
    readOnly.select('select');
    assert.equal(readOnly.active(), 'select');
});
