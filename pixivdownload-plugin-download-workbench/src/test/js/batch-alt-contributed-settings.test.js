'use strict';

const assert = require('node:assert/strict');
const {test} = require('node:test');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const vm = require('node:vm');
const {MiniElement, MiniEventTarget} = require('./workbench-test-dom');
const repository = resolve(__dirname, '../../../..');

function harness() {
    const events = new MiniEventTarget();
    const document = {addEventListener() {}};
    class Element extends MiniElement {
        get valueAsNumber() { return this.value === '' ? NaN : Number(this.value); }
        reportValidity() {
            if (this.value === '') return !this.required;
            const n = this.valueAsNumber;
            return Number.isFinite(n) && n >= this.min && n <= this.max && (this.step !== '1' || Number.isInteger(n));
        }
        get firstChild() { return this.children[0] || null; }
        get parentElement() { return this.parentNode; }
        get isConnected() { return document.body.contains(this); }
        remove() { if (this.parentNode) this.parentNode.removeChild(this); }
        append(...nodes) { nodes.forEach(node => this.appendChild(node)); }
        replaceChildren(...nodes) {
            this.children.slice().forEach(child => this.removeChild(child));
            this.append(...nodes);
        }
        matches(selector) { return selector.split(',').some(part => super.matches(part.trim())); }
        set innerHTML(html) {
            this.children.slice().forEach(child => this.removeChild(child));
            const stack = [this];
            for (const match of html.matchAll(/<\/?([a-z][\w-]*)([^>]*)>/gi)) {
                if (match[0].startsWith('</')) { stack.pop(); continue; }
                const element = document.createElement(match[1]);
                for (const attribute of match[2].matchAll(/([\w-]+)="([^"]*)"/g)) {
                    element.setAttribute(attribute[1], attribute[2]);
                }
                stack.at(-1).appendChild(element);
                if (!['input', 'br', 'img', 'hr'].includes(match[1])) stack.push(element);
            }
        }
    }
    document.createElement = tag => new Element(tag, document);
    document.body = document.createElement('body');
    document.getElementById = id => document.body.querySelector('#' + id);
    document.querySelectorAll = selector => document.body.querySelectorAll(selector);
    const writes = [];
    const saved = new Map();
    let catalog = {revision: '0', profiles: []};
    const context = vm.createContext({
        document, console, AbortController, AbortSignal, crypto: require('node:crypto').webcrypto,
        Event: class { constructor(type) { this.type = type; } },
        fetch: async (_url, options) => {
            if (options.method === 'PUT') catalog = JSON.parse(options.body);
            return {ok: true, json: async () => catalog};
        },
        cookieHasPhpsessid: () => true,
        altAcquisition: (_mode, _source, type) => ({type}),
        addEventListener: events.addEventListener.bind(events),
        removeEventListener: events.removeEventListener.bind(events),
        altQueueTypes: () => ({
            resolveSelectionForMode: kind => kind,
            contributionsOf: () => [{type: 'novel', cardId: 'novel-settings-card'}]
        })
    });
    context.window = context;
    const load = path => vm.runInContext(readFileSync(resolve(repository, path), 'utf8'), context, {filename: path});
    const alt = 'pixivdownload-plugin-download-workbench/src/main/resources/static/pixiv-batch-alt/';
    load('pixivdownload-plugin-download-workbench/src/main/resources/static/pixiv-batch/filename-template-presets.js');
    ['../pixiv-batch/queue-display.js', 'alt-core.js', '../pixiv-batch/batch-download-defaults.js', '../pixiv-batch/pixiv-schedule-defaults.js', '../pixiv-batch/batch-pagination.js', '../pixiv-batch/state-storage.js', 'alt-state.js', '../pixiv-batch/filename-template.js', 'alt-settings.js', '../pixiv-batch/download-profiles.js', 'alt-profiles.js'].forEach(name => load(alt + name));
    context.PixivBatch.queueTypes = context.altQueueTypes();
    context.storeSet = (key, value) => {
        saved.set(key, value);
        if (key !== 'pixiv_download_profile_id') writes.push(JSON.parse(value));
    };
    context.storeGet = key => saved.get(key);
    const flushState = context.flushServerState;
    context.flushServerState = async () => {};
    vm.runInContext('isAdmin = true', context);
    const dispatchSlots = () => events.dispatchEvent({type: 'pixivbatch:slotsrendered'});
    const activation = () => {
        let active = true;
        const cleanup = [];
        return {isActive: () => active, onCleanup: fn => cleanup.push(fn),
            revoke() { active = false; cleanup.reverse().forEach(fn => fn()); }};
    };
    const mountNovel = () => {
        const owner = activation();
        const shared = {context: owner};
        context.PixivBatch.queueTypes = {registerSubmodule: initializer => initializer(shared),
            contributionsOf: () => [{type: 'illust', extraSelector: '.search-illust-only'},
                {type: 'novel', extraSelector: '.search-novel-only'}]};
        load('pixivdownload-plugin-novel/src/main/resources/static/pixiv-novel-download/novel-queue-view.js');
        const slot = document.createElement('div');
        slot.innerHTML = shared.NOVEL_SLOTS['settings-card'];
        document.body.appendChild(slot);
        dispatchSlots();
        return {revoke() { owner.revoke(); slot.remove(); }};
    };
    const mountAi = () => {
        const owner = activation();
        context.PixivBatch.queueTypes.registerUiModule = initializer => initializer(owner);
        load('pixivdownload-plugin-translation/src/main/resources/static/pixiv-translation/download-novel-translate-settings-slot.js');
        return owner;
    };
    return {context, document, events, writes, saved, flushState, catalog: () => catalog, load, dispatchSlots, mountNovel, mountAi,
        input: id => document.getElementById(id)};
}

