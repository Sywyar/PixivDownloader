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

function fixture(alt) {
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
    for (const file of ['pixiv-batch/queue-display.js', 'pixiv-batch/batch-media-progress.js', 'pixiv-batch/batch-queue-model.js',
        ...(alt ? ['pixiv-batch-alt/alt-queue-model.js', 'pixiv-batch-alt/alt-queue.js'] : [])]) {
        vm.runInContext(read(file), context);
    }
    Object.assign(context, {renderQueue() {}, setCurrent() {}, renderCurrent() {}});
    const render = () => alt ? textOf(context.progressExtras(q))
            : context.formatImageDownloadProgressHtml(q.imageProgress, q.status)
                + context.formatUgoiraProgressHtml(q.ugoiraProgress, q.status);
    return {context, q, render,
        bars: () => alt ? nodesOf(context.progressExtras(q)).filter(n => n.attributes.role === 'progressbar').map(n => n.attributes)
            : [...render().matchAll(/<div\b[^>]*role="progressbar"[^>]*>/g)]
                .map(match => Object.fromEntries([...match[0].matchAll(/([\w-]+)="([^"]*)"/g)].map(m => [m[1], m[2]])))};
}

test('alt：所有媒体固定主、子两条，成功保留最后步骤，失败与重试不继承成功', () => {
    for (const kind of ['illust', 'novel']) {
        const {context: c, q, bars} = fixture(true);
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

test('alt：图片综合进度计入传输和并行处理，同图交接去重，短暂空快照不倒退', () => {
    const {context: c, q, bars} = fixture(true);
    q.totalImages = 3;
    q.imageProgress = {imageNumber: 2, totalImages: 3, progress: 50,
        processing: [{imageNumber: 1, phase: 'ffmpeg', outputIndex: 1, outputCount: 1}]};
    const first = c.queueProgressSnapshot(q);
    assert.equal(bars().length, 2);
    assert.equal(bars()[1]['aria-valuenow'], '50');
    assert.match(bars()[1]['aria-label'], /image-download/);
    const before = first.overallProgress;
    assert.ok(before > 0 && before < 100);
    q.imageProgress = {phase: 'processing', processing: [
        {imageNumber: 1, phase: 'verifying', outputIndex: 1, outputCount: 1},
        {imageNumber: 2, phase: 'ffmpeg-waiting'}]};
    assert.match(bars()[1]['aria-label'], /verifying/);
    assert.equal(bars()[1]['aria-valuenow'], undefined);
    const during = c.queueProgressSnapshot(q).overallProgress;
    q.imageProgress = null;
    assert.equal(c.queueProgressSnapshot(q).overallProgress, during);
    assert.ok(during >= before);
    assert.equal(Object.hasOwn(q, 'overallProgress'), false);
    q.downloadedCount = 3;
    assert.ok(Number(bars()[0]['aria-valuenow']) < 100);
    q.status = 'completed';
    assert.deepEqual(bars().map(bar => bar['aria-valuenow']), ['100', '100']);
    const duplicate = {...q, status: 'downloading', downloadedCount: 0,
        imageProgress: {imageNumber: 1, progress: 100, processing: [{imageNumber: 1, phase: 'verifying'}]}};
    assert.equal(c.progressExtrasModel(duplicate)[0].progress, 14);
});

test('alt：重试领取时的旧快照不抬高新执行的起始综合进度', () => {
    for (const kind of ['novel', 'illust']) {
        const {q, bars} = fixture(true);
        Object.assign(q, {kind, status: 'failed', startTime: 'old', novelStage: 'saving',
            imageProgress: {phase: 'finalizing'}});
        assert.ok(Number(bars()[0]['aria-valuenow']) > 0);
        q.status = 'pending';
        assert.equal(bars()[0]['aria-valuenow'], '0');
        Object.assign(q, {status: 'downloading', startTime: 'new'});
        assert.equal(bars()[0]['aria-valuenow'], '0');
        assert.equal(bars()[0]['aria-valuenow'], '0', '同一帧多次派生仍忽略旧快照');
        assert.equal(bars()[1]['aria-valuenow'], undefined);
        Object.assign(q, {novelStage: 'text', imageProgress: null, downloadedCount: 0});
        assert.equal(bars()[0]['aria-valuenow'], '0');
    }
});

test('alt：小说综合进度涵盖正文、图片、封面、生成和保存，未知子进度不伪造百分比', () => {
    const {context: c, q, bars} = fixture(true);
    Object.assign(q, {kind: 'novel', novelStage: 'text', novelText: {done: 5, total: 10}});
    assert.equal(bars()[0]['aria-valuenow'], '10');
    assert.equal(bars()[1]['aria-valuenow'], '50');
    Object.assign(q, {novelStage: 'downloading-images', novelText: null, novelEmbedded: {done: 1, total: 2}});
    assert.equal(bars()[0]['aria-valuenow'], '30');
    Object.assign(q, {novelStage: 'downloading-cover', novelEmbedded: null, novelCover: {done: 3, total: 0}});
    assert.equal(bars()[0]['aria-valuenow'], '40');
    assert.equal(bars()[1]['aria-valuenow'], undefined);
    assert.equal(bars()[1]['aria-busy'], 'true');
    for (const format of ['txt', 'html', 'epub']) {
        Object.assign(q, {novelStage: 'writing', novelFormat: format, novelCover: null});
        assert.equal(bars()[0]['aria-valuenow'], '60');
        assert.match(bars()[1]['aria-label'], new RegExp('novel-writing.*' + format.toUpperCase()));
        assert.equal(bars()[1]['aria-valuenow'], undefined);
    }
    q.novelStage = 'saving';
    assert.equal(bars()[0]['aria-valuenow'], '80');
    q.status = 'completed';
    assert.deepEqual(bars().map(bar => bar['aria-valuenow']), ['100', '100']);
    assert.equal(bars()[1]['aria-label'], 'batch:queue.message.completed');
});

test('alt：动图切换格式不会沿用子进度，综合进度涵盖解压与所有输出', () => {
    const {q, bars} = fixture(true);
    let previous = 0;
    for (const progress of [
        {phase: 'zip', zipProgress: 50},
        {phase: 'extract', extractedFrames: 5, totalFrames: 10},
        {phase: 'ffmpeg', outputIndex: 1, ffmpegProgress: 100},
        {phase: 'finalizing', outputIndex: 1},
        {phase: 'ffmpeg-waiting', outputIndex: 2, outputFormat: 'mp4'},
        {phase: 'ffmpeg', outputIndex: 2, ffmpegProgress: 37},
        {phase: 'finalizing', outputIndex: 2}
    ]) {
        q.ugoiraProgress = {...progress, outputCount: 2};
        assert.equal(bars().length, 2);
        const overall = Number(bars()[0]['aria-valuenow']);
        assert.ok(overall >= previous && overall < 100);
        previous = overall;
        if (progress.phase === 'ffmpeg-waiting') {
            assert.equal(bars()[1]['aria-valuenow'], undefined);
            assert.equal(bars()[1]['aria-busy'], 'true');
            assert.match(bars()[1]['aria-label'], /waiting.*MP4/);
        }
        if (progress.ffmpegProgress === 37) assert.equal(bars()[1]['aria-valuenow'], '37');
    }
    q.status = 'completed';
    assert.deepEqual(bars().map(bar => bar['aria-valuenow']), ['100', '100']);
    assert.equal(bars()[1]['aria-label'], 'batch:queue.message.completed');
});

test(`classic：下载和并行转码分别显示，等待传输结束不残留字节进度`, () => {
    const f = fixture(false);
    f.q.imageProgress = {imageNumber: 2, totalImages: 3, downloadedBytes: 25, totalBytes: 100, progress: 25,
        processing: [{imageNumber: 1, totalImages: 3, phase: 'ffmpeg', outputFormat: 'png'}]};
    assert.equal(f.bars().length, 2);
    assert.equal(f.bars()[0]['aria-valuenow'], '25');
    assert.match(f.bars()[1]['aria-label'], /queue.media.converting.*1\/3/);
    assert.equal(f.bars()[1]['aria-valuenow'], undefined);
    f.q.imageProgress = {phase: 'processing',
        processing: [{imageNumber: 1, totalImages: 3, phase: 'ffmpeg-waiting', outputFormat: 'png'},
            {imageNumber: 2, totalImages: 3, phase: 'ffmpeg', outputFormat: 'png'}]};
    assert.equal(f.bars().length, 2);
    assert.match(f.bars()[0]['aria-label'], /queue.media.waiting/);
    assert.match(f.bars()[1]['aria-label'], /queue.media.converting/);
    assert.doesNotMatch(f.render(), /25 B|25%/);
    f.q.imageProgress = null;
    assert.equal(f.bars().length, 0);
    assert.ok(f.bars().every(bar => bar['aria-busy'] === 'false' && !bar['aria-valuenow']));
});

test(`classic：格式等待与校验显示真实阶段，终态隐藏旧进度，文本安全`, () => {
    const f = fixture(false);
    for (const phase of ['ffmpeg-waiting', 'ffmpeg', 'verifying', 'thumbnail', 'finalizing']) {
        f.q.imageProgress = {phase, outputFormat: 'png', outputIndex: 1, outputCount: 2, progress: 100};
        assert.match(f.render(), /queue.media\./);
        assert.match(f.render(), /PNG · 1\/2/);
        assert.doesNotMatch(f.render(), /100%/);
        assert.equal(f.bars().length, 1);
        const processing = f.bars()[0];
        assert.equal(processing['aria-busy'], 'true');
        assert.equal(processing['aria-valuenow'], undefined);
        assert.match(processing['aria-label'], /queue.media\./);
    }
    f.q.imageProgress.status = 'failed';
    assert.equal(f.bars()[0]['aria-busy'], 'false');
    assert.match(f.render(), /queue.media.failed/);
    f.q.imageProgress.outputFormat = '<img src=x onerror=alert(1)>';
    f.q.imageProgress.status = 'running';
    assert.doesNotMatch(f.render(), /<IMG/i);
    f.q.status = 'completed';
    assert.equal(f.render(), '');
    assert.equal(f.bars().length, 0);
});

test(`classic：多格式 Ugoira 进入下一轮等待时不继承上一格式 100%`, () => {
    const f = fixture(false);
    f.q.ugoiraProgress = f.context.mergeUgoiraProgress(
        {phase: 'ffmpeg', ffmpegProgress: 100, ffmpegOutTimeMs: 5000, outputFormat: 'webp'},
        {phase: 'ffmpeg-waiting', outputFormat: 'mp4', outputIndex: 2, outputCount: 2});
    assert.equal(f.q.ugoiraProgress.ffmpegProgress, undefined);
    assert.match(f.render(), /queue.media.waiting · MP4 · 2\/2/);
    assert.doesNotMatch(f.render(), /100%|5000/);
    assert.equal(f.bars().at(-1)['aria-busy'], 'true');
    assert.equal(f.bars().at(-1)['aria-valuenow'], undefined);
    f.q.ugoiraProgress = {phase: 'ffmpeg', status: 'running', ffmpegProgress: 37, outputFormat: 'mp4'};
    assert.match(f.render(), /37%/);
    const conversion = f.bars().find(bar => bar['aria-label'].includes('queue.media.converting'));
    assert.equal(conversion['aria-valuenow'], '37');
    assert.equal(conversion['aria-busy'], 'false');
    f.q.ugoiraProgress = {phase: 'finalizing', status: 'running'};
    const finalizing = f.bars().find(bar => bar['aria-label'].includes('queue.media.finalizing'));
    assert.equal(finalizing['aria-busy'], 'true');
    assert.equal(finalizing['aria-valuenow'], undefined);
    f.q.ugoiraProgress = {phase: 'zip', status: 'failed'};
    assert.equal(f.bars().every(bar => bar['aria-busy'] === 'false'), true);
});

for (const page of ['pixiv-batch.html', 'pixiv-batch-alt.html']) {
    test(page + ' accepts live media only for the selected run and typed work', async t => {
        const f = await packetPage(page);
        t.after(f.close);
        const run = '9223372036854775800';
        const items = ['illust', 'novel'].map(workType => ({key: {workType, id: '7'}, status: 'running'}));
        let resolveNovel;
        const novelStatus = new Promise(resolve => { resolveNovel = resolve; });
        await observe(f, items, undefined, {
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
            artworkId: 7, scheduleRunIdentity, downloadedCount: count, totalImages: 3, imageProgress: {progress: 22}});
        emit('novel', run, 6);
        emit('illust', '9223372036854775801', 5);
        assert.equal(art.downloadedCount, undefined);
        emit('illust', run, 1);
        assert.equal(art.downloadedCount, 1);
        assert.equal(art.imageProgress.progress, 22);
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
        f.batch.packets.close();
        emit('illust', run, 3);
        assert.equal(art.downloadedCount, 1);
    });

    test(page + ' restores only persisted outcomes and the exact translation job after reopening', async t => {
        const f = await packetPage(page);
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
}
