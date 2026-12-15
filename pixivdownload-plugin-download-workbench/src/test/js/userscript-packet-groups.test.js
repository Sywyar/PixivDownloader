'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {packetHarness, batchFiles, packetId, entry} = require('./userscript-packet-fixture');

function pacingControls(r, previous) {
    r.ui.manager = r.manager;
    const elements = r.ui.elements = {startBtn: r.ui.elements.startBtn};
    for (const name of ['interval', 'imageDelay', 'concurrent', 'intervalUnitBtn', 'imageDelayUnitBtn']) {
        const input = elements[name] = r.document.createElement(name.endsWith('Btn') ? 'button' : 'input');
        input.reportValidity = () => (!input.required || input.value !== '') && Number(input.value) >= 0
            && (name !== 'concurrent' || Number.isInteger(Number(input.value)) && Number(input.value) >= 1)
            && (!input.max || Number(input.value) <= Number(input.max));
    }
    r.context.bindPacketPacing(r.ui, 'interval', 'imageDelay', previous);
    return elements;
}

const member = 'bbbbbbbb-2222-4222-8222-000000000002';

// 组号即首个成员包 ID；组内作品带所属成员包，响应附带被引用的成员包视图。
function groupReply(req) {
    const path = new URL(req.url).pathname;
    if (path.endsWith('/batches/groups')) return {body: {rows: [{id: packetId, autoGroup: true, packetCount: 2, name: 'Auto',
        sourceType: 'explicit-list', createdTime: 0, state: 'PAUSED', total: 2, completed: 0, skipped: 0, failed: 0,
        cancelled: 0, paused: 2, active: 0, pending: 0, completedByType: {}, canResume: true, codes: [], packet: null}],
        total: 1, paused: true, settings: {concurrency: 1, intervalMs: 0}}};
    if (path.endsWith('/groups/' + packetId + '/items')) return {body: {offset: 0, total: 2, offPageActiveWork: null,
        items: [{packetId, key: {workType: 'illust', id: '1'}, status: 'paused'},
            {packetId: member, key: {workType: 'illust', id: '2'}, status: 'paused'}],
        packets: [{...entry(), state: 'PAUSED', runIdentity: '11'}, {...entry(member), state: 'PAUSED', runIdentity: '12'}]}};
    return undefined;
}

// 旧版脚本的存储键：User Batch 按画师分键，其余脚本各用一个固定键。
function legacyKey(file) {
    if (file.includes('User Batch')) return 'pixiv_user_77_queue_v1';
    return file.includes('URL Batch') ? 'pixiv_single_import_batch_v1' : 'pixiv_page_batch_v1';
}