test('共享变量生成的按钮插入可执行模板并保存，不显示导入专用变量', () => {
    const h = harness();
    const body = h.context.buildSettingsDrawerBody();
    h.document.body.appendChild(body);
    const chips = body.querySelectorAll('.ab-var-chip');
    const tokens = chips.map(chip => chip.title);
    assert.ok(tokens.includes('{artwork_id}') && tokens.includes('{ai+}') && tokens.includes('{R18+}'));
    assert.ok(tokens.includes('{collection_name}') && tokens.includes('{collection_id}'));
    for (const token of ['series_id', 'series_name', 'series_title', 'series_order', 'username']) {
        assert.ok(tokens.includes('{' + token + '}'));
    }
    assert.ok(!tokens.includes('{extension}') && !tokens.includes('{name}'));
    const input = body.querySelector('.filename-template-controls').querySelector('input');
    input.value = 'selected_';
    chips.find(chip => chip.title === '{artwork_id}').dispatchEvent({type: 'click'});
    assert.equal(input.value, 'selected_{artwork_id}');
    assert.equal(h.writes.at(-1).fileNameTemplate, 'selected_{artwork_id}');
    assert.equal(h.context.formatFileNameBase(input.value, {artworkId: '42'}, 0, 1), 'selected_42');
});

test('更换或清空收藏夹立即刷新文件名预览，不把收藏夹写入保存的设置', () => {
    const h = harness();
    vm.runInContext("batchCollections = [{id: 7, name: '收藏/one'}, {id: 8, name: 'Two'}]; state.settings.collectionId = 7; state.settings.fileNameTemplate = '{collection_name}_{collection_id}_{artwork_id}'", h.context);
    const body = h.context.buildSettingsDrawerBody();
    h.document.body.appendChild(body);
    const preview = body.querySelector('.ab-name-preview');
    const select = body.querySelectorAll('select').find(node => node.children.some(option => option.value === '7'));
    assert.match(preview.textContent, /收藏_one_7_12345678/);
    select.value = '8';
    select.dispatchEvent({type: 'change'});
    assert.match(preview.textContent, /Two_8_12345678/);
    select.value = '';
    select.dispatchEvent({type: 'change'});
    assert.match(preview.textContent, /__12345678/);
    assert.ok(h.writes.every(value => !Object.hasOwn(value, 'collectionId')));
});

test('系列与来源变量在文件名设置中预览实际示例值', () => {
    const h = harness();
    vm.runInContext("state.settings.fileNameTemplate = '{series_id}_{series_name}_{series_title}_{series_order}_{username}'", h.context);
    const body = h.context.buildSettingsDrawerBody();
    const preview = body.querySelector('.ab-name-preview').textContent;
    assert.match(preview, /24680_.+_.+_1_.+/);
    assert.doesNotMatch(preview, /\{(?:series_id|series_name|series_title|series_order|username)\}/);
});

for (const [edits, concurrency, intervalMs] of [
    [[['concurrent', 7]], 7, 2000],
    [[['interval', 700]], 4, 700],
    [[['concurrent', 7], ['interval', 700], ['concurrent', 6]], 6, 700],
    [[['interval', 700], ['concurrent', 7], ['interval', 0]], 7, 0]
]) test('方案保存期间手动修改只更新输入字段 ' + JSON.stringify(edits), async () => {
    const h = harness(), f = require('./packet-client-fixture').fixture();
    const {context} = h;
    h.load('pixivdownload-plugin-download-workbench/src/main/resources/static/pixiv-batch/search-filters.js');
    context.applyFiltersToCurrentMode = async () => {};
    context.extraFilters = {};
    context.syncFilterButtonBadge = context.saveSearchFilterPrefs = () => {};
    const settings = f.state.settings = vm.runInContext('state.settings', context);
    settings.intervalUnit = 'ms';
    f.queue.settings.intervalMs = 500;
    f.queue.pacing = {imageDelayMs: 250, pageDelayMs: 200};
    context.PixivBatch.packets = f.api;
    let adapter;
    context.PixivDownloadProfiles = {...context.PixivDownloadProfiles, mount: (_, value) => { adapter = value; }};
    await f.mount();
    const body = context.buildSettingsDrawerBody();
    h.document.body.appendChild(body);
    context.mountAltDownloadProfiles(body);
    const entered = Promise.withResolvers(), release = Promise.withResolvers();
    f.respond(async (req, handle) => {
        if (req.method === 'PUT' && req.url.endsWith('/queue/settings')) {
            entered.resolve();
            await release.promise;
            Object.assign(f.queue.settings, req.payload);
        }
        return handle(req);
    });
    const applying = adapter.apply({settings: {concurrent: 4, interval: 2, intervalUnit: 's',
        imageDelay: 0.5, imageDelayUnit: 's', pageDelayMs: 1000}, filters: {}});
    await Promise.race([entered.promise, applying]);
    for (const [name, value] of edits) {
        const input = h.input('s-' + name);
        input.value = String(value);
        input.dispatchEvent({type: 'change'});
    }
    release.resolve();
    await applying;
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(f.queue.settings, {concurrency, intervalMs});
    assert.deepEqual([settings.concurrent, context.getIntervalMs()], [concurrency, intervalMs]);
    assert.deepEqual(f.queue.pacing, {imageDelayMs: 500, pageDelayMs: 1000});
    assert.equal(f.writes().filter(req => req.url.endsWith('/queue/settings')).length, edits.length + 1);
    f.api.close();
});

function optionsHarness() {
    const h = harness();
    const {context, document} = h;
    const alt = 'pixivdownload-plugin-download-workbench/src/main/resources/static/pixiv-batch-alt/';
    for (const name of ['../pixiv-batch/search-filters.js', 'alt-filters.js', 'alt-modes.js', 'alt-mode-discovery.js', 'alt-chrome.js']) h.load(alt + name);
    context.abIconEl = () => document.createElement('span');
    context.applyFiltersToCurrentMode = async () => {};
    h.mounts = 0;
    context.refreshAltSlots = () => { h.mounts++; };
    for (const id of ['abDownloadOptions', 'abDrawerRoot']) {
        const node = document.createElement(id === 'abDrawerRoot' ? 'dialog' : 'div');
        node.id = id;
        node.showModal = () => { node.open = true; };
        node.close = () => { node.open = false; };
        document.body.appendChild(node);
    }
    const click = node => node.dispatchEvent({type: 'click'});
    const drawer = document.getElementById('abDrawerRoot');
    vm.runInContext("state.mode = 'search'; searchState.kind = 'illust'; dockState.open = true", context);
    return Object.assign(h, {click, drawer});
}

