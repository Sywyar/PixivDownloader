'use strict';

/* ============================================================
   下载管理器（worker 池）
   ============================================================ */
async function start(automatic = false) {
    if (state.isRunning || state.isStarting) return;
    const signal = downloadQueueController.signal;
    state.isStarting = true;
    try {
        await startQueue(automatic === true);
    } catch (error) {
        if (signal.aborted) return;
        if (automatic !== true) throw error;
        setDockStatus({key: 'batch:status.auto-start-failed', args: {message: error.message || String(error)}}, 'error');
    } finally {
        if (!signal.aborted) state.isStarting = false;
    }
}

async function startQueue(automatic) {
    if (state.isRunning) return;
    const signal = downloadQueueController.signal;
    await downloadQueueClear;
    if (signal.aborted) return;
    if (state.queue.some(item => item.recoveryState)) {
        await reconcileRestoredQueue();
        if (signal.aborted) return;
        if (state.queue.some(item => item.recoveryState)) {
            setDockStatus({key: 'batch:queue.recovery.waiting'}, 'warning');
            return;
        }
    }
    if (state.queue.length === 0) {
        setDockStatus({key: 'status.queue-empty', fallback: '队列为空'}, 'error');
        return;
    }
    const available = await checkBackend();
    if (signal.aborted) return;
    if (!available) {
        await abAlert('alert.backend-unavailable', '后端服务不可用，请确认后端已启动');
        return;
    }

    await refreshBatchCollections({signal, assertActive: () => signal.throwIfAborted()});
    // 后端检查 / 收藏夹刷新期间可能发生重复点击；较早的调用已经启动时，后续调用不得重置 worker 状态。
    if (signal.aborted || state.isRunning) return;

    if (automatic && (!isAdmin || state.settings.autoStartOnEnqueue !== true || state.isPaused
            || !state.queue.some(q => ['idle', 'pending'].includes(q.status)))) return;

    state.queue.forEach(q => {
        if (automatic ? q.status === 'idle' : ['idle', 'failed', 'paused'].includes(q.status)) {
            q.status = 'pending';
        }
    });
    state.isPaused = false;
    state.stopRequested = false;
    quotaExceededHandled = false;

    // completed / skipped 是终态；队列没有待处理项时直接收尾，避免打开 SSE 或启动空 worker 池。
    if (!state.queue.some(q => q.status === 'pending')) {
        state.isRunning = false;
        updateStats();
        saveQueue();
        renderQueue();
        setDockStatus({key: 'status.batch-finished', fallback: '批量下载结束'}, 'info');
        updateButtonsState();
        return;
    }
    state.isRunning = true;
    beginPathActionBatch();

    updateStats();
    updateButtonsState();
    saveQueue();
    renderQueue();
    setDockStatus(
        {key: 'status.start-download', fallback: '开始下载 (并发:{concurrent}, 间隔:{intervalMs}ms)', args: {concurrent: desiredConcurrency(), intervalMs: getIntervalMs()}},
        'info');

    // 并发数与作品间隔实时生效：worker 池按当前目标并发动态伸缩，间隔在每次作品之间实时读取。
    ensureWorkers();
}

function finishBatch() {
    endPathActionBatch();
    closeAllSSE();
    state.isRunning = false;
    saveQueue();
    setDockStatus({key: 'status.batch-finished', fallback: '批量下载结束'}, 'info');
    updateButtonsState();
    // 多人模式：队列完成后自动打包已下载文件（配额超限时已在 handleQuotaExceeded 中触发打包，不重复）
    if (dockState.quota.enabled) {
        if (state.queue.some(q => q.status === 'completed')) autoPackAfterQueue();
    }
}

function getNextPending() {
    const downloadingIds = new Set(
        state.queue.filter(q => q.status === 'downloading').map(q => q.id)
    );
    const idx = state.queue.findIndex(q => q.status === 'pending' && !downloadingIds.has(q.id));
    if (idx === -1) return null;
    const item = state.queue[idx];
    item.status = 'downloading';
    item.statusMessageKey = null;
    item.startTime = new Date().toISOString();
    saveQueue();
    renderQueue(item, true);
    return item;
}

// 类型当前不可用（其行为模块未装载 / 插件已禁用）：标记暂停，待类型恢复后可重试。
function pauseUnavailableQueueType(item) {
    item.status = 'paused';
    item.statusMessageKey = null;
    item.endTime = null;
    item.lastMessage = bt('queue.message.type-unavailable', '该类型当前不可用（其插件已禁用），已暂停');
    updateStats();
    saveQueue();
    renderQueue(item, true);
}

