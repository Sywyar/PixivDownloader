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

test('组内作品行操作发给所属成员包，整组操作走组接口', async () => {
    const f = fixture();
    grouped(f);
    await f.mount();
    const running = f.state.queue.find(row => row.workKey.id === '12');
    assert.equal(await f.api.command('cancel', running), true);
    assert.equal(f.writes().at(-1).url, endpoint + '/a2/items/cancel');
    assert.deepEqual(f.writes().at(-1).payload, {workType: 'illust', id: '12'});
    for (const action of ['pause', 'resume', 'cancel', 'retry']) {
        assert.equal(await f.api.command(action), true);
        assert.deepEqual([f.writes().at(-1).method, f.writes().at(-1).url], ['POST', endpoint + '/groups/a1/' + action]);
    }
    await f.api.command('credentials');
    const bind = f.writes().at(-1);
    assert.deepEqual([bind.method, bind.url, bind.payload, bind.headers['X-Acquisition-Credentials']],
        ['PUT', endpoint + '/groups/a1/credentials', {}, 'library-id']);
    await f.api.command('delete');
    assert.deepEqual([f.writes().at(-1).method, f.writes().at(-1).url], ['DELETE', endpoint + '/groups/a1']);
    // 队列级操作不受所选组影响。
    await f.api.command('queue/pause');
    assert.equal(f.writes().at(-1).url, endpoint + '/queue/pause');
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