for (const action of ['done', 'escape', 'close', 'edit', 'typing', 'typing-escape', 'auto', 'toggle-back', 'failure']) {
    test('应用方案完成前保留设置抽屉，入队使用确认后的参数 ' + action, async () => {
        const h = optionsHarness(), f = require('./packet-client-fixture').fixture();
        const {context, click, drawer, input} = h;
        const settings = f.state.settings = vm.runInContext('state.settings', context);
        Object.assign(settings, {autoStartOnEnqueue: action !== 'auto', skipHistory: false, pathOverflowAction: 'ASK'});
        context.PixivBatch.packets = f.api;
        await f.mount();
        h.catalog().profiles.push({id: 'daily', name: 'Daily', settings: {autoStartOnEnqueue: false,
            skipHistory: true, pathOverflowAction: 'CANCEL', concurrent: 6, imageDelay: 789, imageDelayUnit: 'ms'},
            filters: {tagsExact: ['tag123']}});
        const gate = Promise.withResolvers();
        const settle = () => new Promise(resolve => setImmediate(resolve));
        f.respond(async (req, handle) => {
            if (req.method === 'PUT') {
                await gate.promise;
                if (req.url.endsWith('/queue/settings')) {
                    if (action === 'failure') return Response.json({error: 'rejected'}, {status: 500});
                    f.queue.settings = req.payload;
                }
            }
            return handle(req);
        });
        context.openSettingsDrawer();
        await settle();
        const select = drawer.querySelector('.download-profiles').querySelector('select');
        select.value = 'daily';
        select.dispatchEvent({type: 'change'});
        await settle();
        assert.equal(f.writes().length, 2);
        const changeAuto = action === 'auto' || action === 'toggle-back';
        if (changeAuto) {
            const start = input('s-auto-start');
            for (const checked of action === 'auto' ? [true] : [false, true]) {
                start.checked = checked;
                start.dispatchEvent({type: 'change'});
            }
        }
        if (action === 'edit') {
            const policy = input('s-path-overflow-action');
            policy.value = 'TRUNCATE';
            policy.dispatchEvent({type: 'change'});
            const tags = input('ab-filter-tagsExact');
            tags.value = 'edited';
            tags.dispatchEvent({type: 'change'});
        }
        const typing = action.startsWith('typing');
        if (typing) {
            const tags = input('ab-filter-tagsExact');
            tags.focus();
            tags.blur = () => {
                tags.dispatchEvent({type: 'change'});
                tags.dispatchEvent({type: 'blur'});
                h.document.activeElement = h.document.body;
            };
            tags.value = 'edi';
            tags.dispatchEvent({type: 'input'});
            gate.resolve();
            await settle();
            await f.flush();
            assert.ok(input('ab-filter-tagsExact') === tags);
            tags.value = 'edited';
            tags.dispatchEvent({type: 'input'});
            if (action === 'typing') tags.blur();
        }
        if (action === 'escape' || action === 'typing-escape') drawer.onkeydown?.({key: 'Escape', preventDefault() {}, stopPropagation() {}});
        else if (action === 'close') drawer._abRequestClose();
        else click(drawer.querySelector('.ab-drawer-actions').children[0]);
        if (!typing) {
            await settle();
            assert.equal(drawer.open, true);
            gate.resolve();
        }
        await settle();
        await f.flush();
        if (action === 'failure') {
            assert.equal(drawer.open, true);
            assert.equal(drawer.querySelector('[role="status"]').dataset.tone, 'error');
            assert.equal(settings.concurrent, 2);
            assert.equal(settings.autoStartOnEnqueue, true);
            assert.equal(select.value, '');
            click(drawer.querySelector('.ab-drawer-actions').children[0]);
            await settle();
            assert.equal(drawer.open, false);
        } else {
            assert.equal(drawer.open, false);
            f.owners.set('illust', {packetSource: 'test.ids', packetDefinition: items => ({
                ids: items.map(item => item.id), skipHistory: settings.skipHistory,
                tagsExact: vm.runInContext('extraFilters.tagsExact', context)})});
            assert.equal(await f.api.enqueue([{id: '100'}]), 1);
            const submitted = f.writes().at(-1);
            assert.match(submitted.url, changeAuto ? /whenIdle=true/ : /whenIdle=false/);
            const expected = action === 'edit' || typing ? 'edited' : 'tag123';
            assert.deepEqual(submitted.payload.definition, {ids: ['100'], skipHistory: true, tagsExact: [expected]});
            assert.equal(settings.pathOverflowAction, action === 'edit' ? 'TRUNCATE' : 'CANCEL');
            assert.deepEqual([settings.concurrent, context.getImageDelayMs()], [6, 789]);
            context.openSettingsDrawer();
            await settle();
            assert.equal(drawer.querySelector('.download-profiles').querySelector('select').value, 'daily');
            assert.equal(input('ab-filter-tagsExact').value, expected);
        }
        f.api.close();
    });
}