async function processSingle(item) {
    const signal = downloadQueueController.signal;
    const typeId = item.kind || 'illust';
    const runtime = window.PixivBatch && window.PixivBatch.queueTypes;
    const descriptor = runtime && runtime.get(typeId);
    if (!descriptor) {
        pauseUnavailableQueueType(item);
        return;
    }
    try {
        await descriptor.process(item, signal);
    } catch (error) {
        if (signal.aborted) return;
            if (error?.code === 'ACQUISITION_CREDENTIALS_UNAVAILABLE') {
                item.status = 'paused';
                item.statusMessageKey = 'batch:credentials.unavailable';
                item.lastMessage = '';
                item.lastMessageParts = null;
                state.stopRequested = true;
                saveQueue();
                renderQueue();
                return;
            }
            if (error && error.code === 'STALE_QUEUE_TYPE') {
            pauseUnavailableQueueType(item);
            return;
        }
        throw error;
    }
}

// 插画 / 漫画 / 动图下载流程。
async function processIllustItem(item, invocation) {
    assertProcessInvocation(invocation);
    item.imageProgress = item.ugoiraProgress = null;
    item.downloadedCount = 0;
    item.statusMessageKey = null;
    item.lastMessage = bt('queue.message.checking-history', '正在检查历史记录...');
    renderQueue(item, true);

    if (state.settings.skipHistory) {
        const downloaded = await checkDownloaded(item.id, invocation);
        assertProcessInvocation(invocation);
        if (downloaded && downloaded.deleted && state.settings.redownloadDeleted) {
            // 软删除记录 + 允许重下：当作未下载继续走正常下载流程（落库后删除标记自动复位）
        } else if (downloaded && downloaded.deleted) {
            item.status = 'skipped';
            item.lastMessage = bt('queue.message.skipped-deleted', '跳过 — 已经下载过，但被删除');
            item.endTime = new Date().toISOString();
            updateStats();
            saveQueue();
            renderQueue(item, true);
            return;
        } else if (downloaded) {
            // 若已有记录缺少标题，
            // 拉取 Pixiv 元数据补齐标题、作者和简介后再跳过。
            let recoveredMeta = false;
            if (state.settings.verifyHistoryFiles && !downloaded.title) {
                item.lastMessage = bt('queue.message.recovering-metadata', '正在补齐已下载作品的元数据...');
                renderQueue(item, true);
                try {
                    const meta = await getArtworkMeta(item.id, invocation);
                    assertProcessInvocation(invocation);
                    const recovered = await recoverArtworkMetadata(item.id, {
                        title: meta.illustTitle || '',
                        authorId: normalizeAuthorId(meta.authorId ?? meta.userId),
                        authorName: meta.authorName || meta.userName || '',
                        xRestrict: Number(meta.xRestrict ?? meta.xrestrict ?? 0),
                        isAi: meta?.isAi === true || Number(meta?.aiType ?? 0) >= 2,
                        description: meta.description ?? null
                    }, invocation);
                    assertProcessInvocation(invocation);
                    if (recovered && recovered.title) {
                        recoveredMeta = true;
                        item.title = recovered.title;
                    }
                } catch (e) {
                    assertProcessInvocation(invocation);
                    // best-effort：拉 meta 失败不影响跳过
                    console.warn(bt('download.log.skip-recover-meta-failed', '跳过恢复元数据失败: itemId={id}', {id: item.id}), e);
                }
            }
            item.status = 'skipped';
            item.lastMessage = recoveredMeta
                ? bt('queue.message.skipped-history-recovered', '跳过 — 已下载（自动补齐元数据）')
                : bt('queue.message.skipped-history', '跳过 — 历史记录中已存在');
            item.endTime = new Date().toISOString();
            updateStats();
            saveQueue();
            renderQueue(item, true);
            return;
        }
    }

    assertProcessInvocation(invocation);
    item.lastMessage = bt('queue.message.fetching-info', '正在获取作品信息...');
    renderCurrent(item);
    setDockStatus({key: 'status.fetching-metadata', fallback: '获取信息：{id}', args: {id: item.id}}, 'info');
    renderQueue(item, true);

    try {
        const meta = await getArtworkMeta(item.id, invocation);
        assertProcessInvocation(invocation);
        item.title = meta.illustTitle || item.title || bt('queue.artwork-fallback', '作品 {id}', {id: item.id});
        item.illustType = meta.illustType;
        const metaAuthorId = normalizeAuthorId(meta.authorId ?? meta.userId);
        if (metaAuthorId) item.authorId = metaAuthorId;
        if (meta.authorName || meta.userName) item.authorName = meta.authorName || meta.userName;

        const xRestrict = Number(meta.xRestrict ?? meta.xrestrict ?? 0);
        const isAi = meta?.isAi === true || Number(meta?.aiType ?? 0) >= 2;
        const filterSkipReason = evaluateDownloadFilterSkip(meta, 'illust');
        if (filterSkipReason) {
            item.status = 'skipped';
            item.lastMessage = filterSkipReason;
            item.endTime = new Date().toISOString();
            updateStats();
            saveQueue();
            renderQueue(item, true);
            return;
        }

        item.xRestrict = xRestrict;
        item.isAi = isAi;
        const acquisitionMode = queueDownloadMode(item.source);
        const isUserMode = acquisitionMode === 'user';
        let urls, ugoiraData = null;

        item.lastMessage = bt('queue.message.fetching-images', '正在获取图片地址...');
        renderQueue(item, true);

        if (meta.illustType === 2) {
            const ugoira = await getUgoiraMeta(item.id, invocation);
            assertProcessInvocation(invocation);
            ugoiraData = {zipUrl: ugoira.zipUrl, delays: ugoira.delays};
            urls = [ugoira.zipUrl];
            item.totalImages = 1;
        } else {
            urls = await getArtworkPages(item.id, invocation);
            assertProcessInvocation(invocation);
            if (!urls.length) throw new Error(bt('queue.message.no-image-url', '未获取到图片 URL'));
            item.totalImages = urls.length;
        }

        item.downloadedCount = 0;
        item.bookmarkResult = null;
        item.collectionResult = null;
        item.ugoiraProgress = null;
        item.imageProgress = null;
        saveQueue();
        renderQueue(item, true);

        setDockStatus({key: 'status.downloading-title', fallback: '下载中：{title}', args: {title: item.title}}, 'info');
        const fallbackAuthorId = isUserMode ? normalizeAuthorId(state.userId) : null;
        const fallbackAuthorName = isUserMode ? (item.username || state.username || state.userId || '') : '';
        const seriesInfo = (item.seriesId && item.seriesId > 0)
            ? {seriesId: item.seriesId, seriesOrder: item.seriesOrder ?? null, seriesTitle: item.seriesTitle || null}
            : (meta.seriesId
                ? {seriesId: meta.seriesId, seriesOrder: meta.seriesOrder ?? null, seriesTitle: meta.seriesTitle || null}
                : null);
        const dlData = await sendDownload(
            item.id, urls, item.title,
            isUserMode, item.username || '',
            item.authorId ?? fallbackAuthorId,
            item.authorName || fallbackAuthorName,
            xRestrict, isAi, ugoiraData,
            meta.description ?? null,
            Array.isArray(meta.tags) ? meta.tags : [],
            seriesInfo,
            meta.illustType ?? null,
            meta.rawMetaJson || null,
            invocation, acquisitionMode
        );
        assertProcessInvocation(invocation);
        if (dlData?.taskId) invocation.bindTask(dlData.taskId);
        if (dlData && dlData.alreadyDownloaded) {
            item.status = 'skipped';
            item.lastMessage = bt('queue.message.skipped-server-downloaded', '跳过 — 已下载（服务器确认）');
            item.endTime = new Date().toISOString();
            updateStats();
            saveQueue();
            renderQueue(item, true);
            setDockStatus({key: 'status.skipped-downloaded-title', fallback: '跳过：{title}（已下载）', args: {title: item.title}}, 'info');
            return;
        }
        openSSE(item.id);
        const ssePromise = waitForFinalStatusBySSE(item.id, STATUS_TIMEOUT_MS, invocation);
        item.lastMessage = bt('queue.message.waiting-completion', '下载中，等待完成...');
        renderQueue(item, true);

        const final = await ssePromise;
        assertProcessInvocation(invocation);

        if (final && final.cancelled) {
            item.status = 'paused';
            item.statusMessageKey = 'queue.stage.cancelled';
            item.lastMessage = bt('queue.stage.cancelled', null);
            item.lastMessageParts = null;
            item.imageProgress = null;
            item.ugoiraProgress = null;
        } else if (final && final.completed && !final.failed) {
            const dCount = final.downloadedCount !== undefined ? final.downloadedCount : item.totalImages;
            item.downloadedCount = dCount;
            item.bookmarkResult = final.bookmarkResult || null;
            item.collectionResult = final.collectionResult || null;
            item.ugoiraProgress = mergeUgoiraProgress(item.ugoiraProgress, final.ugoiraProgress);
            item.imageProgress = final.imageProgress || null;
            if (dCount < item.totalImages) {
                item.status = 'failed';
                item.lastMessage = bt(
                    'queue.message.failed-partial',
                    '失败 — 仅 {downloaded}/{total} 张已下载',
                    {downloaded: dCount, total: item.totalImages}
                );
                setDockStatus({key: 'status.failed-files-missing-title', fallback: '失败：{title} (文件缺失)', args: {title: item.title}}, 'error');
            } else {
                item.status = 'completed';
                item.statusMessageKey = 'batch:queue.message.completed-images';
                item.lastMessage = '';
                setDockStatus({key: 'status.completed-title', fallback: '完成：{title}', args: {title: item.title}}, 'success');
                notifyFirstDownloadCompleted();
                // 刷新配额显示（每完成一个作品计 1）
                if (dockState.quota.enabled) {
                    dockState.quota.artworksUsed = Math.min(dockState.quota.maxArtworks, dockState.quota.artworksUsed + 1);
                    renderQuotaBar();
                }
            }
        } else if (final && final.failed) {
                if (final.errorCode === 'ACQUISITION_CREDENTIALS_UNAVAILABLE')
                    throw Object.assign(new Error(final.message), {code: final.errorCode});
            item.ugoiraProgress = mergeUgoiraProgress(item.ugoiraProgress, final.ugoiraProgress);
            item.imageProgress = final.imageProgress || null;
            item.status = 'failed';
            item.lastMessage = bt(
                'queue.message.failed-backend',
                '失败 — {message}',
                {message: final.message || bt('status.backend-failure', '后端返回失败')}
            );
            setDockStatus({key: 'status.failed-title', fallback: '失败：{title}', args: {title: item.title}}, 'error');
        } else {
            try {
                const check = await getDownloadStatus(item.id, invocation);
                assertProcessInvocation(invocation);
                if (check && check.cancelled) {
                    item.status = 'paused';
                    item.statusMessageKey = 'queue.stage.cancelled';
                    item.lastMessage = bt('queue.stage.cancelled', null);
                    item.lastMessageParts = null;
                    item.imageProgress = null;
                    item.ugoiraProgress = null;
                } else if (check && check.failed) {
                            if (check.errorCode === 'ACQUISITION_CREDENTIALS_UNAVAILABLE')
                                throw Object.assign(new Error(check.message), {code: check.errorCode});
                    item.status = 'failed';
                    item.lastMessage = bt('queue.message.failed-backend', null, {message: check.message || bt('status.backend-failure', null)});
                } else if (check && check.completed) {
                    const dCount = check.downloadedCount !== undefined ? check.downloadedCount : 0;
                    item.downloadedCount = dCount;
                    item.bookmarkResult = check.bookmarkResult || null;
                    item.collectionResult = check.collectionResult || null;
                    item.ugoiraProgress = mergeUgoiraProgress(item.ugoiraProgress, check.ugoiraProgress);
                    item.imageProgress = check.imageProgress || null;
                    if (dCount < item.totalImages) {
                        item.status = 'failed';
                        item.lastMessage = bt(
                            'queue.message.failed-files-missing',
                            '失败 — 文件缺失 ({downloaded}/{total})',
                            {downloaded: dCount, total: item.totalImages}
                        );
                    } else {
                        item.status = 'completed';
                        item.statusMessageKey = 'batch:queue.message.completed-confirmed';
                        item.lastMessage = '';
                        notifyFirstDownloadCompleted();
                    }
                } else {
                    item.status = 'failed';
                    item.lastMessage = bt('queue.message.failed-timeout', '失败 — 超时未收到完成状态');
                }
            } catch (error) {
                assertProcessInvocation(invocation);
                if (error?.code === 'ACQUISITION_CREDENTIALS_UNAVAILABLE') throw error;
                item.status = 'failed';
                item.lastMessage = bt('queue.message.failed-status-error', '失败 — 状态查询异常');
            }
        }
    } catch (e) {
        assertProcessInvocation(invocation);
        item.statusMessageKey = null;
        if (e.code === 'ACQUISITION_CREDENTIALS_UNAVAILABLE') throw e;
        if (handlePathActionError(item, e)) return;
        if (e.message === 'quota_exceeded') {
            item.status = 'failed';
            item.statusMessageKey = 'batch:queue.message.failed-quota';
            item.lastMessage = '';
            item.lastMessageParts = null;
        } else {
            item.status = 'failed';
            item.lastMessage = bt('queue.message.failed-backend', '失败 — {message}', {message: e.message});
            setDockStatus({key: 'status.error-item', fallback: '错误：{id} — {message}', args: {id: item.id, message: e.message}}, 'error');
        }
    } finally {
        if (!invocation || invocation.isActive()) {
            closeSSE(item.id);
            item.endTime = item.endTime || new Date().toISOString();
            updateStats();
            saveQueue();
            renderQueue(item, true);
            renderCurrent(null);
        }
    }
}

