import { appJwt } from './crypto.js';
import { BOARD } from './rules.js';

const API = 'https://api.github.com';
const REQUEST_TIMEOUT_MS = 8_000;
const MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
const COMMENT_ATTRIBUTION = '由项目 Issue 自动化服务发布 · [查看自动化规则 / Automation rules](https://github.com/Sywyar/PixivDownloader/blob/master/cloudflare/worker/README.md)';

export class GithubError extends Error {
    constructor(code, detail) {
        super(detail ? `${code}: ${detail}` : code);
        this.code = code;
    }
}

/** 读取正文并限制字节数；超限时停止读取。 */
export async function readLimited(source, limit) {
    if (Number(source.headers.get('content-length')) > limit) return null;
    if (!source.body) return new Uint8Array();
    const chunks = [];
    let size = 0;
    for (const reader = source.body.getReader(); ;) {
        const { done, value } = await reader.read();
        if (done) break;
        size += value.length;
        if (size > limit) {
            await reader.cancel();
            return null;
        }
        chunks.push(value);
    }
    const result = new Uint8Array(size);
    let offset = 0;
    for (const chunk of chunks) {
        result.set(chunk, offset);
        offset += chunk.length;
    }
    return result;
}

function errorCode(response) {
    if (response.status === 401) return 'github_unauthorized';
    if (response.status === 429 || (response.status === 403 && response.headers.get('x-ratelimit-remaining') === '0')) {
        return 'github_rate_limited';
    }
    if (response.status === 403) return 'github_forbidden';
    if (response.status === 404) return 'github_not_found';
    return response.status >= 500 ? 'github_unavailable' : 'github_rejected';
}

/**
 * GitHub 客户端。读取立即执行；写入必须经 write()，dry-run 时只记录不发送。
 * 每次 Worker 调用新建一个实例，requests 用于守住平台的子请求上限。
 */
export class Github {
    #token;

    constructor({ config, log, fetch = globalThis.fetch, requestLimit = 45 }) {
        this.config = config;
        this.log = log;
        this.fetch = (...args) => fetch(...args);
        this.requestLimit = requestLimit;
        this.requests = 0;
        this.writes = 0;
    }

    get remaining() { return this.requestLimit - this.requests; }

