'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const vm = require('node:vm');
const {harness, typeDescriptor, manifest, waitUntil} = require('./batch-queue-types-fixture');
const root = resolve(__dirname, '../../main/resources/static');
const initializer = `(context => ({descriptor: {contractVersion: 2, packetSource: 'demo.ids', packetDefinition: items => ({items}), filters: {counts: {
    bookmarkCountFetch(id) {
        testState.receiverType = this.type;
        return testState.fetchCount(id, context.manifest.pluginGeneration);
    }
}}}}))`;

async function page() {
    const h = harness([manifest(1, [typeDescriptor({filters: ['counts']})]),
        manifest(2, [typeDescriptor({filters: ['counts'], pluginGeneration: 2, publicationId: 2})]),
        manifest(3, [])], {'/modules/demo.js': {initializer}});
    const c = h.sandbox;
    c.window.PixivBatchAlt = {filters: {}, state: {}, modes: {}};
    for (const name of ['pixiv-batch/batch-download-defaults.js', 'pixiv-batch/state-storage.js',
        'pixiv-batch/filename-template.js', 'pixiv-batch/search-filters.js',
        'pixiv-batch-alt/alt-state.js',
        'pixiv-batch-alt/alt-filters.js']) {
        vm.runInContext(readFileSync(resolve(root, name), 'utf8'), c, {filename: name});
    }
    const calls = [];
    c.testState.fetchCount = async (id, generation) => {
        calls.push([id, generation]);
        return {bookmarkCount: generation === 1 ? 12 : 2};
    };
    await h.qt.bootstrap();
    return {h, c, calls, filter(items = [{id: '42'}], stale = () => false) {
        return c.computeFilteredItems(items, c.normalizeSearchFilters({bookmarkMin: 10}), 'demo', stale);
    }};
}

async function altPreviewPage() {
    const p = await page();
    for (const module of ['alt-modes.js', 'alt-mode-capture.js', 'alt-mode-discovery.js', 'alt-mode-series.js']) {
        vm.runInContext(readFileSync(resolve(root, 'pixiv-batch-alt/' + module), 'utf8'), p.c,
            {filename: module});
    }
    p.c.document.getElementById = () => ({});
    p.c.altAcquisition = () => ({type: 'demo'});
    return p;
}

for (const [mode, action, render] of [
    ['user', 'applyUserFilters', 'renderUserStage'],
    ['series', 'applySeriesFilters', 'renderSeriesStage'],
    ['quick', 'applyQuickFilters', 'renderQuickStage']
]) {
    test(`新版 ${mode} 仅发布当前筛选，较早的无补查计算不能触发重绘`, async () => {
        for (const change of ['filter', 'items', 'source', 'kind', 'state', mode === 'quick' ? 'load' : 'request']) {
            const p = await altPreviewPage();
            let renders = 0;
            p.c[render] = () => { renders++; };
            const state = vm.runInContext(mode + 'State', p.c);
            Object.assign(state, {kind: 'demo', rawItems: [{id: 'old'}]});
            const pending = p.c[action]();
            if (change === 'filter') vm.runInContext('searchState.filterSeq++', p.c);
            if (change === 'items') state.rawItems = [];
            if (change === 'source') state.source = 'changed';
            if (change === 'kind') state.kind = 'changed';
            if (change === 'load') state.loadSeq++;
            if (change === 'request') state.requestSeq = (state.requestSeq || 0) + 1;
            if (change === 'state') vm.runInContext(`${mode}State = {...${mode}State}`, p.c);
            await pending;
            const current = vm.runInContext(mode + 'State', p.c);
            assert.equal(current.items.length, 0, change);
            assert.equal(renders, 0, change);
            current.rawItems = [{id: 'current'}];
            await p.c[action]();
            assert.deepEqual(Array.from(current.items, item => item.id), ['current'], change);
            assert.equal(renders, 1, change);
        }
    });
}

