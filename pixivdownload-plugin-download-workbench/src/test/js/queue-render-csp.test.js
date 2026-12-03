'use strict';

const {test} = require('node:test');
const {packetPage, observe} = require('./pixiv-packet-fixture');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {MiniElement, MiniEventTarget} = require('./pixiv-layout-feedback-test-dom');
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

async function fixture(alt, size = 300, production = false) {
    const body = node('body');
    const stats = node('div'), current = node('div'), list = node('div');
    body.children.push(stats, current, list);
    body.children.forEach(n => { n.parent = body; });
    const statsClass = alt ? 'ab-dock-stats' : 'dash-stats';
    stats.props.class = statsClass;
    current.props.id = alt ? 'abCurrentCard' : 'current-card';
    list.props.id = alt ? 'abQueueList' : 'queue-list';
    const get = selector => all(body, n => selector[0] === '#'
        ? n.props.id === selector.slice(1) : n.props.class === selector.slice(1))[0] || null;
    body.querySelector = get;
    const raf = [], errors = [], builds = [];
    let clock = 0, language = 'en';
    const metrics = {rowVnodes: 0, detachedElements: 0, currentRenders: 0};
    let currentApp;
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
        queueItemDisplayTitle:q=>{if(alt)builds.push(q.id);return q.title;}, queueItemCanonicalUrl:q=>'https://example.com/'+q.id,
        queueItemMessage:q=>String(q.downloadedCount), pct:q=>q.downloadedCount,
        progressExtrasModel:()=>[],
        progressSlotsFor:()=>[],
        queueProgressSnapshot:q=>Object.assign({},q),
        currentFrontItem:items=>items.find(q=>q.status==='downloading')||null,
        currentCardModel:q=>q?{title:q.title,percent:q.downloadedCount,detail:'current:'+q.downloadedCount}:null,
        currentRemainingCounts:()=>({downloading:0,queued:0}),currentRemainingLineText:()=>'',
        currentCardSummary:(keys,rows,paused)=>{
            const items=keys.map(key=>rows.get(key));
            const front=sandbox.currentFrontItem(items,paused);
            return front?{key:keys[items.indexOf(front)],remaining:sandbox.currentRemainingLineText(0,0)}:{key:null,remaining:''};
        },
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
    if (production || !alt) {
        vm.runInContext(fs.readFileSync(path.join(staticRoot, 'pixiv-batch', 'queue-display.js'), 'utf8'), sandbox);
        vm.runInContext(fs.readFileSync(path.join(staticRoot,'pixiv-batch','batch-media-progress.js'),'utf8'), sandbox);
        const facades = Object.fromEntries(facadeNames.map(key => [key, sandbox[key]]));
        for (const file of alt ? ['alt-core.js','alt-queue-model.js','alt-queue.js'] : ['batch-queue-model.js','batch-queue-view.js']) {
            vm.runInContext(fs.readFileSync(path.join(staticRoot,alt?'pixiv-batch-alt':'pixiv-batch',file),'utf8'), sandbox);
        }
        real = Object.fromEntries(facadeNames.filter(key => sandbox[key] !== facades[key]).map(key => [key, sandbox[key]]));
        Object.assign(sandbox, facades);
        if (alt) vm.runInContext('pageI18n = {}', sandbox).t =
            (key, fallback, vars) => language + ':' + key + ':' + JSON.stringify(vars || {});
        else {
            const title = sandbox.queueItemDisplayTitle;
            sandbox.queueItemDisplayTitle = q => {builds.push(q.id);return title(q);};
            sandbox.bt = (key,fallback,vars) => language + ':' + key + (vars ? ':' + JSON.stringify(vars) : '');
        }
    }
    if (alt && !production) {
    const tagSource = fs.readFileSync(path.resolve(__dirname, '../../main/resources/static/pixiv-batch-alt/alt-queue.js'), 'utf8');
    vm.runInContext(tagSource.slice(tagSource.indexOf('const DOCK_STAT_CARDS = ['), tagSource.indexOf('function statCard(')), sandbox);
    vm.runInContext(tagSource.slice(tagSource.indexOf('function queueItemTags('), tagSource.indexOf('function renderQueueTags(')), sandbox);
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
        if (el === current) {
            const render = component.render;
            component = {...component, render() { metrics.currentRenders++; return render.call(this); }};
        }
        const app=renderer.createApp(component);app.mount(el);
        if (el === current) currentApp = app;
        return {app,el};
    }};
    vm.runInContext(fs.readFileSync(path.resolve(__dirname, '../../main/resources/static/pixiv-batch/queue-row-sync.js'), 'utf8'), sandbox);
    vm.runInContext(fs.readFileSync(path.join(staticRoot,alt?'pixiv-batch-alt/alt-queue-vue.js':'pixiv-batch/batch-queue-vue.js'),'utf8'),sandbox);
    const api = alt ? sandbox.PixivBatchAlt.queueVue : sandbox.PixivBatch.queueVue;
    assert.equal(await (alt?api.ensure():api.mountDownloadQueue()),true);
    async function flush(){for(let i=0;i<20;i++){clock+=1000;raf.splice(0).forEach(cb=>cb());await Vue.nextTick();if(!raf.length)break;}assert.equal(raf.length,0);}
    const sync=item=>alt?api.syncList(item):api.syncDownloadList(item);
    sync();await flush();
    return {api,Vue,state,body,stats,current,list,builds,errors,sync,flush,metrics,sandbox,real,
        unmountCurrent: () => currentApp.unmount(),
        setLanguage(value){language=value;},rowClass:alt?'ab-queue-item':'q-item-host'};
}

