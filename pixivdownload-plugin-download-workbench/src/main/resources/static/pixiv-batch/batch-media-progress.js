'use strict';

function stepProgressValue(step) {
    if (!step) return '';
    const format = step.unit === 'BYTES' ? formatBytes : step.unit === 'MILLISECONDS'
        ? ms => ms < 1000 ? ms + ' ms' : formatDurationMs(ms) : String;
    const counts = step.total > 0 ? format(step.completed) + ' / ' + format(step.total)
        : step.completed > 0 ? format(step.completed) : '';
    return [step.detail, counts].filter(Boolean).join(' · ');
}
