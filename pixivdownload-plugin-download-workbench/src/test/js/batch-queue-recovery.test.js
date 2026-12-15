'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const {fixture, header, work, endpoint} = require('./packet-client-fixture');

test('alt'+' reopens paused backend packets without replaying browser data or writes',async()=>{
    const f=fixture();
    f.queue.packets.push(header('p',{state:'SUSPENDED',code:'batch.credentials-required'}));
    f.queue.items.set('p',[work('9','held')]);
    await f.mount();
    assert.equal(f.api.selectedPacket().code,'batch.credentials-required');
    assert.equal(f.state.queue[0].status,'paused');
    const first=f.streams[0];
    f.window.dispatchEvent({type:'pagehide'});
    assert.ok(first.closed);
    assert.equal(f.timers.size,0);
    assert.ok(f.requests.every(r=>r.signal.aborted));
    f.queue.items.set('p',[work('9','failed')]);
    f.window.dispatchEvent({type:'pageshow',persisted:true});
    await f.flush();
    assert.equal(f.streams.length,2);
    assert.equal(f.state.queue[0].status,'failed');
    assert.equal(f.writes().length,0);
    f.api.close();
});
test('alt'+' ignores an old work page after selecting another packet with the same raw work id',async()=>{
    const f=fixture();
    f.queue.packets.push(header('p'),header('q'));
    f.queue.items.set('q',[work('42','downloaded')]);
    await f.mount();
    let release;
    f.respond((req,read)=>req.url.includes('/p/items')?new Promise(resolve=>{release=resolve;}):read(req));
    f.emit('p',work('99').key,'running');
    const pending=f.flush();
    await new Promise(resolve=>setImmediate(resolve));
    f.select('q');await f.flush();
    release({total:1,items:[work('42','failed')]});await pending;
    assert.equal(f.state.queue[0].packetId,'q');
    assert.equal(f.state.queue[0].status,'completed');
    f.api.close();
});
test('alt'+' fails reads visibly and recovers on reconnect without re-enqueueing',async()=>{
    const f=fixture();
    f.queue.packets.push(header('p'));f.queue.items.set('p',[work('1')]);
    await f.mount();
    f.respond(()=>Response.json({message:'offline'},{status:503}));
    f.streams[0].dispatchEvent({type:'reset'});await f.flush();
    assert.equal(f.state.queue[0].rawStatus,'pending');
    assert.equal(f.messages.at(-1).message,'offline');
    f.respond(null);f.queue.items.set('p',[work('1','skipped-filter')]);
    f.streams[0].dispatchEvent({type:'heartbeat'});await f.flush();
    assert.equal(f.state.queue[0].status,'skipped');
    assert.equal(f.writes().length,0);f.api.close();
});

test('未选中的包收到作品更新时刷新包计数，保留当前作品页', async () => {
    const f = fixture();
    f.queue.packets.push(header('a'), header('b', {total: 1}));
    f.queue.items.set('a', [work('17')]);
    let model;
    let completions = 0;
    f.c.notifyFirstDownloadCompleted = () => { completions++; };
    f.api.setView(view => { model = view; });
    await f.mount();
    const reads = f.requests.length;
    f.queue.packets[1].completed = 1;
    f.emit('b', work('99').key, 'downloaded');
    await f.flush();
    assert.equal(model.packets[1].completed, 1);
    assert.equal(completions, 1);
    assert.equal(f.state.queue[0].packetId, 'a');
    assert.equal(f.requests.length - reads, 1);
    f.api.close();
});

test('部分发现的包保留已下载、已暂停和尚未派发的行', async () => {
    const f = fixture();
    f.queue.packets.push(header('p'));
    f.respond((req, read) => req.url.includes('/items?') ? {offset: 0, exportInfo: {revision: 'a'.repeat(64)}, total: 3, items: [work('1', 'downloaded')],
        undiscoveredWorks: [work('2', 'held'), work('3')]} : read(req));
    await f.mount();
    assert.deepEqual(Array.from(f.state.queue, row => [row.id, row.status]), [
        ['2', 'paused'], ['3', 'pending'], ['1', 'completed']]);
    assert.equal(f.state.queue[0].statusMessageKey, 'packet.state.paused');
    assert.deepEqual(Array.from(await f.api.allWorks(), row => row.id), ['1', '2', '3']);
    f.api.close();
});

