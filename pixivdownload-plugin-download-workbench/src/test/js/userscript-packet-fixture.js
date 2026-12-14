'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {MiniElement} = require('./workbench-test-dom');

const root = path.resolve(__dirname, '../../../..');
const batchFiles = ['Pixiv URL 批量导入单作品下载器(URL Batch).user.js',
    'Pixiv User 批量下载器(User Batch).user.js', 'Pixiv 页面批量下载器(Page Scrape).user.js'];
const packetId = 'aaaaaaaa-1111-4111-8111-000000000001';
const entry = (id = packetId) => ({id, name: 'Test Packet', state: 'QUEUED', completed: 0, failed: 0, skipped: 0});
const defaultReply = req => {
    const pathname = new URL(req.url).pathname;
    if (pathname.endsWith('/schedule/sources')) return {body: {sources: ['explicit-list', 'user-new']
        .map(sourceType => ({sourceType, activationToken: 'live-source'}))}};
    if (pathname.endsWith('/acquisition/credentials')) return {body: {entries: [{id: 'primary'}], defaultId: 'primary'}};
    if (pathname.endsWith('/queue/enqueue')) {
        const itemCount = JSON.parse(req.data).definition.source.works?.length || 0;
        return {body: {packet: entry(), added: itemCount || 1, itemCount}};
    }
    if (pathname.endsWith('/queue/membership')) return {body: {matches:[]}};
    if (pathname === '/api/batch/pacing') return req.method === 'PUT' ? {status: 204} : {body: {imageDelayMs: 0, pageDelayMs: null}};
    // 合并显示：没有自动提交组时，每个下载包在分组列表中自成一行。
    if (pathname.endsWith('/batches/groups')) return {body: {rows: [{id: packetId, autoGroup: false, packetCount: 1, packet: entry()}],
        total: 1, paused: true, settings: {concurrency: 2, intervalMs: 1500}, candidateSnapshot: 'a'.repeat(64)}};
    if (pathname.endsWith('/batches')) return req.method === 'POST' ? {status: 202, body: entry()}
        : {body: {packets: [entry()], total: 1, paused: true, settings: {concurrency: 2, intervalMs: 1500}}};
    if (pathname.endsWith('/items')) return {body: {items: [], total: 0}};
    if (pathname.endsWith(packetId) && req.method === 'GET') return {body: entry()};
    return {status: 204};
};

function packetHarness(file = batchFiles[0], handler = () => undefined) {
    // 用例只模拟逐包列表时，分组列表按“没有自动提交组、每个下载包自成一行”换算，与后端行为一致。
    const groupsFromList = req => {
        const url = new URL(req.url);
        if (req.method !== 'GET' || !url.pathname.endsWith('/batches/groups')) return undefined;
        url.pathname = url.pathname.slice(0, -'/groups'.length);
        const listed = handler({...req, url: url.toString()});
        if (!listed?.body?.packets) return undefined;
        const {packets, ...queue} = listed.body;
        return {...listed, body: {...queue, rows: packets.map(packet => ({id: packet.id, autoGroup: false, packetCount: 1, packet}))}};
    };
    const source = fs.readFileSync(path.join(root, file), 'utf8');
    const requests = [], timers = new Map(), events = new Map(), values = new Map();
    const document = {createElement(tag) {
        const el = new MiniElement(tag, document);
        el.append = (...nodes) => nodes.forEach(child => el.appendChild(child));
        el.after = child => el.parentNode.appendChild(child);
        el.remove = () => el.parentNode?.removeChild(el);
        Object.defineProperties(el, {options: {get: () => el.children}, isConnected: {get: () => document.body.contains(el)}});
        return el;
    }};
    document.body = document.createElement('body');
    const ui = {elements: {imageDelay: {value: '0'}}, messages: [], rows: [], stats: null,
        setStatus(message, type) { this.messages.push({message, type}); },
        renderQueue(rows) { this.rows = rows; }, setCurrent(value) { this.current = value; },
        updateStats(stats) { this.stats = stats; }, updateButtonsState() {}, setUserInfo() {}};
    let nextTimer = 0;
    const context = vm.createContext({
        serverBase: 'http://localhost:8101', document, URL, URLSearchParams, crypto: require('node:crypto').webcrypto, AbortController, DOMException, console,
        PixivUserscriptI18n: {getLang: () => 'en-US', register() {}, t: key => key}, t: key => key,
        USERSCRIPT_DOWNLOAD_OPTIONS_KEY: 'options',
        GM_getValue: (key, fallback) => values.get(key) ?? fallback, GM_setValue: (key, value) => values.set(key, value),
        GM_deleteValue: key => values.delete(key), GM_listValues: () => Array.from(values.keys()),
        window: {addEventListener: (name, fn) => events.set(name, fn)},
        setTimeout(fn, delay) { timers.set(++nextTimer, {fn, delay}); return nextTimer; },
        clearTimeout: id => timers.delete(id),
        GM_xmlhttpRequest(req) {
            requests.push(req);
            Promise.resolve().then(() => handler(req) ?? groupsFromList(req)).then(result => {
                const reply = result ?? defaultReply(req);
                const responseText = reply.text ?? (reply.body == null ? '' : JSON.stringify(reply.body));
                req.onload({status: reply.status ?? 200, responseText});
            }, () => req.onerror());
            return {abort() { req.onabort?.(); }};
        }
    });
    const shared = name => {
        const begin = '// >>> SHARED:' + name + '.js', end = '// <<< SHARED:' + name + '.js';
        const start = source.indexOf(begin), stop = source.indexOf(end, start);
        assert.ok(start >= 0 && stop > start, name);
        return source.slice(start + begin.length, stop);
    };
    const config = source.match(/    const CONFIG = \{[\s\S]*?\n    \};/);
    assert.ok(config, file);
    vm.runInContext(config[0] + '\n' + shared('download-options') + '\n' + shared('userscript-packets'), context);
    const start = source.indexOf('    class DownloadManager extends UserscriptPacketQueue'), stop = source.indexOf('    class UI', start);
    assert.ok(start >= 0 && stop > start);
    vm.runInContext(source.slice(start, stop) + '\nthis.Manager = DownloadManager; this.options = UserscriptDownloadOptions;', context);
    const manager = new context.Manager(ui);
    const mount = () => {
        ui.elements.startBtn = document.createElement('button');
        document.body.appendChild(ui.elements.startBtn);
        ui.elements.interval = document.createElement('input');
        ui.elements.concurrent = document.createElement('input');
    };
    return {manager, context, requests, events, ui, source, shared, values, mount, timers, document};
}
module.exports = {packetHarness, batchFiles, packetId, entry, defaultReply};
