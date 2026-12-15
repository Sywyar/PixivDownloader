'use strict';

function mountAltDownloadProfiles(root, applied) {
    const draft = scheduleState.editing;
    const target = () => scheduleState.editing?.settings || state.settings;
    let application = 0;
    const contributions = () => altQueueTypes()?.contributionsOf('settings') || [];
    const controls = window.PixivDownloadProfiles.mount(root, {
        draft: !!draft,
        context: target,
        beforeCapture: draft ? undefined : () => window.PixivBatch.packets.beforeCapture(),
        capture: () => window.PixivDownloadProfiles.capture(target(), extraFilters, contributions()),
        selected: () => draft ? draft.profileId : storeGet('pixiv_download_profile_id'),
        select: id => {
            if (draft) draft.profileId = id;
            else storeSet('pixiv_download_profile_id', id);
        },
        apply: async (profile, current = () => true) => {
            const settings = target();
            const values = window.PixivDownloadProfiles.prepare(profile, settings, contributions(), !!draft);
            const revision = ++application;
            // 两类队列设置都在应用方案时入队，等待网络期间不再从其它方案或计划草稿取值。
            if (!draft) {
                const packets = window.PixivBatch.packets;
                const before = {...settings}, filters = extraFilters;
                const fields = values.settings, next = {...settings, ...fields};
                const {intervalUnit, imageDelayUnit} = settings;
                const writes = [], pacing = {};
                const intervalMs = 'interval' in profile.settings ? getIntervalMs(next) : undefined;
                if ('imageDelay' in profile.settings) pacing.imageDelayMs = getImageDelayMs(next);
                if ('pageDelayMs' in fields) pacing.pageDelayMs = fields.pageDelayMs;
                if ('concurrent' in fields || intervalMs !== undefined) writes.push(packets.settings(fields.concurrent, intervalMs));
                if (Object.keys(pacing).length) writes.push(packets.pacing(pacing, {explicit: true}));
                // 一旦手改过就让该字段沿用界面值，即使用户后来又切回了初值。
                let editing;
                const noteInput = event => { editing = event.target; };
                const preserveEdits = event => {
                    if (event?.target === editing) editing = null;
                    for (const key of Object.keys(fields)) if (settings[key] !== before[key]) delete fields[key];
                    for (const key of Object.keys(values.filters)) {
                        if (!window.PixivDownloadProfiles.same(filters[key], extraFilters[key])) delete values.filters[key];
                    }
                };
                const body = root.parentNode;
                body?.addEventListener('input', noteInput);
                body?.addEventListener('change', preserveEdits);
                const waitForInput = async () => {
                    if (editing && editing === document.activeElement)
                        await new Promise(resolve => editing.addEventListener('blur', resolve, {once: true}));
                    preserveEdits();
                    return revision === application && settings === target() && current();
                };
                try {
                    const result = await Promise.all(writes);
                    if (result.includes(false)) {
                        await Promise.all([packets.settings(), packets.pacing()]);
                        throw new Error('profiles.apply-failed');
                    }
                    // 运行参数已按写入顺序回填。工作台偏好和筛选先单独保存，确认之前不改变入队行为。
                    for (const key of ['concurrent', 'interval', 'imageDelay', 'pageDelayMs']) delete fields[key];
                    if (!await waitForInput()) return;
                    if (settings.intervalUnit !== intervalUnit || intervalMs !== undefined && getIntervalMs() !== intervalMs)
                        delete fields.intervalUnit;
                    if (settings.imageDelayUnit !== imageDelayUnit || pacing.imageDelayMs !== undefined && getImageDelayMs() !== pacing.imageDelayMs)
                        delete fields.imageDelayUnit;
                    const prefs = {
                        pixiv_batch_settings: storedDownloadSettings({...settings, ...fields}),
                        pixiv_search_filters: JSON.stringify(normalizeSearchFilters({...extraFilters, ...values.filters}))
                    };
                    try {
                        await flushServerState(prefs);
                    } catch (error) {
                        await Promise.all([packets.settings(), packets.pacing()]);
                        throw error;
                    }
                    if (!await waitForInput()) return;
                    values.filters = {...extraFilters, ...values.filters};
                    if (fields.intervalUnit) fields.interval = getIntervalMs() / (fields.intervalUnit === 's' ? 1000 : 1);
                    if (fields.imageDelayUnit) fields.imageDelay = getImageDelayMs() / (fields.imageDelayUnit === 's' ? 1000 : 1);
                } finally {
                    body?.removeEventListener('input', noteInput);
                    body?.removeEventListener('change', preserveEdits);
                }
            }
            Object.assign(settings, values.settings);
            extraFilters = values.filters;
            saveSettings();
            saveSearchFilterPrefs(extraFilters);
            applied?.();
            await applyFiltersToCurrentMode();
            syncFilterButtonBadge();
        },
        translate: key => bt('batch:' + key),
        prompt: (message, value) => abPrompt('batch:profiles.name', message, null, {value}),
        confirm: key => abConfirm('batch:profiles.' + key),
        buttonClass: altComponentClasses('button', 'ab-btn ab-btn--ghost ab-btn--sm'),
        primaryButtonClass: altComponentClasses('button', 'ab-btn ab-btn--primary ab-btn--sm'),
        inputClass: 'ab-input'
    });
    attachSettingsHint(root.querySelector('.download-profiles-heading label'),
        root.querySelector('.download-profiles-help'), root.querySelector('.download-profiles-management p'));
    return controls;
}