for (const mode of ['failed', 'unknown', 'saved']) test('方案偏好响应异常时核对读回状态，保留手改和入队开关 ' + mode, async () => {
    const h = optionsHarness(), f = require('./packet-client-fixture').fixture();
    const {context, drawer} = h;
    const settings = f.state.settings = vm.runInContext('state.settings', context);
    Object.assign(settings, {autoStartOnEnqueue: false, skipHistory: false});
    context.PixivBatch.packets = f.api;
    context.flushServerState = h.flushState;
    context.BASE = '';
    await f.mount();
    h.catalog().profiles.push({id: 'daily', name: 'Daily', settings: {autoStartOnEnqueue: true, skipHistory: true,
        pathOverflowAction: 'CANCEL', concurrent: 6, imageDelay: 999, pageDelayMs: 555}, filters: {tagsExact: ['new']}});
    const fetch = context.fetch;
    const started = Promise.withResolvers(), release = Promise.withResolvers();
    let written, reads = 0;
    context.fetch = async (url, options) => {
        if (!url.endsWith('/api/batch/state')) return fetch(url, options);
        if (options.method === 'POST') {
            written = JSON.parse(options.body).state;
            started.resolve();
            await release.promise;
            if (mode === 'failed') return Response.json({code: 'batch.legacy-unreadable'}, {status: 500});
            throw new Error('lost response');
        }
        reads++;
        if (mode === 'unknown') throw new Error('offline');
        return Response.json({state: mode === 'saved' ? written : {}});
    };
    f.respond((req, handle) => {
        if (req.method === 'PUT' && req.url.endsWith('/queue/settings')) Object.assign(f.queue.settings, req.payload);
        return handle(req);
    });
    context.openSettingsDrawer();
    await new Promise(resolve => setImmediate(resolve));
    const select = drawer.querySelector('.download-profiles select') || drawer.querySelector('.download-profiles').querySelector('select');
    select.value = 'daily';
    select.dispatchEvent({type: 'change'});
    await started.promise;
    assert.equal(settings.autoStartOnEnqueue, false);
    const policy = h.input('s-path-overflow-action');
    policy.value = 'TRUNCATE';
    policy.dispatchEvent({type: 'change'});
    release.resolve();
    await new Promise(resolve => setImmediate(resolve));
    await f.flush();
    assert.equal(reads, 1);
    assert.equal(select.value, '');
    assert.equal(drawer.querySelector('.download-profiles-status').dataset.tone, 'error');
    assert.deepEqual([settings.autoStartOnEnqueue, settings.skipHistory, settings.pathOverflowAction], [false, false, 'TRUNCATE']);
    assert.deepEqual([settings.concurrent, context.getImageDelayMs(), settings.pageDelayMs], [6, 999, 555]);
    f.owners.set('illust', {packetSource: 'test.ids', packetDefinition: items => ({
        ids: items.map(item => item.id), skipHistory: settings.skipHistory})});
    assert.equal(await f.api.enqueue([{id: '100'}]), 1);
    assert.match(f.writes().at(-1).url, /whenIdle=false/);
    assert.equal(f.writes().at(-1).payload.definition.skipHistory, false);
    f.api.close();
});

for (const overwrite of [false, true]) test('读取队列节奏成功后才能保存方案，失败可重试 ' + overwrite, async () => {
    const h = optionsHarness(), f = require('./packet-client-fixture').fixture();
    const {context, drawer, click} = h;
    const settle = () => new Promise(resolve => setImmediate(resolve));
    f.state.settings = vm.runInContext('state.settings', context);
    context.PixivBatch.packets = f.api;
    context.abPrompt = async () => 'New';
    context.abConfirm = async () => true;
    if (overwrite) {
        h.saved.set('pixiv_download_profile_id', 'old');
        h.catalog().profiles.push({id: 'old', name: 'Old', settings: {pageDelayMs: 123}, filters: {}});
    }
    const gate = Promise.withResolvers();
    f.respond((req, handle) => req.url === '/api/batch/pacing' ? gate.promise : handle(req));
    await f.mount();
    context.openSettingsDrawer();
    await settle();
    const button = drawer.querySelector('[data-i18n="batch:profiles.' + (overwrite ? 'save' : 'new') + '"]');
    const original = JSON.stringify(h.catalog());
    click(button);
    await settle();
    assert.equal(JSON.stringify(h.catalog()), original);
    gate.resolve(new Response(null, {status: 503}));
    await settle();
    assert.equal(JSON.stringify(h.catalog()), original);
    f.respond((req, handle) => handle(req));
    f.queue.pacing = {imageDelayMs: 1500, pageDelayMs: 777};
    click(button);
    await settle();
    const saved = h.catalog().profiles[0].settings;
    assert.deepEqual([saved.imageDelay, saved.pageDelayMs], [1500, 777]);
    assert.equal(f.writes().length, 0);
    f.api.close();
});

