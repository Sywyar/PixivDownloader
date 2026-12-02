'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const {fixture, header, work, endpoint} = require('./packet-client-fixture');

for (const layout of ['classic','alt']) {
    test(layout + ' cancels active packets and deletes their exact identities after stopping', async () => {
        const f=fixture(layout);
        f.queue.packets.push(header('a',{state:'RUNNING'}),header('b',{state:'COMPLETED'}));
        await f.mount();
        f.respond((req,read) => req.url.endsWith('/a/cancel') ? {state:'CANCELLED'} : read(req));
        assert.equal(await f.api.clear(),true);
        assert.deepEqual(f.writes().map(r=>[r.method,r.url]),[
            ['POST',endpoint+'/a/cancel'],['DELETE',endpoint+'/a'],['DELETE',endpoint+'/b']]);
        assert.ok(f.writes().every(r=>r.credentials==='same-origin'));
        f.api.close();
    });
    for (const failure of ['network','server']) test(layout + ' interrupted clear retains work ' + failure, async () => {
        const f=fixture(layout);
        f.queue.packets.push(header('a',{state:'RUNNING'}));
        f.queue.items.set('a',[work('9','running')]);
        await f.mount();
        f.respond((req,read)=>{
            if (req.method==='GET') return read(req);
            if (failure==='network') throw Error('offline');
            return Response.json({error:'busy'},{status:409});
        });
        assert.equal(await f.api.clear(),false);
        assert.equal(f.state.queue.length,1);
        assert.deepEqual(f.writes().map(r=>r.method),['POST']);
        assert.equal(f.messages.at(-1).message,failure==='network'?'offline':'busy');
        f.api.close();
    });
}
