'use strict';

let _saveTimer = null;
let _saveRequest = Promise.resolve();

function persistStoreEntries(entries) {
    const apply = (target) => Object.entries(entries).forEach(([key, value]) => {
        if (value == null) delete target[key];
        else target[key] = value;
    });
    // 服务端整份替换状态；串行写入，凭据成功后才发布，避免旧自动保存覆盖新凭据。
    _saveRequest = _saveRequest.catch(() => {}).then(async () => {
        const snapshot = {...serverState};
        apply(snapshot);
        const response = await fetch(BASE + '/api/batch/state', {
            method: 'POST', headers: {'Content-Type': 'application/json'},
            body: JSON.stringify({state: snapshot}), credentials: 'same-origin'
        });
        if (!response.ok) throw new Error('HTTP ' + response.status);
        apply(serverState);
    });
    return _saveRequest;
}

function scheduleServerSave() {
    if (_saveTimer) clearTimeout(_saveTimer);
    _saveTimer = setTimeout(() => {
        _saveTimer = null;
        persistStoreEntries({}).catch(() => {});
    }, 400);
}

async function flushServerState(entries) {
    if (_saveTimer) clearTimeout(_saveTimer);
    _saveTimer = null;
    try {
        await persistStoreEntries(entries);
    } catch {
        // 丢响应时只核对方案偏好，不把其他页面的状态加载到正在编辑的工作台。
        let saved;
        try {
            const response = await fetch(BASE + '/api/batch/state', {cache: 'no-store', credentials: 'same-origin'});
            if (response.ok) {
                const {state} = await response.json();
                if (state) saved = Object.entries(entries).every(([key, value]) => state[key] === value);
            }
        } catch { /* 无法确认写入结果，保留当前页面的偏好。 */ }
        throw new Error(saved == null ? 'profiles.state-unknown' : saved ? 'profiles.state-saved' : 'profiles.state-failed');
    }
}

/** 读取最近加载或保存的服务端状态。 */
function storeGet(key) {
    const v = serverState[key];
    return v != null ? String(v) : null;
}

function storeSet(key, value) {
    serverState[key] = value;
    scheduleServerSave();
}

function storeRemove(key) {
    delete serverState[key];
    scheduleServerSave();
}

async function doLogout() {
    // solo 模式下退出登录同时清除服务器保存的 Cookie；必须在 logout 使 session 失效前持久化
    if (_saveTimer) clearTimeout(_saveTimer);
    _saveTimer = null;
    try {
        await persistStoreEntries({pixiv_cookie: null});
    } catch {
    }
    try {
        await fetch('/api/auth/logout', {method: 'POST', credentials: 'same-origin'});
    } catch {
    }
    window.location.href = '/pixiv-batch.html';
}
