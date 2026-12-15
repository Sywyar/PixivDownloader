'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {harness, manifest, typeDescriptor} = require('./batch-queue-types-fixture');

const staticRoot = path.resolve(__dirname, '../../main/resources/static');
const novelRoot = path.resolve(__dirname, '../../../../pixivdownload-plugin-novel/src/main/resources/static');
const read = (root, file) => fs.readFileSync(path.join(root, file), 'utf8');
const modules = ['/pixiv-batch/pixiv-queue-type.js', ...['type', 'acquisition', 'view', 'search']
    .map(kind => '/pixiv-novel-download/novel-queue-' + kind + '.js')];
const scripts = Object.fromEntries(modules.map(file => [file, {source: read(file.includes('novel') ? novelRoot : staticRoot, file)}]));
const types = [typeDescriptor({type: 'illust', moduleUrl: modules[0], filters: ['pixiv-tags'], settings: ['media-output']}),
    typeDescriptor({type: 'novel', moduleUrl: modules[1], filters: ['novel-words'], settings: ['novel-settings-card']})];

async function packetPage(page = 'pixiv-batch-alt.html') {
    const h = harness([manifest(1, types), manifest(2, [])], scripts);
    const c = h.sandbox, writes = [], messages = [], streams = [];
    Object.assign(c, {
        console, state: {settings: {}, queue: [], isPaused: true, sseListeners: {}, sseRefs: {}}, AbortController, structuredClone, URLSearchParams,
        QUICK_PAGE_SIZE_ILLUST: 24, QUICK_PAGE_SIZE_NOVEL: 24, QUICK_FETCH_MODE: 'quick-fetch',
        SINGLE_IMPORT_MODE: 'single-import', SINGLE_IMPORT_NOVEL_SOURCE: 'single-import-novel',
        renderQuickIllustGrid() {}, pixivQuickInnerCard() {}, renderPixivSearchResults() {}, parseUserIdInput() {}, getUserMeta() {}, getCookie: () => '',
        pixivHeader: () => ({}), syncSettings() {}, getImageDelayMs: () => 12, getIntervalMs: () => 97,
        getSearchFiltersFromUI: () => ({}), bt: key => key, setStatus: msg => messages.push(msg),
        renderQueue() {}, updateStats() {}, updateButtonsState() {}, syncAllResultsQueueState() {},
        startSpeedMeter() {}, stopSpeedMeter() {}, accumulateDownloadSpeed() {},
        EventSource: class {
            constructor(url) { this.url = url; this.listeners = {}; streams.push(this); }
            addEventListener(event, fn) { this.listeners[event] = fn; }
            close() { this.closed = true; }
            emit(event, value) { this.listeners[event]({data: JSON.stringify(value)}); }
        }
    });
    const select = new Set(['queue-display.js', 'batch-download-defaults.js', 'pixiv-schedule-defaults.js',
        'media-settings.js', 'download-sse.js', 'batch-sse.js', 'alt-engine-stream.js', 'batch-path-actions.js', 'packet-queue.js']);
    for (const [, src] of read(staticRoot, page).matchAll(/<script\b[^>]*\bsrc="([^"]+)"/g)) {
        if (select.has(path.basename(src))) vm.runInContext(read(staticRoot, src), c, {filename: src});
    }
    const batch = c.window.PixivBatch;
    await h.qt.bootstrap();
    for (const type of ['illust','novel']) assert.ok(h.qt.get(type), 'Missing ' + type + ' publication');
    const manifestFetch = c.fetch;
    batch.scheduleSources = {descriptor: () => ({activationToken: 'explicit-token', packetItems: true})};
    // 工作台页面总会加载候选包模块；这里只保留下载包客户端用到的接口。
    let submissions = 0;
    batch.candidates = {submissionId: () => 'submission-' + ++submissions, update() {}, invalidate() {}, close() {}};
    let respond = request => Response.json({packet: {id: 'packet-id', state: 'CANDIDATE'},
        added: request.data?.definition?.source?.works?.length ?? 1});
    c.fetch = async (url, options) => {
        if (url.includes('/api/download/extensions')) return manifestFetch(url, options);
        const request = {url, ...options, data: options?.body ? JSON.parse(options.body) : null};
        writes.push(request);
        return respond(request);
    };
    return {c, batch, writes, messages, streams, respond: fn => { respond = fn; },
        close() { batch.packets.close(); h.qt.dispose(); }};
}

async function observe(f, items, onWrite = () => Response.json({}), {header, readApi} = {}) {
    const packet = {id: 'packet-7', run: 3, sourceType: 'explicit-list', state: 'SUSPENDED', completed: 0, skipped: 0, failed: 0, ...header};
    f.respond(request => {
        if (request.url === '/api/batch/pacing') return Response.json({imageDelayMs: 0, pageDelayMs: null});
        if (readApi && !request.url.startsWith('/api/download/batches')) return readApi(request);
        if (request.method !== 'GET') return onWrite(request);
        if (request.url.includes('/items?')) return Response.json({items, total: items.length});
        const queue = {total: 1, paused: true, settings: {concurrency: 2, intervalMs: 0}};
        // 合并显示默认开启：单个下载包在分组列表中自成一行。
        if (request.url.includes('/groups?')) return Response.json({...queue, rows: [{id: packet.id, autoGroup: false, packetCount: 1, packet}]});
        return Response.json({...queue, packets: [packet]});
    });
    f.batch.packets.open();
    for (let i = 0; i < 100 && !f.c.state.queue.length; i++) await new Promise(done => setTimeout(done, 10));
    assert.equal(f.c.state.queue.length, items.length, f.messages.join(' '));
    return packet;
}

module.exports = {packetPage, observe};
