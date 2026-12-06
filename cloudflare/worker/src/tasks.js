// 业务任务。每个任务都可重复执行：先读当前状态，只补齐差异。
// 仓库、issue、标签、账号和看板都按 ID 读取与判断。
import {
    BOARD, LABEL, awaitsRelease, completedIssuesInCommit, completionLabel, isDismissed, isStableRelease, isStatus,
    issueLinks, labelIds, previousRelease, releaseComment, releaseVerdict, reminderComment, replaceStatus, sameLabels, targetColumn,
} from './rules.js';

const DAY_MS = 86_400_000;
const PR_LOOKBACK_MS = 3 * DAY_MS;
// 每个发布收尾的 issue 需要改标签、留言、关闭三次写入。
const WRITES_PER_RELEASED_ISSUE = 3;
const RELEASE_COMMIT_PAGE_SIZE = 50;
const MAX_RELEASE_COMPLETION_MARKS = 50;

const isMaintainer = (association) => ['OWNER', 'MEMBER', 'COLLABORATOR'].includes(association);

const ISSUE_FIELDS = `id number state stateReason labels(first:50){nodes{id}}
  projectItems(first:20,includeArchived:false){nodes{id project{id} fieldValues(first:30){nodes{
    ... on ProjectV2ItemFieldSingleSelectValue{optionId field{... on ProjectV2SingleSelectField{id}}}}}}}`;
const BOARD_FIELD = 'field:node(id:$field){... on ProjectV2SingleSelectField{options{id}}}';

async function moveIssue(github, field, issue, log) {
    const target = targetColumn({ state: issue.state, stateReason: issue.stateReason, labels: labelIds(issue) });
    if (!target) return 'no_target_column';
    const option = BOARD.columns[target.column];
    if (!field?.options?.some((entry) => entry.id === option)) {
        log('warn', 'board_option_missing', { issue: issue.number, column: target.column });
        return 'board_option_missing';
    }
    const card = issue.projectItems.nodes.find((entry) => entry?.project?.id === BOARD.project);
    if (!card && !target.addIfMissing) return 'not_on_board';
    if (card?.fieldValues.nodes.some((value) => value?.field?.id === BOARD.field && value.optionId === option)) {
        return 'already_in_column';
    }
    await github.moveProjectItem(issue, card ? card.id : await github.addProjectItem(issue), target.column);
    return 'moved';
}

/** 按 issue 当前标签移动看板；不使用事件里的旧标签，避免乱序投递。 */
export async function syncBoardIssue({ github, log }, issueId) {
    const data = await github.projectQuery(
        `query($issue:ID!,$field:ID!){${BOARD_FIELD} issue:node(id:$issue){... on Issue{${ISSUE_FIELDS}}}}`,
        { issue: issueId, field: BOARD.field });
    return { board: await moveIssue(github, data.field, data.issue, log) };
}

/** 已发布的 issue 被重新打开后转回待分类；标签事件会再移动看板。 */
export async function handleReopened(context, issueId) {
    const { github } = context;
    const { issue } = await github.repoQuery('query($issue:ID!){issue:node(id:$issue){... on Issue{id number state labels(first:50){nodes{id}}}}}',
        { issue: issueId });
    const labels = labelIds(issue);
    if (issue.state !== 'OPEN' || !labels.includes(LABEL.released)) return syncBoardIssue(context, issueId);
    await github.setLabels(issue, replaceStatus(labels, LABEL.triage));
    return { issue: issue.number, result: 'released_label_cleared' };
}

