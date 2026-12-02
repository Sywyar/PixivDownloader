'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const {fixture, header, work, endpoint} = require('./packet-client-fixture');

for (const layout of ['classic', 'alt']) {
    for (const [auto, paused, expected] of [[false,true,false],[true,false,false],[true,true,true]]) {
        test(layout + ' starts after a successful receipt only when requested ' + auto + '/' + paused, async () => {
            const f = fixture(layout);
            f.queue.paused = paused;
            f.state.settings.autoStartOnEnqueue = auto;
            const owner = {packetSource: 'demo.ids', packetDefinition: rows => ({ids: rows.map(row => row.id)})};
            f.owners.set('demo', owner);
            await f.mount();
            assert.equal(await f.api.enqueue([{kind:'demo',id:'42'}]),1);
            const [create, ...after] = f.writes();
            assert.equal(create.url, endpoint);
            assert.deepEqual(create.payload.definition, {ids:['42']});
            assert.deepEqual(after.map(req => req.url), expected ? [endpoint + '/queue/start'] : []);
            f.api.close();
        });
    }
    test(layout + ' does not start the queue after an empty success response', async () => {
        const f = fixture(layout);
        f.state.settings.autoStartOnEnqueue = true;
        f.owners.set('demo', {packetSource: 'demo.ids', packetDefinition: () => ({ids: ['42']})});
        await f.mount();
        f.respond(() => Response.json({}));
        assert.equal(await f.api.enqueue([{kind: 'demo', id: '42'}]), 0);
        assert.equal(f.writes().length, 1);
        assert.equal(f.messages.at(-1).message, 'packet.missing-receipt');
        f.api.close();
    });
    for (const code of [401,403,409,413,503]) test(layout + ' exposes a rejected receipt ' + code, async () => {
        const f = fixture(layout);
        f.state.settings.autoStartOnEnqueue = true;
        f.owners.set('demo', {packetSource:'demo.ids',packetDefinition: rows => ({ids:rows.map(r=>r.id)})});
        await f.mount();
        f.respond(() => Response.json({error:'Rejected ' + code},{status:code}));
        assert.equal(await f.api.enqueue([{kind:'demo',id:'1'}]),0);
        assert.equal(f.writes().length,1);
        assert.equal(f.messages.at(-1).message,'Rejected ' + code);
        assert.equal(f.state.queue.length,0);
        f.api.close();
    });
}
