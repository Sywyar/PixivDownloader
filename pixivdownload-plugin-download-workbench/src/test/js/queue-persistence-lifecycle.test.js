'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

function harness() {
    const timers = new Map(), requests = [], renders = [], stored = new Map();
    let serializations = 0, timerId = 0;
    const context = vm.createContext({console, Date, Promise, AbortController,
        document: {getElementById: () => null},
        location: {}, PixivBatch: {}, PixivBatchAlt: {state: {}, engine: {}, queue: {}},
        setTimeout(fn) { timers.set(++timerId, fn); return timerId; },
        clearTimeout(id) { timers.delete(id); },
        localStorage: {getItem: key => stored.get(key) ?? null,
            setItem: (key, value) => stored.set(key, String(value)), removeItem: key => stored.delete(key)},
        fetch: async (url, options) => { requests.push({url, body: options.body && JSON.parse(options.body)}); return {ok: true}; },
        JSON: {...JSON, parse: JSON.parse, stringify(value) {
            if (value && value.queue) serializations++;
            return JSON.stringify(value);
        }},
        bt: key => key, novelTranslateMessage() {},
        sendDownload() {}, ensureSharedSSE() {}, closeAllSSE() {}, openSSE() {}, closeSSE() {},
        initQuota() {}, showArchiveCard() {}, triggerAdminPack() {},
        requestQueueItemCancel() {}, bindQueueActions() {}, reconcileQueueItemTypeData() {},
        ensureWorkers() {},
    });
    context.window = context;
    const run = code => vm.runInContext(code, context);
    const load = name => run(fs.readFileSync(path.resolve(__dirname, '../../main/resources/static', name), 'utf8'));
    run("const BASE = '';");
    load('pixiv-batch/queue-display.js');
    load('pixiv-batch/state-storage.js');
    load('pixiv-batch/batch-download-defaults.js'); load('pixiv-batch-alt/alt-state.js');
    load('pixiv-batch-alt/alt-queue-model.js');
    load('pixiv-batch-alt/alt-queue.js');
    const render = context.renderQueue;
    context.renderQueue = (item, statusChanged) => renders.push({item, statusChanged});
    context.updateStats = () => {};
    run("state.queue = Array.from({length: 500}, (_, id) => ({id: String(id), kind: 'illust', status: 'pending'})); state.isPaused = false;");
    return {context, run, timers, requests, renders, stored, render,
        serializations: () => serializations,
        async flush() {
            const callbacks = [...timers.values()]; timers.clear();
            callbacks.forEach(fn => fn());
            await new Promise(resolve => setImmediate(resolve));
        }};
}

test('reloads only the server page and coalesces incremental row updates', async () => {
    const {fixture, header, work} = require('./packet-client-fixture');
    const h = fixture();
    h.queue.packets.push(header('a'));
    h.queue.items.set('a', Array.from({length:125}, (_, id) => work(id)));
    await h.mount();
    assert.equal(h.state.queue.length, 50);
    const untouched = h.state.queue[40];
    const before = h.renders.length;
    for (let i = 0; i < 30; i++) h.emit('a', work(i).key, 'running');
    assert.equal(h.renders.length - before, 30);
    assert.ok(h.renders.slice(before).every(call => call.row));
    assert.equal(h.state.queue[40], untouched);
    assert.equal(h.writes().length, 0);
    assert.equal((await h.api.allWorks()).length, 125);
    h.api.close();
    assert.equal(h.timers.size, 0);
});

test('命令式单行更新保留其它节点并更新恢复与当前下载控件', () => {
    const h = harness();
    const writes = [];
    const nodes = Array.from({length: 500}, (_, i) => ({set outerHTML(value) { writes.push(i); }}));
    const list = {children: nodes, replaceChild(row, old) { writes.push(nodes.indexOf(old)); }};
    let recovery = 0, current = 0, pack = 0;
    Object.assign(h.context, {document: {getElementById: () => list},
        requestAnimationFrame: fn => h.timers.set('frame', fn),
        downloadQueueVueActive: () => false, altQueueVueActive: () => false,
        renderQueueRecovery: () => recovery++, refreshCurrentCard: () => current++,
        updateAdminPackButton: () => pack++, buildQueueItemHtml: () => 'updated', queueItemRow: () => ({})});
    const item = h.run('state.queue[42]');
    item.status = 'completed';
    h.render(item, true);
    h.timers.get('frame')();
    assert.deepEqual(writes, [42]);
    assert.equal(recovery, 0);
    assert.equal(current, 1);

    assert.equal(list.children[41], nodes[41]);
});

test('后端状态写入按顺序完成，凭据设置与 Packet 独立', async () => {
    const h = harness();
    let release;
    h.context.fetch = async (url, options) => {
        h.requests.push(JSON.parse(options.body));
        if (h.requests.length === 1) return new Promise(resolve => { release = resolve; });
        return {ok: true};
    };
    const failed = h.context.persistStoreEntries({manualPreference: 'one'});
    const credential = h.context.persistStoreEntries({pixiv_cookie: 'new-fixture'});
    await new Promise(resolve => setImmediate(resolve));
    release({ok: false, status: 503});
    await assert.rejects(failed, /503/);
    await credential;
    assert.equal(h.requests[1].state.pixiv_cookie, 'new-fixture');
    assert.ok(h.requests.every(body => body.state.pixiv_batch_queue === undefined));
    assert.equal(h.serializations(), 0);
});