/** 对账：所有未关闭的 issue，加上最近更新的已关闭 issue。 */
export async function reconcileBoard({ github, config, log }) {
    const counts = {};
    let cursor = null;
    do {
        const { field, repository } = await github.projectQuery(
            `query($repository:ID!,$field:ID!,$cursor:String){${BOARD_FIELD} repository:node(id:$repository){... on Repository{
              open:issues(states:OPEN,first:50,after:$cursor){pageInfo{hasNextPage endCursor} nodes{${ISSUE_FIELDS}}}
              closed:issues(states:CLOSED,first:30,orderBy:{field:UPDATED_AT,direction:DESC}){nodes{${ISSUE_FIELDS}}}}}}`,
            { repository: config.repositoryNodeId, field: BOARD.field, cursor });
        const { open, closed } = repository;
        // 已关闭的 issue 只移动看板上已有的卡片，不把历史补进看板。
        const listed = cursor ? open.nodes : [...open.nodes, ...closed.nodes.filter((issue) =>
            issue.projectItems.nodes.some((item) => item?.project?.id === BOARD.project))];
        for (const issue of listed) {
            const outcome = github.remaining < 2 ? 'deferred_request_budget' : await moveIssue(github, field, issue, log);
            counts[outcome] = (counts[outcome] || 0) + 1;
        }
        cursor = open.pageInfo.hasNextPage && github.remaining > 2 ? open.pageInfo.endCursor : null;
    } while (cursor);
    return counts;
}

async function labelCompleted({ github, config }, number, { mergedAt } = {}) {
    const { repository } = await github.repoQuery(
        `query($repository:ID!,$number:Int!){repository:node(id:$repository){... on Repository{issueOrPullRequest(number:$number){
          __typename ... on Issue{id number state labels(first:50){nodes{id}}
            timelineItems(itemTypes:[LABELED_EVENT,UNLABELED_EVENT],last:50){nodes{
              ... on LabeledEvent{createdAt label{id}} ... on UnlabeledEvent{createdAt label{id}}}}}}}}}`,
        { repository: config.repositoryNodeId, number });
    const issue = repository.issueOrPullRequest;
    if (issue?.__typename !== 'Issue') return 'not_an_issue';
    if (issue.state !== 'OPEN') return 'issue_closed';
    // 对账时尊重合并之后的人工改动。
    if (mergedAt && issue.timelineItems.nodes.some((event) => isStatus(event.label.id)
        && Date.parse(event.createdAt) > Date.parse(mergedAt))) return 'status_changed_after_merge';
    const labels = labelIds(issue);
    const status = completionLabel(labels);
    if (!status) return labels.includes(LABEL.released) ? 'already_released' : 'issue_type_unknown';
    const next = replaceStatus(labels, status);
    if (sameLabels(labels, next)) return 'already_labeled';
    await github.setLabels(issue, next);
    return status === LABEL.fixed ? 'fixed' : 'implemented';
}

/** PR 合并到默认分支后，把「完成 #N」的 issue 标为 fixed / implemented。 */
export async function completeMergedPullRequest(context, pr) {
    const issues = {};
    for (const number of issueLinks(pr.body).completed) {
        issues[number] = context.github.remaining < 2 ? 'deferred_request_budget'
            : await labelCompleted(context, number, { mergedAt: pr.recheck ? pr.merged_at : undefined });
    }
    return { pullRequest: pr.number, issues };
}

export async function reconcileMergedPullRequests(context, now = Date.now()) {
    const { github, config } = context;
    const { repository } = await github.repoQuery(
        `query($repository:ID!,$base:String!){repository:node(id:$repository){... on Repository{
          pullRequests(states:MERGED,baseRefName:$base,first:40,orderBy:{field:UPDATED_AT,direction:DESC}){nodes{number body mergedAt}}}}}`,
        { repository: config.repositoryNodeId, base: config.defaultBranch });
    const results = [];
    for (const pr of repository.pullRequests.nodes) {
        if (now - Date.parse(pr.mergedAt) > PR_LOOKBACK_MS) continue;
        const result = await completeMergedPullRequest(context,
            { number: pr.number, body: pr.body, merged_at: pr.mergedAt, recheck: true });
        if (Object.keys(result.issues).length) results.push(result);
    }
    return { results };
}

