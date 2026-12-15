'use strict';

const assert = require('node:assert/strict');
const {test} = require('node:test');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const vm = require('node:vm');
const {MiniElement} = require('./workbench-test-dom');

const staticRoot = resolve(__dirname, '../../main/resources/static/pixiv-batch-alt');

function harness(acquisitions, respond = () => ({})) {
    const calls = [], batches = [], toasts = [];
    const root = new MiniElement('div');
    const document = {
        addEventListener() {},
        getElementById: id => root.querySelector('#' + id),
        querySelector: selector => root.querySelector(selector),
        querySelectorAll: selector => root.querySelectorAll(selector),
        createElement(tag) {
            const node = new MiniElement(tag);
            node.append = (...children) => children.forEach(child => node.appendChild(child));
            node.prepend = (...children) => children.reverse().forEach(child => node.insertBefore(child, node.firstChild));
            node.replaceChildren = (...children) => { node.children.slice().forEach(child => node.removeChild(child)); children.forEach(child => node.appendChild(child)); };
            return node;
        }
    };
    ['abQuickStage', 'abUserStage', 'abSeriesStage', 'abSearchStage'].forEach(id => {
        const stage = document.createElement('div'); stage.id = id; root.appendChild(stage);
    });
    let current = true;
    const runtime = {
        acquisitionList: mode => Object.values(acquisitions[mode] || {}),
        acquisition: (type, mode) => acquisitions[mode]?.[type],
        acquisitionLease() {
            return {signal: new AbortController().signal, isCurrent: () => current,
                assertCurrent() { if (!current) throw new Error('stale activation'); }};
        }
    };
    const c = vm.createContext({document, console, URLSearchParams, Map, Set, AbortController,
        setTimeout, clearTimeout, addEventListener() {},
        PixivBatchAlt: {state: {}, modes: {}}, PixivBatch: {queueTypes: runtime}});
    c.window = c;
    for (const name of ['../pixiv-batch/queue-display.js', 'alt-core.js', '../pixiv-batch/batch-download-defaults.js', '../pixiv-batch/batch-pagination.js', '../pixiv-batch/state-storage.js', 'alt-state.js', '../pixiv-batch/filename-template.js', 'alt-settings.js', 'alt-modes.js',
        'alt-mode-capture.js', 'alt-mode-discovery.js', 'alt-mode-series.js']) {
        vm.runInContext(readFileSync(resolve(staticRoot, name), 'utf8'), c, {filename: name});
    }
    Object.assign(c, {
        bt: (key, _fallback, args) => [key, ...Object.values(args || {})].join(' '),
        altQueueTypes: () => runtime,
        altTypesForSource: mode => Object.values(acquisitions[mode] || {}),
        altAcquisition: (mode, _source, type) => acquisitions[mode]?.[type] || null,
        altTypeLabel: type => type,
        altAcquisitionJson: async (type, mode, spec, operation, context) => {
            calls.push({type, mode, spec, operation, context});
            return respond({type, mode, spec, operation, context});
        },
        altNextCursor: (data, cursor) => {
            if (data.nextCursor == null || String(data.nextCursor) === String(cursor)) throw new Error('stalled cursor');
            return String(data.nextCursor);
        },
        extraFilters: {},
        hasExtraSearchFilter: () => !!c.extraFilters.enabled,
        computeFilteredItems: async (items, filters, _kind, isStale = () => false) =>
            isStale() ? null : {filtered: filters.enabled ? items.filter(item => item.keep) : items,
                stats: {filteredCount: items.length}},
        abConfirm: async () => true,
        abToast: (tone, text) => toasts.push({tone, text}),
        addItemsToQueue: (ids, metas) => { batches.push({ids: Array.from(ids), metas: Array.from(metas)}); return ids.length; },
        renderQuickStage() {}, renderUserStage() {}, renderSeriesStage() {}, renderSearchStage() {}, refreshAltSlots() {},
        syncAllResultsQueueState() {}, storeSet() {}, storeGet: () => null,
        abIconEl: () => document.createElement('span'),
        loadingGrid: () => document.createElement('progress'),
        errorBox: () => document.createElement('aside'),
        enqueueBar: options => { const node = document.createElement('nav'); node.options = options; return node; },
        worksGrid: (items, options) => { const node = document.createElement('section'); node.items = items; node.options = options; return node; },
        paginationBar: options => { const node = document.createElement('footer'); node.options = options; return node; },
    });
    c.run = code => vm.runInContext(code, c);
    return {c, calls, batches, toasts, root, revoke: () => { current = false; }};
}

function quickType(type, extra = {}) {
    return {
        type, pageSize: 2, dataSource: {id: 'fixture'},
        queueId: item => type + ':' + item.id,
        buildQueueMeta: (item, ctx) => ({title: item.title || item.id, kind: type,
            canonicalUrl: item.url, typeData: {owner: type, author: ctx.userId}}),
        buildUserIdsRequest: id => ({endpoint: '/ids/' + id}),
        buildCardsRequest: (id, ids) => ({endpoint: '/cards/' + id, ids}),
        ...extra
    };
}

