import { verifySignature } from './crypto.js';
import { Github, readLimited } from './github.js';
import {
    closeReleasedIssues, completeMergedPullRequest, handleReopened, handleReporterReply, reconcileBoard, reconcileLatestRelease,
    reconcileMergedPullRequests, remindWaitingIssues, syncBoardIssue,
} from './tasks.js';
import { reconcileUnlabeled, triageIssue } from './triage.js';

// 与 GitHub 的 Webhook 正文上限一致。
const MAX_WEBHOOK_BYTES = 25 * 1024 * 1024;

const BOARD_ACTIONS = new Set(['labeled', 'unlabeled', 'closed']);

// 每次定时触发只跑一个任务，各自使用独立的子请求额度。
const SCHEDULED = [
    ['reconcile_merged_prs', reconcileMergedPullRequests],
    ['reconcile_release', reconcileLatestRelease],
    ['remind_waiting', remindWaitingIssues],
    ['reconcile_board', reconcileBoard],
    ['reconcile_unlabeled', reconcileUnlabeled],
];

function integer(value, name) {
    if (!/^[1-9]\d*$/u.test(String(value ?? ''))) throw new Error(`${name} must be a positive integer`);
    return Number(value);
}

export function readConfig(env) {
    for (const name of ['REPO_NODE_ID', 'DEFAULT_BRANCH', 'GITHUB_APP_CLIENT_ID',
        'GITHUB_APP_PRIVATE_KEY', 'GITHUB_WEBHOOK_SECRET', 'PROJECT_TOKEN']) {
        if (!env[name]) throw new Error(`${name} is not configured`);
    }
    return {
        ownerId: integer(env.OWNER_ID, 'OWNER_ID'),
        repositoryId: integer(env.REPO_ID, 'REPO_ID'),
        repositoryNodeId: env.REPO_NODE_ID,
        defaultBranch: env.DEFAULT_BRANCH,
        waitingReminderDays: integer(env.WAITING_REMINDER_DAYS, 'WAITING_REMINDER_DAYS'),
        appClientId: env.GITHUB_APP_CLIENT_ID,
        appPrivateKey: env.GITHUB_APP_PRIVATE_KEY,
        webhookSecret: env.GITHUB_WEBHOOK_SECRET,
        projectToken: env.PROJECT_TOKEN,
        aiUrl: env.AI_URL || 'https://api.deepseek.com/chat/completions',
        aiModel: env.AI_MODEL || 'deepseek-flash',
        aiKey: env.DEEPSEEK_API_KEY || '',
        // 只有明确写成 "false" 才会真正写入。
        dryRun: env.DRY_RUN !== 'false',
    };
}

export function logger(base, sink = console) {
    return (level, event, fields = {}) => {
        // 日志页按 message 显示一行摘要，其余字段展开后可见。
        const { task, action, issue, code, result } = fields;
        const message = [event, task, action, issue && `#${issue}`, code, result && JSON.stringify(result).slice(0, 300)].filter(Boolean).join(' ');
        sink[level](JSON.stringify({ message, event, ...base, ...fields }));
    };
}

/** 把事件映射到任务；第三项为 true 表示先应答再处理。不处理的事件返回 null。 */
export function route(event, payload, config) {
    const action = payload.action;
    if (event === 'issues' && action === 'opened') {
        return ['ai_triage', (context) => triageIssue(context, payload.issue.node_id), true];
    }
    if (event === 'issues' && action === 'reopened') {
        return ['reopened', (context) => handleReopened(context, payload.issue.node_id)];
    }
    if (event === 'issues' && BOARD_ACTIONS.has(action)) {
        return ['sync_board', (context) => syncBoardIssue(context, payload.issue.node_id)];
    }
    if (event === 'issue_comment' && action === 'created') {
        return ['reporter_reply', (context) => handleReporterReply(context, payload)];
    }
    if (event === 'pull_request' && action === 'closed' && payload.pull_request.merged === true
        && payload.pull_request.base.ref === config.defaultBranch) {
        return ['merged_pull_request', (context) => completeMergedPullRequest(context, payload.pull_request)];
    }
    if (event === 'release' && action === 'released') {
        const { tag_name: tag, html_url: url, draft, prerelease, published_at: publishedAt } = payload.release;
        return ['release_closeout', (context) => closeReleasedIssues(context, { tag, url, draft, prerelease, publishedAt })];
    }
    return null;
}