export const EVIDENCE_FIELDS = `timelineItems(itemTypes:[REFERENCED_EVENT,CROSS_REFERENCED_EVENT],first:100){pageInfo{hasNextPage} nodes{
  ... on ReferencedEvent{isCrossRepository commit{oid}}
  ... on CrossReferencedEvent{isCrossRepository source{... on PullRequest{merged baseRefName body mergeCommit{oid}}}}}}`;

/** 收集 issue 的发布证据：同仓库提交引用，以及已合并且明确关联它的 PR。 */
export function evidenceOf(issue, defaultBranch) {
    const commits = new Set();
    const pullRequests = new Set();
    for (const event of issue.timelineItems.nodes) {
        if (event.isCrossRepository) continue;
        if (event.commit) commits.add(event.commit.oid);
        const pr = event.source;
        if (!pr?.merged || pr.baseRefName !== defaultBranch || !pr.mergeCommit) continue;
        // 只是相关的 PR 也必须已经发布，否则同一 issue 的改动还没有发完。
        if (issueLinks(pr.body).linked.includes(issue.number)) pullRequests.add(pr.mergeCommit.oid);
    }
    return { commits: [...commits], pullRequests: [...pullRequests] };
}

/** 一次查询判断哪些提交包含在 tag 中。 */
export async function containedCommits({ github, config }, tag, shas) {
    const contained = new Set();
    const unique = [...new Set(shas)].filter((sha) => /^[0-9a-f]{40}$/u.test(sha));
    for (let start = 0; start < unique.length; start += 50) {
        const batch = unique.slice(start, start + 50);
        const { repository } = await github.repoQuery(
            `query($repository:ID!,$tag:String!){repository:node(id:$repository){... on Repository{ref(qualifiedName:$tag){
              ${batch.map((sha, index) => `c${index}:compare(headRef:"${sha}"){status}`).join(' ')}}}}}`,
            { repository: config.repositoryNodeId, tag: `refs/tags/${tag}` });
        if (!repository.ref) return null;
        batch.forEach((sha, index) => {
            // 以 tag 为基准：提交落后或相同，说明它是 tag 的祖先。
            if (['BEHIND', 'IDENTICAL'].includes(repository.ref[`c${index}`]?.status)) contained.add(sha);
        });
    }
    return contained;
}

const RELEASE_FIELDS = 'tagName url isDraft isPrerelease publishedAt';
const toRelease = (node) => ({ tag: node.tagName, url: node.url, draft: node.isDraft, prerelease: node.isPrerelease,
    publishedAt: node.publishedAt });

