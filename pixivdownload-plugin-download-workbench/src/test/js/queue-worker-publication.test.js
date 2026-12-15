'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const {packetPage} = require('./pixiv-packet-fixture');

test('withdraws a mixed selection if its publication changes during source discovery', async t => {
    const f = await packetPage();
    t.after(f.close);
    let token, ready;
    f.batch.scheduleSources = {descriptor: () => token && {activationToken: token, packetItems: true},
        refresh: () => new Promise(resolve => { ready = resolve; })};
    const first = f.batch.queueTypes.get('illust');
    const item = {id: '71', kind: 'illust', pages: [3, 1], status: 'idle'};
    const pending = f.batch.packets.enqueue([item, {id: 'n7', kind: 'novel'}]);
    assert.equal(typeof ready, 'function');
    await f.batch.queueTypes.refresh();
    token = 'replacement'; ready();
    assert.equal(await pending, 0);
    assert.deepEqual(f.writes, []);
    assert.equal(item.status, 'idle');
    assert.throws(() => first.packetDefinition([item]), error => error.code === 'STALE_QUEUE_TYPE');
    assert.ok(f.messages.includes('packet.incompatible'));
});
test('retries a failed submission as a fresh request without marking a preview downloaded', async t => {
    const f = await packetPage();
    t.after(f.close);
    const item = {id: '31', kind: 'illust', source: 'user', username: 'reader'};
    f.respond(() => Response.json({error: 'source publication changed'}, {status: 409}));
    assert.equal(await f.batch.packets.enqueue([item]), 0);
    assert.deepEqual(f.messages, ['source publication changed']);
    assert.deepEqual(f.c.state.queue, []);
    f.respond(() => Response.json({packet: {id: 'new'}, added: 1}));
    assert.equal(await f.batch.packets.enqueue([item]), 1);
    assert.equal(f.writes.length, 2);
    assert.equal(f.writes.every(r => r.url.split('?')[0] === '/api/download/batches/queue/enqueue'), true);
    assert.ok(f.writes.every(r => new URL(r.url, 'http://localhost').searchParams.get('expectedItems') === '1'));
    const submissions = f.writes.map(r => new URL(r.url, 'http://localhost').searchParams.get('submissionId'));
    assert.notEqual(submissions[0], submissions[1]);
    assert.equal(item.status, undefined);
});
