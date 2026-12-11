'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {MiniElement} = require('./workbench-test-dom');

const source = fs.readFileSync(path.resolve(__dirname,
    '../../main/resources/static/pixiv-batch-alt/alt-legacy-queue.js'), 'utf8');
const endpoint = '/api/batch/legacy-queue';

class Element extends MiniElement {
    append(...nodes) { nodes.forEach(node => this.appendChild(node)); }
}

// 旧版队列待迁移接口的内存替身：每次移除生成新指纹，与后端约定一致。
function harness(items, {types = ['illust'], accept = true, confirm = true} = {}) {
    const store = {items: items.map(item => ({...item})), revision: 1};
    const fingerprint = () => 'f' + store.revision;
    const requests = [], enqueued = [], statuses = [], toasts = [], confirms = [];
    const root = new Element('main');
    const document = {createElement: tag => new Element(tag), getElementById: id => root.querySelector('#' + id)};
    const respond = (status, value) => ({ok: status < 300, status,
        json: async () => value});
    const context = vm.createContext({
        console, document, AbortController, URLSearchParams, BASE: '',
        window: {addEventListener() {}, PixivBatch: {
            queueTypes: {get: kind => types.includes(kind) ? {packetSource: 'explicit-list'} : null},
            packets: {enqueue: async (works, options) => {
                enqueued.push({works: Array.from(works, work => ({...work})), options: {...options}});
                if (!accept) return 0;
                options.onAccepted({id: 'packet-' + enqueued.length});
                return works.length;
            }}
        }},
        fetch: async (url, options = {}) => {
            const request = {url, method: options.method || 'GET', body: options.body ? JSON.parse(options.body) : null};
            requests.push(request);
            const parsed = new URL(url, 'http://localhost');
            if (request.method === 'GET') {
                const offset = Number(parsed.searchParams.get('offset')), limit = Number(parsed.searchParams.get('limit'));
                return respond(200, {total: store.items.length, fingerprint: fingerprint(), items: store.items.slice(offset, offset + limit)});
            }
            if (request.method === 'POST' && parsed.pathname === endpoint + '/remove') {
                if (request.body.fingerprint !== fingerprint()) return respond(409, {code: 'legacy.changed'});
                const removed = new Set(request.body.keys.map(key => key.kind + ':' + key.id));
                store.items = store.items.filter(item => !removed.has((item.kind || 'illust') + ':' + item.id));
                store.revision++;
                return respond(200, {total: store.items.length, fingerprint: fingerprint()});
            }
            if (request.method === 'DELETE') {
                if (parsed.searchParams.get('fingerprint') !== fingerprint()) return respond(409, {code: 'legacy.changed'});
                store.items = [];
                store.revision++;
                return {ok: true, status: 204, json: async () => null};
            }
            return respond(404, {});
        },
        bt: (key, fallback, vars) => key + (vars ? ' ' + JSON.stringify(vars) : ''),
        el: (tag, cls) => Object.assign(new Element(tag), {className: cls || ''}),
        abIconEl: () => new Element('span'),
        bindAltText: (node, read, attr) => { if (attr) node.setAttribute(attr, read()); else node.textContent = read(); },
        packetActionButton(id, icon, label, onClick) {
            const button = new Element('button');
            button.id = id;
            button.addEventListener('click', () => onClick(button));
            return button;
        },
        setDockStatus: (message, tone) => statuses.push({message, tone}),
        abToast: (tone, text) => toasts.push(text),
        abConfirm: async (key, fallback, vars, options) => { confirms.push({key, vars, options}); return confirm; }
    });
    context.window.PixivBatch.legacyQueue = undefined;
    vm.runInContext('window.PixivBatch = window.PixivBatch;', context);
    vm.runInContext(source, Object.assign(context, {window: context.window}), {filename: 'alt-legacy-queue.js'});
    const legacy = context.window.PixivBatch.legacyQueue;
    root.appendChild(legacy.build());
    const notice = () => document.getElementById('abLegacyQueue');
    const click = async id => { document.getElementById(id).dispatchEvent({type: 'click'}); for (let i = 0; i < 10; i++) await new Promise(done => setImmediate(done)); };
    return {legacy, store, requests, enqueued, statuses, toasts, confirms, notice, click,
        writes: () => requests.filter(request => request.method !== 'GET')};
}

