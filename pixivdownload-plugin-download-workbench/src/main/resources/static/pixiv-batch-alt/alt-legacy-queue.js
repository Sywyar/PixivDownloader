'use strict';

// 旧版浏览器下载队列由后端保留在待迁移文件中。页面只提示数量，由用户选择导入为候选包或丢弃；
// 打开页面不触发任何写入。导入按作品类型交给各类型的 packetDefinition，已完成和已跳过的记录不导入。
window.PixivBatch.legacyQueue = (() => {
    const endpoint = '/api/batch/legacy-queue';
    const PAGE = 200, CHUNK = 1000, MAX_APPEND_REFUSALS = 10;
    const FINISHED = new Set(['completed', 'skipped']);
    let info = null, busy = false, controller = null;

    async function call(path, method = 'GET', body) {
        const response = await fetch(BASE + endpoint + path, {method, credentials: 'same-origin', signal: controller.signal,
            headers: {Accept: 'application/json', ...(body === undefined ? {} : {'Content-Type': 'application/json'})},
            body: body === undefined ? undefined : JSON.stringify(body)});
        if (!response.ok) {
            throw window.PixivBatch.packets.responseError(response.status, await response.json().catch(() => null));
        }
        return response.status === 204 ? null : response.json();
    }
    function report(error) {
        if (error?.name !== 'AbortError') setDockStatus(error.message, 'error');
    }
    function keyOf(item) {
        return {kind: item.kind || 'illust', id: String(item.id)};
    }
    // 每次移除后指纹都会改变。用当前指纹和有序作品键定位分片，刷新后仍能查询同一回执。
    // 四个不同种子的 32 位 FNV-1a 拼成 128 位，只作幂等键，不承担安全职责。
    function stableId(text) {
        const hex = [0x811c9dc5, 0x9e3779b9, 0x85ebca6b, 0xc2b2ae35].map(seed => {
            let hash = seed >>> 0;
            for (let i = 0; i < text.length; i++) hash = Math.imul(hash ^ text.charCodeAt(i), 0x01000193) >>> 0;
            return hash.toString(16).padStart(8, '0');
        }).join('');
        return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
    }

    // 混合分片一旦入队，重查成员会把刚加入的作品也算作重复，重试必须先找原回执。
    // 每个标签页只记一片的提交 ID 和在剩余同源作品中的位置，不保存作品内容或凭据。
    const retryKey = 'pixiv_batch_legacy_submission';
    let pending;
    function remember(value) {
        pending = value;
        try {
            if (value) window.sessionStorage.setItem(retryKey, value);
            else window.sessionStorage.removeItem(retryKey);
        } catch { /* 浏览器禁用存储时，当前页面仍可重查。 */ }
    }
    function interrupted(fingerprint, groups) {
        try { pending ??= window.sessionStorage.getItem(retryKey); } catch { /* 只用当前页面的记录。 */ }
        if (!pending) return;
        if (pending.length > 36 + 11 * CHUNK) return remember(null);
        const [id, ...positions] = pending.split(',', CHUNK + 2);
        if (!positions.length || positions.length > CHUNK || new Set(positions).size !== positions.length
            || positions.some(value => !/^(0|[1-9]\d{0,9})$/.test(value))) return;
        for (const [source, works] of groups) {
            const slice = positions.map(index => works[index]);
            if (slice.every(Boolean) && stableId(JSON.stringify([fingerprint, source, slice.map(keyOf)])) === id)
                return {source, slice};
        }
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
    async function readAll(fingerprint) {
        const items = [];
        for (let offset = 0; ; offset += PAGE) {
            const page = await call('?offset=' + offset + '&limit=' + PAGE);
            if (page.fingerprint !== fingerprint) throw new Error(bt('legacy.changed', '旧版队列已被其他页面修改，请重试'));
            items.push(...page.items);
            if (offset + PAGE >= page.total) return items;
        }
    }
    function chunkSize(count, minimum, limit) {
        const chunks = Math.ceil(count / limit);
        return count >= chunks * minimum ? Math.min(limit, count - (chunks - 1) * minimum) : limit;
    }

    // 只有清单下限大于 1 时，去重才可能让一片既不是全重复，又不足以新建候选包。
    // 成员查询只用于安排分片。重复作品也要有对应的提交回执才能从旧队列移除。
    async function partition(works, descriptor, minimum, limit, signal) {
        const queued = [], fresh = [];
        const key = work => JSON.stringify([work.workType, work.id]);
        const {packets} = window.PixivBatch;
        const keys = [];
        let start = 0;
        for (let offset = 0; offset < works.length;) {
            signal.throwIfAborted();
            // 末尾不足一片时借用前面的作品生成合法定义，只查询尚未读取的键。
            const end = Math.min(offset + limit, works.length);
            const from = Math.min(offset, end - minimum);
            const batch = packets.packetKeys(works.slice(from, end), descriptor);
            keys.push(...batch.slice(offset - from));
            offset = end;
            while (keys.length >= PAGE || offset === works.length && keys.length) {
                const page = keys.splice(0, PAGE);
                const {matches} = await packets.request('/queue/membership?forEnqueue=true', 'POST', {keys: page}, null, signal);
                signal.throwIfAborted();
                const found = new Set(matches.map(match => key(match.key)));
                for (const work of page) (found.has(key(work)) ? queued : fresh).push(start++);
            }
        }
        return {queued, fresh};
    }

    async function migrateSource(works, descriptor, minimum, limit, signal, transfer) {
        if (minimum === 1) {
            for (let i = 0; i < works.length; i += limit) await transfer(works.slice(i, i + limit));
            return 0;
        }
        const {queued, fresh} = await partition(works, descriptor, minimum, limit, signal);
        let q = 0, f = 0;
        async function send(duplicates, count, partial = false) {
            const existing = queued.slice(q, q + duplicates);
            const incoming = fresh.slice(f, f + count);
            // 两个列表各自按顺序消费。减去已移除项后，前面至少还有本列表中未移除的 i 件。
            const position = (index, i) => Math.max(i, index - q - f);
            const accepted = await transfer(existing.concat(incoming).map(index => works[index]),
                existing.map(position).concat(incoming.map(position)), partial);
            if (!accepted) return false;
            q += duplicates;
            f += count;
            return true;
        }

        // 先算新增项最多可独立分几片。尾项既要容纳超出这些片容量的部分，也要补足其余分片的下限。
        const full = Math.floor(fresh.length / minimum), pure = Math.floor(queued.length / minimum);
        const others = Math.floor(works.length / minimum) - full;
        const overflow = fresh.length - full * limit;
        const tail = Math.max(overflow, others * minimum - queued.length);
        if (queued.length && tail > 0 && (overflow > 0 || works.length > (full + pure) * limit)) {
            // 先建包也能提供追加空位。每片至少给后续各片留出 minimum 件和上面的尾项。
            for (let left = full; left > 0; left--)
                await send(0, Math.min(limit, fresh.length - f - tail - (left - 1) * minimum));

            let room = descriptor.packetMaxItems == null ? minimum - 1 : descriptor.packetMaxItems - minimum;
            let spaces, refusals = 0;
            while (f < fresh.length && works.length - f - q >= minimum && room > 0) {
                const remaining = works.length - f - q;
                // 尾项可能要分散到多个候选包，每次只取为达到本片下限所需的重复项，除非后面已装不下。
                const size = Math.min(limit, Math.max(minimum, remaining - (Math.floor(remaining / minimum) - 1) * limit));
                const take = Math.min(room, fresh.length - f);
                if (size - take > queued.length - q) break;
                if (!await send(size - take, take, true)) {
                    if (take === 1 || ++refusals >= MAX_APPEND_REFUSALS || descriptor.packetMaxItems == null) break;
                    // 候选包的凭据和选项未必兼容。只查一次可能的空位，拒绝后跳过同样大或更大的空位。
                    spaces ??= (await window.PixivBatch.packets.request('?offset=0&limit=1', 'GET', undefined, null, signal))
                        .candidates.filter(packet => packet.sourceType === descriptor.sourceType)
                        .map(packet => descriptor.packetMaxItems - packet.total).sort((a, b) => a - b);
                    while (spaces.length && spaces.at(-1) >= take) spaces.pop();
                }
                if (spaces) room = spaces.pop() ?? 0;
            }
        }
        while (queued.length - q >= minimum) {
            await send(chunkSize(queued.length - q, minimum, limit), 0);
        }
        // 每片先为后面各片留足新增项，再把不足一片的重复项填入空位。
        while (fresh.length - f >= minimum) {
            const remaining = fresh.length - f, duplicates = queued.length - q;
            const chunks = Math.min(Math.ceil((remaining + duplicates) / limit), Math.floor(remaining / minimum));
            const size = Math.min(limit, remaining + duplicates - (chunks - 1) * minimum);
            const fill = Math.min(duplicates, size - minimum, Math.max(0, chunks * limit - remaining));
            await send(fill, size - fill);
        }
        return queued.length - q + fresh.length - f;
    }

    async function importAll() {
        if (busy || !info) return;
        busy = true;
        render();
        const signal = controller.signal;
        try {
            let fingerprint = info.fingerprint;
            const items = await readAll(fingerprint);
            const runtime = window.PixivBatch.queueTypes;
            const done = [], groups = new Map();
            let kept = 0, sizeKept = 0, unknownLimits = 0, added = 0;
            for (const item of items) {
                if (FINISHED.has(item.status)) { done.push(keyOf(item)); continue; }
                const source = runtime.get(item.kind || 'illust')?.packetSource;
                if (!source) { kept++; continue; }
                if (!groups.has(source)) groups.set(source, []);
                groups.get(source).push(item.kind ? item : {...item, kind: 'illust'});
            }
            const {packets, scheduleSources} = window.PixivBatch;
            if (groups.size) await scheduleSources.refresh(false);
            async function transfer(source, slice, {descriptor, positions, partial} = {}) {
                const keys = slice.map(keyOf);
                const submissionId = stableId(JSON.stringify([fingerprint, source, keys]));
                signal.throwIfAborted();
                const receipt = await packets.request('/queue/receipts/' + submissionId);
                signal.throwIfAborted();
                if (receipt !== null) {
                    if (!receipt?.packet?.id || !Number.isInteger(receipt.added) || receipt.added < 0 || receipt.added > keys.length)
                        throw new Error(bt('packet.missing-receipt'));
                    if (receipt.itemCount !== keys.length) throw new Error(bt('packet.legacy-unconfirmed'));
                    added += receipt.added;
                } else {
                    if (!descriptor) return false;
                    if (positions) remember([submissionId, ...positions].join(','));
                    let accepted = false;
                    try {
                        added += await packets.enqueue(slice, {manual: true, submissionId, expectedSource: descriptor,
                            onAccepted() { accepted = true; }});
                    } catch (error) {
                        // 去重后不足一片时，组合约束可能只报告清单的 oneOf 或 anyOf。
                        if (!partial || error.status !== 400 || error.code !== 'INVALID_TOOL_REQUEST'
                            || !['minItems', 'oneOf', 'anyOf'].includes(error.reason)
                            || error.field !== '/definition' + descriptor.packetLayout.pointer) throw error;
                        remember(null);
                        return false;
                    }
                    if (!accepted) throw new Error(bt('packet.missing-receipt'));
                }
                signal.throwIfAborted();
                if (keys.length + done.length <= CHUNK) keys.push(...done.splice(0));
                fingerprint = (await call('/remove', 'POST', {fingerprint, keys})).fingerprint;
                if (pending) remember(null);
                return true;
            }
            const retry = interrupted(fingerprint, groups);
            if (retry && scheduleSources.descriptor(retry.source)?.activationToken
                    && await transfer(retry.source, retry.slice)) {
                const removed = new Set(retry.slice);
                groups.set(retry.source, groups.get(retry.source).filter(item => !removed.has(item)));
            }
            for (const [source, works] of groups) {
                signal.throwIfAborted();
                const descriptor = scheduleSources.descriptor(source);
                if (!descriptor?.activationToken) { kept += works.length; continue; }
                if (descriptor.packetLimitsKnown === false) { unknownLimits += works.length; continue; }
                const limit = Math.min(CHUNK, descriptor.packetMaxItems ?? CHUNK);
                const minimum = descriptor.packetMinItems ?? 1;
                if (limit < minimum || works.length < minimum) {
                    sizeKept += works.length;
                    continue;
                }
                sizeKept += await migrateSource(works, descriptor, minimum, limit, signal,
                    (slice, positions, partial) => transfer(source, slice, {descriptor, positions, partial}));
            }
            for (let offset = 0; offset < done.length; offset += PAGE) {
                signal.throwIfAborted();
                fingerprint = (await call('/remove', 'POST', {fingerprint, keys: done.slice(offset, offset + PAGE)})).fingerprint;
            }
            if (added || !(sizeKept || unknownLimits)) abToast('success', bt('legacy.imported', '已从旧版队列加入 {count} 个作品到候选包', {count: added}));
            if (sizeKept) abToast('info', bt('legacy.size-kept', null, {count: sizeKept}));
            if (unknownLimits) abToast('info', bt('legacy.limits-unknown', null, {count: unknownLimits}));
            if (kept) setDockStatus({key: 'legacy.kept', args: {count: kept}}, 'info');
        } catch (error) {
            report(error);
        } finally {
            busy = false;
            if (!signal.aborted) await refresh();
        }
    }
    async function discard() {
        if (busy || !info) return;
        const {total, fingerprint} = info, signal = controller.signal;
        busy = true;
        render();
        try {
            if (!await abConfirm('legacy.confirm-discard', '丢弃旧版队列中的 {count} 个作品？已下载的文件不受影响。', {count: total},
                {danger: true, confirmLabel: bt('legacy.discard', '丢弃')})) return;
            signal.throwIfAborted();
            await call('?fingerprint=' + encodeURIComponent(fingerprint), 'DELETE');
            remember(null);
        } catch (error) {
            report(error);
        } finally {
            busy = false;
            if (!signal.aborted) await refresh();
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
        if (info) bindAltText(wrap.querySelector('.ab-legacy-queue-text'), () => bt('legacy.found', '旧版队列 {count} 个作品', {count: info?.total || 0}));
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