for (const file of batchFiles) {
    test(file + ' submits only displayed revisions, refreshes on conflict and starts an empty queue explicitly', async () => {
        let drafts = [packetId, member].map(id => ({...entry(id), state: 'CANDIDATE', candidateRevision: 1, total: 1}));
        let release, pending;
        const r = packetHarness(file, req => {
            const path = new URL(req.url).pathname;
            if (path.endsWith('/batches')) return {body: {packets: [], candidates: drafts, paused: true, total: 0,
                settings: {concurrency: 1, intervalMs: 0}}};
            if (path.endsWith('/items') && pending) {
                pending();
                pending = null;
                return new Promise(resolve => { release = () => resolve({body: {items: [], total: 0}}); });
            }
            if (path.endsWith('/queue/submit')) return {status: 409, body: {code: 'batch.action-changed'}};
        });
        r.mount();
        await r.manager.refresh();
        const start = r.ui.elements.startBtn;
        assert.equal(start.children[0]?.textContent, ' (2)');
        const stamps = drafts.map(({id}) => ({id, revision: 1}));
        drafts[0].candidateRevision++;
        drafts[0].total++;
        const reading = new Promise(resolve => { pending = resolve; });
        const delayed = r.manager.refresh();
        await reading;
        assert.equal(start.children[0].textContent, ' (2)');
        const before = r.requests.length;
        assert.equal(await r.manager.start(), false);
        const writes = () => r.requests.filter(req => req.method === 'POST');
        assert.deepEqual(JSON.parse(writes()[0].data), {candidates: stamps, requireAll: true});
        assert.equal(r.requests[before].method, 'POST');
        assert.equal(r.ui.messages.at(-1).message, 'packet.selection-changed');
        release();
        await delayed;
        assert.equal(start.children[0].textContent, ' (3)');
        stamps[0].revision++;
        drafts = [];
        assert.equal(await r.manager.start(), false);
        assert.deepEqual(JSON.parse(writes()[1].data), {candidates: stamps, requireAll: true});
        assert.equal(r.manager.hasCandidates, false);
        assert.equal(start.children[0].textContent, '');
        assert.equal(await r.manager.start(), true);
        assert.equal(new URL(writes()[2].url).pathname, '/api/download/batches/queue/start');
        r.events.get('pagehide')();
        assert.equal(await r.manager.start(), false);
        assert.equal(writes().length, 3);
    });

    for (const recovered of [false, true]) test(file + ' requires an itemized migration receipt, recovered=' + recovered, async () => {
        const key = legacyKey(file);
        const original = JSON.stringify({queue: ['21001', '21002', '21003'].map(id => ({id, status: 'idle'}))});
        let result = {packet: {...entry(), state: 'CANDIDATE', total: 1, pending: 0}, added: 1};
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (url.pathname.includes('/queue/receipts/')) return recovered ? {body: result} : {status: 204};
            if (url.pathname.endsWith('/queue/enqueue')) return {body: result};
        });
        r.values.set(key, original);
        r.mount();
        await r.manager.refresh();
        for (const count of [undefined, 0, 2]) {
            result.itemCount = count;
            assert.equal(await r.manager.importLegacy(), false);
            assert.equal(r.values.get(key), original);
        }
        result = {packet: {...result.packet, pending: 1}, added: recovered ? 0 : 1, itemCount: 3};
        assert.equal(await r.manager.importLegacy(), true);
        assert.equal(r.values.has(key), false);
        const posts = r.requests.filter(req => req.url.includes('/queue/enqueue'));
        assert.equal(posts.length, recovered ? 0 : 4);
        for (const req of posts) assert.equal(new URL(req.url).searchParams.get('expectedItems'), '3');
        r.events.get('pagehide')({});
    });

    for (const group of [true, false]) test(file + ' rejects a same-size replacement between export pages, group=' + group, async () => {
        let changed = false;
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (!url.searchParams.has('exportOrder')) return group ? groupReply(req) : undefined;
            const offset = Number(url.searchParams.get('offset'));
            const revision = (offset && changed ? 'b' : 'a').repeat(64);
            const items = Array.from({length: offset ? 1 : 200}, (_, i) => ({
                packetId: offset ? member : packetId, status: 'pending',
                key: {workType: 'illust', id: String(offset + i + (offset && changed ? 2 : 1))}
            }));
            return {body: {offset, total: 201, exportInfo: {revision}, items, packets: [entry(), entry(member)]}};
        });
        r.mount();
        await r.manager.refresh();
        assert.equal((await r.manager.exportText(false, false)).count, 201);
        changed = true;
        assert.equal(await r.manager.exportText(false, false), null);
        assert.equal(r.ui.messages.at(-1).message, 'packet.selection-changed');
        r.events.get('pagehide')({});
    });

    test(file + ' rejects invalid export metadata even on an empty page', async () => {
        let page;
        const r = packetHarness(file, req => new URL(req.url).searchParams.has('exportOrder') ? {body: page} : undefined);
        r.mount();
        await r.manager.refresh();
        for (page of [{offset: 0, items: [], total: '0', exportInfo: {revision: 'a'.repeat(64)}},
            {offset: 0, items: [], total: 0, exportInfo: {revision: 1}}]) {
            assert.equal(await r.manager.exportText(false, false), null);
            assert.equal(r.ui.messages.at(-1).message, 'packet.selection-changed');
        }
        r.events.get('pagehide')({});
    });

    test(file + ' preserves safe pacing and capacity diagnostics and rejects incomplete exports', async () => {
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (req.method === 'PUT') return {status: 400, body: {code: 'INVALID_TOOL_REQUEST', field: '/imageDelayMs',
                reason: 'out_of_range', error: 'bad request', credentials: 'private-test-value'}};
            if (url.searchParams.has('exportOrder')) return {body: {offset: Number(url.searchParams.get('offset')), exportInfo: {revision: 'a'.repeat(64)},
                items: [], total: url.searchParams.get('offset') === '0' ? 201 : 202}};
            return groupReply(req);
        });
        r.mount();
        await r.manager.refresh();
        await assert.rejects(r.manager.request(r.context.serverBase, '/api/batch/pacing', 'PUT', {imageDelayMs: 2147483648}), error => {
            assert.equal(error.message, 'packet.invalid-image-delay');
            assert.deepEqual({...error}, {status: 400, code: 'INVALID_TOOL_REQUEST', field: '/imageDelayMs', reason: 'out_of_range'});
            return true;
        });
        const capacity = r.manager.responseError(409, {code: 'batch.capacity-exceeded', capacity: 17, autoReclaim: true});
        assert.deepEqual([capacity.message, capacity.capacity, capacity.autoReclaim], ['packet.capacity-auto', 17, true]);
        const full = r.manager.responseError(409, {code: 'batch.receipt-limit', packetId, receiptLimit: 5000,
            error: 'Submit the candidate first.'});
        assert.deepEqual([full.message, full.packetId, full.receiptLimit], ['Submit the candidate first.', packetId, 5000]);
        const paging = r.manager.responseError(400, {in: 'query', field: 'limit', reason: 'out_of_range', error: 'Invalid limit'});
        assert.deepEqual([paging.in, paging.field, paging.reason, paging.message], ['query', 'limit', 'out_of_range', 'Invalid limit']);
        assert.equal(r.manager.responseError(400, {field: '', reason: 'required'}).field, '');
        assert.equal(await r.manager.exportText(false, true), null);
        assert.equal(r.ui.messages.at(-1).message, 'packet.selection-changed');
        r.events.get('pagehide')({});
    });

    test(file + ' keeps the exact legacy snapshot on edits, failed submission or discard races', async () => {
        const key = legacyKey(file);
        const snapshot = (...ids) => JSON.stringify({queue: ids.map(id => ({id, status: 'idle'}))});
        const attempts = [];
        const r = packetHarness(file, req => {
            if (!req.url.includes('/queue/enqueue')) return;
            attempts.push(JSON.parse(req.data).definition.source.works);
            if (attempts.length === 1) return {status: 503, body: {error: 'failed'}};
            r.values.set(key, snapshot('4', '5'));
        });
        r.values.set(key, snapshot('1'));
        r.mount();
        await r.manager.refresh();
        assert.ok(r.requests.every(req => req.method === 'GET'));
        assert.equal(r.values.size, 1);
        for (const changed of [snapshot('1', '2'), snapshot('3', '4')]) {
            r.values.set(key, changed);
            await r.manager.refresh();
            assert.equal(await r.manager.importLegacy(), false);
            assert.equal(r.ui.messages.at(-1).message, 'packet.legacy-changed');
            assert.equal(r.values.get(key), changed);
            assert.equal(attempts.length, 0);
            await r.manager.refresh();
        }
        assert.equal(await r.manager.importLegacy(), false);
        assert.equal(r.values.get(key), snapshot('3', '4'));
        assert.equal(await r.manager.importLegacy(), false);
        assert.equal(r.values.get(key), snapshot('4', '5'));
        assert.equal(r.ui.messages.at(-1).message, 'packet.legacy-changed');
        assert.deepEqual(attempts.map(works => works.map(work => work.id)), [['3', '4'], ['3', '4']]);
        await r.manager.refresh();
        r.context.confirm = () => { r.values.set(key, snapshot('6', '7')); return true; };
        assert.equal(await r.manager.discardLegacy(), false);
        assert.equal(r.values.get(key), snapshot('6', '7'));
        assert.equal(r.ui.messages.at(-1).message, 'packet.legacy-changed');
        r.events.get('pagehide')({});
    });

    test(file + ' keeps duplicate works in different packets separate through refresh, reorder and delete', async () => {
        const writes = [];
        const r = packetHarness(file, req => {
            const reply = groupReply(req);
            if (reply?.body.items) reply.body.items[1].key.id = '1';
            if (req.method !== 'GET') writes.push(new URL(req.url).pathname);
            return reply;
        });
        r.mount();
        await r.manager.refresh();
        const host = r.document.createElement('div');
        const create = row => {
            const node = r.document.createElement('div');
            node.textContent = row.packetId;
            node.replaceWith = next => { node.parentNode.insertBefore(next, node); node.remove(); };
            return node;
        };
        const render = rows => r.context.renderPacketRows(host, rows, create);
        const [a, b] = r.ui.rows;
        for (let i = 0; i < 5; i++) {
            render([a, {...b, title: String(i)}]);
            assert.equal(host.packetList.list.children.length, 2);
        }
        const first = host.packetList.list.children[0];
        render([b, a]);
        assert.equal(host.packetList.list.children[1], first);
        render([b]);
        assert.equal(host.packetList.list.children[0].textContent, member);
        render([]);
        assert.equal(host.packetList.list.children.length, 0);
        assert.equal(await r.manager.removeFromQueue('1'), false);
        assert.equal(await r.manager.removeFromQueue(JSON.stringify([member, 'illust', '1'])), true);
        assert.deepEqual(writes, ['/api/download/batches/' + member + '/items/delete']);
        r.events.get('pagehide')({});
    });

    test(file + ' follows an auto receipt across pages and leader reclamation without appending the member', async () => {
        const draft = {...entry('cccccccc-3333-4333-8333-000000000003'), state: 'CANDIDATE', candidateRevision: 1, total: 1};
        const joined = {...entry(member), autoSubmitted: true, submissionGroup: packetId};
        let single = false, candidate = false;
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (url.pathname.endsWith('/queue/enqueue')) return {body: {packet: candidate ? draft : joined, added: 1}};
            const response = groupReply(req);
            if (!response?.body.rows) return response;
            const rows = Array.from({length: 45}, (_, i) => ({id: 'p' + i, autoGroup: false, packetCount: 1, packet: entry('p' + i)}));
            rows[22] = single ? {id: packetId, autoGroup: true, packetCount: 1, packet: joined} : response.body.rows[0];
            const start = Number(url.searchParams.get('offset'));
            return {body: {...response.body, total: rows.length, candidates: candidate ? [draft] : [],
                rows: rows.slice(start, start + Number(url.searchParams.get('limit')))}};
        });
        r.mount();
        await r.manager.refresh();
        assert.equal(await r.manager.explicit([{kind: 'illust', id: '2'}]), 1);
        const select = r.manager.pageControls.children[1];
        assert.deepEqual([r.manager.packetOffset, select.options.length, select.value], [20, 20, packetId]);
        assert.equal(select.options.some(option => option.value === member), false);
        assert.deepEqual(Array.from(r.ui.rows, row => row.packetId), [packetId, member]);
        assert.equal(r.requests.some(req => req.url.includes('/batches/' + member)), false);
        single = true;
        await r.manager.refresh();
        assert.equal(select.value, member);
        assert.ok(r.requests.at(-1).url.includes('/batches/' + member + '/items'));
        single = false;
        await r.manager.refresh();
        assert.equal(select.value, packetId);
        candidate = true;
        await r.manager.refresh();
        assert.equal(r.manager.packetOffset, 20);
        assert.equal(r.ui.elements.startBtn.children[0].textContent, ' (1)');
        assert.equal(select.options.some(option => option.value === draft.id), false);
        await r.manager.explicit([{kind: 'illust', id: '3'}]);
        assert.deepEqual([r.manager.packetOffset, select.options.length, select.value], [0, 21, draft.id]);
        r.events.get('pagehide')({});
    });

    test(file + ' lists an auto-submitted group as one packet and routes actions to members or the group', async () => {
        const writes = [];
        const r = packetHarness(file, req => {
            if (req.method !== 'GET') writes.push(new URL(req.url).pathname);
            return groupReply(req);
        });
        r.mount();
        await r.manager.refresh();
        assert.deepEqual(Array.from(r.ui.rows, row => [row.id, row.packetId, row.runIdentity, row.removable]),
            [['1', packetId, '11', true], ['2', member, '12', true]]);
        assert.match(r.manager.pageControls.children[1].children[0].textContent, /^Auto · .* · packet\.group-count$/);
        assert.equal(await r.manager.removeFromQueue(JSON.stringify([member, 'illust', '2'])), true);
        assert.ok(writes.includes('/api/download/batches/' + member + '/items/delete'));
        const resume = r.manager.pageControls.children[7];
        assert.equal(resume.hidden, false);
        await resume.onclick();
        assert.ok(writes.includes('/api/download/batches/groups/' + packetId + '/resume'));
        r.events.get('pagehide')({});
    });

    test(file + ' checks the group receipt before starting a paused queue after finalization', async () => {
        let result, reads = 0;
        const writes = [];
        const r = packetHarness(file, req => {
            const reply = groupReply(req);
            if (reply?.body.rows) {
                reads++;
                Object.assign(reply.body.rows[0], {state: 'FAILED', failed: 0, pending: 0, paused: 0,
                    codes: ['schedule.work.finalizer-failed']});
            }
            if (req.method === 'POST') {
                writes.push(new URL(req.url).pathname);
                return {body: result};
            }
            return reply;
        });
        r.mount();
        await r.manager.refresh();
        for (result of [{applied: 0, skipped: 2}, null, {applied: 1, skipped: 1}]) {
            const before = reads;
            await r.manager.pageControls.children[7].onclick();
            assert.deepEqual(writes.splice(0), ['/api/download/batches/groups/' + packetId + '/resume',
                ...(result?.applied ? ['/api/download/batches/queue/start'] : [])]);
            assert.ok(reads > before);
            if (!result?.applied) assert.ok(r.ui.messages.at(-1)?.message);
        }
        r.events.get('pagehide')({});
    });

    test(file + ' resumes eligible group members from the visible button without overriding a queue pause', async () => {
        const writes = [];
        let row;
        const r = packetHarness(file, req => {
            const reply = groupReply(req);
            if (reply?.body.rows) Object.assign(reply.body.rows[0], row);
            if (req.method === 'POST') writes.push(new URL(req.url).pathname);
            return reply;
        });
        r.mount();
        for (row of [
            {state: 'QUEUED', canResume: true, completed: 1, paused: 0, codes: ['fixture.delay']},
            {state: 'QUEUED', canResume: true, paused: 0, codes: ['fixture.delay']},
            {state: 'QUEUED', canResume: true, paused: 0, codes: ['batch.credentials-required', 'fixture.delay']},
            {state: 'QUEUED', canResume: false, paused: 0, codes: []},
            {state: 'SUSPENDED', canResume: false, codes: ['batch.credentials-required']}
        ]) {
            await r.manager.refresh();
            const resume = r.manager.pageControls.children[7];
            assert.equal(resume.hidden, !row.canResume);
            await resume.onclick();
            assert.deepEqual(writes.splice(0), row.canResume ? ['/api/download/batches/groups/' + packetId + '/resume'] : []);
        }
        r.events.get('pagehide')({});
    });

    test(file + ' imports the old GM queue only after the user asks and never auto-starts it', async () => {
        const submitted = [];
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (url.pathname.endsWith('/queue/enqueue')) submitted.push({whenIdle: url.searchParams.get('whenIdle'),
                whileDownloading: url.searchParams.get('whileDownloading'), works: JSON.parse(req.data).definition.source.works});
            return undefined;
        });
        r.values.set('packetStartIdle', true);
        const key = legacyKey(file);
        r.values.set(key, JSON.stringify({queue: [{id: '5', kind: 'illust', status: 'idle'},
            {id: 'n6', kind: 'novel', status: 'failed'}, {id: '7', status: 'completed'}]}));
        r.mount();
        await r.manager.refresh();
        const {legacyImport} = r.manager.legacyControls;
        assert.equal(legacyImport.hidden, false);
        assert.deepEqual(submitted, [], '打开面板不导入');
        assert.equal(await r.manager.importLegacy(), true);
        assert.deepEqual(submitted, [{whenIdle: 'false', whileDownloading: 'false',
            works: [{kind: 'illust', id: '5'}, {kind: 'novel', id: '6'}]}]);
        assert.equal(r.values.has(key), false);
        assert.equal(legacyImport.hidden, true);
        r.events.get('pagehide')({});
    });

    test(file + ' restores zero during writes, recovers lost responses and ignores stale server reads', async () => {
        const sent = Promise.withResolvers(), gate = Promise.withResolvers(), pending = Promise.withResolvers();
        const writes = [];
        let current = 0;
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (url.pathname !== '/api/batch/pacing') return;
            if (req.method === 'GET') return url.port === '8102' ? pending.promise : {body: {imageDelayMs: current}};
            const payload = JSON.parse(req.data);
            writes.push(payload);
            current = payload.imageDelayMs;
            if (current === 1234) { sent.resolve(); return gate.promise; }
            if (current === 500) return Promise.reject(new Error('response lost'));
            return {status: 204};
        });
        r.mount();
        await r.manager.refresh();
        await r.manager.imageWrite;
        const first = r.manager.saveImageDelay(1234);
        await sent.promise;
        const restore = r.manager.saveImageDelay(0);
        gate.resolve({status: 204});
        await Promise.all([first, restore]);
        await Promise.all([r.manager.saveImageDelay(500), r.manager.saveImageDelay(0)]);
        assert.deepEqual(writes, [1234, 0, 500, 0].map(imageDelayMs => ({imageDelayMs})));
        r.context.serverBase = 'http://localhost:8102';
        await r.manager.targetChanged();
        const old = r.manager.saveImageDelay(555);
        r.context.serverBase = 'http://localhost:8103';
        current = 333;
        await r.manager.targetChanged();
        pending.resolve({body: {imageDelayMs: 123}});
        await Promise.all([old, r.manager.imageWrite]);
        assert.equal(r.manager.getImageDelayMs(), 333);
        assert.equal(writes.length, 4);
        r.events.get('pagehide')({});
    });

    test(file + ' commits explicit image delay even when a delayed read returns the same value', async () => {
        const gate = Promise.withResolvers(), writes = [];
        const r = packetHarness(file, req => {
            if (!req.url.endsWith('/api/batch/pacing')) return;
            if (req.method === 'GET') return gate.promise;
            writes.push(JSON.parse(req.data));
            return {status: 204};
        });
        r.mount();
        const inputs = pacingControls(r);
        await r.manager.refresh();
        inputs.imageDelay.value = '1500';
        for (const type of ['input', 'change', 'blur']) inputs.imageDelay.dispatchEvent({type});
        gate.resolve({body: {imageDelayMs: 1500}});
        await r.manager.imageWrite;
        inputs.imageDelayUnitBtn.dispatchEvent({type: 'click'});
        await r.manager.imageWrite;
        assert.deepEqual(writes, [{imageDelayMs: 1500}]);
        r.events.get('pagehide')({});
    });

    test(file + ' commits only valid completed edits and reconciles focus, rejection and remount', async () => {
        const gate = Promise.withResolvers();
        const puts = [];
        let settings = {concurrency: 2, intervalMs: 1500};
        const r = packetHarness(file, req => {
            if (req.method === 'PUT') {
                const value = JSON.parse(req.data);
                puts.push(value);
                if (value.imageDelayMs === 1501) return {status: 400, body: {error: 'rejected'}};
                if (req.url.endsWith('/queue/settings')) settings = {...settings, ...value};
                return {status: 204};
            }
            if (req.url.endsWith('/api/batch/pacing')) return gate.promise;
            if (req.url.includes('batches?offset=0&limit=1')) return {body: {settings}};
        });
        r.mount();
        let inputs = pacingControls(r);
        r.document.activeElement = inputs.imageDelay;
        await r.manager.refresh();
        gate.resolve({body: {imageDelayMs: 1500}});
        await r.manager.imageWrite;
        const type = (input, ...values) => {
            r.document.activeElement = input;
            for (const value of values) {
                input.value = value;
                input.dispatchEvent({type: 'input'});
            }
        };
        const commit = async input => {
            input.dispatchEvent({type: 'change'});
            await Promise.all([r.manager.pacingWrite, r.manager.imageWrite]);
        };
        const blur = input => { r.document.activeElement = null; input.dispatchEvent({type: 'blur'}); };
        blur(inputs.imageDelay);
        assert.equal(Number(inputs.imageDelay.value), 1500);
        type(inputs.imageDelay, '1501');
        await commit(inputs.imageDelay);
        blur(inputs.imageDelay);
        assert.equal(Number(inputs.imageDelay.value), 1500);
        for (const [name, value] of [['imageDelay', ''], ['concurrent', ''], ['concurrent', '1.2'],
            ['interval', '-1'], ['interval', '3601'], ['concurrent', '17']]) {
            type(inputs[name], value);
            await commit(inputs[name]);
            blur(inputs[name]);
        }
        type(inputs.imageDelay, '', '2', '25', '250', '2500');
        r.manager.applyImageDelay(1500);
        assert.equal(Number(inputs.imageDelay.value), 2500);
        await new Promise(resolve => setImmediate(resolve));
        assert.deepEqual(puts, [{imageDelayMs: 1501}]);
        await commit(inputs.imageDelay);
        blur(inputs.imageDelay);
        inputs.imageDelayUnitBtn.click();
        inputs = pacingControls(r, inputs);
        assert.equal(Number(inputs.imageDelay.value), 2.5);
        type(inputs.imageDelay, '2.35');
        await commit(inputs.imageDelay);
        type(inputs.interval, '', '1', '12');
        r.manager.applySettings(settings);
        assert.equal(Number(inputs.interval.value), 12);
        await commit(inputs.interval);
        type(inputs.concurrent, '', '4');
        await commit(inputs.concurrent);
        type(inputs.imageDelay, '');
        r.events.get('pagehide')({});
        await new Promise(resolve => setImmediate(resolve));
        assert.deepEqual(puts, [{imageDelayMs: 1501}, {imageDelayMs: 2500}, {imageDelayMs: 2350},
            {intervalMs: 12000}, {concurrency: 4}]);
    });

    test(file + ' keeps visible units and values on remount without writing queue settings', async () => {
        const r = packetHarness(file, req => new URL(req.url).pathname === '/api/batch/pacing'
            ? {body: {imageDelayMs: 1250}} : undefined);
        r.mount();
        const controls = previous => pacingControls(r, previous);
        let inputs = controls();
        await r.manager.refresh();
        await r.manager.imageWrite;
        r.values.set('pixiv_single_import_interval_unit', 'ms');
        r.values.set('pixiv_single_import_image_delay_unit', 's');
        r.values.set('interval', 'ms');
        r.values.set('imageDelay', 's');
        inputs = controls(inputs);
        const values = () => [Number(inputs.interval.value), inputs.intervalUnitBtn.textContent,
            Number(inputs.imageDelay.value), inputs.imageDelayUnitBtn.textContent, Number(inputs.concurrent.value)];
        assert.deepEqual(values(), [1.5, 's', 1250, 'ms', 2]);
        assert.equal(r.manager.getIntervalMs(), 1500);
        assert.equal(r.manager.getImageDelayMs(), 1250);
        inputs.intervalUnitBtn.dispatchEvent({type: 'click'});
        inputs.imageDelayUnitBtn.dispatchEvent({type: 'click'});
        inputs = controls(inputs);
        assert.deepEqual(values(), [1500, 'ms', 1.25, 's', 2]);
        r.values.set('pixiv_single_import_interval_unit', 's');
        r.values.set('pixiv_single_import_image_delay_unit', 'ms');
        assert.equal(r.manager.getIntervalMs(), 1500);
        assert.equal(r.manager.getImageDelayMs(), 1250);
        assert.equal(r.requests.filter(req => req.method !== 'GET').length, 0);
        r.events.get('pagehide')({});
    });

    test(file + ' directs blocked retries to credential binding and restores retry after refresh', async () => {
        let blocked = true;
        const r = packetHarness(file, req => {
            const result = groupReply(req);
            if (result?.body?.rows) {
                result.body.attention = {failedWorks: blocked ? 0 : 1, retryNeedsCredentials: blocked};
                Object.assign(result.body.rows[0], {codes: ['batch.credentials-required'], needsCredentials: blocked});
            }
            return result;
        });
        r.mount();
        const retry = r.ui.elements.retryBtn = r.document.createElement('button');
        retry.textContent = 'Retry';
        await r.manager.refresh();
        assert.equal(retry.disabled, true);
        assert.equal(retry.textContent, 'packet.retry-credentials');
        assert.equal(r.manager.selectedEntry.code, 'batch.credentials-required');
        blocked = false;
        await r.manager.refresh();
        assert.equal(retry.disabled, false);
        assert.equal(retry.textContent, 'Retry');
        assert.equal(r.manager.selectedEntry.code, null);
        r.events.get('pagehide')({});
    });

    test(file + ' distinguishes rejected, empty and malformed retry receipts', async () => {
        let reply;
        const r = packetHarness(file, req => {
            if (req.url.endsWith('/queue/retry')) {
                assert.equal(req.headers.Prefer, 'return=representation');
                return reply;
            }
        });
        r.mount();
        await r.manager.refresh();
        for (reply of [{body: {applied: 0, skipped: 2}}, {status: 204}, {text: '{'}, {body: {applied: 1, skipped: -1}}]) {
            const reads = r.requests.length;
            assert.equal(await r.manager.retry(), false);
            assert.equal(r.ui.messages.at(-1).message, reply.body?.applied === 0 ? 'packet.none-applied' : 'packet.action-unconfirmed');
            assert.ok(r.requests.slice(reads).some(req => req.url.includes('/batches/groups?')));
        }
        reply = {body: {applied: 1, skipped: 1}};
        assert.equal(await r.manager.retry(), true);
        assert.ok(r.requests.every(req => !req.url.endsWith('/queue/start')));
        r.events.get('pagehide')({});
    });

    test(file + ' preserves both edits across a stale poll, delayed writes and a rejected first change', async () => {
        for (const mode of ['interval', 'concurrent', 'rejected', 'lost']) {
            const poll = Promise.withResolvers(), sent = Promise.withResolvers(), gate = Promise.withResolvers();
            let delayed = false;
            const writes = [];
            let settings = {concurrency: 2, intervalMs: 1500};
            const r = packetHarness(file, req => {
                const path = new URL(req.url).pathname;
                if (path.endsWith('/batches/groups')) {
                    const result = {body: {settings, rows: [], total: 0, paused: true}};
                    if (delayed) { delayed = false; return poll.promise.then(() => result); }
                    return result;
                }
                if (path.endsWith('/batches')) return {body: {settings, packets: []}};
                if (!path.endsWith('/queue/settings')) return;
                const change = JSON.parse(req.data);
                writes.push(change);
                if (writes.length === 1) {
                    sent.resolve();
                    return gate.promise.then(() => {
                        if (mode === 'rejected') return {status: 400, body: {error: 'rejected'}};
                        settings = {...settings, ...change};
                        if (mode === 'lost') throw new Error('response lost');
                        return {status: 204};
                    });
                }
                settings = {...settings, ...change};
                return {status: 204};
            });
            r.mount();
            await r.manager.refresh();
            delayed = true;
            const stale = r.manager.refresh();
            const reverse = mode === 'concurrent';
            const {concurrent, interval} = r.ui.elements;
            const edit = concurrency => {
                if (concurrency) concurrent.value = 7;
                else interval.value = 2;
                return concurrency ? r.manager.savePacing(7) : r.manager.savePacing(undefined, 2000);
            };
            const first = edit(reverse);
            await sent.promise;
            poll.resolve();
            await stale;
            assert.equal(Number(reverse ? concurrent.value : interval.value), reverse ? 7 : 2);
            const second = edit(!reverse);
            gate.resolve();
            await Promise.all([first, second]);
            const intervalMs = mode === 'rejected' ? 1500 : 2000;
            const edits = [{intervalMs: 2000}, {concurrency: 7}];
            assert.deepEqual(writes, reverse ? edits.reverse() : edits, mode);
            assert.deepEqual(settings, {concurrency: 7, intervalMs});
            assert.equal(Number(interval.value), intervalMs / 1000);
            assert.equal(Number(concurrent.value), 7);
            settings = {concurrency: 6, intervalMs: 1234};
            await r.manager.savePacing(8);
            assert.deepEqual(writes.at(-1), {concurrency: 8});
            r.events.get('pagehide')({});
        }
    });

    test(file + ' drops queued settings on target change and never fills in a missing field from a failed read', async () => {
        const sent = Promise.withResolvers(), pending = Promise.withResolvers();
        const writes = [];
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (url.pathname.endsWith('/queue/settings')) {
                writes.push(url.port);
                sent.resolve();
                return pending.promise;
            }
            if (url.pathname.endsWith('/batches') && url.port === '8102') return {status: 503};
            if (url.pathname.endsWith('/batches/groups') && url.port === '8102')
                return {body: {settings: {concurrency: 4, intervalMs: 3500}, rows: [], total: 0, paused: true}};
        });
        r.mount();
        await r.manager.refresh();
        const first = r.manager.savePacing(undefined, 1200);
        await sent.promise;
        const second = r.manager.savePacing(7);
        r.context.serverBase = 'http://localhost:8102';
        await r.manager.targetChanged();
        pending.resolve({status: 204});
        await Promise.all([first, second]);
        await r.manager.savePacing(5);
        assert.deepEqual(writes, ['8101']);
        assert.equal(Number(r.ui.elements.concurrent.value), 4);
        assert.equal(Number(r.ui.elements.interval.value), 3.5);
        assert.equal(r.ui.messages.at(-1).type, 'error');
        r.events.get('pagehide')({});
    });

    test(file + ' reads and writes the queue-wide image delay through the download plugin', async () => {
        const pacingWrites = [], downloads = [];
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (url.pathname === '/api/batch/pacing') {
                if (req.method !== 'PUT') return {body: {imageDelayMs: 1500, pageDelayMs: null}};
                if (r.values.get('reject-pacing')) return {status: 400, body: {error: 'pacing rejected'}};
                pacingWrites.push(JSON.parse(req.data));
                return {status: 204};
            }
            if (url.pathname.endsWith('/queue/enqueue')) downloads.push(JSON.parse(req.data).definition.download);
            return undefined;
        });
        r.mount();
        await r.manager.refresh();
        await r.manager.refresh();
        await new Promise(resolve => setImmediate(resolve));
        assert.equal(r.requests.filter(req => new URL(req.url).pathname === '/api/batch/pacing').length, 1, '同一服务器只读取一次');
        assert.equal(Number(r.ui.elements.imageDelay.value), 1500);
        assert.equal(r.manager.getImageDelayMs(), 1500);
        await r.manager.saveImageDelay(1500);
        assert.deepEqual(pacingWrites, [], '与后端相同时不提交');
        await r.manager.saveImageDelay(2000);
        assert.deepEqual(pacingWrites, [{imageDelayMs: 2000}], '只提交图片间隔，不覆盖翻页间隔');
        r.values.set('reject-pacing', true);
        await r.manager.saveImageDelay(3000);
        assert.equal(r.manager.getImageDelayMs(), 2000, '写入失败后恢复后端的值');
        assert.equal(await r.manager.explicit([{kind: 'illust', id: '5'}]), 1);
        assert.equal(downloads.length, 1);
        assert.equal('imageDelayMs' in downloads[0], false, '图片间隔对整个队列生效，不随包保存');
        assert.equal('verifyAfterUpload' in downloads[0], false, '上传后校验归存储设置');
        r.events.get('pagehide')({});
    });

    test(file + ' keeps the old GM queue when discarding is cancelled', async () => {
        const r = packetHarness(file);
        const key = legacyKey(file);
        r.values.set(key, JSON.stringify({queue: [{id: '5', status: 'idle'}]}));
        r.mount();
        await r.manager.refresh();
        r.context.confirm = () => false;
        assert.equal(await r.manager.discardLegacy(), false);
        assert.equal(r.values.has(key), true);
        r.context.confirm = () => true;
        assert.equal(await r.manager.discardLegacy(), true);
        assert.equal(r.values.has(key), false);
        assert.equal(r.manager.legacyControls.legacyImport.hidden, true);
        r.events.get('pagehide')({});
    });
}

