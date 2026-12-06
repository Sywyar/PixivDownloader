import test from 'node:test';
import assert from 'node:assert/strict';
import {
    BOARD, LABEL, acceptedSuggestions, completedIssuesInCommit, completionLabel, isStableRelease, issueLinks, previousRelease, releaseVerdict,
    replaceStatus, targetColumn,
} from '../src/rules.js';

test('status labels choose the board column', () => {
    const column = (...keys) => targetColumn({ state: 'OPEN', labels: keys.map((key) => LABEL[key]) })?.column;
    assert.equal(column('confirmed'), 'todo');
    assert.equal(column('planned'), 'todo');
    assert.equal(column('planned', 'documentation'), 'todoDocs');
    assert.equal(column('inProgress', 'bug'), 'inProgress');
    assert.equal(column('planned', 'waiting'), 'waiting');
    assert.equal(column('reproduction'), 'waiting');
    assert.equal(column('fixed'), 'pendingRelease');
    assert.equal(column('implemented'), 'pendingRelease');
    assert.equal(column('released'), 'released');
    assert.equal(column('bug'), undefined);
});

test('closing keeps released cards in Released and sends other cards to Won\'t Do', () => {
    assert.equal(targetColumn({ state: 'CLOSED', labels: [LABEL.released] }).column, 'released');
    const closed = (key, stateReason) => targetColumn({ state: 'CLOSED', stateReason, labels: [LABEL[key]] });
    for (const key of ['fixed', 'implemented']) {
        assert.deepEqual(closed(key, 'COMPLETED'), { column: 'pendingRelease', addIfMissing: false });
        assert.deepEqual(closed(key, 'NOT_PLANNED'), { column: 'wontDo', addIfMissing: false });
        assert.deepEqual(closed(key, 'DUPLICATE'), { column: 'wontDo', addIfMissing: false });
    }
    assert.deepEqual(closed('inProgress', 'COMPLETED'), { column: 'wontDo', addIfMissing: false });
    for (const key of ['inProgress', 'planned', 'waiting', 'triage', 'bug']) {
        assert.deepEqual(targetColumn({ state: 'CLOSED', labels: [LABEL[key]] }), { column: 'wontDo', addIfMissing: false });
    }
    assert.deepEqual(targetColumn({ state: 'CLOSED', labels: [] }), { column: 'wontDo', addIfMissing: false });
    assert.equal(targetColumn({ state: 'OPEN', labels: [LABEL.triage] }).addIfMissing, false);
});

test('identifiers are unique and names are not used as identifiers', () => {
    const ids = [...Object.values(LABEL), BOARD.project, BOARD.field, ...Object.values(BOARD.columns)];
    assert.equal(new Set(ids).size, ids.length);
    assert.ok(Object.values(LABEL).every((id) => /^LA_[\w-]+$/u.test(id)));
    assert.equal(targetColumn({ state: 'OPEN', labels: ['status: fixed'] }), null);
});

test('only explicit lines in the association section count', () => {
    const linked = (body) => issueLinks(body).linked;
    assert.deepEqual(linked('## 关联\r\n\r\n关联 #212\r\n'), [212]);
    assert.deepEqual(linked('## 关联\n\n关联 #209。'), [209]);
    assert.deepEqual(linked('## 关联\n- 完成 #7、#8 和 #9'), [7, 8, 9]);
    assert.deepEqual(linked('## 关联\n\n无关联 Issue。'), []);
    assert.deepEqual(linked('## 关联\n<!-- 如有：关联 #123。 -->'), []);
    assert.deepEqual(linked('## 关联\n<!-- 未闭合\n完成 #123'), []);
    assert.deepEqual(linked('## 补充说明\n关联 #105、#107 的问题讨论。'), []);
    assert.deepEqual(linked('## 关联\n关联 Sywyar/other#5'), []);
    assert.deepEqual(linked('## 关联\n完成 #12abc'), []);
    assert.deepEqual(linked('## 关联\n关联 #3\n## 其它\n完成 #4'), [3]);
    assert.deepEqual(issueLinks(null), { completed: [], linked: [] });
});

test('being related does not complete an issue', () => {
    assert.deepEqual(issueLinks('## 关联\n关联 #124。合并后保持 Issue 开启。'), { completed: [], linked: [124] });
    assert.deepEqual(issueLinks('## 关联\n完成 #209\n关联 #123'), { completed: [209], linked: [209, 123] });
    for (const line of ['未完成 #5', '部分完成 #5', '完成度 #5', '无法完成 #5']) {
        assert.deepEqual(issueLinks(`## 关联\n${line}`).completed, []);
    }
});

