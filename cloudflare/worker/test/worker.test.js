import test from 'node:test';
import assert from 'node:assert/strict';
import { createHmac, createPublicKey, generateKeyPairSync, verify } from 'node:crypto';
import { appJwt, verifySignature } from '../src/crypto.js';
import { BOARD, LABEL, releaseComment, reminderComment } from '../src/rules.js';
import worker, { handleScheduled, handleWebhook, readConfig } from '../src/index.js';

const keys = generateKeyPairSync('rsa', { modulusLength: 2048 });
const pkcs1 = keys.privateKey.export({ type: 'pkcs1', format: 'pem' });
const pkcs8 = keys.privateKey.export({ type: 'pkcs8', format: 'pem' });
const SECRET = 'webhook-secret-value';
const PROJECT_TOKEN = 'project-token-value';
const ATTRIBUTION = '由项目 Issue 自动化服务发布 · [查看自动化规则 / Automation rules](https://github.com/Sywyar/PixivDownloader/blob/master/cloudflare/worker/README.md)';

const env = (extra = {}) => ({
    REPO_ID: '1089943605', REPO_NODE_ID: 'R_kgDOQPc4NQ', OWNER_ID: '83223374', DEFAULT_BRANCH: 'master', WAITING_REMINDER_DAYS: '14', GITHUB_APP_CLIENT_ID: 'client', GITHUB_APP_PRIVATE_KEY: pkcs1,
    GITHUB_WEBHOOK_SECRET: SECRET, PROJECT_TOKEN, DRY_RUN: 'false', ...extra,
});