async function releaseCompletionMarks({ github, config, log }, release, history, publishedAt) {
    const issues = new Set();
    const earlier = history.filter((entry) => isStableRelease(entry) && entry.tag !== release.tag
        && Date.parse(entry.publishedAt) < publishedAt);
    const skip = (reason) => {
        log('warn', reason, { tag: release.tag });
        return new Set();
    };
    if (!earlier.length) return skip('release_completion_baseline_unknown');
    if (github.remaining < WRITES_PER_RELEASED_ISSUE + 2) return skip('release_completion_deferred');
    const refs = earlier.map(({ tag }, index) => `r${index}:compare(headRef:${JSON.stringify(`refs/tags/${tag}`)}){status behindBy}`);
    const { repository } = await github.repoQuery(
        `query($repository:ID!,$tag:String!){repository:node(id:$repository){... on Repository{ref(qualifiedName:$tag){
          target{... on Commit{oid} ... on Tag{target{... on Commit{oid}}}} ${refs.join(' ')}}}}}`,
        { repository: config.repositoryNodeId, tag: `refs/tags/${release.tag}` });
    const ref = repository.ref;
    if (!ref) return null;
    const head = ref.target?.oid ?? ref.target?.target?.oid;
    const baselines = earlier.map((entry, index) => ({ entry, comparison: ref[`r${index}`] }))
        .filter(({ comparison }) => ['BEHIND', 'IDENTICAL'].includes(comparison?.status));
    const baseline = baselines.sort((a, b) => a.comparison.behindBy - b.comparison.behindBy
        || Date.parse(b.entry.publishedAt) - Date.parse(a.entry.publishedAt))[0];
    if (!baseline || !/^[0-9a-f]{40}$/u.test(head)) return skip('release_completion_baseline_unknown');
    if (baseline.comparison.status === 'IDENTICAL') return issues;

    let cursor = null;
    do {
        if (github.remaining < WRITES_PER_RELEASED_ISSUE + 2) return skip('release_completion_deferred');
        const { repository: source } = await github.repoQuery(
            `query($repository:ID!,$base:String!,$head:String!,$cursor:String){repository:node(id:$repository){... on Repository{
              ref(qualifiedName:$base){compare(headRef:$head){status
                commits(first:${RELEASE_COMMIT_PAGE_SIZE},after:$cursor){pageInfo{hasNextPage endCursor} nodes{messageBody}}}}}}}`,
            { repository: config.repositoryNodeId, base: `refs/tags/${baseline.entry.tag}`, head, cursor });
        const compared = source.ref?.compare;
        if (compared?.status !== 'AHEAD') return skip('release_completion_baseline_unknown');
        for (const { messageBody } of compared.commits.nodes) {
            for (const number of completedIssuesInCommit(messageBody ?? '')) {
                issues.add(number);
                if (issues.size > MAX_RELEASE_COMPLETION_MARKS) return skip('release_completion_marks_truncated');
            }
        }
        const { hasNextPage, endCursor } = compared.commits.pageInfo;
        if (hasNextPage && (!endCursor || endCursor === cursor)) return skip('release_completion_incomplete');
        cursor = hasNextPage ? endCursor : null;
    } while (cursor);
    return issues;
}