test('搜索仅接受最新请求的结果和错误，旧筛选结果不会覆盖新输入', async () => {
    const pending = [];
    const type = quickType('image', {buildRequest: ctx => ({word: ctx.word})});
    const h = harness({search: {image: type}}, () => new Promise((resolve, reject) => pending.push({resolve, reject})));
    h.c.run("Object.assign(searchState,{source:'fixture',kind:'image',word:'old'})");
    const old = h.c.runSearch(1);
    h.c.run("searchState.word='new'");
    const latest = h.c.runSearch(2);
    pending[1].resolve({items:[{id:'new'}],page:2});
    await latest;
    pending[0].resolve({items:[{id:'old'}],page:1});
    await old;
    assert.equal(h.c.run('searchState.rawResults[0].id'), 'image:new');
    const failure = h.c.runSearch(3);
    const success = h.c.runSearch(4);
    pending[3].resolve({items:[{id:'current'}],page:4});
    await success;
    pending[2].reject(new Error('old failure'));
    await failure;
    assert.equal(h.c.run('searchState.page'), 4);
    assert.equal(h.c.run('searchState.error'), '');
    let finishFilter;
    h.c.computeFilteredItems = () => new Promise(resolve => { finishFilter = resolve; });
    const filtering = h.c.applySearchFilters();
    const next = h.c.runSearch(5);
    finishFilter({filtered:[{id:'stale'}],stats:{}});
    await filtering;
    assert.notEqual(h.c.run('searchState.results[0]?.id'), 'stale');
    h.c.computeFilteredItems = async items => ({filtered:items,stats:{}});
    pending[4].resolve({items:[{id:'last'}],page:5});
    await next;
    assert.equal(h.c.run('searchState.results[0].id'), 'image:last');
});

test('保存计划入口按来源能力显示，快捷入口缺少具体来源时说明原因', () => {
    const h = harness({});
    h.c.altScheduleSources = () => ({previewForMode:()=>null});
    h.c.altScheduleSourceContext = () => ({});
    h.c.run("isAdmin=true;state.mode='search'");
    assert.equal(h.c.saveScheduleButton(),null);
    h.c.run("state.mode='quick-fetch'");
    const disabled = h.c.saveScheduleButton();
    const header = h.c.modeHeader({icon: 'clock'}, [disabled]);
    assert.equal(disabled.disabled,true);
    assert.equal(header.querySelector('p.ab-mode-hint').textContent, 'schedule.save.quick-hint');
    assert.equal(header.querySelector('.ab-mode-actions').contains(header.querySelector('.ab-mode-hint')), false);
    h.c.altScheduleSources = () => ({previewForMode:()=>({sourceType:'demo'})});
    assert.equal(h.c.saveScheduleButton().disabled,false);
});

for (const choice of ['source', 'submode']) {
    test(`搜索切换 ${choice} 后丢弃旧响应并结束旧加载状态`, async () => {
        let finish, select;
        const acquisition = quickType('image', {buildRequest: () => ({}), buildRangeRequest: () => ({})});
        const h = harness({search: {image: acquisition}}, () => new Promise(resolve => { finish = resolve; }));
        const control = () => h.c.document.createElement('div');
        Object.assign(h.c, {modeHeader: control, filterButton: control, settingsButton: control,
            saveScheduleButton: () => null, altSourcesForMode: () => [{id: 'fixture'}, {id: 'other'}],
            renderStage() {},
            sourceChips: (_sources, _current, callback) => { if (choice === 'source') select = callback; return control(); },
            smallSeg: (options, _current, callback) => {
                if (choice === 'submode' && options.some(option => option[0] === 'batch')) select = callback;
                return control();
            }});
        h.c.run("Object.assign(searchState,{source:'fixture',kind:'image',word:'old'})");
        const old = h.c.runSearch(1);
        h.c.renderSearchMode(h.c.document.createElement('main'));
        assert.equal(typeof select, 'function');
        select(choice === 'source' ? 'other' : 'batch');
        finish({items: [{id: 'old'}], total: 1});
        await old;
        assert.equal(h.c.run('searchState.loading'), false);
        assert.equal(h.c.run('searchState.rawResults.length'), 0);
    });
}

test('快捷动作按贡献的视图分派，清空旧预览并保留动作选择器', () => {
    const acquisition = quickType('image', {actions: {
        'my-illusts': {viewType: 'following-list'},
        folders: {viewType: 'collection-list'},
        works: {viewType: 'works-list'}
    }});
    const h = harness({quick: {image: acquisition}});
    h.c.run("Object.assign(quickState, {source:'fixture', kind:'image'})");
    const selector = h.c.document.createElement('select');
    selector.id = 'abQuickAction';
    h.root.appendChild(selector);
    const stage = h.c.document.getElementById('abQuickStage');
    const calls = [];
    h.c.loadQuickWorks = (action, page) => calls.push(['works', action.id, page]);
    h.c.loadQuickFollowing = (action, offset) => calls.push(['following', action.id, offset]);
    h.c.loadQuickCollections = action => calls.push(['collections', action.id]);
    for (const action of h.c.quickActionDefs()) {
        stage.innerHTML = 'old-preview';
        h.c.run("quickState.allIds=['old'];quickState.pageCursors=new Map([[2,'old']]);quickState.drill={id:'old'}");
        h.c.runQuickAction(action, 3);
        assert.equal(stage.innerHTML, '');
        assert.equal(h.c.document.getElementById('abQuickAction'), selector);
        assert.equal(selector.value, action.id);
        assert.equal(h.c.run('quickState.action'), action.id);
        assert.equal(h.c.run('quickState.allIds.length'), 0);
        assert.equal(h.c.run('quickState.pageCursors.size'), 0);
        assert.equal(h.c.run('quickState.drill'), null);
    }
    assert.deepEqual(calls, [['following', 'my-illusts', 0], ['collections', 'folders'], ['works', 'works', 3]]);
    stage.innerHTML = 'current-preview';
    h.c.runQuickAction(null);
    assert.equal(stage.innerHTML, 'current-preview');
    assert.equal(calls.length, 3);
});

