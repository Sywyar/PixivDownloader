'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {packetPage, observe} = require('./pixiv-packet-fixture');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');
const root = path.join(__dirname, '../../main/resources/static');
const read = name => fs.readFileSync(path.join(root, name), 'utf8');

function element(tag, cls, text = '') {
    const node = {tag, cls, text, children: [], attributes: {}, style: {},
        appendChild(child) { this.children.push(child); },
        setAttribute(key, value) { this.attributes[key] = value; }};
    node.classList = {add(value) { node.cls += ' ' + value; }};
    return node;
}
const textOf = node => node ? node.text + node.children.map(textOf).join(' ') : '';
const nodesOf = node => node ? [node, ...node.children.flatMap(nodesOf)] : [];

function fixture() {
    const q = {id: '123', kind: 'illust', status: 'downloading', totalImages: 1, downloadedCount: 0};
    const context = vm.createContext({
        window: {PixivBatch: {}, PixivBatchAlt: {engine: {}, queue: {}}},
        QUICK_FETCH_MODE: 'quick-fetch', SINGLE_IMPORT_MODE: 'single-import',
        state: {queue: [q], settings: {}, sseListeners: {}},
        document: {createTextNode: text => element('#text', '', text)}, el: element,
        bt: (key, fallback, args) => key + (args ? ' ' + Object.values(args).join('/') : ''),
        esc: value => String(value).replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;'),
        formatBytes: n => n + ' B', formatDurationMs: n => n + ' ms',
    }, {codeGeneration: {strings: false, wasm: false}});
    for (const file of ['pixiv-batch/queue-display.js', 'pixiv-batch/batch-media-progress.js',
        ...(['pixiv-batch-alt/alt-queue-model.js', 'pixiv-batch-alt/alt-queue.js'])]) {
        vm.runInContext(read(file), context);
    }
    Object.assign(context, {renderQueue() {}, setCurrent() {}, renderCurrent() {}});
    const render = () => textOf(context.progressExtras(q));
    return {context, q, render,
        bars: () => nodesOf(context.progressExtras(q)).filter(n => n.attributes.role === 'progressbar').map(n => n.attributes)};
}

test('所有媒体固定主、子两条，成功保留最后步骤，失败与重试不继承成功', () => {
    for (const kind of ['illust', 'novel']) {
        const {context: c, q, bars} = fixture();
        Object.assign(q, {kind, taskId: 'attempt-a'});
        assert.deepEqual(Array.from(c.progressExtrasModel(q), entry => entry.key), ['overall', 'current']);
        Object.assign(q, {status: 'completed', downloadedCount: 1});
        assert.deepEqual(bars().map(bar => bar['aria-valuenow']), ['100', '100']);
        assert.ok(bars().every(bar => bar['aria-busy'] === 'false'));
        assert.equal(bars()[1]['aria-label'], 'batch:queue.message.completed');
        Object.assign(q, {taskId: 'attempt-b', status: 'downloading', downloadedCount: 0, novelStage: 'text'});
        assert.equal(bars()[0]['aria-valuenow'], '0');
        assert.equal(bars()[1]['aria-valuenow'], undefined);
        q.status = 'failed';
        assert.ok(bars().every(bar => bar['aria-busy'] === 'false' && bar['aria-valuenow'] !== '100'));
        q.status = 'pending';
        assert.equal(bars()[0]['aria-valuenow'], '0');
        assert.equal(bars().length, 2);
    }
});

test('未知插件从执行步骤提供名称和计数，整体进度独立于当前步骤', () => {
    const {q, bars, render} = fixture();
    Object.assign(q, {kind: 'example', overallPercent: 27,
        stepProgress: {label: '索引图层', detail: 'WEBP', unit: 'COUNT', completed: 2, total: 5}});
    assert.equal(bars()[0]['aria-valuenow'], '27');
    assert.match(bars()[1]['aria-label'], /索引图层/);
    assert.equal(bars()[1]['aria-valuenow'], '40');
    assert.match(render(), /WEBP · 2 \/ 5/);
    q.stepProgress = {label: '传输分块', unit: 'BYTES', completed: 17, total: 0};
    assert.equal(bars()[1]['aria-valuenow'], undefined);
    assert.match(render(), /17 B/);
    q.stepProgress = {label: '媒体转码', unit: 'MILLISECONDS', completed: 300, total: 300};
    assert.match(render(), /300 ms/);
    assert.equal(bars()[1]['aria-valuenow'], '100');
    assert.equal(bars()[0]['aria-valuenow'], '27');
    q.overallPercent = 12;
    assert.equal(bars()[0]['aria-valuenow'], '27');
    q.status = 'pending';
    assert.equal(bars()[0]['aria-valuenow'], '0');
    q.status = 'downloading';
    assert.equal(bars()[1]['aria-valuenow'], undefined);
    q.stepProgress = {label: '重试', unit: 'COUNT', completed: 1, total: 4};
    assert.equal(bars()[1]['aria-valuenow'], '25');
});

