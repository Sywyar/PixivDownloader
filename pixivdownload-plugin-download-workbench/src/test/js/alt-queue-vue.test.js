'use strict';
/*
 * 下载工作台 alt 布局「下载坞（统计 / 作品列表）+ 计划任务本轮队列详情」
 * Vue reactive 岛（alt-queue-vue.js, window.PixivBatchAlt.queueVue）的运行态测试。
 *
 * 无浏览器 / 无 jsdom：最小 DOM + 可控 requestAnimationFrame + 假 PixivVue helper
 * （真实 Vue 在禁止代码生成的 VM 中运行，mountOn 记录挂载并可模拟失败）在 Node 的
 * vm 沙箱里加载**真实**源码，断言：
 *   1) Vue 成功 / Vue 缺失 / Vue 运行时加载失败 / 挂载失败四条路径的激活与优雅降级。
 *   2) 高频合批：N 次 sync 在一帧内只触发一次 store 扇出（requestAnimationFrame 合并、同 key 去重）。
 *   3) 统计 / 速度 / 作品列表 sync 写 store（挂载后回灌复用命令式同一口径门面）。
 *   4) 计划任务本轮队列详情岛：ensure → 异步挂载 → active 后 reactive 同步；连续多条
 *      同步不整块重建 #abScheduleQueue-<id>；box 被替换（detached）后探测失效并重挂；
 *      折叠 / 下线卸载。
 *   5) 组件契约：统计 / 列表 / 计划详情在 CSP 下渲染 VNode 并保留 alt 命令式
 *      renderDock / queueItemRow / renderScheduleQueue 的 class / id 契约。
 *
 * 运行： node src/test/js/alt-queue-vue.test.js
 */
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const assert = require('assert');

const STATIC = path.join(__dirname, '..', '..', 'main', 'resources', 'static', 'pixiv-batch-alt');
const VUE_SRC = fs.readFileSync(path.join(STATIC, 'alt-queue-vue.js'), 'utf8');
const SCHEDULE_SRC = ['alt-schedule.js', 'alt-schedule-actions.js', 'alt-schedule-editor.js']
    .map(name => fs.readFileSync(path.join(STATIC, name), 'utf8'))
    .join('\n');

let passed = 0;
function ok(label, cond) { assert.ok(cond, label); passed++; }
const tick = () => new Promise(r => setTimeout(r, 0));

/* ============================================================
   最小 DOM
============================================================ */
class El {
    constructor(tag) {
        this.tag = String(tag).toLowerCase();
        this.attrs = {};
        this.children = [];
        this.parent = null;
        this._html = '';
        this.textContent = '';
        this.style = {};
        this.__detached = false;
        this.innerHTMLSets = 0;   // 整块 innerHTML 重写计数（守卫「不整块重建」）
        this.dataset = {};
    }
    setAttribute(k, v) { this.attrs[k] = String(v); }
    getAttribute(k) { return Object.prototype.hasOwnProperty.call(this.attrs, k) ? this.attrs[k] : null; }
    hasAttribute(k) { return Object.prototype.hasOwnProperty.call(this.attrs, k); }
    get innerHTML() { return this._html; }
    set innerHTML(v) { this._html = String(v); this.innerHTMLSets++; this.children = []; }
    appendChild(c) { c.parent = this; this.children.push(c); return c; }
    matches(sel) {
        if (sel.charAt(0) === '.') return (this.attrs.class || '').split(/\s+/).indexOf(sel.slice(1)) >= 0;
        if (sel.charAt(0) === '#') return this.attrs.id === sel.slice(1);
        return this.tag === sel.toLowerCase();
    }
    querySelector(sel) {
        let found = null;
        (function walk(n) {
            if (found) return;
            n.children.forEach(c => { if (found) return; if (c.matches(sel)) found = c; walk(c); });
        })(this);
        return found;
    }
}

function makeEl(tag, opts) {
    const el = new El(tag);
    opts = opts || {};
    if (opts.id) el.attrs.id = opts.id;
    if (opts.class) el.attrs.class = opts.class;
    (opts.children || []).forEach(c => el.appendChild(c));
    return el;
}

