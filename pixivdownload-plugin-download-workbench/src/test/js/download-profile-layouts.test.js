'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const root = path.join(__dirname, '../../main/resources/static');

function harness() {
    const saved = new Map();
    let filters = {tagsExact: ['manual']}, adapter;
    const live = {interval: 1, intervalUnit: 's', concurrent: 1, imageDelay: 0, imageDelayUnit: 'ms', pageDelayMs: null,
        imageFormats: 'jpg', collectionId: 9};
    const context = vm.createContext({
        window: {PixivBatch: {packets: {settings(count, intervalMs) {
            saved.set('pacing', [count, intervalMs]);
            if (count !== undefined) live.concurrent = count;
            if (intervalMs !== undefined) live.interval = intervalMs / (live.intervalUnit === 's' ? 1000 : 1);
        },
            pacing: values => saved.set('queue-pacing', values)}, queueTypes: {contributionsOf: () => contributions}}, PixivBatchAlt: {settings: {}}},
        document: {getElementById: () => ({replaceChildren() {}}), querySelectorAll: () => []},
        state: {settings: live, isRunning: true}, scheduleState: {editing: null}, isAdmin: true,
        extraFilters: filters, structuredClone, console,
        storeGet: key => saved.get(key), storeSet: (key, value) => saved.set(key, value),
        bt: key => key, normalizeFileNameTemplate: value => value || '',
        abConfirm: async key => { assert.ok(key.startsWith('batch:profiles.')); return false; },
        uiConfirmKey: async key => { assert.ok(key.startsWith('profiles.')); return false; },
        altComponentClasses: (_tag, classes) => classes,
        sanitizeFileNamePart() {}, buildDownloadFileNames() {}, normalizeAuthorId() {},
        getSearchFiltersFromUI: () => filters, setSearchFiltersUI: value => { filters = value; },
        handleSearchFilterChange: async () => {}, flushServerState: async () => {},
        applyFiltersToCurrentMode: async () => {}, syncFilterButtonBadge() {},
        ensureWorkers() {}, openDownloadOptionsDrawer() {},
        saveSearchFilterPrefs: () => {},
        altQueueTypes: () => ({contributionsOf: () => contributions})
    });
    const contributions = [{profileSettings: settings => ({imageFormats: settings.imageFormats})}];
    const read = file => vm.runInContext(fs.readFileSync(path.join(root, file), 'utf8'), context);
    read('pixiv-batch/search-filters.js');
    read('pixiv-batch/download-profiles.js');
    const api = context.window.PixivDownloadProfiles;
    context.window.PixivDownloadProfiles = {...api, mount: (_root, value) => { adapter = value; }};
    read('pixiv-batch-alt/alt-settings.js');
    read('pixiv-batch-alt/alt-profiles.js');
    function mount() {
        vm.runInContext('mountAltDownloadProfiles({querySelector: () => null})', context);
        return adapter;
    }
    function draft(value) {
        context.nextDraft = value;
        vm.runInContext('scheduleState.editing = nextDraft', context);
    }
    return {context, live, saved, mount, draft, api};
}

test('手动队列与计划只切换显示单位，不改变实际间隔', async () => {
    for (const draft of [false, true]) {
        const h = harness();
        const settings = Object.assign(h.live, {interval: 2, imageDelay: 1500});
        if (draft) h.draft({settings});
        await h.mount().apply({settings: {intervalUnit: 'ms', imageDelayUnit: 's'}, filters: {}});
        assert.deepEqual([settings.interval, settings.intervalUnit, settings.imageDelay, settings.imageDelayUnit], [2000, 'ms', 1.5, 's']);
        assert.equal(h.saved.has('pacing') || h.saved.has('queue-pacing'), false);
        if (draft) {
            await h.mount().apply({settings: {interval: 5400000, concurrent: 256}, filters: {}});
            assert.deepEqual([settings.interval, settings.concurrent], [5400000, 256]);
            await assert.rejects(h.mount().apply({settings: {concurrent: 257}, filters: {}}), /profiles.invalid/);
            assert.equal(h.saved.size, 0);
        }
    }
});