test('统一设置保留分区输入，筛选即时生效且与下载参数一起保存和恢复方案', async () => {
    const h = optionsHarness();
    const {context, document, drawer, click} = h;
    context.bindDockToggle();
    click(document.getElementById('abQueueSettingsBtn'));
    assert.equal(drawer.open, true);
    assert.equal(drawer.querySelector('.ab-settings').hidden, true);
    assert.equal(drawer.querySelector('.ab-filters').hidden, false);
    assert.equal(document.getElementById('abQueueFilterBtn'), null);
    const profiles = drawer.querySelector('.download-profiles');
    assert.ok(profiles && !profiles.closest('.ab-settings') && !profiles.closest('.ab-filters'));
    const sections = drawer.querySelector('.ab-download-sections').querySelectorAll('button');
    click(sections[1]);
    const interval = drawer.querySelector('.ab-settings').querySelectorAll('input').find(input => input.type === 'number');
    const pacing = [];
    context.PixivBatch.packets = {beforeCapture: async () => {}, settingsChanged: () => false, settings: (...args) => pacing.push(args), pacing: async () => {}};
    interval.value = '7';
    interval.dispatchEvent({type: 'change'});
    assert.equal(h.writes.at(-1).interval, undefined);
    assert.equal(pacing.at(-1)[1], 7000);
    click(sections[0]);
    const tags = drawer.querySelector('[data-filter-field="tagsExact"]');
    tags.value = 'cat';
    tags.dispatchEvent({type: 'change'});
    assert.equal(h.writes.at(-1).tagsExact[0], 'cat');
    assert.equal(drawer.open, true, '修改筛选不关闭设置');
    click(sections[1]);
    click(sections[0]);
    assert.equal(drawer.querySelector('[data-filter-field="tagsExact"]'), tags);
    assert.equal(tags.value, 'cat');
    assert.equal(h.mounts, 1, '切换分区不重建贡献控件或其监听器');
    context.abPrompt = async () => 'Daily';
    context.abConfirm = async () => true;
    await new Promise(resolve => setImmediate(resolve));
    click(profiles.querySelector('[data-i18n="batch:profiles.new"]'));
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(h.catalog().profiles[0].filters.tagsExact[0], 'cat');
    assert.equal(h.catalog().profiles[0].settings.interval, 7);
    tags.value = 'dog';
    tags.dispatchEvent({type: 'change'});
    assert.equal(profiles.querySelector('.download-profiles-modified').hidden, false);
    click(profiles.querySelector('[data-i18n="batch:profiles.save"]'));
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(h.catalog().profiles[0].filters.tagsExact[0], 'dog');
    assert.equal(profiles.querySelector('.download-profiles-modified').hidden, true);
    click(drawer.querySelector('.ab-filter-heading').querySelector('.ab-btn'));
    assert.equal(tags.value, '');
    assert.equal(context.activeFilterCount(), 0);
    const select = profiles.querySelector('select');
    select.value = h.catalog().profiles[0].id;
    select.focus();
    select.dispatchEvent({type: 'change'});
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(drawer.querySelector('[data-filter-field="tagsExact"]').value, 'dog');
    assert.equal(drawer.querySelector('.ab-filters').hidden, false, '应用方案保留当前分区');
    assert.equal(drawer.querySelector('.download-profiles'), profiles, '应用方案不重建方案入口');
    assert.equal(document.activeElement, select);
    click(drawer.querySelector('.ab-drawer-actions').children[0]);
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(drawer.open, false);
    assert.equal(context.evaluateDownloadFilterSkip({tags: ['cat']}, 'illust') !== null, true);
    const queueBadge = document.getElementById('abQueueSettingsBtn').querySelector('[data-filter-badge]');
    assert.equal(queueBadge.textContent, '1');
    assert.equal(queueBadge.hidden, false);
    vm.runInContext('dockState.open = false', context);
    click(context.settingsButton());
    assert.equal(drawer.querySelector('[data-filter-field="tagsExact"]').value, 'dog');
    assert.equal(drawer.querySelector('.ab-settings').querySelectorAll('input').find(input => input.type === 'number').value, '7');
    const card = document.createElement('div');
    card.id = 'novel-settings-card';
    document.body.appendChild(card);
    context.refreshContributedSettingsVisibility();
    assert.equal(card.style.display, 'none');
    vm.runInContext('dockState.open = true', context);
    context.refreshContributedSettingsVisibility();
    assert.equal(card.style.display, '', '下载列表可设置所有活动作品类型，不受上次获取方式限制');
    const runtime = context.altQueueTypes();
    context.altQueueTypes = () => runtime;
    runtime.resolveSelectionForMode = (kind, mode) => mode === 'quick' ? kind : null;
    vm.runInContext("dockState.open = false; state.mode = QUICK_FETCH_MODE; quickState.kind = 'illust'", context);
    context.refreshContributedSettingsVisibility();
    assert.equal(card.style.display, 'none');
    vm.runInContext("quickState.drill = {type: 'user', kind: 'novel'}", context);
    context.refreshContributedSettingsVisibility();
    assert.equal(card.style.display, '', '快捷预览显示当前作品类型的插件设置');
});

test('延迟挂载的筛选项随作品类型显隐，兼容插件初始隐藏的控件', () => {
    const h = harness();
    const alt = 'pixivdownload-plugin-download-workbench/src/main/resources/static/pixiv-batch-alt/';
    for (const name of ['../pixiv-batch/search-filters.js', 'alt-filters.js']) h.load(alt + name);
    h.context.PixivBatch.queueTypes.contributionsOf = () => [{type: 'novel', extraSelector: '.plugin-filter'}];
    vm.runInContext("state.mode = 'search'; searchState.kind = 'illust'", h.context);
    const body = h.context.buildFiltersDrawerBody();
    h.document.body.appendChild(body);
    const field = h.document.createElement('input');
    field.className = 'plugin-filter';
    field.style.display = 'none';
    body.appendChild(field);
    h.dispatchSlots();
    assert.equal(field.hidden, true);
    vm.runInContext("searchState.kind = 'novel'", h.context);
    h.dispatchSlots();
    assert.equal(field.hidden, false);
    assert.equal(field.style.display, '');
});

test('计划草稿即时修改和重置筛选不改手动持久值或运行队列使用的筛选', () => {
    const h = harness();
    const {context, document} = h;
    const alt = 'pixivdownload-plugin-download-workbench/src/main/resources/static/pixiv-batch-alt/';
    for (const name of ['../pixiv-batch/search-filters.js', 'alt-filters.js']) h.load(alt + name);
    context.applyFiltersToCurrentMode = async () => {};
    context.PixivBatch.queueTypes.filtersFor = () => null;
    vm.runInContext(`
        extraFilters.tagsExact = ['manual'];
        saveSearchFilterPrefs(extraFilters);
        scheduleState.editing = {settings: {...state.settings}, original: {filters: extraFilters}};
        extraFilters = defaultSearchFilters();
    `, context);
    const before = h.saved.get('pixiv_search_filters');
    const body = context.buildFiltersDrawerBody();
    document.body.appendChild(body);
    const tags = body.querySelector('[data-filter-field="tagsExact"]');
    tags.value = 'draft';
    tags.dispatchEvent({type: 'change'});
    assert.equal(vm.runInContext('extraFilters.tagsExact[0]', context), 'draft');
    assert.equal(h.saved.get('pixiv_search_filters'), before);
    assert.equal(context.evaluateDownloadFilterSkip({tags: ['manual']}, 'illust'), null);
    assert.notEqual(context.evaluateDownloadFilterSkip({tags: ['draft']}, 'illust'), null);
    body.querySelector('.ab-filter-heading').querySelector('.ab-btn').dispatchEvent({type: 'click'});
    assert.equal(tags.value, '');
    assert.equal(context.activeFilterCount(), 0);
    assert.equal(h.saved.get('pixiv_search_filters'), before);
    assert.notEqual(context.evaluateDownloadFilterSkip({tags: ['draft']}, 'illust'), null);
});

