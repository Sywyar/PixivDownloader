'use strict';
let onboardingPacket = null;
window.PixivBatch.onboarding = {
    bindTourButton(controller) {
        const button = document.getElementById('batch-guide-button');
        if (!button || !controller) return;
        button.hidden = false;
        button.onclick = () => controller.start(true);
        const label = bt('tour:common.help', '操作指引');
        button.setAttribute('aria-label', label);
        button.title = label;
        const text = button.querySelector('[data-onboarding-label]');
        if (text) text.textContent = label;
    },
    beginExampleImport() {
        onboardingPacket = null;
    },
    recordImport(items, packet) {
        if (items.length === 1 && items[0].kind === 'illust'
                && items[0].id === window.PixivDownloadOnboarding?.EXAMPLE_ID) {
            onboardingPacket = packet;
        }
    },
    exampleProgress() {
        const packet = onboardingPacket;
        if (!packet) return {status: 'removed'};
        const terminal = {FAILED: 'failed', SUSPENDED: 'failed', RETRY_LATER: 'failed',
            CANCELLED: 'cancelled', CANCELLING: 'cancelled', PAUSED: 'paused', PAUSING: 'paused'};
        const status = packet.completed > 0 ? 'completed' : packet.skipped > 0 ? 'skipped'
            : packet.cancelled > 0 ? 'cancelled' : terminal[packet.state] || (packet.state === 'RUNNING' ? 'downloading'
                : packet.state === 'COMPLETED' ? 'skipped' : 'idle');
        return {status, running: state.isRunning, paused: state.isPaused, message: packetReason(packet).text};
    },
    async readExampleProgress(signal) {
        const previous = onboardingPacket;
        if (previous) {
            const response = await fetch('/api/download/batches/' + encodeURIComponent(previous.id), {
                credentials: 'same-origin', signal
            });
            if (response.status !== 404 && !response.ok) throw new Error('HTTP ' + response.status);
            const packet = response.ok ? await response.json() : null;
            if (!signal.aborted && onboardingPacket === previous) onboardingPacket = packet;
        }
        return this.exampleProgress();
    },
    retryExample() {
        if (this.exampleProgress().status === 'downloading') return false;
        onboardingPacket = null;
        return true;
    }
};
