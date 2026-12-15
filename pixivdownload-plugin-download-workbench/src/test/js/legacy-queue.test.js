'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {MiniElement} = require('./workbench-test-dom');
const {fixture, header} = require('./packet-client-fixture');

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
            scheduleSources: {descriptor: () => ({activationToken: 'activation-one'}), refresh: async () => {}},
            packets: {responseError: fixture().api.responseError,
                packetKeys: works => works.map(({kind, id}) => ({workType: kind, id})),
                request: async path => path.startsWith('/queue/membership') ? {matches: []} : null,
                enqueue: async (works, options) => {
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
                if (request.body.fingerprint !== fingerprint()) return respond(409, {code: 'batch.legacy-changed'});
                const removed = new Set(request.body.keys.map(key => key.kind + ':' + key.id));
                store.items = store.items.filter(item => !removed.has((item.kind || 'illust') + ':' + item.id));
                store.revision++;
                return respond(200, {total: store.items.length, fingerprint: fingerprint()});
            }
            if (request.method === 'DELETE') {
                if (parsed.searchParams.get('fingerprint') !== fingerprint()) return respond(409, {code: 'batch.legacy-changed'});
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
    return {legacy, store, requests, enqueued, statuses, toasts, confirms, notice, click, context,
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

test('嵌套清单按 JSON Pointer 读取上限，零容量不提交，较大上限仍受迁移预算约束', async t => {
    const schedules = require('./schedule-sources-test-support');
    const manifests = [0, 5000].map((maxItems, index) => {
        const schema = {type: 'object', properties: {'a/b': {type: 'object', properties: {'~works': {type: 'array', maxItems}}}},
            'x-packet-items': {array: '/a~1b/~0works', workType: 'work-a', id: '/id'}};
        return schedules.manifest(index + 1, [schedules.source({sourceType: 'explicit-list', frontend: null,
            activationToken: 'activation-' + index, publicationId: index + 11, inputSchemaJson: JSON.stringify(schema)})]);
    });
    const h = harness(Array.from({length: 1001}, (_, i) => ({id: String(i + 1)})));
    const sources = schedules.harness(manifests, new Map());
    t.after(() => sources.dispose());
    h.context.window.PixivBatch.scheduleSources = sources;
    await h.legacy.refresh();
    await h.click('abLegacyImport');
    assert.equal(sources.descriptor('explicit-list').packetMaxItems, 0);
    assert.equal(h.enqueued.length + h.writes().length, 0);
    assert.equal(h.store.items.length, 1001);
    await h.click('abLegacyImport');
    assert.equal(sources.descriptor('explicit-list').packetMaxItems, 5000);
    assert.deepEqual(h.enqueued.map(entry => entry.works.length), [1000, 1]);
    assert.equal(h.store.items.length, 0);
});

for (const [size, min, max, expected, left] of [
    [4, 1, 3, [3, 1], 0], [4, 2, 3, [2, 2], 0], [12, 4, 5, [4, 4, 4], 0], [4, 3, 3, [3], 1]
]) {
    test(`旧队列按本地引用与 allOf 的清单上下限分片，${size} 件每片 ${min} 至 ${max} 件`, async t => {
        const schedules = require('./schedule-sources-test-support');
        const schema = {type: 'object', $defs: {'work/list': {type: 'array', maxItems: max}},
            allOf: [{properties: {works: {$ref: '#/$defs/work~1list'}}}, {properties: {works: {minItems: min, maxItems: 10}}}],
            'x-packet-items': {array: '/works', workType: 'work-a', id: '/id'}};
        const sources = schedules.harness([schedules.manifest(1, [schedules.source({sourceType: 'explicit-list',
            frontend: null, inputSchemaJson: JSON.stringify(schema)})])], new Map());
        t.after(() => sources.dispose());
        const items = Array.from({length: size}, (_, i) => ({id: String(i + 1)}));
        const h = harness(items);
        h.context.window.PixivBatch.scheduleSources = sources;
        await h.legacy.refresh();
        await h.click('abLegacyImport');
        assert.deepEqual(h.enqueued.map(row => row.works.length), expected);
        assert.deepEqual(h.store.items, items.slice(size - left));
        if (left) assert.ok(h.toasts.some(text => text.includes('legacy.size-kept') && text.includes('"count":1')));
    });
}

const listLimits = {type: 'array', minItems: 2, maxItems: 3};
for (const [name, fields] of [
    ['条件与清单无关', {properties: {works: listLimits}, if: {required: ['name']}, then: {properties: {name: {maxLength: 4}}}}],
    ['条件两侧相同', {if: {required: ['name']}, then: {properties: {works: listLimits}}, else: {properties: {works: {...listLimits}}}}],
    ['可选依赖重复既有限制', {properties: {works: listLimits}, dependentSchemas: {name: {properties: {works: listLimits}}}}],
    ['外层取交集后各分支相同', {properties: {works: listLimits}, allOf: [{anyOf: [
        {properties: {works: {maxItems: 9}}}, {properties: {works: listLimits}}]}]}],
    ['无关依赖', {properties: {works: listLimits}, dependentSchemas: {name: {properties: {name: {maxLength: 4}}}}}],
    ['无关联合', {properties: {works: listLimits}, anyOf: [{properties: {name: {maxLength: 4}}}, {required: ['other']}]}],
    ['联合分支相同', {anyOf: [{properties: {works: listLimits}}, {properties: {works: {...listLimits, title: 'Other'}}}]}],
    ['空分支使用 allOf', {oneOf: [{type: 'object', properties: {works: listLimits}}, {allOf: [{type: 'null'}]}]}],
    ['空分支使用引用', {$defs: {empty: {type: 'null'}}, oneOf: [{type: 'object', properties: {works: listLimits}}, {$ref: '#/$defs/empty'}]}],
    ['两侧均使用引用', {$defs: {empty: {type: 'null'}, data: {type: 'object', properties: {works: listLimits}}},
        oneOf: [{$ref: '#/$defs/data'}, {$ref: '#/$defs/empty'}]}],
    ['带注释的条件', {if: {required: ['works'], $comment: 'list'}, then: {properties: {works: listLimits}}}],
    ['根级可空 oneOf', {oneOf: [{type: 'object', properties: {works: listLimits}}, {type: 'null'}]}],
    ['条件为真', {if: {required: ['works']}, then: {properties: {works: listLimits}}}],
    ['条件为假', {if: {type: 'array'}, else: {properties: {works: listLimits}}}],
    ['依赖清单', {dependentSchemas: {works: {properties: {works: listLimits}}}}],
    ['可空 anyOf', {properties: {works: {anyOf: [listLimits, {type: 'null'}]}}}],
    ['可空 oneOf', {properties: {works: {oneOf: [{type: 'null'}, listLimits]}}}],
    ['依赖和本地引用', {$defs: {list: listLimits}, dependentSchemas: {works: {
        properties: {works: {oneOf: [{$ref: '#/$defs/list'}, {const: null}]}}}}}],
    ['只约束必填项的分支', {properties: {works: listLimits}, oneOf: [{required: ['id']}, {required: ['works']}]}],
    ['空格编码', {$defs: {'list limit': listLimits}, properties: {works: {$ref: '#/$defs/list%20limit'}}}],
    ['字母编码', {$defs: {selected: listLimits}, properties: {works: {$ref: '#/$defs/s%65lected'}}}],
    ['编码和指针转义', {$defs: {'a/b~c': listLimits}, properties: {works: {$ref: '#/$defs/a%7E1b~0c'}}}],
    ['锚点', {$defs: {list: {$anchor: 'selected', allOf: [listLimits]}}, properties: {works: {$ref: '#selected'}},
        examples: [{$anchor: 'selected', maxItems: 1}]}],
    ['属性模式', {patternProperties: {'^works$': listLimits, '^other': {maxItems: 1}}, additionalProperties: false}],
    ['附加属性', {properties: {other: {maxItems: 1}}, additionalProperties: listLimits}],
    ['仅解码一次', {$defs: {'list%20limit': listLimits}, properties: {works: {$ref: '#/$defs/list%2520limit'}}}],
    ['多个匹配取交集', {properties: {works: {maxItems: 10}}, patternProperties: {'^wo': {minItems: 2}, 'ks$': {maxItems: 3}}}],
    ['间接引用', {allOf: [{$ref: '#/$defs/block'}, {$ref: '#block'}], $defs: {
        block: {$anchor: 'block', properties: {works: {$ref: '#list'}}}, rows: {$anchor: 'list', ...listLimits}}}]
]) {
    test('扩展来源清单上下限按定义分为 3 和 2 件，' + name, async t => {
        const schedules = require('./schedule-sources-test-support');
        const schema = {type: 'object', ...fields, 'x-packet-items': {array: '/works', workType: 'work-a', id: '/id'}};
        const descriptor = schedules.source({sourceType: 'explicit-list', frontend: null, inputSchemaJson: JSON.stringify(schema)});
        const sources = schedules.harness([schedules.manifest(1, [descriptor])], new Map());
        t.after(() => sources.dispose());
        const h = harness(['101', '102', '103', '104', '105'].map(id => ({id})));
        h.context.window.PixivBatch.scheduleSources = sources;
        await h.legacy.refresh();
        await h.click('abLegacyImport');
        const source = sources.descriptor('explicit-list');
        assert.deepEqual([source.packetMinItems, source.packetMaxItems], [2, 3]);
        assert.deepEqual(h.enqueued.map(row => row.works.map(item => item.id)), [['101', '102', '103'], ['104', '105']]);
        assert.deepEqual(h.store.items, []);
    });
}

test('长引用链的共享分支只展开一次，解析不占用递归栈', async t => {
    const schedules = require('./schedule-sources-test-support');
    const $defs = {list0: listLimits};
    for (let i = 1; i <= 10000; i++) {
        const ref = {$ref: '#/$defs/list' + (i - 1)};
        $defs['list' + i] = {allOf: [ref, ref]};
    }
    const schema = {$defs, properties: {works: {$ref: '#/$defs/list10000'}},
        'x-packet-items': {array: '/works', workType: 'work-a', id: '/id'}};
    const descriptor = schedules.source({frontend: null, inputSchemaJson: JSON.stringify(schema)});
    const sources = schedules.harness([schedules.manifest(1, [descriptor])], new Map());
    t.after(() => sources.dispose());
    await sources.refresh(false);
    const source = sources.descriptor(descriptor.sourceType);
    assert.deepEqual([source.packetMinItems, source.packetMaxItems], [2, 3]);
    assert.equal(sources.__test.requestCount, 1);
});

test('清单引用循环、无法解析或匹配模式无效时保留旧记录，不试投整个清单', async t => {
    const schedules = require('./schedule-sources-test-support');
    const items = ['101', '102', '103', '104', '105'].map(id => ({id}));
    for (const fields of [
        {$defs: {a: {$ref: '#/$defs/b'}, b: {allOf: [{$ref: '#/$defs/a'}]}}, properties: {works: {$ref: '#/$defs/a'}}},
        {properties: {works: {$ref: '#/$defs/list%'}}},
        {properties: {works: {$ref: '#missing'}}},
        {properties: {works: {$ref: '#/$defs/missing'}}},
        {$defs: {'list~2': listLimits}, properties: {works: {$ref: '#/$defs/list~2'}}},
        {$defs: {a: {$anchor: 'list'}, b: {$anchor: 'list'}}, properties: {works: {$ref: '#list'}}},
        {properties: {works: {$ref: 'https://fixture.invalid/list'}}},
        {patternProperties: {'[': listLimits}},
        {'x-packet-items': {array: 'works'}},
        {'x-packet-items': {array: '/list~2'}}
    ]) {
        const schema = {type: 'object', 'x-packet-items': {array: '/works', workType: 'work-a', id: '/id'}, ...fields};
        const descriptor = schedules.source({sourceType: 'explicit-list', frontend: null, inputSchemaJson: JSON.stringify(schema)});
        const sources = schedules.harness([schedules.manifest(1, [descriptor])], new Map());
        t.after(() => sources.dispose());
        const h = harness(items);
        h.context.window.PixivBatch.scheduleSources = sources;
        await h.legacy.refresh();
        await h.click('abLegacyImport');
        assert.equal(h.enqueued.length + h.writes().length, 0);
        assert.deepEqual(h.store.items, items);
        assert.ok(h.toasts.some(text => text.includes('legacy.limits-unknown') && text.includes('"count":5')));
        assert.ok(!h.toasts.some(text => text.includes('legacy.size-kept') || text.includes('legacy.imported')));
    }
});

test('无法确定条件清单的限制时跳过该来源，另一来源仍可正常分片', async t => {
    const schedules = require('./schedule-sources-test-support');
    for (const conditional of [
        {if: {required: ['optional']}, then: {properties: {works: listLimits}}, else: {properties: {works: {maxItems: 1}}}},
        {if: {required: ['optional']}, then: {properties: {works: listLimits}}},
        {dependentSchemas: {optional: {properties: {works: listLimits}}}},
        {properties: {works: listLimits}, dependentSchemas: {optional: {properties: {works: {maxItems: 2}}}}},
        {properties: {works: {anyOf: [listLimits, {type: 'array', minItems: 8}]}}},
        {properties: {works: {oneOf: [listLimits, {type: 'array', maxItems: 1}]}}}
    ]) {
        const schema = {type: 'object', 'x-packet-items': {array: '/works', workType: 'work-a', id: '/id'}};
        const sources = schedules.harness([schedules.manifest(1, [conditional, {properties: {works: listLimits}}]
            .map((fields, index) => schedules.source({sourceType: index ? 'other' : 'illust', publicationId: 11 + index,
                frontend: null, inputSchemaJson: JSON.stringify({...schema, ...fields})})))], new Map());
        t.after(() => sources.dispose());
        const retained = ['101', '102', '103', '104', '105'].map(id => ({id}));
        const h = harness([...retained, {id: '201', kind: 'other'}, {id: '202', kind: 'other'}]);
        const batch = h.context.window.PixivBatch;
        batch.scheduleSources = sources;
        batch.queueTypes.get = kind => ({packetSource: kind});
        await h.legacy.refresh();
        await h.click('abLegacyImport');
        assert.deepEqual(h.enqueued.map(row => row.works.map(work => work.id)), [['201', '202']]);
        assert.deepEqual(h.store.items, retained);
        assert.ok(h.toasts.some(text => text.includes('legacy.limits-unknown')));
    }
});

test('一类作品不足最小件数时只保留该类，其他来源和已完成记录照常处理', async () => {
    const h = harness([{id: '1'}, {id: '2', kind: 'other'}, {id: '3', status: 'completed'}]);
    const batch = h.context.window.PixivBatch;
    batch.queueTypes.get = kind => ({packetSource: kind});
    batch.scheduleSources.descriptor = type => ({activationToken: type, packetMinItems: type === 'other' ? 1 : 2});
    await h.legacy.refresh();
    await h.click('abLegacyImport');
    assert.deepEqual(h.enqueued.map(row => row.works.map(work => work.id)), [['2']]);
    assert.deepEqual(h.store.items, [{id: '1'}]);
    assert.ok(h.toasts.some(text => text.includes('legacy.size-kept')));
});

for (const change of ['none', 'lost', 'absent', 'replaced']) {
    test('未知来源按清单上限分片，丢失响应后仍核对原回执 ' + change, async t => {
        const types = require('./batch-queue-types-fixture');
        const schedules = require('./schedule-sources-test-support');
        const initializer = `(() => ({descriptor: {contractVersion: 2, packetSource: 'source-a',
            packetDefinition: items => ({works: items.map(({id}) => ({id}))})}}))`;
        const {qt} = types.harness([types.manifest(1, [types.typeDescriptor()])], {'/modules/demo.js': {initializer}});
        await qt.bootstrap();
        const schema = {type: 'object', properties: {works: {type: 'array', maxItems: 3}},
            'x-packet-items': {array: '/works', workType: 'work-a', id: '/id'}};
        const descriptor = schedules.source({frontend: null, inputSchemaJson: JSON.stringify(schema)});
        const active = schedules.manifest(1, [descriptor]);
        const replacement = schedules.manifest(2, [{...descriptor, activationToken: 'activation-b', publicationId: 12}]);
        const current = change === 'replaced' || change === 'lost' ? replacement : active;
        const sources = schedules.harness([change === 'absent' ? schedules.manifest(0, []) : active,
            current, current, current, current], new Map());
        const items = ['101', '102', '103', '104'].map(id => ({id, kind: 'demo'}));
        const h = harness([...items, {id: '105', kind: 'demo', status: 'completed'}]);
        const f = fixture();
        t.after(() => { f.api.close(); sources.dispose(); qt.dispose(); });
        Object.assign(f.window.PixivBatch, {queueTypes: qt, scheduleSources: sources});
        Object.assign(h.context.window.PixivBatch, {packets: f.api, queueTypes: qt, scheduleSources: sources});
        const receipts = new Map(), queries = [];
        f.respond(async (req, handle) => {
            const url = new URL(req.url, 'http://localhost');
            if (url.pathname.includes('/queue/receipts/')) {
                const id = url.pathname.split('/').at(-1);
                queries.push(id);
                if (change === 'replaced' && queries.length === 1) await sources.refresh(false);
                return receipts.get(id) || null;
            }
            if (!url.pathname.endsWith('/queue/enqueue')) return handle(req);
            const count = req.payload.definition.works.length;
            if (count > 3) return Response.json({field: '/definition/works', reason: 'maxItems'}, {status: 400});
            const receipt = {packet: header('draft', {state: 'CANDIDATE'}), added: count, itemCount: count};
            receipts.set(url.searchParams.get('submissionId'), receipt);
            if (change === 'lost' && receipts.size === 1) throw new Error('offline');
            return receipt;
        });
        await f.mount();
        await h.legacy.refresh();
        await h.click('abLegacyImport');
        if (change !== 'none') {
            assert.deepEqual(h.store.items.filter(item => !item.status), items);
            if (change !== 'lost') assert.equal(f.writes().length, 0);
            await h.click('abLegacyImport');
            if (change === 'lost') assert.equal(queries[1], queries[0]);
        }
        assert.deepEqual(f.writes().map(req => req.payload.definition.works.map(work => work.id)), [['101', '102', '103'], ['104']]);
        assert.deepEqual(f.writes().map(req => new URL(req.url, 'http://localhost').searchParams.get('expectedItems')), ['3', '1']);
        if (change === 'lost') assert.equal(f.writes()[1].payload.activationToken, 'activation-b');
        assert.equal(receipts.size, 2);
        assert.deepEqual(h.store.items, []);
    });
}

// 用实际队列客户端核对来源声明的作品身份。已有满包时，部分重复的清单还须让新增项达到下限。
for (const [name, order, remaining, lose, minItems = 2, maxItems = 3, existing = [[100, 101, 102]]] of [
    ['首片重复', [101, 102, 103, 104, 105], [], 0],
    ['末片重复', [103, 104, 105, 106, 101, 102], [], 1],
    ['重复项分散', [101, 103, 102, 104, 105], [], 2],
    ['不足一片的重复项随新作品核验', [103, 104, 101, 105, 106], [], 1],
    ['oneOf 满包与不足一片的余项', [101, 102, 103], [103], 0],
    ['oneOf 分片后丢失第二个回执', [101, 103, 102, 104, 105], [], 2],
    ['新增项不足且已有包已满', [101, 102, 103], [103], 0],
    ['先新建再追加', [101, 103, 104, 105], [], 1],
    ...[0, 1, 2].map(loss => ['两个候选包各有一个空位，丢响应位置 ' + loss,
        [101, 102, 106, 103, 104, 107], [], loss, 3, 4, [[100, 101, 102], [103, 104, 105]]]),
    ['均已满', [101, 102, 106, 103, 104, 107], [106, 107], 0, 3, 4, [[100, 101, 102, 103], [104, 105, 108, 109]]],
    ['只有一个空位', [101, 102, 106, 103, 104, 107], [103, 104, 107], 1, 3, 4, [[100, 101, 102], [103, 104, 105, 108]]],
    ['空位分布不同', [101, 102, 103, 111, 106, 107, 112, 113], [], 1, 4, 7,
        [[100, 101, 102, 103, 104, 105], [106, 107, 108, 109, 110]]]
]) {
    test('按去重后的件数规划旧队列，' + name, async t => {
        const schedules = require('./schedule-sources-test-support');
        const limits = {type: 'array', minItems, maxItems};
        const union = name.startsWith('oneOf');
        const schema = {properties: {works: union ? {oneOf: [limits, {type: 'null'}]} : limits},
            'x-packet-items': {array: '/works', workType: 'work-a', id: '/id'}};
        const source = schedules.source({frontend: null, inputSchemaJson: JSON.stringify(schema)});
        const manifest = schedules.manifest(1, [source]);
        const sources = schedules.harness([manifest, manifest], new Map());
        const items = order.map(id => ({id: String(id), kind: 'demo'}));
        const f = fixture(), storage = new Map();
        t.after(() => { f.api.close(); sources.dispose(); });
        f.owners.set('demo', {packetSource: source.sourceType,
            packetDefinition: rows => ({works: rows.map(({id}) => ({id}))})});
        f.window.PixivBatch.scheduleSources = sources;
        const current = new Set(existing.flat().map(String)), receipts = new Map(), added = [], recovered = [];
        const sizes = existing.map(draft => draft.length);
        const rejected = [], queries = [];
        f.respond((req, handle) => {
            const url = new URL(req.url, 'http://localhost');
            if (url.pathname.endsWith('/queue/membership')) {
                assert.equal(url.searchParams.get('forEnqueue'), 'true');
                queries.push(req.payload.keys);
                return {matches: req.payload.keys.filter(key => key.workType === 'work-a' && current.has(key.id))
                    .map(key => ({key, packet: 'existing', candidate: true}))};
            }
            if (url.pathname.includes('/queue/receipts/')) {
                const receipt = receipts.get(url.pathname.split('/').at(-1));
                if (receipt) recovered.push(receipt);
                return receipt || null;
            }
            if (url.pathname.endsWith('/batches') && url.searchParams.get('limit') === '1')
                return {candidates: sizes.map(total => ({sourceType: source.sourceType, total}))};
            if (!url.pathname.endsWith('/queue/enqueue')) return handle(req);
            const id = url.searchParams.get('submissionId');
            const works = req.payload.definition.works.map(work => work.id);
            assert.ok(works.length >= minItems && works.length <= maxItems);
            const fresh = works.filter(work => !current.has(work));
            const target = sizes.findIndex(size => size + fresh.length <= maxItems);
            if (fresh.length && fresh.length < minItems && target < 0) {
                rejected.push(works);
                return Response.json({code: 'INVALID_TOOL_REQUEST', field: '/definition/works', reason: union ? 'oneOf' : 'minItems'}, {status: 400});
            }
            if (target < 0) sizes.push(fresh.length);
            else sizes[target] += fresh.length;
            fresh.forEach(work => current.add(work));
            added.push(...fresh);
            const receipt = {packet: header('p', {state: 'CANDIDATE'}), itemCount: works.length, added: fresh.length};
            receipts.set(id, receipt);
            if (lose && receipts.size === lose) throw new Error('lost reply');
            return receipt;
        });
        await f.mount();
        let data = {items, revision: 1}, removed = 0;
        for (let i = 0; i <= Number(!!lose); i++) {
            const h = harness(data.items);
            h.store.revision = data.revision;
            h.context.window.sessionStorage = {getItem: key => storage.get(key),
                setItem: (key, value) => storage.set(key, value), removeItem: key => storage.delete(key)};
            Object.assign(h.context.window.PixivBatch, {packets: f.api, scheduleSources: sources,
                queueTypes: f.window.PixivBatch.queueTypes});
            await h.legacy.refresh();
            await h.click('abLegacyImport');
            data = h.store;
            removed += h.writes().length;
            if (i === 0 && lose) assert.equal(removed, lose - 1);
            else if (remaining.length) assert.ok(h.toasts.some(text => text.includes('legacy.size-kept')));
        }
        assert.equal(storage.size, 0);
        assert.deepEqual(data.items.map(item => Number(item.id)), remaining);
        assert.deepEqual(added, order.filter(id => !existing.flat().includes(id) && !remaining.includes(id)).map(String));
        assert.equal(recovered.length, lose ? 1 : 0);
        assert.deepEqual(queries[0], items.map(({id}) => ({workType: 'work-a', id})));
        assert.ok(rejected.length <= (remaining.length || maxItems === 7 ? 1 : 0));
        assert.equal(receipts.size, removed);
        for (const req of f.writes().filter(req => req.url.includes('/queue/enqueue'))) {
            const query = new URL(req.url, 'http://localhost').searchParams;
            assert.equal(Number(query.get('expectedItems')), req.payload.definition.works.length);
        }
    });
}

test('分片查重沿用来源声明的数组、作品类型和原始 ID', async t => {
    const schedules = require('./schedule-sources-test-support');
    const f = fixture();
    t.after(() => f.api.close());
    const rows = [{kind: 'demo', id: ' 01 '}, {kind: 'demo', id: '02'}];
    for (const scalar of [false, true]) {
        const schema = {properties: {'a/b': {properties: {'~list': {type: 'array', minItems: 2}}}},
            'x-packet-items': {array: '/a~1b/~0list',
                ...scalar ? {workType: 'fixed', id: ''} : {type: '/a~1b', id: '/id/~0value'}}};
        const source = schedules.source({frontend: null, inputSchemaJson: JSON.stringify(schema)});
        const sources = schedules.harness([schedules.manifest(1, [source])], new Map());
        t.after(() => sources.dispose());
        await sources.refresh(false);
        const descriptor = sources.descriptor(source.sourceType);
        assert.ok(Object.isFrozen(descriptor.packetLayout.array));
        f.owners.set('demo', {packetSource: source.sourceType, packetDefinition: items =>
            ({'a/b': {'~list': items.map(({id}) => scalar ? id : {'a/b': 'typed', id: {'~value': id}})}})});
        assert.deepEqual(Array.from(f.api.packetKeys(rows, descriptor), key => ({...key})),
            rows.map(({id}) => ({workType: scalar ? 'fixed' : 'typed', id})));
    }
});

test('每次只查询 200 个键，多个不同空位各使用一次，缩小分片后不再反复试探', async () => {
    const items = Array.from({length: 1080}, (_, index) => ({id: String(index + 1)}));
    const h = harness(items), batch = h.context.window.PixivBatch;
    const source = {sourceType: 'explicit-list', activationToken: 'active', packetMinItems: 90, packetMaxItems: 102,
        packetLayout: {pointer: '/works'}};
    batch.scheduleSources.descriptor = () => source;
    const rooms = Array.from({length: 12}, (_, i) => 12 - i);
    const queries = [], accepted = [];
    let reads = 0, rejected = 0;
    batch.packets.request = async (path, method, body) => {
        if (path.startsWith('/queue/receipts/')) return null;
        if (path.startsWith('/queue/membership')) {
            queries.push(body.keys.length);
            return {matches: body.keys.filter(key => Number(key.id) <= 1002).map(key => ({key}))};
        }
        reads++;
        return {candidates: rooms.map(free => ({sourceType: source.sourceType, total: 102 - free}))};
    };
    batch.packets.enqueue = async (works, options) => {
        const count = works.filter(row => Number(row.id) > 1002).length;
        const draft = rooms.findIndex(free => free >= count);
        if (draft < 0) {
            rejected++;
            throw batch.packets.responseError(400, {code: 'INVALID_TOOL_REQUEST', field: '/definition/works', reason: 'minItems'});
        }
        rooms[draft] -= count;
        options.onAccepted({id: 'candidate'});
        accepted.push(count);
        return count;
    };
    await h.legacy.refresh();
    await h.click('abLegacyImport');
    assert.deepEqual(queries, [200, 200, 200, 200, 200, 80]);
    assert.equal(reads, 1);
    assert.equal(rejected, 1);
    assert.deepEqual(accepted, [12, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1]);
    assert.equal(h.store.items.length, 0);
});

for (const failure of ['other-field', 'root-error', 'incompatible']) {
    test('候选包无法合入时保留未确认项并限制请求，' + failure, async () => {
        const items = Array.from({length: 76}, (_, i) => ({id: String(i + 1)}));
        const h = harness([...items, {id: '77', kind: 'other'}, {id: '78', status: 'completed'}]);
        const batch = h.context.window.PixivBatch;
        batch.queueTypes.get = kind => ({packetSource: kind});
        batch.scheduleSources.descriptor = type => type === 'other' ? {activationToken: 'active'} :
            {sourceType: type, activationToken: 'active', packetMinItems: 30, packetMaxItems: 60, packetLayout: {pointer: '/works'}};
        let rejected = 0, reads = 0;
        batch.packets.request = async (path, method, body) => {
            if (path.startsWith('/queue/receipts/')) return null;
            if (path.startsWith('/queue/membership'))
                return {matches: body.keys.slice(0, 60).map(key => ({key}))};
            reads++;
            return {candidates: Array.from({length: 30}, (_, i) => ({sourceType: 'illust', total: 30 + i}))};
        };
        const enqueue = batch.packets.enqueue;
        batch.packets.enqueue = async (works, options) => {
            if (works.some(work => Number(work.id) > 60 && work.kind !== 'other')) {
                rejected++;
                if (failure === 'root-error') throw batch.packets.responseError(400, {
                    code: 'INVALID_TOOL_REQUEST', field: '/definition', reason: 'oneOf'});
                throw batch.packets.responseError(400, {code: 'INVALID_TOOL_REQUEST', reason: 'minItems',
                    field: failure === 'other-field' ? '/definition/elsewhere' : '/definition/works'});
            }
            return enqueue(works, options);
        };
        await h.legacy.refresh();
        await h.click('abLegacyImport');
        if (failure !== 'incompatible') {
            assert.equal(rejected, 1);
            assert.equal(reads + h.writes().length, 0);
            assert.match(h.statuses.at(-1).message, failure === 'root-error' ? /definition.*oneOf/ : /elsewhere.*minItems/);
        } else {
            assert.equal(reads, 1);
            assert.equal(rejected, 10);
            assert.deepEqual(h.store.items, items.slice(60));
            assert.ok(h.toasts.some(text => text.includes('legacy.size-kept')));
        }
    });
}

test('恢复时位置只用于定位原回执，指纹、顺序和数量都要匹配', async () => {
    const items = ['101', '102', '103'].map(id => ({id}));
    let saved;
    const prepare = (value, revision = 1) => {
        const h = harness(items);
        h.store.revision = revision;
        h.context.window.sessionStorage = {
            getItem: () => value, setItem: (key, text) => { saved = text; }, removeItem: () => {}
        };
        h.context.window.PixivBatch.scheduleSources.descriptor = () =>
            ({activationToken: 'active', packetMinItems: 2, packetMaxItems: 3});
        return h;
    };
    const first = prepare(null);
    first.context.window.PixivBatch.packets.enqueue = async () => { throw new Error('lost reply'); };
    await first.legacy.refresh();
    await first.click('abLegacyImport');
    assert.match(saved, /^[0-9a-f-]{36},0,1,2$/);
    assert.equal(first.writes().length, 0);
    const id = saved.slice(0, 36);
    for (const [value, revision, receipt] of [
        [saved, 1, {itemCount: 2, added: 1}], [saved, 1, {itemCount: 3, added: 4}],
        [saved, 2], [id + ',0,0,2', 1], [id + ',2,1,0', 1], [id + ',0'.repeat(6000), 1]
    ]) {
        const h = prepare(value, revision), reads = [];
        h.context.window.PixivBatch.packets.request = async path => {
            reads.push(path);
            if (receipt) return {...receipt, packet: {id: 'p'}};
            throw new Error('offline');
        };
        await h.legacy.refresh();
        await h.click('abLegacyImport');
        assert.deepEqual(reads, [receipt ? '/queue/receipts/' + id : '/queue/membership?forEnqueue=true']);
        assert.equal(h.writes().length + h.enqueued.length, 0);
        assert.deepEqual(h.store.items, items);
        if (receipt) assert.match(h.statuses.at(-1).message, /packet\.(legacy-unconfirmed|missing-receipt)/);
    }
});

for (const recovered of [false, true]) {
    test('旧队列只按核验过的清单移除，允许部分或全部去重，补查=' + recovered, async () => {
        const h = harness([{id: '21001'}, {id: '21002'}, {id: '21003'}]);
        const f = fixture();
        h.context.window.PixivBatch.packets = f.api;
        f.owners.set('illust', {packetSource: 'explicit-list', packetDefinition: rows => ({ids: rows.map(row => row.id)})});
        let token = 'expired', refreshes = 0;
        h.context.window.PixivBatch.scheduleSources = f.window.PixivBatch.scheduleSources = {
            descriptor: () => ({activationToken: token, packetItems: false}), refresh: async () => { token = 'fresh'; refreshes++; }
        };
        const packet = header('p', {state: 'CANDIDATE', total: 1, pending: 0});
        let receipt = {packet, added: 1};
        f.respond((req, handle) => {
            const url = new URL(req.url, 'http://localhost');
            if (url.pathname.includes('/queue/receipts/')) return recovered ? receipt : null;
            if (url.pathname.endsWith('/queue/enqueue')) return receipt;
            return handle(req);
        });
        await f.mount();
        await h.legacy.refresh();
        for (const count of [undefined, 0, 2]) {
            receipt.itemCount = count;
            await h.click('abLegacyImport');
            assert.equal(h.store.items.length, 3);
            assert.equal(h.requests.some(req => req.method !== 'GET'), false);
            assert.equal(h.toasts.length, 0);
        }
        receipt = {packet: {...packet, pending: 1}, added: recovered ? 0 : 1, itemCount: 3};
        await h.click('abLegacyImport');
        assert.equal(h.store.items.length, 0);
        if (!recovered) {
            assert.ok(refreshes > 0);
            for (const req of f.writes()) {
                assert.equal(req.payload.activationToken, 'fresh');
                assert.equal(new URL(req.url, 'http://localhost').searchParams.get('expectedItems'), '3');
            }
        } else assert.equal(f.writes().length, 0);
        f.api.close();
    });
}

for (const failure of ['enqueue', 'receipt', 'remove', 'removed']) {
    test('分片迁移中断并重新加载后更改设置，仅提交未接收的作品 ' + failure, async () => {
        const items = Array.from({length: 1001}, (_, i) => ({id: String(i + 1)}));
        const receipts = new Map(), definitions = [];
        let interrupted = false;
        async function open(data, skipHistory) {
            const h = harness(data.items);
            h.store.revision = data.revision;
            const f = fixture();
            f.owners.set('illust', {packetSource: 'explicit-list', packetDefinition: rows => ({ids: rows.map(row => row.id), skipHistory})});
            f.respond((req, handle) => {
                const url = new URL(req.url, 'http://localhost');
                if (url.pathname.includes('/queue/receipts/')) return receipts.get(url.pathname.split('/').at(-1)) || null;
                if (!url.pathname.endsWith('/queue/enqueue')) return handle(req);
                const id = url.searchParams.get('submissionId');
                if (receipts.has(id)) return Response.json({code: 'batch.action-changed'}, {status: 409});
                const definition = req.payload.definition;
                if (!interrupted && definition.ids.length === 1 && failure === 'enqueue') {
                    interrupted = true;
                    return Response.json({error: 'offline'}, {status: 503});
                }
                definitions.push([definition.ids.length, definition.skipHistory]);
                const result = {added: definition.ids.length, itemCount: definition.ids.length, packet: header('p' + definitions.length, {state: 'CANDIDATE'})};
                receipts.set(id, result);
                if (!interrupted && failure === 'receipt') { interrupted = true; throw new Error('offline'); }
                return result;
            });
            await f.mount();
            h.context.window.PixivBatch.packets = f.api;
            const fetch = h.context.fetch;
            h.context.fetch = async (url, options) => {
                if (!interrupted && url.endsWith('/remove') && ['remove', 'removed'].includes(failure)) {
                    interrupted = true;
                    if (failure === 'removed') await fetch(url, options);
                    throw new Error('offline');
                }
                return fetch(url, options);
            };
            await h.legacy.refresh();
            await h.click('abLegacyImport');
            f.api.close();
            return h;
        }
        const first = await open({items, revision: 1}, false);
        assert.equal(interrupted, true);
        assert.equal(first.store.items.length, ['enqueue', 'removed'].includes(failure) ? 1 : 1001);
        const next = await open(first.store, true);
        assert.deepEqual(definitions, [[1000, false], [1, true]]);
        assert.equal(next.store.items.length, 0);
        assert.equal(receipts.size, 2);
    });
}

test('导入时指纹与提示不同或回执不完整时保留旧队列', async () => {
    const h = harness([{id: 'one'}]);
    await h.legacy.refresh();
    h.store.revision++;
    await h.click('abLegacyImport');
    assert.equal(h.statuses.at(-1).message, 'legacy.changed');
    h.context.window.PixivBatch.packets.request = async () => ({added: 1});
    await h.click('abLegacyImport');
    assert.equal(h.statuses.at(-1).message, 'packet.missing-receipt');
    assert.deepEqual(h.enqueued, []);
    assert.deepEqual(h.writes(), []);
});

test('丢弃确认期间发生变更时，409 保留记录并显示旧队列冲突', async () => {
    const h = harness([{id: '1'}]);
    await h.legacy.refresh();
    h.context.abConfirm = async () => { h.store.revision++; return true; };
    await h.click('abLegacyDiscard');
    assert.deepEqual(h.statuses.at(-1), {message: 'legacy.changed', tone: 'error'});
    assert.equal(h.store.items.length, 1);
    assert.equal(h.notice().hidden, false);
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
    assert.equal(h.notice().hasAttribute('aria-busy'), false);
    assert.equal(h.notice().querySelector('#abLegacyDiscard').disabled, false);
});
