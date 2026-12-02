/*
 * Zhihu++ - Free & Ad-Free Zhihu client for all platforms.
 * Copyright (C) 2024-2026, zly2006 <i@zly2006.me>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation (version 3 only).
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {test} from 'node:test';
import {runInNewContext} from 'node:vm';

const userscript = await readFile(new URL('./zhihu-web-bridge.user.js', import.meta.url), 'utf8');
const engine = await readFile(new URL('../../shared-domain/src/wasmJsMain/kotlin/com/github/zly2006/zhihu/account/WebBridgeEngine.wasmJs.kt', import.meta.url), 'utf8');
const pageAdapter = engine.match(/"""(\(url, method, headersJson, cookie, body, stream, done\) => \{[\s\S]*?)"""/u)[1];
const local = 'http://127.0.0.1:8080/';
const pages = 'https://zly2006.github.io/zhihu-plus-plus/';
const www = 'https://www.zhihu.com';

function fixture({href = local, top = true, mode = 'debug', manager = {scriptHandler: 'Tampermonkey', version: '5.5.1'}, cookieApi, cloneInto} = {}) {
    const calls = [], logs = [], listeners = new Map(), timers = new Set();
    const location = new URL(href), page = {};
    let frozen = false;
    page.zhihuAppDeletion = {canWrite: () => !frozen};
    page.top = top ? page : {};
    const context = {window: page, unsafeWindow: page, location, URL, JSON, Object, ArrayBuffer, Uint8Array, TextEncoder, Blob,
        zhihuAppDeletion: page.zhihuAppDeletion, cloneInto,
        document: {querySelector: () => ({content: mode})}, GM_info: manager, GM: {cookie: cookieApi},
        setTimeout(fn) { timers.add(fn); return fn; }, clearTimeout(fn) { timers.delete(fn); },
        console: {info: (...args) => logs.push(args)},
        GM_xmlhttpRequest(details) {
            const call = {details, aborted: false, load(text, status = 200, headers = '') {
                details.onload({status, readyState: 4, finalUrl: details.url, responseHeaders: headers,
                    ...(details.responseType === 'text' ? {responseText: text} : {response: new TextEncoder().encode(text).buffer})});
            }};
            calls.push(call);
            return {abort() { call.aborted = true; details.onabort(); }};
        },
    };
    page.addEventListener = (type, callback) => listeners.set(type, callback);
    runInNewContext(userscript, context);
    const start = runInNewContext('(' + pageAdapter + ')', context);
    return {page, calls, logs, location, timers,
        freeze() { frozen = true; },
        hide() { listeners.get('pagehide')?.(); },
        request({url = `${www}/api/v4/me`, method = 'GET', headers = {}, cookie = '', body = null, stream = false} = {}) {
            const events = [], {promise, resolve} = Promise.withResolvers();
            const handle = start(url, method, JSON.stringify(headers), cookie, body, stream, (kind, status, headers, bytes, detail) => {
                const result = {kind, status, headers, body: bytes == null ? '' : new TextDecoder().decode(bytes), detail};
                events.push(result);
                if (kind !== 'stream') resolve(result);
            });
            return {handle, result: promise, events};
        },
    };
}

test('the direct bridge is installed only at the exact trusted top-level entry', () => {
    for (const href of [local, local + 'index.html', pages, pages + 'index.html']) {
        const h = fixture({href});
        assert.equal(JSON.parse(h.page.zhihuBridge.status()).protocol, 2);
        assert.equal(typeof h.page.zhihuBridge.request, 'function');
        assert.equal(h.calls.length, 0);
    }
    for (const options of [{href: 'http://localhost:8080/'}, {href: 'http://127.0.0.1:8081/'},
        {href: local + 'other/'}, {href: pages + 'other/'}, {href: local, top: false}]) {
        assert.equal(fixture(options).page.zhihuBridge, undefined);
    }
    assert.doesNotMatch(userscript + pageAdapter, /MessageChannel|postMessage/u);
});

test('HTTP preserves empty POSTs, signatures, repeated response headers and binary bytes', async () => {
    const h = fixture();
    const headers = {'x-zse-93': '101_3_3.0', 'x-zse-96': 'synthetic-signature', 'x-xsrftoken': 'synthetic-xsrf'};
    const create = h.request({url: `${www}/api/v3/account/api/login/qrcode`, method: 'POST', headers,
        cookie: 'd_c0=synthetic-device; _xsrf=synthetic-xsrf'});
    const call = h.calls[0];
    assert.equal(call.details.data, undefined);
    assert.equal(call.details.anonymous, true);
    assert.equal(call.details.redirect, 'manual');
    assert.equal(call.details.headers['x-zse-96'], headers['x-zse-96']);
    assert.equal(call.details.cookie, 'd_c0=synthetic-device; _xsrf=synthetic-xsrf');
    const responseHeaders = 'content-type: application/json\r\nset-cookie: d_c0=new-device; Path=/\r\nset-cookie: _xsrf=new-xsrf; Path=/';
    call.load('{"link":"synthetic-display","token":"synthetic-poll"}', 200, responseHeaders);
    assert.equal((await create.result).headers, responseHeaders);
    assert.match((await create.result).body, /synthetic-poll/u);
    const payload = Uint8Array.of(0, 255, 128, 13).buffer;
    const upload = h.request({url: 'https://zhihu-pics-upload.zhimg.com/fixture/key', method: 'PUT', body: payload,
        headers: {Authorization: 'OSS fixture:signature', 'Content-Type': 'application/octet-stream'}});
    assert.deepEqual(new Uint8Array(await h.calls[1].details.data.arrayBuffer()), new Uint8Array(payload));
    h.calls[1].load('', 200, 'etag: fixture');
    assert.equal((await upload.result).status, 200);
    assert.ok(!JSON.stringify(h.logs).includes('synthetic-'));
    assert.ok(!JSON.stringify(h.logs).includes('fixture:signature'));
});

test('shared QR HTTP sequence retains the same client-supplied cookie snapshot', async () => {
    const h = fixture();
    let cookie = '';
    for (const [path, method] of [['/signin?next=%2F', 'GET'], ['/udid', 'POST'],
        ['/api/v3/oauth/captcha/v2?type=captcha_sign_in', 'GET'], ['/api/v3/account/api/login/qrcode', 'POST'],
        ['/api/v3/account/api/login/qrcode/private-poll-token/scan_info', 'GET']]) {
        const pending = h.request({url: www + path, method, cookie});
        const call = h.calls.at(-1);
        assert.equal(call.details.cookie ?? '', cookie);
        assert.equal(call.details.data, undefined);
        call.load('{}', 200, 'set-cookie: d_c0=next-device; Path=/\r\nset-cookie: _xsrf=next-xsrf; Path=/');
        const response = await pending.result;
        assert.match(response.headers, /set-cookie: d_c0=/u);
        cookie = 'd_c0=next-device; _xsrf=next-xsrf';
    }
    assert.equal(h.calls.length, 5);
    assert.ok(!JSON.stringify(h.logs).includes('private-poll-token'));
    assert.ok(!JSON.stringify(h.logs).includes('next-device'));
});

test('HTTP errors pass to Ktor, transport failures preserve uncertainty and cancellation', async () => {
    const h = fixture();
    const failed = h.request();
    h.calls[0].load('{"error":{"code":1000,"message":"请求错误"}}', 400);
    assert.deepEqual(await failed.result, {kind: 'http', status: 400, headers: '', body: '{"error":{"code":1000,"message":"请求错误"}}', detail: ''});
    const write = h.request({method: 'POST'});
    h.calls[1].details.onerror();
    assert.equal((await write.result).kind, 'uncertain');
    const cancelled = h.request();
    cancelled.handle.abort();
    assert.equal((await cancelled.result).kind, 'cancelled');
    assert.equal(h.calls[2].aborted, true);
    h.calls[2].load('late');
    assert.equal(cancelled.events.length, 1);
    const timeout = h.request();
    for (const expire of [...h.timers]) expire();
    assert.equal((await timeout.result).detail, 'timeout');
    assert.equal(h.calls[3].aborted, true);
});

test('terminal GM callbacks deliver the original 403 to the Wasm engine callback exactly once', async () => {
    const h = fixture(), message = ' {"name":"NotActiveException", "message":"请先绑定手机"}\n';
    const headers = 'content-type: application/json; charset=utf-8\r\nx-trace: one\r\nx-trace: two';
    const comment = `${www}/api/v4/comment_v5/answers/1/comment`, dm = 'https://api.zhihu.com/messages';
    // Conditional GM response shapes, not a recording of which callback the installed manager fired.
    const cases = [
        [comment, 'onerror', {response: new TextEncoder().encode(message).buffer, finalUrl: comment}],
        [dm, 'onerror', {responseText: message, error: 'private-manager-error'}],
        [dm, 'onload', {response: message, finalUrl: 'HTTPS://API.ZHIHU.COM:443/messages'}],
        [comment, 'onload', {response: null, responseText: message, finalUrl: ''}],
        [comment, 'onload', {get response() { throw Error('private-getter'); }, responseText: message, finalUrl: comment}],
    ];
    for (const [url, event, fields] of cases) {
        const send = h.request({url, method: 'POST', cookie: 'z_c0=private-cookie', body: new TextEncoder().encode('private-draft').buffer});
        const {details} = h.calls.at(-1);
        details[event](Object.assign(Object.create(fields), {readyState: 4, status: 403, responseHeaders: headers}));
        details.ontimeout();
        assert.deepEqual(await send.result, {kind: 'http', status: 403, headers, body: message, detail: ''});
        assert.equal(send.events.length, 1);
    }
    assert.equal(h.calls.length, cases.length);
    assert.doesNotMatch(JSON.stringify(h.logs), /NotActiveException|绑定手机|private-|x-trace/u);
});

test('a parsed GM 403 body can carry a JSON rejection, but never replaces available wire data', async () => {
    const h = fixture(), url = 'https://api.zhihu.com/messages', headers = 'Content-Type: application/json; charset=utf-8';
    const rejection = {name: 'NotActiveException', message: '请先绑定手机'};
    const deliver = fields => {
        const send = h.request({url, method: 'POST'});
        h.calls.at(-1).details.onerror(Object.create({status: 403, readyState: 4, finalUrl: url, responseHeaders: headers},
            Object.getOwnPropertyDescriptors(fields)));
        return send.result;
    };
    assert.deepEqual(await deliver({response: rejection}), {kind: 'http', status: 403, headers, body: JSON.stringify(rejection), detail: ''});
    const nested = {error: {code: 123, message: rejection.message}};
    const explicit = await deliver({response: nested, responseHeaders: '', responseType: 'json', get responseText() { throw Error('not text'); }});
    assert.equal(explicit.kind, 'http');
    assert.deepEqual(JSON.parse(explicit.body), nested);
    const original = ' ' + JSON.stringify(rejection) + '\n';
    assert.equal((await deliver({response: rejection, responseText: original})).body, original);
    assert.equal((await deliver({response: 'different', responseText: original})).body, original);
    assert.equal((await deliver({response: new TextEncoder().encode(original).buffer, responseText: 'different'})).body, original);
    const cyclic = {...rejection}; cyclic.self = cyclic;
    let invoked = false;
    for (const fields of [{response: rejection, responseHeaders: 'Content-Type: text/html'}, {response: new Error('not a JSON body')},
        {response: cyclic}, {response: {...rejection, value: 1n}}, {response: {...rejection, message: 'x'.repeat(64 * 1024 * 1024)}},
        {response: {...rejection, toJSON() { invoked = true; return {}; }}},
        {get response() { return this; }, ...rejection}, {...rejection}]) {
        const result = await deliver(fields);
        assert.equal(result.kind, 'invalid-response');
        assert.equal(result.body, '');
    }
    assert.equal(invoked, false);
    assert.doesNotMatch(JSON.stringify(h.logs), /NotActiveException|绑定手机/u);
});

test('only a bare onerror can use a complete DONE error from the same request, without resending', async () => {
    const h = fixture(), url = `${www}/api/v4/comment_v5/answers/1/comment`, headers = 'content-type: application/json\r\nx-trace: fixture';
    const body = ' {"name":"NotActiveException","message":"请先绑定手机"}\n';
    const note = (details, fields = {}) => details.onreadystatechange?.({readyState: 4, status: 403, finalUrl: url,
        responseHeaders: headers, responseText: body, ...fields});
    const send = h.request({url, method: 'POST'}), {details} = h.calls[0];
    const buffer = new TextEncoder().encode(body);
    note(details, {response: buffer.buffer});
    buffer.fill(0);
    assert.equal(send.events.length, 0);
    const other = h.request({url, method: 'POST'});
    h.calls[1].details.onerror();
    assert.equal((await other.result).kind, 'uncertain');
    details.onerror();
    details.ontimeout();
    assert.deepEqual(await send.result, {kind: 'http', status: 403, headers, body, detail: ''});
    assert.equal(send.events.length, 1);
    const cases = [
        [{readyState: 2}, d => d.onerror()], [{status: 200}, d => d.onerror()], [{responseHeaders: ''}, d => d.onerror()],
        [{responseText: ''}, d => d.onerror()], [{finalUrl: `${www}/other`}, d => d.onerror()],
        [{}, d => { note(d, {readyState: 2, finalUrl: 'https://example.invalid/'}); d.onerror(); }],
        [{}, d => d.onerror({status: 403, finalUrl: `${www}/other`, responseText: body})],
        [{}, d => d.onerror({status: 0})], [{}, d => d.ontimeout()], [{}, d => d.onabort()],
    ];
    for (const [state, end] of cases) {
        const pending = h.request({url, method: 'POST'}), d = h.calls.at(-1).details;
        note(d, state);
        assert.equal(pending.events.length, 0);
        end(d);
        const result = await pending.result;
        assert.equal(result.kind, 'uncertain');
        assert.equal(result.headers + result.body, '');
    }
    assert.equal(h.calls.length, 2 + cases.length);
});

test('only completed HTTP responses are delivered, and unreadable bodies are explicit errors', async () => {
    const h = fixture(), url = `${www}/api/v4/me`;
    for (const [event, fields] of [
        ['onerror', {status: 0, responseText: '403'}], ['onerror', 'HTTP 403'], ['onload', {status: 0}],
        ['onerror', {status: 408, statusText: 'Failed to fetch', responseText: '', responseHeaders: ''}],
        ['onerror', {status: 403, readyState: 2, responseText: 'partial'}],
        ['ontimeout', {status: 403, responseText: 'not a completed response'}],
        ['onabort', {status: 403, responseText: 'not a completed response'}],
    ]) {
        const send = h.request({url, method: 'POST'});
        h.calls.at(-1).details[event](fields);
        assert.equal((await send.result).kind, 'uncertain');
        assert.equal(send.events.length, 1);
    }
    for (const [event, status, fields] of [
        ['onload', 200, {}], ['onload', 403, {response: {name: 'NotActiveException'}, responseText: ''}],
        ['onload', 200, {get response() { throw Error('private-getter'); }}],
        ['onerror', 200, {responseText: 'possibly partial'}],
    ]) {
        const send = h.request({url, method: 'POST'});
        const response = Object.assign(Object.create(fields), {status, readyState: 4, finalUrl: url, responseHeaders: 'content-type: application/json'});
        h.calls.at(-1).details[event](response);
        const result = await send.result;
        assert.equal(result.kind, 'invalid-response');
        assert.equal(result.status, status);
        assert.equal(result.body, '');
        assert.doesNotMatch(result.detail + JSON.stringify(h.logs), /private-getter|possibly partial/u);
    }
    const empty = h.request({url, method: 'POST'});
    h.calls.at(-1).details.onload({status: 204, finalUrl: url});
    assert.equal((await empty.result).status, 204);
    for (const cloneInto of [
        value => { if (value.kind === 'http') throw Error('private-clone'); return value; },
        value => value.kind === 'http' ? {...value, bytes: null} : value,
    ]) {
        const isolated = fixture({cloneInto}), pending = isolated.request({method: 'POST'});
        isolated.calls[0].load('private-receipt');
        assert.deepEqual(await pending.result, {kind: 'invalid-response', status: 200, headers: '', body: '', detail: 'unreadable-response'});
    }
});

test('manual redirects retain Location; changed or ambiguous resources never release data', async () => {
    const h = fixture(), url = `${www}/api/v4/me?q=a%2Fb`;
    const headers = 'Location: https://www.zhihu.com/account/unhuman?type=fixture\r\nX-Test: manual';
    const redirect = h.request({url});
    h.calls[0].details.onload({status: 302, readyState: 4, responseHeaders: headers, finalUrl: '', response: null});
    assert.deepEqual(await redirect.result, {kind: 'http', status: 302, headers, body: '', detail: ''});
    for (const finalUrl of [url.replace('www.', 'api.'), url.replace('www.zhihu.com', 'example.invalid'),
        url.replace('www.', 'user@www.'), url.replace('www.', '@www.'), url.replace('v4/', 'v4/other/../'),
        url.replace('/api', '\api'), url.replace('%2F', '/'), url + '#fragment', ' ' + url, '/api/v4/me?q=a%2Fb']) {
        const pending = h.request({url});
        h.calls.at(-1).details.onerror({status: 403, finalUrl, responseText: 'private-response', responseHeaders: 'x-private: yes'});
        const result = await pending.result;
        assert.equal(result.kind, 'denied');
        assert.equal(result.body + result.headers, '');
    }
    const stream = h.request({url, stream: true}), call = h.calls.at(-1);
    call.details.onprogress({status: 200, finalUrl: `${www}/other`, responseText: 'private'});
    call.details.onload({status: 200, finalUrl: '', responseText: 'private'});
    assert.equal((await stream.result).kind, 'denied');
    assert.equal(stream.events.length, 1);
    assert.equal(call.aborted, true);
});

test('freezing the application or revoking the entry with a POST in flight withholds progress and the terminal response', async () => {
    for (const revoke of [h => h.freeze(), h => { h.location.pathname = '/other'; }, h => { delete h.page.zhihuBridge; }]) {
        for (const first of ['onprogress', 'onerror']) {
            const h = fixture(), send = h.request({method: 'POST', stream: true}), {details} = h.calls[0];
            revoke(h);
            details[first]({status: first === 'onprogress' ? 200 : 403, finalUrl: details.url, responseText: 'private', responseHeaders: 'x-private: yes'});
            h.calls[0].load('late');
            assert.equal((await send.result).kind, 'uncertain');
            assert.equal(send.events.length, 1);
            assert.equal(send.events[0].body + send.events[0].headers, '');
        }
    }
    const h = fixture(), send = h.request({method: 'POST'});
    send.handle.abort();
    assert.equal((await send.result).kind, 'uncertain');
    assert.equal(h.calls[0].aborted, true);
});

test('streamed cumulative text is emitted once and does not split surrogate pairs', async () => {
    const h = fixture(), request = h.request({stream: true});
    const call = h.calls[0];
    for (const responseText of ['hello \uD83D', 'hello 😀', 'hello 😀 world']) {
        call.details.onprogress({status: 200, finalUrl: call.details.url, responseText, responseHeaders: 'content-type: text/event-stream', loaded: 40});
    }
    call.load('hello 😀 world!');
    await request.result;
    assert.equal(request.events.map(e => e.body).join(''), 'hello 😀 world!');
});

test('Zhihu subdomains and upload hosts work while account cookies and entry lifetime stay scoped', async () => {
    assert.deepEqual([...userscript.matchAll(/^\/\/ @connect\s+(\S+)$/gmu)].map(match => match[1]),
        ['zhihu.com', 'zhihu-pics-upload.zhimg.com', 'upload-oss.vzuu.com']);
    const h = fixture();
    for (const url of ['https://zhihu.com/', 'https://www.zhihu.com/', 'https://new.api.zhihu.com/', 'https://zhihu-pics-upload.zhimg.com/key', 'https://upload-oss.vzuu.com/key']) {
        const pending = h.request({url});
        const call = h.calls.at(-1);
        assert.equal(call.details.url, url);
        assert.equal(call.details.anonymous, true);
        assert.equal(call.details.cookie, undefined);
        call.load('{}');
        assert.equal((await pending.result).kind, 'http');
    }
    const count = h.calls.length;
    for (const url of ['https://example.com/', 'https://www.zhihu.com.evil.invalid/', 'https://evilzhihu.com/',
        'https://www.zhihu.com:8443/', 'http://www.zhihu.com/', 'ftp://example.com/', 'https://user@www.zhihu.com/']) {
        assert.equal((await h.request({url}).result).kind, 'denied');
    }
    for (const url of ['https://example.com/', 'https://upload-oss.vzuu.com/key', 'https://www.zhihu.com.evil.invalid/', 'https://evilzhihu.com/']) {
        assert.equal((await h.request({url, cookie: 'z_c0=fixture'}).result).kind, 'denied');
    }
    assert.equal(h.calls.length, count);
    for (const url of ['https://zhihu.com/', 'https://new.api.zhihu.com/']) {
        const pending = h.request({url, cookie: 'z_c0=fixture'});
        assert.equal(h.calls.at(-1).details.cookie, 'z_c0=fixture');
        h.calls.at(-1).load('{}');
        assert.equal((await pending.result).kind, 'http');
    }
    const pending = h.request();
    h.location.pathname = '/other';
    h.calls.at(-1).load('private-result');
    assert.equal((await pending.result).kind, 'denied');
    assert.equal((await pending.result).body, '');
    const f = fixture(), close = f.request();
    f.hide();
    assert.equal((await close.result).kind, 'cancelled');
    assert.equal(f.calls[0].aborted, true);
});

test('Cookie API stays on Zhihu and logging is off in production', async () => {
    const writes = [], h = fixture({mode: 'production', cookieApi: {
        async list(details) { assert.equal(details.url, www + '/'); return [{domain: '.zhihu.com', name: 'z_c0', value: 'fixture'}]; },
        async set(details) { writes.push({...details}); },
    }});
    const call = (action, values) => new Promise(resolve => h.page.zhihuBridge.cookies(action, values, (ok, text) => resolve({ok, text})));
    assert.deepEqual(await call('list', {}), {ok: true, text: '{"z_c0":"fixture"}'});
    assert.equal((await call('set', {z_c0: 'candidate'})).ok, true);
    assert.deepEqual(writes, [{url: www + '/', name: 'z_c0', value: 'candidate', path: '/', secure: true, httpOnly: true}]);
    assert.equal((await call('set', {'bad\nname': 'fixture'})).ok, false);
    const read = h.request(); h.calls[0].load('{}'); await read.result;
    assert.deepEqual(h.logs, []);
    const cat = fixture({manager: {scriptHandler: 'ScriptCat', version: '1.5.2'}});
    assert.equal((await cat.request({cookie: 'z_c0=fixture'}).result).detail, 'session-isolation-unsupported');
    assert.equal(cat.calls.length, 0);
});