    async #send(method, path, token, body) {
        if (this.remaining <= 0) throw new GithubError('request_budget_exhausted');
        this.requests += 1;
        let response;
        let bytes;
        try {
            response = await this.fetch(API + path, {
                method,
                // Workers 不支持 'error'；手动模式下 3xx 会按失败状态处理。
                redirect: 'manual',
                signal: AbortSignal.timeout(REQUEST_TIMEOUT_MS),
                headers: {
                    accept: 'application/vnd.github+json',
                    authorization: `Bearer ${token}`,
                    'user-agent': 'issue-automation-worker',
                    'x-github-api-version': '2022-11-28',
                    ...(body ? { 'content-type': 'application/json' } : {}),
                },
                body: body ? JSON.stringify(body) : undefined,
            });
            bytes = await readLimited(response, MAX_RESPONSE_BYTES);
        } catch (error) {
            // 运行时的网络错误文本不含令牌或正文，保留下来便于定位。
            throw new GithubError(error.name === 'TimeoutError' ? 'github_timeout' : 'github_unreachable',
                `${method} ${path} (${error.name}: ${String(error.message).slice(0, 200)})`);
        }
        if (!response.ok) throw new GithubError(errorCode(response), `${method} ${path} returned ${response.status}`);
        if (!bytes) throw new GithubError('github_response_too_large', `${method} ${path}`);
        if (!bytes.length) return null;
        try {
            return JSON.parse(new TextDecoder().decode(bytes));
        } catch {
            throw new GithubError('github_invalid_response', `${method} ${path}`);
        }
    }

    async #appToken() {
        const { config } = this;
        if (config.readToken) return config.readToken;
        if (!this.#token) {
            const jwt = await appJwt(config.appClientId, config.appPrivateKey);
            // 安装按账号 ID 查找，不依赖账号名或仓库名。
            const installations = await this.#send('GET', '/app/installations?per_page=100', jwt);
            const installation = installations.find((entry) => entry.account?.id === config.ownerId);
            if (!installation) throw new GithubError('app_not_installed');
            const granted = await this.#send('POST', `/app/installations/${installation.id}/access_tokens`, jwt, {
                repository_ids: [config.repositoryId],
                permissions: { issues: 'write', pull_requests: 'read', contents: 'read' },
            });
            this.#token = granted.token;
        }
        return this.#token;
    }

    async #graphql(token, query, variables, optionalIssues = []) {
        const result = await this.#send('POST', '/graphql', token, { query, variables });
        // GitHub 对不存在的 Issue 编号返回带路径的 NOT_FOUND；其它部分失败同样按失败处理。
        const failure = result?.errors?.find(({ type, path }) => !(type === 'NOT_FOUND' && path?.length === 2
            && path[0] === 'repository' && optionalIssues.includes(path[1]) && result.data?.repository?.[path[1]] === null));
        if (failure) {
            throw new GithubError('github_graphql_error', String(failure.type || 'UNKNOWN').slice(0, 60));
        }
        if (!result?.data) throw new GithubError('github_invalid_response', 'graphql');
        return result.data;
    }

    async repoQuery(query, variables, optionalIssues) { return this.#graphql(await this.#appToken(), query, variables, optionalIssues); }

    projectQuery(query, variables) { return this.#graphql(this.config.projectToken, query, variables); }

    async #write(action, details, send) {
        this.writes += 1;
        if (this.config.dryRun) {
            this.log('info', 'dry_run_write', { action, ...details });
            return null;
        }
        const result = await send();
        this.log('info', 'write_done', { action, ...details });
        return result;
    }

    /** 只添加标签，保留已有标签。 */
    addLabels(issue, labels) {
        return this.#write('add_labels', { issue: issue.number, labels }, () => this.repoQuery(
            'mutation($id:ID!,$labels:[ID!]!){addLabelsToLabelable(input:{labelableId:$id,labelIds:$labels}){labelable{__typename}}}',
            { id: issue.id, labels }));
    }

    /** 用标签 ID 整体替换 issue 的标签。 */
    setLabels(issue, labels) {
        return this.#write('set_labels', { issue: issue.number, labels }, () => this.repoQuery(
            'mutation($id:ID!,$labels:[ID!]){updateIssue(input:{id:$id,labelIds:$labels}){issue{id}}}', { id: issue.id, labels }));
    }

    comment(issue, body, kind) {
        return this.#write('comment', { issue: issue.number, kind }, () => this.repoQuery(
            'mutation($id:ID!,$body:String!){addComment(input:{subjectId:$id,body:$body}){subject{id}}}',
            { id: issue.id, body: `${body}\n\n${COMMENT_ATTRIBUTION}` }));
    }

    closeCompleted(issue) {
        return this.#write('close', { issue: issue.number }, () => this.repoQuery(
            'mutation($id:ID!){closeIssue(input:{issueId:$id,stateReason:COMPLETED}){issue{id}}}', { id: issue.id }));
    }

    async addProjectItem(issue) {
        const data = await this.#write('add_to_board', { issue: issue.number }, () => this.projectQuery(
            'mutation($project:ID!,$content:ID!){addProjectV2ItemById(input:{projectId:$project,contentId:$content}){item{id}}}',
            { project: BOARD.project, content: issue.id }));
        return data ? data.addProjectV2ItemById.item.id : null;
    }

    moveProjectItem(issue, item, column) {
        return this.#write('move_on_board', { issue: issue.number, column }, () => this.projectQuery(
            'mutation($project:ID!,$item:ID!,$field:ID!,$option:String!){updateProjectV2ItemFieldValue(input:{projectId:$project,itemId:$item,fieldId:$field,value:{singleSelectOptionId:$option}}){projectV2Item{id}}}',
            { project: BOARD.project, item, field: BOARD.field, option: BOARD.columns[column] }));
    }
}
