'use strict';

// 旧版浏览器下载队列由后端保留在待迁移文件中。页面只提示数量，由用户选择导入为候选包或丢弃；
// 打开页面不触发任何写入。导入按作品类型交给各类型的 packetDefinition，已完成和已跳过的记录不导入。
window.PixivBatch.legacyQueue = (() => {
    const endpoint = '/api/batch/legacy-queue';
    const PAGE = 200, CHUNK = 1000;
    const FINISHED = new Set(['completed', 'skipped']);
    let info = null, busy = false, controller = null;

    async function call(path, method = 'GET', body) {
        const response = await fetch(BASE + endpoint + path, {method, credentials: 'same-origin', signal: controller.signal,
            headers: {Accept: 'application/json', ...(body === undefined ? {} : {'Content-Type': 'application/json'})},
            body: body === undefined ? undefined : JSON.stringify(body)});
        if (!response.ok) {
            const error = await response.json().catch(() => ({}));
            throw Object.assign(new Error(error.error || error.message || 'HTTP ' + response.status), {code: error.code});
        }
        return response.status === 204 ? null : response.json();
    }
    function report(error) {
        if (error?.name !== 'AbortError') setDockStatus(error.message, 'error');
    }
    function keyOf(item) {
        return {kind: item.kind || 'illust', id: String(item.id)};
    }
    // 由旧队列指纹和分片序号确定提交 ID：中途失败后重试同一批，后端返回原回执，不重复入队。
    // 四个不同种子的 32 位 FNV-1a 拼成 128 位，只作幂等键，不承担安全职责。
    function stableId(text) {
        const hex = [0x811c9dc5, 0x9e3779b9, 0x85ebca6b, 0xc2b2ae35].map(seed => {
            let hash = seed >>> 0;
            for (let i = 0; i < text.length; i++) hash = Math.imul(hash ^ text.charCodeAt(i), 0x01000193) >>> 0;
            return hash.toString(16).padStart(8, '0');
        }).join('');
        return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
    }

    async function refresh() {
        controller?.abort();
        controller = new AbortController();
        try {
            const page = await call('?offset=0&limit=1');
            info = page?.total > 0 ? {total: page.total, fingerprint: page.fingerprint} : null;
        } catch (error) {
            info = null;
            report(error);
        }
        render();
    }
    async function readAll() {
        const items = [];
        let fingerprint = null;
        for (let offset = 0; ; offset += PAGE) {
            const page = await call('?offset=' + offset + '&limit=' + PAGE);
            if (fingerprint !== null && page.fingerprint !== fingerprint) throw new Error(bt('legacy.changed', '旧版队列已被其他页面修改，请重试'));
            fingerprint = page.fingerprint;
            items.push(...page.items);
            if (offset + PAGE >= page.total) return {items, fingerprint};
        }
    }
    async function remove(keys, fingerprint) {
        for (let offset = 0; offset < keys.length; offset += PAGE) {
            const next = await call('/remove', 'POST', {fingerprint, keys: keys.slice(offset, offset + PAGE)});
            fingerprint = next.fingerprint;
        }
    }
    async function importAll() {
        if (busy || !info) return;
        busy = true;
        render();
        try {
            const {items, fingerprint} = await readAll();
            const runtime = window.PixivBatch.queueTypes;
            const done = [], kept = [], groups = new Map();
            for (const item of items) {
                if (FINISHED.has(item.status)) { done.push(keyOf(item)); continue; }
                const source = runtime.get(item.kind || 'illust')?.packetSource;
                if (!source) { kept.push(item); continue; }
                if (!groups.has(source)) groups.set(source, []);
                groups.get(source).push({...item, kind: item.kind || 'illust'});
            }
            const imported = [];
            let added = 0, chunk = 0;
            for (const [source, works] of groups) {
                for (let offset = 0; offset < works.length; offset += CHUNK, chunk++) {
                    const slice = works.slice(offset, offset + CHUNK);
                    let accepted = false;
                    added += await window.PixivBatch.packets.enqueue(slice, {manual: true,
                        submissionId: stableId(fingerprint + ':' + source + ':' + chunk), onAccepted() { accepted = true; }});
                    // enqueue 已在下载坞显示失败原因，这里只停止；已接收的分片仍在待迁移文件里，重试时按同一提交 ID 去重。
                    if (!accepted) throw Object.assign(new Error('Legacy import stopped'), {name: 'AbortError'});
                    imported.push(...slice.map(keyOf));
                }
            }
            await remove([...imported, ...done], fingerprint);
            abToast('success', bt('legacy.imported', '已从旧版队列加入 {count} 个作品到候选包', {count: added}));
            if (kept.length) setDockStatus({key: 'legacy.kept', args: {count: kept.length}}, 'info');
        } catch (error) {
            report(error);
        } finally {
            busy = false;
            await refresh();
        }
    }
    async function discard() {
        if (busy || !info) return;
        if (!await abConfirm('legacy.confirm-discard', '丢弃旧版队列中的 {count} 个作品？已下载的文件不受影响。', {count: info.total},
            {danger: true, confirmLabel: bt('legacy.discard', '丢弃')})) return;
        busy = true;
        render();
        try {
            await call('?fingerprint=' + encodeURIComponent(info.fingerprint), 'DELETE');
        } catch (error) {
            report(error);
        } finally {
            busy = false;
            await refresh();
        }
    }

    function build() {
        const wrap = el('div', 'ab-legacy-queue');
        wrap.id = 'abLegacyQueue';
        wrap.hidden = true;
        const text = el('span', 'ab-legacy-queue-text');
        const importButton = packetActionButton('abLegacyImport', 'download', () => bt('legacy.import', '导入'), () => importAll(), true);
        bindAltText(importButton, () => bt('legacy.import.title', '把未完成的作品加入候选包，不会自动开始下载'), 'title');
        const discardButton = packetActionButton('abLegacyDiscard', 'trash', () => bt('legacy.discard', '丢弃'), () => discard());
        // 两个按钮作为一组换行，窄屏时不会只把“丢弃”挤到下一行。
        const actions = el('span', 'ab-legacy-queue-actions');
        actions.append(importButton, discardButton);
        // 图标与文字同在一组，放大字号换行时图标不会单独占一行。
        const label = el('span', 'ab-legacy-queue-label');
        label.append(abIconEl('clock'), text);
        wrap.append(label, actions);
        return wrap;
    }
    function render() {
        const wrap = document.getElementById('abLegacyQueue');
        if (!wrap) return;
        // 没有旧版队列时整条收起，不占位。
        wrap.hidden = !info;
        if (!info) return;
        bindAltText(wrap.querySelector('.ab-legacy-queue-text'), () => bt('legacy.found', '旧版队列 {count} 个作品', {count: info?.total || 0}));
        for (const button of wrap.querySelectorAll('button')) button.disabled = busy;
        if (busy) wrap.setAttribute('aria-busy', 'true');
        else wrap.removeAttribute('aria-busy');
    }
    function close() {
        controller?.abort();
        controller = null;
    }
    window.addEventListener('pagehide', close);
    window.addEventListener('pageshow', event => { if (event.persisted) refresh(); });
    return {build, refresh, render, close};
})();