test('按提交顺序合并已发现和待发现作品，进度只更新原行', async () => {
    const f = fixture();
    const first = work('500', 'running');
    const novel = work('500', 'pending', 'novel');
    const next = work('300', 'pending');
    const last = work('100', 'pending');
    f.queue.packets.push(header('p', {state: 'RUNNING'}));
    const page = {offset: 0, exportInfo: {revision: 'a'.repeat(64)}, total: 4, items: [first, next], undiscoveredWorks: [novel, last],
        workOrder: [first.key, novel.key, next.key, last.key]};
    f.respond((req, read) => req.url.includes('/items?') ? page : read(req));
    await f.mount();
    const order = rows => Array.from(rows, row => row.workKey.workType + ':' + row.workKey.id);
    const expected = ['illust:500', 'novel:500', 'illust:300', 'illust:100'];
    assert.deepEqual(order(f.state.queue), expected);
    f.emit('p', novel.key, 'running');
    f.emit('p', next.key, 'running');
    assert.deepEqual(order(f.state.queue.filter(row => row.status === 'downloading')), expected.slice(0, 3));
    assert.deepEqual(order(await f.api.allWorks()), expected);
    f.api.close();
});

test('运行中的跨页导出和打包各读取完整且唯一的作品集合', async () => {
    const f = fixture();
    f.queue.packets.push(header('p', {state: 'RUNNING'}));
    const complete = Array.from({length: 200}, (_, i) => work(i + 1, 'downloaded'));
    const last = work(201);
    const expected = Array.from({length: 201}, (_, i) => i + 1);
    f.queue.items.set('p', complete);
    let packIds, replaced = false;
    f.respond((req, next) => {
        if (req.url === '/api/archive/pack-artworks') {
            packIds = req.payload.artworkIds;
            return new Response(null, {status: 204});
        }
        const url = new URL(req.url, 'http://localhost');
        if (!url.pathname.endsWith('/items') || url.searchParams.get('limit') !== '200') return next(req);
        const offset = Number(url.searchParams.get('offset'));
        const exportInfo = {revision: (replaced && offset ? 'b' : 'a').repeat(64)};
        if (offset === 0) return {offset, exportInfo, total: 201, items: complete};
        const discovered = {...(replaced ? work(202) : last), status: 'downloaded'};
        const order = url.searchParams.get('exportOrder') === 'true' ? [...complete, discovered] : [discovered, ...complete];
        return {offset, exportInfo, total: 201, items: order.slice(offset)};
    });
    await f.mount();
    const rows = await f.api.allWorks();
    assert.equal(new Set(Array.from(rows, row => row.id)).size, 201);
    assert.deepEqual(Array.from(rows, row => Number(row.id)).sort((a, b) => a - b), expected);
    f.c.PixivArchiveMonitor = class {};
    f.c.setDockStatus = () => {};
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../../main/resources/static/pixiv-batch-alt/alt-engine.js'), 'utf8'), f.c);
    await f.c.triggerAdminPack();
    assert.equal(new Set(packIds).size, 201);
    assert.deepEqual(packIds.sort((a, b) => a - b), expected);
    packIds = null;
    replaced = true;
    f.c.queueItemDisplayTitle = item => item.id;
    f.c.setDockStatus = message => f.messages.push({message});
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../../main/resources/static/pixiv-batch-alt/alt-queue-model.js'), 'utf8'), f.c);
    assert.equal(await f.c.queueExportText(false), null);
    assert.equal(f.messages.at(-1).message, 'packet.selection-changed');
    await f.c.triggerAdminPack();
    assert.equal(packIds, null);
    assert.equal(f.messages.at(-1).message, 'packet.selection-changed');
    f.api.close();
});

test('等待筛选更新成员和页码，重复数值进度只合并刷新包摘要', async () => {
    const f = fixture();
    const packet = header('p', {state: 'RUNNING', pending: 51});
    f.queue.packets.push(packet);
    const items = Array.from({length: 51}, (_, i) => work(i + 1));
    f.queue.items.set('p', items);
    f.respond((req, next) => {
        const url = new URL(req.url, 'http://localhost');
        if (url.searchParams.get('category') !== 'pending') return next(req);
        const offset = Number(url.searchParams.get('offset'));
        const pending = items.filter(row => row.status === 'pending');
        return {items: pending.slice(offset, offset + 50), total: pending.length,
            offPageActiveWork: items.at(-1).status === 'running' ? items.at(-1) : null};
    });
    let model;
    f.api.setView(view => { model = view; });
    f.api.setOrderHold(() => true);
    await f.mount();
    f.api.filter('pending');
    await f.flush();
    f.api.page('item', 1);
    await f.flush();
    assert.equal(model.itemPage.offset, 50);
    assert.equal(f.state.queue[0].id, '51');

    items.at(-1).status = 'running';
    packet.pending = 50;
    f.emit('p', items.at(-1).key, 'running');
    await f.flush();
    assert.equal(model.itemPage.offset, 0);
    assert.equal(model.itemPage.total, 50);
    assert.equal(f.state.queue.length, 50);
    assert.ok(f.state.queue.every(row => row.status === 'pending'));

    items.forEach(row => { row.status = 'running'; });
    packet.pending = 0;
    f.emit('p', null, 'changed');
    await f.flush();
    assert.equal(model.itemPage.total, 0);
    assert.equal(f.state.queue.length, 0);
    items.at(-1).status = 'pending';
    packet.pending = 1;
    f.emit('p', items.at(-1).key, 'pending');
    await f.flush();
    assert.equal(model.itemPage.total, 1);
    assert.equal(f.state.queue[0].id, '51');

    const before = f.requests.length;
    f.emit('p', items.at(-1).key, 'pending');
    f.emit('p', items.at(-1).key, 'pending');
    await f.flush();
    assert.equal(f.requests.length - before, 1);
    assert.ok(!f.requests.at(-1).url.includes('/items'));
    f.api.close();
});

