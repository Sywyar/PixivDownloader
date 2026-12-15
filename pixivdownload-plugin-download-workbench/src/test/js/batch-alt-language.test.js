'use strict';

const assert = require('node:assert/strict');
const {test} = require('node:test');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const vm = require('node:vm');
const {MiniElement} = require('./workbench-test-dom');

const resources = resolve(__dirname, '../../main/resources');
function client(lang) {
    const suffix = lang === 'zh-CN' ? '' : '_en';
    const bundles = Object.fromEntries(['batch-alt', 'batch'].map(namespace => [namespace,
        Object.fromEntries(readFileSync(resolve(resources, `i18n/web/${namespace}${suffix}.properties`), 'utf8')
            .split(/\r?\n/).filter(line => line && !line.startsWith('#') && line.includes('='))
            .map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)]))]));
    return {lang, t(key, fallback, args) {
        const [namespace, id] = key.split(':');
        const value = bundles[namespace]?.[id] ?? fallback ?? key;
        return String(value).replace(/\{([^}]+)\}/g, (match, name) => args?.[name] ?? match);
    }, apply(root) {
        (root?.querySelectorAll('[data-i18n]') || []).forEach(node => {
            node.textContent = this.t(node.getAttribute('data-i18n'), node.textContent);
        });
    }};
}

function harness() {
    const c = vm.createContext({console, setTimeout, clearTimeout, Map, Set, AbortController,
        QUICK_FETCH_MODE: 'quick-fetch', SINGLE_IMPORT_MODE: 'single-import',
        document: {createElement: tag => new MiniElement(tag), getElementById: () => null, addEventListener() {}},
        openFiltersDrawer() {}, openSettingsDrawer() {},
        PixivBatchAlt: {}, PixivBatch: {}});
    c.window = c;
    c.load = name => vm.runInContext(readFileSync(resolve(resources, 'static/pixiv-batch-alt', name), 'utf8'), c);
    c.run = code => vm.runInContext(code, c);
    c.load('../pixiv-batch/queue-display.js');
    vm.runInContext(readFileSync(resolve(resources, 'static', 'pixiv-batch-alt/alt-core.js'), 'utf8'), c);
    return c;
}

test(`新版整批完成状态保留语言键并随当前语言重绘`, () => {
    const c = harness();
    const status = new MiniElement('p');
    status.style = {};
    c.document.getElementById = id => ['abDockStatus', 'status-bar'].includes(id) ? status : null;
    c.load('../pixiv-batch/batch-download-defaults.js'); c.load('../pixiv-batch/state-storage.js'); c.load('alt-state.js');
    c.load('alt-queue-model.js'); c.load('alt-queue.js');
    const setStatus = c.setDockStatus;
    c.client = client('zh-CN'); c.run('pageI18n=client');
    setStatus({key: 'batch:packet.state.completed'}, 'success');
    assert.equal(status.textContent, c.client.t('batch:packet.state.completed'));
    c.client = client('en-US'); c.run('pageI18n=client');
    c.renderDockStatus();
    assert.equal(status.textContent, c.client.t('batch:packet.state.completed'));
    setStatus({key: 'status.start-download', args: {concurrent: 2, intervalMs: 300}}, 'warning');
    assert.equal(status.textContent, c.client.t(('batch-alt:') + 'status.start-download', null,
        {concurrent: 2, intervalMs: 300}));
    setStatus('upstream diagnostic', 'error');
    c.renderDockStatus();
    assert.equal(status.textContent, 'upstream diagnostic');
});

test('新版工作台共享键回退既有 batch 词典，显式 namespace 和参数不被重写', () => {
    const c = harness();
    c.client = client('en-US'); c.run('pageI18n=client');
    for (const key of ['queue.tag.illust', 'queue.tag.ugoira', 'queue.unknown', 'queue.message.completed']) {
        assert.equal(c.bt(key, 'fallback'), c.client.t('batch:' + key));
    }
    assert.equal(c.bt('card.type.illust'), c.client.t('batch-alt:card.type.illust'));
    assert.equal(c.bt('batch:queue.status.completed'), c.client.t('batch:queue.status.completed'));
    assert.equal(c.bt('queue.message.completed-images', '', {count: '{count}'}),
        c.client.t('batch-alt:queue.message.completed-images', '', {count: '{count}'}));
    c.client = client('zh-CN'); c.run('pageI18n=client');
    assert.equal(c.bt('queue.tag.illust'), c.client.t('batch:queue.tag.illust'));
});

test('下载设置入口原位更新语言并保留交互节点和筛选徽标', () => {
    const c = harness();
    c.load('../pixiv-batch/batch-download-defaults.js'); c.load('../pixiv-batch/state-storage.js'); c.load('alt-state.js'); c.load('alt-modes.js');
    c.client = client('zh-CN'); c.run('pageI18n=client');
    c.abIconEl = () => new MiniElement('span');
    const root = new MiniElement('div');
    const settings = c.settingsButton('abQueueSettingsBtn');
    root.appendChild(settings);
    const badge = settings.querySelector('[data-filter-badge]');
    badge.textContent = '2';
    badge.hidden = false;
    client('en-US').apply(root);
    assert.equal(settings.querySelector('[data-i18n]').textContent,
        client('en-US').t('batch-alt:settings.title'));
    assert.equal(root.children[0], settings);
    assert.equal(settings.querySelector('[data-filter-badge]'), badge);
    assert.equal(badge.textContent, '2');
    assert.equal(badge.hidden, false);
});

