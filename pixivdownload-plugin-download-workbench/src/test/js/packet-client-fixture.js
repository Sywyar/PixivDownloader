'use strict';

const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {MiniEventTarget, MiniElement} = require('./workbench-test-dom');
const assets = path.resolve(__dirname, '../../main/resources/static');
const endpoint = '/api/download/batches';

function header(id, overrides = {}) {
    return {id, name: id, sourceType: 'test.ids', state: 'PAUSED', run: 1, runIdentity: '9223372036854775800',
        total: 0, completed: 0, failed: 0, skipped: 0, ...overrides};
}

function work(id, status = 'pending', workType = 'illust') {
    return {key: {workType, id: String(id)}, status, presentation: {title: 'Work ' + id}};
}

function fixture() {
    const requests = [], renders = [], messages = [], streams = [], timers = new Map(), media = new Map();
    const queue = {paused: true, settings: {concurrency: 2, intervalMs: 100}, pacing: {imageDelayMs: 0, pageDelayMs: null},
        packets: [], items: new Map(), submittedSnapshot: 'e'.repeat(64)};
    const owners = new Map(), events = new MiniEventTarget();
    const root = new MiniElement('main');
    class Element extends MiniElement {
        get isConnected() { return root.contains(this); }
        get options() { return this.children; }
        get selectedIndex() { return this.children.findIndex(node => node.value === this.value); }
        append(...children) { children.forEach(child => this.appendChild(child)); }
        before(child) { this.parentNode.insertBefore(child, this); }
        remove() { this.parentNode?.removeChild(this); }
    }
    const list = new Element('section');
    root.appendChild(list);
    let nextTimer = 0, respond;
    const document = {createElement: tag => new Element(tag), getElementById: id =>
        id === ('abQueueList') ? list : null};
    const state = {settings: {}, stats: {}, queue: []};
    const runtime = {get: type => owners.get(type), scheduledQueueItem: (kind, entry) =>
        ({kind, rawTitle: entry.presentation?.title, queueKey: kind + ':' + entry.workId})};
    let submissions = 0;
    // 工作台页面总会加载候选包模块；这里只保留下载包客户端用到的接口。
    const candidates = {submissionId: () => 'submission-' + ++submissions, update() {}, invalidate() {}, close() {}};
    const window = Object.assign(events, {PixivBatch: {queueTypes: runtime, candidates, scheduleSources: {
        descriptor: () => ({activationToken: 'activation-one', packetItems: true}), refresh: async () => {}
    }}});
    window.PixivBatchAlt = {engine: {}, queue: {}};
    // 测试给下载包设置 autoGroup（组号）即归入自动提交组；其余下载包各自成行，与后端分组列表一致。
    const groupRows = () => {
        const rows = [], groups = new Map();
        for (const packet of queue.packets) {
            if (packet.state === 'CANDIDATE') continue;
            if (!packet.autoGroup) { rows.push({id: packet.id, autoGroup: false, packetCount: 1, packet}); continue; }
            if (!groups.has(packet.autoGroup)) {
                groups.set(packet.autoGroup, []);
                rows.push({id: packet.autoGroup, members: groups.get(packet.autoGroup)});
            }
            groups.get(packet.autoGroup).push(packet);
        }
        return rows.map(row => {
            if (!row.members) return row;
            const members = row.members, states = members.map(packet => packet.state);
            const sum = field => members.reduce((total, packet) => total + (Number(packet[field]) || 0), 0);
            const state = states.some(value => ['RUNNING', 'PAUSING', 'CANCELLING'].includes(value)) ? 'RUNNING'
                : states.some(value => ['QUEUED', 'RETRY_LATER'].includes(value)) ? 'QUEUED'
                : ['SUSPENDED', 'FAILED', 'PAUSED'].find(value => states.includes(value))
                || (states.every(value => value === 'CANCELLED') ? 'CANCELLED' : 'COMPLETED');
            return {id: row.id, autoGroup: true, packetCount: members.length, name: members[0].name,
                memberSnapshot: require('node:crypto').createHash('sha256').update(JSON.stringify(members.map(p => p.id))).digest('hex'),
                sourceType: members[0].sourceType, createdTime: members[0].createdTime, state,
                ...Object.fromEntries(['total', 'completed', 'skipped', 'failed', 'cancelled', 'paused', 'active', 'pending']
                    .map(field => [field, sum(field)])),
                canResume: members.some(packet => packet.canResume), codes: [...new Set(members.map(packet => packet.code).filter(Boolean))],
                packet: members.length === 1 ? members[0] : null};
        });
    };
    const handle = async req => {
        const url = new URL(req.url, 'http://localhost');
        // 图片间隔与翻页间隔由下载插件保存，PUT 为部分更新。
        if (url.pathname === '/api/batch/pacing') {
            if (req.method !== 'PUT') return queue.pacing;
            Object.assign(queue.pacing, req.payload);
            return null;
        }
        const parts = url.pathname.slice(endpoint.length).split('/').filter(Boolean);
        const offset = Number(url.searchParams.get('offset') || 0), limit = Number(url.searchParams.get('limit') || 20);
        const exportInfo = url.searchParams.get('exportOrder') === 'true' ? {revision: 'a'.repeat(64)} : null;
        const candidates = queue.packets.filter(packet => packet.state === 'CANDIDATE');
        if (req.method === 'GET' && parts[0] === 'groups' && parts.length === 1) {
            const rows = groupRows();
            return {paused: queue.paused, settings: queue.settings, candidates, candidateSnapshot: queue.candidateSnapshot,
                submittedSnapshot: queue.submittedSnapshot, rows: rows.slice(offset, offset + limit), total: rows.length,
                waiting: queue.packets.filter(packet => packet.state === 'QUEUED').length};
        }
        if (req.method === 'GET' && parts[0] === 'groups' && parts[2] === 'packets') {
            const members = queue.packets.filter(packet => packet.autoGroup === parts[1]);
            return {offset, total: members.length, packets: members.slice(offset, offset + limit)};
        }
        if (req.method === 'GET' && parts[0] === 'groups' && parts[2] === 'items') {
            const members = queue.packets.filter(packet => packet.autoGroup === parts[1]);
            const items = members.flatMap(packet => (queue.items.get(packet.id) || []).map(item => ({...item, packetId: packet.id})));
            const page = items.slice(offset, offset + limit);
            return {offset, exportInfo, items: page, total: items.length, offPageActiveWork: null,
                packets: members.filter(packet => page.some(item => item.packetId === packet.id))};
        }
        if (req.method === 'GET' && parts.length === 0) {
            const listed = url.searchParams.get('finishedLast') === 'true' ? queue.packets
                : queue.packets.filter(packet => packet.state !== 'CANDIDATE');
            return {paused: queue.paused, settings: queue.settings, candidates, candidateSnapshot: queue.candidateSnapshot,
                submittedSnapshot: queue.submittedSnapshot, packets: listed.slice(offset, offset + limit), total: listed.length,
                waiting: queue.packets.filter(packet => packet.state === 'QUEUED').length};
        }
        if (req.method === 'GET' && parts[1] === 'items') {
            const items = queue.items.get(parts[0]) || [];
            return {offset, exportInfo, items: items.slice(offset, offset + limit), total: items.length};
        }
        if (req.method === 'POST' && parts.join('/') === 'queue/enqueue') {
            const ids = req.payload?.definition?.ids;
            const itemCount = Array.isArray(ids) ? ids.length : 0;
            return {packet: header('new-packet', {state: 'CANDIDATE'}), added: itemCount || 1, itemCount};
        }
        if (req.method !== 'GET' && parts[0] === 'groups') return {applied: 1, skipped: 1};
        if (req.method === 'POST' && parts[1] === 'items') return queue.packets.find(p => p.id === parts[0]);
        if (req.method === 'GET') return queue.packets.find(p => p.id === parts[0]);
        return null;
    };
    const c = vm.createContext({window, document, state, BASE: '', AbortController, URLSearchParams, structuredClone,
        setTimeout(fn, delay) { timers.set(++nextTimer, {fn, delay}); return nextTimer; }, clearTimeout: id => timers.delete(id),
        EventSource: class extends MiniEventTarget {
            constructor(url) { super(); this.url = url; streams.push(this); }
            close() { this.closed = true; }
        },
        fetch: async (url, options) => {
            const req = {url, ...options, payload: options.body && JSON.parse(options.body)};
            requests.push(req);
            const value = respond ? await respond(req, handle) : await handle(req);
            return value instanceof Response ? value : value == null ? new Response(null, {status: 204})
                : Response.json(value);
        },
        bt: key => key, pixivHeader: () => ({'X-Acquisition-Credentials': 'library-id'}),
        syncSettings() {}, updateButtonsState() {}, updateStats() {},
        renderQueue: (row, changed) => renders.push({row, changed}), syncAllResultsQueueState() {},
        setStatus: (message, tone) => messages.push({message, tone}),
        chooseQueuePathAction: async () => ({value: 'DEFAULT_NAME', remember: false}),
        uiConfirmKey: async () => true, ensureSharedSSE() {},
        addSSEListener(id, fn) { media.set(fn, id); }, removeSSEListener(id, fn) { media.delete(fn); }
    });
    const html = fs.readFileSync(path.join(assets, 'pixiv-batch-alt.html'), 'utf8');
    const script = html.match(/<script src="(\/pixiv-batch\/packet-queue\.js)"><\/script>/)[1];
    vm.runInContext(fs.readFileSync(path.join(assets, script), 'utf8'), c, {filename: script});
    const api = window.PixivBatch.packets;
    const tick = async () => {
        for (const [id, task] of [...timers]) {
            if (![0, 80].includes(task.delay) || !timers.delete(id)) continue;
            await task.fn();
        }
    };
    return {api, c, state, queue, requests, renders, streams, timers, media, owners, window, root, messages,
        respond(fn) { respond = fn; },
        async mount() { api.open(); await tick(); await tick(); },
        async flush() { await tick(); await tick(); },
        emit(packetId, key, status, group) {
            streams.at(-1).dispatchEvent({type: 'change', data: JSON.stringify({packetId, work: key, status, group})});
        },
        select(id) { api.select(id); },
        writes() { return requests.filter(req => req.method !== 'GET'); }
    };
}
module.exports = {fixture, header, work, endpoint};