async function runTask(name, task, config, log, options = {}) {
    const github = new Github({ config, log, ...options });
    const started = Date.now();
    log('info', 'task_started', { task: name, dryRun: config.dryRun });
    try {
        const result = await task({ github, config, log, fetch: options.fetch ?? ((...args) => globalThis.fetch(...args)) });
        log('info', 'task_finished', { task: name, dryRun: config.dryRun, result, writes: github.writes,
            requests: github.requests, durationMs: Date.now() - started });
        return { ok: true, task: name, dryRun: config.dryRun, result };
    } catch (error) {
        // 异常文本只含固定错误码、方法与 API 路径，不含令牌或正文。
        const code = error.code || 'internal_error';
        log('error', 'task_failed', { task: name, code, detail: error.code ? error.message : error.name,
            writes: github.writes, requests: github.requests, durationMs: Date.now() - started });
        return { ok: false, task: name, code };
    }
}

const reply = (status, body) => Response.json(body, { status });

export async function handleWebhook(request, env, ctx, options = {}) {
    const header = request.headers.get('x-github-delivery') || '';
    const delivery = /^[0-9a-f-]{1,64}$/iu.test(header) ? header : 'unknown';
    const event = request.headers.get('x-github-event') || '';
    const log = logger({ delivery, githubEvent: /^[a-z_]{1,40}$/u.test(event) ? event : 'unknown' }, options.sink);
    let config;
    try {
        config = readConfig(env);
    } catch (error) {
        log('error', 'configuration_invalid', { detail: error.message });
        return reply(500, { ok: false, code: 'configuration_invalid' });
    }
    const body = await readLimited(request, MAX_WEBHOOK_BYTES);
    if (!body) {
        log('warn', 'webhook_rejected', { code: 'payload_too_large' });
        return reply(413, { ok: false, code: 'payload_too_large' });
    }
    if (!await verifySignature(config.webhookSecret, body, request.headers.get('x-hub-signature-256'))) {
        log('warn', 'webhook_rejected', { code: 'invalid_signature' });
        return reply(401, { ok: false, code: 'invalid_signature' });
    }
    let payload;
    try {
        payload = JSON.parse(new TextDecoder().decode(body));
    } catch {
        log('warn', 'webhook_rejected', { code: 'invalid_json' });
        return reply(400, { ok: false, code: 'invalid_json' });
    }
    if (event === 'ping') return reply(200, { ok: true, task: 'ping' });
    // App 可能还装在其它仓库；它们的事件正常应答但不处理。
    if (payload.repository?.id !== config.repositoryId) return reply(200, { ok: true, task: null, skipped: 'other_repository' });
    const target = route(event, payload, config);
    if (!target) return reply(200, { ok: true, task: null });
    // GitHub 十秒后会断开；waitUntil 让任务在断开后继续，结果仍写入日志。
    const running = runTask(target[0], target[1], config, log, options);
    ctx.waitUntil(running);
    // 等待模型可能超过十秒，先应答；结果看日志。
    if (target[2]) return reply(202, { ok: true, task: target[0], accepted: true });
    const outcome = await running;
    return reply(outcome.ok ? 200 : 500, outcome);
}

export async function handleScheduled(controller, env, options = {}) {
    const [name, task] = SCHEDULED[new Date(controller.scheduledTime).getUTCHours() % SCHEDULED.length];
    const log = logger({ delivery: `cron-${controller.scheduledTime}` }, options.sink);
    let config;
    try {
        config = readConfig(env);
    } catch (error) {
        log('error', 'configuration_invalid', { detail: error.message });
        return { ok: false, task: name, code: 'configuration_invalid' };
    }
    return runTask(name, task, config, log, options);
}

export default {
    async fetch(request, env, ctx) {
        if (new URL(request.url).pathname !== '/webhook') return new Response('Not found', { status: 404 });
        if (request.method !== 'POST') return new Response('Method not allowed', { status: 405, headers: { allow: 'POST' } });
        return handleWebhook(request, env, ctx);
    },
    async scheduled(controller, env) {
        await handleScheduled(controller, env);
    },
};