// 构造 alt 下载坞所需 DOM：abDockBody 内含 .ab-dock-stats / #abQueueList；
// 计划任务详情 box 用 registerScheduleBox 动态挂入。
function makeAltDocument() {
    const dockBody = makeEl('div', { id: 'abDockBody' });
    const stats = makeEl('div', { class: 'ab-dock-stats' });
    const queueList = makeEl('div', { id: 'abQueueList' });
    dockBody.appendChild(stats);
    dockBody.appendChild(queueList);
    const byId = { abDockBody: dockBody, abQueueList: queueList };
    const body = makeEl('body');
    body.appendChild(dockBody);
    const document = {
        head: makeEl('head'), body,
        getElementById(id) { return byId[id] || null; },
        contains(el) { return !!el && !el.__detached; },
        createElement(t) { return new El(t); },
        addEventListener() {},
        _registerScheduleBox(id, el) { byId['abScheduleQueue-' + id] = el; },
        _els: { dockBody, stats, queueList }
    };
    return document;
}

function makeScheduleBox(id) {
    const box = makeEl('div', { id: 'abScheduleQueue-' + id });
    box.__scheduleBox = true;
    return box;
}

/* ============================================================
   假 Vue helper（PixivVue）
============================================================ */
const vueContext = vm.createContext({console}, {codeGeneration: {strings: false, wasm: false}});
vm.runInContext(fs.readFileSync(path.resolve(__dirname, '../../../../pixivdownload-app/src/main/resources/static/vendor/vue/vue.global.prod.js'), 'utf8'), vueContext);
const realVue = vueContext.Vue;
function renderNodes(component) {
    const root = component.render.call(realVue.proxyRefs(component.setup ? component.setup() : {}));
    const nodes = [];
    function visit(node) {
        if (Array.isArray(node)) return node.forEach(visit);
        if (!node || typeof node !== 'object') return;
        nodes.push(node);
        visit(node.children);
        if (node.type && typeof node.type.render === 'function') visit(node.type.render.call(node.props));
    }
    visit(root);
    return nodes;
}

function makePixivVue(opts, record) {
    opts = opts || {};
    return {
        ensure: () => opts.ensureFail ? Promise.reject(new Error('runtime load failed')) : Promise.resolve(realVue),
        mountOn: (el, comp) => {
            record.mounts.push({ el, comp });
            if (opts.mountFail) return Promise.resolve(null);
            return Promise.resolve({ app: { unmount() { record.unmounts.push(el); } }, vm: {}, el });
        }
    };
}

