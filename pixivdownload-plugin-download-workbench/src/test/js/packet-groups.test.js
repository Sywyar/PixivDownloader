'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {fixture, header, work, endpoint} = require('./packet-client-fixture');

// 自动提交组的组号等于首个成员包的 ID。
function grouped(f) {
    f.queue.packets.push(
        header('a1', {autoGroup: 'a1', state: 'COMPLETED', total: 1, completed: 1, runIdentity: 'R1', run: 1}),
        header('a2', {autoGroup: 'a1', state: 'RUNNING', total: 1, active: 1, runIdentity: 'R2', run: 4}),
        header('b', {total: 2}));
    f.queue.items.set('a1', [work('11', 'downloaded')]);
    f.queue.items.set('a2', [work('12', 'running')]);
    f.queue.items.set('b', [work('21'), work('22')]);
}

test('组内已取消成员的凭据原因只保留在历史记录里', async () => {
    const f = fixture();
    grouped(f);
    Object.assign(f.queue.packets[0], {state: 'CANCELLED', code: 'batch.credentials-required'});
    await f.mount();
    assert.equal(f.api.selectedPacket().code, null);
});

test('合并显示把自动提交组列为一行，汇总成员计数，组内作品按成员包投影', async () => {
    const f = fixture();
    grouped(f);
    const views = [];
    f.api.setView(model => views.push(model));
    await f.mount();
    const model = views.at(-1);
    assert.deepEqual(Array.from(model.packets, packet => [packet.id, !!packet.group, packet.packetCount ?? 1]),
        [['a1', true, 2], ['b', false, 1]]);
    assert.equal(model.selected.id, 'a1');
    assert.equal(model.packetPage.merged, true, '合并显示时列表计数按行');
    assert.deepEqual([model.selected.total, model.selected.completed, model.selected.active, model.selected.state], [2, 1, 1, 'RUNNING']);
    assert.ok(f.requests.some(req => req.url === endpoint + '/groups/a1/items?offset=0&limit=50&finishedLast=true'));
    assert.deepEqual(Array.from(f.state.queue, row => [row.workKey.id, row.packetId, row.selectionId, row.runIdentity]),
        [['11', 'a1', 'a1', 'R1'], ['12', 'a2', 'a1', 'R2']]);
    assert.deepEqual(Array.from(f.state.queue, row => f.api.rowPacket(row)?.id), ['a1', 'a2']);
    assert.ok(f.state.queue.every(row => f.api.belongs(row)));
});

test('默认合并时单独显示候选包，重启后可绑定凭据和逐件移除，切换显示不重复', async () => {
    const f = fixture();
    let view;
    f.api.setView(model => { view = model; });
    f.queue.packets.push(header('draft', {state: 'CANDIDATE', total: 2, code: 'batch.credentials-required', run: 0}));
    f.queue.items.set('draft', [work('11'), work('12')]);
    await f.mount();
    assert.equal(view.packetPage.total, 0);
    assert.equal(view.queue.candidateWorks, 2);
    assert.equal(view.selected.id, 'draft');
    assert.deepEqual(Array.from(f.state.queue, row => row.packetId), ['draft', 'draft']);
    await f.api.command('credentials');
    const bind = f.writes().at(-1);
    assert.deepEqual([bind.method, bind.url, bind.payload, bind.headers['X-Acquisition-Credentials']],
        ['PUT', endpoint + '/draft/credentials', {expectedRun: 0}, 'library-id']);
    await f.api.command('delete', f.state.queue[1]);
    assert.equal(f.writes().at(-1).url, endpoint + '/draft/items/delete');
    assert.equal(f.writes().at(-1).payload.id, '12');
    grouped(f);
    await f.flush();
    assert.deepEqual(Array.from(view.packets, p => p.id), ['draft', 'a1', 'b']);
    assert.equal(view.packetPage.total, 2);
    f.state.settings.mergeAutoPackets = false;
    f.api.regroup();
    await f.flush();
    assert.deepEqual(Array.from(view.packets, p => p.id), ['draft', 'a1', 'a2', 'b']);
    assert.equal(view.packetPage.total, 4);
    assert.equal(view.selected.id, 'draft');
});

