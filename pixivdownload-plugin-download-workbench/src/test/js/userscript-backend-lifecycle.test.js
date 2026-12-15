'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {MiniElement} = require('./workbench-test-dom');

const root = path.resolve(__dirname, '../../../..');
const singleSource = fs.readFileSync(path.join(root, 'Pixiv 单作品图片下载器(Java后端版).user.js'), 'utf8');
const flush = () => new Promise(resolve => setImmediate(resolve));
const {batchFiles, packetHarness, packetId, entry} = require('./userscript-packet-fixture');

test('单作品面板重建后，旧后端查询不能覆盖当前状态', async () => {
    const pending = [], document = {};
    document.createElement = tag => {
        const node = new MiniElement(tag, document);
        node.remove = () => node.parentNode?.removeChild(node);
        Object.defineProperty(node, 'isConnected', {get: () => document.body.contains(node)});
        return node;
    };
    document.body = document.createElement('body');
    document.getElementById = id => document.body.querySelector('#' + id);
    const context = vm.createContext({
        document, serverBase: 'http://localhost:8101',
        getPageTarget: () => ({kind: 'illust', id: '123'}),
        GM_getValue: (_key, fallback) => fallback,
        t: key => key,
        KEY_SKIP_HISTORY: 'history', KEY_VERIFY_HISTORY_FILES: 'verify',
        KEY_BOOKMARK_AFTER_DL: 'bookmark', KEY_REDOWNLOAD_DELETED: 'deleted', KEY_NOVEL_FORMAT: 'format',
        VERIFY_HISTORY_FILES_TOOLTIP: 'verify',
        downloadImages() {}, buildLangSwitcher: () => document.createElement('select'),
        mountUserscriptDownloadOptions() {}, applySinglePanelCollapsed() {},
        checkBackendStatus: () => new Promise(resolve => pending.push(resolve))
    });
    vm.runInContext(singleSource.slice(singleSource.indexOf('    function createDownloadUI()'),
        singleSource.indexOf('    function applySinglePanelCollapsed()')), context);
    context.createDownloadUI();
    context.createDownloadUI();
    pending[1](true);
    await flush();
    const status = document.getElementById('backend-status');
    assert.equal(status.textContent, 'single.backend.available');
    pending[0](false);
    await flush();
    assert.equal(status.textContent, 'single.backend.available');
    context.createDownloadUI();
    context.serverBase = 'http://localhost:8102';
    pending[2](true);
    await flush();
    assert.equal(document.getElementById('backend-status').textContent, 'single.backend.checking');
});

test('单作品脚本的插画和小说请求使用单作品目录模式', async () => {
    const requests = [];
    const context = vm.createContext({
        URL, console, serverBase: 'http://localhost:8101',
        getBackendURL: () => 'http://localhost:8101/api/download/pixiv',
        getNovelId: () => '42', checkBackendStatus: async () => true,
        getNovelMeta: async () => ({fetchToken: 'fetch-ticket'}),
        KEY_SKIP_HISTORY: 'history', KEY_NOVEL_FORMAT: 'format', KEY_BOOKMARK_AFTER_DL: 'bookmark',
        GM_getValue: (_key, fallback) => fallback,
        GM_xmlhttpRequest: request => requests.push(request),
        UserscriptDownloadOptions: {matches: () => true, other: async () => ({}), text: key => key},
        createDownloadUI() {}, alert() {}, t: key => key
    });
    vm.runInContext(singleSource.slice(singleSource.indexOf('    async function sendDownloadRequest('),
        singleSource.indexOf('    // 检查后端服务状态', singleSource.indexOf('    async function sendDownloadRequest('))), context);
    vm.runInContext(singleSource.slice(singleSource.indexOf('    async function downloadNovel()'),
        singleSource.indexOf('    async function getImageUrls(')), context);
    for (const operation of [
        () => context.sendDownloadRequest(42, 'test', ['https://i.pximg.net/test.jpg'], {}),
        () => context.downloadNovel()
    ]) {
        const run = operation();
        await flush();
        const request = requests.at(-1);
        assert.equal(JSON.parse(request.data).other.acquisitionMode, 'single-import');
        request.onload({status: 200, responseText: '{"success":true,"alreadyDownloaded":true}'});
        await run;
    }
    assert.equal(requests.length, 2);
});

test('单作品小说下载拒绝损坏响应，且不显示提交成功', async () => {
    for (const [status, responseText, outcome] of [
        [500, 'null', 'failed'], [429, 'null', 'failed'],
        [200, '<html>error</html>', 'failed'], [200, '[]', 'failed'],
        [200, 'null', 'failed'], [200, '{"message":"queued"}', 'success'],
        [401, 'null', 'unauthorized'], [429, '{"message":"queue full"}', 'failed']
    ]) {
        const requests = [], alerts = [];
        const errors = [];
        let settled = false, unauthorized = false, rebuilt = false;
        const context = vm.createContext({
            URL, serverBase: 'http://localhost:8101',
            getNovelId: () => '123', checkBackendStatus: async () => true,
            getNovelMeta: async () => ({}),
            GM_getValue: (_key, fallback) => fallback,
            GM_xmlhttpRequest: request => requests.push(request),
            KEY_SKIP_HISTORY: 'history', KEY_NOVEL_FORMAT: 'format', KEY_BOOKMARK_AFTER_DL: 'bookmark',
            UserscriptDownloadOptions: {matches: () => true, other: async () => ({}), text: key => key},
            t: key => key, alert: message => alerts.push(message), console: {warn() {}, error: (...args) => errors.push(args)},
            handleUnauthorized: () => { unauthorized = true; },
            createDownloadUI: () => { rebuilt = true; }
        });
        vm.runInContext(singleSource.slice(singleSource.indexOf('    async function downloadNovel()'),
            singleSource.indexOf('    // 获取图片URL')), context);
        const operation = context.downloadNovel().finally(() => { settled = true; });
        await flush();
        assert.equal(requests.length, 1);
        assert.doesNotThrow(() => requests[0].onload({status, responseText}));
        await flush();
        assert.equal(settled, true, '响应回调不得遗留未结算的下载请求');
        await operation;
        assert.deepEqual(errors, outcome === 'success' ? [] :
            [['%s download failed: workId=%s reason=%s', 'Novel', '123', status >= 400 ? 'http-' + status : 'response-rejected']]);
        assert.equal(rebuilt, outcome === 'success');
        assert.equal(alerts.includes('single.alert.download-submitted'), outcome === 'success');
        assert.equal(alerts.includes('single.alert.download-failed'), ['failed', 'unauthorized'].includes(outcome));
        assert.equal(unauthorized, outcome === 'unauthorized');
    }
});