test('作品操作返回 204 后切换到仍存在的下载包', async () => {
    const f = fixture();
    f.queue.packets.push(header('p'), header('q'));
    f.queue.items.set('p', [work('1')]);
    f.queue.items.set('q', [work('2')]);
    f.respond((req, read) => {
        if (req.method === 'POST' && req.url.endsWith('/p/items/delete')) {
            f.queue.packets.shift();
            f.queue.items.delete('p');
            return new Response(null, {status: 204});
        }
        return read(req);
    });
    await f.mount();
    assert.equal(await f.api.command('delete', f.state.queue[0]), true);
    await f.flush();
    assert.equal(f.api.selectedPacket().id, 'q');
    assert.deepEqual(Array.from(f.state.queue, row => row.id), ['2']);
    f.api.close();
});

test('慢速分页响应不能将已开始或完成的作品闪回旧状态', async () => {
    for (const status of ['running', 'downloaded']) {
        const f = fixture();
        f.queue.packets.push(header('p'));
        f.queue.items.set('p', [work('1'), work('2')]);
        await f.mount();
        const stale = Promise.withResolvers(), fresh = Promise.withResolvers();
        let reads = 0;
        f.respond((req, read) => req.url.includes('/items?') ? (++reads === 1 ? stale : fresh).promise : read(req));
        f.streams[0].dispatchEvent({type: 'reset'});
        const reading = f.flush();
        await new Promise(resolve => setImmediate(resolve));
        f.emit('p', work('1').key, status);
        stale.resolve({total: 2, items: [work('1'), work('2')]});
        await new Promise(resolve => setImmediate(resolve));
        assert.equal(f.state.queue[0].rawStatus, status);
        const sorted = status === 'running' ? [work('1', status), work('2')] : [work('2'), work('1', status)];
        fresh.resolve({total: 2, items: sorted});
        await reading;
        assert.deepEqual(Array.from(f.state.queue, row => row.id), sorted.map(item => item.key.id));
        f.api.close();
    }
});

test('翻页仍显示正在收尾的作品，跨页进度不会挤占列表位置', async () => {
    const f = fixture();
    f.queue.packets.push(header('p', {state: 'PAUSING', active: 1, runIdentity: 'run'}));
    f.owners.set('illust', {scheduledSse: true});
    let front = work('7', 'pausing');
    f.respond((req, read) => req.url.includes('/items?') ? {total: 2, items: [work('8')],
        offPageActiveWork: front} : read(req));
    await f.mount();
    assert.deepEqual(Array.from(f.state.queue, row => row.id), ['8']);
    assert.equal(f.api.offPageCurrent().id, '7');
    const [listener] = f.media.keys();
    listener({scheduleRunIdentity: 'run', workType: 'illust', downloadedCount: 2, totalImages: 3});
    assert.equal(f.api.offPageCurrent().downloadedCount, 2);
    front = null;
    f.emit('p', work('7').key, 'held');
    await f.flush();
    assert.equal(f.api.offPageCurrent(), null);
    assert.equal(f.media.size, 0);
    f.api.close();
});