test('删除候选包携带确认时的版本，通知未到也能处理版本冲突', async () => {
    const f = fixture();
    f.queue.packets.push(header('draft', {state: 'CANDIDATE', candidateRevision: 1, total: 1}));
    f.respond((req, handle) => req.method === 'DELETE'
        ? Response.json({code: 'batch.action-changed'}, {status: 409}) : handle(req));
    await f.mount();
    const target = f.api.selectedPacket();
    f.queue.packets[0] = {...target, candidateRevision: 2, total: 2};
    assert.equal(await f.api.command('delete', null, target), false);
    assert.equal(f.writes().at(-1).url, endpoint + '/draft?expectedCandidateRevision=1');
    assert.equal(f.messages.at(-1).message, 'packet.selection-changed');
    await f.flush();
    assert.equal(f.api.selectedPacket().candidateRevision, 2);
    assert.equal(f.api.selectedPacket().total, 2);
    f.api.close();
});

for (const merged of [false, true]) test('候选跨页提交只用已展示的版本，冲突后刷新，不提交空选择，合并=' + merged, async () => {
    const f = fixture();
    f.state.settings.mergeAutoPackets = merged;
    f.queue.packets = Array.from({length: 21}, (_, i) =>
        header('c' + i, {state: 'CANDIDATE', candidateRevision: i + 1, total: 1}));
    const stamps = f.queue.packets.map(p => ({id: p.id, revision: p.candidateRevision}));
    await f.mount();
    f.api.page(merged ? 'candidate' : 'packet', 1);
    await f.flush();
    assert.equal(f.api.selectedPacket().id, 'c20');
    f.queue.packets[0].candidateRevision++;
    f.queue.packets[0].total++;
    f.respond((req, handle) => req.url.endsWith('/queue/submit')
        ? Response.json({code: 'batch.action-changed'}, {status: 409}) : handle(req));
    const before = f.requests.length;
    assert.equal(await f.api.command('queue/submit'), false);
    assert.deepEqual(f.writes().at(-1).payload, {candidates: stamps, requireAll: true});
    assert.equal(f.requests[before].method, 'POST');
    assert.equal(f.messages.at(-1).message, 'packet.selection-changed');
    await f.flush();
    f.queue.packets.length = 0;
    stamps[0].revision++;
    assert.equal(await f.api.command('queue/submit'), false);
    assert.deepEqual(f.writes().at(-1).payload, {candidates: stamps, requireAll: true});
    await f.flush();
    assert.equal(await f.api.command('queue/submit'), false);
    assert.equal(f.writes().length, 2);
    assert.equal(await f.api.command('queue/start'), true);
    assert.equal(f.writes().at(-1).url, endpoint + '/queue/start');
    f.api.close();
});

test('候选包与提交组独立翻页，移除末页候选后回到有效页', async () => {
    const f = fixture();
    let view;
    f.api.setView(model => { view = model; });
    for (let i = 0; i < 21; i++)
        f.queue.packets.push(header('c' + i, {state: 'CANDIDATE', total: 2}), header('p' + i));
    await f.mount();
    assert.equal(view.packets.length, 40);
    assert.equal(view.queue.candidateWorks, 42);
    f.api.page('packet', 1);
    await f.flush();
    assert.deepEqual([view.packetPage.offset, view.packetPage.total, view.candidatePage.offset, view.selected.id], [20, 21, 0, 'p20']);
    f.api.page('candidate', 1);
    await f.flush();
    assert.deepEqual(Array.from(view.packets, p => p.id), ['c20', 'p20']);
    assert.equal(view.selected.id, 'c20');
    f.queue.packets.splice(-2, 1);
    f.emit('c20');
    await f.flush();
    assert.deepEqual([view.packetPage.offset, view.candidatePage.offset, view.candidatePage.total], [20, 0, 20]);
    assert.equal(view.selected.id, 'c0');
});

