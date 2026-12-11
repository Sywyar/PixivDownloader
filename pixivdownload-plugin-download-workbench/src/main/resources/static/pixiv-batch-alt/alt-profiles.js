'use strict';

function mountAltDownloadProfiles(root, applied) {
    const draft = scheduleState.editing;
    const target = () => scheduleState.editing?.settings || state.settings;
    const contributions = () => altQueueTypes()?.contributionsOf('settings') || [];
    window.PixivDownloadProfiles.mount(root, {
        draft: !!draft,
        context: target,
        capture: () => window.PixivDownloadProfiles.capture(target(), extraFilters, contributions()),
        selected: () => draft ? draft.profileId : storeGet('pixiv_download_profile_id'),
        select: id => {
            if (draft) draft.profileId = id;
            else storeSet('pixiv_download_profile_id', id);
        },
        apply: async profile => {
            const values = window.PixivDownloadProfiles.prepare(profile, target(), contributions());
            Object.assign(target(), values.settings);
            extraFilters = values.filters;
            saveSettings();
            saveSearchFilterPrefs(extraFilters);
            if (!draft && window.PixivBatch.packets.settingsChanged(state.settings.concurrent, getIntervalMs())) {
                await window.PixivBatch.packets.settings(state.settings.concurrent, getIntervalMs());
            }
            // 方案中的图片间隔与翻页间隔同样对整个队列生效，只提交有变化的字段。
            if (!draft) await window.PixivBatch.packets.pacing({imageDelayMs: getImageDelayMs(), pageDelayMs: state.settings.pageDelayMs ?? null});
            await applyFiltersToCurrentMode();
            syncFilterButtonBadge();
            if (!draft) await flushServerState();
        },
        applied,
        translate: key => bt('batch:' + key),
        prompt: (message, value) => abPrompt('batch:profiles.name', message, null, {value}),
        confirm: key => abConfirm('batch:profiles.' + key),
        buttonClass: altComponentClasses('button', 'ab-btn ab-btn--ghost ab-btn--sm'),
        primaryButtonClass: altComponentClasses('button', 'ab-btn ab-btn--primary ab-btn--sm'),
        inputClass: 'ab-input'
    });
    attachSettingsHint(root.querySelector('.download-profiles-heading label'),
        root.querySelector('.download-profiles-help'), root.querySelector('.download-profiles-management p'));
}
