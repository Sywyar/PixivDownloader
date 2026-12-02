'use strict';

const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {MiniEventTarget, MiniElement} = require('./pixiv-layout-feedback-test-dom');
const assets = path.resolve(__dirname, '../../main/resources/static');
const endpoint = '/api/download/batches';

function header(id, overrides = {}) {
    return {id, name: id, sourceType: 'test.ids', state: 'PAUSED', run: 1, runIdentity: '9223372036854775800',
        total: 0, completed: 0, failed: 0, skipped: 0, ...overrides};
}

function work(id, status = 'pending', workType = 'illust') {
    return {key: {workType, id: String(id)}, status, presentation: {title: 'Work ' + id}};
}

function fixture(layout = 'classic') {
    const requests = [], renders = [], messages = [], streams = [], timers = new Map(), media = new Map();
    const queue = {paused: true, settings: {concurrency: 2, intervalMs: 100}, packets: [], items: new Map()};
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
        id === (layout === 'alt' ? 'abQueueList' : 'queue-list') ? list : null};
    const state = {settings: {}, stats: {}, queue: []};
    const runtime = {get: type => owners.get(type), scheduledQueueItem: (kind, entry) =>
        ({kind, rawTitle: entry.presentation?.title, queueKey: kind + ':' + entry.workId})};
    const window = Object.assign(events, {PixivBatch: {queueTypes: runtime, scheduleSources: {
        activationToken: () => 'activation-one', refresh: async () => {}
    }}});
    if (layout === 'alt') window.PixivBatchAlt = {engine: {}, queue: {}};
    const handle = async req => {
        const url = new URL(req.url, 'http://localhost');
        const parts = url.pathname.slice(endpoint.length).split('/').filter(Boolean);
        const offset = Number(url.searchParams.get('offset') || 0), limit = Number(url.searchParams.get('limit') || 20);
        if (req.method === 'GET' && parts.length === 0) return {paused: queue.paused, settings: queue.settings,
            packets: queue.packets.slice(offset, offset + limit), total: queue.packets.length};
        if (req.method === 'GET' && parts[1] === 'items') {
            const items = queue.items.get(parts[0]) || [];
            return {items: items.slice(offset, offset + limit), total: items.length};
        }
        if (req.method === 'POST' && !parts.length) return header('new-packet');
        if (req.method === 'GET') return queue.packets.find(p => p.id === parts[0]);
        return null;
    };
    const c = vm.createContext({window, document, state, BASE: '', AbortController, structuredClone,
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
        syncSettings() {}, updateButtonsState() {}, updateStats() {}, refreshCurrentCard() {},
        renderQueue: (row, changed) => renders.push({row, changed}), syncAllResultsQueueState() {},
        setStatus: (message, tone) => messages.push({message, tone}),
        chooseQueuePathAction: async () => ({value: 'DEFAULT_NAME', remember: false}),
        uiConfirmKey: async () => true, ensureSharedSSE() {},
        addSSEListener(id, fn) { media.set(fn, id); }, removeSSEListener(id, fn) { media.delete(fn); }
    });
    const html = fs.readFileSync(path.join(assets, layout === 'alt' ? 'pixiv-batch-alt.html' : 'pixiv-batch.html'), 'utf8');
    const script = html.match(/<script src="(\/pixiv-batch\/packet-queue\.js)"><\/script>/)[1];
    vm.runInContext(fs.readFileSync(path.join(assets, script), 'utf8'), c, {filename: script});
    const api = window.PixivBatch.packets;
    const tick = async () => {
        for (const [id, task] of [...timers]) {
            if (task.delay !== 80 || !timers.delete(id)) continue;
            await task.fn();
        }
    };
    return {api, c, state, queue, requests, renders, streams, timers, media, owners, window, root, messages,
        respond(fn) { respond = fn; },
        async mount() { api.open(); await tick(); await tick(); },
        async flush() { await tick(); await tick(); },
        emit(packetId, key, status) { streams.at(-1).dispatchEvent({type: 'change', data: JSON.stringify({packetId, work: key, status})}); },
        select(id) { const select = root.querySelector('select'); select.value = id; select.dispatchEvent({type: 'change'}); },
        writes() { return requests.filter(req => req.method !== 'GET'); }
    };
}
module.exports = {fixture, header, work, endpoint};