for (const [preceding, drafts, remove] of [[19, 0, false], [20, 0, false], [0, 20, false], [205, 20, true]]) {
    test('切换合并按组号跨页定位首个剩余成员和导出，保留主动翻页 ' + [preceding, drafts, remove], async () => {
        const f = fixture();
        let view;
        f.api.setView(model => { view = model; });
        for (let i = 0; i < drafts; i++) f.queue.packets.push(header('draft' + i, {state: 'CANDIDATE'}));
        for (let i = 0; i < preceding; i++) {
            f.queue.packets.push(header('p' + i));
            f.queue.items.set('p' + i, [work('10' + i)]);
        }
        const members = ['601', '602', ...(remove ? ['603'] : [])];
        for (const id of members) {
            f.queue.packets.push(header(id, {autoGroup: '601', autoSubmitted: true, submissionGroup: '601'}));
            f.queue.items.set(id, [work(id)]);
        }
        const check = async (id, offset, works) => {
            assert.deepEqual([view.selected.id, view.packetPage.offset], [id, offset]);
            assert.deepEqual(Array.from(f.state.queue, row => row.workKey.id), works);
            assert.deepEqual(Array.from(await f.api.allWorks(rows => rows.map(row => row.workKey.id))), works);
        };
        await f.mount();
        const groupedPage = Math.floor(preceding / 20);
        if (groupedPage) {
            f.api.page('packet', groupedPage);
            await f.flush();
        }
        f.select('601');
        await f.flush();
        await check('601', groupedPage * 20, members);
        if (remove) {
            f.queue.packets.splice(preceding + drafts, 1);
            members.shift();
        }
        f.state.settings.mergeAutoPackets = false;
        f.api.regroup();
        await f.flush();
        const page = Math.floor((preceding + drafts) / 20);
        await check(members[0], page * 20, [members[0]]);
        if (page) {
            f.api.page('packet', -1);
            await f.flush();
            assert.equal(view.packetPage.offset, (page - 1) * 20);
            assert.notEqual(view.selected.id, members[0]);
            f.api.page('packet', 1);
            await f.flush();
        }
        if (!view.packets.some(packet => packet.id === members[1])) {
            f.api.page('packet', 1);
            await f.flush();
        }
        f.select(members[1]);
        await f.flush();
        assert.equal(view.selected.id, members[1]);
        f.state.settings.mergeAutoPackets = true;
        f.api.regroup();
        await f.flush();
        await check('601', groupedPage * 20, members);
        f.api.close();
    });
}

test('连续切换后回到逐包视图，保留原页和所选成员', async () => {
    const f = fixture();
    let view;
    f.api.setView(model => { view = model; });
    for (let i = 0; i < 20; i++) f.queue.packets.push(header('p' + i));
    grouped(f);
    f.state.settings.mergeAutoPackets = false;
    await f.mount();
    f.api.page('packet', 1);
    await f.flush();
    f.select('a2');
    await f.flush();
    assert.deepEqual([view.selected.id, view.packetPage.offset], ['a2', 20]);
    f.state.settings.mergeAutoPackets = true;
    f.api.regroup();
    f.state.settings.mergeAutoPackets = false;
    f.api.regroup();
    await f.flush();
    assert.deepEqual([view.selected.id, view.packetPage.offset], ['a2', 20]);
    assert.deepEqual(Array.from(await f.api.allWorks(rows => rows.map(row => row.workKey.id))), ['12']);
    f.api.close();
});

test('逐包列表把已完成的首包排到末页时，仍定位组内首包并导出该包', async () => {
    const f = fixture();
    grouped(f);
    for (let i = 0; i < 20; i++) f.queue.packets.push(header('queued-' + i));
    let view;
    f.api.setView(model => { view = model; });
    f.respond(async (req, handle) => {
        const result = await handle(req);
        const url = new URL(req.url, 'http://localhost');
        if (url.pathname === endpoint && url.searchParams.get('finishedLast') === 'true') {
            const offset = Number(url.searchParams.get('offset')), limit = Number(url.searchParams.get('limit'));
            result.packets = [...f.queue.packets.slice(1), f.queue.packets[0]].slice(offset, offset + limit);
        }
        return result;
    });
    await f.mount();
    assert.equal(view.selected.group, true);
    f.state.settings.mergeAutoPackets = false;
    f.api.regroup();
    await f.flush();
    assert.deepEqual([view.selected.id, view.packetPage.offset], ['a1', 20]);
    assert.deepEqual(Array.from(await f.api.allWorks(rows => rows.map(row => row.workKey.id))), ['11']);
    f.state.settings.mergeAutoPackets = true;
    f.api.regroup();
    await f.flush();
    assert.deepEqual([view.selected.id, view.packetPage.offset], ['a1', 0]);
    assert.deepEqual(Array.from(await f.api.allWorks(rows => rows.map(row => row.workKey.id))), ['11', '12']);
    f.api.close();
});

