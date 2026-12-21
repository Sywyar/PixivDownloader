'use strict';

const assert = require('node:assert/strict');
const { test } = require('node:test');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const root = path.resolve(__dirname, '../../main/resources/static');
const tick = () => new Promise(resolve => setImmediate(resolve));
function deferred() {
    let resolve, reject;
    const promise = new Promise((yes, no) => { resolve = yes; reject = no; });
    return { promise, resolve, reject };
}
function report(id, namespace) {
    return { plugins: [{ id, displayNamespace: namespace, status: 'STARTED' }] };
}
function client(lang = 'en-US') {
    return { lang, disposed: false, apply() {}, t(key) { return this.lang + ':' + key; },
        dispose() { this.disposed = true; } };
}
async function page(initialReport = report('initial'), createClient = options => client(options.lang), request) {
    const nodes = new Map(), events = new Map(), requests = [], mounts = [];
    const node = id => {
        if (!nodes.has(id)) nodes.set(id, {
            children: [], disabled: false, innerHTML: '', files: [],
            addEventListener(name, callback) { this[name] = callback; },
            replaceChildren() { this.children = []; }, appendChild(child) { this.children.push(child); },
            querySelectorAll() { return []; }, querySelector() { return null; }, contains() { return false; }
        });
        return nodes.get(id);
    };
    const document = { readyState: 'loading', body: {}, getElementById: node,
        createElement: () => ({}), addEventListener(name, callback) { this[name] = callback; } };
    const context = { document, console, AbortController, setTimeout, clearTimeout,
        addEventListener(name, callback) { events.set(name, callback); },
        PixivActions: { bind() {} },
        PixivNav: { ready: async () => {}, pluginUpdates: async () => {}, refresh() {}, mount() {} },
        PixivI18n: { create: async options => createClient(options) },
        PixivLangSwitcher: { async mount(options) {
            const handle = { options, client: options.i18n, refresh(next) {
                this.client.dispose(); this.client = next;
            } };
            mounts.push(handle); return handle;
        } },
        PixivTheme: { mount() {} },
        fetch: async (url, options) => {
            requests.push({ url, options });
            if (request) return request(url, options);
            return { ok: true, json: async () => initialReport };
        }
    };
    context.window = context;
    vm.createContext(context);
    for (const file of ['js/pixiv-plugin-presentation-tokens.js', 'plugin-manage/plugin-manage-core.js',
        'plugin-manage/plugin-manage-api.js', 'plugin-manage/plugin-manage-views.js']) {
        vm.runInContext(fs.readFileSync(path.join(root, file), 'utf8'), context, { filename: file });
    }
    const PM = context.PixivPluginManage;
    const render = PM.renderAll;
    PM.renderAll = () => {};
    PM.toast = () => {};
    vm.runInContext(fs.readFileSync(path.join(root, 'plugin-manage/plugin-manage-init.js'), 'utf8'), context);
    await document.DOMContentLoaded();
    return { context, PM, nodes, events, requests, mounts, render, refresh: () => node('refreshBtn').click(), node };
}

if (process.argv[2] === '--live') {
    test('真实管理接口渲染重启提示并恢复已禁用的热插件', liveManagement);
    return;
}