test('扩展词典加载与切换语言并发时保留最新语言和扩展 namespace', async () => {
    const c = harness();
    for (const name of ['commitQueueItemPatch', 'addItemsToQueue', 'removeFromQueue', 'renderQueue',
        'updateStats', 'syncAllResultsQueueState', 'getCookie', 'getCookieFmt', 'getStoredCookie',
        'setStoredCookie', 'removeStoredCookie', 'parseCookieToHeaderString', 'getCookieHeaderStringFor']) {
        c[name] = () => {};
    }
    c.PixivBatch.queueTypes = {i18nNamespaces: async () => ['fixture']};
    c.client = client('zh-CN'); c.run('pageI18n=client');
    let release;
    const calls = [];
    const clients = [];
    c.PixivI18n = {create: async options => {
        calls.push(options);
        if (calls.length === 1) await new Promise(resolve => {release = resolve;});
        const next = {...client(options.lang), namespaces: options.namespaces,
            disposed: false, dispose() { next.disposed = true; }};
        clients.push(next);
        return next;
    }};
    c.load('alt-extensions.js');
    const pending = c.refreshAltI18n();
    while (!release) await Promise.resolve();
    c.client = client('en-US'); c.run('pageI18n=client');
    release(); await pending;
    assert.equal(c.uiLang(), 'en-US');
    assert.equal(calls.at(-1).lang, 'en-US');
    assert.ok(calls.at(-1).namespaces.includes('fixture'));
    assert.equal(clients[0].disposed, true);
    assert.equal(clients[1].disposed, false);
});

test(('新版') + '后端队列终态按当前语言重绘并保留原始机器状态', async () => {
    const c = harness();
    const items = ['downloaded', 'skipped-filter', 'cancelled', 'failed'].map((status, index) =>
        ({key: {workType: 'illust', id: String(index + 1)}, status,
            message: status === 'failed' ? 'provider.unavailable' : null,
            result: status === 'downloaded' ? {attributes: {bookmarkStatus: 'success',
                collectionStatus: 'exists', downloadedCount: '2', totalImages: '2'}} : null}));
    const packet = {id: 'P', sourceType: 'work-list', runIdentity: 'R', state: 'COMPLETED'};
    let rendered;
    const firstRender = new Promise(resolve => { rendered = resolve; });
    Object.assign(c, {EventSource: class {addEventListener() {} close() {}}, addEventListener() {},
        state: {queue: [], settings: {}}, renderQueue: rendered, updateStats() {},
        updateButtonsState() {}, syncAllResultsQueueState() {},
        setDockStatus: message => assert.fail(message), queueStatusText: status => c.bt('queue.status.' + status),
        fetch: async url => {
            const queue = {total: 1, paused: true, settings: {concurrency: 1, intervalMs: 0}};
            const response = url.endsWith('/api/batch/pacing') ? {imageDelayMs: 0, pageDelayMs: null}
                : url.includes('/P/items?') ? {offset: 0, total: items.length, items, exportInfo: {revision: 'a'.repeat(64)}}
                : url.includes('/groups?') ? {...queue, rows: [{id: 'P', autoGroup: false, packetCount: 1, packet}]}
                : {...queue, packets: [packet]};
            return {ok: true, headers: {get: () => null}, text: async () => JSON.stringify(response)};
        }});
    let descriptor;
    c.PixivBatch.queueTypes = {
        registerModule(initializer) { descriptor = initializer({type: 'illust', onCleanup() {}}).descriptor; },
        manifestDescriptor: () => ({}), scheduledQueueItem: (kind, item, context) => ({
            ...descriptor.scheduledQueueItem(item, context), queueKey: kind + ':' + item.workId,
            resultAttributes: item.resultAttributes
        })
    };
    Object.assign(c, {renderPixivSearchResults() {}, renderQuickIllustGrid() {}, pixivQuickInnerCard() {},
        QUICK_PAGE_SIZE_ILLUST: 60, QUICK_PAGE_SIZE_NOVEL: 24});
    c.load('../pixiv-batch/pixiv-queue-type.js');

    c.load('../pixiv-batch/packet-queue.js');
    c.load('alt-queue-model.js');
    c.load('alt-schedule.js');
    c.load('alt-schedule-actions.js');
    c.altQueueTypes = () => c.PixivBatch.queueTypes;
    Object.assign(c, {renderQueue: rendered, updateButtonsState() {}, updateStats() {}});
    c.client = client('zh-CN'); c.run('pageI18n=client');
    c.PixivBatch.packets.open();
    try {
        await firstRender;
        const rows = await c.PixivBatch.packets.allWorks();
        assert.deepEqual(Array.from(rows, row => row.rawStatus), items.map(item => item.status));
        assert.equal(rows[0].downloadedCount, 2);
        assert.equal(rows[0].bookmarkResult.status, 'success');
        assert.equal(rows[0].collectionResult.status, 'exists');
        for (const lang of ['zh-CN', 'en-US']) {
            c.client = client(lang); c.run('pageI18n=client');
            const message = row => c.queueItemMessage(row);
            assert.ok(message(rows[0]).includes(c.bt('queue.message.completed')));
            assert.ok(message(rows[0]).includes(c.bt('queue.outcome.pixiv-bookmark.success')));
            assert.ok(message(rows[0]).includes(c.bt('queue.outcome.collection.exists')));
            assert.equal(message(rows[1]), c.bt('schedule.queue.status.skipped-filter'));
            assert.equal(message(rows[2]), c.bt('queue.stage.cancelled'));
            assert.equal(message(rows[3]), c.bt('queue.status.failed'));
            assert.equal(rows[3].failureCode, 'provider.unavailable');
        }
    } finally { c.PixivBatch.packets.close(); }
});