test('单作品插画按 HTTP 状态处理登录失败，并保留成功和限流响应', async () => {
    for (const [status, responseText, outcome] of [
        [401, '<html>login</html>', 'unauthorized'], [200, 'null', 'failed'],
        [200, '{"success":true}', 'success'], [429, '{"message":"queue full"}', 'failed']
    ]) {
        let request, unauthorized = false;
        const context = vm.createContext({
            URL, getBackendURL: () => 'http://localhost:8101/api/download/pixiv',
            UserscriptDownloadOptions: {other: async () => ({}), text: key => key},
            GM_xmlhttpRequest: options => { request = options; },
            handleUnauthorized: () => { unauthorized = true; }, t: key => key
        });
        vm.runInContext(singleSource.slice(singleSource.indexOf('    async function sendDownloadRequest('),
            singleSource.indexOf('    // 检查后端服务状态')), context);
        const result = context.sendDownloadRequest('123', 'title', [], {}).then(
            () => 'success', () => 'failed');
        await flush();
        assert.equal(request.headers.Origin, 'http://localhost:8101');
        request.onload({status, responseText});
        const actual = await result;
        assert.equal(unauthorized ? 'unauthorized' : actual, outcome);
    }
});

for (const file of ['Pixiv 单作品图片下载器(Java后端版).user.js']) {
    test(`${file}：收藏必须收到有效成功响应，损坏正文不能显示成功`, async () => {
        const source = fs.readFileSync(path.join(root, file), 'utf8');
        for (const [responseText, expected] of [
            ['null', 'failed'], ['<html>error</html>', 'failed'], ['[]', 'failed'],
            ['', 'failed'], ['{}', 'failed'], ['{"error":true,"message":"denied"}', 'failed'],
            ['{"error":false,"body":{}}', 'success']
        ]) {
            let request, resets = 0;
            const context = vm.createContext({
                fetchPixivCsrfToken: async () => 'test-token', _resetPixivCsrfToken: () => resets++,
                GM_xmlhttpRequest: options => { request = options; },
                t: key => key, UserscriptDownloadOptions: {text: key => key}
            });
            vm.runInContext(source.slice(source.indexOf('    async function _pixivBookmark('),
                source.indexOf('    function pixivBookmarkArtwork(')), context);
            const operation = context._pixivBookmark('https://www.pixiv.net/ajax/illusts/bookmarks/add', {illust_id: '123'});
            await flush();
            request.onload({status: 200, responseText});
            assert.equal((await operation).status, expected);
            if (responseText.includes('denied')) assert.equal(resets, 1);
        }
    });
}

test('单作品再次下载时重新读取系列资料，不沿用页面中早先的成功或失败', async () => {
    const requests = [];
    const context = vm.createContext({
        GM_xmlhttpRequest: options => requests.push(options), _pn_extractSeriesCoverUrl: () => ''
    });
    vm.runInContext(singleSource.slice(singleSource.indexOf('    function fetchSeriesEnrichment('),
        singleSource.indexOf('    // 获取作品元数据')), context);
    const first = context.fetchSeriesEnrichment(42);
    requests[0].onerror();
    assert.equal(await first, null);
    const second = context.fetchSeriesEnrichment(42);
    assert.equal(requests.length, 2);
    requests[1].onload({responseText: '{"body":{"illustSeries":[{"caption":"updated"}]}}'});
    assert.equal((await second).caption, 'updated');
});

test('页面缩略图按包状态提供可用移除动作，并保留稳定的勾选标记', async () => {
    const source = fs.readFileSync(path.join(root, batchFiles[2]), 'utf8');
    let writes = 0;
    const document = {createElement: tag => {
        const node = new MiniElement(tag, document);
        node.remove = () => node.parentNode?.removeChild(node);
        Object.defineProperty(node, 'textContent', {
            get: () => node._textContent,
            set: value => { writes++; node._textContent = value; }
        });
        return node;
    }};
    const anchor = document.createElement('a');
    anchor.href = 'https://www.pixiv.net/artworks/123';
    anchor.appendChild(document.createElement('img'));
    document.querySelectorAll = selector => selector.includes('/artworks/') ? [anchor] : [];
    const context = vm.createContext({document, t: key => key, getComputedStyle: () => ({position: 'relative'})});
    const method = source.slice(source.indexOf('        updateOverlays() {'),
        source.indexOf('    /* ========== 初始化 ========== */')).trim();
    vm.runInContext('this.actions = {' + method.slice(0, method.lastIndexOf('}')) + '};', context);
    const key = {workType: 'illust', id: '123'};
    const matches = new Map([['123', [{packet: 'fixture', key, candidate: true}]]]);
    const requests = [], messages = [];
    let state = 'RUNNING', packetRead;
    const manager = {
        thumbnailMembership: {visible: new Set(), matches, checked: new Set(['123'])},
        globalSettings: {},
        _queueController: new AbortController(),
        async request(_base, route, method, body) {
            requests.push([route, method, body]);
            if (method === 'GET') return packetRead?.promise || {state};
            return null;
        },
        async refresh() {},
        error(error) { throw error; }
    };
    const ui = {manager, _injectOverlayStyles() {}, setStatus: message => messages.push(message)};
    context.actions.updateOverlays.call(ui);
    const overlay = anchor.querySelector('.pixiv-queue-overlay');
    const click = () => overlay.dispatchEvent({type: 'click', preventDefault() {}, stopPropagation() {}});
    assert.equal(overlay.textContent, '✓');
    assert.equal(overlay.title, 'page.overlay.remove');
    click();
    await flush();
    assert.deepEqual(requests.splice(0), [['/api/download/batches/fixture/items/delete', 'POST', key]]);
    matches.set('123', [{packet: 'fixture', key, candidate: false}]);
    context.actions.updateOverlays.call(ui);
    assert.equal(overlay.title, 'page.overlay.check-remove');
    click();
    await flush();
    assert.deepEqual(requests.splice(0), [['/api/download/batches/fixture', 'GET', undefined]]);
    assert.deepEqual(messages.splice(0), ['page.overlay.active']);
    state = 'PAUSED';
    packetRead = deferred();
    click();
    matches.set('123', [{packet: 'fixture', key, candidate: false}]);
    packetRead.resolve({state});
    await flush();
    assert.deepEqual(requests.splice(0), [['/api/download/batches/fixture', 'GET', undefined],
        ['/api/download/batches/fixture/items/delete', 'POST', key]]);
    packetRead = deferred();
    click();
    matches.set('123', [{packet: 'fixture', key}, {packet: 'other', key}]);
    packetRead.resolve({state});
    await flush();
    assert.deepEqual(requests.splice(0), [['/api/download/batches/fixture', 'GET', undefined]]);
    assert.deepEqual(messages.splice(0), ['page.overlay.multiple']);
    context.actions.updateOverlays.call(ui);
    assert.equal(overlay.title, 'page.overlay.multiple');
    click();
    await flush();
    assert.deepEqual(requests, []);
    assert.deepEqual(messages, ['page.overlay.multiple']);
    const before = writes;
    context.actions.updateOverlays.call(ui);
    assert.equal(writes, before);
    assert.equal(anchor.querySelector('.pixiv-queue-overlay'), overlay);
    ui.manager.thumbnailMembership.matches.clear();
    context.actions.updateOverlays.call(ui);
    assert.equal(overlay.textContent, '');
    assert.equal(anchor.querySelector('.pixiv-queue-frame'), null);
});

