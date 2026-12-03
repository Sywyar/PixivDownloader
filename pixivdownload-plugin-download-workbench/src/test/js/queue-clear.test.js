'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const {fixture, header, work, endpoint} = require('./packet-client-fixture');

for (const accepted of [false, true]) test('reimport removes previous packets only after acceptance: ' + accepted, async () => {
    const f = fixture();
    f.queue.packets.push(header('previous', {state: 'COMPLETED'}));
    f.owners.set('demo', {packetSource: 'demo.ids', packetDefinition: rows => ({ids: rows.map(row => row.id)})});
    await f.mount();
    f.respond((req, read) => req.method === 'POST' && !accepted
        ? Response.json({error: 'source unavailable'}, {status: 409}) : read(req));
    const errors = [];
    assert.equal(await f.api.enqueue([{kind: 'demo', id: '42'}], {
        replace: true, onError: error => errors.push(error.message)
    }), accepted ? 1 : 0);
    assert.deepEqual(f.writes().map(req => [req.method, req.url]), accepted
        ? [['POST', endpoint], ['DELETE', endpoint + '/previous']] : [['POST', endpoint]]);
    assert.deepEqual(errors, accepted ? [] : ['source unavailable']);
    f.api.close();
});

for (const cleared of [false, true]) test('reimport clears only candidates and forwards the new packet receipt: ' + cleared, async () => {
    const f = fixture();
    const packet = header('candidate', {state: 'CANDIDATE'});
    f.queue.packets.push(header('submitted', {state: 'COMPLETED'}));
    f.owners.set('demo', {packetSource: 'demo.ids', packetDefinition: () => ({ids: ['42']})});
    await f.mount();
    f.c.URLSearchParams = URLSearchParams;
    f.c.setDockStatus = (message, tone) => f.messages.push({message, tone});
    f.window.PixivBatch.candidates = {submissionId: () => 'submission', invalidate() {}, close() {}};
    f.respond((req, read) => {
        if (req.url.endsWith('/queue/clear-candidates')) return cleared
            ? {cleared: 1} : Response.json({error: 'clear failed'}, {status: 409});
        if (req.url.includes('/queue/enqueue?')) return {packet, added: 0};
        return read(req);
    });
    const receipts = [], errors = [];
    assert.equal(await f.api.enqueue([{kind: 'demo', id: '42'}], {
        replace: true, onAccepted: receipt => receipts.push(receipt.id), onError: error => errors.push(error.message)
    }), 0);
    assert.deepEqual(f.writes().map(req => [req.method, req.url.split('?')[0]]), cleared
        ? [['POST', endpoint + '/queue/clear-candidates'], ['POST', endpoint + '/queue/enqueue']]
        : [['POST', endpoint + '/queue/clear-candidates']]);
    assert.deepEqual(receipts, cleared ? ['candidate'] : []);
    assert.deepEqual(errors, cleared ? [] : ['clear failed']);
    if (cleared) assert.equal(f.messages.at(-1).message.key, 'candidate.cleared');
    f.api.close();
});

test('cancels active packets and deletes their exact identities after stopping', async () => {
    const f=fixture();
    f.queue.packets.push(header('a',{state:'RUNNING'}),header('b',{state:'COMPLETED'}));
    await f.mount();
    f.respond((req,read) => req.url.endsWith('/a/cancel') ? {state:'CANCELLED'} : read(req));
    assert.equal(await f.api.clear(),true);
    assert.deepEqual(f.writes().map(r=>[r.method,r.url]),[
        ['POST',endpoint+'/a/cancel'],['DELETE',endpoint+'/a'],['DELETE',endpoint+'/b']]);
    assert.ok(f.writes().every(r=>r.credentials==='same-origin'));
    f.api.close();
});
for (const failure of ['network','server']) test('interrupted clear retains work ' + failure, async () => {
    const f=fixture();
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