test('快捷获取空作品与越界空页不请求卡片，仍发布完整空结果', async () => {
    for (const [ids, page] of [[[], 1], [['1', '2'], 2]]) {
        const descriptor = {allIdsFastPath: true};
        const acquisition = quickType('image', {buildMyWorksIdsRequest: id => ({endpoint: '/ids/' + id})});
        const h = harness({quick: {image: acquisition}}, ({operation}) => {
            assert.equal(operation, 'ids');
            return {ids};
        });
        h.c.run("Object.assign(quickState, {source:'fixture', kind:'image', uid:'author'})");
        await h.c.loadQuickWorks({id: 'my-works', descriptor}, page);
        assert.equal(h.c.run('quickState.error'), '');
        assert.equal(h.c.run('quickState.loading'), false);
        assert.equal(h.c.run('quickState.items.length'), 0);
        assert.equal(h.c.run('quickState.total'), ids.length);
        assert.equal(h.calls.length, 1);
    }
});

test('关注用户展开支持所有已贡献类型、完整分页和全量入队', async () => {
    const action = {viewType: 'following-list', userWorkTypes: ['image', 'text']};
    const image = quickType('image', {actions: {following: action}});
    const text = quickType('text');
    const h = harness({quick: {image, text}}, ({spec}) =>
        spec.endpoint.startsWith('/ids/') ? {ids: ['1', '2', '3', '4', '5']}
            : {items: spec.ids.map(id => ({id, url: 'https://example.test/' + id}))});
    h.c.run("quickState.source='fixture'; quickState.kind='image'; quickState.action='following'");
    await h.c.drillQuickUser({userId: 'author', userName: 'Writer'});
    assert.equal(h.c.run('quickState.drill.total'), 5);
    assert.deepEqual(Array.from(h.c.run('quickState.drillItems'), i => i.id), ['image:1', 'image:2']);
    await h.c.loadQuickDrillPage(3);
    assert.deepEqual(Array.from(h.c.run('quickState.drillItems'), i => i.id), ['image:5']);
    const stage = h.c.document.getElementById('abQuickStage');
    let slot;
    h.c.refreshAltSlots = () => {
        slot = h.c.extensionSlot('kind-option-quick');
        assert.ok(stage.querySelector('.ab-drill').contains(slot));
    };
    h.c.renderQuickDrill(stage);
    const radio = h.c.document.createElement('input');
    Object.assign(radio, {type: 'radio', value: 'text', checked: true});
    slot.appendChild(radio);
    const loadPage = h.c.loadQuickDrillPage;
    let reload;
    h.c.loadQuickDrillPage = page => (reload = loadPage(page));
    radio.dispatchEvent({type: 'change'});
    assert.ok(reload);
    await reload;
    assert.equal(h.c.run('quickState.kind'), 'image');
    assert.deepEqual(Array.from(h.c.run('quickState.drillItems'), i => i.id), ['text:1', 'text:2']);
    let captured;
    h.c.PixivBatch.packets = {whole: () => { captured = h.c.run('({...quickState.drill})'); return true; }};
    const previews = h.calls.length;
    await h.c.enqueueQuickDrillAll();
    assert.equal(captured.id, 'author');
    assert.equal(captured.kind, 'text');
    assert.equal(h.calls.length, previews);
});

test('空画师列表不请求卡片，保持正常空结果与分页状态', async () => {
    const acquisition = quickType('image', {
        parseInput: value => value,
        fetchIds: async () => [],
        cardsEndpoint: id => '/cards/' + id
    });
    const h = harness({user: {image: acquisition}}, () => {
        throw new Error('empty card request');
    });
    h.c.run("Object.assign(userState, {source:'fixture',kind:'image',input:'author'})");
    await h.c.loadUserWorks(1);
    assert.equal(h.c.run('userState.error'), '');
    assert.equal(h.c.run('userState.loading'), false);
    assert.equal(h.c.run('userState.rawItems.length'), 0);
    assert.equal(h.c.run('userState.total'), 0);
    assert.equal(h.calls.length, 0);
});

for (const step of ['meta', 'page', 'ids', 'cards']) {
    test(`画师 ${step} 迟到成功或失败不覆盖新请求，当前读取仍可完成`, async () => {
        for (const fail of [false, true]) {
            let finish, reject;
            const delayed = () => new Promise((resolve, fail) => { finish = resolve; reject = fail; });
            const acquisition = quickType('image', {
                parseInput: value => value,
                fetchMeta: id => step === 'meta' && id === 'old' ? delayed() : Promise.resolve(id),
                ...(step === 'page' ? {fetchPage: id => id === 'old' ? delayed()
                    : Promise.resolve({items: [{id}], total: 1})}
                    : {fetchIds: id => step === 'ids' && id === 'old' ? delayed() : Promise.resolve([id]),
                        cardsEndpoint: id => '/cards/' + id})
            });
            const h = harness({user: {image: acquisition}}, ({context}) => step === 'cards' && context.userId === 'old'
                ? delayed() : {items: [{id: context.userId}]});
            h.c.run("Object.assign(userState,{source:'fixture',kind:'image',input:'old'})");
            const old = h.c.loadUserWorks(1);
            await new Promise(resolve => setImmediate(resolve));
            assert.equal(typeof finish, 'function');
            h.c.run("userState.input='current'");
            await h.c.loadUserWorks(1);
            if (fail) reject(new Error('old failure'));
            else finish(step === 'meta' ? 'Old author' : step === 'ids' ? ['old'] : {items: [{id: 'old'}], total: 1});
            await old;
            assert.equal(h.c.run('userState.error'), '', String(fail));
            assert.equal(h.c.run('userState.loading'), false);
            assert.equal(h.c.run('userState.userId'), 'current');
            assert.equal(h.c.run('userState.username'), 'current');
            assert.deepEqual(Array.from(h.c.run('userState.items'), item => item.id), ['image:current']);
        }
    });
}