test('工作台偏好保存失败不发布方案，手动编辑保留', async () => {
    const h = harness();
    Object.assign(h.live, {autoStartOnEnqueue: false, skipHistory: false});
    h.context.flushServerState = async () => {
        h.live.imageFormats = 'manual';
        throw new Error('profiles.state-failed');
    };
    await assert.rejects(h.mount().apply({settings: {autoStartOnEnqueue: true, skipHistory: true, imageFormats: 'png'},
        filters: {tagsExact: ['new']}}), /profiles.state-failed/);
    assert.deepEqual([h.live.autoStartOnEnqueue, h.live.skipHistory, h.live.imageFormats], [false, false, 'manual']);
    assert.deepEqual(h.context.extraFilters.tagsExact, ['manual']);
});

test('切换立即更新下载参数读取值并独立持久化，直接修改不覆盖方案', async () => {
    const h = harness();
    assert.equal(await h.mount().confirm('overwrite'), false);
    assert.equal(await h.mount().confirm('delete-confirm'), false);
    const profile = {settings: {interval: 4, concurrent: 3, imageDelay: 250, pageDelayMs: 1500, imageFormats: 'png'},
        filters: {tagsExact: ['profile']}};
    await h.mount().apply(profile);
    assert.equal(h.live.imageFormats, 'png');
    assert.equal(h.live.concurrent, 3);
    assert.equal(h.context.getIntervalMs(), 4000);
    assert.equal(h.live.collectionId, 9);
    const restored = JSON.parse(h.saved.get('pixiv_batch_settings'));
    assert.equal(restored.imageFormats, 'png');
    assert.equal(restored.collectionId, undefined);
    assert.equal(restored.imageDelay, undefined, '图片间隔由后端保存，本地只留单位');
    assert.equal(restored.pageDelayMs, undefined);
    assert.equal(restored.imageDelayUnit, 'ms');
    assert.deepEqual({...h.saved.get('queue-pacing')}, {imageDelayMs: 250, pageDelayMs: 1500}, '方案中的图片和翻页间隔写回队列');
    h.live.concurrent = 7;
    h.context.saveSettings();
    assert.equal(profile.settings.concurrent, 3);
    assert.equal(JSON.parse(h.saved.get('pixiv_batch_settings')).concurrent, undefined);
    assert.deepEqual(h.saved.get('pacing'), [3, 4000]);
});

test('方案的并发设置尚在提交时切换方案，图片和翻页间隔仍按各自的方案提交', async () => {
    const h = harness();
    const gate = Promise.withResolvers(), changes = [];
    const packets = h.context.window.PixivBatch.packets;
    packets.settings = count => count === 2 ? gate.promise : Promise.resolve();
    packets.pacing = values => changes.push({...values});
    const adapter = h.mount();
    const first = adapter.apply({settings: {concurrent: 2, imageDelay: 1234, pageDelayMs: 100}, filters: {}});
    await adapter.apply({settings: {concurrent: 1, imageDelay: 0, pageDelayMs: null}, filters: {}});
    gate.resolve();
    await first;
    assert.deepEqual(changes, [{imageDelayMs: 1234, pageDelayMs: 100}, {imageDelayMs: 0, pageDelayMs: null}]);
});

test('不同页面改过间隔后应用方案会写入显式零和自动，单独指定的字段不会覆盖另一项', async () => {
    const h = harness();
    const f = require('./packet-client-fixture').fixture();
    f.state.settings = h.live;
    h.context.window.PixivBatch.packets = f.api;
    await f.mount();
    const adapter = h.mount();
    f.queue.pacing.imageDelayMs = 777;
    await adapter.apply({settings: {imageDelay: 0, pageDelayMs: 2000}, filters: {}});
    assert.deepEqual(f.queue.pacing, {imageDelayMs: 0, pageDelayMs: 2000});
    await adapter.apply({settings: {imageDelay: 0, pageDelayMs: null}, filters: {}});
    f.queue.pacing.pageDelayMs = 3333;
    await adapter.apply({settings: {imageDelay: 400, pageDelayMs: null}, filters: {}});
    assert.deepEqual(f.queue.pacing, {imageDelayMs: 400, pageDelayMs: null});
    assert.deepEqual([h.live.imageDelay, h.live.pageDelayMs], [400, null]);
    f.queue.pacing.imageDelayMs = 123;
    await adapter.apply({settings: {pageDelayMs: 0}, filters: {}});
    assert.deepEqual(f.writes().at(-1).payload, {pageDelayMs: 0});
    assert.deepEqual(f.queue.pacing, {imageDelayMs: 123, pageDelayMs: 0});
    assert.deepEqual([h.live.imageDelay, h.live.pageDelayMs], [123, 0]);
    f.api.close();
});

