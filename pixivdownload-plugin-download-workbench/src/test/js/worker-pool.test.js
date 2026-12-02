'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const {fixture, header, work, endpoint} = require('./packet-client-fixture');

for (const layout of ['classic','alt']) {
    test(layout+' delegates concurrent packets and pacing to one backend queue',async()=>{
        const f=fixture(layout);
        const owner={packetSource:'demo.ids',packetDefinition:rows=>({ids:rows.map(row=>row.id)})};
        f.owners.set('demo',owner);
        await f.mount();
        const requests=await Promise.all(['1','1','2'].map(id=>f.api.enqueue([{kind:'demo',id}])));
        assert.deepEqual(requests,[1,1,1]);
        assert.deepEqual(f.writes().map(r=>r.payload.definition),[{ids:['1']},{ids:['1']},{ids:['2']}]);
        await f.api.settings(4,320);
        const pacing=f.writes().at(-1);
        assert.equal(pacing.method,'PUT');
        assert.deepEqual(pacing.payload,{concurrency:4,intervalMs:320});
        f.api.close();
    });
    for (const invalid of ['missing','different','asynchronous','array']) {
        test(layout+' rejects an unrepresentable action atomically '+invalid,async()=>{
            const f=fixture(layout);
            const owner={packetSource:'demo.ids',packetDefinition:rows=>({ids:rows.map(r=>r.id)})};
            f.owners.set('one',owner);
            if (invalid==='different') f.owners.set('two',{...owner,packetSource:'other.ids'});
            if (invalid==='asynchronous'||invalid==='array') {
                f.owners.set('two',owner);
                owner.packetDefinition=()=>invalid==='array'?[]:Promise.resolve({ids:['one']});
            }
            await f.mount();
            assert.equal(await f.api.enqueue([{kind:'one',id:'1'},{kind:'two',id:'1'}]),0);
            assert.equal(f.writes().length,0);
            assert.equal(f.messages.at(-1).tone,'error');
            f.api.close();
        });
    }
    test(layout+' refuses a replaced secondary publication after a catalog request',async()=>{
        const f=fixture(layout);
        const factory=()=>({packetSource:'demo.ids',packetDefinition:()=>({ids:['12']})});
        f.owners.set('one',factory()); f.owners.set('two',factory());
        let release, token=null;
        f.window.PixivBatch.scheduleSources={
            activationToken:()=>token,refresh:()=>new Promise(resolve=>{release=resolve;})};
        await f.mount();
        const attempt=f.api.enqueue([{kind:'one',id:'1'},{kind:'two',id:'2'}]);
        f.owners.set('two',factory());
        token='new-source';release();
        assert.equal(await attempt,0);
        assert.equal(f.writes().length,0);
        f.api.close();
    });
}