for (const step of ['resolve', 'page']) {
    test(`系列 ${step} 迟到成功或失败不覆盖新请求`, async () => {
        for (const fail of [false, true]) {
            let finish, reject;
            const delayed = () => new Promise((resolve, fail) => { finish = resolve; reject = fail; });
            const acquisition = quickType('image', {
                parseUrl: raw => step === 'resolve' ? {resolveWorkId: raw} : {seriesId: raw},
                resolveSeriesId: id => id === 'old' ? delayed() : Promise.resolve(id),
                apiPath: seriesId => ({seriesId}), buildQueueMeta: item => ({title: item.id})
            });
            const h = harness({series: {image: acquisition}}, ({spec}) => step === 'page' && spec.seriesId === 'old'
                ? delayed() : {items: [{id: spec.seriesId}], series: {title: spec.seriesId}, hasMore: false});
            h.c.run("Object.assign(seriesState,{source:'fixture',kind:'image',url:'old'})");
            const old = h.c.loadSeries(1);
            await new Promise(resolve => setImmediate(resolve));
            assert.equal(typeof finish, 'function');
            h.c.run("seriesState.url='current'");
            await h.c.loadSeries(1);
            if (fail) reject(new Error('old failure'));
            else finish(step === 'resolve' ? 'old' : {items: [{id: 'old'}], series: {title: 'old'}, hasMore: false});
            await old;
            assert.equal(h.c.run('seriesState.error'), '', String(fail));
            assert.equal(h.c.run('seriesState.loading'), false);
            assert.equal(h.c.run('seriesState.info.seriesId'), 'current');
            assert.deepEqual(Array.from(h.c.run('seriesState.items'), item => item.id), ['image:current']);
        }
    });
}

test('快捷过期页不能清空或替换当前分页游标', async () => {
    const pending = [];
    const descriptor = {cursorPaging: true, initialCursor: 'start', buildPageRequest: ctx => ({page: ctx.page})};
    const acquisition = quickType('image', {actions: {works: descriptor}});
    const h = harness({quick: {image: acquisition}}, () => new Promise(resolve => pending.push(resolve)));
    h.c.run("Object.assign(quickState,{source:'fixture',kind:'image',action:'works'})");
    const action = {id: 'works', descriptor};
    const old = h.c.loadQuickWorks(action, 1);
    const current = h.c.loadQuickWorks(action, 1);
    pending[1]({items: [{id: 'current'}], hasMore: true, nextCursor: 'current-tail'});
    await current;
    pending[0]({items: [{id: 'old'}], hasMore: true, nextCursor: 'old-tail'});
    await old;
    assert.equal(h.c.run('quickState.pageCursors.get(2)'), 'current-tail');
    assert.deepEqual(Array.from(h.c.run('quickState.items'), item => item.id), ['image:current']);
});

test('快捷内层过期页不改写当前游标，替换后不再请求旧卡片', async () => {
    for (const paging of [true, false]) {
        const pending = [];
        const acquisition = quickType('image', {initialCursor: 'start',
            actions: {following: {viewType: 'following-list'}},
            ...(paging ? {buildUserPageRequest: (_id, ctx) => ({page: ctx.page})} : {})});
        const h = harness({quick: {image: acquisition}}, () => new Promise(resolve => pending.push(resolve)));
        h.c.run("Object.assign(quickState,{source:'fixture',kind:'image',action:'following',drill:{type:'user',id:'author',kind:'image',loadSeq:0,cursors:new Map()}})");
        const old = h.c.loadQuickDrillPage(1);
        if (paging) {
            const current = h.c.loadQuickDrillPage(1);
            pending[1]({items: [{id: 'current'}], hasMore: true, nextCursor: 'current-tail'});
            await current;
        } else {
            h.c.run('quickState.drill=null');
        }
        pending[0](paging ? {items: [{id: 'old'}], hasMore: true, nextCursor: 'old-tail'} : {ids: ['old']});
        await new Promise(resolve => setImmediate(resolve));
        assert.equal(h.calls.length, paging ? 2 : 1);
        await old;
        if (paging) {
            assert.equal(h.c.run('quickState.drill.cursors.get(2)'), 'current-tail');
            assert.deepEqual(Array.from(h.c.run('quickState.drillItems'), item => item.id), ['image:current']);
        }
    }
});

test('快捷内层开始新分页后旧筛选不发布，当前分页正常完成', async () => {
    let finishPage, finishFilter;
    const acquisition = quickType('image', {initialCursor: 'start',
        actions: {following: {viewType: 'following-list'}}, buildUserPageRequest: () => ({})});
    const h = harness({quick: {image: acquisition}}, () => new Promise(resolve => { finishPage = resolve; }));
    h.c.run("Object.assign(quickState,{source:'fixture',kind:'image',action:'following',drill:{type:'user',id:'author',kind:'image',loadSeq:0,rawItems:[{id:'old'}],cursors:new Map()}})");
    h.c.computeFilteredItems = () => new Promise(resolve => { finishFilter = resolve; });
    const old = h.c.applyQuickDrillFilters(h.c.run('quickState.drill'));
    const current = h.c.loadQuickDrillPage(1);
    finishFilter({filtered: [{id: 'old'}], stats: {}});
    await old;
    assert.equal(h.c.run('quickState.drillItems.length'), 0);
    h.c.computeFilteredItems = async items => ({filtered: items, stats: {}});
    finishPage({items: [{id: 'current'}], hasMore: false});
    await current;
    assert.deepEqual(Array.from(h.c.run('quickState.drillItems'), item => item.id), ['image:current']);
    assert.equal(h.c.run('quickState.drill.loading'), false);
});

