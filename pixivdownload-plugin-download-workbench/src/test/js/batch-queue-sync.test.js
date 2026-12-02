'use strict';
/*
 * batch-queue.js 队列变更后预览同步的运行态测试。
 *
 * 清除队列 / 移除单项 / 入队后，四个模式预览网格（快捷获取 / User / Search / 系列）
 * 的「✓ 在队列中」标记应与最新 state.queue 对齐。
 *
 * 无浏览器 / 无 jsdom：在 Node 的 vm 沙箱里加载**真实**的 batch-queue 职责模块，用四个 sync 函数 spy + 最小
 * 宿主桩驱动**真实**的 syncAllResultsQueueState / addItemsToQueue / removeFromQueue，断言四个模式预览
 * 同步都被回调。stopAndClear 同样调用聚合函数，其断言由此一并覆盖。
 *
 * 运行： node src/test/js/batch-queue-sync.test.js
 */
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const assert = require('assert');

const STATIC = path.join(__dirname, '..', '..', 'main', 'resources', 'static', 'pixiv-batch');
const QUEUE_SOURCE = [
    'packet-queue.js', 'queue-display.js', 'batch-queue-model.js', 'batch-queue-actions.js', 'download-speed.js', 'batch-queue-view.js', 'batch-queue.js'
].map(file => fs.readFileSync(path.join(STATIC, file), 'utf8')).join('\n');

