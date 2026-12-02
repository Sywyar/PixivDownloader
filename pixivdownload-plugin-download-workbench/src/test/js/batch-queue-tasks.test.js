'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const {fixture, header, work, endpoint} = require('./packet-client-fixture');

for (const layout of ['classic','alt']) {
    for (const action of ['pause','resume','retry','cancel','delete']) test(layout+' binds '+action+' to exact packet and work type',async()=>{
        const f=fixture(layout);
        f.queue.packets.push(header('first'),header('second'));
        f.queue.items.set('first',[work('42','running','novel'),work('42','running','illust')]);
        f.queue.items.set('second',[work('42','pending','novel')]);
        await f.mount();
        const [novel,art]=f.state.queue;
        assert.notEqual(novel.id,art.id);
        assert.equal(await f.api.command(action,novel),true);
        const req=f.writes().at(-1);
        assert.equal(req.url,endpoint+'/first/items/'+action);
        assert.deepEqual(req.payload,{workType:'novel',id:'42'});
        assert.equal(novel.rawStatus,'running');
        f.emit('second',novel.workKey,'failed');
        f.emit('first',art.workKey,'held');
        assert.equal(novel.status,'downloading');
        assert.equal(art.status,'paused');
        f.api.close();
    });
    test(layout+' leaves server outcomes and view intact after conflict; recovery fetches authoritative status',async()=>{
        const f=fixture(layout);
        f.queue.packets.push(header('p'));
        f.queue.items.set('p',[work('9','failed')]);
        await f.mount();
        f.respond((req,read)=>req.method==='POST'?Response.json({error:'batch.action-changed'},{status:409}):read(req));
        assert.equal(await f.api.command('retry',f.state.queue[0]),false);
        assert.equal(f.state.queue[0].status,'failed');
        assert.equal(f.messages.at(-1).message,'batch.action-changed');
        f.queue.items.set('p',[work('9','downloaded')]);
        f.streams[0].dispatchEvent({type:'reset'});
        await f.flush();
        assert.equal(f.state.queue[0].status,'completed');
        assert.equal(f.writes().length,1);
        f.api.close();
    });
    test(layout+' applies path choice to the recorded run and preserves cancellation on navigation',async()=>{
        const f=fixture(layout);
        f.queue.packets.push(header('p',{run:7}));
        f.queue.items.set('p',[work('17','paused')]);
        await f.mount();
        assert.equal(await f.api.command('resolve',f.state.queue[0]),true);
        assert.deepEqual(f.writes()[0].payload,{workId:'17',workType:'illust',expectedRun:7,
            reasonCode:'DOWNLOAD_PATH_ACTION_REQUIRED',userAction:'DEFAULT_NAME',rememberForRun:false});
        let settle;
        f.c.chooseQueuePathAction=()=>new Promise(resolve=>{settle=resolve;});
        const late=f.api.command('resolve',f.state.queue[0]);
        f.api.close();f.api.open();
        settle({value:'CANCEL',remember:true});
        assert.equal(await late,false);
        assert.equal(f.writes().length,1);
        f.api.close();
    });
}