test('游标关注作品翻回已访问页使用对应游标，不借用下一页游标', async () => {
    const acquisition = quickType('image', {
        actions: {following: {viewType: 'following-list'}}, initialCursor: 'start',
        buildUserPageRequest: (_id, ctx) => ({endpoint: '/paged', cursor: ctx.cursor}),
    });
    const h = harness({quick: {image: acquisition}}, ({spec}) => spec.cursor === 'start'
        ? {items: [{id: '1'}, {id: '2'}], hasMore: true, nextCursor: 'tail'}
        : {items: [{id: '3'}], hasMore: false});
    h.c.run("quickState.source='fixture'; quickState.kind='image'; quickState.action='following'");
    await h.c.drillQuickUser({userId: 'writer'});
    await h.c.loadQuickDrillPage(2);
    await h.c.loadQuickDrillPage(1);
    assert.deepEqual(h.calls.map(call => call.spec.cursor), ['start', 'tail', 'start']);
    assert.equal(h.c.run('quickState.drill.total'), 3);
});

test('空钻取渲染为空列表，失败可重试且不会持续显示加载动画', async () => {
    const acq = quickType('image', {actions: {following: {viewType: 'following-list'}}});
    const h = harness({quick: {image: acq}}, () => ({ids: []}));
    h.c.run("quickState.kind='image'; quickState.action='following'");
    await h.c.drillQuickUser({userId: 'empty'});
    const stage = h.c.document.createElement('div');
    h.c.renderQuickDrill(stage);
    assert.equal(stage.querySelectorAll('progress').length, 0);
    assert.equal(stage.querySelectorAll('section').length, 1);
    h.c.altAcquisitionJson = async () => { throw new Error('fetch failed'); };
    await h.c.drillQuickUser({userId: 'bad'});
    const retryStage = h.c.document.createElement('div');
    h.c.renderQuickDrill(retryStage);
    assert.equal(retryStage.querySelectorAll('aside').length, 1);
    assert.equal(retryStage.querySelectorAll('progress').length, 0);
});

test('关闭或切换钻取后完成的旧请求不得覆盖新预览', async () => {
    let release;
    const acq = quickType('image', {actions: {following: {viewType: 'following-list'}}});
    const h = harness({quick: {image: acq}}, ({spec}) =>
        spec.endpoint === '/ids/slow' ? new Promise(resolve => { release = resolve; }) : {ids: []});
    h.c.run("quickState.kind='image'; quickState.action='following'");
    const pending = h.c.drillQuickUser({userId: 'slow'});
    await h.c.drillQuickUser({userId: 'new'});
    release({ids: []});
    await pending;
    assert.equal(h.c.run('quickState.drill.id'), 'new');
    assert.equal(h.c.run('quickState.drill.loading'), false);
});

test('系列前后翻页使用各页游标', async () => {
    const series = quickType('image', {
        initialCursor: 'start', parseUrl: () => ({seriesId: 's'}),
        apiPath: (_id, page, context) => ({endpoint: '/series', page, cursor: context.cursor}),
        buildQueueMeta: (item, order, ctx) => ({title: item.id, seriesId: ctx.seriesId, seriesOrder: order})
    });
    const h = harness({series: {image: series}}, ({spec}) => ({
        items: [{id: String(spec.page)}], series: {title: 'S', total: 2},
        hasMore: spec.page === 1, nextCursor: spec.page === 1 ? 'tail' : null
    }));
    h.c.run("Object.assign(seriesState,{source:'fixture',kind:'image',url:'series'})");
    await h.c.loadSeries(1); await h.c.loadSeries(2); await h.c.loadSeries(1);
    assert.deepEqual(h.calls.map(call => call.spec.cursor), ['start', 'tail', 'start']);
});

test('系列浏览关闭后，异步选择的旧失败不显示到当前页面', async () => {
    let rejectSelection, drawer;
    const acquisition = quickType('image', {browser: {
        buildPageRequest: () => ({}), readPage: data => data,
        itemLabel: item => item.id,
        select: () => new Promise((_resolve, reject) => { rejectSelection = reject; })
    }});
    const h = harness({series: {image: acquisition}}, () => ({items: [{id: 'old'}], hasMore: false}));
    h.c.openDrawer = spec => { drawer = spec; };
    await h.c.openSeriesBrowser(acquisition);
    drawer.body.querySelector('.ab-collection-card').click();
    assert.equal(typeof rejectSelection, 'function');
    drawer.beforeClose();
    rejectSelection(new Error('old selection failure'));
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(h.toasts.length, 0);
});