// 在沙箱里加载真实 batch-queue 职责模块，返回 facade + 四个 sync 的调用计数器。
function load() {
    const calls = {search: 0, series: 0, user: 0, quick: 0, workers: 0, statuses: []};
    const sandbox = {
        window: {addEventListener() {}, PixivBatch: {}},
        state: {queue: [], isRunning: false},
        // —— 四个模式预览同步函数 spy（本测试的断言对象，均非 batch-queue.js 自身定义，故桩不被遮蔽）——
        syncSearchResultsQueueState: () => { calls.search++; },
        syncSeriesResultsQueueState: () => { calls.series++; },
        syncUserResultsQueueState: () => { calls.user++; },
        syncQuickQueueState: () => { calls.quick++; },
        // —— batch-queue.js 调用期引用的外部宿主桩 ——
        normalizeAuthorId: v => v,
        ensureWorkers: () => { calls.workers++; },
        updateAdminPackButton: () => {},
        setStatus: (message, tone) => { calls.statuses.push({message, tone}); },
        SINGLE_IMPORT_MODE: 'single-import',
        SINGLE_IMPORT_NOVEL_SOURCE: 'single-import-novel',
        QUICK_FETCH_MODE: 'quick-fetch',
        bt(key, fallback, args) {
            const messages = {
                'demo:source.pixiv': 'Pixiv',
                'demo:source.douyin': '抖音',
                'queue.source.search': 'Search',
                'queue.source.series': 'Series',
                'queue.source.quick-fetch': 'Quick',
                'queue.source.import': 'Import',
                'queue.source.schedule': 'Schedule',
                'queue.unknown': 'Unknown'
            };
            let value = messages[key] || fallback || key;
            Object.entries(args || {}).forEach(([name, replacement]) => {
                value = value.replace('{' + name + '}', String(replacement));
            });
            return value;
        },
        esc: value => String(value == null ? '' : value)
            .replace(/&/g, '&amp;').replace(/</g, '&lt;')
            .replace(/>/g, '&gt;').replace(/"/g, '&quot;'),
        document: {getElementById: () => ({textContent: '', innerHTML: ''})},
        console: {warn() {}, log() {}, error() {}}
    };
    vm.createContext(sandbox);
    vm.runInContext(QUEUE_SOURCE, sandbox);
    // 中和与本测试正交的 DOM 渲染 / 持久化内部函数（自由变量在调用期动态解析，覆盖全局绑定后即生效）。
    sandbox.updateStats = () => {};
    sandbox.saveQueue = () => {};
    sandbox.renderQueue = () => {};
    return {sandbox, calls, queue: sandbox.window.PixivBatch.queue};
}

let passed = 0;
function ok(label, cond) { assert.ok(cond, label); passed++; }
const resetCalls = c => { c.search = c.series = c.user = c.quick = c.workers = 0; };
const allFour = c => c.search === 1 && c.series === 1 && c.user === 1 && c.quick === 1;
const noneFired = c => c.search === 0 && c.series === 0 && c.user === 0 && c.quick === 0;
function relationMergeBehavior(reasons) {
    return {
        mergeQueueTypeData(current, incoming, context) {
            reasons.push(context.reason);
            const currentValues = current && Array.isArray(current.values) ? current.values : [];
            const incomingValues = incoming && Array.isArray(incoming.values) ? incoming.values : [];
            const values = currentValues.slice();
            let keepExisting = false;
            incomingValues.forEach(value => {
                if (values.includes(value)) return;
                values.push(value);
                keepExisting = true;
            });
            return {typeData: {values}, keepExisting, reprocessExisting: keepExisting};
        }
    };
}

(async function () {

// ===== 1) facade 暴露 syncAllResultsQueueState =====
{
    const {queue} = load();
    ok('1: facade 暴露 syncAllResultsQueueState', typeof queue.syncAllResultsQueueState === 'function');
}

// ===== 2) syncAllResultsQueueState() 一次性回调四个模式预览同步 =====
{
    const {queue, calls} = load();
    queue.syncAllResultsQueueState();
    ok('2: 四个 sync 各被回调一次', allFour(calls));
}

// The backend receipt controls the UI. Page refresh dispatches all four preview syncs.
{
    const {queue,sandbox} = load();
    const receipts = [];
    sandbox.window.PixivBatch.packets = {enqueue(items) { receipts.push(items); return Promise.resolve(items.length); }};
    for (const input of ['a','b']) {
        const count = await queue.addItemsToQueue(['demo-1'],[{kind:'demo',typeData:{input}}],'search');
        ok('repeated enqueue creates distinct submissions', count === 1);
    }
    ok('the projected queue is untouched until the server responds', !sandbox.state.queue.length
        && receipts.length === 2 && receipts[0][0].typeData.input === 'a' && receipts[1][0].typeData.input === 'b');
}
// ===== 7) 持久化恢复会归一化首项并合并同 id 的残留重复项 =====
{
    const {sandbox, queue} = load();
    const reasons = [];
    const behavior = relationMergeBehavior(reasons);
    sandbox.window.PixivBatch.queueTypes = {get: type => type === 'demo' ? behavior : null};
    const restored = queue.dedupeQueueItems([
        {id: 'demo-1', kind: 'demo', typeData: {values: ['source-a']}},
        {id: 'demo-1', kind: 'demo', typeData: {values: ['source-b']}},
        {id: 'demo-2', kind: 'demo', typeData: {values: ['source-c']}}
    ]);
    ok('7: 恢复后仍按队列 id 去重', restored.length === 2);
    ok('7: 恢复路径保留重复项携带的类型关系', restored[0].typeData.values.join(',') === 'source-a,source-b');
    ok('7: 恢复调用中性 hook', reasons.length === 3 && reasons.every(reason => reason === 'restore'));
}

// ===== 10) 混合队列导出使用类型 canonicalUrl，未贡献 hook 的 Pixiv 保持旧 URL =====
{
    const {sandbox, queue} = load();
    sandbox.window.PixivBatch.queueTypes = {
        get(type) {
            if (type === 'demo') return {
                canonicalUrl(item) { return item.typeData.input || item.typeData.url; }
            };
            if (type === 'novel') return {
                canonicalUrl(item) {
                    return `https://www.pixiv.net/novel/show.php?id=${item.novelId}`;
                }
            };
            return null;
        }
    };
    const lines = queue.buildQueueExportLines([
        {id: 'demo-input', kind: 'demo', title: 'Input', typeData: {input: 'https://example.test/input'}},
        {id: 'demo-url', kind: 'demo', title: 'URL', typeData: {url: 'https://example.test/url'}},
        {id: 'n2468', novelId: '2468', kind: 'novel', title: 'Novel'},
        {id: '12345', kind: 'illust', title: 'Pixiv'},
        {id: 'inactive', kind: 'inactive-plugin', title: 'Unavailable'}
    ]);
    ok('10: 类型 hook 的 input/url 进入实际导出行', lines[0] === 'https://example.test/input | Input'
        && lines[1] === 'https://example.test/url | URL');
    ok('10: 小说类型 hook 生成可重新导入的 Pixiv 小说链接',
        lines[2] === 'https://www.pixiv.net/novel/show.php?id=2468 | Novel');
    ok('10: 未贡献 hook 的 Pixiv 导出 URL 逐字保持旧格式',
        lines[3] === 'https://www.pixiv.net/artworks/12345 | Pixiv');
    ok('10: 未启用的非 Pixiv 类型不会伪装成 Pixiv URL',
        lines[4] === ' | Unavailable' && !lines[4].includes('pixiv.net'));
}

// ===== 11) 队列标签固定按数据来源、模式、年龄、插件贡献顺序渲染并转义 =====
{
    const {sandbox, queue, calls} = load();
    sandbox.window.PixivBatch.queueTypes = {
        get() { return null; },
        dataSourceForType(kind) {
            return kind === 'douyin'
                ? {id: 'douyin', displayNamespace: 'demo', displayI18nKey: 'source.douyin'}
                : {id: 'pixiv', displayNamespace: 'demo', displayI18nKey: 'source.pixiv'};
        },
        queueTags() {
            return [
                {id: 'media.ugoira', label: '<动图>'},
                {id: 'origin.collection', label: '珍藏集'}
            ];
        },
        queueLiveStatus(item) {
            if (item.id === 'status-safe') {
                return {
                    label: '<Owner status>',
                    message: '<img src=x onerror=alert(1)>',
                    tone: 'error'
                };
            }
            if (item.id === 'status-tone') {
                return {label: 'Owner', message: 'Unsafe', tone: 'url(javascript:alert(1))'};
            }
            return null;
        }
    };
    const html = queue.buildQueueItemHtml({
        id: '777', kind: 'illust', title: '<Title>', status: 'idle',
        source: 'search-douyin', xRestrict: 1
    });
    const sourceIndex = html.indexOf('data-source-id="pixiv">Pixiv');
    const modeIndex = html.indexOf('>Search</span>');
    const ratingIndex = html.indexOf('>R-18</span>');
    const pluginIndex = html.indexOf('data-queue-tag-id="media.ugoira"');
    ok('11: 标签顺序为数据来源、取得模式、年龄分级、插件标签',
        sourceIndex >= 0 && sourceIndex < modeIndex && modeIndex < ratingIndex
        && ratingIndex < pluginIndex);
    ok('11: 标题与插件标签仅按文本输出并完成 HTML 转义',
        html.includes('&lt;Title&gt;') && html.includes('&lt;动图&gt;')
        && !html.includes('<Title>') && !html.includes('><动图><'));

    const douyinSchedule = queue.buildQueueItemHtml({
        id: 'd1', kind: 'douyin', title: 'Scheduled', status: 'idle',
        source: 'schedule-douyin', xRestrict: null
    });
    const douyinSeries = queue.buildQueueItemHtml({
        id: 'd2', kind: 'douyin', title: 'Series', status: 'idle',
        source: 'series-douyin', xRestrict: 0
    });
    ok('11: 带类型后缀的计划与系列来源不会再误标为导入',
        douyinSchedule.includes('data-source-id="douyin">抖音')
        && douyinSchedule.includes('>Schedule</span>')
        && !douyinSchedule.includes('>Import</span>')
        && douyinSeries.includes('>Series</span>'));

    const liveStatusHtml = queue.buildQueueItemHtml({
        id: 'status-safe', kind: 'third-party', title: 'Status', status: 'idle',
        liveStatus: {phase: 'PRIVATE'}
    });
    ok('11: 共享队列只渲染 owner 贡献的通用实时状态并对标签、消息再次转义',
        liveStatusHtml.includes('class="q-live-status"')
        && liveStatusHtml.includes('&lt;Owner status&gt;')
        && liveStatusHtml.includes('&lt;img src=x onerror=alert(1)&gt;')
        && !liveStatusHtml.includes('<Owner status>')
        && !liveStatusHtml.includes('<img src=x onerror=alert(1)>')
        && !liveStatusHtml.includes('q-translate'));
    const unsafeToneHtml = queue.buildQueueItemHtml({
        id: 'status-tone', kind: 'third-party', title: 'Unsafe', status: 'idle',
        liveStatus: {phase: 'PRIVATE'}
    });
    ok('11: 共享渲染器拒绝固定 tone 白名单外的样式注入',
        !unsafeToneHtml.includes('class="q-live-status"')
        && !unsafeToneHtml.includes('javascript:alert'));

    for (const queueLiveStatus of [() => null, () => { throw new Error('unavailable'); }]) {
        sandbox.window.PixivBatch.queueTypes.queueLiveStatus = queueLiveStatus;
        const withoutOwner = queue.buildQueueItemHtml({
            id: 'n42', kind: 'novel', status: 'downloading',
            translatePhase: 'TRANSLATING', liveStatus: {phase: 'TRANSLATING', message: 'private status'}
        });
        ok('11: 贡献缺席或失败时不解释缓存的私有阶段',
            !withoutOwner.includes('q-live-status') && !withoutOwner.includes('q-translate')
            && !withoutOwner.includes('private status') && !withoutOwner.includes('TRANSLATING'));
    }
}

{
    const {queue} = load();
    ok('download types cannot patch the persisted queue from the browser', queue.commitQueueItemPatch === undefined);
}
// ===== 13) 队列卡片动态翻译 statusMessageKey，并按 canonicalUrl / Pixiv fallback 决定链接 =====
{
    const {sandbox, queue} = load();
    sandbox.window.PixivBatch.queueTypes = {get() { return null; }, queueTags() { return []; }};
    const failed = {
        id: 'demo-link', kind: 'demo', title: 'Demo', status: 'failed',
        canonicalUrl: 'https://example.invalid/work/demo-link',
        statusMessageKey: 'example-download:error.queue',
        lastMessage: 'stale baked English',
        lastMessageParts: [{text: 'stale baked part', tone: 'error'}]
    };
    sandbox.bt = (key, fallback) => key === 'example-download:error.queue'
        ? 'Current English error' : (fallback || key);
    const english = queue.buildQueueItemHtml(failed);
    sandbox.bt = (key, fallback) => key === 'example-download:error.queue'
        ? '当前中文错误' : (fallback || key);
    const chinese = queue.buildQueueItemHtml(failed);
    ok('13: statusMessageKey 每次渲染按当前语言解析且优先于旧 lastMessage',
        english.includes('Current English error') && !english.includes('stale baked English')
        && !english.includes('stale baked part')
        && chinese.includes('当前中文错误') && !chinese.includes('Current English error'));
    ok('13: 非 Pixiv 类型卡片使用其 canonicalUrl',
        chinese.includes('href="https://example.invalid/work/demo-link"'));

    const novel = queue.buildQueueItemHtml({
        id: 'n2468', novelId: '2468', kind: 'novel', title: 'Novel', status: 'idle'
    });
    const illust = queue.buildQueueItemHtml({id: '1357', kind: 'illust', title: 'Illust', status: 'idle'});
    const unavailable = queue.buildQueueItemHtml({
        id: 'opaque', kind: 'inactive-plugin', title: 'Inactive', status: 'idle'
    });
    ok('13: 小说无 canonicalUrl 时保留 show.php fallback',
        novel.includes('href="https://www.pixiv.net/novel/show.php?id=2468"'));
    ok('13: Pixiv 插画无 canonicalUrl 时保留 artworks fallback',
        illust.includes('href="https://www.pixiv.net/artworks/1357"'));
    ok('13: 非 Pixiv 类型无 canonicalUrl 时不渲染伪链接',
        !unavailable.includes('<a href=') && !unavailable.includes('pixiv.net'));
}

// ===== 14) 下载中队列项仅在活动类型声明 cancel 且携稳定 workKey 时显示委托取消动作 =====
{
    const {sandbox, queue, calls} = load();
    sandbox.window.PixivBatch.queueTypes = {
        get() { return null; },
        queueTags() { return []; },
        canCancel(item) { return item && item.cancelWorkKey === 'raw/work-key'; }
    };
    const cancellable = queue.buildQueueItemHtml({
        id: 'demo:display-id', kind: 'demo', title: 'Running', status: 'downloading',
        cancelWorkKey: 'raw/work-key'
    });
    const unavailable = queue.buildQueueItemHtml({
        id: 'demo:display-id-2', kind: 'demo', title: 'Inactive', status: 'downloading'
    });
    ok('14: 可取消下载中行只携展示 id 定位属性，实际 raw key 留在队列模型交 bridge 读取',
        cancellable.includes('data-queue-cancel-id="demo:display-id"')
        && !cancellable.includes('raw/work-key'));
    ok('14: 类型失活或缺少 raw workKey 时不渲染取消动作',
        !unavailable.includes('data-queue-cancel-id'));
    ok('14: 新取消动作使用委托事件而不新增 inline onclick',
        !/data-queue-cancel-id=[^>]+onclick=/.test(cancellable)
        && typeof queue.bindQueueActions === 'function'
        && typeof queue.requestQueueItemCancel === 'function');

    const item = {
        id: 'demo:display-id', kind: 'demo', title: 'Running', status: 'downloading',
        cancelWorkKey: 'raw/work-key'
    };
    sandbox.state.queue = [item];
    let cancelledItem = null;
    sandbox.window.PixivBatch.packets = {command: async (action, row) => { cancelledItem = row; return action === 'cancel'; }};
    sandbox.window.PixivBatch.queueTypes = {
        canCancel() { return true; },
        async cancel(candidate) { cancelledItem = candidate; }
    };
    let clickHandler = null;
    const root = {
        addEventListener(type, handler) {
            if (type === 'click') clickHandler = handler;
        }
    };
    const button = {
        closest(selector) { return selector === '[data-queue-cancel-id]' ? this : null; },
        getAttribute(name) { return name === 'data-queue-cancel-id' ? item.id : null; }
    };
    ok('14: 队列动作根节点只绑定一次委托 click',
        queue.bindQueueActions(root) === true && queue.bindQueueActions(root) === false
        && typeof clickHandler === 'function');
    clickHandler({target: button, preventDefault() {}, stopPropagation() {}});
    await new Promise(resolve => setImmediate(resolve));
    ok('14: 委托点击把真实队列 item 交给 queueTypes.cancel，由 bridge 读取 raw key',
        cancelledItem === item && cancelledItem.cancelWorkKey === 'raw/work-key');
    ok('the receipt leaves row status authoritative', !Object.hasOwn(item, 'cancelRequested')
        && item.status === 'downloading');

}

// ===== 15) 不透明作品 id / 小说 id / 行键只能作为转义文本或编码 URL 输出 =====
{
    const {sandbox, queue} = load();
    sandbox.window.PixivBatch.queueTypes = {
        get() { return null; },
        queueTags() { return []; }
    };
    const opaqueId = ' <img src=x onerror=alert(1)>" / ';
    const illustHtml = queue.buildQueueItemHtml({
        id: opaqueId, kind: 'illust', title: 'Unsafe id', status: 'idle'
    }, {removable: true, queueKey: opaqueId});
    const novelHtml = queue.buildQueueItemHtml({
        id: 'n' + opaqueId, novelId: opaqueId, kind: 'novel', title: 'Unsafe novel id', status: 'idle'
    }, {removable: true, queueKey: opaqueId});
    const currentHtml = sandbox.formatCurrentCardHtml({
        id: opaqueId, title: 'Unsafe current id', status: 'idle'
    });

    ok('15: 不透明 id 与复合行键进入 HTML 属性或文本前完成转义',
        illustHtml.includes('data-queue-key=" &lt;img')
        && illustHtml.includes('data-queue-remove-id=" &lt;img')
        && illustHtml.includes('ID:  &lt;img')
        && currentHtml.includes('ID:  &lt;img')
        && !illustHtml.includes('<img')
        && !currentHtml.includes('<img'));
    ok('15: 小说展示 id 完成转义且 canonical fallback 只使用 URL 编码值',
        novelHtml.includes('ID:  &lt;img')
        && novelHtml.includes('show.php?id=' + encodeURIComponent(opaqueId))
        && !novelHtml.includes('<img'));

    sandbox.state.queue = [{id: opaqueId, kind: 'illust', status: 'idle'}];
    let clickHandler = null;
    const root = {
        addEventListener(type, handler) {
            if (type === 'click') clickHandler = handler;
        }
    };
    const removeButton = {
        closest(selector) { return selector === '[data-queue-remove-id]' ? this : null; },
        getAttribute(name) { return name === 'data-queue-remove-id' ? opaqueId : null; }
    };
    queue.bindQueueActions(root);
    let removed;
    sandbox.window.PixivBatch.packets = {command: async (action, row) => { removed = [action, row.id]; return true; }};
    clickHandler({target: removeButton, preventDefault() {}, stopPropagation() {}});
    ok('opaque IDs reach removal without HTML interpretation', removed[0] === 'delete' && removed[1] === opaqueId);
}

// 下载完成后的收藏结果按状态决定标签、原因与色调，未知状态保留诊断。
{
    const {sandbox, queue} = load();
    sandbox.bt = key => key;
    sandbox.punct = key => key === 'colon' ? ': ' : ' | ';
    for (const [status, label, color, withReason] of [
        ['SUCCESS', 'success', 'var(--brand)', false],
        ['exists', 'exists', 'var(--brand)', false],
        ['failed', 'failed', 'var(--danger-bg)', true],
        ['skipped', 'skipped', 'var(--danger-bg)', true],
        ['unrecognized', 'unknown', 'var(--warning-accent)', true]
    ]) {
        for (const message of ['', '<reason>']) {
            const html = queue.renderQueueMessageHtml({
                status: 'completed', statusMessageKey: 'batch:queue.message.completed-images',
                bookmarkResult: {status, message}
            }, 'done');
            const expected = 'queue.outcome.pixiv-bookmark.' + label
                + (withReason && message ? ': &lt;reason&gt;' : '');
            ok('收藏结果保留状态标签、色调及条件原因：' + status + '/' + message,
                html.includes(`color:${color};font-weight:bold;">${expected}</span>`)
                && html.includes('&lt;reason&gt;') === Boolean(withReason && message));
        }
    }
}

console.log(`\nbatch-queue-sync.test.js: ${passed} assertions passed ✓`);
})().catch(error => {
    console.error('TEST FAILED:', error && error.stack ? error.stack : error);
    process.exit(1);
});
