'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const {MiniElement, MiniEventTarget} = require('./pixiv-layout-feedback-test-dom');

class Element extends MiniElement {
    get lastElementChild() { return this.children.at(-1) || null; }
    replaceChildren(...children) {
        for (const child of [...this.children]) this.removeChild(child);
        children.forEach(child => this.appendChild(child));
    }
}

function harness(alt, vue) {
    const nodes = new Map();
    const add = id => { const node = new Element('span'); nodes.set(id, node); return node; };
    const ids = alt
        ? ['abStatPending', 'abStatSuccess', 'abStatFailed', 'abStatActive', 'abStatSkipped']
        : ['stat-count-pending', 'stat-count-success', 'stat-count-failed', 'stat-count-active',
            'stat-count-skipped', 'stats-bar', 'btn-start', 'btn-pause', 'admin-pack-btn'];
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
    if (alt) {
        load('pixiv-batch-alt/alt-core.js');
        load('pixiv-batch-alt/alt-queue-model.js');
        load('pixiv-batch-alt/alt-queue.js');
        load('pixiv-batch-alt/alt-packets.js');
        context.PixivBatchAlt.queueVue = {isActive: () => vue, syncStats: stats => syncs.push(stats)};
        run("pageI18n = {t: key => 'English ' + key};");
    } else {
        load('pixiv-batch/download-speed.js');
        load('pixiv-batch/batch-queue-view.js');
        load('pixiv-batch/batch-download.js');
    }
    return {context, nodes, add, syncs, run};
}

for (const alt of [false, true]) {
    for (const vue of [false, true]) {
        test(`${alt ? '新版' : '经典'}统计在 ${vue ? 'Vue' : '回退'} 模式正确分类，状态变化与清空不残留计数`, () => {
            const h = harness(alt, vue), state = h.context.state;
            state.queue = ['completed', 'failed', 'downloading', 'skipped', 'idle', 'pending', 'paused',
                'completed', 'downloading', 'unknown', undefined].map(status => Object.freeze({status, kind: 'illust'}));
            const originalStats = state.stats;
            const check = expected => {
                h.context.updateStats();
                assert.equal(state.stats, originalStats);
                assert.equal(state.stats.extra, 'retained');
                for (const key of ['success', 'failed', 'active', 'skipped']) assert.equal(state.stats[key], expected[key]);
                if (vue) assert.deepEqual({...h.syncs.at(-1)}, expected);
                else {
                    const keys = ['pending', 'success', 'failed', 'active', 'skipped'];
                    const ids = alt ? ['abStatPending', 'abStatSuccess', 'abStatFailed', 'abStatActive', 'abStatSkipped']
                        : keys.map(key => 'stat-count-' + key);
                    ids.forEach((id, i) => assert.equal(String(h.nodes.get(id).textContent), String(expected[keys[i]])));
                }
                // 新版的角标、打包与重试随所选下载包刷新，见 alt-packets.test.js。
                if (!alt) {
                    assert.equal(h.nodes.get('stats-bar').textContent,
                        [expected.pending, expected.success, expected.failed, expected.active, expected.skipped].join('|'));
                }
            };
            check({pending: 3, success: 2, failed: 1, active: 2, skipped: 1});
            state.queue = [{status: 'failed'}, {status: 'paused'}];
            check({pending: 1, success: 0, failed: 1, active: 0, skipped: 0});
            state.queue = [{status: 'cancelled', taskPhase: 'CANCELLED'}];
            check({pending: 0, success: 0, failed: 0, active: 0, skipped: 0});
            assert.equal(h.context.currentFrontItem(state.queue, false), null);
            assert.deepEqual({...h.context.currentRemainingCounts(state.queue, null)}, {downloading: 0, queued: 0});
            state.queue = [];
            check({pending: 0, success: 0, failed: 0, active: 0, skipped: 0});
        });
    }
    test(`${alt ? '新版' : '经典'}的 500 项统计刷新只读取一轮队列状态`, () => {
        const h = harness(alt, true);
        let reads = 0;
        h.context.state.queue = Array.from({length: 500}, () => ({get status() { reads++; return 'pending'; }}));
        h.context.updateStats();
        assert.equal(h.syncs.at(-1).pending, 500);
        assert.equal(reads, 500);
    });

    if (!alt) test('经典打包按钮仅在有已完成插画时启用', () => {
        const h = harness(alt, true), state = h.context.state;
        const button = h.nodes.get('admin-pack-btn');
        state.queue = [{id: '31', kind: 'novel', status: 'completed'},
            {id: '32', kind: 'plugin-work', status: 'completed'},
            {id: '33', kind: 'illust', status: 'pending'}];
        h.context.updateStats();
        h.context.updateButtonsState();
        assert.equal(button.disabled, true);
        state.queue[2].status = 'completed';
        h.context.updateStats();
        h.context.updateButtonsState();
        assert.equal(button.disabled, false);
        state.queue[2].status = 'failed';
        h.context.updateStats();
        h.context.updateButtonsState();
        assert.equal(button.disabled, true);
        state.queue[2].status = 'completed';
        h.context.updateButtonsState();
        assert.equal(button.disabled, false);
    });
}

for (const alt of [false, true]) {
    test((alt ? 'alternate' : 'classic') + ' uses packet-wide counts for hidden pages and artwork exports', () => {
        const h = harness(alt, true);
        h.context.state.queue = Array.from({length: 50}, () => ({status: 'pending', kind: 'illust'}));
        const packet = {completed: 1, pending: 49, active: 1, failed: 0, skipped: 0, completedByType: {novel: 1}};
        h.context.PixivBatch.packets = {selectedPacket: () => packet};
        h.context.updateStats();
        h.context.updateButtonsState();
        assert.deepEqual({...h.syncs.at(-1)}, {success: 1, pending: 49, active: 1, failed: 0, skipped: 0});
        if (alt) return;
        const pack = h.nodes.get('admin-pack-btn');
        assert.equal(pack.disabled, true);
        packet.completedByType = {illust: 1};
        h.context.updateButtonsState();
        assert.equal(pack.disabled, false);
    });
}