test('commit completion requires an explicit same-repository marker on its own line', () => {
    const body = [
        '- 感谢 @alice #667 反馈的 Bug',
        '- 感谢(完成) @alice #668 反馈的 Bug',
        '- 完成 #669',
        '- 完成 other/repo#670',
        '引用 - 完成 #671',
        '- 完成 #672 和 #673',
        '- 感谢(完成) @alice #0 反馈问题',
    ].join('\r\n');
    assert.deepEqual([...completedIssuesInCommit(body)], [668, 669]);
});

test('completion label follows the issue type and never downgrades a released issue', () => {
    assert.equal(completionLabel([LABEL.bug, LABEL.inProgress]), LABEL.fixed);
    assert.equal(completionLabel([LABEL.enhancement]), LABEL.implemented);
    assert.equal(completionLabel([LABEL.feature]), LABEL.implemented);
    assert.equal(completionLabel(['question']), null);
    assert.equal(completionLabel([LABEL.bug, LABEL.released]), null);
    assert.deepEqual(replaceStatus([LABEL.bug, LABEL.inProgress, 'LA_priority', LABEL.waiting], LABEL.fixed),
        [LABEL.bug, 'LA_priority', LABEL.fixed]);
});

test('only published stable application releases close issues', () => {
    const release = { draft: false, prerelease: false, tag: 'v1.15.0' };
    assert.equal(isStableRelease(release), true);
    for (const change of [{ draft: true }, { prerelease: true }, { tag: 'nightly' }, { tag: 'v1.16.0-beta.1' },
        { tag: 'sdk-api-v2.0.0' }, { tag: undefined }]) {
        assert.equal(isStableRelease({ ...release, ...change }), false);
    }
    assert.equal(isStableRelease(undefined), false);
});

test('AI suggestions stay inside the allowed labels and never replace existing status or priority', () => {
    const allowed = new Set(Object.values(LABEL));
    const accept = (suggested, existing = []) => acceptedSuggestions(suggested.map((key) => LABEL[key] ?? key), existing.map((key) => LABEL[key]), allowed)
        .map((id) => Object.keys(LABEL).find((key) => LABEL[key] === id));
    assert.deepEqual(accept(['bug', 'high', 'confirmed']), ['bug', 'high', 'confirmed']);
    assert.deepEqual(accept(['bug', 'bug', 'LA_unknown']), ['bug']);
    assert.deepEqual(accept(['bug', 'high', 'low', 'planned', 'confirmed']), ['bug', 'high', 'planned']);
    assert.deepEqual(accept(['bug', 'low', 'planned'], ['high', 'waiting']), ['bug']);
    assert.deepEqual(accept(['duplicate', 'invalid', 'wontfix', 'cannotReproduce', 'notPlanned', 'outOfScope', 'fixed', 'implemented', 'released']), []);
    for (const key of ['triage', 'confirmed', 'planned', 'inProgress', 'blocked', 'waiting', 'reproduction', 'review', 'changesRequested', 'high', 'medium', 'low']) {
        assert.deepEqual(accept([key]), [key]);
    }
});

test('the previous stable release ignores drafts, prereleases and other tags', () => {
    const entry = (tag, day, extra = {}) => ({ tag, draft: false, prerelease: false, publishedAt: `2026-11-${day}T00:00:00Z`, ...extra });
    const list = [entry('nightly', '30', { prerelease: true }), entry('v1.15.1', '29'), entry('v1.16.0-beta.1', '28', { prerelease: true }),
        entry('v1.15.0', '27'), entry('v1.14.9', '26', { draft: true }), entry('v1.14.3', '20')];
    assert.equal(previousRelease(list, 'v1.15.1').tag, 'v1.15.0');
    assert.equal(previousRelease(list, 'v1.15.0').tag, 'v1.14.3');
    assert.equal(previousRelease(list, 'v1.14.3'), null);
    assert.equal(previousRelease(list, 'v9.9.9'), null);
});

test('release verdict needs evidence and every linked pull request', () => {
    const contained = new Set(['a', 'b']);
    assert.equal(releaseVerdict({ pullRequests: ['a', 'b'], commits: [] }, contained), 'released');
    assert.equal(releaseVerdict({ pullRequests: ['a', 'x'], commits: ['b'] }, contained), 'linked_pr_not_in_release');
    assert.equal(releaseVerdict({ pullRequests: [], commits: ['x', 'a'] }, contained), 'released');
    assert.equal(releaseVerdict({ pullRequests: [], commits: ['x'] }, contained), 'commit_not_in_release');
    assert.equal(releaseVerdict({ pullRequests: [], commits: [] }, contained), 'no_release_evidence');
});