/** 正式版发布后，把确实包含在内的 issue 标为 released、留言并关闭。 */
export async function closeReleasedIssues(context, release) {
    const { github, config, log } = context;
    if (!isStableRelease(release)) return { skipped: 'not_a_stable_release' };
    const issueFields = `id number state stateReason labels(first:50){nodes{id}}
        comments(last:30){nodes{viewerDidAuthor body}}
        closures:timelineItems(itemTypes:[CLOSED_EVENT],last:1){nodes{... on ClosedEvent{createdAt}}}`;
    const fields = `pageInfo{hasNextPage} nodes{${issueFields} ${EVIDENCE_FIELDS}}`;
    const { labels, started, repository } = await github.repoQuery(
        `query($labels:[ID!]!,$released:ID!,$repository:ID!){
          labels:nodes(ids:$labels){... on Label{issues(states:[OPEN,CLOSED],first:50,orderBy:{field:UPDATED_AT,direction:DESC}){${fields}}}}
          started:node(id:$released){... on Label{issues(states:OPEN,first:50){${fields}}}}
          repository:node(id:$repository){... on Repository{releases(first:30,orderBy:{field:CREATED_AT,direction:DESC}){nodes{${RELEASE_FIELDS}}}}}}`,
        { labels: [LABEL.fixed, LABEL.implemented], released: LABEL.released, repository: config.repositoryNodeId });
    const history = repository.releases.nodes.map(toRelease);
    const publishedAt = Date.parse(release.publishedAt ?? history.find(({ tag }) => tag === release.tag)?.publishedAt);
    const marked = await releaseCompletionMarks(context, release, history, publishedAt);
    if (!marked) return { skipped: 'release_tag_missing' };
    const candidates = new Map([...labels, started].flatMap((label) => label.issues.nodes).map((issue) => [issue.number, issue]));
    const issues = {};
    const additional = [...marked].filter((number) => !candidates.has(number));
    if (additional.length && github.remaining > WRITES_PER_RELEASED_ISSUE) {
        const lookups = additional.map((number) => `i${number}:issueOrPullRequest(number:${number}){__typename ... on Issue{${issueFields}}}`);
        const data = await github.repoQuery(
            `query($id:ID!){repository:node(id:$id){... on Repository{${lookups.join(' ')}}}}`,
            { id: config.repositoryNodeId }, additional.map((number) => `i${number}`));
        for (const number of additional) {
            const issue = data.repository[`i${number}`];
            if (issue?.__typename === 'Issue') candidates.set(number, issue);
            else issues[number] = 'not_an_issue';
        }
    } else {
        for (const number of additional) issues[number] = 'deferred_request_budget';
    }
    const pending = [];
    for (const issue of candidates.values()) {
        const current = labelIds(issue);
        const released = current.includes(LABEL.released);
        const explicit = marked.has(issue.number);
        if (issue.state === 'CLOSED' && (released || (explicit ? issue.stateReason !== 'COMPLETED'
            : !awaitsRelease({ stateReason: issue.stateReason, labels: current })))) continue;
        // 已标 released 却未关闭：只补完从未关闭过的；人工重新打开的不再关闭。
        const lastClosure = issue.closures.nodes[0];
        const reopened = issue.state === 'OPEN' && lastClosure
            && (released || (explicit && Date.parse(lastClosure.createdAt) >= publishedAt));
        if (reopened) issues[issue.number] = 'reopened_after_release';
        else if (explicit && isDismissed(current)) issues[issue.number] = 'issue_dismissed';
        else if (explicit) pending.push({ issue, explicit });
        else if (issue.timelineItems.pageInfo.hasNextPage) issues[issue.number] = 'evidence_incomplete';
        else pending.push({ issue, evidence: evidenceOf(issue, config.defaultBranch) });
    }
    const shas = pending.flatMap(({ evidence }) => evidence ? [...evidence.commits, ...evidence.pullRequests] : []);
    const contained = await containedCommits(context, release.tag, shas);
    if (!contained) return { skipped: 'release_tag_missing' };
    // 已关闭的 issue 只在首个包含它的版本处理，避免给更早发布的 issue 写上错误的版本号。
    const previous = pending.some(({ issue, explicit }) => issue.state === 'CLOSED' && !explicit)
        ? previousRelease(history, release.tag) : null;
    const earlier = previous ? await containedCommits(context, previous.tag, shas) : null;
    for (const { issue, evidence, explicit } of pending) {
        const closed = issue.state === 'CLOSED';
        let verdict = explicit ? 'released' : releaseVerdict(evidence, contained);
        if (!explicit && verdict === 'released' && closed && (!earlier || releaseVerdict(evidence, earlier) === 'released')) {
            verdict = earlier ? 'released_in_earlier_version' : 'previous_release_unknown';
        }
        if (verdict === 'released' && github.remaining < WRITES_PER_RELEASED_ISSUE) verdict = 'deferred_request_budget';
        issues[issue.number] = verdict;
        if (verdict !== 'released') continue;
        const current = labelIds(issue);
        const label = async () => {
            if (!current.includes(LABEL.released)) await github.setLabels(issue, replaceStatus(current, LABEL.released));
        };
        const comment = async () => {
            const body = releaseComment(release);
            const posted = issue.comments.nodes.some((entry) => entry.viewerDidAuthor
                && (entry.body === body || entry.body?.startsWith(`${body}\n\n`)));
            if (!posted) await github.comment(issue, body, 'released');
        };
        // 中断后可以续做：未关闭的靠「released 但未关闭过」找回，已关闭的靠尚未替换的进度标签找回。
        if (closed) {
            await comment();
            await label();
        } else {
            await label();
            await comment();
            await github.closeCompleted(issue);
        }
    }
    if ([...labels, started].some((label) => label.issues.pageInfo.hasNextPage)) log('warn', 'release_issues_truncated', { tag: release.tag });
    return { tag: release.tag, issues };
}