test('文件名预览跟随输入，变量按需展开，插入和键盘收起保留模板与焦点', () => {
    const h = harness();
    const body = h.context.buildSettingsDrawerBody();
    h.document.body.appendChild(body);
    const input = body.querySelector('.filename-template-controls').querySelector('input');
    const preview = body.querySelector('.ab-name-preview');
    const variables = body.querySelector('.ab-template-variables');
    assert.equal(!!variables.open, false);
    const label = body.querySelectorAll('label').find(node => node.htmlFor === input.id);
    assert.ok(label, '模板标签关联可编辑输入框');
    assert.ok(input.getAttribute('aria-describedby').split(' ').includes(preview.id));
    const hint = label.parentElement.querySelector('[role="tooltip"]');
    const helpButton = label.parentElement.querySelector('button');
    assert.equal(hint.getAttribute('popover'), 'manual');
    assert.equal(helpButton.getAttribute('aria-describedby'), hint.id);
    assert.equal(label.contains(helpButton), false, '说明按钮不参与标签激活');
    assert.ok(input.getAttribute('aria-describedby').split(' ').includes(hint.firstChild.id));
    const pathAction = body.querySelector('#s-path-overflow-action');
    assert.ok(h.document.getElementById(pathAction.getAttribute('aria-describedby')));
    const before = h.writes.length;
    input.value = 'draft_{artwork_id}';
    input.dispatchEvent({type: 'input'});
    assert.ok(preview.textContent.includes('draft_12345678'));
    assert.equal(h.writes.length, before, '预览不提前持久化输入');
    variables.open = true;
    variables.querySelectorAll('button').find(node => node.title === '{author_id}').dispatchEvent({type: 'click'});
    assert.equal(h.writes.at(-1).fileNameTemplate, 'draft_{artwork_id}{author_id}');
    assert.equal(h.document.activeElement, input);
    input.setSelectionRange(0, 5);
    variables.querySelectorAll('button').find(node => node.title === '{series_name}').dispatchEvent({type: 'click'});
    assert.equal(h.writes.at(-1).fileNameTemplate, '{series_name}_{artwork_id}{author_id}');
    assert.equal(input.selectionStart, '{series_name}'.length);
    assert.equal(input.selectionEnd, input.selectionStart);
    assert.equal(h.document.activeElement, input);
    let stopped = false;
    variables.dispatchEvent({type: 'keydown', key: 'Escape', preventDefault() {}, stopPropagation() { stopped = true; }});
    assert.equal(variables.open, false);
    assert.equal(stopped, true);
    assert.equal(h.document.activeElement, variables.querySelector('summary'));
});

test('历史检查子项随开关展开且收起时保留已选参数', () => {
    const h = harness();
    const body = h.context.buildSettingsDrawerBody();
    h.document.body.appendChild(body);
    // 按内容定位历史分组，不依赖分组顺序。
    const section = Array.from(body.querySelectorAll('.ab-settings-section')).find(node => node.querySelector('.ab-settings-dependent'));
    const dependent = section.querySelector('.ab-settings-dependent');
    const toggle = section.querySelector('input');
    toggle.checked = true;
    toggle.dispatchEvent({type: 'change'});
    assert.equal(dependent.hidden, false);
    const verify = dependent.querySelector('input');
    verify.checked = true;
    verify.dispatchEvent({type: 'change'});
    toggle.checked = false;
    toggle.dispatchEvent({type: 'change'});
    assert.equal(dependent.hidden, true);
    assert.equal(h.writes.at(-1).verifyHistoryFiles, true);
});

test('计划草稿的作品间隔和并发按调度契约校验', () => {
    const h = harness();
    const settings = vm.runInContext('scheduleState.editing = {settings: {...state.settings, intervalUnit:"ms"}}; scheduleState.editing.settings', h.context);
    h.document.body.appendChild(h.context.buildSettingsDrawerBody());
    for (const [name, value] of [['interval', 5400000], ['concurrent', 17], ['concurrent', 32], ['concurrent', 256]]) {
        const input = h.input('s-' + name);
        input.value = String(value);
        input.dispatchEvent({type: 'change'});
        assert.equal(settings[name], value);
    }
    assert.equal(h.writes.length, 0);
});

test('翻页输入期间方案回执先到，重输的默认值仍显式提交', () => {
    const h = harness(), writes = [];
    h.context.PixivBatch.packets = {pacing: v => writes.push(v.pageDelayMs)};
    h.document.body.appendChild(h.context.buildSettingsDrawerBody());
    const page = h.input('s-page-delay');
    page.value = page.defaultValue;
    page.dispatchEvent({type: 'input'});
    vm.runInContext('state.settings.pageDelayMs = 555', h.context);
    page.dispatchEvent({type: 'blur'});
    assert.deepEqual(writes, [Number(page.defaultValue)]);
});

test('非法数字不改变队列，按当前单位保存有效间隔和整数并发', () => {
    const h = harness(), calls = [];
    h.context.PixivBatch.packets = {settings: (...values) => calls.push(values), pacing: values => calls.push({...values})};
    const s = vm.runInContext('state.settings', h.context);
    Object.assign(s, {imageDelay: 1500, imageDelayUnit: 'ms', interval: 2, intervalUnit: 's', concurrent: 4});
    h.document.body.appendChild(h.context.buildSettingsDrawerBody());
    const edit = (id, value) => {
        const input = h.input('s-' + id);
        input.value = value;
        input.dispatchEvent({type: 'input'});
        input.dispatchEvent({type: 'change'});
        input.dispatchEvent({type: 'blur'});
        return Number(input.value);
    };
    for (const value of ['-1', '1e', '', '2147483648']) assert.equal(edit('image-delay', value), 1500);
    for (const value of ['-3', '3600.001', '']) assert.equal(edit('interval', value), 2);
    for (const value of ['3.9', '0', '17', '']) assert.equal(edit('concurrent', value), 4);
    assert.deepEqual(calls, []);
    edit('image-delay', '789');
    h.input('s-image-delay-unit').click();
    assert.equal(Number(h.input('s-image-delay').value), 0.789);
    edit('image-delay', '1.125');
    edit('interval', '0.789');
    edit('concurrent', '1e1');
    assert.deepEqual(calls, [{imageDelayMs: 789}, {imageDelayMs: 1125}, [undefined, 789], [10]]);
});