/* ============================================================
   载入 alt-queue-vue.js（隔离），可选注入 PixivVue / 共享格式化桩
============================================================ */
function loadVue(opts) {
    opts = opts || {};
    const document = makeAltDocument();
    const record = { mounts: [], unmounts: [], rafQueued: 0 };
    const stateObj = opts.state || { queue: [], stats: {} };
    const dockStateObj = opts.dockState || { speed: { value: '0', unit: 'B/s' } };
    const queueTypesStub = Object.assign({}, opts.queueTypes || {});
    const sandbox = {
        document, console: { warn() {}, log() {}, error() {} },
        Map, Set, Promise, setTimeout, clearTimeout,
        // 默认捕获 rAF 回调而不自动执行：测试经 queueVue.flush() 确定性 flush；
        // 待处理合批回调由 drainRaf() 排空。
        requestAnimationFrame: cb => { record.rafQueued++; (record.rafCallbacks = record.rafCallbacks || []).push(cb); return record.rafQueued; },
        performance: { _now: 0, now() { this._now += 17; return this._now; } },
        // 共享格式化 / 门面桩（alt-queue.js 顶层函数；此处隔离注入）。
        state: stateObj,
        dockState: dockStateObj,
        bt: (k, fb, vars) => {
            let t = fb != null ? fb : k;
            if (vars) Object.keys(vars).forEach(key => { t = t.replace('{' + key + '}', String(vars[key])); });
            return t;
        },
        abIcon: name => '<i data-icon="' + name + '"></i>',
        abToast() {},
        pct: q => (q && q.totalImages > 0) ? Math.min(100, Math.round((q.downloadedCount || 0) / q.totalImages * 100)) : 0,
        queueItemDisplayTitle: q => (q && q.title) || ('作品 ' + (q && q.id)),
        queueItemCanonicalUrl: item => item && item.canonicalUrl ? item.canonicalUrl : 'https://www.pixiv.net/artworks/' + (item && item.id),
        queueItemMessage: q => q && q.lastMessage ? q.lastMessage : '排队中',
        progressExtrasModel: q => (q && q.extras) ? [{key: 'fixture', text: q.extras}] : [],
        progressSlotsFor: () => [],
        queueProgressSnapshot: q => Object.assign({}, q),
        queueRowAct: (action, row) => { (record.rowActs = record.rowActs || []).push([action, row.id]); },
        // refreshFromState 回调（模拟真实门面回灌统计与列表）。
        updateStats: () => { record.updateStats = (record.updateStats || 0) + 1; const api = sandbox.window.PixivBatchAlt.queueVue; api.syncStats({ pending: stateObj.queue.filter(q => ['idle', 'pending', 'paused'].includes(q.status)).length, success: stateObj.queue.filter(q => q.status === 'completed').length, failed: stateObj.queue.filter(q => q.status === 'failed').length, active: stateObj.queue.filter(q => q.status === 'downloading').length, skipped: stateObj.queue.filter(q => q.status === 'skipped').length }); },
        renderQueue: () => { record.renderQueue = (record.renderQueue || 0) + 1; sandbox.window.PixivBatchAlt.queueVue.syncList(); }
    };
    sandbox.window = sandbox;
    sandbox.window.PixivBatch = { queueTypes: queueTypesStub };
    sandbox.window.PixivBatchAlt = {};
    if (opts.pixivVue !== false) sandbox.PixivVue = makePixivVue(opts.vueOpts, record);
    vm.createContext(sandbox);
    vm.runInContext(fs.readFileSync(path.resolve(__dirname, '../../main/resources/static/pixiv-batch/queue-row-sync.js'), 'utf8'), sandbox);
    const tagSource = fs.readFileSync(path.resolve(__dirname, '../../main/resources/static/pixiv-batch-alt/alt-queue.js'), 'utf8');
    vm.runInContext(tagSource.slice(tagSource.indexOf('const DOCK_STAT_CARDS = ['), tagSource.indexOf('function statCard(')), sandbox);
    vm.runInContext(tagSource.slice(tagSource.indexOf('function queueItemTags('), tagSource.indexOf('function renderQueueTags(')), sandbox);
    vm.runInContext(tagSource.slice(tagSource.indexOf('function queueRowView('), tagSource.indexOf('function queueRowTrack(')), sandbox);
    vm.runInContext(VUE_SRC, sandbox);
    return { sandbox, document, record, state: stateObj, dockState: dockStateObj,
        api: sandbox.window.PixivBatchAlt.queueVue };
}

// 把捕获的 rAF 回调一直跑到没有下一次调度为止。
function drainRaf(record) {
    let guard = 0;
    while (record.rafCallbacks && record.rafCallbacks.length) {
        if (++guard > 10000) throw new Error('rAF drain did not converge');
        const callbacks = record.rafCallbacks;
        record.rafCallbacks = [];
        callbacks.forEach(cb => cb());
    }
}

