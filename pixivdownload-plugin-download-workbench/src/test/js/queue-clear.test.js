'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const {fixture, header, work, endpoint} = require('./packet-client-fixture');

for (const accepted of [false, true]) test('reimport replaces the observed candidates in one enqueue request: ' + accepted, async () => {
    const f = fixture();
    const packet = header('candidate', {state: 'CANDIDATE'});
    const snapshot = f.queue.candidateSnapshot = 'a'.repeat(64);
    f.queue.packets.push(header('submitted', {state: 'COMPLETED'}));
    f.owners.set('demo', {packetSource: 'demo.ids', packetDefinition: () => ({ids: ['42']})});
    await f.mount();
    f.c.setDockStatus = (message, tone) => f.messages.push({message, tone});
    const confirmed = f.api.candidateSnapshot;
    f.queue.candidateSnapshot = 'b'.repeat(64);
    f.respond((req, read) => {
        if (req.url.includes('/queue/enqueue?')) return accepted ? {packet, added: 0} : Response.json({error: 'changed'}, {status: 409});
        return read(req);
    });
    const receipts = [], errors = [];
    assert.equal(await f.api.enqueue([{kind: 'demo', id: '42'}], {
        replace: true, candidateSnapshot: confirmed, onAccepted: receipt => receipts.push(receipt.id), onError: error => errors.push(error.message)
    }), 0);
    assert.deepEqual(f.writes().map(req => [req.method, req.url.split('?')[0]]), [['POST', endpoint + '/queue/enqueue']]);
    const params = new URL(f.writes()[0].url, 'http://localhost').searchParams;
    assert.equal(params.get('replaceCandidateSnapshot'), snapshot);
    assert.equal(params.get('submissionId'), 'submission-1');
    assert.deepEqual(receipts, accepted ? ['candidate'] : []);
    assert.deepEqual(errors, accepted ? [] : ['changed']);
    f.api.close();
});

test('clearing uses the rendered snapshot even when the view refreshes during confirmation', async () => {
    const f = fixture();
    f.queue.candidateSnapshot = 'a'.repeat(64);
    await f.mount();
    const confirmed = {candidateSnapshot: f.api.candidateSnapshot};
    f.queue.candidateSnapshot = 'b'.repeat(64);
    f.api.regroup();
    await f.flush();
    assert.equal(f.api.candidateSnapshot, f.queue.candidateSnapshot);
    f.respond((req, read) => req.method === 'POST'
        ? Response.json({code: 'batch.action-changed'}, {status: 409}) : read(req));
    assert.equal(await f.api.command('queue/clear-candidates', null, confirmed), false);
    assert.equal(f.writes()[0].url, endpoint + '/queue/clear-candidates?expectedCandidateSnapshot=' + 'a'.repeat(64));
    assert.equal(f.messages.at(-1).message, 'packet.selection-changed');
    assert.equal(await f.api.command('queue/clear-candidates'), false);
    assert.equal(f.writes().length, 1);
    f.api.close();
});

test('one accepted clear stops all waiting packets before polling and deletes only the same scope', async () => {
    const f = fixture();
    f.queue.packets.push(header('a', {state: 'RUNNING'}), header('b', {state: 'QUEUED'}));
    await f.mount();
    const path = endpoint + '/queue/clear-submitted?expectedSubmittedSnapshot=' + f.queue.submittedSnapshot;
    const readStart = f.requests.length;
    f.respond((req, read) => {
        if (req.url === path + '&cancelActive=true') return Response.json({cleared: 0, stopping: ['a']}, {status: 202});
        if (req.url === endpoint + '/a') return {state: 'CANCELLED'};
        if (req.url === path) return {cleared: 2, stopping: []};
        return read(req);
    });
    const pending = f.api.clear();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(f.writes().map(req => req.url), [path + '&cancelActive=true']);
    const timer = [...f.timers.values()].find(t => t.delay === 250);
    assert.ok(timer);
    f.queue.submittedSnapshot = 'f'.repeat(64);
    f.api.regroup();
    await f.flush();
    timer.fn();
    assert.equal(await pending, true);
    assert.deepEqual(f.writes().map(req => [req.method, req.url]), [['POST', path + '&cancelActive=true'], ['POST', path]]);
    assert.equal(f.requests[readStart].method, 'POST');
    assert.ok(f.writes().every(req => req.credentials === 'same-origin'));
    f.api.close();
});

for (const state of ['FAILED', 'QUEUED', 'missing']) test('clear requires a fresh confirmation if a stopping packet is ' + state, async () => {
    const f = fixture();
    f.queue.packets.push(header('a', {state: 'RUNNING'}));
    await f.mount();
    f.respond(req => req.method === 'POST'
        ? Response.json({cleared: 0, stopping: ['a']}, {status: 202})
        : state === 'missing' ? Response.json({code: 'batch.not-found'}, {status: 404}) : {state});
    const pending = f.api.clear();
    await new Promise(resolve => setImmediate(resolve));
    [...f.timers.values()].find(t => t.delay === 250).fn();
    assert.equal(await pending, false);
    assert.equal(f.writes().length, 1);
    assert.equal(f.messages.at(-1).message, 'packet.selection-changed');
    f.api.close();
});

test('the original queue confirmation cannot adopt a later submitted range', async () => {
    const f = fixture();
    f.queue.packets.push(header('a', {state: 'COMPLETED'}));
    await f.mount();
    const original = f.queue.submittedSnapshot;
    f.c.uiConfirmKey = async () => {
        f.queue.packets.push(header('b', {state: 'QUEUED'}));
        f.queue.submittedSnapshot = 'f'.repeat(64);
        f.api.regroup();
        await f.flush();
        return true;
    };
    f.respond((req, read) => req.method === 'POST' ? Response.json({code: 'batch.action-changed'}, {status: 409}) : read(req));
    await f.c.handleClear();
    assert.deepEqual(f.writes().map(r => r.url), [endpoint + '/queue/clear-submitted?expectedSubmittedSnapshot=' + original + '&cancelActive=true']);
    assert.equal(f.messages.at(-1).message, 'packet.selection-changed');
    f.api.close();
});

test('leaving during cancellation prevents the follow-up deletion', async () => {
    const f = fixture();
    f.queue.packets.push(header('a', {state: 'RUNNING'}));
    await f.mount();
    f.respond(() => Response.json({cleared: 0, stopping: ['a']}, {status: 202}));
    const pending = f.api.clear();
    await new Promise(resolve => setImmediate(resolve));
    const timer = [...f.timers.values()].find(t => t.delay === 250);
    f.api.close();
    assert.ok(timer);
    timer.fn();
    assert.equal(await pending, false);
    assert.equal(f.writes().length, 1);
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