for (const end of [3, -1]) test('重输自动翻页默认值只固定一次，清空恢复自动 ' + end, () => {
    const h = harness(), calls = [];
    h.context.PixivBatch.packets = {pacing: values => calls.push(values.pageDelayMs)};
    vm.runInContext("isAdmin=true; state.mode='search'; searchState.submode='batch'; searchState.endPage=" + end, h.context);
    h.document.body.appendChild(h.context.buildSettingsDrawerBody());
    const page = h.input('s-page-delay');
    const value = Number(page.defaultValue);
    const fire = type => page.dispatchEvent({type});
    page.focus();
    fire('blur');
    assert.deepEqual(calls, []);
    page.focus();
    page.value = '';
    fire('input');
    page.value = page.defaultValue;
    fire('input');
    fire('blur');
    fire('blur');
    assert.deepEqual(calls, [value]);
    page.value = '';
    fire('input');
    fire('change');
    fire('blur');
    assert.deepEqual(calls, [value, null]);
});

test('聚焦不阻止后端回填，正在编辑时保留输入，失焦后恢复最新值', async () => {
    const h = harness(), f = require('./packet-client-fixture').fixture();
    const gate = Promise.withResolvers();
    const settle = () => new Promise(resolve => setImmediate(resolve));
    f.state.settings = vm.runInContext('state.settings', h.context);
    f.c.document = h.document;
    h.context.PixivBatch.packets = f.api;
    h.document.body.appendChild(h.context.buildSettingsDrawerBody());
    const image = h.input('s-image-delay'), page = h.input('s-page-delay');
    f.respond((req, handle) => req.url === '/api/batch/pacing' ? gate.promise : handle(req));
    image.focus();
    await f.mount();
    gate.resolve({imageDelayMs: 1500, pageDelayMs: 2350});
    await settle();
    image.dispatchEvent({type: 'blur'});
    assert.equal(Number(image.value), 1500);
    page.focus();
    page.value = '35';
    page.dispatchEvent({type: 'input'});
    f.respond((req, handle) => handle(req));
    f.queue.pacing = {imageDelayMs: 2000, pageDelayMs: 832};
    await f.api.pacing();
    assert.equal(page.value, '35');
    page.dispatchEvent({type: 'blur'});
    assert.equal(Number(page.value), 832);
    image.focus();
    image.value = '2001';
    image.dispatchEvent({type: 'input'});
    f.respond((req, handle) => req.method === 'PUT' ? new Response(null, {status: 400}) : handle(req));
    image.dispatchEvent({type: 'change'});
    await settle();
    image.dispatchEvent({type: 'blur'});
    assert.equal(Number(image.value), 2000);
    h.input('s-image-delay-unit').click();
    assert.equal(Number(image.value), 2);
    f.api.close();
});

test('另一页改过间隔后，清空仍提交自动值；显式零、失败回读和单位切换互不影响', async () => {
    const h = harness();
    const {fixture} = require('./packet-client-fixture');
    const first = fixture(), other = fixture();
    const wait = () => new Promise(resolve => setImmediate(resolve));
    const defaults = h.context.PixivBatch.pixivScheduleDefaults.search;
    first.state.settings = vm.runInContext("state.mode = 'search'; searchState.submode = 'batch'; searchState.endPage = -1; state.settings", h.context);
    first.c.document.getElementById = id => h.input(id);
    h.context.PixivBatch.packets = first.api;
    other.queue.pacing = first.queue.pacing = {imageDelayMs: 1250, pageDelayMs: null};
    await first.mount();
    await other.mount();
    await wait();
    h.document.body.appendChild(h.context.buildSettingsDrawerBody());
    const page = h.input('s-page-delay');
    page.reportValidity = () => true;
    Object.defineProperty(page, 'valueAsNumber', {get: () => Number(page.value)});
    const edit = async value => {
        page.value = value;
        page.dispatchEvent({type: 'change'});
        await wait();
    };
    assert.equal(Number(page.value), defaults.incrementalPageDelayMs);
    await other.api.pacing({imageDelayMs: 672, pageDelayMs: 321});
    await edit('');
    assert.deepEqual(first.writes().map(req => req.payload), [{pageDelayMs: null}]);
    assert.deepEqual(other.queue.pacing, {imageDelayMs: 672, pageDelayMs: null});
    assert.equal(Number(page.value), defaults.incrementalPageDelayMs);
    h.input('s-interval-unit').dispatchEvent({type: 'click'});
    h.input('s-image-delay-unit').dispatchEvent({type: 'click'});
    await wait();
    assert.equal(first.writes().length, 1);
    await edit('0');
    assert.deepEqual(first.writes().at(-1).payload, {pageDelayMs: 0});
    assert.equal(first.state.settings.pageDelayMs, 0);
    await other.api.pacing({pageDelayMs: 900});
    first.respond((request, handle) => request.method === 'PUT' ? new Response(null, {status: 503}) : handle(request));
    await edit('');
    assert.equal(Number(page.value), 900);
    assert.equal(first.state.settings.pageDelayMs, 900);
    assert.equal(first.messages.at(-1).tone, 'error');
});

test('翻页间隔直接填入模式默认值，保留显式零且打开设置不写回', () => {
    const h = harness();
    const defaults = h.context.PixivBatch.pixivScheduleDefaults.search;
    const input = () => h.context.buildSettingsDrawerBody().querySelector('#s-page-delay');
    assert.equal(input().value, String(defaults.fixedPageDelayMs));
    vm.runInContext("state.mode = 'search'; searchState.submode = 'batch'; searchState.endPage = -1", h.context);
    assert.equal(input().value, String(defaults.incrementalPageDelayMs));
    vm.runInContext('state.settings.pageDelayMs = 0', h.context);
    assert.equal(String(input().value), '0');
    vm.runInContext("state.settings.pageDelayMs = null; searchState.submode = 'search'", h.context);
    assert.equal(input().value, String(defaults.fixedPageDelayMs));
    assert.equal(h.writes.length, 0);
});