export async function reconcileLatestRelease(context) {
    const { repository } = await context.github.repoQuery(
        `query($repository:ID!){repository:node(id:$repository){... on Repository{latestRelease{${RELEASE_FIELDS}}}}}`,
        { repository: context.config.repositoryNodeId });
    return closeReleasedIssues(context, repository.latestRelease && toRelease(repository.latestRelease));
}

function labelsAfterReply(labels) {
    const rest = labels.filter((id) => id !== LABEL.waiting);
    return rest.some(isStatus) ? rest : [...rest, LABEL.triage];
}

/** 报告者回复后摘掉等待标签；没有其它进度标签时转回待分类。 */
export async function handleReporterReply({ github }, { issue, comment }) {
    if (issue.pull_request) return { skipped: 'pull_request_comment' };
    if (issue.state !== 'open') return { skipped: 'issue_closed' };
    if (comment.user?.type === 'Bot' || comment.user?.id !== issue.user?.id) return { skipped: 'not_the_reporter' };
    if (isMaintainer(comment.author_association)) return { skipped: 'maintainer_comment' };
    const data = await github.repoQuery('query($issue:ID!){issue:node(id:$issue){... on Issue{id number labels(first:50){nodes{id}}}}}',
        { issue: issue.node_id });
    const current = labelIds(data.issue);
    if (!current.includes(LABEL.waiting)) return { skipped: 'not_waiting' };
    await github.setLabels(data.issue, labelsAfterReply(current));
    return { issue: data.issue.number, result: 'waiting_cleared' };
}

/** 每个等待周期最多提醒一次，不自动关闭。 */
export async function remindWaitingIssues({ github, config, log }, now = Date.now()) {
    const { label } = await github.repoQuery(
        `query($label:ID!){label:node(id:$label){... on Label{issues(states:OPEN,first:50,orderBy:{field:UPDATED_AT,direction:ASC}){
          pageInfo{hasNextPage} nodes{id number authorAssociation author{login ... on User{id}} labels(first:50){nodes{id}}
            comments(last:50){nodes{createdAt viewerDidAuthor authorAssociation author{... on User{id}}}}
            timelineItems(itemTypes:[LABELED_EVENT],last:50){nodes{... on LabeledEvent{createdAt label{id}}}}}}}}}`,
        { label: LABEL.waiting });
    const issues = {};
    for (const issue of label.issues.nodes) issues[issue.number] = await remind(github, config, issue, now);
    if (label.issues.pageInfo.hasNextPage) log('warn', 'waiting_issues_truncated', {});
    return { issues };
}

async function remind(github, config, issue, now) {
    if (github.remaining < 2) return 'deferred_request_budget';
    if (!issue.author?.id) return 'reporter_unavailable';
    if (isMaintainer(issue.authorAssociation)) return 'maintainer_issue';
    const labeled = issue.timelineItems.nodes.filter((event) => event.label?.id === LABEL.waiting).at(-1);
    if (!labeled) return 'waiting_since_unknown';
    const since = Date.parse(labeled.createdAt);
    const later = issue.comments.nodes.filter((comment) => Date.parse(comment.createdAt) > since);
    if (later.some((comment) => comment.author?.id === issue.author.id)) {
        await github.setLabels(issue, labelsAfterReply(labelIds(issue)));
        return 'waiting_cleared';
    }
    if (later.some((comment) => comment.viewerDidAuthor)) return 'already_reminded';
    // 标签可能由 AI 添加；没有维护者提过问题时，不催报告者回复。
    if (!issue.comments.nodes.some((comment) => isMaintainer(comment.authorAssociation))) return 'no_maintainer_question';
    if (now - since < config.waitingReminderDays * DAY_MS) return 'not_due';
    await github.comment(issue, reminderComment(issue.author.login), 'reminder');
    return 'reminded';
}
