'use strict';

    const STATUS_TIMEOUT_MS = 300000;

    const archiveMonitor = new PixivArchiveMonitor(renderArchiveCard, updateArchiveCountdown);

    function showArchiveCard(token, expireSeconds, ready, title = {key: "status.archive-packing", fallback: "正在打包已下载文件，请稍候..."}) {
        archiveMonitor.watch(token, expireSeconds, ready, title);
    }

    function renderArchiveCard(archive = archiveMonitor.current) {
        if (!archive) return;
        document.getElementById('archive-card').style.display = 'block';
        document.getElementById('ac-title').textContent = bt(archive.title.key, archive.title.fallback, archive.title.args);
        document.getElementById('ac-expired-area').style.display = archive.status === 'expired' ? 'block' : 'none';
        document.getElementById('ac-dl-area').style.display = archive.status === 'ready' ? 'block' : 'none';
        const status = document.getElementById('ac-status');
        if (archive.status === 'ready') {
            status.textContent = bt('status.archive-ready', '压缩包已就绪，请在有效期内下载：');
            updateArchiveCountdown(archiveMonitor.remainingSeconds());
            const button = document.getElementById('ac-dl-btn');
            button.href = BASE + '/api/archive/download/' + archive.token;
            button.removeAttribute('disabled');
        } else if (archive.status === 'empty') {
            status.textContent = bt('status.archive-empty', '暂无可打包文件（当前下载仍在进行中，完成后自动包含）');
        } else if (archive.status === 'expired') status.textContent = '';
        else status.textContent = bt('status.archive-packing', '正在打包已下载文件，请稍候...');
    }

    function updateArchiveCountdown(remaining) {
        document.getElementById('ac-countdown').textContent = bt(
            'status.archive-validity',
            '下载链接有效期：{time}',
            {time: formatSeconds(remaining)}
        );
    }


    async function triggerAdminPack() {
        const rows = await window.PixivBatch.packets.allWorks();
        if (!rows) return;
        const ids = rows
            .filter(q => q.status === 'completed' && q.kind === 'illust')
            .map(q => Number(q.id))
            .filter(Number.isFinite);

        if (ids.length === 0) {
            setStatus({key: 'status.no-completed-to-pack', fallback: '队列中暂无已完成的作品可供打包'}, 'warning');
            return;
        }

        const btn = document.getElementById('admin-pack-btn');
        btn.disabled = true;

        try {
            const res = await fetch(BASE + '/api/archive/pack-artworks', {
                method: 'POST',
                headers: {'Content-Type': 'application/json'},
                credentials: 'same-origin',
                body: JSON.stringify({artworkIds: ids})
            });

            if (res.status === 401) {
                isAdmin = false;
                updateAuthButtons();
                updateAdminPackButton();
                setStatus({key: 'status.login-expired', fallback: '登录状态已失效，请重新登录'}, 'error');
                return;
            }

            if (res.status === 204) {
                setStatus({key: 'status.pack-folder-missing', fallback: '数据库中未找到对应文件夹，可能已被移动或删除'}, 'warning');
                return;
            }

            let data = null;
            try {
                data = await res.json();
            } catch {
            }

            if (!res.ok) {
                setStatus(
                    (data && data.error)
                        ? data.error
                        : {key: 'status.pack-failed-http', fallback: '打包失败：HTTP {code}', args: {code: res.status}},
                    'error'
                );
                return;
            }

            setStatus(
                {key: 'status.pack-request-submitted', fallback: '已提交打包请求（{count} 个作品），正在生成压缩包...', args: {count: ids.length}},
                'info'
            );
            showArchiveCard(
                data.archiveToken,
                data.archiveExpireSeconds ?? 3600,
                false,
                {key: 'status.admin-packing', fallback: '管理员打包中（{count} 个作品）', args: {count: ids.length}}
            );
        } catch (e) {
            setStatus({key: 'status.pack-request-failed', fallback: '打包请求失败：{message}', args: {message: e.message}}, 'error');
        } finally {
            updateAdminPackButton();
        }
    }