test('accepts live media only for the selected run and typed work', async t => {
    const f = await packetPage();
    t.after(f.close);
    const run = '9223372036854775800';
    const items = ['illust', 'novel'].map(workType => ({key: {workType, id: '7'}, status: 'running'}));
    let resolveNovel;
    const novelStatus = new Promise(resolve => { resolveNovel = resolve; });
    const header = await observe(f, items, undefined, {
        header: {state: 'RUNNING', runIdentity: run},
        readApi: request => {
            assert.equal(request.url, '/api/novel/status/7?scheduleRunIdentity=' + run);
            return novelStatus;
        }
    });
    const [art, novel] = f.c.state.queue;
    const sse = f.streams.find(s => s.url === '/api/sse/download');
    const packet = f.streams.find(s => s.url === '/api/download/batches/events');
    const emit = (workType, scheduleRunIdentity, count) => sse.emit('download-status', {workType,
        artworkId: 7, scheduleRunIdentity, title: 'Live title', presentationAttributes: {xRestrict: '2'},
        downloadedCount: count, totalImages: 3, overallPercent: 14, stepProgress: {label: 'provider step'}, imageProgress: {progress: 22}});
    emit('novel', run, 6);
    emit('illust', '9223372036854775801', 5);
    assert.equal(art.downloadedCount, undefined);
    emit('illust', run, 1);
    assert.equal(art.downloadedCount, 1);
    assert.equal(art.imageProgress.progress, 22);
    assert.equal(art.stepProgress.label, 'provider step');
    assert.equal(art.overallPercent, 14);
    assert.equal(novel.downloadedCount, undefined);
    packet.emit('change', {packetId: 'packet-7', work: novel.workKey, status: 'failed'});
    resolveNovel(Response.json({success: true, novelId: 7, stage: 'writing'}));
    await new Promise(done => setImmediate(done));
    assert.equal(novel.novelStage, undefined);
    items[0].status = 'cancelled';
    packet.emit('change', {packetId: 'packet-7', work: art.workKey, status: 'cancelled'});
    emit('illust', run, 2);
    assert.equal(art.downloadedCount, 1);
    assert.deepEqual(Object.keys(f.c.state.sseListeners), []);
    items[0].message = 'batch.work.cancelled';
    for (let i = 0; i < 100 && !art.failureCode; i++) await new Promise(done => setTimeout(done, 10));
    assert.equal(art.failureCode, 'batch.work.cancelled');
    assert.equal(art.title, 'Live title');
    assert.equal(art.xRestrict, 2);
    header.runIdentity = '9223372036854775799';
    packet.emit('reset', {});
    for (let i = 0; i < 100 && f.c.state.queue[0] === art; i++) await new Promise(done => setTimeout(done, 10));
    assert.equal(f.c.state.queue[0].title, '7');
    f.batch.packets.close();
    emit('illust', run, 3);
    assert.equal(art.downloadedCount, 1);
});

test('restores only persisted outcomes and the exact translation job after reopening', async t => {
    const f = await packetPage();
    t.after(f.close);
    const job = 'abbd0195-118a-49d5-aa88-8a91f43cd8fe';
    const items = [{key: {workType: 'illust', id: '8'}, status: 'downloaded',
        result: {attributes: {bookmarkStatus: 'skipped', collectionStatus: 'exists', downloadedCount: '2', totalImages: '2'}}},
        {key: {workType: 'novel', id: '8'}, status: 'downloaded', result: {liveStatusAvailable: true,
            attributes: {bookmarkStatus: 'failed', collectionStatus: 'success', downloadedCount: '1', translationJobId: job}}},
        {key: {workType: 'novel', id: '10'}, status: 'downloaded', result: {attributes: {downloadedCount: '1'}}}];
    const reads = [];
    await observe(f, items, undefined, {
        header: {state: 'COMPLETED', runIdentity: '9223372036854775800'},
        readApi: request => {
            reads.push(request.url);
            return Response.json({phase: 'DONE', done: true, elapsedSeconds: 17, seriesPending: 0, failureReason: 'private'});
        }
    });
    const [art, novel, otherNovel] = f.c.state.queue;
    assert.equal(art.downloadedCount, 2);
    assert.equal(art.bookmarkResult.status, 'skipped');
    assert.equal(art.collectionResult.status, 'exists');
    assert.equal(novel.bookmarkResult.status, 'failed');
    assert.equal(novel.collectionResult.status, 'success');
    assert.equal(novel.downloadedCount, 1);
    assert.equal(otherNovel.liveStatus, null);
    assert.deepEqual(reads, ['/api/novel/translate-status/8?jobId=' + job]);
    assert.equal(novel.liveStatus.phase, 'DONE');
    assert.equal(novel.liveStatus.elapsedSeconds, 17);
    assert.equal(novel.liveStatus.failureReason, undefined);
    assert.equal(f.batch.queueTypes.queueLiveStatus(novel).tone, 'success');
});