for (const file of ['Pixiv 单作品图片下载器(Java后端版).user.js']) {
    test(`${file}：小说准备期间更换服务器，不向新地址导入正文`, async () => {
        const source = fs.readFileSync(path.join(root, file), 'utf8');
        const requests = [];
        const backend = {requests, context: vm.createContext({serverBase: 'http://localhost:8101', URL,
            GM_xmlhttpRequest: options => requests.push(options)})};
        let imports = 0;
        Object.assign(backend.context, {
            buildNovelMetaFromPixivBody: () => ({}),
            NovelBrowserImport: {importResponse: async () => { imports++; return 'ticket'; }},
            UserscriptDownloadOptions: {text: key => key}
        });
        vm.runInContext(source.slice(source.indexOf('    async function getNovelMeta('),
            source.indexOf('    // 小说三态判重')), backend.context);
        const operation = backend.context.getNovelMeta('123');
        const rejected = assert.rejects(operation);
        backend.context.serverBase = 'http://localhost:8102';
        await backend.requests[0].onload({status: 200, responseText: '{"body":{"id":"123"}}'});
        await rejected;
        assert.equal(imports, 0);
    });
}


test('单作品小说切换服务器后不提交旧票据，旧响应不触发新地址的登录或配额状态', async () => {
    for (const phase of ['options', 'response']) {
        let finishOptions, unauthorized = false;
        const requests = [], alerts = [];
        const context = vm.createContext({
            URL, serverBase: 'http://localhost:8101',
            getNovelId: () => '123', checkBackendStatus: async () => true,
            getNovelMeta: async () => ({fetchToken: 'old-ticket'}),
            GM_getValue: (_key, fallback) => fallback,
            GM_xmlhttpRequest: request => requests.push(request),
            KEY_SKIP_HISTORY: 'history', KEY_NOVEL_FORMAT: 'format', KEY_BOOKMARK_AFTER_DL: 'bookmark',
            UserscriptDownloadOptions: {matches: () => true, text: key => key,
                other: () => new Promise(resolve => { finishOptions = resolve; })},
            t: key => key, alert: message => alerts.push(message), console: {warn() {}, error() {}},
            handleUnauthorized: () => { unauthorized = true; },
            createDownloadUI: () => assert.fail('旧响应不能重建当前面板')
        });
        vm.runInContext(singleSource.slice(singleSource.indexOf('    async function downloadNovel()'),
            singleSource.indexOf('    // 获取图片URL')), context);
        const operation = context.downloadNovel();
        await flush();
        if (phase === 'options') context.serverBase = 'http://localhost:8102';
        finishOptions({});
        await flush();
        if (phase === 'response') {
            assert.equal(JSON.parse(requests[0].data).fetchToken, 'old-ticket');
            context.serverBase = 'http://localhost:8102';
            requests[0].onload({status: 401, responseText: 'null'});
        } else assert.equal(requests.length, 0);
        await operation;
        assert.equal(unauthorized, false);
        assert.equal(alerts.includes('single.alert.download-submitted'), false);
        assert.equal(alerts.includes('single.alert.download-failed'), true);
    }
});

test('单作品插画准备或等待回执时换址，不向新地址提交或显示旧登录提示', async () => {
    for (const phase of ['options', 'response']) {
        let finishOptions, unauthorized = false, url = 'http://localhost:8101/api/download/pixiv';
        const requests = [];
        const context = vm.createContext({
            URL, getBackendURL: () => url,
            UserscriptDownloadOptions: {text: key => key, other: () => new Promise(resolve => { finishOptions = resolve; })},
            GM_xmlhttpRequest: request => requests.push(request),
            handleUnauthorized: () => { unauthorized = true; }, t: key => key
        });
        vm.runInContext(singleSource.slice(singleSource.indexOf('    async function sendDownloadRequest('),
            singleSource.indexOf('    // 检查后端服务状态')), context);
        const rejected = assert.rejects(context.sendDownloadRequest('123', 'test', [], {}));
        if (phase === 'options') url = 'http://localhost:8102/api/download/pixiv';
        finishOptions({});
        await flush();
        if (phase === 'response') {
            url = 'http://localhost:8102/api/download/pixiv';
            requests[0].onload({status: 401, responseText: 'null'});
        } else {
            assert.equal(requests.length, 0);
        }
        await rejected;
        assert.equal(unauthorized, false);
    }
});


function deferred() {
    let resolve, reject;
    const promise = new Promise((yes, no) => { resolve = yes; reject = no; });
    return {promise, resolve, reject};
}

function method(r, name) {
    const start = r.source.indexOf('        async ' + name + '(');
    const end = r.source.indexOf('\n        }', start);
    assert.ok(start >= 0 && end > start, name);
    return vm.runInContext('({' + r.source.slice(start, end + 10) + '}).' + name, r.context);
}