function pause() {
    if (!state.isRunning) return;
    state.isPaused = true;
    state.queue.forEach(q => {
        if (q.status === 'pending') q.status = 'paused';
    });
    saveQueue();
    renderQueue();
    const active = state.queue.filter(q => q.status === 'downloading').length;
    setDockStatus(
        active > 0
            ? {key: 'status.pausing-active', fallback: '正在暂停... (等待 {count} 个任务完成)', args: {count: active}}
            : {key: 'status.paused', fallback: '已暂停'},
        'warning'
    );
    updateButtonsState();
}

function resume() {
    if (!state.isRunning) {
        start();
        return;
    }
    state.isPaused = false;
    state.queue.forEach(q => {
        if (q.status === 'paused' && !q.recoveryState) q.status = 'pending';
    });
    saveQueue();
    renderQueue();
    setDockStatus({key: 'status.resume-download', fallback: '继续下载'}, 'info');
    updateButtonsState();
}

function stopAndClear() {
    clearDownloadQueue();
    setDockStatus({key: 'status.queue-cleared', fallback: '队列已清除'}, 'info');
}

/* ============================================================
   按钮处理
   ============================================================ */
async function handleStart() {
    // 布局偏好调查预加载：点击开始下载即异步预热 SDK 与服务端状态，
    // 首个作品完成时弹窗不再等待（失败不影响下载）。
    if (window.PixivLayoutFeedback && typeof window.PixivLayoutFeedback.preload === 'function') {
        try {
            window.PixivLayoutFeedback.preload();
        } catch (_) {
            // 预加载失败不影响下载
        }
    }
    start();
}