test('组内作品行操作发给所属成员包，整组操作走组接口', async () => {
    const f = fixture();
    grouped(f);
    await f.mount();
    const running = f.state.queue.find(row => row.workKey.id === '12');
    assert.equal(await f.api.command('cancel', running), true);
    assert.equal(f.writes().at(-1).url, endpoint + '/a2/items/cancel');
    assert.deepEqual(f.writes().at(-1).payload, {workType: 'illust', id: '12'});
    const guard = '?expectedMembers=' + f.api.selectedPacket().memberSnapshot;
    for (const action of ['pause', 'resume', 'cancel', 'retry']) {
        assert.equal(await f.api.command(action), true);
        assert.deepEqual([f.writes().at(-1).method, f.writes().at(-1).url],
            ['POST', endpoint + '/groups/a1/' + action + (action === 'cancel' ? guard : '')]);
    }
    await f.api.command('credentials');
    const bind = f.writes().at(-1);
    assert.deepEqual([bind.method, bind.url, bind.payload, bind.headers['X-Acquisition-Credentials']],
        ['PUT', endpoint + '/groups/a1/credentials', {}, 'library-id']);
    await f.api.command('delete');
    assert.deepEqual([f.writes().at(-1).method, f.writes().at(-1).url], ['DELETE', endpoint + '/groups/a1' + guard]);
    // 队列级操作不受所选组影响。
    await f.api.command('queue/pause');
    assert.equal(f.writes().at(-1).url, endpoint + '/queue/pause');
});

test('同组重复作品独立接收进度、重排和逐件操作，翻页后拒绝旧行', async () => {
    const f = fixture();
    for (const id of ['p1', 'p2', 'p3']) {
        f.queue.packets.push(header(id, {autoGroup: 'p1', state: 'RUNNING', runIdentity: id, total: 1}));
        f.queue.items.set(id, [work(id === 'p2' ? '2' : '1', 'pending')]);
    }
    await f.mount();
    const [first, middle, last] = f.state.queue;
    f.emit('p3', last.workKey, 'running', 'p1');
    await f.flush();
    assert.deepEqual([first.status, last.status], ['pending', 'downloading']);
    assert.equal(await f.window.PixivBatch.queue.removeFromQueue('1'), false);
    assert.equal(await f.window.PixivBatch.queue.requestQueueItemCancel('1'), false);
    assert.equal(f.writes().length, 0);
    f.queue.items.set('p3', [work('1', 'running')]);
    f.queue.packets.reverse();
    f.emit('p1', null, 'RUNNING', 'p1');
    await f.flush();
    assert.ok(f.state.queue[0] === last && f.state.queue[1] === middle && f.state.queue[2] === first);
    for (const [action, row] of [['cancel', last], ['pause', first], ['resolve', last], ['retry', first], ['delete', last]]) {
        assert.equal(await f.api.command(action, row), true);
        const route = action === 'resolve' ? 'resolve' : 'items/' + action;
        assert.equal(f.writes().at(-1).url, endpoint + '/' + row.packetId + '/' + route);
    }
    f.queue.items.set('p2', Array.from({length: 51}, (_, i) => work(i + 2)));
    f.api.page('item', 1);
    await f.flush();
    assert.equal(await f.api.command('delete', last), false);
    assert.equal(f.state.queue.at(-1).packetId, 'p1');
    assert.equal(f.state.queue.at(-1).workKey.id, '1');
});

