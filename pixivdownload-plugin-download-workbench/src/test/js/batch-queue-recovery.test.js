'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const {fixture, header, work, endpoint} = require('./packet-client-fixture');

for (const layout of ['classic','alt']) {
    test(layout+' reopens paused backend packets without replaying browser data or writes',async()=>{
        const f=fixture(layout);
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
    test(layout+' ignores an old work page after selecting another packet with the same raw work id',async()=>{
        const f=fixture(layout);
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
    test(layout+' fails reads visibly and recovers on reconnect without re-enqueueing',async()=>{
        const f=fixture(layout);
        f.queue.packets.push(header('p'));f.queue.items.set('p',[work('1')]);
        await f.mount();
        f.respond(()=>Response.json({message:'offline'},{status:503}));
        f.streams[0].dispatchEvent({type:'reset'});await f.flush();
        assert.equal(f.state.queue[0].rawStatus,'pending');
        assert.equal(f.messages.at(-1).message,'offline');
        f.respond(null);f.queue.items.set('p',[work('1','skipped-filter')]);
        f.streams[0].dispatchEvent({type:'reset'});await f.flush();
        assert.equal(f.state.queue[0].status,'skipped');
        assert.equal(f.writes().length,0);f.api.close();
    });
}