test('方案写回并发与作品间隔时沿用另一页面改过的未指定字段', async () => {
    const h = harness();
    const f = require('./packet-client-fixture').fixture();
    f.state.settings = h.live;
    h.context.window.PixivBatch.packets = f.api;
    f.respond((req, handle) => {
        if (req.method === 'PUT' && req.url.endsWith('/queue/settings')) Object.assign(f.queue.settings, req.payload);
        return handle(req);
    });
    await f.mount();
    const adapter = h.mount();
    f.queue.settings = {concurrency: 4, intervalMs: 3000};
    await adapter.apply({settings: {concurrent: 2, interval: 100, intervalUnit: 'ms'}, filters: {}});
    assert.deepEqual(f.queue.settings, {concurrency: 2, intervalMs: 100});
    f.queue.settings.intervalMs = 777;
    await adapter.apply({settings: {concurrent: 3}, filters: {}});
    assert.deepEqual(f.queue.settings, {concurrency: 3, intervalMs: 777});
    await f.flush();
    assert.equal(h.context.getIntervalMs(), 777);
    f.queue.settings.concurrency = 5;
    await adapter.apply({settings: {interval: 0}, filters: {}});
    assert.deepEqual(f.queue.settings, {concurrency: 5, intervalMs: 0});
    f.respond((req, handle) => req.method === 'PUT' && req.url.endsWith('/queue/settings')
        ? Response.json({error: 'settings rejected'}, {status: 500}) : handle(req));
    await assert.rejects(adapter.apply({settings: {concurrent: 7}, filters: {}}), /profiles.apply-failed/);
    await f.flush();
    assert.equal(h.live.concurrent, 5);
    assert.equal(f.messages.at(-1).message, 'settings rejected');
    f.api.close();
});

test('并发越界的方案不能提前提交间隔或更改显示单位', async () => {
    const h = harness();
    await assert.rejects(h.mount().apply({settings: {concurrent: 17, interval: 2, intervalUnit: 's',
        imageDelay: 0.5, imageDelayUnit: 's', pageDelayMs: 1000}, filters: {}}), /profiles.invalid/);
    assert.equal(h.saved.size, 0);
    assert.equal(h.live.imageDelayUnit, 'ms');
});

for (const initial of ['ms', 's']) for (const failed of ['settings', 'pacing', 'both']) {
    test('方案写入失败后按原单位回读两端，后续输入仍与控件一致 ' + initial + ' ' + failed, async () => {
        const h = harness();
        const f = require('./packet-client-fixture').fixture();
        f.state.settings = h.live;
        h.live.intervalUnit = h.live.imageDelayUnit = initial;
        h.context.window.PixivBatch.packets = f.api;
        f.queue.settings.intervalMs = 500;
        f.queue.pacing = {imageDelayMs: 250, pageDelayMs: 200};
        await f.mount();
        const units = initial === 'ms' ? 's' : 'ms';
        const scale = initial === 'ms' ? 1 : 1000;
        const adapter = h.mount();
        const profile = {settings: {concurrent: 3, interval: 2 * scale, intervalUnit: units,
            imageDelay: 0.5 * scale, imageDelayUnit: units, pageDelayMs: 1000}, filters: {}};
        f.respond((req, handle) => {
            if (req.method === 'PUT') {
                const queue = req.url.endsWith('/queue/settings');
                if (failed === 'both' || failed === (queue ? 'settings' : 'pacing'))
                    return Response.json({error: 'rejected'}, {status: 500});
                if (queue) f.queue.settings = req.payload;
            }
            return handle(req);
        });
        const applying = assert.rejects(adapter.apply(profile), /profiles.apply-failed/);
        assert.equal(h.live.intervalUnit, initial);
        assert.equal(h.live.imageDelayUnit, initial);
        await applying;
        assert.equal(h.live.intervalUnit, initial);
        assert.equal(h.live.imageDelayUnit, initial);
        assert.equal(h.live.concurrent, f.queue.settings.concurrency);
        assert.equal(h.live.interval, f.queue.settings.intervalMs / scale);
        assert.equal(h.live.imageDelay, f.queue.pacing.imageDelayMs / scale);
        assert.equal(h.live.pageDelayMs, f.queue.pacing.pageDelayMs);
        const reads = f.requests.slice(f.requests.lastIndexOf(f.writes().at(-1)) + 1);
        assert.ok(reads.some(req => req.url === '/api/batch/pacing'));
        assert.ok(reads.some(req => req.url.includes('/batches?')));
        h.live.interval = h.live.imageDelay = 2;
        assert.deepEqual([h.context.getIntervalMs(), h.context.getImageDelayMs()], [2 * scale, 2 * scale]);
        f.respond((req, handle) => handle(req));
        await adapter.apply(profile);
        assert.deepEqual([h.live.intervalUnit, h.live.imageDelayUnit], [units, units]);
        assert.deepEqual([h.context.getIntervalMs(), h.context.getImageDelayMs()], [2000, 500]);
        f.api.close();
    });
}

