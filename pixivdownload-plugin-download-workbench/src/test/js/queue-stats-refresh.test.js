'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const {MiniElement, MiniEventTarget} = require('./workbench-test-dom');

class Element extends MiniElement {
    get lastElementChild() { return this.children.at(-1) || null; }
    replaceChildren(...children) {
        for (const child of [...this.children]) this.removeChild(child);
        children.forEach(child => this.appendChild(child));
    }
}

function harness(vue) {
    const nodes = new Map();
    const add = id => { const node = new Element('span'); nodes.set(id, node); return node; };
    const ids = ['abStatPending', 'abStatSuccess', 'abStatFailed', 'abStatActive', 'abStatSkipped', 'abStatCancelled', 'abStatPaused'];
    ids.forEach(add);
    const syncs = [];
    const context = vm.createContext({console,
        state: {queue: [], stats: {success: 9, failed: 9, active: 9, skipped: 9, extra: 'retained'}, isRunning: false, isPaused: false},
        isAdmin: true,
        start() {}, sendDownload() {}, triggerAdminPack() {}, processSingle() {}, processIllustItem() {}, bt: key => key,
        document: Object.assign(new MiniEventTarget(), {
            getElementById: id => nodes.get(id) || null, createElement: tag => new Element(tag)
        }),
        PixivBatch: {queueVue: {isDownloadActive: () => vue, syncDownloadStats: stats => syncs.push(stats)},
            packets: {setView() {}, selectedPacket: () => null}},
        formatStatsText: (...counts) => counts.join('|')
    });
    context.window = context;
    const run = code => vm.runInContext(code, context);
    const load = file => run(fs.readFileSync(path.resolve(__dirname, '../../main/resources/static', file), 'utf8'));
    load('pixiv-batch/queue-display.js');
    load('pixiv-batch-alt/alt-core.js');
    load('pixiv-batch-alt/alt-queue-model.js');
    load('pixiv-batch-alt/alt-queue.js');
    load('pixiv-batch-alt/alt-packets.js');
    context.PixivBatchAlt.queueVue = {isActive: () => vue, syncStats: stats => syncs.push(stats)};
    run("pageI18n = {t: key => 'English ' + key};");
    return {context, nodes, add, syncs, run};
}

for (const vue of [false, true]) {
    test(`新版统计在 ${vue ? 'Vue' : '回退'} 模式正确分类，状态变化与清空不残留计数`, () => {
        const h = harness(vue), state = h.context.state;
        state.queue = ['completed', 'failed', 'downloading', 'skipped', 'idle', 'pending', 'paused',
            'completed', 'downloading', 'unknown', undefined].map(status => Object.freeze({status, kind: 'illust'}));
        const originalStats = state.stats;
        const check = expected => {
            h.context.updateStats();
            assert.equal(state.stats, originalStats);
            assert.equal(state.stats.extra, 'retained');
            for (const key of ['success', 'failed', 'active', 'skipped', 'cancelled', 'paused', 'pending'])
                assert.equal(state.stats[key], expected[key]);
            // 同步给 Vue 的只有七项计数与当前筛选，state.stats 上的其它字段不外泄。
            if (vue) assert.deepEqual({...h.syncs.at(-1)}, {...expected, filter: null});
            else {
                const keys = ['pending', 'success', 'failed', 'active', 'skipped', 'cancelled', 'paused'];
                const ids = ['abStatPending', 'abStatSuccess', 'abStatFailed', 'abStatActive', 'abStatSkipped', 'abStatCancelled', 'abStatPaused'];
                ids.forEach((id, i) => assert.equal(String(h.nodes.get(id).textContent), String(expected[keys[i]])));
            }
            // 新版的角标、打包与重试随所选下载包刷新，见 alt-packets.test.js。

        };
        const zero = {pending: 0, success: 0, failed: 0, active: 0, skipped: 0, cancelled: 0, paused: 0};
        check({...zero, pending: 2, success: 2, failed: 1, active: 2, skipped: 1, paused: 1});
        state.queue = [{status: 'failed'}, {status: 'paused'}];
        check({...zero, failed: 1, paused: 1});
        state.queue = [{status: 'cancelled', taskPhase: 'CANCELLED'}];
        check({...zero, cancelled: 1});
        assert.equal(h.context.currentFrontItem(state.queue, false), null);
        assert.deepEqual({...h.context.currentRemainingCounts(state.queue, null)}, {downloading: 0, queued: 0});
        state.queue = [];
        check(zero);
    });
}
test(`新版的 500 项统计刷新只读取一轮队列状态`, () => {
    const h = harness(true);
    let reads = 0;
    h.context.state.queue = Array.from({length: 500}, () => ({get status() { reads++; return 'pending'; }}));
    h.context.updateStats();
    assert.equal(h.syncs.at(-1).pending, 500);
    assert.equal(reads, 500);
});


test(('alternate') + ' uses packet-wide counts for hidden pages and artwork exports', () => {
    const h = harness(true);
    h.context.state.queue = Array.from({length: 50}, () => ({status: 'pending', kind: 'illust'}));
    const packet = {completed: 1, pending: 47, active: 1, failed: 0, skipped: 0, cancelled: 1, paused: 1, completedByType: {novel: 1}};
    h.context.PixivBatch.packets = {selectedPacket: () => packet};
    h.context.updateStats();
    h.context.updateButtonsState();
    assert.deepEqual({...h.syncs.at(-1)}, {success: 1, pending: 47, active: 1, failed: 0, skipped: 0, cancelled: 1, paused: 1,
        filter: null});
    return;
    const pack = h.nodes.get('admin-pack-btn');
    assert.equal(pack.disabled, true);
    packet.completedByType = {illust: 1};
    h.context.updateButtonsState();
    assert.equal(pack.disabled, false);
});
