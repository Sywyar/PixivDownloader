'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const {packetPage} = require('./pixiv-packet-fixture');
const pages = ['pixiv-batch.html', 'pixiv-batch-alt.html'];

for (const page of pages) {
    test(page + ' withdraws a mixed selection if its publication changes during source discovery', async t => {
        const f = await packetPage(page);
        t.after(f.close);
        let token, ready;
        f.batch.scheduleSources = {activationToken: () => token, refresh: () => new Promise(resolve => { ready = resolve; })};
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
    test(page + ' retries a failed submission as a fresh request without marking a preview downloaded', async t => {
        const f = await packetPage(page);
        t.after(f.close);
        const item = {id: '31', kind: 'illust', source: 'user', username: 'reader'};
        f.respond(() => Response.json({error: 'source publication changed'}, {status: 409}));
        assert.equal(await f.batch.packets.enqueue([item]), 0);
        assert.deepEqual(f.messages, ['source publication changed']);
        assert.deepEqual(f.c.state.queue, []);
        f.respond(() => Response.json({id: 'new'}));
        assert.equal(await f.batch.packets.enqueue([item]), 1);
        assert.equal(f.writes.length, 2);
        assert.equal(f.writes.every(r => r.url === '/api/download/batches'), true);
        assert.equal(item.status, undefined);
    });
}