for (const file of batchFiles) {
    test(file + ' keeps undiscovered selections actionable and localizes Packet errors', async () => {
        const r = packetHarness(file);
        r.context.t = (key, fallback) => key === 'pixiv.illust.fetch-failed' ? 'Artwork unavailable' : fallback;
        const rows = r.manager.pageItems({items: [{key: {workType:'illust', id:'1'}, status:'downloaded'}],
            undiscoveredWorks: [{key:{workType:'illust', id:'2'}, status:'held'}]});
        assert.deepEqual(Array.from(rows, row => r.manager.project(row).status), ['completed', 'paused']);
        assert.equal(r.context.packetStatusDescription({status: 'failed', lastMessage:'pixiv.illust.fetch-failed'}, 'Failed'),
            'Failed · Artwork unavailable');
        assert.equal(r.context.packetStatusDescription({status: 'failed', lastMessage:'unknown.work-error'}, 'Failed'), 'Failed');
        r.manager.packetId = 'other-packet';
        r.manager.renderedPacketId = 'old-packet';
        r.manager.queue = [{id:'1'}];
        assert.equal(await r.manager.removeFromQueue('1'), false);
        assert.equal(r.requests.length, 0);
    });

    test(file + ' hides waiting work removal until the packet is idle', async () => {
        let packetState = 'RUNNING';
        const items = [{key: {workType: 'illust', id: '1'}, status: 'running'},
            {key: {workType: 'illust', id: '2'}, status: 'pending'}];
        const r = packetHarness(file, request => {
            const path = new URL(request.url).pathname;
            if (path.endsWith('/batches')) return {body: {packets: [{...entry(), state: packetState,
                completed: items[0].status === 'downloaded' ? 1 : 0, pending: items.length - 1}],
                total: 1, paused: false, settings: {concurrency: 1, intervalMs: 0}}};
            if (path.endsWith('/items')) return {body: {items, total: items.length}};
            if (path.endsWith('/items/delete')) {
                assert.equal(packetState, 'PAUSED');
                assert.deepEqual(JSON.parse(request.data), items[1].key);
                items.pop();
                return {status: 204};
            }
        });
        r.mount();
        const start = r.source.indexOf('        renderQueue(queue) {');
        const end = r.source.indexOf('\n        }', start);
        const renderQueue = vm.runInContext('({' + r.source.slice(start, end + 10) + '}).renderQueue', r.context);
        let html = [];
        Object.assign(r.context, {$el: () => ({}), escapeHtml: String, renderQueueDescHtml: (_q, desc) => desc,
            formatImageDownloadProgressHtml: () => '', formatUgoiraProgressHtml: () => '',
            renderPacketRows: (_node, rows, create) => { html = rows.map(row => create(row).innerHTML); }});
        r.ui.elements.queueContainer = {};
        Object.assign(r.ui, {renderQueue, _statusText: String, _colorByStatus: () => '',
            _createProgressHtml: () => '', _progressHtml: () => ''});
        await r.manager.refresh();
        assert.equal(html.length, 2);
        assert.ok(html.every(row => !row.includes('data-remove-id')));
        const key = JSON.stringify([packetId, 'illust', '2']);
        assert.equal(await r.manager.removeFromQueue(key), false);
        assert.ok(r.requests.every(request => !request.url.endsWith('/items/delete')));

        packetState = 'PAUSED';
        items[0].status = 'downloaded';
        await r.manager.refresh();
        assert.ok(html[1].includes('data-remove-id="' + key + '"'));
        assert.equal(await r.manager.removeFromQueue(key), true);
        assert.equal(html.length, 1);
        assert.equal(r.ui.stats.success, 1);
        assert.equal(r.ui.stats.pending, 0);
        r.events.get('pagehide')({});
    });

    for (const initiallyPaused of [false, true]) test(file + ' retries only finalization for the selected packet, paused='
        + initiallyPaused, async () => {
        let paused = initiallyPaused;
        let state = 'FAILED';
        const requests = [];
        const chapter = {key: {workType: 'novel', id: '42'}, status: 'downloaded', message: 'pixiv.novel.series-merge-failed'};
        const r = packetHarness(file, req => {
            const path = new URL(req.url).pathname;
            const receipt = {...entry(), state, completed: 1, failed: 0, pending: 0, paused: 0,
                code: state === 'FAILED' ? 'schedule.work.finalizer-failed' : null};
            if (path.endsWith('/batches')) return {body: {packets: [receipt], total: 1, paused,
                settings: {concurrency: 1, intervalMs: 0}}};
            if (path.endsWith('/items')) return {body: {items: [chapter], total: 1}};
            if (req.method === 'POST') {
                requests.push(path);
                if (path.endsWith('/' + packetId + '/resume')) {
                    state = paused ? 'QUEUED' : 'COMPLETED';
                    if (!paused) chapter.message = 'pixiv.novel.series-merged';
                    return {body: {...receipt, state, code: null}};
                }
                if (path.endsWith('/queue/start')) {
                    assert.equal(state, 'QUEUED');
                    paused = false;
                    state = 'COMPLETED';
                    chapter.message = 'pixiv.novel.series-merged';
                }
                return {status: 204};
            }
        });
        let messages;
        r.context.PixivUserscriptI18n.register = data => { messages = data['en-US']; };
        vm.runInContext(r.shared('download-options-i18n'), r.context);
        r.context.t = (key, fallback) => messages[key] ?? fallback ?? key;
        r.mount();
        await r.manager.refresh();

        const action = r.manager.pageControls.children[7];
        assert.equal(action.hidden, false);
        assert.equal(action.textContent, 'Retry post-download actions');
        assert.equal(r.context.packetStatusDescription(r.ui.rows[0], 'Completed'),
            'Completed · The chapters were downloaded. Creating the collected edition failed.');
        assert.match(r.manager.pageControls.children[6].textContent, /post-download actions failed/);

        await action.onclick();
        assert.deepEqual(requests, ['/api/download/batches/' + packetId + '/resume',
            ...(initiallyPaused ? ['/api/download/batches/queue/start'] : [])]);
        assert.equal(action.hidden, true);
        assert.equal(r.ui.stats.success, 1);
        assert.equal(r.ui.rows[0].status, 'completed');
        assert.equal(r.context.packetStatusDescription(r.ui.rows[0], 'Completed'), 'Completed · Collected edition created.');
        r.events.get('pagehide')({});
    });

    test(file + ' resumes only the selected packet for recoverable discovery failures before or after items exist', async () => {
        let paused = true;
        const selected = {...entry(), state: 'FAILED', total: 0, failed: 0, pending: 0, canResume: true};
        const other = {...entry(), id: '99999999-9999-4999-8999-999999999999', state: 'QUEUED'};
        const requests = [];
        let items = [];
        const r = packetHarness(file, req => {
            const route = new URL(req.url).pathname;
            if (route.endsWith('/batches')) return {body: {packets: [other, selected], total: 2, paused,
                settings: {concurrency: 1, intervalMs: 0}}};
            if (route.endsWith('/items')) return {body: {items: route.includes(packetId) ? items : [], total: items.length}};
            if (req.method === 'POST') {
                requests.push(route);
                if (route.endsWith('/queue/start')) {
                    paused = false;
                    assert.equal(selected.state, 'QUEUED');
                    items.push({key: {workType: 'illust', id: '3'}, status: 'downloaded'});
                    Object.assign(selected, {state: 'COMPLETED', total: 3, completed: 2, skipped: 1, code: null});
                }
                if (route.endsWith('/' + packetId + '/resume')) {
                    selected.state = 'QUEUED';
                    selected.canResume = false;
                }
                return {body: selected};
            }
        });
        r.mount();
        await r.manager.refresh();
        r.manager.pageControls.children[1].value = packetId;
        r.manager.pageControls.children[1].dispatchEvent({type: 'change'});
        await flush();
        const action = r.manager.pageControls.children[7];
        Object.assign(selected, {state: 'FAILED', code: 'fixture.invalid-config', canResume: false});
        await r.manager.refresh();
        assert.equal(action.hidden, true);
        const cases = ['schedule.pixiv.discovery-network-failed', 'pixiv.guard.check-failed',
            'fixture.discovery-unavailable', 'fixture.page-two'];
        for (const code of cases) {
            if (code === 'fixture.page-two') {
                items = [{key: {workType: 'illust', id: '1'}, status: 'downloaded'},
                    {key: {workType: 'illust', id: '2'}, status: 'skipped-downloaded'}];
                Object.assign(selected, {total: 2, completed: 1, skipped: 1});
            }
            Object.assign(selected, {state: 'FAILED', code, canResume: true});
            await r.manager.refresh();
            assert.equal(action.hidden, false);
            assert.equal(action.textContent, 'packet.resume');
            await action.onclick();
            assert.equal(action.hidden, true);
            assert.equal(paused, true);
        }
        assert.deepEqual(requests, cases.map(() => '/api/download/batches/' + packetId + '/resume'));
        assert.equal(other.state, 'QUEUED');
        await r.manager.resume();
        assert.equal(requests.at(-1), '/api/download/batches/queue/start');
        assert.equal(paused, false);
        assert.equal(selected.state, 'COMPLETED');
        assert.equal(r.ui.rows.length, 3);
        r.events.get('pagehide')({});
    });

    test(file + ' seals one mixed Packet using only the selected library ID and source activation', async () => {
        const r = packetHarness(file);
        const settings = r.manager.globalSettings || r.manager;
        Object.assign(settings, {skipHistory: true, verifyHistoryFiles: true, redownloadDeleted: true, bookmark: true,
            novelFormat: 'html', mergeNovelSeries: true, mergeNovelFormat: 'txt'});
        r.values.set('options', {tagsExact: 'wind,rain', bookmarkMin: 7, autoTranslate: true,
            autoTranslateMerge: true, autoTranslateMergeFormat: 'html', fileNameTemplate: '{title}'});
        r.context.options.other = async () => ({fileNameTemplate: '{title}', collectionId: 3, autoTranslate: true,
            autoTranslateLanguage: 'en', autoTranslateSegmentSize: 22, autoTranslateMerge: true,
            autoTranslateMergeFormat: 'html'});
        r.context.document.cookie = 'sensitive-test-value';
        const works = [{kind: 'illust', id: '42'}, {kind: 'novel', id: '42'}];
        assert.equal(await r.manager.explicit(works), 2);
        settings.novelFormat = 'epub';
        const writes = r.requests.filter(req => req.method === 'POST');
        assert.equal(writes.length, 1);
        const command = JSON.parse(writes[0].data);
        assert.equal(command.sourceType, 'explicit-list');
        assert.equal(command.activationToken, 'live-source');
        assert.equal(command.definition.kind, 'mixed');
        assert.deepEqual(command.definition.source.works, works);
        assert.deepEqual(command.definition.filters.tagsExact, ['wind', 'rain']);
        assert.equal(command.definition.filters.bookmarksMin, 7);
        const d = command.definition.download;
        assert.deepEqual([d.novelFormat,d.skipHistory,d.verifyFiles,d.redownloadDeleted,d.bookmark], ['html',true,true,true,true]);
        assert.deepEqual([d.novelMergeFormat,d.novelTranslateMergeFormat,d.collectionId,d.novelTranslateSegmentSize], ['txt','html',3,22]);
        assert.equal(d.concurrent, undefined);
        assert.equal(d.intervalMs, undefined);
        assert.deepEqual({...writes[0].headers}, {Accept:'application/json', 'Accept-Language':'en-US', 'X-Acquisition-Credentials':'primary',
            Origin:'http://localhost:8101', 'Content-Type':'application/json'});
        assert.ok(r.requests.every(req => new URL(req.url).origin === 'http://localhost:8101'));
        assert.doesNotMatch(JSON.stringify(r.requests), /sensitive-test-value/);
        assert.deepEqual(Array.from(r.manager.queue), []);
    });

    for (const [status, body, text] of [[400,{error:'invalid definition',field:'/definition/source/works',reason:'required'}],[401,null,'<html>login</html>'],
        [403,null],[429,{message:'queue full'}],[503,{error:'database unavailable'}],[202,{}],[200,[]],[202,null,'not-json']]) {
        test(file + ' refuses a missing or failed Packet receipt ' + status + '/' + JSON.stringify(body), async () => {
            const r = packetHarness(file, req => req.method === 'POST' ? {status, body, text} : undefined);
            assert.equal(await r.manager.explicit([{kind:'novel',id:'42'}]), 0);
            assert.equal(r.manager.packetId, null);
            assert.equal(r.ui.messages.at(-1).type, 'error');
            if (body?.error || body?.message) assert.equal(r.ui.messages.at(-1).message, [body.error || body.message, body.field, body.reason].filter(Boolean).join(' · '));
            else if (status >= 400) assert.equal(r.ui.messages.at(-1).message, 'HTTP ' + status);
            assert.equal(r.requests.filter(req => req.method === 'POST').length, 1);
        });
    }
    for (const [cleared, key] of [[0, 'packet.none-to-clear'], [2, 'packet.cleared']]) {
        test(file + ' reports ' + cleared + ' cleared candidates', async () => {
            const r = packetHarness(file, req => new URL(req.url).pathname.endsWith('/queue/clear-candidates')
                ? {status: 200, body: {cleared}} : undefined);
            r.mount();
            await r.manager.refresh();
            r.context.confirm = () => false;
            assert.equal(await r.manager.stopAndClear(), false);
            assert.ok(!r.requests.some(req => req.method === 'POST'));
            r.context.confirm = () => { r.manager.candidateSnapshot = 'b'.repeat(64); return true; };
            assert.equal(await r.manager.stopAndClear(), true);
            const write = r.requests.find(req => req.method === 'POST');
            assert.equal(new URL(write.url).searchParams.get('expectedCandidateSnapshot'), 'a'.repeat(64));
            assert.equal(write.headers.Prefer, 'return=representation');
            assert.deepEqual(r.ui.messages.map(item => item.message), [key]);
        });
    }
    for (const phase of ['catalog', 'credential', 'options', 'receipt']) {
        for (const invalidate of ['switch', 'leave', 'clear']) {
            test(file + ' discards delayed ' + phase + ' after ' + invalidate, async () => {
                const later = deferred();
                const r = packetHarness(file, req => {
                    if (phase === 'catalog' && req.url.endsWith('/sources')
                        || phase === 'credential' && req.url.endsWith('/credentials')
                        || phase === 'receipt' && new URL(req.url).pathname.endsWith('/queue/enqueue')) return later.promise;
                });
                if (phase === 'options') r.context.options.other = () => later.promise;
                const run = r.manager.explicit([{kind:'novel',id:'42'}]);
                await flush();
                if (invalidate === 'switch') { r.context.serverBase = 'http://localhost:8102'; await r.manager.targetChanged(); }
                if (invalidate === 'leave') r.events.get('pagehide')({});
                if (invalidate === 'clear') {
                    r.manager.candidateSnapshot = 'a'.repeat(64);
                    r.context.confirm = () => true;
                    await r.manager.stopAndClear();
                }
                later.resolve(phase === 'options' ? {} : phase === 'receipt' ? {body:{packet:entry(),added:1}} : undefined);
                assert.equal(await run, 0);
                assert.equal(r.manager.packetId, null);
                assert.equal(r.requests.filter(req => new URL(req.url).pathname.endsWith('/queue/enqueue')).length, phase === 'receipt' ? 1 : 0);
                assert.ok(r.requests.every(req => !req.url.startsWith('http://localhost:8102')));
                assert.deepEqual(r.ui.messages.map(item => item.message), invalidate === 'clear' ? ['packet.clear-processed'] : []);
            });
        }
    }
    test(file + ' traverses the selected Packet for export and keeps observations bounded to a page', async () => {
        const items = Array.from({length: 207}, (_, i) => ({key:{workType:i%2 ? 'novel':'illust',id:String(i+1)},
            status:i%2 ? 'downloaded':'failed', message:i%2 ? null:'backend failed', presentation:{title:'work '+(i+1)}}));
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (url.pathname.endsWith('/items')) {
                const offset = +url.searchParams.get('offset'), limit = +url.searchParams.get('limit');
                return {body:{offset, exportInfo:{revision:'a'.repeat(64)}, total:items.length, items:items.slice(offset,offset+limit)}};
            }
        });
        r.mount();
        await r.manager.refresh();
        assert.equal(r.manager.queue.length, 50);
        assert.equal(r.manager.queue[0].lastMessage, 'backend failed');
        assert.equal(r.manager.queue[1].status, 'completed');
        const controls = r.manager.pageControls;
        const option = controls.children[1].options[0];
        const rows = await r.manager.allWorks();
        assert.equal(rows.length, 207);
        assert.equal(rows[206].id, '207');
        const exported = await r.manager.exportText(false, true);
        assert.equal(exported.count, 207);
        assert.deepEqual(exported.content.split('\n'), Array.from(rows, row => row.url + ' | ' + row.title));
        const filtered = await r.manager.exportText(true, false);
        assert.equal(filtered.count, 104);
        assert.deepEqual(filtered.content.split('\n'), Array.from(rows).filter(row => row.status !== 'completed').map(row => row.url));
        assert.equal(r.manager.queue.length, 50);
        await r.manager.refresh();
        assert.equal(r.manager.pageControls, controls);
        assert.equal(controls.children[1].options[0], option);
        assert.equal(r.timers.size, 1);
        r.events.get('pagehide')({});
        assert.equal(r.timers.size, 0);
        assert.equal(r.requests.some(req => req.method !== 'GET'), false);
    });
    test(file + ' exports each selected ID once while the last work is discovered', async () => {
        const items = Array.from({length: 201}, (_, i) => ({key:{workType:'illust', id:String(i + 1)}, status:'pending'}));
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (!url.pathname.endsWith('/items')) return undefined;
            const offset = Number(url.searchParams.get('offset'));
            const exportInfo = {revision: 'a'.repeat(64)};
            if (offset === 0) return {body:{offset, exportInfo, total:201, items:[], undiscoveredWorks:items.slice(0, 200)}};
            const discovered = {...items.at(-1), status:'downloaded'};
            return {body: url.searchParams.get('exportOrder') === 'true'
                ? {offset, exportInfo, total:201, items:[discovered]} : {total:201, items:[], undiscoveredWorks:[items[199]]}};
        });
        r.mount();
        await r.manager.refresh();
        const rows = await r.manager.allWorks();
        const ids = Array.from(rows, row => row.id);
        assert.equal(new Set(ids).size, 201);
        assert.deepEqual(ids, items.map(item => item.key.id));
        assert.equal(rows.at(-1).status, 'completed');
        r.events.get('pagehide')({});
    });
    test(file + ' clears only candidates and reports a server refusal', async () => {
        const r = packetHarness(file, req => new URL(req.url).pathname.endsWith('/queue/clear-candidates')
            ? {status:409,body:{error:'still draining'}} : undefined);
        r.manager.packetId = packetId;
        r.context.confirm = () => true;
        assert.equal(await r.manager.stopAndClear(), false);
        assert.ok(!r.requests.some(req => req.method === 'POST'));
        r.manager.candidateSnapshot = 'a'.repeat(64);
        assert.equal(await r.manager.stopAndClear(), false);
        assert.equal(r.manager.packetId, packetId);
        assert.deepEqual(r.requests.filter(req => req.method !== 'GET').map(req => [req.method,new URL(req.url).pathname]),
            [['POST','/api/download/batches/queue/clear-candidates']]);
        assert.equal(r.ui.messages.at(-1).message, 'still draining');
    });
    test(file + ' validates source availability before submitting and does not forward volatile credentials', async () => {
        const r = packetHarness(file, req => req.url.endsWith('/sources') ? {body:{sources:[]}} : undefined);
        assert.equal(await r.manager.explicit([{kind:'illust',id:'42'}]), 0);
        assert.equal(r.requests.some(req => req.method !== 'GET'), false);
        assert.equal(r.ui.messages.at(-1).message, 'packet.source-unavailable');
    });
}