test('范围预览等到确认的翻页间隔，请求替换、关闭、失败重读及计划草稿各自隔离', async () => {
    for (const mode of ['delay', 'replace', 'close', 'retry', 'invalid', 'zero', 'auto', 'draft', 'single']) {
        const f = require('./packet-client-fixture').fixture();
        const search = quickType('image', {buildRangeRequest: ctx => ({endpoint: '/search', ...ctx})});
        const h = harness({search: {image: search}}, ({spec}) => ({...spec, fetchedPages: 1, total: 6, items: []}));
        h.c.PixivBatch.packets = f.api;
        f.state.settings = h.c.run("isAdmin=true; Object.assign(searchState,{source:'fixture',kind:'image',word:'cat',submode:'batch',startPage:1,endPage:3});state.settings");
        const gate = Promise.withResolvers();
        const settle = () => new Promise(resolve => setImmediate(resolve));
        let reads = 0, now = 0;
        h.c.performance = {now: () => now};
        h.c.setTimeout = (done, delay) => { now += delay; done(); };
        f.respond((req, handle) => {
            if (req.url !== '/api/batch/pacing') return handle(req);
            return ++reads === 1 ? gate.promise : {imageDelayMs: 0, pageDelayMs: 100};
        });
        await f.mount();
        if (mode === 'draft') {
            f.c.scheduleState = {editing: {settings: {pageDelayMs: 50}, original: {settings: f.state.settings}}};
            h.c.run('scheduleState.editing = {settings: {pageDelayMs: 50}}');
        }
        if (mode === 'single') h.c.run('searchState.endPage=1');
        const first = h.c.runSearch(1);
        await settle();
        const ranges = () => h.calls.map(({spec}) => [spec.startPage, spec.endPage]);
        if (mode === 'single') assert.deepEqual(ranges(), [[1, 1]]);
        else if (mode === 'draft') assert.equal(now, 100);
        else assert.deepEqual(ranges(), [], mode);
        let replacement;
        if (mode === 'replace') {
            h.c.run("searchState.word='new'");
            replacement = h.c.runSearch(1);
        }
        if (mode === 'close') f.api.close();
        gate.resolve(mode === 'retry' ? Response.json({error: 'pacing unavailable'}, {status: 503})
            : {imageDelayMs: 0, pageDelayMs: mode === 'auto' ? null : mode === 'zero' ? 0 : mode === 'invalid' ? -5 : 100});
        await Promise.all([first, replacement]);
        await settle();
        if (mode === 'retry' || mode === 'invalid') {
            assert.deepEqual(ranges(), []);
            assert.ok(h.c.run('searchState.error'));
            await h.c.runSearch(1);
            assert.equal(reads, 2);
        } else assert.equal(reads, 1);
        if (mode === 'close') assert.deepEqual(ranges(), []);
        else if (mode === 'zero' || mode === 'auto') assert.deepEqual(ranges(), [[1, 3]]);
        else if (mode !== 'single') {
            assert.deepEqual(ranges(), [[1, 1], [2, 2], [3, 3]]);
            assert.equal(now, mode === 'draft' ? 100 : 200);
            if (mode === 'replace') assert.ok(h.calls.every(({spec}) => spec.word === 'new'));
        }
        if (mode === 'zero') {
            h.calls.length = 0;
            await h.c.runSearch(1);
            assert.deepEqual(ranges(), [[1, 1], [2, 2], [3, 3]]);
            assert.equal(now, 200);
            assert.equal(reads, 2);
            f.respond((req, handle) => req.url === '/api/batch/pacing' ? {imageDelayMs: 0, pageDelayMs: 0} : handle(req));
            h.calls.length = 0;
            await h.c.runSearch(1);
            assert.deepEqual(ranges(), [[1, 3]]);
            assert.equal(now, 200);
        }
        f.api.close();
    }
});

test('即时批量搜索不发送计划任务专属负一结束页', async () => {
    const search = quickType('image', {buildRangeRequest: ctx => ({endpoint: '/search', ...ctx})});
    const h = harness({search: {image: search}}, () => ({items: []}));
    h.c.run("isAdmin=true; Object.assign(searchState,{source:'fixture',kind:'image',word:'cat',submode:'batch',startPage:3,endPage:-1})");
    await h.c.runSearch(1);
    assert.equal(h.calls[0].spec.endPage, 3);
    assert.equal(h.c.run('searchState.endPage'), -1, '保留计划快照所用的哨兵输入');
});

test('官方约稿快捷入口使用其专属 ID 请求而非我的作品请求', async () => {
    const acq = quickType('illust', {
        actions: {'my-request-artworks': {allIdsFastPath: true, pageSize: 2,
            buildIdsRequest: () => ({endpoint: '/requests'})}},
        buildMyWorksIdsRequest: () => ({endpoint: '/my-works'})
    });
    const h = harness({quick: {illust: acq}}, ({spec}) =>
        spec.endpoint === '/requests' ? {ids: ['1']} : {items: [{id: '1'}]});
    h.c.run("quickState.kind='illust'; quickState.action='my-request-artworks'; quickState.uid='me'");
    const action = h.c.quickActionDefs()[0];
    await h.c.loadQuickWorks(action, 1);
    assert.equal(h.calls[0].spec.endpoint, '/requests');
    assert.equal(h.c.run('quickState.total'), 1);
});

test('批量页码沿用旧页的逆序交换与无效值处理', () => {
    const h = harness({});
    h.c.run("searchState.startPage=8; searchState.endPage=2");
    h.c.normalizeAltBatchRange();
    assert.equal(h.c.run('searchState.startPage'), 2);
    assert.equal(h.c.run('searchState.endPage'), 8);
    h.c.run("searchState.startPage=0; searchState.endPage=-1");
    h.c.normalizeAltBatchRange();
    assert.equal(h.c.run('searchState.startPage'), 1);
    assert.equal(h.c.run('searchState.endPage'), 1);
});