test('自动开始下载开关默认关闭，保存后重开恢复，计划编辑和非管理员不显示', () => {
    const h = harness();
    let body = h.context.buildSettingsDrawerBody();
    let input = body.querySelector('#s-auto-start');
    assert.equal(input.checked, false);
    input.checked = true;
    input.dispatchEvent({type: 'change'});
    assert.equal(h.writes.at(-1).autoStartOnEnqueue, true);
    h.context.storeGet = () => JSON.stringify(h.writes.at(-1));
    vm.runInContext('state.settings.autoStartOnEnqueue = false', h.context);
    h.context.loadSettings();
    body = h.context.buildSettingsDrawerBody();
    assert.equal(body.querySelector('#s-auto-start').checked, true);
    vm.runInContext('isAdmin = false', h.context);
    assert.equal(h.context.buildSettingsDrawerBody().querySelector('#s-auto-start'), null);
    vm.runInContext('isAdmin = true; scheduleState.editing = {task: {name: "demo"}, settings: {...state.settings}}', h.context);
    h.context.withScheduleEditSettings = action => action();
    assert.equal(h.context.buildSettingsDrawerBody().querySelector('#s-auto-start'), null);
});

test('设置抽屉仅保留贡献锚点，缺席小说与 AI 时不伪造设置', () => {
    const h = harness();
    const body = h.context.buildSettingsDrawerBody();
    assert.equal(body.querySelector('#novel-settings-card'), null);
    assert.equal(body.querySelector('#s-novel-auto-translate'), null);
    assert.ok(body.querySelector('template[data-qt-slot="settings-card"]'));
});

test('设置抽屉通过当前队列运行时挂载格式选项，缺席时仍可打开', () => {
    const h = harness();
    let mounted;
    h.context.altQueueTypes = () => ({contributionsOf: () => [{mount: root => { mounted = root; }}]});
    const body = h.context.buildSettingsDrawerBody();
    assert.equal(mounted, body.querySelector('#type-output-settings'));
    assert.ok(mounted);
    h.context.altQueueTypes = () => null;
    assert.ok(h.context.buildSettingsDrawerBody());
});

test('真实小说片段绑定同一设置模型，重开与换代恢复值且旧监听失效', () => {
    const h = harness();
    const owner = h.mountNovel();
    const format = h.input('s-novel-format');
    assert.equal(format.value, 'txt');
    format.value = 'html';
    format.dispatchEvent({type: 'change'});
    const merge = h.input('s-novel-merge');
    assert.equal(h.input('s-novel-merge-format-row').style.display, 'none');
    merge.checked = true;
    merge.dispatchEvent({type: 'change'});
    assert.equal(h.input('s-novel-merge-format-row').style.display, '');
    assert.equal(h.writes.at(-1).mergeNovelSeries, true);
    assert.equal(h.writes.at(-1).novelFormat, 'html');
    h.dispatchSlots();
    const count = h.writes.length;
    format.dispatchEvent({type: 'change'});
    assert.equal(h.writes.length, count + 1, '重复挂载不叠加监听');
    owner.revoke();
    format.value = 'epub';
    format.dispatchEvent({type: 'change'});
    assert.equal(h.writes.length, count + 1);
    h.mountNovel();
    assert.equal(h.input('s-novel-format').value, 'html');
    vm.runInContext("state.mode = 'search'; searchState.kind = 'illust'", h.context);
    h.dispatchSlots();
    assert.equal(h.input('novel-settings-card').style.display, 'none');
    vm.runInContext("searchState.kind = 'novel'", h.context);
    h.dispatchSlots();
    assert.equal(h.input('novel-settings-card').style.display, '');
});

test('AI 贡献自行挂载并持久化，仅管理员可改，撤回不清空偏好或保留旧处理器', () => {
    const h = harness();
    h.mountNovel();
    assert.equal(h.input('s-novel-auto-translate'), null);
    const listeners = h.events.listenerCount('pixivbatch:slotsrendered');
    const owner = h.mountAi();
    assert.ok(h.input('s-novel-merge-format-hint').closest('[role="tooltip"]'));
    assert.ok(h.input('s-novel-translate-hint').closest('[role="tooltip"]'));
    assert.equal(h.events.listenerCount('pixivbatch:slotsrendered'), listeners + 1);
    const toggle = h.input('s-novel-auto-translate');
    toggle.checked = true;
    toggle.dispatchEvent({type: 'change'});
    assert.equal(h.input('s-novel-translate-lang-row').style.display, '');
    const lang = h.input('s-novel-translate-lang');
    lang.value = 'english';
    lang.dispatchEvent({type: 'change'});
    assert.equal(h.writes.at(-1).novelTranslateLang, '');
    lang.value = 'custom-language';
    lang.dispatchEvent({type: 'input'});
    assert.equal(h.writes.at(-1).novelTranslateLang, 'custom-language');
    const count = h.writes.length;
    owner.revoke();
    assert.equal(h.events.listenerCount('pixivbatch:slotsrendered'), listeners);
    h.dispatchSlots();
    assert.equal(h.input('s-novel-auto-translate'), null);
    toggle.checked = false;
    toggle.dispatchEvent({type: 'change'});
    lang.value = 'stale-language';
    lang.dispatchEvent({type: 'input'});
    assert.equal(h.writes.length, count);
    vm.runInContext('isAdmin = false', h.context);
    const replacement = h.mountAi();
    assert.equal(h.input('s-novel-auto-translate-row').style.display, 'none');
    assert.equal(h.input('s-novel-auto-translate').checked, true);
    assert.equal(h.input('s-novel-translate-lang').value, 'custom-language');
    h.input('s-novel-auto-translate').dispatchEvent({type: 'change'});
    assert.equal(h.writes.length, count);
    replacement.revoke();
    assert.equal(h.events.listenerCount('pixivbatch:slotsrendered'), listeners);
});
