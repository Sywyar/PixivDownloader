'use strict';

const {test} = require('node:test');
const {packetPage, observe} = require('./pixiv-packet-fixture');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {MiniElement, MiniEventTarget} = require('./workbench-test-dom');
const repo = path.resolve(__dirname, '../../../..');
const staticRoot = path.join(__dirname, '../../main/resources/static');

// 使用真实 Vue 响应式和 renderer，仅用内存节点代替浏览器 DOM。
function node(tag, text = '') { return {tag, text, props: {}, children: [], parent: null}; }
function remove(child) {
    if (child.parent) child.parent.children.splice(child.parent.children.indexOf(child), 1);
    child.parent = null;
}
function all(root, predicate) {
    return (predicate(root) ? [root] : []).concat(root.children.flatMap(child => all(child, predicate)));
}
function byClass(root, cls) { return all(root, n => String(n.props.class || '').split(' ').includes(cls)); }
function textOf(n) { return n.text + n.children.map(textOf).join(''); }
// 作品行固定为两条细轨道（总进度、当前步骤），所有状态都占位。
function tracks(root) { return byClass(root, 'ab-queue-track'); }

async function fixture(size = 300, production = false) {
    const body = node('body');
    const stats = node('div'), list = node('div');
    body.children.push(stats, list);
    body.children.forEach(n => { n.parent = body; });
    const statsClass = 'ab-dock-stats';
    stats.props.class = statsClass;
    list.props.id = 'abQueueList';
    const get = selector => all(body, n => selector[0] === '#'
        ? n.props.id === selector.slice(1) : n.props.class === selector.slice(1))[0] || null;
    body.querySelector = get;
    const raf = [], errors = [], builds = [];
    let clock = 0, language = 'en';
    const metrics = {rowVnodes: 0, detachedElements: 0};
    const state = {queue: Array.from({length:size}, (_,i) => ({id:String(i), kind:'illust', status:i ? 'pending':'downloading', title:'<unsafe '+i+'>', downloadedCount:0, totalImages:100})), stats:{}, isPaused:false};
    const sandbox = {
        state, QUICK_FETCH_MODE: 'quick-fetch', SINGLE_IMPORT_MODE: 'single-import',
        document: Object.assign(new MiniEventTarget(), {body,
            createElement: tag => { metrics.detachedElements++; return new MiniElement(tag); },
            createElementNS: (ns, tag) => { metrics.detachedElements++; return new MiniElement(tag); },
            createTextNode: text => Object.assign(new MiniElement('#text'), {textContent: text}), querySelector:get,
            getElementById:id => id === 'abDockBody' ? body : get('#'+id), contains:n => n === body || !!n.parent}),
        console:{warn:(...args)=>errors.push(args),error:(...args)=>errors.push(args)},
        requestAnimationFrame:cb=>raf.push(cb), setTimeout, clearTimeout, performance:{now:()=>clock},
        bt:(key,fallback)=>language+':'+key, punct:key=>key, abIcon:()=>'<svg></svg>',
        esc:value=>String(value == null ? '' : value).replace(/[&<>"']/g, c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c])),
        formatBytes:value=>String(value), formatDurationMs:value=>String(value),
        queueItemDisplayTitle:q=>{builds.push(q.id);return q.title;}, queueItemCanonicalUrl:q=>'https://example.com/'+q.id,
        queueItemMessage:q=>String(q.downloadedCount), pct:q=>q.downloadedCount,
        progressExtrasModel:()=>[],
        progressSlotsFor:()=>[],
        queueProgressSnapshot:q=>Object.assign({},q),
        currentCardModel:q=>q?{title:q.title,percent:q.downloadedCount,detail:'current:'+q.downloadedCount}:null,
        buildQueueItemHtml:q=>{builds.push(q.id);return '<div>'+q.id+':'+q.downloadedCount+'</div>';},
        computeCurrentCardHtml:items=>items[0] ? 'current:'+items[0].downloadedCount : 'empty',
        formatCurrentCardHtml:q=>q ? q.title : '',
        abToast() {},
        updateStats(){}, renderQueue(){}, renderCurrent(){}, setCurrent(){}
    };
    sandbox.window = sandbox;
    sandbox.PixivBatch = {state:{state}, queueTypes:{canCancel:q=>q.status==='downloading',queueTags:()=>[],
        get:()=>null,dataSourceForType:()=>null}};
    sandbox.PixivBatchAlt = {};
    vm.createContext(sandbox, {codeGeneration:{strings:false,wasm:false}});
    const facadeNames = ['updateStats','renderQueue','renderCurrent','setCurrent'];
    // 生产渲染门面保留给需要验证真实调用链的用例；夹具默认仍以替身隔离其余外部依赖。
    let real = {};
    if (production) {
        vm.runInContext(fs.readFileSync(path.join(staticRoot, 'pixiv-batch', 'queue-display.js'), 'utf8'), sandbox);
        vm.runInContext(fs.readFileSync(path.join(staticRoot,'pixiv-batch','batch-media-progress.js'),'utf8'), sandbox);
        const facades = Object.fromEntries(facadeNames.map(key => [key, sandbox[key]]));
        for (const file of ['alt-core.js','alt-queue-model.js','alt-queue.js']) {
            vm.runInContext(fs.readFileSync(path.join(staticRoot,'pixiv-batch-alt',file),'utf8'), sandbox);
        }
        real = Object.fromEntries(facadeNames.filter(key => sandbox[key] !== facades[key]).map(key => [key, sandbox[key]]));
        Object.assign(sandbox, facades);
        vm.runInContext('pageI18n = {}', sandbox).t =
            (key, fallback, vars) => language + ':' + key + ':' + JSON.stringify(vars || {});
    }
    if (!production) {
    const tagSource = fs.readFileSync(path.resolve(__dirname, '../../main/resources/static/pixiv-batch-alt/alt-queue.js'), 'utf8');
    vm.runInContext(tagSource.slice(tagSource.indexOf('const DOCK_STAT_CARDS = ['), tagSource.indexOf('function statCard(')), sandbox);
    vm.runInContext(tagSource.slice(tagSource.indexOf('function queueItemTags('), tagSource.indexOf('function renderQueueTags(')), sandbox);
    vm.runInContext(tagSource.slice(tagSource.indexOf('function queueRowView('), tagSource.indexOf('function queueRowTrack(')), sandbox);
    }
    assert.throws(()=>vm.runInContext('new Function("return 1")',sandbox), /Code generation/);
    vm.runInContext(fs.readFileSync(path.join(repo,'pixivdownload-app/src/main/resources/static/vendor/vue/vue.global.prod.js'),'utf8'),sandbox);
    const Vue = sandbox.Vue;
    const originalH = Vue.h;
    Vue.h = (type, props, ...children) => {
        if (typeof type === 'object' && props && Object.hasOwn(props, 'rowKey')) metrics.rowVnodes++;
        return originalH(type, props, ...children);
    };
    const renderer = Vue.createRenderer({
        createElement:tag=>node(tag),createText:text=>node('#text',text),createComment:()=>node('#comment'),
        setText(n,text){n.text=String(text);},setElementText(n,text){n.text=String(text);n.children=[];},
        parentNode:n=>n.parent,nextSibling:n=>n.parent?.children[n.parent.children.indexOf(n)+1]||null,remove,
        insert(child,parent,anchor=null){remove(child);const i=anchor?parent.children.indexOf(anchor):parent.children.length;assert.ok(i>=0);parent.children.splice(i,0,child);child.parent=parent;},
        patchProp(n,key,old,value){n.props[key]=value;}
    });
    sandbox.PixivVue = {ensure:async()=>Vue,mountOn:async(el,component)=>{
        const app=renderer.createApp(component);app.mount(el);
        return {app,el};
    }};
    vm.runInContext(fs.readFileSync(path.resolve(__dirname, '../../main/resources/static/pixiv-batch/queue-row-sync.js'), 'utf8'), sandbox);
    vm.runInContext(fs.readFileSync(path.join(staticRoot,'pixiv-batch-alt/alt-queue-vue.js'),'utf8'),sandbox);
    const api = sandbox.PixivBatchAlt.queueVue;
    assert.equal(await (api.ensure()),true);
    async function flush(){for(let i=0;i<20;i++){clock+=1000;raf.splice(0).forEach(cb=>cb());await Vue.nextTick();if(!raf.length)break;}assert.equal(raf.length,0);}
    const sync=item=>api.syncList(item);
    sync();await flush();
    return {api,Vue,state,body,stats,list,builds,errors,sync,flush,metrics,sandbox,real,
        setLanguage(value){language=value;},rowClass:'ab-queue-item'};
}

test('路径决定重新待确认时，工作台显示确认保存路径操作', async () => {
    const f = await fixture(1, true);
    const selected = {id: 'packet', state: 'FAILED'};
    f.sandbox.PixivBatch.packets = {selectedPacket: () => selected, rowPacket: () => selected};
    f.sandbox.packetActive = () => false;
    const row = {packetId: 'packet', rawStatus: 'paused'};
    assert.ok(f.sandbox.queueRowActions(row).some(action => action.action === 'resume'));
    row.failureCode = 'DOWNLOAD_PATH_ACTION_REQUIRED';
    const actions = Array.from(f.sandbox.queueRowActions(row), action => action.action);
    assert.deepEqual(actions, ['resolve', 'cancel', 'delete']);
});

test('页外的队首只刷新状态行，它的进度不改动列表', async () => {
    const f = await fixture(1, true);
    const front = {id: 'remote', kind: 'illust', status: 'downloading', title: 'Other page', totalImages: 4, downloadedCount: 1};
    let lines = 0;
    f.sandbox.syncPacketLine = () => lines++;
    f.sandbox.PixivBatch.packets = {offPageCurrent: () => front, selectedPacket: () => ({active: 2, pending: 80})};
    const first = byClass(f.list, 'ab-queue-item')[0];
    f.builds.length = 0;
    front.downloadedCount = 3;
    f.real.renderQueue(front);
    await f.flush();
    assert.deepEqual(f.builds, []);
    assert.equal(byClass(f.list, 'ab-queue-item')[0], first);
    assert.doesNotMatch(textOf(f.list), /Other page/);
    f.real.renderCurrent(front);
    assert.equal(lines, 1);
    assert.deepEqual(f.errors, []);
});
test('新版动图从元数据就预留两条轨道，后续总量、阶段与重试不重建节点', async () => {
    const f = await fixture(1, true), q = f.state.queue[0];
    Object.assign(q, {illustType: 2, totalImages: 0, taskId: 'attempt-a'});
    f.sync(q); await f.flush();
    const initial = tracks(f.list);
    assert.equal(initial.length, 2);
    assert.ok(initial.every(bar => bar.props['aria-valuenow'] === undefined));
    q.totalImages = 1;
    for (const phase of ['zip', 'extract', 'ffmpeg-waiting', 'ffmpeg', 'finalizing', null]) {
        q.ugoiraProgress = phase ? {phase, ...(phase === 'zip' ? {zipProgress: 20}
            : phase === 'ffmpeg' ? {ffmpegProgress: 60} : {})} : null;
        f.sync(q); await f.flush();
        assert.equal(tracks(f.list).length, 2);
        tracks(f.list).forEach((bar, i) => assert.equal(bar, initial[i]));
    }
    for (const status of ['failed', 'pending', 'downloading', 'completed']) {
        Object.assign(q, {status, taskId: 'attempt-b'});
        f.sync(q); await f.flush();
        tracks(f.list).forEach((bar, i) => assert.equal(bar, initial[i]));
        assert.doesNotMatch(textOf(f.list), /20%|60%/);
        assert.equal(byClass(f.list, 'is-indeterminate').length > 0, status === 'downloading');
    }
    f.state.queue = [];
    f.sync(); await f.flush();
    assert.equal(tracks(f.list).length, 0);
    assert.deepEqual(f.errors, []);
});
test('新版小说复用主、子进度条，成功保留最终步骤，重试清除旧进度', async () => {
    const f = await fixture(1, true), q = f.state.queue[0];
    Object.assign(q, {kind: 'novel', totalImages: 0});
    f.sync(q); await f.flush();
    const bars = root => all(root, n => n.props.role === 'progressbar');
    const initial = [bars(f.list)];
    initial.forEach(group => assert.equal(group.length, 2));
    for (const [field, label, value, percent] of [
        ['novelText', 'novel-text', {done: 0, total: 0}, undefined],
        ['novelText', 'novel-text', {done: 5, total: 10}, '50'],
        ['novelCover', 'novel-cover', {done: 1, total: 4}, '25'],
        ['novelEmbedded', 'novel-images', {done: 1, total: 2}, '50']
    ]) {
        Object.assign(q, {totalImages: 1, novelText: null, novelCover: null, novelEmbedded: null, [field]: value,
            stepProgress: {label, completed: value.done, total: value.total, unit: 'COUNT'}});
        f.sync(q); await f.flush();
        [f.list].forEach((root, index) => {
            assert.equal(bars(root).length, 2);
            bars(root).forEach((bar, i) => assert.equal(bar, initial[index][i]));
            assert.equal(bars(root)[1].props['aria-valuenow'], percent);
            assert.equal(bars(root)[1].props['aria-busy'], String(percent === undefined));
            assert.match(bars(root)[1].props['aria-label'], new RegExp(label));
        });
    }
    for (const status of ['completed', 'failed', 'pending', 'downloading']) {
        Object.assign(q, {status, downloadedCount: status === 'completed' ? 1 : 0, novelEmbedded: null, stepProgress: null});
        f.sync(q); await f.flush();
        assert.equal(bars(f.list).length, 2);
        bars(f.list).forEach((bar, i) => assert.equal(bar, initial[0][i]));
        if (status === 'completed') {
            assert.equal(bars(f.list)[0].props['aria-valuenow'], '100');
            assert.equal(bars(f.list)[1].props['aria-valuenow'], '100');
        } else {
            assert.notEqual(bars(f.list)[0].props['aria-valuenow'], '100');
            assert.equal(bars(f.list)[1].props['aria-valuenow'], undefined);
        }
        assert.equal(bars(f.list)[1].props['aria-busy'], String(status === 'downloading'));
    }
    assert.deepEqual(f.errors, []);
});

test('计划动图详情复用真实 Vue 行与当前卡，进度刷新不构造临时 DOM，行始终只读', async () => {
    const f = await fixture(1, true), box = node('section');
    box.parent = f.body; f.body.children.push(box);
    const q = {id: 'animation', kind: 'illust', illustType: 2, status: 'downloading',
        title: '<work>', totalImages: 1, downloadedCount: 0};
    const read = () => {
        const snapshot = f.sandbox.queueProgressSnapshot(q);
        return {startedText: 'start', statsText: 'one', empty: false, current: snapshot, rows: [snapshot]};
    };
    f.api.ensureScheduleQueue(12, {boxEl: box, read});
    await new Promise(resolve => setImmediate(resolve)); await f.flush();
    const row = byClass(box, 'ab-queue-item')[0], link = all(row, n => n.tag === 'a')[0];
    const bars = byClass(box, 'ab-mini-prog');
    const allocations = f.metrics.detachedElements;
    for (const phase of ['zip', 'extract', 'ffmpeg-waiting', 'ffmpeg', 'finalizing', null]) {
        q.ugoiraProgress = phase ? {phase, zipProgress: 30} : null;
        f.api.syncScheduleQueue(12); await f.flush();
        assert.equal(byClass(box, 'ab-queue-item')[0], row);
        assert.equal(all(row, n => n.tag === 'a')[0], link);
        byClass(box, 'ab-mini-prog').forEach((bar, i) => assert.equal(bar, bars[i]));
        assert.equal(all(row, n => n.tag === 'button').length, 0);
    }
    assert.equal(f.metrics.detachedElements, allocations);
    assert.match(textOf(row), /<work>/);
    f.api.unmountScheduleQueue(12);
    f.api.syncScheduleQueue(12); await f.flush();
    assert.equal(f.api.isScheduleActive(12), false);
    assert.deepEqual(f.errors, []);
});

test('新版实际 Vue 行在换图、清空快照和切换格式时保留轨道节点', async () => {
    const f = await fixture(2, true), q = f.state.queue[0];
    q.overallPercent = 12;
    q.imageProgress = {imageNumber: 1, totalImages: 3, progress: 25,
        processing: [{phase: 'ffmpeg-waiting', outputFormat: 'png'}]};
    f.sync(q); await f.flush();
    const row = () => byClass(f.list, 'ab-queue-item')[0];
    const initial = tracks(row());
    assert.equal(initial.length, 2);
    for (const imageProgress of [null,
        {imageNumber: 2, totalImages: 3, progress: 75, processing: [{phase: 'ffmpeg', outputFormat: 'webp'}]},
        {phase: 'processing', processing: [{phase: 'verifying', outputFormat: 'png'}]}, null]) {
        q.stepProgress = imageProgress && {label: 'next', completed: imageProgress.progress || 0, total: 100};
        q.imageProgress = imageProgress;
        f.sync(q); await f.flush();
        tracks(row()).forEach((bar, i) => assert.equal(bar, initial[i]));
    }
    assert.equal(byClass(row(), 'is-indeterminate').length, 1);
    assert.doesNotMatch(textOf(f.list), /75%|25%|WEBP|PNG/);
    // 语言切换重译可见文字与轨道的无障碍名称；未开始的行不显示步骤说明，只在轨道名称里保留。
    f.setLanguage('fr'); f.sync(); await f.flush();
    assert.doesNotMatch(textOf(f.list), /en:/);
    assert.match(textOf(f.list), /fr:.*queue.status.waiting/);
    const waiting = tracks(byClass(f.list, 'ab-queue-item')[1]);
    assert.match(waiting[1].props['aria-label'], /fr:.*queue.progress.inactive/);
    assert.equal(waiting[1].props['aria-busy'], 'false');
    assert.deepEqual(f.errors, []);
});
test(('侧栏')+'真实队列同时显示下载与媒体处理，失败停止动画并保留可访问状态',async()=>{
    const f=await fixture(2,true), q=f.state.queue[0];
    const row=()=>byClass(f.list,'ab-queue-item')[0];
    q.overallPercent=35; q.stepProgress={label:'queue.image-download.label',completed:1024,total:4096,unit:'BYTES'};
    q.imageProgress={imageNumber:3,totalImages:5,progress:25,downloadedBytes:1024,totalBytes:4096,
        processing:[{imageNumber:1,totalImages:5,phase:'ffmpeg-waiting'},
            {imageNumber:2,totalImages:5,phase:'verifying',outputFormat:'webp',outputIndex:1,outputCount:2}]};
    f.sync(q);await f.flush();
    assert.match(textOf(row()),/queue.image-download.label/);
    const bars=all(row(),n=>n.props.role==='progressbar');
    assert.equal(bars.filter(n=>n.props['aria-busy']==='true').length,0);
    assert.equal(bars.filter(n=>n.props['aria-valuenow']==='25').length,1);
    q.stepProgress={label:'queue.media.failed',failed:true,total:0};
    q.imageProgress={phase:'processing',processing:[{imageNumber:1,totalImages:5,phase:'thumbnail',status:'failed'}]};
    f.sync(q);await f.flush();
    assert.match(textOf(row()),/queue.media.failed/);
    assert.doesNotMatch(textOf(row()),/queue.image-download.label/);
    assert.equal(byClass(row(),'is-indeterminate').length,0);
    delete q.imageProgress;
    for(const phase of ['ffmpeg-waiting','finalizing']) {
        q.stepProgress={label:phase==='finalizing'?'queue.media.finalizing':'queue.media.waiting',total:0};
        q.ugoiraProgress={phase};f.sync(q);await f.flush();
        assert.match(textOf(row()),phase==='finalizing'?/queue.media.finalizing/:/queue.media.waiting/);
        const bar=tracks(row()).at(-1);
        assert.equal(bar.props['aria-busy'],'true');
        assert.equal(bar.props['aria-valuenow'],undefined);
        q.stepProgress={label:'queue.media.failed',failed:true,total:0}; q.ugoiraProgress.status='failed';f.sync(q);await f.flush();
        assert.equal(bar.props['aria-busy'],'false');
        assert.equal(byClass(row(),'is-indeterminate').length,0);
        assert.match(textOf(row()),/queue.ugoira.failed/);
    }
    assert.deepEqual(f.errors,[]);
});
test(('侧栏')+'下载队列在禁止动态编译时挂载，进度仅重新计算变动行',async t=>{
    const f=await fixture();
    const rows=()=>byClass(f.list,f.rowClass);
    assert.equal(rows().length,300);
    const stable=rows()[299];
    const counts={pending:299,success:2,failed:3,active:1,skipped:4};
    (f.api.syncStats)(counts);
    (f.api.syncSpeed)('8','MiB/s');
    await f.flush();
    const id=value=>all(f.stats,n=>n.props.id===value)[0];
    assert.equal(textOf(id('abStatPending')),'299');
    assert.equal(textOf(id('abStatSpeedUnit')),'MiB/s');
    assert.match(textOf(f.stats),/en:queue\.status\.waiting/);
    // 行操作只列出后端当前会接受的动作：恢复、重试与移除要求所属下载包空闲。
    const click={stopPropagation(){}};
    const acts=[];
    f.sandbox.queueRowAct=(action,row)=>acts.push([action,row.id]);
    let packet={id:'p',state:'RUNNING'};
    f.sandbox.PixivBatch.packets={selectedPacket:()=>packet,rowPacket:()=>packet};
    Object.assign(f.state.queue[0],{packetId:'p',rawStatus:'running'});
    Object.assign(f.state.queue[1],{packetId:'p',rawStatus:'failed',status:'failed'});
    f.sync();await f.flush();
    const buttons=row=>all(row,n=>n.tag==='button');
    // 已开始的作品只能取消；暂停只对尚未开始的作品提供。
    assert.deepEqual(buttons(rows()[0]).map(n=>n.props['data-action']),['cancel']);
    assert.equal(buttons(rows()[1]).length,0);
    packet={id:'p',state:'FAILED'};
    f.sync();await f.flush();
    assert.deepEqual(buttons(rows()[1]).map(n=>n.props['data-action']),['retry','delete']);
    buttons(rows()[0])[0].props.onClick(click);
    buttons(rows()[1])[0].props.onClick(click);
    assert.deepEqual(acts,[['cancel','0'],['retry','1']]);
    assert.equal(rows()[299],stable);
    assert.equal(textOf(byClass(rows()[0],'ab-queue-name')[0]),'<unsafe 0>');
    const client = await packetPage();
    t.after(client.close);
    const key = {workType: 'illust', id: '0'};
    await observe(client, [{key, status: 'running', presentation: {title: '<unsafe 0>'}}],
        undefined, {header: {state: 'RUNNING', runIdentity: '17'}});
    f.sandbox.PixivBatch.packets = client.batch.packets;
    f.state.queue[0] = client.c.state.queue[0];
    client.c.renderQueue = f.sync;
    f.sync(); await f.flush();
    f.builds.length=0;
    const media = client.streams.find(s => s.url === '/api/sse/download');
    for (let i = 0; i < 60; i++) media.emit('download-status', {workType: 'illust', artworkId: 0,
        scheduleRunIdentity: '17', downloadedCount: i + 1, totalImages: 100});
    await f.flush();
    assert.deepEqual(f.builds,['0']);
    assert.equal(rows()[299],stable);
    assert.match(textOf(rows()[0]),/60/);
    client.streams[0].emit('change', {packetId: 'packet-7', work: key, status: 'downloaded'});
    assert.equal(f.state.queue[0].status, 'completed');
    assert.equal(Object.keys(client.c.state.sseListeners).length, 0);
    client.close();
    await f.flush();
    // 同一批中的不同作品都必须更新，不能因按帧合并而丢掉前一个作品。
    f.builds.length=0;
    f.state.queue[0].downloadedCount=70;f.sync(f.state.queue[0]);
    f.state.queue[1].downloadedCount=80;f.sync(f.state.queue[1]);
    await f.flush();
    assert.deepEqual(f.builds.sort(),['0','1']);
    f.state.queue.reverse();f.sync();await f.flush();
    assert.equal(rows()[0],stable);
    f.state.queue=[];f.sync();await f.flush();
    assert.equal(rows().length,0);
    assert.match(textOf(f.list),/queue-empty/);
    assert.deepEqual(f.errors,[]);
});

test(('侧栏')+'的单行刷新不构造其余行虚拟节点，替换与删除仍更新结构',async()=>{
    for (const size of [50,500]) {
        const f=await fixture(size);
        const stable=byClass(f.list,f.rowClass)[size-1];
        f.metrics.rowVnodes=0;f.builds.length=0;
        for(let i=0;i<100;i++) {
            f.state.queue[0].downloadedCount=i;f.sync(f.state.queue[0]);await f.flush();
        }
        assert.equal(f.metrics.rowVnodes,0);
        assert.equal(f.builds.length,100);
        assert.equal(byClass(f.list,f.rowClass)[size-1],stable);
        const stale=f.state.queue[0];
        f.state.queue.splice(0,1,{id:stale.id,kind:'novel',status:'pending',title:'replacement',downloadedCount:8});
        f.sync(stale);await f.flush();
        assert.equal(byClass(f.list,f.rowClass).length,size);
        assert.match(textOf(byClass(f.list,f.rowClass)[0]),/replacement/);
        f.state.queue.splice(0,1);f.sync();await f.flush();
        assert.equal(byClass(f.list,f.rowClass).length,size-1);
        f.state.queue=[];f.sync();await f.flush();
        assert.equal(byClass(f.list,f.rowClass).length,0);
        assert.deepEqual(f.errors,[]);
    }
});

test(('侧栏')+'长队列的纯进度只更新变动行，结束作品清除当前项不重建其它行',async()=>{
    const f=await fixture(2000,true), front=f.state.queue[0], next=f.state.queue[1];
    const rows=()=>byClass(f.list,f.rowClass);
    const title=f.sandbox.queueItemDisplayTitle;
    f.sandbox.queueItemDisplayTitle=q=>{f.builds.push(String(q.id));return title(q);};
    next.status='downloading';f.sync(next);await f.flush();
    f.metrics.rowVnodes=0;
    const progressText=textOf(rows()[1]);
    for(let i=1;i<=60;i++) {
        next.downloadedCount=i;next.overallPercent=i;next.stepProgress={label:'Index',completed:i,total:100};f.sync(next);await f.flush();
    }
    assert.equal(f.metrics.rowVnodes,0);
    assert.notEqual(textOf(rows()[1]),progressText,'变动行仍呈现最新进度');
    // 与下载 worker 收尾顺序一致：先按行同步终态，再清除当前项。
    const stable=rows()[1999];
    f.builds.length=0;
    front.status='completed';f.sync(front);
    f.real['renderCurrent'](null);
    await f.flush();
    assert.equal(f.metrics.rowVnodes,0,'清除当前项不重建列表结构');
    assert.deepEqual([...new Set(f.builds)],['0'],'只重新渲染变动行');
    assert.equal(rows()[1999],stable);
    assert.deepEqual(f.errors,[]);
});
test('侧栏按服务端新顺序移动行节点，不重建其它行',async()=>{
    const f=await fixture(2000,true), done=f.state.queue[0];
    const rows=()=>byClass(f.list,f.rowClass);
    f.sandbox.renderQueueRecovery=()=>{};
    const title=f.sandbox.queueItemDisplayTitle;
    f.sandbox.queueItemDisplayTitle=q=>{f.builds.push(String(q.id));return title(q);};
    const second=rows()[1], last=rows()[1999];
    f.builds.length=0;
    done.status='completed';
    f.state.queue = [...f.state.queue.slice(1), done];
    assert.equal(f.state.queue[1999],done);
    f.real.renderQueue(undefined, true, true);
    f.real.renderQueue(done, true);
    await f.flush();
    assert.equal(rows().length,2000);
    assert.equal(rows()[0],second,'未变化的行保留原节点并随顺序移动');
    assert.equal(rows()[1998],last);
    assert.match(textOf(rows()[1999]),/<unsafe 0>/);
    assert.deepEqual([...new Set(f.builds)],['0'],'只重新渲染沉底行');
    assert.deepEqual(f.errors,[]);
});

test(('侧栏')+'计划详情在禁止动态编译时响应状态与空列表',async()=>{
    const f=await fixture(),box=node('section');box.parent=f.body;f.body.children.push(box);
    box.querySelector=()=>null;
    let model={startedText:'start',statsText:'one',empty:false,truncated:true,truncatedText:'more',current:{id:'a',kind:'illust',title:'current',downloadedCount:0},rows:[{id:'a',kind:'illust',status:'pending',title:'<unsafe>',downloadedCount:0}]};
    f.api.ensureScheduleQueue(7,{boxEl:box,read:()=>model});
    await new Promise(resolve=>setImmediate(resolve));await f.flush();
    assert.equal(f.api.isScheduleActive(7),true);
    assert.match(textOf(box),/start/);
    const rows=byClass(box,'ab-queue-item');
    assert.equal(rows.length,1);
    assert.match(textOf(rows[0]),/<unsafe>/);
    assert.equal(rows[0].props['data-status'],'pending');
    assert.match(textOf(byClass(box,'ab-round-current')[0]),/current/);
    model.rows=[{id:'a',kind:'illust',status:'completed',title:'completed',downloadedCount:1}];
    f.api.syncScheduleQueue(7);await f.flush();
    assert.equal(rows[0].props['data-status'],'completed');
    assert.equal(byClass(box,'ab-queue-item')[0],rows[0]);
    assert.match(textOf(rows[0]),/completed/);
    assert.equal(all(rows[0], n => n.tag === 'button').length, 0);
    model={empty:true,emptyText:'empty',rows:[]};
    f.api.syncScheduleQueue(7);await f.flush();
    assert.equal(byClass(box,'ab-queue-item').length,0);
    f.api.unmountScheduleQueue(7);
    assert.equal(f.api.isScheduleActive(7),false);
    assert.deepEqual(f.errors,[]);
});

test('新版真实展示函数保留行节点，覆盖图片、小说、动图与完成',async()=>{
    const f=await fixture(2,true), q=f.state.queue[0];
    const row=byClass(f.list,'ab-queue-item')[0];
    const name=byClass(row,'ab-queue-name')[0];
    q.stepProgress={label:'Page',completed:25,total:100};
    q.imageProgress={downloadedBytes:1024,totalBytes:4096,progress:25};
    f.sync(q);await f.flush();
    const [overall,current]=tracks(row);
    const fill=byClass(current,'ab-mini-prog-fill')[0];
    f.metrics.detachedElements=0;
    for(let i=1;i<=100;i++) {
        q.downloadedCount=i;q.imageProgress.progress=i;q.overallPercent=i;q.stepProgress={...q.stepProgress,completed:i};
        f.sync(q);await f.flush();
    }
    assert.equal(f.metrics.detachedElements,0,'Vue 更新不创建中间 DOM');
    assert.equal(byClass(f.list,'ab-queue-item')[0],row);
    assert.equal(byClass(row,'ab-queue-name')[0],name);
    assert.deepEqual(tracks(row),[overall,current]);
    assert.equal(byClass(current,'ab-mini-prog-fill')[0],fill);
    assert.equal(fill.props.style.transform,'translateX(0%)');
    assert.notEqual(overall.props['aria-valuenow'],'100','整项完成回执前总进度不到 100%');
    // 行按作品类型与 ID 识别：换类型是另一件作品，行节点随之替换。
    const cur=()=>byClass(f.list,'ab-queue-item')[0];
    q.kind='novel';delete q.imageProgress;q.stepProgress={label:'Text',completed:3,total:0,unit:'BYTES'};
    q.novelText={done:3,total:0};q.novelCover={done:4,total:8};q.novelEmbedded={done:2,total:4};
    q.translatePhase='TRANSLATING';q.translateElapsed=12;
    f.sync(q);await f.flush();
    assert.notEqual(cur(),row);
    assert.equal(byClass(cur(),'is-indeterminate').length,1,'正文总量未知时当前步骤显示忙碌');
    assert.equal(byClass(cur(),'ab-mini-badge--ai').length,1);
    assert.match(textOf(cur()),/"sec":12/);
    q.kind='illust';delete q.translatePhase;
    q.stepProgress={label:'Frames',completed:4,total:10};
    q.ugoiraProgress={phase:'extract',zipProgress:100,totalFrames:10,extractedFrames:4};
    f.sync(q);await f.flush();
    assert.match(textOf(cur()),/4 \/ 10/);
    const ugoira=cur();
    q.stepProgress={label:'FFmpeg',completed:1000,total:2000,unit:'MILLISECONDS'};
    q.ugoiraProgress={phase:'ffmpeg',ffmpegProgress:50,ffmpegOutTimeMs:1000,ffmpegDurationMs:2000};
    f.sync(q);await f.flush();
    assert.equal(cur(),ugoira);
    assert.equal(byClass(tracks(ugoira)[1],'ab-mini-prog-fill')[0].props.style.transform,'translateX(-50%)');
    q.stepProgress={label:'queue.media.failed',failed:true,total:0}; q.ugoiraProgress.status='failed';f.sync(q);await f.flush();
    assert.equal(byClass(ugoira,'ab-queue-note--error').length,1);
    const ugoiraTracks=tracks(ugoira);
    q.status='completed';f.sync(q);await f.flush();
    assert.deepEqual(tracks(ugoira),ugoiraTracks,'完成后轨道仍占位');
    assert.equal(byClass(ugoira,'ab-queue-note--error').length,0);
    assert.equal(textOf(byClass(ugoira,'ab-queue-percent')[0]),'');
    assert.deepEqual(f.errors,[]);
});
test(('侧栏') + '队列行标签随元数据响应更新', async () => {
    const f = await fixture(1, true);
    f.sandbox.PixivBatch.queueTypes.queueTags = q => q.isAi
        ? [{id: 'media.manga', label: '漫画'}, {id: 'attribute.ai', label: 'AI'}] : [];
    Object.assign(f.state.queue[0], {xRestrict: 1, isAi: true});
    f.sync(f.state.queue[0]);
    await f.flush();
    const rowTags = byClass(f.list, 'ab-queue-tags')[0];
    assert.match(textOf(rowTags), /R-18.*漫画.*AI/);
    Object.assign(f.state.queue[0], {xRestrict: 0, isAi: false});
    f.sync(f.state.queue[0]);
    await f.flush();
    assert.equal(byClass(f.list, 'ab-queue-tags')[0], rowTags);
    assert.match(textOf(rowTags), /SFW/);
    assert.doesNotMatch(textOf(rowTags), /R-18|漫画|AI/);
    assert.deepEqual(f.errors, []);
});