test('路径确认使用作品所属成员包的 run', async () => {
    const f = fixture();
    grouped(f);
    f.queue.items.set('a2', [work('12', 'paused')]);
    await f.mount();
    const row = f.state.queue.find(item => item.workKey.id === '12');
    assert.equal(await f.api.command('resolve', row), true);
    const resolve = f.writes().at(-1);
    assert.equal(resolve.url, endpoint + '/a2/resolve');
    assert.equal(resolve.payload.expectedRun, 4);
});

test('成员包事件刷新所选组；不在本页的新成员按组号识别', async () => {
    const f = fixture();
    grouped(f);
    await f.mount();
    const reads = () => f.requests.filter(req => req.method === 'GET' && req.url.startsWith(endpoint + '/groups/a1/items')).length;
    const before = reads();
    f.queue.items.set('a2', [work('12', 'downloaded')]);
    f.emit('a2', {workType: 'illust', id: '12'}, 'downloaded');
    await f.flush();
    assert.ok(reads() > before, '成员包作品终态后重新读取组内作品');
    assert.equal(f.state.queue.find(row => row.workKey.id === '12').rawStatus, 'downloaded');
    f.queue.packets.push(header('a3', {autoGroup: 'a1', state: 'QUEUED', total: 1, runIdentity: 'R3'}));
    f.queue.items.set('a3', [work('13')]);
    const added = reads();
    f.emit('a3', {workType: 'illust', id: '13'}, 'pending', 'a1');
    await f.flush();
    assert.ok(reads() > added);
    assert.deepEqual(Array.from(f.state.queue, row => row.packetId), ['a1', 'a2', 'a3']);
    // 其它下载包的事件只刷新列表。
    const listed = reads();
    f.emit('b', {workType: 'illust', id: '21'}, 'running');
    await f.flush();
    assert.equal(reads(), listed);
});

test('组从一个下载包增长为多个时保持所选项，关闭合并显示后回到逐包列表', async () => {
    const f = fixture();
    f.queue.packets.push(header('a1', {autoGroup: 'a1', state: 'RUNNING', total: 1, active: 1}), header('b'));
    f.queue.items.set('a1', [work('11', 'running')]);
    const views = [];
    f.api.setView(model => views.push(model));
    await f.mount();
    assert.equal(views.at(-1).selected.id, 'a1');
    assert.equal(views.at(-1).selected.group, undefined, '只有一个成员时按普通下载包显示');
    assert.ok(f.requests.some(req => req.url === endpoint + '/a1/items?offset=0&limit=50&finishedLast=true'));
    f.queue.packets.splice(1, 0, header('a2', {autoGroup: 'a1', state: 'QUEUED', total: 1}));
    f.queue.items.set('a2', [work('12')]);
    f.emit('a2', null, 'QUEUED', 'a1');
    await f.flush();
    assert.equal(views.at(-1).selected.id, 'a1');
    assert.equal(views.at(-1).selected.group, true);
    assert.equal(views.at(-1).selected.packetCount, 2);
    assert.ok(f.requests.some(req => req.url === endpoint + '/groups/a1/items?offset=0&limit=50&finishedLast=true'),
        '所选行变为组后改读组内作品');
    assert.deepEqual(Array.from(f.state.queue, row => row.packetId), ['a1', 'a2']);

    f.state.settings.mergeAutoPackets = false;
    f.api.regroup();
    await f.flush();
    assert.ok(f.requests.some(req => req.url === endpoint + '?offset=0&limit=20&finishedLast=true'));
    assert.deepEqual(Array.from(views.at(-1).packets, packet => packet.id), ['a1', 'a2', 'b']);
    assert.equal(views.at(-1).selected.id, 'a1', '组号即首个成员包 ID，关闭合并后仍选中该包');
    assert.equal(views.at(-1).selected.group, undefined);
    assert.equal(views.at(-1).packetPage.merged, false);
});