test('没有旧版队列时提示收起；有旧队列时只显示数量，打开页面不写入', async () => {
    const empty = harness([]);
    await empty.legacy.refresh();
    assert.equal(empty.notice().hidden, true);
    const h = harness([{id: '1', kind: 'illust', status: 'idle'}, {id: '2', status: 'completed'}]);
    await h.legacy.refresh();
    assert.equal(h.notice().hidden, false);
    assert.match(h.notice().querySelector('.ab-legacy-queue-text').textContent, /legacy\.found .*"count":2/);
    assert.deepEqual(h.writes(), []);
});

test('导入只把未完成且类型可用的作品加入候选包，不自动开始；随后移除已导入与已完成记录', async () => {
    const h = harness([
        {id: '1', kind: 'illust', status: 'idle', title: 'A'},
        {id: '2', status: 'failed'},
        {id: '3', kind: 'illust', status: 'completed'},
        {id: '4', kind: 'illust', status: 'skipped'},
        {id: '5', kind: 'novel', status: 'paused'}]);
    await h.legacy.refresh();
    await h.click('abLegacyImport');
    assert.equal(h.enqueued.length, 1);
    assert.deepEqual(h.enqueued[0].works.map(work => [work.id, work.kind]), [['1', 'illust'], ['2', 'illust']]);
    assert.equal(h.enqueued[0].options.manual, true);
    assert.match(h.enqueued[0].options.submissionId, /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/);
    const remove = h.writes().find(request => request.url.endsWith('/remove'));
    assert.equal(remove.body.fingerprint, 'f1');
    assert.deepEqual(remove.body.keys, [{kind: 'illust', id: '1'}, {kind: 'illust', id: '2'},
        {kind: 'illust', id: '3'}, {kind: 'illust', id: '4'}]);
    // 类型不可用的作品保留在旧队列中并提示，提示条随剩余数量更新。
    assert.deepEqual(h.store.items.map(item => item.id), ['5']);
    assert.deepEqual(JSON.parse(JSON.stringify(h.statuses.at(-1))), {message: {key: 'legacy.kept', args: {count: 1}}, tone: 'info'});
    assert.equal(h.notice().hidden, false);
    assert.match(h.notice().querySelector('.ab-legacy-queue-text').textContent, /"count":1/);
});

test('入队未被接收时不移除旧记录；重试同一批使用同一提交 ID', async () => {
    const h = harness([{id: '1', kind: 'illust', status: 'idle'}], {accept: false});
    await h.legacy.refresh();
    await h.click('abLegacyImport');
    await h.click('abLegacyImport');
    assert.equal(h.enqueued.length, 2);
    assert.equal(h.enqueued[0].options.submissionId, h.enqueued[1].options.submissionId);
    assert.equal(h.writes().length, 0);
    assert.equal(h.store.items.length, 1);
});

test('丢弃先确认；取消不写入，确认后按读取时的指纹删除并收起提示', async () => {
    const cancelled = harness([{id: '1', kind: 'illust', status: 'idle'}], {confirm: false});
    await cancelled.legacy.refresh();
    await cancelled.click('abLegacyDiscard');
    assert.equal(cancelled.confirms[0].options.danger, true);
    assert.deepEqual(cancelled.writes(), []);
    const h = harness([{id: '1', kind: 'illust', status: 'idle'}]);
    await h.legacy.refresh();
    await h.click('abLegacyDiscard');
    assert.deepEqual(h.writes().map(request => [request.method, request.url]), [['DELETE', endpoint + '?fingerprint=f1']]);
    assert.equal(h.notice().hidden, true);
});