test('连续翻页取消未返回的旧请求，迟到结果不覆盖当前页', async () => {
    const f = fixture();
    f.queue.packets.push(header('p', {total: 120}));
    f.queue.items.set('p', Array.from({length: 120}, (_, i) => work(i)));
    await f.mount();
    const stale = Promise.withResolvers();
    let pending;
    f.respond((req, read) => {
        if (req.url.includes('/items?offset=50&')) {
            pending = req;
            return stale.promise;
        }
        return read(req);
    });
    f.api.page('item', 1);
    const old = f.flush();
    await new Promise(resolve => setImmediate(resolve));
    f.api.page('item', 1);
    assert.equal(pending.signal.aborted, true);
    await f.flush();
    assert.equal(f.state.queue[0].id, '100');
    stale.resolve({total: 120, items: [work('50')]});
    await old;
    assert.equal(f.state.queue[0].id, '100');
    assert.deepEqual(f.messages, []);
    f.api.close();
});

test('并行作品交接时保留仍在下载的监听并释放旧运行', async () => {
    const f = fixture();
    f.owners.set('illust', {scheduledSse: true});
    const p = header('p', {state: 'RUNNING', runIdentity: 'first'});
    f.queue.packets.push(p);
    f.queue.items.set('p', [work('1', 'running'), work('2', 'running'), work('3')]);
    await f.mount();
    const listener = id => [...f.media].find(([, workId]) => workId === id)?.[0];
    const retained = listener('2');
    assert.ok(retained);
    f.emit('p', work('1').key, 'downloaded');
    f.emit('p', work('3').key, 'running');
    assert.equal(listener('1'), undefined);
    assert.equal(listener('2'), retained);
    assert.ok(listener('3'));
    p.runIdentity = 'second';
    f.queue.items.set('p', [work('2', 'running')]);
    f.streams[0].dispatchEvent({type: 'reset'});
    await f.flush();
    assert.notEqual(listener('2'), retained);
    assert.equal(f.media.size, 1);
    const renders = f.renders.length;
    retained({workType: 'illust', scheduleRunIdentity: 'first', downloadedCount: 9});
    assert.equal(f.renders.length, renders);
    assert.equal(f.state.queue[0].downloadedCount, undefined);
    f.api.close();
    assert.equal(f.media.size, 0);
});

test('相同元数据的进度事件只更新进度，新标题和属性仍交给类型插件', async () => {
    const f = fixture();
    f.owners.set('illust', {scheduledSse: true});
    f.queue.packets.push(header('p', {state: 'RUNNING', runIdentity: 'run'}));
    f.queue.items.set('p', [work('1', 'running')]);
    let projections = 0;
    f.window.PixivBatch.queueTypes.scheduledQueueItem = (kind, item, {previous}) => {
        projections++;
        return {kind, rawTitle: item.title || item.presentation?.title || previous?.rawTitle,
            presentationAttributes: {...previous?.presentationAttributes, ...item.presentationAttributes}};
    };
    await f.mount();
    const [listener] = f.media.keys();
    const emit = patch => listener({scheduleRunIdentity: 'run', workType: 'illust', title: 'Work 1', ...patch});
    const initial = projections;
    emit({downloadedCount: 1});
    assert.equal(projections, initial);
    emit({presentationAttributes: {rating: '2'}});
    emit({presentationAttributes: {rating: '2'}, downloadedCount: 2});
    assert.equal(projections, initial + 1);
    assert.equal(f.state.queue[0].downloadedCount, 2);
    emit({title: 'New title'});
    assert.equal(f.state.queue[0].title, 'New title');
    assert.equal(f.state.queue[0].presentationAttributes.rating, '2');
    f.api.close();
});

test('同包两批作品交接复用一条连接，队列真正空闲后关闭', async () => {
    const f = fixture();
    f.owners.set('illust', {scheduledSse: true});
    Object.assign(f.state, {sseRefs: {}, sseListeners: {}});
    let opened = 0, closed = 0;
    f.c.ensureSharedSSE = () => { if (!f.state.sharedSse) f.state.sharedSse = ++opened; };
    f.c.closeAllSSE = () => { closed++; f.state.sharedSse = null; };
    f.c.addSSEListener = (id, fn) => { f.state.sseListeners[id] = [fn]; };
    f.c.removeSSEListener = id => { delete f.state.sseListeners[id]; };
    const p = header('p', {state: 'RUNNING', pending: 1});
    f.queue.packets.push(p);
    const items = [work('1', 'running'), work('2')];
    f.queue.items.set('p', items);
    await f.mount();
    items[0].status = 'downloaded';
    f.emit('p', items[0].key, items[0].status);
    assert.deepEqual(Object.keys(f.state.sseListeners), []);
    items[1].status = 'running';
    f.emit('p', items[1].key, items[1].status);
    await f.flush();
    assert.equal(opened, 1);
    assert.equal(closed, 0);
    items[1].status = 'downloaded';
    f.emit('p', items[1].key, items[1].status);
    await f.flush();
    assert.equal(closed, 1);
    f.api.close();
});