async function main() {
    /* ===== 1) Vue 成功路径：挂 2 个 app、激活、回灌 store ===== */
    {
        const st = { queue: [{ id: '1', status: 'completed' }, { id: '2', status: 'downloading' }, { id: '3', status: 'pending' }], stats: {} };
        const { api, record } = loadVue({ state: st });
        ok('1: 初始未激活', api.isActive() === false);
        const active = await api.ensure();
        drainRaf(record);   // 完成待处理合批
        ok('1: Vue 成功 → 激活', active === true && api.isActive() === true);
        ok('1: 挂载 2 个 app（.ab-dock-stats / #abQueueList）', record.mounts.length === 2);
        const targets = record.mounts.map(m => m.el.getAttribute('class') || m.el.getAttribute('id'));
        ok('1: 两个挂载点正确', targets.join() === 'ab-dock-stats,abQueueList');
        // refreshFromState 经门面回灌 + flush：store 已反映当前 state。
        const store = api.__test.dockStore();
        ok('1: 挂载后回灌统计（成功 1 / 进行中 1 / 队列 1）', store.stats.success === 1 && store.stats.active === 1 && store.stats.pending === 1);
        ok('1: 挂载后回灌列表（3 项快照）', store.rowKeys.length === 3 && store.rows.size === 3);
        ok('1: 幂等：再次 ensure 不重复挂 app', (await api.ensure()) === true && record.mounts.length === 2);
    }

    /* ===== 2) Vue 缺失路径：不挂载、未激活（门面回退命令式由集成测试覆盖） ===== */
    {
        const { api, record } = loadVue({ pixivVue: false });
        ok('2: 无 PixivVue → ensure 失败', (await api.ensure()) === false && api.isActive() === false);
        ok('2: 无 PixivVue → 不挂任何 app', record.mounts.length === 0);
    }

    /* ===== 3) Vue 运行时加载失败 / 挂载失败：收敛为未激活 ===== */
    {
        const r1 = loadVue({ vueOpts: { ensureFail: true } });
        ok('3: ensure 失败 → 未激活', (await r1.api.ensure()) === false && r1.api.isActive() === false);

        const r2 = loadVue({ vueOpts: { mountFail: true } });
        const active2 = await r2.api.ensure();
        ok('3: mountOn 全失败 → 未激活', active2 === false && r2.api.isActive() === false);
        ok('3: mountOn 失败仍尝试了挂载（2 次）但无 app 入册', r2.record.mounts.length === 2);
    }

    /* ===== 4) 高频合批：N 次 sync 一帧内只一次扇出（同 key 去重） ===== */
    {
        const st = { queue: [], stats: {} };
        const { api, record } = loadVue({ state: st });
        await api.ensure();
        const store = api.__test.dockStore();
        // 连续 5 次改 state 并 syncList：未 flush 前 store.rowKeys 不更新（仍是挂载时回灌的空快照）。
        for (let i = 0; i < 5; i++) { st.queue.push({ id: 'x' + i, status: 'pending' }); api.syncList(); }
        ok('4: flush 前未扇出（store.rowKeys 仍空）', store.rowKeys.length === 0);
        api.flush();
        ok('4: flush 后一次扇出到最新（5 项）', store.rowKeys.length === 5 && store.rows.size === 5);
        // 统计同理：连续多次 syncStats，flush 后取最后一次（且只多跑一轮 rAF 合批）。
        api.syncStats({ pending: 1, success: 0, failed: 0, active: 0, skipped: 0 });
        api.syncStats({ pending: 9, success: 1, failed: 2, active: 3, skipped: 4 });
        ok('4: flush 前统计未更新', store.stats.pending !== 9);
        api.flush();
        ok('4: 合批后立即显示真实计数，不依赖补间帧', store.stats.pending === 9 && store.stats.failed === 2);
        drainRaf(record);
        ok('4: flush 后统计取最后一次（pending=9, failed=2）', store.stats.pending === 9 && store.stats.failed === 2);
    }

    {
        const rows = ['P1', 'P2', 'P3'].map(packetId => ({packetId, kind: 'illust', id: packetId === 'P2' ? '12' : '11'}));
        const {api} = loadVue({state: {queue: rows, stats: {}}});
        await api.ensure();
        const store = api.__test.dockStore();
        const owners = () => store.rowKeys.map(key => store.rows.get(key).packetId).join(',');
        ok('合并列表保留重复作品的三个所属包', owners() === 'P1,P2,P3');
        rows[2].downloadedCount = 4;
        api.syncList(rows[2]);
        api.flush();
        ok('更新第三个包的进度不影响第一个包', store.rows.get(store.rowKeys[2]).downloadedCount === 4
            && store.rows.get(store.rowKeys[0]).downloadedCount === undefined);
        rows.reverse();
        api.syncOrder();
        api.flush();
        ok('翻转后重复作品仍归属于原包', owners() === 'P3,P2,P1');
        rows.length = 0;
        api.syncOrder();
        api.flush();
        ok('清空下载包后释放全部行', store.rows.size === 0);
    }
    /* ===== 5) 速度 sync 写 store ===== */
    {
        const { api } = loadVue({});
        await api.ensure();
        const store = api.__test.dockStore();
        api.syncSpeed('0', 'B/s'); api.flush();
        ok('5: 速度写 store', store.speed.value === '0' && store.speed.unit === 'B/s');
        api.syncSpeed('1.50', 'MB/s'); api.flush();
        ok('5: 速度单位切换写 store', store.speed.value === '1.50' && store.speed.unit === 'MB/s');
    }

    /* ===== 5b) 实时性：SSE 进度经列表同步流到作品行；百分比只在下载中显示，两条轨道始终存在 ===== */
    {
        const st = { queue: [{ id: 'a', status: 'downloading', totalImages: 3, downloadedCount: 0, title: 'T' }], stats: {} };
        const { api, state } = loadVue({ state: st });
        await api.ensure();
        api.flush();
        const row = () => renderNodes(api.__test.listComponent());
        const percent = () => row().find(n => n.props?.class === 'ab-queue-percent').children;
        const tracks = () => row().filter(n => /\bab-queue-track\b/.test(n.props?.class || ''));
        ok('5b: 初始两条轨道且总进度 0%', tracks().length === 2 && percent() === '0%'
            && tracks()[0].props['aria-valuenow'] === '0');
        state.queue[0].downloadedCount = 2;
        api.syncList(); api.flush();
        ok('5b: SSE 进度 → 行实时更新（67%）', percent() === '67%' && tracks()[0].props['aria-valuenow'] === '67');
        state.queue[0].status = 'completed';
        state.queue[0].downloadedCount = 3;
        api.syncList(); api.flush();
        ok('5b: 完成后不显示百分比，轨道仍占位', percent() === '' && tracks().length === 2
            && tracks()[0].props['aria-valuenow'] === '100');
    }

    /* ===== 6) 行身份、共享格式化与统计筛选 ===== */
    {
        const queue = [{id: 'title-check', title: '共享标题', status: 'pending'}];
        const { api, state, sandbox } = loadVue({state: {queue, stats: {}}});
        await api.ensure();
        const list = api.__test.listComponent();
        const rows = renderNodes(list);
        ok('6: CSP 禁止代码生成时仍渲染稳定队列身份', rows.some(n => n.props?.['data-queue-id'] === 'title-check' && n.key));
        ok('6: 行模型经共享 queueItemDisplayTitle 派生标题', rows.some(n => n.children === '共享标题'));
        state.queue.length = 0;
        api.syncList();
        api.flush();
        const stats = api.__test.statsComponent();
        const statNodes = renderNodes(stats);
        ok('6: 统计计数与速度节点实际生成', ['abStatPending', 'abStatSuccess', 'abStatFailed', 'abStatActive', 'abStatSkipped',
            'abStatCancelled', 'abStatPaused', 'abStatSpeed', 'abStatSpeedUnit'].every(id => statNodes.some(n => n.props?.id === id)));
        ok('6: 统计标签在渲染时本地化', statNodes.some(n => n.children === '等待中'));
        ok('6: 统计按下载包进度分段的顺序排列并带语义色调',
            statNodes.filter(n => /\bab-stat--/.test(n.props?.class || '')).map(n => n.props.class.match(/ab-stat--(\w+)/)[1]).join()
                === 'success,skipped,failed,cancelled,paused,active,pending,speed');
        // 七项计数即作品筛选：零计数且未选中时禁用，选中项用 aria-pressed 标记，点击转交 packets.filter。
        const filters = [];
        sandbox.window.PixivBatch.packets = {filter: category => filters.push(category)};
        api.syncStats({success: 0, skipped: 0, failed: 2, cancelled: 0, paused: 0, active: 0, pending: 0, filter: 'failed'});
        api.flush();
        const chips = renderNodes(stats).filter(n => n.type === 'button');
        const chip = category => chips.find(n => n.props['data-category'] === category);
        ok('6: 七个计数都是按钮', chips.length === 7);
        ok('6: 选中的类别标记按下', chip('failed').props['aria-pressed'] === 'true' && chip('completed').props['aria-pressed'] === 'false');
        ok('6: 零计数且未选中的类别禁用', chip('completed').props.disabled === true && chip('failed').props.disabled === false);
        api.syncStats({success: 0, skipped: 0, failed: 0, cancelled: 0, paused: 0, active: 0, pending: 0, filter: 'failed'});
        api.flush();
        ok('6: 已选中的类别即使计数归零也可取消', renderNodes(stats).find(n => n.props?.['data-category'] === 'failed').props.disabled === false);
        chip('failed').props.onClick();
        ok('6: 点击计数转交筛选', filters.join() === 'failed');
    }

    /* ===== 6b) 作品行操作随所属下载包空闲状态变化，点击按作品身份转交 queueRowAct ===== */
    {
        const failed = {id: 'w1', title: '失败作品', status: 'failed', rawStatus: 'failed', packetId: 'p1',
            workKey: {workType: 'illust', id: 'w1'}};
        const { api, sandbox, record } = loadVue({state: {queue: [failed], stats: {}}});
        let packet = {id: 'p1', state: 'RUNNING'};
        sandbox.window.PixivBatch.packets = {selectedPacket: () => packet, rowPacket: () => packet};
        await api.ensure();
        api.syncList(); api.flush();
        const actionsOf = () => renderNodes(api.__test.listComponent())
            .filter(n => n.props?.['data-action']).map(n => n.props['data-action']);
        ok('6b: 下载包执行中时失败行不提供重试与移除', actionsOf().length === 0);
        packet = {id: 'p1', state: 'FAILED'};
        api.syncList(); api.flush();
        ok('6b: 下载包空闲后失败行提供重试与移除', actionsOf().join() === 'retry,delete');
        const retry = renderNodes(api.__test.listComponent()).find(n => n.props?.['data-action'] === 'retry');
        ok('6b: 操作按钮带本地化名称', retry.props['aria-label'] === '重试' && retry.props.title === '重试');
        retry.props.onClick({stopPropagation() {}});
        ok('6b: 点击按作品行转交操作', record.rowActs.length === 1 && record.rowActs[0][0] === 'retry' && record.rowActs[0][1] === 'w1');
        ok('6b: 行状态图标与色调来自共享口径', renderNodes(api.__test.listComponent())
            .some(n => /ab-queue-state/.test(n.props?.class || '') && n.props['data-tone'] === 'danger'));
        failed.status = failed.rawStatus = 'paused';
        failed.failureCode = 'batch.discovery-incomplete';
        api.syncList(); api.flush();
        ok('6b: 未派发作品可以继续', actionsOf().join() === 'resume,cancel,delete');
        failed.failureCode = 'DOWNLOAD_PATH_ACTION_REQUIRED';
        api.syncList(); api.flush();
        ok('6b: 路径冲突才要求确认路径', actionsOf().join() === 'resolve,cancel,delete');
    }

    /* ===== 7) 计划任务详情岛：ensure → 异步挂载 → active → reactive 同步，连续同步不整块重建 ===== */
    {
        const { api, document } = loadVue({});
        const box = makeScheduleBox(7);
        document._registerScheduleBox(7, box);
        let readCount = 0;
        const model = { startedText: '本轮开始：12:00', statsText: '共 2 项', truncated: false, truncatedText: '', empty: false, emptyText: '', rows: [{ key: 'sched:0:pending', status: 'pending', title: '作品 1', showTranslate: false, translateText: '', statusText: '待处理' }] };
        const ctx = { boxEl: box, read: () => { readCount++; return model; } };
        // 首次 ensure：尚未挂载完成 → false（调用方命令式首屏）。
        ok('7: 首次 ensure 返回 false（异步挂载未完成）', api.ensureScheduleQueue(7, ctx) === false);
        ok('7: 首次 ensure 未激活', api.isScheduleActive(7) === false);
        await tick();
        ok('7: 异步挂载完成 → active', api.isScheduleActive(7) === true);
        ok('7: 挂载在 #abScheduleQueue-7 上', document.contains(box));
        // 再 ensure（同 box）：active → true。
        ok('7: 稳态 ensure 返回 true', api.ensureScheduleQueue(7, ctx) === true);
        const entry = api.__test.schedEntry(7);
        const baseReads = readCount;
        // 连续 8 条同步：合批后只 read 一次，且绝不整块重写 box。
        for (let i = 0; i < 8; i++) api.syncScheduleQueue(7);
        ok('7: flush 前未扇出', readCount === baseReads);
        api.flush();
        ok('7: 8 条同步合并为一次 read（不整块重建）', readCount === baseReads + 1);
        ok('7: store 反映 read 模型（startedText / statsText / 1 行）', entry.store.startedText === '本轮开始：12:00' && entry.store.statsText === '共 2 项' && entry.store.rows.length === 1);
    }

    /* ===== 8) 计划详情组件契约：四段结构镜像 renderScheduleQueue ===== */
    {
        const { api, document } = loadVue({});
        const box = makeScheduleBox(8);
        document._registerScheduleBox(8, box);
        api.ensureScheduleQueue(8, { boxEl: box, read: () => ({ startedText: 's', statsText: 't', truncated: false, truncatedText: '', empty: false, emptyText: '', rows: [] }) });
        await tick();
        const entry = api.__test.schedEntry(8);
        const comp = api.__test.schedComponent(entry);
        entry.store.rows = [{id: 'r1', kind: 'illust', status: 'pending', title: '作品', lastMessage: '翻译'}];
        entry.store.truncated = true;
        entry.store.truncatedText = '截断提示';
        let nodes = renderNodes(comp);
        ok('8: 计划队列保留稳定身份与状态', nodes.some(n => n.props['data-queue-id'] === 'r1' && n.props['data-status'] === 'pending'));
        ok('8: 渲染共享队列行和截断提示', nodes.some(n => n.children === '翻译') && nodes.some(n => n.children === '截断提示'));
        ok('8: 计划行不暴露手动队列操作', !nodes.some(n => n.type === 'button'));
        entry.store.empty = true;
        entry.store.emptyText = '空队列';
        nodes = renderNodes(comp);
        ok('8: 空队列移除旧行并显示提示', !nodes.some(n => n.props['data-queue-id'] === 'r1') && nodes.some(n => n.children === '空队列'));

    }

    /* ===== 9) box 被替换（detached）→ 探测失效 → 重挂；折叠 / 下线卸载 ===== */
    {
        const { api, document } = loadVue({});
        const first = makeScheduleBox(9);
        document._registerScheduleBox(9, first);
        api.ensureScheduleQueue(9, { boxEl: first, read: () => ({ startedText: 's', statsText: 't', truncated: false, truncatedText: '', empty: false, emptyText: '', rows: [{ key: 'sched:0:downloaded', status: 'downloaded', title: '作品 1', showTranslate: false, translateText: '', statusText: '已下载' }] }) });
        await tick();
        ok('9: 初次挂载激活', api.isScheduleActive(9) === true);
        // 模拟列表重建：旧 box 脱离文档、换新 box。
        first.__detached = true;
        ok('9: 旧 box 脱离 → isScheduleActive 失效', api.isScheduleActive(9) === false);
        const second = makeScheduleBox(9);
        document._registerScheduleBox(9, second);
        ok('9: 新 box ensure → 这一拍未激活（重挂中）', api.ensureScheduleQueue(9, { boxEl: second, read: () => ({ startedText: 's', statsText: 't', truncated: false, truncatedText: '', empty: false, emptyText: '', rows: [] }) }) === false);
        await tick();
        ok('9: 重挂到新 box 后激活', api.isScheduleActive(9) === true);
        const entry = api.__test.schedEntry(9);
        ok('9: 重挂宿主切到新 box', entry.boxEl === second);
        // 卸载：折叠 / 下线。
        api.unmountScheduleQueue(9);
        ok('9: 卸载后不再激活、entry 清除', api.isScheduleActive(9) === false && api.__test.schedEntry(9) === undefined);
    }

    /* ===== 10) 计划岛：Vue 缺失 / 挂载失败 → ensure 返回 false（调用方命令式回退） ===== */
    {
        const noVue = loadVue({ pixivVue: false });
        ok('10: 无 PixivVue → ensure=false', noVue.api.ensureScheduleQueue(1, { boxEl: makeScheduleBox(1), read: () => ({ startedText: '', statsText: '', truncated: false, truncatedText: '', empty: true, emptyText: '', rows: [] }) }) === false);
        const failVue = loadVue({ vueOpts: { ensureFail: true } });
        const box = makeScheduleBox(2);
        const ctx = { boxEl: box, read: () => ({ startedText: '', statsText: '', truncated: false, truncatedText: '', empty: true, emptyText: '', rows: [] }) };
        failVue.api.ensureScheduleQueue(2, ctx);
        await tick();
        ok('10: 运行时加载失败 → 永不激活', failVue.api.isScheduleActive(2) === false);
        ok('10: 失败后再 ensure 仍 false（永久命令式回退）', failVue.api.ensureScheduleQueue(2, ctx) === false);
    }

    /* ===== 11) 计划详情展示模型派生（alt-schedule.js scheduleQueueDetailModel）：与命令式同口径 ===== */
    {
        const doc = makeAltDocument();
        const sandbox = {
            document: doc, console: { warn() {}, log() {}, error() {} },
            Map, Set, Promise, setTimeout, clearTimeout,
            bt: (k, fb, vars) => {
                if (k === 'schedule.foo') return '机器码原因';
                let t = fb != null ? fb : k;
                if (vars) Object.keys(vars).forEach(key => { t = t.replace('{' + key + '}', String(vars[key])); });
                return t;
            },
            fmtScheduleTime: ms => ms ? '12:00' : '—',
            queueProgressSnapshot: item => ({...item}),
            altQueueTypes: () => ({queueKey: (type, id) => type + ':' + id}),
            queueItemRow: (item, options) => ({outerHTML: `${item.title}|${item.lastMessage || ''}|${options.readOnly}`})
        };
        sandbox.window = sandbox;
        sandbox.window.PixivBatchAlt = { schedule: {} };
        vm.createContext(sandbox);
        vm.runInContext(SCHEDULE_SRC, sandbox);
        const model = sandbox.scheduleQueueDetailModel({
            startedTime: 123456,
            total: 3,
            truncated: true,
            items: [
                { id: 'a', kind: 'image', title: 'A', status: 'completed' },
                { id: 'b', kind: 'image', title: '', status: 'failed', failureCode: 'schedule.foo' },
                { id: 'c', kind: 'text', title: 'C', status: 'completed' }
            ]
        });
        ok('11: 模型派生 started/stats 文案', typeof model.startedText === 'string' && model.startedText.length > 0 && model.statsText.includes('成功: 2') && model.statsText.includes('失败: 1'));
        ok('11: truncated 提示派生', model.truncated === true && model.truncatedText.includes('3'));
        ok('11: 空标题回退占位文案', model.rows[1].title === '（暂无标题信息）');
        ok('11: 失败机器码在共享队列渲染前本地化', model.rows[1].lastMessage === '机器码原因');
        ok('11: 计划队列保留作品身份，不生成 HTML', model.rows[2].kind === 'text' && model.rows[2].id === 'c'
            && model.rows.every(row => !Object.hasOwn(row, 'html')));
        const emptyModel = sandbox.scheduleQueueDetailModel({});
        ok('11: 空数据 → empty 行', emptyModel.empty === true && emptyModel.rows.length === 0);
    }

    console.log(`\nalt-queue-vue.test.js: ${passed} assertions passed ✓`);
}

main().catch(err => { console.error('TEST FAILED:', err && err.stack ? err.stack : err); process.exit(1); });
