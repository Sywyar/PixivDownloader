'use strict';
    function updateButtonsState() {
        document.getElementById('btn-start').disabled = state.isRunning;
        document.getElementById('btn-pause').disabled = !state.isRunning;
        document.getElementById('btn-pause').textContent = state.isPaused
            ? bt('button.resume', '▶ 继续')
            : bt('button.pause', '⏸ 暂停');
        updateAdminPackButton();
    }

    function updateAdminPackButton() {
        const btn = document.getElementById('admin-pack-btn');
        if (!btn) return;
        if (!isAdmin) {
            btn.style.display = 'none';
            btn.disabled = true;
            return;
        }
        btn.style.display = 'inline-flex';
        const packet = window.PixivBatch?.packets?.selectedPacket?.();
        btn.disabled = !(packet ? packet.completedByType?.illust > 0 : state.queue.some(q => q.status === 'completed' && q.kind === 'illust'));
    }

// ---- PixivBatch facade ----
window.PixivBatch.download = window.PixivBatch.download || {};
window.PixivBatch.download = Object.assign(window.PixivBatch.download, { triggerAdminPack });
