// 纯规则：标签、看板列、PR 关联与发布判断。不做任何网络访问。

// 标签与看板列都按 ID 识别；注释里的名称只供阅读，改名不影响行为。
export const LABEL = Object.freeze({
    triage: 'LA_kwDOQPc4Nc8AAAACmZLmeQ', // status: needs triage
    confirmed: 'LA_kwDOQPc4Nc8AAAACmZL0Iw', // status: confirmed
    planned: 'LA_kwDOQPc4Nc8AAAACmZL6CA', // status: planned
    inProgress: 'LA_kwDOQPc4Nc8AAAACmZMgbw', // status: in progress
    blocked: 'LA_kwDOQPc4Nc8AAAACmZMo7g', // status: blocked
    waiting: 'LA_kwDOQPc4Nc8AAAACmZMviw', // status: waiting for response
    reproduction: 'LA_kwDOQPc4Nc8AAAACmZM20Q', // status: needs reproduction
    review: 'LA_kwDOQPc4Nc8AAAAC3A09wQ', // status: needs review
    changesRequested: 'LA_kwDOQPc4Nc8AAAAC3A0-Pg', // status: changes requested
    fixed: 'LA_kwDOQPc4Nc8AAAACmZN7ow', // status: fixed
    implemented: 'LA_kwDOQPc4Nc8AAAACmZRkTw', // status: implemented
    released: 'LA_kwDOQPc4Nc8AAAACmZOBwQ', // status: released
    bug: 'LA_kwDOQPc4Nc8AAAACO2bT0A', // bug
    documentation: 'LA_kwDOQPc4Nc8AAAACO2bT1Q', // documentation
    enhancement: 'LA_kwDOQPc4Nc8AAAACO2bT4A', // enhancement
    feature: 'LA_kwDOQPc4Nc8AAAACmZNFsg', // feature
    question: 'LA_kwDOQPc4Nc8AAAACO2bT9g', // question
    high: 'LA_kwDOQPc4Nc8AAAACmZLGGg', // priority: high
    medium: 'LA_kwDOQPc4Nc8AAAACmZLM5w', // priority: medium
    low: 'LA_kwDOQPc4Nc8AAAACmZLUCQ', // priority: low
    duplicate: 'LA_kwDOQPc4Nc8AAAACO2bT2w', // duplicate
    invalid: 'LA_kwDOQPc4Nc8AAAACO2bT8g', // invalid
    wontfix: 'LA_kwDOQPc4Nc8AAAACO2bT-g', // wontfix
    cannotReproduce: 'LA_kwDOQPc4Nc8AAAACmZQouw', // cannot reproduce
    notPlanned: 'LA_kwDOQPc4Nc8AAAACmZQxBw', // not planned
    outOfScope: 'LA_kwDOQPc4Nc8AAAACmZQ4_g', // out of scope
});

export const BOARD = Object.freeze({
    project: 'PVT_kwHOBPXjTs4BuErE', // Pixivdownloader Roadmap
    field: 'PVTSSF_lAHOBPXjTs4BuErEzhsK3ik', // Status
    columns: Object.freeze({
        todoDocs: '3bbb871f', // Todo(gh-pages)
        todo: 'f75ad846', // Todo
        inProgress: '47fc9ee4', // In Progress
        waiting: '519a729e', // Waiting for response
        pendingRelease: '614b39e4', // Pending release
        released: '6308a3e2', // Released
        wontDo: 'c0283841', // Won't Do
    }),
});

const PRIORITY = new Set([LABEL.high, LABEL.medium, LABEL.low]);
const TYPES = new Set([LABEL.bug, LABEL.enhancement, LABEL.feature, LABEL.question, LABEL.documentation]);
const DISMISSED = new Set([LABEL.duplicate, LABEL.invalid, LABEL.wontfix, LABEL.cannotReproduce, LABEL.notPlanned, LABEL.outOfScope]);
// 直接给出处理结论或完成结果的标签，只能由人或发布证据决定。
const CONCLUSIONS = new Set([...DISMISSED, LABEL.fixed, LABEL.implemented, LABEL.released]);

const STATUS = new Set(['triage', 'confirmed', 'planned', 'inProgress', 'blocked', 'waiting', 'reproduction', 'review',
    'changesRequested', 'fixed', 'implemented', 'released'].map((key) => LABEL[key]));

export const labelIds = (issue) => issue.labels.nodes.map((label) => label.id);
export const isStatus = (id) => STATUS.has(id);
export const hasType = (labels) => labels.some((id) => TYPES.has(id));
export const isDismissed = (labels) => labels.some((id) => DISMISSED.has(id));
/** AI 可以选择的标签。 */
export const isSuggestible = (id) => !CONCLUSIONS.has(id);

/**
 * 从 AI 建议中取出要新增的标签：只接受允许的 ID，进度与优先级各最多一个，
 * 且不覆盖 issue 已有的进度或优先级。
 */
export function acceptedSuggestions(suggested, existing, allowed) {
    const accepted = [];
    for (const id of suggested) {
        if (!allowed.has(id) || !isSuggestible(id) || existing.includes(id) || accepted.includes(id)) continue;
        const group = [STATUS, PRIORITY].find((ids) => ids.has(id));
        if (group && [...existing, ...accepted].some((other) => group.has(other))) continue;
        accepted.push(id);
    }
    return accepted;
}