test('新版动图从元数据就预留下载和转换位置，后续总量、阶段与重试不重建节点', async () => {
    const f = await fixture(true, 1, true), q = f.state.queue[0];
    Object.assign(q, {illustType: 2, totalImages: 0, taskId: 'attempt-a'});
    f.sync(q); await f.flush();
    const bars = root => byClass(root, 'ab-progress-extras').flatMap(extras => byClass(extras, 'ab-mini-prog'));
    const initial = [bars(f.list), bars(f.current)];
    for (const group of initial) {
        assert.equal(group.length, 2);
        assert.ok(group.every(bar => all(bar, n => n.props.role === 'progressbar')
            .every(n => n.props['aria-valuenow'] === undefined)));
    }
    q.totalImages = 1;
    for (const phase of ['zip', 'extract', 'ffmpeg-waiting', 'ffmpeg', 'finalizing', null]) {
        q.ugoiraProgress = phase ? {phase, ...(phase === 'zip' ? {zipProgress: 20}
            : phase === 'ffmpeg' ? {ffmpegProgress: 60} : {})} : null;
        f.sync(q); await f.flush();
        for (const [index, root] of [f.list, f.current].entries()) {
            assert.equal(bars(root).length, 2);
            bars(root).forEach((bar, i) => assert.equal(bar, initial[index][i]));
        }
    }
    for (const status of ['failed', 'pending', 'downloading', 'completed']) {
        Object.assign(q, {status, taskId: 'attempt-b'});
        f.sync(q); await f.flush();
        bars(f.list).forEach((bar, i) => assert.equal(bar, initial[0][i]));
        assert.doesNotMatch(textOf(f.list), /20%|60%/);
        assert.equal(byClass(f.list, 'is-indeterminate').length, status === 'downloading' ? 1 : 0);
    }
    f.state.queue = [];
    f.sync(); await f.flush();
    assert.equal(bars(f.list).length, 0);
    assert.deepEqual(f.errors, []);
});