test('首包被移除后用组号追踪选中行，单个成员和重新成组时各自读取详情并限定操作目标', async () => {
    for (const preceding of [0, 20]) {
        const f = fixture();
        let view;
        f.api.setView(model => { view = model; });
        f.queue.packets.push(header('draft', {state: 'CANDIDATE'}), header('other'),
            header('a1', {autoGroup: 'a1'}));
        for (let i = 0; i < preceding; i++) f.queue.packets.push(header('b' + i));
        f.queue.packets.push(header('a2', {autoGroup: 'a1'}));
        f.queue.items.set('a1', [work('11')]);
        f.queue.items.set('a2', [work('12')]);
        await f.mount();
        f.select('a1');
        await f.flush();
        assert.equal(view.selected.group, true);
        f.queue.packets.splice(2, 1);
        f.emit('a1', null, 'deleted', 'a1');
        await f.flush();
        assert.equal(view.selected.id, 'a2');
        assert.equal(view.selected.groupId, 'a1');
        assert.equal(view.packetPage.offset, preceding);
        assert.deepEqual(Array.from(f.state.queue, row => f.api.rowPacket(row)?.id), ['a2']);
        assert.ok(f.requests.some(req => req.url.startsWith(endpoint + '/a2/items?')));
        const single = view.selected;
        f.queue.packets.push(header('a3', {autoGroup: 'a1'}));
        f.queue.items.set('a3', [work('13')]);
        f.emit('a3', null, 'QUEUED', 'a1');
        await f.flush();
        assert.equal(view.selected.id, 'a1');
        assert.equal(view.selected.group, true);
        assert.deepEqual(Array.from(f.state.queue, row => f.api.rowPacket(row)?.id), ['a2', 'a3']);
        await f.api.command('cancel', null, single);
        assert.equal(f.writes().at(-1).url, endpoint + '/a2/cancel');
        await f.api.command('resume');
        assert.equal(f.writes().at(-1).url, endpoint + '/groups/a1/resume');
        await f.api.command('delete', f.state.queue[1]);
        assert.equal(f.writes().at(-1).url, endpoint + '/a3/items/delete');
        f.api.close();
    }
});

test('保留节奏、容量和变更冲突的结构化原因，只展示可操作的本地化信息', async () => {
    const f = fixture();
    f.c.bt = (key, _, args) => args ? key + ' ' + args.count : key;
    await f.mount();
    const invalid = {code: 'INVALID_TOOL_REQUEST', error: 'bad request', field: '/imageDelayMs', reason: 'out_of_range',
        credentials: 'private-test-value'};
    f.respond((req, handle) => req.method === 'PUT' ? Response.json(invalid, {status: 400}) : handle(req));
    await f.api.pacing({imageDelayMs: 2147483648});
    assert.equal(f.messages.at(-1).message, 'packet.invalid-image-delay');
    await assert.rejects(f.api.request('/queue/settings', 'PUT', {}), error => {
        assert.deepEqual({...error}, {status: 400, code: invalid.code, field: invalid.field, reason: invalid.reason});
        return true;
    });
    const hidden = f.api.responseError(400, {...invalid, field: '/private-test-value', reason: 'unknown_field'});
    assert.doesNotMatch(hidden.message + JSON.stringify(hidden), /private-test-value/);
    assert.match(hidden.message, /packet.invalid.unknown_field/);
    const paging = f.api.responseError(400, {...invalid, in: 'query', field: 'limit', error: 'Invalid limit'});
    assert.deepEqual([paging.in, paging.field, paging.reason], ['query', 'limit', 'out_of_range']);
    assert.equal(paging.message, 'Invalid limit · packet.invalid.out_of_range');
    assert.equal(f.api.responseError(400, {field: '', reason: 'required'}).field, '', '空 JSON Pointer 表示整个请求体');
    for (const autoReclaim of [false, true]) {
        const error = f.api.responseError(409, {code: 'batch.capacity-exceeded', error: 'enable reclamation', capacity: 17, autoReclaim});
        assert.equal(error.message, 'packet.capacity-' + (autoReclaim ? 'auto' : 'manual') + ' 17');
        assert.equal(error.capacity, 17);
        assert.equal(error.autoReclaim, autoReclaim);
    }
    assert.equal(f.api.responseError(409, {code: 'batch.action-changed'}).message, 'packet.selection-changed');
    const blocked = {code: 'batch.receipt-limit', packetId: 'f1000000-0000-4000-a000-000000000010',
        receiptLimit: 5000, error: 'Submit the candidate first.'};
    f.owners.set('example', {packetSource: 'example.ids', packetDefinition: () => ({ids: ['101']})});
    f.respond(() => Response.json(blocked, {status: 409}));
    let rejection;
    await f.api.enqueue([{kind: 'example', id: '101'}], {onError: e => { rejection = e; }});
    assert.equal(f.messages.at(-1).message, blocked.error);
    assert.deepEqual([rejection.code, rejection.packetId, rejection.receiptLimit],
        [blocked.code, blocked.packetId, blocked.receiptLimit]);
    f.api.close();
});