test('URL import adds one mixed selection per action and deduplicates within the input', async () => {
    const r = packetHarness(batchFiles[0]);
    const input = 'https://www.pixiv.net/artworks/42\nhttps://www.pixiv.net/novel/show.php?id=42\nhttps://www.pixiv.net/artworks/42';
    await r.manager.parseAndSetFromText(input);
    await r.manager.parseAndSetFromText(input);
    const writes = r.requests.filter(req => req.method !== 'GET');
    assert.equal(writes.length, 2);
    assert.ok(writes.every(req => new URL(req.url).pathname.endsWith('/queue/enqueue') && req.method === 'POST'));
    assert.deepEqual(JSON.parse(writes[1].data).definition.source.works, [{kind:'illust',id:'42'},{kind:'novel',id:'42'}]);
});

test('User Batch snapshots the target user and sends one whole-source request without enumerating work IDs', async () => {
    const r = packetHarness(batchFiles[1]);
    r.manager.initForUser('8');
    const getName = deferred();
    r.context.Api = {getUserMeta: () => getName.promise};
    const operate = method(r, 'handleFetch').bind({manager:r.manager, elements:{skipHistory:{}}});
    const pending = operate(true);
    r.manager.initForUser('9');
    getName.resolve('old user');
    await pending;
    assert.equal(r.requests.length, 0);
    r.manager.setUserName('target user');
    r.manager.setUserKind('novel');
    await operate(true);
    const writes = r.requests.filter(req => req.method === 'POST');
    assert.equal(writes.length,1);
    assert.deepEqual(JSON.parse(writes[0].data).definition.source, {userId:'9',username:'target user',acquisitionMode:'user'});
    assert.equal(JSON.parse(writes[0].data).sourceType,'user-new');
    assert.equal(JSON.parse(writes[0].data).definition.download.skipHistory,true);
    assert.equal(new URL(writes[0].url).searchParams.get('whenIdle'), 'true');
    assert.equal(new URL(writes[0].url).searchParams.get('whileDownloading'), 'true');
});