async function liveManagement() {
    const origin = 'http://127.0.0.1:' + process.env.PLUGIN_MANAGE_TEST_PORT;
    const responses = [];
    const p = await page(undefined, options => ({
        ...client(options.lang), tns: (ns, key, fallback) => fallback || key,
        t: (key, fallback, vars) => vars?.version ? key + ' ' + vars.version : key
    }),
        async (url, options = {}) => {
            const res = await fetch(new URL(url, origin), {
                ...options, headers: { ...options.headers, Origin: origin, 'X-Session-Token': process.env.PLUGIN_MANAGE_TEST_SESSION }
            });
            responses.push([url, res.status]);
            return res;
        });
    const model = id => p.PM.allViewModels().find(plugin => plugin.id === id);
    const html = id => p.PM.renderCardHtml(model(id));
    assert.doesNotMatch(html('standalone-ui'), /pm-card-pending/);
    const phase = process.env.PLUGIN_MANAGE_TEST_PHASE;
    if (phase === 'toggles') {
        assert.match(html('provider'), /state\.pending-restart 1\.0\.0/);
    } else if (phase === 'toggles-restart') {
        assert.match(html('healthy'), /data-pm-toggle="healthy"/);
        for (const id of ['provider', 'waiting-middle', 'waiting-leaf']) {
            assert.match(html(id), /state\.pending-enable/);
            assert.doesNotMatch(html(id), /state\.pending-restart/);
        }
        for (const id of ['cancel-enable', 'fail-load', 'fail-start', 'healthy']) {
            let confirmed = 0;
            p.context.PixivFeedback = { confirm: async options => {
                confirmed++;
                assert.match(options.message, /impact\.enable-start/);
                return id !== 'cancel-enable';
            } };
            const before = p.PM.state.report;
            const button = { getAttribute: () => id };
            p.node('pm-grid').click({ target: { closest: selector => selector === '[data-pm-toggle]' ? button : null } });
            const deadline = Date.now() + 30000;
            while (p.PM.state.report === before && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 50));
            assert.notEqual(p.PM.state.report, before, JSON.stringify(responses));
            assert.equal(confirmed, 1);
            assert.equal(model(id).configuredEnabled, id === 'healthy');
            assert.equal(model(id).running, id === 'healthy');
        }
        assert.equal(model('healthy').running, true, JSON.stringify(responses));
        assert.equal(model('healthy').configuredEnabled, true);
        assert.deepEqual(p.requests.filter(r => r.options?.method && r.options.method !== 'GET').map(r => r.url),
            ['/api/plugins/fail-load/actions/enable-start', '/api/plugins/fail-start/actions/enable-start',
                '/api/plugins/healthy/actions/enable-start']);
        for (const id of ['fail-load', 'fail-start']) {
            assert.ok(responses.some(([url, status]) => url === '/api/plugins/' + id + '/actions/enable-start' && status >= 400));
        }
    } else {
        assert.equal(phase, 'toggles-again-restart');
        assert.equal(model('healthy').running, true);
        assert.doesNotMatch(html('provider'), /pm-card-pending/);
    }
    fs.writeFileSync(phase + '.page-ok', phase, { encoding: 'utf8', flag: 'wx' });
}

test('更新横幅只显示可用更新、SDK 限制或检查失败，零更新与未查询不占位', async () => {
    const p = await page();
    const render = summary => {
        p.events.get('pixivnav:rendered')({ detail: {updateSummary: summary} });
        return p.node('pm-updates');
    };
    for (const summary of [undefined, {enabled: false}, {enabled: true, compatibleUpdates: 0, sdkBlockedUpdates: 0, checkFailed: false}]) {
        const box = render(summary);
        assert.equal(box.hidden, true);
        assert.equal(box.children.length, 0);
    }
    for (const [field, key] of [['compatibleUpdates', 'compatible'], ['sdkBlockedUpdates', 'sdkBlocked'], ['checkFailed', 'failed']]) {
        const box = render({enabled: true, [field]: 1});
        assert.equal(box.hidden, false);
        assert.ok(box.children.some(child => child.textContent === 'en-US:plugins:updates.' + key));
    }
    assert.equal(render({enabled: true}).hidden, true);
});

test('停服失败后显示故障插件和已停插件的不同提示，并收起信任写操作', async () => {
    const plugins = [
        { id: 'writer', operationDiagnostic: 'BACKEND_STOP_FAILED', runtimePhase: 'QUIESCED' },
        { id: 'healthy', operationDiagnostic: 'BACKEND_STOP_INCOMPLETE', runtimePhase: 'STOPPED' }
    ].map(entry => ({ ...entry, source: 'external', trust: { approvable: false, revocable: false } }));
    const p = await page({ plugins });
    const models = p.PM.allViewModels();
    for (const [id, key, phase] of [['writer', 'failed', 'QUIESCED'], ['healthy', 'incomplete', 'STOPPED']]) {
        const model = models.find(plugin => plugin.id === id);
        assert.ok(model.messages.includes('en-US:plugins:state.backend-stop-' + key));
        assert.equal(model.runtimePhase, phase);
        assert.equal(model.trustApprovable, false);
        assert.equal(model.trustRevocable, false);
    }
});