test('系列浏览支持返回上一页并等待贡献的异步选择', async () => {
    let selected = false, drawer;
    const acquisition = quickType('image', {browser: {
        initialCursor: 'start', pageSize: 1, title: () => 'Collections', loadingLabel: () => 'Loading',
        buildPageRequest: ctx => ({cursor: ctx.cursor}), readPage: data => data,
        itemLabel: item => item.name, select: async item => { await Promise.resolve(); selected = true; return {seriesId: item.id}; }
    }});
    const h = harness({series: {image: acquisition}}, ({spec}) => ({
        items: [{id: spec.cursor === 'start' ? 'a' : 'b', name: 'Collection'}],
        hasMore: spec.cursor === 'start', nextCursor: 'tail'
    }));
    h.c.openDrawer = spec => { drawer = spec; };
    h.c.closeDrawer = () => {};
    h.c.renderStage = () => {};
    h.c.loadSeries = () => {};
    await h.c.openSeriesBrowser(acquisition);
    drawer.body.querySelectorAll('.ab-btn')[1].click();
    await new Promise(resolve => setImmediate(resolve));
    drawer.body.querySelectorAll('.ab-btn')[0].click();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(h.calls.map(call => call.spec.cursor), ['start', 'tail', 'start']);
    drawer.body.querySelector('.ab-collection-card').click();
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(selected, true);
    assert.equal(h.c.run('seriesState.url'), 'a');
});


const {packetSession} = require('./batch-alt-schedule-session-support');

for (const [sourceType, kind, source] of [
    ['my-bookmarks', 'novel', {userId: '81', rest: 'hide'}],
    ['user-new', 'novel', {userId: '32', username: 'Followed artist'}],
    ['user-request', 'illust', {userId: '54'}],
    ['follow-latest', 'illust', {r18: true}],
    ['collection', 'mixed', {collectionId: '76'}]
]) {
    test('快捷完整来源只提交一次定义并保留贡献的身份和范围 ' + sourceType, async t => {
        const h = packetSession(t);
        h.run("state.mode='quick-fetch';quickState.kind='illust';state.settings.skipHistory=true;extraFilters.bookmarkMin=12;");
        const result = await h.context.PixivBatch.packets.whole(undefined, {mode: 'quick-fetch',
            quickSource: {sourceType, kind, source, label: 'Chosen source'}});
        assert.equal(result, true, h.errors.join());
        assert.equal(h.posts.length, 1);
        const packet = h.posts[0];
        assert.equal(packet.sourceType, sourceType);
        assert.equal(packet.activationToken, 'activation-a');
        assert.equal(packet.definition.kind, kind);
        assert.deepEqual(packet.definition.source, {...source, acquisitionMode: 'quick',
            ...(sourceType === 'follow-latest' ? {} : {myPixiv: true})});
        assert.equal(packet.definition.filters.bookmarksMin, 12);
        assert.equal(packet.definition.fetchLimit, 0);
        assert.equal(packet.definition.download.skipHistory, true);
        assert.equal(packet.definition.download.concurrent, undefined);
        assert.equal(packet.definition.download.intervalMs, undefined);
    });
}

test('整源等待用户名时冻结已捕获的用户，撤回贡献后不提交部分任务', async t => {
    for (const revoked of [false, true]) {
        const h = packetSession(t);
        let resolveName;
        const credentials = {'X-Account-Selection': 'first'};
        h.context.pixivHeader = () => credentials;
        Object.assign(h.context.PixivBatch.queueTypes, {
            acquisition: type => ({type, fetchMeta: (id, options) => {
                assert.equal(id, '19');
                assert.equal(options.requestInit, undefined);
                return new Promise(resolve => { resolveName = resolve; });
            }}),
            acquisitionLease: () => ({signal: new AbortController().signal, assertCurrent() {}})
        });
        h.run("state.mode='user';userState.kind='novel';userState.input='19';");
        const request = h.context.PixivBatch.packets.whole();
        assert.equal(typeof resolveName, 'function', h.errors.join());
        h.run("userState.input='24';userState.username='Later user';userState.userId='24';");
        credentials['X-Account-Selection'] = 'next';
        if (revoked) h.stale();
        resolveName('Original user');
        assert.equal(await request, !revoked, h.errors.join());
        assert.equal(h.posts.length, revoked ? 0 : 1);
        if (revoked) assert.match(h.errors[0], /Stale source/);
        else {
            assert.deepEqual(h.posts[0].definition.source, {userId: '19', username: 'Original user', acquisitionMode: 'user'});
            assert.equal(h.headers[0]['X-Account-Selection'], 'first');
        }
    }
});

test('整源系列使用输入中的系列身份，缺失目标无法提交当前预览', async t => {
    const h = packetSession(t);
    h.run("state.mode='series';seriesState.url='https://www.pixiv.net/novel/series/48';seriesState.kind='novel';");
    assert.equal(await h.context.PixivBatch.packets.whole(), true, h.errors.join());
    assert.deepEqual(h.posts[0].definition.source, {seriesId: '48', acquisitionMode: 'series'});
    h.run("seriesState.url='unknown';");
    assert.equal(await h.context.PixivBatch.packets.whole(), false);
    assert.equal(h.posts.length, 1);
});


test('手工画师请求链接和系列关联作品保留来源变体，解析不扫描预览', async t => {
    const h = packetSession(t);
    const series = {type: 'illust', dataSource: {id: 'pixiv'}, parseUrl: () => ({resolveWorkId: '22'}),
        resolveSeriesId: async id => { assert.equal(id, '22'); return '83'; }};
    const user = {type: 'illust', detectVariant: raw => raw.endsWith('/request') ? 'request' : 'illust',
        fetchMeta: async id => { assert.equal(id, '37'); return 'Selected artist'; }};
    Object.assign(h.context.PixivBatch.queueTypes, {
        acquisition: (_type, mode) => mode === 'series' ? series : user,
        acquisitionList: mode => mode === 'series' ? [series] : [user],
        acquisitionLease: () => ({assertCurrent() {}, signal: new AbortController().signal})
    });
    h.run("state.mode='user';userState.kind='illust';userState.input='https://www.pixiv.net/users/37/request';");
    assert.equal(await h.context.PixivBatch.packets.whole(), true, h.errors.join());
    assert.equal(h.posts[0].sourceType, 'user-request');
    h.run("state.mode='series';seriesState.kind='illust';seriesState.url='https://www.pixiv.net/artworks/22';");
    assert.equal(await h.context.PixivBatch.packets.whole(), true, h.errors.join());
    assert.deepEqual(h.posts[1].definition.source, {acquisitionMode: 'series', seriesId: '83'});
});