test('Page Scrape drops a related-work response after clearing and keeps the first valid occurrence', async () => {
    const r = packetHarness(batchFiles[2]), getIds = deferred();
    r.context.location = {pathname:'/artworks/12'};
    r.context.Api = {getRelatedArtworks: () => getIds.promise};
    const operate = method(r,'handleScrapeRelated').bind({manager:r.manager,setStatus() {}});
    const pending = operate();
    r.manager.candidateSnapshot = 'a'.repeat(64);
    r.context.confirm = () => true;
    await r.manager.stopAndClear();
    getIds.resolve({illusts:[{id:'14'},{id:'12'}],nextIds:['14','15','invalid']});
    await pending;
    assert.equal(r.requests.filter(req => new URL(req.url).pathname.endsWith('/queue/enqueue')).length,0);
    await operate();
    const writes = r.requests.filter(req => new URL(req.url).pathname.endsWith('/queue/enqueue'));
    assert.equal(writes.length,1);
    assert.deepEqual(JSON.parse(writes[0].data).definition.source.works,[{id:'14',kind:'illust'},{id:'15',kind:'illust'}]);
});

for (const file of batchFiles) {
    test(file + ' polls only visible active Pixiv works using the exact positive run identity', async () => {
        const identity = '1152921504606846977';
        const active = workType => ({key:{workType,id:'42'},status:'running',presentation:{title:'scheduled'}});
        const itemPage = {total:4,items:[active('illust'),active('novel'),active('other'),
            {...active('illust'), key:{workType:'illust',id:'43'},status:'downloaded',
                result:{attributes:{downloadedCount:'2',totalImages:'3',bookmarkStatus:'failed',collectionStatus:'exists'}}}]};
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (url.pathname.endsWith('/batches')) return {body:{total:1,packets:[{...entry(),runIdentity:identity}],
                settings:{concurrency:2,intervalMs:100},paused:false}};
            if (url.pathname.endsWith('/items')) return {body:itemPage};
            if (url.pathname.includes('/status/')) {
                assert.equal(url.searchParams.get('scheduleRunIdentity'),identity);
                assert.ok(url.pathname.endsWith('/42'));
                return {body: url.pathname.includes('/novel/') ? {success:true,stage:'downloading-cover',
                    coverDownloadedBytes:75, coverTotalBytes:100,uploadProgress:{uploadedBytes:7,totalBytes:10}} : {success:true,totalImages:3,downloadedCount:1,uploadProgress:{uploadedBytes:2,totalBytes:10},
                    imageProgress:{imageNumber:2,progress:22},ugoiraProgress:{phase:'processing'}}};
            }
        });
        r.mount();
        await r.manager.refresh();
        const rows = r.manager.queue;
        assert.deepEqual(rows.map(row => row.id).join(','),'42,n42,other:42,43');
        assert.equal(rows[0].downloadedCount,1);
        assert.equal(rows[0].imageProgress.imageNumber,2);
        assert.equal(rows[0].ugoiraProgress.phase,'processing');
        assert.equal(rows[1].stage,'downloading-cover');
        assert.equal(rows[1].coverDownloadedBytes,75);
        assert.equal(rows[0].uploadProgress.uploadedBytes,2);
        assert.equal(rows[1].uploadProgress.uploadedBytes,7);
        assert.equal(rows[2].url,null);
        assert.equal(rows[3].totalImages,3);
        assert.equal(rows[3].downloadedCount,2);
        assert.equal(rows[3].bookmarkResult.status,'failed');
        assert.equal(rows[3].collectionResult.status,'exists');
        assert.equal(r.requests.filter(req => new URL(req.url).pathname.includes('/status/')).length,2);
        r.events.get('pagehide')({});
    });

    test(file + ' renders an unknown backend step with its real count and escapes its name', () => {
        const r = packetHarness(file);
        for (const name of ['miniProgressHtml', 'clampProgressValue', 'escapeHtml']) {
            const start = r.source.indexOf('    function ' + name + '(');
            const end = r.source.indexOf('\n    }', start) + 6;
            vm.runInContext(r.source.slice(start, end), r.context);
        }
        const htmlFor = (step) => {
            r.context.fixtureStep = step;
            return vm.runInContext("packetWorkProgressHtml({status:'downloading', stepProgress:fixtureStep})", r.context);
        };
        assert.match(htmlFor({label: '<layers>', unit: 'COUNT', completed: 2, total: 5}), /40%/);
        assert.doesNotMatch(htmlFor({label: '<layers>', unit: 'COUNT', completed: 2, total: 5}), /<layers>/);
        const pending = htmlFor({label: 'Preparing', unit: 'COUNT', completed: 0, total: 0});
        assert.match(pending, /Preparing/);
        assert.doesNotMatch(pending, />0%/);
        r.events.get('pagehide')({});
    });

    test(file + ' shows the off-page active work and polls its progress without changing list order', async () => {
        const identity = '1152921504606846977';
        const items = Array.from({length: 51}, (_, i) => ({
            key: {workType: 'illust', id: String(i + 1)}, status: i === 50 ? 'running' : 'downloaded'
        }));
        let progressReads = 0;
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            const active = items[50].status === 'running';
            if (url.pathname.endsWith('/batches')) return {body: {total: 1, downloading: active,
                packets: [{...entry(), state: active ? 'RUNNING' : 'COMPLETED', runIdentity: identity,
                    completed: active ? 50 : 51, active: active ? 1 : 0}],
                settings: {concurrency: 1, intervalMs: 0}, paused: false}};
            if (url.pathname.endsWith('/items')) {
                const offset = Number(url.searchParams.get('offset'));
                assert.equal(url.searchParams.has('finishedLast'), false);
                return {body: {total: items.length, items: items.slice(offset, offset + 50),
                    offPageActiveWork: active && offset === 0 ? items[50] : null}};
            }
            if (url.pathname.includes('/status/')) {
                assert.equal(active, true);
                assert.equal(url.pathname, '/api/download/status/51');
                assert.equal(url.searchParams.get('scheduleRunIdentity'), identity);
                return {body: {success: true, totalImages: 4, downloadedCount: ++progressReads}};
            }
        });
        r.mount();
        await r.manager.refresh();
        assert.equal(r.ui.stats.active, 1);
        assert.equal(r.ui.current.id, '51');
        assert.equal(r.ui.current.downloadedCount, 1);
        assert.deepEqual(Array.from(r.ui.rows, row => row.id), items.slice(0, 50).map(item => item.key.id));
        r.manager.pageControls.children[5].click();
        await flush();
        assert.deepEqual(Array.from(r.ui.rows, row => row.id), ['51']);
        assert.equal(r.ui.current.id, '51');
        assert.equal(r.ui.current.downloadedCount, 2);
        items[50].status = 'downloaded';
        await r.manager.refresh();
        assert.equal(r.ui.current, null);
        assert.equal(r.ui.stats.active, 0);
        assert.equal(r.ui.rows[0].status, 'completed');
        r.manager.pageControls.children[4].click();
        await flush();
        assert.equal(r.ui.current, null);
        assert.equal(progressReads, 2);
        assert.deepEqual(Array.from(r.ui.rows, row => row.id), items.slice(0, 50).map(item => item.key.id));
        r.events.get('pagehide')({});
    });

    test(file + ' retains submitted order and shows the first active work when the page has another active work', async () => {
        const row = (id, status) => ({key: {workType: 'illust', id}, status});
        const first = row('500', 'running'), next = row('400', 'pending'), current = row('300', 'running');
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (url.pathname.endsWith('/batches')) return {body: {total: 1, downloading: true,
                packets: [{...entry(), state: 'RUNNING', active: 2}],
                settings: {concurrency: 3, intervalMs: 0}, paused: false}};
            if (url.pathname.endsWith('/items')) return {body: {total: 3, items: [current],
                undiscoveredWorks: [next], workOrder: [next.key, current.key], offPageActiveWork: first}};
        });
        r.mount();
        await r.manager.refresh();
        assert.deepEqual(Array.from(r.ui.rows, item => item.id), ['400', '300']);
        assert.equal(r.ui.current.id, '500');
        r.events.get('pagehide')({});
    });

    test(file + ' selects another packet after deletion of the last candidate work returns 204', async () => {
        const candidate = {...entry(), state: 'CANDIDATE', total: 2, pending: 2, candidateRevision: 1};
        const keys = ['1', '2'].map(id => ({workType: 'illust', id}));
        const other = {...entry('bbbbbbbb-1111-4111-8111-000000000002'), total: 1};
        const r = packetHarness(file, req => {
            const route = new URL(req.url).pathname;
            if (route.endsWith('/batches')) return {body: {packets: [other], candidates: keys.length ? [candidate] : [],
                total: 1, paused: true, settings: {concurrency: 1, intervalMs: 0}}};
            if (route.endsWith('/items/delete')) {
                assert.deepEqual(JSON.parse(req.data), keys.shift());
                if (keys.length === 0) return {status: 204};
                Object.assign(candidate, {total: 1, pending: 1, candidateRevision: 2});
                return {body: candidate};
            }
            if (route.endsWith('/items')) return {body: route.includes(packetId)
                ? {total: keys.length, items: [], candidateWorks: keys}
                : {total: 1, items: [{key: {workType: 'illust', id: '3'}, status: 'pending'}]}};
            if (route.endsWith(packetId)) return {status: 404};
        });
        r.mount();
        await r.manager.refresh();
        assert.equal(await r.manager.removeFromQueue(JSON.stringify([packetId, 'illust', '1'])), true);
        assert.equal(r.manager.packetId, packetId);
        assert.deepEqual(Array.from(r.ui.rows, row => row.id), ['2']);
        assert.equal(await r.manager.removeFromQueue(JSON.stringify([packetId, 'illust', '2'])), true);
        assert.equal(r.manager.packetId, other.id);
        assert.deepEqual(Array.from(r.ui.rows, row => row.id), ['3']);
        assert.equal(r.requests.some(req => new URL(req.url).pathname.endsWith(packetId)), false);
        r.events.get('pagehide')({});
    });

    test(file + ' preserves unmodified work rows and releases removed rows after refresh', () => {
        const r = packetHarness(file);
        const host = r.document.createElement('div');
        const render = vm.runInContext('renderPacketRows',r.context);
        const fixtures = [{key:{workType:'illust',id:'42'}, status:'pending'},
            {key:{workType:'novel',id:'42'}, status:'running'}];
        let rendered = 0;
        const create = data => {
            rendered++;
            const el = r.document.createElement('div');
            el.textContent = data.status;
            el.replaceWith = next => { el.parentNode.insertBefore(next,el); el.remove(); };
            return el;
        };
        render(host,fixtures,create);
        const stable = host.packetList.list.children[0];
        render(host,fixtures,create);
        assert.equal(rendered,2);
        render(host,[fixtures[0],{...fixtures[1],status:'completed'}],create);
        assert.equal(rendered,3);
        assert.equal(host.packetList.list.children[0],stable);
        render(host,[],create);
        assert.equal(host.packetList.rows.size,0);
        assert.equal(host.packetList.list.children.length,0);
    });
}


