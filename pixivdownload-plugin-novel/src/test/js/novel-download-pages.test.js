'use strict';

const assert = require('node:assert/strict');
const {test} = require('node:test');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const vm = require('node:vm');

const workbench = resolve(__dirname,
    '../../../../pixivdownload-plugin-download-workbench/src/main/resources/static');
const {packetPage} = require('../../../../pixivdownload-plugin-download-workbench/src/test/js/pixiv-packet-fixture');

function pageContext(page, fetch) {
    const context = vm.createContext({
        fetch, TextDecoder, Uint8Array, QUICK_FETCH_MODE: 'quick-fetch', SINGLE_IMPORT_MODE: 'single-import',
        window: {addEventListener() {}, PixivBatch: {}, PixivBatchAlt: {settings: {}}},
        document: {
            getElementById: () => ({style: {}, appendChild() {}}),
            createElement: () => ({})
        }
    });
    const html = readFileSync(resolve(workbench, page), 'utf8');
    // 由实际页面依赖加载网络与设置模块，防止测试自行补入页面遗漏的函数。
    for (const [, src] of html.matchAll(/<script\b[^>]*\bsrc="([^"]+)"/g)) {
        if (!/\/(batch-(fetch-json|archive|download-quota|settings)|settings-context|alt-settings|filename-template|queue-display)\.js$/.test(src)) continue;
        vm.runInContext(readFileSync(resolve(workbench, '.' + src), 'utf8'), context,
            {filename: src});
    }
    return context;
}

for (const page of ['pixiv-batch.html', 'pixiv-batch-alt.html']) {
    test(page + ' binds the novel source, format, series and translation options once per submission', async t => {
        const f = await packetPage(page);
        t.after(f.close);
        const item = {id: 'n42', novelId: '42', kind: 'novel', source: 'series-novel', mergeAfterSeriesId: 8};
        const settings = f.c.state.settings;
        Object.assign(settings, {collectionId: 7, mergeNovelSeries: true, mergeNovelFormat: 'epub',
            novelAutoTranslate: true, novelTranslateLang: 'en-US', novelTranslateSeg: 80});
        for (const format of ['epub', 'html', 'txt']) {
            settings.novelFormat = format;
            assert.equal(await f.batch.packets.enqueue([item]), 1);
            const {source, download} = f.writes.at(-1).data.definition;
            assert.deepEqual(source.works, [{id: '42', kind: 'novel', mergeAfterSeriesId: '8', acquisitionMode: 'series'}]);
            assert.equal(download.collectionId, 7);
            assert.equal(download.novelFormat, format);
            assert.equal(download.novelMerge, true);
            assert.equal(download.novelMergeFormat, 'epub');
            assert.equal(download.novelAutoTranslate, true);
            assert.equal(download.novelTranslateLanguage, 'en-US');
            assert.equal(download.novelTranslateSegmentSize, 80);
        }
        assert.ok(f.writes.every(r => r.url === '/api/download/batches'));
    });
}

test('流式 JSON 保留错误响应与取消信号，不把失败读取当成成功', async () => {
    const denied = Response.json({error: 'denied'}, {status: 403});
    const context = pageContext('pixiv-batch-alt.html', async () => denied);
    assert.equal(await context.fetchJsonWithProgress('/meta', {}), denied);
    const controller = new AbortController();
    const canceled = new DOMException('Canceled', 'AbortError');
    context.fetch = async (_url, options) => {
        assert.equal(options.signal, controller.signal);
        return new Response(new ReadableStream({start(stream) {
            controller.signal.addEventListener('abort', () => stream.error(canceled));
        }}));
    };
    const pending = context.fetchJsonWithProgress('/meta', {signal: controller.signal});
    controller.abort();
    await assert.rejects(pending, error => error === canceled);
    const fallback = {ok: true, status: 200, body: null, json: async () => ({title: 'Fallback'})};
    context.fetch = async () => fallback;
    assert.equal(await context.fetchJsonWithProgress('/meta', {}), fallback);
});

test('新版收藏夹请求随任务取消，失效结果不覆盖设置；无权限时清空选择', async () => {
    const controller = new AbortController();
    const context = pageContext('pixiv-batch-alt.html', async (_url, options) => {
        assert.equal(options.signal, controller.signal);
        return {ok: true, json: async () => {
            controller.abort();
            return {collections: []};
        }};
    });
    Object.assign(context, {BASE: '', appMode: 'solo', isAdmin: true,
        state: {settings: {collectionId: 7}}});
    await assert.rejects(context.refreshBatchCollections({
        signal: controller.signal, assertActive() {controller.signal.throwIfAborted();}
    }), {name: 'AbortError'});
    assert.equal(context.state.settings.collectionId, 7);
    context.fetch = async () => Response.json({error: 'denied'}, {status: 403});
    assert.equal((await context.refreshBatchCollections()).collectionId, null);
    assert.equal(context.state.settings.collectionId, null);
});