test('User Batch checks all artist snapshots before deleting the first key', async () => {
    const first = 'pixiv_user_11_queue_v1', second = 'pixiv_user_22_queue_v1';
    const r = packetHarness(batchFiles[1], req => {
        if (req.url.includes('/queue/enqueue')) r.values.set(second, '{"queue":[{"id":"3"}]}');
    });
    r.values.set(first, '{"queue":[{"id":"1"}]}');
    r.values.set(second, '{"queue":[{"id":"2"}]}');
    r.mount();
    await r.manager.refresh();
    assert.equal(await r.manager.importLegacy(), false);
    assert.equal(r.values.get(first), '{"queue":[{"id":"1"}]}');
    assert.equal(r.values.get(second), '{"queue":[{"id":"3"}]}');
    assert.equal(r.ui.messages.at(-1).message, 'packet.legacy-changed');
    r.events.get('pagehide')({});
});

for (const lost of [false, true]) test('User Batch restores accepted chunks after reload and changed settings, lost receipt=' + lost, async () => {
    const key = 'pixiv_user_77_queue_v1';
    const original = JSON.stringify({queue: Array.from({length: 1001}, (_, i) => ({id: String(i + 1)}))});
    const receipts = new Map(), submissions = [];
    let interrupted = false;
    const handler = req => {
        const url = new URL(req.url);
        if (url.pathname.includes('/queue/receipts/')) return receipts.get(url.pathname.split('/').at(-1)) || {status: 204};
        if (!url.pathname.endsWith('/queue/enqueue')) return;
        const id = url.searchParams.get('submissionId');
        if (receipts.has(id)) return {status: 409, body: {code: 'batch.action-changed'}};
        const {source, download} = JSON.parse(req.data).definition;
        if (!interrupted && !lost && source.works.length === 1) {
            interrupted = true;
            return {status: 503, body: {error: 'offline'}};
        }
        submissions.push([source.works.length, download.skipHistory]);
        const receipt = {body: {packet: {...entry(), state: 'CANDIDATE'}, added: source.works.length, itemCount: source.works.length}};
        receipts.set(id, receipt);
        if (!interrupted && lost) { interrupted = true; return Promise.reject(new Error('offline')); }
        return receipt;
    };
    const first = packetHarness(batchFiles[1], handler);
    first.values.set(key, original);
    first.manager.globalSettings.skipHistory = false;
    first.mount();
    await first.manager.refresh();
    assert.equal(await first.manager.importLegacy(), false);
    assert.equal(first.values.get(key), original);
    assert.deepEqual([...first.values.keys()], [key]);
    first.events.get('pagehide')({});
    const second = packetHarness(batchFiles[1], handler);
    second.values.set(key, original);
    second.manager.globalSettings.skipHistory = true;
    second.mount();
    await second.manager.refresh();
    assert.equal(await second.manager.importLegacy(), true);
    assert.deepEqual(submissions, [[1000, false], [1, true]]);
    assert.equal(second.values.size, 0);
    second.events.get('pagehide')({});
});