test('搜索没有预览也可入队，当前文本、范围及提交后新选择互相独立', async t => {
    const h = packetSession(t);
    h.run("state.mode='search';searchState.word='new query';searchState.submode='batch';searchState.startPage=9;searchState.endPage=5;");
    const field = h.context.document.createElement('input');
    field.value = '';
    const button = h.context.wholeSourceButton(field, h.context.enqueueSearchAll);
    assert.equal(button.disabled, true);
    field.value = 'new query';
    field.listeners.get('input')[0]();
    assert.equal(button.disabled, false);
    await button.listeners.get('click')[0]();
    h.run("searchState.startPage=4;searchState.endPage=-1;");
    await button.listeners.get('click')[0]();
    assert.equal(h.posts.length, 2, h.errors.join());
    assert.equal(h.posts[0].definition.source.word, 'new query');
    assert.equal(h.posts[0].definition.source.startPage, 5);
    assert.equal(h.posts[0].definition.source.maxPages, 5);
    assert.equal(h.posts[1].definition.source.startPage, 4);
    assert.equal(h.posts[1].definition.source.maxPages, 1);
});

test('画师草稿按来源恢复，清空后不回退旧值，编辑计划时不覆盖日常输入', () => {
    const {c, root} = harness({user: {illust: quickType('illust')}});
    const saved = new Map([['pixiv_user_input', '42'], ['pixiv_batch_user_input:external', 'author']]);
    const panel = c.document.createElement('div');
    root.appendChild(panel);
    let chooseSource;
    Object.assign(c, {
        storeGet: key => saved.get(key), storeSet: (key, value) => saved.set(key, value),
        altSourcesForMode: () => [{id: 'pixiv'}, {id: 'external'}],
        sourceChips: (_sources, _current, select) => { chooseSource = select; return c.el('div'); },
        settingsButton: () => c.el('button'), saveScheduleButton: () => null,
        renderStage() { panel.replaceChildren(); c.renderUserMode(panel); }
    });
    const input = () => c.document.getElementById('abUserInput');
    const enter = value => { input().value = value; input().dispatchEvent({type: 'input'}); };
    c.renderStage();
    assert.equal(input().value, '42');
    enter('');
    chooseSource('external');
    assert.equal(input().value, 'author');
    assert.equal(c.run('userState.input'), 'author');
    assert.equal(saved.get('pixiv_batch_user_data_source'), 'external');
    chooseSource('pixiv');
    assert.equal(input().value, '');
    c.run("scheduleState.editing = {}; userState.input = 'scheduled'");
    c.renderStage();
    assert.equal(input().value, 'scheduled');
    enter('edited');
    assert.equal(saved.get('pixiv_batch_user_input:pixiv'), '');
});

test('重建工作区沿用插件按钮，并在所属快捷来源仍可用时分派动作', () => {
    const acq = quickType('external', {actions: {featured: {}}});
    const {c, root} = harness({quick: {external: acq}});
    const first = c.extensionSlot('quick-actions-mine');
    const button = c.el('button');
    first.appendChild(button);
    root.appendChild(first);
    root.removeChild(first);
    root.appendChild(c.extensionSlot('quick-actions-mine'));
    assert.ok(root.contains(button));
    const select = c.el('select');
    select.id = 'abQuickAction';
    root.appendChild(select);
    let action;
    Object.assign(c, {altSourcesForMode: () => [{id: 'fixture'}], renderStage() {},
        runQuickAction: value => { action = value.id; }});
    c.run("state.mode=QUICK_FETCH_MODE; quickState.source='other'; quickState.kind='illust'");
    assert.equal(c.dispatchWorkbenchQuickAction('featured', 'external'), true);
    assert.equal(action, 'featured');
    assert.equal(c.run('quickState.source'), 'fixture');
    assert.equal(c.dispatchWorkbenchQuickAction('missing', 'external'), false);
    assert.equal(c.dispatchWorkbenchQuickAction('featured', 'withdrawn'), false);
    root.removeChild(select);
    assert.equal(c.dispatchWorkbenchQuickAction('featured', 'external'), false);
});

test('插件快捷加载发布作品，换代后的旧回调无法写回预览', async () => {
    let consumer;
    const descriptor = {load: async (_id, context) => {
        consumer = context;
        await context.publishWorks({items: [{id: 'one'}], total: 1, title: 'Featured', toolbar: {showAdd: true}});
    }};
    const acq = quickType('image', {actions: {featured: descriptor}});
    const h = harness({quick: {image: acq}});
    h.c.run("Object.assign(quickState, {source:'fixture',kind:'image',action:'featured'})");
    await h.c.loadQuickWorks(h.c.quickActionDefs()[0], 1);
    assert.equal(h.c.run('quickState.error'), '');
    assert.equal(h.c.run('quickState.publishedTitle'), 'Featured');
    assert.deepEqual(Array.from(h.c.run('quickState.items'), row => row.id), ['image:one']);
    h.revoke();
    assert.equal(consumer.isCurrent(), false);
    await assert.rejects(consumer.publishWorks({items: [{id: 'late'}]}), /stale/);
    assert.deepEqual(Array.from(h.c.run('quickState.items'), row => row.id), ['image:one']);
});
