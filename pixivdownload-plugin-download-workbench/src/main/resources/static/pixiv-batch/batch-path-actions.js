'use strict';

function chooseQueuePathAction(workId, signal) {
    return window.PixivFeedback.choose({
            title: bt('batch:path.overflow.title', null),
            message: bt('batch:path.overflow.scheduled', null, {id: workId}),
            choices: [
                {value: 'TRUNCATE', label: bt('batch:path.overflow.truncate', null)},
                {value: 'DEFAULT_NAME', label: bt('batch:path.overflow.default', null)},
                {value: 'CANCEL', label: bt('batch:path.overflow.cancel', null)}
            ],
            rememberLabel: bt('batch:path.overflow.remember', null),
            confirmLabel: bt('batch:path.overflow.continue', null),
            cancelLabel: bt('batch:path.overflow.wait', null), signal
        });
}

async function resolveSchedulePathActions(task) {
    if (!task || task.suspendReason !== 'USER_ACTION_REQUIRED') return true;
    const pendingRes = await fetch(`${BASE}/api/schedule/tasks/${task.id}/pending`, {credentials: 'same-origin'});
    if (!pendingRes.ok) throw new Error('pending');
    const pending = await pendingRes.json();
    for (const work of pending) {
        if (work.reasonCode !== 'DOWNLOAD_PATH_ACTION_REQUIRED') continue;
        const detail = JSON.parse(work.reasonDetailJson || '{}');
        if (detail.userAction) continue;
        const choice = await chooseQueuePathAction(work.workId);
        if (!choice) return false;
        const resolved = await fetch(`${BASE}/api/schedule/tasks/${task.id}/pending/resolve`, {
            method: 'POST', credentials: 'same-origin', headers: {'Content-Type': 'application/json'},
            body: JSON.stringify({expectedStateVersion: task.stateVersion, workType: work.workType,
                workId: work.workId, userAction: choice.value, rememberForRun: choice.remember})
        });
        if (!resolved.ok) throw new Error('resolve');
        task = await resolved.json();
        if (choice.remember) break;
    }
    return true;
}