for (const state of [
    { status: 'DISABLED' },
    { status: 'STOPPED' },
    { status: 'INSTALLED', managed: true, runtimePhase: 'UNLOADED' },
    { status: 'STARTED', managed: true, runtimePhase: 'STOPPED' },
    { status: 'STARTED', configuredEnabled: false, lifecyclePolicy: 'PROCESS_RESTART', toggleable: true }
]) {
    test('重新打开管理页保留已安装插件身份：' + JSON.stringify(state), async () => {
        const source = fs.readFileSync(path.resolve(__dirname,
            '../../../../pixivdownload-plugin-download-workbench/src/main/resources/i18n/web/batch.properties'), 'utf8');
        const messages = Object.fromEntries(source.split(/\r?\n/)
            .filter(line => /^plugin\.(name|summary)=/.test(line))
            .map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)]));
        const entry = { id: 'download-workbench', source: 'external', displayNamespace: 'batch',
            displayNameKey: 'plugin.name', descriptionKey: 'plugin.summary', ...state };
        const p = await page({ plugins: [entry] }, options => ({ ...client('zh-CN'),
            tns(namespace, key, fallback) {
                return options.namespaces.includes(namespace) && namespace === 'batch'
                    ? messages[key] || fallback : fallback;
            }
        }));
        const model = p.PM.allViewModels()[0];
        assert.equal(model.name, messages['plugin.name']);
        assert.equal(model.desc, messages['plugin.summary']);
        assert.equal(model.running, (state.runtimePhase || state.status) === 'STARTED');
        if (state.configuredEnabled === false) {
            assert.equal(model.enabled, false);
            assert.ok(model.pendingToggleLabel);
        }
    });
}

test('展示词典不可用时管理页保留稳定名称和通用简介回退', async () => {
    const entry = { id: 'fixture', source: 'external', status: 'DISABLED',
        displayNamespace: 'unavailable', displayNameKey: 'plugin.name', descriptionKey: 'plugin.summary' };
    const p = await page({ plugins: [entry] }, options => ({ ...client(options.lang),
        tns(namespace, key, fallback) { return fallback; }
    }));
    const model = p.PM.allViewModels()[0];
    assert.equal(p.PM.state.error, null);
    assert.equal(model.name, entry.id);
    assert.equal(model.desc, p.PM.buildViewModel({ ...entry, descriptionKey: null }).desc);
    assert.ok(model.desc);
});

test('状态正文乱序完成时保留最新报告', async () => {
    const p = await page(), old = deferred();
    p.context.fetch = async () => ({ ok: true, json: () => old.promise });
    p.refresh(); await tick();
    p.context.fetch = async () => ({ ok: true, json: async () => report('current') });
    p.refresh(); await tick();
    old.resolve(report('obsolete')); await tick();
    assert.equal(p.PM.state.report.plugins[0].id, 'current');
    assert.equal(p.PM.state.error, null);
});

test('旧请求失败不能结束当前加载或发布错误', async () => {
    const p = await page(), old = deferred(), current = deferred();
    p.context.fetch = () => old.promise;
    p.refresh(); await tick();
    p.context.fetch = () => current.promise;
    p.refresh(); await tick();
    old.reject(new Error('late failure')); await tick();
    assert.equal(p.PM.state.loading, true);
    assert.equal(p.PM.state.error, null);
    current.resolve({ ok: true, json: async () => report('current') }); await tick();
    assert.equal(p.PM.state.loading, false);
});

test('离页取消读取，恢复重新查询并保留搜索条件', async () => {
    const p = await page(), body = deferred();
    let signal;
    p.context.fetch = async (url, options) => {
        signal = options.signal; return { ok: true, json: () => body.promise };
    };
    p.PM.state.search = 'draft';
    p.refresh(); await tick();
    assert.equal(typeof p.events.get('pagehide'), 'function');
    p.events.get('pagehide')();
    assert.equal(signal.aborted, true);
    body.resolve(report('hidden')); await tick();
    assert.equal(p.PM.state.report.plugins[0].id, 'initial');
    p.context.fetch = async () => ({ ok: true, json: async () => report('returned') });
    p.events.get('pageshow')({ persisted: true }); await tick();
    assert.equal(p.PM.state.report.plugins[0].id, 'returned');
    assert.equal(p.PM.state.search, 'draft');
});