for (const file of batchFiles) {
    test(file + ' tracks novel translations by the returned job UUID and releases terminal jobs', async () => {
        const firstJob = '12345678-1111-4111-8111-123456789abc';
        const secondJob = '12345678-1111-4111-8111-123456789abd';
        let currentJob = firstJob, polls = 0;
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (url.pathname.endsWith('/batches')) return {body: {total: 1, paused: false,
                settings: {concurrency: 3, intervalMs: 300}, packets: [{...entry(), completed: 76, pending: 305, active: 8, paused: 2, cancelled: 1}]}};
            if (url.pathname.endsWith('/items')) {
                const row = (workType, id, jobId) => ({key: {workType, id}, status: 'downloaded',
                    result: {attributes: {translationJobId: jobId}}});
                return {body: {total: 389, items: [row('novel','42', currentJob), row('illust','42',currentJob),
                    row('novel','43',null), row('novel','44','999-not-a-job')]}};
            }
            if (url.pathname.includes('translate-status')) {
                assert.equal(url.pathname, '/api/novel/translate-status/42');
                assert.equal(url.searchParams.get('jobId'), currentJob);
                polls++;
                if (currentJob === secondJob) return {status: 204};
                return {body: polls === 1 ? {phase:'TRANSLATING', elapsedSeconds:16, seriesPending:3}
                    : {phase:'SAME_LANGUAGE', done:true}};
            }
        });
        r.mount();
        await r.manager.refresh();
        assert.equal(polls,1);
        assert.equal(r.ui.stats.active,8);
        assert.equal(r.ui.stats.pending,305);
        assert.equal(r.ui.stats.paused,2);
        assert.equal(r.ui.stats.cancelled,1);
        assert.equal(r.manager.queue[0].translation.phase,'TRANSLATING');
        assert.equal(r.manager.queue[0].translation.seconds,16);
        assert.equal(r.manager.queue[0].translation.pending,3);
        await r.manager.refresh();
        await r.manager.refresh();
        assert.equal(polls,2);
        assert.equal(r.manager.queue[0].translation.phase,'SAME_LANGUAGE');
        currentJob = secondJob;
        await r.manager.refresh();
        await r.manager.refresh();
        assert.equal(polls,3);
        assert.equal(r.manager.queue[0].translation.phase,'UNAVAILABLE');
        r.events.get('pagehide')({});
        assert.equal(r.manager.finishedTranslations.size,0);
    });
}

test('Page Scrape resolves visible works across packets in bounded pages and discards obsolete replies', async () => {
    let delay;
    const r = packetHarness(batchFiles[2], req => {
        const keys = JSON.parse(req.data).keys;
        return delay?.promise || {body: {matches:keys.map(key => ({key, packet:packetId, candidate:true}))}};
    });
    const visible = new Set(Array.from({length:205}, (_,i) => i === 204 ? 'n204' : String(i)));
    const view = r.manager.thumbnailMembership = {visible, matches:new Map(), checked:new Set()};
    await r.manager.loadThumbnailMembership(view);
    assert.deepEqual(r.requests.map(req => JSON.parse(req.data).keys.length), [200,5]);
    assert.ok(r.requests.every(req => new URL(req.url).pathname.endsWith('/queue/membership')));
    assert.ok(view.matches.has('203') && view.matches.has('n204'));
    delay = deferred();
    const reading = r.manager.loadThumbnailMembership(view);
    r.manager.resetObservation();
    delay.resolve({body:{matches:[]}});
    await reading;
    assert.equal(r.manager.thumbnailMembership,null);
});