test('导出跨越整页隐藏位置，拒绝总数变化或缺少成员的部分结果', async () => {
    const f = fixture();
    grouped(f);
    await f.mount();
    for (const mode of ['valid', 'total', 'owner', 'revision', 'missing', 'offset', 'invalid-total', 'invalid-revision']) {
        const offsets = [];
        f.respond((req, handle) => {
            const url = new URL(req.url, 'http://localhost');
            if (!url.searchParams.has('exportOrder')) return handle(req);
            const offset = Number(url.searchParams.get('offset'));
            offsets.push(offset);
            const exportInfo = {revision: (offset && mode === 'revision' ? 'b' : 'a').repeat(64)};
            if (mode === 'invalid-total') return {offset, exportInfo, items: [], total: '0'};
            if (mode === 'invalid-revision') return {offset, exportInfo: {revision: 1}, items: [], total: 0};
            if (!offset) return {offset, exportInfo, items: [], packets: [], total: 201};
            return {offset: mode === 'offset' ? 199 : offset, exportInfo: mode === 'missing' ? null : exportInfo,
                items: [{...work('12'), packetId: 'a2'}], packets: mode === 'owner' ? [] : [f.queue.packets[1]],
                total: mode === 'total' ? 202 : 201};
        });
        const result = await f.api.allWorks(rows => rows.map(row => row.packetId + '/' + row.workKey.id));
        assert.deepEqual(offsets, mode.startsWith('invalid-') ? [0] : [0, 200]);
        if (mode === 'valid') assert.deepEqual(Array.from(result), ['a2/12']);
        else {
            assert.equal(result, null);
            assert.equal(f.messages.at(-1).message, 'packet.selection-changed');
        }
    }
});

test('在途写后恢复自动和显式零，丢失响应后先回读，保留其它页面改过的字段', async () => {
    const f = fixture();
    await f.mount();
    const sent = Promise.withResolvers(), gate = Promise.withResolvers();
    f.respond(async (req, handle) => {
        if (req.method === 'PUT' && req.payload.pageDelayMs === 1234) {
            sent.resolve();
            await gate.promise;
        }
        const response = await handle(req);
        if (req.method === 'PUT' && req.payload.imageDelayMs === 800) throw new Error('response lost');
        return response;
    });
    const first = f.api.pacing({pageDelayMs: 1234});
    await sent.promise;
    const restore = f.api.pacing({pageDelayMs: null});
    f.queue.pacing.imageDelayMs = 456;
    gate.resolve();
    await Promise.all([first, restore]);
    assert.deepEqual(f.writes().map(req => req.payload), [{pageDelayMs: 1234}, {pageDelayMs: null}]);
    assert.deepEqual(f.queue.pacing, {pageDelayMs: null, imageDelayMs: 456});
    await Promise.all([f.api.pacing({imageDelayMs: 800}), f.api.pacing({imageDelayMs: 0}), f.api.pacing({pageDelayMs: 0})]);
    assert.deepEqual(f.writes().slice(-3).map(req => req.payload), [{imageDelayMs: 800}, {imageDelayMs: 0}, {pageDelayMs: 0}]);
    assert.equal(f.state.settings.pageDelayMs, 0);
    assert.equal(f.state.settings.imageDelay, 0);
    assert.ok(f.messages.some(item => item.message === 'response lost'));
});