function harness(answer) {
    const calls = [];
    const logs = [];
    const sink = Object.fromEntries(['info', 'warn', 'error'].map((level) =>
        [level, (line) => logs.push({ level, ...JSON.parse(line) })]));
    const fetch = async (url, init) => {
        // 与 Workers 运行时一致：只接受 follow 和 manual。
        if (!['follow', 'manual'].includes(init.redirect)) throw new TypeError('Invalid redirect value');
        const path = url.replace('https://api.github.com', '');
        const body = init.body ? JSON.parse(init.body) : undefined;
        const call = { method: init.method, path, body, token: init.headers.authorization };
        calls.push(call);
        if (path.startsWith('/app/installations?')) return Response.json([{ id: 41, account: { id: 9 } }, { id: 42, account: { id: 83223374 } }]);
        if (path.endsWith('/access_tokens')) return Response.json({ token: 'installation-token' });
        const result = await answer(call);
        return result instanceof Response ? result : Response.json(result ?? {});
    };
    const waits = [];
    return {
        calls, logs,
        writes: () => calls.filter((call) => call.body?.query?.startsWith('mutation'))
            .map((call) => ({ ...call, name: /\{(\w+)\(input/u.exec(call.body.query)[1], vars: call.body.variables })),
        options: { fetch, sink },
        ctx: { waitUntil: (promise) => waits.push(promise) },
        waits,
    };
}

function webhook(event, payload, { secret = SECRET, signature } = {}) {
    const body = JSON.stringify({ repository: { id: 1089943605 }, ...payload });
    return new Request('https://worker.example/webhook', { method: 'POST', body, headers: {
        'x-github-event': event, 'x-github-delivery': '11111111-2222-3333-4444-555555555555',
        'x-hub-signature-256': signature ?? `sha256=${createHmac('sha256', secret).update(body).digest('hex')}`,
    } });
}

const ids = (...keys) => keys.map((key) => LABEL[key] ?? key);
const labels = (...keys) => ({ nodes: ids(...keys).map((id) => ({ id })) });
const field = (columns = Object.values(BOARD.columns)) => ({ options: columns.map((id) => ({ id })) });
const card = (column, id = 'IT1') => ({ nodes: [{ id, project: { id: BOARD.project }, fieldValues: { nodes: [{},
    { optionId: BOARD.columns[column], field: { id: BOARD.field } }] } }] });
const issueNode = (extra = {}) => ({ id: 'I1', number: 5, state: 'OPEN', labels: labels('bug', 'fixed'),
    projectItems: { nodes: [] }, ...extra });
const graphql = (data) => ({ data });

test('App JWT is accepted from both PKCS#1 and PKCS#8 keys', async () => {
    for (const pem of [pkcs1, pkcs8]) {
        const [head, claims, signature] = (await appJwt('client', pem)).split('.');
        assert.ok(verify('sha256', Buffer.from(`${head}.${claims}`), createPublicKey(keys.publicKey.export(
            { type: 'spki', format: 'pem' })), Buffer.from(signature, 'base64url')));
        const { iat, exp, iss } = JSON.parse(Buffer.from(claims, 'base64url'));
        assert.equal(iss, 'client');
        assert.ok(exp - iat <= 600);
    }
    await assert.rejects(appJwt('client', 'not a key'), /PEM/u);
});

test('signature verification rejects missing, malformed and wrong signatures', async () => {
    const body = new TextEncoder().encode('{}');
    const good = `sha256=${createHmac('sha256', SECRET).update('{}').digest('hex')}`;
    assert.equal(await verifySignature(SECRET, body, good), true);
    for (const header of [null, '', 'sha256=zz', good.slice(0, -1), good.replace('sha256', 'sha1')]) {
        assert.equal(await verifySignature(SECRET, body, header), false);
    }
    assert.equal(await verifySignature('other', body, good), false);
    assert.equal(await verifySignature('', body, good), false);
});

test('untrusted requests never reach GitHub', async () => {
    const h = harness(() => { throw new Error('must not be called'); });
    const bad = await handleWebhook(webhook('issues', { action: 'labeled', issue: { number: 5, node_id: 'I1' } }, { secret: 'wrong' }), env(), h.ctx, h.options);
    assert.equal(bad.status, 401);
    const foreign = await handleWebhook(webhook('issues', { action: 'labeled', issue: { number: 5, node_id: 'I1' }, repository: { id: 9 } }), env(), h.ctx, h.options);
    assert.equal(foreign.status, 200);
    assert.equal((await foreign.json()).skipped, 'other_repository');
    const big = new Request('https://worker.example/webhook', { method: 'POST', body: '{}', headers: { 'content-length': String(26 * 1024 * 1024) } });
    assert.equal((await handleWebhook(big, env(), h.ctx, h.options)).status, 413);
    assert.equal((await worker.fetch(new Request('https://worker.example/'), env(), h.ctx)).status, 404);
    assert.equal((await worker.fetch(new Request('https://worker.example/webhook'), env(), h.ctx)).status, 405);
    assert.equal(h.calls.length, 0);
});

test('ping and unrelated events succeed without doing anything', async () => {
    const h = harness(() => { throw new Error('must not be called'); });
    for (const [event, payload] of [['ping', {}], ['issues', { action: 'edited' }], ['release', { action: 'published', release: {} }],
        ['pull_request', { action: 'closed', pull_request: { merged: false, base: { ref: 'master' } } }],
        ['pull_request', { action: 'closed', pull_request: { merged: true, base: { ref: 'feat/x' } } }]]) {
        assert.equal((await handleWebhook(webhook(event, payload), env(), h.ctx, h.options)).status, 200);
    }
    assert.equal(h.calls.length, 0);
});

test('a label change adds the card and moves it using only the project token', async () => {
    const h = harness(({ body }) => {
        if (body.query.includes('addProjectV2ItemById')) return graphql({ addProjectV2ItemById: { item: { id: 'IT1' } } });
        if (body.query.startsWith('mutation')) return graphql({ updateProjectV2ItemFieldValue: {} });
        assert.deepEqual(body.variables, { issue: 'I1', field: BOARD.field });
        return graphql({ field: field(), issue: issueNode() });
    });
    const response = await handleWebhook(webhook('issues', { action: 'labeled', issue: { number: 5, node_id: 'I1' } }), env(), h.ctx, h.options);
    assert.equal((await response.json()).result.board, 'moved');
    assert.equal(h.waits.length, 1);
    assert.ok(h.calls.every((call) => call.token === `Bearer ${PROJECT_TOKEN}`));
    assert.ok(h.logs.every((log) => log.message.startsWith(log.event)));
    assert.match(h.logs.at(-1).message, /^task_finished sync_board .*moved/u);
    assert.deepEqual(h.writes().at(-1).vars, { project: BOARD.project, item: 'IT1', field: BOARD.field, option: BOARD.columns.pendingRelease });
});

test('a card already in place is left alone, and a missing column is reported', async () => {
    const elsewhere = card('pendingRelease');
    elsewhere.nodes[0].project.id = 'PVT_other';
    for (const [columns, projectItems, expected] of [[undefined, card('pendingRelease'), 'already_in_column'],
        [[BOARD.columns.todo], { nodes: [] }, 'board_option_missing'], [[BOARD.columns.todo], elsewhere, 'board_option_missing']]) {
        const h = harness(() => graphql({ field: field(columns), issue: issueNode({ projectItems }) }));
        const response = await handleWebhook(webhook('issues', { action: 'labeled', issue: { number: 5, node_id: 'I1' } }), env(), h.ctx, h.options);
        assert.equal((await response.json()).result.board, expected);
        assert.equal(h.writes().length, 0);
    }
});

const mergedIssue = (extra = {}) => graphql({ repository: { issueOrPullRequest: { __typename: 'Issue', id: 'I1', number: 5, state: 'OPEN',
    labels: labels('bug', 'LA_priority', 'inProgress'), timelineItems: { nodes: [] }, ...extra } } });
const mergedPr = { action: 'closed', pull_request: { number: 9, merged: true, base: { ref: 'master' }, body: '## 关联\n完成 #5。' } };

test('a merged pull request replaces the progress label and keeps the others', async () => {
    const h = harness((call) => (call.path === '/graphql' ? mergedIssue() : []));
    await handleWebhook(webhook('pull_request', mergedPr), env(), h.ctx, h.options);
    assert.deepEqual(h.writes().map(({ name, vars }) => [name, vars]), [['updateIssue',
        { id: 'I1', labels: ids('bug', 'LA_priority', 'fixed') }]]);
    assert.ok(h.calls.some((call) => call.path === '/app/installations/42/access_tokens'));
    const grant = h.calls.find((call) => call.path.endsWith('/access_tokens'));
    assert.deepEqual(grant.body, { repository_ids: [1089943605], permissions: { issues: 'write', pull_requests: 'read', contents: 'read' } });
});

test('a pull request that is only related changes nothing', async () => {
    const h = harness(() => { throw new Error('must not be called'); });
    await handleWebhook(webhook('pull_request', { ...mergedPr, pull_request: { ...mergedPr.pull_request, body: '## 关联\n关联 #5' } }), env(), h.ctx, h.options);
    assert.equal(h.calls.length, 0);
});

test('merged pull request skips closed issues, pull requests and unclassified issues', async () => {
    for (const [extra, expected] of [[{ state: 'CLOSED' }, 'issue_closed'], [{ __typename: 'PullRequest' }, 'not_an_issue'],
        [{ labels: labels('question') }, 'issue_type_unknown'], [{ labels: labels('bug', 'released') }, 'already_released'],
        [{ labels: labels('bug', 'fixed') }, 'already_labeled']]) {
        const h = harness((call) => (call.path === '/graphql' ? mergedIssue(extra) : []));
        const response = await handleWebhook(webhook('pull_request', mergedPr), env(), h.ctx, h.options);
        assert.equal((await response.json()).result.issues[5], expected);
        assert.equal(h.writes().length, 0);
    }
});

const SHA = { pr: 'a'.repeat(40), late: 'b'.repeat(40), commit: 'c'.repeat(40) };
const release = { draft: false, prerelease: false, tag_name: 'v1.15.0', html_url: 'https://github.com/r/v1.15.0' };
const releasedIssue = (extra = {}) => ({ id: 'I5', number: 5, state: 'OPEN', stateReason: null, labels: labels('bug', 'fixed'), comments: { nodes: [] }, closures: { nodes: [] },
    timelineItems: { pageInfo: { hasNextPage: false }, nodes: [{ isCrossRepository: false, source: { merged: true, baseRefName: 'master',
        body: '## 关联\n关联 #5', mergeCommit: { oid: SHA.pr } } }] }, ...extra });

const releases = ['v1.15.1', 'v1.15.0', 'v1.14.3'].map((tagName, index) => ({ tagName, url: `https://github.com/r/${tagName}`,
    isDraft: false, isPrerelease: false, publishedAt: `2026-11-${29 - index}T00:00:00Z` }));
const listOf = (nodes) => ({ issues: { pageInfo: { hasNextPage: false }, nodes } });

function releaseHarness(issues, inside = [SHA.pr], tagExists = true,
    { earlier = [], history = releases, commitPages = [], markedIssues = [], comparisons = {} } = {}) {
    return harness(({ path, body }) => {
        if (path !== '/graphql') return {};
        if (body.query.startsWith('mutation')) return graphql({ ok: true });
        if (body.query.includes('target{... on Commit{oid}')) {
            const tags = [...body.query.matchAll(/r(\d+):compare\(headRef:"refs\/tags\/([^"]+)"/gu)];
            const ancestry = Object.fromEntries(tags.map(([, index, tag]) => [`r${index}`, comparisons[tag] ?? {
                status: commitPages.length ? 'BEHIND' : 'IDENTICAL', behindBy: commitPages.length,
            }]));
            return graphql({ repository: { ref: tagExists ? { target: { target: { oid: SHA.commit } }, ...ancestry } : null } });
        }
        if (body.query.includes('nodes{messageBody}')) {
            const page = Number(body.variables.cursor ?? 0);
            return graphql({ repository: { ref: { compare: { status: 'AHEAD', commits: {
                nodes: (commitPages[page] ?? []).map((messageBody) => ({ messageBody })),
                pageInfo: { hasNextPage: page + 1 < commitPages.length, endCursor: String(page + 1) },
            } } } } });
        }
        if (body.query.includes(':issueOrPullRequest(number:')) {
            const matches = [...body.query.matchAll(/i(\d+):issueOrPullRequest\(number:/gu)];
            const errors = [];
            const repository = Object.fromEntries(matches.map(([, number]) => {
                const issue = markedIssues.find((entry) => entry.number === Number(number));
                if (!issue) errors.push({ type: 'NOT_FOUND', path: ['repository', `i${number}`] });
                return [`i${number}`, issue ? { __typename: 'Issue', ...issue } : null];
            }));
            return { data: { repository }, errors };
        }
        if (!body.query.includes('compare(')) {
            const started = issues.filter((issue) => issue.labels.nodes.some((label) => label.id === LABEL.released) && issue.state === 'OPEN');
            const others = issues.filter((issue) => !started.includes(issue));
            // 同一 issue 可能同时出现在两个标签下，只处理一次。
            return graphql({ labels: [listOf(others), listOf(others)], started: listOf(started), repository: { releases: { nodes: history } } });
        }
        const shas = [...body.query.matchAll(/c(\d+):compare\(headRef:"([0-9a-f]{40})"/gu)];
        const set = body.variables.tag === 'refs/tags/v1.15.0' ? inside : earlier;
        return graphql({ repository: { ref: tagExists ? Object.fromEntries(shas.map(([, index, sha]) =>
            [`c${index}`, { status: set.includes(sha) ? 'BEHIND' : 'DIVERGED' }])) : null } });
    });
}
const runRelease = async (h, extra = {}, vars = {}) => (await handleWebhook(webhook('release',
    { action: 'released', release: { ...release, ...extra } }), env(vars), h.ctx, h.options)).json();

test('a released issue is labeled, then commented, then closed', async () => {
    const h = releaseHarness([releasedIssue()]);
    assert.deepEqual((await runRelease(h)).result, { tag: 'v1.15.0', issues: { 5: 'released' } });
    assert.deepEqual(h.writes().map(({ name }) => name), ['updateIssue', 'addComment', 'closeIssue']);
    assert.deepEqual(h.writes()[0].vars, { id: 'I5', labels: ids('bug', 'released') });
    assert.deepEqual(h.writes()[1].vars, {
        id: 'I5', body: `${releaseComment({ tag: release.tag_name, url: release.html_url })}\n\n${ATTRIBUTION}`,
    });
    assert.deepEqual(h.writes()[2].vars, { id: 'I5' });
});

test('release closeout refuses missing, partial and unrelated evidence', async () => {
    const event = (body, oid, extra = {}) => ({ isCrossRepository: false, source: { merged: true, baseRefName: 'master', body, mergeCommit: { oid }, ...extra } });
    const timeline = (...nodes) => ({ timelineItems: { pageInfo: { hasNextPage: false }, nodes } });
    for (const [extra, expected] of [
        [timeline(), 'no_release_evidence'],
        [timeline(event('## 关联\n关联 #5', SHA.pr), event('## 关联\n完成 #5', SHA.late)), 'linked_pr_not_in_release'],
        [timeline(event('提到 #5', SHA.pr)), 'no_release_evidence'],
        [timeline({ ...event('## 关联\n关联 #5', SHA.pr), isCrossRepository: true }), 'no_release_evidence'],
        [timeline(event('## 关联\n关联 #5', SHA.pr, { merged: false })), 'no_release_evidence'],
        [timeline({ isCrossRepository: false, commit: { oid: SHA.commit } }), 'commit_not_in_release'],
        [{ timelineItems: { pageInfo: { hasNextPage: true }, nodes: [] } }, 'evidence_incomplete'],
        [{ labels: labels('bug', 'released'), closures: { nodes: [{}] } }, 'reopened_after_release'],
    ]) {
        const h = releaseHarness([releasedIssue(extra)]);
        assert.equal((await runRelease(h)).result.issues[5], expected);
        assert.equal(h.writes().length, 0);
    }
});

test('the hotfix tag closes its marked issues while leaving the divergent master PR pending', async () => {
    const onMaster = (number) => ({ pageInfo: { hasNextPage: false }, nodes: [{
        isCrossRepository: false, source: { merged: true, baseRefName: 'master',
            body: `## 关联\n完成 #${number}`, mergeCommit: { oid: SHA.late } },
    }] });
    const master = releasedIssue({ id: 'I667', number: 667, timelineItems: onMaster(667) });
    const hotfix = releasedIssue({ id: 'I668', number: 668, labels: labels('bug'), timelineItems: onMaster(668) });
    const credited = releasedIssue({ id: 'I669', number: 669, labels: labels('enhancement', 'high') });
    const independent = { ...releases[2], tagName: 'v1.14.9', publishedAt: '2026-11-27T12:00:00Z' };
    const h = releaseHarness([master], [], true, {
        history: [...releases, independent],
        comparisons: { 'v1.14.9': { status: 'DIVERGED', behindBy: 1 } },
        commitPages: [['- 感谢 @alice #667 反馈的 Bug\n- 完成 #668'], ['- 感谢(完成) @bob #669 反馈的需求\n- 完成 #670']],
        markedIssues: [hotfix, credited],
    });
    assert.deepEqual((await runRelease(h)).result.issues,
        { 667: 'linked_pr_not_in_release', 668: 'released', 669: 'released', 670: 'not_an_issue' });
    const comparisons = h.calls.filter(({ body }) => body?.query?.includes('nodes{messageBody}'));
    assert.deepEqual(comparisons.map(({ body }) => body.variables), [null, '1'].map((cursor) => ({
        repository: 'R_kgDOQPc4NQ', base: 'refs/tags/v1.14.3', head: SHA.commit, cursor,
    })));
    assert.deepEqual(h.writes().filter(({ name }) => name === 'closeIssue').map(({ vars }) => vars.id), ['I668', 'I669']);
    assert.deepEqual(h.writes().filter(({ name }) => name === 'updateIssue').map(({ vars }) => vars.labels),
        [ids('bug', 'released'), ids('enhancement', 'high', 'released')]);
});

test('hotfix replay respects reopened and dismissed issues and an incomplete completion scan', async () => {
    const reopened = releasedIssue({ number: 668, labels: labels('bug', 'triage'), closures: { nodes: [{ createdAt: '2026-11-28T02:00:00Z' }] } });
    const dismissed = releasedIssue({ number: 669, labels: labels('bug', 'wontfix') });
    const h = releaseHarness([], [], true, { commitPages: [['- 完成 #668\n- 完成 #669']], markedIssues: [reopened, dismissed] });
    assert.deepEqual((await runRelease(h)).result.issues, { 668: 'reopened_after_release', 669: 'issue_dismissed' });
    assert.equal(h.writes().length, 0);
    const large = releaseHarness([], [], true, { commitPages: [Array.from({ length: 51 }, (_, index) => `- 完成 #${index + 667}`)] });
    assert.deepEqual((await runRelease(large)).result.issues, {});
    assert.equal(large.writes().length, 0);
    assert.ok(large.logs.some(({ event, tag }) => event === 'release_completion_marks_truncated' && tag === 'v1.15.0'));
});

test('interrupted release closeout resumes without repeating the comment', async () => {
    const first = releaseHarness([releasedIssue()]);
    await runRelease(first);
    const { body } = first.writes()[1].vars;
    for (const existing of [body, releaseComment({ tag: release.tag_name, url: release.html_url })]) {
        const h = releaseHarness([releasedIssue({
            labels: labels('bug', 'released'), comments: { nodes: [{ viewerDidAuthor: true, body: existing }] },
        })]);
        await runRelease(h);
        assert.deepEqual(h.writes().map(({ name }) => name), ['closeIssue']);
    }
});

const closedFixed = (extra = {}) => releasedIssue({ state: 'CLOSED', stateReason: 'COMPLETED', closures: { nodes: [{}] }, ...extra });

test('an issue closed as completed before release is commented and relabeled without being closed again', async () => {
    const h = releaseHarness([closedFixed()]);
    assert.deepEqual((await runRelease(h)).result.issues, { 5: 'released' });
    assert.deepEqual(h.writes().map(({ name }) => name), ['addComment', 'updateIssue']);
});

test('closed issues are handled only in the first release that contains them', async () => {
    for (const [issue, options, expected] of [
        [closedFixed(), { earlier: [SHA.pr] }, 'released_in_earlier_version'],
        [closedFixed(), { history: releases.slice(0, 2) }, 'previous_release_unknown'],
        [closedFixed({ stateReason: 'NOT_PLANNED' }), {}, undefined],
        [closedFixed({ stateReason: 'DUPLICATE' }), {}, undefined],
        [closedFixed({ labels: labels('bug', 'released') }), {}, undefined],
    ]) {
        const h = releaseHarness([issue], [SHA.pr], true, options);
        assert.equal((await runRelease(h)).result.issues[5], expected);
        assert.equal(h.writes().length, 0);
    }
});

test('reopening a released issue returns it to triage', async () => {
    for (const [keys, expected] of [[['bug', 'released', 'high'], ['bug', 'high', 'triage']], [['bug', 'planned'], null]]) {
        const h = harness(({ body }) => {
            if (body.query.startsWith('mutation')) return graphql({ ok: true });
            return graphql({ field: field(), issue: issueNode({ labels: labels(...keys), projectItems: card('todo') }) });
        });
        await handleWebhook(webhook('issues', { action: 'reopened', issue: { number: 5, node_id: 'I1' } }), env(), h.ctx, h.options);
        assert.deepEqual(h.writes().map(({ name, vars }) => [name, vars.labels]), expected ? [['updateIssue', ids(...expected)]] : []);
    }
});

test('prereleases and missing tags close nothing', async () => {
    const pre = releaseHarness([releasedIssue()]);
    assert.equal((await runRelease(pre, { prerelease: true })).result.skipped, 'not_a_stable_release');
    assert.equal(pre.calls.length, 0);
    const missing = releaseHarness([releasedIssue()], [SHA.pr], false);
    assert.equal((await runRelease(missing)).result.skipped, 'release_tag_missing');
    assert.equal(missing.writes().length, 0);
});

test('request budget defers whole issues instead of leaving them half done', async () => {
    const many = Array.from({ length: 30 }, (_, index) => releasedIssue({ id: `I${100 + index}`, number: 100 + index,
        timelineItems: { pageInfo: { hasNextPage: false }, nodes: [{ isCrossRepository: false, commit: { oid: SHA.pr } }] } }));
    const h = releaseHarness(many);
    const { result } = await runRelease(h);
    const done = Object.values(result.issues).filter((value) => value === 'released').length;
    assert.equal(h.writes().length, done * 3);
    assert.ok(h.calls.length <= 45);
    assert.equal(Object.values(result.issues).filter((value) => value === 'deferred_request_budget').length, 30 - done);
});

test('dry run reads but never writes', async () => {
    for (const vars of [{ DRY_RUN: 'true' }, { DRY_RUN: undefined }, { DRY_RUN: 'False' }]) {
        const h = releaseHarness([releasedIssue()]);
        const outcome = await runRelease(h, {}, vars);
        assert.equal(outcome.dryRun, true);
        assert.equal(h.writes().length, 0);
        assert.deepEqual(h.logs.filter((log) => log.event === 'dry_run_write').map((log) => log.action), ['set_labels', 'comment', 'close']);
    }
});

const reply = (extra = {}) => ({ action: 'created', issue: { number: 5, node_id: 'I1', state: 'open', user: { id: 1 } },
    comment: { user: { id: 1, type: 'User' }, author_association: 'NONE' }, ...extra });
const replyHarness = (...keys) => harness(({ body }) => (body.query.startsWith('mutation') ? graphql({ ok: true })
    : graphql({ issue: { id: 'I1', number: 5, labels: labels(...keys) } })));

test('reporter reply clears waiting and falls back to triage only when no status remains', async () => {
    for (const [before, after] of [[['bug', 'waiting'], ['bug', 'triage']], [['bug', 'planned', 'waiting'], ['bug', 'planned']]]) {
        const h = replyHarness(...before);
        await handleWebhook(webhook('issue_comment', reply()), env(), h.ctx, h.options);
        assert.deepEqual(h.writes().map(({ vars }) => vars.labels), [ids(...after)]);
    }
});

test('other comments leave the waiting label alone', async () => {
    for (const extra of [{ comment: { user: { id: 2, type: 'User' } } }, { comment: { user: { id: 1, type: 'Bot' } } },
        { comment: { user: { id: 1, type: 'User' }, author_association: 'OWNER' } },
        { issue: { number: 5, state: 'open', user: { id: 1 }, pull_request: {} } }, { issue: { number: 5, state: 'closed', user: { id: 1 } } }]) {
        const h = replyHarness('waiting');
        await handleWebhook(webhook('issue_comment', reply(extra)), env(), h.ctx, h.options);
        assert.equal(h.writes().length, 0);
    }
});

const HOUR = 3_600_000;
const at = (hour) => Date.UTC(2026, 11, 1, hour, 17);
const ago = (days) => new Date(Date.now() - days * 24 * HOUR).toISOString();
const asked = { createdAt: ago(21), authorAssociation: 'OWNER', author: { id: 'U7' } };
const waiting = (extra = {}) => ({ id: 'I5', number: 5, authorAssociation: 'NONE', author: { login: 'renamed', id: 'U1' },
    labels: labels('bug', 'waiting'), comments: { nodes: [asked] },
    timelineItems: { nodes: [{ createdAt: ago(20), label: { id: LABEL.waiting } }] }, ...extra });

test('waiting issues get one reminder per waiting period', async () => {
    for (const [extra, expected, writes] of [
        [{}, 'reminded', 1],
        [{ comments: { nodes: [{ createdAt: ago(3), viewerDidAuthor: true, author: {} }] } }, 'already_reminded', 0],
        [{ comments: { nodes: [asked, { createdAt: ago(30), viewerDidAuthor: true, author: {} }] } }, 'reminded', 1],
        [{ comments: { nodes: [] } }, 'no_maintainer_question', 0],
        [{ comments: { nodes: [{ createdAt: ago(19), authorAssociation: 'NONE', author: { id: 'U9' } }] } }, 'no_maintainer_question', 0],
        [{ comments: { nodes: [{ createdAt: ago(2), author: { id: 'U1' } }] } }, 'waiting_cleared', 1],
        [{ timelineItems: { nodes: [{ createdAt: ago(13), label: { id: LABEL.waiting } }] } }, 'not_due', 0],
        [{ timelineItems: { nodes: [] } }, 'waiting_since_unknown', 0],
        [{ authorAssociation: 'OWNER' }, 'maintainer_issue', 0],
        [{ author: null }, 'reporter_unavailable', 0],
    ]) {
        const h = harness(({ body }) => (body.query.startsWith('mutation') ? graphql({ ok: true })
            : graphql({ label: { issues: { pageInfo: { hasNextPage: false }, nodes: [waiting(extra)] } } })));
        const outcome = await handleScheduled({ scheduledTime: at(2) }, env(), h.options);
        assert.equal(outcome.result.issues[5], expected);
        assert.equal(h.writes().length, writes);
        if (expected === 'reminded') {
            assert.deepEqual(h.writes()[0].vars, { id: 'I5', body: `${reminderComment('renamed')}\n\n${ATTRIBUTION}` });
        }
    }
});

test('reconciling merged pull requests respects later manual status changes', async () => {
    const mergedAt = ago(1);
    for (const [event, writes] of [[{ createdAt: ago(0.5), label: { id: LABEL.inProgress } }, 0],
        [{ createdAt: ago(2), label: { id: LABEL.inProgress } }, 1], [{ createdAt: ago(0.5), label: { id: 'LA_ui' } }, 1]]) {
        const h = harness(({ path, body }) => {
            if (path !== '/graphql') return [];
            if (body.query.includes('pullRequests(')) return graphql({ repository: { pullRequests: { nodes: [
                { number: 9, body: '## 关联\n完成 #5', mergedAt }, { number: 8, body: '## 关联\n完成 #6', mergedAt: ago(9) }] } } });
            return mergedIssue({ timelineItems: { nodes: [event] } });
        });
        const outcome = await handleScheduled({ scheduledTime: at(0) }, env(), h.options);
        assert.deepEqual(outcome.result.results.map((entry) => entry.pullRequest), [9]);
        assert.equal(h.writes().length, writes);
    }
});

test('board reconciliation moves stale cards without importing old closed issues', async () => {
    const h = harness(({ body }) => (body.query.startsWith('mutation') ? graphql({ updateProjectV2ItemFieldValue: {} })
        : graphql({ field: field(), repository: {
            open: { pageInfo: { hasNextPage: false }, nodes: [issueNode({ projectItems: card('todo') })] },
            closed: { nodes: [issueNode({ number: 6, state: 'CLOSED', labels: labels('released') }),
                issueNode({ number: 7, state: 'CLOSED', labels: labels('released'), projectItems: card('pendingRelease') })] } } })));
    const outcome = await handleScheduled({ scheduledTime: at(3) }, env(), h.options);
    assert.deepEqual(outcome.result, { moved: 2 });
});

test('an issue closed before release moves to Won\'t Do, and is not added when it has no card', async () => {
    for (const [projectItems, expected, writes] of [[card('inProgress'), 'moved', 1], [card('wontDo'), 'already_in_column', 0],
        [{ nodes: [] }, 'not_on_board', 0]]) {
        const h = harness(({ body }) => (body.query.startsWith('mutation') ? graphql({ ok: true })
            : graphql({ field: field(), issue: issueNode({ state: 'CLOSED', labels: labels('bug', 'inProgress'), projectItems }) })));
        const response = await handleWebhook(webhook('issues', { action: 'closed', issue: { number: 5, node_id: 'I1' } }), env(), h.ctx, h.options);
        assert.equal((await response.json()).result.board, expected);
        assert.deepEqual(h.writes().map(({ vars }) => vars.option), Array(writes).fill(BOARD.columns.wontDo));
    }
});

test('reopening a closed issue moves the card back to the column of its label', async () => {
    const h = harness(({ body }) => (body.query.startsWith('mutation') ? graphql({ ok: true })
        : graphql({ field: field(), issue: issueNode({ labels: labels('planned'), projectItems: card('wontDo') }) })));
    await handleWebhook(webhook('issues', { action: 'reopened', issue: { number: 5, node_id: 'I1' } }), env(), h.ctx, h.options);
    assert.equal(h.writes()[0].vars.option, BOARD.columns.todo);
});

test('an App that is not installed on the owner account fails without writing', async () => {
    const h = harness(() => mergedIssue());
    const response = await handleWebhook(webhook('pull_request', mergedPr), env({ OWNER_ID: '7' }), h.ctx, h.options);
    assert.equal((await response.json()).code, 'app_not_installed');
    assert.equal(h.writes().length, 0);
});

const repoLabels = [['bug', 'bug'], ['documentation', 'documentation'], ['high', 'priority: high'], ['low', 'priority: low'], ['confirmed', 'status: confirmed'],
    ['planned', 'status: planned'], ['triage', 'status: needs triage'], ['released', 'status: released'], ['wontfix', 'wontfix'], ['duplicate', 'duplicate']]
    .map(([key, name]) => ({ id: LABEL[key], name, description: `about ${name}` }));
const offered = repoLabels.filter(({ name }) => !['status: released', 'wontfix', 'duplicate'].includes(name));
const AI_KEY = 'ai-key-value';

function triageHarness(answer, { before = [], after = before, extra = {} } = {}) {
    const asked = [];
    let reads = 0;
    const h = harness(({ body }) => {
        if (body.query.startsWith('mutation')) return graphql({ ok: true });
        reads += 1;
        return graphql({ issue: { id: 'I1', number: 5, state: 'OPEN', title: 'Title', body: 'Text<!-- template hint -->', author: { __typename: 'User' },
            labels: labels(...(reads === 1 ? before : after)), repository: { labels: { pageInfo: { hasNextPage: false }, nodes: repoLabels } }, ...extra } });
    });
    const github = h.options.fetch;
    h.options.fetch = async (url, init) => {
        if (!url.startsWith('https://api.deepseek.com/')) return github(url, init);
        if (!['follow', 'manual'].includes(init.redirect)) throw new TypeError('Invalid redirect value');
        asked.push({ url, init, body: JSON.parse(init.body) });
        return answer(asked.at(-1));
    };
    return Object.assign(h, { asked });
}
const says = (...names) => () => Response.json({ choices: [{ message: { content: JSON.stringify({ labels: names.map((name) =>
    offered.findIndex((label) => label.name === name) + 1) }) } }] });
const opened = async (h, vars = {}) => {
    const response = await handleWebhook(webhook('issues', { action: 'opened', issue: { number: 5, node_id: 'I1' } }), env({ DEEPSEEK_API_KEY: AI_KEY, ...vars }), h.ctx, h.options);
    assert.equal(response.status, 202);
    await Promise.all(h.waits);
    return h.logs.findLast((log) => log.event === 'task_finished' || log.event === 'task_failed');
};

test('a new issue is labeled by AI from the allowed labels', async () => {
    const h = triageHarness(says('bug', 'priority: high', 'status: confirmed'));
    assert.deepEqual((await opened(h)).result.labels, ['bug', 'priority: high', 'status: confirmed']);
    assert.deepEqual(h.writes().map(({ name, vars }) => [name, vars]), [['addLabelsToLabelable', { id: 'I1', labels: ids('bug', 'high', 'confirmed') }]]);
    const { body, init } = h.asked[0];
    assert.equal(init.headers.authorization, `Bearer ${AI_KEY}`);
    assert.deepEqual([body.model, body.response_format, body.thinking], ['deepseek-flash', { type: 'json_object' }, { type: 'disabled' }]);
    const input = JSON.parse(body.messages[1].content);
    assert.deepEqual(input.labels.map(({ name }) => name), offered.map(({ name }) => name));
    assert.deepEqual(input.issue, { title: 'Title', body: 'Text' });
});

test('AI failures and empty answers fall back to triage without leaking the key', async () => {
    for (const [answer, reason, vars] of [
        [() => new Response('', { status: 402 }), 'ai_rejected'], [() => { throw new TypeError('socket'); }, 'ai_unreachable'],
        [() => { throw new DOMException('slow', 'TimeoutError'); }, 'ai_timeout'], [() => new Response('not json'), 'ai_invalid_response'],
        [() => Response.json({ choices: [{ message: { content: '{"labels":"bug"}' } }] }), 'ai_invalid_response'],
        [() => new Response('x'.repeat(300 * 1024)), 'ai_response_too_large'], [says(), 'ai_no_label'],
        [() => Response.json({ choices: [{ message: { content: '{"labels":[0,99,-1,"1",1.5]}' } }] }), 'ai_no_label'],
        [says('bug'), 'ai_not_configured', { DEEPSEEK_API_KEY: '' }],
    ]) {
        const h = triageHarness(answer);
        const log = await opened(h, vars);
        assert.deepEqual([log.result.result, log.result.reason], ['needs_triage', reason]);
        assert.deepEqual(h.writes().map(({ vars: sent }) => sent.labels), [ids('triage')]);
        assert.ok(!JSON.stringify(h.logs).includes(AI_KEY));
    }
});

test('AI never touches issues people or bots already handle', async () => {
    for (const [options, expected, calls] of [
        [{ before: ['bug'] }, 'already_classified', 0], [{ extra: { state: 'CLOSED' } }, 'issue_closed', 0],
        [{ extra: { author: { __typename: 'Bot' } } }, 'bot_issue', 0], [{ after: ['documentation'] }, 'handled_meanwhile', 1],
    ]) {
        const h = triageHarness(says('bug'), options);
        assert.equal((await opened(h)).result.result, expected);
        assert.equal(h.asked.length, calls);
        assert.equal(h.writes().length, 0);
    }
    const partial = triageHarness(says('bug', 'priority: high', 'status: confirmed'), { before: [], after: ['low', 'planned'] });
    await opened(partial);
    assert.deepEqual(partial.writes()[0].vars.labels, ids('bug'));
});

test('dry run asks the model but adds nothing', async () => {
    const h = triageHarness(says('bug'));
    await opened(h, { DRY_RUN: 'true' });
    assert.equal(h.asked.length, 1);
    assert.equal(h.writes().length, 0);
    assert.ok(h.logs.some((log) => log.event === 'dry_run_write' && log.action === 'add_labels'));
});

test('missed issues without any label are triaged by the daily run', async () => {
    const node = (number, days, ...keys) => ({ id: 'I1', number, createdAt: ago(days), labels: labels(...keys) });
    const h = triageHarness(says('bug'));
    const inner = h.options.fetch;
    h.options.fetch = async (url, init) => (init.body?.includes('createdAt labels(first:1)')
        ? Response.json(graphql({ repository: { issues: { nodes: [node(5, 1), node(6, 1, 'bug'), node(7, 9)] } } })) : inner(url, init));
    const outcome = await handleScheduled({ scheduledTime: at(4) }, env({ DEEPSEEK_API_KEY: AI_KEY }), h.options);
    assert.deepEqual(outcome.result.results.map(({ result }) => result), ['labeled']);
});

test('GitHub failures become stable codes and never leak secrets', async () => {
    const cases = [[() => new Response('', { status: 401 }), 'github_unauthorized'],
        [() => new Response('', { status: 403, headers: { 'x-ratelimit-remaining': '0' } }), 'github_rate_limited'],
        [() => new Response('', { status: 403 }), 'github_forbidden'], [() => new Response('', { status: 302, headers: { location: 'https://evil.example/' } }), 'github_rejected'], [() => new Response('', { status: 502 }), 'github_unavailable'],
        [() => ({ errors: [{ type: 'FORBIDDEN', message: 'secret detail' }], data: { repository: null } }), 'github_graphql_error'],
        [() => new Response('<html>'), 'github_invalid_response'], [() => { throw new TypeError('socket'); }, 'github_unreachable']];
    for (const [answer, code] of cases) {
        const h = harness(answer);
        const response = await handleWebhook(webhook('issues', { action: 'labeled', issue: { number: 5, node_id: 'I1' } }), env(), h.ctx, h.options);
        assert.equal(response.status, 500);
        assert.equal((await response.json()).code, code);
        const text = JSON.stringify(h.logs);
        for (const secret of [SECRET, PROJECT_TOKEN, 'installation-token', 'secret detail', 'PRIVATE KEY']) assert.ok(!text.includes(secret));
        assert.equal(h.logs.at(-1).event, 'task_failed');
        assert.equal(h.logs.at(-1).delivery, '11111111-2222-3333-4444-555555555555');
    }
});

test('incomplete configuration fails closed', async () => {
    for (const name of ['GITHUB_APP_PRIVATE_KEY', 'GITHUB_WEBHOOK_SECRET', 'PROJECT_TOKEN', 'GITHUB_APP_CLIENT_ID']) {
        assert.throws(() => readConfig(env({ [name]: '' })), new RegExp(name, 'u'));
    }
    assert.throws(() => readConfig(env({ REPO_ID: 'abc' })), /REPO_ID/u);
    const h = harness(() => ({}));
    const response = await handleWebhook(webhook('issues', { action: 'labeled' }), env({ PROJECT_TOKEN: '' }), h.ctx, h.options);
    assert.equal(response.status, 500);
    assert.equal(h.calls.length, 0);
});
