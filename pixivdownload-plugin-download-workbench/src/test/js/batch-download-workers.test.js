'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const {fixture, header, work, endpoint} = require('./packet-client-fixture');

for (const layout of ['classic','alt']) {
    for (const statuses of [['downloaded'],['skipped-filter','downloaded'],['failed','pending','running'],[]]) {
        test(layout+' observes '+JSON.stringify(statuses)+' without dispatching browser workers',async()=>{
            const f=fixture(layout);
            f.queue.paused=false;
            f.queue.packets.push(header('p',{state:'RUNNING'}));
            f.queue.items.set('p',statuses.map((s,i)=>work(i,s)));
            await f.mount();
            assert.equal(f.writes().length,0);
            assert.deepEqual(Array.from(f.state.queue,row=>row.rawStatus),statuses);
            f.api.open();
            assert.equal(f.streams.length,1);
            assert.equal(await f.api.command('queue/pause'),true);
            assert.equal(await f.api.command('queue/start'),true);
            assert.deepEqual(f.writes().map(r=>r.url),[endpoint+'/queue/pause',endpoint+'/queue/start']);
            assert.ok(f.requests.every(r=>r.url.startsWith(endpoint)));
            f.api.close();
        });
    }
}
