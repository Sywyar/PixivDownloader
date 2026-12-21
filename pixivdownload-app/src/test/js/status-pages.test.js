'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const errorRoot = path.resolve(__dirname, '../../main/resources/static/error');
const errorScript = fs.readFileSync(path.join(errorRoot, 'error.js'), 'utf8');

test('专用状态页保留声明的状态码', function () {
    const labels = require('../../main/resources/static/i18n-static/status.en-US.json').messages;
    const titles = Object.keys(labels).filter(key => key.endsWith('.doc-title'));
    assert.ok(titles.length > 0);
    for (const key of titles) {
        const status = key.split('.')[0];
        assert.ok(fs.existsSync(path.join(errorRoot, status + '.html')), status);
        if (!status.endsWith('xx')) assert.equal(projectedStatus(status, 418), status);
    }
});

test('4xx/5xx 兜底页投影真实导航状态码', function () {
    assert.equal(projectedStatus('4xx', 418), '418');
    assert.equal(projectedStatus('5xx', 501), '501');
    assert.equal(projectedStatus('4xx', 200), '4xx');
    assert.equal(projectedStatus('5xx', 404), '5xx');
});

function projectedStatus(declaredStatus, responseStatus) {
    const markers = [{ textContent: declaredStatus }, { textContent: declaredStatus }];
    const descriptions = [{ textContent: `This is a ${declaredStatus} error` }];
    const attributes = {};
    const document = {
        title: `${declaredStatus} · Error`,
        readyState: 'complete',
        body: {
            getAttribute: name => name === 'data-status' ? declaredStatus : null,
            setAttribute: (name, value) => { attributes[name] = value; }
        },
        querySelectorAll: selector => selector === '[data-error-status-code]' ? markers
            : selector === '[data-error-status-text]' ? descriptions : [],
        getElementById: () => null,
        addEventListener: () => {}
    };
    vm.runInNewContext(errorScript, {
        document,
        location: { reload() {} },
        window: {
            performance: {
                getEntriesByType: () => [{ responseStatus }]
            }
        }
    });
    assert.ok(markers.every(marker => marker.textContent === attributes['data-actual-status']));
    assert.equal(descriptions[0].textContent, `This is a ${attributes['data-actual-status']} error`);
    return attributes['data-actual-status'];
}