test('两个工作台从相同旧值单独修改并发和间隔，任意提交顺序都保留双方的修改', async () => {
    for (const order of [[0, 1], [1, 0]]) {
        const clients = [fixture(), fixture()];
        const saved = {concurrency: 4, intervalMs: 2000};
        const gates = clients.map(() => Promise.withResolvers());
        for (const [i, client] of clients.entries()) {
            client.queue.settings = {...saved};
            await client.mount();
            client.respond(async (req, handle) => {
                if (req.method === 'PUT') {
                    await gates[i].promise;
                    Object.assign(saved, req.payload);
                }
                return handle(req);
            });
        }
        const writes = [clients[0].api.settings(7), clients[1].api.settings(undefined, 700)];
        for (const i of order) {
            gates[i].resolve();
            assert.equal(await writes[i], true);
        }
        assert.deepEqual(saved, {concurrency: 7, intervalMs: 700});
        clients.forEach(f => f.api.close());
    }
});

test('初读迟到或计划编辑期间完成写入时不覆盖草稿和后续输入', async () => {
    const f = fixture();
    const gate = Promise.withResolvers();
    f.respond((req, handle) => req.url === '/api/batch/pacing' && req.method === 'GET' ? gate.promise : handle(req));
    await f.mount();
    const manual = f.state.settings;
    const save = f.api.pacing({imageDelayMs: 321, pageDelayMs: null});
    f.c.scheduleState = {editing: {settings: {imageDelay: 999}, original: {settings: manual}}};
    await f.api.pacing({imageDelayMs: 999});
    gate.resolve({imageDelayMs: 0, pageDelayMs: 555});
    await save;
    assert.deepEqual(f.writes().map(req => req.payload), [{imageDelayMs: 321, pageDelayMs: null}]);
    assert.equal(manual.imageDelay, 321);
    assert.equal(f.c.scheduleState.editing.settings.imageDelay, 999);
    f.c.scheduleState.editing = null;
    const pending = f.api.settings(4, 300);
    await Promise.all([pending, f.api.settings(2, 100)]);
    assert.deepEqual(f.writes().filter(req => req.url.endsWith('/queue/settings')).map(req => req.payload),
        [{concurrency: 4, intervalMs: 300}, {concurrency: 2, intervalMs: 100}], '恢复原并发与作品间隔必须按顺序写入');
});

test('图片间隔和翻页间隔读写下载插件的队列节奏，只提交有变化的字段', async () => {
    const f = fixture();
    f.queue.pacing = {imageDelayMs: 1500, pageDelayMs: null};
    f.state.settings.imageDelayUnit = 's';
    f.queue.packets.push(header('a'));
    await f.mount();
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(f.state.settings.imageDelay, 1.5, '打开页面时按显示单位读入后端的值');
    assert.equal(f.state.settings.pageDelayMs, null);
    await f.api.settings(3, 0);
    assert.deepEqual(f.writes().at(-1).payload, {concurrency: 3, intervalMs: 0}, '队列设置只含并发数和作品间隔');
    const before = f.writes().length;
    await f.api.pacing({imageDelayMs: 1500, pageDelayMs: null});
    assert.equal(f.writes().length, before, '与后端相同时不提交');
    await f.api.pacing({imageDelayMs: 1500, pageDelayMs: 8000});
    const write = f.writes().at(-1);
    assert.deepEqual([write.url, write.method, {...write.payload}], ['/api/batch/pacing', 'PUT', {pageDelayMs: 8000}],
        '只提交变化的字段，不覆盖其它页面改过的另一项');
    assert.equal(f.state.settings.pageDelayMs, 8000);
    await f.api.pacing({pageDelayMs: null});
    assert.deepEqual({...f.writes().at(-1).payload}, {pageDelayMs: null}, 'null 表示恢复按来源自动');
    f.respond((req, handle) => req.method === 'PUT' && req.url === '/api/batch/pacing'
        ? Response.json({error: 'pacing rejected'}, {status: 400}) : handle(req));
    await f.api.pacing({imageDelayMs: 99});
    assert.equal(f.state.settings.imageDelay, 1.5, '写入失败后重新读取后端的值');
    assert.ok(f.messages.some(entry => entry.message === 'pacing rejected'));
});