test('新版小说复用主、子进度条，成功保留最终步骤，重试清除旧进度', async () => {
    const f = await fixture(true, 1, true), q = f.state.queue[0];
    Object.assign(q, {kind: 'novel', totalImages: 0});
    f.sync(q); await f.flush();
    const bars = root => all(root, n => n.props.role === 'progressbar');
    const initial = [bars(f.list), bars(f.current)];
    initial.forEach(group => assert.equal(group.length, 2));
    for (const [field, label, value, percent] of [
        ['novelText', 'novel-text', {done: 0, total: 0}, undefined],
        ['novelText', 'novel-text', {done: 5, total: 10}, '50'],
        ['novelCover', 'novel-cover', {done: 1, total: 4}, '25'],
        ['novelEmbedded', 'novel-images', {done: 1, total: 2}, '50']
    ]) {
        Object.assign(q, {totalImages: 1, novelText: null, novelCover: null, novelEmbedded: null, [field]: value});
        f.sync(q); await f.flush();
        [f.list, f.current].forEach((root, index) => {
            assert.equal(bars(root).length, 2);
            bars(root).forEach((bar, i) => assert.equal(bar, initial[index][i]));
            assert.equal(bars(root)[1].props['aria-valuenow'], percent);
            assert.equal(bars(root)[1].props['aria-busy'], String(percent === undefined));
            assert.match(bars(root)[1].props['aria-label'], new RegExp(label));
        });
    }
    for (const status of ['completed', 'failed', 'pending', 'downloading']) {
        Object.assign(q, {status, downloadedCount: status === 'completed' ? 1 : 0, novelEmbedded: null});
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
    const f = await fixture(true, 1, true), box = node('section');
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

test('新版实际 Vue 行和当前卡在换图、清空快照和切换格式时保留进度节点', async () => {
    const f = await fixture(true, 2, true), q = f.state.queue[0];
    q.imageProgress = {imageNumber: 1, totalImages: 3, progress: 25,
        processing: [{phase: 'ffmpeg-waiting', outputFormat: 'png'}]};
    f.sync(q); await f.flush();
    const bars = root => byClass(root, 'ab-progress-extras').flatMap(extras => byClass(extras, 'ab-mini-prog'));
    const initial = [bars(f.list), bars(f.current)];
    assert.equal(initial[0].length, 4);
    assert.equal(initial[1].length, 2);
    for (const imageProgress of [null,
        {imageNumber: 2, totalImages: 3, progress: 75, processing: [{phase: 'ffmpeg', outputFormat: 'webp'}]},
        {phase: 'processing', processing: [{phase: 'verifying', outputFormat: 'png'}]}, null]) {
        q.imageProgress = imageProgress;
        f.sync(q); await f.flush();
        for (const [index, root] of [f.list, f.current].entries()) {
            assert.equal(bars(root).length, initial[index].length);
            bars(root).forEach((bar, i) => assert.equal(bar, initial[index][i]));
        }
    }
    assert.equal(byClass(f.list, 'is-indeterminate').length, 1);
    assert.doesNotMatch(textOf(f.list), /75%|25%|WEBP|PNG/);
    f.setLanguage('fr'); f.sync(); await f.flush();
    assert.match(textOf(f.list), /fr:.*queue.progress.inactive/);
    assert.deepEqual(f.errors, []);
});

for(const alt of [false,true]) {
    test((alt?'侧栏':'经典')+'真实队列同时显示下载与媒体处理，失败停止动画并保留可访问状态',async()=>{
        const f=await fixture(alt,2,true), q=f.state.queue[0];
        q.imageProgress={imageNumber:3,totalImages:5,progress:25,downloadedBytes:1024,totalBytes:4096,
            processing:[{imageNumber:1,totalImages:5,phase:'ffmpeg-waiting'},
                {imageNumber:2,totalImages:5,phase:'verifying',outputFormat:'webp',outputIndex:1,outputCount:2}]};
        f.sync(q);await f.flush();
        for(const root of [f.list,f.current]) {
            assert.match(textOf(root),/queue.image-download.label/);
            if (!alt) {
                assert.match(textOf(root),/queue.media.waiting/);
                assert.match(textOf(root),/queue.media.verifying.*WEBP.*1\/2/);
            }
            const bars=all(root,n=>n.props.role==='progressbar');
            assert.equal(bars.filter(n=>n.props['aria-busy']==='true').length,alt ? 0 : 2);
            assert.equal(bars.filter(n=>n.props['aria-valuenow']==='25').length,1);
        }
        q.imageProgress={phase:'processing',processing:[{imageNumber:1,totalImages:5,phase:'thumbnail',status:'failed'}]};
        f.sync(q);await f.flush();
        assert.match(textOf(f.current),/queue.media.failed/);
        assert.doesNotMatch(textOf(f.current),/queue.image-download.label/);
        assert.equal(byClass(f.current,'is-indeterminate').length,0);
        delete q.imageProgress;
        for(const phase of ['ffmpeg-waiting','finalizing']) {
            q.ugoiraProgress={phase};f.sync(q);await f.flush();
            assert.match(textOf(f.current),phase==='finalizing'?/queue.media.finalizing/:/queue.media.waiting/);
            const bar=all(f.current,n=>n.props.role==='progressbar').at(-1);
            assert.equal(bar.props['aria-busy'],'true');
            assert.equal(bar.props['aria-valuenow'],undefined);
            q.ugoiraProgress.status='failed';f.sync(q);await f.flush();
            assert.equal(bar.props['aria-busy'],'false');
            assert.equal(byClass(f.current,'is-indeterminate').length,0);
            assert.match(textOf(f.current),/queue.ugoira.failed/);
        }
        assert.deepEqual(f.errors,[]);
    });

    test((alt?'侧栏':'经典')+'当前卡跳过无关进度，保留状态切换、嵌套更新和空闲语言刷新',async()=>{
        const f=await fixture(alt,500,true), front=f.state.queue[0], other=f.state.queue[1];
        other.status='downloading';f.sync();await f.flush();
        const before=textOf(f.current);
        f.metrics.currentRenders=0;
        for(let i=1;i<=100;i++) {
            other.downloadedCount=i;f.sync(other);await f.flush();
        }
        assert.equal(f.metrics.currentRenders,0);
        assert.equal(textOf(f.current),before);
        assert.match(textOf(byClass(f.list,f.rowClass)[1]),alt ? /99%/ : /100/);
        front.imageProgress={progress:25,downloadedBytes:1024,totalBytes:4096};f.sync(front);await f.flush();
        const progressFills = () => alt
            ? byClass(byClass(f.current, 'ab-progress-extras')[0], 'ab-mini-prog-fill')
            : byClass(f.current, 'prog-fill');
        const fill=progressFills().at(-1);
        front.imageProgress.progress=75;f.sync(front);await f.flush();
        assert.equal(progressFills().at(-1),fill);
        assert.equal(fill.props.style.width,'75%');
        other.status='completed';f.sync(other);await f.flush();
        assert.notEqual(textOf(f.current),before);
        assert.match(textOf(f.current),/498/);
        front.status='completed';f.sync(front);await f.flush();
        assert.match(textOf(f.current),/<unsafe 2>/);
        f.state.queue.reverse();f.sync();await f.flush();
        assert.match(textOf(f.current),/<unsafe 499>/);
        f.state.queue=[{id:'499',kind:'novel',status:'pending',title:'same ID, new type'}];
        f.sync();await f.flush();assert.match(textOf(f.current),/same ID, new type/);
        (alt?f.api.syncPaused:f.api.syncDownloadPaused)(true);await f.flush();
        f.setLanguage('fr');f.sync();await f.flush();
        assert.match(textOf(f.current),/fr:.*current-idle/);
        f.state.queue=[];f.sync();await f.flush();
        f.setLanguage('ja');f.sync();await f.flush();
        assert.match(textOf(f.current),/ja:.*current-idle/);
        f.unmountCurrent();f.metrics.currentRenders=0;
        f.state.queue=[{id:'new',kind:'illust',status:'downloading',title:'after unmount'}];
        f.sync();await f.flush();assert.equal(f.metrics.currentRenders,0);
        assert.deepEqual(f.errors,[]);
    });

    test((alt?'侧栏':'经典')+'下载队列在禁止动态编译时挂载，进度仅重新计算变动行',async t=>{
        const f=await fixture(alt);
        const rows=()=>byClass(f.list,f.rowClass);
        assert.equal(rows().length,300);
        const stable=rows()[299];
        const counts={pending:299,success:2,failed:3,active:1,skipped:4};
        (alt?f.api.syncStats:f.api.syncDownloadStats)(counts);
        (alt?f.api.syncSpeed:f.api.syncDownloadSpeed)('8','MiB/s');
        await f.flush();
        const id=value=>all(f.stats,n=>n.props.id===value)[0];
        assert.equal(textOf(id(alt?'abStatPending':'stat-count-pending')),'299');
        assert.equal(textOf(id(alt?'abStatSpeedUnit':'stat-speed-unit')),'MiB/s');
        assert.match(textOf(f.stats),alt?/en:queue\.status\.waiting/:/en:.*queued/);
        if(alt) {
            // 行操作只列出后端当前会接受的动作：恢复、重试与移除要求所属下载包空闲。
            const click={stopPropagation(){}};
            const acts=[];
            f.sandbox.queueRowAct=(action,row)=>acts.push([action,row.id]);
            let packet={id:'p',state:'RUNNING'};
            f.sandbox.PixivBatch.packets={selectedPacket:()=>packet};
            Object.assign(f.state.queue[0],{packetId:'p',rawStatus:'running'});
            Object.assign(f.state.queue[1],{packetId:'p',rawStatus:'failed',status:'failed'});
            f.sync();await f.flush();
            const buttons=row=>all(row,n=>n.tag==='button');
            assert.deepEqual(buttons(rows()[0]).map(n=>n.props['data-action']),['pause','cancel']);
            assert.equal(buttons(rows()[1]).length,0);
            packet={id:'p',state:'FAILED'};
            f.sync();await f.flush();
            assert.deepEqual(buttons(rows()[1]).map(n=>n.props['data-action']),['retry','delete']);
            buttons(rows()[0])[0].props.onClick(click);
            buttons(rows()[1])[0].props.onClick(click);
            assert.deepEqual(acts,[['pause','0'],['retry','1']]);
            assert.equal(rows()[299],stable);
            assert.equal(textOf(byClass(rows()[0],'ab-queue-name')[0]),'<unsafe 0>');
        }
        const client = await packetPage(alt ? 'pixiv-batch-alt.html' : 'pixiv-batch.html');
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
        assert.match(textOf(f.current),alt?/current:60/:/"downloaded":60/);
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

    test((alt?'侧栏':'经典')+'的单行刷新不构造其余行虚拟节点，替换与删除仍更新结构',async()=>{
        for (const size of [50,500]) {
            const f=await fixture(alt,size);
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

    test((alt?'侧栏':'经典')+'长队列的纯进度不重新寻找队首，结束作品清除当前项不重建其它行',async()=>{
        const f=await fixture(alt,2000,true), front=f.state.queue[0], next=f.state.queue[1];
        const rows=()=>byClass(f.list,f.rowClass);
        const summary=f.sandbox.currentCardSummary;let scans=0;
        f.sandbox.currentCardSummary=(...args)=>{scans++;return summary(...args);};
        if(alt) {
            const title=f.sandbox.queueItemDisplayTitle;
            f.sandbox.queueItemDisplayTitle=q=>{f.builds.push(String(q.id));return title(q);};
        }
        next.status='downloading';f.sync(next);await f.flush();
        scans=0;f.metrics.rowVnodes=0;
        const progressText=textOf(rows()[1]);
        for(let i=1;i<=60;i++) {
            next.downloadedCount=i;f.sync(next);await f.flush();
        }
        assert.equal(scans,0,'纯数值进度不遍历队列');
        assert.equal(f.metrics.rowVnodes,0);
        assert.notEqual(textOf(rows()[1]),progressText,'变动行仍呈现最新进度');
        // 与下载 worker 收尾顺序一致：先按行同步终态，再清除当前项。
        const stable=rows()[1999];
        f.builds.length=0;
        front.status='completed';f.sync(front);
        f.real[alt?'renderCurrent':'setCurrent'](null);
        await f.flush();
        assert.equal(f.metrics.rowVnodes,0,'清除当前项不重建列表结构');
        assert.deepEqual([...new Set(f.builds)].filter(id=>id!=='0'&&id!=='1'),[],'只重新渲染变动行与新队首');
        assert.equal(rows()[1999],stable);
        assert.equal(scans,1,'状态变化才重新寻找队首');
        assert.match(textOf(f.current),/<unsafe 1>/);
        assert.deepEqual(f.errors,[]);
    });

    if(alt) test('侧栏按服务端新顺序移动行节点，不重建其它行',async()=>{
        const f=await fixture(true,2000,true), done=f.state.queue[0];
        const rows=()=>byClass(f.list,f.rowClass);
        f.sandbox.renderQueueRecovery=()=>{};
        const title=f.sandbox.queueItemDisplayTitle;
        f.sandbox.queueItemDisplayTitle=q=>{f.builds.push(String(q.id));return title(q);};
        const second=rows()[1], last=rows()[1999];
        f.builds.length=0;
        done.status='completed';
        f.state.queue = [...f.state.queue.slice(1), done];
        assert.equal(f.state.queue[1999],done);
        vm.runInContext('queueOrderChanged = true', f.sandbox);
        f.real.renderQueue(done, true);
        await f.flush();
        assert.equal(rows().length,2000);
        assert.equal(rows()[0],second,'未变化的行保留原节点并随顺序移动');
        assert.equal(rows()[1998],last);
        assert.match(textOf(rows()[1999]),/<unsafe 0>/);
        assert.deepEqual([...new Set(f.builds)].filter(id=>id!=='0'&&id!=='1'),[],'只重新渲染沉底行与新队首');
        assert.match(textOf(f.current),/<unsafe 1>/);
        assert.deepEqual(f.errors,[]);
    });

    test((alt?'侧栏':'经典')+'计划详情在禁止动态编译时响应状态与空列表',async()=>{
        const f=await fixture(alt),box=node('section');box.parent=f.body;f.body.children.push(box);
        box.querySelector=()=>null;
        let model=alt?{startedText:'start',statsText:'one',empty:false,truncated:true,truncatedText:'more',current:{id:'a',kind:'illust',title:'current',downloadedCount:0},rows:[{id:'a',kind:'illust',status:'pending',title:'<unsafe>',downloadedCount:0}]}
            :{statusText:'start',statsText:'one',current:{title:'current'},items:[{id:'a',kind:'illust',downloadedCount:1}]};
        f.api.ensureScheduleQueue(7,alt?{boxEl:box,read:()=>model}:{bodyEl:box,read:()=>model});
        await new Promise(resolve=>setImmediate(resolve));await f.flush();
        assert.equal(f.api.isScheduleActive(7),true);
        assert.match(textOf(box),/start/);
        if(alt){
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
        }
        else assert.equal(byClass(box,'q-item-host').length,1);
        model=alt?{empty:true,emptyText:'empty',rows:[]}:{items:[]};
        f.api.syncScheduleQueue(7);await f.flush();
        assert.equal(alt?byClass(box,'ab-queue-item').length:byClass(box,'q-item-host').length,0);
        f.api.unmountScheduleQueue(7);
        assert.equal(f.api.isScheduleActive(7),false);
        assert.deepEqual(f.errors,[]);
    });
}

test('新版真实展示函数保留进度节点，覆盖图片、小说、动图与暂停收尾',async()=>{
    const f=await fixture(true,2,true), q=f.state.queue[0];
    const head=byClass(f.current,'ab-current-head')[0];
    const ring=byClass(f.current,'ab-ring-fill')[0];
    q.imageProgress={downloadedBytes:1024,totalBytes:4096,progress:25};
    f.sync(q);await f.flush();
    const extras=byClass(f.current,'ab-progress-extras')[0];
    const fill=byClass(extras,'ab-mini-prog-fill')[1];
    f.metrics.detachedElements=0;
    for(let i=1;i<=100;i++) {
        q.downloadedCount=i;q.imageProgress.progress=i;
        f.sync(q);await f.flush();
    }
    assert.equal(f.metrics.detachedElements,0,'Vue 更新不创建中间 DOM');
    assert.equal(byClass(f.current,'ab-current-head')[0],head);
    assert.equal(byClass(f.current,'ab-ring-fill')[0],ring);
    assert.equal(byClass(f.current,'ab-progress-extras')[0],extras);
    assert.equal(byClass(extras,'ab-mini-prog-fill')[1],fill);
    assert.equal(fill.props.style.width,'100%');
    assert.ok(Number(ring.props.style.strokeDashoffset) > 0, '整项完成回执前环形进度不到 100%');
    q.kind='novel';delete q.imageProgress;
    q.novelText={done:3,total:0};q.novelCover={done:4,total:8};q.novelEmbedded={done:2,total:4};
    q.translatePhase='TRANSLATING';q.translateElapsed=12;
    f.sync(q);await f.flush();
    assert.equal(byClass(f.current,'is-indeterminate').length,1);
    assert.equal(byClass(f.current,'ab-mini-badge--ai').length,1);
    assert.match(textOf(f.current),/"sec":12/);
    q.kind='illust';delete q.translatePhase;
    q.ugoiraProgress={phase:'extract',zipProgress:100,totalFrames:10,extractedFrames:4};
    f.sync(q);await f.flush();
    assert.match(textOf(f.current),/4 \/ 10/);
    q.ugoiraProgress={phase:'ffmpeg',ffmpegProgress:50,ffmpegOutTimeMs:1000,ffmpegDurationMs:2000};
    f.sync(q);await f.flush();
    assert.equal(byClass(f.current,'is-ffmpeg')[0].props.style.width,'50%');
    q.ugoiraProgress.status='failed';f.sync(q);await f.flush();
    assert.equal(byClass(f.current,'ab-progress-note--error').length,1);
    f.api.syncPaused(true);await f.flush();
    assert.equal(byClass(f.current,'ab-current-idle').length,0);
    q.status='completed';f.sync(q);await f.flush();
    assert.equal(byClass(f.current,'ab-current-idle').length,1);
    assert.equal(byClass(f.current,'ab-progress-extras').length,0);
    assert.deepEqual(f.errors,[]);
});

test('经典真实展示保留标题、按钮和进度节点，并更新标签、动图、小说及暂停收尾',async()=>{
    const f=await fixture(false,2), q=f.state.queue[0];
    const title=byClass(f.list,'q-title-main')[0];
    const cancel=byClass(f.list,'queue-cancel-btn')[0];
    const currentLabel=all(f.current,n=>n.tag==='strong')[0];
    const fill=byClass(f.current,'prog-fill')[0];
    assert.equal(textOf(title),'<unsafe 0>');
    assert.equal(cancel.props['data-queue-cancel-id'],'0');
    assert.equal(byClass(f.list,'queue-remove-btn')[0].props['data-queue-remove-id'],'1');
    q.imageProgress={downloadedBytes:1024,totalBytes:4096,progress:25};
    f.sync(q);await f.flush();
    const imageFill=byClass(f.current,'prog-fill')[1];
    for(let i=1;i<=100;i++) {
        q.downloadedCount=i;q.imageProgress.progress=i;f.sync(q);await f.flush();
    }
    assert.equal(byClass(f.list,'q-title-main')[0],title);
    assert.equal(byClass(f.list,'queue-cancel-btn')[0],cancel);
    assert.equal(all(f.current,n=>n.tag==='strong')[0],currentLabel);
    assert.equal(byClass(f.current,'prog-fill')[0],fill);
    assert.equal(byClass(f.current,'prog-fill')[1],imageFill);
    assert.equal(imageFill.props.style.width,'100%');
    assert.equal(all(f.body,n=>Object.hasOwn(n.props,'innerHTML')).length,0);
    q.kind='novel';q.novelId='42';delete q.imageProgress;
    q.novelText={done:3,total:0};q.novelCover={done:4,total:8};q.novelEmbedded={done:2,total:4};
    q.lastMessageParts=[{text:'<unsafe status>',tone:'error'}];
    f.sandbox.PixivBatch.queueTypes.queueTags=()=>[{id:'fixture',label:'<tag>'}];
    f.sandbox.PixivBatch.queueTypes.queueLiveStatus=()=>({tone:'info',label:'AI',message:'<phase>'});
    f.sync(q);await f.flush();
    assert.match(textOf(f.list),/42 \(Novel\).*<unsafe status>/);
    assert.match(textOf(f.list),/queue.novel-text.label/);
    assert.match(textOf(f.list),/"done":2,"total":4/);
    assert.equal(textOf(byClass(f.list,'queue-tag--plugin')[0]),'<tag>');
    assert.equal(textOf(byClass(f.list,'q-live-status')[0]),'AI<phase>');
    const html=f.sandbox.buildQueueItemHtml(q,{removable:false});
    assert.match(html,/&lt;unsafe status&gt;/);
    assert.match(html,/&lt;tag&gt;/);
    assert.doesNotMatch(html,/queue-(remove|cancel)-btn/);
    q.ugoiraProgress={phase:'extract',zipProgress:100,totalFrames:10,extractedFrames:4};
    f.sync(q);await f.flush();
    assert.match(textOf(f.current),/"current":4,"total":10/);
    q.ugoiraProgress={phase:'ffmpeg',ffmpegProgress:50,status:'failed'};
    f.sync(q);await f.flush();
    assert.equal(byClass(f.current,'queue-detail-note--error').length,1);
    f.setLanguage('fr');f.sync();await f.flush();
    assert.match(textOf(f.current),/fr:label.current/);
    assert.match(byClass(f.list,'queue-remove-btn')[0].props.title,/fr:queue.remove/);
    f.api.syncDownloadPaused(true);await f.flush();
    assert.match(textOf(f.current),/ID: 0/);
    q.status='completed';f.sync(q);await f.flush();
    assert.match(textOf(f.current),/status.current-idle/);
    assert.equal(byClass(f.current,'prog-fill').length,0);
    f.api.syncDownloadPaused(false);await f.flush();
    assert.match(textOf(f.current),/ID: 1/);
    assert.equal(byClass(f.current,'current-remaining').length,0);
    const opaque=' work /<img src=x> "\' ';
    f.state.queue=[{id:opaque,kind:'illust',title:'A'},{id:opaque,kind:'novel',title:'B'},{id:opaque.trim(),kind:'illust',title:'C'}];
    f.sync();await f.flush();
    const nodes=byClass(f.list,'q-title-main');
    f.state.queue.reverse();f.sync();await f.flush();
    assert.deepEqual(byClass(f.list,'q-title-main'),nodes.slice().reverse());
    assert.deepEqual(f.errors,[]);
});


for (const alt of [false, true]) {
    test((alt ? '侧栏' : '经典') + '当前卡与队列行共享标签并随元数据响应更新', async () => {
        const f = await fixture(alt, 1, true);
        f.sandbox.PixivBatch.queueTypes.queueTags = q => q.isAi
            ? [{id: 'media.manga', label: '漫画'}, {id: 'attribute.ai', label: 'AI'}] : [];
        Object.assign(f.state.queue[0], {xRestrict: 1, isAi: true});
        f.sync(f.state.queue[0]);
        await f.flush();
        const currentTags = byClass(f.current, alt ? 'ab-queue-tags' : 'q-tags')[0];
        const rowTags = byClass(f.list, alt ? 'ab-queue-tags' : 'q-tags')[0];
        assert.equal(textOf(currentTags), textOf(rowTags));
        assert.match(textOf(currentTags), /R-18.*漫画.*AI/);
        Object.assign(f.state.queue[0], {xRestrict: 0, isAi: false});
        f.sync(f.state.queue[0]);
        await f.flush();
        assert.match(textOf(currentTags), /SFW/);
        assert.doesNotMatch(textOf(currentTags), /R-18|漫画|AI/);
        assert.deepEqual(f.errors, []);
    });
}
