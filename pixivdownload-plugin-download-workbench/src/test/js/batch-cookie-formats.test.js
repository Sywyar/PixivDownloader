'use strict';

const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const vm = require('node:vm');

const root = resolve(__dirname, '../../main/resources/static');

function pageCookies(page) {
    const values = new Map();
    const warnings = [];
    const input = {value: ''};
    const c = vm.createContext({
        console: {warn: value => warnings.push(value)},
        bt: key => key,
        resolveStatusMessage: message => message.key,
        document: {getElementById: id => id === 'cookie-input' ? input : null},
        storeGet: key => values.get(key),
        storeSet: (key, value) => values.set(key, value),
        storeRemove: key => values.delete(key),
        PixivBatch: {}, PixivBatchAlt: {cookie: {}}
    });
    c.window = c;
    const html = readFileSync(resolve(root, page), 'utf8');
    for (const [, src] of html.matchAll(/<script\b[^>]*\bsrc="([^"]+)"/g)) {
        if (/\/(cookie-storage|batch-cookie|alt-cookie)\.js$/.test(src)) {
            vm.runInContext(readFileSync(resolve(root, '.' + src), 'utf8'), c, {filename: src});
        }
    }
    return {c, values, warnings, input};
}

test(`pixiv-batch-alt.html Netscape 导入、保存校验与请求头读取保留 HttpOnly 登录字段`, () => {
    const {c, values} = pageCookies('pixiv-batch-alt.html');
    for (const newline of ['\n', '\r\n']) {
        const raw = [
            '# Netscape HTTP Cookie File',
            '# ordinary comment',
            '#HttpOnly_.pixiv.net\tTRUE\t/\tTRUE\t0\tPHPSESSID\tfixture=with==padding',
            '.pixiv.net\tTRUE\t/\tFALSE\t0\tpreference\tvalue%2Bencoded',
            '.pixiv.net\tTRUE\t/\tFALSE\t0\tempty\t',
            ''
        ].join(newline);
        const expected = 'PHPSESSID=fixture=with==padding; preference=value%2Bencoded; empty=';
        assert.equal(c.parseCookieToHeaderString(raw, 'netscape'), expected);
        const result = c.validateAndParseCookie(raw, 'netscape');
        assert.equal(result.ok, true);
        assert.equal(result.count, 3);
        assert.equal(result.warnings.length, 0);
        values.set('pixiv_cookie', raw);
        values.set('pixiv_cookie_fmt', 'netscape');
        assert.equal(c.getCookie(), expected);
        assert.equal(c.pixivHeader()['X-Acquisition-Credential'], expected);
    }
    assert.equal(c.validateAndParseCookie('# comment\ninvalid', 'netscape').ok, false);
    assert.equal(c.validateAndParseCookie('#HttpOnly_.pixiv.net\tTRUE\t/', 'netscape').ok, false);
});

test(`pixiv-batch-alt.html Cookie 读取保留格式归一化、原值与解析失败回退`, () => {
    const {c, warnings} = pageCookies('pixiv-batch-alt.html');
    assert.equal(c.parseCookieToHeaderString('', 'json'), '');
    const raw = '  PHPSESSID=fixture; empty=  ';
    assert.equal(c.parseCookieToHeaderString(raw, 'unknown'), raw);
    assert.equal(c.parseCookieToHeaderString('{"PHPSESSID":"fixture","count":0,"empty":null}', ' JSON '),
        'PHPSESSID=fixture; count=0; empty=null');
    assert.equal(c.parseCookieToHeaderString('# comment\ninvalid\n.pixiv.net\tTRUE\t/\tTRUE\t0\tPHPSESSID\tfixture \r\n', 'NETSCAPE'),
        'PHPSESSID=fixture');
    assert.equal(c.parseCookieToHeaderString('# comment\ninvalid', 'netscape'), '');
    for (const malformed of ['{broken', 'null']) {
        assert.equal(c.parseCookieToHeaderString(malformed, 'json'), malformed);
    }
    assert.deepEqual(warnings, ['cookie.warn.parse-fallback', 'cookie.warn.parse-fallback']);
});

test(`pixiv-batch-alt.html Cookie 来源键隔离且存储错误继续传播`, () => {
    const {c, values} = pageCookies('pixiv-batch-alt.html');
    assert.equal(c.cookieStorageKey(' PIXIV '), 'pixiv_cookie');
    assert.equal(c.cookieStorageKey(' / '), 'pixiv_cookie');
    assert.equal(c.cookieStorageKey(' Other-Type_1! '), 'pixiv_other-type_1_cookie');
    c.setStoredCookie('pixiv', '{"PHPSESSID":"fixture"}');
    c.setStoredCookie('other', '{"session":"other"}');
    values.set('pixiv_cookie_fmt', ' JSON ');
    assert.equal(c.getCookie(), 'PHPSESSID=fixture');
    assert.equal(c.getCookieHeaderStringFor('other'), 'session=other');
    c.removeStoredCookie('other');
    assert.equal(c.getStoredCookie('other'), '');
    assert.equal(c.getCookie(), 'PHPSESSID=fixture');
    const failure = new Error('storage unavailable');
    c.storeSet = () => { throw failure; };
    assert.throws(() => c.setStoredCookie('pixiv', 'new'), error => error === failure);
    assert.equal(c.getCookie(), 'PHPSESSID=fixture');
    const facade = c.PixivBatchAlt.cookie;
    assert.equal(facade.getCookieHeaderStringFor('pixiv'), 'PHPSESSID=fixture');
});

test('登录态使用已保存 Cookie', () => {
    const h = pageCookies('pixiv-batch-alt.html');
    h.values.set('pixiv_cookie', 'PHPSESSID=saved');
    h.input.value = 'other=draft';
    assert.equal(h.c.cookieHasPhpsessid(), true);
});