test('User Batch merges every artist\'s old GM queue into one import from any artist page', async () => {
    const submitted = [];
    const r = packetHarness(batchFiles[1], req => {
        const url = new URL(req.url);
        if (url.pathname.endsWith('/queue/enqueue')) submitted.push({submissionId: url.searchParams.get('submissionId'),
            works: JSON.parse(req.data).definition.source.works});
        return undefined;
    });
    r.manager.userId = '99';
    r.values.set('pixiv_user_12_queue_v1', JSON.stringify({queue: [{id: '5', status: 'idle'}, {id: '6', status: 'completed'}]}));
    r.values.set('pixiv_user_34_queue_v1', JSON.stringify({queue: [{id: 'n7', kind: 'novel', status: 'failed'}]}));
    r.values.set('pixiv_user_56_queue_v1', JSON.stringify({queue: []}));
    r.values.set('pixiv_user_batch_kind', 'novel');
    r.mount();
    await r.manager.refresh();
    const {legacyImport} = r.manager.legacyControls;
    assert.equal(legacyImport.hidden, false, '当前画师没有旧队列时，也提示其他画师的旧队列');
    const legacy = r.manager.legacyQueue();
    assert.deepEqual([Array.from(legacy.keys), legacy.total], [['pixiv_user_12_queue_v1', 'pixiv_user_34_queue_v1'], 3]);
    assert.equal(await r.manager.importLegacy(), true);
    assert.deepEqual(submitted.map(entry => entry.works), [[{kind: 'illust', id: '5'}, {kind: 'novel', id: '7'}]]);
    assert.deepEqual(Array.from(r.values.keys()).filter(key => key.startsWith('pixiv_user_')),
        ['pixiv_user_56_queue_v1', 'pixiv_user_batch_kind'], '只删除已提示的旧队列，空队列和设置保留');
    assert.equal(legacyImport.hidden, true);
    r.events.get('pagehide')({});
});