function handlePause() {
    if (state.isPaused) resume(); else pause();
}

async function handleRetry() {
    const failed = state.queue.filter(q => q.status === 'failed');
    if (!failed.length) {
        await abAlert('alert.no-failed', '当前没有失败的作品');
        return;
    }
    failed.forEach(q => {
        q.status = 'pending';
        q.lastMessage = '';
        q.startTime = null;
        q.endTime = null;
    });
    saveQueue();
    renderQueue();
    await start();
}

async function handleClear() {
    if (!await abConfirm('dialog.confirm-clear-queue', '确认清除队列？')) return;
    stopAndClear();
}

// 单项取消：POST /api/download/queue/{queueType}/cancel（workKey + descriptor owner 四元组）
async function requestQueueItemCancel(id) {
    const item = state.queue.find(candidate => String(candidate.id) === String(id));
    if (!item || item.status !== 'downloading' || (!item.taskId && !item.cancelWorkKey)) {
        setDockStatus({key: 'status.cancel-failed', fallback: '取消下载请求失败'}, 'error');
        return false;
    }
    const runtime = window.PixivBatch && window.PixivBatch.queueTypes;
    if (!runtime || !runtime.canCancel(item)) {
        setDockStatus({key: 'status.cancel-failed', fallback: '取消下载请求失败'}, 'error');
        return false;
    }
    try {
        await runtime.cancel(item);
        setDockStatus({key: 'status.cancel-requested', fallback: '已请求取消下载'}, 'success');
        return true;
    } catch (e) {
        console.warn('[queue] 队列单项取消请求失败：', item.kind, e);
        setDockStatus({key: 'status.cancel-failed', fallback: '取消下载请求失败'}, 'error');
        renderQueue();
        return false;
    }
}

window.PixivBatchAlt.engine = Object.assign(window.PixivBatchAlt.engine, {
    start, pause, resume, stopAndClear,
    handleStart, handlePause, handleRetry, handleClear,
    ensureWorkers, sendDownload, processSingle, processIllustItem,
    ensureSharedSSE, closeAllSSE, openSSE, closeSSE,
    initQuota, showArchiveCard, triggerAdminPack, requestQueueItemCancel
});
