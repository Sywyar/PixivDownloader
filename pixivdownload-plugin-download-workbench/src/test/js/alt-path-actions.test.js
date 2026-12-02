'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const root = path.join(__dirname, '../../main/resources/static');

const {packetPage} = require('./pixiv-packet-fixture');

function harness() {
    const context = vm.createContext({AbortController, BASE: '', bt: key => key, console,
        window: {addEventListener() {}, PixivBatch: {queueTypes: {}}, PixivBatchAlt: {state: {}, settings: {}, engine: {}}},
        setTimeout, clearTimeout, getCookie: () => ''});
    for (const file of ['pixiv-batch/queue-display.js', 'pixiv-batch/pixiv-schedule-defaults.js', 'pixiv-batch/media-settings.js', 'pixiv-batch/batch-download-defaults.js', 'pixiv-batch/state-storage.js', 'pixiv-batch-alt/alt-state.js', 'pixiv-batch/filename-template.js', 'pixiv-batch-alt/alt-settings.js',
        'pixiv-batch/batch-archive.js', 'pixiv-batch-alt/alt-engine.js', 'pixiv-batch/batch-path-actions.js']) {
        vm.runInContext(fs.readFileSync(path.join(root, file), 'utf8'), context, {filename: file});
    }
    vm.runInContext("isAdmin = true; state.settings.skipHistory = false; state.settings.interval = 0;", context);
    return {context, state: vm.runInContext('state', context)};
}

test('新版设置保存与重载保留默认行为，未知值回退询问', () => {
    const h = harness();
    assert.equal(h.state.settings.pathOverflowAction, 'ASK');
    h.state.settings.pathOverflowAction = 'DEFAULT_NAME';
    h.context.saveSettings();
    h.state.settings.pathOverflowAction = 'ASK';
    h.context.loadSettings();
    assert.equal(h.state.settings.pathOverflowAction, 'DEFAULT_NAME');
    h.state.settings.pathOverflowAction = 'INVALID';
    h.context.saveSettings();
    h.context.loadSettings();
    assert.equal(h.state.settings.pathOverflowAction, 'ASK');
});

test('新版下载设置经共用来源模块存入计划快照', () => {
    const h = harness();
    let initializer, source;
    h.context.window.PixivBatch.scheduleSources = {registerModule: (_url, value) => { initializer = value; }};
    h.context.document = {getElementById: id => id === 'user-id-input' ? {value: '42'} : null};
    h.context.getSearchFiltersFromUI = () => ({});
    h.context.defaultNovelTranslateLang = () => 'en-US';
    h.context.syncSettings = h.context.saveSettings;
    vm.runInContext(fs.readFileSync(path.join(root, 'pixiv-batch/pixiv-schedule-sources.js'), 'utf8'), h.context);
    initializer({descriptors: [{sourceType: 'user-new'}], registerSource: (_id, value) => { source = value; }});
    for (const value of ['ASK', 'TRUNCATE', 'DEFAULT_NAME', 'CANCEL']) {
        h.state.settings.pathOverflowAction = value;
        Object.assign(h.state.settings, {imageFormats: 'png,webp', ugoiraFormats: 'zip,gif',
            mediaQuality: 73, mediaWebpLossless: true, mediaMaximumEdge: 1920});
        const snapshot = JSON.parse(JSON.stringify(source.capture({mode: 'user'}).params));
        assert.equal(snapshot.download.pathOverflowAction, value);
        assert.equal(snapshot.download.imageFormats, 'png,webp');
        assert.equal(snapshot.download.ugoiraFormats, 'zip,gif');
        assert.equal(snapshot.download.mediaQuality, 73);
        assert.equal(snapshot.download.mediaWebpLossless, true);
        assert.equal(snapshot.download.mediaMaximumEdge, 1920);
        h.context.document.querySelector = () => null;
        h.context.window.PixivBatch.queueTypes.contributionsOf = () => [];
        for (const name of ['switchMode', 'applyKindSwitcherUI', 'updateMergeFormatVisibility',
            'updateNovelTranslateVisibility', 'setSearchFiltersUI', 'applyNovelSettingsVisibility',
            'updateExtraFiltersCardVisibility']) h.context[name] = () => {};
        h.context.normalizeSearchFilters = value => value;
        Object.assign(h.state.settings, {mediaQuality: 30, mediaWebpLossless: false, mediaMaximumEdge: 0});
        source.restore({paramsJson: JSON.stringify(snapshot)});
        assert.equal(h.state.settings.mediaQuality, 73);
        assert.equal(h.state.settings.mediaWebpLossless, true);
        assert.equal(h.state.settings.mediaMaximumEdge, 1920);
    }
});

test('media and path settings are sealed with each Packet', async t => {
    const f = await packetPage('pixiv-batch-alt.html');
    t.after(f.close);
    const saved = {imageFormats: 'webp', ugoiraFormats: 'zip,webp', mediaQuality: 73,
        mediaWebpLossless: true, mediaMaximumEdge: 1280, pathOverflowAction: 'DEFAULT_NAME'};
    Object.assign(f.c.state.settings, saved);
    const input = [{id: '42', kind: 'illust', rawMetaJson: '{"private":"preview-only"}'}];
    assert.equal(await f.batch.packets.enqueue(input), 1);
    f.c.state.settings.pathOverflowAction = 'CANCEL';
    assert.equal(await f.batch.packets.enqueue(input), 1);
    for (const [key, value] of Object.entries(saved)) assert.equal(f.writes[0].data.definition.download[key], value);
    assert.equal(f.writes[1].data.definition.download.pathOverflowAction, 'CANCEL');
    assert.ok(f.writes.every(r => !r.body.includes('preview-only')));
});
