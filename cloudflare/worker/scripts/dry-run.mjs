// 用真实仓库数据只读演练全部任务。需要已登录的 gh；不会发送任何写请求。
import { execFileSync } from 'node:child_process';
import { Github } from '../src/github.js';
import { logger } from '../src/index.js';
import { BOARD, LABEL, isSuggestible, issueLinks, releaseVerdict } from '../src/rules.js';
import { reconcileUnlabeled } from '../src/triage.js';
import {
    EVIDENCE_FIELDS, closeReleasedIssues, containedCommits, evidenceOf, reconcileBoard, reconcileLatestRelease, reconcileMergedPullRequests, remindWaitingIssues,
} from '../src/tasks.js';

const token = execFileSync('gh', ['auth', 'token'], { encoding: 'utf8' }).trim();
const config = {
    ownerId: 83223374, repositoryId: 1089943605, repositoryNodeId: 'R_kgDOQPc4NQ', defaultBranch: 'master',
    waitingReminderDays: 14, readToken: token, projectToken: token, dryRun: true,
};

async function readOnlyFetch(url, init) {
    const query = init.body ? JSON.parse(init.body).query : undefined;
    if (!(init.method === 'GET' || (url.endsWith('/graphql') && query.trimStart().startsWith('query')))) {
        throw new Error(`write blocked: ${init.method} ${url}`);
    }
    for (let attempt = 1; ; attempt += 1) {
        try {
            const response = await fetch(url, { ...init, signal: AbortSignal.timeout(40_000) });
            return new Response(await response.arrayBuffer(), { status: response.status, headers: response.headers });
        } catch (error) {
            if (attempt === 8) throw error;
        }
    }
}

const log = logger({});
const context = () => ({ config, log, fetch: readOnlyFetch, github: new Github({ config, log, fetch: readOnlyFetch }) });
async function show(title, run) {
    console.log(`\n== ${title}`);
    try {
        console.log(JSON.stringify(await run(), null, 1));
    } catch (error) {
        console.log(`failed: ${error.message}`);
    }
}

await show('board', () => reconcileBoard(context()));
await show('merged pull requests (last 3 days)', () => reconcileMergedPullRequests(context()));
await show('latest release', () => reconcileLatestRelease(context()));
await show('waiting reminders', () => remindWaitingIssues(context()));

await show('unlabeled issues', () => reconcileUnlabeled(context()));
await show('labels AI may use', async () => {
    const { repository } = await context().github.repoQuery('query($id:ID!){repository:node(id:$id){... on Repository{labels(first:100){nodes{id name}}}}}',
        { id: config.repositoryNodeId });
    const names = (allowed) => repository.labels.nodes.filter((label) => isSuggestible(label.id) === allowed).map((label) => label.name).join(', ');
    return { allowed: names(true), withheld: names(false) };
});
await show('closeout query on v1.15.0', () => closeReleasedIssues(context(),
    { tag: 'v1.15.0', url: 'https://github.com/Sywyar/PixivDownloader/releases/tag/v1.15.0', draft: false, prerelease: false }));

await show('identifiers', async () => {
    const expected = { labels: Object.values(LABEL), options: Object.values(BOARD.columns) };
    const data = await context().github.projectQuery(
        `query($labels:[ID!]!,$field:ID!,$repository:ID!){labels:nodes(ids:$labels){... on Label{id name repository{id}}}
          field:node(id:$field){... on ProjectV2SingleSelectField{options{id name} project{id}}} repository:node(id:$repository){... on Repository{databaseId}}}`,
        { labels: expected.labels, field: BOARD.field, repository: config.repositoryNodeId });
    return {
        labels: Object.fromEntries(Object.keys(LABEL).map((key, index) => [key, data.labels[index]?.name])),
        columns: Object.fromEntries(Object.entries(BOARD.columns).map(([key, id]) => [key, data.field.options.find((option) => option.id === id)?.name])),
        sameRepository: data.labels.every((label) => label?.repository.id === config.repositoryNodeId) && data.repository.databaseId === config.repositoryId,
        sameProject: data.field.project.id === BOARD.project,
    };
});

await show('history: pull request bodies', async () => {
    const { repository } = await context().github.repoQuery(
        `query($repository:ID!){repository:node(id:$repository){... on Repository{pullRequests(states:MERGED,baseRefName:"master",first:100,
          orderBy:{field:CREATED_AT,direction:DESC}){nodes{number body}}}}}`, { repository: config.repositoryNodeId });
    return Object.fromEntries(repository.pullRequests.nodes.map((pr) => [`#${pr.number}`, issueLinks(pr.body)]).filter(([, found]) => found.linked.length));
});

await show('history: released issues against v1.15.0 and v1.14.3', async () => {
    const ctx = context();
    const { label } = await ctx.github.repoQuery(
        `query($label:ID!){label:node(id:$label){... on Label{issues(states:CLOSED,first:30,orderBy:{field:CREATED_AT,direction:DESC}){
          nodes{number closedAt ${EVIDENCE_FIELDS}}}}}}`, { label: LABEL.released });
    const issues = label.issues.nodes.map((issue) => ({ ...issue, evidence: evidenceOf(issue, config.defaultBranch) }));
    const shas = issues.flatMap(({ evidence }) => [...evidence.commits, ...evidence.pullRequests]);
    const tags = {};
    for (const tag of ['v1.15.0', 'v1.14.3']) tags[tag] = await containedCommits(ctx, tag, shas);
    return issues.map(({ number, closedAt, evidence }) => `#${number} closed ${closedAt.slice(0, 10)} PRs=${evidence.pullRequests.length} commits=${evidence.commits.length} `
        + Object.entries(tags).map(([tag, contained]) => `${tag}:${contained ? releaseVerdict(evidence, contained) : 'tag missing'}`).join(' '));
});
