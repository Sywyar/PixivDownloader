'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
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
    f.respond((req, read) => req.url.includes('/items?') ? {total: 3, items: [work('1', 'downloaded')],
        undiscoveredWorks: [work('2', 'held'), work('3')]} : read(req));
    await f.mount();
    assert.deepEqual(Array.from(f.state.queue, row => [row.id, row.status]), [
        ['2', 'paused'], ['3', 'pending'], ['1', 'completed']]);
    assert.equal(f.state.queue[0].statusMessageKey, 'packet.state.paused');
    assert.deepEqual(Array.from(await f.api.allWorks(), row => row.id), ['1', '2', '3']);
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