test('新版快捷内层补查完成前替换状态，不写回作品或重绘旧预览', async () => {
    const p = await altPreviewPage();
    let finish, renders = 0;
    p.c.testState.fetchCount = () => new Promise(resolve => { finish = resolve; });
    p.c.renderQuickStage = () => { renders++; };
    vm.runInContext(`extraFilters = normalizeSearchFilters({bookmarkMin: 10});
        Object.assign(quickState, {kind: 'demo', rawItems: [{id: 'outer', bookmarkCount: 12}],
            drill: {kind: 'demo', rawItems: [{id: 'inner'}]}});`, p.c);
    const pending = p.c.applyQuickFilters();
    await waitUntil(() => !!finish);
    vm.runInContext('quickState = {...quickState, drill: null, items: [], drillItems: []}', p.c);
    finish({bookmarkCount: 12});
    await pending;
    assert.equal(renders, 0);
    assert.equal(vm.runInContext('quickState.items.length + quickState.drillItems.length', p.c), 0);
});

const label = '新版';
test(`${label}收藏数缓存随查询能力换代失效，同代复用并保留原始作品 ID`, async () => {
    const p = await page();
    const item = {id: 'queue42', __acquisitionId: '42'};
    assert.equal((await p.filter([item, item])).filtered.length, 2);
    assert.equal((await p.filter([item])).filtered.length, 1);
    assert.deepEqual(p.calls, [['42', 1]]);
    assert.equal(p.c.testState.receiverType, 'demo');
    await p.h.qt.refresh();
    assert.equal((await p.filter([item])).filtered.length, 0);
    assert.deepEqual(p.calls, [['42', 1], ['42', 2]]);
    await p.h.qt.refresh();
    const missing = await p.filter([item]);
    assert.equal(missing.filtered.length, 0);
    assert.equal(missing.stats.bookmarkMetaMissing, 1);
    assert.equal(p.calls.length, 2);
});

test(`${label}插件换代后的迟到成功与失败均不污染新缓存`, async () => {
    for (const fail of [false, true]) {
        const p = await page();
        let finish;
        p.c.testState.fetchCount = (id, generation) => {
            p.calls.push([id, generation]);
            return generation === 1 ? new Promise((resolve, reject) => {
                finish = () => fail ? reject(new Error('unavailable')) : resolve({bookmarkCount: 12});
            }) : Promise.resolve({bookmarkCount: 2});
        };
        const old = p.filter();
        await waitUntil(() => !!finish);
        await p.h.qt.refresh();
        finish();
        assert.equal(await old, null);
        assert.equal((await p.filter()).filtered.length, 0);
        assert.deepEqual(p.calls, [['42', 1], ['42', 2]]);
    }
});

test(`${label}收藏数补查至多六路，取消后不领取余项或回填结果`, async () => {
    const p = await page(), pending = [];
    let active = 0, peak = 0, stale = false;
    p.c.testState.fetchCount = id => {
        p.calls.push(id);
        active++; peak = Math.max(peak, active);
        return new Promise(resolve => pending.push(() => { active--; resolve({bookmarkCount: 12}); }));
    };
    const old = p.filter(Array.from({length: 9}, (_, id) => ({id: String(id)})), () => stale);
    await waitUntil(() => pending.length === 6);
    stale = true;
    pending.splice(0).forEach(finish => finish());
    assert.equal(await old, null);
    assert.equal(peak, 6);
    assert.equal(active, 0);
    assert.equal(p.calls.length, 6);
    p.c.testState.fetchCount = async id => { p.calls.push(id); return {bookmarkCount: 12}; };
    assert.equal((await p.filter([{id: '0'}])).filtered.length, 1);
    assert.equal(p.calls.length, 7);
});

test(`${label}内联计数不补查，普通失败按未知处理并在同代复用`, async () => {
    const p = await page();
    p.c.testState.fetchCount = async id => { p.calls.push(id); throw new Error('offline'); };
    const items = [{id: 'inline', bookmarkCount: 12}, {id: 'zero', bookmarkCount: 0}, {id: 'missing'}];
    for (let i = 0; i < 2; i++) {
        const result = await p.filter(items);
        assert.deepEqual(Array.from(result.filtered, item => item.id), ['inline']);
        assert.equal(result.stats.bookmarkMetaMissing, 1);
    }
    assert.deepEqual(p.calls, ['missing']);
});