test('应用方案时并发数的慢响应不覆盖随后手动恢复的翻页间隔', async () => {
    const h = harness();
    const f = require('./packet-client-fixture').fixture();
    f.state.settings = h.live;
    h.context.window.PixivBatch.packets = f.api;
    await f.mount();
    const gate = Promise.withResolvers();
    f.respond((req, handle) => req.method === 'PUT' && req.url.endsWith('/queue/settings') ? gate.promise : handle(req));
    const apply = h.mount().apply({settings: {concurrent: 3, pageDelayMs: 1234}, filters: {}});
    await f.api.pacing({pageDelayMs: null});
    gate.resolve(null);
    await apply;
    assert.equal(f.queue.pacing.pageDelayMs, null);
    assert.equal(h.live.pageDelayMs, null);
    f.api.close();
});

test('方案写入失败会回读队列并通知方案选择器，重试可成功', async () => {
    const h = harness();
    const f = require('./packet-client-fixture').fixture();
    f.state.settings = h.live;
    h.context.window.PixivBatch.packets = f.api;
    await f.mount();
    const adapter = h.mount();
    const profile = {settings: {imageDelay: 400, pageDelayMs: 2000}, filters: {}};
    f.queue.pacing.imageDelayMs = 777;
    f.respond((req, handle) => req.method === 'PUT' && req.url === '/api/batch/pacing'
        ? Response.json({error: 'pacing rejected'}, {status: 500}) : handle(req));
    await assert.rejects(adapter.apply(profile), /profiles.apply-failed/);
    assert.deepEqual([h.live.imageDelay, h.live.pageDelayMs], [777, null]);
    assert.equal(f.messages.at(-1).message, 'pacing rejected');
    f.respond((req, handle) => handle(req));
    await adapter.apply(profile);
    assert.deepEqual(f.queue.pacing, {imageDelayMs: 400, pageDelayMs: 2000});
    f.api.close();
});

test('计划草稿切换及直接编辑不改手动设置、保存值或正在运行队列，退出后恢复手动目标', async () => {
    const h = harness();
    h.context.saveSettings();
    const before = h.saved.get('pixiv_batch_settings');
    const draft = {settings: {...h.live}, manualFilters: {}, profileId: ''};
    h.draft(draft);
    const adapter = h.mount();
    await adapter.apply({settings: {imageFormats: 'webp', concurrent: 5}, filters: {}});
    adapter.select('saved-profile');
    assert.equal(draft.settings.imageFormats, 'webp');
    assert.equal(draft.profileId, 'saved-profile');
    assert.equal(h.saved.has('queue-pacing'), false, '计划草稿不改队列节奏');
    assert.equal(h.live.imageFormats, 'jpg');
    assert.equal(h.live.concurrent, 1);
    assert.equal(h.context.getIntervalMs(), 1000);
    draft.settings.interval = 9;
    h.context.saveSettings();
    assert.equal(h.saved.get('pixiv_batch_settings'), before);
    assert.equal(h.saved.has('pixiv_download_profile_id'), false);
    h.draft(null);
    assert.equal(h.mount().context(), h.live);
    assert.equal(h.live.interval, 1);
});