/** 以“已完成”关闭、但改动还没有发布。 */
export function awaitsRelease({ stateReason, labels }) {
    return stateReason === 'COMPLETED' && (labels.includes(LABEL.fixed) || labels.includes(LABEL.implemented));
}

/**
 * 计算 issue 应在的看板列。
 * @returns {{column: string, addIfMissing: boolean} | null} null 表示不移动
 */
export function targetColumn({ state, stateReason, labels }) {
    const has = (key) => labels.includes(LABEL[key]);
    const card = (column, addIfMissing = true) => ({ column, addIfMissing });
    if (has('released')) return card('released');
    // 关闭后只移动已有卡片，不把看板外的 issue 补进来。
    if (state === 'CLOSED') return card(awaitsRelease({ stateReason, labels }) ? 'pendingRelease' : 'wontDo', false);
    if (has('fixed') || has('implemented')) return card('pendingRelease');
    if (has('waiting') || has('reproduction')) return card('waiting');
    if (has('inProgress')) return card('inProgress');
    if (has('planned')) return card(has('documentation') ? 'todoDocs' : 'todo');
    if (has('confirmed')) return card('todo');
    return has('triage') ? card('todo', false) : null;
}

/**
 * 读取 PR 正文「## 关联」一节里的 issue。
 * 「完成 #N」表示该 issue 的改动已全部做完；「关联 #N」只表示相关，不改变进度。
 * 模板注释、其它章节的叙述和跨仓库编号都不算。
 */
export function issueLinks(body) {
    const completed = new Set();
    const linked = new Set();
    let inside = false;
    const lines = typeof body === 'string' ? body.replace(/<!--[\s\S]*?(?:-->|$)/gu, '').split(/\r\n|\r|\n/u) : [];
    for (const raw of lines) {
        const line = raw.trim();
        const heading = /^#{1,6}\s+(.*)$/u.exec(line);
        if (heading) {
            inside = heading[1].trim() === '关联';
            continue;
        }
        if (!inside) continue;
        const match = /^(?:[-*+]\s+)?(完成|关联)\s*[:：]?\s*(#[1-9]\d{0,8}(?:[\s、，,和]*#[1-9]\d{0,8})*)(?=$|[\s。.；;，,、])/u.exec(line);
        if (!match) continue;
        for (const [, number] of match[2].matchAll(/#(\d+)/gu)) {
            linked.add(Number(number));
            if (match[1] === '完成') completed.add(Number(number));
        }
    }
    return { completed: [...completed], linked: [...linked] };
}

/** 只接受提交正文里的完整完成标识，普通感谢仍只归属贡献。 */
export function* completedIssuesInCommit(body) {
    const pattern = /^-[ \t]+(?:完成[ \t]+#([1-9]\d{0,8})[ \t]*[。.]?[ \t]*|感谢\(完成\)[ \t]+@[a-z\d][a-z\d-]*[ \t]+#([1-9]\d{0,8})(?:[ \t]+[^\r\n]*)?[ \t]*)$/gimu;
    for (const [, plain, thanked] of body.matchAll(pattern)) yield Number(plain ?? thanked);
}

/** 合并后应换成的进度标签；类型不明或已发布时返回 null。 */
export function completionLabel(labels) {
    if (labels.includes(LABEL.released)) return null;
    if (labels.includes(LABEL.bug)) return LABEL.fixed;
    return labels.includes(LABEL.enhancement) || labels.includes(LABEL.feature) ? LABEL.implemented : null;
}

/** 用一个进度标签替换其它进度标签，保留类型、领域和优先级。 */
export function replaceStatus(labels, status) {
    return [...labels.filter((id) => !isStatus(id)), status];
}

export function sameLabels(a, b) {
    return a.length === b.length && a.every((id) => b.includes(id));
}

/** 仅接受已公开的正式应用版本；nightly、预发布与草稿都不算。 */
export function isStableRelease(release) {
    return release?.draft === false && release.prerelease === false
        && typeof release.tag === 'string' && /^v\d+\.\d+\.\d+$/u.test(release.tag);
}

/**
 * 至少一项证据在 tag 内，且所有已合并的关联 PR 都在 tag 内。
 * 提交引用可能来自已被改写的历史，因此只要求其中一个可达。
 */
export function releaseVerdict({ pullRequests, commits }, contained) {
    if (pullRequests.length + commits.length === 0) return 'no_release_evidence';
    if (pullRequests.some((sha) => !contained.has(sha))) return 'linked_pr_not_in_release';
    if (pullRequests.length === 0 && !commits.some((sha) => contained.has(sha))) return 'commit_not_in_release';
    return 'released';
}

/** 正式版按发布时间从新到旧排列时，指定版本的上一个正式版。 */
export function previousRelease(releases, tag) {
    const stable = releases.filter(isStableRelease).sort((a, b) => Date.parse(b.publishedAt) - Date.parse(a.publishedAt));
    const index = stable.findIndex((release) => release.tag === tag);
    return index < 0 ? null : stable[index + 1] ?? null;
}

export function releaseComment(release) {
    return `已在 [${release.tag}](${release.url}) 中发布。\n\nReleased in [${release.tag}](${release.url}).`;
}

export function reminderComment(login) {
    return `@${login} 这个 issue 还在等待补充信息。方便时请回复之前的问题；若问题已解决，也请告知。\n\n`
        + 'This issue is still waiting for more information. Please reply to the earlier question when you can, '
        + 'or let us know if it is already resolved.';
}