test('被替代的词典创建结果释放，当前切换器只挂载一次', async () => {
    const p = await page(), old = deferred(), obsolete = client();
    p.context.PixivI18n.create = options => options.namespaces.includes('old') ? old.promise : Promise.resolve(client());
    p.context.fetch = async () => ({ ok: true, json: async () => report('old', 'old') });
    p.refresh(); await tick();
    p.context.fetch = async () => ({ ok: true, json: async () => report('new', 'new') });
    p.refresh(); await tick();
    const installed = p.PM.i18n.client;
    old.resolve(obsolete); await tick();
    assert.equal(obsolete.disposed, true);
    assert.equal(p.PM.i18n.client, installed);
    assert.equal(p.PM.state.report.plugins[0].id, 'new');
    assert.equal(p.mounts.length, 1);
});

test('扩展词典期间切换语言会释放旧结果并按新语言重建', async () => {
    const p = await page(), old = deferred(), stale = client(), next = client('ja-JP');
    const languages = [];
    p.context.PixivI18n.create = options => {
        languages.push(options.lang);
        return languages.length === 1 ? old.promise : Promise.resolve(client(options.lang));
    };
    p.context.fetch = async () => ({ ok: true, json: async () => report('extra', 'extra') });
    p.refresh(); await tick();
    p.mounts[0].options.onChange(next);
    old.resolve(stale); await tick();
    assert.equal(stale.disposed, true);
    assert.equal(p.PM.i18n.client.lang, 'ja-JP');
    assert.deepEqual(languages, ['en-US', 'ja-JP']);
});

test('安装期间锁定当前选择，完成后刷新状态与导航', async () => {
    const p = await page(), result = deferred();
    let refreshes = 0, navigation = 0;
    p.node('pm-install-file').files = [{ name: 'sample.jar' }];
    p.PM.installPackageWithConfirmation = () => result.promise;
    p.context.fetch = async () => { refreshes++; return { ok: true, json: async () => report('installed') }; };
    p.context.PixivNav.mount = () => { navigation++; };
    p.node('pm-install-submit').click(); await tick();
    for (const id of ['pm-install-submit', 'pm-install-file', 'pm-install-signature', 'pm-install-allow-downgrade']) {
        assert.equal(p.node(id).disabled, true, id);
    }
    result.resolve({ outcome: 'INSTALLED', accepted: true, activated: true }); await tick();
    assert.equal(refreshes, 1);
    assert.equal(navigation, 1);
    assert.equal(p.PM.state.report.plugins[0].id, 'installed');
    assert.equal(p.node('pm-install-file').disabled, false);
});

test('信任失败保留后端本地化错误和稳定机器码', async () => {
    const p = await page();
    p.context.fetch = async () => ({ ok: false, status: 409,
        json: async () => ({ code: 'TRUST_UPDATE_FAILED', error: 'Artifact changed' }) });
    await assert.rejects(p.PM.approveTrust('sample', 'a'.repeat(64)), error =>
        error.message === 'Artifact changed' && error.code === 'TRUST_UPDATE_FAILED' && error.httpStatus === 409);
});

test('本地安装提示随语言重新渲染', async () => {
    const p = await page();
    p.node('pm-install-submit').click(); await tick();
    const first = p.node('pm-install-result').innerHTML;
    assert.ok(first.includes('en-US:plugins:install.choose-file'));
    // 使用实际视图刷新入口，当前表单的模型仍由生产模块持有。
    p.PM.i18n.client = client('ja-JP');
    p.PM.state.report = { plugins: [] };
    p.render();
    assert.ok(p.node('pm-install-result').innerHTML.includes('ja-JP:plugins:install.choose-file'));
});
